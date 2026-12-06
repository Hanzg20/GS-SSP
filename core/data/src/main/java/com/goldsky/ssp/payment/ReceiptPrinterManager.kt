package com.goldsky.ssp.payment

import android.content.Context
import android.util.Log
import com.goldsky.ssp.payment.hardware.HardwareFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * High-level manager for printing professional retail receipts.
 * Dispatches to the appropriate hardware provider based on config.
 */
object ReceiptPrinterManager {
    private const val TAG = "ReceiptPrinterManager"

    data class ReceiptData(
        val subtotalCents: Int? = null,
        val taxCents: Int? = null,
        val tipCents: Int? = null,
        val amountCents: Int,
        val refNum: String,
        val deviceSn: String,
        // Sale lines; empty = totals-only receipt (wash, keypad-less callers).
        val lines: List<com.goldsky.ssp.model.SaleLine> = emptyList(),
        // Printed as a banner under the header, e.g. "*** REFUND ***".
        val banner: String? = null,
        // Extra lines after the totals (e.g. who approved a refund).
        val footer: List<String> = emptyList(),
        // A cash sale: what the customer handed over (cash and change lines under the total).
        val cashReceivedCents: Int? = null
    )

    private const val WIDTH = 32

    private fun money(cents: Int) = "%.2f".format(cents / 100.0)

    /** [left] and [right] on one 32-column line; ASCII only (CJK is double width). */
    fun row(left: String, right: String): String =
        left + " ".repeat((WIDTH - left.length - right.length).coerceAtLeast(1)) + right

    private fun rateLabel(bps: Int): String {
        val pct = if (bps % 100 == 0) "${bps / 100}" else "%.2f".format(bps / 100.0).trimEnd('0')
        return if (bps == 1300) "HST 13%" else "TAX $pct%"
    }

    /**
     * Item block + tax breakdown. Name on its own line (it may be CJK, whose
     * width the column math can't know), then "qty x price ... total" with a
     * trailing H on taxed lines -- the usual Canadian receipt marking.
     */
    fun itemLines(lines: List<com.goldsky.ssp.model.SaleLine>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (l in lines) {
            out += l.name
            val mark = if (l.taxRateBps > 0) " H" else "  "
            out += row("  ${l.quantity} x ${money(l.unitPriceCents)}", money(l.lineTotalCents) + mark)
        }
        out += "-".repeat(WIDTH)
        val pairs = lines.map { it.lineTotalCents to it.taxRateBps }
        for ((bps, base, tax) in SalesTax.byRate(pairs)) {
            out += row("${rateLabel(bps)} on ${money(base)}", money(tax) + "  ")
        }
        val exempt = lines.filter { it.taxRateBps == 0 }.sumOf { it.lineTotalCents }
        if (exempt > 0) out += row("Tax exempt items", money(exempt) + "  ")
        if (lines.any { it.taxRateBps > 0 }) out += "H = taxable item"
        return out
    }

    /**
     * The kitchen's copy of a quick-service order, Chinese first: call number
     * big and boxed, dine-in / take-out, each dish with its options indented
     * under it, the order note last. No prices -- the kitchen doesn't need them.
     */
    fun printKitchenTicket(context: Context, ticket: com.goldsky.ssp.model.KitchenTicket, vendor: String, toScreen: Boolean = true): Boolean {
        // The kitchen display gets every ticket (not a reprint: [toScreen] false). Paper
        // only (Settings) when no screen has been on lately or this one didn't get there.
        // Called off the main thread, like the printing below.
        if (toScreen && !DeviceRepository.isKitchenPaper()) {
            val sent = kotlinx.coroutines.runBlocking { KitchenRepository.send(ticket) }
            if (sent?.screen_live == true) return true
            Log.w(TAG, "Kitchen display not reached / not on: ticket printed")
            return printPaperTicket(context, ticket, vendor, listOf("!! 厨房屏没收到 !!", "!! KITCHEN SCREEN DID NOT GET IT !!"))
        }
        val printed = printPaperTicket(context, ticket, vendor, emptyList())
        if (toScreen) kotlinx.coroutines.runBlocking { KitchenRepository.send(ticket) }
        return printed
    }

    private fun printPaperTicket(context: Context, ticket: com.goldsky.ssp.model.KitchenTicket, vendor: String, warning: List<String>): Boolean {
        // The kitchen's network printer when one is set (Settings); if it can't be
        // reached the ticket still comes out here, so the order isn't lost.
        DeviceRepository.getKitchenPrinterHost()?.let { host ->
            if (warning.isEmpty() && NetworkKitchenPrinter.printTicket(host, DeviceRepository.getKitchenPrinterPort(), ticket)) return true
            if (warning.isNotEmpty() && NetworkKitchenPrinter.print(host, DeviceRepository.getKitchenPrinterPort(), warning.map { NetworkKitchenPrinter.Line(it, bold = true, center = true) } + NetworkKitchenPrinter.ticketLines(ticket))) return true
            Log.w(TAG, "Kitchen printer unreachable, ticket printed on this terminal")
            if (DeviceRepository.isPdfPrinter()) return pdfTicket(context, ticket, warning + listOf("!! 厨房打印机连不上 !!", "!! KITCHEN PRINTER OFFLINE !!"))
            return printLines(context, warning + listOf("!! 厨房打印机连不上 !!", "!! KITCHEN PRINTER OFFLINE !!") + kitchenTicketLines(ticket), vendor)
        }
        if (DeviceRepository.isPdfPrinter()) return pdfTicket(context, ticket, warning)
        return printLines(context, warning + kitchenTicketLines(ticket), vendor)
    }

    /** No printer: the kitchen ticket as the 80 mm kitchen printer would print it, as a PDF. */
    private fun pdfTicket(context: Context, ticket: com.goldsky.ssp.model.KitchenTicket, warning: List<String>): Boolean {
        val lines = warning.map { NetworkKitchenPrinter.Line(it, bold = true, center = true) } + NetworkKitchenPrinter.ticketLines(ticket)
        val tag = ticket.onlineCode ?: ticket.table?.let { "T$it" } ?: "%03d".format(ticket.number)
        return PdfPrinter.save(context, "kitchen", lines, NetworkKitchenPrinter.WIDTH, tag) != null
    }

    internal fun kitchenTicketLines(t: com.goldsky.ssp.model.KitchenTicket): List<String> {
        val out = mutableListOf<String>()
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        out += "=".repeat(WIDTH)
        if (t.isOnline) {
            out += t.platform?.let { "    $it" } ?: if (t.isDelivery) "    线上配送  DELIVERY" else "    线上自取  ONLINE PICKUP"
            out += "      ##  ${t.onlineCode}  ##"
            t.scheduledFor?.let { out += "  ** 预约 SCHEDULED $it **" }
            t.customer?.let { out += "    $it" }
            t.deliveryTo?.forEach { out += "    $it" }
        } else if (t.isDineIn) {
            out += if (t.round > 1) "    加菜 ADD (第${t.round}轮)" else "    厨房单  KITCHEN"
            out += "      ##  桌 ${t.table}  ##"
            out += "    " + listOfNotNull(t.guests?.let { "${it}位" }, "单号 ${t.number}").joinToString(" · ")
        } else {
            out += "    厨房单  KITCHEN"
            out += "      ##  %03d  ##".format(t.number)
            out += if (t.takeout) "    外带  TAKE-OUT" else "    堂食  DINE-IN"
        }
        out += "=".repeat(WIDTH)
        out += row(time, t.staffName?.take(14) ?: "")
        out += "-".repeat(WIDTH)
        t.lines.forEach { line ->
            out += "${line.quantity} x ${line.name}"
            line.options.forEach { out += "    + $it" }
            line.note?.takeIf { it.isNotBlank() }?.let { out += "    * $it" }
        }
        out += "-".repeat(WIDTH)
        if (t.note.isNotBlank()) {
            out += "备注 NOTE:"
            out += t.note.trim()
            out += "-".repeat(WIDTH)
        }
        return out
    }

    /**
     * After a paid sale: on a quick-service counter ([ticket] set) the kitchen
     * ticket first, then the customer's receipt with the call number on top
     * and the note at the bottom; otherwise just the receipt.
     */
    fun printOrder(context: Context, ticket: com.goldsky.ssp.model.KitchenTicket?, receipt: ReceiptData, vendor: String) {
        if (ticket != null) printKitchenTicket(context, ticket, vendor)
        printReceipt(
            context,
            if (ticket == null) receipt
            else receipt.copy(banner = orderBanner(ticket), footer = receipt.footer + orderFooter(ticket)),
            vendor
        )
    }

    /** The order number, type and note at the top/bottom of the customer's receipt. */
    fun orderBanner(t: com.goldsky.ssp.model.KitchenTicket): String =
        "ORDER #%03d  %s".format(t.number, if (t.takeout) "TAKE-OUT 外带" else "DINE-IN 堂食")

    fun orderFooter(t: com.goldsky.ssp.model.KitchenTicket): List<String> =
        if (t.note.isBlank()) emptyList() else listOf("Note 备注: ${t.note.trim()}")

    /** Prints [lines] as they are (reports), then feeds and cuts. */
    fun printLines(context: Context, lines: List<String>, vendor: String, pdfKind: String = "report"): Boolean {
        networkPrint(lines)?.let { ok -> return ok || pdfFallback(context, pdfKind, lines, null) }
        if (DeviceRepository.isPdfPrinter()) return PdfPrinter.saveText(context, pdfKind, lines) != null
        val printer = HardwareFactory.getPrinterProvider(context, vendor)
        return try {
            if (!printer.init()) return false
            lines.forEach { printer.addText(it) }
            printer.feedPaper(3)
            printer.startPrint()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Report print failed: ${e.message}")
            false
        }
    }

    /**
     * The receipt network printer (Settings > Receipt printer, else the drawer's printer):
     * true/false = sent there or failed; null = none set, use this terminal's own printer.
     * The socket never runs on the main thread.
     */
    private fun networkPrint(lines: List<String>): Boolean? {
        val host = DeviceRepository.getReceiptPrinterHost() ?: return null
        val port = DeviceRepository.getReceiptPrinterPort()
        val send = { NetworkKitchenPrinter.print(host, port, lines.map { NetworkKitchenPrinter.Line(it) }) }
        val ok = if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            var r = false
            val t = Thread { r = send() }
            t.start(); t.join(8000); r
        } else send()
        if (!ok) Log.e(TAG, "Receipt printer $host:$port unreachable")
        return ok
    }

    /** The network printer didn't answer: with "save as PDF" on, the slip is kept as a PDF, marked, instead of lost. */
    private fun pdfFallback(context: Context, kind: String, lines: List<String>, tag: String?): Boolean =
        DeviceRepository.isPdfPrinter() &&
            PdfPrinter.saveText(context, kind, listOf("!! 打印机连不上 !!", "!! PRINTER OFFLINE !!") + lines, tag) != null

    /** The customer receipt as text lines (32 columns, as the terminal printers print). */
    fun receiptLines(data: ReceiptData, now: Date = Date()): List<String> {
        val rule = "-".repeat(WIDTH)
        val out = mutableListOf<String>()
        out += "      ${DeviceRepository.getStoreName()}"
        out += DeviceRepository.getStoreAddress()
        out += "TEL: ${DeviceRepository.getStorePhone()}"
        out += rule
        out += "Date: ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(now)}"
        out += "Ref: ${data.refNum.takeLast(12)}"
        out += "Device: ${data.deviceSn.takeLast(8)}"
        out += rule
        data.banner?.let { out += it; out += rule }
        out += itemLines(data.lines)
        if (data.lines.isNotEmpty()) out += rule
        val tax = data.taxCents ?: 0
        val tip = data.tipCents ?: 0
        val sub = data.subtotalCents ?: (data.amountCents - tax - tip)
        out += "SUBTOTAL:        $" + "%.2f".format(sub / 100.0)
        if (tax > 0) out += "TAX:             $" + "%.2f".format(tax / 100.0)
        if (tip > 0) out += "TIP:             $" + "%.2f".format(tip / 100.0)
        out += rule
        out += "TOTAL:           $" + "%.2f".format(data.amountCents / 100.0)
        data.cashReceivedCents?.let { cash ->
            out += row("CASH", "$" + "%.2f".format(cash / 100.0))
            out += row("CHANGE", "$" + "%.2f".format((cash - data.amountCents).coerceAtLeast(0) / 100.0))
        }
        out += rule
        out += data.footer
        if (data.footer.isNotEmpty()) out += rule
        out += "    THANK YOU FOR SHOPPING!"
        return out
    }

    /**
     * Prints a professional retail receipt with branding and tax breakdown -- on the network
     * receipt printer when one is set, else on this terminal's own printer.
     */
    fun printReceipt(context: Context, data: ReceiptData, vendor: String = "PAX"): Boolean {
        val lines = receiptLines(data)
        networkPrint(lines)?.let { ok ->
            if (ok) Log.i(TAG, "Receipt printed on the network printer for ${data.refNum}")
            return ok || pdfFallback(context, "receipt", lines, data.refNum)
        }
        if (DeviceRepository.isPdfPrinter()) return PdfPrinter.saveText(context, "receipt", lines, data.refNum) != null
        val printer = HardwareFactory.getPrinterProvider(context, vendor)
        return try {
            if (!printer.init()) {
                Log.e(TAG, "Printer init failed")
                return false
            }
            lines.forEach { printer.addText(it) }
            printer.feedPaper(3)
            printer.startPrint()
            Log.i(TAG, "Premium receipt printed for ${data.refNum}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Receipt print failed: ${e.message}")
            false
        }
    }
}
