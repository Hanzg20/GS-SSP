package com.goldsky.ssp.demovmc.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import com.goldsky.ssp.demovmc.Art
import com.goldsky.ssp.demovmc.Product

private fun Color.lighter(f: Float) = lerp(this, Color.White, f)
private fun Color.darker(f: Float) = lerp(this, Color.Black, f)

@Composable
fun ProductArt(p: Product, modifier: Modifier = Modifier, shadow: Boolean = true) {
    val tm = rememberTextMeasurer()
    Canvas(modifier) { drawProduct(p, tm, Rect(Offset.Zero, size), shadow) }
}

/** Draws [p] centred in [box], as large as its shape allows. */
fun DrawScope.drawProduct(p: Product, tm: TextMeasurer, box: Rect, shadow: Boolean = true) {
    val aspect = when (p.art) {
        Art.CAN -> 0.56f
        Art.SLIM_CAN -> 0.40f
        Art.BOTTLE -> 0.36f
        Art.BAG -> 0.78f
        Art.BAR -> 0.42f
        Art.CUP -> 0.86f
    }
    val h = minOf(box.height * 0.9f, box.width * 0.9f / aspect)
    val w = h * aspect
    val r = Rect(Offset(box.center.x - w / 2, box.center.y - h / 2), Size(w, h))
    val c = Color(p.color)
    val a = Color(p.accent)
    if (shadow) {
        drawOval(
            Brush.radialGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent), r.bottomCenter, w * 0.7f),
            topLeft = Offset(r.left - w * 0.15f, r.bottom - h * 0.04f), size = Size(w * 1.3f, h * 0.09f),
        )
    }
    when (p.art) {
        Art.CAN, Art.SLIM_CAN -> drawCan(r, c, a, p.label, tm)
        Art.BOTTLE -> drawBottle(r, c, a, p.label, tm)
        Art.BAG -> drawBag(r, c, a, p.label, tm)
        Art.BAR -> drawBar(r, c, a, p.label, tm)
        Art.CUP -> drawCup(r, c, a, p.label, tm)
    }
}

private fun cylinder(c: Color) = listOf(c.darker(0.45f), c.darker(0.1f), c.lighter(0.35f), c, c.darker(0.2f), c.darker(0.55f))
private val metal = listOf(Color(0xFF6B7280), Color(0xFFD1D5DB), Color(0xFFF9FAFB), Color(0xFF9CA3AF), Color(0xFF4B5563))

private fun DrawScope.label(tm: TextMeasurer, text: String, center: Offset, maxW: Float, size: Float, color: Color, rotate: Float = 0f) {
    var px = size
    var m = tm.measure(AnnotatedString(text), TextStyle(color = color, fontSize = px.toSp(), fontWeight = FontWeight.Black))
    if (m.size.width > maxW) {
        px *= maxW / m.size.width
        m = tm.measure(AnnotatedString(text), TextStyle(color = color, fontSize = px.toSp(), fontWeight = FontWeight.Black))
    }
    rotate(rotate, center) {
        drawText(m, topLeft = Offset(center.x - m.size.width / 2f, center.y - m.size.height / 2f))
    }
}

private fun DrawScope.gloss(r: Rect, at: Float, width: Float, alpha: Float = 0.35f) {
    drawRect(
        Brush.horizontalGradient(
            listOf(Color.White.copy(alpha = 0f), Color.White.copy(alpha = alpha), Color.White.copy(alpha = 0f)),
            startX = r.left + r.width * at, endX = r.left + r.width * (at + width),
        ),
        topLeft = Offset(r.left + r.width * at, r.top), size = Size(r.width * width, r.height),
    )
}

private fun DrawScope.drawCan(r: Rect, c: Color, a: Color, text: String, tm: TextMeasurer) {
    val w = r.width; val h = r.height
    val rimH = h * 0.07f
    // Lid and neck (metal), body, bottom ring.
    drawRoundRect(Brush.horizontalGradient(metal, r.left + w * 0.06f, r.right - w * 0.06f),
        Offset(r.left + w * 0.06f, r.top), Size(w * 0.88f, rimH * 1.6f), CornerRadius(w * 0.1f))
    drawOval(Brush.horizontalGradient(listOf(Color(0xFF9CA3AF), Color(0xFFE5E7EB), Color(0xFF6B7280))),
        Offset(r.left + w * 0.1f, r.top - rimH * 0.25f), Size(w * 0.8f, rimH * 0.9f))
    val body = Rect(r.left, r.top + rimH * 1.2f, r.right, r.bottom - rimH)
    drawRoundRect(Brush.horizontalGradient(cylinder(c), body.left, body.right), body.topLeft, body.size, CornerRadius(w * 0.08f))
    drawRoundRect(Brush.horizontalGradient(metal, r.left + w * 0.04f, r.right - w * 0.04f),
        Offset(r.left + w * 0.04f, r.bottom - rimH * 1.3f), Size(w * 0.92f, rimH * 1.3f), CornerRadius(w * 0.12f))
    // A sweeping accent wave and the brand word.
    val wave = Path().apply {
        moveTo(body.left, body.top + body.height * 0.62f)
        cubicTo(body.left + w * 0.35f, body.top + body.height * 0.48f, body.left + w * 0.65f, body.top + body.height * 0.78f,
            body.right, body.top + body.height * 0.6f)
        lineTo(body.right, body.top + body.height * 0.7f)
        cubicTo(body.left + w * 0.65f, body.top + body.height * 0.88f, body.left + w * 0.35f, body.top + body.height * 0.58f,
            body.left, body.top + body.height * 0.72f)
        close()
    }
    drawPath(wave, a.copy(alpha = 0.9f))
    label(tm, text, Offset(body.center.x, body.top + body.height * 0.36f), w * 0.86f, w * 0.26f, a, rotate = if (w / h < 0.45f) -90f else 0f)
    gloss(body, 0.18f, 0.16f, 0.45f)
    gloss(body, 0.72f, 0.08f, 0.15f)
}

private fun DrawScope.drawBottle(r: Rect, c: Color, a: Color, text: String, tm: TextMeasurer) {
    val w = r.width; val h = r.height
    val capH = h * 0.08f
    val neckW = w * 0.42f
    val shoulder = r.top + h * 0.3f
    val outline = Path().apply {
        moveTo(r.center.x - neckW / 2, r.top + capH)
        lineTo(r.center.x - neckW / 2, r.top + h * 0.15f)
        cubicTo(r.center.x - neckW / 2, r.top + h * 0.22f, r.left, r.top + h * 0.22f, r.left, shoulder)
        lineTo(r.left, r.bottom - w * 0.18f)
        quadraticBezierTo(r.left, r.bottom, r.left + w * 0.2f, r.bottom)
        lineTo(r.right - w * 0.2f, r.bottom)
        quadraticBezierTo(r.right, r.bottom, r.right, r.bottom - w * 0.18f)
        lineTo(r.right, shoulder)
        cubicTo(r.right, r.top + h * 0.22f, r.center.x + neckW / 2, r.top + h * 0.22f, r.center.x + neckW / 2, r.top + h * 0.15f)
        lineTo(r.center.x + neckW / 2, r.top + capH)
        close()
    }
    // Clear plastic with the drink inside.
    drawPath(outline, Brush.horizontalGradient(listOf(c.darker(0.3f).copy(alpha = 0.85f), c.copy(alpha = 0.7f), c.lighter(0.5f).copy(alpha = 0.7f), c.darker(0.35f).copy(alpha = 0.85f)), r.left, r.right))
    clipPath(outline) {
        drawRect(Color.White.copy(alpha = 0.18f), Offset(r.left, r.top), Size(w, h * 0.2f))
        // ribs
        for (i in 0..2) drawLine(Color.White.copy(alpha = 0.18f), Offset(r.left, r.bottom - h * (0.08f + i * 0.04f)), Offset(r.right, r.bottom - h * (0.08f + i * 0.04f)), 1.5f)
    }
    drawPath(outline, Color.White.copy(alpha = 0.45f), style = Stroke(width = w * 0.025f))
    // Cap.
    drawRoundRect(Brush.horizontalGradient(cylinder(a), r.center.x - neckW * 0.6f, r.center.x + neckW * 0.6f),
        Offset(r.center.x - neckW * 0.6f, r.top), Size(neckW * 1.2f, capH * 1.15f), CornerRadius(w * 0.05f))
    for (i in 1..4) {
        val x = r.center.x - neckW * 0.6f + neckW * 1.2f * i / 5f
        drawLine(a.darker(0.35f), Offset(x, r.top + capH * 0.15f), Offset(x, r.top + capH), 1.2f)
    }
    // Label.
    val lab = Rect(r.left, r.top + h * 0.44f, r.right, r.top + h * 0.7f)
    drawRect(Brush.horizontalGradient(listOf(Color(0xFFDDDDDD), Color.White, Color(0xFFF3F3F3), Color(0xFFBDBDBD)), lab.left, lab.right), lab.topLeft, lab.size)
    drawRect(a, Offset(lab.left, lab.bottom - lab.height * 0.16f), Size(lab.width, lab.height * 0.16f))
    label(tm, text, Offset(lab.center.x, lab.center.y - lab.height * 0.08f), lab.width * 0.86f, w * 0.3f, a)
    gloss(r, 0.16f, 0.14f, 0.5f)
}

private fun crimp(path: Path, x0: Float, x1: Float, y: Float, depth: Float, teeth: Int, forward: Boolean) {
    val step = (x1 - x0) / teeth
    for (i in 0 until teeth) {
        val xs = if (forward) x0 + step * i else x1 - step * i
        val xm = if (forward) xs + step / 2 else xs - step / 2
        val xe = if (forward) xs + step else xs - step
        path.lineTo(xm, y + depth)
        path.lineTo(xe, y)
    }
}

private fun DrawScope.drawBag(r: Rect, c: Color, a: Color, text: String, tm: TextMeasurer) {
    val w = r.width; val h = r.height
    val seal = h * 0.08f
    val bag = Path().apply {
        moveTo(r.left + w * 0.04f, r.top)
        crimp(this, r.left + w * 0.04f, r.right - w * 0.04f, r.top, seal * 0.35f, 14, true)
        lineTo(r.right - w * 0.04f, r.top + seal)
        cubicTo(r.right + w * 0.03f, r.top + h * 0.35f, r.right + w * 0.03f, r.bottom - h * 0.35f, r.right - w * 0.04f, r.bottom - seal)
        lineTo(r.right - w * 0.04f, r.bottom)
        crimp(this, r.left + w * 0.04f, r.right - w * 0.04f, r.bottom, -seal * 0.35f, 14, false)
        lineTo(r.left + w * 0.04f, r.bottom - seal)
        cubicTo(r.left - w * 0.03f, r.bottom - h * 0.35f, r.left - w * 0.03f, r.top + h * 0.35f, r.left + w * 0.04f, r.top + seal)
        close()
    }
    drawPath(bag, Brush.verticalGradient(listOf(c.lighter(0.25f), c, c.darker(0.25f)), r.top, r.bottom))
    clipPath(bag) {
        drawRect(Brush.horizontalGradient(cylinder(c).map { it.copy(alpha = 0.45f) }, r.left, r.right), r.topLeft, r.size)
        // seal bands
        drawRect(c.darker(0.25f), Offset(r.left, r.top), Size(w, seal))
        drawRect(c.darker(0.25f), Offset(r.left, r.bottom - seal), Size(w, seal))
        // a diagonal sheen
        val sheen = Path().apply {
            moveTo(r.left + w * 0.1f, r.top); lineTo(r.left + w * 0.32f, r.top)
            lineTo(r.left + w * 0.02f, r.bottom); lineTo(r.left - w * 0.2f, r.bottom); close()
        }
        drawPath(sheen, Color.White.copy(alpha = 0.18f))
    }
    // Badge with the flavour.
    val badge = Rect(Offset(r.center.x - w * 0.36f, r.top + h * 0.36f), Size(w * 0.72f, h * 0.3f))
    drawOval(a, badge.topLeft, badge.size)
    drawOval(Color.White.copy(alpha = 0.6f), badge.topLeft, badge.size, style = Stroke(w * 0.02f))
    label(tm, text, badge.center, badge.width * 0.82f, w * 0.17f, if (a.luminance() < 0.45f) Color.White else c.darker(0.6f))
    // brand mark above the badge
    label(tm, "GOLD·SKY", Offset(r.center.x, r.top + h * 0.22f), w * 0.6f, w * 0.1f, Color.White.copy(alpha = 0.9f))
}

private fun DrawScope.drawBar(r: Rect, c: Color, a: Color, text: String, tm: TextMeasurer) {
    val w = r.width; val h = r.height
    val end = h * 0.07f
    val body = Rect(r.left, r.top + end, r.right, r.bottom - end)
    // crimped wrapper ends
    for (top in listOf(true, false)) {
        val y = if (top) r.top else r.bottom - end
        drawRect(Brush.horizontalGradient(cylinder(c.darker(0.2f)), r.left + w * 0.05f, r.right - w * 0.05f),
            Offset(r.left + w * 0.05f, y), Size(w * 0.9f, end))
        for (i in 1..7) {
            val x = r.left + w * 0.05f + w * 0.9f * i / 8f
            drawLine(Color.Black.copy(alpha = 0.25f), Offset(x, y), Offset(x, y + end), 1.2f)
        }
    }
    drawRoundRect(Brush.horizontalGradient(cylinder(c), body.left, body.right), body.topLeft, body.size, CornerRadius(w * 0.06f))
    clipPath(Path().apply { addRect(body) }) {
        val stripe = Path().apply {
            moveTo(body.left, body.top + body.height * 0.55f); lineTo(body.right, body.top + body.height * 0.4f)
            lineTo(body.right, body.top + body.height * 0.52f); lineTo(body.left, body.top + body.height * 0.67f); close()
        }
        drawPath(stripe, a)
    }
    label(tm, text, Offset(body.center.x, body.top + body.height * 0.22f), body.height * 0.36f, w * 0.3f, Color.White.copy(alpha = 0.92f), rotate = -90f)
    label(tm, "GOLD·SKY", Offset(body.center.x, body.top + body.height * 0.82f), w * 0.8f, w * 0.13f, Color.White.copy(alpha = 0.85f))
    gloss(body, 0.15f, 0.18f, 0.35f)
}

private fun DrawScope.drawCup(r: Rect, c: Color, a: Color, text: String, tm: TextMeasurer) {
    val w = r.width; val h = r.height
    val lidH = h * 0.1f
    val cup = Path().apply {
        moveTo(r.left + w * 0.02f, r.top + lidH)
        lineTo(r.right - w * 0.02f, r.top + lidH)
        lineTo(r.right - w * 0.16f, r.bottom)
        lineTo(r.left + w * 0.16f, r.bottom)
        close()
    }
    drawPath(cup, Brush.horizontalGradient(cylinder(c), r.left, r.right))
    clipPath(cup) {
        drawRect(a, Offset(r.left, r.top + h * 0.52f), Size(w, h * 0.2f))
        drawRect(a.darker(0.3f), Offset(r.left, r.top + h * 0.72f), Size(w, h * 0.03f))
        gloss(r, 0.2f, 0.14f, 0.4f)
    }
    label(tm, text, Offset(r.center.x, r.top + h * 0.62f), w * 0.6f, w * 0.17f, Color.White)
    label(tm, "GOLD·SKY", Offset(r.center.x, r.top + h * 0.33f), w * 0.55f, w * 0.1f, a)
    // Foil lid.
    drawRoundRect(Brush.horizontalGradient(metal, r.left, r.right), r.topLeft, Size(w, lidH * 1.1f), CornerRadius(w * 0.04f))
    drawRoundRect(Brush.horizontalGradient(metal, r.right - w * 0.2f, r.right + w * 0.02f),
        Offset(r.right - w * 0.18f, r.top - lidH * 0.4f), Size(w * 0.2f, lidH * 0.6f), CornerRadius(w * 0.04f))
}

/** For the drop animation: the product drawn at [center], [height] tall, turned by [degrees]. */
fun DrawScope.drawProductAt(p: Product, tm: TextMeasurer, center: Offset, height: Float, degrees: Float = 0f, shadow: Boolean = false) {
    withTransform({ rotate(degrees, center) }) {
        drawProduct(p, tm, Rect(Offset(center.x - height / 2, center.y - height / 2), Size(height, height)), shadow)
    }
}
