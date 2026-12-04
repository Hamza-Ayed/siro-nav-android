package com.siro.nav.engine

import com.siro.nav.billing.TelemetryCollector
import com.siro.nav.models.*
import java.util.Date
import kotlin.math.max

enum class NavigationStatus {
    IDLE,
    AUTHENTICATING,
    NAVIGATING,
    REROUTING,
    ARRIVED,
    ERROR
}

interface NavigationEngineListener {
    fun onEvent(event: NavEvent)
}

/**
 * Speed-based instruction timing, the same stages as siro_nav for Flutter: advance (up to
 * 500/900 m), prepare (180/350 m) and now (30 m or 3.5 s). A maneuver that follows within
 * 100 m and 7 s is said in the same sentence ("ثم ...") and stays silent on its own.
 *
 * Before 2026-12-04 each step was announced as soon as it became current, wherever the
 * vehicle was, and every 1 km/500/200/50 m threshold after it.
 */
class InstructionScheduler {
    private enum class Stage { NONE, ADVANCE, PREPARE, IMMEDIATE }

    private var lastStepIndex = -1
    private var stage = Stage.NONE
    private val chained = mutableSetOf<Int>()

    fun reset() {
        lastStepIndex = -1
        stage = Stage.NONE
        chained.clear()
    }

    /** True when [stepIndex] was already said as the tail of a chained announcement. */
    fun isChained(stepIndex: Int): Boolean = chained.contains(stepIndex)

    fun evaluate(
        currentStep: NavStep,
        distanceToStepMeters: Double,
        speedKmh: Double,
        nextStep: NavStep? = null
    ): NavEvent.Instruction? {
        if (lastStepIndex != currentStep.index) {
            lastStepIndex = currentStep.index
            stage = Stage.NONE
        }
        if (isChained(currentStep.index)) return null

        val gap = chainGap(currentStep, nextStep, speedKmh)
        val speedMps = max(5.0, speedKmh / 3.6)
        val seconds = distanceToStepMeters / speedMps

        fun build(priority: Int): NavEvent.Instruction {
            if (gap != null && nextStep != null) chained.add(nextStep.index)
            return instructionFor(currentStep, distanceToStepMeters, seconds.toInt(), priority,
                follow = if (gap != null) nextStep else null, gap = gap)
        }

        if (distanceToStepMeters <= 30.0 || (distanceToStepMeters < 50.0 && seconds <= 3.5)) {
            if (stage != Stage.IMMEDIATE) {
                stage = Stage.IMMEDIATE
                return build(0)
            }
            return null
        }
        val prepare = if (speedKmh > 70.0) 350.0 else 180.0
        if (distanceToStepMeters <= prepare && seconds <= 14.0) {
            if (stage == Stage.NONE || stage == Stage.ADVANCE) {
                stage = Stage.PREPARE
                return build(2)
            }
            return null
        }
        val advance = if (speedKmh > 80.0) 900.0 else 500.0
        if (distanceToStepMeters <= advance && seconds <= 35.0 && stage == Stage.NONE) {
            stage = Stage.ADVANCE
            return build(2)
        }
        return null
    }

    companion object {
        const val CHAIN_MAX_GAP_METERS = 100.0
        const val CHAIN_MAX_GAP_SECONDS = 7.0

        private fun isSpoken(sign: Int) = sign != 0 && sign != 5

        /** Gap in metres when [step] and [next] are said as one sentence, else null. */
        fun chainGap(step: NavStep, next: NavStep?, speedKmh: Double): Double? {
            if (next == null || !isSpoken(step.maneuverType) || !isSpoken(next.maneuverType)) return null
            if (next.maneuverType == 4) return null // arrival has its own clip
            val gap = NavPoint(latitude = step.lat, longitude = step.lng)
                .distanceTo(NavPoint(latitude = next.lat, longitude = next.lng))
            val speedMps = max(5.0, speedKmh / 3.6)
            return if (gap <= CHAIN_MAX_GAP_METERS && gap / speedMps <= CHAIN_MAX_GAP_SECONDS) gap else null
        }

        fun instructionFor(
            step: NavStep,
            distanceMeters: Double,
            timeSeconds: Int,
            priority: Int,
            follow: NavStep? = null,
            gap: Double? = null
        ) = NavEvent.Instruction(
            stepIndex = step.index,
            instruction = step.instruction,
            streetName = step.streetName,
            maneuverType = step.maneuverType,
            exitNumber = step.exitNumber,
            distanceMeters = distanceMeters,
            timeSeconds = timeSeconds,
            priority = priority,
            envNext = step.envNext,
            envVariant = step.envVariant,
            lanes = step.lanes,
            laneHint = step.laneHint,
            followUpManeuverType = follow?.maneuverType,
            followUpExitNumber = follow?.exitNumber,
            followUpGapMeters = gap,
            followUpEnvNext = follow?.envNext,
            followUpEnvVariant = follow?.envVariant
        )
    }
}

/**
 * Announces each camera once, within its alert distance. Overspeed is checked only when the
 * camera's limit is known (above 0). Before 2026-12-04 overspeed fired on every fix within
 * 300 m and a camera with no limit flagged any speed above 5 km/h.
 */
class CameraTracker {
    private val alertedCameraIds = mutableSetOf<String>()

    fun reset() {
        alertedCameraIds.clear()
    }

    fun checkCameras(
        currentPosition: NavPoint,
        cameras: List<SpeedCamera>,
        overspeedToleranceKmh: Double = 5.0
    ): List<NavEvent> {
        val events = mutableListOf<NavEvent>()
        for (cam in cameras) {
            if (alertedCameraIds.contains(cam.id)) continue
            val dist = currentPosition.distanceTo(NavPoint(latitude = cam.lat, longitude = cam.lng))
            if (dist <= cam.alertDistanceMeters) {
                alertedCameraIds.add(cam.id)
                events.add(NavEvent.CameraWarning(cam, dist))
                if (cam.speedLimitKmh > 0 && currentPosition.speedKmh > cam.speedLimitKmh + overspeedToleranceKmh) {
                    events.add(NavEvent.SpeedLimitExceeded(currentPosition.speedKmh, cam.speedLimitKmh))
                }
            }
        }
        return events
    }
}

/**
 * Headless turn-by-turn engine: snaps each fix to the route, moves through the steps, times the
 * instructions, and reports off-route, cameras and arrival. It does not fetch routes; the
 * controller answers [NavEvent.RerouteTriggered] with [updateRouteAfterReroute].
 */
class NavigationEngine(val config: NavConfig) {
    var listener: NavigationEngineListener? = null

    private val telemetryCollector = TelemetryCollector(config)
    private val instructionScheduler = InstructionScheduler()
    private val cameraTracker = CameraTracker()

    var status: NavigationStatus = NavigationStatus.IDLE
        private set
    var activeRoute: NavRoute? = null
        private set
    var currentStepIndex: Int = 0
        private set
    var lastKnownSegmentIndex: Int = 0
        private set
    /** Where to draw the vehicle: on the road when near it, else the raw fix. */
    var displayPoint: NavPoint? = null
        private set

    private var offRouteStartTime: Date? = null
    private var isRerouting = false

    val cumulativeDistanceMeters: Double
        get() = telemetryCollector.cumulativeDistanceMeters

    fun startNavigation(route: NavRoute): Boolean {
        status = NavigationStatus.AUTHENTICATING

        val trimmedKey = config.apiKey.trim()
        if (trimmedKey.isEmpty() || trimmedKey.contains(" ")) {
            status = NavigationStatus.ERROR
            listener?.onEvent(NavEvent.AuthError("ERR_INVALID_API_KEY", "Siro Maps API key is invalid or empty"))
            return false
        }

        if (route.isEmpty) {
            status = NavigationStatus.ERROR
            return false
        }

        activeRoute = route
        displayPoint = null
        currentStepIndex = 0
        lastKnownSegmentIndex = 0
        offRouteStartTime = null
        isRerouting = false
        instructionScheduler.reset()
        cameraTracker.reset()

        status = NavigationStatus.NAVIGATING

        route.steps.firstOrNull()?.let { first ->
            listener?.onEvent(
                InstructionScheduler.instructionFor(first, first.distanceMeters, first.durationSeconds.toInt(), 2)
            )
        }
        return true
    }

    fun updateLocation(rawPoint: NavPoint) {
        if (status != NavigationStatus.NAVIGATING) return
        val route = activeRoute ?: return

        telemetryCollector.recordPoint(rawPoint)

        if (rawPoint.accuracy > 40.0) {
            listener?.onEvent(NavEvent.GpsSignalDegraded(rawPoint.accuracy))
        }

        val snapped = MapMatcher.snapToPolyline(
            rawPoint = rawPoint,
            polyline = route.polyline,
            lastKnownSegmentIndex = lastKnownSegmentIndex
        )
        lastKnownSegmentIndex = snapped.segmentIndex

        // A poor fix wanders farther; give it room before calling it off-route.
        val threshold = config.offRouteThresholdMeters + if (rawPoint.accuracy > 15.0) 10.0 else 0.0
        if (snapped.crossTrackDistanceMeters > threshold) {
            displayPoint = rawPoint
            handleOffRoute(rawPoint, snapped.crossTrackDistanceMeters)
            return
        }

        offRouteStartTime = null
        // On the road only when actually on it; near the route but off the road (a car park)
        // the driver sees the real position.
        displayPoint = if (snapped.crossTrackDistanceMeters <= config.snapToRouteMeters) snapped.snappedPoint else rawPoint

        updateStepProgression(snapped.snappedPoint)

        route.polyline.lastOrNull()?.let { dest ->
            if (snapped.snappedPoint.distanceTo(dest) <= config.arrivalRadiusMeters) {
                status = NavigationStatus.ARRIVED
                listener?.onEvent(NavEvent.Arrival(snapped.snappedPoint, telemetryCollector.cumulativeDistanceMeters))
                stopNavigation()
                return
            }
        }

        val remainingDist = max(0.0, route.totalDistanceMeters - snapped.distanceAlongRouteMeters)
        val fraction = if (route.totalDistanceMeters > 0) {
            (snapped.distanceAlongRouteMeters / route.totalDistanceMeters).coerceIn(0.0, 1.0)
        } else 1.0
        // The route's own time, scaled to what is left (was a flat 40 km/h before 2026-12-04).
        val remainingSeconds = if (route.totalDistanceMeters > 0 && route.totalDurationSeconds > 0) {
            route.totalDurationSeconds * remainingDist / route.totalDistanceMeters
        } else remainingDist / 11.0

        val steps = route.steps
        val currentStep = if (currentStepIndex < steps.size) steps[currentStepIndex] else steps.lastOrNull()
        val distToManeuver = currentStep?.let {
            snapped.snappedPoint.distanceTo(NavPoint(latitude = it.lat, longitude = it.lng))
        } ?: remainingDist

        listener?.onEvent(
            NavEvent.Progress(
                rawPosition = rawPoint,
                snappedPosition = displayPoint ?: snapped.snappedPoint,
                distanceToNextManeuverMeters = distToManeuver,
                remainingDistanceMeters = remainingDist,
                remainingDurationSeconds = remainingSeconds.toInt(),
                currentSpeedKmh = rawPoint.speedKmh,
                currentStepIndex = currentStepIndex,
                progressFraction = fraction
            )
        )

        currentStep?.let { step ->
            val next = if (currentStepIndex + 1 < steps.size) steps[currentStepIndex + 1] else null
            instructionScheduler.evaluate(step, distToManeuver, rawPoint.speedKmh, next)?.let { listener?.onEvent(it) }
        }

        for (ev in cameraTracker.checkCameras(rawPoint, route.speedCameras, config.overspeedToleranceKmh)) {
            listener?.onEvent(ev)
        }
    }

    private fun handleOffRoute(rawPoint: NavPoint, deviationMeters: Double) {
        // GPS time, not the wall clock: a burst of buffered fixes does not count as seconds off-route.
        val now = rawPoint.timestamp
        val start = offRouteStartTime ?: now.also { offRouteStartTime = it }
        val elapsed = ((now.time - start.time) / 1000).toInt()

        listener?.onEvent(NavEvent.OffRoute(rawPoint, deviationMeters, elapsed))

        if (elapsed >= config.offRouteDebounceSeconds && !isRerouting) {
            isRerouting = true
            status = NavigationStatus.REROUTING
            listener?.onEvent(NavEvent.RerouteTriggered(rawPoint, "continuous_deviation_detected"))
        }
    }

    /** Moves past each maneuver passed within 25 m and announces the step that becomes current. */
    private fun updateStepProgression(snappedPoint: NavPoint) {
        val route = activeRoute ?: return
        if (route.steps.isEmpty()) return

        while (currentStepIndex < route.steps.size - 1) {
            val step = route.steps[currentStepIndex]
            if (snappedPoint.distanceTo(NavPoint(latitude = step.lat, longitude = step.lng)) >= 25.0) break
            currentStepIndex++
            if (instructionScheduler.isChained(currentStepIndex)) continue
            val next = route.steps[currentStepIndex]
            listener?.onEvent(
                InstructionScheduler.instructionFor(next, next.distanceMeters, next.durationSeconds.toInt(), 2)
            )
        }
    }

    /** Lets the engine ask for a new route again after a failed attempt. */
    fun rerouteFailed() {
        if (status == NavigationStatus.REROUTING) status = NavigationStatus.NAVIGATING
        isRerouting = false
        offRouteStartTime = null
    }

    fun updateRouteAfterReroute(newRoute: NavRoute) {
        activeRoute = newRoute
        currentStepIndex = 0
        lastKnownSegmentIndex = 0
        offRouteStartTime = null
        isRerouting = false
        status = NavigationStatus.NAVIGATING
        instructionScheduler.reset()
        cameraTracker.reset()
        listener?.onEvent(NavEvent.RerouteSuccess(newRoute))
        newRoute.steps.firstOrNull()?.let { first ->
            listener?.onEvent(
                InstructionScheduler.instructionFor(first, first.distanceMeters, first.durationSeconds.toInt(), 2)
            )
        }
    }

    fun stopNavigation() {
        if (status != NavigationStatus.ARRIVED) status = NavigationStatus.IDLE
        displayPoint = null
        isRerouting = false
        telemetryCollector.flush()
    }
}
