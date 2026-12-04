package com.siro.nav

import com.siro.nav.engine.*
import com.siro.nav.models.*
import com.siro.nav.services.NavRouteException
import com.siro.nav.services.RoutingClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import java.util.Date

/** Fixes of 2026-12-04: Siro-only routing, maneuver positions, timing, reroute through stops. */
class SiroRoutingRerouteTest {

    // Real /api/maps/route answer: Amman, Zahran St. to the 5th circle area (16 steps).
    private val body = javaClass.getResource("/route_amman.json")!!.readText()

    @Test
    fun maneuverSitsAtTheStartOfItsInterval() {
        val route = RoutingClient.parseRoute(body)
        assertEquals(16, route.steps.size)
        for (step in route.steps) {
            val p = route.polyline[step.coordinateInterval[0]]
            assertEquals(p.latitude, step.lat, 1e-9)
            assertEquals(p.longitude, step.lng, 1e-9)
        }
        // The old parser put step i on polyline point i: step 5 (the roundabout) sat at point 5.
        val roundabout = route.steps[5]
        assertEquals(6, roundabout.maneuverType)
        assertEquals(3, roundabout.exitNumber)
        assertEquals(19, roundabout.coordinateInterval[0])
        assertTrue(route.totalDurationSeconds > 0)
    }

    @Test
    fun urlGoesToSiroWithProfileStopsAndHeading() {
        val cfg = NavConfig(apiKey = "k", vehicle = NavVehicle.BICYCLE)
        val url = RoutingClient.buildUrl(
            cfg, NavPoint(31.95, 35.91), NavPoint(31.96, 35.89),
            waypoints = listOf(NavPoint(31.955, 35.90)), headingDegrees = 370.0, speedKmh = 32.4
        )
        assertTrue(url.startsWith("https://map-saas.intaleqapp.com/api/maps/route?"))
        assertTrue(url.contains("profile=bike"))
        assertTrue(url.contains("stop1Lat=31.955&stop1Lng=35.9"))
        assertTrue(url.contains("heading=10"))
        assertTrue(url.contains("speed=32"))
        assertFalse(url.contains("osrm"))
        assertEquals(55.0, NavConfig(apiKey = "k").offRouteThresholdMeters, 0.0)
    }

    @Test
    fun badBodyIsAnError() {
        val e = assertThrows(NavRouteException::class.java) { RoutingClient.parseRoute("<html>502</html>") }
        assertEquals("ERR_BAD_RESPONSE", e.code)
    }

    /** Drives the real route at 40 km/h: steps advance in order, each turn is said "now" once, then arrival. */
    @Test
    fun drivingTheRouteAnnouncesEachTurnOnTime() {
        val route = RoutingClient.parseRoute(body)
        val engine = NavigationEngine(NavConfig(apiKey = "k"))
        val events = mutableListOf<NavEvent>()
        engine.listener = object : NavigationEngineListener {
            override fun onEvent(event: NavEvent) { events.add(event) }
        }
        assertTrue(engine.startNavigation(route))
        val fixes = NavRouteSimulator(route, speedKmh = 40.0).generateSimulatedFixes(1.0)

        // First 150 m: the straight at 0 m and the "continue" at 58 m are passed; the next step is
        // the right turn at 223 m. The old parser (step i on point i) was several steps ahead here.
        var fed = 0
        for (f in fixes) {
            engine.updateLocation(f); fed++
            val p = events.filterIsInstance<NavEvent.Progress>().lastOrNull() ?: continue
            if (route.totalDistanceMeters - p.remainingDistanceMeters >= 150.0) break
        }
        assertEquals(2, engine.currentStepIndex)
        assertEquals(2, route.steps[engine.currentStepIndex].maneuverType)

        fixes.drop(fed).forEach { engine.updateLocation(it) }
        assertTrue(events.any { it is NavEvent.Arrival })
        assertFalse(events.any { it is NavEvent.OffRoute })

        val now = events.filterIsInstance<NavEvent.Instruction>().filter { it.priority == 0 }
        // Each spoken maneuver gets one "now", except ones said as the tail of a chain.
        assertEquals(now.size, now.map { it.stepIndex }.distinct().size)
        assertTrue(now.size >= 5)
        for (i in now) assertTrue("now at ${i.distanceMeters} m", i.distanceMeters <= 50.0)
        val steps = events.filterIsInstance<NavEvent.Progress>().map { it.currentStepIndex }
        assertEquals(steps, steps.sorted())
    }

    @Test
    fun cameraWithoutLimitNeverFlagsOverspeed() {
        val t = CameraTracker()
        val cam = SpeedCamera("c", 0.0, 31.955, 35.91)
        val ev = t.checkCameras(NavPoint(31.9545, 35.91, speedKmh = 120.0), listOf(cam))
        assertEquals(1, ev.size)
        assertTrue(ev[0] is NavEvent.CameraWarning)
        assertTrue(t.checkCameras(NavPoint(31.9548, 35.91, speedKmh = 120.0), listOf(cam)).isEmpty())
    }

    @Test
    fun closeManeuversAreChained() {
        val a = NavStep(index = 0, instruction = "يمين", maneuverType = 2, lat = 31.95, lng = 35.91)
        val b = NavStep(index = 1, instruction = "يسار", maneuverType = -2, lat = 31.9505, lng = 35.91)
        val s = InstructionScheduler()
        val first = s.evaluate(a, 25.0, 30.0, b)!!
        assertEquals(-2, first.followUpManeuverType)
        assertTrue(s.isChained(1))
        assertNull(s.evaluate(b, 25.0, 30.0, null))
    }

    /** Leaving the route fetches a new one from the driver's spot, through the stop not reached yet. */
    @Test
    fun offRouteReroutesThroughPendingStops() {
        val route = RoutingClient.parseRoute(body)
        val calls = mutableListOf<Triple<NavPoint, List<NavPoint>, Double?>>()
        val client = object : RoutingClient(NavConfig(apiKey = "k")) {
            override suspend fun getRoute(
                origin: NavPoint, destination: NavPoint, lang: String,
                waypoints: List<NavPoint>, headingDegrees: Double?, speedKmh: Double?
            ): NavRoute {
                calls.add(Triple(origin, waypoints, headingDegrees))
                return route
            }
        }
        val nav = SiroNavController(null, NavConfig(apiKey = "k"), client, CoroutineScope(Dispatchers.Unconfined))
        var rerouted: NavRoute? = null
        nav.listener = object : SiroNavListener {
            override fun onInstructionChanged(instruction: NavEvent.Instruction) {}
            override fun onProgressUpdated(progress: NavEvent.Progress) {}
            override fun onSpeedExceeded(currentSpeed: Double, speedLimit: Double) {}
            override fun onCameraApproaching(camera: SpeedCamera, distance: Double) {}
            override fun onTripArrived(totals: com.siro.nav.billing.NavTripTotals) {}
            override fun onError(error: String) {}
            override fun onRerouted(route: NavRoute) { rerouted = route }
        }
        val stop = route.polyline[route.polyline.size / 2]
        assertTrue(nav.startNavigation(route, destination = route.polyline.last(), waypoints = listOf(stop)))

        val t0 = Date().time
        nav.updateLocation(route.polyline[0].copy(speedKmh = 30.0, timestamp = Date(t0)))
        // 300 m east of the start for 4 seconds, heading unknown (-1): derived from movement.
        for (i in 0..4) {
            nav.updateLocation(NavPoint(31.9539 + i * 0.0001, 35.9140, heading = -1.0, speedKmh = 30.0, timestamp = Date(t0 + 1000L + i * 1000L)))
        }
        assertEquals(1, calls.size)
        assertEquals(listOf(stop), calls[0].second)
        assertNotNull(calls[0].third)
        assertEquals(0.0, calls[0].third!!, 1.0) // moving north
        assertNotNull(rerouted)
        assertEquals(NavigationStatus.NAVIGATING, nav.engine.status)
        assertFalse(nav.isRerouting)
    }

    @Test
    fun failedRerouteTriesAgain() {
        val route = RoutingClient.parseRoute(body)
        var calls = 0
        val client = object : RoutingClient(NavConfig(apiKey = "k")) {
            override suspend fun getRoute(
                origin: NavPoint, destination: NavPoint, lang: String,
                waypoints: List<NavPoint>, headingDegrees: Double?, speedKmh: Double?
            ): NavRoute {
                calls++
                throw NavRouteException("ERR_NETWORK", "x")
            }
        }
        val nav = SiroNavController(null, NavConfig(apiKey = "k"), client, CoroutineScope(Dispatchers.Unconfined))
        nav.startNavigation(route)
        val t0 = Date().time
        for (i in 0..8) nav.updateLocation(NavPoint(31.9539, 35.9140, speedKmh = 0.0, timestamp = Date(t0 + i * 1000L)))
        assertTrue("calls=$calls", calls >= 2)
        assertEquals(NavigationStatus.NAVIGATING, nav.engine.status)
    }
}
