package com.goldsky.ssp.payment

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "No printer: save as PDF" (Settings, owner 2026-12-05: the Lenovo tablet has no printer yet). Whatever
 * would go to paper -- receipts, kitchen tickets, reports -- is drawn as it would print, on an 80 mm wide
 * page as long as the slip, and kept in the app's own folder (Settings > Saved PDFs shows and shares them).
 *
 * The lines are the printer's own ([NetworkKitchenPrinter.Line]): big = double width and height,
 * tall = double height (drawn half as wide), bold, centred; plain receipt text keeps its 32 columns.
 */
object PdfPrinter {
    private const val TAG = "PdfPrinter"
    private const val DIR = "prints"
    private const val KEEP = 300

    /** 80 mm paper in PDF points (1/72 in), with the printer's own margins. */
    const val PAGE_W = 227
    private const val MARGIN = 12f
    private const val TOP = 18f

    data class Saved(val file: File, val kind: String, val at: Long)

    fun folder(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, DIR).apply { mkdirs() }

    /** [kind] receipt / kitchen / report / test; [columns] = how many plain characters fill a line (32 or 48). */
    fun save(context: Context, kind: String, lines: List<NetworkKitchenPrinter.Line>, columns: Int = 32, tag: String? = null): File? = try {
        val file = File(folder(context), fileName(kind, tag, Date()))
        val doc = PdfDocument()
        val layout = layout(lines, columns)
        val height = (TOP * 2 + layout.sumOf { it.height.toDouble() }).toInt().coerceAtLeast(120)
        val page = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W, height, 1).create())
        val c = page.canvas
        c.drawColor(Color.WHITE)
        var y = TOP
        layout.forEach { row ->
            y += row.ascent
            val x = if (row.center) (PAGE_W - row.width) / 2f else MARGIN
            c.drawText(row.text, x, y, row.paint)
            y += row.height - row.ascent
        }
        doc.finishPage(page)
        FileOutputStream(file).use { doc.writeTo(it) }
        doc.close()
        prune(context)
        Log.i(TAG, "Saved ${file.name}")
        file
    } catch (e: Exception) {
        Log.e(TAG, "PDF not saved: ${e.message}")
        null
    }

    /** Plain text lines (receipts, reports), 32 columns as the terminal printers print. */
    fun saveText(context: Context, kind: String, lines: List<String>, tag: String? = null): File? =
        save(context, kind, lines.map { NetworkKitchenPrinter.Line(it) }, 32, tag)

    /** The newest first. */
    fun list(context: Context): List<Saved> =
        (folder(context).listFiles { f -> f.name.endsWith(".pdf") } ?: emptyArray())
            .map { Saved(it, kindOf(it.name), it.lastModified()) }
            .sortedByDescending { it.at }

    /** "20261205-200312-receipt-AB12CD.pdf": sorts by time, says what it is. */
    fun fileName(kind: String, tag: String?, at: Date): String {
        val clean = tag?.filter { it.isLetterOrDigit() }?.takeLast(12)?.ifBlank { null }
        return SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(at) + "-" + kind + (clean?.let { "-$it" } ?: "") +
            "-" + (System.nanoTime() % 1000).toString().padStart(3, '0') + ".pdf"
    }

    fun kindOf(name: String): String = name.split('-').getOrNull(2)?.removeSuffix(".pdf") ?: "print"

    private fun prune(context: Context) {
        list(context).drop(KEEP).forEach { it.file.delete() }
    }

    private class Row(val text: String, val paint: Paint, val center: Boolean, val width: Float, val ascent: Float, val height: Float)

    /** Every printed line as drawn rows, wrapped to the paper the way the printer would. */
    private fun layout(lines: List<NetworkKitchenPrinter.Line>, columns: Int): List<Row> {
        val usable = PAGE_W - MARGIN * 2
        val probe = Paint().apply { typeface = Typeface.MONOSPACE; textSize = 10f }
        // The size at which [columns] monospace characters fill the line.
        val base = 10f * usable / (probe.measureText("M") * columns)
        val out = mutableListOf<Row>()
        lines.forEach { l ->
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create(Typeface.MONOSPACE, if (l.bold || l.big) Typeface.BOLD else Typeface.NORMAL)
                textSize = if (l.big || l.tall) base * 2 else base
                textScaleX = if (l.tall && !l.big) 0.5f else 1f
                // Droid Sans Mono has no bold face of its own (CJK falls back too): thicken the strokes.
                isFakeBoldText = l.bold || l.big
            }
            val fm = p.fontMetrics
            val ascent = -fm.ascent
            val height = (fm.descent - fm.ascent) * 1.12f
            wrap(l.text.ifEmpty { " " }, p, usable).forEach { piece ->
                out += Row(piece, p, l.center, p.measureText(piece), ascent, height)
            }
        }
        return out
    }

    /** Breaks [text] into pieces that fit [width]; a rule of dashes is cut, not wrapped. */
    internal fun wrap(text: String, p: Paint, width: Float): List<String> {
        if (text.isNotEmpty() && text.all { it == '-' || it == '=' }) {
            val n = p.breakText(text, true, width, null)
            return listOf(text.take(n.coerceAtLeast(1)))
        }
        val out = mutableListOf<String>()
        var rest = text
        while (rest.isNotEmpty()) {
            var n = p.breakText(rest, true, width, null).coerceAtLeast(1)
            if (n < rest.length) {
                // Prefer a space to break at, as a person would.
                val sp = rest.lastIndexOf(' ', n)
                if (sp > n / 2) n = sp + 1
            }
            out += rest.take(n).trimEnd().ifEmpty { " " }
            rest = rest.drop(n)
        }
        return out.ifEmpty { listOf(" ") }
    }
}

/** Its own class, so it never clashes with an app's own FileProvider entry in the merged manifest. */
class PdfFileProvider : androidx.core.content.FileProvider()

/** A content:// link to a saved PDF, for a viewer or a share target. */
fun PdfPrinter.uriOf(context: Context, file: File): android.net.Uri =
    androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".prints", file)
