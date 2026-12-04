package com.siro.nav

import com.siro.nav.engine.*
import com.siro.nav.models.*
import com.siro.nav.services.NavRouteException
import com.siro.nav.services.RoutingClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Against the live Siro API. Skipped unless SIRO_LIVE_KEY is set:
 *   SIRO_LIVE_KEY=... ./gradlew :siro-nav:testDebugUnitTest --tests '*LiveApiTest*'
 */
class LiveApiTest {
    private val key = System.getenv("SIRO_LIVE_KEY") ?: ""
    private val a = NavPoint(31.9539, 35.9106)
    private val b = NavPoint(31.9870, 35.8710)

    @Test
    fun routeWithStopDrivesToArrival() = runBlocking {
        assumeTrue(key.isNotBlank())
        val client = RoutingClient(NavConfig(apiKey = key))
        val stop = NavPoint(31.9700, 35.8950)
        val route = client.getRoute(a, b, waypoints = listOf(stop))
        assertTrue(route.steps.size > 3)
        assertTrue(route.polyline.first().distanceTo(a) < 300)
        assertTrue(route.polyline.minOf { it.distanceTo(stop) } < 60)

        val engine = NavigationEngine(NavConfig(apiKey = key))
        val events = mutableListOf<NavEvent>()
        engine.listener = object : NavigationEngineListener { override fun onEvent(event: NavEvent) { events.add(event) } }
        engine.startNavigation(route)
        NavRouteSimulator(route, 50.0).generateSimulatedFixes(1.0).forEach { engine.updateLocation(it) }
        assertTrue(events.any { it is NavEvent.Arrival })
        assertFalse(events.any { it is NavEvent.RerouteTriggered })
        println("live: ${route.totalDistanceMeters.toInt()} m, ${route.steps.size} steps, " +
            "${events.count { it is NavEvent.Instruction }} instructions")
    }

    @Test
    fun bikeAndHeadingAreAccepted() = runBlocking {
        assumeTrue(key.isNotBlank())
        val car = RoutingClient(NavConfig(apiKey = key)).getRoute(a, b)
        val bike = RoutingClient(NavConfig(apiKey = key, vehicle = NavVehicle.BICYCLE)).getRoute(a, b, headingDegrees = 90.0, speedKmh = 20.0)
        assertTrue("bike ${bike.totalDurationSeconds}s vs car ${car.totalDurationSeconds}s", bike.totalDurationSeconds > car.totalDurationSeconds * 1.5)
    }

    @Test
    fun wrongKeyIsAnErrorNotAnotherProvider() = runBlocking {
        assumeTrue(key.isNotBlank())
        val e = try {
            RoutingClient(NavConfig(apiKey = "siro_live_commercial_eval_key")).getRoute(a, b); null
        } catch (e: NavRouteException) { e }
        assertNotNull("a fake key must not produce a route", e)
        assertEquals("ERR_UNAUTHORIZED_API_KEY", e!!.code)
    }
}
