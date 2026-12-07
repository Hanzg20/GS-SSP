package com.goldsky.ssp.feature.retail.arke

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.graphics.graphicsLayer
import com.goldsky.ssp.feature.retail.sticky.NotePile
import com.goldsky.ssp.feature.retail.sticky.Stamp
import com.goldsky.ssp.feature.retail.sticky.CountdownRing
import com.goldsky.ssp.feature.retail.sticky.RegularMark
import com.goldsky.ssp.feature.retail.sticky.countdown
import com.goldsky.ssp.feature.retail.sticky.Sticky
import com.goldsky.ssp.feature.retail.sticky.StickyNote
import com.goldsky.ssp.feature.retail.sticky.noteBoard
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.feature.retail.dine.parseIso
import com.goldsky.ssp.payment.ArkeOrderRepository
import com.goldsky.ssp.payment.ArkeOrderRepository.Order
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun money(cents: Int) = "$%.2f".format(cents / 100.0)
private fun clock(iso: String?): String = parseIso(iso)?.let { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) } ?: ""
/** "18:30" today, else "11-19 18:30" (a booked order can be for tomorrow). */
private fun dayClock(iso: String?): String = parseIso(iso)?.let { t ->
    val day = SimpleDateFormat("yyyyMMdd", Locale.US)
    SimpleDateFormat(if (day.format(Date(t)) == day.format(Date())) "HH:mm" else "MM-dd HH:mm", Locale.getDefault()).format(Date(t))
} ?: ""

private val Gold = Color(0xFFF59E0B)
private val Sky = Color(0xFF0284C7)
private val Green = Color(0xFF059669)
private val Purple = Color(0xFF7C3AED)

/**
 * Online order alerts for the whole app; call it once at the very top, above the PIN screen too.
 * The watching and ringing is [ArkeWatch]'s; this says whether staff can see Ourea, and for a store
 * that takes online orders keeps [ArkeAlertService] running and asks to show notifications.
 */
@Composable
fun ArkeAlerts(signedIn: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val prefs = remember { app.getSharedPreferences("arke_watch", android.content.Context.MODE_PRIVATE) }
    var takes by remember { mutableStateOf(prefs.getBoolean("takes_orders", false)) }
    SideEffect { ArkeWatch.signedIn = signedIn }
    DisposableEffect(owner) {
        // Set right here, not through Compose, which doesn't update while Ourea is in the background.
        val watcher = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> { ArkeWatch.started = true; if (takes) ArkeAlertService.start(app) }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> ArkeWatch.started = false
                else -> {}
            }
        }
        owner.lifecycle.addObserver(watcher)
        onDispose { owner.lifecycle.removeObserver(watcher); ArkeWatch.started = false }
    }
    LaunchedEffect(Unit) {
        ArkeWatch.start(app)
        while (true) {
            // Not reachable: as it was last time.
            val now = ArkeOrderRepository.takesOrders()
            if (now != null) {
                takes = now
                prefs.edit().putBoolean("takes_orders", now).apply()
                if (!now) ArkeAlertService.stop(app) else if (ArkeWatch.started) ArkeAlertService.start(app)
            }
            kotlinx.coroutines.delay(if (now == null) 30_000L else 600_000L)
        }
    }
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(takes, signedIn) {
        if (takes && signedIn && android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            ask.launch("android.permission.POST_NOTIFICATIONS")
    }
}

/** "8F64C was cancelled, stop making it": on every screen, until staff say they know. */
@Composable
fun ArkeCancelledBanner(vm: ArkeViewModel, staffName: String?) {
    val context = LocalContext.current
    vm.cancelled.take(3).forEach { o ->
        Surface(color = Color(0xFFDC2626), modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Cancel, null, tint = Color.White, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(if (o.out_at != null) R.string.arke_cancel_alert_out else R.string.arke_cancel_alert, o.pickup_code ?: ""), fontWeight = FontWeight.Black, fontSize = 20.sp,
                    color = Color.White, modifier = Modifier.weight(1f))
                Button(onClick = { vm.confirmCancelled(context, o, staffName) }, enabled = vm.confirmingId == null,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFFDC2626))) {
                    Text(stringResource(R.string.arke_cancel_seen), fontWeight = FontWeight.Black, fontSize = 17.sp)
                }
            }
        }
    }
}

/** "New online order A12" across the top of any screen, until opened or dismissed. */
@Composable
fun ArkeArrivalBanner(vm: ArkeViewModel, onOpen: () -> Unit) {
    vm.mostUrgent?.let { u ->
        // Can't be dismissed: it goes away when someone accepts or rejects the order (or Arke cancels it).
        Surface(color = Color(0xFFDC2626), modifier = Modifier.fillMaxWidth().clickable { onOpen() }) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.NotificationsActive, null, tint = Color.White)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.arke_urgent_banner, u.pickup_code ?: "", (minutesLeft(u) ?: 0).coerceAtLeast(0)),
                    fontWeight = FontWeight.Black, fontSize = 18.sp, color = Color.White, modifier = Modifier.weight(1f))
            }
        }
        return
    }
    val o = vm.latestArrival ?: return
    Surface(color = Gold, modifier = Modifier.fillMaxWidth().clickable { vm.dismissArrival(); onOpen() }) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.NotificationsActive, null, tint = Color.Black)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.arke_new_banner, o.pickup_code ?: ""), fontWeight = FontWeight.Black, fontSize = 18.sp, color = Color.Black,
                modifier = Modifier.weight(1f))
            Text("${o.customer_name} · ${money(o.total_cents)}", fontWeight = FontWeight.Bold, color = Color.Black)
            IconButton(onClick = { vm.dismissArrival() }) { Icon(Icons.Default.Close, null, tint = Color.Black) }
        }
    }
}

/**
 * The lanes, cards and dialogs here are white paper in both themes, so what's on them uses the
 * light theme's colours: the dark theme's are made for navy (cyan on white, near-black on blue).
 * A white tint keeps raised cards white (the theme's transparent one turns them grey).
 */
@Composable
private fun OnPaper(content: @Composable () -> Unit) {
    val typography = MaterialTheme.typography
    val shapes = MaterialTheme.shapes
    com.goldsky.ssp.ui.theme.GoldSkyTheme(dark = false) {
        MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(surfaceTint = Color.White), shapes = shapes, typography = typography) {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
        }
    }
}

/**
 * The store's online orders: new (accept / can't make it), preparing (ready), ready (picked up -- or,
 * for a delivery, out with a driver), out for delivery (delivered / couldn't deliver), and today's done.
 * The out-for-delivery lane shows only when the store has delivery orders.
 */
@Composable
fun ArkeOrdersScreen(vm: ArkeViewModel, staffName: String?, onDark: Boolean = false) {
    // Text straight on the screen's background (title, "done today"): light on a dark shell (Ourea).
    val screenText = if (onDark) Color.White else Color.Unspecified
    val screenMuted = if (onDark) Color(0xFF94A3B8) else Color.Gray
    val context = LocalContext.current
    var accepting by remember { mutableStateOf<Order?>(null) }
    var rejecting by remember { mutableStateOf<Order?>(null) }
    var bringingBack by remember { mutableStateOf<Order?>(null) }
    var uberOpen by remember { mutableStateOf(false) }
    var pileOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.dismissArrival(); vm.refreshNow() }
    // Open or paused on Uber: also changed on Uber's own tablet, so asked again while this screen is up.
    LaunchedEffect(Unit) { while (true) { vm.refreshUber(); kotlinx.coroutines.delay(60_000) } }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.ShoppingBag, null, tint = Gold, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.arke_title), fontSize = 24.sp, fontWeight = FontWeight.Black, color = screenText)
            Spacer(Modifier.weight(1f))
            if (!vm.online) Text(stringResource(R.string.arke_offline), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
            if (vm.uberStores.isNotEmpty()) {
                Spacer(Modifier.width(12.dp))
                UberStatusButton(vm) { uberOpen = true }
            }
        }
        vm.message?.let { msg -> OnPaper {
            Surface(color = Color(0xFFFFF7E6), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(onClick = { vm.clearMessage() }) { Icon(Icons.Default.Close, null) }
                }
            }
        } }
        Spacer(Modifier.height(12.dp))
        val by = vm.orders.groupBy { it.status }
        // Orders that came in while the board is up are slapped on; what was already there just hangs.
        val ids = vm.orders.map { it.id }.toSet()
        var known by remember { mutableStateOf(ids) }
        val arrived = ids - known
        LaunchedEffect(ids) { kotlinx.coroutines.delay(1500); known = known + ids }
        val lanes = Modifier.weight(1f)
        OnPaper { Row(lanes, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Lane(stringResource(R.string.arke_col_new), Gold, by[ArkeOrderRepository.NEW].orEmpty(), Modifier.weight(1f)) { o ->
                OrderCard(o, vm.busyId == o.id, onReprint = if (o.isUber) ({ vm.reprint(context, o, staffName) }) else null, pin = Sticky.PinRed, slap = o.id in arrived) {
                    if (o.uberDone) { CloseFinished(vm, o, staffName); return@OrderCard }
                    Button(onClick = { accepting = o }, enabled = vm.busyId == null, colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black),
                        modifier = Modifier.weight(1f)) { Text(stringResource(R.string.arke_accept), fontWeight = FontWeight.Black, maxLines = 1, softWrap = false) }
                    OutlinedButton(onClick = { rejecting = o }, enabled = vm.busyId == null) { Text(stringResource(R.string.arke_reject)) }
                }
            }
            Lane(stringResource(R.string.arke_col_preparing), Sky, by[ArkeOrderRepository.ACCEPTED].orEmpty(), Modifier.weight(1f)) { o ->
                OrderCard(o, vm.busyId == o.id, onReprint = { vm.reprint(context, o, staffName) }, pin = Sticky.PinBlue, slap = o.id in arrived) {
                    if (o.uberDone) { CloseFinished(vm, o, staffName); return@OrderCard }
                    Button(onClick = { vm.ready(context, o, staffName) }, enabled = vm.busyId == null,
                        colors = ButtonDefaults.buttonColors(containerColor = Sky), modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.arke_ready), fontWeight = FontWeight.Black, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(onClick = { rejecting = o }, enabled = vm.busyId == null) { Text(stringResource(R.string.arke_reject)) }
                }
            }
            Lane(stringResource(R.string.arke_col_ready), Green, by[ArkeOrderRepository.READY].orEmpty(), Modifier.weight(1f)) { o ->
                OrderCard(o, vm.busyId == o.id, onReprint = { vm.reprint(context, o, staffName) }, pin = Sticky.PinGreen) {
                    if (o.uberDone) { CloseFinished(vm, o, staffName); return@OrderCard }
                    if (o.isDelivery) {
                        Button(onClick = { vm.out(context, o, staffName) }, enabled = vm.busyId == null,
                            colors = ButtonDefaults.buttonColors(containerColor = Sky), modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.DeliveryDining, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.arke_out), fontWeight = FontWeight.Black, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(onClick = { rejecting = o }, enabled = vm.busyId == null) { Text(stringResource(R.string.arke_reject)) }
                    } else {
                        Button(onClick = { vm.pickedUp(context, o, staffName) }, enabled = vm.busyId == null,
                            colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.arke_picked_up), fontWeight = FontWeight.Black, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
            if (vm.orders.any { it.isDelivery }) {
                Lane(stringResource(R.string.arke_col_out), Purple, by[ArkeOrderRepository.OUT_FOR_DELIVERY].orEmpty(), Modifier.weight(1f)) { o ->
                    OrderCard(o, vm.busyId == o.id, onReprint = { vm.reprint(context, o, staffName) }, pin = Sticky.PinPurple) {
                        if (o.uberDone) { CloseFinished(vm, o, staffName); return@OrderCard }
                        Button(onClick = { vm.delivered(context, o, staffName) }, enabled = vm.busyId == null,
                            colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.arke_delivered), fontWeight = FontWeight.Black, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(onClick = { bringingBack = o }, enabled = vm.busyId == null) { Text(stringResource(R.string.arke_back)) }
                    }
                }
            }
        } }
        val done = vm.orders.filter { !it.open }
        if (done.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            // Today's finished orders: a pile of notes; tap it to go through them.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { pileOpen = true }.padding(vertical = 2.dp)) {
                Box(Modifier.width(92.dp).height(46.dp)) {
                    done.take(3).reversed().forEachIndexed { i, o ->
                        Box(Modifier.offset(x = (i * 6).dp, y = (i * 3).dp).graphicsLayer { rotationZ = Sticky.lay(o.id).rotation * 2f }
                            .size(64.dp, 38.dp).background(notePaper(o)).background(Color.Black.copy(alpha = 0.04f)))
                    }
                }
                Text(stringResource(R.string.arke_done_today) + " · ${done.size}", fontWeight = FontWeight.Bold, color = screenMuted)
                if (done.any { it.uber_not_told }) {
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.arke_uber_not_told), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    if (pileOpen) OnPaper {
        androidx.compose.ui.window.Dialog(onDismissRequest = { pileOpen = false }) {
            Column(Modifier.widthIn(min = 420.dp, max = 520.dp).heightIn(max = 640.dp).noteBoard(RoundedCornerShape(22.dp)).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.arke_done_today), fontWeight = FontWeight.Black, fontSize = 20.sp, color = Sticky.Ink, modifier = Modifier.weight(1f))
                    IconButton(onClick = { pileOpen = false }) { Icon(Icons.Default.Close, null, tint = Sticky.Ink) }
                }
                val pile = vm.orders.filter { !it.open }.sortedWith(compareByDescending<Order> { it.uber_not_told }.thenByDescending { it.paid_at ?: "" })
                NotePile(
                    pile, key = { it.id }, paper = { notePaper(it) },
                    mark = { o -> doneStamp(o)?.let { (label, color) ->
                        Stamp(stringResource(label), color, Modifier.align(Alignment.TopEnd).padding(top = 18.dp, end = 26.dp)) } },
                    header = { o, _ ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(o.pickup_code ?: "", fontFamily = Sticky.Hand, fontWeight = FontWeight.Bold, fontSize = 26.sp, color = Sticky.Ink)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(o.customer_name, fontWeight = FontWeight.Bold, color = Sticky.Ink, maxLines = 1)
                                Text(clock(o.paid_at) + " · " + money(o.total_cents), color = Sticky.InkSoft, fontSize = 13.sp)
                            }
                            Spacer(Modifier.width(90.dp))   // the stamp's place
                        }
                        if (o.uber_not_told) Text(stringResource(R.string.arke_uber_not_told), color = Sticky.StampRed, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    },
                    body = { o ->
                        o.items.forEach { l ->
                            Text("${l.quantity} × ${l.name}", fontWeight = FontWeight.Bold, color = Sticky.Ink)
                            l.options.forEach { Text("   + $it", fontSize = 13.sp, color = Sticky.InkSoft) }
                        }
                        o.note?.takeIf { it.isNotBlank() }?.let { Text(it, color = Sticky.Ink, modifier = Modifier.padding(top = 4.dp).background(Color(0x66FFF176)).padding(4.dp)) }
                        if (o.isDelivery) o.delivery_address?.let { Text(it.street, color = Sticky.InkSoft, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
                    }
                )
            }
        }
    }

    OnPaper {
    accepting?.let { o ->
        AcceptDialog(o, onDismiss = { accepting = null }) { minutes -> accepting = null; vm.accept(context, o, minutes, staffName) }
    }
    if (uberOpen) UberStatusDialog(vm, staffName, onDismiss = { uberOpen = false })
    bringingBack?.let { o ->
        BackDialog(o, onDismiss = { bringingBack = null }) { reason -> bringingBack = null; vm.back(context, o, reason, staffName) }
    }
    rejecting?.let { o ->
        RejectDialog(o, onDismiss = { rejecting = null }) { reason -> rejecting = null; vm.reject(context, o, reason, staffName) }
    }
    }
}

/** What to say about a store on Uber, and its colour. Only Uber's own answer counts as open. */
private fun uberLabel(s: ArkeOrderRepository.UberStore): Pair<Int, Color> = when {
    s.online -> R.string.arke_uber_open to Color(0xFF06C167)
    s.pausedByStore -> R.string.arke_uber_paused to Color(0xFFDC2626)
    s.status == null -> R.string.arke_uber_unknown to Color(0xFF64748B)
    s.offline_reason == "OUT_OF_MENU_HOURS" -> R.string.arke_uber_hours to Color(0xFF64748B)
    s.offline_reason == "PAUSED_BY_UBER" -> R.string.arke_uber_by_uber to Color(0xFFDC2626)
    else -> R.string.arke_uber_offline to Color(0xFFDC2626)
}

/** "Uber Eats: open / paused" in the header; with several Uber stores, one that isn't open is the one shown. */
@Composable
private fun UberStatusButton(vm: ArkeViewModel, onClick: () -> Unit) {
    val shown = vm.uberStores.firstOrNull { it.pausedByStore } ?: vm.uberStores.firstOrNull { !it.online } ?: vm.uberStores.first()
    val (label, color) = uberLabel(shown)
    Button(onClick = onClick, colors = ButtonDefaults.buttonColors(containerColor = Color.Black, contentColor = Color.White)) {
        Box(Modifier.size(12.dp).background(color, RoundedCornerShape(6.dp)))
        Spacer(Modifier.width(8.dp))
        Text("Uber Eats · " + stringResource(label), fontWeight = FontWeight.Black)
    }
}

/** Pause new Uber Eats orders for a while, or take them again. */
@Composable
private fun UberStatusDialog(vm: ArkeViewModel, staffName: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).width(380.dp)) {
                Text("Uber Eats", fontWeight = FontWeight.Black, fontSize = 20.sp)
                vm.uberStores.forEach { st ->
                    val (label, color) = uberLabel(st)
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(st.name ?: "Uber Eats", modifier = Modifier.weight(1f))
                        Text(stringResource(label), color = color, fontWeight = FontWeight.Black)
                    }
                }
                Divider(Modifier.padding(vertical = 12.dp))
                if (vm.uberBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text(stringResource(R.string.arke_uber_pause_for), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        listOf(30, 60, 120).forEach { m ->
                            Button(onClick = { vm.pauseUber(context, m, staffName); onDismiss() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                                modifier = Modifier.weight(1f).height(56.dp)) {
                                Text(stringResource(R.string.arke_minutes, m), fontWeight = FontWeight.Black)
                            }
                        }
                    }
                    // Also when Uber couldn't be asked: the store may be paused.
                    if (vm.uberStores.any { !it.online }) {
                        Button(onClick = { vm.resumeUber(context, staffName); onDismiss() },
                            colors = ButtonDefaults.buttonColors(containerColor = Green),
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(56.dp)) {
                            Text(stringResource(R.string.arke_uber_resume), fontWeight = FontWeight.Black, fontSize = 17.sp)
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End).padding(top = 8.dp)) { Text(stringResource(R.string.arke_cancel)) }
            }
        }
    }
}

@Composable
private fun Lane(title: String, color: Color, orders: List<Order>, modifier: Modifier, card: @Composable (Order) -> Unit) {
    Column(modifier.fillMaxHeight().noteBoard().padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(color, RoundedCornerShape(5.dp)))
            Spacer(Modifier.width(6.dp))
            Text(title, fontWeight = FontWeight.Black, fontSize = 16.sp)
            Spacer(Modifier.width(6.dp))
            if (orders.isNotEmpty()) Text("${orders.size}", fontWeight = FontWeight.Black, color = color)
        }
        Spacer(Modifier.height(8.dp))
        if (orders.isEmpty()) {
            Text(stringResource(R.string.arke_none), color = Color.Gray, modifier = Modifier.padding(8.dp))
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp)) {
                items(orders.sortedBy { it.paid_at ?: "" }, key = { it.id }) { card(it) }
            }
        }
    }
}

/** Uber already finished this order: the only thing left is closing it here. */
@Composable
private fun RowScope.CloseFinished(vm: ArkeViewModel, o: Order, staffName: String?) {
    val context = LocalContext.current
    Button(onClick = { vm.pickedUp(context, o, staffName) }, enabled = vm.busyId == null,
        colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.weight(1f)) {
        Text(stringResource(R.string.arke_uber_close), fontWeight = FontWeight.Black)
    }
}

/** Uber hasn't taken the delivery status: the eater doesn't see it unless staff update it there. */
@Composable
internal fun UberNotTold() {
    Text(stringResource(R.string.arke_uber_not_told), color = Color(0xFFB45309), fontWeight = FontWeight.Black, fontSize = 14.sp,
        modifier = Modifier.padding(top = 4.dp))
}

/** Where the store's driver takes an Uber order; often only a Google place, so the map is how to find the street. */
@Composable
internal fun UberDeliverTo(a: ArkeOrderRepository.Address?) {
    var map by remember { mutableStateOf(false) }
    val url = a?.mapsUrl
    Surface(color = Color(0xFFF3E8FF), contentColor = Color(0xFF0F172A), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.DeliveryDining, null, tint = Purple, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.arke_store_delivers), color = Purple, fontWeight = FontWeight.Black)
                listOf(a?.line1, a?.business).filter { !it.isNullOrBlank() }.forEach { Text(it!!, fontWeight = FontWeight.Bold) }
                a?.unit?.takeIf { it.isNotBlank() }?.let { Text(stringResource(R.string.arke_unit, it), fontWeight = FontWeight.Bold) }
                if (url == null) Text(stringResource(R.string.arke_no_address), color = Color(0xFFDC2626), fontWeight = FontWeight.Black)
                when (a?.handover) {
                    "MEET_IN_LOBBY" -> R.string.arke_drop_lobby
                    "LEAVE_AT_DOOR" -> R.string.arke_drop_leave
                    "DELIVER_TO_DOOR" -> R.string.arke_drop_hand
                    "CURBSIDE" -> R.string.arke_drop_curb
                    else -> null
                }?.let { Text(stringResource(it), fontSize = 13.sp) }
                a?.driverNote?.let { Text("* $it", fontSize = 13.sp, color = Color.DarkGray) }
            }
            if (url != null) Button(onClick = { map = true }, colors = ButtonDefaults.buttonColors(containerColor = Purple)) {
                Icon(Icons.Default.Place, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.arke_map), fontWeight = FontWeight.Black)
            }
        }
    }
    if (map && url != null) OnPaper { MapDialog(url) { map = false } }
}

/** The map as a QR code for the driver's phone, or opened on this terminal. */
@Composable
private fun MapDialog(url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val qr = remember(url) { com.goldsky.ssp.common.QrUtils.generateQrCode(url, 600, 600) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.arke_map_scan), fontWeight = FontWeight.Black, fontSize = 20.sp)
                if (qr != null) androidx.compose.foundation.Image(qr.asImageBitmap(), null, modifier = Modifier.padding(12.dp).size(280.dp))
                Button(onClick = {
                    try {
                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    } catch (_: Exception) { /* nothing on this terminal opens it: the QR code is there */ }
                }, colors = ButtonDefaults.buttonColors(containerColor = Purple)) { Text(stringResource(R.string.arke_map_open), fontWeight = FontWeight.Black) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.arke_cancel)) }
            }
        }
    }
}

@Composable
private fun OrderCard(o: Order, busy: Boolean, onReprint: (() -> Unit)?, pin: Color? = null, slap: Boolean = false, actions: @Composable RowScope.() -> Unit) {
    val hurry = urgent(o)
    // A sticky note: its paper says what kind of order it is, its pin which stage (red = about to be lost).
    StickyNote(
        paper = notePaper(o), seed = o.id, pin = if (hurry) Sticky.PinRed else pin, slap = slap,
        tape = if (o.scheduled_for != null && o.open) dayClock(o.scheduled_for) else null,
        curl = !o.note.isNullOrBlank()
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(o.pickup_code ?: "", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Sticky.Ink, fontFamily = Sticky.Hand)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    // Four lanes leave little room beside the order number: the badges go under the name, never squeezed.
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(o.customer_name, fontWeight = FontWeight.Black, fontSize = 17.sp)
                        if (o.isUber) Stamp("UBER EATS", Color(0xFF111111), tilt = -6f)
                        if (o.isDelivery) {
                            Surface(color = Purple, shape = RoundedCornerShape(6.dp)) {
                                Row(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.DeliveryDining, null, tint = Color.White, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(stringResource(R.string.arke_delivery), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                    o.customer_phone?.let { Text(it, color = Color.Gray, fontSize = 13.sp) }
                }
                // Time left, circled in pen (to accept a new order, to have an accepted one ready).
                countdownOf(o)?.let { (deadline, start) ->
                    var now by remember { mutableStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(o.id) { while (true) { delay(10_000); now = System.currentTimeMillis() } }
                    val (min, frac) = countdown(now, deadline, deadline - start)
                    val ink = when {
                        min < 0 || o.status == ArkeOrderRepository.NEW && min <= URGENT_MIN -> Sticky.StampRed
                        frac < 0.34f -> Color(0xFFE65100)
                        else -> Color(0xFF2E7D32)
                    }
                    Spacer(Modifier.width(6.dp))
                    CountdownRing(min, frac, ink, stringResource(if (min < 0) R.string.sticky_over else R.string.sticky_left))
                }
            }
            // Who it is and what it comes to: a regular is told apart at a glance.
            Row(Modifier.padding(top = 4.dp).fillMaxWidth().background(Color.Black.copy(alpha = 0.05f), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                o.customer_orders?.let { n ->
                    RegularMark(n, stringResource(R.string.sticky_regular, n), stringResource(R.string.sticky_new_customer))
                    Spacer(Modifier.width(6.dp))
                }
                Text(stringResource(R.string.arke_paid_at, clock(o.paid_at)), color = Color.Gray, fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(money(o.total_cents), fontWeight = FontWeight.Black, fontSize = 17.sp, color = Sticky.Ink)
            }
            if (o.scheduled_for != null && o.open) {
                Surface(color = Color.Black.copy(alpha = 0.08f), shape = RoundedCornerShape(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, null, tint = Color.Black, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.arke_scheduled_for, dayClock(o.scheduled_for)), color = Color.Black, fontWeight = FontWeight.Black)
                    }
                }
            }
            minutesLeft(o)?.let { m ->
                Text(stringResource(R.string.arke_accept_left, m.coerceAtLeast(0)), color = if (hurry) Sticky.StampRed else Sticky.InkSoft,
                    fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            }
            if (o.ready_by != null && (o.status == ArkeOrderRepository.ACCEPTED || o.promisesArrival && o.open && o.status != ArkeOrderRepository.NEW)) {
                Text(stringResource(if (o.promisesArrival) R.string.arke_arrive_by else R.string.arke_ready_by, dayClock(o.ready_by)),
                    color = Color(0xFF9A3412), fontWeight = FontWeight.Black, modifier = Modifier.padding(top = 4.dp))
            }
            if (o.uberDone) {
                Surface(color = Color(0xFFD1FAE5), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Text(stringResource(R.string.arke_uber_done), color = Color(0xFF065F46), fontWeight = FontWeight.Black, modifier = Modifier.padding(8.dp))
                }
            }
            if (o.isUber && o.storeDelivers) UberDeliverTo(o.delivery_address)
            o.delivery_address?.takeIf { o.isDelivery && !o.isUber }?.let { a ->
                Surface(color = Color(0xFFF3E8FF), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Row(Modifier.padding(8.dp)) {
                        Icon(Icons.Default.Place, null, tint = Purple, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Column {
                            Text(a.street, fontWeight = FontWeight.Bold)
                            if (a.area.isNotBlank()) Text(a.area, fontSize = 13.sp)
                            a.instructions?.takeIf { it.isNotBlank() }?.let { Text("* $it", fontSize = 13.sp, color = Color.DarkGray) }
                        }
                    }
                }
            }
            if (o.isDelivery) {
                if (o.uber_not_told) UberNotTold()
                if (o.status == ArkeOrderRepository.OUT_FOR_DELIVERY && !o.out_by.isNullOrBlank()) {
                    Text(stringResource(R.string.arke_out_by, o.out_by!!), color = Purple, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
                if (o.delivery_attempts > 0) {
                    Text(stringResource(R.string.arke_attempts, o.delivery_attempts, o.last_attempt_note ?: ""), color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
            // A pencil line across the paper.
            Box(Modifier.padding(vertical = 8.dp).fillMaxWidth().height(1.dp).background(Sticky.Ink.copy(alpha = 0.18f)))
            o.items.forEach { l ->
                Text("${l.quantity} × ${l.name}", fontWeight = FontWeight.Bold, color = Sticky.Ink)
                l.options.forEach { Text("   + $it", fontSize = 13.sp, color = Sticky.InkSoft) }
                l.note?.takeIf { it.isNotBlank() }?.let {
                    if (it.startsWith("ALLERGY")) Text("   * $it", fontSize = 15.sp, color = Color(0xFFDC2626), fontWeight = FontWeight.Black)
                    else Text("   * $it", fontSize = 13.sp, color = Color.Gray)
                }
            }
            o.note?.takeIf { it.isNotBlank() }?.let {
                // The customer's note, under a stroke of highlighter (allergies in red marker).
                val allergy = it.startsWith("ALLERGY")
                Text(it, fontWeight = FontWeight.Bold, color = if (allergy) Sticky.StampRed else Sticky.Ink,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        .background(if (allergy) Color(0x33E53935) else Color(0x66FFF176), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 4.dp))
            }
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // One text that wraps, so the print button always keeps its width (a tip used to squeeze it to a letter a line).
                val summary = listOfNotNull(
                    stringResource(R.string.arke_items, o.itemCount),
                    if (o.tip_cents > 0) stringResource(R.string.arke_tip, money(o.tip_cents)) else null,
                    if (o.delivery_fee_cents > 0) stringResource(R.string.arke_fee, money(o.delivery_fee_cents)) else null
                ).joinToString(" · ")
                Text(summary, color = Sticky.InkSoft, fontSize = 12.sp, modifier = Modifier.weight(1f))
                if (onReprint != null) TextButton(onClick = onReprint) {
                    Icon(Icons.Default.Print, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.arke_reprint), fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }
            Spacer(Modifier.height(6.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
        }
    }
}

/** The stamp on a finished order's note: what became of it. */
private fun doneStamp(o: Order): Pair<Int, Color>? = when (o.status) {
    ArkeOrderRepository.REJECTED -> (if (o.auto_rejected) R.string.arke_status_auto_rejected else R.string.arke_status_rejected) to Sticky.StampRed
    ArkeOrderRepository.CANCELLED -> R.string.arke_status_cancelled to Sticky.StampRed
    ArkeOrderRepository.DELIVERED -> R.string.arke_status_delivered to Color(0xFF1B5E20)
    ArkeOrderRepository.PICKED_UP -> R.string.arke_status_picked_up to Color(0xFF1B5E20)
    else -> null
}

/** The paper of an order's note: Uber mint, delivery lavender, pickup sky (the owner's palette, 2026-12-05). */
private fun notePaper(o: Order): Color = when {
    o.isUber -> Sticky.Mint
    o.isDelivery -> Sticky.Lavender
    else -> Sticky.Sky
}

@Composable
private fun AcceptDialog(o: Order, onDismiss: () -> Unit, onAccept: (Int) -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.padding(20.dp)) {
                Text("${o.pickup_code ?: ""} · ${o.customer_name}", fontWeight = FontWeight.Black, fontSize = 20.sp)
                Spacer(Modifier.height(6.dp))
                if (o.scheduled_for != null) {
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { onAccept(0) }, colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth().height(60.dp)) {
                        Icon(Icons.Default.Schedule, null); Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.arke_accept_scheduled, dayClock(o.scheduled_for)), fontWeight = FontWeight.Black, fontSize = 18.sp)
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(stringResource(R.string.arke_need_longer), color = Color.Gray, fontWeight = FontWeight.Bold)
                } else {
                    Text(stringResource(if (o.promisesArrival) R.string.arke_deliver_in else R.string.arke_ready_in), fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(12.dp))
                val choices = if (o.promisesArrival) listOf(listOf(30, 45, 60), listOf(75, 90, 120)) else listOf(listOf(10, 15, 20), listOf(30, 45, 60))
                choices.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        row.forEach { m ->
                            Button(onClick = { onAccept(m) }, colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black),
                                modifier = Modifier.width(110.dp).height(56.dp)) {
                                Text(stringResource(R.string.arke_minutes, m), fontWeight = FontWeight.Black, fontSize = 17.sp)
                            }
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.arke_cancel)) }
            }
        }
    }
}

@Composable
private fun RejectDialog(o: Order, onDismiss: () -> Unit, onReject: (String) -> Unit) {
    // The customer reads the reason on their phone in any language: kept in English.
    val reasons = listOf(R.string.arke_reason_sold_out to "Sold out", R.string.arke_reason_busy to "Too busy right now",
        R.string.arke_reason_closing to "Closing soon")
    var picked by remember { mutableStateOf<String?>(null) }
    var other by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val reason = if (other) text.trim() else picked
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).width(380.dp)) {
                Text(stringResource(R.string.arke_reject_title, o.pickup_code ?: ""), fontWeight = FontWeight.Black, fontSize = 20.sp)
                Text(stringResource(R.string.arke_reject_hint), color = Color.Gray, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                reasons.forEach { (label, value) ->
                    val on = !other && picked == value
                    OutlinedButton(onClick = { other = false; picked = value }, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) Gold else Color.LightGray)) { Text(stringResource(label)) }
                }
                OutlinedButton(onClick = { other = true }, modifier = Modifier.fillMaxWidth(),
                    border = BorderStroke(if (other) 2.dp else 1.dp, if (other) Gold else Color.LightGray)) { Text(stringResource(R.string.arke_reason_other)) }
                if (other) OutlinedTextField(value = text, onValueChange = { text = it.take(200) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.align(Alignment.End)) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.arke_cancel)) }
                    Button(onClick = { reason?.takeIf { it.isNotBlank() }?.let(onReject) }, enabled = !reason.isNullOrBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                        Text(stringResource(R.string.arke_reject_confirm), fontWeight = FontWeight.Black)
                    }
                }
            }
        }
    }
}

/** A driver brings a delivery back: why (kept on the order, shown on the card). */
@Composable
private fun BackDialog(o: Order, onDismiss: () -> Unit, onBack: (String) -> Unit) {
    val reasons = listOf(R.string.arke_back_nobody to "No one home", R.string.arke_back_address to "Wrong address",
        R.string.arke_back_phone to "Customer not answering")
    var picked by remember { mutableStateOf<String?>(null) }
    var other by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val reason = if (other) text.trim() else picked
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).width(380.dp)) {
                Text(stringResource(R.string.arke_back_title, o.pickup_code ?: ""), fontWeight = FontWeight.Black, fontSize = 20.sp)
                Text(stringResource(R.string.arke_back_hint), color = Color.Gray, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                reasons.forEach { (label, value) ->
                    val on = !other && picked == value
                    OutlinedButton(onClick = { other = false; picked = value }, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) Purple else Color.LightGray)) { Text(stringResource(label)) }
                }
                OutlinedButton(onClick = { other = true }, modifier = Modifier.fillMaxWidth(),
                    border = BorderStroke(if (other) 2.dp else 1.dp, if (other) Purple else Color.LightGray)) { Text(stringResource(R.string.arke_reason_other)) }
                if (other) OutlinedTextField(value = text, onValueChange = { text = it.take(200) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.align(Alignment.End)) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.arke_cancel)) }
                    Button(onClick = { reason?.takeIf { it.isNotBlank() }?.let(onBack) }, enabled = !reason.isNullOrBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = Purple)) {
                        Text(stringResource(R.string.arke_back_confirm), fontWeight = FontWeight.Black)
                    }
                }
            }
        }
    }
}
