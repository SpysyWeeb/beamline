package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.ui.theme.LocalSheetLag
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.AnimatedContent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.spysyweeb.beamline.app.online.PlaceQuestions
import io.github.spysyweeb.beamline.app.online.Undo
import io.github.spysyweeb.beamline.app.online.UndoDialog
import io.github.spysyweeb.beamline.app.online.UploadAskDialog
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.app.online.AddPlaceScreen
import io.github.spysyweeb.beamline.app.online.EditPlaceScreen
import io.github.spysyweeb.beamline.app.online.NoteNoticeDialog
import io.github.spysyweeb.beamline.app.online.PlaceEdits
import io.github.spysyweeb.beamline.app.online.SignInNeededDialog
import io.github.spysyweeb.beamline.feature.search.PlaceAction
import io.github.spysyweeb.beamline.app.online.OnlineChoiceScreen
import io.github.spysyweeb.beamline.app.online.OnlineTexts
import io.github.spysyweeb.beamline.app.online.ReportScreen
import io.github.spysyweeb.beamline.app.online.ReportsScreen
import io.github.spysyweeb.beamline.app.online.SpeedLimitScreen
import io.github.spysyweeb.beamline.app.online.SpeedPickDialog
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.map.CameraMode
import io.github.spysyweeb.beamline.api.map.CameraTarget
import io.github.spysyweeb.beamline.api.map.EdgeInsetsDp
import io.github.spysyweeb.beamline.api.nav.END_UNDO_MS
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.app.update.UpdateTexts
import io.github.spysyweeb.beamline.app.AppGraph
import io.github.spysyweeb.beamline.app.BuildConfig
import io.github.spysyweeb.beamline.app.MapStyleState
import io.github.spysyweeb.beamline.app.handover.HandoverNote
import io.github.spysyweeb.beamline.app.handover.HandoverRules
import io.github.spysyweeb.beamline.app.handover.HandoverTexts
import io.github.spysyweeb.beamline.app.map.FrameRateRequest
import io.github.spysyweeb.beamline.app.map.PackMap
import io.github.spysyweeb.beamline.app.map.StyleLoads
import io.github.spysyweeb.beamline.app.settings.SettingsScreen
import io.github.spysyweeb.beamline.feature.about.AboutEvent
import io.github.spysyweeb.beamline.feature.about.AboutPackUi
import io.github.spysyweeb.beamline.feature.about.AboutScreen
import io.github.spysyweeb.beamline.feature.about.AboutUi
import io.github.spysyweeb.beamline.feature.about.DriverNoticeScreen
import io.github.spysyweeb.beamline.feature.about.FIRST_RUN_NOTICE_VERSION
import io.github.spysyweeb.beamline.feature.about.FirstRunNotice
import io.github.spysyweeb.beamline.feature.about.LicencesScreen
import io.github.spysyweeb.beamline.feature.about.Notices
import io.github.spysyweeb.beamline.feature.about.SplashReveal
import io.github.spysyweeb.beamline.feature.about.loadNotices
import io.github.spysyweeb.beamline.feature.drive.DriveOverlay
import io.github.spysyweeb.beamline.feature.drive.DrivePresenter
import io.github.spysyweeb.beamline.feature.drive.DriveUi
import io.github.spysyweeb.beamline.feature.search.MapPickBar
import io.github.spysyweeb.beamline.feature.search.MapPickUi
import io.github.spysyweeb.beamline.feature.search.PlaceSheet
import io.github.spysyweeb.beamline.feature.search.ResultsSheet
import io.github.spysyweeb.beamline.feature.search.SavedDialog
import io.github.spysyweeb.beamline.feature.search.SavedPlacesScreen
import io.github.spysyweeb.beamline.feature.search.SearchBar
import io.github.spysyweeb.beamline.feature.search.SearchMode
import io.github.spysyweeb.beamline.feature.search.SearchScreen
import io.github.spysyweeb.beamline.feature.states.StatesMode
import io.github.spysyweeb.beamline.feature.states.StatesScreen
import io.github.spysyweeb.beamline.feature.states.model.Texts as StatesTexts
import io.github.spysyweeb.beamline.ui.theme.BeamlineIcons
import io.github.spysyweeb.beamline.ui.theme.BeamlineTheme
import io.github.spysyweeb.beamline.ui.theme.isSideLayout
import io.github.spysyweeb.beamline.ui.theme.sidePanelWidth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** What the root asks the activity for. */
class RootActions(
    val myLocation: () -> Unit,
    val openAppSettings: () -> Unit,
    /** Audit F87 (0.1.43): Android's location page. */
    val openLocationSettings: () -> Unit = {},
    /** Audit F84d (0.1.43): the app's notification settings. */
    val openNotificationSettings: () -> Unit = {},
    /** "Send route to comma" turned on: the permission, the list of devices, the pairing. */
    val turnOnComma: () -> Unit = {},
    val chooseComma: () -> Unit = {},
)

/**
 * The app's one window (docs/architecture.md 5.4 items 3-8): the map always composed underneath (it
 * keeps its camera and style), its chrome, the place sheet, the drive overlay, the screens over the
 * map, the dialogs, then the first-run steps and the splash reveal on top.
 */
@Composable
fun AppRoot(g: AppGraph, flows: AppFlows, frameRate: FrameRateRequest, screenMaxHz: Float, actions: RootActions) {
    val night by g.night.collectAsState()
    // 0.1.34: the map style sheet, opened from its button under Settings
    var styleSheetOpen by remember { mutableStateOf(false) }
    val driveState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    BeamlineTheme(night) {
        val trip by g.session.state.collectAsState()
        val camera by g.director.state.collectAsState()
        val units by g.units.collectAsState()
        val precise by g.preciseLocation.collectAsState()
        val set by g.installed.installed.collectAsState()
        val savedUi by g.savedFeature.ui.collectAsState()
        val searchUi by g.search.ui.collectAsState()
        val sheetPlace by g.sheetPlace.collectAsState()
        val results by g.search.results.collectAsState()
        val detailsLoaded by g.search.detailsLoaded.collectAsState()
        val savedPlaces by g.saved.places.collectAsState()
        val appState by g.appState.state.collectAsState()
        val online by g.online.state.collectAsState()
        val outboxItems by g.outbox.items.collectAsState()
        // Batch O3 (item 26): the own changes shown as if real; a sheet is made again when they change
        val ownChanges by g.ownChanges.collectAsState()
        val outboxSending by g.outboxSender.sending.collectAsState()
        val account by g.accounts.account.collectAsState()
        val signingIn by g.signingIn.collectAsState()
        val showPicker by g.getPacks.showFirstRunPicker.collectAsState()
        val firstRunDecided by g.getPacks.firstRunDecided.collectAsState()
        val chip by g.getPacks.mapChip.collectAsState()
        // Item 41: an app update ready to install, and the note after one
        val appUpdate by g.appUpdates.state.collectAsState()
        val appUpdateProblem by g.appUpdates.problem.collectAsState()
        val updatedNote by g.appUpdates.updatedNote.collectAsState()
        // audit F16 (0.1.43): the install running, and the dialog before Android's "Install unknown apps" page
        val appInstalling by g.appUpdates.installing.collectAsState()
        val appAskPermission by g.appUpdates.askPermission.collectAsState()
        // audit F84d: Settings' Notifications row; audit F85: the compass's accuracy while the map turns with it
        val notificationsOn by g.notificationsOn.collectAsState()
        val comma by g.comma.state.collectAsState()
        val commaStatus by g.commaConnector.status.collectAsState()
        val compassLow by g.compassLowAccuracy.collectAsState()
        val compassFollow by g.director.compassFollow.collectAsState()
        val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
        val showOnMap by g.getPacks.showOnMap.collectAsState()
        val mapStyle by g.mapStyle.collectAsState()
        // S7: the newest fix, read only inside the distance keys' derivedStateOf (no recomposition per fix)
        val latestFix = g.sharedPositions.latest.collectAsState()
        val now by produceState(System.currentTimeMillis()) {
            while (true) {
                delay(500)
                value = System.currentTimeMillis()
            }
        }

        val phase = trip.phase
        val driving = phase == Phase.GUIDING || phase == Phase.REROUTING || phase == Phase.ARRIVED
        val guiding = phase == Phase.GUIDING || phase == Phase.REROUTING
        val tripActive = phase == Phase.PLANNING || phase == Phase.CHOOSING || phase == Phase.GUIDING || phase == Phase.REROUTING
        val pick = savedUi.mapPick
        val top = flows.stack.lastOrNull()
        val searchOpen = flows.stack.any { it is Layer.Search || it == Layer.SavedList }
        val noticeNeeded = appState.firstRunNoticeAccepted < FIRST_RUN_NOTICE_VERSION
        // Batch O1 (docs/online-design.md section 2): the online choice right after the notice, once (also after an update)
        val onlineChoiceNeeded = !noticeNeeded && !online.choiceMade
        val pickerShown = flows.revealDone && !noticeNeeded && !onlineChoiceNeeded && showPicker && !flows.firstRunClosed
        // audit F69 part 5: a States layer put on the stack before the picker showed (the notification's intent at a cold
        // start) is taken off whenever the picker comes to show
        LaunchedEffect(pickerShown) { if (pickerShown) flows.closeStates() }
        // item 54b (rule S12): the Add stop search as a panel over the trip's map ("View all" and Saved places still over the screen)
        val addStopShown = AppRules.addStopOverMap(top, searchUi.allTypes != null) && pick == null && !noticeNeeded
        // S8 / SP1: the pill (and G's chip with it) while no trip exists and no search, list or pick is open.
        val pillShown = (phase == Phase.IDLE || phase == Phase.RESUME_OFFERED) && !searchOpen && pick == null
        // P10, F30 (W3): the Undo offer standing, while it can still do something for the trip as it is
        val undoShown = flows.undoOffer?.takeIf { it.stillUseful(trip) }
        // P31, F34: the arrival card says "Saved" once the destination is a saved place
        val destinationSaved = remember(trip.stops, savedPlaces, flows.arrivalSavedId) { flows.destinationSaved() }
        var sheetHeight by remember { mutableStateOf(0.dp) }
        var resultsHeight by remember { mutableStateOf(0.dp) }
        // their remaining slides (LocalSheetLag): the camera gets the heights they are going to at once
        val placeLag = remember { mutableIntStateOf(0) }
        val resultsLag = remember { mutableIntStateOf(0) }
        var pillHeight by remember { mutableStateOf(0.dp) }
        // P7 (0.1.40): the window's size (measured on the root box); where the pill's two columns end (from the
        // window's top); where the drive overlay's top stack ends (banner, chip, stop card)
        var windowPx by remember { mutableStateOf(IntSize.Zero) }
        var pillStartBottom by remember { mutableStateOf(0.dp) }
        var pillEndBottom by remember { mutableStateOf(0.dp) }
        var overlayTop by remember { mutableStateOf(0.dp) }
        // K1b (P8): the search bar's bottom edge from the top of the window, for the camera's top inset over a place sheet
        var searchBarBottom by remember { mutableStateOf(0.dp) }
        // S11: the results list at the bottom while browsing, no sheet, screen or pick over it
        val resultsShown = results != null && results?.stop == null && sheetPlace == null && pick == null && top == null &&
            (phase == Phase.IDLE || phase == Phase.RESUME_OFFERED)
        // item 51 (rule S12): the stop results' window over the trip's map (in every trip phase), no sheet, screen or pick over it
        val stopShown = results?.stop != null && sheetPlace == null && pick == null && top == null
        var stopHeight by remember { mutableStateOf(0.dp) }
        val stopLag = remember { mutableIntStateOf(0) }
        // S10: the statuses follow the clock (each minute)
        val minute = now / 60_000L
        LaunchedEffect(minute) { g.search.refreshHours() }
        // item 47: the drive time for the place window's Directions (the session answers in IDLE only)
        val hasFix by remember { g.sharedPositions.latest.map { it != null }.distinctUntilChanged() }.collectAsState(initial = false)
        // P17: keyed on the point, so a dropped pin's street line coming in does not ask a second time. Play test (0.1.43):
        // asked again when the window's distance words change (the phone moved; read in a snapshot flow, so the root is
        // not composed again for it), the session working it out again once the phone is 100 m from where it last did
        LaunchedEffect(sheetPlace?.point, trip.phase == Phase.IDLE, hasFix, units) {
            val p = sheetPlace
            if (p != null && trip.phase == Phase.IDLE) {
                // audit F26: a run of taps on places asks once, for the last one
                TripGates.estimateAsks(snapshotFlow { sheetDistanceKey(g, flows, latestFix, p.point, units) }, ESTIMATE_SETTLE_MS)
                    .collect { g.session.send(NavIntent.Estimate(p)) }
            }
        }
        var creditRowHeight by remember { mutableStateOf(0.dp) }
        val density = LocalDensity.current
        val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        // P1 (0.1.40): the map's own chrome keeps clear of the system bars and a display cutout on every side
        val safe = mapSafeInsets()
        // P7 (0.1.40): on its side (the drive overlay's rule, :ui:theme) the place window, the results list and
        // the stop results go into a panel on the start side, as wide as the overlay's; my-location stays at the bottom end
        val windowW = with(density) { windowPx.width.toDp() }
        val windowH = with(density) { windowPx.height.toDp() }
        val panel: Dp? = if (isSideLayout(windowW, windowH)) sidePanelWidth(windowW) else null
        // item 54b (rule S12): the Add stop search's panel over the trip's map, on the keyboard; the keyboard's inset is
        // read only while the panel shows (plan AF-5: else each frame of any keyboard would recompose the root)
        val keyboardDp = if (addStopShown) WindowInsets.ime.getBottom(density) / density.density else 0f
        val panelPlace = if (!addStopShown) null else AppRules.addStopPanelPlace(windowH.value, keyboardDp, overlayTop.value,
            statusBarTop.value, side = panel != null, AppRules.ADD_STOP_PANEL_MIN_DP * maxOf(1f, density.fontScale))
        // from the window's bottom to the panel's top (the keyboard included): the camera's inset and the overlay's window
        val panelReach = panelPlace?.let { it.heightDp + keyboardDp }
        // a place window open under the Add stop search is not drawn meanwhile
        val sheetShown = sheetPlace != null && pick == null && !addStopShown
        val sheetInPanel = panel != null && (sheetShown || resultsShown || stopShown)
        // P7: the top chrome over a window (upright the whole top row, on its side the search pill's own column)
        val chromeOver = when {
            !pillShown -> statusBarTop
            panel != null -> pillStartBottom
            else -> pillHeight
        }
        // audit F96 (rule A3): the destination's window raised from the arrival card sits above the card while both fit
        val lift = AppRules.arrivedSheetLiftDp(phase == Phase.ARRIVED, windowH.value, chromeOver.value, flows.overlayInsets.bottom,
            AppRules.SHEET_MIN_ROOM_DP * maxOf(1f, density.fontScale))
        // What the camera pads by: the overlay, the status bar's band, and the credit row above a sheet (K2).
        // P4: ARRIVED counts the destination's window (guideCamera: guiding and re-routing only leave it out).
        // item 54b (plan AF-2): while the Add stop panel shows the credit row is left out (it rides above the panel, in the
        // strip the typing view pads by ADD_STOP_VIEW_PADDING_DP)
        val cameraInsets = AppRules.cameraInsets(flows.overlayInsets, statusBarTop.value, if (addStopShown) 0f else creditRowHeight.value + 8f, AppRules.guideCamera(phase),
            placeSheet = when {
                sheetShown -> kotlin.math.round(sheetHeight.value + placeLag.intValue / density.density) + lift
                resultsShown -> kotlin.math.round(resultsHeight.value + resultsLag.intValue / density.density)
                else -> 0f
            },
            // K1b (P8): the search bar over a place sheet; S11: the pill's block over the results
            topChrome = AppRules.cameraTopChrome(pillShown, resultsShown, sheetShown = sheetShown,
                pillBlock = pillHeight.value, barBottom = searchBarBottom.value),
            // P7: a browsing window in the side panel; P1: a navigation bar or a cutout at the sides
            sheetPanel = if (sheetInPanel) panel.value else 0f,
            safeLeft = safe.getLeft(density, LayoutDirection.Ltr) / density.density,
            safeRight = safe.getRight(density, LayoutDirection.Ltr) / density.density,
            // item 51: the stop results' window, also while driving (the camera is top-down then); on its side it
            // is in the panel, which the stop overlay's start inset keeps clear
            stopSheet = when {
                stopShown && panel == null -> kotlin.math.round(stopHeight.value + stopLag.intValue / density.density)
                panelReach != null && panel == null -> panelReach   // item 54b: the panel and the keyboard under it, upright
                else -> 0f
            },
            // item 54b: on its side the panel is in the start panel (the overlay's start inset); the keyboard covers the map's foot
            keyboard = if (panelReach != null && panel != null) keyboardDp else 0f)
        // item 47: the insets settle for INSETS_SETTLE_MS before the camera takes them; since 0.1.39 the
        // sheets report the height they are going to at once (LocalSheetLag), so this only merges the
        // first frames of a change
        LaunchedEffect(cameraInsets) {
            if (flows.cameraInsets != EdgeInsetsDp()) kotlinx.coroutines.delay(INSETS_SETTLE_MS)
            flows.cameraInsets = cameraInsets
        }

        // The map's short credit (item 8): shown again when the map appears, when the app comes back
        // and at each change between browsing, a route preview, guiding and ARRIVED.
        val phaseGroup = when (phase) {
            Phase.IDLE, Phase.RESUME_OFFERED -> 0
            Phase.PLANNING, Phase.CHOOSING -> 1
            Phase.GUIDING, Phase.REROUTING -> 2
            Phase.ARRIVED -> 3
        }
        LaunchedEffect(phaseGroup, flows.revealDone) { flows.showCredit() }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) flows.showCredit() }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        var mapDataOpen by remember { mutableStateOf(false) }
        val recenterShown = driving && phase != Phase.ARRIVED &&
            (camera.showRecenter || camera.mode == CameraMode.GUIDE_FREE || camera.mode == CameraMode.GUIDE_OVERVIEW)

        // The root's Back comes first so that the screens' own handlers (About, licences, States) win.
        BackHandler(enabled = flows.canGoBack()) { flows.onBack() }

        Box(Modifier.fillMaxSize().onSizeChanged { windowPx = it }) {
            PackMap(g, flows, frameRate, Modifier.fillMaxSize())

            // The map fills the whole screen, behind the status bar and the navigation bar (the owner,
            // 2026-11-24: "We want to take up the full screen"); the bars' icons follow the map's theme.

            // ---- the top of the map (SP2); P1: clear of the bars and a cutout on every side
            if (pillShown) {
                MapTopChrome(safe, onHeight = { pillHeight = it }, Modifier.align(Alignment.TopStart),
                    onStartBottom = { pillStartBottom = it }, onEndBottom = { pillEndBottom = it },
                    start = {
                        // while a search's results show, the bar keeps its words and an X that ends them
                        SearchBar(onClick = { flows.openSearch(SearchMode.GO_TO, typed = results?.query) },
                            modifier = Modifier.fillMaxWidth().onGloballyPositioned { searchBarBottom = with(density) { it.boundsInRoot().bottom.toDp() } },
                            query = results?.query, onClear = flows::closeResults)
                        // S11b: the map dragged over results: "Search this area" (the owner, 2026-11-24)
                        // audit F51: "Nothing found in this area" and "Searching this area…" are notes, not buttons
                        results?.let { r -> flows.areaSearch?.let { a ->
                            if (TripGates.areaChipActs(a)) ChipButton(areaChip(a, r.query), night) { flows.onSearchArea() } else ChipLabel(areaChip(a, r.query), night)
                        } }
                        ProblemNotice(set, night)
                        chip?.let { c -> ChipButton(c, night) { flows.openStates() } }
                        // outside every installed state, zoomed in: say why the map is plain, one tap to States
                        if (chip == null && flows.noMapHere) ChipButton(NO_MAP_HERE, night) { flows.openStates() }
                        // item 41: a downloaded update (a tap installs it; never while guiding), then "Updated to"
                        (appUpdate as? io.github.spysyweeb.beamline.download.AppUpdater.State.Ready)?.takeIf { !driving }?.let { r ->
                            // audit F16 (0.1.43): while Android installs it the chip says so and is not a button
                            if (appInstalling) ChipLabel(UpdateTexts.installingChip(r.update.versionName), night)
                            else ChipButton(UpdateTexts.readyChip(r.update.versionName), night) { g.appUpdates.install(activity, guiding = driving) }
                        }
                        updatedNote?.let { n -> ChipButton(io.github.spysyweeb.beamline.feature.states.MapChip(n, "$n. Tap to close"), night) { g.appUpdates.dismissUpdatedNote() } }
                    },
                    end = {
                        // States is in Settings only (the owner, 2026-11-21: one button fewer on the map)
                        RoundButton(BeamlineIcons.Settings, "Settings", night, onClick = flows::openSettings)
                        // 0.1.34 (the owner, 2026-11-25): the map style on the map; not while guiding
                        if (!driving) RoundButton(MapStyleIcon, "Map style", night) { styleSheetOpen = true }
                    })
            }

            // ---- the bottom: credit and my-location above the place sheet, the stop results, the drive overlay's
            // sheets or the pick bar (the credit stays visible above the trip bar, item 4); on its side beside the
            // panel (P7); clear of the bars and a cutout at the sides (P1)
            val overlayBottom = flows.overlayInsets.bottom.dp
            val pickRoom = pick?.let { pickBarRoom(it) }
            val room = AppRules.bottomChrome(
                sheetDp = when {
                    stopShown -> stopHeight.value   // item 51: the credit row rides above the stop results' window
                    panelReach != null -> panelReach   // item 54b: and above the Add stop panel
                    sheetShown -> sheetHeight.value + lift
                    resultsShown -> resultsHeight.value
                    else -> null
                },
                panelDp = panel?.value, overlay = flows.overlayInsets, pickDp = pickRoom?.value,
                // item 54b: on its side the keyboard covers the map's foot beside the panel: the row stays above it
                keyboardDp = keyboardDp)
            // P7: upright, left out while a raised window would bring it to Settings and Map style (the end column)
            // item 54b: not over the Add stop panel's map (the camera frames the route by itself, K8)
            val locationShown = !driving && !addStopShown &&
                AppRules.locationFits(room, windowH.value, if (pillShown) pillEndBottom.value else statusBarTop.value)
            val locationMessage = flows.locationMessage
            // audit F23: the failed-map card (the style could not be made, or F61: MapLibre refused it) in the bottom message
            // row, second after a location message; OK hides it until the style changes (F61's card clears its own flag)
            var mapCardHidden by remember { mutableStateOf(false) }
            LaunchedEffect(mapStyle) { mapCardHidden = false }
            val composeFailed = mapStyle is MapStyleState.Failed
            val mapCard = StyleLoads.mapCard(composeFailed, flows.mapLoadFailed, mapCardHidden, everShown = flows.mapReady)
            // audit F85 (0.1.43): while the map turns with the compass and its accuracy is low (OK hides it until the next time)
            var compassHintHidden by remember { mutableStateOf(false) }
            LaunchedEffect(compassLow, compassFollow) { if (!compassLow || !compassFollow) compassHintHidden = false }
            val compassHint = compassFollow && compassLow && !compassHintHidden
            // audit F63 (rule K1): my-location following before the first fix: after 2 s a line says it is looking (its OK
            // hides it until following starts again); the button says so at once. Only whether there is a fix and a heading
            // is read here, so the root is not composed again for each fix or each degree the cone turns (S7)
            val puck by remember { TripGates.puckSigns(g.puck.puck) }.collectAsState(TripGates.PuckSigns.of(g.puck.puck.value))
            val following = camera.mode == CameraMode.BROWSE_FOLLOW
            var lookingMs by remember { mutableStateOf(0L) }
            var lookingHidden by remember { mutableStateOf(false) }
            LaunchedEffect(following) { if (!following) lookingHidden = false }
            LaunchedEffect(following, puck.hasFix) {
                lookingMs = 0L
                if (!following || puck.hasFix) return@LaunchedEffect
                delay(TripGates.LOOKING_AFTER_MS)
                lookingMs = TripGates.LOOKING_AFTER_MS
                delay(TripGates.LOOKING_LONG_MS - TripGates.LOOKING_AFTER_MS)
                lookingMs = TripGates.LOOKING_LONG_MS
            }
            val lookingLine = TripGates.lookingText(following, puck.hasFix, lookingMs)?.takeIf { !lookingHidden }
            // item 52 (H4-H7): a handed-over link's note with "Add a state", after a location message
            val linkNote = flows.handoverNote
            MapBottomChrome(
                safe, start = room.startDp.dp, bottom = room.bottomDp.dp, onRowHeight = { creditRowHeight = it },
                modifier = Modifier.align(Alignment.BottomCenter),
                message = when {
                    locationMessage != null -> messageSlot(locationMessage, night, actions) { flows.locationMessage = null }
                    mapCard != null -> { {
                        MessageCard(mapCard.text, night, if (mapCard.tryAgain) TRY_AGAIN to flows::retryMapStyle else STATES to flows::openStates,
                            second = if (mapCard.tryAgain) STATES to flows::openStates else null,
                            onDismiss = { if (composeFailed) mapCardHidden = true else flows.mapLoadFailed = false })
                    } }
                    compassHint -> { { MessageCard(io.github.spysyweeb.beamline.app.location.HeadingGate.LOW_HINT, night, null) { compassHintHidden = true } } }
                    lookingLine != null -> { { MessageCard(lookingLine, night, null) { lookingHidden = true } } }
                    linkNote != null -> noteSlot(linkNote, night, onStates = { flows.handoverNote = null; flows.openStates() }) { flows.handoverNote = null }
                    else -> null
                },
                credit = {
                    val credit = (mapStyle as? MapStyleState.Ready)?.map?.creditLine ?: ""
                    // While driving, D's map buttons (Overview, Recenter) sit at the bottom end: keep clear of them.
                    Credit(
                        text = AppRules.shortCredit(credit),
                        shown = AppRules.creditShown(phase, now, flows.creditUntilMs),
                        mark = AppRules.creditMark(driving, credit),
                        night = night,
                        onOpen = { mapDataOpen = true },
                        modifier = Modifier.weight(1f).padding(end = AppRules.creditEndPaddingDp(driving, recenterShown, density.fontScale).dp),
                    )
                },
                location = if (locationShown) locationSlot(g, following, looking = following && !puck.hasFix, canCompass = puck.hasHeading, night, actions) else null,
            )

            // ---- the drive overlay (D): banner, sheets, trip bar; hidden (not closed) during a pick,
            // and while a screen covers the map (States from the notification or Add stop's search
            // while guiding): the overlay keeps light status-bar icons for its dark banner, which
            // on a light screen would be white on white; leaving, it sets them back from the map.
            // Item 54b (rule S12): over the Add stop panel's map the overlay shows only its top and the speed pair, as over the
            // stop results (D8).
            if (pick == null && (top == null || addStopShown)) {
                val drive = DrivePresenter.present(
                    trip, units, now, ZoneId.systemDefault(), camera, flows.stopsEditorOpen,
                    g.cards.shown(g.clock.elapsedMs()), precise,
                ).let { d ->
                    // P21: the step the map shows, while it is one of the selected route's
                    // (DriveUi.planning is a :feature:drive property: no smart cast in :app, safe calls)
                    val i = AppRules.shownStep(flows.shownStep, trip)
                    if (i == null) d else d.planning?.let { p -> d.copy(planning = p.copy(shownStep = i)) } ?: d
                }.let { d ->
                    // P10, F30: a removed stop's Undo in the open stops editor's note line
                    AppRules.withStopUndo(d, undoShown?.takeIf { it.inStopsEditor }?.text)
                }.let { d ->
                    // P31, F34: the arrival card's "Saved"
                    AppRules.withDestinationSaved(d, destinationSaved)
                }.let { d ->
                    // 0.1.41 (docs/online-design.md 4.8): the arrival card's one question
                    AppRules.withArrivalQuestion(d, flows.arrivalShown?.let(PlaceQuestions::arrivalUi))
                }.let { d ->
                    // item 32: with Contribute to OpenStreetMap on, a tap on the speed sign reports the posted limit
                    if (online.osmAllowed) d.copy(guidance = d.guidance?.let { gu -> gu.copy(speed = gu.speed?.copy(canReport = true)) }) else d
                }
                // P39: the overlay holds the status bar's icons while its dark banner is at the top (the stop overlay
                // shows the same banner); MainActivity then leaves the status bar alone after a rotation (BarIconsAfterRotation)
                val darkTop = AppRules.driveDarkTop(drive.guidance)
                SideEffect { flows.driveDarkTop = darkTop }
                // D8: the speed pair stays above the credit's short line while it shows, then slides down.
                val creditUp = AppRules.creditShown(phase, now, flows.creditUntilMs) &&
                    AppRules.shortCredit((mapStyle as? MapStyleState.Ready)?.map?.creditLine ?: "") != null
                if (!stopShown && !addStopShown) {
                    // audit F28: the drive screens keep their heights, scroll and "Show all steps" while a
                    // screen covers them (Add stop, Change start, the stop results), and find them again after.
                    // P7: its top stack (banner, chip, stop card) caps the browsing windows (sheetRoomDp).
                    driveState.SaveableStateProvider(DRIVE_STATE_KEY) {
                        DriveOverlay(drive, onEvent = flows::onDriveEvent, onInsets = flows::onInsets, modifier = Modifier.fillMaxSize(), creditShown = creditUp,
                            onTopStack = { overlayTop = it.dp })
                    }
                } else {
                    // item 51 (rule S12): over the stop results only the top (banner, GPS chip, stop card) and the speed
                    // pair above the window; no trip bar, sheets, map buttons (Recenter: the camera comes back by
                    // itself, K8), road label or stops editor. In PLANNING and CHOOSING it reports top-only insets.
                    // On its side the window is in the panel (stopWindowDp 0: the overlay reports the panel's start).
                    // Item 54b: the same over the Add stop panel (upright its reach, the keyboard included); on its side the
                    // overlay ends on the keyboard, so the speed pair stays above it (plan AF-1).
                    driveState.SaveableStateProvider(DRIVE_STOP_KEY) {
                        DriveOverlay(DriveUi(guidance = drive.guidance?.copy(showRecenter = false)), onEvent = flows::onDriveEvent,
                            onInsets = flows::onInsets, modifier = stopOverlayModifier(addStopShown && panel != null, keyboardDp), creditShown = creditUp,
                            stopWindowDp = if (panel == null) (panelReach ?: stopHeight.value) else 0f, onTopStack = { overlayTop = it.dp })
                    }
                }
            } else {
                SideEffect { flows.driveDarkTop = false }
            }
            // P7: the room a window may take: under the top chrome over it (chromeOver), at least its lowest height,
            // never over the drive overlay's banner
            val sheetMax = AppRules.sheetRoomDp(windowH.value, chromeOver.value, overlayTop.value,
                AppRules.SHEET_MIN_ROOM_DP * maxOf(1f, density.fontScale))?.dp ?: Dp.Infinity
            val sheetAlign = if (panel != null) Alignment.BottomStart else Alignment.BottomCenter
            // ---- the place sheet, above the route sheet and the trip bar (a marker or POI tapped
            // while a trip exists offers "Add stop"); measured so the credit stays above it.
            if (sheetShown) {
                // S7 (0.1.43): the distance as the window shows it, from the newest fresh fix: the window is made again when
                // those words change (not on every fix; the minute key stays for the hours)
                val distanceKey by remember(sheetPlace, units) { derivedStateOf { sheetDistanceKey(g, flows, latestFix, sheetPlace?.point, units) } }
                // S10, audit F45 (0.1.44): the window's hours, phone and website are read from an effect (placeSheet starts
                // no read), again each minute and when the installed set changes: a read that failed is asked again
                LaunchedEffect(sheetPlace, set.generation, minute) { sheetPlace?.let(g.search::loadDetails) }
                // SP19: rebuilt whenever the saved places change (savedPlaces is read here).
                val base = remember(sheetPlace, savedPlaces, phase, set.generation, detailsLoaded, minute, online, outboxItems, ownChanges, trip.estimate, units, distanceKey) {
                    g.search.placeSheet(sheetPlace!!, flows.searchContext(), tripActive, driving, guiding = phase == Phase.GUIDING || phase == Phase.REROUTING)
                        // Batch O1: "Report a problem" while the switch is on and no trip is being driven (section 2)
                        .let { if (online.osmAllowed && !driving) it.copy(canReport = true, canAddPlace = it.place.source == PlaceSource.MAP_PIN) else it }
                        // Batch O2 (4.2, 4.5): "Edit on OpenStreetMap" likewise, and the user's own edit until a pack has it
                        .let { ui -> ui.copy(osm = g.osmFor(ui.osm)).let { if (it.osm != null && online.osmAllowed && !driving) it.copy(canEditOsm = true) else it } }
                        // item 47: "Directions · 6 min" from the session's estimate for this very place
                        .let { ui -> trip.estimate?.takeIf { phase == Phase.IDLE && it.point == ui.place.point }?.let { ui.copy(driveTimeText = units.duration(it.timeS)) } ?: ui }
                        // audit F96: no Directions to where you stand
                        .let { AppRules.withoutDirectionsAtDestination(it, phase, trip.stops.lastOrNull()?.place) }
                }
                // 0.1.41 (docs/online-design.md 4.8, AP2): the window's place (the pack entry's own point, else the window's),
                // "standing near it now" by 53e's memory, looked at every 2 s while the window is open
                val sheetPoint = PlaceQuestions.pointOf(base)
                val atSheetPlace by produceState(false, sheetPoint, online.osmAllowed) {
                    value = false
                    while (online.osmAllowed) {
                        value = g.onSite.near(sheetPoint.lat, sheetPoint.lon, sinceMs = PlaceQuestions.AT_PLACE_NOW_MS)
                        delay(PlaceQuestions.AT_PLACE_POLL_MS)
                    }
                }
                // AP10: "Hours still right?" while the user stands at the place, signed in, no trip driven (ARRIVED: the card asks)
                val sheet = remember(base, account, atSheetPlace, outboxItems, minute) {
                    PlaceQuestions.withHoursCheck(base, allowed = online.osmAllowed && account != null && !driving, atPlace = atSheetPlace,
                        items = outboxItems, nowMs = System.currentTimeMillis(), zone = ZoneId.systemDefault())
                }
                // audit F25 (0.1.43): the edit waiting for a sign-in opens only over its own place's window
                SideEffect { flows.openSheetOsm = sheet.osm }
                // P7: on its side in the start panel; the call stays at its place, so a turn keeps the window's height
                MapSheetBox(panel, safe, sheetMax - lift.dp, onHeight = { sheetHeight = it }, Modifier.align(sheetAlign), lift = lift.dp) {
                    CompositionLocalProvider(LocalSheetLag provides placeLag) { PlaceSheet(sheet, onEvent = { e -> flows.onSheetEvent(e, sheet) }) }
                }
                // the place window above the route sheet: its Back first (the route sheet's own Back comes before the app's)
                BackHandler { flows.onBack() }
            }
            if (resultsShown) {
                MapSheetBox(panel, safe, sheetMax, onHeight = { resultsHeight = it }, Modifier.align(sheetAlign)) {
                    CompositionLocalProvider(LocalSheetLag provides resultsLag) { ResultsSheet(results!!, onEvent = flows::onResultsEvent) }
                }
            }
            // item 51 (rule S12): the stop results' window ("Working out detours...", "+N min", the card with Add stop);
            // P7: under the banner (sheetMax keeps it below the overlay's top stack), on its side in the start panel
            if (stopShown) {
                MapSheetBox(panel, safe, sheetMax, onHeight = { stopHeight = it }, Modifier.align(sheetAlign)) {
                    CompositionLocalProvider(LocalSheetLag provides stopLag) { ResultsSheet(results!!, onEvent = flows::onResultsEvent) }
                }
            }
            // item 54b (rule S12): the Add stop search over the trip's map, on the keyboard; on its side in the start panel
            panelPlace?.let { pp ->
                AddStopPanelBox(panel, safe, pp.heightDp.dp, Modifier.align(sheetAlign)) {
                    SearchScreen(searchUi, onEvent = flows::onSearchEvent)
                }
            }
            if (pick != null) {
                MapPickBar(pick, onEvent = flows::onSavedEvent, modifier = Modifier.fillMaxSize())
            }
            if (mapDataOpen) MapDataDialog(mapDataCredits(set)) { mapDataOpen = false }
            if (styleSheetOpen && !driving) {
                val appSettings by g.settings.settings.collectAsStateWithLifecycle()
                MapStyleSheet(appSettings.mapStyle, onPick = { st -> g.updateSettings { it.copy(mapStyle = st) } }, onClose = { styleSheetOpen = false })
            }

            // ---- screens over the map (hidden while a map pick runs, SP25; none under the driver
            // notice: the States screen would fetch the catalog before it is accepted, item 3)
            // item 47: the screens slide in from the side and back out over the map (the one below
            // moves a little, as Android's own screens do); the search bar grows into the search screen
            // and back. An outgoing screen keeps drawing its own layer until it has left.
            // item 54b: the Add stop panel is drawn above, not as a screen; what opens over it comes in at once (plan AF-4)
            // audit F69 part 5: never a screen composed under the first-run picker
            val shown = top.takeIf { pick == null && !noticeNeeded && !addStopShown && !pickerShown }
            val overPanel = AppRules.opensOverPanel(flows.stack.toList(), searchUi.allTypes != null)
            AnimatedContent(
                targetState = shown?.let { ScreenStep(it, flows.stack.size, overPanel) },
                contentKey = { it?.layer },
                transitionSpec = { screenTransition(initialState, targetState) },
                modifier = Modifier.fillMaxSize(),
                label = "screens",
            ) { step ->
                val layer = step?.layer
                if (layer != null) {
                    when (layer) {
                        // audit F20: a screen sliding out keeps what it showed (its state is cleared as it goes)
                        is Layer.Search -> SearchScreen(keptWhileLeaving(searchUi), onEvent = flows::onSearchEvent)
                        Layer.SavedList -> keptWhileLeaving(savedUi.list)?.let { SavedPlacesScreen(it, onEvent = flows::onSavedEvent) }
                        Layer.Settings -> SettingsScreen(
                            store = g.settings,
                            write = g::updateSettings,
                            driving = driving,
                            onSavedPlaces = flows::openSavedPlacesFromSettings,
                            onStates = flows::openStates,
                            online = online,
                            onOnline = { on -> g.updateOnline { if (on) it.allowOnline() else it.offlineOnly() } },
                            onContributeOsm = { on -> g.updateOnline { it.withContributeOsm(on) } },
                            onCheckMapUpdates = { on -> g.updateOnline { it.withCheckMapUpdates(on) } },
                            appUpdates = g.appUpdates.available,
                            onCheckAppUpdates = { on -> g.updateOnline { it.withCheckAppUpdates(on) } },
                            appUpdateLine = UpdateTexts.line(appUpdate, appUpdateProblem, guiding = driving),
                            onCheckAppNow = { g.appUpdates.checkNow(g::guiding) },
                            appUpdateReady = appUpdate is io.github.spysyweeb.beamline.download.AppUpdater.State.Ready && !appInstalling,
                            onInstallApp = { g.appUpdates.install(activity, guiding = driving) },
                            // audits F17, F18 (0.1.43): Check now waits for the check running; the release's notes under the line
                            appChecking = UpdateTexts.checking(appUpdate),
                            appUpdateNotes = UpdateTexts.notes(appUpdate),
                            // audit F84d: the Notifications row (read again when the app resumes)
                            notificationsOn = notificationsOn,
                            onNotifications = actions.openNotificationSettings,
                            commaOn = comma.on,
                            commaChosen = comma.address != null,
                            commaStatus = commaStatus,
                            onComma = { on -> if (on) actions.turnOnComma() else g.updateComma { it.copy(on = false) } },
                            onChooseComma = actions.chooseComma,
                            onAllowComma = actions.openAppSettings,
                            reportsText = OnlineTexts.reportsCount(outboxItems),
                            accountName = account?.name,
                            signingIn = signingIn,
                            onSignIn = { flows.signIn() },
                            onSignOut = g::signOut,
                            onReports = { flows.push(Layer.Reports) },
                            onAbout = { flows.push(Layer.About) },
                            onBack = { flows.pop(Layer.Settings) },
                        )
                        Layer.About -> AboutScreen(aboutUi(LocalContext.current, g, set), onEvent = { e ->
                            when (e) {
                                AboutEvent.Back -> flows.pop(Layer.About)
                                AboutEvent.OpenLicences -> flows.push(Layer.Licences)
                                AboutEvent.OpenDriverNotice -> flows.push(Layer.DriverNotice)
                            }
                        })
                        Layer.Licences -> {
                            val context = LocalContext.current
                            val notices by produceState<Notices?>(null) {
                                value = withContext(Dispatchers.IO) {
                                    try {
                                        loadNotices(context)
                                    } catch (_: Exception) {
                                        null
                                    }
                                }
                            }
                            notices?.let { LicencesScreen(it, onBack = { flows.pop(Layer.Licences) }) }
                        }
                        // P59: the notice read again from About: a page with Back and its title, nothing to accept
                        Layer.DriverNotice -> DriverNoticeScreen(onBack = { flows.pop(Layer.DriverNotice) })
                        Layer.States -> StatesScreen(g.getPacks, StatesMode.MANAGE, onClose = { flows.pop(Layer.States) })
                        // Batch O1 (docs/online-design.md 4.1, 4.5): the report form and My reports
                        is Layer.Report -> {
                            val item = keptWhileLeaving(layer.itemId?.let { id -> outboxItems.firstOrNull { it.id == id } })
                            val t = layer.target
                            if (item != null || t != null) ReportScreen(
                                lat = item?.lat ?: t!!.lat, lon = item?.lon ?: t!!.lon, placeName = item?.placeName ?: t?.placeName, item = item,
                                signedIn = account != null, startChoice = t?.startChoice, startText = t?.startText,
                                // item 32: a point on the map (no place) can fix the road's speed limit itself
                                onSpeedLimit = if (t != null && t.placeName == null && item == null && online.osmAllowed) ({ flows.speedFromReport(t) }) else null,
                                onSend = { text, withName -> if (t != null) flows.sendNote(t, text, withName) },
                                onSave = { text ->
                                    if (item != null && outboxSending != item.id) flows.changeReport(item.id, text)
                                    flows.pop(layer)
                                    flows.sendOutboxNow()
                                },
                                onDelete = {
                                    if (item != null && outboxSending != item.id) flows.changeReport(item.id, null)
                                    flows.pop(layer)
                                },
                                onBack = { flows.pop(layer) },
                            ) else LaunchedEffect(layer) { if (flows.stack.lastOrNull() == layer) flows.pop(layer) } // the item was sent or deleted meanwhile
                        }
                        Layer.Reports -> ReportsScreen(
                            items = outboxItems, sending = outboxSending, canSend = online.osmAllowed, signedIn = account != null,
                            // 0.1.41 (53d): Undo on a sent edit for 12 hours, while the switch is on and no trip is guided
                            undoable = remember(outboxItems, now / 60_000, online.osmAllowed, guiding) {
                                if (online.osmAllowed && !guiding) outboxItems.filter { Undo.offered(it, outboxItems, now) }.mapTo(HashSet()) { it.id } else emptySet()
                            },
                            onUndo = flows::askUndo,
                            onOpen = {
                                if (it.isSpeed) flows.openSpeedItem(it) else if (it.isAdd) flows.openAddItem(it) else if (it.isEdit) flows.openEditItem(it)
                                else flows.push(Layer.Report(null, it.id))
                            },
                            onOpenLink = { link -> flows.host?.openOutside(PlaceAction.WEBSITE, link) },
                            // audit F81 (0.1.43): Remove offers Undo
                            onRemove = flows::removeReport,
                            onSendNow = flows::sendOutboxNow,
                            onBack = { flows.pop(Layer.Reports) },
                        )
                        // Batch O2 (docs/online-design.md 4.2): the edit form, its summary and its upload
                        Layer.EditPlace -> {
                            val e = keptWhileLeaving(flows.edit)
                            if (e != null) EditPlaceScreen(
                                e,
                                onUpload = flows::uploadEdit,
                                onOpenLink = { link -> flows.host?.openOutside(PlaceAction.WEBSITE, link) },
                                // the review of F72b: a Delete that cannot be written is said, the screen stays
                                onDelete = { if (flows.formDelete(e::delete)) flows.closeEdit() },
                                onClose = flows::closeEdit,
                            ) else LaunchedEffect(layer) { if (flows.stack.lastOrNull() == layer) flows.pop(layer) }
                        }
                        // Item 32 (docs/online-design.md 4.7): the speed limit of a road
                        Layer.SpeedLimit -> {
                            val sp = keptWhileLeaving(flows.speed)
                            if (sp != null) SpeedLimitScreen(
                                sp,
                                onUpload = flows::uploadSpeed,
                                onOpenLink = { link -> flows.host?.openOutside(PlaceAction.WEBSITE, link) },
                                onDelete = { if (flows.formDelete(sp::delete)) flows.closeSpeed() },
                                onClose = flows::closeSpeed,
                            ) else LaunchedEffect(layer) { if (flows.stack.lastOrNull() == layer) flows.pop(layer) }
                        }
                        // Batch O3 (docs/online-design.md 4.3): add a missing place
                        Layer.AddPlace -> {
                            val a = keptWhileLeaving(flows.add)
                            if (a != null) AddPlaceScreen(
                                a,
                                onUpload = flows::uploadAdd,
                                onSame = flows::editInstead,
                                onOpenLink = { link -> flows.host?.openOutside(PlaceAction.WEBSITE, link) },
                                onDelete = { if (flows.formDelete(a::delete)) flows.closeAdd() },
                                onClose = flows::closeAdd,
                            ) else LaunchedEffect(layer) { if (flows.stack.lastOrNull() == layer) flows.pop(layer) }
                        }
                    }
                }
            }

            // ---- dialogs
            savedUi.dialog?.let { SavedDialog(it, onEvent = flows::onSavedEvent) }
            flows.notePending?.let { NoteNoticeDialog(withName = it.withName, onAnswer = flows::answerNoteNotice) }
            // 0.1.41, 53e (docs/online-design.md 4.2): the asks before an edit goes; 53d: the Undo's summary and Upload
            flows.uploadAsk?.let { UploadAskDialog(it, flows.uploadAskSurvey, flows::answerUpload) }
            flows.undoAsk?.let { UndoDialog(Undo.lines(it), flows::answerUndo) }
            if (flows.speedPicking) SpeedPickDialog(onPick = flows::pickSpeedWhileDriving, onDismiss = { flows.speedPicking = false })
            // audit F4 (0.1.43): signed out, a speed limit fix asks to sign in (Sign in or Cancel; Cancel goes back to the form)
            if (flows.signInForSpeed != null) SignInNeededDialog(
                onSignIn = { flows.answerSignInForSpeed(signIn = true) },
                onNote = {},
                onCancel = { flows.answerSignInForSpeed(signIn = false) },
                speed = true,
            )
            // audit F16 (0.1.43): Android's "Install unknown apps" page, explained first
            if (appAskPermission) AlertDialog(
                onDismissRequest = g.appUpdates::cancelPermission,
                text = { Text(UpdateTexts.PERMISSION_FIRST) },
                confirmButton = { TextButton(onClick = { activity?.let(g.appUpdates::openPermissionPage) ?: g.appUpdates.cancelPermission() }) { Text(UpdateTexts.CONTINUE) } },
                dismissButton = { TextButton(onClick = g.appUpdates::cancelPermission) { Text(UpdateTexts.CANCEL) } },
            )
            if (flows.signInFor != null) SignInNeededDialog(
                onSignIn = { flows.answerSignIn(signIn = true, note = false) },
                onNote = { flows.answerSignIn(signIn = false, note = true) },
                onCancel = { flows.answerSignIn(signIn = false, note = false) },
            )
            if (flows.signInToAdd != null) SignInNeededDialog(
                onSignIn = { flows.answerSignInToAdd(signIn = true, note = false) },
                onNote = { flows.answerSignInToAdd(signIn = false, note = true) },
                onCancel = { flows.answerSignInToAdd(signIn = false, note = false) },
                adding = true,
            )
            flows.confirm?.let { c ->
                AlertDialog(
                    onDismissRequest = { flows.confirm = null },
                    text = { Text(c.text) },
                    confirmButton = {
                        TextButton(onClick = {
                            flows.confirm = null
                            c.onGo()
                        }) { Text(c.confirmLabel) }
                    },
                    dismissButton = { TextButton(onClick = { flows.confirm = null }) { Text("Cancel") } },
                )
            }

            // W4: one bar at a time: R4's "Trip ended" with Undo, then "Continuing the trip..."; P28's Back hint;
            // the Undo offer (P10, F30, P58; not while it shows in the open stops editor); then a plain message.
            // P7: centred in the map beside the side panel on its side (the drive overlay's or the browsing one).
            val endBar = AppRules.endBar(flows.tripEnded, flows.continuing, trip.phase, flows.endedText)
            val backHint = flows.backArmedAtMs?.let { AppRules.backHint(trip.phase) }
            val undoBar = undoShown?.takeUnless { it.inStopsEditor && flows.stopsEditorOpen && pick == null && top == null && !stopShown }
            // item 54b: while the Add stop panel shows, above it and the keyboard (upright the panel's reach, on its side the
            // keyboard beside the panel): the stop overlay reports no bottom, so the bar went behind the keyboard
            val addStopReach = panelReach?.let { if (panel == null) it else keyboardDp }
            // audit F22: upright also above an open place window, results list or stop results; at its full height at
            // its top, under the top row
            val reach = AppRules.barReachDp(addStopReach, room.onSheet, room.bottomDp)
            val navBarDp = if (reach == null) 0f else WindowInsets.navigationBars.getBottom(density) / density.density
            val barCap = windowH.value - maxOf(chromeOver.value, overlayTop.value) - navBarDp - AppRules.BAR_ROOM_DP
            val barPlace = Modifier.align(Alignment.BottomCenter).snackbarPlace(start = room.startDp.dp,
                bottom = AppRules.barBottomDp(overlayBottom.value, reach, navBarDp, barCap).dp)
            when {
                endBar != null -> Snackbar(endBar, night, barPlace, action = if (endBar != CONTINUING_TRIP) UNDO to flows::undoEnd else null)
                backHint != null -> Snackbar(backHint, night, barPlace)
                undoBar != null -> Snackbar(undoBar.text, night, barPlace, action = UNDO to flows::takeUndo)
                else -> flows.snackbar?.let { s -> Snackbar(s, night, barPlace) }
            }

            // ---- start-up order (item 3): reveal over the map, the driver notice, "Choose your state"
            if (flows.revealDone) {
                if (noticeNeeded) {
                    FirstRunNotice(onAccept = {
                        g.updateAppState { it.copy(firstRunNoticeAccepted = FIRST_RUN_NOTICE_VERSION) }
                        g.getPacks.onAppVisible()
                    })
                } else if (onlineChoiceNeeded) {
                    OnlineChoiceScreen(onChoose = { on -> g.updateOnline { if (on) it.allowOnline() else it.offlineOnly() } })
                } else if (pickerShown) {
                    StatesScreen(g.getPacks, StatesMode.FIRST_RUN, onClose = { flows.firstRunClosed = true })
                }
            } else {
                // The reveal also waits until G knows whether the first-run picker is needed (an unfinished
                // first-run download is recovered when the app becomes visible): before, the map with the
                // download chip showed for a moment before the picker (SplashReveal waits 2 s at most).
                SplashReveal(flows.mapReady && (noticeNeeded || firstRunDecided), onFinished = { flows.revealDone = true }, modifier = Modifier.fillMaxSize())
            }
        }

        // R4: the bar goes after END_UNDO_MS, or at once when a new trip begins; then the End is final
        LaunchedEffect(flows.tripEnded) {
            if (flows.tripEnded != null) {
                // audit F84a: after an End from the notification, the rest of its time
                delay(flows.endBarMs)
                flows.tripEnded = null
            }
        }
        // audit F79 (0.1.43): the speed picker closes by itself after 8 s, or when the trip leaves GUIDING
        LaunchedEffect(flows.speedPicking, phase == Phase.GUIDING) {
            if (!flows.speedPicking) return@LaunchedEffect
            if (phase != Phase.GUIDING) {
                flows.speedPicking = false
                return@LaunchedEffect
            }
            delay(SPEED_PICK_MS)
            flows.speedPicking = false
        }
        // audit F18 (0.1.43): "Updated to" goes by itself
        LaunchedEffect(updatedNote) {
            if (updatedNote != null) {
                delay(io.github.spysyweeb.beamline.app.update.UpdateRules.UPDATED_CHIP_MS)
                g.appUpdates.dismissUpdatedNote()
            }
        }
        // W3: the Undo offer goes after UNDO_BAR_MS, or the longer time the phone's accessibility settings ask for
        val accessibility = LocalAccessibilityManager.current
        LaunchedEffect(flows.undoOffer?.seq) {
            val seq = flows.undoOffer?.seq ?: return@LaunchedEffect
            delay(accessibility?.calculateRecommendedTimeoutMillis(AppRules.UNDO_BAR_MS, containsText = true, containsControls = true) ?: AppRules.UNDO_BAR_MS)
            if (flows.undoOffer?.seq == seq) flows.undoOffer = null
        }
        // P28: a second Back within BACK_AGAIN_MS leaves the app; then the hint goes
        LaunchedEffect(flows.backArmedAtMs) {
            if (flows.backArmedAtMs != null) {
                delay(AppRules.BACK_AGAIN_MS)
                flows.backArmedAtMs = null
            }
        }
        LaunchedEffect(trip.phase) {
            if (trip.phase != Phase.IDLE) { flows.tripEnded = null; flows.continuing = false }
            // P28: a reroute between the two presses (the same hint) keeps the first Back; another phase ends it
            if (!AppRules.backArmKept(flows.backArmedIn, trip.phase)) flows.backArmedAtMs = null
            // P31: the arrival's saved flag belongs to that arrival
            if (trip.phase != Phase.ARRIVED) flows.arrivalSavedId = null
            // W3 (P58): an offer about browsing goes when a trip begins
            if (trip.phase != Phase.IDLE && flows.undoOffer?.idleOnly == true) flows.undoOffer = null
            // audit F21: the stops editor belongs to a trip being planned or driven; arrival, a resume
            // offer or the trip's end by any path closes it (else it came back on the next trip)
            if (trip.phase == Phase.IDLE || trip.phase == Phase.ARRIVED || trip.phase == Phase.RESUME_OFFERED) flows.stopsEditorOpen = false
        }
        // audit F33: the map style sheet does not wait under a drive to come back after it
        LaunchedEffect(driving) { if (driving) styleSheetOpen = false }
        // item 52 (H4): a link handed over by another app opens once the map can take it: after the first-run steps,
        // the installed states scanned, and nothing of the user's open (a form, a dialog, a pick, a search to save)
        val linkReady = HandoverRules.ready(
            revealDone = flows.revealDone, noticeAccepted = !noticeNeeded, onlineChoiceMade = !onlineChoiceNeeded,
            pickerShown = pickerShown, scanned = set.scanned,
            busy = HandoverRules.busy(flows.stack.toList(), saveDialog = savedUi.dialog != null, mapPick = savedUi.mapPick != null,
                publicNotice = flows.notePending != null || flows.uploadAsk != null || flows.undoAsk != null, saveSearch = searchUi.mode == SearchMode.SAVE),
        )
        LaunchedEffect(flows.pendingLink?.seq, linkReady) { if (linkReady) flows.runPendingLink() }
        // K8: a link that opens something closes the map style sheet and the map data dialog (AppRoot's own)
        LaunchedEffect(flows.linkClears) {
            if (flows.linkClears > 0) {
                styleSheetOpen = false
                mapDataOpen = false
            }
        }
        // K9: a note belongs to the moment it was said: a change between browsing, a preview, guiding and arrival ends it
        LaunchedEffect(phaseGroup) { flows.handoverNote = null }
        // "Continuing the trip..." ends with the phase (above); a cap in case the session never leaves IDLE
        LaunchedEffect(flows.continuing) {
            if (flows.continuing) {
                delay(CONTINUING_CAP_MS)
                flows.continuing = false
            }
        }

        // audit F24 (0.1.44): 4 s from the last time a line was said, also the same line again (setting null is not counted)
        LaunchedEffect(Unit) {
            TripGates.barTimer(snapshotFlow { flows.snackbarSeq }, 4000) { flows.snackbar = null }
        }

        // 9.4 item 5: whenever the map is shown and a pack is to be shown: close States, fit the
        // map to it, say it is ready, then tell GetPacks. "Shown" includes the activity being visible:
        // the composition lives on while Beamline is in the background, and an install that ends there
        // must wait for the next time the map opens (docs/architecture-downloads.md 1.1 step 6), or the
        // snackbar would come and go unseen.
        val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
        val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

        // the comma has the trip's route: said when the app is there to be seen
        LaunchedEffect(flows.commaTookRoute, visible) { if (visible) flows.sayCommaTookRoute() }

        // 0.1.41 (docs/online-design.md 4.8, AP3-AP6): while ARRIVED, once a second: the destination's details, parked, at
        // the place, the one question. The pack's details of the destination are read as its window does (a pin or an
        // address has none: no question).
        val arrived = trip.phase == Phase.ARRIVED
        val destination = trip.stops.lastOrNull()?.place
        // S7: the destination's window follows the shown distance too
        val destDistanceKey by remember(destination, units) { derivedStateOf { sheetDistanceKey(g, flows, latestFix, destination?.point, units) } }
        val destSheet = remember(arrived, destination, detailsLoaded, ownChanges, minute, set.generation, destDistanceKey) {
            if (!arrived || destination == null) null
            else g.search.placeSheet(destination, flows.searchContext(), tripActive = false, driving = true, guiding = false)
                .let { it.copy(osm = g.osmFor(it.osm)) }
        }
        // S10, audit F45: the destination's details read as its window's are, from an effect while ARRIVED
        LaunchedEffect(arrived, destination, set.generation, minute) { if (arrived) destination?.let(g.search::loadDetails) }
        val destSheetNow by rememberUpdatedState(destSheet)
        // plan AP-1: the card is on screen (resumed; no pick, screen, stop results, Add stop panel or place window drawn over
        // the card; audit F96: a window lifted above the card leaves it in sight)
        val arrivalOnScreen by rememberUpdatedState(AppRules.arrivalDisplayed(resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED),
            picking = pick != null, layerOnTop = top != null, stopShown = stopShown, addStopShown = addStopShown, sheetShown = sheetShown && lift == 0f))
        LaunchedEffect(arrived) {
            if (!arrived) {
                flows.arrivalEnded()
                return@LaunchedEffect
            }
            while (true) {
                flows.arrivalTick(destSheetNow, g.clock.elapsedMs(), System.currentTimeMillis(), arrivalOnScreen)
                delay(PlaceQuestions.ARRIVAL_TICK_MS)
            }
        }
        val mapShown = visible && flows.revealDone && !noticeNeeded && !onlineChoiceNeeded && !pickerShown && flows.mapReady
        LaunchedEffect(showOnMap, mapShown) {
            val p = showOnMap ?: return@LaunchedEffect
            if (!mapShown) return@LaunchedEffect
            flows.closeStates()
            flows.cameraRequest = CameraTarget(fit = p.bounds, padding = EdgeInsetsDp(32f, 32f, 32f, 32f))
            // audit F87 (0.1.43): before location is allowed the line offers "Show my location" (asked in context)
            if (g.positions.hasPermission()) flows.snackbar = "${p.name} is ready." else flows.locationMessage = LocationMessage.ready(p.name)
            g.getPacks.showOnMapDone()
        }
    }
}

/**
 * The bottom row's location message ("Location is off ...") with its action (MapBottomChrome's message slot). Audit F87
 * (0.1.43): the button comes from the message's kind, never from its words.
 */
private fun messageSlot(m: LocationMessage, night: Boolean, actions: RootActions, onDismiss: () -> Unit): @Composable () -> Unit = {
    val act: (() -> Unit)? = when (m.kind.action) {
        LocationMessage.Action.NONE -> null
        LocationMessage.Action.APP_SETTINGS -> actions.openAppSettings
        LocationMessage.Action.NOTIFICATION_SETTINGS -> actions.openNotificationSettings
        LocationMessage.Action.LOCATION_SETTINGS -> actions.openLocationSettings
        LocationMessage.Action.SHOW_MY_LOCATION -> ({ onDismiss(); actions.myLocation() })
    }
    MessageCard(m.text, night, m.actionLabel?.let { label -> act?.let { label to it } }, onDismiss = onDismiss)
}

/** S7 (0.1.43): the distance the place window at [point] shows, from the newest fix while it is fresh (searchContext's rule). */
private fun sheetDistanceKey(g: AppGraph, flows: AppFlows, fix: androidx.compose.runtime.State<io.github.spysyweeb.beamline.location.Fix?>,
                             point: io.github.spysyweeb.beamline.api.model.GeoPoint?, units: io.github.spysyweeb.beamline.units.UnitFormatter): String? {
    val p = point ?: return null
    val f = fix.value?.takeIf { flows.fresh(it) } ?: return null
    return TripGates.sheetDistanceKey(io.github.spysyweeb.beamline.api.model.GeoPoint(f.lat, f.lon), p, units)
}

/** Item 52: the line about a handed-over link, with "Add a state" when it helps; TalkBack says it when it comes (the card is a live region, F22). */
private fun noteSlot(n: HandoverNote, night: Boolean, onStates: () -> Unit, onDismiss: () -> Unit): @Composable () -> Unit = {
    MessageCard(n.text, night, if (n.states) HandoverTexts.ADD_STATE to onStates else null, onDismiss = onDismiss)
}

/**
 * K1/K1a: my-location, which holds the compass (follow -> follow turned by the compass -> follow north up); MapBottomChrome's
 * location slot. Audit F63: [looking] before the first fix; [canCompass] only while the phone gives a heading. Audit F58:
 * after a tapped place the label names the press that gives the following back (K1b).
 */
private fun locationSlot(g: AppGraph, following: Boolean, looking: Boolean, canCompass: Boolean, night: Boolean, actions: RootActions): @Composable () -> Unit = {
    val compassFollow by g.director.compassFollow.collectAsState()
    val followBack by g.director.followBack.collectAsState()
    LocationButton(following = following, compass = compassFollow, bearing = g.mapBearing, night = night, looking = looking, canCompass = canCompass,
        followBack = followBack, onClick = actions.myLocation)
}

/** About (2.8): version, style, installed maps with their sizes, every credit. */
private fun aboutUi(context: Context, g: AppGraph, set: InstalledSet): AboutUi {
    val build = buildString {
        append(if (BuildConfig.DEBUG) "Debug build" else "Release build")
        if (!BuildConfig.DEBUG && BuildConfig.TEST_EXTRAS) append(" with test extras")
        append(", map drawn with MapLibre (${if (BuildConfig.MAP_RENDERER == "opengl") "OpenGL ES" else BuildConfig.MAP_RENDERER})")
    }
    return AboutUi(
        appName = context.applicationInfo.loadLabel(context.packageManager).toString(),
        versionText = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        buildText = build,
        styleText = "Map style ${g.styleVersion.sha256.take(12)}",
        // The date and the size as the States screen writes them ("Nov 14, 2026", "1.3 GB").
        packs = set.packs.map { AboutPackUi(it.name, StatesTexts.date(it.osmSnapshot), StatesTexts.size(it.bytesOnDisk)) },
        dataCredits = mapDataCredits(set),
    )
}

/**
 * The full list of map sources (5.4 item 4): About's "Map data" and the credit's dialog. The
 * OpenStreetMap licence with where to read it, the overview's sources, and each installed state's
 * own credit line as the map's line had it.
 */
internal fun mapDataCredits(set: InstalledSet): List<String> =
    listOf(AppRules.OSM_LICENCE, "US overview: Natural Earth; US Census Bureau") + set.packs.map { "${it.name}: ${it.attribution}" }

/**
 * Room for S's pick bar under the credit line and the my-location button (5.4 item 4: they stay above
 * the bar). MapPickBar fills the screen, so its bar cannot be measured from here; this follows its
 * layout (MapPickContent): 16 dp padding above and below, the title (17 sp, up to two lines), the
 * coordinates, note and problem lines (14 sp), 12 dp and the buttons, above the navigation bar, plus a
 * 12 dp gap. A fixed 168 dp left the credit's last line and half of the button under the bar.
 */
@Composable
private fun pickBarRoom(ui: MapPickUi): Dp {
    val fontScale = LocalDensity.current.fontScale
    val title = 24f * fontScale
    val line = 20f * fontScale
    var h = 32f + title * (if (ui.title.length > 28) 2 else 1) + 12f + 48f
    if (ui.subtitle != null) h += line
    if (ui.note != null) h += line
    if (ui.problem != null) h += 8f + 2 * line
    return h.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 12.dp
}

/** Rule R4's bar (docs/architecture.md 3.10). */
/** The chip over a part of the map no installed state covers (AppFlows.noMapHere); a tap opens States. */
/** S11b: the words of "Search this area" for [state] and the results' [query]. */
internal fun areaChip(state: AppFlows.AreaSearch, query: String) = when (state) {
    AppFlows.AreaSearch.OFFERED -> io.github.spysyweeb.beamline.feature.states.MapChip("Search this area", "Search this area for $query")
    AppFlows.AreaSearch.SEARCHING -> io.github.spysyweeb.beamline.feature.states.MapChip("Searching this area…", "Searching this area for $query")
    AppFlows.AreaSearch.NONE_HERE -> io.github.spysyweeb.beamline.feature.states.MapChip("Nothing found in this area", "Nothing found for $query in this area. Move the map to search again")
    // audit F9 (0.1.43): a pack could not be read; a tap searches the area again
    AppFlows.AreaSearch.FAILED -> io.github.spysyweeb.beamline.feature.states.MapChip("Could not search this area · Try again", "Could not search this area for $query. Tap to try again")
}

/** Audit F23: the failed-map card's buttons beside OK. */
private const val TRY_AGAIN = "Try again"
private const val STATES = "States"

internal val NO_MAP_HERE = io.github.spysyweeb.beamline.feature.states.MapChip("No map for this area. Add a state.", "No map for this area. Add a state. Opens States")
/** From this zoom on the plain overview is all a place outside the installed states shows. */
internal const val NO_MAP_FROM_ZOOM = 9.0
internal const val TRIP_ENDED = "Trip ended"
/** Audit F31: the route closed before it started (X or Back), with Undo. */
internal const val DIRECTIONS_CLOSED = "Directions closed"
internal const val CONTINUING_TRIP = "Continuing the trip..."
internal const val UNDO = "Undo"
/** Longer than the session's 15 s wait for a fix before it offers the trip again. */
internal const val CONTINUING_CAP_MS = 20_000L
/** Audit F79 (0.1.43): the speed picker opened by a tap on the sign closes by itself after this. */
internal const val SPEED_PICK_MS = 8_000L
/** Audit F28: the drive screens' saved state while a screen covers them. */
private const val DRIVE_STATE_KEY = "drive"
/** Item 51: the drive overlay drawn over the stop results (its own saved state; the main one's is kept meanwhile). */
private const val DRIVE_STOP_KEY = "drive-stop"
/** Audit F26: how long a place window stays before its drive time is asked. */
internal const val ESTIMATE_SETTLE_MS = 350L

/** Item 47: how long the screen's insets must stay the same before the camera refits to them. */
private const val INSETS_SETTLE_MS = 60L

/**
 * Item 47: the screen over the map and how deep the stack is (deeper: opened over another; shallower: closed). Item 54b
 * (plan AF-4): [overPanel], the screen opens over the Add stop panel (AppRules.opensOverPanel): it comes in at once.
 */
private data class ScreenStep(val layer: Layer, val depth: Int, val overPanel: Boolean = false)

/** Item 47: how long a screen takes to slide in or out. */
internal const val SCREEN_SLIDE_MS = 280

/**
 * Item 47: a screen opened slides in from the right and the one under it moves a quarter to the left;
 * closed, it slides out to the right on top and the one under comes back. Search opened from the map
 * grows down from the search bar and shrinks back into it.
 */
private fun screenTransition(from: ScreenStep?, to: ScreenStep?): ContentTransform {
    val slide = tween<IntOffset>(SCREEN_SLIDE_MS, easing = FastOutSlowInEasing)
    val grow = tween<IntSize>(SCREEN_SLIDE_MS, easing = FastOutSlowInEasing)
    val searchFromMap = from == null && to?.layer is Layer.Search
    val searchToMap = to == null && from?.layer is Layer.Search
    return when {
        // item 54b (plan AF-4): "View all" or Saved places over the Add stop panel, which goes at once: no slide over a bare map
        from == null && to?.overPanel == true -> ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)), sizeTransform = null)
        searchFromMap -> ContentTransform(fadeIn(tween(SCREEN_SLIDE_MS / 2)) + expandVertically(grow, expandFrom = Alignment.Top), fadeOut(tween(0)),
            sizeTransform = null)
        searchToMap -> ContentTransform(fadeIn(tween(0)), fadeOut(tween(SCREEN_SLIDE_MS)) + shrinkVertically(grow, shrinkTowards = Alignment.Top),
            targetContentZIndex = -1f, sizeTransform = null)
        to == null || (from != null && to.depth < from.depth) ->
            // closed: the leaving screen slides out on top
            ContentTransform(slideInHorizontally(slide) { -it / 4 }, slideOutHorizontally(slide) { it }, targetContentZIndex = -1f, sizeTransform = null)
        else -> ContentTransform(slideInHorizontally(slide) { it }, slideOutHorizontally(slide) { -it / 4 }, sizeTransform = null)
    }
}

/**
 * Audit F20: what a screen over the map shows while it slides out. Its state is cleared as it is
 * closed (the search reset, the editor's session gone), so the leaving screen keeps the last value it
 * showed while visible instead of drawing an empty page for the slide.
 */
@Composable
private fun <T> androidx.compose.animation.AnimatedVisibilityScope.keptWhileLeaving(value: T): T {
    val kept = remember { KeptValue(value) }
    if (transition.targetState != androidx.compose.animation.EnterExitState.PostExit) kept.value = value
    return kept.value
}

/** A plain holder (not state: it is read in the same composition that writes it). */
private class KeptValue<T>(var value: T)
