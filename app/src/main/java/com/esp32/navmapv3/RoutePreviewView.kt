package com.esp32.navmapv3

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class RoutePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val tileCache = TileCacheManager { postInvalidate() }
    private var routes: List<RouteData> = emptyList()
    private var selectedIndex: Int = 0
    private var originPos: LatLon = LatLon(21.0412, 105.7418)
    private var destPos: LatLon? = null
    private var viaPos: LatLon? = null

    // Vi tri cham xanh dong bo truc tiep voi ESP32 (ca mo phong lan GPS that)
    private var livePos: LatLon? = null
    private var liveBearing: Float = 0f
    private var followLive: Boolean = false

    private var centerLat: Double = 21.0412
    private var centerLon: Double = 105.7418
    private var zoom: Int = 14

    var onViaPointSelected: ((LatLon) -> Unit)? = null

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val altRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 144, 156)
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val selRouteGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(13, 71, 161)
        style = Paint.Style.STROKE
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val selRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(41, 182, 246)
        style = Paint.Style.STROKE
        strokeWidth = 6.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val markerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 200, 83) }
    private val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(229, 57, 53) }
    private val viaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 145, 0) }

    // Cham xanh live giong Google Maps (vong hao quang + vien trang + cham xanh + mui ten huong)
    private val liveHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 26, 115, 232)
        style = Paint.Style.FILL
    }
    private val liveDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 115, 232)
        style = Paint.Style.FILL
    }
    private val liveRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val liveConePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 115, 232)
        style = Paint.Style.FILL
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 16, 32, 51) }
    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            followLive = false // Nguoi dung tu keo tay thi tam ngung tu bam camera
            val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, zoom)
            val newCenter = GeoMath.worldPixelToLatLon(cx + dx, cy + dy, zoom)
            centerLat = newCenter.lat
            centerLon = newCenter.lon
            invalidate()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (width <= 0 || height <= 0) return
            val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, zoom)
            val wx = cx + (e.x - width / 2f)
            val wy = cy + (e.y - height / 2f)
            val tapped = GeoMath.worldPixelToLatLon(wx, wy, zoom)
            viaPos = tapped
            invalidate()
            onViaPointSelected?.invoke(tapped)
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    fun setData(
        origin: LatLon,
        dest: LatLon?,
        via: LatLon?,
        routesList: List<RouteData>,
        selIdx: Int,
        fitCamera: Boolean = true
    ) {
        this.originPos = origin
        this.destPos = dest
        this.viaPos = via
        this.routes = routesList
        this.selectedIndex = selIdx

        if (fitCamera) {
            followLive = false
            fitBounds()
        }
        invalidate()
    }

    fun updateLivePose(pos: LatLon?, bearingDeg: Float, recenter: Boolean = false) {
        this.livePos = pos
        this.liveBearing = bearingDeg
        if (recenter && pos != null) {
            followLive = true
            if (zoom < 15) zoom = 16
        }
        if (followLive && pos != null) {
            centerLat = pos.lat
            centerLon = pos.lon
        }
        invalidate()
    }

    fun zoomIn() {
        zoom = (zoom + 1).coerceAtMost(18)
        invalidate()
    }

    fun zoomOut() {
        zoom = (zoom - 1).coerceAtLeast(11)
        invalidate()
    }

    private fun fitBounds() {
        val pts = ArrayList<LatLon>()
        pts.add(originPos)
        destPos?.let { pts.add(it) }
        viaPos?.let { pts.add(it) }
        for (r in routes) {
            val step = max(1, r.points.size / 30)
            var i = 0
            while (i < r.points.size) {
                pts.add(r.points[i])
                i += step
            }
        }
        if (pts.size < 2) {
            centerLat = originPos.lat
            centerLon = originPos.lon
            zoom = 15
            return
        }
        var minLat = 90.0
        var maxLat = -90.0
        var minLon = 180.0
        var maxLon = -180.0
        for (p in pts) {
            minLat = min(minLat, p.lat)
            maxLat = max(maxLat, p.lat)
            minLon = min(minLon, p.lon)
            maxLon = max(maxLon, p.lon)
        }
        centerLat = (minLat + maxLat) / 2.0
        centerLon = (minLon + maxLon) / 2.0

        val vw = if (width > 100) width * 0.78 else 650.0
        val vh = if (height > 100) height * 0.72 else 400.0
        var bestZ = 16
        for (z in 17 downTo 11) {
            val (x1, y1) = GeoMath.latLonToWorldPixel(maxLat, minLon, z)
            val (x2, y2) = GeoMath.latLonToWorldPixel(minLat, maxLon, z)
            if (kotlin.math.abs(x2 - x1) <= vw && kotlin.math.abs(y2 - y1) <= vh) {
                bestZ = z
                break
            }
        }
        zoom = bestZ
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(228, 232, 236))

        val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, zoom)
        val halfW = width / 2f
        val halfH = height / 2f

        val centerTileX = floor(cx / 256.0).toInt()
        val centerTileY = floor(cy / 256.0).toInt()
        for (dx in -2..2) {
            for (dy in -2..2) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                val bmp = tileCache.getTile(zoom, tx, ty, darkStyle = false)
                if (bmp != null && !bmp.isRecycled) {
                    val drawX = (tx * 256.0 - cx).toFloat() + halfW
                    val drawY = (ty * 256.0 - cy).toFloat() + halfH
                    canvas.drawBitmap(bmp, drawX, drawY, bmpPaint)
                }
            }
        }

        // Ve cac tuyen phu (mau xam) truoc
        for (i in routes.indices) {
            if (i == selectedIndex) continue
            drawRoutePath(canvas, routes[i], cx, cy, halfW, halfH, altRoutePaint)
        }
        // Ve tuyen dang chon (xanh duong noi bat) len tren cung
        if (selectedIndex in routes.indices) {
            drawRoutePath(canvas, routes[selectedIndex], cx, cy, halfW, halfH, selRouteGlowPaint)
            drawRoutePath(canvas, routes[selectedIndex], cx, cy, halfW, halfH, selRoutePaint)
        }

        // Ve cham diem xuat phat, diem trung gian va diem dich
        drawMarker(canvas, originPos, cx, cy, halfW, halfH, startPaint, 10f)
        viaPos?.let { drawMarker(canvas, it, cx, cy, halfW, halfH, viaPaint, 10f) }
        destPos?.let { drawMarker(canvas, it, cx, cy, halfW, halfH, destPaint, 11f) }

        // Ve cham xanh live dang chay dong bo voi ESP32
        livePos?.let { lp ->
            drawLiveBlueDot(canvas, lp, liveBearing, cx, cy, halfW, halfH)
        }

        if (routes.isEmpty() && destPos == null) {
            canvas.drawRect(0f, height - 48f, width.toFloat(), height.toFloat(), hintBgPaint)
            canvas.drawText("Share diem den tu Google Maps -> Bam TIM TUYEN", width / 2f, height - 16f, hintTextPaint)
        }
    }

    private fun drawLiveBlueDot(
        canvas: Canvas,
        pos: LatLon,
        bearingDeg: Float,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float
    ) {
        val (px, py) = GeoMath.latLonToWorldPixel(pos.lat, pos.lon, zoom)
        val sx = (px - cx).toFloat() + halfW
        val sy = (py - cy).toFloat() + halfH

        canvas.drawCircle(sx, sy, 22f, liveHaloPaint)

        // Mui ten chi huong di xoay theo bearing
        canvas.save()
        canvas.translate(sx, sy)
        canvas.rotate(bearingDeg)
        val tip = Path().apply {
            moveTo(0f, -21f)
            lineTo(7f, -10f)
            lineTo(-7f, -10f)
            close()
        }
        canvas.drawPath(tip, liveConePaint)
        canvas.restore()

        canvas.drawCircle(sx, sy, 10.5f, liveDotPaint)
        canvas.drawCircle(sx, sy, 10.5f, liveRimPaint)
    }

    private fun drawRoutePath(
        canvas: Canvas,
        route: RouteData,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float,
        paint: Paint
    ) {
        if (route.points.size < 2) return
        val path = Path()
        for (i in route.points.indices) {
            val (px, py) = GeoMath.latLonToWorldPixel(route.points[i].lat, route.points[i].lon, zoom)
            val sx = (px - cx).toFloat() + halfW
            val sy = (py - cy).toFloat() + halfH
            if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        canvas.drawPath(path, paint)
    }

    private fun drawMarker(
        canvas: Canvas,
        pos: LatLon,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float,
        fill: Paint,
        radius: Float
    ) {
        val (px, py) = GeoMath.latLonToWorldPixel(pos.lat, pos.lon, zoom)
        val sx = (px - cx).toFloat() + halfW
        val sy = (py - cy).toFloat() + halfH
        canvas.drawCircle(sx, sy, radius, fill)
        canvas.drawCircle(sx, sy, radius, markerStroke)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        tileCache.shutdown()
    }
}
