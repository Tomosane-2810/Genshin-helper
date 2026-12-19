//! Pure cross-platform mobile engine wrapping `gh-core`, `gh-cv`, `gh-net`, and headless `gh-hud`.
//!
//! Designed for Android `arm64-v8a` (and testable directly on desktop via `cargo test -p gh-mobile`):
//! - Limits `rayon` pool to 2 threads and LRU tile cache to 20 tiles to avoid starving Genshin Impact.
//! - Uses `AppPaths::for_mobile(files_dir, cache_dir)` and `UiLayoutProfile::MobileTouch`.
//! - Serves `LAN_COMPANION_UI_HTML` for Low-RAM map mode and enforces `MAP_TAB_ALLOWED_ROUTES`
//!   for embedded WebView bridge requests (zero localhost TCP port, zero Mixed-Content issues).

use gh_core::assets::REQUIRED_ASSETS;
use gh_core::config::{HoyolabSyncConfig, RADAR_ZOOM_MAX, RADAR_ZOOM_MIN};
use gh_core::frame::{FrameBuf, PixelFormat, RectI32};
use gh_core::i18n::set_language;
use gh_core::multimap::MultimapDb;
use gh_core::nav_controller::{NavPin, NavigationController, RouteSectionStepResult};
use gh_core::paths::AppPaths;
use gh_core::traits::{TileProvider, UndergroundOverlaySource};
use gh_core::ui_layout::{
    UiLayoutProfile, compute_tracker_hud_crop, compute_ui_layout_for_profile,
};
use gh_core::{CoreError, CoreResult};
use gh_cv::global_relocator::TeyvatGlobalRelocator;
use gh_cv::locator::{LocatorPaths, MapLocator};
use gh_cv::map_state::MapScreenStateMachine;
use gh_cv::minimap_tracker::{HybridMinimapTracker, MinimapPose, MinimapTrackerConfig, TrackerState};
use gh_cv::tile_cache::{LruTerrainTileCache, TileCacheConfig};
use gh_hud::radar_map::{
    HeadlessRadarRenderer, RadarAssetSource, RadarPin, RadarScene, RadarTargetHint,
    parse_radar_pins_payload,
};
use gh_net::hd_assets::{
    HdTileConfig, HoyolabHdTileProvider, TILE_BASE, UndergroundOverlayConfig,
    UndergroundOverlayProvider,
};
use gh_net::hoyolab_sync::HoyolabSyncClient;
use gh_net::lan_companion::LAN_COMPANION_UI_HTML;
use gh_net::pin_guide::{HoYoLABLabelCatalog, MarkerUiAsset, PinIconCache};
use serde_json::{Value, json};
use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

pub const MOBILE_TILE_CACHE_CAPACITY: usize = 20;
pub const MOBILE_FULL_STEP_MIN_MS: i64 = 100;
pub const MOBILE_RAYON_THREADS: usize = 2;
const MAX_WEB_EVENTS: usize = 64;

static RAYON_INIT: OnceLock<()> = OnceLock::new();

fn ensure_mobile_rayon_pool() {
    RAYON_INIT.get_or_init(|| {
        let _ = rayon::ThreadPoolBuilder::new()
            .num_threads(MOBILE_RAYON_THREADS)
            .build_global();
    });
}

fn rgba_to_bgr_into(rgba: &[u8], w: u32, h: u32, out: &mut Vec<u8>) -> Option<FrameBuf> {
    let expected = (w as usize).checked_mul(h as usize)?.checked_mul(4)?;
    if w == 0 || h == 0 || rgba.len() < expected {
        return None;
    }
    let out_len = (w as usize) * (h as usize) * 3;
    out.resize(out_len, 0);
    for (src, dst) in rgba[..expected]
        .as_chunks::<4>()
        .0
        .iter()
        .zip(out.as_chunks_mut::<3>().0.iter_mut())
    {
        dst[0] = src[2];
        dst[1] = src[1];
        dst[2] = src[0];
    }
    Some(FrameBuf {
        width: w,
        height: h,
        stride: (w as usize) * 3,
        format: PixelFormat::Bgr8,
        data: out.clone(),
    })
}

fn rgba_to_bgr_inplace<'a>(rgba: &[u8], w: u32, h: u32, scratch: &'a mut Vec<u8>) -> Option<&'a [u8]> {
    let expected = (w as usize).checked_mul(h as usize)?.checked_mul(4)?;
    if w == 0 || h == 0 || rgba.len() < expected {
        return None;
    }
    let out_len = (w as usize) * (h as usize) * 3;
    scratch.resize(out_len, 0);
    for (src, dst) in rgba[..expected]
        .as_chunks::<4>()
        .0
        .iter()
        .zip(scratch.as_chunks_mut::<3>().0.iter_mut())
    {
        dst[0] = src[2];
        dst[1] = src[1];
        dst[2] = src[0];
    }
    Some(&scratch[..out_len])
}

struct MobileRadarAssets {
    maps_db: Arc<MultimapDb>,
    hd_provider: Arc<HoyolabHdTileProvider>,
    ug_provider: Arc<UndergroundOverlayProvider>,
    icon_cache: Arc<PinIconCache>,
}

impl RadarAssetSource for MobileRadarAssets {
    fn maps_db(&self) -> Arc<MultimapDb> {
        Arc::clone(&self.maps_db)
    }

    fn tile_generation(&self) -> u64 {
        self.hd_provider.tile_generation()
    }

    fn icon_generation(&self) -> u64 {
        self.icon_cache.generation()
    }

    fn get_color_tile_bytes(&self, map_id: i32, zoom: i32, tx: i32, ty: i32) -> Option<Vec<u8>> {
        self.hd_provider
            .get_color_tile_bytes(map_id, zoom, tx, ty, Some(true))
    }

    fn prefetch_color_tiles_async(&self, map_id: i32, tiles: &[(i32, i32, i32)]) {
        self.hd_provider.prefetch_color_tiles_async(map_id, tiles);
    }

    fn get_ug_overlay_bytes(&self, map_id: i32, group_id: i32, floor_id: i32) -> Option<Vec<u8>> {
        let spec = format!("{group_id}:{floor_id}");
        self.ug_provider.get_overlay_bytes(map_id, &spec, true)
    }

    fn get_icon_bytes_or_request(&self, map_id: i32, label_id: i32) -> Option<Vec<u8>> {
        if let Some(bytes) = self.icon_cache.get_cached_bytes(map_id, label_id) {
            return Some(bytes);
        }
        self.icon_cache.request_icon_async(map_id, label_id);
        None
    }

    fn get_icon_url_bytes_or_request(&self, url: &str) -> Option<Vec<u8>> {
        if let Some(bytes) = self.icon_cache.get_cached_url_bytes(url) {
            return Some(bytes);
        }
        self.icon_cache.request_url_icon_async(url);
        None
    }

    fn get_marker_ui_asset_or_request(&self, key: &str) -> Option<Vec<u8>> {
        let asset = MarkerUiAsset::from_key(key)?;
        if let Some(bytes) = self.icon_cache.get_ui_asset_bytes(asset) {
            return Some(bytes);
        }
        self.icon_cache.request_ui_asset_async(asset);
        None
    }
}

struct MobileTrackingState {
    locator: Arc<MapLocator>,
    maps_db: Arc<MultimapDb>,
    state_machine: MapScreenStateMachine,
    minimap_tracker: HybridMinimapTracker,
    global_relocator: Arc<TeyvatGlobalRelocator>,
    radar: HeadlessRadarRenderer,
    last_pose: Option<MinimapPose>,
    last_full_step_ms: i64,
    last_web_pos_ms: i64,
    scratch_bgr: Vec<u8>,
}

struct ScreenState {
    profile: UiLayoutProfile,
    width: u32,
    height: u32,
    crop_rect: RectI32,
}

pub struct MobileEngine {
    paths: AppPaths,
    lang: Mutex<String>,
    screen: Mutex<ScreenState>,
    active: AtomicBool,
    auto_sync: AtomicBool,
    radar_enabled: AtomicBool,
    webview_attached: AtomicBool,
    tracking: Mutex<Option<MobileTrackingState>>,
    nav: Mutex<NavigationController>,
    radar_pins: Mutex<(i32, Arc<Vec<RadarPin>>)>,
    web_events: Mutex<VecDeque<Value>>,
    pending_marks: Mutex<Vec<Value>>,
    last_scene: Mutex<Option<RadarScene>>,
}

impl MobileEngine {
    pub fn new(files_dir: PathBuf, cache_dir: PathBuf, lang: &str) -> CoreResult<Self> {
        ensure_mobile_rayon_pool();
        std::fs::create_dir_all(&files_dir)?;
        std::fs::create_dir_all(&cache_dir)?;
        // Resolve OS-managed sandbox symlinks (e.g. Android /data/user/0 -> /data/data) once
        // so atomic_io's no-reparse guard still blocks any symlinks inside the app sandbox.
        let files_dir = std::fs::canonicalize(&files_dir).unwrap_or(files_dir);
        let cache_dir = std::fs::canonicalize(&cache_dir).unwrap_or(cache_dir);

        let paths = AppPaths::for_mobile(files_dir, cache_dir);
        let norm_lang = set_language(Some(lang), None);

        let engine = Self {
            paths,
            lang: Mutex::new(norm_lang),
            screen: Mutex::new(ScreenState {
                profile: UiLayoutProfile::MobileTouch {
                    safe_inset_left_px: 0,
                    safe_inset_right_px: 0,
                },
                width: 1920,
                height: 1080,
                crop_rect: RectI32 {
                    x: 0,
                    y: 0,
                    width: 420,
                    height: 300,
                },
            }),
            active: AtomicBool::new(false),
            auto_sync: AtomicBool::new(true),
            radar_enabled: AtomicBool::new(false),
            webview_attached: AtomicBool::new(false),
            tracking: Mutex::new(None),
            nav: Mutex::new(NavigationController::new()),
            radar_pins: Mutex::new((2, Arc::new(Vec::new()))),
            web_events: Mutex::new(VecDeque::with_capacity(MAX_WEB_EVENTS)),
            pending_marks: Mutex::new(Vec::new()),
            last_scene: Mutex::new(None),
        };

        if engine.has_datasets() {
            let _ = engine.init_tracking_stack();
        }
        Ok(engine)
    }

    pub fn paths(&self) -> &AppPaths {
        &self.paths
    }

    pub fn has_datasets(&self) -> bool {
        REQUIRED_ASSETS
            .iter()
            .all(|name| self.paths.data_dir.join(name).is_file())
    }

    pub fn hydrate_datasets(&self) -> CoreResult<Value> {
        let client = HoyolabSyncClient::new();
        client.sync_to_directory_with_cfg(
            &self.paths.data_dir,
            &HoyolabSyncConfig::default(),
            None,
            None,
        )?;
        self.init_tracking_stack()?;
        Ok(json!({
            "ok": true,
            "datasets_ready": self.has_datasets(),
        }))
    }

    fn init_tracking_stack(&self) -> CoreResult<()> {
        let data_dir = &self.paths.data_dir;
        let terrain_npz = data_dir.join("terrain_n2_v4.npz");
        let anchors_npz = data_dir.join("ui_anchors_v4.npz");
        let locator = Arc::new(MapLocator::with_paths(
            LocatorPaths {
                db_path: Some(data_dir.join("multimap_v4.json")),
                terrain_npz_path: Some(terrain_npz.clone()),
                cave_masks_npz_path: Some(data_dir.join("cave_masks_v4.npz")),
                ui_anchors_npz_path: anchors_npz.is_file().then(|| anchors_npz.clone()),
                legacy_underground_db_path: None,
            },
            None,
        ));
        let state_machine = if anchors_npz.is_file() {
            MapScreenStateMachine::with_anchors_path(Some(&anchors_npz))
        } else {
            MapScreenStateMachine::with_anchors_path(None)
        };
        let maps_db = locator.multimap_db_arc();

        let hd_provider = Arc::new(HoyolabHdTileProvider::from_config(HdTileConfig {
            disk_dir: self.paths.tiles_dir.clone(),
            maps_db: Arc::clone(&maps_db),
            tile_base: TILE_BASE.to_owned(),
            timeout: Duration::from_secs(6),
            async_fetch: true,
            offline: false,
            max_workers: 2,
        })?);
        let ug_provider = Arc::new(UndergroundOverlayProvider::from_config(
            UndergroundOverlayConfig {
                disk_dir: self.paths.ug_overlays_dir.clone(),
                maps_db: Arc::clone(&maps_db),
                timeout: Duration::from_secs(8),
                async_fetch: true,
                offline: false,
                max_workers: 1,
            },
        )?);
        let tile_cache = Arc::new(
            LruTerrainTileCache::from_config(TileCacheConfig {
                max_tiles: MOBILE_TILE_CACHE_CAPACITY,
                npz_path: Some(terrain_npz.clone()),
                use_default_npz: false,
                disk_cache_dir: Some(self.paths.tiles_dir.clone()),
                terrain_data: locator.terrain_data().clone(),
                tile_provider: Some(Arc::clone(&hd_provider) as Arc<dyn TileProvider>),
                async_fetch: true,
                ..Default::default()
            })
            .map_err(|e| CoreError::InvalidData(format!("tile cache init: {e}")))?,
        );
        let global_relocator = Arc::new(TeyvatGlobalRelocator::from_terrain_data_with_npz(
            locator.terrain_data(),
            Some(terrain_npz),
            Some(self.paths.global_index_path()),
            true,
            false,
        ));
        global_relocator.warmup_async();

        let mut minimap_tracker = HybridMinimapTracker::new(
            Arc::clone(&tile_cache),
            MinimapTrackerConfig::production_defaults(),
        )
        .map_err(|e| CoreError::InvalidData(format!("minimap tracker init: {e}")))?
        .with_multimap_db(Arc::clone(&maps_db))
        .with_ug_provider(Arc::clone(&ug_provider) as Arc<dyn UndergroundOverlaySource>)
        .with_global_relocator(Arc::clone(&global_relocator))
        .with_paimon_cache_path(self.paths.paimon_cache_path());
        if let Ok(s) = self.screen.lock() {
            minimap_tracker.set_layout_profile(Some(s.profile));
        }

        let label_catalog = Arc::new(HoYoLABLabelCatalog::new());
        let icon_cache = Arc::new(PinIconCache::new(
            self.paths.cache_dir.join("lan_icons"),
            label_catalog,
            Duration::from_secs(6),
        ));
        let radar_assets: Arc<dyn RadarAssetSource> = Arc::new(MobileRadarAssets {
            maps_db: Arc::clone(&maps_db),
            hd_provider,
            ug_provider,
            icon_cache,
        });
        let radar = HeadlessRadarRenderer::new(radar_assets);

        let mut guard = self.tracking.lock().unwrap_or_else(|e| e.into_inner());
        *guard = Some(MobileTrackingState {
            locator,
            maps_db,
            state_machine,
            minimap_tracker,
            global_relocator,
            radar,
            last_pose: None,
            last_full_step_ms: 0,
            last_web_pos_ms: 0,
            scratch_bgr: Vec::new(),
        });
        Ok(())
    }

    pub fn configure_screen(&self, w: u32, h: u32, inset_left: i32, inset_right: i32) -> String {
        let profile = UiLayoutProfile::MobileTouch {
            safe_inset_left_px: inset_left.max(0),
            safe_inset_right_px: inset_right.max(0),
        };
        let Ok(layout) = compute_ui_layout_for_profile(w, h, profile) else {
            return json!({ "ok": false, "error": "invalid screen dimensions" }).to_string();
        };
        let (crop_w, crop_h) = compute_tracker_hud_crop(&layout);
        let crop_rect = RectI32 {
            x: 0,
            y: 0,
            width: crop_w.max(1),
            height: crop_h.max(1),
        };
        if let Ok(mut s) = self.screen.lock() {
            s.profile = profile;
            s.width = w;
            s.height = h;
            s.crop_rect = crop_rect;
        }
        if let Ok(mut guard) = self.tracking.lock()
            && let Some(state) = guard.as_mut()
        {
            state.minimap_tracker.set_layout_profile(Some(profile));
        }
        json!({
            "ok": true,
            "crop_x": crop_rect.x,
            "crop_y": crop_rect.y,
            "crop_w": crop_rect.width,
            "crop_h": crop_rect.height,
            "minimap_rect": {
                "x": layout.minimap_rect.x,
                "y": layout.minimap_rect.y,
                "w": layout.minimap_rect.width,
                "h": layout.minimap_rect.height,
            }
        })
        .to_string()
    }

    pub fn set_active(&self, active: bool) {
        self.active.store(active, Ordering::Release);
    }

    pub fn set_auto_sync(&self, enabled: bool) {
        self.auto_sync.store(enabled, Ordering::Release);
    }

    pub fn set_radar_enabled(&self, enabled: bool) {
        self.radar_enabled.store(enabled, Ordering::Release);
    }

    fn push_web_event(&self, event: Value) {
        let mut q = self.web_events.lock().unwrap_or_else(|e| e.into_inner());
        if q.len() >= MAX_WEB_EVENTS {
            q.pop_front();
        }
        q.push_back(event);
    }

    pub fn drain_web_events(&self) -> String {
        let mut q = self.web_events.lock().unwrap_or_else(|e| e.into_inner());
        let events: Vec<Value> = q.drain(..).collect();
        serde_json::to_string(&events).unwrap_or_else(|_| "[]".to_owned())
    }

    pub fn push_minimap_rgba(
        &self,
        rgba: &[u8],
        crop_w: u32,
        crop_h: u32,
        full_w: u32,
        full_h: u32,
        ts_ms: i64,
    ) -> String {
        if !self.active.load(Ordering::Acquire) {
            return json!({
                "ok": true,
                "active": false,
                "datasets_ready": self.has_datasets(),
                "locked": false,
            })
            .to_string();
        }

        let mut guard = self.tracking.lock().unwrap_or_else(|e| e.into_inner());
        let Some(state) = guard.as_mut() else {
            return json!({
                "ok": false,
                "datasets_ready": false,
                "locked": false,
                "error": "datasets_missing",
            })
            .to_string();
        };

        let Some(bgr_slice) = rgba_to_bgr_inplace(rgba, crop_w, crop_h, &mut state.scratch_bgr)
        else {
            return json!({ "ok": false, "error": "invalid_rgba_buffer" }).to_string();
        };
        let frame_view = gh_core::frame::FrameView {
            width: crop_w,
            height: crop_h,
            stride: (crop_w as usize) * 3,
            format: PixelFormat::Bgr8,
            data: bgr_slice,
        };
        let now_s = (ts_ms as f64) / 1000.0;
        let run_full = (ts_ms - state.last_full_step_ms) >= MOBILE_FULL_STEP_MIN_MS
            || !matches!(
                state.last_pose.as_ref().map(|p| p.state),
                Some(TrackerState::Tracking)
            );

        let pose_opt = if run_full {
            state.last_full_step_ms = ts_ms;
            state
                .minimap_tracker
                .step_from_hud(Some(frame_view), full_w, full_h, Some(now_s), false, None)
                .ok()
        } else {
            state
                .minimap_tracker
                .step_headings_only(Some(frame_view), Some(now_s))
        };

        let Some(pose) = pose_opt else {
            return self.snapshot_json(state.last_pose.as_ref(), state.global_relocator.is_ready(), full_w, full_h);
        };
        state.last_pose = Some(pose.clone());

        let locked = pose.state == TrackerState::Tracking
            && pose.world_x.is_some()
            && pose.world_y.is_some();
        if locked
            && let (Some(wx), Some(wy), Some(map_id)) = (pose.world_x, pose.world_y, pose.map_id)
        {
            let floor_str = pose.floor_id.map(|f| f.to_string());
            let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
            let heading = pose.camera_heading.or(pose.body_heading).or(pose.view_heading);
            let g = nav.compute_guidance(
                wy,
                wx,
                heading,
                map_id,
                floor_str.as_deref(),
                pose.is_underground,
                pose.state.as_str(),
                &pose.floor_name,
            );
            let target_hint = g.target.as_ref().map(|t| RadarTargetHint {
                id: t.id.clone(),
                lat: t.lat,
                lng: t.lng,
                is_locked: nav.user_locked_id() == Some(t.id.as_str()),
                is_underground: t.is_underground,
                floor_id: t.floor_id.clone(),
                is_route_stop: g.is_route_mode,
                accent: None,
            });
            let excluded = Arc::new(nav.excluded_ids());
            drop(nav);

            let (pins_map_id, pins) = self.radar_pins.lock().unwrap_or_else(|e| e.into_inner()).clone();
            let radar_pins = if pins_map_id == map_id {
                pins
            } else {
                Arc::new(Vec::new())
            };
            let scene = RadarScene {
                game_rect: RectI32 {
                    x: 0,
                    y: 0,
                    width: full_w as i32,
                    height: full_h as i32,
                },
                map_id,
                world_x: wx,
                world_y: wy,
                vx: 0.0,
                vy: 0.0,
                body_heading: pose.body_heading,
                camera_heading: pose.camera_heading,
                is_underground: pose.is_underground,
                group_id: state
                    .maps_db
                    .floor_overlays_for_map(map_id)
                    .into_iter()
                    .find(|r| pose.floor_id == Some(r.floor_id))
                    .map(|r| r.group_id),
                floor_id: pose.floor_id,
                floor_short: pose.floor_name.clone(),
                pins: radar_pins,
                excluded_ids: excluded,
                target: target_hint,
                route_anchor: None,
                route_legs: Arc::new(Vec::new()),
                capture_visible: false,
                edit_hint: String::new(),
            };
            *self.last_scene.lock().unwrap_or_else(|e| e.into_inner()) = Some(scene);

            if (ts_ms - state.last_web_pos_ms) >= 120 {
                state.last_web_pos_ms = ts_ms;
                self.push_web_event(json!({
                    "kind": "SERVER_EVENT",
                    "data": {
                        "type": "MINIMAP_POSITION",
                        "source": "minimap",
                        "has_world_coords": true,
                        "map_id": map_id,
                        "world_x": wx,
                        "world_y": wy,
                        "lat": wy,
                        "lng": wx,
                        "heading": pose.body_heading.or(pose.camera_heading),
                        "camera_heading": pose.camera_heading,
                        "body_heading": pose.body_heading,
                        "view_heading": pose.view_heading,
                        "is_underground": pose.is_underground,
                        "floor_id": pose.floor_id,
                        "floor_short": pose.floor_name,
                        "floor_name": pose.floor_name,
                        "state": pose.state.as_str(),
                    }
                }));
            }
        }

        self.snapshot_json(Some(&pose), state.global_relocator.is_ready(), full_w, full_h)
    }

    pub fn push_full_frame_rgba(&self, rgba: &[u8], w: u32, h: u32, ts_ms: i64) -> String {
        if !self.active.load(Ordering::Acquire) || !self.auto_sync.load(Ordering::Acquire) {
            return json!({ "ok": true, "synced": false }).to_string();
        }
        let mut guard = self.tracking.lock().unwrap_or_else(|e| e.into_inner());
        let Some(state) = guard.as_mut() else {
            return json!({ "ok": false, "error": "datasets_missing" }).to_string();
        };
        let Some(bgr_buf) = rgba_to_bgr_into(rgba, w, h, &mut state.scratch_bgr) else {
            return json!({ "ok": false, "error": "invalid_rgba_buffer" }).to_string();
        };
        let step = state.state_machine.step_frame(Some(bgr_buf.as_view()));
        if !step.should_auto_sync {
            return json!({ "ok": true, "map_state": step.state.as_str(), "synced": false })
                .to_string();
        }
        let Some(loc) = state
            .locator
            .locate_player_frame(bgr_buf.as_view(), false, step.check.slider_res.as_ref())
        else {
            return json!({ "ok": true, "map_state": step.state.as_str(), "synced": false })
                .to_string();
        };
        if !loc.detected || !loc.has_world_coords {
            return json!({ "ok": true, "map_state": step.state.as_str(), "synced": false })
                .to_string();
        }
        if let (Some(map_id), Some(wx), Some(wy)) = (loc.map_id, loc.world_x, loc.world_y) {
            let floor_id = loc.floor_id;
            let _ = state.minimap_tracker.set_map_m_anchor(
                map_id,
                wx,
                wy,
                loc.is_underground,
                floor_id,
                &loc.floor_name,
                Some((ts_ms as f64) / 1000.0),
            );
            self.push_web_event(json!({
                "kind": "SERVER_EVENT",
                "data": {
                    "type": "SYNC_POSITION_ONLY",
                    "detected": true,
                    "has_world_coords": true,
                    "map_id": map_id,
                    "world_x": wx,
                    "world_y": wy,
                    "lat": loc.lat.unwrap_or(wy),
                    "lng": loc.lng.unwrap_or(wx),
                    "heading": loc.heading,
                    "is_underground": loc.is_underground,
                    "floor_id": floor_id,
                    "floor_name": loc.floor_name,
                    "floor_short": loc.floor_short,
                }
            }));
            return json!({
                "ok": true,
                "synced": true,
                "map_id": map_id,
                "world_x": wx,
                "world_y": wy,
                "is_underground": loc.is_underground,
                "floor_name": loc.floor_name,
            })
            .to_string();
        }
        json!({ "ok": true, "synced": false }).to_string()
    }

    pub fn render_radar_rgba(&self, w: u32, h: u32, zoom: f64, out_rgba: &mut [u8]) -> bool {
        let expected = match (w as usize).checked_mul(h as usize).and_then(|n| n.checked_mul(4)) {
            Some(n) if n > 0 => n,
            _ => return false,
        };
        if out_rgba.len() < expected {
            return false;
        }
        let scene_opt = self.last_scene.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let Some(scene) = scene_opt else {
            return false;
        };
        let mut guard = self.tracking.lock().unwrap_or_else(|e| e.into_inner());
        let Some(state) = guard.as_mut() else {
            return false;
        };
        let z = zoom.clamp(RADAR_ZOOM_MIN, RADAR_ZOOM_MAX);
        let Some((rw, rh, bytes)) = state.radar.render_scene_rgba(&scene, w, h, z, false) else {
            return false;
        };
        if rw != w || rh != h || bytes.len() < expected {
            return false;
        }
        out_rgba[..expected].copy_from_slice(&bytes[..expected]);
        true
    }

    pub fn dispatch_action(&self, action: &str) -> String {
        let act = action.trim();
        if let Some(lang) = act.strip_prefix("set_language:") {
            let norm = set_language(Some(lang), None);
            *self.lang.lock().unwrap_or_else(|e| e.into_inner()) = norm.clone();
            return json!({ "ok": true, "lang": norm }).to_string();
        }
        match act {
            "nav_mark" => {
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                let Some(pin) = nav.mark_collected(None).cloned() else {
                    return json!({ "ok": false, "error": "no_target" }).to_string();
                };
                drop(nav);
                let ev = json!({
                    "kind": "SERVER_EVENT",
                    "data": {
                        "type": "NAV_MARK_PIN",
                        "action": "mark",
                        "pin_id": pin.id,
                        "lat": pin.lat,
                        "lng": pin.lng,
                        "map_id": pin.map_id,
                        "floor_id": pin.floor_id,
                        "is_underground": pin.is_underground,
                        "is_route_stop": pin.stop_kind.is_some(),
                        "name": pin.name,
                    }
                });
                if self.webview_attached.load(Ordering::Acquire) {
                    self.push_web_event(ev);
                } else {
                    self.pending_marks
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .push(ev);
                }
                json!({ "ok": true, "pin_id": pin.id, "name": pin.name }).to_string()
            }
            "nav_undo" => {
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                let Some(pin) = nav.undo().cloned() else {
                    return json!({ "ok": false, "error": "nothing_to_undo" }).to_string();
                };
                drop(nav);
                self.push_web_event(json!({
                    "kind": "SERVER_EVENT",
                    "data": {
                        "type": "NAV_MARK_PIN",
                        "action": "unmark",
                        "pin_id": pin.id,
                        "lat": pin.lat,
                        "lng": pin.lng,
                        "map_id": pin.map_id,
                        "floor_id": pin.floor_id,
                        "is_underground": pin.is_underground,
                        "is_route_stop": pin.stop_kind.is_some(),
                        "name": pin.name,
                    }
                }));
                json!({ "ok": true, "pin_id": pin.id }).to_string()
            }
            "nav_next" => {
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                let pin = nav.lock_or_cycle_target();
                let ev = json!({
                    "kind": "SERVER_EVENT",
                    "data": {
                        "type": "TARGET_LOCK_UPDATED",
                        "locked_target": pin.as_ref().map(|p| p.to_wire_json()),
                    }
                });
                drop(nav);
                self.push_web_event(ev);
                json!({ "ok": pin.is_some(), "pin_id": pin.map(|p| p.id) }).to_string()
            }
            "nav_unlock" => {
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                let cleared = nav.clear_target_lock();
                drop(nav);
                self.push_web_event(json!({
                    "kind": "SERVER_EVENT",
                    "data": {
                        "type": "TARGET_LOCK_UPDATED",
                        "locked_target": Value::Null,
                    }
                }));
                json!({ "ok": true, "cleared": cleared }).to_string()
            }
            "radar_toggle" => {
                let next = !self.radar_enabled.load(Ordering::Acquire);
                self.radar_enabled.store(next, Ordering::Release);
                json!({ "ok": true, "radar_enabled": next }).to_string()
            }
            "route_prev" | "route_next" => {
                let delta = if act == "route_next" { 1 } else { -1 };
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                match nav.step_route_section(delta) {
                    RouteSectionStepResult::Switched {
                        section_index,
                        section_name,
                        ..
                    } => json!({
                        "ok": true,
                        "section_index": section_index,
                        "section_name": section_name,
                    })
                    .to_string(),
                    RouteSectionStepResult::SingleSection {
                        section_index,
                        section_name,
                    } => json!({
                        "ok": false,
                        "section_index": section_index,
                        "section_name": section_name,
                        "error": "single_section",
                    })
                    .to_string(),
                    RouteSectionStepResult::NoRoute => {
                        json!({ "ok": false, "error": "no_route" }).to_string()
                    }
                }
            }
            _ => json!({ "ok": false, "error": format!("unknown_action:{act}") }).to_string(),
        }
    }

    pub fn handle_web_request(&self, method: &str, path: &str, body_json: &str) -> String {
        let norm_method = method.trim().to_ascii_uppercase();
        let clean_path = path.trim();
        let allowed = match clean_path {
            "/status" => norm_method == "GET",
            "/route" => norm_method == "GET" || norm_method == "POST",
            "/action_feedback"
            | "/tab_visibility"
            | "/report_state"
            | "/nearby_pins"
            | "/lan_pins"
            | "/nav_command"
            | "/plan_tsp_route"
            | "/calibrate_provider" => norm_method == "POST",
            _ => false,
        };
        if !allowed {
            return json!({
                "ok": false,
                "status": 403,
                "data": Value::Null,
                "error": "Forbidden API route from web tab",
            })
            .to_string();
        }

        let body: Value = if body_json.trim().is_empty() {
            Value::Null
        } else {
            serde_json::from_str(body_json).unwrap_or(Value::Null)
        };

        let data = match clean_path {
            "/status" => {
                let lang = self.lang.lock().unwrap_or_else(|e| e.into_inner()).clone();
                let (locked_target, active_target) = {
                    let nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                    (
                        nav.locked_target_pin().map(NavPin::to_wire_json),
                        nav.current_target_peek().map(NavPin::to_wire_json),
                    )
                };
                let auto_sync = self.auto_sync.load(Ordering::Acquire);
                json!({
                    "ok": true,
                    "version": gh_core::APP_VERSION,
                    "script_version": gh_core::SCRIPT_VERSION,
                    "engine_active": self.active.load(Ordering::Acquire),
                    "auto_sync": auto_sync,
                    "auto_sync_m": auto_sync,
                    "minimap_tracking": true,
                    "radar_enabled": self.radar_enabled.load(Ordering::Acquire),
                    "language": lang,
                    "datasets_ready": self.has_datasets(),
                    "locked_target": locked_target,
                    "active_target": active_target,
                })
            }
            "/tab_visibility" => {
                let visible = body.get("visible").and_then(Value::as_bool).unwrap_or(true);
                self.webview_attached.store(visible, Ordering::Release);
                if visible {
                    let flushed: Vec<Value> = self
                        .pending_marks
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .drain(..)
                        .collect();
                    for ev in flushed {
                        self.push_web_event(ev);
                    }
                }
                json!({ "ok": true, "visible": visible })
            }
            "/nearby_pins" => {
                let pins_raw = body.get("pins").and_then(Value::as_array);
                let mut parsed = Vec::new();
                if let Some(arr) = pins_raw {
                    for item in arr {
                        if let Some(pin) = NavPin::from_value(item) {
                            parsed.push(pin);
                        }
                    }
                }
                let count = parsed.len();
                let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                nav.set_pins(parsed, false, None);
                json!({ "ok": true, "count": count })
            }
            "/lan_pins" => {
                let (map_id, parsed) = parse_radar_pins_payload(&body);
                let count = parsed.len();
                *self.radar_pins.lock().unwrap_or_else(|e| e.into_inner()) =
                    (map_id, Arc::new(parsed));
                json!({ "ok": true, "map_id": map_id, "count": count })
            }
            "/nav_command" => {
                let sub = body
                    .get("action")
                    .or_else(|| body.get("command"))
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim()
                    .to_ascii_lowercase();
                match sub.as_str() {
                    "unlock" | "unlock_target" | "clear_target_lock" => {
                        let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                        nav.clear_target_lock();
                        json!({ "ok": true })
                    }
                    "lock" | "lock_target" | "lock_target_pin" => {
                        if let Some(pin_val) = body.get("pin")
                            && let Some(pin) = NavPin::from_value(pin_val)
                        {
                            let mut nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                            let locked = nav.lock_target_pin(pin);
                            json!({ "ok": true, "pin_id": locked.id })
                        } else {
                            json!({ "ok": false, "error": "missing_pin" })
                        }
                    }
                    _ => json!({ "ok": true }),
                }
            }
            "/calibrate_provider" => {
                json!({ "ok": false, "error": "unsupported_on_mobile" })
            }
            "/route" => {
                let nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
                nav.route_status_json()
            }
            _ => json!({ "ok": true }),
        };

        json!({
            "ok": true,
            "status": 200,
            "data": data,
            "error": Value::Null,
        })
        .to_string()
    }

    pub fn get_lan_companion_html(&self) -> &'static str {
        LAN_COMPANION_UI_HTML
    }

    fn snapshot_json(
        &self,
        pose: Option<&MinimapPose>,
        relocator_ready: bool,
        full_w: u32,
        full_h: u32,
    ) -> String {
        let nav = self.nav.lock().unwrap_or_else(|e| e.into_inner());
        let g = nav.last_guidance();
        let locked = pose.is_some_and(|p| p.state == TrackerState::Tracking);
        let lang = self.lang.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let _ = (full_w, full_h);

        json!({
            "ok": true,
            "active": self.active.load(Ordering::Acquire),
            "datasets_ready": self.has_datasets(),
            "relocator_ready": relocator_ready,
            "radar_enabled": self.radar_enabled.load(Ordering::Acquire),
            "lang": lang,
            "locked": locked,
            "state": pose.map(|p| p.state.as_str()).unwrap_or("LOST"),
            "map_id": pose.and_then(|p| p.map_id),
            "world_x": pose.and_then(|p| p.world_x),
            "world_y": pose.and_then(|p| p.world_y),
            "heading": pose.and_then(|p| p.body_heading.or(p.camera_heading)),
            "camera_heading": pose.and_then(|p| p.camera_heading),
            "is_underground": pose.is_some_and(|p| p.is_underground),
            "floor_id": pose.and_then(|p| p.floor_id),
            "floor_name": pose.map(|p| p.floor_name.as_str()).unwrap_or(""),
            "target_id": g.and_then(|gg| gg.target.as_ref().map(|t| t.id.as_str())),
            "target_name": g.and_then(|gg| gg.target.as_ref().map(|t| t.name.as_str())).unwrap_or(""),
            "target_dist_m": g.and_then(|gg| gg.target_distance_m),
            "target_delta_deg": g.and_then(|gg| gg.delta_deg),
            "target_floor_mismatch": g.is_some_and(|gg| gg.floor_mismatch),
            "guide_text": g.and_then(|gg| gg.target.as_ref().map(|t| t.description.as_str())).unwrap_or(""),
            "route_step": g.and_then(|gg| gg.route_step),
            "route_total": g.and_then(|gg| gg.route_total),
        })
        .to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn make_temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!("gh_mobile_test_{tag}_{nanos}"));
        std::fs::create_dir_all(&dir).expect("temp dir");
        dir
    }

    #[test]
    fn mobile_engine_web_bridge_allowlist_and_pending_marks_roundtrip() {
        let base = make_temp_dir("bridge");
        let engine = MobileEngine::new(base.join("files"), base.join("cache"), "vi")
            .expect("mobile engine init");
        assert!(gh_core::atomic_io::ensure_no_reparse_in_path(&engine.paths().data_dir).is_ok());

        // Configure Mi Pad 6 Pro screen
        let cfg: Value =
            serde_json::from_str(&engine.configure_screen(2880, 1800, 0, 0)).expect("cfg json");
        assert_eq!(cfg["ok"], true);
        assert!(cfg["crop_w"].as_i64().unwrap_or(0) > 100);

        // Forbidden route rejected with 403
        let forb: Value =
            serde_json::from_str(&engine.handle_web_request("POST", "/shutdown", "{}"))
                .expect("forb json");
        assert_eq!(forb["status"], 403);

        // Allowed status route
        let st: Value =
            serde_json::from_str(&engine.handle_web_request("GET", "/status", "")).expect("status");
        assert_eq!(st["status"], 200);
        assert_eq!(st["data"]["language"], "vi");

        // Seed nearby pins + trigger nav_mark while WebView is detached -> queued in pending_marks
        let pins_body = json!({
            "pins": [{
                "id": "12345",
                "name": "Anemoculus",
                "lat": 100.0,
                "lng": 200.0,
                "map_id": 2,
                "is_underground": false
            }]
        });
        let np: Value = serde_json::from_str(
            &engine.handle_web_request("POST", "/nearby_pins", &pins_body.to_string()),
        )
        .expect("nearby pins");
        assert_eq!(np["data"]["count"], 1);

        let mk: Value = serde_json::from_str(&engine.dispatch_action("nav_mark")).expect("mark");
        assert_eq!(mk["ok"], true);
        assert_eq!(mk["pin_id"], "12345");
        assert_eq!(engine.drain_web_events(), "[]");

        // Attaching WebView flushes queued mark event in page_main.js wire format
        let _ = engine.handle_web_request("POST", "/tab_visibility", r#"{"visible":true}"#);
        let events: Value = serde_json::from_str(&engine.drain_web_events()).expect("events");
        let arr = events.as_array().expect("array");
        assert_eq!(arr.len(), 1);
        assert_eq!(arr[0]["kind"], "SERVER_EVENT");
        assert_eq!(arr[0]["data"]["type"], "NAV_MARK_PIN");
        assert_eq!(arr[0]["data"]["action"], "mark");
        assert_eq!(arr[0]["data"]["pin_id"], "12345");
        assert_eq!(arr[0]["data"]["lat"], 100.0);
        assert_eq!(arr[0]["data"]["lng"], 200.0);

        // Undo emits NAV_MARK_PIN unmark
        let un: Value = serde_json::from_str(&engine.dispatch_action("nav_undo")).expect("undo");
        assert_eq!(un["ok"], true);
        let events: Value = serde_json::from_str(&engine.drain_web_events()).expect("undo events");
        assert_eq!(events[0]["data"]["type"], "NAV_MARK_PIN");
        assert_eq!(events[0]["data"]["action"], "unmark");
        assert_eq!(events[0]["data"]["pin_id"], "12345");

        // nav_next & nav_unlock emit TARGET_LOCK_UPDATED with locked_target
        let _ = engine.dispatch_action("nav_next");
        let events: Value = serde_json::from_str(&engine.drain_web_events()).expect("lock events");
        assert_eq!(events[0]["data"]["type"], "TARGET_LOCK_UPDATED");
        assert!(events[0]["data"].get("locked_target").is_some());
        let _ = engine.dispatch_action("nav_unlock");
        let events: Value = serde_json::from_str(&engine.drain_web_events()).expect("unlock events");
        assert_eq!(events[0]["data"]["type"], "TARGET_LOCK_UPDATED");
        assert!(events[0]["data"]["locked_target"].is_null());

        // /nav_command accepts lowercase lock_target / unlock_target
        let lock_body = json!({
            "action": "lock_target",
            "pin": {
                "id": "12345",
                "name": "Anemoculus",
                "lat": 100.0,
                "lng": 200.0,
                "map_id": 2
            }
        });
        let lk: Value = serde_json::from_str(
            &engine.handle_web_request("POST", "/nav_command", &lock_body.to_string()),
        )
        .expect("lock_target");
        assert_eq!(lk["data"]["ok"], true);
        let st2: Value =
            serde_json::from_str(&engine.handle_web_request("GET", "/status", "")).expect("status2");
        assert_eq!(st2["data"]["script_version"], gh_core::SCRIPT_VERSION);
        assert_eq!(st2["data"]["locked_target"]["id"], "12345");
        let ul: Value = serde_json::from_str(
            &engine.handle_web_request("POST", "/nav_command", r#"{"action":"unlock_target"}"#),
        )
        .expect("unlock_target");
        assert_eq!(ul["data"]["ok"], true);

        // Embedded Low-RAM LAN UI is exposed
        assert!(engine.get_lan_companion_html().contains("<!DOCTYPE html>"));

        let _ = std::fs::remove_dir_all(&base);
    }
}
