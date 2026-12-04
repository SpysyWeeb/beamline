package io.github.spysyweeb.beamline.app.location

import io.github.spysyweeb.beamline.location.Heading
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest

/**
 * Audit F58 parts 5, 6 (0.1.44, rule K1a): the fast compass readings, collected from [headings] only while the map
 * [follow]s the compass and an activity of the app is started ([visible]); otherwise the sensor's listener is gone and
 * no reading moves the stopped map.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun compassReadings(follow: Flow<Boolean>, visible: Flow<Boolean>, headings: () -> Flow<Heading>): Flow<Heading> =
    combine(follow, visible) { f, v -> f && v }.distinctUntilChanged().flatMapLatest { if (it) headings() else emptyFlow() }
