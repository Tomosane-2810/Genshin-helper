package com.genshinhelper.mobile

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webMap: WebMapController
    private lateinit var controlPane: ScrollView
    private lateinit var mapPane: FrameLayout
    private lateinit var tabControlBtn: TextView
    private lateinit var tabMapBtn: TextView

    private lateinit var statusTv: TextView
    private lateinit var datasetBtn: Button
    private lateinit var startStopBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var telemetryTv: TextView

    private var currentLang = "vi"

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, CaptureForegroundService::class.java).apply {
                action = CaptureForegroundService.ACTION_START
                putExtra(CaptureForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CaptureForegroundService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svc)
            refreshUi()
        } else {
            Toast.makeText(this, "Screen capture cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun cardBg(fillHex: String = "#1A1E28", strokeHex: String = "#3DD3BC8E", radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("gh_prefs", Context.MODE_PRIVATE)
        currentLang = prefs.getString("lang", "vi") ?: "vi"
        EngineHolder.ensure(this)
        webMap = WebMapController(this)

        CaptureForegroundService.webMapCallback = { eventsJson ->
            webMap.pushEvents(eventsJson)
        }
        CaptureForegroundService.statusCallback = { snap ->
            runOnUiThread { updateTelemetry(snap) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }

        setContentView(buildRootLayout())
        refreshUi()
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#151923"))
        }

        // Top header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1A1E28"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        header.addView(TextView(this).apply {
            text = "GENSHIN HELPER"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#D3BC8E"))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        header.addView(TextView(this).apply {
            text = "Android v1 (Passive CV)"
            textSize = 11f
            setTextColor(Color.parseColor("#B8AF9E"))
        })
        root.addView(header)

        // 2-Tab bar
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1A1E28"))
            setPadding(dp(10), 0, dp(10), dp(8))
        }
        tabControlBtn = makeTabButton("Control") { selectTab(false) }
        tabMapBtn = makeTabButton("Map") { selectTab(true) }
        tabs.addView(tabControlBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) })
        tabs.addView(tabMapBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        root.addView(tabs)

        // Content area
        val body = FrameLayout(this)
        controlPane = buildControlPane()
        mapPane = buildMapPane().apply { visibility = View.GONE }
        body.addView(controlPane, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        body.addView(mapPane, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        selectTab(false)
        return root
    }

    private fun makeTabButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun selectTab(showMap: Boolean) {
        controlPane.visibility = if (showMap) View.GONE else View.VISIBLE
        mapPane.visibility = if (showMap) View.VISIBLE else View.GONE
        tabControlBtn.background = cardBg(if (!showMap) "#242A39" else "#151923", if (!showMap) "#D3BC8E" else "#22D3BC8E", 8)
        tabControlBtn.setTextColor(Color.parseColor(if (!showMap) "#D3BC8E" else "#B8AF9E"))
        tabMapBtn.background = cardBg(if (showMap) "#242A39" else "#151923", if (showMap) "#D3BC8E" else "#22D3BC8E", 8)
        tabMapBtn.setTextColor(Color.parseColor(if (showMap) "#D3BC8E" else "#B8AF9E"))
        if (showMap) {
            webMap.createOrGetWebView(currentLang)
            webMap.notifyVisibility(true)
        } else {
            webMap.notifyVisibility(false)
        }
    }

    private fun buildControlPane(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }

        // Status card
        val statusCard = makeCard().apply {
            statusTv = TextView(this@MainActivity).apply {
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F2ECE0"))
            }
            addView(statusTv)
            telemetryTv = TextView(this@MainActivity).apply {
                text = "Waiting for tracking..."
                textSize = 12f
                setTextColor(Color.parseColor("#B8AF9E"))
                setPadding(0, dp(4), 0, 0)
            }
            addView(telemetryTv)
        }
        col.addView(statusCard)

        // Xiaomi / HyperOS hint banner
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true) ||
            Build.BRAND.equals("POCO", ignoreCase = true)
        ) {
            val hintCard = makeCard("#241F1A", "#88E0AB58").apply {
                addView(TextView(this@MainActivity).apply {
                    text = "HyperOS / MIUI Tip: Enable 'Display pop-up windows while running in the background' & set Battery to 'No restrictions' for Genshin Helper."
                    textSize = 12f
                    setTextColor(Color.parseColor("#F2DFBA"))
                })
                addView(makeActionButton("Open App Settings", "#33E0AB58") {
                    val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(i)
                })
            }
            col.addView(hintCard)
        }

        // Primary actions card
        val actionCard = makeCard().apply {
            overlayBtn = makeActionButton("1. Grant Floating Overlay Permission", "#242A39") {
                val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(i)
            }
            addView(overlayBtn)

            datasetBtn = makeActionButton("2. Download / Sync HoYoLAB Map Data", "#242A39") {
                syncDatasets()
            }
            addView(datasetBtn)

            startStopBtn = makeActionButton("3. Start Tracking", "#2E52C4A0") {
                if (CaptureForegroundService.isRunning) {
                    val stop = Intent(this@MainActivity, CaptureForegroundService::class.java).apply {
                        action = CaptureForegroundService.ACTION_STOP
                    }
                    startService(stop)
                    refreshUi()
                } else {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        Toast.makeText(this@MainActivity, "Grant Overlay permission first", Toast.LENGTH_SHORT).show()
                        return@makeActionButton
                    }
                    val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    projectionLauncher.launch(mpMgr.createScreenCaptureIntent())
                }
            }
            addView(startStopBtn)

            addView(makeActionButton("Open Genshin Impact", "#242A39") {
                val launch = listOf(
                    "com.miHoYo.GenshinImpact",
                    "com.miHoYo.GenshinImpact.vn",
                    "com.miHoYo.Yuanshen",
                    "com.miHoYo.ys.bilibili",
                    "com.miHoYo.ys.mi"
                ).firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
                if (launch != null) startActivity(launch)
                else Toast.makeText(this@MainActivity, "Genshin Impact not installed", Toast.LENGTH_SHORT).show()
            })
        }
        col.addView(actionCard)

        // Settings card
        val settingsCard = makeCard().apply {
            addView(Switch(this@MainActivity).apply {
                text = "Auto-sync on M-Map open"
                setTextColor(Color.parseColor("#F2ECE0"))
                isChecked = true
                setOnCheckedChangeListener { _, checked -> EngineHolder.setAutoSync(this@MainActivity, checked) }
            })

            val langs = arrayOf("vi", "en", "ja", "ru")
            val spinner = Spinner(this@MainActivity).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, arrayOf("Tiếng Việt (VI)", "English (EN)", "日本語 (JA)", "Русский (RU)"))
                setSelection(langs.indexOf(currentLang).coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        val next = langs[pos]
                        if (next != currentLang) {
                            currentLang = next
                            getSharedPreferences("gh_prefs", Context.MODE_PRIVATE).edit().putString("lang", next).apply()
                            EngineHolder.dispatchAction(this@MainActivity, "set_language:$next")
                        }
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            addView(TextView(this@MainActivity).apply {
                text = "Language"
                textSize = 12f
                setTextColor(Color.parseColor("#B8AF9E"))
                setPadding(0, dp(8), 0, dp(2))
            })
            addView(spinner)
        }
        col.addView(settingsCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildMapPane(): FrameLayout {
        val frame = FrameLayout(this)
        val wv = webMap.createOrGetWebView(currentLang)
        frame.addView(wv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val reloadBtn = TextView(this).apply {
            text = "↻"
            textSize = 18f
            setTextColor(Color.parseColor("#D3BC8E"))
            gravity = Gravity.CENTER
            background = cardBg("#DD1A1E28", "#88D3BC8E", 20)
            setOnClickListener { webMap.reload() }
        }
        frame.addView(reloadBtn, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(14)
            bottomMargin = dp(14)
        })
        return frame
    }

    private fun makeCard(fillHex: String = "#1A1E28", strokeHex: String = "#3DD3BC8E"): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(fillHex, strokeHex, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun makeActionButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F2ECE0"))
            background = cardBg(bgHex, "#66D3BC8E", 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    private fun syncDatasets() {
        datasetBtn.isEnabled = false
        datasetBtn.text = "Syncing HoYoLAB map data..."
        thread(name = "GH_DataSync") {
            val res = EngineHolder.hydrateDatasets(this)
            runOnUiThread {
                datasetBtn.isEnabled = true
                Toast.makeText(this, res, Toast.LENGTH_LONG).show()
                refreshUi()
            }
        }
    }

    private fun refreshUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        val dataOk = EngineHolder.hasDatasets(this)
        val running = CaptureForegroundService.isRunning

        statusTv.text = when {
            running -> "Status: TRACKING"
            dataOk -> "Status: READY (Standby)"
            else -> "Status: NEEDS MAP DATA"
        }
        statusTv.setTextColor(Color.parseColor(if (running) "#52C4A0" else if (dataOk) "#D3BC8E" else "#E0AB58"))
        overlayBtn.text = if (overlayOk) "1. Overlay Permission: GRANTED ✓" else "1. Grant Floating Overlay Permission"
        datasetBtn.text = if (dataOk) "2. HoYoLAB Map Data: READY (Re-sync)" else "2. Download / Sync HoYoLAB Map Data"
        startStopBtn.text = if (running) "Stop Tracking" else "3. Start Tracking"
        startStopBtn.background = cardBg(if (running) "#44EE827D" else "#2E52C4A0", "#88D3BC8E", 10)
    }

    private fun updateTelemetry(snapJson: String) {
        val j = try { JSONObject(snapJson) } catch (_: Throwable) { return }
        val state = j.optString("state", "LOST")
        val mapId = if (j.isNull("map_id")) "--" else j.optInt("map_id").toString()
        val wx = if (j.isNull("world_x")) "--" else String.format("%.1f", j.optDouble("world_x"))
        val wy = if (j.isNull("world_y")) "--" else String.format("%.1f", j.optDouble("world_y"))
        val ug = if (j.optBoolean("is_underground", false)) "UG" else "Surface"
        telemetryTv.text = "State: $state | Map $mapId ($ug) | ($wx, $wy)"
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        CaptureForegroundService.webMapCallback = null
        CaptureForegroundService.statusCallback = null
        webMap.destroy()
        super.onDestroy()
    }
}
