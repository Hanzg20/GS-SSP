package com.goldsky.ssp.feature.apex

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.goldsky.ssp.payment.BeaverNotices
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Gold = Color(0xFFF5B301)
private val Sky = Color(0xFF0EA5E9)
private val Orange = Color(0xFFF97316)

/**
 * 小海狸 speaks up (owner 2026-11-23): when there is an announcement, a notice or a reminder,
 * he comes out at the bottom-right corner with a speech bubble; when it is over he slips
 * back down and only the small mascot in the sidebar / tab bar is left.
 *
 * Put it once on an app's main screen. [enabled] false (a payment on screen, the PIN pad)
 * holds the queue: nothing pops up over a customer paying. New Apex alerts (the ones the
 * corner mascot polls) are announced once each.
 */
@Composable
fun BeaverNoticeHost(enabled: Boolean, bottomInset: androidx.compose.ui.unit.Dp = 0.dp) {
    val context = LocalContext.current

    // New alerts -> one notice each (the same kind and count is not repeated).
    val alerts = ApexMascot.alerts
    LaunchedEffect(alerts) {
        alerts.forEach { a ->
            BeaverNotices.post(BeaverNotices.Notice("alert:${a.kind}:${a.count}:${a.names.joinToString()}",
                BeaverNotices.Kind.NOTICE, alertText(context, a)))
        }
    }

    val scope = rememberCoroutineScope()
    val queue by BeaverNotices.queue.collectAsState()
    val current = queue.firstOrNull()
    // Kept while the exit animation runs, so the bubble doesn't go blank on the way out.
    var shown by remember { mutableStateOf<BeaverNotices.Notice?>(null) }
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(current?.key, enabled) {
        if (current == null || !enabled) { visible = false; return@LaunchedEffect }
        if (visible && shown?.key != current.key) { visible = false; delay(350) }
        shown = current
        delay(400) // a breath after whatever just happened on screen
        visible = true
        if (current.stayMillis > 0) {
            delay(current.stayMillis)
            visible = false
            delay(350)
            BeaverNotices.dismiss(current.key)
        }
    }

    val notice = shown ?: return
    if (!visible && current == null) {
        // Nothing left: let the exit run, then drop the last one.
        LaunchedEffect(Unit) { delay(400); shown = null }
    }

    Popup(alignment = Alignment.BottomEnd, properties = PopupProperties(focusable = false)) {
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(tween(420)) { it } + fadeIn(tween(300)),
            exit = slideOutVertically(tween(350)) { it } + fadeOut(tween(300))
        ) {
            // A phone (Iris, 360 dp wide) has room for a smaller 小海狸 and a narrower bubble.
            val screenW = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
            val beaver = if (screenW < 600.dp) 72.dp else 104.dp
            val bubbleMax = minOf(340.dp, screenW - beaver - 40.dp)
            Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 16.dp, bottom = 12.dp + bottomInset), verticalAlignment = Alignment.Bottom) {
                Bubble(notice, bubbleMax) {
                    visible = false
                    scope.launch { delay(350); BeaverNotices.dismiss(notice.key) }
                }
                Spacer(Modifier.width(8.dp))
                BeaverMascot(beaver, showBadge = false)
            }
        }
    }
}

@Composable
private fun Bubble(notice: BeaverNotices.Notice, maxWidth: androidx.compose.ui.unit.Dp, onOk: () -> Unit) {
    val (label, color) = when (notice.kind) {
        BeaverNotices.Kind.ANNOUNCEMENT -> stringResource(R.string.beaver_notice_announcement) to Gold
        BeaverNotices.Kind.NOTICE -> stringResource(R.string.beaver_notice_notice) to Orange
        BeaverNotices.Kind.REMINDER -> stringResource(R.string.beaver_notice_reminder) to Sky
    }
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp)
    run {
        Column(
            Modifier
                .padding(bottom = 32.dp)
                .widthIn(max = maxWidth)
                .shadow(8.dp, shape)
                .background(Color.White, shape)
                .clickable(onClick = onOk)
                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.background(color, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp)) {
                    Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                notice.title?.let {
                    Spacer(Modifier.width(8.dp))
                    Text(it, color = Color(0xFF111827), fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(notice.text, color = Color(0xFF111827), fontSize = 17.sp, lineHeight = 23.sp, modifier = Modifier.padding(end = 8.dp))
            TextButton(onClick = onOk, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.beaver_notice_ok), color = color, fontWeight = FontWeight.Bold)
            }
        }
    }
}
