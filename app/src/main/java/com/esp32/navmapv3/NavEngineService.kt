package com.esp32.navmapv3

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class NavEngineService : Service() {

    companion object {
        const val ACTION_START = "com.esp32.navmapv3.START"
        const val ACTION_STOP = "com.esp32.navmapv3.STOP"
        const val ACTION_STATUS = "com.esp32.navmapv3.STATUS"

        const val EXTRA_IP = "ip"
        const val EXTRA_PORT = "port"
        const val EXTRA_DARK_NAVY = "dark_navy"
        const val EXTRA_LEAD_SEC = "lead_sec"
        const val EXTRA_ZOOM = "zoom"
        const val EXTRA_DEMO = "demo"
        const val EXTRA_STATUS_MSG = "status_msg"

        private const val CHANNEL_ID = "esp32_navmap_v3_ch"
        private const val NOTIF_ID = 3001
        private const val MAX_JPEG_BYTES = 14000

        @Volatile
        var isRunning = false
        @Volatile
        var lastStatus = "San sang"
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tileCache: TileCacheManager? = null
    private var workerThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val rerouting = AtomicBoolean(false)

    private var targetIp = "10.13.150.33"
    private var targetPort = 5050
    private var darkNavyTheme = true
    private var leadSeconds = 1.0f
    private var mapZoom = 17
    private var demoMode = false

    @Volatile
    private var currentGpsPos: LatLon? = null
    @Volatile
    private var currentBearing: Float = 0f
    @Volatile
    private var currentSpeedMps: Float = 0f
    @Volatile
    private var gpsLocked: Boolean = false
    @Volatile
    private var activeRoute: RouteData? = null
    @Volatile
    private var lastRerouteMs: Long = 0L

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val pos = LatLon(location.latitude, location.longitude)
            val prev = currentGpsPos
            currentGpsPos = pos
            gpsLocked = location.provider == LocationManager.GPS_PROVIDER || location.accuracy <= 35f

            if (location.hasSpeed()) {
                currentSpeedMps = location.speed
            }
            if (location.hasBearing() && location.speed > 1.2f) {
                currentBearing = location.bearing
            } else if (prev != null && GeoMath.distanceMeters(prev, pos) > 3.0) {
                currentBearing = GeoMath.bearingDegrees(prev, pos)
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission", "WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNav()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        targetIp = intent.getStringExtra(EXTRA_IP) ?: "10.13.150.33"
        targetPort = intent.getIntExtra(EXTRA_PORT, 5050)
        darkNavyTheme = intent.getBooleanExtra(EXTRA_DARK_NAVY, true)
        leadSeconds = intent.getFloatExtra(EXTRA_LEAD_SEC, 1.0f).coerceIn(0f, 2.5f)
        mapZoom = intent.getIntExtra(EXTRA_ZOOM, 17).coerceIn(16, 18)
        demoMode = intent.getBooleanExtra(EXTRA_DEMO, false)

        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            broadcastStatus("Loi: Chua cap quyen Vi tri (GPS)!")
            stopSelf()
            return START_NOT_STICKY
        }

        stopNav()
        createNotificationChannel()
        val notif = buildNotification(if (demoMode) "Mo phong tuyen -> $targetIp" else "Dan duong ngam -> $targetIp")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ESP32NavMapV3::NavLock").apply {
            acquire(4 * 60 * 60 * 1000L)
        }

        tileCache = TileCacheManager()
        activeRoute = RouteSession.selectedRoute()
        gpsLocked = false

        if (!demoMode) {
            startGpsUpdates()
        } else if (activeRoute == null) {
            // Chi tao tuyen demo mac dinh neu nguoi dung chua chon tuyen nao
            Thread {
                val s = LatLon(21.0412, 105.7418)
                val d = LatLon(21.0313, 105.7826)
                val fetched = RoutingClient.fetchOsrmRoutes(s, d, "Cau Giay (Demo)")
                if (fetched.isNotEmpty()) {
                    activeRoute = fetched[0]
                    RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(fetched[0])
                }
            }.start()
        }

        // Tai ngam bien toc do va camera neu chua co
        val r = activeRoute
        if (r != null && RouteSession.roadMeta.speedLimits.isEmpty() && RouteSession.roadMeta.cameras.isEmpty()) {
            Thread {
                RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(r)
            }.start()
        }

        startMainLoop()
        isRunning = true
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startGpsUpdates() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm

        val lastGps = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
        val lastNet = try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }
        val bestLast = lastGps ?: lastNet
        if (bestLast != null) {
            currentGpsPos = LatLon(bestLast.latitude, bestLast.longitude)
        }

        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}

        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 5f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}
    }

    private fun triggerAutoReroute(curr: LatLon, oldRoute: RouteData) {
        val now = System.currentTimeMillis()
        if (now - lastRerouteMs < 12000L) return
        if (!rerouting.compareAndSet(false, true)) return

        lastRerouteMs = now
        Thread {
            try {
                broadcastStatus("Lech tuyen -> Tinh lai duong...")
                val routes = RoutingClient.fetchOsrmRoutes(curr, oldRoute.dest, oldRoute.destLabel, null)
                if (routes.isNotEmpty()) {
                    activeRoute = routes[0]
                    RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(routes[0])
                }
            } finally {
                rerouting.set(false)
            }
        }.start()
    }

    private fun startMainLoop() {
        running.set(true)
        workerThread = Thread {
            val renderer = NavRenderer(tileCache!!)
            val outBmp = Bitmap.createBitmap(NavRenderer.W, NavRenderer.H, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            val baos = ByteArrayOutputStream(14336)
            val header = ByteArray(4)

            var socket: Socket? = null
            var out: OutputStream? = null
            var demoSegIdx = 0
            var demoSubFrac = 0.0
            var lastSegIdx = -1
            var lastSentMs = 0L
            var sentFrames = 0
            var statMs = System.currentTimeMillis()

            while (running.get()) {
                val loopStart = System.currentTimeMillis()
                try {
                    if (socket == null || socket.isClosed || !socket.isConnected) {
                        broadcastStatus("Dang noi $targetIp:$targetPort ...")
                        val s = Socket()
                        s.tcpNoDelay = true
                        s.connect(InetSocketAddress(targetIp, targetPort), 2500)
                        socket = s
                        out = s.getOutputStream()
                        broadcastStatus("Da noi ESP32 ($targetIp)")
                    }

                    val route = activeRoute
                    if (demoMode && route != null && route.points.size >= 2) {
                        val a = route.points[demoSegIdx]
                        val b = route.points[demoSegIdx + 1]
                        val segLen = GeoMath.distanceMeters(a, b).coerceAtLeast(1.0)
                        val stepM = 5.5 // ~44 km/h o 2.2 FPS
                        demoSubFrac += stepM / segLen
                        while (demoSubFrac >= 1.0 && demoSegIdx < route.points.size - 2) {
                            demoSubFrac -= 1.0
                            demoSegIdx++
                        }
                        if (demoSegIdx >= route.points.size - 2 && demoSubFrac >= 1.0) {
                            demoSegIdx = 0
                            demoSubFrac = 0.0
                            lastSegIdx = 0
                        }
                        val pa = route.points[demoSegIdx]
                        val pb = route.points[demoSegIdx + 1]
                        val f = demoSubFrac.coerceIn(0.0, 1.0)
                        currentGpsPos = LatLon(pa.lat + (pb.lat - pa.lat) * f, pa.lon + (pb.lon - pa.lon) * f)
                        currentBearing = GeoMath.bearingDegrees(pa, pb)
                        currentSpeedMps = 12.2f
                        gpsLocked = true
                    }

                    val rawPos = currentGpsPos ?: route?.points?.firstOrNull() ?: LatLon(21.0412, 105.7418)
                    val speedMps = currentSpeedMps
                    val speedKmh = (speedMps * 3.6f).roundToInt()

                    val targetIntervalMs = if (!demoMode && speedKmh < 2) 1500L else 450L
                    if (loopStart - lastSentMs < targetIntervalMs) {
                        Thread.sleep(100)
                        continue
                    }

                    var displayPos = rawPos
                    var displayBearing = currentBearing
                    var turnDistText = "--"
                    var streetText = if (gpsLocked) "Dang theo doi GPS" else "Dang bat song GPS..."
                    var maneuverKey = "straight"
                    var etaSummary = ""

                    val leadMeters = (speedMps * leadSeconds).toDouble().coerceIn(0.0, 28.0)

                    if (route != null && route.points.size >= 2) {
                        val snap = GeoMath.snapToRouteForward(rawPos, route.points, lastSegIdx)
                        if (snap.distToRouteM <= 42.0) {
                            lastSegIdx = snap.segIndex
                            val (advPos, advBrng) = GeoMath.advanceAlongRoute(snap.snapped, snap.segIndex, route.points, leadMeters)
                            displayPos = advPos
                            displayBearing = advBrng

                            // Tinh quang duong va thoi gian con lai toi dich (ETA)
                            val remToDestM = GeoMath.distanceAlongRoute(snap.snapped, snap.segIndex, route.points, route.points.lastIndex)
                            val frac = if (route.totalDistanceM > 10.0) (remToDestM / route.totalDistanceM).coerceIn(0.0, 1.0) else 0.0
                            val remDurSec = route.totalDurationSec * frac
                            etaSummary = "${GeoMath.formatDurationCompact(remDurSec)} · ${GeoMath.formatTotalKm(remToDestM)}"

                            val nextStep = route.steps.firstOrNull { it.routePointIndex > snap.segIndex } ?: route.steps.lastOrNull()
                            if (nextStep != null) {
                                val rawDist = GeoMath.distanceAlongRoute(snap.snapped, snap.segIndex, route.points, nextStep.routePointIndex)
                                val compensatedDist = (rawDist - leadMeters - 8.0).coerceAtLeast(0.0)
                                turnDistText = GeoMath.formatTurnDistance(compensatedDist)
                                streetText = nextStep.streetName
                                maneuverKey = if (nextStep.type == "arrive") "arrive"
                                else if (nextStep.type == "roundabout" || nextStep.type == "rotary") "roundabout"
                                else nextStep.modifier
                            }
                        } else {
                            displayPos = GeoMath.offsetPoint(rawPos, leadMeters, currentBearing)
                            turnDistText = "Tinh lai"
                            streetText = "Dang bam tuyen moi..."
                            if (!demoMode) triggerAutoReroute(rawPos, route)
                        }
                    } else {
                        displayPos = GeoMath.offsetPoint(rawPos, leadMeters, currentBearing)
                    }

                    // Tim bien toc do & camera phat nguoi gan nhat tu du lieu OSM (neu co)
                    val meta = RouteSession.roadMeta
                    val speedLimit = findNearestSpeedLimit(displayPos, streetText, meta.speedLimits)
                    val camDist = findNearestCameraDist(displayPos, meta.cameras)

                    renderer.render(
                        canvas = canvas,
                        centerPos = displayPos,
                        bearingDeg = displayBearing,
                        route = route,
                        zoom = mapZoom,
                        darkNavyTheme = darkNavyTheme,
                        turnDistText = turnDistText,
                        streetText = streetText,
                        maneuverKey = maneuverKey,
                        etaSummaryText = etaSummary,
                        gpsLocked = gpsLocked,
                        speedKmh = speedKmh,
                        speedLimitKmh = speedLimit,
                        cameraDistMeters = camDist
                    )

                    val jpegData = compressWithinLimit(outBmp, baos, 88)
                    if (jpegData.size in 4..MAX_JPEG_BYTES) {
                        val len = jpegData.size
                        header[0] = 0xAA.toByte()
                        header[1] = 0x55.toByte()
                        header[2] = (len and 0xFF).toByte()
                        header[3] = ((len ushr 8) and 0xFF).toByte()

                        out!!.write(header)
                        out.write(jpegData)
                        out.flush()
                        lastSentMs = System.currentTimeMillis()
                        sentFrames++

                        val now = System.currentTimeMillis()
                        if (now - statMs >= 3000L) {
                            val fps = sentFrames * 1000f / (now - statMs)
                            val tiles = tileCache?.loadedCount ?: 0
                            broadcastStatus(
                                String.format(
                                    Locale.US,
                                    "Phat %.1f FPS | %.1f KB | Tile:%d | %s",
                                    fps, len / 1024f, tiles, etaSummary.ifEmpty { if (gpsLocked) "GPS OK" else "Cho GPS" }
                                )
                            )
                            sentFrames = 0
                            statMs = now
                        }
                    }

                    val elapsed = System.currentTimeMillis() - loopStart
                    val sleepMs = (targetIntervalMs - elapsed).coerceIn(50L, 1000L)
                    Thread.sleep(sleepMs)
                } catch (e: Exception) {
                    try { socket?.close() } catch (_: Exception) {}
                    socket = null
                    out = null
                    broadcastStatus("Mat noi ESP32 ($targetIp:$targetPort). Thu lai...")
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                }
            }

            try { socket?.close() } catch (_: Exception) {}
            outBmp.recycle()
        }.apply {
            name = "NavEngineV3Loop"
            start()
        }
    }

    private fun findNearestSpeedLimit(pos: LatLon, streetName: String, limits: List<SpeedLimitHint>): Int? {
        if (limits.isEmpty()) return null
        val normStreet = GeoMath.normalizeRoadName(streetName)
        var bestD = Double.MAX_VALUE
        var bestSpd: Int? = null
        for (h in limits) {
            val d = GeoMath.distanceMeters(pos, h.loc)
            val bonus = if (normStreet.isNotEmpty() && h.roadNameNorm == normStreet) 0.4 else 1.0
            val score = d * bonus
            if (d <= 280.0 && score < bestD) {
                bestD = score
                bestSpd = h.maxSpeedKmh
            }
        }
        return bestSpd
    }

    private fun findNearestCameraDist(pos: LatLon, cameras: List<SpeedCameraHint>): Int? {
        if (cameras.isEmpty()) return null
        var best = Double.MAX_VALUE
        for (c in cameras) {
            val d = GeoMath.distanceMeters(pos, c.loc)
            if (d < best) best = d
        }
        return if (best <= 600.0) ((best / 10.0).roundToInt() * 10).coerceAtLeast(10) else null
    }

    private fun compressWithinLimit(bmp: Bitmap, baos: ByteArrayOutputStream, startQ: Int): ByteArray {
        var q = startQ
        while (q >= 40) {
            baos.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
            if (baos.size() <= MAX_JPEG_BYTES) return baos.toByteArray()
            q -= 8
        }
        return baos.toByteArray()
    }

    private fun stopNav() {
        running.set(false)
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
        locationManager = null
        tileCache?.shutdown()
        tileCache = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        stopNav()
        super.onDestroy()
    }

    private fun broadcastStatus(msg: String) {
        lastStatus = msg
        val i = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_MSG, msg)
        }
        sendBroadcast(i)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "ESP32 NavMap V3", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, NavEngineService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ESP32 NavMap V3 dang dan duong")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dung", stopIntent)
            .setOngoing(true)
            .build()
    }
}
