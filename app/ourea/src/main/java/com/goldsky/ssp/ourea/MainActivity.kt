package com.goldsky.ssp.ourea

import android.graphics.Bitmap
import com.goldsky.ssp.ourea.R
import androidx.compose.ui.res.stringResource
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.Contactless
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.goldsky.ssp.common.FeedbackManager
import com.goldsky.ssp.common.QrUtils
import com.goldsky.ssp.payment.*
import com.goldsky.ssp.payment.hardware.*
import com.goldsky.ssp.feature.retail.RetailRepository
import com.goldsky.ssp.feature.retail.screens.SettingsScreen
import com.goldsky.ssp.feature.retail.screens.StaffPinLockScreen
import com.goldsky.ssp.feature.retail.screens.TransactionHistoryScreen
import com.goldsky.ssp.feature.retail.viewmodel.RetailViewModel
import kotlinx.coroutines.*

/**
 * Desktop POS -- the correctly-branded "GoldSky Ourea" per the taxonomy
 * confirmed 2026-08-27 (see docs/system_architecture.md v2.30/v2.31). Same
 * hardware/payment/auth wiring as app/iris's MainActivity (proven pattern,
 * copied not re-derived); the UI tree is new, styled after the reference
 * screenshots in C:\goldsky\Requirment\Ourea (a design reference, not a
 * spec to clone verbatim -- see the per-screen comments in OureaScreens.kt
 * for what was and wasn't carried over).
 */
class MainActivity : ComponentActivity() {

    private val paymentProvider: IPaymentProvider
        get() = PaymentProviderFactory.getPaymentProvider(this, DeviceRepository.getPersistedHardwareVendor())

    /** Only one QR session can be in flight; cancelled if the staff backs out of the dialog. */
    private var qrPollJob: Job? = null

    /**
     * ecr_ref_num of the in-flight QR session, so a manual cancel can mark
     * the PENDING record CANCELLED instead of abandoning it -- see the
     * cancel handling in onCreate's setContent block.
     */
    private var activeQrTxId: String? = null

    // Interface language from Settings (UiLanguage): strings and, for Arabic /
    // Persian, a mirrored layout. Switching recreates the activity.
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.goldsky.ssp.payment.UiLanguage.wrap(newBase))
    }

    // ---- USB / Bluetooth barcode scanner in keyboard mode (ScanWedge) ----
    // Keys from a physical keyboard are held while they come scanner-fast; a code
    // ending in Enter goes to OureaScanner.sink (the selling screen), anything else
    // is replayed so a real keyboard still types. Dialogs and sheets are their own
    // windows: their keys never come here, so a scanner types into them as before
    // (the member code box).
    private val wedge = com.goldsky.ssp.feature.retail.ScanWedge()
    private val heldKeys = ArrayList<android.view.KeyEvent>()
    private var replayingKeys = false
    private var swallowKeyUp = -1
    private val wedgeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val wedgeTimeout = Runnable { replayHeldKeys() }

    private fun replayHeldKeys() {
        wedgeHandler.removeCallbacks(wedgeTimeout)
        val keys = ArrayList(heldKeys)
        heldKeys.clear()
        wedge.reset()
        replayingKeys = true
        try { keys.forEach { super.dispatchKeyEvent(it) } } finally { replayingKeys = false }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (replayingKeys) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (event.action == android.view.KeyEvent.ACTION_UP && code == swallowKeyUp) {
            swallowKeyUp = -1
            return true
        }
        val device = event.device
        val physicalKeyboard = device != null && !device.isVirtual &&
            (event.source and android.view.InputDevice.SOURCE_KEYBOARD) == android.view.InputDevice.SOURCE_KEYBOARD
        val sink = OureaScanner.sink
        if (sink == null || !physicalKeyboard) {
            if (heldKeys.isNotEmpty()) replayHeldKeys()
            return super.dispatchKeyEvent(event)
        }
        val now = event.eventTime
        if (wedge.expired(now)) replayHeldKeys()
        val isEnd = code == android.view.KeyEvent.KEYCODE_ENTER || code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ||
            code == android.view.KeyEvent.KEYCODE_TAB
        if (isEnd && wedge.holding) {
            if (event.action != android.view.KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
            val scanned = wedge.end(now)
            if (scanned != null) {
                wedgeHandler.removeCallbacks(wedgeTimeout)
                heldKeys.clear()
                swallowKeyUp = code
                sink(scanned)
                return true
            }
            replayHeldKeys()
            return super.dispatchKeyEvent(event)
        }
        val ch = event.getUnicodeChar(event.metaState)
        val modifier = android.view.KeyEvent.isModifierKey(code)
        if (ch > 0 || modifier) {
            // Only a key press starts a run; a stray release (its press came before) just passes.
            if (!wedge.holding && event.action != android.view.KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
            if (event.action == android.view.KeyEvent.ACTION_DOWN) wedge.key(if (ch > 0) ch.toChar() else null, now)
            heldKeys.add(android.view.KeyEvent(event))
            wedgeHandler.removeCallbacks(wedgeTimeout)
            wedgeHandler.postDelayed(wedgeTimeout, wedge.maxGapMs + 20)
            return true
        }
        if (heldKeys.isNotEmpty()) replayHeldKeys()
        return super.dispatchKeyEvent(event)
    }

    // An online order's notification was tapped while the POS is running: its cart stays.
    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        openOnlineIfAsked(intent)
    }

    private fun openOnlineIfAsked(intent: android.content.Intent?) {
        val key = com.goldsky.ssp.feature.retail.arke.ArkeWatch.EXTRA_OPEN_ONLINE
        if (intent?.getBooleanExtra(key, false) == true) {
            intent.removeExtra(key) // once, not again when the screen is recreated
            com.goldsky.ssp.feature.retail.arke.ArkeWatch.openRequested = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Ourea's tablets have no printer of their own: until a printer is set, prints are saved as PDF (Settings).
        com.goldsky.ssp.payment.DeviceRepository.pdfPrinterDefault = true
        openOnlineIfAsked(intent)

        // Config and hardware/payment providers: OureaApplication.
        DeviceRepository.init(this)
        StaffRepository.init(this)
        LoyaltyRepository.init(this)
        TimeClockRepository.init(this)
        DiscountPresetRepository.init(this)
        // Remembers orders collected here, so a paid one leaves the list before the server says so.
        DeliveryOrderRepository.init(this)
        RetailRepository.init(this)

        val vendor = DeviceRepository.getPersistedHardwareVendor()
        val readSn = try {
            HardwareFactory.getHardwareProvider(vendor).getSerialNumber(this)
        } catch (e: Exception) {
            "MOCK_SN_${System.currentTimeMillis()}"
        }
        // A tablet without its card reader has no SN of its own: DeviceSn.
        val deviceSn = com.goldsky.ssp.payment.DeviceSn.resolve(
            readSn, DeviceRepository.getPersistedDeviceSn(), DeviceRepository.getPersistedDeviceSecret() != null,
            externalReader = vendor == "IDTECH",
            ownId = android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID)
                ?: java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        )
        DeviceRepository.persistDeviceSn(deviceSn)
        // Heartbeat (now, on every reconnect, and every 15 min), offline
        // replay, daily batch close -- Ourea scheduled none of these before. No ad screen.
        AdManager.init(this, syncAds = false)
        CoroutineScope(Dispatchers.IO).launch {
            SupabaseClientProvider.ensureAuthenticated()
            DeviceRepository.registerDevice(deviceSn, BuildConfig.VERSION_NAME)
            val identity = DeviceRepository.syncDeviceIdentity(deviceSn)
            // A new device's row starts as WASH (devices.vertical_type): say what this one is.
            if (identity != null) DeviceRepository.reportVertical("RETAIL")
            // Keep the customer display the way Settings says (it also remembers on its own).
            paymentProvider.showEyeRotation(DeviceRepository.getEyeRotation())
            // Expenses saved offline go up; this terminal's reminders get their notifications back.
            ExpenseRepository.syncPending(this@MainActivity)
            ReminderRepository.rescheduleOpen(this@MainActivity)
            RetailRepository.syncWithCloud(this@MainActivity)
        }

        setContent {
            // Shared GoldSkyTheme, dark or light as picked in Settings; repaints on a switch.
            val themeVersion by DeviceRepository.themeVersion.collectAsState()
            val darkTheme = remember(themeVersion) { DeviceRepository.getThemeStyle() == DeviceRepository.UiThemeStyle.CYBER }
            OureaTheme(dark = darkTheme) { key(themeVersion) {
                com.goldsky.ssp.feature.retail.screens.StoreChangeWatcher(deviceSn)
                var staff by remember { mutableStateOf(StaffRepository.current) }
                // Kitchen display mode (Settings): the tickets, no sign-in, no counter, no
                // online order ringing (the counter answers those); a manager takes it out.
                var kitchenDisplay by remember { mutableStateOf(DeviceRepository.isKitchenDisplay()) }
                if (kitchenDisplay) {
                    KeepScreenOn()
                    LaunchedEffect(Unit) {
                        com.goldsky.ssp.feature.retail.arke.ArkeWatch.stop()
                        com.goldsky.ssp.feature.retail.arke.ArkeAlertService.stop(this@MainActivity)
                    }
                    var leaving by remember { mutableStateOf(false) }
                    com.goldsky.ssp.feature.retail.screens.KitchenDisplayScreen(onExit = { leaving = true })
                    if (leaving) com.goldsky.ssp.feature.retail.ui.ManagerApprovalDialog(
                        action = stringResource(com.goldsky.ssp.feature.retail.R.string.kds_exit_action),
                        onApproved = { DeviceRepository.persistKitchenDisplay(false); leaving = false; kitchenDisplay = false },
                        onDismiss = { leaving = false }
                    )
                } else {

                val signedIn = staff
                // Online orders ring on the PIN screen and behind other apps too.
                com.goldsky.ssp.feature.retail.arke.ArkeAlerts(signedIn = signedIn != null)
                if (signedIn == null) {
                    StaffPinLockScreen(onSignedIn = { staff = it })
                } else {
                    com.goldsky.ssp.feature.retail.screens.ClockInPrompt(signedIn)
                    // Offline-approved card sales go to the bank once the internet is back.
                    com.goldsky.ssp.feature.retail.screens.OfflineCardUploader(paymentProvider)
                    val retailViewModel: RetailViewModel = viewModel()
                    // The cart in progress comes back after a restart.
                    LaunchedEffect(Unit) { retailViewModel.restoreCart(this@MainActivity) }
                    // Dine-in: the floor and open check, and the round being taken -- its own
                    // cart, so a take-out sale half rung up never lands on a table's ticket.
                    val dine: com.goldsky.ssp.feature.retail.dine.DineViewModel = viewModel()
                    val roundViewModel: RetailViewModel = viewModel(key = "dine-round")
                    // Arke online orders: banners on any screen (the ringing is ArkeAlerts', above).
                    val arke: com.goldsky.ssp.feature.retail.arke.ArkeViewModel = viewModel()
                    var destination by remember { mutableStateOf(if (com.goldsky.ssp.feature.retail.ui.isDineIn()) OureaDestination.TABLES else OureaDestination.CHECKOUT) }
                    // A payment on a table's check (whole, by items or a share), between the split dialog and the money.
                    var checkPay by remember { mutableStateOf<com.goldsky.ssp.feature.retail.dine.CheckPay?>(null) }
                    var choosingCheckPay by remember { mutableStateOf(false) }
                    var leavingWithRound by remember { mutableStateOf(false) }
                    var paymentStatus by remember { mutableStateOf<OureaPaymentUiState>(OureaPaymentUiState.Idle) }
                    var activeSaleData by remember { mutableStateOf<Pair<Int, Int>?>(null) }
                    var confirmingPayment by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }
                    // The payment method chosen, waiting for the customer's tip on the Eye.
                    var tipFor by remember { mutableStateOf<String?>(null) }
                    var showCashDialog by remember { mutableStateOf(false) }
                    var showMemberDialog by remember { mutableStateOf(false) }
                    // Lines of the sale being paid (taken at checkout), for transaction_items and the receipt.
                    var saleLines by remember { mutableStateOf<List<com.goldsky.ssp.model.SaleLine>>(emptyList()) }
                    // Quick-service counter: the order (call number, dine-in/take-out, note, dishes) being paid.
                    var orderTicket by remember { mutableStateOf<com.goldsky.ssp.model.KitchenTicket?>(null) }
                    // Refunds (shared RefundFlow): records reload after one; NeedsCard asks how to refund a settled card sale.
                    var recordsReload by remember { mutableStateOf(0) }
                    var refundNeedsCard by remember { mutableStateOf<com.goldsky.ssp.feature.retail.RefundFlow.RefundState.NeedsCard?>(null) }
                    fun onRefundState(r: com.goldsky.ssp.feature.retail.RefundFlow.RefundState) {
                        when (r) {
                            is com.goldsky.ssp.feature.retail.RefundFlow.RefundState.Processing -> paymentStatus = OureaPaymentUiState.Processing(r.message)
                            is com.goldsky.ssp.feature.retail.RefundFlow.RefundState.Done -> { paymentStatus = OureaPaymentUiState.Success(r.message); recordsReload++ }
                            is com.goldsky.ssp.feature.retail.RefundFlow.RefundState.Failed -> { paymentStatus = OureaPaymentUiState.Error(r.message, refund = true); recordsReload++ }
                            is com.goldsky.ssp.feature.retail.RefundFlow.RefundState.NeedsCard -> { paymentStatus = OureaPaymentUiState.Idle; refundNeedsCard = r }
                        }
                    }
                    var qrState by remember { mutableStateOf<OureaQrUiState>(OureaQrUiState.Hidden) }

                    // Sync Customer Facing Display (CFD) on Q3mini as cart items change
                    val cartList = retailViewModel.cart
                    // Keyed on every line and quantity: size + total qty missed changes that kept both.
                    // And on the total after discounts, so a discount shows on the Eye too.
                    val cartNet by retailViewModel.totalCents.collectAsState()
                    // Bumped when a payment is backed out of: the Eye left the cart for the tip / amount due.
                    var eyeCartAgain by remember { mutableStateOf(0) }
                    // A delivery order being collected (card or cash), and a bump so its list reloads after.
                    var deliveryPay by remember { mutableStateOf<DeliveryOrder?>(null) }
                    var deliveryReload by remember { mutableStateOf(0) }
                    val scope = rememberCoroutineScope()
                    LaunchedEffect(cartList.map { Triple(it.id, it.quantity, it.unitPriceCents) }, cartNet, eyeCartAgain) {
                        if (cartList.isEmpty()) {
                            paymentProvider.showIdleScreen()
                        } else {
                            val sale = retailViewModel.checkoutSale()
                            val cfdItems = sale.lines.map { line ->
                                IPaymentProvider.CfdItem(line.name, line.quantity, line.unitPriceCents)
                            }
                            paymentProvider.updateLiveCart(cfdItems, sale.subtotalCents, sale.taxCents, sale.discountCents)
                        }
                    }

                    fun onPaymentSettled(state: OureaPaymentUiState) {
                        val number = orderTicket?.number
                        paymentStatus = if (state is OureaPaymentUiState.Success) state.copy(orderNumber = number) else state
                        if (state is OureaPaymentUiState.Success) {
                            paymentProvider.showThankYouScreen(number)
                            orderTicket = null
                            val collected = deliveryPay
                            // A delivery collection leaves whatever is in the cart alone.
                            when {
                                checkPay != null -> checkPay = null
                                collected != null -> { deliveryPay = null; DeliveryOrderRepository.markCollectedLocally(collected.id); deliveryReload++ }
                                else -> retailViewModel.clearCart()
                            }
                            FeedbackManager.success(this@MainActivity)
                        } else if (state is OureaPaymentUiState.Error) {
                            // Not collected: the next sale must not be marked as this delivery order's money.
                            deliveryPay = null
                        }
                    }
                    fun payWith(method: String, subtotal: Int, tax: Int, tip: Int) {
                        val extras = checkExtras(checkPay, dine, signedIn.name) ?: deliveryExtras(deliveryPay)
                        when (method) {
                            "CARD" -> { confirmingPayment = null; triggerPaymentFlow(subtotal, tax, tip, saleLines, orderTicket, ::onPaymentSettled, extras) }
                            "QR" -> { confirmingPayment = null; startQrPayment(subtotal, tax, tip, saleLines, orderTicket, onQrStateChange = { qrState = it }, onSettled = ::onPaymentSettled, extras = extras) }
                            "CASH" -> { confirmingPayment = Triple(subtotal, tax, tip); showCashDialog = true }
                            "MEMBER" -> { confirmingPayment = Triple(subtotal, tax, tip); showMemberDialog = true }
                        }
                    }
                    // The method picked on the cart or the check's pay dialog. With tips on, or paying
                    // a table (the customer checks the bill first), the Eye comes first and this
                    // payment starts the moment it answers (card: straight to "tap your card").
                    // confirmingPayment only holds the amounts for the cash / member dialogs now.
                    fun startPay(method: String, subtotal: Int, tax: Int) {
                        // Member-card tier discounts would leave a check part-paid: counter sales only.
                        if (method == "MEMBER" && checkPay != null) {
                            paymentStatus = OureaPaymentUiState.Error(getString(R.string.ourea_member_not_for_checks)); return
                        }
                        confirmingPayment = Triple(subtotal, tax, 0)
                        if (DeviceRepository.isTipsEnabled() || checkPay != null) { tipFor = method; activeSaleData = subtotal to tax }
                        else payWith(method, subtotal, tax, 0)
                    }
                    // Backed out of a payment (cash / member dialog, the Eye's tip or bill): back to the cart or check.
                    fun abandonPay() {
                        confirmingPayment = null; checkPay = null; deliveryPay = null; tipFor = null; activeSaleData = null; eyeCartAgain++
                    }
                    // Collecting a delivery order: re-check it right before taking money (another
                    // terminal may have collected it, or the store cancelled it, since the list loaded).
                    fun collectDelivery(order: DeliveryOrder, method: String) {
                        paymentStatus = OureaPaymentUiState.Processing(getString(R.string.ourea_checking_order, order.order_no.toString()))
                        scope.launch {
                            when (val status = DeliveryOrderRepository.fetchStatus(order.id)) {
                                "OPEN" -> {
                                    paymentStatus = OureaPaymentUiState.Idle
                                    checkPay = null
                                    deliveryPay = order
                                    saleLines = order.lines
                                    orderTicket = null
                                    startPay(method, order.subtotalCents, order.taxCents)
                                }
                                null -> paymentStatus = OureaPaymentUiState.Error(getString(R.string.ourea_order_unreachable, order.order_no.toString()))
                                else -> {
                                    paymentStatus = OureaPaymentUiState.Error(
                                        if (status == "COLLECTED") getString(R.string.ourea_order_already_collected, order.order_no.toString())
                                        else getString(R.string.ourea_order_not_open, order.order_no.toString(), status.lowercase())
                                    )
                                    deliveryReload++
                                }
                            }
                        }
                    }

                    var journalTab by remember { mutableStateOf<String?>(null) }
                    // 小海狸 comes out with announcements, notices and reminders; never over a payment.
                    com.goldsky.ssp.feature.apex.BeaverNoticeHost(
                        enabled = paymentStatus is OureaPaymentUiState.Idle && confirmingPayment == null,
                        home = com.goldsky.ssp.feature.apex.BeaverHome.SIDEBAR, homeOffset = 64.dp
                    ) { place ->
                        journalTab = place.substringAfter("journal:", "").ifEmpty { null }
                        destination = when (place.substringBefore(":")) {
                            "products" -> OureaDestination.PRODUCTS
                            "journal" -> OureaDestination.JOURNAL
                            "delivery" -> OureaDestination.DELIVERY
                            "transactions" -> OureaDestination.TRANSACTIONS
                            else -> OureaDestination.APEX
                        }
                    }
                    // A tapped online order notification; never away from a payment under way.
                    val openOnline = com.goldsky.ssp.feature.retail.arke.ArkeWatch.openRequested
                    val paying = paymentStatus !is OureaPaymentUiState.Idle || confirmingPayment != null
                    LaunchedEffect(openOnline, paying) {
                        if (openOnline && !paying) {
                            destination = OureaDestination.ONLINE
                            com.goldsky.ssp.feature.retail.arke.ArkeWatch.openRequested = false
                        }
                    }
                    Row(modifier = Modifier.fillMaxSize()) {
                        OureaSidebar(
                            current = destination,
                            onSelect = { destination = it },
                            onLock = { StaffRepository.signOut(); staff = null; destination = OureaDestination.CHECKOUT },
                            isManager = signedIn.isManager,
                            staff = signedIn,
                            mascotMoves = paymentStatus is OureaPaymentUiState.Idle && confirmingPayment == null,
                            onlineNew = arke.newCount
                        )
                        Column(modifier = Modifier.weight(1f).background(OureaBackground)) {
                        com.goldsky.ssp.feature.retail.arke.ArkeCancelledBanner(arke, signedIn.name)
                        // The kitchen display bumped a ticket: call the number / take it to the table.
                        com.goldsky.ssp.feature.retail.screens.KitchenReadyBar()
                        if (destination != OureaDestination.ONLINE) com.goldsky.ssp.feature.retail.arke.ArkeArrivalBanner(arke) { destination = OureaDestination.ONLINE }
                        Box(modifier = Modifier.weight(1f)) {
                            when (destination) {
                                OureaDestination.ONLINE -> com.goldsky.ssp.feature.retail.arke.ArkeOrdersScreen(arke, signedIn.name, onDark = darkTheme)
                                OureaDestination.TABLES, OureaDestination.CHECKOUT -> {
                                    val openCheck = dine.check
                                    if (destination == OureaDestination.TABLES && openCheck == null) {
                                        com.goldsky.ssp.feature.retail.dine.DineFloor(dine, signedIn.id, signedIn.name, minCell = 150.dp)
                                    } else if (destination == OureaDestination.TABLES && openCheck != null) {
                                        com.goldsky.ssp.feature.retail.dine.DineRefresh(dine)
                                        OureaCheckoutScreen(
                                            viewModel = roundViewModel,
                                            onPay = {},
                                            scanEnabled = !paying && tipFor == null && qrState is OureaQrUiState.Hidden && !choosingCheckPay,
                                            checkMode = OureaCheckMode(
                                                detail = openCheck,
                                                busy = dine.busy,
                                                onSend = { dine.sendRound(this@MainActivity, roundViewModel, signedIn.name) },
                                                onBill = { dine.printBill(this@MainActivity) },
                                                onPay = { choosingCheckPay = true },
                                                onBack = { if (roundViewModel.cart.isNotEmpty()) leavingWithRound = true else dine.closeCheck() },
                                                onVoid = { item, approver -> dine.voidItem(item, approver) },
                                                onCancelTable = { dine.cancelEmptyCheck() }
                                            )
                                        )
                                    } else {
                                        OureaCheckoutScreen(
                                            viewModel = retailViewModel,
                                            // Nothing goes into a cart that is being paid.
                                            scanEnabled = !paying && tipFor == null && qrState is OureaQrUiState.Hidden,
                                            onPay = { method ->
                                                // Priced here, not the cart's running total: the sale is what gets charged.
                                                val sale = retailViewModel.checkoutSale()
                                                val subtotal = sale.subtotalCents
                                                saleLines = sale.lines
                                                discountSale = sale
                                                val tax = sale.taxCents
                                                // Any restaurant (quick-service, or a dine-in one's counter / take-out
                                                // orders): the order goes to the kitchen. Was QUICK_SERVICE only, so a
                                                // dine-in restaurant's counter orders offered dine-in / take-out and a
                                                // note, then never reached the kitchen. Same test as Iris.
                                                orderTicket = if (com.goldsky.ssp.feature.retail.ui.isQuickService())
                                                    retailViewModel.kitchenTicket(this@MainActivity, signedIn.name) else null
                                                // The tip (if the store asks for one) comes with the method picked.
                                                startPay(method, subtotal, tax)
                                            }
                                        )
                                    }
                                }
                                // Insights, products and Settings: managers only (their rail icons are hidden too).
                                OureaDestination.INSIGHTS -> if (signedIn.isManager) OureaDashboardScreen()
                                OureaDestination.APEX -> if (signedIn.isManager) com.goldsky.ssp.feature.apex.ApexScreen(signedIn)
                                OureaDestination.PRODUCTS -> if (signedIn.isManager) OureaProductsScreen()
                                OureaDestination.TRANSACTIONS -> TransactionHistoryScreen(
                                    notes = true,
                                    onlyStaffId = if (signedIn.isManager) null else signedIn.id,
                                    onRefund = { order, approver ->
                                        com.goldsky.ssp.feature.retail.RefundFlow.start(this@MainActivity, paymentProvider, order, approver, ::onRefundState)
                                    },
                                    onPartialRefund = { order, approver, refund ->
                                        com.goldsky.ssp.feature.retail.RefundFlow.partial(this@MainActivity, order, approver, refund, ::onRefundState)
                                    },
                                    onOpenDayReport = { destination = OureaDestination.DAY_REPORT },
                                    reloadKey = recordsReload
                                )
                                OureaDestination.DAY_REPORT -> if (signedIn.isManager) com.goldsky.ssp.feature.retail.screens.DayReportScreen(onBack = { destination = OureaDestination.TRANSACTIONS })
                                OureaDestination.DELIVERY -> com.goldsky.ssp.feature.retail.screens.DeliveryScreen(
                                    reloadKey = deliveryReload,
                                    staffName = signedIn.name,
                                    onCollectCard = { collectDelivery(it, "CARD") },
                                    onCollectCash = { collectDelivery(it, "CASH") }
                                )
                                OureaDestination.DRAWER -> OureaDrawerScreen(signedIn)
                                // The journal (notes, to-dos, checklists, expenses, stock), managers only as on Iris.
                                OureaDestination.JOURNAL -> if (signedIn.isManager)
                                    com.goldsky.ssp.feature.retail.screens.JournalScreen(onScanReceipt = { destination = OureaDestination.SCAN_RECEIPT },
                                        openTab = journalTab, onTabOpened = { journalTab = null })
                                OureaDestination.SCAN_RECEIPT -> if (signedIn.isManager)
                                    com.goldsky.ssp.feature.retail.screens.ReceiptScannerScreen(
                                        onDone = { destination = OureaDestination.JOURNAL },
                                        onBack = { destination = OureaDestination.JOURNAL }
                                    )
                                OureaDestination.SETTINGS -> if (signedIn.isManager) SettingsScreen(showBusinessType = true, manageTables = true,
                                    onKitchenDisplay = { DeviceRepository.persistKitchenDisplay(true); StaffRepository.signOut(); staff = null; kitchenDisplay = true })
                            }
                        }
                        }
                    }

                    activeSaleData?.let { (subtotal, tax) ->
                        // Keyed per sale: a new checkout starts a fresh request to the Eye.
                        key(activeSaleData) {
                            OureaTipStep(
                                provider = paymentProvider,
                                basisCents = subtotal,
                                totalCents = subtotal + tax,
                                cardNext = tipFor == "CARD",
                                askTip = DeviceRepository.isTipsEnabled(),
                                // Dine-in: the customer never saw the check being taken -- the bill
                                // comes first. A counter sale was watched on the display already.
                                review = checkPay?.let { cp ->
                                    cp.billReview(dine.check, getString(com.goldsky.ssp.feature.retail.R.string.dine_review_title, cp.tableName, cp.checkNo))
                                },
                                onTip = { tip ->
                                    val method = tipFor
                                    activeSaleData = null
                                    tipFor = null
                                    // Tips off: an Eye from before AskTip still offers them -- not charged.
                                    if (method != null) payWith(method, subtotal, tax, if (DeviceRepository.isTipsEnabled()) tip else 0)
                                },
                                // Back to the cart / the check (no "how to pay" screen any more).
                                onCancel = { abandonPay() }
                            )
                        }
                    }

                    refundNeedsCard?.let { need ->
                        com.goldsky.ssp.feature.retail.RefundNeedsCardDialog(
                            amountCents = need.amountCents,
                            onCardTapped = {
                                refundNeedsCard = null
                                com.goldsky.ssp.feature.retail.RefundFlow.withCard(this@MainActivity, paymentProvider, need.order, need.approver, ::onRefundState, need.partial)
                            },
                            onRefundedInPortal = {
                                refundNeedsCard = null
                                com.goldsky.ssp.feature.retail.RefundFlow.refundedInPortal(this@MainActivity, need.order, need.approver, ::onRefundState, need.partial)
                            },
                            onCancel = { refundNeedsCard = null }
                        )
                    }

                    // Dine-in: how this payment splits the check, then the usual tip / method / money.
                    val payingCheck = dine.check
                    if (choosingCheckPay && payingCheck != null) {
                        com.goldsky.ssp.feature.retail.dine.CheckPayDialog(
                            detail = payingCheck,
                            methods = listOf(
                                "CARD" to stringResource(R.string.ourea_card),
                                "CASH" to stringResource(R.string.ourea_cash),
                                "QR" to stringResource(R.string.ourea_qr_code)
                            ),
                            onPay = { pay, method ->
                                choosingCheckPay = false
                                checkPay = pay
                                saleLines = pay.lines
                                orderTicket = null
                                val tax = pay.taxPart(payingCheck)
                                val sub = pay.amountCents - tax
                                startPay(method, sub, tax)
                            },
                            onDismiss = { choosingCheckPay = false },
                            split = dine.splits[payingCheck.check.id]
                        )
                    }
                    if (leavingWithRound) {
                        AlertDialog(
                            onDismissRequest = { leavingWithRound = false },
                            title = { Text(stringResource(R.string.ourea_round_not_sent_title, roundViewModel.cart.sumOf { it.quantity })) },
                            text = { Text(stringResource(R.string.ourea_round_not_sent_desc)) },
                            confirmButton = {
                                Button(onClick = { leavingWithRound = false; dine.sendRound(this@MainActivity, roundViewModel, signedIn.name) }) {
                                    Text(stringResource(R.string.ourea_round_send))
                                }
                            },
                            dismissButton = {
                                Row {
                                    TextButton(onClick = { leavingWithRound = false; roundViewModel.clearCart(); dine.closeCheck() }) {
                                        Text(stringResource(R.string.ourea_round_discard), color = MaterialTheme.colorScheme.error)
                                    }
                                    TextButton(onClick = { leavingWithRound = false }) { Text(stringResource(R.string.ourea_round_stay)) }
                                }
                            }
                        )
                    }
                    dine.message?.let { code ->
                        AlertDialog(
                            onDismissRequest = { dine.clearMessage() },
                            text = { Text(com.goldsky.ssp.feature.retail.dine.dineMessage(code)) },
                            confirmButton = { Button(onClick = { dine.clearMessage() }) { Text(stringResource(R.string.ourea_ok)) } }
                        )
                    }

                    when (val state = paymentStatus) {
                        is OureaPaymentUiState.Processing -> OureaPaymentProcessingDialog(state.message, state.waitingForCard)
                        // A sale: the celebration, with what this sale actually took (the cart is
                        // already cleared by onPaymentSettled, and a dine-in check never was the
                        // cart), the payment's own message (approval code, change due) and the
                        // call number. A refund (no amount) keeps the plain result dialog.
                        is OureaPaymentUiState.Success -> if (state.amountCents != null) {
                            com.goldsky.ssp.feature.retail.ui.CheckoutSuccessCelebration(
                                amountCents = state.amountCents,
                                detail = state.message,
                                orderNumber = state.orderNumber,
                                title = stringResource(R.string.ourea_payment_success),
                                orderNumberLabel = stringResource(R.string.ourea_order_number),
                                dismissLabel = stringResource(R.string.ourea_ok),
                                onDismiss = { paymentStatus = OureaPaymentUiState.Idle }
                            )
                        } else {
                            // No amount: a refund ("Refund done", not "Payment Success").
                            OureaPaymentResultDialog(true, state.message, state.orderNumber, title = stringResource(R.string.ourea_refund_done)) { paymentStatus = OureaPaymentUiState.Idle }
                        }
                        is OureaPaymentUiState.Error -> OureaPaymentResultDialog(false, state.message,
                            title = if (state.refund) stringResource(R.string.ourea_refund_failed) else null) { paymentStatus = OureaPaymentUiState.Idle }
                        else -> {}
                    }

                    if (showCashDialog) {
                        val (subtotal, tax, tip) = confirmingPayment ?: Triple(0, 0, 0)
                        OureaCashDialog(
                            totalCents = subtotal + tax + tip,
                            onConfirm = { cashReceivedCents ->
                                showCashDialog = false
                                confirmingPayment = null
                                triggerCashPayment(subtotal, tax, tip, cashReceivedCents, saleLines, orderTicket, ::onPaymentSettled, checkExtras(checkPay, dine, signedIn.name) ?: deliveryExtras(deliveryPay))
                            },
                            onDismiss = { showCashDialog = false; abandonPay() }
                        )
                    }

                    if (showMemberDialog) {
                        val (subtotal, tax, tip) = confirmingPayment ?: Triple(0, 0, 0)
                        OureaMemberDialog(
                            onSubmit = { code ->
                                showMemberDialog = false
                                confirmingPayment = null
                                triggerVipPayment(subtotal, tax, tip, code, saleLines, orderTicket, ::onPaymentSettled, deliveryExtras(deliveryPay))
                            },
                            onDismiss = { showMemberDialog = false; abandonPay() }
                        )
                    }

                    val currentQrState = qrState
                    if (currentQrState !is OureaQrUiState.Hidden) {
                        OureaQrPaymentDialog(
                            state = currentQrState,
                            onCancel = {
                                qrPollJob?.cancel()
                                qrPollJob = null
                                qrState = OureaQrUiState.Hidden
                                // Without this, the PENDING record created at the top of
                                // startQrPayment is abandoned forever: cancel() unwinds the
                                // poll loop via CancellationException before it ever reaches
                                // updatePaymentStatus, so nothing else marks the row settled.
                                activeQrTxId?.let { txId ->
                                    CoroutineScope(Dispatchers.IO).launch {
                                        TransactionRepository.updatePaymentStatus(this@MainActivity, txId, "CANCELLED")
                                    }
                                }
                                activeQrTxId = null
                            }
                        )
                    }
                }
                } // not the kitchen display
            } }
        }
    }

    /**
     * Identical flow to app/iris's triggerPaymentFlow (real
     * PaymentProviderFactory call, TransactionRepository writes, receipt
     * print) -- duplicated rather than shared because PaymentUiState/the
     * payment dialogs aren't factored into a shared module in this codebase
     * yet (same as app/iris, which doesn't share them with anyone either).
     */
    /**
     * The counter sale being paid, for its discounts on the transaction row. Only used when
     * a payment carries exactly its lines: a table's check (other lines) never picks up a
     * counter sale's discounts.
     */
    private var discountSale: com.goldsky.ssp.model.CheckoutSale? = null

    // Equal, not identical: Compose state keeps the old list when an equal one is set (the same
    // cart checked out again after "Back to Order"), and that lost the discounts. Lines carry
    // their discount share, so lines equal to the sale's are that sale.
    private fun discountSaleFor(lines: List<com.goldsky.ssp.model.SaleLine>) = discountSale?.takeIf { it.lines == lines }

    /**
     * A PAID sale with a loyalty member: its points (and the reward's points taken) on the
     * server -- queued if it can't be reached -- and what they earned on screen.
     */
    private suspend fun recordLoyalty(lines: List<com.goldsky.ssp.model.SaleLine>, extras: PayExtras?, ref: String) {
        val sale = discountSaleFor(lines)
        if (sale != null) recordLoyalty(sale.memberId, ref, sale.redeemPoints) else recordLoyalty(extras?.memberId, ref, 0)
    }

    private suspend fun recordLoyalty(memberId: String?, ref: String, redeemPoints: Int) {
        memberId ?: return
        val r = LoyaltyRepository.recordSale(this, memberId, ref, redeemPoints) ?: return
        val m = r.member ?: return
        if (!r.success || r.message != "ok") return
        withContext(Dispatchers.Main) {
            android.widget.Toast.makeText(this@MainActivity,
                getString(com.goldsky.ssp.feature.retail.R.string.loyalty_earned, m.label, r.earned, m.points),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun triggerPaymentFlow(subtotal: Int, tax: Int, tip: Int, lines: List<com.goldsky.ssp.model.SaleLine>, ticket: com.goldsky.ssp.model.KitchenTicket?, onStateChange: (OureaPaymentUiState) -> Unit, extras: PayExtras? = null) {
        val total = subtotal + tax + tip
        val ref = "OUR-" + System.currentTimeMillis()
        val sn = DeviceRepository.getPersistedDeviceSn() ?: "MOCK_SN"

        val record = TransactionRecord(
            device_sn = sn,
            amount = total,
            subtotal_cents = subtotal,
            tax_cents = tax,
            tip_cents = tip,
            payment_status = "PENDING",
            ecr_ref_num = ref,
            payment_method = "CREDIT_CARD",
            staff_id = StaffRepository.current?.id,
            staff_name = StaffRepository.current?.name
        ).withOrder(ticket).withDiscounts(discountSaleFor(lines))

        CoroutineScope(Dispatchers.IO).launch {
            TransactionRepository.recordTransaction(this@MainActivity, record)
            // After the parent row: transaction_items references it.
            TransactionRepository.recordItems(this@MainActivity, ref, sn, lines)
        }

        onStateChange(OureaPaymentUiState.Processing("Processing $${"%.2f".format(total / 100.0)}...", waitingForCard = true))

        var card: IPaymentProvider.CardInfo? = null
        var cancelled = false
        // No internet, and the store allows offline card sales within its limits: the
        // card terminal may approve without the bank and send the sale later.
        val offline = OfflineCardManager.shouldAllowOffline(this, paymentProvider, total)
        paymentProvider.startSale(total, ref, offline = offline, callback = object : IPaymentProvider.PaymentCallback {
            override fun onCardInfo(info: IPaymentProvider.CardInfo) { card = info }
            override fun onCancelled() { cancelled = true }

            override fun onSuccess(authCode: String, refNum: String, entryMode: String) {
                // Offline-allowed goes online whenever the network is up, so it's only
                // an offline approval if the network is still down now.
                val wentOffline = offline && !isNetworkAvailable(this@MainActivity)
                if (wentOffline) OfflineCardManager.approved(this@MainActivity, ref, total)
                CoroutineScope(Dispatchers.IO).launch {
                    val c = card
                    if (wentOffline) TransactionRepository.updateOfflineStatus(this@MainActivity, ref, "PENDING_UPLOAD")
                    TransactionRepository.updatePaymentStatus(
                        this@MainActivity, ref, "PAID", entryMode,
                        paymentMethod = c?.let { com.goldsky.ssp.payment.CardTypeClassifier.paymentMethod(it.scheme, it.aid, it.brand) },
                        cardAid = c?.aid, cardBin = c?.bin, cardBrand = c?.brand,
                        authCode = authCode
                    )
                    extras?.onPaid?.invoke(ref, "CARD", tip)
                    recordLoyalty(lines, extras, ref)
                    ReceiptPrinterManager.printOrder(this@MainActivity, ticket, ReceiptPrinterManager.ReceiptData(
                        subtotalCents = subtotal,
                        taxCents = tax,
                        tipCents = tip,
                        amountCents = total,
                        refNum = ref,
                        deviceSn = sn,
                        lines = lines,
                        banner = extras?.banner
                    ), DeviceRepository.getPersistedHardwareVendor())
                }
                onStateChange(OureaPaymentUiState.Success(
                    if (wentOffline) getString(R.string.ourea_approved_offline) else getString(R.string.ourea_approved_code, authCode), amountCents = total))
            }
            override fun onFailure(errorMsg: String, isHardwareFault: Boolean) {
                CoroutineScope(Dispatchers.IO).launch {
                    // CANCELLED / DECLINED: "FAILED" isn't an allowed payment_status
                    // and left the row PENDING (same bug as Iris had).
                    TransactionRepository.recordFailedCardSale(this@MainActivity, ref, card, cancelled)
                }
                onStateChange(OureaPaymentUiState.Error(errorMsg))
            }
            // No result from the card terminal: the card may have been charged. The row
            // stays PENDING (not DECLINED) so PendingResolver settles it from the
            // terminal's own record, and staff are told not to charge again.
            override fun onResultUnknown(message: String) {
                onStateChange(OureaPaymentUiState.Error(message))
            }
            override fun onProgress(message: String) {
                onStateChange(OureaPaymentUiState.Processing(message, waitingForCard = true))
            }
        })
    }

    /**
     * Cash has no gateway/hardware round trip -- staff is attesting the cash
     * was physically received -- so this records PAID directly (unlike the
     * card/QR paths, which start PENDING and flip to PAID once a backend
     * confirms). [cashReceivedCents] is only used to report change due; the
     * caller (OureaCashDialog) already guards against cashReceivedCents < total.
     */
    private fun triggerCashPayment(subtotal: Int, tax: Int, tip: Int, cashReceivedCents: Int, lines: List<com.goldsky.ssp.model.SaleLine>, ticket: com.goldsky.ssp.model.KitchenTicket?, onStateChange: (OureaPaymentUiState) -> Unit, extras: PayExtras? = null) {
        val total = subtotal + tax + tip
        val ref = "OUR-CASH-" + System.currentTimeMillis()
        val sn = DeviceRepository.getPersistedDeviceSn() ?: "MOCK_SN"

        // The cashier has the cash in hand: done now. Upload (queued offline if the
        // network is down) and printing follow in the background -- waiting on two
        // cloud writes kept the dialog away 6-9 s.
        val change = cashReceivedCents - total
        // The change comes out of the drawer (on the receipt printer, if one is set).
        CoroutineScope(Dispatchers.IO).launch { CashDrawerRepository.kick() }
        onStateChange(OureaPaymentUiState.Success("Cash received. Change due: $${"%.2f".format(change / 100.0)}", amountCents = total))

        CoroutineScope(Dispatchers.IO).launch {
            TransactionRepository.recordTransaction(
                this@MainActivity,
                TransactionRecord(
                    device_sn = sn,
                    amount = total,
                    subtotal_cents = subtotal,
                    tax_cents = tax,
                    tip_cents = tip,
                    payment_status = "PAID",
                    ecr_ref_num = ref,
                    payment_method = "CASH",
                    entry_mode = "CASH",
                    staff_id = StaffRepository.current?.id,
                    staff_name = StaffRepository.current?.name
                ).withOrder(ticket).withDiscounts(discountSaleFor(lines))
            )
            TransactionRepository.recordItems(this@MainActivity, ref, sn, lines)
            extras?.onPaid?.invoke(ref, "CASH", tip)
            recordLoyalty(lines, extras, ref)
            ReceiptPrinterManager.printOrder(this@MainActivity, ticket, ReceiptPrinterManager.ReceiptData(
                subtotalCents = subtotal,
                taxCents = tax,
                tipCents = tip,
                amountCents = total,
                refNum = ref,
                deviceSn = sn,
                lines = lines,
                banner = extras?.banner,
                cashReceivedCents = cashReceivedCents
            ), DeviceRepository.getPersistedHardwareVendor())
        }
    }

    /**
     * Scan-to-pay via the same Supabase-backed QrPaymentRepository the wash
     * flow uses (feature/wash/MainActivity's initQrPayment) -- real session
     * creation + polling, not a client-side fake timer. [onQrStateChange]
     * drives the dedicated QR dialog (shows the code while waiting);
     * [onSettled] drives the shared success/error dialog once resolved.
     */
    private fun startQrPayment(
        subtotal: Int,
        tax: Int,
        tip: Int,
        lines: List<com.goldsky.ssp.model.SaleLine>,
        ticket: com.goldsky.ssp.model.KitchenTicket?,
        onQrStateChange: (OureaQrUiState) -> Unit,
        onSettled: (OureaPaymentUiState) -> Unit,
        extras: PayExtras? = null
    ) {
        val total = subtotal + tax + tip
        val txId = "OUR-QR-" + System.currentTimeMillis()
        val sn = DeviceRepository.getPersistedDeviceSn() ?: "MOCK_SN"

        onQrStateChange(OureaQrUiState.Creating)
        activeQrTxId = txId

        qrPollJob = CoroutineScope(Dispatchers.IO).launch {
            TransactionRepository.recordTransaction(
                this@MainActivity,
                TransactionRecord(
                    device_sn = sn,
                    amount = total,
                    subtotal_cents = subtotal,
                    tax_cents = tax,
                    tip_cents = tip,
                    payment_status = "PENDING",
                    ecr_ref_num = txId,
                    payment_method = "QR_CODE",
                    staff_id = StaffRepository.current?.id,
                    staff_name = StaffRepository.current?.name
                ).withOrder(ticket).withDiscounts(discountSaleFor(lines))
            )
            TransactionRepository.recordItems(this@MainActivity, txId, sn, lines)

            val codeUrl = QrPaymentRepository.createSession(txId, sn, total)
            if (codeUrl == null) {
                activeQrTxId = null
                withContext(Dispatchers.Main) { onQrStateChange(OureaQrUiState.Hidden) }
                // Allowed statuses only (was "FAILED", which left the row PENDING).
                TransactionRepository.updatePaymentStatus(this@MainActivity, txId, "DECLINED")
                withContext(Dispatchers.Main) { onSettled(OureaPaymentUiState.Error("Failed to create QR session, try again")) }
                return@launch
            }
            val bitmap = QrUtils.generateQrCode(codeUrl, 512, 512)
            if (bitmap == null) {
                activeQrTxId = null
                withContext(Dispatchers.Main) { onQrStateChange(OureaQrUiState.Hidden) }
                TransactionRepository.updatePaymentStatus(this@MainActivity, txId, "DECLINED")
                withContext(Dispatchers.Main) { onSettled(OureaPaymentUiState.Error("Failed to render QR code")) }
                return@launch
            }
            withContext(Dispatchers.Main) { onQrStateChange(OureaQrUiState.Ready(bitmap, total)) }

            val paid = QrPaymentRepository.pollUntilPaid(txId)
            activeQrTxId = null
            withContext(Dispatchers.Main) { onQrStateChange(OureaQrUiState.Hidden) }
            if (paid) {
                TransactionRepository.updatePaymentStatus(this@MainActivity, txId, "PAID")
                extras?.onPaid?.invoke(txId, "QR_CODE", tip)
                recordLoyalty(lines, extras, txId)
                withContext(Dispatchers.Main) { onSettled(OureaPaymentUiState.Success("QR payment received", amountCents = total)) }
                ReceiptPrinterManager.printOrder(this@MainActivity, ticket, ReceiptPrinterManager.ReceiptData(
                    subtotalCents = subtotal,
                    taxCents = tax,
                    tipCents = tip,
                    amountCents = total,
                    refNum = txId,
                    deviceSn = sn,
                    lines = lines,
                    banner = extras?.banner
                ), DeviceRepository.getPersistedHardwareVendor())
            } else {
                TransactionRepository.updatePaymentStatus(this@MainActivity, txId, "CANCELLED")
                withContext(Dispatchers.Main) { onSettled(OureaPaymentUiState.Error("QR payment was not completed in time")) }
            }
        }
    }

    /**
     * Member-card payment by the 6-character member code (typed or scanned as keyboard input; Ourea has no NFC
     * reader for member cards). Counter sales and delivery collections; a table's check is refused in startPay.
     *
     * 2026-12-01: deducted with vip_deduct under this sale's own reference (OUR-VIP-<card uid>-<millis>), so
     * - a call whose answer was lost is asked again with the SAME reference (once now, and again if the cashier
     *   retries the same card and amount within 10 minutes) and never takes the money twice;
     * - the sale can be refunded from the sales list (RefundFlow: vip_refund gives back exactly what it took).
     * Recorded like a cash sale: its items, the card on the row, a delivery order marked paid, loyalty points.
     * The old PLATINUM / GOLD discount is gone: get_vip_card_by_uid always answers REGULAR, so it never applied.
     */
    private fun triggerVipPayment(subtotal: Int, tax: Int, tip: Int, memberCode: String, lines: List<com.goldsky.ssp.model.SaleLine>,
                                  ticket: com.goldsky.ssp.model.KitchenTicket?, onStateChange: (OureaPaymentUiState) -> Unit, extras: PayExtras? = null) {
        val total = subtotal + tax + tip
        val sn = DeviceRepository.getPersistedDeviceSn() ?: "MOCK_SN"

        onStateChange(OureaPaymentUiState.Processing(getString(R.string.ourea_looking_up_member)))

        CoroutineScope(Dispatchers.IO).launch {
            val cardUid = VipRepository.resolveCardUidByQrCode(memberCode)
            if (cardUid == null) {
                withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Error("Member code not recognized")) }
                return@launch
            }
            val card = VipRepository.getVipCard(cardUid)
            if (card == null || !card.is_active) {
                withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Error("This member card has been deactivated")) }
                return@launch
            }

            withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Processing("Authorizing member payment...")) }
            val ref = VipSaleRef.forAttempt(cardUid, total)
            var result = VipRepository.deduct(cardUid, total, ref)
            if (result is VipDeductResult.NetworkError) {
                kotlinx.coroutines.delay(1500)
                result = VipRepository.deduct(cardUid, total, ref)   // same reference: taken at most once
            }
            when (result) {
                is VipDeductResult.Success -> {
                    VipSaleRef.done(ref)
                    TransactionRepository.recordTransaction(
                        this@MainActivity,
                        TransactionRecord(
                            device_sn = sn,
                            amount = total,
                            subtotal_cents = subtotal,
                            tax_cents = tax,
                            tip_cents = tip,
                            payment_status = "PAID",
                            ecr_ref_num = ref,
                            payment_method = "VIP_CARD",
                            entry_mode = "MANUAL_CODE",
                            vip_card_uid = cardUid,
                            staff_id = StaffRepository.current?.id,
                            staff_name = StaffRepository.current?.name
                        ).withOrder(ticket).withDiscounts(discountSaleFor(lines))
                    )
                    TransactionRepository.recordItems(this@MainActivity, ref, sn, lines)
                    extras?.onPaid?.invoke(ref, "VIP_CARD", tip)
                    withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Success("Member payment approved", amountCents = total)) }
                    recordLoyalty(lines, extras, ref)
                    ReceiptPrinterManager.printOrder(this@MainActivity, ticket, ReceiptPrinterManager.ReceiptData(
                        subtotalCents = subtotal,
                        taxCents = tax,
                        tipCents = tip,
                        amountCents = total,
                        refNum = ref,
                        deviceSn = sn,
                        lines = lines,
                        banner = extras?.banner
                    ), DeviceRepository.getPersistedHardwareVendor())
                }
                is VipDeductResult.Rejected -> {
                    VipSaleRef.done(ref)
                    val message = when (result.reason) {
                        "card_inactive" -> getString(R.string.ourea_card_inactive)
                        "card_not_found" -> getString(R.string.ourea_card_not_found)
                        "card_expired" -> getString(R.string.ourea_card_expired)
                        "daily_limit_exceeded" -> getString(R.string.ourea_card_daily_limit)
                        else -> getString(R.string.ourea_card_insufficient)
                    }
                    withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Error(message)) }
                }
                VipDeductResult.NetworkError -> {
                    // Unknown whether it went through: the same card and amount again reuses this reference.
                    withContext(Dispatchers.Main) { onStateChange(OureaPaymentUiState.Error(getString(R.string.ourea_member_unknown))) }
                }
            }
        }
    }
}

/** What a payment on a table's check adds: the receipt's banner, and recording it on the check. */
class PayExtras(val banner: String?, val onPaid: suspend (ref: String, method: String, tip: Int) -> Unit, val memberId: String? = null)

/** Collecting a delivery order: the slip says which, and the order is marked paid with the sale's reference. */
private fun MainActivity.deliveryExtras(order: DeliveryOrder?): PayExtras? = order?.let { o ->
    PayExtras(banner = "DELIVERY  D${o.order_no}", onPaid = { ref, method, _ -> DeliveryOrderRepository.markPaid(this, o.id, ref, method) })
}

private fun MainActivity.checkExtras(pay: com.goldsky.ssp.feature.retail.dine.CheckPay?, dine: com.goldsky.ssp.feature.retail.dine.DineViewModel, staffName: String?): PayExtras? =
    pay?.let {
        PayExtras(
            banner = "TABLE ${it.tableName}  #${it.checkNo}" + (if (it.label.isNotEmpty()) "  ${it.label}" else ""),
            onPaid = { ref, method, tip -> dine.paymentDone(this, it, ref, tip, method, staffName) },
            memberId = it.memberId
        )
    }

sealed class OureaPaymentUiState {
    object Idle : OureaPaymentUiState()
    /** [amountCents]: what this SALE took, set only by the payment flows -- a refund leaves it null. */
    data class Success(val message: String, val orderNumber: Int? = null, val amountCents: Int? = null) : OureaPaymentUiState()
    /** [refund]: a refund that failed -- titled as one, not as a failed payment. */
    data class Error(val message: String, val refund: Boolean = false) : OureaPaymentUiState()
    /** [waitingForCard]: the card terminal is waiting for the customer (radar instead of a spinner). */
    data class Processing(val message: String, val waitingForCard: Boolean = false) : OureaPaymentUiState()
}

/** Drives OureaQrPaymentDialog; totalCents is only needed for the on-screen amount label. */
sealed class OureaQrUiState {
    object Hidden : OureaQrUiState()
    object Creating : OureaQrUiState()
    data class Ready(val bitmap: Bitmap, val totalCents: Int) : OureaQrUiState()
}

@Composable
fun OureaPaymentProcessingDialog(message: String, waitingForCard: Boolean = false) {
    Dialog(onDismissRequest = {}) {
        Surface(shape = MaterialTheme.shapes.medium, color = OureaSurface, tonalElevation = 8.dp,
            border = androidx.compose.foundation.BorderStroke(1.dp, com.goldsky.ssp.feature.retail.ui.hairlineColor())) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
            ) {
                // Waiting on the customer's card: rings spreading out (tap here), not a spinner.
                if (waitingForCard) {
                    com.goldsky.ssp.feature.retail.ui.PaymentRadar(OureaGold, size = 112.dp) {
                        Icon(androidx.compose.material.icons.Icons.Default.Contactless, null, tint = OureaGold, modifier = Modifier.size(36.dp))
                    }
                } else CircularProgressIndicator(color = OureaGold)
                Spacer(modifier = Modifier.height(16.dp))
                Text(message, color = OureaTextPrimary, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun OureaPaymentResultDialog(isSuccess: Boolean, message: String, orderNumber: Int? = null, title: String? = null, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title ?: stringResource(if (isSuccess) R.string.ourea_payment_success else R.string.ourea_payment_failed)) },
        text = {
            Column {
                // Quick-service: the call number, big, to tell the customer.
                if (orderNumber != null) {
                    Text(stringResource(R.string.ourea_order_number), fontSize = 16.sp)
                    Text("%03d".format(orderNumber), fontSize = 56.sp, fontWeight = FontWeight.Black)
                    Spacer(Modifier.height(8.dp))
                }
                Text(message)
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text(stringResource(R.string.ourea_ok)) } },
        containerColor = if (isSuccess) com.goldsky.ssp.ui.theme.SuccessSlab else com.goldsky.ssp.ui.theme.DangerSlab,
        titleContentColor = Color.White,
        textContentColor = Color.White
    )
}

/** The screen stays on while this is shown (the kitchen display). */
@Composable
private fun KeepScreenOn() {
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}
