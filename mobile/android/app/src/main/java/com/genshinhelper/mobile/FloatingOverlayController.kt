package com.genshinhelper.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.abs

class FloatingOverlayController(
    private val context: Context,
    private val onAction: (String) -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var radarView: View? = null
    private var radarParams: WindowManager.LayoutParams? = null

    private var dotView: View? = null
    private var arrowView: TextView? = null
    private var titleView: TextView? = null
    private var distView: TextView? = null
    private var guideView: TextView? = null
    private var bodyRow: LinearLayout? = null
    private var expanded = true
    private var showGuide = false

    private var radarImage: ImageView? = null
    @Volatile private var radarZoom: Double = 0.8
    @Volatile private var radarEnabled = false

    private val radarPxW = dp(240)
    private val radarPxH = dp(200)

    fun isRadarEnabled(): Boolean = radarEnabled && radarImage != null

    fun radarSizePx(): Pair<Int, Int> = Pair(radarPxW, radarPxH)

    fun radarZoom(): Double = radarZoom

    fun updateRadarBitmap(bmp: Bitmap) {
        if (radarEnabled && !bmp.isRecycled) {
            radarImage?.setImageBitmap(bmp)
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        context.resources.displayMetrics
    ).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Int, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    fun canDrawOverlay(): Boolean = Settings.canDrawOverlays(context)

    @SuppressLint("ClickableViewAccessibility")
    fun showHud() {
        if (!canDrawOverlay() || hudView != null) return

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#E6151923", "#88D3BC8E", 12)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E0AB58"))
            }
        }
        dotView = dot
        header.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(6) })

        val arrow = TextView(context).apply {
            text = "▲"
            textSize = 13f
            setTextColor(Color.parseColor("#7EE8FF"))
            gravity = Gravity.CENTER
        }
        arrowView = arrow
        header.addView(arrow, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(5) })

        val title = TextView(context).apply {
            text = "Searching..."
            textSize = 12f
            setTextColor(Color.parseColor("#F2ECE0"))
            maxLines = 1
        }
        titleView = title
        header.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(6)
        })

        val dist = TextView(context).apply {
            text = "--m"
            textSize = 11f
            setTextColor(Color.parseColor("#D3BC8E"))
        }
        distView = dist
        header.addView(dist, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })

        val collapseBtn = makeMiniBtn("–") {
            expanded = !expanded
            bodyRow?.visibility = if (expanded) View.VISIBLE else View.GONE
            if (!expanded) guideView?.visibility = View.GONE
            (it as TextView).text = if (expanded) "–" else "+"
        }
        header.addView(collapseBtn)
        container.addView(header)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(makeMiniBtn("✓", "#2E52C4A0") { onAction("nav_mark") })
        row.addView(makeMiniBtn("↺") { onAction("nav_undo") })
        row.addView(makeMiniBtn("⌖") { onAction("nav_next") })
        row.addView(makeMiniBtn("?") {
            showGuide = !showGuide
            guideView?.visibility = if (showGuide && expanded) View.VISIBLE else View.GONE
        })
        row.addView(makeMiniBtn("R") {
            setRadarEnabled(!radarEnabled)
            onAction("radar_toggle")
        })
        bodyRow = row
        container.addView(row)

        val guide = TextView(context).apply {
            visibility = View.GONE
            textSize = 11f
            setTextColor(Color.parseColor("#CFC7B8"))
            maxWidth = dp(240)
            setPadding(dp(2), dp(5), dp(2), 0)
        }
        guideView = guide
        container.addView(guide)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Top-right keeps the pill off the top-left minimap & left M-Map zoom slider.
            gravity = Gravity.TOP or Gravity.END
            x = dp(16)
            y = dp(16)
        }
        attachDrag(container, params)
        wm.addView(container, params)
        hudView = container
        hudParams = params
    }

    private fun makeMiniBtn(label: String, bgHex: String = "#242A39", onClick: (View) -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor("#F2ECE0"))
            gravity = Gravity.CENTER
            background = roundedBg(bgHex, "#55D3BC8E", 7)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(4) }
            setOnClickListener(onClick)
        }
    }

    fun setRadarEnabled(enabled: Boolean) {
        radarEnabled = enabled
        if (enabled) {
            showRadar()
        } else {
            hideRadar()
        }
    }

    private fun showRadar() {
        if (!canDrawOverlay() || radarView != null) return

        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#DD151923", "#99D3BC8E", 12)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val iv = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
        }
        radarImage = iv
        wrap.addView(iv, LinearLayout.LayoutParams(radarPxW, radarPxH))

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(3), 0, 0)
        }
        controls.addView(makeMiniBtn("−") { radarZoom = (radarZoom - 0.25).coerceAtLeast(-0.5) })
        controls.addView(makeMiniBtn("+") { radarZoom = (radarZoom + 0.25).coerceAtMost(2.8) })
        controls.addView(makeMiniBtn("×") {
            setRadarEnabled(false)
            onAction("radar_toggle")
        })
        wrap.addView(controls)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = dp(18)
            y = dp(18)
        }
        attachDrag(wrap, params)
        wm.addView(wrap, params)
        radarView = wrap
        radarParams = params
    }

    private fun hideRadar() {
        radarView?.let {
            try { wm.removeView(it) } catch (_: Throwable) {}
        }
        radarView = null
        radarParams = null
        radarImage = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(view: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        dragging = true
                        val isBottomEnd = (params.gravity and Gravity.END) == Gravity.END
                        params.x = if (isBottomEnd) startX - dx else startX + dx
                        params.y = if ((params.gravity and Gravity.BOTTOM) == Gravity.BOTTOM) startY - dy else startY + dy
                        try { wm.updateViewLayout(view, params) } catch (_: Throwable) {}
                    }
                    dragging
                }
                else -> dragging
            }
        }
    }

    fun updateSnapshot(snapshotJson: String) {
        val j = try { JSONObject(snapshotJson) } catch (_: Throwable) { return }
        val locked = j.optBoolean("locked", false)
        val datasetsReady = j.optBoolean("datasets_ready", true)
        val targetName = j.optString("target_name", "")
        val floorName = j.optString("floor_name", "")
        val dist = if (j.isNull("target_dist_m")) null else j.optDouble("target_dist_m")
        val deltaDeg = if (j.isNull("target_delta_deg")) null else j.optDouble("target_delta_deg")
        val isUg = j.optBoolean("is_underground", false)
        val guideText = j.optString("guide_text", "")

        val dotColor = when {
            !datasetsReady -> "#EE827D"
            locked -> "#52C4A0"
            else -> "#E0AB58"
        }
        (dotView?.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))

        titleView?.text = when {
            !datasetsReady -> "Sync data first"
            targetName.isNotEmpty() -> if (isUg && floorName.isNotEmpty()) "$targetName · $floorName" else targetName
            locked -> if (isUg) "Tracking (UG)" else "Tracking"
            else -> j.optString("state", "Searching")
        }
        distView?.text = dist?.let { "${it.toInt()}m" } ?: "--m"
        arrowView?.rotation = deltaDeg?.toFloat() ?: 0f

        if (guideText.isNotEmpty()) {
            guideView?.text = guideText
            guideView?.visibility = if (showGuide && expanded) View.VISIBLE else View.GONE
        } else {
            guideView?.text = ""
        }
    }

    fun hideAll() {
        radarEnabled = false
        hideRadar()
        hudView?.let {
            try { wm.removeView(it) } catch (_: Throwable) {}
        }
        hudView = null
        hudParams = null
        dotView = null
        arrowView = null
        titleView = null
        distView = null
        guideView = null
        bodyRow = null
    }
}
