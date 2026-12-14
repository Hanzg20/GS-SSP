package com.goldsky.ssp.demovmc.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate as drawRotated
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.demovmc.Category
import com.goldsky.ssp.demovmc.FailReason
import com.goldsky.ssp.demovmc.Flow
import com.goldsky.ssp.demovmc.Lang
import com.goldsky.ssp.demovmc.Link
import com.goldsky.ssp.demovmc.PayPhase
import com.goldsky.ssp.demovmc.Product
import com.goldsky.ssp.demovmc.ReaderSide
import com.goldsky.ssp.demovmc.VendMachine
import com.goldsky.ssp.demovmc.money
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

val Gold = Color(0xFFF5B841)
val GoldDeep = Color(0xFFD4941C)
val Ink = Color(0xFF070B14)
val Night = Color(0xFF0D1526)
val Glass = Color.White.copy(alpha = 0.06f)
val Line = Color.White.copy(alpha = 0.10f)
val Muted = Color(0xFF9AA6BF)
val Okay = Color(0xFF34D399)
val Warn = Color(0xFFFBBF24)
val Bad = Color(0xFFF87171)

@Composable
fun DemoVmcApp(vm: VendMachine) {
    val s = S(vm.settings.lang)
    var staff by remember { mutableStateOf(false) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Night, Ink)))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) { awaitPointerEvent(PointerEventPass.Initial); vm.touched() }
                }
            },
    ) {
        AmbientGlow()
        Column(Modifier.fillMaxSize()) {
            TopBar(vm, s) { staff = true }
            Shop(vm, s)
        }

        val flow = vm.flow
        AnimatedVisibility(flow !is Flow.Browse, enter = fadeIn(tween(220)), exit = fadeOut(tween(220))) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)).clickable(remember { MutableInteractionSource() }, null) {})
        }
        when (flow) {
            is Flow.Detail -> Overlay { DetailPanel(vm, s, flow.p) }
            is Flow.Paying -> Overlay { PayingPanel(vm, s, flow) }
            is Flow.Vending -> Overlay { VendingPanel(vm, s, flow.p) }
            is Flow.Done -> Overlay { DonePanel(vm, s, flow) }
            is Flow.Failed -> Overlay { FailedPanel(vm, s, flow) }
            Flow.Browse -> Unit
        }

        AnimatedVisibility(vm.attract && flow is Flow.Browse, enter = fadeIn(tween(600)), exit = fadeOut(tween(300))) {
            Attract(vm, s)
        }
        if (staff) StaffPanel(vm) { staff = false }
    }
}

@Composable
private fun AmbientGlow() {
    val t = rememberInfiniteTransition(label = "glow")
    val x by t.animateFloat(0f, 1f, infiniteRepeatable(tween(14000, easing = LinearEasing), RepeatMode.Reverse), label = "x")
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(Brush.radialGradient(listOf(Gold.copy(alpha = 0.10f), Color.Transparent), Offset(size.width * (0.15f + 0.2f * x), size.height * 0.1f), size.minDimension * 0.6f),
            size.minDimension * 0.6f, Offset(size.width * (0.15f + 0.2f * x), size.height * 0.1f))
        drawCircle(Brush.radialGradient(listOf(Color(0xFF38BDF8).copy(alpha = 0.08f), Color.Transparent), Offset(size.width * (0.9f - 0.2f * x), size.height * 0.85f), size.minDimension * 0.7f),
            size.minDimension * 0.7f, Offset(size.width * (0.9f - 0.2f * x), size.height * 0.85f))
    }
}

// ------------------------------------------------------------------ top bar

@Composable
private fun TopBar(vm: VendMachine, s: S, openStaff: () -> Unit) {
    var taps by remember { mutableIntStateOf(0) }
    var firstTap by remember { mutableLongStateOf(0L) }
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) { while (true) { now = Date(); delay(10_000) } }
    val logo: @Composable () -> Unit = {
        // Five quick taps on the logo open the staff panel.
        Row(
            Modifier.clickable(remember { MutableInteractionSource() }, null) {
                val t = System.currentTimeMillis()
                if (t - firstTap > 3000) { firstTap = t; taps = 0 }
                taps++
                if (taps >= 5) { taps = 0; openStaff() }
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Drawn, not a letter: tablets with a large / custom system font broke the glyph.
            Canvas(Modifier.size(46.dp)) {
                drawRoundRect(Brush.linearGradient(listOf(Gold, GoldDeep)), cornerRadius = CornerRadius(14.dp.toPx()))
                val w = size.width
                val sw = w * 0.13f
                drawArc(Ink, 40f, 280f, false, Offset(w * 0.24f, w * 0.24f), Size(w * 0.52f, w * 0.52f), style = Stroke(sw, cap = StrokeCap.Round))
                drawLine(Ink, Offset(w * 0.52f, w * 0.52f), Offset(w * 0.74f, w * 0.52f), sw, cap = StrokeCap.Round)
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text(vm.settings.machineName, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black, maxLines = 1)
                Text(SimpleDateFormat(if (vm.settings.lang == Lang.ZH) "M月d日 EEE · HH:mm" else "EEE d MMM · HH:mm", when (vm.settings.lang) { Lang.EN -> Locale.CANADA; Lang.FR -> Locale.CANADA_FRENCH; Lang.ZH -> Locale.CHINA }).format(now), color = Muted, fontSize = 14.sp, maxLines = 1)
            }
        }
    }
    val langs: @Composable () -> Unit = {
        Row(Modifier.clip(RoundedCornerShape(50)).background(Glass).border(1.dp, Line, RoundedCornerShape(50)).padding(4.dp)) {
            listOf(Lang.EN to "EN", Lang.FR to "FR", Lang.ZH to "中文").forEach { (l, txt) ->
                val on = vm.settings.lang == l
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (on) Gold else Color.Transparent)
                        .clickable { vm.setLang(l) }.padding(horizontal = 16.dp, vertical = 8.dp),
                ) { Text(txt, color = if (on) Ink else Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1) }
            }
        }
    }
    val status: @Composable () -> Unit = {
        if (vm.settings.testPrice) {
            Pill(s.testPrice, Gold.copy(alpha = 0.16f), Gold)
            Spacer(Modifier.width(12.dp))
        }
        ReaderChip(vm, s)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 18.dp)) {
        if (maxWidth >= 1100.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                logo(); Spacer(Modifier.weight(1f)); status(); Spacer(Modifier.width(14.dp)); langs()
            }
        } else {
            // Portrait / narrow screens: name + languages, then the status pills.
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    logo(); Spacer(Modifier.weight(1f)); langs()
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) { status() }
            }
        }
    }
}

@Composable
private fun ReaderChip(vm: VendMachine, s: S) {
    val c = vm.conn
    val (color, text) = when {
        c.canSell -> Okay to s.readerReady
        c.link == Link.READY && c.status?.readerFault == true -> Bad to s.readerFault
        c.link == Link.READY || c.link == Link.NO_ANSWER -> Warn to s.readerStarting
        else -> Bad to s.readerOffline
    }
    val t = rememberInfiniteTransition(label = "dot")
    val a by t.animateFloat(0.35f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "a")
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Glass).border(1.dp, Line, RoundedCornerShape(50))
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).alpha(if (c.canSell) 1f else a).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun Pill(text: String, bg: Color, fg: Color) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(text, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

// ------------------------------------------------------------------ shelves

@Composable
private fun Shop(vm: VendMachine, s: S) {
    var cat by remember { mutableStateOf<Category?>(null) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(null to s.all, Category.DRINK to s.drinks, Category.SNACK to s.snacks).forEach { (c, txt) ->
                val on = cat == c
                Box(
                    Modifier.padding(end = 10.dp).clip(RoundedCornerShape(50))
                        .background(if (on) Color.White else Glass)
                        .border(1.dp, if (on) Color.White else Line, RoundedCornerShape(50))
                        .clickable { cat = c }.padding(horizontal = 22.dp, vertical = 11.dp),
                ) { Text(txt, color = if (on) Ink else Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
            }
            Spacer(Modifier.weight(1f))
            Text(s.pickHint, color = Muted, fontSize = 16.sp)
            Spacer(Modifier.width(8.dp))
            ReaderArrow(vm.settings.readerSide, 26.dp, Muted)
        }
        val list = vm.products.filter { cat == null || it.category == cat }
        BoxWithConstraints(Modifier.fillMaxSize()) {
        // Every shelf on one screen when it fits: the art shrinks before the grid scrolls.
        val cols = ((maxWidth - 48.dp + 16.dp) / (190.dp + 16.dp)).toInt().coerceAtLeast(1)
        val rows = (list.size + cols - 1) / cols
        val perRow = (maxHeight - 44.dp - 16.dp * (rows - 1)) / rows.coerceAtLeast(1)
        val artH = (perRow - 128.dp).coerceIn(96.dp, 260.dp)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(190.dp),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(list, key = { it.slot }) { p -> ProductCard(p, vm.settings.lang, s, artH) { vm.open(p) } }
        }
        }
    }
}

@Composable
private fun ProductCard(p: Product, lang: Lang, s: S, artH: Dp, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, label = "press")
    val glow = Color(p.color)
    Box(
        Modifier.scale(scale).clip(RoundedCornerShape(26.dp))
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.08f), Color.White.copy(alpha = 0.03f))))
            .border(1.dp, Line, RoundedCornerShape(26.dp))
            .clickable(src, null, enabled = !p.soldOut, onClick = onClick),
    ) {
        Column(Modifier.padding(16.dp).alpha(if (p.soldOut) 0.35f else 1f)) {
            Box(Modifier.fillMaxWidth().height(artH), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = 0.42f), Color.Transparent), center, size.minDimension * 0.55f),
                        size.minDimension * 0.55f, center)
                    // shelf edge
                    drawRoundRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.22f), Color.Transparent)),
                        Offset(0f, size.height - 6f), Size(size.width, 3f), CornerRadius(2f))
                }
                ProductArt(p, Modifier.fillMaxSize().padding(top = 6.dp, bottom = 10.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(p.name(lang), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(p.info, color = Muted, fontSize = 13.sp, maxLines = 1)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(money(p.priceCents), color = Gold, fontSize = 24.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.weight(1f))
                if (!p.soldOut && p.stock <= 2) Text("· ${p.stock} left", color = Warn, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
        Box(Modifier.padding(12.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text(p.code, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Black)
        }
        if (p.soldOut) {
            Box(Modifier.align(Alignment.Center).rotate(-14f).clip(RoundedCornerShape(8.dp)).background(Bad).padding(horizontal = 18.dp, vertical = 6.dp)) {
                Text(s.soldOut, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black)
            }
        }
    }
}

// ------------------------------------------------------------------ overlays

@Composable
private fun Overlay(content: @Composable () -> Unit) {
    val appear = remember { Animatable(0.92f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, tween(260, easing = FastOutSlowInEasing)) }
    Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.widthIn(max = 980.dp).fillMaxWidth().scale(appear.value)
                .clip(RoundedCornerShape(36.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF16223A), Color(0xFF0C1322))))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(36.dp)),
        ) { content() }
    }
}

@Composable
private fun FloatingArt(p: Product, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "float")
    val y by t.animateFloat(-8f, 8f, infiniteRepeatable(tween(2200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "y")
    val r by t.animateFloat(-3f, 3f, infiniteRepeatable(tween(3100, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "r")
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(Brush.radialGradient(listOf(Color(p.color).copy(alpha = 0.5f), Color.Transparent), center, size.minDimension * 0.5f), size.minDimension * 0.5f, center)
        }
        ProductArt(p, Modifier.fillMaxSize(0.86f).offset(y = y.dp).rotate(r))
    }
}

@Composable
private fun DetailPanel(vm: VendMachine, s: S, p: Product) {
    val lang = vm.settings.lang
    val charge = if (vm.settings.testPrice) 10 else p.priceCents
    Row(Modifier.padding(36.dp), verticalAlignment = Alignment.CenterVertically) {
        FloatingArt(p, Modifier.size(340.dp))
        Spacer(Modifier.width(36.dp))
        Column(Modifier.weight(1f)) {
            Pill(p.code, Color.White.copy(alpha = 0.1f), Color.White)
            Spacer(Modifier.height(14.dp))
            Text(p.name(lang), color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Black, lineHeight = 46.sp)
            Text(p.info, color = Muted, fontSize = 18.sp)
            Spacer(Modifier.height(18.dp))
            Text(money(p.priceCents), color = Gold, fontSize = 56.sp, fontWeight = FontWeight.Black)
            if (vm.settings.testPrice) Text(s.testPrice, color = Gold.copy(alpha = 0.8f), fontSize = 15.sp)
            Spacer(Modifier.height(26.dp))
            val can = vm.conn.canSell && !p.soldOut
            BigButton(s.pay(money(charge)), enabled = can, modifier = Modifier.fillMaxWidth()) { vm.pay(p) }
            if (!vm.conn.canSell) {
                Spacer(Modifier.height(10.dp))
                Text(s.payOffline, color = Bad, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(12.dp))
            GhostButton(s.back, Modifier.fillMaxWidth()) { vm.back() }
            Spacer(Modifier.height(14.dp))
            Text(s.wallets, color = Muted, fontSize = 15.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
    }
}

@Composable
fun BigButton(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, label = "b")
    Box(
        modifier.scale(scale).height(74.dp).clip(RoundedCornerShape(22.dp))
            .background(if (enabled) Brush.horizontalGradient(listOf(Gold, GoldDeep)) else Brush.horizontalGradient(listOf(Color(0xFF3A4458), Color(0xFF2B3346))))
            .clickable(src, null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (enabled) Ink else Muted, fontSize = 26.sp, fontWeight = FontWeight.Black) }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(60.dp).clip(RoundedCornerShape(20.dp)).border(1.5.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
}

@Composable
fun ReaderArrow(side: ReaderSide, size: Dp, color: Color, bounce: Float = 0f) {
    val deg = when (side) { ReaderSide.RIGHT -> 0f; ReaderSide.BELOW -> 90f; ReaderSide.LEFT -> 180f }
    Canvas(Modifier.size(size).rotate(deg).offset(x = (bounce * size.value * 0.25f).dp)) {
        val w = this.size.width; val h = this.size.height
        val p = Path().apply {
            moveTo(w * 0.1f, h * 0.4f); lineTo(w * 0.55f, h * 0.4f); lineTo(w * 0.55f, h * 0.18f)
            lineTo(w * 0.95f, h * 0.5f); lineTo(w * 0.55f, h * 0.82f); lineTo(w * 0.55f, h * 0.6f)
            lineTo(w * 0.1f, h * 0.6f); close()
        }
        drawPath(p, color)
    }
}

@Composable
private fun PayingPanel(vm: VendMachine, s: S, f: Flow.Paying) {
    val t = rememberInfiniteTransition(label = "pay")
    val tap by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing), RepeatMode.Restart), label = "tap")
    val bounce by t.animateFloat(0f, 1f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "bounce")
    Box {
    Countdown(f.secondsLeft, s, Modifier.align(Alignment.TopEnd).padding(24.dp))
    Row(Modifier.padding(36.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(260.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(220.dp)) { ProductArt(f.p, Modifier.fillMaxSize()) }
            Text(f.p.name(vm.settings.lang), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text("${s.total}  ${money(f.chargeCents)}", color = Gold, fontSize = 30.sp, fontWeight = FontWeight.Black)
        }
        Spacer(Modifier.width(30.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) { TapGraphic(tap) }
            val headline = when (f.phase) {
                PayPhase.STARTING -> s.starting
                PayPhase.TAP_FIRST -> s.cardFirst
                PayPhase.TAP -> s.payOnReader
                PayPhase.CANCELLING -> s.cancelling
            }
            Text(headline, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            // While cancelling, no "tap your card" hint: a card now would only be refused.
            if (f.phase != PayPhase.CANCELLING) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.tapInsertSwipe, color = Muted, fontSize = 20.sp)
                Spacer(Modifier.width(12.dp))
                ReaderArrow(vm.settings.readerSide, 44.dp, Gold, bounce)
            } else Spacer(Modifier.height(44.dp))
            Spacer(Modifier.height(24.dp))
            if (f.phase != PayPhase.CANCELLING) GhostButton(s.cancel, Modifier.width(260.dp)) { vm.cancel() }
        }
    }
    }
}

/** A card swinging onto a reader, contactless waves pulsing. */
@Composable
private fun TapGraphic(tap: Float) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width; val h = size.height
        // reader
        val reader = Rect(Offset(w * 0.3f, h * 0.42f), Size(w * 0.4f, h * 0.5f))
        drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF2A3550), Color(0xFF151C2C))), reader.topLeft, reader.size, CornerRadius(w * 0.05f))
        drawRoundRect(Color(0xFF0B1220), Offset(reader.left + reader.width * 0.1f, reader.top + reader.height * 0.08f),
            Size(reader.width * 0.8f, reader.height * 0.42f), CornerRadius(w * 0.02f))
        for (i in 0..2) for (j in 0..2) {
            drawRoundRect(Color(0xFF3B4A66), Offset(reader.left + reader.width * (0.14f + i * 0.26f), reader.top + reader.height * (0.6f + j * 0.12f)),
                Size(reader.width * 0.2f, reader.height * 0.08f), CornerRadius(4f))
        }
        // waves
        val cx = reader.center.x; val cy = reader.top + reader.height * 0.29f
        for (i in 0..2) {
            val ph = ((tap + i / 3f) % 1f)
            drawArc(Gold.copy(alpha = (1f - ph) * 0.9f), -60f, 120f, false,
                Offset(cx - w * (0.08f + ph * 0.18f), cy - w * (0.08f + ph * 0.18f)),
                Size(w * (0.16f + ph * 0.36f), w * (0.16f + ph * 0.36f)), style = Stroke(w * 0.015f, cap = StrokeCap.Round))
        }
        // card coming down onto the reader
        val k = if (tap < 0.5f) tap / 0.5f else 1f - (tap - 0.5f) / 0.5f
        val e = (1 - cos(k * PI).toFloat()) / 2
        val cardC = Offset(w * 0.5f + (1 - e) * w * 0.25f, h * 0.12f + e * h * 0.22f)
        val cw = w * 0.42f; val ch = cw * 0.63f
        drawRotated(-18f * (1 - e), cardC) {
            drawRoundRect(Brush.linearGradient(listOf(Gold, GoldDeep, Color(0xFF8A5A0B)), Offset(cardC.x - cw / 2, cardC.y - ch / 2), Offset(cardC.x + cw / 2, cardC.y + ch / 2)),
                Offset(cardC.x - cw / 2, cardC.y - ch / 2), Size(cw, ch), CornerRadius(w * 0.03f))
            drawRoundRect(Color(0xFFE8D5A0), Offset(cardC.x - cw * 0.36f, cardC.y - ch * 0.12f), Size(cw * 0.16f, ch * 0.22f), CornerRadius(4f))
            drawRect(Color.Black.copy(alpha = 0.35f), Offset(cardC.x - cw / 2, cardC.y + ch * 0.2f), Size(cw, ch * 0.08f))
        }
    }
}

@Composable
private fun Countdown(seconds: Int, s: S, modifier: Modifier) {
    val frac by animateFloatAsState(seconds / VendMachine.SALE_TIMEOUT_S.toFloat(), tween(400), label = "cd")
    Box(modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(Color.White.copy(alpha = 0.1f), style = Stroke(6.dp.toPx()))
            drawArc(if (seconds > 10) Gold else Bad, -90f, 360f * frac, false, style = Stroke(6.dp.toPx(), cap = StrokeCap.Round))
        }
        Text("$seconds", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black)
    }
}

/** Front view of the machine: the coil turns, the item tips off its shelf and drops into the bin. */
@Composable
private fun VendingPanel(vm: VendMachine, s: S, p: Product) {
    val prog = remember { Animatable(0f) }
    LaunchedEffect(p) { prog.animateTo(1f, tween(VendMachine.VEND_ANIMATION_MS.toInt() - 200, easing = LinearEasing)) }
    val tm = rememberTextMeasurer()
    val shelves = remember(vm.products) { vm.products.groupBy { it.slot / 10 }.toSortedMap().values.toList() }
    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Pill("✓ " + s.approved, Okay.copy(alpha = 0.18f), Okay)
            Spacer(Modifier.width(14.dp))
            Text(s.vending, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Black)
        }
        Spacer(Modifier.height(16.dp))
        Canvas(Modifier.fillMaxWidth().aspectRatio(1.7f).clip(RoundedCornerShape(24.dp))) {
            val w = size.width; val h = size.height
            val t = prog.value
            // cabinet
            drawRect(Brush.verticalGradient(listOf(Color(0xFF111A2E), Color(0xFF0A0F1C))))
            drawRect(Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0.06f), Color.Transparent, Color.White.copy(alpha = 0.04f))))
            // LED strip
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.7f), Color.Transparent)), Offset(w * 0.05f, 4f), Size(w * 0.9f, 4f))
            val binTop = h * 0.8f
            val rows = shelves.size.coerceAtLeast(1)
            val rowH = (binTop - h * 0.06f) / rows
            var target: Offset? = null
            var itemH = 0f
            shelves.forEachIndexed { ri, row ->
                val y0 = h * 0.04f + ri * rowH
                val cols = row.size.coerceAtLeast(1)
                val colW = w * 0.9f / cols
                val ih = minOf(rowH * 0.78f, colW * 1.1f)
                itemH = ih
                // shelf lip
                drawRect(Brush.verticalGradient(listOf(Color(0xFF4B5563), Color(0xFF1F2937))), Offset(w * 0.04f, y0 + rowH - rowH * 0.1f), Size(w * 0.92f, rowH * 0.06f))
                row.forEachIndexed { ci, q ->
                    val cx = w * 0.05f + colW * (ci + 0.5f)
                    val cy = y0 + rowH * 0.47f
                    // coil (front view: loops of a spring)
                    val turn = if (q.slot == p.slot) t.coerceAtMost(0.35f) / 0.35f else 0f
                    for (k in 0..3) {
                        val phase = (k / 4f + turn * 0.25f) % 1f
                        drawOval(Color(0xFF9CA3AF).copy(alpha = 0.25f + 0.35f * phase),
                            Offset(cx - colW * 0.36f, cy + ih * 0.2f - k * 2f), Size(colW * 0.72f, ih * 0.32f), style = Stroke(2.5f))
                    }
                    if (q.slot == p.slot) {
                        target = Offset(cx, cy)
                    } else if (!q.soldOut) {
                        drawProduct(q, tm, Rect(Offset(cx - ih / 2, cy - ih / 2), Size(ih, ih)), shadow = false)
                    }
                    // price tag
                    drawRoundRect(Color.Black.copy(alpha = 0.5f), Offset(cx - colW * 0.18f, y0 + rowH * 0.88f), Size(colW * 0.36f, rowH * 0.09f), CornerRadius(4f))
                }
            }
            // pickup bin
            val bin = Rect(Offset(w * 0.18f, binTop + h * 0.03f), Size(w * 0.64f, h * 0.15f))
            val landed = t > 0.82f
            drawRoundRect(Color(0xFF05080F), bin.topLeft, bin.size, CornerRadius(18f))
            drawRoundRect(if (landed) Gold.copy(alpha = 0.6f + 0.4f * sin(t * 40f)) else Color.White.copy(alpha = 0.15f), bin.topLeft, bin.size, CornerRadius(18f), style = Stroke(4f))
            // the item: pushed forward (grows), tips over, falls with gravity, bounces in the bin
            val start = target ?: Offset(w / 2, h * 0.2f)
            val endY = bin.center.y - itemH * 0.05f
            val (pos, scale, rot) = when {
                t < 0.35f -> Triple(start, 1f + 0.12f * (t / 0.35f), 0f)
                t < 0.82f -> {
                    val k = (t - 0.35f) / 0.47f
                    val y = start.y + (endY - start.y) * k * k
                    val x = start.x + (bin.center.x - start.x) * k * 0.6f
                    Triple(Offset(x, y), 1.12f + 0.1f * k, 70f * k)
                }
                else -> {
                    val k = (t - 0.82f) / 0.18f
                    val hop = abs(sin(k * PI.toFloat() * 2f)) * (1f - k) * itemH * 0.18f
                    Triple(Offset(start.x + (bin.center.x - start.x) * 0.6f, endY - hop), 1.22f, 70f + 20f * k)
                }
            }
            drawProductAt(p, tm, pos, itemH * scale, rot)
            // glass reflection over everything
            drawRect(Brush.linearGradient(listOf(Color.White.copy(alpha = 0.07f), Color.Transparent, Color.White.copy(alpha = 0.03f)), Offset.Zero, Offset(w, h)))
        }
    }
}

@Composable
private fun DonePanel(vm: VendMachine, s: S, f: Flow.Done) {
    val t = rememberInfiniteTransition(label = "done")
    val b by t.animateFloat(0f, 1f, infiniteRepeatable(tween(650, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "b")
    Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Confetti()
        FloatingArt(f.p, Modifier.size(260.dp))
        Text(s.enjoy(f.p.name(vm.settings.lang)), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(s.takeItem, color = Muted, fontSize = 22.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        ReaderArrow(ReaderSide.BELOW, 52.dp, Gold, b)
        if (!f.dispensed) {
            Spacer(Modifier.height(12.dp))
            Pill(s.reportedFailed, Warn.copy(alpha = 0.16f), Warn)
        }
        Spacer(Modifier.height(20.dp))
        GhostButton("OK", Modifier.width(220.dp)) { vm.back() }
    }
}

@Composable
private fun Confetti() {
    val prog = remember { Animatable(0f) }
    LaunchedEffect(Unit) { prog.animateTo(1f, tween(2600, easing = LinearEasing)) }
    val colors = listOf(Gold, Okay, Color(0xFF38BDF8), Color(0xFFF472B6), Color.White)
    Canvas(Modifier.fillMaxWidth().height(1.dp)) {
        val t = prog.value
        if (t >= 1f) return@Canvas
        for (i in 0 until 60) {
            val a = (i * 137.5f) % 360f
            val sp = 0.5f + (i % 7) / 7f
            val x = size.width / 2 + cos(a * PI / 180).toFloat() * size.width * 0.45f * t * sp
            val y = -sin(a * PI / 180).toFloat().let { abs(it) } * 260f * t * sp + 900f * t * t
            drawRect(colors[i % colors.size].copy(alpha = 1f - t), Offset(x, y + 120f), Size(10f, 16f))
        }
    }
}

@Composable
private fun FailedPanel(vm: VendMachine, s: S, f: Flow.Failed) {
    Column(Modifier.fillMaxWidth().padding(44.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(96.dp).clip(CircleShape).background(Bad.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Text("!", color = Bad, fontSize = 56.sp, fontWeight = FontWeight.Black)
        }
        Spacer(Modifier.height(18.dp))
        Text(s.notCompleted, color = Color.White, fontSize = 38.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(10.dp))
        val why = when (f.reason) {
            FailReason.TIMEOUT -> s.noCard
            FailReason.CANCELLED -> s.cancelled
            FailReason.DECLINED -> s.declined
            FailReason.OFFLINE -> s.offline
            FailReason.PRICE -> s.badPrice
        }
        Text(why, color = Muted, fontSize = 22.sp, textAlign = TextAlign.Center)
        if (f.reason == FailReason.TIMEOUT || f.reason == FailReason.CANCELLED || f.reason == FailReason.DECLINED || f.reason == FailReason.PRICE) {
            Spacer(Modifier.height(6.dp))
            Text(s.notCharged, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(26.dp))
        GhostButton("OK", Modifier.width(220.dp)) { vm.back() }
    }
}

// ------------------------------------------------------------------ attract loop

@Composable
private fun Attract(vm: VendMachine, s: S) {
    val t = rememberInfiniteTransition(label = "attract")
    val drift by t.animateFloat(0f, 1f, infiniteRepeatable(tween(16000, easing = LinearEasing), RepeatMode.Restart), label = "d")
    val pulse by t.animateFloat(0.55f, 1f, infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "p")
    val tm = rememberTextMeasurer()
    val items = vm.products.filter { !it.soldOut }.ifEmpty { vm.products }
    Box(
        Modifier.fillMaxSize().background(Brush.radialGradient(listOf(Color(0xFF1B2A4A), Ink), radius = 1600f))
            .clickable(remember { MutableInteractionSource() }, null) { vm.touched() },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            items.forEachIndexed { i, p ->
                val a = (drift + i / items.size.toFloat()) % 1f
                val lane = (i * 0.618f) % 1f
                val x = size.width * (0.06f + 0.88f * lane) + sin((a * 2 * PI + i).toFloat()) * 40f
                val y = size.height * (1.15f - 1.3f * a)
                val hgt = size.minDimension * (0.18f + 0.08f * ((i * 7) % 3))
                drawCircle(Brush.radialGradient(listOf(Color(p.color).copy(alpha = 0.25f), Color.Transparent), Offset(x, y), hgt * 0.7f), hgt * 0.7f, Offset(x, y))
                drawProductAt(p, tm, Offset(x, y), hgt, sin((a * 4 * PI + i).toFloat()) * 12f)
            }
        }
        Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(40.dp)).background(Ink.copy(alpha = 0.86f)).padding(horizontal = 56.dp, vertical = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(vm.settings.machineName.uppercase(), color = Gold, fontSize = 22.sp, fontWeight = FontWeight.Black, letterSpacing = 6.sp)
            Spacer(Modifier.height(12.dp))
            Text(s.attractTitle, color = Color.White, fontSize = 58.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center, lineHeight = 62.sp)
            Spacer(Modifier.height(26.dp))
            Box(Modifier.alpha(pulse).clip(RoundedCornerShape(50)).background(Brush.horizontalGradient(listOf(Gold, GoldDeep))).padding(horizontal = 44.dp, vertical = 18.dp)) {
                Text(s.touchToStart, color = Ink, fontSize = 30.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.height(20.dp))
            Text(s.wallets, color = Muted, fontSize = 18.sp)
        }
    }
}
