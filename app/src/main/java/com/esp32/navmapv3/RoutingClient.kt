package com.esp32.navmapv3

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

data class ParsedDestination(
    val dest: LatLon,
    val label: String,
    val viaPoint: LatLon? = null
)

object RoutingClient {
    private const val USER_AGENT = "ESP32NavMapV3/3.0 (DIY-Embedded-Student)"

    fun resolveDestination(rawInput: String): ParsedDestination? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null

        // 1. Toa do truc tiep "21.0285, 105.8542"
        extractDirectLatLon(text)?.let {
            return ParsedDestination(it, "Toa do dich")
        }

        // 2. Link chia se tu Google Maps (maps.app.goo.gl hoac google.com/maps)
        val urlMatch = Regex("https?://\\S+").find(text)
        if (urlMatch != null) {
            val sharedUrl = urlMatch.value.trimEnd('.', ',', ')')
            val labelBeforeUrl = text.replace(sharedUrl, "")
                .trim()
                .lines()
                .firstOrNull { it.isNotBlank() }
                ?.take(36)
                ?: "Diem den"

            val finalUrl = followRedirects(sharedUrl)

            // Kiem tra neu link Google Maps co nhieu diem dung (/maps/dir/A/B/C)
            val multiPts = extractAllCoordsFromUrl(finalUrl)
            if (multiPts.size >= 3 && finalUrl.contains("/dir/")) {
                return ParsedDestination(
                    dest = multiPts.last(),
                    label = labelBeforeUrl,
                    viaPoint = multiPts[multiPts.size - 2]
                )
            }
            if (multiPts.isNotEmpty()) {
                return ParsedDestination(dest = multiPts.last(), label = labelBeforeUrl)
            }

            // Neu URL chua ten duong trong /place/Ten+Dia+Diem/
            Regex("/place/([^/@?]+)").find(finalUrl)?.let { m ->
                val placeName = java.net.URLDecoder.decode(m.groupValues[1], "UTF-8").replace('+', ' ')
                geocodeNominatim(placeName)?.let { (pt, name) ->
                    return ParsedDestination(pt, name)
                }
            }

            if (labelBeforeUrl.length >= 2 && labelBeforeUrl != "Diem den") {
                geocodeNominatim(labelBeforeUrl)?.let { (pt, name) ->
                    return ParsedDestination(pt, name)
                }
            }
        }

        // 3. Tim bang Nominatim mien phi (uu tien Viet Nam)
        return geocodeNominatim(text)?.let { (pt, name) ->
            ParsedDestination(pt, name)
        }
    }

    private fun extractDirectLatLon(s: String): LatLon? {
        val m = Regex("^\\s*(-?\\d{1,2}\\.\\d+)\\s*,\\s*(-?\\d{1,3}\\.\\d+)\\s*\$").find(s) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) LatLon(lat, lon) else null
    }

    private fun followRedirects(urlStr: String): String {
        var current = urlStr
        for (hop in 0 until 6) {
            try {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                } else {
                    break
                }
            } catch (_: Exception) {
                break
            }
        }
        return current
    }

    private fun extractAllCoordsFromUrl(url: String): List<LatLon> {
        val out = ArrayList<LatLon>()
        // Uu tien 1: Pin chinh xac !3dLAT!4dLON trong link Google Maps
        for (m in Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").findAll(url)) {
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                out.add(LatLon(lat, lon))
            }
        }
        if (out.isNotEmpty()) return out

        // Uu tien 2: Cac cap toa do trong /dir/lat1,lon1/lat2,lon2/...
        if (url.contains("/dir/")) {
            val dirPart = url.substringAfter("/dir/").substringBefore("/@").substringBefore("?")
            for (seg in dirPart.split("/")) {
                val decoded = try { java.net.URLDecoder.decode(seg, "UTF-8") } catch (_: Exception) { seg }
                extractDirectLatLon(decoded)?.let { out.add(it) }
            }
            if (out.isNotEmpty()) return out
        }

        // Uu tien 3: q=LAT,LON hoac ll=LAT,LON
        Regex("[?&](?:q|ll|query|destination)=(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) out.add(LatLon(lat, lon))
        }
        if (out.isNotEmpty()) return out

        // Uu tien 4: @LAT,LON
        Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) out.add(LatLon(lat, lon))
        }
        return out
    }

    private fun geocodeNominatim(query: String): Pair<LatLon, String>? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=vn&q=$encoded"
            val body = httpGet(url) ?: return null
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val obj = arr.getJSONObject(0)
            val lat = obj.getString("lat").toDouble()
            val lon = obj.getString("lon").toDouble()
            val name = obj.optString("display_name", query).substringBefore(",").trim()
            Pair(LatLon(lat, lon), name.ifEmpty { query })
        } catch (_: Exception) {
            null
        }
    }

    // Tra ve toi da 3 cung duong (alternatives=3) de nguoi dung chon tuyen muon di
    fun fetchOsrmRoutes(origin: LatLon, dest: LatLon, destLabel: String, via: LatLon? = null): List<RouteData> {
        return try {
            val coordStr = if (via != null) {
                "${origin.lon},${origin.lat};${via.lon},${via.lat};${dest.lon},${dest.lat}"
            } else {
                "${origin.lon},${origin.lat};${dest.lon},${dest.lat}"
            }
            val altFlag = if (via == null) "3" else "false"
            val url = "https://router.project-osrm.org/route/v1/driving/$coordStr" +
                "?overview=full&geometries=geojson&steps=true&alternatives=$altFlag"
            val body = httpGet(url) ?: return emptyList()
            val root = JSONObject(body)
            if (root.optString("code") != "Ok") return emptyList()
            val routesArr = root.getJSONArray("routes")
            val result = ArrayList<RouteData>()

            for (r in 0 until routesArr.length()) {
                val routeObj = routesArr.getJSONObject(r)
                val totalDist = routeObj.optDouble("distance", 0.0)
                val rawDur = routeObj.optDouble("duration", 0.0)
                val totalDur = max(rawDur * 1.45, totalDist / 5.5)
                val coords = routeObj.getJSONObject("geometry").getJSONArray("coordinates")
                val points = ArrayList<LatLon>(coords.length())
                for (i in 0 until coords.length()) {
                    val pair = coords.getJSONArray(i)
                    points.add(LatLon(pair.getDouble(1), pair.getDouble(0)))
                }
                if (points.size < 2) continue

                val stepsOut = ArrayList<NavStep>()
                val legs = routeObj.getJSONArray("legs")
                var summaryStr = ""
                var searchCursor = 0

                for (l in 0 until legs.length()) {
                    val legObj = legs.getJSONObject(l)
                    if (summaryStr.isEmpty()) summaryStr = legObj.optString("summary", "")
                    val steps = legObj.getJSONArray("steps")
                    for (s in 0 until steps.length()) {
                        val stepObj = steps.getJSONObject(s)
                        val maneuver = stepObj.getJSONObject("maneuver")
                        val type = maneuver.optString("type", "continue")
                        val modifier = maneuver.optString("modifier", "straight")
                        val locArr = maneuver.getJSONArray("location")
                        val mLoc = LatLon(locArr.getDouble(1), locArr.getDouble(0))
                        val street = stepObj.optString("name", "").trim()

                        // Loc bo buoc re gia (chi doi ten duong, di thang khong re, xuat phat)
                        val isMeaningfulTurn = when (type) {
                            "arrive", "roundabout", "rotary", "exit roundabout", "fork", "end of road", "merge" -> true
                            "turn", "on ramp", "off ramp" -> modifier != "straight"
                            "continue" -> modifier.contains("left") || modifier.contains("right") || modifier.contains("uturn")
                            else -> false
                        }
                        if (!isMeaningfulTurn) continue

                        var bestIdx = searchCursor.coerceAtMost(points.lastIndex)
                        var bestD = Double.MAX_VALUE
                        for (idx in searchCursor until points.size) {
                            val d = GeoMath.distanceMeters(mLoc, points[idx])
                            if (d < bestD) {
                                bestD = d
                                bestIdx = idx
                            }
                            if (bestD < 15.0 && d > bestD + 35.0) break
                        }
                        searchCursor = bestIdx

                        stepsOut.add(
                            NavStep(
                                type = type,
                                modifier = modifier,
                                streetName = street.ifEmpty { if (type == "arrive") destLabel else "Duong phia truoc" },
                                maneuverLoc = mLoc,
                                routePointIndex = bestIdx
                            )
                        )
                    }
                }

                // Bao dam luon co it nhat 1 buoc dich cuoi
                if (stepsOut.isEmpty() || stepsOut.last().type != "arrive") {
                    stepsOut.add(NavStep("arrive", "straight", destLabel, points.last(), points.lastIndex))
                }

                result.add(
                    RouteData(
                        points = points,
                        steps = stepsOut,
                        dest = dest,
                        destLabel = destLabel,
                        totalDistanceM = totalDist,
                        totalDurationSec = totalDur,
                        summary = summaryStr.ifEmpty { "Tuyen ${r + 1}" },
                        viaPoint = via
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Tai mien phi bien toc do (maxspeed) va camera phat nguoi tu OpenStreetMap Overpass API doc tuyen
    fun fetchOverpassRoadMeta(route: RouteData): RoadMetaData {
        return try {
            var minLat = 90.0
            var maxLat = -90.0
            var minLon = 180.0
            var maxLon = -180.0
            for (p in route.points) {
                minLat = min(minLat, p.lat)
                maxLat = max(maxLat, p.lat)
                minLon = min(minLon, p.lon)
                maxLon = max(maxLon, p.lon)
            }
            // Khong hoi bbox qua lon (> ~25km) de tranh qua tai server Overpass
            if ((maxLat - minLat) > 0.25 || (maxLon - minLon) > 0.25) {
                return RoadMetaData()
            }
            val pad = 0.004
            val bbox = String.format(
                java.util.Locale.US,
                "%.5f,%.5f,%.5f,%.5f",
                minLat - pad, minLon - pad, maxLat + pad, maxLon + pad
            )
            val query = "[out:json][timeout:8];(way[\"maxspeed\"]($bbox);node[\"highway\"=\"speed_camera\"]($bbox););out center tags;"
            val url = "https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(query, "UTF-8")
            val body = httpGet(url, 9000) ?: return RoadMetaData()
            val root = JSONObject(body)
            val elems = root.optJSONArray("elements") ?: return RoadMetaData()

            val limits = ArrayList<SpeedLimitHint>()
            val cams = ArrayList<SpeedCameraHint>()

            for (i in 0 until elems.length()) {
                val el = elems.getJSONObject(i)
                val elType = el.optString("type")
                val tags = el.optJSONObject("tags") ?: continue
                if (elType == "node" && tags.optString("highway") == "speed_camera") {
                    val lat = el.optDouble("lat", Double.NaN)
                    val lon = el.optDouble("lon", Double.NaN)
                    if (!lat.isNaN() && !lon.isNaN()) {
                        val ms = parseSpeedInt(tags.optString("maxspeed", ""))
                        cams.add(SpeedCameraHint(LatLon(lat, lon), ms))
                    }
                } else if (elType == "way" && tags.has("maxspeed")) {
                    val center = el.optJSONObject("center") ?: continue
                    val lat = center.optDouble("lat", Double.NaN)
                    val lon = center.optDouble("lon", Double.NaN)
                    val spd = parseSpeedInt(tags.optString("maxspeed", ""))
                    if (!lat.isNaN() && !lon.isNaN() && spd != null && spd in 20..120) {
                        val rName = GeoMath.normalizeRoadName(tags.optString("name", ""))
                        limits.add(SpeedLimitHint(LatLon(lat, lon), rName, spd))
                    }
                }
            }
            RoadMetaData(limits, cams)
        } catch (_: Exception) {
            RoadMetaData()
        }
    }

    private fun parseSpeedInt(raw: String): Int? {
        val m = Regex("(\\d{2,3})").find(raw) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun httpGet(urlStr: String, timeoutMs: Int = 8000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) return null
            BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
