package com.siro.nav

import android.content.Context
import android.location.Location
import com.siro.nav.billing.NavFareConfig
import com.siro.nav.billing.NavTripMeter
import com.siro.nav.billing.NavTripTotals
import com.siro.nav.engine.NavEvent
import com.siro.nav.engine.NavigationEngine
import com.siro.nav.engine.NavigationEngineListener
import com.siro.nav.engine.NavigationStatus
import com.siro.nav.models.NavConfig
import com.siro.nav.models.NavPoint
import com.siro.nav.models.NavRoute
import com.siro.nav.models.NavVoiceGender
import com.siro.nav.models.SpeedCamera
import com.siro.nav.services.NavRouteException
import com.siro.nav.services.RoutingClient
import com.siro.nav.voice.NavVoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Date

interface SiroNavListener {
    fun onInstructionChanged(instruction: NavEvent.Instruction)
    fun onProgressUpdated(progress: NavEvent.Progress)
    fun onSpeedExceeded(currentSpeed: Double, speedLimit: Double)
    fun onCameraApproaching(camera: SpeedCamera, distance: Double)
    fun onTripArrived(totals: NavTripTotals)
    fun onError(error: String)

    /** Every fix: where to draw the vehicle (on the road, or the raw fix when off it). */
    fun onVehicleMoved(position: NavPoint) {}
    /** The driver left the route and a new one is being fetched. */
    fun onRerouting(from: NavPoint) {}
    /** A new route replaced the old one; redraw it. */
    fun onRerouted(route: NavRoute) {}
    fun onRerouteFailed(code: String, message: String) {}
    fun onWaypointReached(index: Int) {}
}

/**
 * One navigation session.
 *
 * ```
 * val nav = SiroNavController(context, NavConfig(apiKey = key))
 * lifecycleScope.launch { nav.navigate(origin, destination, waypoints = listOf(stop)) }
 * // then feed GPS: nav.updateLocation(location)
 * ```
 *
 * [navigate] fetches the route from Siro Maps. When the driver leaves the route the controller
 * fetches a new one by itself, through the stops not reached yet, from the driver's position
 * and heading (before 2026-12-04 the engine reported the deviation and nothing fetched a route).
 *
 * Call [updateLocation] and the other methods from the main thread; listener calls arrive there.
 */
class SiroNavController(
    val context: Context?,
    val config: NavConfig,
    private val routingClient: RoutingClient = RoutingClient(config),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
) : NavigationEngineListener {

    val engine = NavigationEngine(config)
    val voiceEngine: NavVoiceEngine? = context?.let { NavVoiceEngine(it, config.voiceGender) }

    var listener: SiroNavListener? = null
    var isNavigating: Boolean = false
        private set
    var lastTripTotals: NavTripTotals? = null
        private set
    var currentInstruction: NavEvent.Instruction? = null
        private set
    var currentProgress: NavEvent.Progress? = null
        private set
    var activeError: String? = null
        private set
    var tripStartTime: Date? = null
        private set
    var isRerouting: Boolean = false
        private set

    val activeRoute: NavRoute?
        get() = engine.activeRoute

    /** Stops not reached yet, in order. A reroute goes through them. */
    var pendingWaypoints: List<NavPoint> = emptyList()
        private set
    private var waypointsReached = 0
    private var destination: NavPoint? = null
    private var tripMeter: NavTripMeter? = null
    private var motionAnchor: NavPoint? = null
    private var rerouteJob: Job? = null

    init {
        engine.listener = this
    }

    /**
     * Fetches the route from [origin] to [destination] through [waypoints] (up to 3) and starts
     * guidance. Throws [NavRouteException] when no route can be fetched.
     */
    suspend fun navigate(
        origin: NavPoint,
        destination: NavPoint,
        waypoints: List<NavPoint> = emptyList(),
        fare: NavFareConfig? = null
    ): NavRoute {
        val route = try {
            routingClient.getRoute(origin, destination, config.language, waypoints)
        } catch (e: NavRouteException) {
            activeError = e.message
            listener?.onError(e.message)
            throw e
        }
        startNavigation(route, fare, destination, waypoints)
        return route
    }

    /**
     * Starts guidance on a route you fetched yourself. Give [destination] (and [waypoints]) so
     * the controller can reroute; without it the route's last point is used.
     */
    fun startNavigation(
        route: NavRoute,
        fare: NavFareConfig? = null,
        destination: NavPoint? = null,
        waypoints: List<NavPoint> = emptyList()
    ): Boolean {
        tripMeter = fare?.let { NavTripMeter(it) }
        tripStartTime = Date()
        this.destination = destination ?: route.polyline.lastOrNull()
        pendingWaypoints = waypoints.take(3)
        waypointsReached = 0
        motionAnchor = null
        val started = engine.startNavigation(route)
        if (started) {
            isNavigating = true
            activeError = null
        }
        return started
    }

    fun stopNavigation() {
        rerouteJob?.cancel()
        rerouteJob = null
        isRerouting = false
        engine.stopNavigation()
        isNavigating = false
        pendingWaypoints = emptyList()
        voiceEngine?.stop()
    }

    /** Ends the session for good: also cancels the controller's coroutines. */
    fun dispose() {
        stopNavigation()
        scope.cancel()
    }

    fun setVoiceMuted(muted: Boolean) {
        voiceEngine?.isMuted = muted
    }

    fun setVoiceGender(gender: NavVoiceGender) {
        voiceEngine?.setGender(gender)
    }

    fun updateLocation(location: Location) {
        updateLocation(
            NavPoint(
                latitude = location.latitude,
                longitude = location.longitude,
                heading = if (location.hasBearing()) location.bearing.toDouble() else -1.0,
                speedKmh = if (location.hasSpeed()) location.speed * 3.6 else -1.0,
                altitude = location.altitude,
                accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else 5.0,
                timestamp = Date(location.time)
            )
        )
    }

    /** Feeds one fix. Heading or speed below 0 means unknown; they are then derived from movement. */
    fun updateLocation(raw: NavPoint) {
        if (!isNavigating) return
        val point = withMotion(raw)
        engine.updateLocation(point)

        pendingWaypoints.firstOrNull()?.let { stop ->
            if (stop.distanceTo(point) <= WAYPOINT_REACHED_METERS) {
                pendingWaypoints = pendingWaypoints.drop(1)
                val index = waypointsReached++
                listener?.onWaypointReached(index)
                onEvent(NavEvent.WaypointReached(index, point))
            }
        }

        if (isNavigating || engine.status == NavigationStatus.ARRIVED) {
            listener?.onVehicleMoved(engine.displayPoint ?: point)
        }
        tripMeter?.let { lastTripTotals = it.addFix(point) }
    }

    /** iOS-style unknown course/speed (-1) filled from the last fix that moved 3 m or more. */
    private fun withMotion(p: NavPoint): NavPoint {
        val anchor = motionAnchor
        var heading = p.heading
        var speed = p.speedKmh
        var moved = 0.0
        if (anchor != null) {
            moved = anchor.distanceTo(p)
            val seconds = (p.timestamp.time - anchor.timestamp.time) / 1000.0
            if (heading < 0 && moved >= MIN_MOVE_FOR_HEADING) heading = anchor.bearingTo(p)
            if (speed < 0 && seconds > 0 && seconds <= 30) speed = moved / seconds * 3.6
        }
        if (heading < 0) heading = anchor?.heading ?: 0.0
        if (speed < 0) speed = 0.0
        val fixed = p.copy(heading = heading, speedKmh = speed)
        if (anchor == null || moved >= MIN_MOVE_FOR_HEADING) motionAnchor = fixed
        return fixed
    }

    private fun reroute(from: NavPoint) {
        val dest = destination ?: run { engine.rerouteFailed(); return }
        isRerouting = true
        listener?.onRerouting(from)
        val moving = from.speedKmh >= 5
        rerouteJob = scope.launch {
            try {
                val route = routingClient.getRoute(
                    origin = from,
                    destination = dest,
                    lang = config.language,
                    waypoints = pendingWaypoints,
                    headingDegrees = if (moving) from.heading else null,
                    speedKmh = if (moving) from.speedKmh else null
                )
                if (isNavigating) engine.updateRouteAfterReroute(route)
            } catch (e: NavRouteException) {
                engine.rerouteFailed()
                onEvent(NavEvent.RerouteFailed(e.code, e.message))
            } catch (e: Exception) {
                engine.rerouteFailed()
                onEvent(NavEvent.RerouteFailed("ERR_NETWORK", "تعذر تحديث المسار."))
            } finally {
                isRerouting = false
            }
        }
    }

    override fun onEvent(event: NavEvent) {
        voiceEngine?.handleEvent(event)
        when (event) {
            is NavEvent.Instruction -> {
                currentInstruction = event
                listener?.onInstructionChanged(event)
            }
            is NavEvent.Progress -> {
                currentProgress = event
                listener?.onProgressUpdated(event)
            }
            is NavEvent.SpeedLimitExceeded -> listener?.onSpeedExceeded(event.currentSpeed, event.speedLimit)
            is NavEvent.CameraWarning -> listener?.onCameraApproaching(event.camera, event.distanceMeters)
            is NavEvent.RerouteTriggered -> reroute(event.deviationPoint)
            is NavEvent.RerouteSuccess -> listener?.onRerouted(event.newRoute)
            is NavEvent.RerouteFailed -> listener?.onRerouteFailed(event.code, event.message)
            is NavEvent.Arrival -> {
                isNavigating = false
                pendingWaypoints = emptyList()
                val totals = tripMeter?.totals ?: NavTripTotals(
                    distanceKm = engine.cumulativeDistanceMeters / 1000.0,
                    waitingMinutes = 0.0,
                    fare = 0.0,
                    currency = "JOD"
                )
                lastTripTotals = totals
                listener?.onTripArrived(totals)
            }
            is NavEvent.AuthError -> {
                activeError = event.message
                listener?.onError(event.message)
            }
            else -> {}
        }
    }

    companion object {
        const val WAYPOINT_REACHED_METERS = 60.0
        private const val MIN_MOVE_FOR_HEADING = 3.0
    }
}
