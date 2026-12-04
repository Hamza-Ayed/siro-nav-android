# Changelog

## 0.2.0 (2026-12-04)

- Routes come only from Siro Maps. The silent fallback to the public OSRM demo server is removed;
  failures raise `NavRouteException` with a stable `code` and an Arabic `message`.
- Maneuvers sit at the start of their `interval` on the route. They were placed at polyline point
  *i*, so steps advanced within metres of the start and turns were announced at the wrong time.
- Rerouting: leaving the route for 2 s fetches a new route from the driver's position and heading,
  through the stops not reached yet. Before, the deviation was reported and nothing fetched a route.
- `SiroNavController.navigate(origin, destination, waypoints, fare)` fetches and starts in one call.
- `NavConfig.vehicle` (car, motorcycle, bicycle, walking) sets the routing profile and GPS distances
  (off-route 55 m for a car, was 30 m).
- Instruction timing ported from siro_nav for Flutter: advance, prepare and "now" stages by speed;
  close maneuvers chained into one sentence ("ثم ...").
- Voice: the full 247-clip packs (male and female), tunnels and bridges, roundabout exits, cameras
  with their limit, overspeed, rerouting and arrival. Several ids used before had no clip.
- Cameras: announced once within 300 m; overspeed only when the limit is known.
- Steps carry `envNext`, `envVariant`, `lanes` and `laneHint` from the server.
- `SiroNavView`: map tiles get the API key (place layers need it), arrows for every maneuver sign,
  the route is redrawn after a reroute, and the vehicle keeps moving while off the route.
- Tests: parsing a real route, driving it end to end, rerouting through stops, and an opt-in live
  test (`SIRO_LIVE_KEY=... ./gradlew :siro-nav:testDebugUnitTest --tests '*LiveApiTest*'`).
