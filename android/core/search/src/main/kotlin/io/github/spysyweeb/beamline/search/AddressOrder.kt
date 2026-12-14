package io.github.spysyweeb.beamline.search

/**
 * The order of house-number rows: pure functions and constants. [MultiPackSearch.merge] merges the leading rows of
 * several packs by [workingKm].
 */
object AddressOrder {
    /** An address point counts this much nearer than an estimate: it beats one unless the estimate is more than this nearer. */
    const val EXACT_CREDIT_KM = 5.0

    /** Two house-number rows with the same number within this distance are one house. */
    const val SAME_HOUSE_M = 200.0

    /** An estimate and an address point with the same number on streets of one family within this distance are one house. */
    const val SAME_FAMILY_M = 500.0

    /** At most this many rows lead ([SearchResult.lead] 1, 2, 3). */
    const val MAX_LEAD = 3

    /** Distance for the order: [km] minus the credit for an exact point; null without a distance. */
    fun workingKm(exact: Boolean, km: Double?): Double? = km?.let { if (exact) it - EXACT_CREDIT_KM else it }

    /** Street match (0 typed key or highway alternative, 1 compatible core, 2 near spelling), then working
     *  distance, then exact first; rows without a distance (after those with one): exact first, then as given. */
    fun <T> sorted(items: List<T>, match: (T) -> Int, exact: (T) -> Boolean, km: (T) -> Double?): List<T> =
        items.withIndex().sortedWith(compareBy(
            { match(it.value) },
            { if (km(it.value) == null) 1 else 0 },
            { workingKm(exact(it.value), km(it.value)) ?: 0.0 },
            { if (exact(it.value)) 0 else 1 },
            { it.index },
        )).map { it.value }
}
