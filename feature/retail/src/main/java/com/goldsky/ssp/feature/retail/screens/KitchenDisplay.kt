package com.goldsky.ssp.feature.retail.screens

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
        loaded = true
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

private val KdsBackground = Color(0xFF0F141C)
private val KdsCard = Color(0xFF1B2330)
private val KdsText = Color(0xFFF2F4F7)
private val KdsMuted = Color(0xFF9AA4B2)
private val KdsGreen = Color(0xFF1E7F4F)
private val KdsAmber = Color(0xFFC98A00)
private val KdsRed = Color(0xFFC62828)
private val KdsSky = Color(0xFF3FA9F5)

private fun levelColor(l: Kds.Level) = when (l) {
    Kds.Level.FRESH -> KdsGreen
    Kds.Level.AMBER -> KdsAmber
    Kds.Level.LATE -> KdsRed
}

/**
 * The kitchen display: open tickets oldest first, each with its age (green, amber
 * after 5 min, red after 10), DONE takes it off the line; Recall brings back one of
 * the last done. Dark and big, to read from the pass. [onExit] leaves the mode
 * (the caller asks for a manager first).
 */
@Composable
fun KitchenDisplayScreen(onExit: () -> Unit) {
    val context = LocalContext.current
    val vm: KitchenViewModel = viewModel()
    LaunchedEffect(Unit) { vm.start(context) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    var showRecall by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(KdsBackground)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.kds_title), color = KdsText, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(16.dp))
            Text(stringResource(R.string.kds_open_count, vm.open.size), color = KdsMuted, fontSize = 18.sp)
            if (vm.offline) {
                Spacer(Modifier.width(16.dp))
                Icon(Icons.Default.WifiOff, null, tint = KdsRed)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.kds_offline), color = KdsRed, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.weight(1f))
            Text(java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(now)), color = KdsText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(16.dp))
            OutlinedButton(
                onClick = { showRecall = true }, enabled = vm.done.isNotEmpty(),
                border = BorderStroke(1.dp, KdsMuted),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = KdsText, disabledContentColor = KdsMuted.copy(alpha = 0.5f))
            ) {
                Icon(Icons.Default.History, null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.kds_recall), fontSize = 16.sp)
            }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = onExit) { Icon(Icons.Default.ExitToApp, stringResource(R.string.kds_exit), tint = KdsMuted) }
        }

        if (!vm.loaded) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (vm.offline) Text(stringResource(R.string.kds_offline), color = KdsRed, fontSize = 22.sp)
                else CircularProgressIndicator(color = KdsSky)
            }
        } else if (vm.open.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.kds_empty), color = KdsMuted, fontSize = 24.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 260.dp),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(vm.open, key = { it.id }) { t ->
                    KdsTicketCard(t, Kds.ageMs(t, vm.skew, now), onDone = { vm.bump(t) })
                }
            }
        }
    }

    if (showRecall) {
        Dialog(onDismissRequest = { showRecall = false }) {
            Surface(shape = RoundedCornerShape(16.dp), color = KdsCard) {
                Column(Modifier.padding(20.dp).widthIn(min = 360.dp)) {
                    Text(stringResource(R.string.kds_recall_title), color = KdsText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(12.dp))
                    LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(vm.done, key = { it.id }) { t ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(KdsBackground)
                                    .clickable { vm.recall(t); showRecall = false }.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(ticketTitle(t), color = KdsText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                    Text(t.lines.joinToString(", ") { "${it.quantity}× ${it.name}" }, color = KdsMuted, fontSize = 14.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(stringResource(R.string.kds_recall), color = KdsSky, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { showRecall = false }, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.kds_close), color = KdsText)
                    }
                }
            }
        }
    }
    vm.onlineNotReady?.let { code ->
        LaunchedEffect(code) { delay(8000); vm.onlineNotReady = null }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopCenter) {
            Surface(color = KdsAmber, shape = RoundedCornerShape(12.dp), modifier = Modifier.clickable { vm.onlineNotReady = null }) {
                Text(stringResource(R.string.kds_online_not_ready, code), color = Color.Black, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
            }
        }
    }
    if (vm.failed) {
        LaunchedEffect(Unit) { delay(3000); vm.failed = false }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.BottomCenter) {
            Surface(color = KdsRed, shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.kds_not_saved), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
            }
        }
    }
}

/** "#012", "T5", "A12", "UBER EATS 39F42". */
@Composable
private fun ticketTitle(t: Ticket): String = when (t.kind) {
    "TABLE" -> stringResource(R.string.kds_table, t.table_name ?: "?")
    "ONLINE" -> listOfNotNull(t.platform, t.online_code).joinToString(" ")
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
    else -> stringResource(if (t.takeout) R.string.kds_takeout else R.string.kds_dine_in)
}

@Composable
private fun KdsTicketCard(t: Ticket, ageMs: Long, onDone: () -> Unit) {
    val color = levelColor(Kds.level(ageMs))
    Surface(shape = RoundedCornerShape(14.dp), color = KdsCard, border = BorderStroke(2.dp, color)) {
        Column(Modifier.heightIn(min = 220.dp, max = 520.dp)) {
            Row(Modifier.fillMaxWidth().background(color).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(ticketTitle(t), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = ticketSubtitle(t)
                    if (sub.isNotBlank()) Text(sub, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(Kds.clock(ageMs), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp)) {
                t.scheduled_for?.let {
                    Text(stringResource(R.string.kds_scheduled, it), color = KdsAmber, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                }
                t.lines.forEach { line ->
                    Row {
                        Text("${line.quantity}", color = KdsSky, fontSize = 22.sp, fontWeight = FontWeight.Black, modifier = Modifier.width(36.dp))
                        Column {
                            Text(line.name, color = KdsText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            line.options.forEach { Text("+ $it", color = KdsMuted, fontSize = 16.sp) }
                            line.note?.let { Text("* $it", color = KdsAmber, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                t.note?.takeIf { it.isNotBlank() }?.let {
                    Surface(color = Color(0x33C98A00), shape = RoundedCornerShape(8.dp)) {
                        Text(it, color = KdsAmber, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp).fillMaxWidth())
                    }
                }
            }
            Button(
                onClick = onDone,
                colors = ButtonDefaults.buttonColors(containerColor = KdsGreen, contentColor = Color.White),
                shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp),
                modifier = Modifier.fillMaxWidth().height(60.dp)
            ) { Text(stringResource(R.string.kds_done), fontSize = 22.sp, fontWeight = FontWeight.Black) }
        }
    }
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
        modifier = Modifier.fillMaxWidth().background(KdsGreen.copy(alpha = 0.12f)),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item { Text(stringResource(R.string.kds_ready_bar), color = KdsGreen, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
        items(watch.ready, key = { it.id }) { t ->
            Row(
                Modifier.clip(RoundedCornerShape(20.dp)).background(KdsGreen).clickable { watch.dismiss(t) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(ticketTitle(t), color = Color.White, fontWeight = FontWeight.Black, fontSize = 18.sp)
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
