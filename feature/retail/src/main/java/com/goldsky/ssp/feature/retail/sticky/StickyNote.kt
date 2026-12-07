package com.goldsky.ssp.feature.retail.sticky

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.random.Random

/**
 * Orders as paper sticky notes (owner 2026-12-05): a colour per kind of order, pins / tape / stamps as marks,
 * stuck by hand -- each note a little crooked and off, its own way every time it is slapped on.
 *
 * What makes it read as paper (none of it needs Android 12's blur, so the Lenovo tablets get all of it):
 *  - paper: classic sticky-note colours, a faint fibre texture, the darker glue band at the top, light from above;
 *  - lift: only the top is glued, so the shadow gathers under the two bottom corners (drawn as soft ellipses --
 *    elevation shadows can't take that shape below Android 11);
 *  - hand: a small tilt and offset per note (from its id, so a refresh never makes it jump), and a slap-on with a
 *    random start (height, side, spin) for a new one, landing with a little bounce;
 *  - ink: dark grey, the order code in a marker hand.
 */
object Sticky {
    // Classic paper colours.
    val Lemon = Color(0xFFFFF27A)
    val Peach = Color(0xFFFFCB8E)
    val Sky = Color(0xFFAEDCFF)
    val Lavender = Color(0xFFD9C8FF)
    val Mint = Color(0xFFBDF2CB)
    val Rose = Color(0xFFFFC2D1)
    val Ash = Color(0xFFE7E5E0)
    /** Boards: the light desk, and cork (the kitchen's ticket board). */
    val Desk = Color(0xFFEFEAE0)
    val Cork = Color(0xFFB88A5C)

    val Ink = Color(0xFF2B2B2B)
    val InkSoft = Color(0xFF5B5B57)
    val StampRed = Color(0xFFC62828)
    /** Marker inks for the buttons drawn on a note (same hues as the pins, darker, as ink on paper). */
    val InkBlue = Color(0xFF1C5DA8)
    val InkGreen = Color(0xFF2B7A34)
    val InkPurple = Color(0xFF6B3FA0)
    /** Marker-hand order codes ("A12"): the system's cursive face, no font to ship. */
    val Hand = FontFamily.Cursive

    // Pin heads.
    val PinRed = Color(0xFFE53935)
    val PinBlue = Color(0xFF1E88E5)
    val PinGreen = Color(0xFF43A047)
    val PinPurple = Color(0xFF8E24AA)

    /** Where a note rests: degrees, and dp off its place. */
    data class Lay(val rotation: Float, val dx: Float, val dy: Float)

    /** A note's own resting lay, from its id: up to ±2.4°, ±7 dp across, ±3 dp down -- the same every time. */
    fun lay(seed: String): Lay {
        val r = Random(seed.hashCode())
        return Lay(r.nextFloat() * 4.8f - 2.4f, r.nextFloat() * 14f - 7f, r.nextFloat() * 6f - 3f)
    }

    /** Where a slap starts from (added to the lay, gone on landing): above, from one side, spun, a bit big. Random each time. */
    data class Slap(val rotation: Float, val dx: Float, val dy: Float, val scale: Float)

    fun slapStart(r: Random = Random.Default): Slap {
        val side = if (r.nextBoolean()) 1f else -1f
        return Slap(
            rotation = side * (4f + r.nextFloat() * 9f),
            dx = side * (12f + r.nextFloat() * 34f),
            dy = -(18f + r.nextFloat() * 36f),
            scale = 1.10f + r.nextFloat() * 0.12f
        )
    }

    /** History piles: a smaller lay so a column of note tops stays tidy enough to read. */
    fun pileLay(seed: String): Lay = lay(seed).let { Lay(it.rotation * 0.45f, it.dx * 0.4f, 0f) }
}

/** The paper's fibres: a small tile of faint grey specks, made once and repeated. */
private val fibre: ShaderBrush by lazy {
    val n = 96
    val r = Random(7)
    val px = IntArray(n * n) {
        val a = (r.nextFloat() * r.nextFloat() * 34).toInt()          // mostly faint, a few darker specks
        val g = if (r.nextBoolean()) 0 else 255
        (a shl 24) or (g shl 16) or (g shl 8) or g
    }
    val bmp = android.graphics.Bitmap.createBitmap(px, n, n, android.graphics.Bitmap.Config.ARGB_8888)
    ShaderBrush(ImageShader(bmp.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

/** The note's outline: square, the bottom right cut off when its corner is folded up. */
private class PaperShape(private val curl: Dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density): Outline {
        val c = with(density) { curl.toPx() }
        val r = with(density) { 2.dp.toPx() }
        if (c <= 0f) return Outline.Rounded(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, androidx.compose.ui.geometry.CornerRadius(r)))
        val p = Path().apply {
            moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width, size.height - c)
            lineTo(size.width - c, size.height); lineTo(0f, size.height); close()
        }
        return Outline.Generic(p)
    }
}

/** The shadow of a note glued at the top: soft under the two lifted bottom corners, faint elsewhere. */
private fun DrawScope.liftShadow(height: Float, strength: Float) {
    val w = size.width; val h = size.height
    val a = 0.20f * strength
    // A faint shadow all round, then the two corner shadows, pushed out and down.
    drawRect(Color.Black.copy(alpha = 0.05f * strength), topLeft = Offset(1f, 2f + height * 0.2f), size = Size(w - 2f, h))
    // Corner shadows are a corner's size, not the note's: a wide strip keeps them under its corners.
    val r = minOf(w * 0.34f, 110.dp.toPx())
    val inset = minOf(w * 0.16f, r * 0.47f)
    listOf(inset to -5f, (w - inset) to 5f).forEach { (cx, deg) ->
        val c = Offset(cx, h - 6f + height)
        withTransform({ rotate(deg, c); scale(1f, 0.22f, c) }) {
            drawCircle(Brush.radialGradient(listOf(Color.Black.copy(alpha = a), Color.Transparent), c, r), r, c)
        }
    }
}

/**
 * One sticky note. [seed] fixes its lay (the order id); [slap] = it just arrived: it is slapped on from a
 * random start. [lifted] = picked up (a pile's open one): straight, raised, a deeper shadow.
 * Marks: a [pin] head colour, [tape] across the top with a few words (e.g. a scheduled time), a folded
 * corner ([curl]). [compactLay] = the tidier lay of a pile.
 */
@Composable
fun StickyNote(
    paper: Color,
    seed: String,
    modifier: Modifier = Modifier,
    pin: Color? = null,
    tape: String? = null,
    curl: Boolean = false,
    slap: Boolean = false,
    lifted: Boolean = false,
    compactLay: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val lay = remember(seed, compactLay) { if (compactLay) Sticky.pileLay(seed) else Sticky.lay(seed) }
    val start = remember { Sticky.slapStart() }
    // 0 = in the air at the slap's start, 1 = stuck. The spring overshoots a little: the paper squashes as it lands.
    val stuck = remember { Animatable(if (slap) 0f else 1f) }
    LaunchedEffect(seed) { if (stuck.value < 1f) stuck.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 320f)) }
    val lift by animateFloatAsState(if (lifted) 1f else 0f, spring(dampingRatio = 0.7f, stiffness = 300f), label = "lift")
    val curlDp = if (curl) 18.dp else 0.dp
    val shape = remember(curlDp) { PaperShape(curlDp) }

    Box(
        modifier
            .padding(horizontal = 6.dp, vertical = 6.dp)            // room for the shadow and the crooked lay
            .zIndex(if (lifted) 1f else 0f)
            .graphicsLayer {
                val air = 1f - stuck.value                          // < 0 while overshooting
                val rest = 1f - lift
                rotationZ = lay.rotation * rest + start.rotation * air
                translationX = (lay.dx * rest + start.dx * air).dp.toPx()
                translationY = (lay.dy * rest + start.dy * air - 3f * lift).dp.toPx()
                val s = 1f + (start.scale - 1f) * air + 0.02f * lift
                scaleX = s; scaleY = s
                transformOrigin = TransformOrigin(0.5f, 0f)          // glued at the top
            }
            .drawBehind {
                val air = (1f - stuck.value).coerceAtLeast(0f)
                liftShadow(height = (2f + 14f * air + 8f * lift).dp.toPx(), strength = 1f - 0.45f * air + 0.5f * lift)
            }
    ) {
        Column(
            Modifier.fillMaxWidth().clip(shape)
                .background(paper)
                // The glue band at the top, then light from above fading to a touch of shade at the foot.
                .background(Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.06f), 0.11f to Color.Black.copy(alpha = 0.06f), 0.115f to Color.White.copy(alpha = 0.10f),
                    0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.05f)))
                .background(fibre)
                .drawWithContent {
                    drawContent()
                    if (curl) {
                        val c = curlDp.toPx(); val w = size.width; val h = size.height
                        // The folded-up corner: the paper's paler back, and the fold's own little shadow.
                        val fold = Path().apply { moveTo(w - c, h); lineTo(w, h - c); lineTo(w - c, h - c); close() }
                        drawPath(fold, Brush.linearGradient(listOf(lerp(paper, Color.White, 0.55f), lerp(paper, Color.Black, 0.08f)), Offset(w - c, h - c), Offset(w - c * 0.4f, h - c * 0.4f)))
                        drawLine(Color.Black.copy(alpha = 0.16f), Offset(w - c, h), Offset(w, h - c), 1.5f)
                    }
                }
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .animateContentSize(spring(dampingRatio = 0.8f, stiffness = 380f))
                .padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 12.dp),
            content = content
        )
        pin?.let { Pin(it, Modifier.align(Alignment.TopCenter).offset(y = (-7).dp)) }
        tape?.let { Tape(it, seed, Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-10).dp)) }
    }
}

/** A push pin's head, lit from the top left, with its small shadow on the paper. */
@Composable
fun Pin(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier.size(size)) {
        val r = this.size.minDimension / 2f
        drawCircle(Color.Black.copy(alpha = 0.22f), r * 0.9f, Offset(center.x + r * 0.35f, center.y + r * 0.45f))
        drawCircle(Brush.radialGradient(listOf(lerp(color, Color.White, 0.55f), color, lerp(color, Color.Black, 0.35f)),
            Offset(center.x - r * 0.35f, center.y - r * 0.4f), r * 1.5f), r * 0.82f, center)
        drawCircle(Color.White.copy(alpha = 0.75f), r * 0.18f, Offset(center.x - r * 0.32f, center.y - r * 0.34f))
    }
}

/** Washi tape across a corner, see-through, with a few hand-written words. */
@Composable
fun Tape(text: String, seed: String, modifier: Modifier = Modifier) {
    val tilt = remember(seed) { 8f + abs(seed.hashCode() % 6) }
    Box(
        modifier.graphicsLayer { rotationZ = tilt }
            .background(Color(0xB3FFFFFF))
            .background(Brush.horizontalGradient(listOf(Color(0x14000000), Color.Transparent, Color(0x14000000))))
            .padding(horizontal = 12.dp, vertical = 3.dp)
    ) {
        Text(text, color = Sticky.Ink, fontFamily = Sticky.Hand, fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1)
    }
}

/** A rubber stamp, a little crooked and not quite fully inked. */
@Composable
fun Stamp(text: String, color: Color = Sticky.StampRed, modifier: Modifier = Modifier, tilt: Float = -8f) {
    Box(
        modifier.graphicsLayer { rotationZ = tilt; alpha = 0.78f }
            .border(2.dp, color, RoundedCornerShape(5.dp))
            .padding(horizontal = 8.dp, vertical = 1.dp)
    ) {
        Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Black, letterSpacing = 1.5.sp, maxLines = 1)
    }
}

/**
 * A pile of notes, like the day's finished orders: each one shows only its top strip ([header]), overlapping
 * the one above; tapping a strip lifts that note out and opens it ([body]); tapping again puts it back.
 */
@Composable
fun <T> NotePile(
    items: List<T>,
    key: (T) -> String,
    paper: (T) -> Color,
    modifier: Modifier = Modifier,
    mark: @Composable BoxScope.(T) -> Unit = {},
    header: @Composable ColumnScope.(T, Boolean) -> Unit,
    body: @Composable ColumnScope.(T) -> Unit
) {
    var open by remember { mutableStateOf<String?>(null) }
    androidx.compose.foundation.lazy.LazyColumn(modifier, contentPadding = PaddingValues(top = 10.dp, bottom = 24.dp)) {
        notePile(items, key, paper, open, { id -> open = if (open == id) null else id }, mark, header, body)
    }
}

/** [NotePile] as part of a longer list (several piles, with their own headings): [open] is the opened note's key. */
fun <T> androidx.compose.foundation.lazy.LazyListScope.notePile(
    items: List<T>,
    key: (T) -> String,
    paper: (T) -> Color,
    open: String?,
    onToggle: (String) -> Unit,
    mark: @Composable BoxScope.(T) -> Unit = {},
    header: @Composable ColumnScope.(T, Boolean) -> Unit,
    body: @Composable ColumnScope.(T) -> Unit
) {
    items(items.size, key = { key(items[it]) }) { i ->
        val item = items[i]
        val id = key(item)
        val isOpen = open == id
        // Closed, the next note covers this one's foot; open, nothing covers it.
        Box(Modifier.overlapNext(if (isOpen) 0.dp else 14.dp).padding(bottom = if (isOpen) 10.dp else 0.dp)) {
            StickyNote(paper(item), id, lifted = isOpen, compactLay = true, onClick = { onToggle(id) }) {
                header(item, isOpen)
                if (isOpen) {
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Sticky.Ink.copy(alpha = 0.15f)))
                    Spacer(Modifier.height(8.dp))
                    body(item)
                }
            }
            // The stamp stays on the paper when the note is lifted.
            Box(Modifier.matchParentSize().zIndex(2f)) { mark(item) }
        }
    }
}

/** Takes [d] off the bottom of what this lays out, so the next item overlaps it by that much. */
private fun Modifier.overlapNext(d: Dp): Modifier = this.layout { m, c ->
    val p = m.measure(c)
    val cut = d.roundToPx().coerceIn(0, p.height)
    layout(p.width, p.height - cut) { p.place(0, 0) }
}

/** The board the notes are stuck to: a light desk with a faint grain. */
fun Modifier.noteBoard(shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(16.dp), color: Color = Sticky.Desk): Modifier =
    this.clip(shape).background(color).background(fibre)
        .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.18f), Color.Transparent, Color.Black.copy(alpha = 0.04f))))

/**
 * Time left, as a pen circle drawn round it (2026-12-06, after the 胖达 reference's "还剩 7 分" ring): the faint
 * circle is the whole time allowed, the inked arc what is left of it. [minutesLeft] < 0 = over: the circle goes
 * red and full, "+3'" inside. [label] is the small word over the number ("left" / "over").
 */
@Composable
fun CountdownRing(minutesLeft: Int, fraction: Float, ink: Color, label: String, modifier: Modifier = Modifier, size: Dp = 52.dp) {
    val over = minutesLeft < 0
    val left = fraction.coerceIn(0f, 1f)
    val ringDp = size
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val stroke = ringDp.toPx() * 0.075f
            val inset = stroke / 2 + 1f
            val arcSize = Size(this.size.width - inset * 2, this.size.height - inset * 2)
            // The whole time, in pencil; then what is left, in pen, from the top, clockwise.
            drawArc(ink.copy(alpha = 0.18f), 0f, 360f, false, Offset(inset, inset), arcSize,
                style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
            drawArc(ink, -90f, if (over) 360f else 360f * left, false, Offset(inset, inset), arcSize,
                style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = ink, fontSize = (size.value * 0.17f).sp, fontWeight = FontWeight.Bold, lineHeight = (size.value * 0.19f).sp)
            Text(if (over) "+${minOf(-minutesLeft, 99)}'" else "${minOf(minutesLeft, 99)}'", color = ink, fontSize = (size.value * 0.34f).sp,
                fontWeight = FontWeight.Bold, fontFamily = Sticky.Hand, lineHeight = (size.value * 0.36f).sp)
        }
    }
}

/** Minutes left until [deadlineMs] and the share of [totalMs] still left, for [CountdownRing]. */
fun countdown(nowMs: Long, deadlineMs: Long, totalMs: Long): Pair<Int, Float> {
    val leftMs = deadlineMs - nowMs
    // Round up while there is time (59 s left = 1'), down once over (61 s over = +1').
    val min = if (leftMs >= 0) ((leftMs + 59_999) / 60_000).toInt() else -((-leftMs) / 60_000).toInt().coerceAtLeast(1)
    val frac = if (totalMs <= 0) 0f else (leftMs.toFloat() / totalMs).coerceIn(0f, 1f)
    return min to frac
}

/** "Regular · order 14" / "New customer": written in marker on a strip, so staff know a regular at a glance. */
@Composable
fun RegularMark(orders: Int, regularText: String, newText: String, modifier: Modifier = Modifier) {
    val regular = orders > 1
    val ink = if (regular) Color(0xFF8A5A00) else Color(0xFF2E7D32)
    Box(modifier.clip(RoundedCornerShape(4.dp)).background(ink.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
        Text(if (regular) regularText else newText, color = ink, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}

/** How a button is drawn on the paper. */
enum class NoteButtonKind {
    /** The main action: a box sketched in pen and scribbled in with a marker. */
    Marker,
    /** A second action: only the pen box round the words. */
    Pen,
    /** A small action: the words underlined by hand. */
    Link
}

/**
 * A button drawn on a note (owner 2026-12-06: Material buttons looked pasted onto the paper; a filled block then
 * read as a rubber strip): sketched the way a person draws a box -- four separate strokes, each a little bowed,
 * running past the corners, gone over twice, never quite closed -- and for the main action scribbled in with a
 * marker (zig-zag strokes that don't reach the edges). Words in ink, in the hand face. Everything fixed by [seed],
 * so it never wobbles between refreshes. Pressed, the scribble darkens and it sinks a little. 42 dp tall (owner: smaller).
 */
@Composable
fun NoteButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    ink: Color = Sticky.Ink,
    kind: NoteButtonKind = NoteButtonKind.Marker,
    enabled: Boolean = true,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    fontSize: androidx.compose.ui.unit.TextUnit = 16.sp,
    seed: String = text
) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val sink by animateFloatAsState(if (pressed) 0.96f else 1f, label = "sink")
    val r = remember(seed) { Random(seed.hashCode()).let { g -> FloatArray(48) { g.nextFloat() } } }
    val tilt = (r[47] - 0.5f) * 1.6f
    Box(
        modifier
            .heightIn(min = if (kind == NoteButtonKind.Link) 34.dp else 42.dp)
            .graphicsLayer { scaleX = sink; scaleY = sink; rotationZ = tilt; alpha = if (enabled) 1f else 0.38f }
            .drawBehind {
                val u = 1.dp.toPx()
                val pen = androidx.compose.ui.graphics.drawscope.Stroke(u * 2.2f, cap = StrokeCap.Round)
                val pen2 = androidx.compose.ui.graphics.drawscope.Stroke(u * 1.3f, cap = StrokeCap.Round)
                when (kind) {
                    NoteButtonKind.Marker -> {
                        scribble(r, u, ink.copy(alpha = if (pressed) 0.34f else 0.17f))
                        drawPath(sketchBox(size, r, 0, u), ink.copy(alpha = 0.9f), style = pen)
                        drawPath(sketchBox(size, r, 16, u), ink.copy(alpha = 0.45f), style = pen2)
                    }
                    NoteButtonKind.Pen -> {
                        if (pressed) scribble(r, u, ink.copy(alpha = 0.18f))
                        drawPath(sketchBox(size, r, 0, u), ink.copy(alpha = 0.85f), style = pen)
                        drawPath(sketchBox(size, r, 16, u), ink.copy(alpha = 0.35f), style = pen2)
                    }
                    NoteButtonKind.Link -> {
                        val y = size.height - u * 9f
                        val line = Path().apply {
                            moveTo(u * 8f, y + (r[0] - 0.5f) * u * 2f)
                            quadraticBezierTo(size.width / 2, y + (r[1] - 0.5f) * u * 5f, size.width - u * (6f + r[2] * 6f), y + (r[3] - 0.5f) * u * 3f)
                        }
                        drawPath(line, ink.copy(alpha = if (pressed) 1f else 0.75f), style = pen2)
                    }
                }
            }
            .clickable(interaction, indication = null, enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = if (kind == NoteButtonKind.Link) 8.dp else 14.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                androidx.compose.material3.Icon(icon, null, tint = ink, modifier = Modifier.size((fontSize.value + 4).dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, color = ink, fontFamily = Sticky.Hand, fontSize = fontSize * 1.12f, fontWeight = FontWeight.Bold, maxLines = 1,
                softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/**
 * A box drawn by hand inside [s]: four strokes, each from a little before one corner to a little past the next,
 * slightly bowed; the first starts a bit late and the last stops a bit short, so it doesn't quite close.
 * [o] picks which 16 of [r]'s numbers to use (the second pass uses others, so the two lines don't coincide).
 */
private fun sketchBox(s: Size, r: FloatArray, o: Int, u: Float): Path {
    fun j(i: Int, k: Float) = (r[o + i] - 0.5f) * u * k
    val l = u * 4f; val t = u * 4f; val rt = s.width - u * 4f; val b = s.height - u * 4f
    val over = u * 5f
    val c = arrayOf(Offset(l + j(0, 4f), t + j(1, 4f)), Offset(rt + j(2, 4f), t + j(3, 4f)),
                    Offset(rt + j(4, 4f), b + j(5, 4f)), Offset(l + j(6, 4f), b + j(7, 4f)))
    return Path().apply {
        for (e in 0 until 4) {
            val a = c[e]; val z = c[(e + 1) % 4]
            val dx = z.x - a.x; val dy = z.y - a.y
            val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
            val ux = dx / len; val uy = dy / len
            val before = if (e == 0) -u * (2f + r[o + 8] * 6f) else over * (0.3f + r[o + 8 + e])
            val after = if (e == 3) -u * (1f + r[o + 12] * 5f) else over * (0.3f + r[o + 12 + (e % 3)])
            val sx = a.x - ux * before; val sy = a.y - uy * before
            val ex = z.x + ux * after; val ey = z.y + uy * after
            val bow = (r[o + 4 + e] - 0.5f) * u * 5f
            moveTo(sx, sy)
            quadraticBezierTo((sx + ex) / 2 - uy * bow, (sy + ey) / 2 + ux * bow, ex, ey)
        }
    }
}

/** Marker scribble: one zig-zag stroke across the box, a little uneven, not reaching the edges. */
private fun DrawScope.scribble(r: FloatArray, u: Float, color: Color) {
    val l = u * 10f; val rt = size.width - u * 10f; val t = u * 11f; val b = size.height - u * 11f
    if (rt <= l || b <= t) return
    val step = u * 6f
    val path = Path()
    var x = l; var k = 0; var top = true
    path.moveTo(l, b - r[30] * u * 3f)
    while (x < rt) {
        x = minOf(rt, x + step * (0.8f + r[(20 + k) % 46] * 0.5f))
        val y = if (top) t + r[(24 + k) % 46] * u * 4f else b - r[(28 + k) % 46] * u * 4f
        path.lineTo(x, y); top = !top; k++
    }
    drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(u * 3f, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
}
