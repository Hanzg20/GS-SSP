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

    /** "All day": how many of each dish the open tickets still need, most first (same name + options = same dish; struck lines are made). */
    fun allDay(open: List<Ticket>, struck: Map<String, Set<Int>> = emptyMap()): List<Pair<String, Int>> =
        open.flatMap { t -> t.lines.filterIndexed { i, _ -> i !in struck[t.id].orEmpty() } }
            .groupBy { (listOf(it.name) + it.options).joinToString(" + ") }
            .map { (k, v) -> k to v.sumOf { it.quantity } }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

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
    /** Lines a cook struck through, per ticket: this screen only, gone with the ticket. */
    val struck = mutableStateMapOf<String, Set<Int>>()
    private var seen: Set<String>? = null
    /** Bumped here, not yet confirmed by the server: kept off the line meanwhile. */
    private val pending = mutableSetOf<String>()
    private var job: Job? = null

    fun start(context: Context) {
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

    fun bump(t: Ticket) = set(t, true)
    fun recall(t: Ticket) = set(t, false)

    private fun set(t: Ticket, isDone: Boolean) {
        if (isDone) { pending += t.id; open = open.filter { it.id != t.id }; done = listOf(t) + done }
        else { done = done.filter { it.id != t.id }; open = (open + t).sortedBy { it.created_at } }
        viewModelScope.launch {
            val ok = KitchenRepository.setDone(t.id, isDone, null)
            pending -= t.id
            // An online order: ready for the customer / courier too, as the counter's Ready button does.
            // Not on a recall: an order once ready stays so.
            val orderId = t.order_id
            if (ok && isDone && orderId != null) {
                val r = com.goldsky.ssp.payment.ArkeOrderRepository.readyById(orderId, t.isUber, null)
                if (com.goldsky.ssp.payment.ArkeOrderRepository.readyNeedsStaff(r)) onlineNotReady = t.online_code ?: "?"
            }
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

// ---- Look: glass-ui v2, Night (owner 2026-12-05: "glass v2", frosted glass). Values are glass-ui's night
// tokens (gs-ssp-cmp/src/glass/tokens.css): panels rgba(16,19,27,.62) with a white .10 edge, tiles, pill
// buttons, the white "main" button, good / watch / act. Compose can't blur what is behind a view below
// Android 12, so the glass sits on a soft, already-blurred scene (gradient + three glows): the same look,
// on every terminal.
private val GlScene = Color(0xFF0A0D14)
private val GlPanel = Color(0x9E10131B)          // --lk-panel  rgba(16,19,27,.62)
private val GlTile = Color(0xB81E222D)           // --lk-tile, a little clearer so the glow shows through
private val GlEdge = Color(0x1AFFFFFF)           // --lk-panel-edge rgba(255,255,255,.10)
private val GlHairline = Color(0x24FFFFFF)       // --lk-hairline .14
private val GlSoft = Color(0x14FFFFFF)           // --lk-soft .08
private val GlText1 = Color(0xFFF5F5F7)
private val GlText2 = Color(0xFFC9CBD3)
private val GlText3 = Color(0xFFA3A6B1)
private val GlMain = Color(0xFFFFFFFF)           // --lk-main (night)
private val GlMainText = Color(0xFF0A0A0B)
private val GlAccent = Color(0xFF7AA7FF)         // --lk-accent / people
private val GlCrew = Color(0xFF9AA3FF)
private val GlRoute = Color(0xFF3CC9B8)
private val GlDay = Color(0xFFB49CFF)
private val GlGood = Color(0xFF4ADE80)
private val GlWatch = Color(0xFFFBBF24)
private val GlAct = Color(0xFFFF8A80)
/** The counter's "Ready: T4" bar sits on the light counter screens, not on the glass. */
private val ReadyGreen = Color(0xFF1E7F4F)
private val GlPanelShape = RoundedCornerShape(28.dp)   // --lk-radius-panel
private val GlTileShape = RoundedCornerShape(18.dp)    // --lk-radius-tile

private fun levelColor(l: Kds.Level) = when (l) {
    Kds.Level.FRESH -> GlGood
    Kds.Level.AMBER -> GlWatch
    Kds.Level.LATE -> GlAct
}

/** The night scene behind the glass: deep blue-black and three soft glows (accent, violet, teal). */
private fun Modifier.glassScene(): Modifier = this.background(GlScene).drawBehind {
    val w = size.width; val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0E1424), Color(0xFF0A0D14), Color(0xFF0C1018))))
    drawCircle(Brush.radialGradient(listOf(GlAccent.copy(alpha = 0.26f), Color.Transparent), Offset(w * 0.12f, h * 0.05f), w * 0.55f), w * 0.55f, Offset(w * 0.12f, h * 0.05f))
    drawCircle(Brush.radialGradient(listOf(GlDay.copy(alpha = 0.20f), Color.Transparent), Offset(w * 0.88f, h * 0.30f), w * 0.45f), w * 0.45f, Offset(w * 0.88f, h * 0.30f))
    drawCircle(Brush.radialGradient(listOf(GlRoute.copy(alpha = 0.16f), Color.Transparent), Offset(w * 0.45f, h * 1.05f), w * 0.5f), w * 0.5f, Offset(w * 0.45f, h * 1.05f))
}

/** A glass surface: translucent fill, a hairline edge, and the light catching its top edge. */
private fun Modifier.glass(shape: androidx.compose.ui.graphics.Shape, fill: Color = GlPanel, edge: Color = GlEdge, edgeWidth: androidx.compose.ui.unit.Dp = 1.dp): Modifier =
    this.clip(shape).background(fill)
        .background(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.07f), 0.18f to Color.Transparent))
        .border(edgeWidth, edge, shape)

/**
 * The kitchen display: open tickets oldest first, each with its age (green, amber
 * after 5 min, red after 10), DONE takes it off the line; Recall brings back one of
 * the last done; "All day" counts every dish still to make. A cook can tap a line to
 * strike it (this screen only). Big type, to read from the pass. [onExit] leaves
 * the mode (the caller asks for a manager first).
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
    var showAllDay by remember { mutableStateOf(false) }
    val levels = vm.open.map { Kds.level(Kds.ageMs(it, vm.skew, now)) }
    val waiting = levels.count { it == Kds.Level.AMBER }
    val late = levels.count { it == Kds.Level.LATE }

    Column(Modifier.fillMaxSize().glassScene()) {
        // The top bar: a floating glass panel.
        Row(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp).fillMaxWidth().glass(GlPanelShape)
                .padding(start = 22.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (vm.offline) GlAct else GlGood))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.kds_title), color = GlText1, fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp)
            Spacer(Modifier.width(18.dp))
            KdsCountPill(stringResource(R.string.kds_open_count, vm.open.size), GlText1, GlSoft)
            if (waiting > 0) { Spacer(Modifier.width(8.dp)); KdsCountPill(stringResource(R.string.kds_waiting_count, waiting), GlWatch, GlWatch.copy(alpha = 0.16f)) }
            if (late > 0) { Spacer(Modifier.width(8.dp)); KdsCountPill(stringResource(R.string.kds_late_count, late), GlAct, GlAct.copy(alpha = 0.18f)) }
            if (vm.offline) {
                Spacer(Modifier.width(14.dp))
                Icon(Icons.Default.WifiOff, null, tint = GlAct)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.kds_offline), color = GlAct, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            Spacer(Modifier.weight(1f))
            KdsHeaderButton(Icons.Default.FormatListNumbered, stringResource(R.string.kds_all_day), selected = showAllDay) { showAllDay = !showAllDay }
            Spacer(Modifier.width(8.dp))
            KdsHeaderButton(Icons.Default.History, stringResource(R.string.kds_recall), enabled = vm.done.isNotEmpty()) { showRecall = true }
            Spacer(Modifier.width(18.dp))
            Text(java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(now)), color = GlText1, fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp)
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = onExit) { Icon(Icons.Default.ExitToApp, stringResource(R.string.kds_exit), tint = GlText3) }
        }

        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (!vm.loaded) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (vm.offline) Text(stringResource(R.string.kds_offline), color = GlAct, fontSize = 22.sp)
                        else CircularProgressIndicator(color = GlAccent)
                    }
                } else if (vm.open.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(Modifier.glass(GlPanelShape).padding(horizontal = 56.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(84.dp).clip(CircleShape).background(GlGood.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Check, null, tint = GlGood, modifier = Modifier.size(48.dp))
                            }
                            Spacer(Modifier.height(18.dp))
                            Text(stringResource(R.string.kds_empty_title), color = GlText1, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(6.dp))
                            Text(stringResource(R.string.kds_empty), color = GlText3, fontSize = 18.sp)
                        }
                    }
                } else {
                    LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Adaptive(minSize = 280.dp),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalItemSpacing = 16.dp,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        staggeredItems(vm.open, key = { it.id }) { t ->
                            KdsTicketCard(t, Kds.ageMs(t, vm.skew, now), vm.skew, vm.struck[t.id].orEmpty(),
                                onLine = { i -> vm.toggleLine(t.id, i) }, onDone = { vm.bump(t) })
                        }
                    }
                }
            }
            if (showAllDay) KdsAllDayPanel(Kds.allDay(vm.open, vm.struck))
        }
    }

    if (showRecall) {
        Dialog(onDismissRequest = { showRecall = false }) {
            Column(Modifier.glass(GlPanelShape, fill = Color(0xEB161A24)).padding(22.dp).widthIn(min = 400.dp)) {
                Text(stringResource(R.string.kds_recall_title), color = GlText1, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(vm.done, key = { it.id }) { t ->
                        Row(
                            Modifier.fillMaxWidth().clip(GlTileShape).background(GlSoft)
                                .clickable { vm.recall(t); showRecall = false }.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            KdsKindIcon(t, 40.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(ticketTitle(t), color = GlText1, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                    Kds.localTime(t.done_at, vm.skew)?.let {
                                        Spacer(Modifier.width(10.dp))
                                        Text(stringResource(R.string.kds_done_at, it), color = GlText3, fontSize = 14.sp)
                                    }
                                }
                                Text(t.lines.joinToString(", ") { "${it.quantity}× ${it.name}" }, color = GlText3, fontSize = 14.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(10.dp))
                            Row(Modifier.clip(RoundedCornerShape(50)).background(GlAccent.copy(alpha = 0.16f)).padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Undo, null, tint = GlAccent, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.kds_recall), color = GlAccent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Box(Modifier.align(Alignment.End).clip(RoundedCornerShape(50)).background(GlSoft).clickable { showRecall = false }
                    .padding(horizontal = 22.dp, vertical = 10.dp)) {
                    Text(stringResource(R.string.kds_close), color = GlText1, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    vm.onlineNotReady?.let { code ->
        LaunchedEffect(code) { delay(8000); vm.onlineNotReady = null }
        Box(Modifier.fillMaxSize().padding(top = 96.dp, start = 24.dp, end = 24.dp), contentAlignment = Alignment.TopCenter) {
            Row(Modifier.glass(RoundedCornerShape(50), fill = Color(0xE6302610), edge = GlWatch.copy(alpha = 0.5f)).clickable { vm.onlineNotReady = null }
                .padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, null, tint = GlWatch)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.kds_online_not_ready, code), color = GlWatch, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    if (vm.failed) {
        LaunchedEffect(Unit) { delay(3000); vm.failed = false }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.BottomCenter) {
            Row(Modifier.glass(RoundedCornerShape(50), fill = Color(0xE6361A1A), edge = GlAct.copy(alpha = 0.5f)).padding(horizontal = 22.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.WifiOff, null, tint = GlAct)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.kds_not_saved), color = GlAct, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun KdsCountPill(text: String, fg: Color, bg: Color) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 14.dp, vertical = 5.dp)) {
        Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** glass-ui's .btn: a soft pill; selected = the white main button. */
@Composable
private fun KdsHeaderButton(icon: ImageVector, label: String, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    val fg = when { !enabled -> GlText3.copy(alpha = 0.45f); selected -> GlMainText; else -> GlText1 }
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(if (selected) GlMain else GlSoft)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Every dish still to make, most first: what to fire in one go. */
@Composable
private fun KdsAllDayPanel(rows: List<Pair<String, Int>>) {
    Column(Modifier.padding(top = 16.dp, end = 16.dp, bottom = 16.dp).width(300.dp).fillMaxHeight().glass(GlPanelShape).padding(20.dp)) {
        Text(stringResource(R.string.kds_all_day), color = GlText1, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        if (rows.isEmpty()) Text(stringResource(R.string.kds_all_day_empty), color = GlText3, fontSize = 16.sp)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { it.first }) { (name, qty) ->
                Row(Modifier.fillMaxWidth().clip(GlTileShape).background(GlSoft).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("$qty", color = GlAccent, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(44.dp))
                    Text(name, color = GlText1, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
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

/** glass-ui's .ic: the icon on a 12 % wash of its own colour, a rounded square. */
@Composable
private fun KdsKindIcon(t: Ticket, size: androidx.compose.ui.unit.Dp) {
    val (icon, tint) = when {
        t.kind == "TABLE" -> Icons.Default.TableRestaurant to GlWatch
        t.kind == "ONLINE" && t.delivery -> Icons.Default.DeliveryDining to GlDay
        t.kind == "ONLINE" -> Icons.Default.ShoppingBag to GlAccent
        t.takeout -> Icons.Default.TakeoutDining to GlRoute
        else -> Icons.Default.Restaurant to GlCrew
    }
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.56f))
    }
}

@Composable
private fun KdsTicketCard(t: Ticket, ageMs: Long, skew: Long, struck: Set<Int>, onLine: (Int) -> Unit, onDone: () -> Unit) {
    val level = Kds.level(ageMs)
    val color = levelColor(level)
    // A late ticket's edge breathes, so it is seen from across the kitchen.
    val pulse = if (level == Kds.Level.LATE) {
        val tr = rememberInfiniteTransition(label = "late")
        tr.animateFloat(0.35f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "late").value
    } else 1f
    val isNew = ageMs < 45_000
    val edge = when (level) { Kds.Level.FRESH -> GlEdge; Kds.Level.AMBER -> color.copy(alpha = 0.75f); Kds.Level.LATE -> color.copy(alpha = pulse) }
    Column(Modifier.glass(GlPanelShape, fill = GlTile, edge = edge, edgeWidth = if (level == Kds.Level.FRESH) 1.dp else 2.dp)
        // the age's colour glowing in from the top
        .background(Brush.verticalGradient(0f to color.copy(alpha = if (level == Kds.Level.FRESH) 0.10f else 0.20f), 0.35f to Color.Transparent))
        .padding(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp, top = 2.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            KdsKindIcon(t, 46.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(ticketTitle(t), color = GlText1, fontSize = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isNew) { KdsTag(stringResource(R.string.kds_new), GlMainText, GlAccent); Spacer(Modifier.width(6.dp)) }
                    if (t.isUber) { KdsTag("Uber Eats", Color.White, Color.Black, BorderStroke(1.dp, Color(0xFF06C167))); Spacer(Modifier.width(6.dp)) }
                    else if (t.kind == "ONLINE" && t.platform != null) { KdsTag(t.platform ?: "", GlText1, GlSoft); Spacer(Modifier.width(6.dp)) }
                    val sub = ticketSubtitle(t)
                    if (sub.isNotBlank()) Text(sub, color = GlText2, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Box(Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.18f)).border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Text(Kds.clock(ageMs), color = color, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                }
                Kds.localTime(t.created_at, skew)?.let { Text(it, color = GlText3, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp, end = 4.dp)) }
            }
        }
        t.scheduled_for?.let {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(GlTileShape).background(GlWatch.copy(alpha = 0.14f))
                .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Schedule, null, tint = GlWatch, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.kds_scheduled, it), color = GlWatch, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        // The dishes, on a tile inside the glass.
        Column(Modifier.fillMaxWidth().clip(GlTileShape).background(Color(0x0FFFFFFF)).heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState()).padding(6.dp)) {
            t.lines.forEachIndexed { i, line ->
                val off = i in struck
                val a = if (off) 0.38f else 1f
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onLine(i) }.padding(horizontal = 8.dp, vertical = 7.dp)) {
                    Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(if (line.quantity > 1 && !off) GlAccent else GlSoft),
                        contentAlignment = Alignment.Center) {
                        if (off) Icon(Icons.Default.Check, null, tint = GlGood, modifier = Modifier.size(22.dp))
                        else Text("${line.quantity}", color = if (line.quantity > 1) GlMainText else GlText1, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(line.name, color = GlText1.copy(alpha = a), fontSize = 21.sp, fontWeight = FontWeight.SemiBold,
                            textDecoration = if (off) TextDecoration.LineThrough else null)
                        line.options.forEach { Text("+ $it", color = GlText2.copy(alpha = a), fontSize = 16.sp) }
                        line.note?.let { KdsNote(it, a) }
                    }
                }
            }
            t.note?.takeIf { it.isNotBlank() }?.let {
                val allergy = Kds.isAllergy(it)
                val c = if (allergy) GlAct else GlWatch
                Row(Modifier.padding(4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.copy(alpha = 0.14f)).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (allergy) Icons.Default.Warning else Icons.Default.StickyNote2, null, tint = c, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(it, color = c, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        // glass-ui's main button: white pill, dark text.
        Row(
            Modifier.fillMaxWidth().height(60.dp).clip(RoundedCornerShape(50)).background(GlMain).clickable(onClick = onDone),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Check, null, tint = GlMainText, modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.kds_done), color = GlMainText, fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
            if (struck.isNotEmpty() && struck.size < t.lines.size) {
                Spacer(Modifier.width(10.dp))
                Text("${struck.size}/${t.lines.size}", fontSize = 16.sp, color = GlMainText.copy(alpha = 0.5f), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun KdsTag(text: String, fg: Color, bg: Color, border: BorderStroke? = null) {
    Surface(color = bg, shape = RoundedCornerShape(50), border = border) {
        Text(text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

@Composable
private fun KdsNote(note: String, alpha: Float) {
    if (Kds.isAllergy(note)) Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Warning, null, tint = GlAct.copy(alpha = alpha), modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(note, color = GlAct.copy(alpha = alpha), fontSize = 17.sp, fontWeight = FontWeight.Bold)
    } else Text("* $note", color = GlWatch.copy(alpha = alpha), fontSize = 16.sp)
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
