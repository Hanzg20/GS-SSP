package com.goldsky.ssp.feature.retail.dine

import com.goldsky.ssp.feature.retail.sticky.StickyNote
import com.goldsky.ssp.feature.retail.sticky.noteBoard
import com.goldsky.ssp.feature.retail.ui.breathingBorder
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.model.SaleLine
import com.goldsky.ssp.payment.DineRepository
import java.text.SimpleDateFormat
import java.util.Locale

private fun money(cents: Int) = "$" + "%.2f".format(cents / 100.0)

/** Epoch millis of a Postgres timestamptz ("2026-10-13T12:00:00.123456+00:00"); java.time needs API 26. */
internal fun parseIso(iso: String?): Long? = try {
    iso?.let {
        val noFraction = it.replace(Regex("\\.\\d+"), "").replace("Z", "+00:00")
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(noFraction)?.time
    }
} catch (e: Exception) { null }

/** Minutes since an ISO timestamp, or null. */
private fun minutesSince(iso: String?): Long? = parseIso(iso)?.let { (System.currentTimeMillis() - it) / 60_000 }

private fun clock(iso: String?): String? = parseIso(iso)?.let { SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(it)) }

/** The server's refusal codes in words; unknown codes as they are. */
@Composable
fun dineMessage(code: String): String = when (code) {
    DineViewModel.OFFLINE -> stringResource(R.string.dine_err_offline)
    "check_paid" -> stringResource(R.string.dine_err_check_paid)
    "check_void" -> stringResource(R.string.dine_err_check_void)
    "check_not_empty" -> stringResource(R.string.dine_err_not_empty)
    "item_paid" -> stringResource(R.string.dine_err_item_paid)
    "table_not_found" -> stringResource(R.string.dine_err_table_gone)
    // Another terminal got there first (two terminals on one floor).
    "order_accepted" -> stringResource(R.string.dine_err_order_accepted)
    "order_rejected" -> stringResource(R.string.dine_err_order_rejected)
    "order_not_found" -> stringResource(R.string.dine_err_order_gone)
    "table_in_use" -> stringResource(R.string.dine_err_table_in_use)
    "check_not_found" -> stringResource(R.string.dine_err_check_gone)
    "sold_out" -> stringResource(R.string.dine_err_sold_out)
    else -> code
}

/**
 * Keeps the floor and the open check fresh (every 4 s) while it is on screen. Every dine
 * screen needs it -- the floor AND an open check: a round another terminal sends, or a
 * payment taken there, must show here before this terminal bills or takes money.
 */
@Composable
fun DineRefresh(dine: DineViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    DisposableEffect(dine) { dine.startRefreshing(context); onDispose { dine.stopRefreshing() } }
}

/**
 * The floor: every table of the store, free or with its check (guests, total,
 * how long they've been seated). Tap a free table to seat it, a busy one to
 * open its check. Refreshes every few seconds -- other terminals seat and
 * order too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DineFloor(dine: DineViewModel, staffId: String?, staffName: String?, modifier: Modifier = Modifier, minCell: Dp = 130.dp) {
    DineRefresh(dine)
    val context = androidx.compose.ui.platform.LocalContext.current
    val floor = dine.floor
    var area by remember { mutableStateOf<String?>(null) }
    var seating by remember { mutableStateOf<DineRepository.DiningTable?>(null) }
    var reviewingScans by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    // A chime and a buzz when a customer's QR order comes in.
    LaunchedEffect(dine.scanArrivals) {
        if (dine.scanArrivals > 0) {
            runCatching {
                android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90)
                    .startTone(android.media.ToneGenerator.TONE_PROP_ACK, 400)
            }
            com.goldsky.ssp.common.FeedbackManager.vibrate(context, 300)
        }
    }
    // A QR order still waiting for a server after 2 minutes: the order chime again, every 30 s while it waits.
    LaunchedEffect(dine.scanReminders) {
        if (dine.scanReminders > 0) {
            runCatching {
                android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90)
                    .startTone(android.media.ToneGenerator.TONE_PROP_ACK, 400)
            }
            com.goldsky.ssp.common.FeedbackManager.vibrate(context, 300)
        }
    }
    // A customer calling a server: a longer, two-tone chime so it isn't mistaken for an order.
    LaunchedEffect(dine.callArrivals) {
        if (dine.callArrivals > 0) {
            runCatching {
                android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90)
                    .startTone(android.media.ToneGenerator.TONE_PROP_PROMPT, 700)
            }
            com.goldsky.ssp.common.FeedbackManager.vibrate(context, 500)
        }
    }
    // A different chime when a customer paid online (Ourea Scan).
    LaunchedEffect(dine.onlinePaidArrivals) {
        if (dine.onlinePaidArrivals > 0) {
            runCatching {
                android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90)
                    .startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 500)
            }
            com.goldsky.ssp.common.FeedbackManager.vibrate(context, 300)
        }
    }

    Column(modifier.fillMaxSize()) {
        if (!dine.online) {
            Surface(color = scheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CloudOff, null, tint = scheme.onErrorContainer, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.dine_err_offline), color = scheme.onErrorContainer)
                }
            }
        }
        dine.onlinePaidNotices.forEach { n ->
            val success = com.goldsky.ssp.ui.theme.GsTheme.colors.success
            Surface(
                color = success, contentColor = scheme.surface,
                modifier = Modifier.fillMaxWidth().clickable { dine.dismissOnlinePaid(n.ecr_ref_num) }
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.QrCode, null)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.dine_online_paid, n.table_name, money(n.amount_cents)) + " · " +
                            if (n.check_closed || n.balance_cents == 0) stringResource(R.string.dine_online_paid_settled)
                            else stringResource(R.string.dine_online_paid_owed, money(n.balance_cents)),
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.dine_online_paid_ok), fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        }
        dine.serviceCalls.forEach { call ->
            val warning = com.goldsky.ssp.ui.theme.GsTheme.colors.warning
            Surface(color = warning, contentColor = scheme.surface, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Notifications, null)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.call_banner, call.table_name, stringResource(callReasonRes(call.reason))) +
                            (minutesSince(call.created_at)?.takeIf { it > 0 }?.let { " · " + stringResource(R.string.dine_minutes, it) } ?: ""),
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { dine.ackCall(call, staffName) },
                        colors = ButtonDefaults.buttonColors(containerColor = scheme.surface, contentColor = scheme.onSurface)
                    ) { Text(stringResource(R.string.call_ack), fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                }
            }
        }
        if (dine.scanPending.isNotEmpty()) {
            Surface(
                color = scheme.tertiary, contentColor = scheme.onTertiary,
                modifier = Modifier.fillMaxWidth().clickable { reviewingScans = true }
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(androidx.compose.material.icons.Icons.Default.Notifications, null)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.scan_pending_banner, dine.scanPending.size), fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.scan_review), fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        }
        when {
            // First load: table-shaped placeholders, not a spinner on an empty page.
            floor == null -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minCell), contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), userScrollEnabled = false
            ) { items(8) { com.goldsky.ssp.feature.retail.ui.SkeletonCard(Modifier.fillMaxWidth().heightIn(min = 104.dp)) } }
            floor.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                com.goldsky.ssp.feature.retail.ui.EmptyState(com.goldsky.ssp.feature.retail.ui.EmptyArt.TABLE, stringResource(R.string.dine_no_tables))
            }
            else -> {
                val areas = floor.mapNotNull { it.table.area }.distinct()
                if (areas.size > 1) {
                    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { FilterChip(selected = area == null, onClick = { area = null }, label = { Text(stringResource(R.string.retail_all)) }) }
                        items(areas) { a -> FilterChip(selected = area == a, onClick = { area = a }, label = { Text(a) }) }
                    }
                }
                val busy = floor.count { it.check != null }
                Text(
                    stringResource(R.string.dine_floor_summary, busy, floor.size),
                    style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minCell),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(floor.filter { area == null || it.table.area == area }, key = { it.table.id }) { ft ->
                        TableCard(ft, dine.scanPending.count { it.table_id == ft.table.id }, dine.serviceCalls.any { it.table_id == ft.table.id }) {
                            val c = ft.check
                            if (c != null) dine.openCheck(c.id) else seating = ft.table
                        }
                    }
                }
            }
        }
    }

    if (reviewingScans && dine.scanPending.isNotEmpty()) {
        ScanOrdersDialog(
            orders = dine.scanPending,
            busy = dine.busy,
            onAccept = { dine.acceptScan(context, it, staffName) },
            onReject = { o, reason -> dine.rejectScan(o, staffName, reason) },
            onDismiss = { reviewingScans = false }
        )
    }

    seating?.let { t ->
        SeatDialog(t, onSeat = { guests -> seating = null; dine.seat(t, guests, staffId, staffName) }, onDismiss = { seating = null })
    }
}

private fun callReasonRes(reason: String) = when (reason) {
    "WATER" -> R.string.call_reason_water
    "BILL" -> R.string.call_reason_bill
    else -> R.string.call_reason_help
}

@Composable
private fun TableCard(ft: DineRepository.FloorTable, scanPending: Int, calling: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val c = ft.check
    val (bgTarget, fgTarget) = when (c?.status) {
        null -> scheme.surface to scheme.onSurface
        "BILLED" -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        else -> scheme.primaryContainer to scheme.onPrimaryContainer
    }
    // A status change (free -> seated -> billed -> free) fades the card's colours
    // over instead of switching them.
    val bg by androidx.compose.animation.animateColorAsState(bgTarget, androidx.compose.animation.core.tween(450), label = "tableBg")
    val fg by androidx.compose.animation.animateColorAsState(fgTarget, androidx.compose.animation.core.tween(450), label = "tableFg")
    val shape = RoundedCornerShape(14.dp)
    // Billed and waiting to pay: an amber border breathes so it's seen first; a table
    // with a QR order waiting for staff does the same in the accent colour.
    val billed = c?.status == "BILLED"
    val glow = when {
        billed || calling -> com.goldsky.ssp.ui.theme.GsTheme.colors.warning
        scanPending > 0 -> scheme.tertiary
        else -> null
    }
    Surface(
        shape = shape, color = bg,
        border = BorderStroke(if (c == null) 1.dp else 0.dp, scheme.outline),
        modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp)
            .then(if (glow != null) Modifier.breathingBorder(glow, true, shape) else Modifier)
            .clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ft.table.name, fontSize = 22.sp, fontWeight = FontWeight.Black, color = fg, modifier = Modifier.weight(1f))
                if (calling) {
                    Icon(Icons.Default.Notifications, null, tint = com.goldsky.ssp.ui.theme.GsTheme.colors.warning, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                }
                if (scanPending > 0) {
                    Surface(color = scheme.tertiary, shape = RoundedCornerShape(50)) {
                        Text("QR $scanPending", color = scheme.onTertiary, style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                    Spacer(Modifier.width(4.dp))
                }
                if (c != null) Text("#${c.check_no}", style = MaterialTheme.typography.labelSmall, color = fg)
            }
            if (c == null) {
                Text(stringResource(R.string.dine_free_seats, ft.table.seats), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    listOfNotNull(stringResource(R.string.dine_guests, c.guests), minutesSince(c.opened_at)?.let { stringResource(R.string.dine_minutes, it) }).joinToString(" · "),
                    color = fg, style = MaterialTheme.typography.bodySmall
                )
                if (ft.paidCents > 0) {
                    // Part paid (a split, or a customer paying online): what's still owed counts.
                    Text(stringResource(R.string.dine_balance_due, money(ft.balanceCents)), color = fg, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.dine_of_total, money(ft.totalCents)), color = fg, style = MaterialTheme.typography.labelSmall)
                } else {
                    Text(money(ft.totalCents), color = fg, fontWeight = FontWeight.Bold)
                }
                if (c.status == "BILLED") Text(stringResource(R.string.dine_billed), color = fg, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                c.server_name?.let { Text(it, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

@Composable
private fun SeatDialog(table: DineRepository.DiningTable, onSeat: (Int) -> Unit, onDismiss: () -> Unit) {
    var guests by remember { mutableStateOf(table.seats.coerceIn(1, 99)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dine_seat_title, table.name)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.dine_how_many_guests))
                Spacer(Modifier.height(12.dp))
                GuestsStepper(guests) { guests = it }
            }
        },
        confirmButton = { Button(onClick = { onSeat(guests) }) { Text(stringResource(R.string.dine_seat)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.retail_mod_cancel)) } }
    )
}

@Composable
fun GuestsStepper(value: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(onClick = { onChange((value - 1).coerceAtLeast(1)) }, modifier = Modifier.size(52.dp)) { Icon(Icons.Default.Remove, null) }
        Text("$value", fontSize = 32.sp, fontWeight = FontWeight.Black, modifier = Modifier.padding(horizontal = 24.dp))
        FilledTonalIconButton(onClick = { onChange((value + 1).coerceAtMost(99)) }, modifier = Modifier.size(52.dp)) { Icon(Icons.Default.Add, null) }
    }
}

/**
 * The check's lines, round by round: what the kitchen has, voided lines struck
 * through, lines paid on their own marked. [onVoid] (managers) offers a void.
 */
fun LazyListScope.checkItemRows(detail: DineRepository.CheckDetail, onVoid: ((DineRepository.Item) -> Unit)?) {
    detail.items.groupBy { it.round }.toSortedMap().forEach { (round, items) ->
        item(key = "round-$round") {
            val first = items.first()
            Text(
                listOfNotNull(
                    if (round == 1) stringResource(R.string.dine_round_first) else stringResource(R.string.dine_round_add, round),
                    clock(first.sent_at),
                    first.sent_by
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
            )
        }
        items(items, key = { it.id }) { item -> CheckItemRow(item, onVoid) }
    }
}

@Composable
private fun CheckItemRow(item: DineRepository.Item, onVoid: ((DineRepository.Item) -> Unit)?) {
    val scheme = MaterialTheme.colorScheme
    val struck = if (item.isVoid) TextDecoration.LineThrough else null
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${item.quantity} × ${item.name}", fontWeight = FontWeight.Medium, textDecoration = struck,
                color = if (item.isVoid) scheme.onSurfaceVariant else scheme.onSurface)
            if (item.options.isNotEmpty()) Text("+ " + item.options.joinToString(", "), style = MaterialTheme.typography.bodySmall,
                color = scheme.secondary, textDecoration = struck)
        }
        if (item.paid_ecr_ref_num != null) {
            Text(stringResource(R.string.dine_item_paid), style = MaterialTheme.typography.labelSmall, color = scheme.primary,
                modifier = Modifier.padding(end = 6.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(money(item.lineTotalCents), textDecoration = struck, color = if (item.isVoid) scheme.onSurfaceVariant else scheme.onSurface)
        if (onVoid != null && !item.isVoid && item.paid_ecr_ref_num == null) {
            IconButton(onClick = { onVoid(item) }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.dine_void), tint = scheme.error, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** Total / paid / balance lines for a check. */
@Composable
fun CheckTotals(detail: DineRepository.CheckDetail) {
    val scheme = MaterialTheme.colorScheme
    @Composable fun line(label: String, cents: Int, strong: Boolean = false) = Row(Modifier.fillMaxWidth()) {
        Text(label, color = if (strong) scheme.onSurface else scheme.onSurfaceVariant, modifier = Modifier.weight(1f),
            fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal)
        Text(money(cents), color = if (strong) scheme.onSurface else scheme.onSurfaceVariant,
            fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal, fontSize = if (strong) 18.sp else 14.sp)
    }
    line(stringResource(R.string.dine_subtotal), detail.subtotalCents)
    line(stringResource(R.string.dine_tax), detail.taxCents)
    line(stringResource(R.string.dine_total), detail.totalCents, strong = detail.paidCents == 0)
    if (detail.paidCents > 0) {
        line(stringResource(R.string.dine_paid), detail.paidCents)
        line(stringResource(R.string.dine_balance), detail.balanceCents, strong = true)
    }
}

/**
 * How this payment splits the check: the whole balance, chosen lines, or one
 * of N equal shares. Tip and the payment method come after.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CheckPayDialog(
    detail: DineRepository.CheckDetail,
    // How it can be paid, (key, label), first = the main button ("Card $12.40"). The button
    // pressed is the choice: no separate "how to pay" screen after this (owner, 2026-10-16).
    methods: List<Pair<String, String>>,
    onPay: (CheckPay, method: String) -> Unit,
    onDismiss: () -> Unit,
    // An even split already under way on this check (DineViewModel.splits): carry on with it.
    split: DineViewModel.Split? = null
) {
    val going = split?.takeIf { it.paid < it.ways }
    var mode by remember { mutableStateOf(if (going != null) 2 else 0) }       // 0 all, 1 by items, 2 equal shares
    val picked = remember { mutableStateListOf<String>() }
    var ways by remember { mutableStateOf(going?.ways ?: detail.check.guests.coerceIn(2, 20)) }
    val table = detail.table?.name ?: "?"
    var member by remember { mutableStateOf<com.goldsky.ssp.payment.LoyaltyRepository.Member?>(null) }
    val unpaidLines = detail.unpaidItems.map { SaleLine(it.displayName, it.quantity, it.unit_price_cents, it.tax_rate_bps, it.product_id) }
    val chosen: CheckPay? = when (mode) {
        0 -> CheckPay(detail.check.id, detail.balanceCents, null, unpaidLines, "", table, detail.check.check_no)
        1 -> DineRepository.amountForItems(detail, picked).takeIf { it > 0 }?.let { amount ->
            val lines = detail.unpaidItems.filter { it.id in picked }
            CheckPay(detail.check.id, amount, picked.toList(),
                lines.map { SaleLine(it.displayName, it.quantity, it.unit_price_cents, it.tax_rate_bps, it.product_id) },
                "", table, detail.check.check_no)
        }
        // A share carries no lines, except the one that settles the check: it carries what's
        // left, so the dishes (stock, item sales) are counted once the check is paid.
        else -> {
            // The same number of ways carries on the split under way; another number starts a new one.
            val s = going?.takeIf { it.ways == ways } ?: DineViewModel.Split(ways, detail.balanceCents, 0)
            DineRepository.equalShare(detail.balanceCents, s.startBalance, s.ways, s.ways - s.paid).let { amount ->
                CheckPay(detail.check.id, amount, null, if (amount >= detail.balanceCents) unpaidLines else emptyList(),
                    "${s.paid + 1}/${s.ways}", table, detail.check.check_no, share = s)
            }
        }
    }?.takeIf { it.amountCents > 0 }
    val pay = chosen?.let { it.copy(taxCents = CheckPay.taxOf(detail, it.amountCents, if (mode == 1) it.lines else null), memberId = member?.id) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dine_pay_title, table, money(detail.balanceCents))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // One line, scrolling sideways on a narrow screen (Q2) rather than wrapping a label.
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(R.string.dine_pay_all, R.string.dine_pay_items, R.string.dine_pay_equal).forEachIndexed { i, label ->
                        FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(stringResource(label), maxLines = 1, softWrap = false) })
                    }
                }
                when (mode) {
                    0 -> Text(stringResource(R.string.dine_pay_all_desc))
                    1 -> {
                        Text(stringResource(R.string.dine_pay_items_desc), style = MaterialTheme.typography.bodySmall)
                        detail.unpaidItems.forEach { item ->
                            val on = item.id in picked
                            Row(
                                Modifier.fillMaxWidth().clickable { if (on) picked.remove(item.id) else picked.add(item.id) }.padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(checked = on, onCheckedChange = { if (it) picked.add(item.id) else picked.remove(item.id) })
                                Text("${item.quantity} × ${item.displayName}", modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(money(item.lineTotalCents))
                            }
                        }
                    }
                    else -> {
                        Text(stringResource(R.string.dine_pay_equal_desc))
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { GuestsStepper(ways) { ways = it.coerceIn(2, 20) } }
                    }
                }
                com.goldsky.ssp.feature.retail.ui.LoyaltyEarnRow(member, onChange = { member = it })
                pay?.let {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.dine_pay_this, money(it.amountCents)), fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                // Pay with: the main method carries the amount, the others sit beside it.
                methods.firstOrNull()?.let { (key, label) ->
                    Button(
                        enabled = pay != null, onClick = { pay?.let { onPay(it, key) } },
                        modifier = Modifier.fillMaxWidth().height(52.dp)
                    ) { Text(label + (pay?.let { "  " + money(it.amountCents) } ?: ""), fontWeight = FontWeight.Bold) }
                }
                if (methods.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    methods.drop(1).forEach { (key, label) ->
                        OutlinedButton(
                            enabled = pay != null, onClick = { pay?.let { onPay(it, key) } },
                            modifier = Modifier.weight(1f).height(48.dp)
                        ) { Text(label, maxLines = 1) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.retail_mod_cancel)) } }
    )
}

/**
 * Customers' QR orders waiting for staff: check them (right table, nothing
 * silly) and accept -- the order becomes the table's next round and prints in
 * the kitchen -- or reject with a reason the customer sees on their phone.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun ScanOrdersDialog(
    orders: List<DineRepository.ScanOrder>,
    busy: Boolean,
    onAccept: (DineRepository.ScanOrder) -> Unit,
    onReject: (DineRepository.ScanOrder, String?) -> Unit,
    onDismiss: () -> Unit
) {
    var rejecting by remember { mutableStateOf<DineRepository.ScanOrder?>(null) }
    val S = com.goldsky.ssp.feature.retail.sticky.Sticky
    // Notes already up when the board opens just hang; one that comes in while it is open is slapped on.
    val ids = orders.map { it.id }.toSet()
    var known by remember { mutableStateOf(ids) }
    val arrived = ids - known
    LaunchedEffect(ids) { kotlinx.coroutines.delay(1500); known = known + ids }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(0.92f).fillMaxHeight(0.88f).noteBoard(RoundedCornerShape(24.dp)).padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.scan_dialog_title, orders.size), fontWeight = FontWeight.Black, fontSize = 22.sp, color = S.Ink, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.retail_done), color = S.Ink, fontWeight = FontWeight.Bold) }
            }
            // The oldest first, as they were stuck up: the one waiting longest is the first to see.
            FlowRow(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                orders.sortedBy { it.created_at ?: "" }.forEach { o ->
                    StickyNote(S.Peach, o.id, Modifier.width(400.dp), pin = S.PinRed, slap = o.id in arrived, curl = !o.note.isNullOrBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(o.table_name, fontFamily = S.Hand, fontWeight = FontWeight.Bold, fontSize = 34.sp, color = S.Ink)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.scan_qr_order), fontWeight = FontWeight.Bold, color = S.Ink)
                                o.guest_name?.let { Text(it, color = S.InkSoft, fontSize = 13.sp, maxLines = 1) }
                            }
                            clock(o.created_at)?.let { Text(it, color = S.InkSoft, fontSize = 13.sp) }
                        }
                        Box(Modifier.padding(vertical = 8.dp).fillMaxWidth().height(1.dp).background(S.Ink.copy(alpha = 0.18f)))
                        o.items.forEach { l ->
                            Row {
                                Text("${l.quantity} × ${l.name}" + (l.guest?.let { " · $it" } ?: ""), modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, color = S.Ink)
                                Text(money(l.unit_price_cents * l.quantity), color = S.Ink)
                            }
                            if (l.options.isNotEmpty()) Text("   + " + l.options.joinToString(", "), fontSize = 13.sp, color = S.InkSoft)
                            l.note?.let { Text("   * $it", fontSize = 13.sp, color = S.Ink) }
                        }
                        o.note?.let {
                            Text(stringResource(R.string.scan_note, it), fontWeight = FontWeight.Bold, color = S.Ink,
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).background(Color(0x66FFF176), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 4.dp))
                        }
                        Text(stringResource(R.string.scan_total, money(o.subtotal_cents + o.tax_cents)), fontWeight = FontWeight.Bold, color = S.Ink, modifier = Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { rejecting = o }, enabled = !busy, modifier = Modifier.weight(1f),
                                border = androidx.compose.foundation.BorderStroke(1.dp, S.StampRed.copy(alpha = 0.6f))) {
                                Text(stringResource(R.string.scan_reject), color = S.StampRed, maxLines = 1, softWrap = false)
                            }
                            Button(onClick = { onAccept(o) }, enabled = !busy, modifier = Modifier.weight(1.5f),
                                colors = ButtonDefaults.buttonColors(containerColor = S.Ink, contentColor = Color.White)) {
                                Text(stringResource(R.string.scan_accept), fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
    rejecting?.let { o ->
        val reasons = listOf(R.string.scan_reason_wrong_table, R.string.scan_reason_sold_out, R.string.scan_reason_ask_staff).map { stringResource(it) }
        AlertDialog(
            onDismissRequest = { rejecting = null },
            title = { Text(stringResource(R.string.scan_reject_title, o.table_name)) },
            text = {
                Column {
                    reasons.forEach { r ->
                        TextButton(onClick = { rejecting = null; onReject(o, r) }, modifier = Modifier.fillMaxWidth()) { Text(r) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { rejecting = null }) { Text(stringResource(R.string.retail_mod_cancel)) } }
        )
    }
}
