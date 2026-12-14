package com.goldsky.ssp.vending.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.vending.VendingViewModel
import com.goldsky.ssp.vending.logic.PurchaseFlow
import com.goldsky.ssp.vending.logic.VendingState
import com.goldsky.ssp.vending.ui.components.CardTapAnim
import com.goldsky.ssp.vending.ui.components.ResultAnim
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/*
 * Aegis Vend on a coffee machine (technician panel > machine type, owner 2026-12-14): the same sale,
 * states and payments as VendingMainContainer -- only the look. Espresso brown and crema, one drawn
 * cup that steams while waiting, fills while the machine brews, and wears a latte heart when it's done;
 * the member card is a gold card of its own. Same rules as the vending screens: one message per
 * screen, big bold words, nothing in the corners (Q3mini: ~320 dp square).
 */

// Palette: roasted dark, crema gold, steamed-milk cream.
private val Espresso = Color(0xFF100A06)
private val Roast = Color(0xFF22160F)
private val RoastEdge = Color(0xFF3A281C)
private val Crema = Color(0xFFE2A95B)
private val CremaDeep = Color(0xFFB9772F)
private val Cream = Color(0xFFF7ECDD)
private val Muted = Color(0xFFBFA993)
private val CoffeeBody = Color(0xFF4A2A18)
private val CoffeeTop = Color(0xFF8A5631)
private val Foam = Color(0xFFE9D3B4)
private val Ok = Color(0xFF86D69A)
private val CardGold = listOf(Color(0xFFF3CF7A), Color(0xFFD69A3C), Color(0xFF9C6420))

private val Page = Brush.verticalGradient(listOf(Color(0xFF2A1B12), Espresso))
private val Spaced = 0.06.em

/** Coffee words; the rest (cancel, charged, reasons, balance...) are the vending screens' [VendStrings]. */
class CoffeeStrings(
    val freshTitle: String,
    val chooseDrink: String,
    val tapStart: String,
    val startOrChoose: (String) -> String,
    val memberCard: String,
    val memberBonus: (Int) -> String,
    val member: String,
    val memberWelcome: String,
    val showMemberCard: String,
    val selection: (String) -> String,
    val brewing: String,
    val brewWait: String,
    val enjoy: String,
    val sayChooseDrink: String,
    val sayChoose: String,
    val sayBrewing: String,
    val sayEnjoy: String,
) {
    companion object {
        val EN = CoffeeStrings(
            freshTitle = "FRESH COFFEE",
            chooseDrink = "Choose your drink on the machine",
            tapStart = "Tap START to pay",
            startOrChoose = { "$it, or choose on the machine" },
            memberCard = "GET A MEMBER CARD",
            memberBonus = { "MEMBER CARD · +$it%" },
            member = "MEMBER",
            memberWelcome = "Member cards welcome",
            showMemberCard = "SHOW YOUR MEMBER CARD",
            selection = { "Drink $it" },
            brewing = "BREWING…",
            brewWait = "About a minute. Please wait.",
            enjoy = "ENJOY!",
            sayChooseDrink = "Choose your drink on the machine.",
            sayChoose = "Choose your drink.",
            sayBrewing = "Brewing your coffee. Please wait.",
            sayEnjoy = "Your coffee is ready. Enjoy.",
        )
        val FR = CoffeeStrings(
            freshTitle = "CAFÉ FRAIS",
            chooseDrink = "Choisissez votre boisson sur la machine",
            tapStart = "Appuyez sur DÉBUTER pour payer",
            startOrChoose = { "$it, ou choisissez sur la machine" },
            memberCard = "CARTE MEMBRE",
            memberBonus = { "CARTE MEMBRE · +$it %" },
            member = "MEMBRE",
            memberWelcome = "Cartes membres acceptées",
            showMemberCard = "MONTREZ VOTRE CARTE MEMBRE",
            selection = { "Boisson $it" },
            brewing = "PRÉPARATION…",
            brewWait = "Environ une minute. Patientez.",
            enjoy = "BON CAFÉ !",
            sayChooseDrink = "Choisissez votre boisson sur la machine.",
            sayChoose = "Choisissez votre boisson.",
            sayBrewing = "Préparation de votre café. Patientez.",
            sayEnjoy = "Votre café est prêt. Bonne dégustation.",
        )
    }
}

private class CDims(c: Boolean) {
    val bar: Dp = if (c) 40.dp else 52.dp
    val title: TextUnit = if (c) 28.sp else 36.sp
    val body: TextUnit = if (c) 18.sp else 22.sp
    val price: TextUnit = if (c) 56.sp else 72.sp
    val button: Dp = if (c) 60.dp else 72.dp
    val cancel: Dp = if (c) 48.dp else 58.dp
    val buttonText: TextUnit = if (c) 24.sp else 28.sp
    val art: Dp = if (c) 108.dp else 150.dp
    val gap: Dp = if (c) 10.dp else 16.dp
}

private val LocalC = compositionLocalOf { CDims(false) }
private val CORNER = 24.dp

@Composable
fun CoffeeMainContainer(viewModel: VendingViewModel, version: String = "", onVip: () -> Unit = {}) {
    val state by viewModel.uiState.collectAsState()
    val french by viewModel.french.collectAsState()
    val flow by viewModel.purchaseFlow.collectAsState()
    val vipBonus by viewModel.vipBonus.collectAsState()
    val payMode by viewModel.payMode.collectAsState()
    val card = payMode != com.goldsky.ssp.model.PaymentMethodMode.SCAN_ONLY
    val vip = payMode != com.goldsky.ssp.model.PaymentMethodMode.CARD_ONLY
    val s = if (french) VendStrings.FR else VendStrings.EN
    val c = if (french) CoffeeStrings.FR else CoffeeStrings.EN
    val money = { cents: Int -> VendStrings.money(cents, french) }
    val compact = LocalConfiguration.current.screenHeightDp < 480

    CompositionLocalProvider(LocalC provides remember(compact) { CDims(compact) }) {
        val d = LocalC.current
        Column(Modifier.fillMaxSize().background(Page).padding(start = CORNER, end = CORNER, top = 6.dp, bottom = CORNER)) {
            if (viewModel.vmcSimulator) {
                Text(
                    "VMC SIMULATOR · TEST", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.CenterHorizontally).clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFFEF4444)).padding(horizontal = 14.dp, vertical = 1.dp),
                )
            }
            Row(Modifier.fillMaxWidth().height(d.bar), verticalAlignment = Alignment.CenterVertically) {
                Bean(Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("GSPay", color = Crema, fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = Spaced)
                if (version.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text("ver $version", color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.weight(1f))
                if (state !is VendingState.Unavailable) {
                    Box(
                        Modifier.height(d.bar - 8.dp).clip(RoundedCornerShape(20.dp)).background(Roast)
                            .border(1.dp, RoastEdge, RoundedCornerShape(20.dp)).clickable(onClick = viewModel::toggleLanguage)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(s.langToggle, color = Cream, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AnimatedContent(
                    targetState = state,
                    transitionSpec = { (fadeIn(tween(350)) + scaleIn(tween(350), initialScale = 0.96f)) togetherWith fadeOut(tween(200)) },
                    contentKey = { it::class },
                    label = "coffee",
                ) { st ->
                    when (st) {
                        VendingState.Idle -> Idle(s, c, flow, card, vip, vipBonus != null, viewModel::startSession, viewModel::startVipScan)
                        is VendingState.Authorizing -> Center {
                            st.amountCents?.let { Text(money(it), color = Crema, fontSize = d.price * 0.8f, fontWeight = FontWeight.Black) }
                            CardTapAnim(d.art * 0.8f)
                            Spacer(Modifier.height(d.gap))
                            Title(s.tapToPay)
                        }
                        is VendingState.Scanning -> Center {
                            st.amountCents?.let { Text(money(it), color = Crema, fontSize = d.price * 0.7f, fontWeight = FontWeight.Black) }
                            MemberScanArt(d.art)
                            Spacer(Modifier.height(d.gap))
                            Title(c.showMemberCard, size = d.body * 1.15f)
                            Spacer(Modifier.height(d.gap))
                            Ghost(s.cancel, viewModel::cancel)
                        }
                        is VendingState.SessionOpen -> Session(s, c, money(st.limitCents), st.vipBalanceCents?.let(money), st.deadline, viewModel::cancel)
                        is VendingState.VendRequestReceived -> Center {
                            Text(c.selection(st.itemSlot), color = Muted, fontSize = d.body, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CupArt(d.art * 0.55f, fill = 1f, steam = true)
                                Spacer(Modifier.width(10.dp))
                                Text(money(st.amountCents), color = Crema, fontSize = d.price, fontWeight = FontWeight.Black)
                            }
                            Spacer(Modifier.height(d.gap))
                            PayRow(s.payButton, c, card, vip, viewModel::startPayment, viewModel::startVipScan)
                            Spacer(Modifier.height(10.dp))
                            Ghost(s.cancel, viewModel::cancel)
                        }
                        is VendingState.Dispensing -> Center {
                            BrewingArt(d.art * 1.15f)
                            Spacer(Modifier.height(d.gap))
                            Title(c.brewing, Crema)
                            Spacer(Modifier.height(4.dp))
                            Line(c.brewWait)
                        }
                        is VendingState.Success -> Center {
                            CupArt(d.art * 1.1f, fill = 1f, steam = true, heart = true)
                            Spacer(Modifier.height(d.gap))
                            Title(c.enjoy, Crema)
                            Spacer(Modifier.height(4.dp))
                            Line(s.charged(money(st.amountCents)))
                            st.vipBalanceCents?.let { Spacer(Modifier.height(8.dp)); MemberChip(s.balance(money(it))) }
                        }
                        is VendingState.NotCharged -> Center {
                            ResultAnim(false, d.art * 0.6f)
                            Spacer(Modifier.height(d.gap))
                            Title(s.reason(st.reason, money(VendingViewModel.SESSION_LIMIT_CENTS)), size = d.body * 1.2f)
                            Spacer(Modifier.height(6.dp))
                            Line(s.notCharged, Ok)
                        }
                        VendingState.Unavailable -> Center {
                            CupArt(d.art * 0.7f, fill = 0f, steam = false)
                            Spacer(Modifier.height(d.gap))
                            Title(VendStrings.EN.unavailableTitle, size = d.body * 1.2f)
                            Spacer(Modifier.height(6.dp))
                            Title(VendStrings.FR.unavailableTitle, size = d.body * 1.2f)
                        }
                        VendingState.Booting -> Center { CircularProgressIndicator(color = Crema) }
                    }
                }
            }
            if (state == VendingState.Idle) {
                vipBonus?.let { bonus -> MemberBanner(if (bonus > 0) c.memberBonus(bonus) else c.memberCard, onVip) }
            }
        }
    }
}

// ---------------------------------------------------------------- screens

@Composable
private fun Idle(s: VendStrings, c: CoffeeStrings, flow: PurchaseFlow, card: Boolean, vip: Boolean, banner: Boolean, onStart: () -> Unit, onVip: () -> Unit) {
    val d = LocalC.current
    // Buttons, the member line and the banner below need the room: the cup and the title give it up.
    val busy = flow != PurchaseFlow.ITEM_FIRST || vip
    val tight = busy && banner
    Center {
        CupArt(d.art * (if (tight) 0.5f else if (busy) 0.72f else 1f), fill = 1f, steam = true)
        Spacer(Modifier.height(if (busy) 4.dp else d.gap))
        Title(c.freshTitle, Crema, if (tight) d.title * 0.8f else d.title)
        Spacer(Modifier.height(4.dp))
        if (flow == PurchaseFlow.ITEM_FIRST) {
            Line(c.chooseDrink, Cream)
            if (vip) { Spacer(Modifier.height(d.gap)); MemberChip(c.memberWelcome) }
        } else {
            // With the member banner below there's no room for a second line: the buttons say it.
            val line = when {
                flow == PurchaseFlow.BOTH -> c.startOrChoose(s.startButton)
                card -> c.tapStart
                else -> c.showMemberCard.lowercase().replaceFirstChar { it.uppercase() }
            }
            if (!tight) Line(line)
            Spacer(Modifier.height(if (tight) 8.dp else d.gap))
            PayRow(s.startButton, c, card, vip, onStart, onVip)
        }
    }
}

@Composable
private fun Session(s: VendStrings, c: CoffeeStrings, limit: String, vipBalance: String?, deadline: Long, onCancel: () -> Unit) {
    val d = LocalC.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(deadline) { while (now < deadline) { delay(250); now = System.currentTimeMillis() } }
    val leftMs = (deadline - now).coerceAtLeast(0)
    val frac = (leftMs.toFloat() / VendingViewModel.SESSION_MS).coerceIn(0f, 1f)
    val left = ((leftMs + 999) / 1000).toInt()
    Center {
        Box(Modifier.size(d.art), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val st = 6.dp.toPx()
                val tl = Offset(st / 2, st / 2)
                val sz = Size(size.width - st, size.height - st)
                drawArc(Roast, 0f, 360f, false, tl, sz, style = Stroke(st))
                drawArc(if (left > 10) Crema else Color(0xFFE57373), -90f, 360f * frac, false, tl, sz, style = Stroke(st, cap = StrokeCap.Round))
            }
            CupArt(d.art * 0.62f, fill = 1f, steam = true)
        }
        Spacer(Modifier.height(d.gap))
        Title(c.sayChoose.trimEnd('.').uppercase(), Crema, d.body * 1.25f)
        Spacer(Modifier.height(4.dp))
        Line(s.secondsLeft(left) + "  ·  " + (vipBalance?.let(s.balance) ?: s.holdNote(limit)))
        Spacer(Modifier.height(d.gap))
        Ghost(s.cancel, onCancel)
    }
}

// ---------------------------------------------------------------- pieces

@Composable
private fun Center(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center, content = content)

@Composable
private fun Title(text: String, color: Color = Cream, size: TextUnit = LocalC.current.title) =
    Text(text, color = color, fontSize = size, fontWeight = FontWeight.Black, letterSpacing = Spaced,
        textAlign = TextAlign.Center, lineHeight = size * 1.12f)

@Composable
private fun Line(text: String, color: Color = Muted) {
    val d = LocalC.current
    Text(text, color = color, fontSize = d.body, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = d.body * 1.2f)
}

/** Card (crema, filled) and member card (gold-edged, with the card drawn) side by side, or the one the store takes. */
@Composable
private fun PayRow(cardText: String, c: CoffeeStrings, card: Boolean, vip: Boolean, onCard: () -> Unit, onVip: () -> Unit) {
    val d = LocalC.current
    val shape = RoundedCornerShape(18.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (card) Box(
            Modifier.weight(1f).height(d.button).clip(shape)
                .background(Brush.verticalGradient(listOf(Crema, CremaDeep))).clickable(onClick = onCard),
            contentAlignment = Alignment.Center,
        ) { Text(cardText, color = Espresso, fontSize = d.buttonText, fontWeight = FontWeight.Black, letterSpacing = Spaced, maxLines = 1) }
        if (vip) Row(
            Modifier.weight(1f).height(d.button).clip(shape).background(Roast).border(2.dp, Crema, shape).clickable(onClick = onVip),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
        ) {
            MemberCardArt(Modifier.size(width = d.button * 0.46f, height = d.button * 0.30f), shine = false)
            Spacer(Modifier.width(6.dp))
            Text(c.member, color = Crema, fontSize = d.buttonText * 0.72f, fontWeight = FontWeight.Black, maxLines = 1)
        }
    }
}

@Composable
private fun Ghost(text: String, onClick: () -> Unit) {
    val d = LocalC.current
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier.fillMaxWidth().height(d.cancel).clip(shape).border(1.dp, RoastEdge, shape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Cream, fontSize = d.body, fontWeight = FontWeight.Bold, letterSpacing = Spaced) }
}

/** A small gold member card with a line next to it (welcome, balance). */
@Composable
private fun MemberChip(text: String) {
    Row(
        Modifier.clip(RoundedCornerShape(14.dp)).background(Roast).border(1.dp, RoastEdge, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MemberCardArt(Modifier.size(width = 34.dp, height = 22.dp), shine = true)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Crema, fontSize = LocalC.current.body * 0.9f, fontWeight = FontWeight.Bold)
    }
}

/** Buy / top up a member card (Wash's VipActivity), with the store's best bonus. */
@Composable
private fun MemberBanner(text: String, onClick: () -> Unit) {
    val d = LocalC.current
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.fillMaxWidth().height(d.cancel).clip(shape)
            .background(Brush.horizontalGradient(listOf(Color(0xFF3A2614), Roast))).border(1.5.dp, Crema, shape)
            .clickable(onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MemberCardArt(Modifier.size(width = d.cancel * 0.62f, height = d.cancel * 0.4f), shine = true)
        Spacer(Modifier.width(8.dp))
        Text(text, color = Crema, fontSize = d.body, fontWeight = FontWeight.Black, maxLines = 1,
            modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
    }
}

// ---------------------------------------------------------------- drawings

private fun loop(ms: Int) = infiniteRepeatable<Float>(tween(ms, easing = LinearEasing))

/** A coffee bean: an oval with its crease. */
@Composable
private fun Bean(modifier: Modifier) = Canvas(modifier) {
    val w = size.width
    rotate(-30f) {
        drawOval(Crema, Offset(w * 0.18f, 0f), Size(w * 0.64f, w))
        val p = Path().apply {
            moveTo(w * 0.5f, w * 0.08f)
            cubicTo(w * 0.36f, w * 0.38f, w * 0.64f, w * 0.62f, w * 0.5f, w * 0.92f)
        }
        drawPath(p, Espresso, style = Stroke(w * 0.09f, cap = StrokeCap.Round))
    }
}

/**
 * A cup on its saucer: [fill] 0..1 of coffee, [steam] curls rising, [heart] a latte heart on top.
 * The cup is drawn in a square; everything scales with it.
 */
@Composable
private fun CupArt(size: Dp, fill: Float, steam: Boolean, heart: Boolean = false) {
    val t by rememberInfiniteTransition(label = "cup").animateFloat(0f, 1f, loop(2600), label = "t")
    val pop = remember { Animatable(if (heart) 0f else 1f) }
    LaunchedEffect(heart) { if (heart) pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 180f)) }
    Canvas(Modifier.size(size)) { drawCup(fill, if (steam) t else -1f, if (heart) pop.value else 0f) }
}

/** The cup filling while the machine brews: a stream from above, the level rising, a little foam. */
@Composable
private fun BrewingArt(size: Dp) {
    val t by rememberInfiniteTransition(label = "brew").animateFloat(0f, 1f, loop(900), label = "t")
    // Rises fast, then slows -- no drink takes exactly as long as another, so it never quite stops.
    val level = remember { Animatable(0.05f) }
    LaunchedEffect(Unit) { level.animateTo(0.92f, tween(45_000, easing = CubicBezierEasing(0.1f, 0.6f, 0.3f, 1f))) }
    Canvas(Modifier.size(size)) {
        val w = this.size.minDimension
        drawCup(level.value, -1f, 0f, splash = t)
        // The machine's spout and the stream down to the coffee, on top of the cup.
        drawRoundRect(RoastEdge, Offset(w * 0.40f, 0f), Size(w * 0.20f, w * 0.09f), CornerRadius(w * 0.03f))
        val top = w * 0.09f
        val surface = surfaceY(w, level.value)
        drawLine(CoffeeTop, Offset(w * 0.5f, top), Offset(w * 0.5f, surface), strokeWidth = w * 0.035f, cap = StrokeCap.Round)
        // Light running down the stream.
        for (i in 0 until 3) {
            val y = top + (surface - top - w * 0.03f) * ((t + i / 3f) % 1f)
            drawLine(Foam.copy(alpha = 0.7f), Offset(w * 0.5f, y), Offset(w * 0.5f, y + w * 0.03f), strokeWidth = w * 0.014f, cap = StrokeCap.Round)
        }
    }
}

/**
 * The coffee's surface centre, seen through the brim, for a [fill] (0 = empty, 1 = full) in a cup of width [w]:
 * the emptier the cup, the deeper (lower) and smaller it looks.
 */
private fun surfaceY(w: Float, fill: Float) = w * (0.40f + (1f - fill.coerceIn(0f, 1f)) * 0.04f)

private fun DrawScope.drawCup(fill: Float, steamT: Float, heart: Float, splash: Float = -1f) {
    val w = size.minDimension
    val cx = w * 0.5f
    // Saucer.
    drawOval(Color.Black.copy(alpha = 0.35f), Offset(w * 0.10f, w * 0.86f), Size(w * 0.80f, w * 0.10f))
    drawOval(Brush.verticalGradient(listOf(Cream, Color(0xFFD9C6AE))), Offset(w * 0.12f, w * 0.82f), Size(w * 0.76f, w * 0.11f))
    // Handle.
    drawArc(Cream, -70f, 140f, false, Offset(w * 0.66f, w * 0.48f), Size(w * 0.20f, w * 0.22f), style = Stroke(w * 0.045f, cap = StrokeCap.Round))
    // Body: wider at the brim, rounded at the bottom.
    val body = Path().apply {
        moveTo(w * 0.22f, w * 0.40f)
        lineTo(w * 0.78f, w * 0.40f)
        lineTo(w * 0.72f, w * 0.76f)
        quadraticBezierTo(w * 0.70f, w * 0.86f, w * 0.60f, w * 0.86f)
        lineTo(w * 0.40f, w * 0.86f)
        quadraticBezierTo(w * 0.30f, w * 0.86f, w * 0.28f, w * 0.76f)
        close()
    }
    drawPath(body, Brush.horizontalGradient(listOf(Color(0xFFFFFAF2), Cream, Color(0xFFD8C3A8)), startX = w * 0.22f, endX = w * 0.78f))
    // Inside, seen through the brim: the coffee at its level.
    val brim = Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset(w * 0.22f, w * 0.33f), Size(w * 0.56f, w * 0.14f))) }
    // The empty cup's inside: ceramic in shade.
    drawPath(brim, Brush.verticalGradient(listOf(Color(0xFFB9A288), Color(0xFFDCCAB2)), startY = w * 0.33f, endY = w * 0.47f))
    if (fill > 0.02f) {
        val f = fill.coerceIn(0f, 1f)
        val k = 0.5f + 0.5f * f
        val cy = surfaceY(w, f)
        val ow = w * 0.56f * k
        val oh = w * 0.14f * k
        clipPath(brim) {
            drawOval(Brush.radialGradient(listOf(CoffeeTop, CoffeeBody), center = Offset(cx, cy), radius = ow * 0.5f),
                Offset(cx - ow / 2, cy - oh / 2), Size(ow, oh))
            if (splash >= 0f) {
                // Rings where the stream lands.
                for (i in 0 until 2) {
                    val ph = (splash + i * 0.5f) % 1f
                    val r = ow * (0.06f + 0.30f * ph)
                    drawOval(Foam.copy(alpha = 0.6f * (1f - ph)), Offset(cx - r, cy - r * 0.3f), Size(r * 2, r * 0.6f), style = Stroke(w * 0.008f))
                }
            }
            if (heart > 0f) drawHeart(cx, cy - w * 0.01f, w * 0.13f * heart)
        }
    }
    // Brim rim.
    drawOval(Color(0xFFFFFAF2), Offset(w * 0.22f, w * 0.33f), Size(w * 0.56f, w * 0.14f), style = Stroke(w * 0.022f))
    // Steam: three soft curls rising and fading, out of step.
    if (steamT >= 0f) {
        for (i in 0 until 3) {
            val p = (steamT + i / 3f) % 1f
            val x0 = w * (0.38f + i * 0.12f)
            val a = (if (p < 0.2f) p / 0.2f else 1f - (p - 0.2f) / 0.8f) * 0.55f
            val curl = Path()
            val y0 = w * (0.32f - 0.10f * p)
            for (k in 0..20) {
                val f = k / 20f
                val y = y0 - f * w * 0.22f
                val x = x0 + sin((f * 2.2f + p * 2f + i) * PI.toFloat()) * w * 0.035f
                if (k == 0) curl.moveTo(x, y) else curl.lineTo(x, y)
            }
            drawPath(curl, Color.White.copy(alpha = a), style = Stroke(w * 0.022f, cap = StrokeCap.Round))
        }
    }
}

/** A latte-art heart lying on the coffee (squashed by perspective). */
private fun DrawScope.drawHeart(cx: Float, cy: Float, r: Float) {
    if (r <= 0f) return
    // Seen from the side the cup's surface is a flat oval: the heart is squashed to match (point toward the viewer).
    val k = 0.42f
    fun y(v: Float) = cy + v * r * k
    val h = Path().apply {
        moveTo(cx, y(0.95f))
        cubicTo(cx - r * 1.25f, y(0.25f), cx - r * 0.85f, y(-1.05f), cx, y(-0.45f))
        cubicTo(cx + r * 0.85f, y(-1.05f), cx + r * 1.25f, y(0.25f), cx, y(0.95f))
        close()
    }
    drawPath(h, Color(0xFFF4E4CC))
    drawPath(h, Foam, style = Stroke(r * 0.06f))
    // The pull-through line of a poured heart.
    drawLine(CoffeeTop.copy(alpha = 0.55f), Offset(cx, y(-0.6f)), Offset(cx, y(1.05f)), strokeWidth = r * 0.07f, cap = StrokeCap.Round)
}

/** The member card: gold, a bean and a chip, with a light sweeping across it when [shine]. */
@Composable
private fun MemberCardArt(modifier: Modifier, shine: Boolean) {
    val t = if (shine) rememberInfiniteTransition(label = "shine").animateFloat(0f, 1f, loop(2800), label = "t").value else -1f
    Canvas(modifier) { drawMemberCard(t) }
}

private fun DrawScope.drawMemberCard(shineT: Float, at: Offset = Offset.Zero, sz: Size = size) {
    val r = CornerRadius(sz.height * 0.14f)
    drawRoundRect(Brush.linearGradient(CardGold, start = at, end = Offset(at.x + sz.width, at.y + sz.height)), at, sz, r)
    // Chip and a bean mark.
    drawRoundRect(Color(0xFF7A4E18).copy(alpha = 0.55f), Offset(at.x + sz.width * 0.12f, at.y + sz.height * 0.34f),
        Size(sz.width * 0.16f, sz.height * 0.28f), CornerRadius(sz.height * 0.05f))
    drawOval(Espresso.copy(alpha = 0.75f), Offset(at.x + sz.width * 0.66f, at.y + sz.height * 0.22f), Size(sz.width * 0.18f, sz.height * 0.44f))
    drawLine(Color(0xFFF3CF7A), Offset(at.x + sz.width * 0.75f, at.y + sz.height * 0.26f), Offset(at.x + sz.width * 0.75f, at.y + sz.height * 0.62f),
        strokeWidth = sz.height * 0.05f, cap = StrokeCap.Round)
    drawRoundRect(Color(0xFF5C3A12).copy(alpha = 0.35f), Offset(at.x + sz.width * 0.12f, at.y + sz.height * 0.76f),
        Size(sz.width * 0.45f, sz.height * 0.07f), CornerRadius(sz.height * 0.03f))
    if (shineT >= 0f) {
        val x = at.x - sz.width * 0.4f + (sz.width * 1.8f) * shineT
        clipPath(Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(at.x, at.y, at.x + sz.width, at.y + sz.height, r)) }) {
            drawLine(Color.White.copy(alpha = 0.45f), Offset(x, at.y + sz.height * 1.2f), Offset(x + sz.width * 0.25f, at.y - sz.height * 0.2f),
                strokeWidth = sz.width * 0.12f)
        }
    }
}

/** The member card held up to the scanner: it bobs toward the window while a scan line sweeps. */
@Composable
private fun MemberScanArt(size: Dp) {
    val t by rememberInfiniteTransition(label = "scan").animateFloat(0f, 1f, loop(2000), label = "t")
    Canvas(Modifier.size(size)) {
        val w = this.size.minDimension
        // The scanner window: corner brackets.
        val l = w * 0.16f; val b = w * 0.10f; val st = w * 0.03f
        val box = androidx.compose.ui.geometry.Rect(Offset(w * 0.14f, w * 0.18f), Size(w * 0.72f, w * 0.64f))
        listOf(box.topLeft to (1f to 1f), Offset(box.right, box.top) to (-1f to 1f),
            Offset(box.left, box.bottom) to (1f to -1f), Offset(box.right, box.bottom) to (-1f to -1f)).forEach { (p, dir) ->
            drawLine(Crema, p, Offset(p.x + l * dir.first, p.y), strokeWidth = st, cap = StrokeCap.Round)
            drawLine(Crema, p, Offset(p.x, p.y + l * dir.second), strokeWidth = st, cap = StrokeCap.Round)
        }
        // The card, drifting in and out a little.
        val bob = sin(t * 2f * PI.toFloat()) * w * 0.03f
        val cw = w * 0.56f; val ch = cw * 0.63f
        drawMemberCard((t * 1.4f) % 1f, Offset(w * 0.5f - cw / 2, w * 0.5f - ch / 2 + bob), Size(cw, ch))
        // Scan line.
        val y = box.top + b + (box.height - 2 * b) * (if (t < 0.5f) t * 2 else 2 - t * 2)
        drawLine(Ok.copy(alpha = 0.85f), Offset(box.left + b * 0.4f, y), Offset(box.right - b * 0.4f, y), strokeWidth = w * 0.012f, cap = StrokeCap.Round)
    }
}
