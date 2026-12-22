package com.esp32.navmapv3

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etDest: EditText
    private lateinit var routePreview: RoutePreviewView
    private lateinit var btnClearVia: Button
    private lateinit var routeButtonsContainer: LinearLayout
    private lateinit var rgTheme: RadioGroup
    private lateinit var tvLeadLabel: TextView
    private lateinit var sbLead: SeekBar
    private lateinit var tvZoomLabel: TextView
    private lateinit var sbZoom: SeekBar

    private val prefs by lazy { getSharedPreferences("navmap_v3_prefs", MODE_PRIVATE) }

    private var currentOrigin: LatLon = LatLon(21.0412, 105.7418)
    private var currentDest: LatLon? = null
    private var currentDestLabel: String = "Diem den"
    private var currentVia: LatLon? = null
    private var pendingAction: (() -> Unit)? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val ok = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (ok) {
            refreshOriginFromDevice()
            pendingAction?.invoke()
            pendingAction = null
        } else {
            Toast.makeText(this, "Can cap quyen Vi tri (GPS) de tim tuyen!", Toast.LENGTH_LONG).show()
        }
    }

    private var firstPoseAfterStart = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NavEngineService.ACTION_STATUS -> {
                    val msg = intent.getStringExtra(NavEngineService.EXTRA_STATUS_MSG) ?: return
                    tvStatus.text = msg
                }
                NavEngineService.ACTION_POSE -> {
                    val lat = intent.getDoubleExtra(NavEngineService.EXTRA_LAT, Double.NaN)
                    val lon = intent.getDoubleExtra(NavEngineService.EXTRA_LON, Double.NaN)
                    val brng = intent.getFloatExtra(NavEngineService.EXTRA_BEARING, 0f)
                    if (!lat.isNaN() && !lon.isNaN()) {
                        routePreview.updateLivePose(LatLon(lat, lon), brng, recenter = firstPoseAfterStart)
                        firstPoseAfterStart = false
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etIp = findViewById(R.id.etIp)
        etPort = findViewById(R.id.etPort)
        etDest = findViewById(R.id.etDest)
        routePreview = findViewById(R.id.routePreview)
        btnClearVia = findViewById(R.id.btnClearVia)
        routeButtonsContainer = findViewById(R.id.routeButtonsContainer)
        rgTheme = findViewById(R.id.rgTheme)
        tvLeadLabel = findViewById(R.id.tvLeadLabel)
        sbLead = findViewById(R.id.sbLead)
        tvZoomLabel = findViewById(R.id.tvZoomLabel)
        sbZoom = findViewById(R.id.sbZoom)

        etIp.setText(prefs.getString("ip", "10.13.150.33"))
        etPort.setText(prefs.getInt("port", 5050).toString())
        etDest.setText(prefs.getString("dest", ""))
        rgTheme.check(if (prefs.getBoolean("dark_navy", false)) R.id.rbNavy else R.id.rbDay)

        val savedLead = prefs.getInt("lead_prog", 10).coerceIn(0, 20)
        sbLead.progress = savedLead
        updateLeadLabel(savedLead)

        val savedZoom = prefs.getInt("zoom_prog", 1).coerceIn(0, 2)
        sbZoom.progress = savedZoom
        updateZoomLabel(savedZoom)

        sbLead.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = updateLeadLabel(p)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        sbZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = updateZoomLabel(p)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnPreviewZoomIn).setOnClickListener { routePreview.zoomIn() }
        findViewById<Button>(R.id.btnPreviewZoomOut).setOnClickListener { routePreview.zoomOut() }

        routePreview.onViaPointSelected = { viaPt ->
            if (currentDest != null) {
                currentVia = viaPt
                btnClearVia.visibility = View.VISIBLE
                tvStatus.text = "Dang tinh lai tuyen di qua diem ban chon..."
                fetchRoutesAsync(currentOrigin, currentDest!!, currentDestLabel, currentVia)
            } else {
                Toast.makeText(this, "Hay Share diem den truoc roi cham giu de ep duong!", Toast.LENGTH_SHORT).show()
            }
        }

        btnClearVia.setOnClickListener {
            currentVia = null
            btnClearVia.visibility = View.GONE
            currentDest?.let {
                tvStatus.text = "Dang tai lai cac cung duong thay the..."
                fetchRoutesAsync(currentOrigin, it, currentDestLabel, null)
            }
        }

        findViewById<Button>(R.id.btnFindRoutes).setOnClickListener {
            ensurePermsAndRun { resolveAndLoadRoutes(etDest.text.toString().trim()) }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            ensurePermsAndRun { launchService(demo = false) }
        }

        findViewById<Button>(R.id.btnDemo).setOnClickListener {
            ensurePermsAndRun { launchService(demo = true) }
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, NavEngineService::class.java).apply { action = NavEngineService.ACTION_STOP })
            routePreview.updateLivePose(null, 0f, recenter = false)
            tvStatus.text = "Da dung dan duong"
        }

        refreshOriginFromDevice()
        if (RouteSession.routes.isNotEmpty()) {
            val sel = RouteSession.selectedRoute()!!
            currentDest = sel.dest
            currentDestLabel = sel.destLabel
            currentVia = sel.viaPoint
            btnClearVia.visibility = if (currentVia != null) View.VISIBLE else View.GONE
            renderRouteChoices(fitCamera = true)
        } else {
            routePreview.setData(currentOrigin, null, null, emptyList(), 0, fitCamera = true)
        }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!shared.isNullOrEmpty()) {
                etDest.setText(shared)
                tvStatus.text = "Da nhan diem den tu Google Maps! Dang tim cac cung duong..."
                ensurePermsAndRun { resolveAndLoadRoutes(shared) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshOriginFromDevice() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gps = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
        val net = try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }
        val best = gps ?: net
        if (best != null) {
            currentOrigin = LatLon(best.latitude, best.longitude)
        }
    }

    private fun resolveAndLoadRoutes(rawDest: String) {
        if (rawDest.isEmpty()) {
            Toast.makeText(this, "Hay Share dia diem tu Google Maps hoac nhap diem den!", Toast.LENGTH_SHORT).show()
            return
        }
        refreshOriginFromDevice()
        tvStatus.text = "Dang tach toa do tu Google Maps..."
        Thread {
            val parsed = RoutingClient.resolveDestination(rawDest)
            if (parsed == null) {
                runOnUiThread {
                    tvStatus.text = "Khong doc duoc diem den! Thu tha ghim toa do tren Google Maps."
                }
                return@Thread
            }
            currentDest = parsed.dest
            currentDestLabel = parsed.label
            currentVia = parsed.viaPoint
            runOnUiThread {
                btnClearVia.visibility = if (currentVia != null) View.VISIBLE else View.GONE
                tvStatus.text = "Dang tai cac cung duong toi ${parsed.label}..."
            }
            fetchRoutesAsync(currentOrigin, parsed.dest, parsed.label, currentVia)
        }.start()
    }

    private fun fetchRoutesAsync(origin: LatLon, dest: LatLon, label: String, via: LatLon?) {
        Thread {
            val list = RoutingClient.fetchOsrmRoutes(origin, dest, label, via)
            if (list.isEmpty()) {
                runOnUiThread {
                    tvStatus.text = "Khong tai duoc tuyen OSRM (kiem tra 4G)!"
                }
                return@Thread
            }
            RouteSession.routes = list
            RouteSession.selectedIndex = 0
            RouteSession.roadMeta = RoadMetaData()

            runOnUiThread {
                renderRouteChoices(fitCamera = true)
                val r0 = list[0]
                tvStatus.text = "Tim thay ${list.size} tuyen -> ${r0.destLabel} (${GeoMath.formatDurationShort(r0.totalDurationSec)} · ${GeoMath.formatTotalKm(r0.totalDistanceM)}). Chon tuyen roi bam BAT DAU!"
            }

            // Tai ngam bien toc do & camera phat nguoi tu OSM
            val meta = RoutingClient.fetchOverpassRoadMeta(list[0])
            RouteSession.roadMeta = meta
        }.start()
    }

    private fun renderRouteChoices(fitCamera: Boolean) {
        val list = RouteSession.routes
        val sel = RouteSession.selectedIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        routePreview.setData(currentOrigin, currentDest, currentVia, list, sel, fitCamera = fitCamera)

        routeButtonsContainer.removeAllViews()
        for (i in list.indices) {
            val r = list[i]
            val btn = Button(this).apply {
                text = "T${i + 1}: ${GeoMath.formatDurationCompact(r.totalDurationSec)}\n${GeoMath.formatTotalKm(r.totalDistanceM)}"
                textSize = 11f
                setPadding(6, 4, 6, 4)
                val isSelected = (i == sel)
                setBackgroundColor(if (isSelected) Color.rgb(21, 101, 192) else Color.rgb(55, 71, 79))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = 6
                }
                setOnClickListener {
                    RouteSession.selectedIndex = i
                    renderRouteChoices(fitCamera = false)
                    tvStatus.text = "Da chon Tuyen ${i + 1}: ${GeoMath.formatDurationShort(r.totalDurationSec)} · ${GeoMath.formatTotalKm(r.totalDistanceM)} (${r.summary})"
                    Thread {
                        RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(r)
                    }.start()
                }
            }
            routeButtonsContainer.addView(btn)
        }
    }

    private fun ensurePermsAndRun(action: () -> Unit) {
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            pendingAction = action
            permLauncher.launch(needed.toTypedArray())
        } else {
            action()
        }
    }

    private fun launchService(demo: Boolean) {
        val ip = etIp.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null || port !in 1..65535) {
            Toast.makeText(this, "IP hoac Port khong hop le!", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putString("ip", ip)
            .putInt("port", port)
            .putString("dest", etDest.text.toString().trim())
            .putBoolean("dark_navy", rgTheme.checkedRadioButtonId == R.id.rbNavy)
            .putInt("lead_prog", sbLead.progress)
            .putInt("zoom_prog", sbZoom.progress)
            .apply()

        val i = Intent(this, NavEngineService::class.java).apply {
            action = NavEngineService.ACTION_START
            putExtra(NavEngineService.EXTRA_IP, ip)
            putExtra(NavEngineService.EXTRA_PORT, port)
            putExtra(NavEngineService.EXTRA_DARK_NAVY, rgTheme.checkedRadioButtonId == R.id.rbNavy)
            putExtra(NavEngineService.EXTRA_LEAD_SEC, sbLead.progress / 10f)
            putExtra(NavEngineService.EXTRA_ZOOM, 16 + sbZoom.progress)
            putExtra(NavEngineService.EXTRA_DEMO, demo)
        }
        firstPoseAfterStart = true
        ContextCompat.startForegroundService(this, i)
        tvStatus.text = if (demo) "Dang mo phong tuyen da chon -> $ip" else "Dang dan duong ngam -> $ip (tat man hinh ok)"
    }

    private fun updateLeadLabel(progress: Int) {
        tvLeadLabel.text = String.format(Locale.US, "Bu tre GPS: +%.1f giay", progress / 10f)
    }

    private fun updateZoomLabel(progress: Int) {
        val z = 16 + progress
        val desc = when (z) {
            16 -> "Rong"
            18 -> "Sat nga re"
            else -> "Vua cho xe may"
        }
        tvZoomLabel.text = "Zoom ESP32: $z ($desc)"
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(NavEngineService.ACTION_STATUS)
            addAction(NavEngineService.ACTION_POSE)
        }
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (NavEngineService.isRunning) {
            tvStatus.text = NavEngineService.lastStatus
            NavEngineService.livePos?.let {
                routePreview.updateLivePose(it, NavEngineService.liveBearing, recenter = false)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
    }
}
