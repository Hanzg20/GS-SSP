package com.goldsky.ssp.demovmc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.demovmc.Link
import com.goldsky.ssp.demovmc.Product
import com.goldsky.ssp.demovmc.ReaderSide
import com.goldsky.ssp.demovmc.VendMachine
import com.goldsky.ssp.demovmc.money

/** Staff panel (five taps on the logo). Chinese, for GoldSky staff setting up a demo. */
@Composable
fun StaffPanel(vm: VendMachine, close: () -> Unit) {
    var editing by remember { mutableStateOf<Product?>(null) }
    Box(Modifier.fillMaxSize().background(Color(0xFF0A0F1A)).clickable(enabled = false) {}) {
        Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("演示售货机 · 设置", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Black)
                    Spacer(Modifier.weight(1f))
                    SmallButton("关闭", Gold, Ink, close)
                }
                Spacer(Modifier.height(16.dp))
                Section("连接（USB 转 RS232 → YL-MDB232 盒子 → MDB → 刷卡终端）") {
                    val c = vm.conn
                    val linkText = when (c.link) {
                        Link.NO_ADAPTER -> (if (c.adapter?.startsWith("TCP") == true) "连不上这个网络地址" else "没找到 USB 转串口线") + (c.detail?.let { "（$it）" } ?: "")
                        Link.WAIT_PERMISSION -> "等待 USB 授权（屏幕上点“允许”）"
                        Link.NO_ANSWER -> "串口已打开，盒子没回应（电源？TXD/RXD 交叉？波特率？）"
                        Link.READY -> "盒子在线"
                    }
                    KV("状态", linkText)
                    KV("转换线", c.adapter ?: "—")
                    c.level?.let { KV("MDB 级别", "盒子 L${it ushr 8} · 刷卡器 L${it and 0xFF}") }
                    c.resolution?.let { KV("金额分辨率", mapOf(0 to "0.01", 1 to "1", 2 to "10", 3 to "100")[it] ?: "$it") }
                    c.status?.let { st ->
                        KV("刷卡器", when { st.readerFault -> "故障"; st.readerDisabled -> "被禁用"; else -> "正常" })
                        KV("卡状态", mapOf(0 to "空闲", 1 to "已出示卡", 2 to "扣款成功", 3 to "退币杆")[st.card] ?: "${st.card}")
                        KV("原始值", "0x%04x".format(st.raw))
                    }
                    var addr by remember { mutableStateOf(vm.settings.boxAddress) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { Field("盒子网络地址（插着 USB 转串口线时优先走 USB，拔掉才用这个地址；模拟器用 10.0.2.2:9200）", addr) { addr = it } }
                        Spacer(Modifier.width(10.dp))
                        SmallButton("应用", Color.White.copy(alpha = 0.12f), Color.White) { vm.updateSettings(vm.settings.copy(boxAddress = addr.trim())) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("复位盒子（启用刷卡器）", Color.White.copy(alpha = 0.12f), Color.White) { vm.resetBox() }
                        listOf(9600, 19200).forEach { b ->
                            SmallButton("$b", if (vm.settings.baud == b) Gold else Color.White.copy(alpha = 0.12f), if (vm.settings.baud == b) Ink else Color.White) {
                                vm.updateSettings(vm.settings.copy(baud = b))
                            }
                        }
                    }
                }
                Section("售卖") {
                    Toggle("测试价：每笔只向刷卡器要 $0.10（屏幕会写明）", vm.settings.testPrice) { vm.updateSettings(vm.settings.copy(testPrice = it)) }
                    Toggle("出货后上报“成功”（关 = 上报失败，刷卡器退款，用来演示退款）", vm.settings.reportDispensed) { vm.updateSettings(vm.settings.copy(reportDispensed = it)) }
                    Text("刷卡器在屏幕的哪一边", color = Muted, fontSize = 15.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        listOf(ReaderSide.RIGHT to "右边", ReaderSide.BELOW to "下面", ReaderSide.LEFT to "左边").forEach { (side, txt) ->
                            val on = vm.settings.readerSide == side
                            SmallButton(txt, if (on) Gold else Color.White.copy(alpha = 0.12f), if (on) Ink else Color.White) { vm.updateSettings(vm.settings.copy(readerSide = side)) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("无人操作多久进入待机动画", color = Muted, fontSize = 15.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        listOf(30, 60, 120, 300).forEach { sec ->
                            val on = vm.settings.attractAfterS == sec
                            SmallButton("${sec}秒", if (on) Gold else Color.White.copy(alpha = 0.12f), if (on) Ink else Color.White) { vm.updateSettings(vm.settings.copy(attractAfterS = sec)) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Field("机器名称", vm.settings.machineName) { vm.updateSettings(vm.settings.copy(machineName = it)) }
                }
                Section("商品（点一行修改）") {
                    vm.products.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { editing = p }.padding(vertical = 8.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ProductArt(p, Modifier.size(44.dp), shadow = false)
                            Spacer(Modifier.width(10.dp))
                            Text(p.code, color = Gold, fontWeight = FontWeight.Black, modifier = Modifier.width(44.dp))
                            Text("${p.zh} · ${p.en}", color = Color.White, modifier = Modifier.weight(1f))
                            Text(money(p.priceCents), color = Color.White, modifier = Modifier.width(80.dp))
                            Text("库存 ${p.stock}/${p.capacity}", color = if (p.stock == 0) Bad else Muted)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("全部补满", Color.White.copy(alpha = 0.12f), Color.White) { vm.refillAll() }
                        SmallButton("恢复默认商品", Color.White.copy(alpha = 0.12f), Color.White) { vm.restoreCatalog() }
                    }
                }
            }
            Column(Modifier.weight(0.8f).fillMaxHeight().clip(RoundedCornerShape(18.dp)).background(Color.Black).padding(12.dp)) {
                Text("通讯记录（最新在上）", color = Muted, fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
                LazyColumn(Modifier.fillMaxSize()) {
                    items(vm.log) { line ->
                        Text(line, color = Color(0xFF9BE59B), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        editing?.let { p -> ProductEditor(p, { editing = null }) { vm.updateProduct(p, it); editing = null } }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 16.dp).clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Line, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = Gold, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun KV(k: String, v: String) {
    Row { Text(k, color = Muted, modifier = Modifier.width(110.dp)); Text(v, color = Color.White) }
}

@Composable
private fun Toggle(text: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = Color.White, modifier = Modifier.weight(1f), fontSize = 16.sp)
        Switch(on, set, colors = SwitchDefaults.colors(checkedTrackColor = Gold, checkedThumbColor = Ink))
    }
}

@Composable
fun SmallButton(text: String, bg: Color, fg: Color, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(12.dp)).background(bg).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(text, color = fg, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Field(label: String, value: String, number: Boolean = false, set: (String) -> Unit) {
    OutlinedTextField(
        value, set, label = { Text(label) }, singleLine = true,
        textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
        colors = TextFieldDefaults.outlinedTextFieldColors(focusedBorderColor = Gold, unfocusedBorderColor = Line, focusedLabelColor = Gold, unfocusedLabelColor = Muted, cursorColor = Gold),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ProductEditor(p: Product, cancel: () -> Unit, save: (Product) -> Unit) {
    var en by remember { mutableStateOf(p.en) }
    var fr by remember { mutableStateOf(p.fr) }
    var zh by remember { mutableStateOf(p.zh) }
    var price by remember { mutableStateOf("%d.%02d".format(p.priceCents / 100, p.priceCents % 100)) }
    var stock by remember { mutableStateOf(p.stock.toString()) }
    var slot by remember { mutableStateOf(p.slot.toString()) }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(560.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFF141C2E)).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProductArt(p, Modifier.size(64.dp), shadow = false)
                Spacer(Modifier.width(12.dp))
                Text("修改 ${p.code}", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black)
            }
            Field("英文名", en) { en = it }
            Field("法文名", fr) { fr = it }
            Field("中文名", zh) { zh = it }
            Field("价格（$）", price, number = true) { price = it }
            Field("库存（最多 ${p.capacity}）", stock, number = true) { stock = it }
            Field("货道号（MDB 商品号，如 11 = A1）", slot, number = true) { slot = it }
            val cents = price.toBigDecimalOrNull()?.movePointRight(2)?.toInt()
            val st = stock.toIntOrNull()?.coerceIn(0, p.capacity)
            val sl = slot.toIntOrNull()?.takeIf { it in 1..99 }
            val ok = cents != null && cents in 1..99_99 && st != null && sl != null && en.isNotBlank()
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallButton("保存", if (ok) Gold else Color.White.copy(alpha = 0.1f), if (ok) Ink else Muted) {
                    if (ok) save(p.copy(en = en.trim(), fr = fr.trim(), zh = zh.trim(), priceCents = cents!!, stock = st!!, slot = sl!!))
                }
                SmallButton("取消", Color.White.copy(alpha = 0.12f), Color.White, cancel)
            }
        }
    }
}
