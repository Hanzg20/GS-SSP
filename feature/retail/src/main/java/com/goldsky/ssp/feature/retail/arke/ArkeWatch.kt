package com.goldsky.ssp.feature.retail.arke

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.goldsky.ssp.common.FeedbackManager
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.feature.retail.dine.parseIso
import com.goldsky.ssp.payment.ArkeOrderRepository
import com.goldsky.ssp.payment.ArkeOrderRepository.Order
import com.goldsky.ssp.payment.UiLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Uber cancels an order nobody accepted after 11.5 min; counted from when it reached us, rounded down. */
private const val UBER_ACCEPT_MS = 11 * 60_000L

/** Until when a NEW order can be accepted (then it is cancelled and refunded on its own); null = no deadline. */
fun acceptDeadline(o: Order): Long? = when {
    o.status != ArkeOrderRepository.NEW || o.uberDone -> null
    o.isUber -> parseIso(o.created_at)?.plus(UBER_ACCEPT_MS)
    else -> parseIso(o.accept_by)
}

/** Minutes left to accept a NEW order; null = no deadline. */
fun minutesLeft(o: Order, now: Long = System.currentTimeMillis()): Int? =
    acceptDeadline(o)?.let { Math.ceil((it - now) / 60000.0).toInt() }

/**
 * The clock on an order's note (CountdownRing): a NEW order counts down to its accept deadline, an accepted
 * one to the time promised to the customer. First = deadline, second = when that count started; null = none.
 */
fun countdownOf(o: Order): Pair<Long, Long>? = when {
    o.uberDone -> null
    o.status == ArkeOrderRepository.NEW -> acceptDeadline(o)?.let { d -> d to (parseIso(o.created_at) ?: parseIso(o.paid_at) ?: d) }
    o.status == ArkeOrderRepository.ACCEPTED -> parseIso(o.ready_by)?.let { d -> d to (parseIso(o.accepted_at) ?: parseIso(o.paid_at) ?: d) }
    else -> null
}

const val URGENT_MIN = 5
fun urgent(o: Order, now: Long = System.currentTimeMillis()): Boolean = minutesLeft(o, now)?.let { it <= URGENT_MIN } == true

/** What an order needs staff to hear about now; null = nothing. */
enum class OrderAlert { NEW, URGENT, CANCELLED }

fun alertOf(o: Order, now: Long = System.currentTimeMillis()): OrderAlert? = when {
    o.cancel_alert -> OrderAlert.CANCELLED
    urgent(o, now) -> OrderAlert.URGENT
    o.status == ArkeOrderRepository.NEW && !o.uberDone -> OrderAlert.NEW
    else -> null
}

/** Between two chimes while a new order still waits (checked on each refresh, so about every 32 s). */
const val CHIME_AGAIN_MS = 28_000L

/** Whether to chime now: an order just came in, or one still waits [sinceLast] ms after the last chime (null = none yet). */
fun chimeDue(fresh: Boolean, waiting: Boolean, sinceLast: Long?): Boolean =
    fresh || waiting && (sinceLast == null || sinceLast >= CHIME_AGAIN_MS)

/**
 * Watches the store's online orders for the whole app, and rings. Deliberately not tied to the
 * screen: Compose stops updating once Ourea is behind another app, and the chime used to live
 * there (2026-11-30: no sound in the background or on the PIN screen). [ArkeAlertService] keeps
 * the app alive meanwhile.
 *  * a new order: a chime of [CHIME_BEEPS] beeps, again every half minute until it is answered (2026-11-30: the one
 *    beep there was lasts 0.3 s, and was missed on the PIN screen);
 *  * a new order about to be cancelled, and an accepted one the platform cancelled (until staff
 *    confirm it): the alarm on every refresh;
 *  * while staff can't see Ourea, also a notification per order (tap = the online orders screen).
 * Main thread only.
 */
object ArkeWatch {
    private const val TAG = "ArkeWatch"
    private const val REFRESH_MS = 8000L
    private const val CHIME_BEEPS = 4
    const val CHANNEL_WATCH = "online_orders_watch"
    private const val CHANNEL_ALERT = "online_orders_alert"
    private const val NOTE_TAG = "online_order"
    const val EXTRA_OPEN_ONLINE = "open_online_orders"

    var orders by mutableStateOf<List<Order>>(emptyList())
        private set
    /** false = the cloud couldn't be reached on the last refresh. */
    var online by mutableStateOf(true)
        private set
    /** The newest order that just came in (for a banner), until dismissed or handled. */
    var latestArrival by mutableStateOf<Order?>(null)
        private set
    /** A notification was tapped: the shell shows the online orders, then sets this back. */
    var openRequested by mutableStateOf(false)

    /** Ourea is on screen / somebody is signed in: both = staff see the banners, no notification needed. */
    var started = false
    var signedIn = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val refreshing = Mutex()
    private var poller: Job? = null
    private var app: Context? = null

    /** NEW orders already chimed for. Empty at start: an order still waiting then chimes too. */
    private val chimed = mutableSetOf<String>()
    /** When the last chime or alarm rang (elapsedRealtime); null = not yet. */
    private var rangAt: Long? = null
    /** Order id -> what its notification says now. */
    private val notified = mutableMapOf<String, OrderAlert>()

    fun start(context: Context) {
        app = context.applicationContext
        if (poller?.isActive == true) return
        poller = scope.launch {
            while (isActive) {
                // Nothing may stop the watch: a failed round is logged, the next one tries again.
                try { refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.e(TAG, "refresh: ${e.message}") }
                delay(REFRESH_MS)
            }
        }
    }

    /** No more watching here (this terminal became the kitchen display). */
    fun stop() { poller?.cancel(); poller = null }

    fun dismissArrival() { latestArrival = null }

    suspend fun refresh() = refreshing.withLock {
        val list = ArkeOrderRepository.orders()
        online = list != null
        // Not read: what's already known still counts (an order can run out of time while offline).
        val now = list ?: orders
        if (list != null) {
            orders = list
            chimed.retainAll(list.map { it.id }.toSet())
        }
        val alerts = now.mapNotNull { o -> alertOf(o)?.let { o to it } }
        val fresh = alerts.filter { (o, a) -> a != OrderAlert.CANCELLED && chimed.add(o.id) }.map { it.first }
        if (fresh.isNotEmpty()) latestArrival = fresh.maxByOrNull { it.paid_at ?: "" }
        if (latestArrival?.let { a -> now.none { it.id == a.id && it.status == ArkeOrderRepository.NEW } } == true) latestArrival = null
        app?.let { ctx ->
            val clock = SystemClock.elapsedRealtime()
            if (alerts.any { it.second != OrderAlert.NEW }) {
                rangAt = clock
                ring(AudioManager.STREAM_ALARM, ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1500)
                FeedbackManager.vibrate(ctx, 800)
            } else if (chimeDue(fresh.isNotEmpty(), alerts.isNotEmpty(), rangAt?.let { clock - it })) {
                rangAt = clock
                // The tone itself ends after 0.3 s whatever the length asked for, so it is played again.
                // On the alarm volume too: one volume for every order sound, about 4 dB louder at the same setting on the
                // Lenovo tablet (2026-11-30, "too quiet"), and a tablet set to silent still chimes.
                ring(AudioManager.STREAM_ALARM, ToneGenerator.TONE_PROP_PROMPT, 600, CHIME_BEEPS)
                FeedbackManager.vibrate(ctx, 500)
            }
            showNotifications(ctx, alerts)
        }
    }

    private fun ring(stream: Int, tone: Int, ms: Int, times: Int = 1) {
        try {
            val t = ToneGenerator(stream, 100)
            scope.launch {
                // Released whatever happens, or ringing every few seconds uses up the device's audio tracks.
                try { repeat(times) { t.startTone(tone, ms); delay(ms.toLong()) }; delay(300) } finally { t.release() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "no tone: ${e.message}") // the banner and the notification still show
        }
    }

    private fun showNotifications(ctx: Context, alerts: List<Pair<Order, OrderAlert>>) {
        val nm = NotificationManagerCompat.from(ctx)
        val wanted = if (started && signedIn) emptyMap() else alerts.associate { (o, a) -> o.id to (o to a) }
        (notified.keys - wanted.keys).forEach { nm.cancel(NOTE_TAG, it.hashCode()); notified.remove(it) }
        if (wanted.isEmpty()) return
        ensureChannels(ctx)
        val text = UiLanguage.wrap(ctx)
        wanted.forEach { (id, w) ->
            val (o, alert) = w
            if (notified[id] == alert) return@forEach // already showing exactly this
            val title = text.getString(when (alert) {
                OrderAlert.NEW -> R.string.arke_new_banner
                OrderAlert.URGENT -> R.string.arke_notify_urgent
                OrderAlert.CANCELLED -> if (o.out_at != null) R.string.arke_cancel_alert_out else R.string.arke_cancel_alert
            }, o.pickup_code ?: "")
            val note = NotificationCompat.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title)
                .setContentText(text.getString(R.string.arke_notify_open))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(if (alert == OrderAlert.NEW) Notification.CATEGORY_MESSAGE else Notification.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(alert != OrderAlert.NEW)
                .setContentIntent(openIntent(ctx))
                .build()
            try {
                nm.notify(NOTE_TAG, id.hashCode(), note)
                notified[id] = alert
            } catch (e: SecurityException) {
                Log.w(TAG, "notifications not allowed: ${e.message}") // still rings
            }
        }
    }

    /** The running POS (its cart kept) on its online orders screen; not the splash screen, which would start it again. */
    fun openIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 7101,
        Intent("com.goldsky.ssp.action.MAIN").setPackage(ctx.packageName).putExtra(EXTRA_OPEN_ONLINE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val text = UiLanguage.wrap(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_WATCH, text.getString(R.string.arke_watch_title), NotificationManager.IMPORTANCE_LOW))
        // Pops up but silent: ring() makes the sound.
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERT, text.getString(R.string.arke_title), NotificationManager.IMPORTANCE_HIGH)
            .apply { setSound(null, null); lockscreenVisibility = Notification.VISIBILITY_PUBLIC })
    }
}
