package com.siro.nav.models

import java.util.Date
import kotlin.math.*

data class NavPoint(
    val latitude: Double,
    val longitude: Double,
    val heading: Double = 0.0,
    val speedKmh: Double = 0.0,
    val altitude: Double = 0.0,
    val accuracy: Double = 5.0,
    val timestamp: Date = Date()
) {
    fun distanceTo(other: NavPoint): Double {
        val earthRadiusMeters = 6371000.0
        val dLat = Math.toRadians(other.latitude - latitude)
        val dLng = Math.toRadians(other.longitude - longitude)

        val lat1 = Math.toRadians(latitude)
        val lat2 = Math.toRadians(other.latitude)

        val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(lat1) * cos(lat2) * sin(dLng / 2) * sin(dLng / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return earthRadiusMeters * c
    }

    fun bearingTo(other: NavPoint): Double {
        val lat1 = Math.toRadians(latitude)
        val lat2 = Math.toRadians(other.latitude)
        val dLng = Math.toRadians(other.longitude - longitude)

        val y = sin(dLng) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
        val initialBearing = Math.toDegrees(atan2(y, x))
        return (initialBearing + 360.0) % 360.0
    }
}

/** Kind of vehicle: sets the routing profile and the GPS distances (same values as siro_nav for Flutter). */
enum class NavVehicle(val routingProfile: String, val snapToRouteMeters: Double, val offRouteThresholdMeters: Double) {
    CAR("car", 20.0, 55.0),
    MOTORCYCLE("car", 15.0, 50.0),
    BICYCLE("bike", 12.0, 40.0),
    WALKING("foot", 10.0, 35.0)
}

data class NavConfig(
    val apiKey: String,
    /** Siro Maps API base, ending in /api. */
    val baseUrl: String = "https://map-saas.intaleqapp.com/api",
    val vehicle: NavVehicle = NavVehicle.CAR,
    /** Farther than this from the route, for [offRouteDebounceSeconds], requests a new route. */
    val offRouteThresholdMeters: Double = vehicle.offRouteThresholdMeters,
    /** Within this distance the vehicle is drawn on the road; farther, at its real GPS position. */
    val snapToRouteMeters: Double = vehicle.snapToRouteMeters,
    val offRouteDebounceSeconds: Int = 2,
    val overspeedToleranceKmh: Double = 5.0,
    val arrivalRadiusMeters: Double = 20.0,
    val language: String = "ar",
    val voiceGender: NavVoiceGender = NavVoiceGender.FEMALE,
    val telemetryBatchSize: Int = 10
)

enum class NavVoiceGender(val folder: String) { MALE("ar"), FEMALE("ar_female") }

/** One lane before a maneuver, left to right. [valid] lanes lead to the maneuver. */
data class NavLane(val indications: List<String>, val valid: Boolean)

data class NavStep(
    val index: Int,
    val instruction: String,
    val streetName: String = "",
    val maneuverType: Int = 0,
    val exitNumber: Int? = null,
    val distanceMeters: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val coordinateInterval: List<Int> = listOf(0, 0),
    /** `tunnel` or `bridge` when this maneuver leads into one. */
    val envNext: String? = null,
    /** `kobri` where a bridge is called "كوبري" (Egypt, Saudi Arabia). */
    val envVariant: String? = null,
    val lanes: List<NavLane>? = null,
    val laneHint: String? = null
)

/** [speedLimitKmh] 0 means unknown: the camera is announced, never flagged as overspeed. */
data class SpeedCamera(
    val id: String,
    val speedLimitKmh: Double,
    val lat: Double,
    val lng: Double,
    val alertDistanceMeters: Double = 300.0
)

data class NavRoute(
    val id: String,
    val routeName: String = "",
    val polyline: List<NavPoint>,
    val steps: List<NavStep> = emptyList(),
    val speedCameras: List<SpeedCamera> = emptyList(),
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double
) {
    val isEmpty: Boolean get() = polyline.isEmpty()
    val isNotEmpty: Boolean get() = polyline.isNotEmpty()
}
