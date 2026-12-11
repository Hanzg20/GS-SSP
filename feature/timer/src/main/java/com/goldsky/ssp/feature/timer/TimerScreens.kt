package com.goldsky.ssp.feature.timer

import com.goldsky.ssp.payment.hardware.DeclineReason
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import com.goldsky.ssp.core.ui.R as UiR
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.feature.timer.TimerViewModel.Screen
import kotlinx.coroutines.delay
import com.goldsky.ssp.payment.TestSale

// Customer screens: white page, near-black text, solid colour fills -- the vacuum stands
// outdoors, and the old navy + amber look washed out in full sun (owner, 2026-10-26).
// Amber is a fill under Ink text only; amber TEXT on white uses AmberText.
private val Bg = Color.White
private val Surface = Color(0xFFEEF1F5)
private val SurfaceHi = Color(0xFFC3CBD6)
private val Ink = Color(0xFF0B0F17)
private val Amber = Color(0xFFFFB800)
private val AmberText = Color(0xFF9A4D00)
private val Emerald = Color(0xFF047857)
private val Coral = Color(0xFFC8102E)
private val TextHi = Ink
private val TextLo = Color(0xFF3D4757)
// Each unit's own colour on the two-unit home, dark enough for white text in full sun.
private val BayOrange = Color(0xFFD35F00)
private val BayBlue = Color(0xFF1D4ED8)
// Technician pages (staff only, indoors) keep the dark kiosk palette of .cursorrules.
private val TechBg = Color(0xFF121824)
private val TechSurface = Color(0xFF1B2436)
private val TechSurfaceHi = Color(0xFF243049)
private val TechText = Color(0xFFE6EDF7)
private val TechTextLo = Color(0xFF8A97AD)

@Composable
fun TimerApp(
    s: TimerViewModel.UiState,
    version: String,
    onSelect: (TimerPackage, Bay?) -> Unit,
    onConfirm: () -> Unit = {},
    onCancelConfirm: () -> Unit = {},
    onChoiceCard: () -> Unit = {},
    onChoiceScan: () -> Unit = {},
    onChoiceCancel: () -> Unit = {},
    onScanBack: () -> Unit = {},
) {
    Box(Modifier.fillMaxSize().background(Bg)) {
        AnimatedContent(
            targetState = s.screen,
            contentKey = { it::class },
            transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(200)) },
            label = "screen",
        ) { screen ->
            when (screen) {
                Screen.Home ->
                    if (s.dual) DualHomeScreen(s, version, onSelect)
                    else HomeScreen(s, version, { onSelect(it, null) })
                is Screen.Confirm -> ConfirmScreen(screen, onConfirm, onCancelConfirm)
                is Screen.ChoosePay -> ChoosePayScreen(screen, onChoiceCard, onChoiceScan, onChoiceCancel)
                is Screen.ScanToPay -> ScanToPayScreen(screen, onScanBack)
                is Screen.Starting -> StartingScreen(screen, s.pulses[screen.bay?.code ?: ""])
                is Screen.Working -> WorkingScreen(screen.message)
                is Screen.Paying -> PayingScreen(screen)
                is Screen.BayStarted -> ResultScreen(
                    Emerald, "✓",
                    if (screen.extended) "${screen.pkg.name} ${screen.bay.number}: time added" else "${screen.pkg.name} ${screen.bay.number} is on",
                    "+${formatDuration(screen.pkg.durationSec)}",
                    train = s.pulses[screen.bay.code],
                )
                is Screen.Running -> RunningScreen(screen, s.now, s.pulses[""])
                is Screen.Finished -> ResultScreen(Emerald, "✓", "Time's up", "")
                is Screen.Declined -> when (screen.reason) {
                    DeclineReason.CANCELLED -> ResultScreen(TextLo, "✕", "Payment cancelled", "No charge was made.")
                    DeclineReason.UNAVAILABLE -> ResultScreen(Coral, "!", "Card payment unavailable", "Please contact the attendant.")
                    DeclineReason.DECLINED -> ResultScreen(Coral, "✕", "Payment not completed", "No charge was made.")
                }
                is Screen.StartFailed -> ResultScreen(
                    Coral, "!", "Machine could not start",
                    when (screen.refunded) {
                        null -> "Reversing your payment…\nIf the card reader asks, present your card again."
                        true -> "Payment reversed. No charge was made."
                        false -> "Please contact the attendant.\nYour payment will be refunded or compensated."
                    },
                )
            }
        }
        if (s.screen is Screen.Home) {
            Column(Modifier.align(Alignment.TopCenter).padding(top = 6.dp, start = 12.dp, end = 12.dp)) {
                s.notice?.let {
                    Text(
                        it, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                            .background(Coral.copy(alpha = 0.92f), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
        val testArmed by TestSale.armed.collectAsState()
        testArmed?.let {
            Text(
                "TEST MODE · next card sale ${TestSale.format(it.cents)}", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 2.dp)
                    .background(Amber.copy(alpha = 0.85f), RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 1.dp),
            )
        }
    }
}

// ---- Home ---------------------------------------------------------------

/**
 * Merchant greeting (CMP "Kiosk Marquee Announcement") as a ticker that
 * always scrolls right-to-left. Modifier.basicMarquee only moves when the
 * text overflows, and a short greeting fits the 480px screen.
 */
@Composable
private fun TickerText(text: String, color: Color, fontSize: TextUnit) {
    val style = TextStyle(color = color, fontSize = fontSize, fontWeight = FontWeight.Bold)
    val measurer = rememberTextMeasurer()
    val textWidth = remember(text, style) { measurer.measure(text, style, maxLines = 1, softWrap = false).size.width }
    val speedPxPerSec = with(LocalDensity.current) { 70.dp.toPx() }
    var containerWidth by remember { mutableIntStateOf(0) }
    val offset = remember { Animatable(0f) }
    LaunchedEffect(text, textWidth, containerWidth) {
        if (containerWidth == 0) return@LaunchedEffect
        val span = (containerWidth + textWidth).toFloat()
        while (true) {
            offset.snapTo(0f)
            offset.animateTo(span, tween((span / speedPxPerSec * 1000).toInt(), easing = LinearEasing))
        }
    }
    Text(
        text, style = style, maxLines = 1, softWrap = false,
        modifier = Modifier.fillMaxWidth().onSizeChanged { containerWidth = it.width }.clipToBounds().layout { m, c ->
            val p = m.measure(c.copy(minWidth = 0, maxWidth = Constraints.Infinity))
            layout(c.maxWidth, p.height) { p.placeRelative((c.maxWidth - offset.value).toInt(), 0) }
        },
    )
}

/**
 * Brand name over the announcement ticker, with the health dot. When only one of
 * the two is filled in, it takes the height of both (customer request, 2026-10-21;
 * same as Wash's BrandingManager.applyHeader): the name shrinks only if it can't fit.
 */
@Composable
private fun HomeHeader(s: TimerViewModel.UiState, gap: androidx.compose.ui.unit.Dp) {
    val ticker = s.subtitle?.takeIf { it.isNotBlank() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            when {
                ticker == null -> FitText(s.title, maxSp = 36, minSp = 18)
                !s.titleSet -> TickerText(ticker, color = TextHi, fontSize = 36.sp)
                else -> Text(s.title, color = TextHi, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (s.healthy) Emerald else Coral))
    }
    if (ticker != null && s.titleSet) {
        Spacer(Modifier.height(gap))
        TickerText(ticker, color = TextHi, fontSize = 16.sp)
    }
}

/** One bold line at [maxSp], or smaller (not under [minSp]) until it fits the width. */
@Composable
private fun FitText(text: String, maxSp: Int, minSp: Int) {
    val measurer = rememberTextMeasurer()
    var width by remember { mutableIntStateOf(0) }
    val size = remember(text, width) {
        if (width == 0) maxSp
        else (maxSp downTo minSp).firstOrNull { sp ->
            measurer.measure(text, TextStyle(fontSize = sp.sp, fontWeight = FontWeight.Bold), maxLines = 1, softWrap = false).size.width <= width
        } ?: minSp
    }
    Text(
        text, color = TextHi, fontSize = size.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
        modifier = Modifier.fillMaxWidth().onSizeChanged { width = it.width },
    )
}

@Composable
private fun HomeScreen(
    s: TimerViewModel.UiState,
    version: String,
    onSelect: (TimerPackage) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val half = maxHeight / 2
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
            // Top half: name and picture only, nothing to tap (TOUCH_ZONE_NOTE).
            Column(Modifier.fillMaxWidth().height(half).padding(top = 14.dp, bottom = 6.dp)) {
                HomeHeader(s, gap = 6.dp)
                Spacer(Modifier.height(8.dp))
                val productName = s.packages.map { it.name }.distinct().singleOrNull() ?: "Self-Service"
                Text(productName, color = TextHi, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    VacuumDrawing(false, Emerald, Modifier.fillMaxHeight().aspectRatio(1f))
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 16.dp)) {
                if (s.packages.isEmpty()) {
                    Text("Loading…", color = TextLo, modifier = Modifier.align(Alignment.Center))
                } else {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        s.packages.take(3).forEach { pkg ->
                            PackageCard(pkg, enabled = !s.locked && !s.offline, modifier = Modifier.weight(1f).fillMaxHeight()) { onSelect(pkg) }
                        }
                    }
                }
                if (s.locked || s.offline) OutOfService(s.offline, Modifier.matchParentSize())
            }
        }
        // No scan button on Home (owner, 2026-10-26): coupons / VIP codes are scanned on the
        // payment page, after the package is chosen -- as on Wash.
        VersionText(version, Modifier.align(Alignment.BottomEnd))
    }
}

/*
 * TOUCH_ZONE_NOTE (owner 2026-12-11): every button of Timer -- customer pages, PIN pad and
 * technician pages -- sits in the BOTTOM half of the screen. 253 (now the vacuum terminal)
 * doesn't answer touches in its top part (2026-12-10), so the top half only shows things.
 */

/** Over the packages while new sales can't be taken (remote lock, or no network). */
@Composable
private fun OutOfService(offline: Boolean, modifier: Modifier) {
    Column(
        modifier.background(Bg.copy(alpha = 0.92f), RoundedCornerShape(18.dp)),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        if (offline) {
            Text("Network problem", color = Coral, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
        }
        Text("Temporarily out of service", color = TextHi, fontSize = 26.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

/**
 * Dual-bay Home: one column per numbered unit, each with its own status and
 * the same packages. Buying for a running unit adds time.
 */
@Composable
private fun DualHomeScreen(
    s: TimerViewModel.UiState,
    version: String,
    onSelect: (TimerPackage, Bay?) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The package rows take the column's bottom part, which ends 16 dp (outer) + 10 dp
        // (column padding) above the screen's bottom edge: start them at the screen's middle.
        val actions = maxHeight / 2 - 26.dp
        Column(Modifier.fillMaxSize().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 16.dp)) {
            HomeHeader(s, gap = 4.dp)
            Spacer(Modifier.height(8.dp))
            // No "Choose the number shown on your vacuum" line (owner, 2026-10-25): the big unit
            // titles over each column say it.
            val productName = s.packages.map { it.name }.distinct().singleOrNull() ?: "Self-Service"

            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (s.packages.isEmpty()) {
                    Text("Loading…", color = TextLo, modifier = Modifier.align(Alignment.Center))
                } else {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Unit 2 stands to the left of the terminal, unit 1 to the right (owner, 2026-10-26).
                        listOf(Bay.TWO, Bay.ONE).forEach { bay ->
                            BayColumn(bay, productName, s.bays[bay], s.pulses[bay.code], s.now, s.packages, enabled = !s.locked && !s.offline, actions = actions, modifier = Modifier.weight(1f).fillMaxHeight()) {
                                onSelect(it, bay)
                            }
                        }
                    }
                }
                if (s.locked || s.offline) OutOfService(s.offline, Modifier.matchParentSize())
            }
        }
        // No scan button on Home (owner, 2026-10-26): coupons / VIP codes are scanned on the
        // payment page, after the package is chosen -- as on Wash.
        VersionText(version, Modifier.align(Alignment.BottomEnd))
    }
}

@Composable
private fun BayColumn(
    bay: Bay,
    productName: String,
    run: TimerViewModel.BayRun?,
    train: TimerViewModel.PulseTrain?,
    now: Long,
    packages: List<TimerPackage>,
    enabled: Boolean,
    actions: androidx.compose.ui.unit.Dp,
    modifier: Modifier,
    onSelect: (TimerPackage) -> Unit,
) {
    val remaining = run?.remaining(now) ?: 0L
    val running = run != null && remaining > 0
    val theme = if (bay == Bay.TWO) BayOrange else BayBlue
    // Running: a black frame, amber in the last 30 s.
    val frame = when {
        !running -> theme
        remaining <= 30_000 -> Amber
        else -> Ink
    }
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(theme)
            .border(4.dp, frame, RoundedCornerShape(16.dp))
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BayTitle(bay, productName)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (train != null) {
                BoxWithConstraints(contentAlignment = Alignment.Center) {
                    PulseRing(train, Color.White, Color.Black.copy(alpha = 0.22f), Color.White, minOf(maxWidth, maxHeight, 150.dp), 44)
                }
            } else {
                BayRing(running, remaining, run?.totalMs ?: 0L, Color.White)
            }
        }
        // The packages fill the bottom half of the screen ([actions] high), every one shown
        // (the second one used to be pushed off the bottom on 253, 2026-12-11).
        Column(Modifier.fillMaxWidth().height(actions).padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            packages.take(3).forEach { pkg ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (enabled) Color.White else Color.White.copy(alpha = 0.35f))
                        .clickable(enabled = enabled) { onSelect(pkg) }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatPrice(pkg.priceCents), color = Ink, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    Text(
                        (if (running) "+" else "") + formatDuration(pkg.durationSec),
                        color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End, maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** The unit's name on its own colour, with an arrow pointing out to that vacuum. */
@Composable
private fun BayTitle(bay: Bay, productName: String) {
    val left = bay == Bay.TWO
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (left) BayArrow(left = true)
        Text(
            bay.title(productName),
            // 18 sp: "VACUUM 2" and its arrow fit a half-width column on the ~320 dp screen.
            color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (!left) BayArrow(left = false)
    }
}

@Composable
private fun BayArrow(left: Boolean) {
    Canvas(Modifier.size(18.dp, 20.dp)) {
        val w = size.width
        val h = size.height
        val head = w * 0.5f
        val path = Path().apply {
            // Drawn pointing right, mirrored for the left one.
            fun x(v: Float) = if (left) w - v else v
            moveTo(x(0f), h * 0.32f)
            lineTo(x(w - head), h * 0.32f)
            lineTo(x(w - head), 0f)
            lineTo(x(w), h / 2)
            lineTo(x(w - head), h)
            lineTo(x(w - head), h * 0.68f)
            lineTo(x(0f), h * 0.68f)
            close()
        }
        drawPath(path, Color.White)
    }
}

/**
 * A unit's countdown: ring draining with the remaining time, clock in the
 * middle -- the single-unit RunningScreen's look, sized to fit a column.
 * Idle: an empty track with "Available".
 */
@Composable
private fun BayRing(running: Boolean, remaining: Long, totalMs: Long, color: Color) {
    val fraction = if (!running || totalMs <= 0) 0f else (remaining.toFloat() / totalMs).coerceIn(0f, 1f)
    val animated by animateFloatAsState(fraction, tween(250, easing = LinearEasing), label = "bayRing")
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val size = minOf(maxWidth, maxHeight, 150.dp)
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize().padding(4.dp)) {
                val stroke = 11.dp.toPx()
                drawArc(Color.Black.copy(alpha = 0.22f), 0f, 360f, false, style = Stroke(stroke))
                if (running) drawArc(color, -90f, 360f * animated, false, style = Stroke(stroke, cap = StrokeCap.Round))
            }
            // The vacuum station inside the ring: still when free, air streaming in while it runs.
            // A small ring (the top half of a ~320 dp screen) has room for the words only.
            val roomy = size >= 110.dp
            if (running) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (roomy) VacuumDrawing(true, color, Modifier.size(size * 0.42f))
                    Text(formatClock(remaining), color = Color.White, fontSize = if (roomy) 30.sp else 20.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (roomy) VacuumDrawing(false, color, Modifier.size(size * 0.62f))
                    Text("Available", color = Color.White, fontSize = if (roomy) 22.sp else 12.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

// No "best value"-style badges: per-minute pricing isn't monotonic across
// packages ($2/4min is cheaper per minute than $3/5min), so any such claim
// would have to be computed, and a wrong one misleads paying customers.
@Composable
private fun PackageCard(pkg: TimerPackage, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (enabled) Amber else SurfaceHi)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Sized for the bottom half of the screen (TOUCH_ZONE_NOTE).
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(formatPrice(pkg.priceCents), color = Ink, fontSize = 44.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            Text(formatDuration(pkg.durationSec), color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Text(
            "START", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(10.dp)).padding(vertical = 6.dp),
        )
    }
}

/** The version, small, in the strip under the buttons (only a label: the technician entry is the corners). */
@Composable
private fun VersionText(version: String, modifier: Modifier = Modifier) {
    Text("v$version", color = TextLo, fontSize = 10.sp, modifier = modifier.padding(end = 8.dp, bottom = 1.dp))
}

// ---- Paying -------------------------------------------------------------

@Composable
private fun PayingScreen(p: Screen.Paying) {
    val pulse by rememberInfiniteTransition(label = "tap").animateFloat(
        1f, 1.12f, infiniteRepeatable(tween(800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse",
    )
    Column(
        Modifier.fillMaxSize().padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        p.bay?.let { bay ->
            BayTag(bay, p.pkg.name)
            Spacer(Modifier.height(6.dp))
        }
        Text(
            (if (p.chargeCents != p.pkg.priceCents) "TEST ${TestSale.format(p.chargeCents)}" else formatPrice(p.pkg.priceCents)) +
                "  ·  ${formatDuration(p.pkg.durationSec)}",
            color = TextHi, fontSize = 22.sp, fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(150.dp).scale(pulse), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Amber.copy(alpha = 0.12f))
                // Contactless symbol: three nested arcs.
                for (i in 0..2) {
                    val r = size.minDimension * (0.16f + i * 0.1f)
                    drawArc(
                        AmberText, startAngle = -45f, sweepAngle = 90f, useCenter = false,
                        topLeft = Offset(center.x - r - size.minDimension * 0.08f, center.y - r),
                        size = Size(r * 2, r * 2), style = Stroke(width = 9f, cap = StrokeCap.Round),
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(p.message, color = TextHi, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.weight(1f))
        // No Cancel here: WizarPOS's cancelCurrentTransaction is a no-op (the
        // P3 socket is blocked on the sale), and PAYWizard's own screen -- which
        // has a Cancel -- is in front during payment anyway. Don't show a button
        // that does nothing, nor hints about the reader nobody sees under
        // PAYWizard's screen.
    }
}

/** "VACUUM 2" on that unit's own colour, at the top of the payment pages. */
@Composable
private fun BayTag(bay: Bay, productName: String) {
    Text(
        bay.title(productName), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold,
        modifier = Modifier.background(if (bay == Bay.TWO) BayOrange else BayBlue, RoundedCornerShape(8.dp)).padding(horizontal = 14.dp, vertical = 2.dp),
    )
}

/**
 * Wash's payment page (dialog_payment_selection): "Pay $2", then card or scan a coupon /
 * VIP code, same words. [ChoosePay.notice] says why the customer is back here.
 */
@Composable
private fun ChoosePayScreen(c: Screen.ChoosePay, onCard: () -> Unit, onScan: () -> Unit, onCancel: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val half = maxHeight / 2
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // Top half: what is being paid for, and why we're here -- nothing to tap (TOUCH_ZONE_NOTE).
            Column(
                Modifier.fillMaxWidth().height(half).padding(top = 12.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            ) {
                c.bay?.let { BayTag(it, c.pkg.name) }
                Text(
                    stringResource(UiR.string.pay_title, formatPrice(c.pkg.priceCents)) + "  ·  " + formatDuration(c.pkg.durationSec),
                    color = TextHi, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1,
                )
                if (c.autoCardAt > 0L) {
                    Text(
                        stringResource(UiR.string.pay_choose_or_card), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                c.notice?.let {
                    Text(
                        it, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.fillMaxWidth().background(Coral, RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            // Bottom half: card on top, then scan + cancel side by side (or cancel alone).
            Column(Modifier.weight(1f).fillMaxWidth().padding(bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (c.card) PayChoice(
                    stringResource(UiR.string.btn_pay_card), stringResource(UiR.string.btn_pay_card_desc), Amber, Ink, onCard, c.autoCardAt,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (c.scan) PayChoice(
                        stringResource(UiR.string.btn_pay_code), stringResource(UiR.string.btn_pay_code_desc), Ink, Color.White, onScan,
                        modifier = Modifier.weight(1.7f).fillMaxHeight(), compact = true,
                    )
                    OutlinedButton(
                        onClick = onCancel, modifier = Modifier.weight(1f).fillMaxHeight(), border = BorderStroke(2.dp, Ink),
                        shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(4.dp),
                    ) {
                        Text("Cancel", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
        }
    }
}

/**
 * [autoAt] (SystemClock.elapsedRealtime, 0 = none): the card sale starts by itself then -- the
 * line under the title blinks "Card reader on in 3…" and a bar runs out along the bottom.
 */
@Composable
private fun PayChoice(
    title: String, sub: String, fill: Color, text: Color, onClick: () -> Unit, autoAt: Long = 0L,
    modifier: Modifier = Modifier.fillMaxWidth(), compact: Boolean = false,
) {
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    if (autoAt > 0L) {
        LaunchedEffect(autoAt) {
            while (now < autoAt) { delay(100); now = SystemClock.elapsedRealtime() }
        }
    }
    val left = (autoAt - now).coerceAtLeast(0L)
    val counting = autoAt > 0L && left > 0L
    val blink by rememberInfiniteTransition(label = "auto").animateFloat(
        0.15f, 1f, infiniteRepeatable(tween(350), RepeatMode.Reverse), label = "autoBlink",
    )
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(fill).clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Text(title, color = text, fontSize = if (compact) 17.sp else 24.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            if (counting) {
                Text(
                    stringResource(UiR.string.pay_card_auto_countdown, ((left + 999) / 1000).toInt()),
                    color = text.copy(alpha = blink), fontSize = 18.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1,
                )
            } else {
                Text(sub, color = text, fontSize = if (compact) 11.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, textAlign = TextAlign.Center)
            }
        }
        if (counting) {
            val total = TimerViewModel.AUTO_CARD_MS.toFloat()
            Box(Modifier.fillMaxWidth().height(8.dp)) {
                Box(Modifier.fillMaxWidth((left / total).coerceIn(0f, 1f)).fillMaxHeight().background(text))
            }
        }
    }
}

/** Paid, machine starting: the pulse ring while coin pulses go out (a spinner for hold modes). */
@Composable
private fun StartingScreen(st: Screen.Starting, train: TimerViewModel.PulseTrain?) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        st.bay?.let { BayTag(it, st.pkg.name); Spacer(Modifier.height(14.dp)) }
        if (train != null) PulseRing(train, Emerald, SurfaceHi, Ink, 220.dp, 72)
        else CircularProgressIndicator(color = Ink, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(14.dp))
        Text("Starting…", color = TextHi, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    }
}

/** Behind the scanner's camera page, and what's left when the customer backs out of it. */
@Composable
private fun ScanToPayScreen(sc: Screen.ScanToPay, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        sc.bay?.let { BayTag(it, sc.pkg.name); Spacer(Modifier.height(6.dp)) }
        Text(formatPrice(sc.pkg.priceCents) + "  ·  " + formatDuration(sc.pkg.durationSec), color = TextHi, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.weight(1f))
        Text("▣", color = Ink, fontSize = 64.sp, fontWeight = FontWeight.Bold)
        Text(stringResource(UiR.string.btn_pay_code_desc), color = TextHi, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(50.dp), border = BorderStroke(2.dp, Ink)) {
            Text("Back", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}

// ---- Running ------------------------------------------------------------

@Composable
private fun RunningScreen(r: Screen.Running, now: Long, train: TimerViewModel.PulseTrain? = null) {
    val remaining = (r.totalMs - (now - r.startedAt)).coerceAtLeast(0)
    val fraction = if (r.totalMs <= 0) 0f else remaining.toFloat() / r.totalMs
    val endingSoon = remaining <= 30_000
    val color = if (endingSoon) Amber else Emerald
    val animated by animateFloatAsState(fraction, tween(250, easing = LinearEasing), label = "ring")

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${r.pkg.name.uppercase()} ON", color = if (endingSoon) AmberText else Emerald, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.weight(1f))
        if (train != null) {
            PulseRing(train, Emerald, SurfaceHi, Ink, 300.dp, 88)
        } else Box(Modifier.size(300.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize().padding(10.dp)) {
                val stroke = 22.dp.toPx()
                drawArc(SurfaceHi, 0f, 360f, false, style = Stroke(stroke))
                drawArc(color, -90f, 360f * animated, false, style = Stroke(stroke, cap = StrokeCap.Round))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(formatClock(remaining), color = TextHi, fontSize = 72.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(Modifier.weight(1f))
        // Only the last 30 s get a line: that's when the customer has to act.
        Text(
            if (endingSoon) "Almost done — finish up!" else "",
            color = AmberText, fontSize = 24.sp, fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Coin pulses going out to the machine: one ring segment per pulse, lit as each is sent,
 * the one in flight blinking, a scan glint circling inside; in the middle the pulses still
 * to send, counting down. Replaces the time countdown until the train is done.
 */
@Composable
private fun PulseRing(
    train: TimerViewModel.PulseTrain, lit: Color, track: Color, text: Color,
    ringSize: androidx.compose.ui.unit.Dp, numberSp: Int,
) {
    val t = rememberInfiniteTransition(label = "pulseRing")
    val sweep by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "sweep")
    val blink by t.animateFloat(0.2f, 1f, infiniteRepeatable(tween(260), RepeatMode.Reverse), label = "blink")
    val left = (train.total - train.sent).coerceAtLeast(0)
    Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(4.dp)) {
            val n = train.total.coerceAtLeast(1)
            val stroke = size.minDimension * 0.08f
            val step = 360f / n
            val gap = if (n > 1) minOf(8f, step * 0.3f) else 0f
            val inset = stroke / 2
            val arcSize = Size(size.width - stroke, size.height - stroke)
            for (i in 0 until n) {
                val c = when {
                    i < train.sent -> lit
                    i == train.sent -> lit.copy(alpha = blink)
                    else -> track
                }
                drawArc(c, -90f + i * step + gap / 2, step - gap, false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
            }
            // Scan glint on an inner track.
            val r = stroke * 2.1f
            rotate(sweep) {
                drawArc(
                    lit.copy(alpha = 0.45f), -90f, 70f, false,
                    topLeft = Offset(r, r), size = Size(size.width - 2 * r, size.height - 2 * r),
                    style = Stroke(stroke * 0.3f, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("ϟ", color = lit.copy(alpha = blink), fontSize = (numberSp * 0.4f).sp, fontWeight = FontWeight.Bold)
            Text("$left", color = text, fontSize = numberSp.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        }
    }
}

// ---- Results --------------------------------------------------------------

@Composable
private fun ResultScreen(accent: Color, glyph: String, title: String, body: String, train: TimerViewModel.PulseTrain? = null) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        if (train != null) {
            PulseRing(train, accent, SurfaceHi, Ink, 170.dp, 60)
        } else Box(Modifier.size(110.dp).clip(CircleShape).background(accent.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
            Text(glyph, color = accent, fontSize = 56.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(20.dp))
        Text(title, color = TextHi, fontSize = 26.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (body.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(body, color = TextHi, fontSize = 20.sp, textAlign = TextAlign.Center)
        }
    }
}

// ---- Technician ---------------------------------------------------------

@Composable
fun PinDialog(onDismiss: () -> Unit, onSubmit: (String) -> Boolean) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    // Drawn over the whole activity, not a Dialog window: a dialog is sized and placed by the
    // system, so where its keys end up isn't ours to say. Title and digits in the top half,
    // the keys in the bottom half, two rows of six (TOUCH_ZONE_NOTE).
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    run {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(TechBg)
                // Touches stop here, never reach the page underneath.
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            val half = maxHeight / 2
            Column(Modifier.fillMaxSize().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier.fillMaxWidth().height(half),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Text("技术员 PIN", color = TechText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (pin.isEmpty()) "————" else "●".repeat(pin.length),
                        color = if (wrong) Coral else Amber, fontSize = 30.sp, modifier = Modifier.padding(vertical = 8.dp),
                    )
                    Text("✕ 删除一位；没输入时 ✕ 关闭", color = TechTextLo, fontSize = 11.sp)
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f).padding(top = 6.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(listOf("1", "2", "3", "4", "5", "6"), listOf("7", "8", "9", "0", "✕", "OK")).forEach { row ->
                        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { k ->
                                Box(
                                    Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                                        .background(if (k == "OK") Amber else TechSurfaceHi)
                                        .clickable {
                                            wrong = false
                                            when (k) {
                                                "✕" -> if (pin.isEmpty()) onDismiss() else pin = pin.dropLast(1)
                                                "OK" -> if (!onSubmit(pin)) { wrong = true; pin = "" }
                                                else -> if (pin.length < 8) pin += k
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) { Text(k, color = if (k == "OK") TechBg else TechText, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TechScreen(
    onExit: () -> Unit,
    selfTest: PaymentSelfTestViewModel.State,
    onRunSelfTest: () -> Unit,
    onSettle: () -> Unit,
    outputSettings: OutputSettings,
    onOutputChange: (OutputSettings) -> Unit,
    onTestOutput: () -> Unit,
    holdTest: @Composable () -> Unit,
    dualBay: Boolean = false,
    onDualChange: (Boolean) -> Unit = {},
    baySettings: Map<Bay, OutputSettings> = emptyMap(),
    onBayChange: (Bay, OutputSettings) -> Unit = { _, _ -> },
    onTestBay: (Bay) -> Unit = {},
    switchTarget: String? = null,
    onSwitchApp: () -> Unit = {},
    onPaymentTests: () -> Unit = {},
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(TechBg)) {
    val half = maxHeight / 2
    Column(Modifier.fillMaxSize()) {
        // Everything above the bar scrolls as one page: on the Q3mini's ~480x480 screen the
        // panels above used to stay put and left the scrolling part a sliver (owner, 2026-10-20).
        // The page starts half a screen down, so every control can be scrolled into the
        // bottom half, and the bar with the buttons is at the bottom (TOUCH_ZONE_NOTE).
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        Column(Modifier.fillMaxWidth().height(half).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.Bottom) {
            Text("技术员模式", color = TechText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("按钮都在下半屏：往上滑，把要点的项目拉到下半屏再点。", color = TechTextLo, fontSize = 12.sp)
        }
        // System check: network (Wi-Fi / SIM / Ethernet), card service, HOME, overlay, clock, screen, volume.
        val ctx = androidx.compose.ui.platform.LocalContext.current
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).background(TechSurface, RoundedCornerShape(10.dp)).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("系统检查", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text("网络、刷卡服务、默认桌面、权限、时间、屏幕、音量，一键去设置", color = TechTextLo, fontSize = 11.sp)
            }
            OutlinedButton(
                onClick = { ctx.startActivity(android.content.Intent(ctx, com.goldsky.ssp.ui.SystemCheckActivity::class.java)) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("打开", fontSize = 13.sp, color = TechText) }
        }
        PaymentSelfTestPanel(selfTest, onRunSelfTest, onSettle)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("一拖二（1 号 / 2 号独立计时）", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text("1 号 PIN1、2 号 PIN2，各自投币脉冲；切换后退出技术员模式时应用自动重启生效", color = TechTextLo, fontSize = 10.sp)
            }
            Switch(checked = dualBay, onCheckedChange = onDualChange, modifier = Modifier.scale(0.8f))
        }
        if (dualBay) {
            Bay.entries.forEach { bay ->
                BayOutputPanel(bay, baySettings[bay] ?: OutputSettings(OutputMode.COIN_PULSES, bay.defaultPort), { onBayChange(bay, it) }) { onTestBay(bay) }
            }
        } else {
            OutputSettingsPanel(outputSettings, onOutputChange, onTestOutput)
            // The output test is a list of its own (pinned countdown): a fixed height inside the
            // page, so the two scrolls don't fight -- it scrolls within, the page around it.
            Box(Modifier.fillMaxWidth().height(420.dp)) { holdTest() }
        }
        }
        Row(
            Modifier.fillMaxWidth().background(TechSurface).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            @Composable
            fun BarButton(text: String, modifier: Modifier, onClick: () -> Unit) = OutlinedButton(
                onClick = onClick, modifier = modifier.height(46.dp), contentPadding = PaddingValues(horizontal = 4.dp),
                border = BorderStroke(1.dp, Amber),
            ) { Text(text, color = Amber, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
            switchTarget?.let { BarButton("切到 ${it.removePrefix("Aegis ")}", Modifier.weight(1.3f), onSwitchApp) }
            BarButton("支付用例", Modifier.weight(1f), onPaymentTests)
            BarButton("返回", Modifier.weight(1f), onExit)
        }
    }
    }
}

/**
 * How customer sessions drive the machine -- picked on site to match the
 * wiring (relay hold, PIN1 level hold, or coin-acceptor pulses). Saved on
 * the terminal; the next session uses it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OutputSettingsPanel(s: OutputSettings, onChange: (OutputSettings) -> Unit, onTest: () -> Unit) {
    @Composable
    fun Pick(text: String, selected: Boolean, onClick: () -> Unit) =
        FilterChip(selected = selected, onClick = onClick, label = { Text(text, fontSize = 11.sp) }, modifier = Modifier.padding(end = 4.dp))

    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).background(TechSurface, RoundedCornerShape(10.dp)).padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("输出方式", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(
                onClick = onTest,
                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = TechBg),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            ) { Text("试运行", fontSize = 12.sp) }
        }
        Row { OutputMode.entries.forEach { m -> Pick(m.label, s.mode == m) { onChange(s.copy(mode = m)) } } }
        Text(s.mode.hint, color = TechTextLo, fontSize = 10.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("端口", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
            listOf(0, 1).forEach { p -> Pick("port $p", s.port == p) { onChange(s.copy(port = p)) } }
            if (s.mode != OutputMode.RELAY_HOLD) {
                Text("voltage", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp, end = 4.dp))
                listOf(0, 1).forEach { v -> Pick("$v", s.voltage == v) { onChange(s.copy(voltage = v)) } }
            }
        }
        if (s.mode == OutputMode.COIN_PULSES) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每脉冲", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
                listOf(25, 50, 100, 200).forEach { c -> Pick("$" + "%.2f".format(c / 100.0), s.centsPerPulse == c) { onChange(s.copy(centsPerPulse = c)) } }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("脉宽", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
                listOf(50L, 100L, 200L, 500L).forEach { w -> Pick("${w}ms", s.pulseWidthMs == w) { onChange(s.copy(pulseWidthMs = w)) } }
            }
            PulseAdjustRow(s, onChange)
        }
    }
}

/** One side of a dual-bay terminal: coin pulses only. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BayOutputPanel(bay: Bay, s: OutputSettings, onChange: (OutputSettings) -> Unit, onTest: () -> Unit) {
    @Composable
    fun Pick(text: String, selected: Boolean, onClick: () -> Unit) =
        FilterChip(selected = selected, onClick = onClick, label = { Text(text, fontSize = 11.sp) }, modifier = Modifier.padding(end = 4.dp))

    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).background(TechSurface, RoundedCornerShape(10.dp)).padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${bay.number} 号（默认 PIN${bay.defaultPort + 1}）", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(
                onClick = onTest,
                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = TechBg),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            ) { Text("发 1 个脉冲", fontSize = 12.sp) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("端口", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
            listOf(0 to "PIN1", 1 to "PIN2").forEach { (p, name) -> Pick(name, s.port == p) { onChange(s.copy(port = p)) } }
            Text("voltage", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp, end = 4.dp))
            listOf(0, 1).forEach { v -> Pick("$v", s.voltage == v) { onChange(s.copy(voltage = v)) } }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("每脉冲", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
            listOf(25, 50, 100, 200).forEach { c -> Pick("$" + "%.2f".format(c / 100.0), s.centsPerPulse == c) { onChange(s.copy(centsPerPulse = c)) } }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("脉宽", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp))
            listOf(50L, 100L, 200L, 500L).forEach { w -> Pick("${w}ms", s.pulseWidthMs == w) { onChange(s.copy(pulseWidthMs = w)) } }
        }
        PulseAdjustRow(s, onChange)
    }
}

/**
 * Pulses added to / taken from every purchase, so the machine's own timer gives what the
 * packages say (measured on site). Shows what $2 / $3 send with it.
 */
@Composable
private fun PulseAdjustRow(s: OutputSettings, onChange: (OutputSettings) -> Unit) {
    @Composable
    fun Step(label: String, enabled: Boolean, onClick: () -> Unit) = OutlinedButton(
        onClick = onClick, enabled = enabled,
        contentPadding = PaddingValues(0.dp), modifier = Modifier.size(width = 40.dp, height = 32.dp),
    ) { Text(label, color = TechText, fontSize = 16.sp, fontWeight = FontWeight.Bold) }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("脉冲增减", color = TechTextLo, fontSize = 11.sp, modifier = Modifier.padding(end = 6.dp))
        Step("−", s.pulseAdjust > -PULSE_ADJUST_MAX) { onChange(s.copy(pulseAdjust = s.pulseAdjust - 1)) }
        Text(
            if (s.pulseAdjust > 0) "+${s.pulseAdjust}" else "${s.pulseAdjust}",
            color = if (s.pulseAdjust == 0) TechText else Amber, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center, modifier = Modifier.width(44.dp),
        )
        Step("+", s.pulseAdjust < PULSE_ADJUST_MAX) { onChange(s.copy(pulseAdjust = s.pulseAdjust + 1)) }
    }
    Text("每次购买实际发：$2 → ${s.pulsesFor(200)} 个脉冲，$3 → ${s.pulsesFor(300)} 个（最少 1 个）", color = TechTextLo, fontSize = 10.sp)
}

private const val PULSE_ADJUST_MAX = 20

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PaymentSelfTestPanel(s: PaymentSelfTestViewModel.State, onRun: () -> Unit, onSettle: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).background(TechSurface, RoundedCornerShape(10.dp)).padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("支付撤销自检", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text("真实刷卡 $1.00，成功后立即撤销", color = TechTextLo, fontSize = 11.sp)
            }
            Button(
                onClick = onRun, enabled = !s.running,
                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = TechBg),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) { Text(if (s.running) "进行中…" else "开始", fontSize = 13.sp) }
            Spacer(Modifier.width(6.dp))
            // Closing the batch can't be undone: ask first (Wash's CLOSE BATCH was hit by
            // mistake twice on 255, 2026-10-14).
            var confirmSettle by remember { mutableStateOf(false) }
            if (confirmSettle) {
                AlertDialog(
                    onDismissRequest = { confirmSettle = false },
                    title = { Text("立即结算？") },
                    text = { Text("把上次结算以来的所有刷卡交易送银行结算，不能撤销。（每天 03:30 也会自动结算。）") },
                    confirmButton = { TextButton(onClick = { confirmSettle = false; onSettle() }) { Text("结算") } },
                    dismissButton = { TextButton(onClick = { confirmSettle = false }) { Text("取消") } },
                )
            }
            OutlinedButton(
                onClick = { confirmSettle = true }, enabled = !s.running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("立即结算", fontSize = 13.sp, color = TechText) }
        }
        val armed by TestSale.armed.collectAsState()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Column(Modifier.weight(1f)) {
                Text("小额真实测试", color = TechText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text("下一笔刷卡按此金额收款，其余完全按真实流程（设备照常运行）", color = TechTextLo, fontSize = 10.sp)
            }
            TestSale.AMOUNTS.forEach { c ->
                FilterChip(
                    selected = armed?.cents == c,
                    onClick = { if (armed?.cents == c) TestSale.disarm() else TestSale.arm(c) },
                    label = { Text(TestSale.format(c), fontSize = 11.sp) },
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        s.lines.takeLast(3).forEach { Text(it, color = TechTextLo, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 2) }
    }
}

// ---- scanned VIP code / coupon --------------------------------------------

private fun couponLabel(c: TimerViewModel.Pending.Coupon) = when (c.type) {
    "PERCENT_OFF" -> "${c.value}% OFF"
    "FIXED_OFF" -> "${formatPrice(c.value)} OFF"
    "FREE_WASH" -> "FREE"
    else -> c.code
}

/** Confirm before a VIP balance or a coupon is used (nothing is spent until here). */
@Composable
private fun ConfirmScreen(c: Screen.Confirm, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val vip = c.pending as? TimerViewModel.Pending.Vip
    val coupon = c.pending as? TimerViewModel.Pending.Coupon
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val half = maxHeight / 2
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // Above the buttons: what will be spent -- nothing to tap (TOUCH_ZONE_NOTE).
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(top = 12.dp, bottom = 8.dp).clip(RoundedCornerShape(22.dp)).background(Surface)
                    .border(2.dp, SurfaceHi, RoundedCornerShape(22.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Text(if (vip != null) "Pay with your VIP card?" else "Use this coupon?", color = TextHi, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                val unit = c.bay?.let { " · ${c.pkg.name} ${it.number}" } ?: ""
                Text("${formatDuration(c.pkg.durationSec)} · ${formatPrice(c.pkg.priceCents)}$unit", color = TextHi, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                if (vip != null) {
                    Text(formatPrice(c.pkg.priceCents), color = Ink, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    val after = vip.balanceCents - c.pkg.priceCents
                    Text(
                        if (after >= 0) "Balance ${formatPrice(vip.balanceCents)} → ${formatPrice(after)}" else "Balance ${formatPrice(vip.balanceCents)} is not enough",
                        color = if (after >= 0) TextHi else Coral, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    )
                } else if (coupon != null) {
                    Text(couponLabel(coupon), color = Emerald, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(if (c.chargeCents <= 0) "FREE" else "Pay ${formatPrice(c.chargeCents)}", color = Ink, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                }
            }
            // The two buttons: well inside the bottom half.
            Row(Modifier.fillMaxWidth().height(minOf(64.dp, half - 30.dp)), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Text("Cancel", color = TextHi, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = onConfirm,
                    enabled = vip == null || vip.balanceCents >= c.pkg.priceCents,
                    colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Ink),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) { Text("Confirm", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun WorkingScreen(message: String) {
    Column(
        Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(color = Ink, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text(message, color = TextHi, fontSize = 18.sp)
    }
}

// ---- formatting ---------------------------------------------------------

internal fun formatPrice(cents: Int): String =
    if (cents % 100 == 0) "$${cents / 100}" else "$%d.%02d".format(cents / 100, cents % 100)

internal fun formatDuration(sec: Int): String =
    if (sec % 60 == 0) "${sec / 60} min" else "%d:%02d min".format(sec / 60, sec % 60)

internal fun formatClock(ms: Long): String {
    val total = (ms + 999) / 1000
    return "%d:%02d".format(total / 60, total % 60)
}
