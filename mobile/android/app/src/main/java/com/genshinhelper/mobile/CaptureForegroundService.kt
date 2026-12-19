package com.genshinhelper.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONObject
import java.nio.ByteBuffer

class CaptureForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.genshinhelper.mobile.START_CAPTURE"
        const val ACTION_STOP = "com.genshinhelper.mobile.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "gh_capture_channel"
        private const val NOTIF_ID = 4101

        @Volatile var isRunning: Boolean = false
        @Volatile var lastSnapshotJson: String = "{}"
        var webMapCallback: ((String) -> Unit)? = null
        var statusCallback: ((String) -> Unit)? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: FloatingOverlayController? = null

    private var dispW = 1920
    private var dispH = 1080
    private var dispDpi = 320
    private var cropW = 420
    private var cropH = 300
    private var minimapBuf: ByteBuffer? = null
    private var fullScaledBuf: ByteBuffer? = null
    private var radarBuf: ByteBuffer? = null
    private var radarBitmap: Bitmap? = null
    private var minimapRowBuf: ByteArray? = null
    private var fullRowBuf: ByteArray? = null
    private var downscaledRowBuf: ByteArray? = null

    private var lastFrameMs = 0L
    private var lastFullMs = 0L
    @Volatile private var screenOn = true

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_SCREEN_ON -> screenOn = true
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenReceiver, filter)
        overlay = FloatingOverlayController(this) { action ->
            val res = EngineHolder.dispatchAction(this, action)
            val events = EngineHolder.drainWebEvents(this)
            if (events != "[]") {
                webMapCallback?.invoke(events)
            }
            statusCallback?.invoke(res)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundCompat()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                beginProjection(resultCode, data)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val stopIntent = Intent(this, CaptureForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Genshin Helper Active")
            .setContentText("Passive CV minimap tracking")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Genshin Helper Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun readDisplayAndCutout() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var insetL = 0
        var insetR = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            dispW = bounds.width().coerceAtLeast(1)
            dispH = bounds.height().coerceAtLeast(1)
            dispDpi = resources.configuration.densityDpi
            val cutout = metrics.windowInsets.displayCutout
            if (cutout != null) {
                insetL = cutout.safeInsetLeft
                insetR = cutout.safeInsetRight
            }
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dispW = dm.widthPixels.coerceAtLeast(1)
            dispH = dm.heightPixels.coerceAtLeast(1)
            dispDpi = dm.densityDpi
        }
        val cfgRaw = EngineHolder.configureScreen(this, dispW, dispH, insetL, insetR)
        val cfg = try { JSONObject(cfgRaw) } catch (_: Throwable) { JSONObject() }
        cropW = cfg.optInt("crop_w", 420).coerceIn(64, dispW)
        cropH = cfg.optInt("crop_h", 300).coerceIn(64, dispH)
    }

    private fun beginProjection(resultCode: Int, data: Intent) {
        stopCapture()
        readDisplayAndCutout()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        mediaProjection = mp

        val thread = HandlerThread("GH_CaptureThread").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        // Android 14+ requires registering a MediaProjection.Callback before createVirtualDisplay.
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    stopCapture()
                    stopSelf()
                }
            }
        }, handler)

        val ir = createImageReader(handler)
        imageReader = ir

        virtualDisplay = mp.createVirtualDisplay(
            "GenshinHelperCapture",
            dispW,
            dispH,
            dispDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface,
            null,
            handler
        )

        EngineHolder.setActive(this, true)
        isRunning = true
        mainHandler.post {
            overlay?.showHud()
        }
    }

    private fun createImageReader(handler: Handler): ImageReader {
        val ir = ImageReader.newInstance(dispW, dispH, PixelFormat.RGBA_8888, 2)
        ir.setOnImageAvailableListener({ reader ->
            val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            try {
                val nowMs = System.currentTimeMillis()
                val minInterval = if (screenOn) 66L else 500L
                if (nowMs - lastFrameMs < minInterval) return@setOnImageAvailableListener
                lastFrameMs = nowMs

                val plane = img.planes[0]
                val srcBuf = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                if (pixelStride != 4) return@setOnImageAvailableListener
                val srcCap = srcBuf.capacity()

                // Copy ONLY top-left minimap ROI (saves ~95% memory bandwidth vs full frame).
                val cw = cropW.coerceAtMost(img.width)
                val ch = cropH.coerceAtMost(img.height)
                val rowBytes = cw * 4
                if (cw <= 0 || ch <= 0 || ((ch - 1) * rowStride + rowBytes) > srcCap) {
                    return@setOnImageAvailableListener
                }
                val need = cw * ch * 4
                val dst = minimapBuf?.takeIf { it.capacity() >= need }
                    ?: ByteBuffer.allocateDirect(need).also { minimapBuf = it }
                dst.clear()
                val rowTemp = minimapRowBuf?.takeIf { it.size >= rowBytes }
                    ?: ByteArray(rowBytes).also { minimapRowBuf = it }
                for (y in 0 until ch) {
                    srcBuf.position(y * rowStride)
                    srcBuf.get(rowTemp, 0, rowBytes)
                    dst.put(rowTemp, 0, rowBytes)
                }
                dst.flip()

                val snap = EngineHolder.pushMinimapRgba(this, dst, cw, ch, img.width, img.height, nowMs)
                lastSnapshotJson = snap

                // Full-frame M-Map auto-sync probe only while minimap isn't actively locked.
                val isLocked = snap.contains("\"locked\":true")
                if (screenOn && !isLocked && (nowMs - lastFullMs) >= 800L) {
                    lastFullMs = nowMs
                    val fullRowBytes = img.width * 4
                    if (((img.height - 1) * rowStride + fullRowBytes) <= srcCap) {
                        val fullRow = fullRowBuf?.takeIf { it.size >= fullRowBytes }
                            ?: ByteArray(fullRowBytes).also { fullRowBuf = it }
                        if (img.height > 1440) {
                            val sw = (img.width / 2).coerceAtLeast(1)
                            val sh = (img.height / 2).coerceAtLeast(1)
                            val outRowBytes = sw * 4
                            val fNeed = outRowBytes * sh
                            val fDst = fullScaledBuf?.takeIf { it.capacity() >= fNeed }
                                ?: ByteBuffer.allocateDirect(fNeed).also { fullScaledBuf = it }
                            val dsRow = downscaledRowBuf?.takeIf { it.size >= outRowBytes }
                                ?: ByteArray(outRowBytes).also { downscaledRowBuf = it }
                            fDst.clear()
                            for (sy in 0 until sh) {
                                srcBuf.position((sy * 2) * rowStride)
                                srcBuf.get(fullRow, 0, fullRowBytes)
                                for (sx in 0 until sw) {
                                    val sOff = sx * 8
                                    val dOff = sx * 4
                                    dsRow[dOff] = fullRow[sOff]
                                    dsRow[dOff + 1] = fullRow[sOff + 1]
                                    dsRow[dOff + 2] = fullRow[sOff + 2]
                                    dsRow[dOff + 3] = fullRow[sOff + 3]
                                }
                                fDst.put(dsRow, 0, outRowBytes)
                            }
                            fDst.flip()
                            EngineHolder.pushFullFrameRgba(this, fDst, sw, sh, nowMs)
                        } else {
                            val fNeed = img.width * img.height * 4
                            val fDst = fullScaledBuf?.takeIf { it.capacity() >= fNeed }
                                ?: ByteBuffer.allocateDirect(fNeed).also { fullScaledBuf = it }
                            fDst.clear()
                            for (y in 0 until img.height) {
                                srcBuf.position(y * rowStride)
                                srcBuf.get(fullRow, 0, fullRowBytes)
                                fDst.put(fullRow, 0, fullRowBytes)
                            }
                            fDst.flip()
                            EngineHolder.pushFullFrameRgba(this, fDst, img.width, img.height, nowMs)
                        }
                    }
                }

                // Render Radar on capture thread so UI thread never blocks on tracking mutex.
                var readyRadarBmp: Bitmap? = null
                val ov = overlay
                if (ov != null && ov.isRadarEnabled()) {
                    val (rw, rh) = ov.radarSizePx()
                    val rNeed = rw * rh * 4
                    if (rw > 0 && rh > 0) {
                        val rBuf = radarBuf?.takeIf { it.capacity() >= rNeed }
                            ?: ByteBuffer.allocateDirect(rNeed).also { radarBuf = it }
                        rBuf.clear()
                        if (EngineHolder.renderRadarRgba(this, rw, rh, ov.radarZoom(), rBuf)) {
                            val bmp = radarBitmap?.takeIf { !it.isRecycled && it.width == rw && it.height == rh }
                                ?: Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).also { radarBitmap = it }
                            rBuf.rewind()
                            bmp.copyPixelsFromBuffer(rBuf)
                            readyRadarBmp = bmp
                        }
                    }
                }

                val events = EngineHolder.drainWebEvents(this)
                mainHandler.post {
                    overlay?.updateSnapshot(snap)
                    if (readyRadarBmp != null) {
                        overlay?.updateRadarBitmap(readyRadarBmp)
                    }
                    statusCallback?.invoke(snap)
                    if (events != "[]") {
                        webMapCallback?.invoke(events)
                    }
                }
            } finally {
                img.close()
            }
        }, handler)
        return ir
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRunning || mediaProjection == null) return
        val handler = captureHandler ?: return
        val prevW = dispW
        val prevH = dispH
        readDisplayAndCutout()
        if (dispW == prevW && dispH == prevH) return
        handler.post {
            val vd = virtualDisplay ?: return@post
            val oldIr = imageReader
            val newIr = createImageReader(handler)
            imageReader = newIr
            vd.resize(dispW, dispH, dispDpi)
            vd.setSurface(newIr.surface)
            oldIr?.close()
        }
    }

    private fun stopCapture() {
        isRunning = false
        EngineHolder.setActive(this, false)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        radarBitmap?.recycle()
        radarBitmap = null
        radarBuf = null
        overlay?.hideAll()
    }

    override fun onDestroy() {
        stopCapture()
        try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        super.onDestroy()
    }
}
