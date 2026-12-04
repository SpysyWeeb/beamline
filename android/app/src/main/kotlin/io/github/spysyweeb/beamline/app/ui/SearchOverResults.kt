package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.feature.search.ResultsUi

/**
 * Audit F10 (0.1.44, rule S11): a search opened from the bar over the results on the map (which ends them,
 * SearchController.open) puts them back when it closes without an answer or a pick. Pure, main thread only;
 * AppFlows drives it, as PreviewBack's P46 way back.
 */
internal class SearchOverResults {
    /** The results as SearchFeature.results gave them when the search opened, and whether they came from the "View all" grid. */
    data class Kept(val results: ResultsUi, val fromGrid: Boolean)

    private var layerId: Int? = null
    private var kept: Kept? = null

    /** The search layer [layerId] opened over [results] (null: none); stop results are never kept (item 51). */
    fun opened(layerId: Int, results: ResultsUi?, fromGrid: Boolean) {
        this.layerId = layerId
        kept = results?.takeIf { it.stop == null }?.let { Kept(it, fromGrid) }
    }

    /**
     * The search layer [layerId] closed without an answer (Back, its arrow): the results to put back, only for the
     * layer they were taken for and in IDLE or RESUME_OFFERED, and forgotten then; another layer keeps them.
     */
    fun closed(layerId: Int, phase: Phase): Kept? {
        if (layerId != this.layerId) return null
        val k = kept.takeIf { phase == Phase.IDLE || phase == Phase.RESUME_OFFERED }
        drop()
        return k
    }

    /** An answer, a pick, a trip, a link: the results stay ended. */
    fun drop() {
        layerId = null
        kept = null
    }
}
