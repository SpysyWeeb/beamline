package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.search.address.AddressIndex
import io.github.spysyweeb.beamline.search.address.AddressNormalizer
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The fingerprint check at open, SearchHub and MultiPackSearch (docs/architecture.md 2.11, 3.8
 * S3-S5, 5.1 S "Done when"). Pure tests first; then track P's PA and OH search files of
 * data/r3-packs (announced on the board in p-search-files.md), skipped (or failed in strict mode)
 * when they are missing.
 */
class MultiPackTest {
    companion object {
        val r3Packs = File(TestEnv.repoRoot, "data/r3-packs")
        val paFile = File(r3Packs, "pa-search.sqlite")
        val ohFile = File(r3Packs, "oh-search.sqlite")
        const val P_FINGERPRINT = "97c8d281115ec4d4b186051b18efe3f15bb5b1c74d60902854665f83d228d73a"
        const val RANKING = "989553d1507d63aebc9c4ab0e52d22abd789f541130070693483a73ef7dfbbfb"
        val PA_BOUNDS = Bounds(-80.52109, 39.71977, -74.68967, 42.51613)   // the search meta bbox
        val OH_BOUNDS = Bounds(-84.82034, 38.40314, -80.51896, 42.32469)

        val ERIE = GeoPoint(42.1292, -80.0851)
        val CONNEAUT = GeoPoint(41.9476, -80.5545)
        val HARRISBURG = GeoPoint(40.2732, -76.8867)
        val CLEVELAND = GeoPoint(41.4993, -81.6944)
        val LONDON = GeoPoint(51.5074, -0.1278)
        val LINE = GeoPoint(41.2278, -80.5191)   // South State Line Road, in both packs

        fun pack(id: String, state: String, bounds: Bounds, search: File?, ranking: String? = RANKING, problem: String? = null) = PackInfo(
            packId = id, name = state, state = state, osmSnapshot = "2026-11-14", bounds = bounds, attribution = "OpenStreetMap",
            folder = "packs/$id", mapFile = "packs/$id/map.pmtiles", mapMinZoom = 0, mapMaxZoom = 14,
            searchFile = search?.absolutePath, addressesFile = null, addressesSkipped = true, searchProblem = problem,
            searchRankingSha256 = ranking, inRoutingSet = true, verified = true, bytesOnDisk = 0,
        )

        fun row(id: Long, title: String, lat: Double, lon: Double, score: Double, kind: SearchResult.Kind = SearchResult.Kind.POI) =
            SearchResult(id, kind, title, "", null, null, lat, lon, null, null, null, score, "test", null)

        fun answer(vararg rows: SearchResult) = SearchResponse("q", emptyList(), rows.toList(), 1.0, false, false)

        /** A made-up house-number row: an address point ([exact]) or an estimate, [km] from the position, with its [lead]. */
        fun house(id: Long, lat: Double, lon: Double, score: Double, km: Double?, exact: Boolean, lead: Int?, title: String = "12 Example Street",
                  inPlace: Boolean? = null) =
            SearchResult(id, SearchResult.Kind.ADDRESS, title, "Exampleton", null, null, lat, lon, km, null,
                AddressInfo("12", "Example Street", if (exact) AddressInfo.Accuracy.POINT else AddressInfo.Accuracy.INTERPOLATED),
                score, "test", "address", inPlace = inPlace, lead = lead)

        /**
         * A made-up house the engine located: a street row with an address point ([exact]; else an estimate, the row shown
         * for the whole number of a typed letter number), [km] from the position, with its [lead].
         */
        fun located(id: Long, lat: Double, lon: Double, score: Double, km: Double?, lead: Int?, inPlace: Boolean? = null, exact: Boolean = true) =
            SearchResult(id, SearchResult.Kind.STREET, "Example Street", "Exampleton", "residential", "Street", lat, lon, km, null,
                AddressInfo("12", "Example Street", if (exact) AddressInfo.Accuracy.POINT else AddressInfo.Accuracy.INTERPOLATED),
                score, "test", "exact", inPlace = inPlace, lead = lead)

        fun needPacks() = TestEnv.need(paFile.isFile && ohFile.isFile, "data/r3-packs/{pa,oh}-search.sqlite missing (track P's first wave)")
    }

    // ---------------------------------------------------------------- the state named after a town
    private val words = listOf("quokka", "museum", "ohio")
    private val exampleton = NamedPlace("Exampleton", 41.0, -80.6)
    private val twoStates = listOf(pack("us-pa", "PA", PA_BOUNDS, null), pack("us-oh", "OH", OH_BOUNDS, null))

    /** Pennsylvania's answer (it read another place of the name) and Ohio's, whose state the text names; what [MultiPackSearch.ofNamedState] makes of them. */
    private fun namedOhio(vararg ohio: SearchResult, place: NamedPlace? = exampleton, what: String? = "diner", again: List<SearchResult>? = null):
        Pair<List<Pair<PackInfo, SearchResponse>>, List<Triple<String, String, NamedPlace?>>> {
        val pa = answer(row(1, "Diner of the wrong town", 40.0, -76.0, 9.0).copy(inPlace = true)).copy(namedPlace = NamedPlace("Ohio", 40.0, -76.0))
        val oh = answer(*ohio).copy(query = "quokka museum ohio", namedPlace = place, ownState = true, what = what, upToState = words)
        val asked = ArrayList<Triple<String, String, NamedPlace?>>()
        return MultiPackSearch.ofNamedState(twoStates.zip(listOf(pa, oh))) { p, w, at ->
            asked += Triple(p.packId, w, at)
            again
        } to asked
    }

    @Test
    fun theNamedStatesRowsAreUsedAloneWhenOneLiesInThePlace() {
        val near = row(2, "Example Diner", 41.0, -80.6, 1.0).copy(inPlace = true)
        val far = row(3, "Far Diner", 41.3, -80.6, 1.0).copy(inPlace = false)
        val (used, asked) = namedOhio(far, near)
        assertEquals(listOf("us-oh"), used.map { it.first.packId })
        assertEquals(0, asked.size, "no pack is asked twice")
        // only the town was typed: the town itself is the answer
        val town = row(4, "Exampleton", 41.0, -80.6, 1.0, SearchResult.Kind.PLACE)
        assertEquals(listOf("us-oh"), namedOhio(town, place = null, what = null).first.map { it.first.packId })
        // no asked pack's state is named: every answer, untouched
        val plain = twoStates.map { it to answer(near) }
        assertEquals(plain, MultiPackSearch.ofNamedState(plain) { _, _, _ -> error("asked again") })
    }

    @Test
    fun aNearerRowAcrossTheStateLineShowsWhenThePlaceHasNone() {
        val far = row(3, "Far Diner", 41.3, -80.6, 1.0).copy(inPlace = false)
        val across = row(5, "Diner across the line", 41.0, -80.5, 1.0)
        val (used, asked) = namedOhio(far, again = listOf(across))
        assertEquals(listOf(Triple("us-pa", "diner", exampleton)), asked, "the other pack is asked for the diner, around the place")
        val (rows, _) = MultiPackSearch.merge(used, 100.0, 10)
        assertEquals(setOf(3L, 5L), rows.map { it.result.id }.toSet())
        val place = used.firstNotNullOfOrNull { it.second.namedPlace }
        assertEquals(exampleton, place, "the named state's place, not the first asked pack's")
        val shaped = ListRule.shaped(MultiSearchResponse("q", rows.map { it.copy(result = it.result.copy(tier = "category")) },
            emptyList(), true, null, false, 1.0, place), SearchAppRules.bundled())
        assertEquals(listOf(5L, 3L), shaped.results.map { it.result.id }, "the nearer one first, measured from the place")
        assertTrue(ListRule.noneIn(shaped), "None in Exampleton. Nearest shown.")
        // the state named has no row at all; the other pack cannot be asked again: its own rows, none of them in the place
        val (left, _) = namedOhio(again = null)
        assertEquals(listOf<Boolean?>(false), left.flatMap { it.second.results }.map { it.inPlace })
        assertEquals(exampleton, left.firstNotNullOfOrNull { it.second.namedPlace })
    }

    /**
     * A pack that does not know the brand answers with rows that only share a word: the town itself, its city hall. They
     * score more than a branch some way off, so beside one they would lead the list and say that the town has it. Asked
     * around the place it answers with guessed spellings, names one letter off, which score more still.
     */
    @Test
    fun rowsThatShareAWordOrAreAGuessGoWhenAnotherPackHasTheThing() {
        fun listed(used: List<Pair<PackInfo, SearchResponse>>) = ListRule.shaped(MultiSearchResponse("q", MultiPackSearch.merge(used, 100.0, 100).first,
            emptyList(), true, null, false, 1.0, exampleton), SearchAppRules.bundled())
        val town = row(4, "Exampleton", 41.0, -80.6, 1.02, SearchResult.Kind.PLACE).copy(inPlace = true, tier = "any_word")
        val halls = (10L..20L).map { row(it, "Exampleton Hall $it", 41.0, -80.6, 0.85).copy(inPlace = true, tier = "any_word") }
        val branch = row(5, "Example Mart", 41.0, -80.4, 0.82).copy(tier = "brand")
        val shown = listed(namedOhio(town, *halls.toTypedArray(), what = "example mart", again = listOf(branch)).first)
        assertEquals(listOf(5L), shown.results.map { it.result.id })
        assertTrue(ListRule.noneIn(shown), "None in Exampleton. Nearest shown.")
        // the other way round: the state named has a branch out of the town, the other pack does not know the brand
        val own = listed(namedOhio(branch.copy(inPlace = false), what = "example mart", again = listOf(town)).first)
        assertEquals(listOf(5L), own.results.map { it.result.id })
        assertTrue(ListRule.noneIn(own))
        // guessed spellings of the other pack: alone they would lead, and a list no branch leads is cut to its ten best
        val guesses = listOf("fuzzy", "fuzzy_word", "fuzzy_prefix").flatMapIndexed { i, tier ->
            (0L..3L).map { row(30 + 4 * i + it, "Exemple Mart $i$it", 41.0, -80.5 + it / 100.0, 1.27).copy(tier = tier) }
        }
        val near = branch.copy(score = 1.12, inPlace = false)
        val led = listed(namedOhio(near, what = "example mart", again = guesses).first)
        assertEquals(listOf(5L), led.results.map { it.result.id })
        assertTrue(ListRule.noneIn(led))
        // a guess of the branch's own name is a branch its pack knows only by name: it is listed as one, the nearest first
        val byName = row(50, "EXAMPLE MART", 41.0, -80.58, 1.27).copy(inPlace = false, tier = "fuzzy")
        val fartherByName = byName.copy(id = 51, lon = -80.2, tier = "fuzzy_word")
        val sameName = listed(namedOhio(fartherByName, byName, guesses[0].copy(inPlace = false), what = "exmple mart", again = listOf(near)).first)
        assertEquals(listOf(50L, 5L, 51L), sameName.results.map { it.result.id })
        assertTrue(ListRule.noneIn(sameName))
        assertEquals(listOf(5L, 51L), listed(namedOhio(fartherByName, what = "exmple mart", again = listOf(near)).first).results.map { it.result.id })
        // a town of that name is another thing
        val townOfTheName = byName.copy(kind = SearchResult.Kind.PLACE)
        assertEquals(listOf(5L), listed(namedOhio(townOfTheName, what = "exmple mart", again = listOf(near)).first).results.map { it.result.id })
        // the state named has the guess in the town itself: the place meant, misspelled, and its rows are used alone
        val meant = listed(namedOhio(guesses[0].copy(inPlace = true), what = "example mart", again = listOf(near)).first)
        assertEquals(listOf(30L), meant.results.map { it.result.id })
        // no pack has it as a brand or a category: the guess stays beside the names
        val names = listed(namedOhio(near.copy(tier = "prefix"), what = "example mart", again = listOf(guesses[0])).first)
        assertEquals(setOf(5L, 30L), names.results.map { it.result.id }.toSet())
        // the other pack has only a name like it: a place in the town, one word off, is not lost
        val name = row(6, "Example Mart Hall", 41.0, -80.4, 1.3).copy(tier = "prefix")
        assertEquals(setOf(6L, 4L), listed(namedOhio(town, what = "example mart", again = listOf(name)).first).results.map { it.result.id }.toSet())
        // no pack has it: the rows that share a word are all there is
        assertEquals(setOf(4L, 10L), listed(namedOhio(town, what = "example mart", again = listOf(halls[0])).first).results.map { it.result.id }.toSet())
    }

    /** "quokka museum ohio", no town typed: Ohio's rows alone when it has one, all when it has none or when the words are a name in Pennsylvania. */
    @Test
    fun withoutAPlaceTheNamedStateAnswersAloneWhenItHasTheThing() {
        val museum = row(2, "Quokka Museum", 41.0, -80.6, 1.0).copy(tier = "exact")
        assertEquals(listOf("us-oh"), namedOhio(museum, place = null, what = null).first.map { it.first.packId })
        for (tier in listOf("any_word", "fuzzy", "fuzzy_word", "fuzzy_prefix")) {
            val (used, asked) = namedOhio(museum.copy(tier = tier), place = null, what = null)
            assertEquals(listOf("us-pa", "us-oh"), used.map { it.first.packId }, tier)
            assertEquals(0, asked.size, "nothing to ask again for")
            assertTrue(used.any { it.second.ownState })
        }
        // a guess with the name of a branch of Pennsylvania's is the thing, known in Ohio only by its name; another name, a street or a shared word is not
        val branch = row(5, "QUOKKA MUSEUM", 41.0, -80.5, 1.12).copy(tier = "brand")
        val guess = museum.copy(tier = "fuzzy")
        for ((guessed, used) in listOf(guess to listOf(2L), guess.copy(title = "Quokka Hall") to listOf(5L, 2L),
            guess.copy(kind = SearchResult.Kind.STREET) to listOf(5L, 2L), guess.copy(tier = "any_word") to listOf(5L, 2L))) {
            val both = twoStates.zip(listOf(answer(branch), answer(guessed).copy(query = "qokka museum ohio", ownState = true, upToState = listOf("qokka", "museum", "ohio"))))
            assertEquals(used, MultiPackSearch.ofNamedState(both) { _, _, _ -> error("asked again") }.flatMap { it.second.results }.map { it.id }, guessed.toString())
        }
        fun beside(vararg pa: SearchResult) = MultiPackSearch.ofNamedState(
            twoStates.zip(listOf(answer(*pa), answer(museum).copy(query = "Quokka Museum, Ohio", ownState = true, upToState = words)))) { _, _, _ -> error("asked again") }
        val name = row(1, "Quokka Museum Ohio", 41.0, -80.4, 1.2)
        for (tier in listOf("exact", "prefix", "word_prefix", "contains")) {
            val used = beside(name.copy(tier = tier))
            assertEquals(listOf(1L, 2L), used.flatMap { it.second.results }.map { it.id }, tier)
            assertTrue(used.none { it.second.ownState }, "the words are a name: no state is named")
        }
        // rows that share a word, a shop of a chain, and a name without the state's word are no such name
        assertEquals(listOf("us-oh"), beside(name.copy(tier = "any_word"), name.copy(tier = "brand"), museum).map { it.first.packId })
        // a country after the state's word: Pennsylvania is asked again without it, and its name is found
        val copied = twoStates.zip(listOf(answer(name.copy(tier = "any_word")), answer(museum).copy(query = "Quokka Museum, Ohio, USA", ownState = true, upToState = words)))
        val used = MultiPackSearch.ofNamedState(copied) { p, text, at ->
            assertEquals(Triple("us-pa", "quokka museum ohio", null), Triple(p.packId, text, at))
            listOf(name.copy(tier = "exact"))
        }
        assertEquals(listOf(1L, 2L), used.flatMap { it.second.results }.map { it.id })
        assertEquals(listOf("us-oh"), MultiPackSearch.ofNamedState(copied) { _, _, _ -> null }.map { it.first.packId }, "the pack cannot be asked again")
    }

    // ---------------------------------------------------------------- fingerprint
    @Test
    fun fingerprintOfThisPortEqualsTheBuilders() {
        assertEquals(1482, AddrKeyFingerprint.bundledSpellings().size)
        assertEquals(P_FINGERPRINT, AddrKeyFingerprint.app())
        val lines = File(r3Packs, "key-fingerprint-lines.txt")
        if (lines.isFile) {
            val n = AddressNormalizer()
            val mine = AddrKeyFingerprint.lines(AddrKeyFingerprint.bundledSpellings()) { n.streetKey(it) }
            val theirs = lines.readText(Charsets.UTF_8).split("\n").dropLast(1).map { it + "\n" }
            assertEquals(theirs.size, mine.size)
            for (i in mine.indices) assertEquals(theirs[i], mine[i], "line ${i + 1}")
        }
        // any change of the key changes the fingerprint
        val n = AddressNormalizer()
        assertFalse(P_FINGERPRINT == AddrKeyFingerprint.compute(AddrKeyFingerprint.bundledSpellings()) { n.streetKey(it) + " " })
    }

    // ---------------------------------------------------------------- S3
    @Test
    fun packsAsked() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val both = listOf(oh, pa)
        fun ask(p: GeoPoint?) = MultiPackSearch.packsToAsk(both, p, 50.0).map { it.packId }
        assertEquals(listOf("us-pa", "us-oh"), ask(ERIE))            // Ohio is 36 km from Erie: asked, Pennsylvania first
        assertEquals(listOf("us-oh", "us-pa"), ask(CONNEAUT))        // in Ohio, 3 km from the line
        assertEquals(listOf("us-pa"), ask(HARRISBURG))
        assertEquals(listOf("us-oh"), ask(CLEVELAND))                // 98 km from Pennsylvania's box
        assertEquals(listOf("us-pa"), ask(LONDON))                   // none within 50 km: the nearest
        assertEquals(listOf("us-oh", "us-pa"), ask(null))            // no position: all, by pack id
        assertEquals(emptyList<String>(), MultiPackSearch.packsToAsk(emptyList(), ERIE, 50.0))
        assertEquals(0.0, MultiPackSearch.distanceToBoundsKm(ERIE, pa))
        assertTrue(MultiPackSearch.distanceToBoundsKm(ERIE, oh) in 30.0..40.0)
    }

    // ---------------------------------------------------------------- S4
    @Test
    fun mergeByScoreOrPackFirst() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(row(1, "Sheetz", 42.10, -80.10, 0.9), row(2, "Citgo", 42.11, -80.11, 0.5))
        val b = answer(row(3, "Shell", 41.95, -80.55, 0.7), row(4, "Sunoco", 41.96, -80.56, 0.4))
        val (byScore, merged) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertTrue(merged)
        assertEquals(listOf(1L, 3L, 2L, 4L), byScore.map { it.result.id })
        assertEquals(listOf("us-pa", "us-oh", "us-pa", "us-oh"), byScore.map { it.packId })
        // another ranking hash (or an unknown one): the pack containing the position first, then the other
        val ohOther = pack("us-oh", "OH", OH_BOUNDS, null, ranking = "0".repeat(64))
        val (first, merged2) = MultiPackSearch.merge(listOf(pa to a, ohOther to b), 100.0, 10)
        assertFalse(merged2)
        assertEquals(listOf(1L, 2L, 3L, 4L), first.map { it.result.id })
        assertFalse(MultiPackSearch.merge(listOf(pa to a, pack("us-oh", "OH", OH_BOUNDS, null, ranking = null) to b), 100.0, 10).second)
        // limit
        assertEquals(3, MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 3).first.size)
    }

    @Test
    fun duplicatesKeepTheHigherScore() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val north80m = 41.2278 + 80.0 / 111195.0
        val a = answer(row(1, "South State Line Road", 41.2278, -80.5191, 0.8, SearchResult.Kind.STREET))
        val b = answer(
            row(2, "SOUTH STATE LINE ROAD!", north80m, -80.5191, 0.95, SearchResult.Kind.STREET),                       // same folded title, 80 m
            row(3, "South State Line Road", 41.2278 - 150.0 / 111195.0, -80.5191, 0.7, SearchResult.Kind.STREET),        // 150 m: another
            row(4, "South State Line Road", 41.2278, -80.5191, 0.6, SearchResult.Kind.POI),                              // another kind
        )
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(2L, 3L, 4L), rows.map { it.result.id })
        // pack-first: the higher score replaces the first seen in its place
        val (rows2, _) = MultiPackSearch.merge(listOf(pa to a, pack("us-oh", "OH", OH_BOUNDS, null, ranking = "x") to b), 100.0, 10)
        assertEquals(listOf(2L, 3L, 4L), rows2.map { it.result.id })
        assertEquals("us-oh", rows2[0].packId)
    }

    // ---------------------------------------------------------------- leading address rows
    @Test
    fun aLeadingRowOfTheSecondPackStandsAboveAHigherScoringStreetOfTheFirst() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val a = answer(row(1, "Example Street", 41.30, -80.40, 1.9, SearchResult.Kind.STREET), row(2, "Example Market", 41.31, -80.41, 0.8))
        val b = answer(house(3, 41.20, -80.60, 1.2, 4.0, exact = true, lead = 1), row(4, "Example Park", 41.21, -80.61, 0.5))
        // merged by score, and pack by pack (another ranking): the leading row first either way, the others as before
        for (oh in listOf(pack("us-oh", "OH", OH_BOUNDS, null), pack("us-oh", "OH", OH_BOUNDS, null, ranking = "x"))) {
            val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
            assertEquals(listOf(3L, 1L, 2L, 4L), rows.map { it.result.id })
            assertEquals("us-oh", rows[0].packId)
            assertEquals(listOf(1, null, null, null), rows.map { it.result.lead })
        }
    }

    @Test
    fun atMostThreeLead() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(
            house(11, 41.10, -80.10, 1.5, 9.0, exact = false, lead = 1),
            house(12, 41.20, -80.20, 1.4, 1.0, exact = false, lead = 2),
            row(13, "Example Street", 41.30, -80.30, 1.3, SearchResult.Kind.STREET),
        )
        val b = answer(
            house(21, 41.40, -80.40, 1.1, 6.0, exact = true, lead = 1),
            house(22, 41.50, -80.50, 1.0, 20.0, exact = true, lead = 2),
            row(23, "Example Road", 41.60, -80.60, 0.2, SearchResult.Kind.STREET),
        )
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // the packs' leading rows merged by distance less 5 km for an exact point (21: 1 km; 11: 9 km; 22: 15 km), each
        // pack's in its own order (12 after 11, though nearer); the fourth is an ordinary row, by score among the others
        assertEquals(listOf(21L, 11L, 12L, 13L, 22L, 23L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, 3, null, null, null), rows.map { it.result.lead })
        // renumbering changes nothing else of a row
        assertEquals(a.results[0].copy(lead = 2), rows[1].result)
        assertEquals(b.results[1].copy(lead = null), rows[4].result)
    }

    @Test
    fun theRowKeptLastSurvivesTheLimit() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val ordinary = (1..12).map { row(it.toLong(), "Example Place $it", 41.0 + it * 0.01, -80.0, 2.0 - it * 0.1) }
        val last = SearchResult.LEAD_LAST
        val a = answer(*(ordinary + house(30, 41.50, -80.50, 0.01, 30.0, exact = true, lead = last, title = "12 Example Road")).toTypedArray())
        val b = answer(
            house(31, 41.60, -80.60, 0.02, 12.0, exact = false, lead = last),
            // the same house as 31 (40 m off), scored higher: the row kept last stays, its double goes
            house(32, 41.60 + 40.0 / 111195.0, -80.60, 1.95, 12.0, exact = false, lead = null),
        )
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // of the two rows kept last only the nearer (31, 12 km) stays, and it stays inside the ten
        assertEquals((1L..9L).toList() + 31L, rows.map { it.result.id })
        assertEquals(last, rows.last().result.lead)
        val (all, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 100)
        assertEquals((1L..12L).toList() + 31L, all.map { it.result.id })
        // the words name a town next to 30: the nearer to that town stays (31 goes, and its double is an ordinary row)
        val town = NamedPlace("Exampleton", 41.50, -80.51)
        val (named, _) = MultiPackSearch.merge(listOf(pa to a.copy(namedPlace = town), oh to b.copy(namedPlace = town)), 100.0, 10)
        assertEquals(listOf(32L) + (1L..8L).toList() + 30L, named.map { it.result.id })
    }

    @Test
    fun aLeadingRowIsNeverDroppedAsADouble() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val at = 41.20
        val a = answer(house(1, at, -80.60, 2.5, 3.0, exact = true, lead = null), row(2, "Example Market", 41.30, -80.70, 0.9))
        val b = answer(
            house(3, at + 50.0 / 111195.0, -80.60, 1.0, 3.0, exact = false, lead = 1),
            house(4, at + 30.0 / 111195.0, -80.60, 3.0, 3.0, exact = true, lead = null),   // in its own pack, scored higher
        )
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(3L, 2L), rows.map { it.result.id })
        assertEquals(1, rows[0].result.lead)
    }

    @Test
    fun aRowTheStepAddedBeyondTwentyFiveMilesDoesNotLeadBesideAnotherPacksHouse() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9), row(3, "Example Park", 41.22, -80.12, 1.5))
        val b = answer(house(4, 41.20, -80.64, 1.0, 45.0, exact = false, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // the estimate 45 km away is an ordinary row, by score: last
        assertEquals(listOf(1L, 2L, 3L, 4L), rows.map { it.result.id })
        assertEquals(listOf(1, null, null, null), rows.map { it.result.lead })
    }

    @Test
    fun aHouseOnePackLocatedIsNotPassedByALowerRowOfAnotherPack() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = null), row(2, "Example Market", 41.21, -80.11, 1.5))
        val b = answer(house(3, 41.30, -80.30, 1.3, 20.0, exact = false, lead = 1), row(4, "Example Park", 41.31, -80.31, 1.0))
        // merged by score, and pack by pack (another ranking): the house first, no row leads, the estimate in its place
        for (oh in listOf(pack("us-oh", "OH", OH_BOUNDS, null), pack("us-oh", "OH", OH_BOUNDS, null, ranking = "x"))) {
            val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
            assertEquals(listOf(1L, 2L, 3L, 4L), rows.map { it.result.id })
            assertEquals(listOf(null, null, null, null), rows.map { it.result.lead })
        }
    }

    @Test
    fun aLowerRowOfAnotherPackInTheTypedPlaceStillLeadsAboveAHouseOnePackLocated() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = null), row(2, "Example Market", 41.21, -80.11, 1.5))
        val b = answer(house(3, 41.30, -80.30, 1.3, 20.0, exact = false, lead = 1, inPlace = true), row(4, "Example Park", 41.31, -80.31, 1.0))
        // merged by score, and pack by pack (another ranking): the estimate in the typed place leads, though the order of
        // the other rows puts it after the house; the others as before
        for (oh in listOf(pack("us-oh", "OH", OH_BOUNDS, null), pack("us-oh", "OH", OH_BOUNDS, null, ranking = "x"))) {
            val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
            assertEquals(listOf(3L, 1L, 2L, 4L), rows.map { it.result.id })
            assertEquals(listOf(1, null, null, null), rows.map { it.result.lead })
        }
    }

    @Test
    fun aRowOfAnotherPackThatTheOrderPutsBeforeAHouseOnePackLocatedStillLeads() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        // merged by score: the second pack's estimate scores higher than the house the first pack located
        val a = answer(located(1, 41.20, -80.10, 1.2, 0.1, lead = null), row(2, "Example Market", 41.21, -80.11, 1.0))
        val b = answer(house(3, 41.30, -80.30, 1.6, 20.0, exact = false, lead = 1), row(4, "Example Park", 41.31, -80.31, 0.5))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, pack("us-oh", "OH", OH_BOUNDS, null) to b), 100.0, 10)
        assertEquals(listOf(3L, 1L, 2L, 4L), rows.map { it.result.id })
        assertEquals(listOf(1, null, null, null), rows.map { it.result.lead })
        // pack by pack (another ranking): the first pack's estimate, scored lower than the house the second pack located
        val c = answer(house(3, 41.30, -80.30, 1.0, 20.0, exact = false, lead = 1), row(4, "Example Park", 41.31, -80.31, 0.5))
        val d = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = null), row(2, "Example Market", 41.21, -80.11, 1.5))
        val (packFirst, _) = MultiPackSearch.merge(listOf(pa to c, pack("us-oh", "OH", OH_BOUNDS, null, ranking = "x") to d), 100.0, 10)
        assertEquals(listOf(3L, 4L, 1L, 2L), packFirst.map { it.result.id })
        assertEquals(listOf(1, null, null, null), packFirst.map { it.result.lead })
    }

    @Test
    fun aRowInTheTypedPlaceLeadsBeforeANearerRowOfAPackThatReadNoTown() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        // neither answer names a place
        val a = answer(house(1, 41.40, -80.10, 1.2, 30.0, exact = false, lead = 1, inPlace = true))
        val b = answer(house(2, 41.20, -80.60, 1.1, 3.0, exact = false, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(1L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2), rows.map { it.result.lead })
    }

    @Test
    fun withAPlaceNamedTheTwentyFiveMilesAreMeasuredFromIt() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val deg = 1.0 / 111.195   // degrees of latitude per km
        val placeLat = 41.00 + 60.0 * deg   // the place: 60 km north of the position (41.00, -80.30)
        val a = answer(house(1, placeLat + 2.0 * deg, -80.30, 1.2, 62.0, exact = false, lead = 1))
            .copy(namedPlace = NamedPlace("Exampleton", placeLat, -80.30))
        val b = answer(house(2, 41.00 - 3.0 * deg, -80.30, 1.1, 3.0, exact = false, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // the first pack's estimate is 2 km from the place and leads; the second's is 63 km from it: an ordinary row
        assertEquals(listOf(1L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, null), rows.map { it.result.lead })
    }

    @Test
    fun throughTheHubTheFarPacksAnswerAlongItsStreetDoesNotLead() {
        val dir = java.nio.file.Files.createTempDirectory("Beamline merge test ").toFile()
        try {
            val west = -45.0 / (111.195 * Math.cos(Math.toRadians(MiniPack.LAT)))   // 45 km in degrees of longitude
            fun made(id: String, east: Double): PackInfo {
                val d = File(dir, id).also { it.mkdirs() }
                val search = MiniPack.search(d, "search.sqlite", "41.4,41.6,${-77.7 + east},${-77.5 + east}", lines = true, east = east)
                val b = MiniPack.BOUNDS
                return MiniPack.pack(id, search, Bounds(b.west + east, b.south, b.east + east, b.north))
                    .copy(addressesFile = MiniPack.addresses(d, east = east).absolutePath, addressesSkipped = false)
            }
            val s = MiniPack.set(1, made("us-one", 0.0), made("us-two", west))
            // the engine without the address file (a made-up one has no address_rows); the address step with it
            val opener = { p: PackInfo -> SearchService(SearchEngine(p.searchFile!!), AddressIndex(p.addressesFile!!)) }
            SearchHub(expectedFingerprint = null, warmUp = false, opener = opener).use { hub ->
                val r = hub.search(s, "120 example rd", GeoPoint(MiniPack.LAT, MiniPack.LON))
                assertEquals(listOf("us-one", "us-two"), r.packsAsked)
                val first = r.results[0]
                assertEquals("us-one", first.packId)
                assertEquals(SearchResult.Kind.ADDRESS, first.result.kind)
                assertEquals(AddressInfo.Accuracy.INTERPOLATED, first.result.address?.accuracy)
                assertEquals(1, first.result.lead)
                assertEquals(emptyList<Int>(), r.results.drop(1).mapNotNull { it.result.lead })
                // the second pack's answer along its street is in the list, more than 25 miles away, as an ordinary row
                val far = r.results.single { it.packId == "us-two" && it.result.kind == SearchResult.Kind.ADDRESS }
                assertTrue(far.result.distanceKm!! > 40.0)
                assertNull(far.result.lead)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aHouseOfAnotherPackWithinTwentyFiveMilesLeadsSecond() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9))
        val b = answer(house(3, 41.20, -80.34, 1.0, 20.0, exact = false, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun aFarHouseAnotherPacksEngineLocatedBehindALeadingRowIsAnOrdinaryRow() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9))
        val b = answer(located(3, 41.20, -80.82, 1.0, 60.0, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // the house 60 km away would be the second leading row: it is an ordinary row, by score
        assertEquals(listOf(1L, 2L, 3L), rows.map { it.result.id })
        assertEquals(listOf(1, null, null), rows.map { it.result.lead })
    }

    @Test
    fun aFarRowAnotherPacksEngineLocatedForTheWholeNumberBehindALeadingRowIsAnOrdinaryRow() {
        val one = pack("us-one", "One", MiniPack.BOUNDS, null)
        val two = pack("us-two", "Two", MiniPack.BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9))
        // a letter number typed: the second pack's engine located the whole number, shown as an estimate on its street row
        val b = answer(located(3, 41.20, -80.82, 1.0, 60.0, lead = 1, exact = false))
        val (rows, _) = MultiPackSearch.merge(listOf(one to a, two to b), 100.0, 10)
        // the row 60 km away would be the second leading row: it is an ordinary row, by score
        assertEquals(listOf(1L, 2L, 3L), rows.map { it.result.id })
        assertEquals(listOf(1, null, null), rows.map { it.result.lead })
    }

    @Test
    fun aFarHouseAnEngineLocatedLeadsWhenItIsTheFirstLeadingRow() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        // the first pack leads nothing and located no house
        val a = answer(row(1, "Example Street", 41.20, -80.10, 1.9, SearchResult.Kind.STREET), row(2, "Example Market", 41.21, -80.11, 1.5))
        val b = answer(located(3, 41.20, -80.82, 1.0, 60.0, lead = 1), house(4, 41.40, -80.50, 0.9, 30.0, exact = true, lead = 2))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(3L, 4L, 1L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null, null), rows.map { it.result.lead })
    }

    @Test
    fun aFarHouseAnEngineLocatedInTheTypedPlaceStillLeadsSecond() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(house(1, 41.20, -80.12, 1.2, 2.0, exact = false, lead = 1, inPlace = true), row(2, "Example Market", 41.21, -80.11, 1.9))
        val b = answer(located(3, 41.20, -80.82, 1.0, 60.0, lead = 1, inPlace = true))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun withOnePacksRowsAFarLocatedHouseKeepsItsLead() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), located(3, 41.20, -80.82, 1.0, 60.0, lead = 2),
            row(2, "Example Market", 41.21, -80.11, 1.9))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to answer()), 100.0, 10)
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun aHouseAnotherPacksEngineLocatedWithinTwentyFiveMilesLeadsSecond() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(located(1, 41.20, -80.10, 2.4, 0.1, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9))
        val b = answer(located(3, 41.20, -80.34, 1.0, 20.0, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun aLocatedHouseWithoutADistanceKeepsItsLead() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        // no position and no place named: no row has a distance
        val a = answer(located(1, 41.20, -80.10, 2.4, null, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.9))
        val b = answer(located(3, 41.20, -80.82, 1.0, null, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun withAPlaceNamedALocatedHouseNearItLeadsSecond() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val deg = 1.0 / 111.195   // degrees of latitude per km
        val placeLat = 41.00 + 60.0 * deg   // the place: 60 km north of the position (41.00, -80.30)
        val a = answer(house(1, placeLat + 2.0 * deg, -80.30, 1.2, 62.0, exact = false, lead = 1, inPlace = true),
            row(2, "Example Market", placeLat, -80.32, 1.9)).copy(namedPlace = NamedPlace("Exampleton", placeLat, -80.30))
        val b = answer(located(3, placeLat - 1.0 * deg, -80.30, 1.0, 59.0, lead = 1))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        // the located house is 59 km from the position but 1 km from the place: it leads second
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, 2, null), rows.map { it.result.lead })
    }

    @Test
    fun housesInTownsOfOneNameInTwoPacksBothLeadTheNearerFirst() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(house(1, 41.20, -83.10, 1.2, 250.0, exact = false, lead = 1, inPlace = true))
        val b = answer(house(2, 41.20, -80.12, 1.1, 2.0, exact = false, lead = 1, inPlace = true))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to b), 100.0, 10)
        assertEquals(listOf(2L, 1L), rows.map { it.result.id })
        assertEquals(listOf(1, 2), rows.map { it.result.lead })
    }

    @Test
    fun withOnePacksRowsNothingChanges() {
        val pa = pack("us-pa", "PA", PA_BOUNDS, null)
        val oh = pack("us-oh", "OH", OH_BOUNDS, null)
        val a = answer(house(1, 41.20, -80.82, 1.0, 60.0, exact = false, lead = 1), row(2, "Example Market", 41.21, -80.11, 1.5))
        val (rows, _) = MultiPackSearch.merge(listOf(pa to a, oh to answer()), 100.0, 10)
        assertEquals(listOf(1L, 2L), rows.map { it.result.id })
        assertEquals(listOf(1, null), rows.map { it.result.lead })
    }

    // ---------------------------------------------------------------- SearchHub on the real PA and OH files
    private fun set(gen: Long, vararg packs: PackInfo) = InstalledSet(generation = gen, scanned = true, packs = packs.toList())

    @Test
    fun nearErieBothStatesAnswer() {
        needPacks()
        SearchHub().use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile), pack("us-oh", "OH", OH_BOUNDS, ohFile))
            val r = hub.search(s, "conneaut", ERIE)
            println("conneaut near Erie -> ${r.results.map { "${it.packId} ${it.result.title} ${"%.3f".format(it.result.score)}" }}")
            assertEquals(listOf("us-pa", "us-oh"), r.packsAsked)
            assertTrue(r.mergedByScore)
            assertTrue(r.results.any { it.packId == "us-oh" && it.result.title == "Conneaut" && it.result.kind == SearchResult.Kind.PLACE })
            assertTrue(r.results.any { it.packId == "us-pa" })
            assertEquals(r.results.sortedByDescending { it.result.score }, r.results)
            assertEquals(10, r.results.size)
            assertEquals(emptyMap<String, String>(), hub.problems)
            // Harrisburg: only Pennsylvania
            assertEquals(listOf("us-pa"), hub.search(s, "sheetz", HARRISBURG).packsAsked)
        }
    }

    @Test
    fun duplicateAcrossTheLineIsMerged() {
        needPacks()
        SearchHub().use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile), pack("us-oh", "OH", OH_BOUNDS, ohFile))
            val r = hub.search(s, "south state line road", LINE)
            println("south state line road -> ${r.results.take(4).map { "${it.packId} ${it.result.title} ${it.result.lat},${it.result.lon} ${it.result.score}" }}")
            val near = r.results.filter { Geo.haversineKm(it.result.lat, it.result.lon, LINE.lat, LINE.lon) < 0.2 }
            assertEquals(1, near.size, "the two packs' South State Line Road (99 m apart) are one row")
            assertEquals("us-pa", near[0].packId)   // PA's has the higher score (1.6926 against 1.6879 in query.py)
            // each pack alone has it
            val paOnly = hub.search(set(2, pack("us-pa", "PA", PA_BOUNDS, paFile)), "south state line road", LINE)
            val ohOnly = hub.search(set(3, pack("us-oh", "OH", OH_BOUNDS, ohFile)), "south state line road", LINE)
            assertEquals("South State Line Road", paOnly.results[0].result.title)
            assertEquals("South State Line Road", ohOnly.results[0].result.title)
        }
    }

    @Test
    fun otherRankingFallsBackToPackFirst() {
        needPacks()
        SearchHub().use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile), pack("us-oh", "OH", OH_BOUNDS, ohFile, ranking = "1".repeat(64)))
            for (q in listOf("gas", "conneaut", "state line")) {
                val r = hub.search(s, q, CONNEAUT)
                assertFalse(r.mergedByScore)
                assertEquals(listOf("us-oh", "us-pa"), r.packsAsked)
                val firstPa = r.results.indexOfFirst { it.packId == "us-pa" }
                if (firstPa >= 0) assertTrue(r.results.drop(firstPa).all { it.packId == "us-pa" }, "$q: Ohio's rows first, then Pennsylvania's")
                // Ohio's rows are Ohio's own answer, in its own order (not interleaved by score)
                val ohOnly = hub.search(set(5, pack("us-oh", "OH", OH_BOUNDS, ohFile, ranking = "1".repeat(64))), q, CONNEAUT)
                val ohRows = r.results.filter { it.packId == "us-oh" }.map { it.result.id }
                assertEquals(ohOnly.results.map { it.result.id }.take(ohRows.size), ohRows, q)
                assertTrue(ohRows.isNotEmpty(), q)
            }
            // merged by score, Pennsylvania's best "conneaut" rows come between Ohio's
            val same = hub.search(set(6, pack("us-pa", "PA", PA_BOUNDS, paFile), pack("us-oh", "OH", OH_BOUNDS, ohFile)), "conneaut", CONNEAUT)
            assertTrue(same.mergedByScore)
            assertEquals(same.results.sortedByDescending { it.result.score }, same.results)
        }
    }

    @Test
    fun fingerprintMismatchIsRefused() {
        needPacks()
        // the expected fingerprint of another normaliser: both packs refused, nothing searched
        SearchHub(expectedFingerprint = "0".repeat(64)).use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile), pack("us-oh", "OH", OH_BOUNDS, ohFile))
            val r = hub.search(s, "sheetz", ERIE)
            assertEquals(emptyList<String>(), r.packsAsked)
            assertEquals(emptyList<PackResult>(), r.results)
            assertEquals(mapOf("us-pa" to SearchHub.OTHER_NORMALISER, "us-oh" to SearchHub.OTHER_NORMALISER), hub.problems)
            assertFalse(hub.hasSearchData(s))
            assertEquals("sheetz", r.query)
        }
        // a search part without a fingerprint (the round-2 build in data/search) is refused; the other pack answers
        val old = File(TestEnv.repoRoot, "data/search/pa-search.sqlite")
        if (old.isFile) {
            SearchHub().use { hub ->
                val s = set(1, pack("us-pa", "PA", PA_BOUNDS, old), pack("us-oh", "OH", OH_BOUNDS, ohFile))
                val r = hub.search(s, "sheetz", ERIE)
                assertEquals(listOf("us-oh"), r.packsAsked)
                assertEquals(mapOf("us-pa" to SearchHub.NO_FINGERPRINT), hub.problems)
                assertTrue(hub.hasSearchData(s))
            }
        }
        // P's own searchProblem, a missing search file and a file that cannot be opened
        SearchHub().use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile, problem = "built with another address normaliser"),
                pack("us-oh", "OH", OH_BOUNDS, null), pack("us-xx", "XX", OH_BOUNDS, File(r3Packs, "no-such-file.sqlite")))
            assertFalse(hub.hasSearchData(s))
            assertEquals(mapOf("us-xx" to SearchHub.CANNOT_OPEN), hub.problems)
            assertEquals(emptyList<PackResult>(), hub.search(s, "erie", ERIE).results)
        }
    }

    /**
     * Audit F57 part 4 (0.1.44): "View all" takes the place types of the pack at the position (two made-up packs with
     * different category tables, opened through the hub's opener); with no position, or one in no pack, the first pack's.
     */
    @Test
    fun categoriesComeFromThePackAtThePosition() {
        val dir = java.nio.file.Files.createTempDirectory("Beamline categories test ").toFile()
        try {
            val a = MiniPack.search(dir, "a.sqlite", null, "INSERT INTO category VALUES (1, 'fuel', 'Gas station', 'transport', 0, 1)")
            val b = MiniPack.search(dir, "b.sqlite", null, "INSERT INTO category VALUES (1, 'museum', 'Museum', 'culture', 0, 1)")
            SearchHub(expectedFingerprint = null, warmUp = false, opener = { p -> SearchService.open(p.searchFile!!, null) }).use { hub ->
                val s = set(3, pack("us-pa", "PA", PA_BOUNDS, a), pack("us-oh", "OH", OH_BOUNDS, b))
                assertEquals(listOf("fuel"), hub.categories(s).map { it.code })
                assertEquals(listOf("museum"), hub.categories(s, CLEVELAND).map { it.code })
                assertEquals(listOf("fuel"), hub.categories(s, HARRISBURG).map { it.code })
                assertEquals(listOf("fuel"), hub.categories(s, LONDON).map { it.code })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * problems and openGeneration are read without waiting for a call that runs on the search
     * thread (review finding: a main-thread reader would block for the length of a query). No pack
     * file needed: the opener stands in for a slow open.
     */
    @Test
    fun problemsAreReadWhileACallRuns() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, opener = { p ->
            if (p.packId == "us-oh") throw java.io.IOException("cannot open")
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            throw java.io.IOException("cannot open either")
        })
        val s = set(7, pack("us-oh", "OH", OH_BOUNDS, File(r3Packs, "a.sqlite")), pack("us-pa", "PA", PA_BOUNDS, File(r3Packs, "b.sqlite")))
        val call = Thread { hub.prepare(s) }.apply { start() }
        val reader = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            // prepare is inside the slow open of us-pa now; the reads must not wait for it
            val read = reader.submit<Pair<Map<String, String>, Long?>> { hub.problems to hub.openGeneration }
            val (problems, gen) = read.get(2, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(mapOf("us-oh" to SearchHub.CANNOT_OPEN), problems)
            assertEquals(7L, gen)
        } finally {
            release.countDown()
            call.join(10_000)
            reader.shutdownNow()
        }
        assertEquals(mapOf("us-oh" to SearchHub.CANNOT_OPEN, "us-pa" to SearchHub.CANNOT_OPEN), hub.problems)
        hub.close()
        assertEquals(emptyMap<String, String>(), hub.problems)
    }

    @Test
    fun oneHandlePerGenerationOldOnesClosed() {
        needPacks()
        val opened = ArrayList<SearchService>()
        val hub = SearchHub(opener = { p -> SearchService.open(p.searchFile!!, null).also { opened.add(it) } })
        val pa = pack("us-pa", "PA", PA_BOUNDS, paFile)
        val oh = pack("us-oh", "OH", OH_BOUNDS, ohFile)
        hub.prepare(set(1, pa, oh))
        assertEquals(2, opened.size)                  // opened and warmed up at once
        assertEquals(1L, hub.openGeneration)
        hub.search(set(1, pa, oh), "sheetz", ERIE)
        hub.search(set(1, pa, oh), "gas", ERIE)
        assertEquals(2, opened.size)                  // reused within the generation
        // generation 2 (Ohio removed): the old handles are closed before the next call runs
        val r = hub.search(set(2, pa), "sheetz", ERIE)
        assertEquals(listOf("us-pa"), r.packsAsked)
        assertEquals(3, opened.size)
        assertThrows<IllegalStateException> { opened[0].search("sheetz") }
        assertThrows<IllegalStateException> { opened[1].search("sheetz") }
        opened[2].search("sheetz")
        hub.close()
        assertThrows<IllegalStateException> { opened[2].search("sheetz") }
        assertNull(hub.openGeneration)
    }

    /** Track P's format-3 pack folders (p-archives.md): search and addresses both carry the fingerprint; house numbers work. */
    @Test
    fun formatThreePackFoldersWithHouseNumbers() {
        val pa = File(r3Packs, "us-pa")
        val oh = File(r3Packs, "us-oh")
        TestEnv.need(File(pa, "addresses.sqlite").isFile && File(oh, "addresses.sqlite").isFile, "data/r3-packs/us-{pa,oh}/ missing (p-archives.md)")
        val packs = listOf(
            pack("us-pa", "PA", PA_BOUNDS, File(pa, "search.sqlite")).copy(addressesFile = File(pa, "addresses.sqlite").absolutePath, addressesSkipped = false),
            pack("us-oh", "OH", OH_BOUNDS, File(oh, "search.sqlite")).copy(addressesFile = File(oh, "addresses.sqlite").absolutePath, addressesSkipped = false),
        )
        SearchHub().use { hub ->
            val s = set(1, *packs.toTypedArray())
            hub.prepare(s)
            assertEquals(emptyMap<String, String>(), hub.problems)
            val r = hub.search(s, "4319 peach st", ERIE)
            assertEquals("4319 Peach Street", r.results[0].result.title)
            assertEquals(AddressInfo.Accuracy.POINT, r.results[0].result.address!!.accuracy)
            assertEquals("4319", r.houseNumber)
            // next run, part 1: the exact address in Ohio first, above Pennsylvania's estimated
            // "247 Main St, Conneautville" (the lookup's own score once won the merge by score)
            for (q in listOf("247 main st conneaut", "247 Main Street, Conneaut")) {
                val c = hub.search(s, q, ERIE)
                println("$q -> ${c.results.take(4).map { "${it.packId} ${it.result.title} | ${it.result.subtitle} ${it.result.address?.accuracy} ${it.result.score}" }}")
                assertEquals("us-oh", c.results[0].packId, q)
                assertEquals("247 Main Street", c.results[0].result.title, q)
                assertEquals(AddressInfo.Accuracy.POINT, c.results[0].result.address!!.accuracy, q)
                val est = c.results.indexOfFirst { it.result.address?.accuracy == AddressInfo.Accuracy.INTERPOLATED }
                assertTrue(est != 0, q)
            }
            // an address file keyed with another normaliser would be refused: simulated by expecting another fingerprint
            SearchHub(expectedFingerprint = "f".repeat(64)).use { other ->
                other.prepare(s)
                assertEquals(setOf("us-pa", "us-oh"), other.problems.keys)
            }
        }
    }

    @Test
    fun capAndWarmUp() {
        needPacks()
        SearchHub().use { hub ->
            val s = set(1, pack("us-pa", "PA", PA_BOUNDS, paFile))
            val t0 = System.nanoTime()
            hub.prepare(s)
            val prepMs = (System.nanoTime() - t0) / 1e6
            val t1 = System.nanoTime()
            val r = hub.search(s, "sheetz " + "z".repeat(400), ERIE)
            val firstMs = (System.nanoTime() - t1) / 1e6
            println("open + warm-up of the PA search file: ${"%.0f".format(prepMs)} ms; first query after it: ${"%.0f".format(firstMs)} ms (JVM, file cache warm)")
            assertEquals(256, r.query.length)
        }
    }
}
