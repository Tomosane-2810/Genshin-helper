//! Shared mobile engine (`MobileEngine`) and Android JNI bindings (`jni_bridge`).
//!
//! Reuses `gh-core`, `gh-cv`, `gh-net`, and headless `gh-hud` renderers directly
//! without duplicating CV, navigation, or HoYoLAB sync logic.

pub mod engine;

#[cfg(target_os = "android")]
mod jni_bridge;

pub use engine::MobileEngine;
