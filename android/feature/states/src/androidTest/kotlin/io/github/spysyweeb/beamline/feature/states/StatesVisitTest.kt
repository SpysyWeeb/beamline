package io.github.spysyweeb.beamline.feature.states

import android.content.Intent
import android.os.SystemClock
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.settings.SettingsStore
import io.github.spysyweeb.beamline.ui.theme.BeamlineTheme
import io.github.spysyweeb.beamline.units.UnitFormatter
import io.github.spysyweeb.beamline.units.UnitRules
import io.github.spysyweeb.beamline.units.UnitSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * states.md P61 (audit F69): each visit of the States screen starts fresh: no search text,
 * selection or old banner from an earlier visit. Audit F93 part 1: Back on "Choose your state" is
 * the bar's second button. Through the real screen and a real GetPacks (over an InstalledData that
 * holds a set), with downloads off (catalogUrl ""): no network.
 */
@RunWith(AndroidJUnit4::class)
class StatesVisitTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var scope: CoroutineScope
    private lateinit var dir: File

    @Before
    fun setUp() {
        scope = MainScope()
        dir = File(context.cacheDir, "states-visit-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun getPacks(set: InstalledSet) = GetPacks(
        context = context,
        installed = StubInstalled(set),
        settings = SettingsStore(File(dir, "settings.json")),
        units = MutableStateFlow(UnitFormatter(UnitRules.bundled(), UnitSystem.IMPERIAL)),
        config = GetPacksConfig(
            catalogUrl = "", allowCleartext = false, minManifestVersion = 3, maxManifestVersion = 3,
            downloadsDir = File(dir, "downloads"), stateDir = File(dir, "getpacks"), freeBytes = { 9_900_000_000 },
            routingSetBytes = { 0L }, openStates = { Intent() }, openMap = { Intent() },
        ),
        scope = scope,
    )

    @Test
    fun aSecondVisitStartsFresh() {
        val getPacks = getPacks(StatesTestInputs.paInstalled())
        var shown by mutableStateOf(true)
        compose.setContent { BeamlineTheme(night = false) { if (shown) StatesScreen(getPacks, StatesMode.MANAGE, onClose = {}) } }
        compose.waitForIdle()
        compose.runOnUiThread {
            getPacks.core.screen.update { it.copy(query = "Oio", selected = "CA", readyPackId = "us-pa", fileProblem = "notes.tar" to "w") }
        }
        compose.waitForIdle()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        compose.runOnUiThread { shown = true }
        compose.waitForIdle()
        assertEquals(ScreenState(), getPacks.core.screen.value)
    }

    /**
     * F93 part 1: Back on "Choose your state" with no download is "Not now": the screen closes and the choice
     * is remembered (before: no handler took Back, and it left the app). The host is the app's: the screen
     * shows while the picker is wanted and goes on its first onClose. The rule hands out no activity, so
     * the dispatcher is taken from inside setContent.
     */
    @Test
    fun backOnChooseYourStateClosesItLikeNotNow() {
        val getPacks = getPacks(InstalledSet(scanned = true)) // nothing on this phone: the first run
        runBlocking { withTimeout(10_000) { getPacks.showFirstRunPicker.first { it } } }
        var closes = 0
        var closed by mutableStateOf(false)
        var back: OnBackPressedDispatcher? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            BeamlineTheme(night = false) { if (!closed) StatesScreen(getPacks, StatesMode.FIRST_RUN, onClose = { closes++; closed = true }) }
        }
        compose.waitForIdle()
        compose.runOnUiThread { back!!.onBackPressed() }
        compose.waitForIdle()
        assertEquals("onClose calls", 1, closes)
        val until = SystemClock.uptimeMillis() + 5_000 // ui.json is written on Dispatchers.IO
        while (!getPacks.core.choices.value.firstRunPickerDone && SystemClock.uptimeMillis() < until) Thread.sleep(50)
        assertTrue("the choice is not remembered", getPacks.core.choices.value.firstRunPickerDone)
    }
}
