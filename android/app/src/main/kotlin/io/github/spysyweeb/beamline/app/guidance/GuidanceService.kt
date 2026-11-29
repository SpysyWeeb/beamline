package io.github.spysyweeb.beamline.app.guidance

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.spysyweeb.beamline.api.nav.AnnounceStage
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.app.BeamlineApplication
import io.github.spysyweeb.beamline.app.MainActivity
import io.github.spysyweeb.beamline.feature.drive.DrivePresenter
import io.github.spysyweeb.beamline.feature.drive.GuidanceNotificationText
import io.github.spysyweeb.beamline.feature.drive.NotificationPacer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process at foreground priority while a trip is guided (docs/architecture.md section 4):
 * type `location`, started from the visible activity when the trip enters GUIDING, REROUTING or
 * ARRIVED, stopped by itself when it leaves them. It holds no logic: the notification's text is
 * DrivePresenter.notification, paced by NotificationPacer (rule D6, D's note: `next` on every trip
 * state, and after a null again at `heldUntilMs`). Channel "Guidance": low importance, silent,
 * ongoing; a tap opens the app. Audit F84 (0.1.43): the action "End trip" needs a second tap within 5 s
 * ([EndConfirm]; it reads "Tap again to end" meanwhile), then AppFlows.endFromNotification ends the trip and the
 * "Trip ended" bar with Undo shows when the app comes back in time. Channel "Turn alerts" (high importance,
 * vibration, no sound): one heads-up per maneuver at the session's Announce(NOW) while no activity of the app
 * is started ([TurnAlerts]); it goes after 8 s, when the app comes to the front or the service stops. A
 * refused foreground start is told to the app (AppGraph.guidanceRefused), which tries again at its next start.
 *
 * A simulated drive needs no location, and Android 14+ refuses a location-type foreground service
 * without a location grant: with no grant the service is started as a plain service that only posts
 * the notification (no foreground priority; guidance itself runs in the process, as it always does).
 */
class GuidanceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var foreground = false
    private var held: Runnable? = null
    private lateinit var pacer: NotificationPacer
    /** The text posted last (F84a: posted again when the End action's words change). */
    private var lastText: GuidanceNotificationText? = null
    /** F84a: "Tap again to end" goes back to "End trip" after END_CONFIRM_MS. */
    private val endRevert = Runnable { endConfirm.reset(); lastText?.let { notify(it) } }
    private val turnAlerts = TurnAlerts()

    private val graph get() = (application as BeamlineApplication).graph

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END) {
            // F84a: a first tap only arms; the second within END_CONFIRM_MS ends the trip (through the app's flows: Undo)
            handler.removeCallbacks(endRevert)
            if (endConfirm.tap(graph.clock.elapsedMs())) {
                graph.flows.endFromNotification()
            } else {
                lastText?.let { notify(it) }
                handler.postDelayed(endRevert, EndConfirm.END_CONFIRM_MS)
            }
            if (!started) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) {
            // POST_NOTIFICATIONS was granted after the service had started (the first Start asks
            // it while guidance begins): what was posted before was not shown, and the pacer
            // posts again only when the text changes (a car still standing at the start).
            if (started) DrivePresenter.notification(graph.session.state.value, graph.units.value)?.let { notify(it) } else stopSelf()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        started = true
        running = true
        pacer = NotificationPacer((graph.guidanceRules.notificationMinIntervalS * 1000).toLong())
        endConfirm.reset()
        ensureChannel(this)
        val trip = graph.session.state.value
        val first = DrivePresenter.notification(trip, graph.units.value) ?: GuidanceNotificationText("Beamline", "Guidance")
        if (intent?.action == ACTION_NOTIFY_ONLY) {
            // No location grant (a simulated drive): the notification without foreground priority.
            notify(first)
            Log.i(TAG, "guidance service started without foreground: no location grant")
        } else {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, build(first), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                foreground = true
            } catch (e: RuntimeException) {
                // The grant was taken back between the check and the start: guidance goes on in the
                // visible app, without the service.
                Log.w(TAG, "guidance service not started: ${e.javaClass.simpleName}") // log-ok: an exception's class name
                // F84b: the app says so once for this trip and tries again when its activity starts next
                graph.guidanceRefused.value = true
                stop()
                return START_NOT_STICKY
            }
            Log.i(TAG, "guidance service started")
        }
        scope.launch {
            graph.session.state.collect { s ->
                if (!graph.driving(s.phase)) {
                    stop()
                } else {
                    post(s)
                }
            }
        }
        // F84c: a heads-up at each maneuver while the app is not in front; it goes when the app comes to the front
        scope.launch {
            graph.session.events.collect { e ->
                when (e) {
                    is TripEvent.RouteReplaced, is TripEvent.GuidanceStarted -> turnAlerts.newRoute()
                    is TripEvent.Announce -> if (e.stage == AnnounceStage.NOW) turnAlert(e.maneuverIndex)
                    else -> Unit
                }
            }
        }
        scope.launch { graph.visible.collect { if (it) cancelTurnAlert() } }
        return START_NOT_STICKY
    }

    /** D6: at once on a maneuver change, else at most every notification.min_interval_s. */
    private fun post(trip: TripState) {
        held?.let(handler::removeCallbacks)
        held = null
        val now = graph.clock.elapsedMs()
        val text = pacer.next(trip, graph.units.value, now)
        if (text != null) {
            notify(text)
            return
        }
        pacer.heldUntilMs()?.let { at ->
            val r = Runnable { post(graph.session.state.value) }
            held = r
            handler.postDelayed(r, (at - now).coerceAtLeast(0))
        }
    }

    /** F84c: one heads-up for [maneuverIndex] when [TurnAlerts] lets it go; its words are the notification's. */
    private fun turnAlert(maneuverIndex: Int) {
        val s = graph.session.state.value
        if (!turnAlerts.post(graph.visible.value, s.phase, maneuverIndex)) return
        val text = DrivePresenter.notification(s, graph.units.value) ?: return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val n = NotificationCompat.Builder(this, TurnAlerts.CHANNEL_ID)
            .setSmallIcon(io.github.spysyweeb.beamline.feature.about.R.drawable.ic_launcher_monochrome)
            .setContentTitle(text.title)
            .setContentText(text.text)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
            .setSilent(false)
            .setAutoCancel(true)
            .setTimeoutAfter(TurnAlerts.SHOWN_MS)
            .setContentIntent(openIntent())
            .build()
        try {
            nm.notify(TurnAlerts.NOTIFICATION_ID, n)
            Log.i(TAG, "turn alert posted") // plain literal
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS refused: Settings' Notifications row says so
        }
    }

    private fun cancelTurnAlert() {
        getSystemService(NotificationManager::class.java)?.cancel(TurnAlerts.NOTIFICATION_ID)
    }

    private fun notify(text: GuidanceNotificationText) {
        lastText = text
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, build(text))
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS refused: guidance still runs, the notification is not visible.
        }
    }

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun build(text: GuidanceNotificationText): Notification {
        lastText = text
        val open = openIntent()
        val end = PendingIntent.getService(
            this, 1, Intent(this, GuidanceService::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(io.github.spysyweeb.beamline.feature.about.R.drawable.ic_launcher_monochrome)
            .setContentTitle(text.title)
            .setContentText(text.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, if (endConfirm.armed(graph.clock.elapsedMs())) EndConfirm.END_AGAIN_LABEL else EndConfirm.END_LABEL, end)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun stop() {
        held?.let(handler::removeCallbacks)
        held = null
        handler.removeCallbacks(endRevert)
        endConfirm.reset()
        cancelTurnAlert()
        running = false
        if (foreground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) else cancelNotification()
        stopSelf()
    }

    /** A notification posted without foreground priority goes with the service (also when Android stops it in the background). */
    private fun cancelNotification() {
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        running = false
        held?.let(handler::removeCallbacks)
        handler.removeCallbacks(endRevert)
        if (started && !foreground) cancelNotification()
        if (started) cancelTurnAlert()
        scope.cancel()
        Log.i(TAG, "guidance service stopped")
        super.onDestroy()
    }

    companion object {
        const val TAG = "BeamlineGuidance"
        const val CHANNEL_ID = "guidance"
        const val NOTIFICATION_ID = 4310
        const val ACTION_END = "io.github.spysyweeb.beamline.guidance.END"
        const val ACTION_REFRESH = "io.github.spysyweeb.beamline.guidance.REFRESH"
        const val ACTION_NOTIFY_ONLY = "io.github.spysyweeb.beamline.guidance.NOTIFY_ONLY"

        /** F84a: the End action's second tap (kept with the class: a tap may reach a service made anew for it). */
        private val endConfirm = EndConfirm()

        /** True from start until the service stops (main thread). */
        @Volatile var running = false
            private set

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Guidance", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                })
            }
            // F84c: the turn alerts: a heads-up that vibrates, with no sound (guidance is silent)
            if (nm.getNotificationChannel(TurnAlerts.CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(TurnAlerts.CHANNEL_ID, TurnAlerts.CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(true)
                    setShowBadge(false)
                })
            }
        }

        /** The notification permission was just granted: the running service posts its text again. */
        fun refresh(context: Context) {
            if (!running) return
            try {
                context.startService(Intent(context, GuidanceService::class.java).setAction(ACTION_REFRESH))
            } catch (e: RuntimeException) {
                Log.w(TAG, "guidance notification not refreshed: ${e.javaClass.simpleName}") // log-ok: an exception's class name
            }
        }

        /**
         * From the visible activity only (Android 12+ forbids a background start). With a location
         * grant (precise or approximate) a foreground service of type location; without one (a
         * simulated drive) a plain service that posts the notification.
         */
        fun start(context: Context): Boolean {
            if (running) return true
            val located = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            try {
                val intent = Intent(context, GuidanceService::class.java)
                if (located) ContextCompat.startForegroundService(context, intent) else context.startService(intent.setAction(ACTION_NOTIFY_ONLY))
                return true
            } catch (e: RuntimeException) {
                Log.w(TAG, "guidance service refused: ${e.javaClass.simpleName}") // log-ok: an exception's class name
                return false
            }
        }
    }
}
