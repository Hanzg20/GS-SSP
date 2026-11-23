package com.goldsky.ssp.feature.apex

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.goldsky.ssp.payment.ApexRepository
import com.goldsky.ssp.payment.BeaverNotices
import com.goldsky.ssp.payment.BeaverNotices.Priority
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Gold = Color(0xFFF5B301)
private val Sky = Color(0xFF0EA5E9)
private val Orange = Color(0xFFF97316)
private val Red = Color(0xFFEF4444)
private val Ink = Color(0xFF111827)

/** Where 小海狸 lives in this app: he comes out of there and goes back there. */
enum class BeaverHome {
    /** Ourea: the sidebar mascot, top-left; he slides out to the right. */
    SIDEBAR,
    /** Iris: the "Beaver" tab in the middle of the bottom bar; he pops up from it. */
    TABBAR
}

/** Urgent: money or a promise at stake. Quiet: only the corner badge, no bubble. */
private fun alertPriority(kind: String): Priority = when (kind) {
    "offline_card", "delivery_out" -> Priority.URGENT
    "guest_missing", "guest_diet" -> Priority.QUIET
    else -> Priority.NORMAL
}

/** Where "去处理" goes for each alert (BeaverNotices.Notice.action). */
private fun alertAction(kind: String): String = when (kind) {
    "low_stock" -> "products"
    "checklist_late" -> "journal:checklist"
    "todo_overdue" -> "journal:todo"
    "long_shift" -> "journal"
    "delivery_out" -> "delivery"
    "offline_card" -> "transactions"
    else -> "apex"
}

/**
 * 小海狸 speaks up (owner 2026-11-23). Notices come out of his corner [home] with a speech
 * bubble and go back there. Several new alerts at once = one summary bubble; urgent ones
 * stay until tapped and chime; quiet ones are only the corner badge. "去处理" calls
 * [onAction] with the notice's place ("products", "journal", "journal:todo",
 * "journal:checklist", "delivery", "transactions", "apex"); "稍后" brings it back in 30 minutes.
 *
 * Put it once on an app's main screen. [enabled] false (a payment on screen) holds the queue.
 * [homeOffset]: how far from the screen edge his corner is (sidebar mascot's top / tab bar height).
 */
@Composable
fun BeaverNoticeHost(enabled: Boolean, home: BeaverHome, homeOffset: Dp, onAction: (String) -> Unit) {
    val context = LocalContext.current

    // New alerts: one bubble, or one summary for several (each kind + count is said once).
    val alerts = ApexMascot.alerts
    LaunchedEffect(alerts) {
        val fresh = alerts
            .filter { alertPriority(it.kind) != Priority.QUIET }
            .filter { BeaverNotices.firstTime("alert:${it.kind}:${it.count}:${it.names.joinToString()}") }
        fun notice(a: ApexRepository.Alert) = BeaverNotices.Notice(
            "a:${a.kind}:${a.count}:${a.names.joinToString()}", BeaverNotices.Kind.NOTICE,
            alertText(context, a), priority = alertPriority(a.kind), action = alertAction(a.kind))
        when {
            fresh.size == 1 -> BeaverNotices.post(notice(fresh[0]))
            fresh.size > 1 -> BeaverNotices.post(BeaverNotices.Notice(
                "sum:" + fresh.joinToString { "${it.kind}${it.count}" }, BeaverNotices.Kind.NOTICE,
                context.getString(R.string.beaver_notice_summary, fresh.size),
                priority = fresh.minOf { alertPriority(it.kind) },
                lines = fresh.map { BeaverNotices.Line(alertText(context, it), alertAction(it.kind)) }))
        }
    }

    // Debug builds only: adb posts a test notice --
    //   adb shell am broadcast -a com.goldsky.ssp.BEAVER_TEST -p <package> --es text "…"
    //     [--es priority URGENT|NORMAL] [--es kind REMINDER|NOTICE|ANNOUNCEMENT] [--es action journal:todo] [--el later_ms 60000]
    val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    if (debuggable) DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                if (i.hasExtra("later_ms")) BeaverNotices.snoozeMillis = i.getLongExtra("later_ms", BeaverNotices.snoozeMillis)
                val text = i.getStringExtra("text") ?: return
                BeaverNotices.post(BeaverNotices.Notice("test:${System.currentTimeMillis()}",
                    runCatching { BeaverNotices.Kind.valueOf(i.getStringExtra("kind") ?: "NOTICE") }.getOrDefault(BeaverNotices.Kind.NOTICE),
                    text, priority = runCatching { Priority.valueOf(i.getStringExtra("priority") ?: "NORMAL") }.getOrDefault(Priority.NORMAL),
                    action = i.getStringExtra("action")))
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(context, receiver,
            android.content.IntentFilter("com.goldsky.ssp.BEAVER_TEST"), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    val scope = rememberCoroutineScope()
    val queue by BeaverNotices.queue.collectAsState()
    val current = queue.firstOrNull()
    var shown by remember { mutableStateOf<BeaverNotices.Notice?>(null) }
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(current?.key, enabled) {
        if (current == null || !enabled) { visible = false; return@LaunchedEffect }
        shown = current
        delay(400) // a breath after whatever just happened on screen
        visible = true
        if (current.priority == Priority.URGENT) chime()
        if (current.stayMillis > 0) {
            delay(current.stayMillis)
            visible = false
            delay(400)
            BeaverNotices.dismiss(current.key)
        }
    }

    val notice = shown ?: return
    if (!visible && current == null) LaunchedEffect(Unit) { delay(450); shown = null }

    // Close with the exit animation first, then let the next one in.
    fun close(then: () -> Unit) { visible = false; scope.launch { delay(400); then() } }
    val onOk = { close { BeaverNotices.dismiss(notice.key) } }
    val onLater = { close { BeaverNotices.snooze(notice) } }
    val onGo = { place: String -> close { BeaverNotices.dismiss(notice.key) }; onAction(place) }

    val screenW = LocalConfiguration.current.screenWidthDp.dp
    val beaver = if (screenW < 600.dp) 72.dp else 96.dp
    val px = with(LocalDensity.current) { homeOffset.roundToPx() }

    when (home) {
        BeaverHome.SIDEBAR -> Popup(alignment = Alignment.TopStart, offset = IntOffset(px, px), properties = PopupProperties(focusable = false)) {
            AnimatedVisibility(
                visible = visible,
                enter = slideInHorizontally(spring(dampingRatio = 0.7f, stiffness = 380f)) { -it } +
                    scaleIn(initialScale = 0.3f, transformOrigin = TransformOrigin(0f, 0.15f)) + fadeIn(tween(200)),
                exit = slideOutHorizontally(tween(380)) { -it } +
                    scaleOut(targetScale = 0.3f, transformOrigin = TransformOrigin(0f, 0.15f)) + fadeOut(tween(300))
            ) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.Top) {
                    BeaverMascot(beaver, showBadge = false)
                    Spacer(Modifier.width(6.dp))
                    Bubble(notice, minOf(420.dp, screenW - beaver - 120.dp), tailLeft = true, onOk = onOk, onLater = onLater, onGo = onGo)
                }
            }
        }
        BeaverHome.TABBAR -> Popup(alignment = Alignment.BottomCenter, offset = IntOffset(0, -px), properties = PopupProperties(focusable = false)) {
            AnimatedVisibility(
                visible = visible,
                enter = slideInVertically(spring(dampingRatio = 0.7f, stiffness = 380f)) { it } +
                    scaleIn(initialScale = 0.3f, transformOrigin = TransformOrigin(0.5f, 1f)) + fadeIn(tween(200)),
                exit = slideOutVertically(tween(380)) { it } +
                    scaleOut(targetScale = 0.3f, transformOrigin = TransformOrigin(0.5f, 1f)) + fadeOut(tween(300))
            ) {
                Column(Modifier.padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Bubble(notice, screenW - 24.dp, tailLeft = false, onOk = onOk, onLater = onLater, onGo = onGo)
                    BeaverMascot(beaver, showBadge = false)
                }
            }
        }
    }
}

/** A short soft chime for urgent ones. */
private fun chime() {
    runCatching {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
        tone.startTone(ToneGenerator.TONE_PROP_ACK, 220)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tone.release() }, 400)
    }
}

@Composable
private fun Bubble(
    notice: BeaverNotices.Notice, maxWidth: Dp, tailLeft: Boolean,
    onOk: () -> Unit, onLater: () -> Unit, onGo: (String) -> Unit
) {
    val urgent = notice.priority == Priority.URGENT
    val (label, color) = when {
        urgent && notice.kind != BeaverNotices.Kind.REMINDER -> stringResource(R.string.beaver_notice_notice) to Red
        notice.kind == BeaverNotices.Kind.ANNOUNCEMENT -> stringResource(R.string.beaver_notice_announcement) to Gold
        notice.kind == BeaverNotices.Kind.REMINDER -> stringResource(R.string.beaver_notice_reminder) to Sky
        else -> stringResource(R.string.beaver_notice_notice) to Orange
    }
    // A real speech bubble: a curved tail toward 小海狸 (left for Ourea's sidebar, down for
    // Iris's tab), paper-white with a soft top-to-bottom shade, a light rim and a deep shadow.
    val tail = 18.dp
    val shape = SpeechBubbleShape(if (tailLeft) TailSide.LEFT else TailSide.BOTTOM, tail, corner = 20.dp, tailAt = 34.dp)
    Column(
        Modifier
            .padding(top = if (tailLeft) 14.dp else 0.dp, bottom = if (tailLeft) 0.dp else 2.dp)
            .widthIn(max = maxWidth)
            .shadow(18.dp, shape, ambientColor = Color(0x40000000), spotColor = Color(0x66000000))
            .background(Brush.verticalGradient(listOf(Color.White, Color(0xFFF6F7F9))), shape)
            .border(1.dp, Brush.verticalGradient(listOf(Color.White, Color(0xFFDDE1E7))), shape)
            .padding(
                start = 18.dp + if (tailLeft) tail else 0.dp, end = 10.dp,
                top = 14.dp, bottom = 4.dp + if (tailLeft) 0.dp else tail
            )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.background(color, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp)) {
                Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            notice.title?.let {
                Spacer(Modifier.width(8.dp))
                Text(it, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(notice.text, color = Ink, fontSize = 17.sp, lineHeight = 23.sp,
            fontWeight = if (notice.lines.isNotEmpty()) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(end = 8.dp))
        // A summary: each line goes to its own place.
        notice.lines.forEach { line ->
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp)
                    .then(line.action?.let { a -> Modifier.clickable { onGo(a) } } ?: Modifier)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("•", color = color, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text(line.text, color = Ink, fontSize = 15.sp, lineHeight = 20.sp, modifier = Modifier.weight(1f))
                if (line.action != null) Text("›", color = color, fontSize = 20.sp, modifier = Modifier.padding(start = 6.dp, end = 6.dp))
            }
        }
        Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onLater) { Text(stringResource(R.string.beaver_notice_later), color = Color(0xFF6B7280)) }
            val go = notice.action
            if (go != null) {
                TextButton(onClick = { onGo(go) }) { Text(stringResource(R.string.beaver_notice_go), color = color, fontWeight = FontWeight.Bold) }
            } else {
                TextButton(onClick = onOk) { Text(stringResource(R.string.beaver_notice_ok), color = color, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

private enum class TailSide { LEFT, BOTTOM }

/**
 * A rounded speech bubble with a curved tail. LEFT: the tail sits on the left edge, [tailAt]
 * from the top, pointing left; BOTTOM: centred on the bottom edge, pointing down. The tail's
 * length [tail] is outside the body, so content needs that much padding on its side.
 */
private class SpeechBubbleShape(
    private val side: TailSide, private val tail: Dp, private val corner: Dp, private val tailAt: Dp
) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(
        size: androidx.compose.ui.geometry.Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density
    ): androidx.compose.ui.graphics.Outline = with(density) {
        val t = tail.toPx(); val r = corner.toPx(); val half = t * 0.85f
        val left = if (side == TailSide.LEFT) t else 0f
        val bottom = if (side == TailSide.BOTTOM) size.height - t else size.height
        val body = androidx.compose.ui.graphics.Path().apply {
            addRoundRect(androidx.compose.ui.geometry.RoundRect(left, 0f, size.width, bottom,
                androidx.compose.ui.geometry.CornerRadius(r, r)))
        }
        val point = androidx.compose.ui.graphics.Path().apply {
            if (side == TailSide.LEFT) {
                val cy = tailAt.toPx().coerceIn(r + half, bottom - r - half)
                moveTo(left + 1f, cy - half)
                quadraticBezierTo(left - t * 0.2f, cy - half * 0.2f, 0f, cy + half * 0.7f)   // tip, curling down
                quadraticBezierTo(left - t * 0.1f, cy + half * 0.55f, left + 1f, cy + half)
                close()
            } else {
                val cx = size.width / 2
                moveTo(cx - half, bottom - 1f)
                quadraticBezierTo(cx - half * 0.2f, bottom + t * 0.2f, cx + half * 0.15f, size.height)  // tip
                quadraticBezierTo(cx + half * 0.35f, bottom + t * 0.25f, cx + half, bottom - 1f)
                close()
            }
        }
        androidx.compose.ui.graphics.Outline.Generic(
            androidx.compose.ui.graphics.Path.combine(androidx.compose.ui.graphics.PathOperation.Union, body, point))
    }
}
