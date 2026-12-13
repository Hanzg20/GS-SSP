package com.goldsky.ssp.grab.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.flex.ui.theme.*
import com.goldsky.ssp.grab.GrabViewModel
import com.goldsky.ssp.grab.logic.GrabBill

/** English / French, like every Aegis kiosk in Canada. Big, bold, few words (owner's kiosk style). */
class GrabStrings(val fr: Boolean) {
    fun money(c: Int) = if (fr) "%d,%02d \$".format(c / 100, c % 100) else "\$%d.%02d".format(c / 100, c % 100)
    val tapToOpen = if (fr) "PAYEZ POUR OUVRIR" else "TAP TO OPEN"
    val holdLine get() = if (fr) "Préautorisation ${money(GrabBill.HOLD_CENTS)} · vous payez seulement ce que vous prenez"
        else "Pre-authorization ${money(GrabBill.HOLD_CENTS)} · you pay only for what you take"
    val start = if (fr) "COMMENCER" else "START"
    val unavailable = if (fr) "HORS SERVICE" else "NOT AVAILABLE"
    val tapCard = if (fr) "PRÉSENTEZ VOTRE CARTE" else "TAP YOUR CARD"
    val opening = if (fr) "OUVERTURE…" else "UNLOCKING…"
    val doorOpen = if (fr) "OUVREZ LA PORTE" else "OPEN THE DOOR"
    val takeClose = if (fr) "Prenez vos articles, puis fermez la porte" else "Take what you want, then close the door"
    val closeDoor = if (fr) "FERMEZ LA PORTE SVP" else "PLEASE CLOSE THE DOOR"
    val counting = if (fr) "CALCUL…" else "COUNTING…"
    val receipt = if (fr) "MERCI" else "THANK YOU"
    val charged = if (fr) "PAYÉ" else "PAID"
    val nothing = if (fr) "RIEN PRIS · AUCUN FRAIS" else "NOTHING TAKEN · NOT CHARGED"
    val checking = if (fr) "Certains articles seront vérifiés · non facturés" else "Some items will be checked · not charged"
    val later = if (fr) "REÇU À VENIR" else "RECEIPT COMING"
    val laterLine = if (fr) "Nous finalisons votre achat" else "We're finishing your purchase"
    val notOpened = if (fr) "PORTE NON OUVERTE · AUCUN FRAIS" else "DOOR NOT OPENED · NOT CHARGED"
    val declined = if (fr) "CARTE REFUSÉE" else "CARD DECLINED"
    val notCharged = if (fr) "Aucun frais" else "Not charged"
    val sayTap = if (fr) "Présentez votre carte." else "Tap your card."
    val sayOpen = if (fr) "La porte est ouverte. Prenez vos articles, puis fermez la porte." else "The door is open. Take what you want, then close the door."
    val sayClose = if (fr) "Fermez la porte, s'il vous plaît." else "Please close the door."
    fun sayPaid(c: Int) = if (fr) "Payé ${money(c)}. Merci." else "Paid ${money(c)}. Thank you."
    val sayNothing = if (fr) "Rien pris. Aucun frais." else "Nothing taken. Not charged."
}

@Composable
fun GrabScreen(vm: GrabViewModel) {
    val state by vm.state.collectAsState()
    val fr by vm.french.collectAsState()
    val shelf by vm.shelf.collectAsState()
    val s = remember(fr) { GrabStrings(fr) }
    Box(Modifier.fillMaxSize().background(KioskPage)) {
        when (val st = state) {
            GrabViewModel.State.Unavailable -> Center(s.unavailable, null, KioskRed)
            GrabViewModel.State.Ready -> Ready(s, shelf, vm::start)
            GrabViewModel.State.Authorizing -> Center(s.tapCard, s.holdLine, KioskAmber, pulse = true)
            GrabViewModel.State.Opening -> Center(s.opening, null, KioskAmber, pulse = true)
            is GrabViewModel.State.DoorOpen -> DoorOpen(s, st)
            GrabViewModel.State.Recognizing -> Center(s.counting, null, KioskCyan, pulse = true)
            is GrabViewModel.State.Receipt -> Receipt(s, st)
            GrabViewModel.State.ReceiptLater -> Center(s.later, s.laterLine, KioskAmber)
            is GrabViewModel.State.NotOpened -> Center(s.notOpened, null, KioskEmerald)
            is GrabViewModel.State.Declined -> Center(s.declined, s.notCharged, KioskRed)
        }
        if (vm.idle) Text(
            if (fr) "EN" else "FR", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Black,
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(8.dp))
                .background(KioskCard).clickable { vm.toggleLanguage() }.padding(horizontal = 14.dp, vertical = 8.dp),
        )
        if (vm.simulated) Text(
            "TEST · EMULATOR", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Black,
            modifier = Modifier.align(Alignment.TopStart).background(KioskAmber).padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun Ready(s: GrabStrings, shelf: List<GrabViewModel.ShelfItem>, onStart: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(24.dp))
        Text(s.tapToOpen, color = KioskAmber, fontSize = 40.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(s.holdLine, color = TextSecondary, fontSize = 15.sp, textAlign = TextAlign.Center, lineHeight = 19.sp)
        Spacer(Modifier.height(16.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(shelf) { i ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(KioskCard).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(i.name, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text(s.money(i.cents), color = KioskAmber, fontSize = 20.sp, fontWeight = FontWeight.Black)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        val pulse by rememberInfiniteTransition(label = "start").animateFloat(
            1f, 1.04f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "scale",
        )
        Box(
            Modifier.fillMaxWidth().height(84.dp).scale(pulse).clip(RoundedCornerShape(16.dp)).background(KioskAmber).clickable(onClick = onStart),
            contentAlignment = Alignment.Center,
        ) { Text(s.start, color = Color.Black, fontSize = 34.sp, fontWeight = FontWeight.Black) }
    }
}

@Composable
private fun DoorOpen(s: GrabStrings, st: GrabViewModel.State.DoorOpen) {
    if (st.longOpen) Center(s.closeDoor, null, KioskRed, pulse = true)
    else Center(s.doorOpen, s.takeClose, KioskEmerald)
}

@Composable
private fun Receipt(s: GrabStrings, st: GrabViewModel.State.Receipt) {
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(24.dp))
        Text(s.receipt, color = KioskEmerald, fontSize = 40.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(12.dp))
        if (st.bill.lines.isEmpty()) {
            Text(s.nothing, color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        } else {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(st.bill.lines) { l ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text("${l.quantity} × ${l.name}", color = if (l.charged) TextPrimary else TextSecondary, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(if (l.charged) s.money(l.totalCents) else "—", color = if (l.charged) TextPrimary else TextSecondary,
                            fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().border(2.dp, KioskAmber, RoundedCornerShape(12.dp)).padding(14.dp)) {
                Text(s.charged, color = KioskAmber, fontSize = 26.sp, fontWeight = FontWeight.Black, modifier = Modifier.weight(1f))
                Text(s.money(st.charged), color = KioskAmber, fontSize = 26.sp, fontWeight = FontWeight.Black)
            }
            if (st.bill.unsureCents > 0 || st.bill.lines.any { !it.charged }) {
                Spacer(Modifier.height(8.dp))
                Text(s.checking, color = TextSecondary, fontSize = 15.sp, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun Center(title: String, line: String?, color: Color, pulse: Boolean = false) {
    val alpha = if (pulse) rememberInfiniteTransition(label = "p").animateFloat(
        0.55f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "a",
    ).value else 1f
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, color = color.copy(alpha = alpha), fontSize = 38.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center, lineHeight = 44.sp)
        line?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = 26.sp)
        }
    }
}

/** Technician panel: the cabinet's address, its check, and the shared tools. Chinese, as Flex's. */
@Composable
fun GrabTechScreen(
    version: String, deviceSn: String, controller: String, ready: Boolean?, detail: String,
    url: String, onSetController: (String, String) -> Unit, onTest: () -> Unit,
    products: Int, onSystemCheck: () -> Unit, onPaymentTests: () -> Unit, onExit: () -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf(url) }
    Column(
        Modifier.fillMaxSize().background(KioskBg).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("技术员 · Aegis Grab $version", color = KioskAmber, fontSize = 16.sp, fontWeight = FontWeight.Black)
        Text("SN $deviceSn", color = TextSecondary, fontSize = 12.sp)
        Card("开门柜识别系统", controller + (ready?.let { "\n" + (if (it) "● " else "● 暂停售卖 · ") + detail } ?: ""))
        if (editing) {
            androidx.compose.foundation.text.BasicTextField(
                value = address, onValueChange = { address = it }, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(color = TextPrimary, fontSize = 16.sp),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(KioskCard).padding(10.dp),
            )
            Button("保存地址", onClick = { editing = false; onSetController(address, "") })
        } else Button("设置识别系统地址（如 192.168.1.60:8080）", onClick = { editing = true })
        if (ready != null) Button("测试连接", onTest)
        Card("商品", if (products > 0) "$products 个（Cael 中本店的 GRAB 商品，attributes.sku 对应柜子的 SKU）"
            else "没有商品：请在 Cael 中给本店添加 GRAB 商品")
        Card("收款", "固定预授权 \$15（所有店相同），关门后只扣识别确定的部分")
        Button("系统检查", onSystemCheck)
        Button("支付测试（真实交易）", onPaymentTests)
        Button("返回售卖界面", onExit, primary = true)
    }
}

@Composable
private fun Card(title: String, text: String) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(KioskCard).padding(10.dp)) {
        Text(title, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(text, color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun Button(text: String, onClick: () -> Unit, primary: Boolean = false) {
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (primary) KioskAmber else KioskCard)
            .clickable(onClick = onClick).padding(14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (primary) Color.Black else TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
}

/** Voice line for a state (said three times by the Activity), or null. */
fun spoken(st: GrabViewModel.State, s: GrabStrings): String? = when (st) {
    GrabViewModel.State.Authorizing -> s.sayTap
    is GrabViewModel.State.DoorOpen -> if (st.longOpen) s.sayClose else s.sayOpen
    is GrabViewModel.State.Receipt -> if (st.charged > 0) s.sayPaid(st.charged) else s.sayNothing
    else -> null
}
