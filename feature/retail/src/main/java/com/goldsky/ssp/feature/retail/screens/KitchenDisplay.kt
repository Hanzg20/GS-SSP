package com.goldsky.ssp.feature.retail.screens

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.items as staggeredItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import com.goldsky.ssp.feature.retail.sticky.Stamp
import com.goldsky.ssp.feature.retail.sticky.StickyNote
import com.goldsky.ssp.feature.retail.sticky.noteBoard
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.payment.DayReportRepository
import com.goldsky.ssp.payment.KitchenRepository
import com.goldsky.ssp.payment.KitchenRepository.Ticket
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The kitchen display's rules, no Android (KitchenDisplayTest). */
object Kds {
    const val POLL_MS = 4000L
    /** Minutes after which a ticket turns amber / red. */
    const val AMBER_MIN = 5
    const val RED_MIN = 10

    enum class Level { FRESH, AMBER, LATE }

    fun level(ageMs: Long): Level = when {
        ageMs >= RED_MIN * 60_000L -> Level.LATE
        ageMs >= AMBER_MIN * 60_000L -> Level.AMBER
        else -> Level.FRESH
    }

    /** "4:07", "1:02:30". */
    fun clock(ageMs: Long): String {
        val s = (ageMs.coerceAtLeast(0) / 1000)
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** Tickets that weren't there last time; nothing on the first read (no chime for what was already waiting). */
    fun arrived(before: Set<String>?, open: List<Ticket>): List<Ticket> =
        if (before == null) emptyList() else open.filter { it.id !in before }

    /** How far the terminal's clock is from the server's, so ages don't depend on it being right. */
    fun skewMs(serverNow: String?, localNow: Long): Long =
        serverNow?.let { DayReportRepository.parseIsoMillis(it) }?.let { localNow - it } ?: 0L

    fun ageMs(t: Ticket, skew: Long, localNow: Long): Long =
        t.created_at?.let { DayReportRepository.parseIsoMillis(it) }?.let { localNow - skew - it } ?: 0L

    /** A server time as this terminal's "19:23" (clock skew taken out); null = none. */
    fun localTime(iso: String?, skew: Long): String? =
        iso?.let { DayReportRepository.parseIsoMillis(it) }?.let {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(it + skew))
        }

    /**
     * Kitchen stations (2026-12-06): a screen set to some menu categories shows only their lines. A line with no
     * category (no product, older ticket, custom item) shows on every station -- better twice than never.
     */
    fun forStation(line: KitchenRepository.Line, station: Set<String>): Boolean =
        station.isEmpty() || line.category == null || line.category in station

    /** The lines of [t] this screen shows (cleared ones included, ticked). */
    fun shown(t: Ticket, station: Set<String>): List<Int> = t.lines.indices.filter { forStation(t.lines[it], station) }

    /** The lines of [t] this screen still has to make: shown and not cleared by any station. */
    fun mine(t: Ticket, station: Set<String>): List<Int> = shown(t, station).filter { it !in t.lines_done }

    /** Tickets this station has cleared its part of, newest first: what Recall can bring back. */
    fun recallable(open: List<Ticket>, done: List<Ticket>, station: Set<String>): List<Ticket> =
        if (station.isEmpty()) done
        else (done + open.filter { mine(it, station).isEmpty() }).filter { t -> shown(t, station).isNotEmpty() }.distinctBy { it.id }

    /** "All day": how many of each dish the open tickets still need, most first (same name + options = same dish; struck lines are made). */
    fun allDay(open: List<Ticket>, struck: Map<String, Set<Int>> = emptyMap(), station: Set<String> = emptySet()): List<Pair<String, Int>> =
        open.flatMap { t -> mine(t, station).filter { it !in struck[t.id].orEmpty() }.map { t.lines[it] } }
            .groupBy { (listOf(it.name) + it.options).joinToString(" + ") }
            .map { (k, v) -> k to v.sumOf { it.quantity } }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    /** Portions still to make on the open tickets (struck lines are made). */
    fun toMake(open: List<Ticket>, struck: Map<String, Set<Int>> = emptyMap(), station: Set<String> = emptySet()): Int =
        open.sumOf { t -> mine(t, station).filter { it !in struck[t.id].orEmpty() }.sumOf { t.lines[it].quantity } }

    /** How long the open tickets have waited on average; 0 with none. */
    fun averageAgeMs(ages: List<Long>): Long = if (ages.isEmpty()) 0L else ages.sum() / ages.size

    /** Allergy notes are shown in red (Arke / Scan write them as "ALLERGY: ..."). */
    fun isAllergy(note: String): Boolean = note.trimStart().startsWith("ALLERGY", ignoreCase = true) || note.contains("过敏")
}

class KitchenViewModel : ViewModel() {
    var open by mutableStateOf<List<Ticket>>(emptyList()); private set
    var done by mutableStateOf<List<Ticket>>(emptyList()); private set
    var loaded by mutableStateOf(false); private set
    var offline by mutableStateOf(false); private set
    var failed by mutableStateOf(false)
    /** An online order the kitchen finished but that couldn't be marked ready: the counter has to (its code). */
    var onlineNotReady by mutableStateOf<String?>(null)
    var skew = 0L; private set
    /** This screen's station (menu categories); empty = everything. */
    var station by mutableStateOf(com.goldsky.ssp.payment.DeviceRepository.getKitchenStation()); private set
    /** "Sold out" result to show: the dish's name and whether it was saved. */
    var soldOut by mutableStateOf<Pair<String, Boolean>?>(null)
    /** Lines a cook struck through, per ticket: this screen only, gone with the ticket. */
    val struck = mutableStateMapOf<String, Set<Int>>()
    private var seen: Set<String>? = null
    /** Bumped here, not yet confirmed by the server: kept off the line meanwhile. */
    private val pending = mutableSetOf<String>()
    private var job: Job? = null

    fun start(context: Context) {
        station = com.goldsky.ssp.payment.DeviceRepository.getKitchenStation()
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = viewModelScope.launch {
            while (isActive) {
                refresh(app)
                delay(Kds.POLL_MS)
            }
        }
    }

    private suspend fun refresh(context: Context) {
        val b = KitchenRepository.board()
        if (b == null) { offline = true; return }
        offline = false
        skew = Kds.skewMs(b.now, System.currentTimeMillis())
        val list = b.open.filter { it.id !in pending }
        if (Kds.arrived(seen, list).isNotEmpty()) chime(context)
        seen = b.open.map { it.id }.toSet()
        open = list
        done = b.done
        struck.keys.retainAll(list.map { it.id }.toSet())
        loaded = true
    }

    fun toggleLine(id: String, i: Int) {
        val cur = struck[id].orEmpty()
        struck[id] = if (i in cur) cur - i else cur + i
    }

    /** DONE on a ticket: this screen's lines are made (all of them on a screen with no station). */
    fun bump(t: Ticket) {
        val lines = Kds.mine(t, station)
        if (lines.isEmpty()) return
        val all = lines.size + t.lines_done.size >= t.lines.size
        if (station.isEmpty() && t.lines_done.isEmpty()) { set(t, true); return }
        // A station's part: the ticket stays open for the others (it leaves this screen at once).
        pending += t.id
        val cleared = t.copy(lines_done = (t.lines_done + lines).distinct())
        open = if (all) open.filter { it.id != t.id } else open.map { if (it.id == t.id) cleared else it }
        if (all) done = listOf(cleared) + done
        viewModelScope.launch {
            val r = KitchenRepository.linesDone(t.id, lines, true, null)
            pending -= t.id
            if (r == null) { failed = true; open = (open.filter { it.id != t.id } + t).sortedBy { it.created_at }; done = done.filter { it.id != t.id } }
            else if (r.all_done) readyOnline(t)
        }
    }

    /** Recall: back up on this screen (a station puts back only its own lines). */
    fun recall(t: Ticket) {
        if (station.isEmpty()) { set(t, false); return }
        val lines = Kds.shown(t, station).filter { it in t.lines_done }
        if (lines.isEmpty()) return
        val back = t.copy(lines_done = t.lines_done - lines.toSet(), status = "NEW")
        done = done.filter { it.id != t.id }
        open = (open.filter { it.id != t.id } + back).sortedBy { it.created_at }
        viewModelScope.launch {
            if (KitchenRepository.linesDone(t.id, lines, false, null) == null) failed = true
        }
    }

    /** Sold out from the kitchen: the dish's stock goes to 0, so the counter, QR and online ordering stop selling it. */
    fun markSoldOut(line: KitchenRepository.Line) {
        val id = line.product_id ?: return
        viewModelScope.launch {
            val r = com.goldsky.ssp.payment.InventoryRepository.change(id, com.goldsky.ssp.payment.InventoryRepository.COUNT, 0,
                null, null, com.goldsky.ssp.payment.InventoryRepository.newRef())
            soldOut = line.name to r.ok
        }
    }

    private suspend fun readyOnline(t: Ticket) {
        val orderId = t.order_id ?: return
        val r = com.goldsky.ssp.payment.ArkeOrderRepository.readyById(orderId, t.isUber, null)
        if (com.goldsky.ssp.payment.ArkeOrderRepository.readyNeedsStaff(r)) onlineNotReady = t.online_code ?: "?"
    }

    private fun set(t: Ticket, isDone: Boolean) {
        if (isDone) { pending += t.id; open = open.filter { it.id != t.id }; done = listOf(t) + done }
        else { done = done.filter { it.id != t.id }; open = (open + t).sortedBy { it.created_at } }
        viewModelScope.launch {
            val ok = KitchenRepository.setDone(t.id, isDone, null)
            pending -= t.id
            // An online order: ready for the customer / courier too, as the counter's Ready button does.
            // Not on a recall: an order once ready stays so.
            if (ok && isDone) readyOnline(t)
            if (!ok) {
                failed = true
                // Back where it was; the next read puts everything right anyway.
                if (isDone) { open = (open + t).sortedBy { it.created_at }; done = done.filter { it.id != t.id } }
                else open = open.filter { it.id != t.id }
            }
        }
    }

    private fun chime(context: Context) {
        try {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_PROMPT, 600)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tg.release() }, 900)
        } catch (e: Exception) { /* no sound is better than a crash */ }
    }
}

// ---- Look: sticky notes on a cork board (owner 2026-12-05, after the glass-ui v2 version): each ticket is a
// note in its kind's paper (table lemon, counter rose / take-out peach, pickup sky, delivery lavender, Uber
// mint), its pin and the age written on it go green -> amber (5 min) -> red (10, with a LATE stamp). A ticket
// that comes in while the screen is up is slapped on. Big type, ink on paper, to read from the pass.
private val S = com.goldsky.ssp.feature.retail.sticky.Sticky
/** Ink colours for the age on paper. */
private val InkGood = Color(0xFF2E7D32)
private val InkWatch = Color(0xFFE65100)
private val InkLate = Color(0xFFC62828)
/** A paper label on the cork (header, panels). */
private val Label = Color(0xFFFBF8F1)
/** The counter's "Ready: T4" bar sits on the light counter screens. */
private val ReadyGreen = Color(0xFF1E7F4F)

private fun levelInk(l: Kds.Level) = when (l) {
    Kds.Level.FRESH -> InkGood
    Kds.Level.AMBER -> InkWatch
    Kds.Level.LATE -> InkLate
}
private fun levelPin(l: Kds.Level) = when (l) {
    Kds.Level.FRESH -> S.PinGreen
    Kds.Level.AMBER -> Color(0xFFFB8C00)
    Kds.Level.LATE -> S.PinRed
}

private fun ticketPaper(t: Ticket): Color = when {
    t.kind == "TABLE" -> S.Lemon
    t.isUber -> S.Mint
    t.kind == "ONLINE" && t.delivery -> S.Lavender
    t.kind == "ONLINE" -> S.Sky
    t.takeout -> S.Peach
    else -> S.Rose
}

/** A strip of paper card pinned to the cork: header, panels, toasts. */
private fun Modifier.label(shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(6.dp)): Modifier =
    this.shadow(3.dp, shape).clip(shape).background(Label)

/**
 * The kitchen display: open tickets oldest first, each with its age (green, amber
 * after 5 min, red after 10), DONE takes it off the line; Recall brings back one of
 * the last done; "All day" counts every dish still to make. A cook can tap a line to
 * strike it (this screen only). [onExit] leaves the mode (the caller asks for a manager first).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KitchenDisplayScreen(onExit: () -> Unit) {
    val context = LocalContext.current
    val vm: KitchenViewModel = viewModel()
    LaunchedEffect(Unit) { vm.start(context) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    var showRecall by remember { mutableStateOf(false) }
    /** null = the screen's default: the "All day" list stays up beside the tickets on a wide screen. */
    var allDayChoice by remember { mutableStateOf<Boolean?>(null) }
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 1000
    val showAllDay = allDayChoice ?: wide
    // A station sees only the tickets with something left for it.
    val board = vm.open.filter { Kds.mine(it, vm.station).isNotEmpty() }
    val recallList = Kds.recallable(vm.open, vm.done, vm.station)
    var soldOutAsk by remember { mutableStateOf<KitchenRepository.Line?>(null) }
    val levels = board.map { Kds.level(Kds.ageMs(it, vm.skew, now)) }
    val waiting = levels.count { it == Kds.Level.AMBER }
    val late = levels.count { it == Kds.Level.LATE }
    // Tickets on the board when it first loads just hang; later ones are slapped on.
    val ids = board.map { it.id }.toSet()
    var known by remember { mutableStateOf<Set<String>?>(null) }
    val arrived = known?.let { ids - it }.orEmpty()
    LaunchedEffect(ids, vm.loaded) {
        if (!vm.loaded) return@LaunchedEffect
        if (known == null) known = ids else { delay(1500); known = known.orEmpty() + ids }
    }

    Column(Modifier.fillMaxSize().noteBoard(androidx.compose.ui.graphics.RectangleShape, S.Cork)) {
        // The top bar: a long paper label pinned across the board.
        Row(
            Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp).fillMaxWidth().label()
                .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (vm.offline) InkLate else InkGood))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.kds_title), color = S.Ink, fontSize = 30.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand)
            Spacer(Modifier.width(18.dp))
            if (vm.station.isNotEmpty()) {
                // Which station this screen is: its categories, in marker.
                Text(vm.station.sorted().joinToString(" · "), color = S.StampRed, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 320.dp))
                Spacer(Modifier.width(14.dp))
            }
            KdsCountPill(stringResource(R.string.kds_open_count, board.size), S.Ink)
            if (waiting > 0) { Spacer(Modifier.width(8.dp)); KdsCountPill(stringResource(R.string.kds_waiting_count, waiting), InkWatch) }
            if (late > 0) { Spacer(Modifier.width(8.dp)); KdsCountPill(stringResource(R.string.kds_late_count, late), InkLate) }
            if (vm.offline) {
                Spacer(Modifier.width(14.dp))
                Icon(Icons.Default.WifiOff, null, tint = InkLate)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.kds_offline), color = InkLate, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            Spacer(Modifier.weight(1f))
            KdsHeaderButton(Icons.Default.FormatListNumbered, stringResource(R.string.kds_all_day), selected = showAllDay) { allDayChoice = !showAllDay }
            Spacer(Modifier.width(8.dp))
            KdsHeaderButton(Icons.Default.History, stringResource(R.string.kds_recall), enabled = recallList.isNotEmpty()) { showRecall = true }
            Spacer(Modifier.width(18.dp))
            Text(java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(now)), color = S.Ink, fontSize = 28.sp,
                fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = onExit) { Icon(Icons.Default.ExitToApp, stringResource(R.string.kds_exit), tint = S.InkSoft) }
        }

        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (!vm.loaded) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (vm.offline) Text(stringResource(R.string.kds_offline), color = Label, fontSize = 22.sp)
                        else CircularProgressIndicator(color = Label)
                    }
                } else if (board.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        StickyNote(S.Mint, "kds-empty", Modifier.width(420.dp), pin = S.PinGreen) {
                            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Default.Check, null, tint = InkGood, modifier = Modifier.size(56.dp))
                                Spacer(Modifier.height(10.dp))
                                Text(stringResource(R.string.kds_empty_title), color = S.Ink, fontSize = 34.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand)
                                Spacer(Modifier.height(4.dp))
                                Text(stringResource(R.string.kds_empty), color = S.InkSoft, fontSize = 18.sp)
                            }
                        }
                    }
                } else {
                    LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Adaptive(minSize = 280.dp),
                        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalItemSpacing = 8.dp,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        staggeredItems(board, key = { it.id }) { t ->
                            KdsTicketCard(t, Kds.ageMs(t, vm.skew, now), vm.skew, vm.struck[t.id].orEmpty(), slap = t.id in arrived,
                                station = vm.station, onLine = { i -> vm.toggleLine(t.id, i) }, onDone = { vm.bump(t) },
                                onSoldOut = { soldOutAsk = it })
                        }
                    }
                }
            }
            if (showAllDay) KdsAllDayPanel(
                Kds.allDay(board, vm.struck, vm.station),
                toMake = Kds.toMake(board, vm.struck, vm.station),
                late = late,
                avgMs = Kds.averageAgeMs(board.map { Kds.ageMs(it, vm.skew, now) })
            )
        }
    }

    if (showRecall) {
        Dialog(onDismissRequest = { showRecall = false }) {
            Column(Modifier.noteBoard(RoundedCornerShape(18.dp), S.Cork).padding(18.dp).widthIn(min = 420.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.kds_recall_title), color = Label, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showRecall = false }) { Text(stringResource(R.string.kds_close), color = Label, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
                // The tickets just taken down, as a pile: tap one to put it back up.
                LazyColumn(Modifier.heightIn(max = 460.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp)) {
                    items(recallList, key = { it.id }) { t ->
                        StickyNote(ticketPaper(t), t.id, compactLay = true, onClick = { vm.recall(t); showRecall = false }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                KdsKindIcon(t, 30.dp)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(ticketTitle(t), color = S.Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand)
                                        Kds.localTime(t.done_at, vm.skew)?.let {
                                            Spacer(Modifier.width(10.dp))
                                            Text(stringResource(R.string.kds_done_at, it), color = S.InkSoft, fontSize = 14.sp)
                                        }
                                    }
                                    Text(Kds.shown(t, vm.station).joinToString(", ") { "${t.lines[it].quantity}× ${t.lines[it].name}" }, color = S.InkSoft, fontSize = 14.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Spacer(Modifier.width(8.dp))
                                Icon(Icons.Default.Undo, null, tint = S.Ink, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.kds_recall), color = S.Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
    soldOutAsk?.let { line ->
        Dialog(onDismissRequest = { soldOutAsk = null }) {
            Column(Modifier.label(RoundedCornerShape(8.dp)).padding(24.dp).widthIn(min = 380.dp, max = 520.dp)) {
                Text(stringResource(R.string.kds_sold_out_title, line.name), color = S.Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.kds_sold_out_hint), color = S.InkSoft, fontSize = 16.sp)
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(50)).border(1.5.dp, S.Ink.copy(alpha = 0.6f), RoundedCornerShape(50))
                        .clickable { soldOutAsk = null }, contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.kds_cancel), color = S.Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(50)).background(InkLate)
                        .clickable { vm.markSoldOut(line); soldOutAsk = null }, contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.kds_sold_out), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
    vm.soldOut?.let { (name, ok) ->
        LaunchedEffect(name, ok) { delay(5000); vm.soldOut = null }
        Box(Modifier.fillMaxSize().padding(top = 96.dp, start = 24.dp, end = 24.dp), contentAlignment = Alignment.TopCenter) {
            Row(Modifier.label().clickable { vm.soldOut = null }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (ok) Icons.Default.Check else Icons.Default.WifiOff, null, tint = if (ok) InkGood else InkLate)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(if (ok) R.string.kds_sold_out_done else R.string.kds_sold_out_failed, name),
                    color = if (ok) InkGood else InkLate, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
    vm.onlineNotReady?.let { code ->
        LaunchedEffect(code) { delay(8000); vm.onlineNotReady = null }
        Box(Modifier.fillMaxSize().padding(top = 96.dp, start = 24.dp, end = 24.dp), contentAlignment = Alignment.TopCenter) {
            Row(Modifier.label().clickable { vm.onlineNotReady = null }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, null, tint = InkWatch)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.kds_online_not_ready, code), color = InkWatch, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
    if (vm.failed) {
        LaunchedEffect(Unit) { delay(3000); vm.failed = false }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.BottomCenter) {
            Row(Modifier.label().padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.WifiOff, null, tint = InkLate)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.kds_not_saved), color = InkLate, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** A count written on the label, boxed in pen. */
@Composable
private fun KdsCountPill(text: String, ink: Color) {
    Box(Modifier.border(1.5.dp, ink.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 3.dp)) {
        Text(text, color = ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

/** A button on the label; selected = inked in. */
@Composable
private fun KdsHeaderButton(icon: ImageVector, label: String, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    val fg = when { !enabled -> S.InkSoft.copy(alpha = 0.4f); selected -> Color.White; else -> S.Ink }
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(if (selected) S.Ink else Color.Transparent)
            .border(1.5.dp, if (enabled) S.Ink.copy(alpha = 0.6f) else S.InkSoft.copy(alpha = 0.25f), RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

/** Every dish still to make, most first, on a long paper list pinned beside the tickets. */
@Composable
private fun KdsAllDayPanel(rows: List<Pair<String, Int>>, toMake: Int, late: Int, avgMs: Long) {
    Column(Modifier.padding(top = 10.dp, end = 14.dp, bottom = 14.dp).width(300.dp).fillMaxHeight().label(RoundedCornerShape(3.dp))
        .padding(horizontal = 18.dp, vertical = 14.dp)) {
        // Three numbers the pass reads first: portions to make, tickets late, the average wait.
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            KdsStat("$toMake", stringResource(R.string.kds_stat_todo), S.Ink, Modifier.weight(1f))
            KdsStat("$late", stringResource(R.string.kds_stat_late), if (late > 0) InkLate else S.Ink, Modifier.weight(1f))
            KdsStat(Kds.clock(avgMs), stringResource(R.string.kds_stat_avg), levelInk(Kds.level(avgMs)), Modifier.weight(1.2f))
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(S.Ink.copy(alpha = 0.25f)))
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.kds_all_day), color = S.Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand)
        Spacer(Modifier.height(6.dp))
        if (rows.isEmpty()) Text(stringResource(R.string.kds_all_day_empty), color = S.InkSoft, fontSize = 16.sp)
        LazyColumn {
            items(rows, key = { it.first }) { (name, qty) ->
                Column {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("$qty", color = InkLate, fontSize = 28.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand, modifier = Modifier.width(48.dp))
                        Text(name, color = S.Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                    // ruled paper
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x332F6DB5)))
                }
            }
        }
    }
}

@Composable
private fun KdsStat(value: String, label: String, ink: Color, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = ink, fontSize = 30.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand, maxLines = 1)
        Text(label, color = S.InkSoft, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** "#012", "T5", "A12", "39F42" (the kind is its icon, the platform its own badge). */
@Composable
private fun ticketTitle(t: Ticket): String = when (t.kind) {
    "TABLE" -> t.table_name ?: "?"   // the table icon says it is a table
    "ONLINE" -> t.online_code ?: (t.platform ?: "?")
    else -> "#%03d".format(t.number ?: 0)
}

@Composable
private fun ticketSubtitle(t: Ticket): String = when (t.kind) {
    "TABLE" -> listOfNotNull(
        if ((t.round ?: 1) > 1) stringResource(R.string.kds_round, t.round ?: 1) else null,
        t.guests?.let { stringResource(R.string.kds_guests, it) }
    ).joinToString(" · ")
    "ONLINE" -> listOfNotNull(
        stringResource(if (t.delivery) R.string.kds_delivery else R.string.kds_pickup),
        t.customer
    ).joinToString(" · ")
    else -> listOfNotNull(stringResource(if (t.takeout) R.string.kds_takeout else R.string.kds_dine_in), t.staff_name).joinToString(" · ")
}

/** The kind as a small ink icon. */
@Composable
private fun KdsKindIcon(t: Ticket, size: androidx.compose.ui.unit.Dp) {
    val icon = when {
        t.kind == "TABLE" -> Icons.Default.TableRestaurant
        t.kind == "ONLINE" && t.delivery -> Icons.Default.DeliveryDining
        t.kind == "ONLINE" -> Icons.Default.ShoppingBag
        t.takeout -> Icons.Default.TakeoutDining
        else -> Icons.Default.Restaurant
    }
    Icon(icon, null, tint = S.Ink.copy(alpha = 0.75f), modifier = Modifier.size(size))
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun KdsTicketCard(
    t: Ticket, ageMs: Long, skew: Long, struck: Set<Int>, slap: Boolean, station: Set<String>,
    onLine: (Int) -> Unit, onDone: () -> Unit, onSoldOut: (KitchenRepository.Line) -> Unit
) {
    val shown = Kds.shown(t, station)
    val mine = Kds.mine(t, station)
    val level = Kds.level(ageMs)
    val ink = levelInk(level)
    val isNew = ageMs < 45_000
    Box {
        StickyNote(
            ticketPaper(t), t.id, pin = levelPin(level), slap = slap,
            tape = t.scheduled_for?.let { stringResource(R.string.kds_scheduled, it) } ?: if (isNew) stringResource(R.string.kds_new) else null,
            curl = !t.note.isNullOrBlank()
        ) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                KdsKindIcon(t, 30.dp)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(ticketTitle(t), color = S.Ink, fontSize = 38.sp, fontWeight = FontWeight.Bold, fontFamily = S.Hand,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = ticketSubtitle(t)
                    if (sub.isNotBlank()) Text(sub, color = S.InkSoft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(6.dp))
                Column(horizontalAlignment = Alignment.End) {
                    // Time left before it is late, circled in pen in the colour it has reached; then how long it has
                    // waited and when it came in.
                    val limit = Kds.RED_MIN * 60_000L
                    val (min, frac) = com.goldsky.ssp.feature.retail.sticky.countdown(ageMs, limit, limit)
                    com.goldsky.ssp.feature.retail.sticky.CountdownRing(min, frac, ink,
                        stringResource(if (min < 0) R.string.sticky_over else R.string.sticky_left), size = 62.dp)
                    Text(listOfNotNull(Kds.clock(ageMs), Kds.localTime(t.created_at, skew)).joinToString(" · "),
                        color = S.InkSoft, fontSize = 13.sp, maxLines = 1)
                    // Late: a red stamp under the time, seen from across the kitchen.
                    if (level == Kds.Level.LATE) Stamp(stringResource(R.string.kds_late_stamp), InkLate, Modifier.padding(top = 4.dp), tilt = 8f)
                }
            }
            if (t.isUber) Stamp("UBER EATS", Color(0xFF111111), Modifier.padding(bottom = 4.dp), tilt = -4f)
            else if (t.kind == "ONLINE" && t.platform != null) Stamp((t.platform ?: "").uppercase(), S.Ink, Modifier.padding(bottom = 4.dp), tilt = -4f)
            // A pencil rule, then the dishes.
            Box(Modifier.padding(vertical = 6.dp).fillMaxWidth().height(1.dp).background(S.Ink.copy(alpha = 0.18f)))
            Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                shown.forEach { i ->
                    val line = t.lines[i]
                    // Struck here, or already cleared by another station.
                    val cleared = i in t.lines_done
                    val off = i in struck || cleared
                    val a = if (off) 0.4f else 1f
                    // Tap: strike it (this screen). Hold: sold out (the dish has a product to mark).
                    Row(Modifier.fillMaxWidth().combinedClickable(
                        enabled = !cleared,
                        onClick = { onLine(i) },
                        onLongClick = if (line.product_id != null) ({ onSoldOut(line) }) else null
                    ).padding(vertical = 5.dp)) {
                        // The quantity circled in pen (2+ in red, so it isn't missed); struck lines get a tick.
                        Box(Modifier.size(34.dp).border(2.dp, (if (line.quantity > 1 && !off) InkLate else S.Ink).copy(alpha = 0.75f * a), CircleShape),
                            contentAlignment = Alignment.Center) {
                            if (off) Icon(Icons.Default.Check, null, tint = InkGood, modifier = Modifier.size(24.dp))
                            else Text("${line.quantity}", color = if (line.quantity > 1) InkLate else S.Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(line.name, color = S.Ink.copy(alpha = a), fontSize = 21.sp, fontWeight = FontWeight.Bold,
                                textDecoration = if (off) TextDecoration.LineThrough else null)
                            line.options.forEach { Text("+ $it", color = S.InkSoft.copy(alpha = a), fontSize = 16.sp) }
                            line.note?.let { KdsNote(it, a) }
                        }
                    }
                }
                t.note?.takeIf { it.isNotBlank() }?.let {
                    val allergy = Kds.isAllergy(it)
                    // The order's note under a stroke of highlighter; allergies in red marker.
                    Row(Modifier.padding(top = 6.dp).fillMaxWidth().background(if (allergy) Color(0x33E53935) else Color(0x66FFF176), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (allergy) Icons.Default.Warning else Icons.Default.StickyNote2, null, tint = if (allergy) InkLate else S.Ink, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(it, color = if (allergy) InkLate else S.Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(50)).background(S.Ink).clickable(onClick = onDone),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(8.dp))
                // "DONE · 6": how many portions this button says are made.
                Text(stringResource(R.string.kds_done_n, mine.sumOf { t.lines[it].quantity }), color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
                val struckMine = mine.count { it in struck }
                if (struckMine > 0 && struckMine < mine.size) {
                    Spacer(Modifier.width(10.dp))
                    Text("$struckMine/${mine.size}", fontSize = 16.sp, color = Color.White.copy(alpha = 0.6f), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun KdsNote(note: String, alpha: Float) {
    if (Kds.isAllergy(note)) Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Warning, null, tint = InkLate.copy(alpha = alpha), modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(note, color = InkLate.copy(alpha = alpha), fontSize = 17.sp, fontWeight = FontWeight.Bold)
    } else Text("* $note", color = S.Ink.copy(alpha = alpha), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

/**
 * Settings > Kitchen display (restaurants): this terminal becomes the kitchen screen,
 * and whether tickets also print. [onEnter] switches this terminal over.
 */
@Composable
fun KitchenDisplaySettings(onEnter: (() -> Unit)?) {
    var paper by remember { mutableStateOf(com.goldsky.ssp.payment.DeviceRepository.isKitchenPaper()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.kds_settings_hint), style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.kds_paper), fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.kds_paper_hint), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = paper, onCheckedChange = { paper = it; com.goldsky.ssp.payment.DeviceRepository.persistKitchenPaper(it) })
        }
        KitchenStationSetting()
        if (onEnter != null) {
            Button(onClick = onEnter) { Text(stringResource(R.string.kds_use_this_terminal)) }
        }
    }
}


/**
 * The counter's side of the kitchen display: tickets the kitchen bumped show as
 * "#012 ready" chips (with a chime) until staff tap them away. Restaurants only;
 * polled every 5 s while the counter is signed in.
 */
class KitchenReadyWatch : ViewModel() {
    val ready = androidx.compose.runtime.mutableStateListOf<Ticket>()
    private val seen = mutableSetOf<String>()
    private var cursor: String? = null
    private var job: Job? = null

    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = viewModelScope.launch {
            while (isActive) {
                val r = KitchenRepository.ready(cursor)
                if (r != null) {
                    // From the first answer on only: what was bumped before this counter looked isn't news.
                    val fresh = if (cursor == null) emptyList() else r.ready.filter { it.id !in seen }
                    r.ready.forEach { seen += it.id }
                    if (fresh.isNotEmpty()) {
                        ready.addAll(fresh)
                        while (ready.size > 12) ready.removeAt(0)
                        chime(app)
                    }
                    // A little before the server's now, so a bump saved during this read isn't missed (seen stops repeats).
                    cursor = KdsReady.cursorBefore(r.now, 15_000) ?: cursor
                }
                delay(5000)
            }
        }
    }

    fun dismiss(t: Ticket) { ready.removeAll { it.id == t.id } }

    private fun chime(context: Context) {
        try {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 90)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 500)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tg.release() }, 800)
        } catch (e: Exception) { }
    }
}

object KdsReady {
    /** [iso] minus [ms], as an ISO time the server reads; null if [iso] can't be read. */
    fun cursorBefore(iso: String?, ms: Long): String? {
        val t = iso?.let { DayReportRepository.parseIsoMillis(it) } ?: return null
        val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return f.format(java.util.Date(t - ms))
    }
}

/** The chips of [KitchenReadyWatch]; nothing when no ticket is waiting to be called. */
@Composable
fun KitchenReadyBar() {
    if (com.goldsky.ssp.payment.DeviceRepository.getBusinessType() == com.goldsky.ssp.payment.DeviceRepository.BusinessType.RETAIL) return
    val context = LocalContext.current
    val watch: KitchenReadyWatch = viewModel()
    LaunchedEffect(Unit) { watch.start(context) }
    if (watch.ready.isEmpty()) return
    androidx.compose.foundation.lazy.LazyRow(
        modifier = Modifier.fillMaxWidth().background(ReadyGreen.copy(alpha = 0.12f)),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item { Text(stringResource(R.string.kds_ready_bar), color = ReadyGreen, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
        items(watch.ready, key = { it.id }) { t ->
            Row(
                Modifier.clip(RoundedCornerShape(20.dp)).background(ReadyGreen).clickable { watch.dismiss(t) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (t.kind == "TABLE") stringResource(R.string.kds_table, t.table_name ?: "?") else ticketTitle(t), color = Color.White, fontWeight = FontWeight.Black, fontSize = 18.sp)
                val sub = ticketSubtitle(t)
                if (sub.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(sub, color = Color.White, fontSize = 14.sp, maxLines = 1)
                }
                Spacer(Modifier.width(8.dp))
                Text("✕", color = Color.White, fontSize = 16.sp)
            }
        }
    }
}

/**
 * Kitchen station: which menu categories this kitchen display shows (none = all). One screen per station
 * (hot / cold / noodles / bar); each clears its own lines, the ticket is done when every line is.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun KitchenStationSetting() {
    var chosen by remember { mutableStateOf(com.goldsky.ssp.payment.DeviceRepository.getKitchenStation()) }
    var categories by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(Unit) {
        categories = com.goldsky.ssp.payment.InventoryRepository.list()
            ?.mapNotNull { it.category?.trim()?.ifBlank { null } }?.distinct()?.sorted() ?: emptyList()
    }
    fun save(next: Set<String>) { chosen = next; com.goldsky.ssp.payment.DeviceRepository.persistKitchenStation(next) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.kds_station), fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.kds_station_hint), style = MaterialTheme.typography.bodySmall)
        val list = categories
        if (list == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = chosen.isEmpty(), onClick = { save(emptySet()) }, label = { Text(stringResource(R.string.kds_station_all)) })
            // A category this screen was set to but no product has any more stays listed, so it can be taken off.
            (list + chosen).distinct().sorted().forEach { c ->
                FilterChip(selected = c in chosen, onClick = { save(if (c in chosen) chosen - c else chosen + c) }, label = { Text(c) })
            }
        }
    }
}
