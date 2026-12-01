package com.goldsky.ssp.ui

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.Window
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.DiagnosticManager
import com.goldsky.ssp.payment.HeartbeatWorker
import com.goldsky.ssp.payment.KioskFront
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Keeps customers (and false touches) out of Android on the unattended kiosks (Wash, Timer).
 * 253, 2026-11-30 10:17: the system bars were open and Wash was behind them. On 255, with
 * IMMERSIVE_STICKY alone, one swipe from the top brought up the status bar AND Back / Home /
 * Recents, and Back on Wash's home screen closed MainActivity (Splash, then a new
 * MainActivity in the same process).
 *
 *  - Bars: with `android.permission.CLOUDPOS_REAL_FULLSCREEN` in the manifest (a normal
 *    permission) the WizarPOS ROM ignores the swipe while a sticky-immersive window of ours
 *    hides both bars (DisplayPolicy.requestTransientBars, read on 255). A dialog is
 *    a window of its own and needs [fullScreen] too. Don't count on Back / Home on Android's
 *    pages: no swipe showed them on 255's network page (its own arrow returns). Not the ROM's
 *    StatusBarManager.hideBars(3): system-wide, and a sticky-immersive window ignores it
 *    (tried on 255: getBarsVisibility said 3, the swipe still showed both bars).
 *  - Back: does nothing on the customer screens; the technician pages keep it.
 *  - Something over our resumed screen (notification shade, system dialog): reported
 *    (KIOSK_FOCUS_LOST) and sent as not in front. [KioskFront.inFront] can't see it: the
 *    process stays in the foreground under the shade. Android 10+ only.
 */
object KioskLock {
    private const val TAG = "KioskLock"
    private const val POLL_MS = 2_000L
    private const val LOST_MS = 10_000L
    private const val REPORT_GAP_MS = 10 * 60_000L

    private var installed = false
    private var resumed: Activity? = null
    private var lastReportAt = 0L
    private val tracker = FocusLossTracker(LOST_MS)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Call from the kiosk activity's onCreate, every time: Back is blocked per activity. */
    fun install(activity: ComponentActivity) {
        blockBack(activity)
        if (installed) return
        installed = true
        activity.application.registerActivityLifecycleCallbacks(Callbacks)
        handler.postDelayed(object : Runnable {
            override fun run() { poll(); handler.postDelayed(this, POLL_MS) }
        }, POLL_MS)
    }

    /** Both bars hidden for [window], a dialog's own (same flags as BaseAdActivity). Call before it is shown. */
    @Suppress("DEPRECATION")
    fun fullScreen(window: Window?) {
        window?.decorView?.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    /** Added before the screen's own BackHandlers, so those (Timer's technician panel) still win. */
    private fun blockBack(activity: ComponentActivity) {
        activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { Log.i(TAG, "Back ignored on ${activity.javaClass.simpleName}") }
        })
    }

    private object Callbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            // The main screen calls install() itself; the technician pages keep Back.
            if (activity is AdActivity || activity is VipActivity) blockBack(activity as ComponentActivity)
        }

        override fun onActivityResumed(activity: Activity) {
            resumed = activity
            tracker.reset()
        }

        override fun onActivityPaused(activity: Activity) {
            if (resumed !== activity) return
            resumed = null
            // Another screen is in front now; KioskFront.inFront() tells whether it's ours.
            tracker.reset()
            KioskFront.blocked = false
        }

        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    private fun poll() {
        val activity = resumed ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val screenOn = runCatching { activity.getSystemService(PowerManager::class.java).isInteractive }.getOrDefault(true)
        // All our windows: our own dialogs take the focus from the activity's window.
        val focused = !screenOn || WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }
        val now = SystemClock.elapsedRealtime()
        when (tracker.update(focused, now)) {
            FocusLossTracker.Change.LOST -> onCovered(activity, now)
            FocusLossTracker.Change.BACK -> {
                KioskFront.blocked = false
                Log.w(TAG, "Screen free again")
                heartbeat(activity.application)
            }
            null -> Unit
        }
    }

    private fun onCovered(activity: Activity, now: Long) {
        KioskFront.blocked = true
        val screen = activity.javaClass.simpleName
        Log.w(TAG, "Something covers $screen")
        heartbeat(activity.application)
        if (lastReportAt != 0L && now - lastReportAt < REPORT_GAP_MS) return
        lastReportAt = now
        val trace = "something over $screen for ${LOST_MS / 1000}s while it was on screen (notification shade or " +
            "system dialog); holdsHomeRole=${BootFrontGuard.holdsHome(activity.application)}"
        runCatching {
            DiagnosticManager.reportError(DeviceRepository.getPersistedDeviceSn().orEmpty(), "KIOSK_FOCUS_LOST", severity = "WARNING", trace = trace)
        }
    }

    private fun heartbeat(app: Application) {
        scope.launch { HeartbeatWorker.send(app) }
    }
}

/** Tells when focus has been gone for [limitMs], once, and when it is back after that. */
class FocusLossTracker(private val limitMs: Long) {
    enum class Change { LOST, BACK }

    private var since = -1L
    private var lost = false

    fun update(focused: Boolean, nowMs: Long): Change? {
        if (focused) {
            since = -1L
            if (!lost) return null
            lost = false
            return Change.BACK
        }
        if (since < 0) since = nowMs
        if (lost || nowMs - since < limitMs) return null
        lost = true
        return Change.LOST
    }

    fun reset() {
        since = -1L
        lost = false
    }
}
