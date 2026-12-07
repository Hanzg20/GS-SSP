package com.goldsky.ssp.ourea

import android.graphics.Bitmap
import com.goldsky.ssp.ourea.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import com.goldsky.ssp.feature.retail.ui.EmptyArt
import com.goldsky.ssp.feature.retail.ui.EmptyState
import com.goldsky.ssp.feature.retail.ui.SkeletonCard
import com.goldsky.ssp.feature.retail.ui.glassCard
import com.goldsky.ssp.feature.retail.ui.shimmer
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.goldsky.ssp.db.OrderEntity
import com.goldsky.ssp.db.ParkedOrderEntity
import com.goldsky.ssp.feature.retail.RetailRepository
import com.goldsky.ssp.feature.retail.dine.checkItemRows
import com.goldsky.ssp.feature.retail.viewmodel.RetailViewModel
import com.goldsky.ssp.model.CartItem
import com.goldsky.ssp.model.Product
import com.goldsky.ssp.payment.TransactionRepository
import com.goldsky.ssp.ui.components.NumericKeypad
import com.goldsky.ssp.core.ui.R as CoreUiR
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Which of the sidebar's wired-up destinations is currently showing. */
enum class OureaDestination { TABLES, CHECKOUT, ONLINE, INSIGHTS, APEX, PRODUCTS, TRANSACTIONS, DAY_REPORT, DELIVERY, JOURNAL, SCAN_RECEIPT, DRAWER, SETTINGS }

/**
 * Left icon rail modeled on the reference screenshots' sidebar. Only wired
 * to destinations that already have a real screen behind them (Checkout,
 * Insights, Transactions, Settings) -- the reference also shows discount/
 * mail/notification icons with no corresponding feature in this codebase,
 * deliberately left out rather than built as dead UI.
 */
@Composable
fun OureaSidebar(current: OureaDestination, onSelect: (OureaDestination) -> Unit, onLock: () -> Unit, isManager: Boolean = true,
                 staff: com.goldsky.ssp.payment.StaffMember? = null, mascotMoves: Boolean = true, onlineNew: Int = 0) {
    Column(
        modifier = Modifier
            .fillMaxHeight()
            .width(64.dp)
            .background(OureaSidebar)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Ourea's mark (the logo's two leaves, 2026-12-06): the word under it would be navy on the dark sidebar.
        Image(
            painter = painterResource(R.drawable.ourea_mark),
            contentDescription = stringResource(R.string.ourea_goldsky),
            modifier = Modifier.size(width = 44.dp, height = 34.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))
        // The destinations scroll on a short screen; the clock, Settings and the lock stay at the bottom.
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        // Cashiers: checkout, delivery orders and their own transactions; managers also insights,
        // products, the journal (as on Iris) and Settings.
        if (isManager) {
            SidebarIcon(Icons.Default.Dashboard, current == OureaDestination.INSIGHTS) { onSelect(OureaDestination.INSIGHTS) }
            Spacer(modifier = Modifier.height(2.dp))
            // Apex (小海狸 / Beaver): the AI assistant, as the mascot itself (still while a payment is on screen).
            Box(Modifier.size(48.dp).clip(CircleShape).clickable { onSelect(OureaDestination.APEX) }, contentAlignment = Alignment.Center) {
                com.goldsky.ssp.feature.apex.BeaverMascot(44.dp, animate = mascotMoves, selected = current == OureaDestination.APEX, pollAlerts = true)
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
        // Dine-in: the floor first; the cart stays for take-out at the counter.
        if (com.goldsky.ssp.feature.retail.ui.isDineIn()) {
            SidebarIcon(Icons.Default.TableRestaurant, current == OureaDestination.TABLES) { onSelect(OureaDestination.TABLES) }
            Spacer(modifier = Modifier.height(2.dp))
        }
        SidebarIcon(Icons.Default.ShoppingCart, current == OureaDestination.CHECKOUT) { onSelect(OureaDestination.CHECKOUT) }
        Spacer(modifier = Modifier.height(2.dp))
        // Arke online orders (pickup): the badge counts paid orders nobody has accepted yet.
        SidebarIcon(Icons.Default.ShoppingBag, current == OureaDestination.ONLINE, badge = onlineNew) { onSelect(OureaDestination.ONLINE) }
        Spacer(modifier = Modifier.height(2.dp))
        if (isManager) {
            SidebarIcon(Icons.Default.Inventory2, current == OureaDestination.PRODUCTS) { onSelect(OureaDestination.PRODUCTS) }
            Spacer(modifier = Modifier.height(2.dp))
        }
        SidebarIcon(Icons.Default.History, current == OureaDestination.TRANSACTIONS || current == OureaDestination.DAY_REPORT) { onSelect(OureaDestination.TRANSACTIONS) }
        Spacer(modifier = Modifier.height(2.dp))
        SidebarIcon(Icons.Default.LocalShipping, current == OureaDestination.DELIVERY) { onSelect(OureaDestination.DELIVERY) }
        Spacer(modifier = Modifier.height(2.dp))
        // The cash drawer: whoever runs the till opens and closes it.
        SidebarIcon(Icons.Default.PointOfSale, current == OureaDestination.DRAWER) { onSelect(OureaDestination.DRAWER) }
        if (isManager) {
            Spacer(modifier = Modifier.height(2.dp))
            SidebarIcon(Icons.Default.MenuBook, current == OureaDestination.JOURNAL || current == OureaDestination.SCAN_RECEIPT) { onSelect(OureaDestination.JOURNAL) }
        }
        Spacer(modifier = Modifier.height(2.dp))
        }
        // The signed-in person's time clock.
        staff?.let {
            com.goldsky.ssp.feature.retail.screens.ClockButton(it, compact = true)
            Spacer(modifier = Modifier.height(2.dp))
        }
        if (isManager) SidebarIcon(Icons.Default.Settings, current == OureaDestination.SETTINGS) { onSelect(OureaDestination.SETTINGS) }
        Spacer(modifier = Modifier.height(2.dp))
        SidebarIcon(Icons.Default.Lock, false, onClick = onLock)
    }
}

/**
 * Selected state is a soft surface tint + gold icon, not a solid color-block
 * fill -- reads as refined/premium rather than a neon "AI app" highlight.
 */
@Composable
private fun SidebarIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, selected: Boolean, badge: Int = 0, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) OureaSurfaceVariant else Color.Transparent),
        contentAlignment = Alignment.Center
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, null, tint = if (badge > 0) OureaGold else if (selected) OureaGold else OureaTextSecondary)
        }
        if (badge > 0) {
            Box(Modifier.align(Alignment.TopEnd).padding(2.dp).size(18.dp).clip(CircleShape).background(Color(0xFFEF4444)),
                contentAlignment = Alignment.Center) {
                Text(if (badge > 9) "9+" else "$badge", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Black)
            }
        }
    }
}

/** Primary CTA using the logo's gold-to-amber sweep instead of a flat fill. */
@Composable
fun OureaGradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) OureaBrandGradient else Brush.horizontalGradient(listOf(OureaSurfaceVariant, OureaSurfaceVariant)))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimary)
                Spacer(modifier = Modifier.width(10.dp))
            }
            Text(text, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
    }
}

/**
 * Product grid (center) + cart panel (right) -- same data/state as
 * app/iris's checkout flow (RetailRepository.catalog, RetailViewModel),
 * new visual layout only. No product images are wired (Product.image_url
 * is usually null -- no real catalog images exist yet); cards use a
 * placeholder icon instead of fabricating stock photography like the
 * reference mockups show.
 */
/**
 * Dine-in: the checkout screen works one table's check. The cart is the round
 * being taken; what the kitchen already has is listed above it.
 */
class OureaCheckMode(
    val detail: com.goldsky.ssp.payment.DineRepository.CheckDetail,
    val busy: Boolean,
    val onSend: () -> Unit,
    val onBill: () -> Unit,
    val onPay: () -> Unit,
    val onBack: () -> Unit,
    val onVoid: (com.goldsky.ssp.payment.DineRepository.Item, String) -> Unit,
    val onCancelTable: () -> Unit
)

@Composable
fun OureaCheckoutScreen(viewModel: RetailViewModel, onPay: (method: String) -> Unit, checkMode: OureaCheckMode? = null, scanEnabled: Boolean = true) {
    val context = LocalContext.current
    val catalog by RetailRepository.catalog.collectAsState()
    val cart = viewModel.cart
    val total by viewModel.totalCents.collectAsState()
    val parkedOrders by viewModel.parkedOrders.collectAsState()
    var query by remember { mutableStateOf("") }
    var showHeldOrders by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf<String?>(null) } // null = "All"
    var optionsFor by remember { mutableStateOf<Product?>(null) }
    // Fly-to-cart: where the tapped card was (root coordinates), and where the cart is.
    var optionsFrom by remember { mutableStateOf<Rect?>(null) }
    val flights = remember { mutableStateListOf<CartFlight>() }
    var cartTarget by remember { mutableStateOf<Offset?>(null) }
    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    fun fly(product: Product, from: Rect?) {
        if (from != null && cartTarget != null) flights.add(CartFlight(System.nanoTime(), product.name, from))
    }
    val syncing by RetailRepository.syncing.collectAsState()
    // The discount panel: a cart line (its id), or the whole order ("").
    var discountFor by remember { mutableStateOf<String?>(null) }
    val quickService = com.goldsky.ssp.feature.retail.ui.isQuickService() && checkMode == null
    val categories = remember(catalog) { catalog.mapNotNull { it.category }.distinct().sorted() }
    val filtered = remember(catalog, query, selectedCategory) {
        catalog.filter { product ->
            // A typed (or, on Products, scanned) barcode finds its product too.
            (query.isBlank() || product.name.contains(query, ignoreCase = true) ||
                (query.trim().length >= 4 && product.barcode?.contains(query.trim()) == true)) &&
                (selectedCategory == null || product.category == selectedCategory)
        }
    }

    LaunchedEffect(Unit) { viewModel.loadParkedOrders(context) }

    // A keyboard-mode barcode scanner (USB / Bluetooth) adds what it reads; a dish
    // with options asks for them first, as a tap would.
    OureaScanTarget(enabled = scanEnabled) { code ->
        val product = RetailRepository.getProductByBarcode(code)
        if (product != null && product.modifierGroups.isNotEmpty()) { optionsFor = product; optionsFrom = null }
        else viewModel.addByBarcode(context, code)
    }

    // Full width for selling: the cart column scales with the screen (about 26%,
    // 260-340dp) and the categories are a chip row above the grid -- the fixed
    // 320dp cart plus a 130dp category column on the right left the product grid
    // squeezed between two dark side panels on narrower landscape screens.
    BoxWithConstraints(modifier = Modifier.fillMaxSize().onGloballyPositioned { rootOrigin = it.boundsInRoot().topLeft }) {
    val cartWidth = (maxWidth * 0.26f).coerceIn(260.dp, 340.dp)
    Row(modifier = Modifier.fillMaxSize()) {
        // Cart panel
        Column(
            modifier = Modifier
                .width(cartWidth)
                .fillMaxHeight()
                .background(OureaSurface)
                .onGloballyPositioned { val b = it.boundsInRoot(); cartTarget = Offset(b.center.x, b.top + b.height * 0.3f) }
                .padding(12.dp)
        ) {
            if (checkMode != null) {
                OureaCheckPanel(checkMode, viewModel)
            } else {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ourea_cart), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                if (parkedOrders.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(OureaSurfaceVariant)
                            .clickable { showHeldOrders = true }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Receipt, null, tint = OureaSkyBlue, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.ourea_held, parkedOrders.size), color = OureaTextPrimary, fontSize = 13.sp)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            val priced = viewModel.pricing()
            if (cart.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyState(EmptyArt.CART, stringResource(R.string.ourea_cart_empty), stringResource(R.string.ourea_cart_empty_hint))
                }
            } else LazyColumn(modifier = Modifier.weight(1f)) {
                itemsIndexed(cart, key = { _, item -> item.id }) { index, item ->
                    CartRow(
                        index + 1, item,
                        lineDiscountCents = priced.lines.getOrNull(index)?.lineDiscountCents ?: 0,
                        onIncrement = { viewModel.addItem(item.product, item.selectedModifiers) },
                        onDecrement = { viewModel.removeItem(item.id) },
                        onDiscount = { discountFor = item.id }
                    )
                }
            }
            // The order discount stays in sight under the lines (a long cart would scroll it away).
            viewModel.orderDiscount?.let { d ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { discountFor = "" }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.LocalOffer, null, tint = OureaGreen, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ourea_order_discount) + " · " + d.label, color = OureaGreen, fontWeight = FontWeight.SemiBold)
                        d.approvedBy?.let { Text(stringResource(R.string.ourea_disc_approved_by, it), color = OureaTextSecondary, fontSize = 12.sp) }
                    }
                    Text("−$${"%.2f".format(priced.orderDiscountCents / 100.0)}", color = OureaGreen, fontWeight = FontWeight.Bold)
                }
            }
            // The customer's loyalty points (shows only when the store has loyalty on).
            if (cart.isNotEmpty()) com.goldsky.ssp.feature.retail.ui.LoyaltyMemberBar(viewModel)
            if (quickService && cart.isNotEmpty()) OureaOrderOptions(viewModel)
            Divider(color = OureaSurfaceVariant)
            Spacer(modifier = Modifier.height(12.dp))
            // Subtotal / tax / total, the same figures the customer sees on Ourea Eye.
            val sale = viewModel.checkoutSale()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.ourea_subtotal), color = OureaTextSecondary, fontSize = 13.sp)
                Text("$${"%.2f".format((sale.subtotalCents + sale.discountCents) / 100.0)}", color = OureaTextSecondary, fontSize = 13.sp)
            }
            if (sale.discountCents > 0) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.ourea_discounts), color = OureaGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("−$${"%.2f".format(sale.discountCents / 100.0)}", color = OureaGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.ourea_tax), color = OureaTextSecondary, fontSize = 13.sp)
                Text("$${"%.2f".format(sale.taxCents / 100.0)}", color = OureaTextSecondary, fontSize = 13.sp)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.ourea_total), color = OureaTextSecondary)
                Text("$${"%.2f".format((sale.subtotalCents + sale.taxCents) / 100.0)}", color = OureaTextPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Spacer(modifier = Modifier.height(12.dp))
            if (cart.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.parkCurrentOrder(context) },
                        modifier = Modifier.weight(1f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Icon(Icons.Default.Schedule, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.ourea_hold_order), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { discountFor = "" },
                        modifier = Modifier.weight(1f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Icon(Icons.Default.LocalOffer, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.ourea_order_discount), maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
            // How the customer pays IS the checkout: card (most sales, with the amount), then
            // cash / QR / member card -- no separate "how to pay" screen (owner, 2026-10-16).
            val payTotal = sale.subtotalCents + sale.taxCents
            OureaGradientButton(
                text = stringResource(R.string.ourea_pay_card, "$" + "%.2f".format(payTotal / 100.0)),
                onClick = { if (total > 0) onPay("CARD") },
                enabled = total > 0,
                icon = Icons.Default.CreditCard,
                modifier = Modifier.fillMaxWidth().height(52.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    Triple("CASH", R.string.ourea_cash, Icons.Default.Payments),
                    Triple("QR", R.string.ourea_qr_code, Icons.Default.QrCode2),
                    Triple("MEMBER", R.string.ourea_member_card, Icons.Default.CardMembership)
                ).forEach { (key, label, icon) ->
                    OutlinedButton(
                        onClick = { if (total > 0) onPay(key) },
                        enabled = total > 0,
                        modifier = Modifier.weight(1f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) {
                        Icon(icon, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(label), maxLines = 1, fontSize = 13.sp)
                    }
                }
            }
            }
        }

        optionsFor?.let { product ->
            com.goldsky.ssp.feature.retail.ui.ModifierSelectionSheet(
                product = product,
                onConfirm = { mods -> viewModel.addItem(product, mods); fly(product, optionsFrom); optionsFor = null },
                onDismiss = { optionsFor = null }
            )
        }

        discountFor?.let { id ->
            val item = cart.find { it.id == id }
            if (id == "" || item != null) {
                // An order discount works on what's left after the line discounts.
                val priced = viewModel.pricing()
                OureaDiscountDialog(
                    target = item?.product?.name ?: stringResource(R.string.ourea_whole_order),
                    baseCents = item?.totalPriceCents ?: (priced.grossCents - priced.lineDiscountCents),
                    forOrder = item == null,
                    current = item?.discount ?: viewModel.orderDiscount.takeIf { item == null },
                    onApply = { d ->
                        if (item != null) viewModel.applyLineDiscount(item.id, d) else viewModel.applyOrderDiscount(d)
                        discountFor = null
                    },
                    onDismiss = { discountFor = null }
                )
            } else discountFor = null
        }

        if (showHeldOrders) {
            OureaHeldOrdersDialog(
                orders = parkedOrders,
                summary = viewModel::parkedSummary,
                onResume = { entity ->
                    showHeldOrders = false
                    viewModel.resumeOrder(context, entity)
                },
                onDismiss = { showHeldOrders = false }
            )
        }

        // Product grid
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
        Column(modifier = Modifier.fillMaxSize().background(OureaBackground).padding(horizontal = 12.dp, vertical = 10.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.ourea_search_products), color = OureaTextSecondary) },
                leadingIcon = { Icon(Icons.Default.Search, null, tint = OureaTextSecondary) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = OureaSurface,
                    unfocusedContainerColor = OureaSurface,
                    focusedTextColor = OureaTextPrimary,
                    unfocusedTextColor = OureaTextPrimary,
                    focusedBorderColor = OureaSkyBlue,
                    unfocusedBorderColor = OureaSurfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            )
            if (categories.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                OureaCategoryChips(categories = categories, selected = selectedCategory, onSelect = { selectedCategory = it })
            }
            Spacer(modifier = Modifier.height(10.dp))
            if (catalog.isEmpty() && syncing) {
                ProductGridSkeleton(140.dp)
            } else if (filtered.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (catalog.isEmpty()) EmptyState(EmptyArt.BOX, stringResource(R.string.ourea_no_products_yet_add_some))
                    else EmptyState(EmptyArt.BOX, stringResource(R.string.ourea_no_matching_products))
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 140.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(filtered) { product ->
                        ProductCard(product) { from ->
                            // A dish with options (spice, add-ons) asks for them first.
                            if (product.modifierGroups.isNotEmpty()) { optionsFor = product; optionsFrom = from }
                            else { viewModel.addItem(product); fly(product, from) }
                        }
                    }
                }
            }
        }
        OureaScanBanner(viewModel, Modifier.align(Alignment.TopCenter).padding(top = 64.dp))
        }
    }
    // The flying chips, above everything; they never take a touch.
    flights.forEach { f ->
        key(f.id) {
            val target = cartTarget
            if (target != null) FlyingToCart(f, target - rootOrigin, rootOrigin) { flights.remove(f) }
        }
    }
    }
}

/** One product on its way into the cart. */
class CartFlight(val id: Long, val label: String, val from: Rect)

/**
 * The tapped product's name, as a small pill, arcing into the cart in 320 ms and
 * shrinking as it lands. Purely visual: the item is already in the cart when this
 * starts, so tapping fast is never slowed down.
 */
@Composable
private fun FlyingToCart(flight: CartFlight, target: Offset, rootOrigin: Offset, onDone: () -> Unit) {
    val p = remember { Animatable(0f) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(320, easing = FastOutSlowInEasing)); onDone() }
    val density = LocalDensity.current
    val start = flight.from.center - rootOrigin
    val lift = with(density) { 70.dp.toPx() }
    val t = p.value
    val pos = Offset(start.x + (target.x - start.x) * t, start.y + (target.y - start.y) * t - lift * sin(PI.toFloat() * t))
    var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    Box(
        Modifier
            .offset { IntOffset((pos.x - size.width / 2).roundToInt(), (pos.y - size.height / 2).roundToInt()) }
            .onGloballyPositioned { size = it.size }
            .graphicsLayer { val s = 1f - 0.55f * t; scaleX = s; scaleY = s; alpha = 1f - 0.6f * t * t }
            .clip(RoundedCornerShape(20.dp))
            .background(OureaGold)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(flight.label, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 160.dp))
    }
}

/** Placeholder product cards while the catalogue is first loading. */
@Composable
private fun ProductGridSkeleton(minCell: androidx.compose.ui.unit.Dp) {
    LazyVerticalGrid(columns = GridCells.Adaptive(minSize = minCell), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), userScrollEnabled = false) {
        items(12) { SkeletonCard(Modifier.fillMaxWidth()) }
    }
}

/**
 * Category filter as one scrollable chip row above the grid (was a 130dp column
 * on the right). Only shown once a product has a category (Product.category
 * rides in attributes JSONB and is null until something sets it).
 */
@Composable
private fun OureaCategoryChips(categories: List<String>, selected: String?, onSelect: (String?) -> Unit) {
    // Each chip's place in the row; the gold pill slides (with a little spring) to the
    // selected one instead of the colour jumping.
    val places = remember { mutableStateMapOf<String?, Rect>() }
    val density = LocalDensity.current
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        // Chip backgrounds sit below the pill (were on the chips: the pill slid under them).
        places.values.forEach { r ->
            Box(Modifier.offset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                .clip(RoundedCornerShape(20.dp)).background(OureaSurface))
        }
        SpringIndicator(places[selected], RoundedCornerShape(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (listOf<String?>(null) + categories).forEach { c ->
                // Selected look only once the pill is under it (first frame: no pill yet).
                OureaCategoryChip(c ?: stringResource(R.string.ourea_all), selected == c && places[selected] != null,
                    Modifier.onGloballyPositioned { places[c] = Rect(it.positionInParent(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
                ) { onSelect(c) }
            }
        }
    }
}

/** The selection pill behind a row/column of choices, springing to [place] (parent coordinates). */
@Composable
private fun SpringIndicator(place: Rect?, shape: androidx.compose.ui.graphics.Shape, color: Color = OureaGold) {
    if (place == null) return
    val x = remember { Animatable(place.left) }
    val y = remember { Animatable(place.top) }
    val w = remember { Animatable(place.width) }
    val h = remember { Animatable(place.height) }
    LaunchedEffect(place) {
        val spec = spring<Float>(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow)
        kotlinx.coroutines.coroutineScope {
            launch { x.animateTo(place.left, spec) }; launch { y.animateTo(place.top, spec) }
            launch { w.animateTo(place.width, spec) }; launch { h.animateTo(place.height, spec) }
        }
    }
    val density = LocalDensity.current
    Box(
        Modifier
            .offset { IntOffset(x.value.roundToInt(), y.value.roundToInt()) }
            .size(with(density) { w.value.toDp() }, with(density) { h.value.toDp() })
            .clip(shape)
            .background(color)
    )
}

@Composable
private fun OureaCategoryChip(label: String, isSelected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            // See-through: the backgrounds and the sliding pill are drawn behind the row.
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 14.dp)
    ) {
        // The label turns light as the pill arrives, not before (white on the light chip vanished).
        val labelColor by androidx.compose.animation.animateColorAsState(
            if (isSelected) MaterialTheme.colorScheme.onPrimary else OureaTextPrimary, tween(260, delayMillis = 60), label = "chipLabel")
        Text(
            label,
            color = labelColor,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            fontSize = 14.sp,
            maxLines = 1
        )
    }
}

/**
 * Product/inventory browsing (reference screenshots' "产品管理" screen); tapping
 * a product opens its stock (shared StockDialog: receive, count, adjust, history --
 * through the retail_stock_* RPCs, 2026-11-01). Deliberately NOT add/edit/delete: `public.products`' RLS only
 * grants INSERT/UPDATE to `authenticated` users with `catalog.manage`
 * permission (a real human CMP login) -- Ourea's device authenticates
 * anonymously and has no write policy at all, by design (a POS terminal
 * shouldn't be able to rewrite the shared price catalog). Real catalog
 * management belongs in gs-ssp-cmp, which already has the permission model
 * for it (just no UI yet) -- see docs/system_architecture.md for the
 * decision trail. This screen only surfaces what's already synced: browse/
 * search/filter by category, see stock levels where CMP has set them.
 */
@Composable
fun OureaProductsScreen() {
    val catalog by RetailRepository.catalog.collectAsState()
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    val categories = remember(catalog) { catalog.mapNotNull { it.category }.distinct().sorted() }
    val filtered = remember(catalog, query, selectedCategory) {
        catalog.filter { product ->
            // A typed (or, on Products, scanned) barcode finds its product too.
            (query.isBlank() || product.name.contains(query, ignoreCase = true) ||
                (query.trim().length >= 4 && product.barcode?.contains(query.trim()) == true)) &&
                (selectedCategory == null || product.category == selectedCategory)
        }
    }
    val outOfStockCount = remember(catalog) { catalog.count { (it.stockQty ?: 1) <= 0 } }
    // The stock list (low levels, 7-day sales) for the dialog; reloaded after a change.
    var stockTick by remember { mutableStateOf(0) }
    var stock by remember { mutableStateOf<Map<String, com.goldsky.ssp.payment.InventoryRepository.Item>>(emptyMap()) }
    LaunchedEffect(stockTick) { com.goldsky.ssp.payment.InventoryRepository.list()?.let { l -> stock = l.associateBy { it.id } } }
    var stockFor by remember { mutableStateOf<Product?>(null) }
    val lowStockCount = remember(catalog) { catalog.count { (it.stockQty ?: Int.MAX_VALUE) in 1..5 } }
    // A scanned item opens its stock (receive / count while the box is in hand);
    // a code we don't know goes in the search box, so it shows "no matching products".
    OureaScanTarget(enabled = stockFor == null) { code ->
        val p = RetailRepository.getProductByBarcode(code)
        if (p != null) { query = ""; selectedCategory = null; stockFor = p } else query = code
    }

    Row(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight().background(OureaBackground).padding(16.dp)) {
            Text(stringResource(R.string.ourea_products), color = OureaTextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ourea_products_count, catalog.size), color = OureaTextSecondary, fontSize = 13.sp)
                if (lowStockCount > 0) {
                    Text("  ·  ", color = OureaTextSecondary, fontSize = 13.sp)
                    Text(stringResource(R.string.ourea_low_stock_count, lowStockCount), color = OureaGold, fontSize = 13.sp)
                }
                if (outOfStockCount > 0) {
                    Text("  ·  ", color = OureaTextSecondary, fontSize = 13.sp)
                    Text(stringResource(R.string.ourea_out_of_stock_count, outOfStockCount), color = OureaRed, fontSize = 13.sp)
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.ourea_search_products), color = OureaTextSecondary) },
                leadingIcon = { Icon(Icons.Default.Search, null, tint = OureaTextSecondary) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = OureaSurface,
                    unfocusedContainerColor = OureaSurface,
                    focusedTextColor = OureaTextPrimary,
                    unfocusedTextColor = OureaTextPrimary,
                    focusedBorderColor = OureaSkyBlue,
                    unfocusedBorderColor = OureaSurfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(16.dp))
            val syncing by RetailRepository.syncing.collectAsState()
            if (catalog.isEmpty() && syncing) {
                ProductGridSkeleton(160.dp)
            } else if (filtered.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (catalog.isEmpty()) EmptyState(EmptyArt.BOX, stringResource(R.string.ourea_no_products_yet_add_some))
                    else EmptyState(EmptyArt.BOX, stringResource(R.string.ourea_no_matching_products))
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 160.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(filtered) { product -> ProductCard(product, onOpen = { stockFor = product }) }
                }
            }
        }

        if (categories.isNotEmpty()) {
            OureaCategoryRail(categories = categories, selected = selectedCategory, onSelect = { selectedCategory = it })
        }
    }

    stockFor?.let { p ->
        com.goldsky.ssp.feature.retail.screens.StockDialog(
            item = stock[p.id] ?: com.goldsky.ssp.payment.InventoryRepository.Item(p.id, p.name, p.barcode, p.category, p.price_cents, p.stockQty),
            onChanged = { stockTick++ },
            onDismiss = { stockFor = null }
        )
    }
}

@Composable
private fun OureaCategoryRail(categories: List<String>, selected: String?, onSelect: (String?) -> Unit) {
    Column(
        modifier = Modifier
            .width(130.dp)
            .fillMaxHeight()
            .background(OureaSurface)
            .padding(vertical = 16.dp, horizontal = 8.dp)
    ) {
        val places = remember { mutableStateMapOf<String?, Rect>() }
        Box {
            SpringIndicator(places[selected], RoundedCornerShape(10.dp), OureaSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                (listOf<String?>(null) + categories).forEach { c ->
                    OureaCategoryRailItem(c ?: stringResource(R.string.ourea_all), selected == c,
                        Modifier.onGloballyPositioned { places[c] = Rect(it.positionInParent(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
                    ) { onSelect(c) }
                }
            }
        }
    }
}

@Composable
private fun OureaCategoryRailItem(label: String, isSelected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 12.dp)
    ) {
        Text(
            label,
            color = if (isSelected) OureaGold else OureaTextSecondary,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * onDecrement reuses RetailViewModel.removeItem, which drops to full
 * removal (not qty 0) at qty=1 -- so "-" at qty=1 behaves as delete, same as
 * the old single X button did, just also exposed as an explicit "+" now.
 */
@Composable
private fun CartRow(number: Int, item: CartItem, lineDiscountCents: Int = 0, onIncrement: () -> Unit, onDecrement: () -> Unit,
                    // Null: no discounts here (a dine-in round goes to the kitchen without prices off).
                    onDiscount: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Line number, so the cashier and customer can point at "line 3".
        Text("$number", color = OureaTextSecondary, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.width(24.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(item.product.name, color = OureaTextPrimary, fontWeight = FontWeight.Medium)
            if (item.selectedModifiers.isNotEmpty()) {
                Text("+ " + item.selectedModifiers.joinToString(", ") { it.name }, color = OureaSkyBlue, fontSize = 12.sp)
            }
            Text("$${"%.2f".format(item.unitPriceCents / 100.0)} × ${item.quantity}", color = OureaTextSecondary, fontSize = 12.sp)
            val d = item.discount
            if (onDiscount != null) Text(
                if (d != null) d.label + (d.percentBps?.let { " ${it / 100}%" } ?: "") + " · −$${"%.2f".format(lineDiscountCents / 100.0)}"
                else stringResource(R.string.ourea_disc_add),
                color = if (d != null) OureaGreen else OureaSkyBlue,
                fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onDiscount).padding(vertical = 4.dp, horizontal = 2.dp)
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            if (lineDiscountCents > 0) {
                Text("$${"%.2f".format(item.totalPriceCents / 100.0)}", color = OureaTextSecondary, fontSize = 12.sp, textDecoration = TextDecoration.LineThrough)
            }
            Text("$${"%.2f".format((item.totalPriceCents - lineDiscountCents) / 100.0)}", color = OureaTextPrimary)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Row(
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(OureaSurfaceVariant),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onDecrement, modifier = Modifier.size(28.dp)) {
                Icon(if (item.quantity > 1) Icons.Default.Remove else Icons.Default.Close, null, tint = OureaTextSecondary, modifier = Modifier.size(16.dp))
            }
            Text("${item.quantity}", color = OureaTextPrimary, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
            IconButton(onClick = onIncrement, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Add, null, tint = OureaSkyBlue, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun ProductCard(product: Product, onOpen: (() -> Unit)? = null, onAdd: ((from: Rect?) -> Unit)? = null) {
    val outOfStock = (product.stockQty ?: 1) <= 0
    // Where this card is, for the fly-to-cart pill.
    var bounds by remember { mutableStateOf<Rect?>(null) }
    Column(
        modifier = Modifier
            .onGloballyPositioned { bounds = it.boundsInRoot() }
            .glassCard(RoundedCornerShape(16.dp), elevation = 2.dp)
            // The whole card adds to the cart, not just the "+".
            .let { if (onAdd != null && !outOfStock) it.clickable { onAdd(bounds) } else if (onOpen != null) it.clickable { onOpen() } else it }
            .padding(12.dp)
            .let { if (outOfStock) it.alpha(0.5f) else it }
    ) {
        // No product photos in the catalog yet: no 72dp placeholder box either --
        // it only made every card taller, i.e. fewer products per screen.
        Text(product.name, color = OureaTextPrimary, fontWeight = FontWeight.Medium, maxLines = 2)
        product.category?.let { Text(it, color = OureaTextSecondary, fontSize = 11.sp) }
        product.stockQty?.let { OureaStockBadge(it, Modifier.padding(top = 4.dp)) }
        Spacer(modifier = Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("$${"%.2f".format(product.price_cents / 100.0)}", color = OureaGold, fontWeight = FontWeight.Bold)
            // onAdd == null: read-only context (Products/inventory screen) -- no add-to-cart affordance at all,
            // rather than a "+" button that does nothing.
            if (onAdd != null) {
                IconButton(onClick = { onAdd(bounds) }, enabled = !outOfStock, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.AddCircle, null, tint = if (outOfStock) OureaTextSecondary else OureaSkyBlue)
                }
            }
        }
    }
}

/**
 * Reads Product.stockQty (rides in `attributes.stock_qty`, see that
 * property's doc comment -- no products have this set yet unless someone
 * seeds it via SQL, same as category). Threshold of 5 for "low" is a
 * reasonable default, not a value WizarPOS/CMP has specified anywhere.
 */
@Composable
private fun OureaStockBadge(stockQty: Int, modifier: Modifier = Modifier) {
    val (label, color) = when {
        stockQty <= 0 -> stringResource(R.string.ourea_out_of_stock) to OureaRed
        stockQty <= 5 -> stringResource(R.string.ourea_low_left, stockQty) to OureaGold
        else -> stringResource(R.string.ourea_in_stock, stockQty) to OureaTextSecondary
    }
    Box(
        modifier = modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.15f)).padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(label, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BillLine(label: String, cents: Int, labelColor: Color) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = labelColor)
        Text("$${"%.2f".format(cents / 100.0)}", color = OureaTextPrimary)
    }
}

/**
 * Secondary payment-method button (Cash/QR/Member) -- outline style, unlike
 * the gold-gradient primary Charge Card CTA. Full-width and stacked, not a
 * side-by-side 2-up row: this column measures narrower on-device than its
 * 320dp cap (the sidebar + 340dp Bill Details panel eat most of the
 * landscape width at this app's real target resolution), and a 2-up row
 * left too little space per button -- "QR Code" wrapped/ellipsized even at
 * a shrunk font, visually confirmed on-device before switching to stacked.
 * fontSize=14sp/maxLines=1/ellipsis stay as a safety margin regardless.
 */
@Composable
private fun OureaPaymentMethodButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .height(52.dp)
            .glassCard(RoundedCornerShape(12.dp), elevation = 1.dp, color = OureaSurfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = OureaSkyBlue, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(text, color = OureaTextPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun formatCents(cents: Int) = "$${"%.2f".format(cents / 100.0)}"

/**
 * Cash tendered entry -- digits typed on the keypad shift into a
 * calculator-style amount (typing "5","0","0" reads $5.00), mirroring how
 * card-terminal cash-drawer apps commonly take tendered amount. Confirm is
 * disabled until the tendered amount covers the total, so triggerCashPayment
 * never has to reject a negative change on its own.
 */
@Composable
fun OureaCashDialog(totalCents: Int, onConfirm: (cashReceivedCents: Int) -> Unit, onDismiss: () -> Unit) {
    var receivedCents by remember { mutableStateOf(0) }
    val change = receivedCents - totalCents

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.medium, color = OureaSurface, tonalElevation = 8.dp) {
            // verticalScroll, not just wrap-content: the title+total+amount+change+4-row
            // keypad+buttons stack taller than this device's actual usable screen height at
            // landscape -- without scroll the bottom rows (incl. Confirm/Cancel) render past
            // the physical display edge and are simply unreachable. Visually confirmed
            // on-device before adding this.
            Column(
                modifier = Modifier.padding(24.dp).width(320.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.ourea_cash_payment), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.ourea_total_due_amount, formatCents(totalCents)), color = OureaTextSecondary)
                Spacer(modifier = Modifier.height(16.dp))
                Text(formatCents(receivedCents), color = OureaGold, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (change >= 0) stringResource(R.string.ourea_change, formatCents(change)) else stringResource(R.string.ourea_amount_short, formatCents(-change)),
                    color = if (change >= 0) OureaTextSecondary else OureaRed
                )
                Spacer(modifier = Modifier.height(12.dp))
                NumericKeypad(
                    onNumberClick = { digit ->
                        // Check the post-multiplication value, not the pre-multiplication one --
                        // gating on the old value let a single keystroke jump from just under the
                        // $100,000 cap to ~10x over it (e.g. 9_999_999 -> 99_999_999) before the
                        // guard caught the next digit.
                        val next = receivedCents * 10 + digit.toInt()
                        if (next <= 100_000_00) receivedCents = next
                    },
                    onBackSpace = { receivedCents /= 10 },
                    onConfirm = { if (receivedCents >= totalCents) onConfirm(receivedCents) }
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.ourea_cancel)) }
                    Button(
                        onClick = { onConfirm(receivedCents) },
                        enabled = receivedCents >= totalCents,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = OureaGold, contentColor = MaterialTheme.colorScheme.onPrimary)
                    ) { Text(stringResource(R.string.ourea_confirm)) }
                }
            }
        }
    }
}

/** Matches VipRepository.resolveCardUidByQrCode's expected format (see feature/wash's member-QR-scan regex). */
private val MEMBER_CODE_REGEX = Regex("^[A-Za-z0-9]{6}$")

/**
 * Manual member-code entry (staff-typed, or a barcode scanner acting as a
 * keyboard) -- see MainActivity.triggerVipPayment's doc comment for why
 * this isn't an NFC tap. Submit stays disabled until the code matches the
 * 6-character format (shortened from 12, 2026-09-20) VipRepository actually
 * looks up, so an obviously malformed code never round-trips to the backend.
 */
@Composable
fun OureaMemberDialog(onSubmit: (code: String) -> Unit, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    val isValid = MEMBER_CODE_REGEX.matches(code)

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.medium, color = OureaSurface, tonalElevation = 8.dp) {
            Column(modifier = Modifier.padding(24.dp).width(340.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.ourea_member_card), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.ourea_enter_or_scan_the_6), color = OureaTextSecondary, fontSize = 13.sp)
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = code,
                    onValueChange = { if (it.length <= 6) code = it.uppercase() },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.ourea_abcd12), color = OureaTextSecondary) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = OureaSurfaceVariant,
                        unfocusedContainerColor = OureaSurfaceVariant,
                        focusedTextColor = OureaTextPrimary,
                        unfocusedTextColor = OureaTextPrimary,
                        focusedBorderColor = OureaSkyBlue,
                        unfocusedBorderColor = OureaSurfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(20.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.ourea_cancel)) }
                    Button(
                        onClick = { onSubmit(code) },
                        enabled = isValid,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = OureaGold, contentColor = MaterialTheme.colorScheme.onPrimary)
                    ) { Text(stringResource(R.string.ourea_charge)) }
                }
            }
        }
    }
}

/**
 * Waiting-for-scan QR dialog, driven by OureaQrUiState (Creating while the
 * session is being requested, Ready once QrUtils has a bitmap to show).
 * Resolution (paid/expired/error) is reported through the shared
 * OureaPaymentResultDialog like every other payment method, not here --
 * this dialog only ever shows the code and lets staff cancel out.
 */
@Composable
fun OureaQrPaymentDialog(state: OureaQrUiState, onCancel: () -> Unit) {
    Dialog(onDismissRequest = onCancel) {
        Surface(shape = MaterialTheme.shapes.medium, color = OureaSurface, tonalElevation = 8.dp) {
            Column(
                modifier = Modifier.padding(24.dp).width(320.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.ourea_scan_to_pay), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(16.dp))
                when (state) {
                    is OureaQrUiState.Ready -> {
                        Text(formatCents(state.totalCents), color = OureaGold, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Spacer(modifier = Modifier.height(12.dp))
                        Image(
                            bitmap = state.bitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.ourea_payment_qr_code),
                            modifier = Modifier.size(240.dp).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(8.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.goldsky.ssp.feature.retail.ui.PaymentRadar(OureaGold, size = 40.dp) {
                                Icon(Icons.Default.QrCodeScanner, null, tint = OureaGold, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.ourea_waiting_for_customer_to_complete), color = OureaTextSecondary, fontSize = 13.sp)
                        }
                    }
                    else -> {
                        // Where the code will appear, shimmering until it does.
                        Box(Modifier.size(240.dp).shimmer(RoundedCornerShape(8.dp)))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(stringResource(R.string.ourea_creating_qr_code), color = OureaTextSecondary)
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ourea_cancel)) }
            }
        }
    }
}

/**
 * Ourea's own dashboard, replacing feature/apex's InsightsScreen (a 2-line
 * revenue/count stub) for this app shell only -- app/iris still uses the
 * shared InsightsScreen unchanged, this is deliberately NOT a shared-module
 * edit. Stat cards + recent-orders list, styled after the reference
 * screenshots' dashboard layout at C:\goldsky\Requirment\Ourea\D1.jpg, but
 * in Ourea's own gold/sky-blue palette rather than the reference's flat
 * orange (see OureaTheme.kt's doc comment on why). Every number here comes
 * from TransactionRepository.getAllLocal() -- the same real local order
 * history TransactionHistoryScreen reads -- nothing is fabricated; a fresh
 * device with no orders yet shows zeros and an empty list, not sample data.
 */
@Composable
fun OureaDashboardScreen() {
    val context = LocalContext.current
    var orders by remember { mutableStateOf<List<OrderEntity>>(emptyList()) }

    LaunchedEffect(Unit) {
        orders = TransactionRepository.getAllLocal(context)
    }

    val todayStartMillis = remember {
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    val todaysPaid = orders.filter { it.createdAt >= todayStartMillis && it.status == "PAID" }
    val revenueCents = todaysPaid.sumOf { it.amountCents }
    val orderCount = todaysPaid.size
    val avgOrderCents = if (orderCount > 0) revenueCents / orderCount else 0

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text(stringResource(R.string.ourea_dashboard), color = OureaTextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            SimpleDateFormat("EEEE, MMMM d", androidx.compose.ui.platform.LocalConfiguration.current.locales[0]).format(java.util.Date()),
            color = OureaTextSecondary, fontSize = 14.sp
        )
        Spacer(modifier = Modifier.height(20.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            OureaStatCard(stringResource(R.string.ourea_todays_revenue), formatCents(revenueCents), Icons.Default.AttachMoney, OureaGreen, Modifier.weight(1f))
            OureaStatCard(stringResource(R.string.ourea_todays_orders), orderCount.toString(), Icons.Default.ShoppingCart, OureaSkyBlue, Modifier.weight(1f))
            OureaStatCard(stringResource(R.string.ourea_avg_order), formatCents(avgOrderCents), Icons.Default.TrendingUp, OureaGold, Modifier.weight(1f))
        }

        Spacer(modifier = Modifier.height(24.dp))
        Text(stringResource(R.string.ourea_recent_orders), color = OureaTextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(12.dp))

        val recent = remember(orders) { orders.take(8) }
        if (recent.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(16.dp)).background(OureaSurface),
                contentAlignment = Alignment.Center
            ) {
                EmptyState(EmptyArt.CHART, stringResource(R.string.ourea_no_orders_yet_today))
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(16.dp)).background(OureaSurface),
                contentPadding = PaddingValues(8.dp)
            ) {
                items(recent) { order -> OureaRecentOrderRow(order) }
            }
        }
    }
}

@Composable
private fun OureaStatCard(label: String, value: String, icon: ImageVector, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.clip(RoundedCornerShape(16.dp)).background(OureaSurface).padding(20.dp)
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = accent, modifier = Modifier.size(22.dp))
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(value, color = OureaTextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(label, color = OureaTextSecondary, fontSize = 13.sp)
    }
}

@Composable
private fun OureaRecentOrderRow(order: OrderEntity) {
    val (icon, methodLabel) = when (order.paymentMethod) {
        "CREDIT_CARD" -> Icons.Default.CreditCard to stringResource(R.string.ourea_method_card)
        "CASH" -> Icons.Default.Payments to stringResource(R.string.ourea_method_cash)
        "QR_CODE" -> Icons.Default.QrCode to stringResource(R.string.ourea_method_qr)
        "VIP_CARD" -> Icons.Default.Badge to stringResource(R.string.ourea_method_member)
        else -> Icons.Default.Receipt to order.paymentMethod
    }
    val (statusColor, statusLabel) = when (order.status) {
        "PAID" -> OureaGreen to "Paid"
        "PENDING" -> OureaGold to "Pending"
        else -> OureaRed to order.status
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(OureaSurfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = OureaSkyBlue, modifier = Modifier.size(18.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(methodLabel, color = OureaTextPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(
                SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(order.createdAt)),
                color = OureaTextSecondary, fontSize = 12.sp
            )
        }
        Text(formatCents(order.amountCents), color = OureaTextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Spacer(modifier = Modifier.width(12.dp))
        Box(
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(statusColor.copy(alpha = 0.18f)).padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(statusLabel, color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/**
 * Lists orders parked via RetailViewModel.parkCurrentOrder (see the "挂单"
 * button in the Posly reference screenshots). Tapping Resume hands the
 * entity back to RetailViewModel.resumeOrder, which decodes the saved cart
 * back onto the current one -- see that function's doc comment for the
 * real bug fixed there while wiring this dialog up.
 */
@Composable
fun OureaHeldOrdersDialog(orders: List<ParkedOrderEntity>, summary: (ParkedOrderEntity) -> String, onResume: (ParkedOrderEntity) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.medium, color = OureaSurface, tonalElevation = 8.dp) {
            Column(modifier = Modifier.padding(24.dp).width(360.dp).heightIn(max = 500.dp)) {
                Text(stringResource(R.string.ourea_held_orders), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(16.dp))
                if (orders.isEmpty()) {
                    Text(stringResource(R.string.ourea_nothing_held_right_now), color = OureaTextSecondary)
                } else {
                    LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(orders) { order ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(OureaSurfaceVariant)
                                    .clickable { onResume(order) }
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    // The items, so held orders can be told apart (all are "Quick Order").
                                    Text(
                                        summary(order).ifBlank { order.tableName ?: stringResource(R.string.ourea_quick_order) },
                                        color = OureaTextPrimary, fontWeight = FontWeight.Medium, maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                    )
                                    Text(
                                        SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(order.createdAt)),
                                        color = OureaTextSecondary, fontSize = 12.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(formatCents(order.subtotalCents), color = OureaGold, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ourea_close)) }
            }
        }
    }
}

/**
 * Quick-service counter: dine-in / take-out and the order note, both printed
 * on the kitchen ticket. Only shown when Settings > Business type says so.
 */
@Composable
private fun OureaOrderOptions(viewModel: RetailViewModel) {
    var editingNote by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(OureaSurfaceVariant).padding(3.dp)
        ) {
            listOf(false to R.string.ourea_dine_in, true to R.string.ourea_takeout).forEach { (takeout, label) ->
                val selected = viewModel.takeout == takeout
                Box(
                    modifier = Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (selected) OureaSkyBlue else Color.Transparent)
                        .clickable { viewModel.takeout = takeout },
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(label), color = if (selected) Color.White else OureaTextPrimary, fontWeight = FontWeight.Bold)
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .border(1.dp, OureaSurfaceVariant, RoundedCornerShape(10.dp))
                .clickable { editingNote = true }.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Edit, null, tint = OureaTextSecondary, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(8.dp))
            val note = viewModel.orderNote
            Text(
                note.ifBlank { stringResource(R.string.ourea_add_note) },
                color = if (note.isBlank()) OureaTextSecondary else OureaTextPrimary,
                fontWeight = if (note.isBlank()) FontWeight.Normal else FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp
            )
        }
    }
    if (editingNote) OureaNoteDialog(initial = viewModel.orderNote, onDone = { viewModel.orderNote = it.trim(); editingNote = false })
}

/** The order note: free text, plus one-tap common requests ("no green onion"). */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun OureaNoteDialog(initial: String, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val quick = androidx.compose.ui.res.stringArrayResource(R.array.ourea_quick_notes)
    Dialog(onDismissRequest = { onDone(text) }) {
        Surface(shape = RoundedCornerShape(20.dp), color = OureaSurface, tonalElevation = 8.dp) {
            Column(modifier = Modifier.widthIn(max = 520.dp).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.ourea_order_note), color = OureaTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(120) },
                    placeholder = { Text(stringResource(R.string.ourea_note_hint), color = OureaTextSecondary) },
                    modifier = Modifier.fillMaxWidth(), minLines = 2,
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = OureaTextPrimary, unfocusedTextColor = OureaTextPrimary)
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    quick.forEach { q ->
                        AssistChip(onClick = {
                            text = when {
                                text.isBlank() -> q
                                text.contains(q) -> text
                                else -> text.trimEnd().trimEnd(',', '\uFF0C') + ", " + q
                            }
                        }, label = { Text(q, modifier = Modifier.padding(vertical = 6.dp)) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { text = "" }, modifier = Modifier.weight(1f).height(48.dp)) { Text(stringResource(R.string.ourea_clear)) }
                    Button(onClick = { onDone(text) }, modifier = Modifier.weight(2f).height(48.dp)) { Text(stringResource(R.string.ourea_done), fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

/**
 * The check side of the dine-in screen: table header, what the kitchen has
 * (round by round, voids need a manager), the round being taken, totals, and
 * Send / Bill / Pay.
 */
@Composable
private fun ColumnScope.OureaCheckPanel(mode: OureaCheckMode, viewModel: RetailViewModel) {
    val d = mode.detail
    val cart = viewModel.cart
    var voiding by remember { mutableStateOf<com.goldsky.ssp.payment.DineRepository.Item?>(null) }
    var editingNote by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = mode.onBack, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Icon(Icons.Default.ArrowBack, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(com.goldsky.ssp.feature.retail.R.string.dine_back_to_floor))
        }
        Spacer(Modifier.weight(1f))
        Text(
            stringResource(com.goldsky.ssp.feature.retail.R.string.dine_table_header, d.table?.name ?: "?", d.check.guests, d.check.check_no),
            color = OureaTextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp
        )
    }
    Spacer(Modifier.height(6.dp))
    LazyColumn(modifier = Modifier.weight(1f)) {
        checkItemRows(d) { voiding = it }
        if (cart.isNotEmpty()) {
            item {
                Text(stringResource(com.goldsky.ssp.feature.retail.R.string.dine_new_items), color = OureaGold, fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
            }
            itemsIndexed(cart, key = { _, item -> "new-" + item.id }) { index, item ->
                CartRow(index + 1, item, onIncrement = { viewModel.addItem(item.product, item.selectedModifiers) }, onDecrement = { viewModel.removeItem(item.id) })
            }
        } else if (d.items.isEmpty()) {
            item {
                Text(stringResource(com.goldsky.ssp.feature.retail.R.string.dine_nothing_yet), color = OureaTextSecondary,
                    modifier = Modifier.padding(vertical = 16.dp))
            }
        }
    }
    if (cart.isNotEmpty()) {
        // A note for this round's kitchen ticket.
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(10.dp))
                .border(1.dp, OureaSurfaceVariant, RoundedCornerShape(10.dp)).clickable { editingNote = true }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Edit, null, tint = OureaTextSecondary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(viewModel.orderNote.ifBlank { stringResource(com.goldsky.ssp.feature.retail.R.string.dine_round_note) },
                color = if (viewModel.orderNote.isBlank()) OureaTextSecondary else OureaTextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    Divider(color = OureaSurfaceVariant)
    Spacer(Modifier.height(8.dp))
    com.goldsky.ssp.feature.retail.dine.CheckTotals(d)
    Spacer(Modifier.height(10.dp))
    if (cart.isNotEmpty()) {
        OureaGradientButton(
            text = stringResource(com.goldsky.ssp.feature.retail.R.string.dine_send_kitchen, cart.sumOf { it.quantity }),
            onClick = mode.onSend, enabled = !mode.busy,
            icon = Icons.Default.Send,
            modifier = Modifier.fillMaxWidth().height(52.dp)
        )
    } else if (d.items.isEmpty()) {
        OutlinedButton(onClick = mode.onCancelTable, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text(stringResource(com.goldsky.ssp.feature.retail.R.string.dine_cancel_table))
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = mode.onBill, modifier = Modifier.weight(1f).height(52.dp)) {
                Icon(Icons.Default.Receipt, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(com.goldsky.ssp.feature.retail.R.string.dine_print_bill))
            }
            OureaGradientButton(
                text = stringResource(com.goldsky.ssp.feature.retail.R.string.dine_pay_check, "$" + "%.2f".format(d.balanceCents / 100.0)),
                onClick = mode.onPay, enabled = d.balanceCents > 0,
                modifier = Modifier.weight(1.4f).height(52.dp)
            )
        }
    }
    if (editingNote) OureaNoteDialog(initial = viewModel.orderNote, onDone = { viewModel.orderNote = it.trim(); editingNote = false })
    voiding?.let { item ->
        com.goldsky.ssp.feature.retail.ui.ManagerApprovalDialog(
            action = stringResource(com.goldsky.ssp.feature.retail.R.string.dine_void_title, "${item.quantity} × ${item.displayName}"),
            onApproved = { approver -> voiding = null; mode.onVoid(item, approver.name) },
            onDismiss = { voiding = null }
        )
    }
}
