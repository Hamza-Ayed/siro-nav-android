package com.siro.nav.services

import com.siro.nav.engine.PolylineCodec
import com.siro.nav.models.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/**
 * Why a route could not be fetched. [code] is stable to branch on; [message] is Arabic and
 * safe to show to the driver.
 */
class NavRouteException(
    val code: String,
    override val message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Fetches routes from Siro Maps only (`GET {baseUrl}/maps/route`).
 *
 * Before 2026-12-04 a failed Siro request fell back silently to the public OSRM demo server
 * (router.project-osrm.org): trips then ran on another provider's roads, without the
 * customer's key, on a server that forbids production use. Errors now surface as
 * [NavRouteException].
 */
open class RoutingClient(val config: NavConfig) {

    /**
     * Route from [origin] to [destination] through [waypoints] in order (the server allows 3).
     * [headingDegrees] and [speedKmh] tell the server which way the vehicle is moving, so a
     * reroute does not start behind it or with a U-turn.
     */
    open suspend fun getRoute(
        origin: NavPoint,
        destination: NavPoint,
        lang: String = config.language,
        waypoints: List<NavPoint> = emptyList(),
        headingDegrees: Double? = null,
        speedKmh: Double? = null
    ): NavRoute = withContext(Dispatchers.IO) {
        val url = buildUrl(config, origin, destination, lang, waypoints, headingDegrees, speedKmh)
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("User-Agent", "SiroNavAndroid-SDK/0.2.0")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("x-api-key", config.apiKey)
            }
        } catch (e: Exception) {
            throw NavRouteException("ERR_NETWORK", "تعذر الوصول إلى خادم سيرو للمسارات.", cause = e)
        }
        try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when {
                status == 401 || status == 403 -> throw NavRouteException(
                    "ERR_UNAUTHORIZED_API_KEY", "مفتاح API غير صالح أو منتهي الاشتراك.", status)
                status == 422 -> throw NavRouteException(
                    "ERR_OUT_OF_COVERAGE", serverMessage(body) ?: "الموقع المحدد خارج نطاق شبكة الطرق المعتمدة.", status)
                status != 200 -> throw NavRouteException(
                    "ERR_ROUTE_FAILED", serverMessage(body) ?: "تعذر حساب المسار حالياً ($status).", status)
            }
            parseRoute(body)
        } catch (e: NavRouteException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw NavRouteException("ERR_ROUTE_TIMEOUT", "انتهت مهلة حساب المسار، تحقق من الاتصال وحاول مرة أخرى.", cause = e)
        } catch (e: Exception) {
            throw NavRouteException("ERR_NETWORK", "تعذر الوصول إلى خادم سيرو للمسارات.", cause = e)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun buildUrl(
            config: NavConfig,
            origin: NavPoint,
            destination: NavPoint,
            lang: String = config.language,
            waypoints: List<NavPoint> = emptyList(),
            headingDegrees: Double? = null,
            speedKmh: Double? = null
        ): String {
            val q = linkedMapOf(
                "fromLat" to origin.latitude.toString(),
                "fromLng" to origin.longitude.toString(),
                "toLat" to destination.latitude.toString(),
                "toLng" to destination.longitude.toString(),
                "steps" to "true",
                "alternatives" to "false",
                "lang" to lang,
                "profile" to config.vehicle.routingProfile
            )
            if (headingDegrees != null && headingDegrees >= 0) {
                q["heading"] = Math.round(headingDegrees % 360).toString()
                if (speedKmh != null && speedKmh >= 0) q["speed"] = Math.round(speedKmh).toString()
            }
            waypoints.take(3).forEachIndexed { i, w ->
                q["stop${i + 1}Lat"] = w.latitude.toString()
                q["stop${i + 1}Lng"] = w.longitude.toString()
            }
            val query = q.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
            return "${config.baseUrl.trimEnd('/')}/maps/route?$query"
        }

        /** Converts a `/api/maps/route` body into a [NavRoute]. */
        fun parseRoute(body: String): NavRoute {
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw NavRouteException("ERR_BAD_RESPONSE", "رد غير متوقع من خادم المسارات.", cause = e)
            }
            val polyline = try {
                PolylineCodec.decode(json.optString("points", ""))
            } catch (e: Exception) {
                throw NavRouteException("ERR_BAD_RESPONSE", "هندسة المسار غير صالحة.", cause = e)
            }
            if (polyline.size < 2) throw NavRouteException("ERR_NO_ROUTE", "لا يوجد مسار قابل للسير بين النقطتين.")

            val steps = mutableListOf<NavStep>()
            val inst = json.optJSONArray("instructions") ?: JSONArray()
            for (i in 0 until inst.length()) {
                val o = inst.getJSONObject(i)
                val interval = o.optJSONArray("interval")
                val start = (interval?.optInt(0, 0) ?: 0).coerceIn(0, polyline.size - 1)
                val end = (interval?.optInt(if (interval.length() > 1) 1 else 0, start) ?: start).coerceIn(0, polyline.size - 1)
                // The maneuver happens where this instruction's segment begins. Before 2026-12-04 step i
                // was placed at polyline point i, so steps advanced within metres of the start.
                val at = polyline[start]
                steps.add(
                    NavStep(
                        index = i,
                        instruction = o.optString("text", ""),
                        streetName = o.optString("street_name", ""),
                        maneuverType = o.optInt("sign", 0),
                        exitNumber = if (o.has("exit_number") && !o.isNull("exit_number")) o.optInt("exit_number") else null,
                        distanceMeters = o.optDouble("distance", 0.0),
                        durationSeconds = o.optDouble("time", 0.0) / 1000.0,
                        lat = at.latitude,
                        lng = at.longitude,
                        coordinateInterval = listOf(start, end),
                        envNext = o.optStringOrNull("env_next"),
                        envVariant = o.optStringOrNull("env_variant"),
                        lanes = parseLanes(o.optJSONArray("lanes")),
                        laneHint = o.optStringOrNull("lane_hint")
                    )
                )
            }

            val cameras = mutableListOf<SpeedCamera>()
            val cams = json.optJSONArray("speedCameras") ?: JSONArray()
            for (i in 0 until cams.length()) {
                val c = cams.getJSONObject(i)
                val lat = c.optDouble("lat", Double.NaN)
                val lng = c.optDouble("lng", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) continue
                cameras.add(SpeedCamera("cam_${lat}_${lng}_$i", c.optDouble("speedLimitKmh", 0.0), lat, lng))
            }

            return NavRoute(
                id = "siro_route_${System.currentTimeMillis()}",
                routeName = json.optString("routeName", "المسار المباشر الأسرع"),
                polyline = polyline,
                steps = steps,
                speedCameras = cameras,
                totalDistanceMeters = json.optDouble("distance", 0.0),
                totalDurationSeconds = json.optDouble("duration", 0.0)
            )
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null

        private fun parseLanes(arr: JSONArray?): List<NavLane>? {
            if (arr == null || arr.length() == 0) return null
            val out = mutableListOf<NavLane>()
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                val ind = l.optJSONArray("indications")
                val list = if (ind == null) listOf("none") else (0 until ind.length()).map { ind.optString(it) }
                out.add(NavLane(list, l.optBoolean("valid", false)))
            }
            return out.ifEmpty { null }
        }

        private fun serverMessage(body: String): String? = try {
            JSONObject(body).optString("message").takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }
}
