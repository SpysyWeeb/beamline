package io.github.spysyweeb.beamline.app.map

/**
 * Audit F61 (0.1.43): which composed style the map loads, and what a failed load does. A style is loaded with the
 * own-changes layer injected (OwnLayer); when MapLibre refuses it, the same style is tried once more without that
 * layer; when that fails too the map says so ("The map could not be shown.") and the style is forgotten, so the same
 * style asked again later is loaded again. A style counts as shown only once its load ended well. Plain Kotlin.
 */
class StyleLoads {
    enum class Step {
        /** Load the style with the own-changes layer. */
        WITH_OWN,
        /** Load the style as composed, without the own-changes layer. */
        PLAIN,
        /** Nothing to do: the style is shown, or is loading. */
        SKIP,
        /** Both loads failed: the failed-map card. */
        FAILED,
    }

    private var shown: String? = null
    private var loading: String? = null
    private var plain = false

    /** A composed style ([styleJson]) is to be shown. */
    @Synchronized
    fun next(styleJson: String): Step {
        if (styleJson == loading || styleJson == shown) return Step.SKIP
        loading = styleJson
        plain = false
        return Step.WITH_OWN
    }

    /** The load of [styleJson] ended well. */
    @Synchronized
    fun loaded(styleJson: String) {
        if (styleJson == loading) shown = styleJson
    }

    /** MapLibre could not load the style asked last: what to do. */
    @Synchronized
    fun failed(): Step {
        if (loading == null || loading == shown) return Step.SKIP   // nothing asked (MapLibre's listener also fires for other loads)
        if (!plain) {
            plain = true
            return Step.PLAIN
        }
        // both failed: forgotten, so the same style asked again is loaded again
        loading = null
        shown = null
        plain = false
        return Step.FAILED
    }

    /** A load is waiting for its answer, and it is the one with the own-changes layer ([plain] false). */
    @Synchronized
    fun pending(): Boolean = loading != null && loading != shown

    @Synchronized
    fun isPlain(): Boolean = plain

    companion object {
        const val FAILED_TEXT = "The map could not be shown."
    }
}
