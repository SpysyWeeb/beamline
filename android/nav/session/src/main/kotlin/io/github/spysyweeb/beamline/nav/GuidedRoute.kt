package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.routing.model.LatLon

/** The route being guided as a device beside the phone needs it (docs/comma-link.md, ROUTE). */
class GuidedRoute(
    /** 1 or higher, a new one for every route: the trip's first, each re-route, each change of the stops. */
    val id: Long,
    /** The whole route in driving order, the legs' lines one after another (Route.shape). */
    val shape: List<LatLon>,
    val turns: List<Turn>,
    /** The posted limit in km/h of each segment of [shape], one fewer than its points; null: not known. */
    val limitsKmh: List<Double?>,
) {
    /** A maneuver: the index into [shape] where it begins and its Valhalla type (ManeuverType.code). */
    data class Turn(val shapeIndex: Int, val type: Int)

    companion object {
        internal fun of(id: Long, geo: RouteGeometry, limits: SpeedLimits) = GuidedRoute(
            id = id,
            shape = geo.shape,
            turns = geo.route.maneuvers.mapIndexed { k, m -> Turn(geo.maneuverShapeIndex[k], m.type.code) },
            limitsKmh = List(geo.shape.size - 1) { limits.at(it) },
        )
    }
}
