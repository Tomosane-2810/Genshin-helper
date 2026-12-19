package com.genshinhelper.mobile

import android.content.Context
import java.nio.ByteBuffer

object NativeBridge {
    init {
        System.loadLibrary("gh_mobile")
    }

    @JvmStatic external fun nativeCreate(filesDir: String, cacheDir: String, lang: String): Long
    @JvmStatic external fun nativeDestroy(handle: Long)
    @JvmStatic external fun nativeHasDatasets(handle: Long): Boolean
    @JvmStatic external fun nativeHydrateDatasets(handle: Long): String
    @JvmStatic external fun nativeConfigureScreen(handle: Long, w: Int, h: Int, insetL: Int, insetR: Int): String
    @JvmStatic external fun nativeSetActive(handle: Long, active: Boolean)
    @JvmStatic external fun nativeSetAutoSync(handle: Long, enabled: Boolean)
    @JvmStatic external fun nativePushMinimapRgba(
        handle: Long,
        directBuf: ByteBuffer,
        cropW: Int,
        cropH: Int,
        fullW: Int,
        fullH: Int,
        tsMs: Long
    ): String
    @JvmStatic external fun nativePushFullFrameRgba(
        handle: Long,
        directBuf: ByteBuffer,
        w: Int,
        h: Int,
        tsMs: Long
    ): String
    @JvmStatic external fun nativeRenderRadarRgba(
        handle: Long,
        w: Int,
        h: Int,
        zoom: Double,
        outDirectBuf: ByteBuffer
    ): Boolean
    @JvmStatic external fun nativeDispatchAction(handle: Long, action: String): String
    @JvmStatic external fun nativeDrainWebEvents(handle: Long): String
    @JvmStatic external fun nativeHandleWebRequest(
        handle: Long,
        method: String,
        path: String,
        bodyJson: String
    ): String
    @JvmStatic external fun nativeGetLanCompanionHtml(handle: Long): String
}

object EngineHolder {
    private val lock = Any()
    @Volatile private var handle: Long = 0L

    fun ensure(context: Context): Long {
        val current = handle
        if (current != 0L) return current
        synchronized(lock) {
            if (handle == 0L) {
                val app = context.applicationContext
                val prefs = app.getSharedPreferences("gh_prefs", Context.MODE_PRIVATE)
                val lang = prefs.getString("lang", "vi") ?: "vi"
                handle = NativeBridge.nativeCreate(
                    app.filesDir.absolutePath,
                    app.cacheDir.absolutePath,
                    lang
                )
            }
            return handle
        }
    }

    fun hasDatasets(context: Context): Boolean = NativeBridge.nativeHasDatasets(ensure(context))

    fun hydrateDatasets(context: Context): String = NativeBridge.nativeHydrateDatasets(ensure(context))

    fun configureScreen(context: Context, w: Int, h: Int, insetL: Int, insetR: Int): String =
        NativeBridge.nativeConfigureScreen(ensure(context), w, h, insetL, insetR)

    fun setActive(context: Context, active: Boolean) {
        NativeBridge.nativeSetActive(ensure(context), active)
    }

    fun setAutoSync(context: Context, enabled: Boolean) {
        NativeBridge.nativeSetAutoSync(ensure(context), enabled)
    }

    fun pushMinimapRgba(
        context: Context,
        buf: ByteBuffer,
        cropW: Int,
        cropH: Int,
        fullW: Int,
        fullH: Int,
        tsMs: Long
    ): String = NativeBridge.nativePushMinimapRgba(ensure(context), buf, cropW, cropH, fullW, fullH, tsMs)

    fun pushFullFrameRgba(
        context: Context,
        buf: ByteBuffer,
        w: Int,
        h: Int,
        tsMs: Long
    ): String = NativeBridge.nativePushFullFrameRgba(ensure(context), buf, w, h, tsMs)

    fun renderRadarRgba(context: Context, w: Int, h: Int, zoom: Double, outBuf: ByteBuffer): Boolean =
        NativeBridge.nativeRenderRadarRgba(ensure(context), w, h, zoom, outBuf)

    fun dispatchAction(context: Context, action: String): String =
        NativeBridge.nativeDispatchAction(ensure(context), action)

    fun drainWebEvents(context: Context): String =
        NativeBridge.nativeDrainWebEvents(ensure(context))

    fun handleWebRequest(context: Context, method: String, path: String, bodyJson: String): String =
        NativeBridge.nativeHandleWebRequest(ensure(context), method, path, bodyJson)

    fun getLanCompanionHtml(context: Context): String =
        NativeBridge.nativeGetLanCompanionHtml(ensure(context))
}
