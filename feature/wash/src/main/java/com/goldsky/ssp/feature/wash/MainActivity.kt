package com.goldsky.ssp.feature.wash

import com.goldsky.ssp.payment.TestSale

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.lifecycleScope
import android.util.Log
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import com.goldsky.ssp.DeviceAdapter
import com.goldsky.ssp.common.QrUtils
import com.goldsky.ssp.common.TtsManager
import com.goldsky.ssp.core.ui.R
import com.goldsky.ssp.dispense.DispenseEngine
import com.goldsky.ssp.dispense.DispenseJob
import com.goldsky.ssp.dispense.DispenseOutcome
import com.goldsky.ssp.model.PaymentMethodMode
import com.goldsky.ssp.model.Product
import com.goldsky.ssp.model.WashPackage
import com.goldsky.ssp.model.forVertical
import com.goldsky.ssp.model.forButtons
import com.goldsky.ssp.payment.*
import com.goldsky.ssp.payment.hardware.DeclineReason
import com.goldsky.ssp.payment.hardware.HardwareFactory
import com.goldsky.ssp.ui.BaseAdActivity
import com.goldsky.ssp.ui.VipActivity
import kotlinx.coroutines.*
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull


/**
 * Main Controller Activity. Displays service options, manages payment modals,
 * operates serial communication to trigger hardware relalys.
 */
class MainActivity : BaseAdActivity() {

    companion object {
        // Payment page: the card sale starts by itself after this long (see showPaymentDialog).
        private const val AUTO_CARD_MS = 4_000L
        // No network this long: Home says "Network problem" (short drops don't close the kiosk).
        private const val OFFLINE_AFTER_MS = 30_000L
        private const val NETWORK_POLL_MS = 5_000L
        // Payment page left alone (e.g. back from a timed-out card sale): Home after this long.
        private const val CHOICE_IDLE_MS = 30_000L
        // Only this vertical's packages -- the org's config also carries other
        // terminals' products (e.g. Aegis Timer's vacuum packages), see forVertical;
        // a package switched off in Cael (is_active false) is left off the screen.
        private const val WASH_VERTICAL = "WASH"
        // A promotion package without its own attributes.promo_label.
        private const val DEFAULT_PROMO_LABEL = "SPECIAL"
        private const val PROMO_BADGE_TAG = "promo_badge"
        // How long the machine-error screen waits for the automatic VOID/REFUND
        // before telling the customer to see the attendant instead.
        private const val REVERSAL_WAIT_MS = 90_000L

        // docs/coupon_redemption_integration.md §4.2: real coupon codes are
        // exactly 8 chars of random alphanumeric (shortened 2026-09-19 from
        // the original 16+ char UUID-derived format, for printing/on-screen
        // display -- see issue_compensation_coupon()'s comment). Set below
        // that real length, not equal to it, so a genuine code is never
        // rejected by this floor; member codes are the separate,
        // exactly-6-char format (shortened from 12, 2026-09-20) checked
        // elsewhere in initCouponScan()).
        // Used only to pick which rejection message to show after the
        // server has already said "not_found" -- see that call site's
        // comment for why this must never gate the RPC call itself.
        private const val MIN_PLAUSIBLE_COUPON_CODE_LENGTH = 6

        // The vendor scan SDK has no timeout of its own -- foundBarcode()
        // simply never fires if nothing is ever presented to the camera, so
        // without this the preview stayed open indefinitely with no way back
        // to the idle screen (confirmed on real WizarPOS Q3mini hardware,
        // 2026-09-19). 15s is enough time to position a code in front of the
        // camera without leaving a customer stuck on a dead scan screen.
        private const val SCAN_TIMEOUT_MS = 15000L
        // A scanned VIP code / coupon waits this long for a wash to be chosen.
        private const val PENDING_TIMEOUT_MS = 60_000L
        // Payment page "Scan Coupon / VIP Code": longer than the home belt's scan --
        // the customer still has to find the code on their phone; the prompt is
        // repeated meanwhile (TtsManager.speakRepeated, three times ~10 s apart).
        private const val PAY_SCAN_TIMEOUT_MS = 30_000L
    }

    private lateinit var layoutPackageSelection: ConstraintLayout
    private lateinit var layoutWorking: ConstraintLayout

    // State Variables
    private var isWorking = false
    private var paymentDialog: Dialog? = null
    // The "Card / Scan" choice page (showPaymentDialog). Its countdown starts the card by
    // itself, so a second one open at the same time means a second card sale.
    private var choiceDialog: Dialog? = null

    /**
     * A customer is somewhere between picking a package and the end of the wash. Every
     * way into a new sale checks this. 253, 2026-12-04 01:29: two package tiles hit 90 ms
     * apart opened two choice pages (only the payment page was checked), both countdowns
     * started a card sale, PAYWizard refused one as busy (CARD_READER_FAULT).
     */
    private fun saleUnderway() =
        isWorking || paymentInFlight || paymentDialog?.isShowing == true || choiceDialog?.isShowing == true
    private var pollingJob: Job? = null
    private var deviceSn: String = "SIMULATOR_SN"
    private var hardwareVendor: String = DeviceAdapter.getRecommendedVendor()
    private var watchdogJob: Job? = null
    private var laserAnimator: ObjectAnimator? = null
    private var coordinatedTapAnimator: AnimatorSet? = null
    private var pulseAnimator: ValueAnimator? = null

    // showScanFeedback()'s own timer, separate from Toast's system-managed
    // one -- lets us control both font size (via tv_scan_feedback's layout)
    // and on-screen duration (Toast caps out around 3.5s regardless of what
    // duration is requested, too short to read at kiosk viewing distance).
    private val scanFeedbackHandler = Handler(Looper.getMainLooper())
    private var scanFeedbackHideRunnable: Runnable? = null

    // Forces the scan session closed after SCAN_TIMEOUT_MS of no result --
    // see initCouponScan().
    private val scanTimeoutHandler = Handler(Looper.getMainLooper())
    private var scanTimeoutRunnable: Runnable? = null
    private var isScanTimingOut = false

    // True from the moment money-movement is initiated (card SALE sent to
    // POSLink, or a VIP balance deduction in flight) until it's fully
    // resolved. Gates the payment dialog's back/cancel buttons and its
    // timeout auto-dismiss, since dismissing mid-flight would desync the UI
    // from a bank transaction that's still actually in progress server-side.
    @Volatile private var paymentInFlight = false

    // The next card sale was started by the payment page's countdown, not a tap: a cancel
    // then goes back to that page (the customer may have wanted Scan), not Home.
    private var cardAutoStarted = false

    // Set by a home-screen "Scan Coupon / Member QR Code" scan (see
    // initCouponScan()) and consumed the moment the customer picks a
    // package/custom amount -- mutually exclusive, since a single scan
    // result is routed to exactly one of the two (see docs/
    // coupon_redemption_integration.md §2.1's format-based routing).
    private var pendingVipCardUid: String? = null
    // Card details the terminal reported for the card payment in flight
    // (set in initCardPayment's callback, consumed once by startFinalizationSequence).
    private var pendingCardInfo: com.goldsky.ssp.payment.hardware.IPaymentProvider.CardInfo? = null
    // A checked (peek_coupon), NOT yet consumed coupon waiting for a package.
    // It is consumed (redeem_coupon) only when it actually pays: right before
    // a free wash, or after the card / QR payment for the rest is approved --
    // a declined card must never use the coupon up (same as Aegis Timer).
    private data class PendingCoupon(val code: String, val type: String, val value: Int, val productId: String? = null)
    private var pendingCoupon: PendingCoupon? = null
    // The coupon used for the sale in progress (coupon_redeem's redemption id, 2026-11-08):
    // used BEFORE the card is asked for, given back (giveCouponBack) when the card is declined /
    // cancelled or the wash does not start; cleared once the wash has started.
    private var activeCouponRedemption: String? = null

    // Technician/Maintenance Variables
    private val techEntry = com.goldsky.ssp.ui.CornerSequence()
    /** Bottom corners only: bottom-left, bottom-right, bottom-left, bottom-right (owner 2026-12-10, 253's top quarter dead). Zones 12% of the short side: below the price cards (banner 9% + 20 dp), beside the half-width VIP banner, so a corner tap never starts a sale. */
    private val techEntryBottom = com.goldsky.ssp.ui.CornerSequence(cornerFraction = 0.12f, order = com.goldsky.ssp.ui.CornerSequence.BOTTOM_ZIGZAG)
    private var isHighBrightness = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setupCrashHandler()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Animated scene (a car being sprayed) behind each package card's price.
        listOf(R.id.card_4, R.id.card_5, R.id.card_6, R.id.card_7, R.id.card_8).forEachIndexed { i, id ->
            findViewById<androidx.constraintlayout.widget.ConstraintLayout>(id)?.addWashScene(i)
        }

        TtsManager.registerLifecycle(this, this) // Register dynamic voice engine

        // Init views
        layoutPackageSelection = findViewById(R.id.layout_package_selection)
        layoutWorking = findViewById(R.id.layout_working)

        DeviceRepository.init(this)
        DeviceAccessManager.init(this)

        // Initialize Hardware Layer (ID TECH / PAX)
        DeviceRepository.persistHardwareVendor(hardwareVendor)
        val hardware = HardwareFactory.getHardwareProvider(hardwareVendor)
        hardware.init(this)
        hardware.registerLifecycle(this, this)

        setupClickListeners()

        // Flavor-specific UI logic
        val currentFlavor = BuildConfig.FLAVOR
        if (currentFlavor == "wash") {
            if (DeviceAdapter.isRichUiSupported()) {
                Log.d("SSP_UI", "IM30 detected on wash flavor, showing rich UI")
            } else {
                Log.d("SSP_UI", "Non-IM30 terminal on wash flavor, showing compact maintenance UI")
                // In a real app, we'd switch layouts or activities here.
                // For now, per instructions, we just ensure it builds and runs current logic.
            }
        } else {
            Log.d("SSP_UI", "Flavor '$currentFlavor' detected. Launching generic Maintenance/Selection UI.")
            // Placeholder: for now we just keep current wash UI if it's 'wash', 
            // but we've acknowledged the flavor.
        }

        extractDeviceIdentity()
        initHardwareControl()
        AdManager.init(this)

        LauncherClaim.ensureDefault(this, hardwareVendor)
        com.goldsky.ssp.ui.BootFrontGuard.install(this)
        com.goldsky.ssp.ui.KioskLock.install(this)
        // PAYWizard stopped (after a reboot, or by itself): restart it while idle.
        com.goldsky.ssp.ui.PayWizardGuard.start(this) { !isCarWashSessionActive() }
        com.goldsky.ssp.payment.AppSwitcher.claimHomeIfSwitched(this)
        RemoteCommandManager.startListening(this, deviceSn, hardwareVendor, object : RemoteCommandManager.CommandListener {
            override fun onSyncRequested() {
                CoroutineScope(Dispatchers.Main).launch { loadInitialConfig(DeviceRepository.refreshOrgId(deviceSn)) }
            }

            // Remote scanner test from Cael: nobody buying or washing (the ad screen counts as idle).
            override fun isIdleForScannerTest() =
                !saleUnderway()

            override fun onLockRequested(locked: Boolean) {
                if (locked) {
                    paymentDialog?.dismiss()
                    Toast.makeText(this@MainActivity, "Terminal Locked Remotely", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@MainActivity, "Terminal Unlocked Remotely", Toast.LENGTH_LONG).show()
                }
                performHealthCheck()
            }

            override suspend fun onStartServiceRequested(productId: String?, startHex: String?, commandId: String): Boolean =
                remoteStartWash(productId, commandId)

            // Never over a sale: PAYWizard's card screen covers the kiosk while one runs.
            override suspend fun onBringToFrontRequested(): Pair<Boolean, String>? {
                if (!com.goldsky.ssp.ui.KioskRecall.handles(application)) return null
                if (isWorking || paymentInFlight) return false to "Not run: a payment or wash is in progress"
                return com.goldsky.ssp.ui.KioskRecall.bringBack(application, this@MainActivity.javaClass)
            }
        })

        ShadowManager.startSync(this, deviceSn)

        HardwareFactory.getSerialProvider(this, hardwareVendor).open(this)
        
        performHealthCheck()
        startWatchdog()
        watchNetwork()

        // Update version display
        findViewById<TextView>(R.id.tv_app_version)?.text = "v${installedVersion()}"

        findViewById<TextView>(R.id.tv_test_banner)?.let { banner ->
            CoroutineScope(Dispatchers.Main).launch {
                TestSale.armed.collect { armed ->
                    banner.visibility = if (armed != null) View.VISIBLE else View.GONE
                    armed?.let { banner.text = "TEST MODE · next card sale ${TestSale.format(it.cents)}" }
                }
            }
        }
    }

    // The installed APK's versionName (from app/<app>/build.gradle ext.appVersion).
    // This library module's own BuildConfig.VERSION_NAME is a fixed "1.0.0-wash"
    // and showed 1.0.0 on screen and in CMP after the 1.0.1 release.
    private fun installedVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun initHardwareControl() {
        // Now managed via HardwareProvider in HAL
    }

    /**
     * Extracts hardware serial number and registers device with the cloud.
     */
    private fun extractDeviceIdentity() {
        try {
            val hardware = com.goldsky.ssp.payment.hardware.HardwareFactory.getHardwareProvider(hardwareVendor)
            deviceSn = hardware.getSerialNumber(this)
            Log.i("SSP_IDENTITY", "Hardware SN ($hardwareVendor): $deviceSn")
        } catch (e: Exception) {
            Log.e("SSP_IDENTITY", "Failed to get hardware SN: ${e.message}")
        }

        // Persist so background components without DAL access (HeartbeatWorker)
        // can still identify the device instead of using a placeholder.
        com.goldsky.ssp.payment.DeviceRepository.persistDeviceSn(deviceSn)

        // Offline-first: load immediately using whatever org_id was cached
        // from a previous successful identity sync (null on first-ever
        // launch), so the UI is populated from cache/assets right away
        // rather than blocking on the network calls below.
        loadInitialConfig(com.goldsky.ssp.payment.DeviceRepository.getPersistedOrgId())

        // Async: authenticate both Supabase clients, register the device,
        // link its auth session (device_auth_map) to learn/refresh its
        // org_id, then reload config now that the org is freshly known --
        // covers first-ever launch (no cached org_id yet) and an org
        // reassignment happening server-side between launches.
        CoroutineScope(Dispatchers.Main).launch {
            SupabaseClientProvider.ensureAuthenticated()
            com.goldsky.ssp.payment.DeviceRepository.registerDevice(deviceSn, installedVersion())
            val identity = com.goldsky.ssp.payment.DeviceRepository.syncDeviceIdentity(deviceSn)
            // This terminal runs Aegis Wash, whatever it ran before (devices.vertical_type).
            if (identity != null) com.goldsky.ssp.payment.DeviceRepository.reportVertical("WASH")
            DeviceAccessManager.applyActiveState(identity?.is_active)
            performHealthCheck()
            if (identity?.org_id != null) {
                loadInitialConfig(identity.org_id)
            }
            // Card sales left PENDING by a crash: reverse the approved ones
            // (charged but never washed), decline the rest -- only while no
            // customer payment is in flight.
            delay(15_000)
            if (!paymentInFlight) runCatching { com.goldsky.ssp.payment.PendingResolver.resolve(this@MainActivity) }
        }
    }

    /**
     * `adb shell am start -n <wash>/...MainActivity --es opc_probe GetPosInfo`: asks OPC for its
     * terminal info (no money involved) and logs the answer under "OpcProbe" -- checks the
     * AIDL / socket path on a terminal without a card sale. GetPosInfo only.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("opc_probe") != "GetPosInfo" || paymentInFlight) return
        CoroutineScope(Dispatchers.Main).launch {
            val p = runCatching { PaymentProviderFactory.getPaymentProvider(this@MainActivity, hardwareVendor) }.getOrNull()
                as? com.goldsky.ssp.payment.wizarpos.WizarPosPaymentProvider
            val answer = p?.executeRaw(mapOf("TransType" to "GetPosInfo", "TransIndexCode" to "P-${System.currentTimeMillis()}"))
            Log.i("OpcProbe", "GetPosInfo -> $answer")
        }
    }

    override fun onResume() {
        super.onResume()
        applyKioskWindowFlags()
        resetAdTimer()
        // Enable scanner LED for voucher scan on main menu
        val scanner = com.goldsky.ssp.payment.hardware.HardwareFactory.getScannerProvider(this, hardwareVendor)
        scanner.setScannerLed(true)
        performHealthCheck()
        startLaserAnimation()
        start3DStatusPulse()
    }

    override fun onPause() {
        super.onPause()
        stopAdTimer()
        // Disable scanner LED when leaving main menu
        val scanner = com.goldsky.ssp.payment.hardware.HardwareFactory.getScannerProvider(this, hardwareVendor)
        scanner.setScannerLed(false)
        stopLaserAnimation()
        stop3DStatusPulse()
    }

    private fun setupClickListeners() {
        // No Simulation Mode any more (removed 2026-10-31): a no-PIN long
        // press of the version label switched it on at 253 (2026-10-30 15:37)
        // with nobody meaning to, and 43 customer sales "paid" without a card
        // or a wash until a reboot the next day.

        findViewById<View>(R.id.card_custom).setOnClickListener {
            applyClickFeedback(it)
            showCustomAmountDialog()
        }

        findViewById<View>(R.id.layout_vip_banner).setOnClickListener {
            applyClickFeedback(it)
            startActivity(Intent(this, VipActivity::class.java))
        }

        listOf(R.id.card_4, R.id.card_5, R.id.card_6, R.id.card_7, R.id.card_8).forEach { id ->
            findViewById<View>(id)?.setOnClickListener { applyClickFeedback(it) }
        }

        // One scan entry only, on the payment page (2026-10-21, customer request):
        // the home-screen belt is hidden and its row goes to bigger package cards.
        // initCouponScan() stays for the technician panel's scan test.
        findViewById<View>(R.id.layout_scan_belt).visibility = View.GONE
    }

    private fun applyClickFeedback(view: View) {
        TtsManager.cancelRepeat()
        view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(100).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
        }.start()
    }

    /**
     * (Re)loads config, scoped to [orgId] on the cloud tier when known.
     */
    private fun loadInitialConfig(orgId: String?) {
        CoroutineScope(Dispatchers.Main).launch {
            val config = ConfigManager.loadConfig(this@MainActivity, orgId)
            refreshProductsUI(config.products.forVertical(WASH_VERTICAL).filter { it.is_active }.forButtons(5))
            refreshVipBanner()

            // Sync dynamic TTS language
            TtsManager.setLocale(config.settings.locale_tag)
            
            // Apply tenant branding
            BrandingManager.applyLogo(findViewById(R.id.img_logo), config.branding)
            BrandingManager.applyHeader(findViewById(R.id.tv_brand_title), findViewById(R.id.tv_title), config.branding, getString(R.string.header_default_title))
        }
    }

    /**
     * The VIP banner's "up to N% bonus" from the store's own load plans -- it was a fixed
     * 25% that went stale when Eagleson's plans changed (2026-10-21). No plans / offline:
     * the plain title.
     */
    private fun refreshVipBanner() {
        CoroutineScope(Dispatchers.Main).launch {
            val best = com.goldsky.ssp.payment.VipLoadRepository.getPlans()
                ?.filter { it.amount_cents > 0 }
                ?.maxOfOrNull { it.bonus_cents * 100 / it.amount_cents } ?: 0
            findViewById<TextView>(R.id.tv_vip_banner_text).text =
                if (best > 0) getString(R.string.vip_banner_bonus, best) else getString(R.string.vip_banner_plain)
        }
    }

    /**
     * Dynamically binds products to the UI cards.
     */
    private fun refreshProductsUI(products: List<Product>) {
        val cards = listOf(
            arrayOf(R.id.card_4, R.id.tv_price_4, R.id.tv_label_4, R.id.tv_duration_4),
            arrayOf(R.id.card_5, R.id.tv_price_5, R.id.tv_label_5, R.id.tv_duration_5),
            arrayOf(R.id.card_6, R.id.tv_price_6, R.id.tv_label_6, R.id.tv_duration_6),
            arrayOf(R.id.card_7, R.id.tv_price_7, R.id.tv_label_7, R.id.tv_duration_7),
            arrayOf(R.id.card_8, R.id.tv_price_8, R.id.tv_label_8, R.id.tv_duration_8)
        )

        // Iterate exactly 5 times to ensure all $4-$8 buttons are handled
        for (index in 0 until 5) {
            val (cardId, priceId, labelId, durationId) = cards[index]
            val cardView = findViewById<View>(cardId)
            val priceView = findViewById<TextView>(priceId)
            val labelView = findViewById<TextView>(labelId)
            val durationView = findViewById<TextView>(durationId)

            val product = products.getOrNull(index)
            if (product != null) {
                cardView.visibility = View.VISIBLE
                val oldPrice = priceView.text.toString().filter { it.isDigit() }.toIntOrNull() ?: 0
                val newPrice = product.price_cents / 100
                animatePrice(priceView, oldPrice, newPrice)
                // Price and minutes are what the customer picks by: one big line,
                // no package name and no second small line (customer request).
                // duration_sec rides in the same flexible `attributes` JSONB
                // as serial_hex -- falls back to the price-as-minutes
                // convention the default config already uses (1 dollar = 1
                // minute) if a product omits it rather than showing nothing.
                // A promotion's minutes are its credit's, whatever duration_sec says.
                val credit = creditCentsOf(product)
                val durationSec = (if (credit > product.price_cents) null
                    else product.attributes?.get("duration_sec")?.jsonPrimitive?.intOrNull)
                    ?: (credit / 100 * 60)
                val minutes = durationSec / 60
                // Promotion package: "8+2 MIN", the bonus big and gold, and a gold frame
                // (owner, 2026-11-03). The paid minutes are the price's share of the time.
                val paidMin = (minutes.toLong() * product.price_cents / credit).toInt()
                if (credit > product.price_cents && paidMin in 1 until minutes) {
                    labelView.text = promoMinutes(paidMin, minutes - paidMin)
                    cardView.foreground = ContextCompat.getDrawable(this, R.drawable.fg_promo_card)
                    promoBadge(cardView, product.attributes?.get("promo_label")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_PROMO_LABEL)
                } else {
                    labelView.text = getString(R.string.card_minutes, minutes)
                    cardView.foreground = null
                    promoBadge(cardView, null)
                }
                durationView.visibility = View.GONE

                cardView.setOnClickListener {
                    if (saleUnderway()) return@setOnClickListener
                    applyClickFeedback(it)
                    val serialHex = product.attributes?.get("serial_hex")?.jsonPrimitive?.contentOrNull
                        ?: "AA 01 ${"%02X".format(newPrice)} 55"
                    if (isBundle(product) && pendingVipCardUid == null && pendingCoupon == null) showBundleChoice(product, serialHex)
                    else startPackagePurchaseFlow(product.price_cents, serialHex, product.id, creditCentsOf(product))
                }
            } else {
                // Fallback: If cloud/cache doesn't have 5 products, show the requested defaults
                val fallbackPrice = index + 4
                cardView.visibility = View.VISIBLE
                priceView.text = "$$fallbackPrice"
                labelView.text = getString(R.string.card_minutes, fallbackPrice)
                cardView.foreground = null
                promoBadge(cardView, null)
                durationView.visibility = View.GONE
                cardView.setOnClickListener {
                    applyClickFeedback(it)
                    val hex = "AA 01 ${"%02X".format(fallbackPrice)} 55"
                    startPackagePurchaseFlow(fallbackPrice * 100, hex)
                }
            }
        }
    }

    private fun showCustomAmountDialog() {
        stopAdTimer()
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_custom_amount)
        
        var amount = 10
        val flipTens = dialog.findViewById<com.goldsky.ssp.view.FlipDigitView>(R.id.flip_tens)
        val flipOnes = dialog.findViewById<com.goldsky.ssp.view.FlipDigitView>(R.id.flip_ones)
        
        // Init values
        flipTens?.setValue(1, false)
        flipOnes?.setValue(0, false)
        
        dialog.findViewById<Button>(R.id.btn_plus).setOnClickListener {
            applyClickFeedback(it)
            if (amount < 40) {
                amount += 1
                flipTens?.setValue(amount / 10)
                flipOnes?.setValue(amount % 10)
            }
        }
        
        dialog.findViewById<Button>(R.id.btn_minus).setOnClickListener {
            applyClickFeedback(it)
            if (amount > 4) {
                amount -= 1
                flipTens?.setValue(amount / 10)
                flipOnes?.setValue(amount % 10)
            }
        }
        
        dialog.findViewById<Button>(R.id.btn_confirm_custom).setOnClickListener {
            applyClickFeedback(it)
            dialog.dismiss()
            val hex = "AA 01 ${"%02X".format(amount)} 55"
            startPackagePurchaseFlow(amount * 100, hex)
        }
        
        dialog.findViewById<Button>(R.id.btn_cancel_custom).setOnClickListener {
            applyClickFeedback(it)
            dialog.dismiss()
            resetAdTimer()
        }
        
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
    }

    /**
     * Entry point for the home-screen "Scan Coupon / Member QR Code" belt
     * (layout_scan_belt) -- previously pure decoration with no backing logic
     * (see docs/coupon_redemption_integration.md). Routes the scanned string
     * by format (§2.1): a 6-character alphanumeric code (shortened from 12,
     * 2026-09-20) is a member QR code, anything else is a coupon/voucher
     * code. The client never judges
     * a coupon's validity itself -- redeem_coupon() does that atomically,
     * server-side; the client only routes the result.
     */
    private fun initCouponScan() {
        if (paymentDialog?.isShowing == true) return // a payment is already in flight, ignore

        runCodeScan(SCAN_TIMEOUT_MS, onFail = { end ->
            showScanFeedback(getString(when (end) {
                ScanEnd.TIMEOUT -> R.string.toast_scan_timeout
                ScanEnd.UNAVAILABLE -> R.string.toast_scanner_unavailable
                ScanEnd.UNREADABLE -> R.string.toast_scan_failed
            }))
        }) { result ->
            val scanned = result.trim()
            // Length + suffix only, not the full code -- enough to
            // cross-reference against the coupons table when a
            // redemption result looks wrong, without logging a
            // reusable code in full. Added after a real "already_used"
            // report that turned out to be a stale QR code still on
            // screen (a coupon genuinely already redeemed, correctly
            // rejected) rather than a bug -- there was previously no way
            // to tell which code the camera actually decoded without
            // this, 2026-09-19.
            Log.d("MainActivity", "Scanned code: len=${scanned.length} suffix=${scanned.takeLast(6)}")
            runOnUiThread {
                if (Regex("^[A-Za-z0-9]{6}$").matches(scanned)) {
                    CoroutineScope(Dispatchers.Main).launch {
                        val cardUid = VipRepository.resolveCardUidByQrCode(scanned)
                        // Can't cover even the cheapest package: say so now, not
                        // after the customer has picked one.
                        val lowest = ConfigManager.getConfig()?.products?.forVertical(WASH_VERTICAL)?.filter { it.is_active }
                            ?.filter { it.price_cents > 0 }?.minOfOrNull { it.price_cents }
                        val scannedCard = cardUid?.let { VipRepository.getVipCard(it) }
                        if (scannedCard != null && lowest != null && scannedCard.balance_cents < lowest) {
                            showScanFeedback(getString(R.string.toast_vip_insufficient,
                                "$" + String.format(java.util.Locale.US, "%.2f", scannedCard.balance_cents / 100.0),
                                "$" + String.format(java.util.Locale.US, "%.2f", lowest / 100.0)))
                        } else if (cardUid != null) {
                            pendingCoupon = null
                            pendingVipCardUid = cardUid
                            // Best-effort lookup for the card no./balance line; a
                            // failure here must not block the flow, the deduct RPC
                            // re-validates the card server-side anyway.
                            val card = scannedCard
                            showScanPending(
                                getString(R.string.pending_vip_title, scanned.uppercase(), card?.let { formatCents(it.balance_cents) } ?: ""),
                                getString(R.string.tts_pending_vip),
                            )
                        } else {
                            showScanFeedback(getString(R.string.toast_member_code_invalid))
                        }
                    }
                } else {
                    CoroutineScope(Dispatchers.Main).launch {
                        // peek_coupon() only -- redeem_coupon() (the real,
                        // atomic consumption) is deliberately deferred until
                        // the customer confirms below, see
                        // showCouponConfirmDialog()'s comment for why.
                        when (val peek = CouponRepository.peekCoupon(scanned, deviceSn)) {
                            is CouponPeekResult.Success -> {
                                val matchedProduct = findMatchingLocalProduct(peek)
                                if (matchedProduct != null) {
                                    pendingVipCardUid = null
                                    showCouponConfirmDialog(scanned, peek, matchedProduct)
                                } else if (peek.applicableProductId == null) {
                                    // Generic "any package" discount (no specific package to
                                    // pre-select and confirm) -- unchanged from the original
                                    // flow: consume now, let the customer pick a package
                                    // afterward, discount applied on top of it.
                                    // Checked only; consumed when it pays (see pendingCoupon).
                                    pendingVipCardUid = null
                                    pendingCoupon = PendingCoupon(scanned, peek.type, peek.value, peek.applicableProductId)
                                    showScanPending(
                                        getString(R.string.pending_coupon_title, couponLabel(peek.type, peek.value)),
                                        getString(R.string.tts_pending_coupon),
                                    )
                                } else {
                                    // Bound to a specific package (applicable_product_id set),
                                    // but nothing in the local catalog matches that id -- most
                                    // likely the device's synced config and the portal's
                                    // products table have drifted (see products vs
                                    // app_configurations comment in docs/supabase_full_schema.sql).
                                    // Never consumed here (peek_coupon only) -- staff can still
                                    // redeem it manually.
                                    showScanFeedback(getString(R.string.toast_coupon_see_staff))
                                }
                            }
                            is CouponPeekResult.Rejected, CouponPeekResult.NetworkError -> {
                                showScanFeedback(getString(couponRejectionMessageRes(scanned)))
                            }
                        }
                    }
                }
            }
        }
    }

    private enum class ScanEnd { TIMEOUT, UNAVAILABLE, UNREADABLE }

    /**
     * One camera scan, shared by the home-screen scan belt and the payment page's
     * "Scan Coupon / VIP Code": [onCode] with the decoded text, or [onFail] once,
     * on the main thread.
     */
    private fun runCodeScan(timeoutMs: Long, onFail: (ScanEnd) -> Unit, onCode: (String) -> Unit) {
        val scanner = HardwareFactory.getScannerProvider(this, hardwareVendor)

        // Cancel any previous pending timeout before scheduling a new one --
        // re-tapping the scan belt while a scan is already in flight must not
        // leave two timeouts racing against each other.
        scanTimeoutRunnable?.let { scanTimeoutHandler.removeCallbacks(it) }
        // stopScan() below makes the vendor SDK invoke its own foundBarcode()
        // callback with a "cancelled" result code as a side effect (confirmed
        // on real WizarPOS Q3mini hardware: closing the scanner ourselves
        // still fires onScanFailure("Scan error: -1") a moment later) -- this
        // flag lets that expected, self-inflicted failure be silently
        // ignored instead of immediately overwriting the "No code detected"
        // message with the generic "couldn't read that code" one.
        isScanTimingOut = false
        val timeoutRunnable = Runnable {
            Log.w("MainActivity", "Code scan timed out after ${timeoutMs}ms with no result")
            isScanTimingOut = true
            scanner.stopScan()
            onFail(ScanEnd.TIMEOUT)
        }
        scanTimeoutRunnable = timeoutRunnable
        scanTimeoutHandler.postDelayed(timeoutRunnable, timeoutMs)

        val scanStartedAt = android.os.SystemClock.elapsedRealtime()
        scanner.startScan(object : com.goldsky.ssp.payment.hardware.IScannerProvider.ScanCallback {
            override fun onScanSuccess(result: String) {
                scanTimeoutRunnable?.let { scanTimeoutHandler.removeCallbacks(it) }
                runOnUiThread { onCode(result) }
            }
            override fun onScanFailure(errorMsg: String) {
                scanTimeoutRunnable?.let { scanTimeoutHandler.removeCallbacks(it) }
                if (isScanTimingOut) {
                    // Our own timeout already stopped the scan and showed its
                    // own message -- this is that stop's self-inflicted
                    // cancellation callback arriving, not a genuine failure.
                    isScanTimingOut = false
                    Log.d("MainActivity", "Scan stop after timeout confirmed: $errorMsg")
                    return
                }
                Log.w("MainActivity", "Code scan failed: $errorMsg")
                // Scanner never started: say so (not "couldn't read that code") and report why.
                val elapsed = android.os.SystemClock.elapsedRealtime() - scanStartedAt
                val startFailure = DiagnosticManager.reportScanFailure(deviceSn, errorMsg, elapsed)
                runOnUiThread { onFail(if (startFailure) ScanEnd.UNAVAILABLE else ScanEnd.UNREADABLE) }
            }
        })
    }

    /**
     * docs/coupon_redemption_integration.md §2.1/§4.2: real coupon codes are
     * exactly 8 random alphanumeric chars (member codes are the separate,
     * exactly-6-char format, shortened from 12 on 2026-09-20, checked
     * earlier in initCouponScan()). Shared by
     * both peek_coupon() rejection paths (initial scan, and the confirm
     * dialog's own redeem_coupon() call) so both apply the exact same
     * §4.6 anti-probing rule consistently.
     */
    private fun couponRejectionMessageRes(scannedCode: String): Int {
        return if (scannedCode.length < MIN_PLAUSIBLE_COUPON_CODE_LENGTH) {
            R.string.toast_code_unrecognized
        } else {
            R.string.toast_coupon_invalid
        }
    }

    /**
     * Resolves a peeked coupon to a single package this terminal can
     * actually dispense, so initCouponScan() can skip package selection and
     * go straight to a confirm dialog. Two cases:
     * - [CouponPeekResult.Success.applicableProductId] set (Cael's Campaign
     *   Builder device/package picker) -- match it by id against the local
     *   catalog.
     * - Unset but FIXED_OFF (e.g. a compensation coupon, which is always
     *   FIXED_OFF with value = the amount to offset, never bound to a
     *   product -- see issue_compensation_coupon()) -- match by price
     *   instead: a coupon meant to fully offset one specific wash is, by
     *   construction, for whichever package costs exactly that much. Only
     *   matches when exactly one local package has that price -- an
     *   ambiguous or zero match falls back to manual selection rather than
     *   guessing.
     */
    private fun findMatchingLocalProduct(peek: CouponPeekResult.Success): Product? {
        val localProducts = ConfigManager.getConfig()?.products?.forVertical(WASH_VERTICAL)?.filter { it.is_active } ?: emptyList()
        return when {
            peek.applicableProductId != null ->
                localProducts.firstOrNull { it.id == peek.applicableProductId }
            peek.type == "FIXED_OFF" ->
                localProducts.filter { it.price_cents == peek.value }.singleOrNull()
            else -> null
        }
    }

    /**
     * CMP remote start: one free run of [productId] through the same
     * DispenseEngine a paid wash uses (DigitIo pulses on the Q3mini; the old
     * handler wrote the hex to the serial port, which isn't wired there).
     * Refused while a customer is mid-purchase or the product isn't a wash
     * product in the current config.
     */
    private suspend fun remoteStartWash(productId: String?, commandId: String): Boolean {
        if (saleUnderway()) {
            Log.w("SSP_REMOTE", "Remote start refused: terminal busy with a customer")
            return false
        }
        val product = ConfigManager.getConfig()?.products?.forVertical(WASH_VERTICAL)?.filter { it.is_active }?.find { it.id == productId }
        if (product == null) {
            Log.w("SSP_REMOTE", "Remote start refused: no wash product $productId in config")
            return false
        }
        isWorking = true
        try {
            TtsManager.speak(getString(R.string.tts_remote_start))
            Toast.makeText(this, getString(R.string.tts_remote_start), Toast.LENGTH_LONG).show()
            val outcome = DispenseEngine.dispense(
                DispenseJob(creditCentsOf(product), serialHexOf(product), deviceSn, "REMOTE_$commandId"),
                HardwareFactory.getSerialProvider(this, hardwareVendor),
                HardwareFactory.getGpioProvider(this, hardwareVendor)
            )
            Log.i("SSP_REMOTE", "Remote start ${product.name}: $outcome")
            return outcome !is DispenseOutcome.Failed
        } finally {
            isWorking = false
            resetAdTimer()
        }
    }

    /**
     * The promotion's label ("WINTER SPECIAL", `attributes.promo_label`) hanging from the top
     * of the gold frame; [label] null takes it away.
     */
    private fun promoBadge(card: View, label: String?) {
        val layout = card as? ConstraintLayout ?: return
        var badge = layout.findViewWithTag<TextView>(PROMO_BADGE_TAG)
        if (label == null) {
            badge?.visibility = View.GONE
            return
        }
        if (badge == null) {
            badge = TextView(this).apply {
                tag = PROMO_BADGE_TAG
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
                // A size under the minutes: "WINTER SPECIAL" fits on one line of the card.
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.card_label_size) * 0.72f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.04f
                maxLines = 1
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_promo_badge)
                val h = (8 * resources.displayMetrics.density).toInt()
                val v = (2 * resources.displayMetrics.density).toInt()
                setPadding(h, v, h, v)
                elevation = 8 * resources.displayMetrics.density
            }
            layout.addView(badge, ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.WRAP_CONTENT, ConstraintLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            })
        }
        badge.text = label.uppercase()
        badge.visibility = View.VISIBLE
    }

    /** "8+2 MIN" with "+2" half again as big, bold and gold. */
    private fun promoMinutes(paidMin: Int, bonusMin: Int): CharSequence {
        val bonus = "+$bonusMin"
        val text = android.text.SpannableString("$paidMin$bonus MIN")
        val start = paidMin.toString().length
        val end = start + bonus.length
        val flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        text.setSpan(android.text.style.ForegroundColorSpan(ContextCompat.getColor(this, R.color.gold_accent)), start, end, flags)
        text.setSpan(android.text.style.RelativeSizeSpan(1.5f), start, end, flags)
        text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, end, flags)
        return text
    }

    /**
     * What the wash runs for (pulses): a promotion package's `attributes.credit_cents`
     * ("$8 for 10 minutes" = price 800, credit 1000), else its price. Never less than the price.
     */
    private fun creditCentsOf(product: Product): Int =
        product.attributes?.get("credit_cents")?.jsonPrimitive?.intOrNull
            ?.takeIf { it > product.price_cents } ?: product.price_cents

    /** Same fallback convention refreshProductsUI() uses for a product missing serial_hex. */
    private fun serialHexOf(product: Product): String {
        return product.attributes?.get("serial_hex")?.jsonPrimitive?.contentOrNull
            ?: "AA 01 ${"%02X".format(product.price_cents / 100)} 55"
    }

    /**
     * Shows the "do you want to use this coupon" confirmation and only calls
     * the real, consuming redeem_coupon() if the customer confirms.
     * peek_coupon() (already called before this) never touches uses_count,
     * so declining here, or the customer just walking away, leaves the
     * coupon completely untouched -- "cancel" is a real cancel, not a
     * courtesy label on an already-spent coupon. This is the reason
     * initCouponScan() calls peek_coupon() instead of redeem_coupon()
     * directly: redeem_coupon() consumes atomically on every call (by
     * design, to block concurrent double-redemption -- see its own
     * comment), so a confirm/cancel dialog can only be honest if placed
     * before that call, not after it.
     */
    private fun showCouponConfirmDialog(code: String, peek: CouponPeekResult.Success, product: Product) {
        val originalPriceCents = product.price_cents
        val discountedCents = couponPrice(originalPriceCents, peek.type, peek.value)
        val expiryLine = peek.expiresAt?.let { getString(R.string.coupon_confirm_expires, it.replace("T", " ").take(16)) } ?: ""
        val message = if (discountedCents <= 0) {
            getString(R.string.coupon_confirm_message_free, product.name, originalPriceCents / 100.0, expiryLine)
        } else {
            getString(R.string.coupon_confirm_message_discounted, product.name, originalPriceCents / 100.0, discountedCents / 100.0, expiryLine)
        }

        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_coupon_confirm)
        dialog.findViewById<TextView>(R.id.tv_coupon_confirm_message).text = message

        dialog.findViewById<Button>(R.id.btn_coupon_confirm).setOnClickListener {
            applyClickFeedback(it)
            dialog.dismiss()
            // Not consumed yet: startPackagePurchaseFlow consumes it when it
            // pays (before a free wash, or after the card payment for the rest).
            pendingCoupon = PendingCoupon(code, peek.type, peek.value, peek.applicableProductId)
            startPackagePurchaseFlow(originalPriceCents, serialHexOf(product), product.id, creditCentsOf(product))
        }
        dialog.findViewById<Button>(R.id.btn_coupon_cancel).setOnClickListener {
            applyClickFeedback(it)
            dialog.dismiss()
            showScanFeedback(getString(R.string.toast_coupon_cancelled))
        }
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
    }

    /**
     * Shows [message] in a large, kiosk-readable banner (see
     * tv_scan_feedback in activity_main.xml) for [durationMs], then hides it.
     * Plain Toast tops out around ~3.5s on LENGTH_LONG regardless of what's
     * requested, and its text size isn't customizable without a deprecated
     * custom-view Toast -- neither is good enough to read from normal kiosk
     * standing distance, so this manages its own visibility/timer instead.
     * A second call while one is already showing replaces the pending hide,
     * it doesn't stack -- exactly one scan result is ever pending at a time
     * (see pendingVipCardUid/pendingCoupon's own single-slot comment).
     */
    private val pendingTimeout = Runnable {
        pendingVipCardUid = null
        pendingCoupon = null
        hideScanPending()
    }
    private val pendingPulses = mutableListOf<android.animation.Animator>()

    /**
     * A scanned VIP code / coupon is waiting for a wash to be chosen: the scan
     * belt turns gold with a check, the code (and balance) and "Tap a wash
     * below", the package cards pulse, and the voice says it. Stays until a
     * wash is chosen, X, or [PENDING_TIMEOUT_MS] -- the earlier 4.5 s text
     * vanished and customers took the scan for "not working" (2026-10-07).
     */
    private fun showScanPending(title: String, spoken: String) {
        findViewById<TextView>(R.id.tv_scan_feedback).visibility = View.GONE
        findViewById<TextView>(R.id.tv_scan_pending_title).text = title
        findViewById<View>(R.id.layout_scan_pending).apply {
            visibility = View.VISIBLE
            findViewById<View>(R.id.btn_scan_pending_clear).setOnClickListener {
                pendingVipCardUid = null
                pendingCoupon = null
                hideScanPending()
            }
        }
        TtsManager.speak(spoken)
        pendingPulses.forEach { it.cancel() }
        pendingPulses.clear()
        val packages = findViewById<android.view.ViewGroup>(R.id.layout_package_selection)
        for (i in 0 until packages.childCount) {
            val card = packages.getChildAt(i)
            if (card.visibility != View.VISIBLE || card.id == View.NO_ID) continue
            pendingPulses += ObjectAnimator.ofPropertyValuesHolder(
                card,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.05f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.05f, 1f),
            ).apply { duration = 1100; repeatCount = ValueAnimator.INFINITE; start() }
        }
        scanFeedbackHandler.removeCallbacks(pendingTimeout)
        scanFeedbackHandler.postDelayed(pendingTimeout, PENDING_TIMEOUT_MS)
        resetAdTimer()
    }

    private fun hideScanPending() {
        scanFeedbackHandler.removeCallbacks(pendingTimeout)
        findViewById<View>(R.id.layout_scan_pending).visibility = View.GONE
        pendingPulses.forEach { it.cancel() }
        pendingPulses.clear()
        val packages = findViewById<android.view.ViewGroup>(R.id.layout_package_selection)
        for (i in 0 until packages.childCount) packages.getChildAt(i).apply { scaleX = 1f; scaleY = 1f }
    }

    private fun couponLabel(type: String, value: Int): String = when (type) {
        "PERCENT_OFF" -> "$value% OFF"
        "FIXED_OFF" -> "${formatCents(value)} OFF"
        "FREE_WASH" -> "FREE WASH"
        else -> ""
    }

    private fun showScanFeedback(message: String, durationMs: Long = 4500L) {
        val tv = findViewById<TextView>(R.id.tv_scan_feedback)
        tv.text = message
        tv.visibility = View.VISIBLE
        scanFeedbackHideRunnable?.let { scanFeedbackHandler.removeCallbacks(it) }
        val hideRunnable = Runnable { tv.visibility = View.GONE }
        scanFeedbackHideRunnable = hideRunnable
        scanFeedbackHandler.postDelayed(hideRunnable, durationMs)
    }

    /**
     * Single entry point for "customer has picked a price" -- both
     * refreshProductsUI's package cards and showCustomAmountDialog's confirm
     * button call this instead of showPaymentDialog directly, so any pending
     * scan result from initCouponScan() is applied exactly once, regardless
     * of which path the customer took to get here. [priceInCents]/[startHex]
     * are the package's own (pre-discount) price and hardware command; [serviceCents]
     * what the wash runs for (more than the price on a promotion package).
     */
    private fun startPackagePurchaseFlow(priceInCents: Int, startHex: String, productId: String? = null, serviceCents: Int = priceInCents) {
        // A tap that lands on the home screen while a sale is already running (a double tap
        // on the payment page's Card button reaches the package tile under it before the card
        // screen covers it) opened a second payment page, whose countdown started a second
        // card sale 4 s later -- PAYWizard refused it as busy (253, 2026-11-09 20:12, CARD_READER_FAULT).
        if (saleUnderway()) {
            Log.w("SSP_TEST", "Package tap ignored: a payment or wash is already in progress")
            return
        }
        hideScanPending()
        val vipUid = pendingVipCardUid
        if (vipUid != null) {
            pendingVipCardUid = null
            startPreAuthenticatedVipFlow(priceInCents, startHex, vipUid, productId, serviceCents)
            return
        }

        val coupon = pendingCoupon
        if (coupon != null) {
            pendingCoupon = null
            val finalPriceCents = couponPrice(priceInCents, coupon.type, coupon.value)
            if (finalPriceCents <= 0) {
                // Free wash: the coupon is the payment -- consume it first.
                CoroutineScope(Dispatchers.Main).launch {
                    redeemAndWashFree(coupon.code, coupon.type, coupon.value, coupon.productId, serviceCents, startHex, productId) {
                        showScanFeedback(getString(couponRejectionMessageRes(coupon.code)))
                    }
                }
            } else {
                showPaymentDialog(finalPriceCents, startHex, productId, serviceCents = serviceCents, couponCode = coupon.code)
            }
            return
        }

        showPaymentDialog(priceInCents, startHex, productId, serviceCents = serviceCents)
    }

    /**
     * Overrides parent check to prevent launching AdActivity while wash is active.
     */
    override fun isCarWashSessionActive(): Boolean {
        return isWorking || (paymentDialog != null && paymentDialog!!.isShowing) || bundleActive
    }

    /** The "buy 4 get 1" choice or its VIP purchase is on screen: no ad over it. */
    private var bundleActive = false

    /**
     * "Buy 4 get 1" (owner, 2026-11-04): a promotion package with `attributes.vip_bundle`
     * -- $16 for 20 minutes, the one promotion. Washed all at once it's an ordinary
     * promotion package; kept for later it's the store's matching VIP load plan ($16 + $4)
     * on a new member code, which never expires.
     */
    private fun isBundle(product: Product): Boolean =
        product.attributes?.get("vip_bundle")?.jsonPrimitive?.booleanOrNull == true &&
            creditCentsOf(product) > product.price_cents

    private fun showBundleChoice(product: Product, serialHex: String) {
        val credit = creditCentsOf(product)
        val dialog = kioskDialog()
        val dp = resources.displayMetrics.density
        val gold = ContextCompat.getColor(this, R.color.gold_accent)
        val dark = ContextCompat.getColor(this, R.color.bg_dark)
        fun big(text: String, size: Float, color: Int) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = android.view.Gravity.CENTER
        }
        fun button(text: CharSequence, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
            this.text = text; textSize = 22f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER; letterSpacing = 0.05f
            setTextColor(if (filled) dark else gold)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 16 * dp
                if (filled) setColor(gold) else { setColor(dark); setStroke((2 * dp).toInt(), gold) }
            }
            setOnClickListener { applyClickFeedback(it); onClick() }
        }
        val column = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(dark)
            // The four corners stay clear (kiosk style).
            val pad = (32 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val label = product.attributes?.get("promo_label")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: DEFAULT_PROMO_LABEL
        val gap = { h: Int -> android.widget.Space(this).apply { minimumHeight = (h * dp).toInt() } }
        val full = { h: Int -> android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (h * dp).toInt()) }
        column.addView(big(label.uppercase(), 20f, gold))
        column.addView(gap(8))
        column.addView(big(getString(R.string.bundle_title, formatCents(product.price_cents).removeSuffix(".00"), credit / 100), 34f, Color.WHITE))
        column.addView(gap(28))
        // Stored value, used many times, is the default (owner, 2026-11-04): gold and first.
        val save = getString(R.string.bundle_save)
        val saveText = android.text.SpannableString(save + "\n" + getString(R.string.bundle_save_sub)).apply {
            setSpan(android.text.style.RelativeSizeSpan(0.7f), save.length + 1, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        column.addView(button(saveText, true) {
            dialog.dismiss()
            saveBundle(product, credit)
        }, full(80))
        column.addView(gap(14))
        column.addView(button(getString(R.string.bundle_wash_all), false) {
            dialog.dismiss()
            startPackagePurchaseFlow(product.price_cents, serialHex, product.id, credit)
        }, full(64))
        column.addView(gap(14))
        column.addView(big(getString(R.string.bundle_cancel), 18f, ContextCompat.getColor(this, R.color.text_light)).apply {
            setOnClickListener { dialog.dismiss() }
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        })
        dialog.setContentView(column)
        // Left alone: back Home, like the payment page.
        val idle = Runnable { if (dialog.isShowing) dialog.dismiss() }
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.setOnDismissListener {
            scanFeedbackHandler.removeCallbacks(idle)
            TtsManager.cancelRepeat()
            if (!bundleSaving) { bundleActive = false; resetAdTimer() }
        }
        bundleActive = true
        dialog.show()
        scanFeedbackHandler.postDelayed(idle, CHOICE_IDLE_MS)
        TtsManager.speakRepeated(getString(R.string.tts_bundle))
    }

    private var bundleSaving = false

    /** Kept for later: the store's matching VIP load plan on a new code; every wash is then a scan of it. */
    private fun saveBundle(product: Product, credit: Int) {
        bundleSaving = true
        CoroutineScope(Dispatchers.Main).launch {
            val plan = com.goldsky.ssp.payment.VipLoadRepository.getPlans()
                ?.find { it.amount_cents == product.price_cents && it.totalCents == credit }
            bundleSaving = false
            if (plan == null) {
                // No such plan in Cael (or offline): never sell a code that wouldn't hold the 20 minutes.
                bundleActive = false
                showScanFeedback(getString(R.string.bundle_unavailable))
                return@launch
            }
            val brand = ConfigManager.getConfig()?.branding?.brand_name
                ?.replace(Regex("""^\s*welcome\s+to\s+""", RegexOption.IGNORE_CASE), "")?.trim()
                ?.takeIf { it.isNotBlank() } ?: getString(R.string.header_default_title)
            com.goldsky.ssp.ui.VipPurchaseFlow(this@MainActivity, plan, brand, newCardOnly = true) { active ->
                bundleActive = active
                if (!active) resetAdTimer()
            }.start()
        }
    }

    /**
     * Entry point for payment. Shows the card-vs-scan selection dialog only
     * when both methods are enabled (KioskSettings.payment_method_mode == ALL);
     * when the operator has restricted the terminal to a single method, the
     * selection page is skipped entirely and the terminal goes straight into
     * that flow.
     */
    // serviceCents: the package's own price -- what the wash delivers (pulses); more on a
    // promotion package, except when a VIP balance pays (no bonus on a bonus, owner 2026-11-04).
    // priceInCents: what the customer pays; lower only after a coupon or a
    // VIP tier discount, which must never shorten the wash itself.
    // [notice]: why the customer is back on this page (no code read, balance short,
    // ...) -- shown and spoken, and the page is shown even with one method only.
    private fun showPaymentDialog(priceInCents: Int, startHex: String, productId: String? = null, serviceCents: Int = priceInCents, couponCode: String? = null, notice: String? = null) {
        if (DeviceAccessManager.isLocked()) {
            Toast.makeText(this, "Terminal locked: ${DeviceAccessManager.lockReason()}", Toast.LENGTH_LONG).show()
            resetAdTimer()
            return
        }
        // No network: the card can't be charged (Home is covered too, see watchNetwork).
        if (offline) {
            resetAdTimer()
            return
        }
        // Every way back to this page closes the one before it first (back buttons, a
        // failed sale), so anything still open here is a second, unwanted one.
        if (saleUnderway()) {
            Log.w("SSP_TEST", "Payment page not opened: a sale is already underway")
            DiagnosticManager.reportError(deviceSn, "DUPLICATE_SALE_BLOCKED", severity = "INFO", trace = "payment page, ${priceInCents}c")
            return
        }

        // Any mode other than CARD_ONLY / SCAN_ONLY (including ALL) offers both --
        // an invalid config must never silently disable every payment method.
        val mode = ConfigManager.getConfig()?.settings?.payment_method_mode ?: PaymentMethodMode.ALL
        val mobileQr = scanPaysWithMobileQr()
        // A coupon that left something to pay was already scanned: the rest is paid
        // by card (a phone QR can still pay it in MOBILE_QR mode).
        // A promotion package (buy 4 get 1 washed all now) is paid by card -- straight to the
        // tap, no scan choice: a VIP code would only pay its price in minutes (owner, 2026-11-04).
        val promoByCard = couponCode == null && serviceCents > priceInCents && mode != PaymentMethodMode.SCAN_ONLY
        val scanAllowed = !promoByCard && mode != PaymentMethodMode.CARD_ONLY && (couponCode == null || mobileQr)
        val cardAllowed = mode != PaymentMethodMode.SCAN_ONLY || (couponCode != null && !mobileQr)
        if (notice == null && !(scanAllowed && cardAllowed)) {
            Log.i("SSP_TEST", "Single payment method: ${if (cardAllowed) "card" else "scan"}")
            stopAdTimer()
            startPaymentFlow(cardAllowed, priceInCents, startHex, productId, serviceCents, couponCode)
            return
        }

        stopAdTimer()
        cardAutoStarted = false

        val selectionDialog = kioskDialog()
        choiceDialog = selectionDialog
        selectionDialog.setContentView(R.layout.dialog_payment_selection)
        selectionDialog.findViewById<TextView>(R.id.tv_choice_title).text = getString(R.string.pay_title, formatCents(priceInCents))
        selectionDialog.findViewById<View>(R.id.btn_choice_card).visibility = if (cardAllowed) View.VISIBLE else View.GONE
        selectionDialog.findViewById<View>(R.id.btn_choice_scan).visibility = if (scanAllowed) View.VISIBLE else View.GONE
        if (mobileQr) {
            selectionDialog.findViewById<TextView>(R.id.tv_scan_text).text = getString(R.string.btn_pay_scan)
        }
        if (notice != null) {
            selectionDialog.findViewById<TextView>(R.id.tv_choice_notice).apply { text = notice; visibility = View.VISIBLE }
        }
        // First time on the page with both methods: customers used to tap their card right
        // after choosing a package, while the reader was still off -- so the card sale starts
        // by itself after AUTO_CARD_MS, a blinking countdown on the card button; Scan stops it.
        // Otherwise spoken until the customer taps (applyClickFeedback); a notice says why they're back.
        val autoCard = notice == null && scanAllowed && cardAllowed
        val autoHandler = Handler(Looper.getMainLooper())
        var blink: ObjectAnimator? = null
        selectionDialog.setOnDismissListener { autoHandler.removeCallbacksAndMessages(null); blink?.cancel() }
        // Only the first choice counts. The dismiss listener runs a message later, so the
        // countdown could still start the card while a tap on Card did too: two sales 59 ms
        // apart, PAYWizard refused one as busy (253, 2026-10-29 20:26, CARD_READER_FAULT).
        var chosen = false
        fun choose(): Boolean {
            if (chosen) return false
            chosen = true
            autoHandler.removeCallbacksAndMessages(null)
            return true
        }
        if (autoCard) {
            TtsManager.speak(getString(R.string.tts_card_auto))
            selectionDialog.findViewById<TextView>(R.id.tv_choice_notice).apply { text = getString(R.string.pay_choose_or_card); visibility = View.VISIBLE }
            val sub = selectionDialog.findViewById<TextView>(R.id.tv_card_sub).apply { visibility = View.VISIBLE; textSize = 22f }
            val bar = selectionDialog.findViewById<ProgressBar>(R.id.pb_card_auto).apply { visibility = View.VISIBLE }
            blink = ObjectAnimator.ofFloat(sub, View.ALPHA, 1f, 0.15f).apply {
                duration = 350; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
            }
            val autoAt = SystemClock.elapsedRealtime() + AUTO_CARD_MS
            autoHandler.post(object : Runnable {
                override fun run() {
                    val left = autoAt - SystemClock.elapsedRealtime()
                    if (left > 0) {
                        sub.text = getString(R.string.pay_card_auto_countdown, ((left + 999) / 1000).toInt())
                        bar.progress = (left * 1000 / AUTO_CARD_MS).toInt()
                        autoHandler.postDelayed(this, 100)
                    } else if (choose()) {
                        Log.i("SSP_TEST", "Card started by the payment page countdown")
                        TtsManager.stop()
                        selectionDialog.dismiss()
                        cardAutoStarted = true
                        startPaymentFlow(true, priceInCents, startHex, productId, serviceCents, couponCode)
                    }
                }
            })
        } else {
            TtsManager.speakRepeated(notice ?: getString(if (scanAllowed && cardAllowed) R.string.tts_choose_payment else R.string.prompt_card_guide))
        }

        selectionDialog.findViewById<View>(R.id.btn_choice_card).setOnClickListener {
            if (!choose()) return@setOnClickListener
            Log.i("SSP_TEST", "Card selected in dialog")
            applyClickFeedback(it)
            selectionDialog.dismiss()
            startPaymentFlow(true, priceInCents, startHex, productId, serviceCents, couponCode)
        }

        selectionDialog.findViewById<View>(R.id.btn_choice_scan).setOnClickListener {
            if (!choose()) return@setOnClickListener
            applyClickFeedback(it)
            selectionDialog.dismiss()
            startPaymentFlow(false, priceInCents, startHex, productId, serviceCents, couponCode)
        }
        
        selectionDialog.findViewById<Button>(R.id.btn_cancel_choice).setOnClickListener {
            if (!choose()) return@setOnClickListener
            applyClickFeedback(it)
            selectionDialog.dismiss()
            resetAdTimer()
        }
        
        // Nobody chose: back to Home, as Cancel does (the dismiss listener clears this).
        autoHandler.postDelayed({
            if (!choose()) return@postDelayed
            Log.i("SSP_TEST", "Payment page left alone -- back to Home")
            TtsManager.stop()
            selectionDialog.dismiss()
            resetAdTimer()
        }, CHOICE_IDLE_MS)

        selectionDialog.setOnShowListener { applyKioskWindowFlags() }
        selectionDialog.show()
    }

    // [cardGuide]: what to say on the card page instead of the plain "tap your card".
    private fun startPaymentFlow(isCard: Boolean, priceInCents: Int, startHex: String, productId: String? = null, serviceCents: Int = priceInCents, couponCode: String? = null, cardGuide: String? = null) {
        // The choice page is closed before this is called, so only a sale already running counts.
        if (paymentInFlight || paymentDialog?.isShowing == true) {
            Log.w("SSP_TEST", "Payment not started: another one is already running")
            DiagnosticManager.reportError(deviceSn, "DUPLICATE_SALE_BLOCKED", severity = "INFO", trace = "payment flow, ${priceInCents}c")
            return
        }
        if (!isCard && !scanPaysWithMobileQr()) {
            startCodePayment(priceInCents, startHex, productId, serviceCents)
            return
        }
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_payment)
        paymentDialog = dialog

        val layoutCard = dialog.findViewById<ConstraintLayout>(R.id.layout_card_guidance)
        val layoutQr = dialog.findViewById<ConstraintLayout>(R.id.layout_qr_guidance)
        val tvSubtitle = dialog.findViewById<TextView>(R.id.shared_subtitle)
        val pbTimeout = dialog.findViewById<ProgressBar>(R.id.pb_pay_timeout)
        
        tvSubtitle.text = getString(R.string.prompt_pay_subtitle, "$${priceInCents / 100}")
        if (isCard) TestSale.peek()?.let { tvSubtitle.text = getString(R.string.prompt_pay_subtitle, TestSale.format(it) + " (TEST)") }

        if (isCard) {
            if (hardwareVendor.uppercase() == "WIZARPOS") {
                // WizarPOS: PAYWizard shows its own fullscreen payment UI, so our card
                // guidance screen stays hidden. It has no voice prompt with Nuvei
                // SmartPay, though -- speak ours (same as Aegis Timer).
                layoutCard.visibility = View.GONE
                layoutQr.visibility = View.GONE
                TtsManager.speakRepeated(cardGuide ?: getString(R.string.prompt_card_guide))
                initCardPayment(priceInCents, startHex, dialog, productId, serviceCents, couponCode)
            } else {
                layoutCard.visibility = View.VISIBLE
                layoutQr.visibility = View.GONE
                startCoordinatedTapAnimation(dialog)
                
                // DYNAMIC VOICE: Localized amount and instruction
                TtsManager.announceAmount(priceInCents, "Total amount is")
                TtsManager.speakRepeated(cardGuide ?: getString(R.string.prompt_card_guide))

                // Presence-check step -- a no-op pass-through for ID TECH (which has
                // no cheap detection separate from the real sale; see
                // IdTechPaymentProvider.startCardDetection's doc), so this resolves
                // immediately and initCardPayment() -> startSale() is what actually
                // arms the reader for insert/tap/swipe.
                val provider = PaymentProviderFactory.getPaymentProvider(this, hardwareVendor)
                provider.startCardDetection(priceInCents, object : com.goldsky.ssp.payment.hardware.IPaymentProvider.PaymentCallback {
                    override fun onSuccess(authCode: String, refNum: String, entryMode: String) {
                        initCardPayment(priceInCents, startHex, dialog, productId, serviceCents, couponCode)
                    }
                    override fun onFailure(errorMsg: String, isHardwareFault: Boolean) {
                        Log.e("MainActivity", "Card detection error: $errorMsg")
                        if (isHardwareFault) {
                            DiagnosticManager.reportError(deviceSn, "CARD_READER_FAULT", severity = "CRITICAL", trace = errorMsg)
                        }
                    }
                    override fun onProgress(message: String) {
                        runOnUiThread { dialog.findViewById<TextView>(R.id.tv_status_msg)?.text = message }
                    }
                })
            }
        } else {
            layoutCard.visibility = View.GONE
            layoutQr.visibility = View.VISIBLE
            initQrPayment(priceInCents, startHex, dialog, productId, serviceCents, couponCode)
        }

        dialog.findViewById<View>(R.id.btn_back_pay)?.setOnClickListener {
            applyClickFeedback(it)
            if (paymentInFlight) {
                Toast.makeText(this@MainActivity, getString(R.string.toast_payment_processing_wait), Toast.LENGTH_SHORT).show()
            } else {
                val provider = PaymentProviderFactory.getPaymentProvider(this, hardwareVendor)
                provider.cancelCurrentTransaction()
                
                dialog.dismiss()
                showPaymentDialog(priceInCents, startHex, productId, serviceCents, couponCode)
            }
        }
        dialog.findViewById<View>(R.id.btn_back_qr)?.setOnClickListener {
            applyClickFeedback(it)
            if (paymentInFlight) {
                Toast.makeText(this@MainActivity, getString(R.string.toast_payment_processing_wait), Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                showPaymentDialog(priceInCents, startHex, productId, serviceCents, couponCode)
            }
        }

        val dialogTimer = object : CountDownTimer(60000, 100) {
            override fun onTick(millisUntilFinished: Long) {
                pbTimeout.progress = (millisUntilFinished / 1000).toInt()
            }
            override fun onFinish() {
                // A card SALE/VIP-deduct/QR poll still in flight resolves on
                // its own (PosLink has its own 60s CommSetting timeout;
                // QrPaymentRepository.pollUntilPaid() polls for up to 120s)
                // -- don't yank the dialog out from under it. Without this
                // guard, a QR payment that took the customer 60-120s to
                // complete on their own phone would get its dialog
                // auto-dismissed (which cancels pollingJob) right as, or
                // just before, Stripe actually confirms it -- money moves,
                // app never finds out.
                if (dialog.isShowing && !paymentInFlight) {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_pay_timeout), Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                    resetAdTimer()
                }
            }
        }
        dialogTimer.start()

        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.setOnDismissListener {
            dialogTimer.cancel()
            HardwareFactory.getScannerProvider(this, hardwareVendor).stopScan()
            pollingJob?.cancel()
            stopCoordinatedTapAnimation()
        }
        dialog.show()
    }


    private fun formatCents(cents: Int): String = "$" + String.format(java.util.Locale.US, "%.2f", cents / 100.0)

    // display_card_number is what's printed on the card; card_uid is the NFC
    // serial and not human-legible, so it's only a last-resort fallback.
    // What the customer holds: the 6-character member code (printed number or
    // internal uid only as a fallback -- the uid alone matched nothing they have).
    private fun vipCardNumber(card: VipCard): String = card.qr_code ?: card.display_card_number ?: card.card_uid

    private fun vipCardSummary(card: VipCard): String =
        "Member Code ${vipCardNumber(card)}  |  Balance: ${formatCents(card.balance_cents)}"

    private fun initVipPayment(uid: String, priceInCents: Int, startHex: String, dialog: Dialog, productId: String? = null, serviceCents: Int = priceInCents) {
        val layoutStatus = dialog.findViewById<ConstraintLayout>(R.id.layout_status_overlay)
        val tvStatus = dialog.findViewById<TextView>(R.id.tv_status_msg)

        layoutStatus.visibility = View.VISIBLE
        tvStatus.text = "VIP Card Detected\nVerifying Status..."

        paymentInFlight = true
        CoroutineScope(Dispatchers.Main).launch {
            // Tiered Discount Logic: fetch card details first
            val card = VipRepository.getVipCard(uid)
            val finalPrice = if (card != null && card.is_active) {
                val discountFactor = when (card.tier) {
                    "PLATINUM" -> 0.85 // 15% off
                    "GOLD" -> 0.90     // 10% off
                    else -> 1.0
                }
                val discounted = (priceInCents * discountFactor).toInt()
                if (discounted < priceInCents) {
                    tvStatus.text = "${card.tier} MEMBER\n${(100 - discountFactor * 100).toInt()}% Discount Applied!"
                    delay(1500)
                }
                discounted
            } else {
                priceInCents
            }

            tvStatus.text = listOfNotNull(card?.let { vipCardSummary(it) }, "Authorizing Payment...").joinToString("\n")
            when (val result = VipRepository.deductBalance(uid, finalPrice)) {
                is VipDeductResult.Success -> {
                    tvStatus.text = listOfNotNull(
                        "VIP Payment Successful!",
                        card?.let { "Member Code ${vipCardNumber(it)}" },
                        "Remaining Balance: ${formatCents(result.newBalanceCents)}"
                    ).joinToString("\n")
                    delay(1500)
                    startFinalizationSequence(finalPrice, startHex, "VIP_${uid}_${System.currentTimeMillis()}", dialog, pulseAmountCents = minOf(serviceCents, priceInCents), productId = productId, paymentMethod = "VIP_CARD", entryMode = "NFC_TAP", vipCardUid = uid)
                }
                is VipDeductResult.Rejected -> {
                    paymentInFlight = false
                    val message = when (result.reason) {
                        "card_inactive" -> "This VIP Card Has Been Deactivated"
                        "card_not_found" -> "VIP Card Not Recognized"
                        else -> "VIP Card Balance Insufficient"
                    }
                    val detail = if (card != null && result.reason == "insufficient_balance")
                        "\n${vipCardSummary(card)}\nAmount Due: ${formatCents(finalPrice)}" else ""
                    Toast.makeText(this@MainActivity, message + detail, Toast.LENGTH_LONG).show()
                    if (result.reason == "insufficient_balance") {
                        TtsManager.speak(getString(R.string.voice_vip_low_balance))
                    }
                    // Closed first: it has no button, and stayed under the new payment window for good.
                    dialog.dismiss()
                    startPaymentFlow(true, priceInCents, startHex, productId, serviceCents)
                }
                VipDeductResult.NetworkError -> {
                    paymentInFlight = false
                    Toast.makeText(this@MainActivity, "Network error -- please tap your card again", Toast.LENGTH_LONG).show()
                    // Closed first: it has no button, and stayed under the new payment window for good.
                    dialog.dismiss()
                    startPaymentFlow(true, priceInCents, startHex, productId, serviceCents)
                }
            }
        }
    }

    /**
     * Like startPaymentFlow(isCard=true, ...) but for when the VIP identity
     * is already known from a home-screen member-QR-code scan
     * (initCouponScan()) -- skips the "please tap your card" guidance screen
     * entirely and goes straight into the same deduct-balance/finalization
     * logic initVipPayment() already implements for the NFC-tap path (on
     * rejection/network error, initVipPayment falls back to
     * startPaymentFlow(true, ...) itself, letting the customer tap a
     * physical card instead -- no special-casing needed here for that).
     * Deliberately a small dedicated function rather than folding into
     * startPaymentFlow -- that function's shape exists to race NFC detection
     * between EMV and MIFARE when the identity isn't known yet, which
     * doesn't apply here.
     */
    private fun startPreAuthenticatedVipFlow(priceInCents: Int, startHex: String, uid: String, productId: String? = null, serviceCents: Int = priceInCents) {
        // Only interrupt the customer when the payment can't succeed anyway
        // (balance short / card deactivated) -- say so up front instead of a
        // rejected deduct. Otherwise go straight to payment; the card no. and
        // balance are shown in the payment status (see initVipPayment).
        CoroutineScope(Dispatchers.Main).launch {
            val card = VipRepository.getVipCard(uid)
            // card == null: lookup failed (network) -- don't block, the deduct
            // RPC still validates server-side and NetworkError falls back to
            // tap-card.
            if (card != null && (!card.is_active || card.balance_cents < priceInCents)) {
                showVipUnavailableDialog(card, priceInCents)
            } else {
                proceedVipPayment(priceInCents, startHex, uid, productId, serviceCents)
            }
        }
    }

    /** pendingVipCardUid is already cleared, so Back lands on package selection with no card bound. */
    private fun showVipUnavailableDialog(card: VipCard, priceInCents: Int) {
        val no = "Member Code ${vipCardNumber(card)}"
        val message = if (!card.is_active) {
            "$no\nThis VIP card has been deactivated.\nPlease use another payment method."
        } else {
            "$no\nBalance: ${formatCents(card.balance_cents)}\nAmount Due: ${formatCents(priceInCents)}\n" +
                "Short by ${formatCents(priceInCents - card.balance_cents)}.\nPlease top up, or choose another package / payment method."
        }
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_coupon_confirm)
        dialog.findViewById<TextView>(R.id.tv_coupon_confirm_title).text =
            if (card.is_active) "Insufficient Balance" else "Card Deactivated"
        dialog.findViewById<TextView>(R.id.tv_coupon_confirm_message).text = message
        dialog.findViewById<Button>(R.id.btn_coupon_confirm).visibility = View.GONE
        dialog.findViewById<Button>(R.id.btn_coupon_cancel).apply {
            text = "Back"
            setOnClickListener { applyClickFeedback(it); dialog.dismiss() }
        }
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
        if (card.is_active) TtsManager.speak(getString(R.string.voice_vip_low_balance))
    }

    private fun proceedVipPayment(priceInCents: Int, startHex: String, uid: String, productId: String? = null, serviceCents: Int = priceInCents) {
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_payment)
        paymentDialog = dialog

        dialog.findViewById<ConstraintLayout>(R.id.layout_card_guidance).visibility = View.GONE
        dialog.findViewById<ConstraintLayout>(R.id.layout_qr_guidance).visibility = View.GONE
        dialog.findViewById<TextView>(R.id.shared_subtitle).text = getString(R.string.prompt_pay_subtitle, "$${priceInCents / 100}")

        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.setOnDismissListener {
            pollingJob?.cancel()
            HardwareFactory.getScannerProvider(this, hardwareVendor).stopScan()
        }
        dialog.show()

        initVipPayment(uid, priceInCents, startHex, dialog, productId, serviceCents)
    }

    /**
     * A redeemed coupon fully covered the package price (finalPriceCents ==
     * 0, see startPackagePurchaseFlow) -- skip card/QR/VIP payment entirely
     * and go straight to hardware dispense. [originalPriceCents] is the
     * package's own pre-discount price: startFinalizationSequence's real-
     * hardware path derives pulse count from the amount charged, and
     * amountCents=0 there would silently send zero pulses
     * (PulseCreditAdapter short-circuits on count<=0) -- the
     * customer would see "Enjoy your wash" and get nothing. pulseAmountCents
     * keeps "money charged" (0, for the transaction record) and "wash
     * dispensed" (the full package) as separate concerns.
     */
    private fun startFreeWashFlow(originalPriceCents: Int, startHex: String, productId: String? = null, subtitle: String? = null, refNum: String = "") {
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_payment)
        paymentDialog = dialog

        dialog.findViewById<ConstraintLayout>(R.id.layout_card_guidance).visibility = View.GONE
        dialog.findViewById<ConstraintLayout>(R.id.layout_qr_guidance).visibility = View.GONE
        dialog.findViewById<TextView>(R.id.shared_subtitle).text = subtitle ?: getString(R.string.prompt_pay_subtitle, "$0")

        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.setOnDismissListener {
            pollingJob?.cancel()
            HardwareFactory.getScannerProvider(this, hardwareVendor).stopScan()
        }
        dialog.show()

        paymentInFlight = true
        startFinalizationSequence(0, startHex, refNum, dialog, pulseAmountCents = originalPriceCents, productId = productId, paymentMethod = "COUPON")
    }

    /**
     * A free coupon (FREE_WASH, or 100% off) washes the basic package only (owner,
     * 2026-11-08): the cheapest regular package -- e.g. $8 picked, free coupon scanned,
     * the $4 package's 4 minutes are run. A promotion's bonus is never free. A package
     * cheaper than the basic one is run as picked. Null = not a free coupon, or bound by
     * Cael to one package (applicable_product_id), which is then run as picked.
     */
    private fun freeCouponBase(type: String, value: Int, boundProductId: String?, pickedServiceCents: Int): Product? {
        if (boundProductId != null) return null
        if (type != "FREE_WASH" && !(type == "PERCENT_OFF" && value >= 100)) return null
        val active = ConfigManager.getConfig()?.products?.forVertical(WASH_VERTICAL)
            ?.filter { it.is_active && it.price_cents > 0 } ?: return null
        val base = active.filter { creditCentsOf(it) == it.price_cents }.minByOrNull { it.price_cents }
            ?: active.minByOrNull { it.price_cents } ?: return null
        return base.takeIf { it.price_cents < pickedServiceCents }
    }

    /** Minutes a package runs for -- same rule as the package cards in refreshProductsUI(). */
    private fun minutesOf(product: Product): Int {
        val credit = creditCentsOf(product)
        val durationSec = (if (credit > product.price_cents) null
            else product.attributes?.get("duration_sec")?.jsonPrimitive?.intOrNull) ?: (credit / 100 * 60)
        return durationSec / 60
    }

    /**
     * The coupon pays the whole wash: consume it, then run the wash -- the basic package
     * for a free coupon ([freeCouponBase]), else the package as picked. [onRejected] when
     * the coupon can't be consumed.
     */
    private suspend fun redeemAndWashFree(
        code: String, type: String, value: Int, boundProductId: String?,
        serviceCents: Int, startHex: String, productId: String?, onRejected: () -> Unit,
    ) {
        val base = freeCouponBase(type, value, boundProductId, serviceCents)
        // The sale's ref, made now so the redemption row names it (like a card sale's).
        val ref = "QR_${System.currentTimeMillis()}"
        val used = CouponRepository.redeemCoupon(code, deviceSn, ref)
        if (used !is CouponRedeemResult.Success) {
            onRejected()
            return
        }
        activeCouponRedemption = used.redemptionId
        if (base == null) {
            startFreeWashFlow(serviceCents, startHex, productId, refNum = ref)
            return
        }
        val minutes = minutesOf(base)
        Log.i("MainActivity", "Free coupon: picked ${serviceCents}c, runs basic ${base.price_cents}c ($minutes min)")
        TtsManager.speak(getString(R.string.tts_free_coupon_basic, minutes))
        startFreeWashFlow(base.price_cents, serialHexOf(base), base.id, subtitle = getString(R.string.free_coupon_basic, minutes), refNum = ref)
    }

    /**
     * Uses the coupon for a sale that still has something to pay, BEFORE the card / phone is
     * asked for (2026-11-08: used after the payment, a dropped network or app left it unused
     * and it could be used again). False = it can't be used: the customer is told and sent
     * Home, nothing was charged.
     */
    private suspend fun useCouponBeforePaying(code: String?, ref: String, dialog: Dialog): Boolean {
        if (code == null) return true
        val used = CouponRepository.redeemCoupon(code, deviceSn, ref)
        if (used is CouponRedeemResult.Success) {
            activeCouponRedemption = used.redemptionId
            return true
        }
        paymentInFlight = false
        dialog.dismiss()
        showScanFeedback(getString(if (used is CouponRedeemResult.NetworkError) R.string.toast_coupon_network else couponRejectionMessageRes(code)))
        resetAdTimer()
        return false
    }

    /** The sale did not go through: the coupon used for it is given back (see activeCouponRedemption). */
    private fun giveCouponBack(reason: String) {
        val id = activeCouponRedemption ?: return
        activeCouponRedemption = null
        CoroutineScope(Dispatchers.Main).launch { CouponRepository.releaseCoupon(id, reason, deviceSn) }
    }

    private fun initCardPayment(priceInCents: Int, startHex: String, dialog: Dialog, productId: String? = null, serviceCents: Int = priceInCents, couponCode: String? = null) {
        // Last line before the bank: never two card sales at once (PAYWizard refuses the
        // second as busy). Checked before the test amount or the coupon is used.
        if (paymentInFlight) {
            Log.w("SSP_TEST", "Card sale not started: another one is already running")
            DiagnosticManager.reportError(deviceSn, "DUPLICATE_SALE_BLOCKED", severity = "INFO", trace = "card sale, ${priceInCents}c")
            if (dialog !== paymentDialog) dialog.dismiss()
            return
        }
        // Technician small real test: charge the armed amount, wash the full
        // package (pulseAmountCents below), everything else unchanged.
        val testCents = TestSale.consume()
        val chargeCents = testCents ?: priceInCents
        // Unique per attempt -- also serves as the transactions.ecr_ref_num
        // for the PENDING row below (UNIQUE constraint), so a fixed constant
        // here would collide across repeated simulated attempts.
        val txRefNum = (if (testCents != null) TestSale.REF_PREFIX else "CARD_") + System.currentTimeMillis()
        val auto = cardAutoStarted.also { cardAutoStarted = false }
        paymentInFlight = true

        CoroutineScope(Dispatchers.Main).launch {
            if (!useCouponBeforePaying(couponCode, txRefNum, dialog)) return@launch
            // Pre-write PENDING before calling the bank so a crash between
            // approval and our own audit write never leaves a
            // charged-but-untracked transaction (docs/card_payment_integration.md #3).
            // payment_method/product_id are set here, on the only INSERT for
            // this row -- startFinalizationSequence's later PENDING->PAID
            // transition is an UPDATE that only ever touches payment_status.
            TransactionRepository.recordTransaction(
                this@MainActivity,
                TransactionRecord(
                    device_sn = deviceSn,
                    amount = chargeCents,
                    payment_status = "PENDING",
                    ecr_ref_num = txRefNum,
                    payment_method = "CREDIT_CARD",
                    product_id = productId
                )
            )

            val provider = PaymentProviderFactory.getPaymentProvider(this@MainActivity, hardwareVendor)
            var cancelled = false
            provider.startSale(chargeCents, txRefNum, object : com.goldsky.ssp.payment.hardware.IPaymentProvider.PaymentCallback {
                override fun onCardInfo(info: com.goldsky.ssp.payment.hardware.IPaymentProvider.CardInfo) {
                    pendingCardInfo = info
                }
                override fun onCancelled() { cancelled = true }
                override fun onSuccess(authCode: String, refNum: String, entryMode: String) {
                    startFinalizationSequence(chargeCents, startHex, refNum, dialog, txRefNum, entryMode = entryMode, pulseAmountCents = serviceCents, authCode = authCode)
                }
                override fun onFailure(errorMsg: String, isHardwareFault: Boolean) {
                    paymentInFlight = false
                    // Raw provider text ("Payment Error: cancelled by user
                    // (-139)") stays in the log; the customer gets plain words.
                    Log.w("MainActivity", "Card sale failed: $errorMsg (hardwareFault=$isHardwareFault)")
                    val reason = DeclineReason.classify(errorMsg, isHardwareFault)
                    giveCouponBack("card $reason")
                    runOnUiThread {
                        val msg = getString(
                            when (reason) {
                                DeclineReason.CANCELLED -> R.string.pay_result_cancelled
                                DeclineReason.UNAVAILABLE -> R.string.pay_result_unavailable
                                DeclineReason.DECLINED -> R.string.pay_result_declined
                            }
                        )
                        dialog.dismiss()
                        if (reason == DeclineReason.CANCELLED && auto) {
                            showPaymentDialog(priceInCents, startHex, productId, serviceCents, couponCode, notice = getString(R.string.pay_cancelled_notice))
                        } else if (reason == DeclineReason.CANCELLED) {
                            TtsManager.cancelRepeat()
                            resetAdTimer()
                        } else {
                            showPaymentDialog(priceInCents, startHex, productId, serviceCents, couponCode, notice = msg)
                        }
                    }
                    if (isHardwareFault) {
                        DiagnosticManager.reportError(deviceSn, "CARD_READER_FAULT", severity = "CRITICAL", trace = errorMsg)
                    }
                    CoroutineScope(Dispatchers.Main).launch {
                        val card = pendingCardInfo.also { pendingCardInfo = null }
                        TransactionRepository.recordFailedCardSale(this@MainActivity, txRefNum, card, cancelled)
                    }
                }
                override fun onProgress(message: String) {
                    runOnUiThread { 
                        // Update status msg if available
                        dialog.findViewById<TextView>(R.id.tv_status_msg)?.text = message
                    }
                }
            })
        }
    }

    private fun scanPaysWithMobileQr() = ConfigManager.getConfig()?.settings?.scan_pays_with == "MOBILE_QR"

    /**
     * Payment page "Scan Coupon / VIP Code" (2026-10-21, customer request): the package
     * is already chosen, the camera opens and the voice tells the customer to hold the
     * code up to it. A VIP code pays the whole price from the balance; a coupon makes it
     * free or leaves the rest for the card -- the same VIP / coupon steps as a home-screen
     * scan (peek first, consumed only when it pays). Anything that can't pay brings the
     * customer back to the payment page with the reason, so the card is one tap away.
     */
    private fun startCodePayment(priceInCents: Int, startHex: String, productId: String?, serviceCents: Int) {
        val back = { why: String -> showPaymentDialog(priceInCents, startHex, productId, serviceCents, notice = why) }
        TtsManager.speakRepeated(getString(R.string.tts_scan_code_prompt))
        val quiet = { TtsManager.stop() }

        runCodeScan(PAY_SCAN_TIMEOUT_MS, onFail = { end ->
            quiet()
            back(getString(if (end == ScanEnd.UNAVAILABLE) R.string.pay_scan_unavailable else R.string.pay_scan_timeout))
        }) { result ->
            quiet()
            val code = result.trim()
            Log.d("MainActivity", "Pay scan: len=${code.length} suffix=${code.takeLast(6)}")
            CoroutineScope(Dispatchers.Main).launch {
                // Same format routing as the home-screen scan: 6 characters = member code.
                if (Regex("^[A-Za-z0-9]{6}$").matches(code)) {
                    val uid = VipRepository.resolveCardUidByQrCode(code)
                    if (uid == null) { back(getString(R.string.toast_member_code_invalid)); return@launch }
                    // card == null: lookup failed (network) -- don't block, the deduct RPC
                    // re-validates server-side (same as startPreAuthenticatedVipFlow).
                    val card = VipRepository.getVipCard(uid)
                    when {
                        card != null && !card.is_active -> back(getString(R.string.pay_vip_inactive))
                        card != null && card.balance_cents < priceInCents ->
                            back(getString(R.string.pay_vip_short, vipCardNumber(card), formatCents(card.balance_cents), formatCents(priceInCents)))
                        else -> proceedVipPayment(priceInCents, startHex, uid, productId, serviceCents)
                    }
                    return@launch
                }
                when (val peek = CouponRepository.peekCoupon(code, deviceSn)) {
                    is CouponPeekResult.Success -> {
                        val forProduct = peek.applicableProductId
                        if (forProduct != null && forProduct != productId) {
                            val name = ConfigManager.getConfig()?.products?.forVertical(WASH_VERTICAL)?.filter { it.is_active }?.find { it.id == forProduct }?.name
                            back(getString(R.string.pay_coupon_other_package, name ?: "another wash"))
                            return@launch
                        }
                        val restCents = couponPrice(priceInCents, peek.type, peek.value)
                        if (restCents <= 0) {
                            // Free wash: the coupon is the payment -- consume it first.
                            redeemAndWashFree(code, peek.type, peek.value, forProduct, serviceCents, startHex, productId) {
                                back(getString(couponRejectionMessageRes(code)))
                            }
                        } else {
                            // Used right before the card is asked for, given back if the sale doesn't go through (useCouponBeforePaying).
                            startPaymentFlow(true, restCents, startHex, productId, serviceCents, couponCode = code,
                                cardGuide = getString(R.string.tts_coupon_pay_rest))
                        }
                    }
                    is CouponPeekResult.Rejected, CouponPeekResult.NetworkError -> back(getString(couponRejectionMessageRes(code)))
                }
            }
        }
    }

    /** docs/coupon_redemption_integration.md section 3.2 -- clamped at 0, never negative (no "change back"). */
    private fun couponPrice(priceInCents: Int, type: String, value: Int): Int = when (type) {
        "PERCENT_OFF" -> priceInCents - (priceInCents * value / 100)
        "FIXED_OFF" -> maxOf(0, priceInCents - value)
        "FREE_WASH" -> 0
        else -> priceInCents
    }

    private fun initQrPayment(priceInCents: Int, startHex: String, dialog: Dialog, productId: String? = null, serviceCents: Int = priceInCents, couponCode: String? = null) {
        val qrImageView = dialog.findViewById<ImageView>(R.id.img_pay_qr)
        val txId = "TX_" + System.currentTimeMillis()

        // Set for the whole create-session+poll window (up to ~2 minutes,
        // matching pollUntilPaid's own 60x2s budget below), not just around
        // the finalization sequence like card/VIP -- the customer completes
        // payment on their OWN phone, entirely outside our control, so there
        // is no earlier "safe to cancel" point: once a Checkout Session
        // exists, we can't tell from the kiosk side whether they're still
        // typing a card number or have already hit submit. Guards both the
        // Back button (btn_back_qr) and the 60s dialogTimer auto-dismiss --
        // without this, either could tear down the dialog (which cancels
        // pollingJob) while Stripe is mid-processing, leaving a paid session
        // the app never finds out about.
        paymentInFlight = true
        pollingJob = CoroutineScope(Dispatchers.Main).launch {
            if (!useCouponBeforePaying(couponCode, txId, dialog)) return@launch
            // create-qr-session (Edge Function) is the only thing that talks
            // to the payment gateway and is the only writer of this session
            // row -- status can only flip to PAID from the server side
            // (payment-webhook), never from the client itself faking success
            // after N poll ticks. code_url comes from the gateway, not a
            // client-fabricated placeholder.
            val codeUrl = QrPaymentRepository.createSession(txId, deviceSn, priceInCents)
            if (codeUrl == null) {
                paymentInFlight = false
                Toast.makeText(this@MainActivity, "Failed to start QR session, try again", Toast.LENGTH_LONG).show()
                dialog.dismiss()
                resetAdTimer()
                return@launch
            }
            val qrBitmap: Bitmap? = QrUtils.generateQrCode(codeUrl, 250, 250)
            if (qrBitmap == null) {
                // Session was created (money-side is fine) but the customer has
                // nothing to scan -- must not fall through to pollUntilPaid,
                // which would silently wait up to 2 minutes on a QR that was
                // never shown, with no error and no way for the customer to
                // recover on their own.
                Log.e("SSP_QR", "generateQrCode returned null for codeUrl (len=${codeUrl.length})")
                paymentInFlight = false
                Toast.makeText(this@MainActivity, "Failed to render QR code, try again", Toast.LENGTH_LONG).show()
                dialog.dismiss()
                resetAdTimer()
                return@launch
            }
            qrImageView.setImageBitmap(qrBitmap)
            val paid = QrPaymentRepository.pollUntilPaid(txId)
            if (paid) {
                // paymentInFlight is cleared by startFinalizationSequence itself once it's done.
                // qrTxId = txId so the DispenseJob threaded to DispenseEngine carries the
                // SAME id the payment-webhook used for this session (see qrTxId param doc
                // comment below) -- needed so EdgeNexusRemoteAdapter can find the matching
                // device_commands row. refNum stays "" as before (it gates the card
                // void/refund path on hardware failure, which doesn't apply to QR).
                startFinalizationSequence(priceInCents, startHex, "", dialog, pulseAmountCents = serviceCents, productId = productId, paymentMethod = "QR_CODE", qrTxId = txId)
            } else {
                // Polling gave up (customer never completed payment, or it's
                // still processing beyond our 2-minute budget) -- previously
                // this branch did nothing at all, leaving the dialog sitting
                // open forever with no way for the kiosk to recover on its own.
                paymentInFlight = false
                giveCouponBack("phone payment not completed")
                Toast.makeText(this@MainActivity, getString(R.string.toast_pay_timeout), Toast.LENGTH_LONG).show()
                dialog.dismiss()
                resetAdTimer()
            }
        }
    }

    /**
     * Sequence of confirmation stages after tap/scan success.
     * Records transaction to cloud and triggers hardware pulses.
     *
     * [pendingEcrRefNum] is set only for card payments: initCardPayment
     * already wrote a PENDING row before calling POSLink, so this flips it
     * to PAID instead of inserting a second row (ecr_ref_num is UNIQUE).
     * QR/VIP payments have no pre-write -- their money movement (webhook
     * PAID / deduct_vip_balance RPC) already happened server-side before
     * this function runs, so the first audit row is inserted here.
     */
    private fun startFinalizationSequence(
        amountCents: Int,
        startHex: String,
        refNum: String,
        dialog: Dialog?,
        pendingEcrRefNum: String? = null,
        // Defaults to amountCents (unchanged behavior for every existing
        // call site). Separate parameter for startFreeWashFlow, where the
        // amount charged (0, what gets recorded/audited) and the amount of
        // wash to actually dispense (the package's full price) diverge --
        // see that function's doc comment.
        pulseAmountCents: Int = amountCents,
        // Only used on the insert branch below (pendingEcrRefNum == null,
        // i.e. VIP/QR/free-wash) -- the card path already wrote both of
        // these on its own PENDING insert in initCardPayment, and the
        // PENDING->PAID transition here is an UPDATE that doesn't touch them.
        productId: String? = null,
        paymentMethod: String = "UNKNOWN",
        entryMode: String? = null,
        // VIP_CARD payments only: recorded on the transaction row so a card's spend can be traced.
        vipCardUid: String? = null,
        // Card payments only: the bank authorization code, written with PAID.
        authCode: String? = null,
        // Real tx_id from QrPaymentRepository.createSession/pollUntilPaid, set only
        // by the QR call site. Deliberately kept separate from refNum (rather than
        // passing it as refNum directly) because refNum.isEmpty() also gates the
        // card auto-void/refund branch below on hardware failure -- that branch
        // assumes refNum is a card ecr_ref_num a payment provider can void, which a
        // Stripe/QR tx_id is not. When set, this becomes ecrRefNum so DispenseJob.txRef
        // carries the payment-webhook's own tx_id, letting EdgeNexusRemoteAdapter
        // correlate the device_commands row the webhook inserted for this payment.
        qrTxId: String? = null
    ) {
        val layoutStatus = dialog?.findViewById<ConstraintLayout>(R.id.layout_status_overlay)
        val tvStatus = dialog?.findViewById<TextView>(R.id.tv_status_msg)
        val ivStatusIcon = dialog?.findViewById<ImageView>(R.id.iv_status_icon)
        val layoutWashStepper = dialog?.findViewById<ConstraintLayout>(R.id.layout_wash_stepper)
        val pbWashStages = dialog?.findViewById<ProgressBar>(R.id.pb_wash_stages)
        val tvStageLabel = dialog?.findViewById<TextView>(R.id.tv_stage_label)
        val stageLabels = resources.getStringArray(R.array.wash_stage_labels)
        val ecrRefNum = pendingEcrRefNum ?: qrTxId ?: (if (refNum.isEmpty()) "QR_${System.currentTimeMillis()}" else refNum)
        var washIconAnimator: ObjectAnimator? = null

        CoroutineScope(Dispatchers.Main).launch {
            layoutStatus?.visibility = View.VISIBLE
            // Animated picture for the three screens after payment (approved -> washing ->
            // done) in place of the water drop; the texts and the stage bar stay as they are.
            // Decoration only: if it can't be shown, keep the plain icon -- never let it stop
            // the wash a customer has just paid for.
            val scene = runCatching {
                layoutStatus?.washStatusScene(ivStatusIcon, this@MainActivity)?.apply {
                    phase = WashPhase.APPROVED; progress = 0f; view?.visibility = View.VISIBLE
                }
            }.onFailure {
                Log.e("SSP_WASH", "Wash status scene unavailable, plain icon instead", it)
                ivStatusIcon?.visibility = View.VISIBLE
            }.getOrNull()
            // Card payments (pendingEcrRefNum != null) go through PAYWizard,
            // which already shows and speaks its own "transaction successful"
            // confirmation before control returns here -- our own "Transaction
            // Approved" text+TTS on top of that is a redundant second
            // announcement. QR/VIP/free-wash have no other confirmation, so
            // they still get it.
            if (pendingEcrRefNum == null) {
                tvStatus?.text = getString(R.string.status_approved)
                TtsManager.speak(getString(R.string.status_approved))
            }

            // The whole approved->paid->dispensing wait is unattended (nothing
            // for the customer to tap), so the water-drop icon breathes for
            // the entire overlay lifetime, not just during hardware dispense --
            // otherwise the first two stages would look frozen.
            washIconAnimator = ivStatusIcon?.let { icon ->
                ObjectAnimator.ofPropertyValuesHolder(
                    icon,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.2f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.2f, 1f)
                ).apply {
                    duration = 900
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }

            // 1. Record transaction to Supabase (v2.0 Audit)
            if (pendingEcrRefNum != null) {
                val cardInfo = pendingCardInfo
                pendingCardInfo = null
                TransactionRepository.updatePaymentStatus(
                    this@MainActivity, pendingEcrRefNum, "PAID", entryMode,
                    paymentMethod = cardInfo?.let { CardTypeClassifier.paymentMethod(it.scheme, it.aid, it.brand) },
                    cardAid = cardInfo?.aid,
                    cardBin = cardInfo?.bin,
                    cardBrand = cardInfo?.brand,
                    authCode = authCode
                )
            } else {
                TransactionRepository.recordTransaction(
                    this@MainActivity,
                    TransactionRecord(
                        device_sn = deviceSn,
                        amount = amountCents,
                        payment_status = "PAID",
                        ecr_ref_num = ecrRefNum,
                        payment_method = paymentMethod,
                        product_id = productId,
                        entry_mode = entryMode,
                        vip_card_uid = vipCardUid
                    )
                )
            }

            // Same card-vs-other split as the "Approved" skip above: PAYWizard
            // already showed its own success screen, so these two waiting
            // stages ("Approved" .. "Paid") are redundant on top of it for
            // card payments -- go straight to "Activating Wash Equipment".
            // QR/VIP/free-wash keep the staged readout since they have
            // nothing else confirming payment to the customer.
            if (pendingEcrRefNum == null) {
                delay(1200)
                tvStatus?.text = getString(R.string.status_paid)
                delay(1000)
            }

            tvStatus?.text = getString(R.string.status_sending_command)
            scene?.phase = WashPhase.WASHING
            layoutWashStepper?.visibility = View.VISIBLE
            pbWashStages?.progress = 0
            tvStageLabel?.text = stageLabels.firstOrNull()

            // 2. Delegate to the protocol/ack-strategy
            val outcome = DispenseEngine.dispense(
                DispenseJob(pulseAmountCents, startHex, deviceSn, ecrRefNum),
                HardwareFactory.getSerialProvider(this@MainActivity, hardwareVendor),
                HardwareFactory.getGpioProvider(this@MainActivity, hardwareVendor)
            ) { unitsSent, totalUnits ->
                val fraction = if (totalUnits <= 0) 1f else unitsSent.toFloat() / totalUnits
                pbWashStages?.progress = (fraction * 100).toInt()
                scene?.progress = fraction
                val stageIdx = (fraction * stageLabels.size).toInt().coerceIn(0, stageLabels.size - 1)
                tvStageLabel?.text = stageLabels[stageIdx]
            }
            Log.i("SSP_HARDWARE", "Dispense outcome: $outcome")

            washIconAnimator?.cancel()
            layoutWashStepper?.visibility = View.GONE

            if (outcome !is DispenseOutcome.Failed) {
                activeCouponRedemption = null // the wash started: the coupon stays used
                if (scene != null) {
                    scene.progress = 1f
                    scene.phase = WashPhase.DONE
                } else {
                    ivStatusIcon?.setImageResource(R.drawable.ic_check_circle)
                    popIcon(ivStatusIcon)
                }
                // 3. Update cloud record with hardware success
                // (older boards with no ACK) gets its own status rather than being
                // folded into ACK_RECEIVED, so an audit query can tell "we know it
                // ran" from "we only know we sent it".
                val partial = outcome is DispenseOutcome.DeliveredUnconfirmed &&
                    outcome.detail?.startsWith(com.goldsky.ssp.dispense.adapter.DigitIoAdapter.PARTIAL_PREFIX) == true
                // PARTIAL_DISPENSE is its own status so CMP can ask for
                // compensation on exactly these, not on every no-ACK board.
                val hwStatus = when {
                    outcome is DispenseOutcome.Confirmed -> "ACK_RECEIVED"
                    partial -> "PARTIAL_DISPENSE"
                    else -> "COMMAND_SENT_UNCONFIRMED"
                }
                TransactionRepository.updateHardwareStatus(this@MainActivity, ecrRefNum, hwStatus)
                if (outcome is DispenseOutcome.DeliveredUnconfirmed) {
                    // Some pulses refused by the hardware: the customer got a
                    // shortened wash for the full price -- someone must look.
                    DiagnosticManager.reportError(
                        deviceSn,
                        if (partial) "HARDWARE_PARTIAL_DISPENSE" else "HARDWARE_ACK_UNAVAILABLE",
                        severity = if (partial) "CRITICAL" else "INFO",
                        trace = outcome.detail
                    )
                }

                // Receipt printing is cloud-configurable (KioskSettings.print_receipt_enabled) --
                // never blocks or fails the payment flow either way.
                if (ConfigManager.getConfig()?.settings?.print_receipt_enabled == true) {
                    withContext(Dispatchers.IO) {
                        ReceiptPrinterManager.printReceipt(
                            this@MainActivity,
                            ReceiptPrinterManager.ReceiptData(
                                amountCents = amountCents,
                                refNum = ecrRefNum,
                                deviceSn = deviceSn
                            )
                        )
                    }
                }

                tvStatus?.text = getString(R.string.status_enjoy_wash)
                TtsManager.speak(getString(R.string.toast_payment_success_enjoy))

                paymentInFlight = false
                delay(5000)
                dialog?.dismiss()
                onPaymentSuccess()
            } else {
                layoutStatus?.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.alert_red_bg))
                // A failure keeps the plain red error icon (no animated car).
                scene?.view?.visibility = View.GONE
                ivStatusIcon?.visibility = View.VISIBLE
                ivStatusIcon?.setImageResource(R.drawable.ic_error_circle)
                popIcon(ivStatusIcon)
                // Say what is actually happening: the reversal hasn't run yet
                // (this used to announce "Refund fully processed" right here).
                val autoReverse = refNum.isNotEmpty() && com.goldsky.ssp.payment.RefundPolicy.AUTO_REVERSAL
                tvStatus?.text = getString(if (autoReverse) R.string.status_error_reversing else R.string.status_error_contact)
                TtsManager.speakRepeated(getString(if (autoReverse) R.string.tts_error_reversing else R.string.status_error_contact))

                // Industrial Audit: Report hardware failure and trigger VOID
                // (falling back to REFUND automatically if VOID is declined,
                // e.g. because the batch already settled). Only DispenseOutcome.Failed
                // reaches this branch -- DeliveredUnconfirmed is handled above and
                // deliberately does NOT auto-void (see DispenseOutcome's doc comment).
                val failReason = (outcome as? DispenseOutcome.Failed)?.reason ?: "unknown"
                giveCouponBack("wash did not start ($failReason)")
                DiagnosticManager.reportError(deviceSn, "HARDWARE_PULSE_FAIL", severity = "CRITICAL", trace = failReason)
                TransactionRepository.updateHardwareStatus(this@MainActivity, ecrRefNum, "HARDWARE_ERROR")
                if (refNum.isNotEmpty() && !autoReverse) {
                    // Automatic reversal is off: stays PAID + HARDWARE_ERROR (CMP lists it
                    // under compensation); a person refunds or compensates.
                    com.goldsky.ssp.payment.RefundPolicy.reportManualRefund(deviceSn, ecrRefNum, amountCents, "wash did not start ($failReason)")
                }

                if (autoReverse) {
                    val provider = PaymentProviderFactory.getPaymentProvider(this@MainActivity, hardwareVendor)
                    // Wait for the real outcome before telling the customer. A
                    // VOID answers in about a second; the REFUND fallback may
                    // put PAYWizard's card screen up, hence the long ceiling.
                    val result = withTimeoutOrNull(REVERSAL_WAIT_MS) {
                        suspendCancellableCoroutine<Pair<Boolean, String>> { cont ->
                            provider.voidOrRefund(refNum, amountCents) { success, method ->
                                CoroutineScope(Dispatchers.Main).launch {
                                    if (success) {
                                        TransactionRepository.updatePaymentStatus(
                                            this@MainActivity, ecrRefNum, if (method == "REFUND") "REFUNDED" else "VOIDED"
                                        )
                                    } else {
                                        // Neither VOID nor REFUND went through -- money was
                                        // captured but no automatic reversal succeeded.
                                        DiagnosticManager.reportError(deviceSn, "VOID_AND_REFUND_FAILED", severity = "CRITICAL")
                                    }
                                }
                                if (cont.isActive) cont.resumeWith(Result.success(success to method))
                            }
                        }
                    }
                    val reversedText = when {
                        result?.first == true && result.second == "REFUND" -> getString(R.string.status_error_refunded)
                        result?.first == true -> getString(R.string.status_error_reversed)
                        else -> getString(R.string.status_error_contact)
                    }
                    if (result == null) Log.w("SSP_HARDWARE", "Reversal still pending after ${REVERSAL_WAIT_MS}ms for $ecrRefNum")
                    tvStatus?.text = reversedText
                    TtsManager.speakRepeated(reversedText)
                }
                paymentInFlight = false
                delay(8000)
                TtsManager.cancelRepeat()
                dialog?.dismiss()
                resetAdTimer()
            }
        }
    }

    /** Scale-up-from-zero reveal with overshoot, used for the terminal check/error icon. */
    /**
     * Technician: plays the three after-payment screens in the real payment window --
     * approved, washing (the stage bar filling as pulses would), done. Nothing is charged,
     * recorded or sent to the hardware.
     */
    /** Technician CLOSE BATCH, after the confirmation. */
    private fun closeBatchNow(btn: Button) {
        btn.isEnabled = false
        btn.text = "SETTLING..."
        // Same SettlementManager path as the 03:30 daily job and Timer's
        // "settle now": shared lock (no double settle), batch totals in the
        // BATCH_CLOSE record, alert on failure. This button used to call
        // closeBatch directly and record an empty MANUAL_BATCH_CLOSE.
        CoroutineScope(Dispatchers.Main).launch {
            val o = SettlementManager.settle(this@MainActivity, "MANUAL")
            btn.isEnabled = true
            btn.text = "CLOSE BATCH"
            val msg = if (o.ok) "Batch closed" + (o.totals?.let { ": ${it.summary()}" } ?: "") else "Batch failed: ${o.message}"
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun previewSuccessScreens() {
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_payment)
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
        val layoutStatus = dialog.findViewById<ConstraintLayout>(R.id.layout_status_overlay)
        val tvStatus = dialog.findViewById<TextView>(R.id.tv_status_msg)
        val stepper = dialog.findViewById<ConstraintLayout>(R.id.layout_wash_stepper)
        val bar = dialog.findViewById<ProgressBar>(R.id.pb_wash_stages)
        val stage = dialog.findViewById<TextView>(R.id.tv_stage_label)
        val labels = resources.getStringArray(R.array.wash_stage_labels)
        val scene = layoutStatus?.washStatusScene(dialog.findViewById(R.id.iv_status_icon), this) ?: return
        CoroutineScope(Dispatchers.Main).launch {
            layoutStatus.visibility = View.VISIBLE
            tvStatus?.text = getString(R.string.status_approved)
            delay(2200)
            tvStatus?.text = getString(R.string.status_sending_command)
            scene.phase = WashPhase.WASHING
            stepper?.visibility = View.VISIBLE
            for (i in 0..40) {
                val f = i / 40f
                scene.progress = f
                bar?.progress = (f * 100).toInt()
                stage?.text = labels[(f * labels.size).toInt().coerceIn(0, labels.size - 1)]
                delay(120)
            }
            stepper?.visibility = View.GONE
            scene.phase = WashPhase.DONE
            tvStatus?.text = getString(R.string.status_enjoy_wash)
            delay(6000)
            dialog.dismiss()
        }
    }

    private fun popIcon(view: ImageView?) {
        view ?: return
        view.scaleX = 0f
        view.scaleY = 0f
        view.animate().scaleX(1f).scaleY(1f).setDuration(400).setInterpolator(OvershootInterpolator()).start()
    }

    private fun onPaymentSuccess() {
        runOnUiThread {
            paymentDialog = null
            layoutPackageSelection.visibility = View.VISIBLE
            isWorking = false
            resetAdTimer()
        }
    }

    override fun onDestroy() {
        stopWatchdog()
        RemoteCommandManager.stopListening()
        ShadowManager.stopSync()
        super.onDestroy()
        paymentDialog?.dismiss()
        pollingJob?.cancel()
        scanFeedbackHideRunnable?.let { scanFeedbackHandler.removeCallbacks(it) }
        scanTimeoutRunnable?.let { scanTimeoutHandler.removeCallbacks(it) }

        HardwareFactory.getHardwareProvider(hardwareVendor).release()
    }

    /**
     * Dialog with the system bars hidden that Back can't close: every one has its own button
     * or closes by itself. Back used to dismiss even the payment dialog while a sale was in flight.
     */
    private fun kioskDialog() = Dialog(this, R.style.Theme_SSP_Fullscreen).apply {
        setCancelable(false)
        com.goldsky.ssp.ui.KioskLock.fullScreen(window)
    }

    // --- Technician & Maintenance Mode Logic ---

    /**
     * Global crash handler to ensure the app restarts immediately in case of failure.
     * Vital for unattended Kiosk environments.
     */
    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            Log.e("SSP_CRASH", "System crash detected, restarting...", throwable)
            try {
                val stackTrace = throwable.stackTraceToString()
                val job = DiagnosticManager.reportError(deviceSn, "APP_CRASH", severity = "CRITICAL", trace = stackTrace)
                // reportError is otherwise fire-and-forget; block briefly (bounded)
                // so the report has a real chance to reach the network before
                // System.exit() below kills the process mid-flight.
                runBlocking { withTimeoutOrNull(2000) { job.join() } }
            } catch (e: Exception) {
                Log.e("SSP_CRASH", "Failed to report crash telemetry: ${e.message}")
            }
            val intent = Intent(this, MainActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(intent)
            System.exit(1)
        }
    }

    /**
     * Checks hardware connectivity and network status to update the health indicator.
     */
    private fun performHealthCheck() {
        val indicator = findViewById<View>(R.id.view_health_indicator) ?: return
        val isSerialOk = HardwareFactory.getSerialProvider(this, hardwareVendor).isOpened()
        val isDbOk = ConfigManager.isDatabaseOnline()
        val isLocked = DeviceAccessManager.isLocked()
        val isKeyOk = KeyHealthMonitor.isPaymentAllowed()
        // Previously this light only reflected serial/DB/key health -- a card
        // reader silently going offline (unplugged NEO2, USB fault) left the
        // indicator green with no signal that card payments were dead until
        // a customer actually tried and it failed. isOperational() is cheap
        // (no I/O, just a connection-state check), safe to call every
        // performHealthCheck() tick.
        val isReaderOk =
            com.goldsky.ssp.payment.hardware.HardwareFactory.getHardwareProvider(hardwareVendor).isOperational()

        // Black: admin/remote locked. Red: hardware/DB/key fault. Green: operational.
        // Uses the app's own palette (not raw Color.RED/GREEN/YELLOW primaries)
        // so this status dot doesn't clash with everything else on screen.
        when {
            isLocked -> indicator.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_dark))
            !isSerialOk || !isDbOk || !isKeyOk || !isReaderOk -> indicator.setBackgroundColor(ContextCompat.getColor(this, R.color.coral_red))
            else -> indicator.setBackgroundColor(ContextCompat.getColor(this, R.color.emerald_green))
        }
    }

    /**
     * Technician menu: the four corners in order within 5 s, or the bottom corners
     * bottom-left, bottom-right, bottom-left, bottom-right (the VIP banner leaves them free),
     * on Home only, then the PIN (com.goldsky.ssp.ui.CornerSequence). Only watches touches --
     * they still reach the screen. Dialogs have their own window, so taps on them never count.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            val home = !isWorking && !paymentInFlight && layoutPackageSelection.visibility == View.VISIBLE
            val root = window.decorView
            if (!home) { techEntry.reset(); techEntryBottom.reset() }
            else {
                val now = android.os.SystemClock.elapsedRealtime()
                val four = techEntry.onDown(ev.rawX, ev.rawY, root.width, root.height, now)
                val bottom = techEntryBottom.onDown(ev.rawX, ev.rawY, root.width, root.height, now)
                if (four || bottom) { techEntry.reset(); techEntryBottom.reset(); showTechPinDialog() }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showTechPinDialog() {
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_tech_login)
        
        val etPin = dialog.findViewById<android.widget.EditText>(R.id.et_tech_pin)
        
        dialog.findViewById<View>(R.id.btn_tech_confirm).setOnClickListener {
            val pin = etPin.text.toString().trim()
            // The store's PIN from Cael (settings.maintenance_pin); one shorter than
            // 6 digits (the old 1234 default included) opens nothing.
            val expectedPin = ConfigManager.getConfig()?.settings?.maintenance_pin
            if (com.goldsky.ssp.ui.TechPin.accepts(pin, expectedPin)) {
                dialog.dismiss()
                openTechTools()
            } else {
                val msg = if (com.goldsky.ssp.ui.TechPin.isValid(expectedPin)) "Wrong PIN"
                    else "No 6-8 digit technician PIN set for this store -- set it in Cael"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                etPin.setText("")
            }
        }
        
        dialog.findViewById<View>(R.id.btn_tech_cancel).setOnClickListener {
            dialog.dismiss()
        }
        
        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
    }

    /**
     * Specialized Maintenance Dashboard for technicians.
     */
    private fun openTechTools() {
        val dialog = kioskDialog()
        dialog.setContentView(R.layout.dialog_maintenance_v2)
        
        val hardware = HardwareFactory.getHardwareProvider(hardwareVendor)

        // 1. Header & Exit
        dialog.findViewById<View>(R.id.btn_close_dash).setOnClickListener { dialog.dismiss() }
        val tvHeaderSn = dialog.findViewById<TextView>(R.id.tv_header_sn)

        // 2. Status Indicators & Telemetry
        val tvNet = dialog.findViewById<TextView>(R.id.tv_net_val)
        val dotNet = dialog.findViewById<View>(R.id.dot_net_status)
        val tvDb = dialog.findViewById<TextView>(R.id.tv_db_val)
        val dotDb = dialog.findViewById<View>(R.id.dot_db_status)
        val tvSerial = dialog.findViewById<TextView>(R.id.tv_serial_val)
        val dotSerial = dialog.findViewById<View>(R.id.dot_serial_status)
        val tvId = dialog.findViewById<TextView>(R.id.tv_id_val)
        val tvSecurity = dialog.findViewById<TextView>(R.id.tv_security_val)
        val dotSecurity = dialog.findViewById<View>(R.id.dot_security_status)
        val tvFw = dialog.findViewById<TextView>(R.id.tv_fw_val)
        val tvHals = dialog.findViewById<TextView>(R.id.tv_uptime_val)
        
        val sn = hardware.getSerialNumber(this)
        val fw = hardware.getFirmwareVersion()
        tvId.text = "SN: $sn"
        tvHeaderSn.text = "SN: $sn"
        tvFw.text = "FIRMWARE: $fw"
        tvHals.text = "HAL STATUS: ${if (hardware.isOperational()) "OPERATIONAL" else "FAULT"}"

        // Initial health sweep
        val updateHealthUI = {
            val isOnline = isNetworkAvailable(this)
            tvNet.text = if (isOnline) "ONLINE" else "OFFLINE"
            dotNet.backgroundTintList = android.content.res.ColorStateList.valueOf(if (isOnline) getColor(R.color.tech_neon_green) else getColor(R.color.alert_red_bg))

            val dbOk = ConfigManager.isDatabaseOnline()
            tvDb.text = if (dbOk) "SYNCED" else "DISCONN"
            dotDb.backgroundTintList = android.content.res.ColorStateList.valueOf(if (dbOk) getColor(R.color.tech_neon_green) else getColor(R.color.tech_pill_bg))

            val serialOk = HardwareFactory.getSerialProvider(this, hardwareVendor).isOpened()
            tvSerial.text = if (serialOk) "ACTIVE" else "STANDBY"
            dotSerial.backgroundTintList = android.content.res.ColorStateList.valueOf(if (serialOk) getColor(R.color.tech_cyan) else getColor(R.color.tech_pill_bg))
            
            val tampered = hardware.getTamperStatus()
            tvSecurity.text = if (tampered) "TAMPERED" else "SECURE"
            tvSecurity.setTextColor(if (tampered) getColor(R.color.tech_tamper_red) else getColor(R.color.text_light))
            dotSecurity.backgroundTintList = android.content.res.ColorStateList.valueOf(if (tampered) getColor(R.color.tech_tamper_red) else getColor(R.color.tech_neon_green))
        }
        updateHealthUI()

        // 3. Command Grid
        // Was sendTestCmd() (Console-serial hex frames) unconditionally for
        // all three buttons -- on Q3mini/IM30 UPT that's a completely
        // different physical circuit from the Digit IO Pulse line (PIN1)
        // DigitIoAdapter actually dispenses on (see the 2026-09-22 Relay/Pulse
        // circuit fix), so on real UPT wash hardware these buttons tested
        // wiring nothing downstream was listening to. sendTestPulses() below
        // routes through whichever circuit DispenseEngine.dispense() itself
        // would pick, so this tool can't drift out of sync with the real
        // dispense path again.
        dialog.findViewById<Button>(R.id.btn_op_relay_4).setOnClickListener {
            applyClickFeedback(it)
            sendTestPulses(4)
        }
        dialog.findViewById<Button>(R.id.btn_op_relay_8).setOnClickListener {
            applyClickFeedback(it)
            sendTestPulses(8)
        }
        dialog.findViewById<Button>(R.id.btn_op_stop).setOnClickListener {
            applyClickFeedback(it)
            if (isUptDigitIoMachine()) {
                // No persistent ON state to stop on the Pulse circuit --
                // triggerLogicPulse is a single self-timed native call, not a
                // held-open relay (see DigitIoAdapter's exception-path comment).
                Toast.makeText(this, "N/A on Digit IO Pulse circuit: each test pulse is a single self-timed call, nothing stays ON to stop", Toast.LENGTH_LONG).show()
            } else {
                sendTestCmd("AA 00 00 55")
            }
        }

        // 4. Peripherals
        dialog.findViewById<Button>(R.id.btn_op_scan).setOnClickListener {
            applyClickFeedback(it)
            initCouponScan()
            dialog.dismiss()
        }

        dialog.findViewById<Button>(R.id.btn_op_nfc).setOnClickListener {
            applyClickFeedback(it)
            Toast.makeText(this, "NFC Probing...", Toast.LENGTH_SHORT).show()
            PaymentProviderFactory.getPaymentProvider(this, hardwareVendor).startCardDetection(0, object : com.goldsky.ssp.payment.hardware.IPaymentProvider.PaymentCallback {
                override fun onSuccess(authCode: String, refNum: String, entryMode: String) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "NFC OK: $entryMode ($refNum)", Toast.LENGTH_LONG).show() }
                }
                override fun onFailure(errorMsg: String, isHardwareFault: Boolean) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "NFC ERR: $errorMsg", Toast.LENGTH_SHORT).show() }
                }
                override fun onProgress(message: String) {}
            })
        }

        dialog.findViewById<Button>(R.id.btn_op_sync).setOnClickListener {
            applyClickFeedback(it)
            CoroutineScope(Dispatchers.Main).launch {
                it.isEnabled = false
                (it as Button).text = "SYNCING..."

                KeyHealthMonitor.reset()
                val identity = DeviceRepository.syncDeviceIdentity(deviceSn)
                // Was DeviceAccessManager.setRemoteLock(false) unconditionally,
                // called BEFORE the sync even ran -- that silently cleared any
                // remote lock (fraud hold, admin maintenance lock, non-payment)
                // the instant someone got past the technician PIN, with no
                // server round-trip and no check of why it was set. remoteLocked
                // is a persisted command-channel flag (see DeviceAccessManager's
                // class doc) meant to be cleared only by a real UNLOCK command
                // from RemoteCommandManager, not by a generic sync button --
                // left untouched here. The one thing a sync legitimately
                // refreshes is devices.is_active, same pattern this file
                // already uses elsewhere (see the RemoteCommandManager wiring).
                DeviceAccessManager.applyActiveState(identity?.is_active)
                val config = ConfigManager.loadConfig(this@MainActivity, identity?.org_id)
                refreshProductsUI(config.products.forVertical(WASH_VERTICAL).filter { it.is_active }.forButtons(5))
                DiagnosticManager.recordMaintenance(deviceSn, "DASH_FORCE_SYNC")

                updateHealthUI()
                it.isEnabled = true
                it.text = "SYNC"
                Toast.makeText(this@MainActivity, "Cloud Sync OK", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.findViewById<Button>(R.id.btn_op_logs).setOnClickListener {
            applyClickFeedback(it)
            val btn = it as Button
            btn.isEnabled = false
            btn.text = "UPLOADING..."
            CoroutineScope(Dispatchers.Main).launch {
                val result = DiagnosticManager.uploadLogs(deviceSn)
                btn.isEnabled = true
                btn.text = "EXPORT LOGS"
                // Was a bare success/fail Toast that couldn't distinguish
                // "actually uploaded something useful" from "technically
                // succeeded but the log was suspiciously empty" -- on this
                // app's targetSdk (34, Android 12+ consent-dialog territory)
                // the latter is the real observed failure mode, and telling a
                // technician "Logs Uploaded" for empty content is worse than
                // telling them nothing.
                val message = when (result) {
                    is com.goldsky.ssp.payment.LogUploadResult.Success ->
                        "Logs Uploaded (${result.lineCount} lines)"
                    is com.goldsky.ssp.payment.LogUploadResult.Empty ->
                        "Log capture empty -- on this device's screen, approve the system \"Allow log access\" prompt, then retry"
                    is com.goldsky.ssp.payment.LogUploadResult.Failed ->
                        "Upload Failed: ${result.reason}"
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }

        // Small real test: arm the next card sale at a small amount (full
        // customer flow, full wash). Tap cycles OFF -> $0.10 -> $0.50 -> $1.00 -> OFF.
        dialog.findViewById<Button>(R.id.btn_op_preview_success)?.apply {
            visibility = View.VISIBLE
            setOnClickListener {
                applyClickFeedback(it)
                dialog.dismiss()
                previewSuccessScreens()
            }
        }
        dialog.findViewById<Button>(R.id.btn_op_payment_test)?.let { btn ->
            // Only on a UAT terminal (devices.payment_test_enabled): elsewhere its cases are
            // real charges and the page only says "disabled" -- and it was taken for the
            // $0.10 TEST SALE on 255 (2026-11-04).
            btn.visibility = View.GONE
            CoroutineScope(Dispatchers.Main).launch {
                if (com.goldsky.ssp.payment.PaymentTestSuite.isEnabled(deviceSn)) btn.visibility = View.VISIBLE
            }
            btn.setOnClickListener {
                applyClickFeedback(it)
                dialog.dismiss()
                startActivity(android.content.Intent(this, com.goldsky.ssp.ui.PaymentTestActivity::class.java))
            }
        }
        com.goldsky.ssp.payment.AppSwitcher.other(this)?.let { (pkg, name) ->
            dialog.findViewById<Button>(R.id.btn_op_switch_app)?.apply {
                visibility = View.VISIBLE
                text = "SWITCH TO\n${name.uppercase()}"
                setOnClickListener {
                    applyClickFeedback(it)
                    dialog.dismiss()
                    com.goldsky.ssp.payment.AppSwitcher.switchTo(this@MainActivity, pkg)
                }
            }
        }
        dialog.findViewById<Button>(R.id.btn_op_test_sale)?.let { btn ->
            fun label() { btn.text = TestSale.peek()?.let { "TEST SALE ${TestSale.format(it)} ARMED" } ?: "TEST SALE: OFF" }
            label()
            btn.setOnClickListener {
                applyClickFeedback(it)
                val amounts = TestSale.AMOUNTS
                val next = when (val cur = TestSale.peek()) {
                    null -> amounts.first()
                    amounts.last() -> null
                    else -> amounts[amounts.indexOf(cur) + 1]
                }
                if (next == null) TestSale.disarm() else TestSale.arm(next)
                label()
                if (next != null) Toast.makeText(this, "Next card sale charges ${TestSale.format(next)} and runs the full package", Toast.LENGTH_LONG).show()
            }
        }

        dialog.findViewById<Button>(R.id.btn_op_network)?.setOnClickListener {
            applyClickFeedback(it)
            startActivity(android.content.Intent(this@MainActivity, com.goldsky.ssp.ui.SystemCheckActivity::class.java))
        }

        dialog.findViewById<Button>(R.id.btn_op_batch).setOnClickListener { v ->
            applyClickFeedback(v)
            // Closing the batch sends the day's sales to the bank at once and can't be
            // undone; the button sits beside PREVIEW SUCCESS in a panel that can scroll
            // under a finger (closed by mistake twice on 255, 2026-10-14). Ask first.
            android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("Close batch now?")
                .setMessage("Sends all card sales since the last close to the bank for settlement. This can't be undone. (It also runs automatically every night at 03:30.)")
                .setNegativeButton("CANCEL", null)
                .setPositiveButton("CLOSE BATCH") { _, _ -> closeBatchNow(v as Button) }
                .show()
        }

        dialog.findViewById<Button>(R.id.btn_op_check).setOnClickListener {
            applyClickFeedback(it)
            CoroutineScope(Dispatchers.Main).launch {
                it.isEnabled = false
                val btn = it as Button
                val originalText = btn.text

                // Was pure theater until 2026-09-23: looped through these six
                // step names with a fixed delay() and then unconditionally
                // wrote "ALL SYSTEMS NOMINAL" regardless of updateHealthUI()'s
                // actual result -- a technician relying on this to clear a
                // truly faulty unit (network down, DB unreachable, tamper
                // triggered) would have been told everything was fine. Each
                // step below now runs a real check and the final verdict is
                // derived from what they actually found.
                val failures = mutableListOf<String>()

                btn.text = "CHECKING: NET..."
                delay(400)
                if (!isNetworkAvailable(this@MainActivity)) failures += "NET"

                btn.text = "CHECKING: DB..."
                delay(400)
                if (!ConfigManager.isDatabaseOnline()) failures += "DB"

                btn.text = "CHECKING: SERIAL..."
                delay(400)
                if (!HardwareFactory.getSerialProvider(this@MainActivity, hardwareVendor).isOpened()) {
                    failures += "SERIAL"
                }

                btn.text = "CHECKING: READER..."
                delay(400)
                if (!hardware.isOperational()) failures += "READER"

                // PRINTER: init() + hasPaper() only -- a real hardware
                // round-trip, but no paper burned on every diagnostic run
                // (startPrint() is deliberately not called here).
                btn.text = "CHECKING: PRINTER..."
                delay(400)
                val printer = HardwareFactory.getPrinterProvider(this@MainActivity, hardwareVendor)
                if (!printer.init() || !printer.hasPaper()) failures += "PRINTER"

                // VOICE: a real, audible utterance -- the technician is
                // standing at the unit pressing this button, so unlike an
                // unattended background check, actually speaking is the
                // most honest self-test (silence = fail is obvious to them).
                btn.text = "CHECKING: VOICE..."
                TtsManager.speak("Diagnostic check complete")
                if (!TtsManager.isReady()) failures += "VOICE"
                delay(400)

                updateHealthUI()

                if (failures.isEmpty()) {
                    btn.text = "DIAGNOSTIC COMPLETE - ALL SYSTEMS NOMINAL"
                    btn.setBackgroundColor(getColor(R.color.tech_neon_green))
                    btn.setTextColor(getColor(R.color.tech_deep_bg))
                } else {
                    btn.text = "FAULT: ${failures.joinToString(", ")}"
                    btn.setBackgroundColor(getColor(R.color.tech_tamper_red))
                    btn.setTextColor(getColor(R.color.text_light))
                    DiagnosticManager.recordMaintenance(deviceSn, "DIAGNOSTIC_FAULT")
                }

                delay(3000)
                btn.text = originalText
                btn.setBackgroundColor(getColor(R.color.tech_pill_bg))
                btn.setTextColor(getColor(R.color.tech_cyan))
                it.isEnabled = true
            }
        }

        dialog.setOnShowListener { applyKioskWindowFlags() }
        dialog.show()
    }

    // --- Watchdog & Resilience Logic ---

    /** True after [OFFLINE_AFTER_MS] with no network; new sales wait (watchNetwork). */
    @Volatile private var offline = false

    /**
     * No network for [OFFLINE_AFTER_MS]: Home is covered by "Network problem / Temporarily out
     * of service" and takes no new sale (254 / Timer, 2026-12-03: 4G lost after the nightly reboot,
     * customers' cards declined). Only over Home: a wash or a payment in progress is never covered.
     * Back as soon as there is a network again; then the outage is reported (it couldn't be while
     * offline). Only sees "no network at all", not a network without internet.
     */
    private fun watchNetwork() {
        val root = findViewById<ConstraintLayout>(R.id.main_root) ?: return
        val overlay = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(ContextCompat.getColor(context, R.color.bg_dark), 240))
            // Eats the taps meant for the packages; the technician corners still work
            // (dispatchTouchEvent sees every touch first).
            isClickable = true
            visibility = View.GONE
            translationZ = 1000f
            addView(TextView(context).apply {
                text = getString(R.string.offline_title)
                setTextColor(ContextCompat.getColor(context, R.color.coral_red))
                textSize = 44f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = getString(R.string.offline_sub)
                setTextColor(ContextCompat.getColor(context, R.color.text_light))
                textSize = 32f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
            })
        }
        root.addView(overlay, ConstraintLayout.LayoutParams(0, 0).apply {
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
        })
        lifecycleScope.launch {
            var downSince = -1L
            while (isActive) {
                val up = runCatching { isNetworkAvailable(this@MainActivity) }.getOrDefault(true)
                val now = SystemClock.elapsedRealtime()
                if (up) {
                    if (offline) {
                        val secs = (now - downSince) / 1000
                        Log.w("SSP_NET", "Network back after ${secs}s: sales resumed")
                        offline = false
                        com.goldsky.ssp.payment.DiagnosticManager.reportError(deviceSn, "NETWORK_OFFLINE", severity = "WARNING",
                            trace = "Aegis Wash: no network for ${secs}s; new sales were paused (Network problem on screen)")
                    }
                    downSince = -1L
                } else {
                    if (downSince < 0) downSince = now
                    if (!offline && now - downSince >= OFFLINE_AFTER_MS) {
                        Log.w("SSP_NET", "No network for ${OFFLINE_AFTER_MS / 1000}s: sales paused")
                        offline = true
                    }
                }
                val show = offline && layoutPackageSelection.visibility == View.VISIBLE
                overlay.visibility = if (show) View.VISIBLE else View.GONE
                delay(NETWORK_POLL_MS)
            }
        }
    }

    /**
     * Starts the hardware watchdog feeding loop.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                Log.i("SSP_WATCHDOG", "Hardware Watchdog Loop Started")
                val hardware = HardwareFactory.getHardwareProvider(hardwareVendor)
                
                while (isActive) {
                    // Feed the dog every 15 seconds. 
                    hardware.feedWatchdog()
                    Log.v("SSP_WATCHDOG", "Watchdog FED")
                    delay(15000)
                }
            } catch (e: Exception) {
                Log.e("SSP_WATCHDOG", "Watchdog error: ${e.message}")
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        Log.i("SSP_WATCHDOG", "Hardware Watchdog CLOSED")
    }

    private fun sendTestCmd(hex: String) {
        val sent = HardwareFactory.getSerialProvider(this, hardwareVendor).sendHexString(hex)
        Toast.makeText(this, if (sent) "Sent: $hex" else "Send FAILED", Toast.LENGTH_SHORT).show()
    }

    /**
     * True for exactly the hardware DispenseEngine.dispense() routes onto
     * DigitIoAdapter/the Digit IO Pulse circuit for -- kept as a literal copy
     * of that method's own check (Q3mini/IM30 UPT models) rather than a
     * shared constant, since DispenseEngine lives in core/data and has no
     * Context/Activity dependency to share one from; if that selection logic
     * ever changes, this must change with it.
     */
    private fun isUptDigitIoMachine(): Boolean {
        val modelStr = DeviceAdapter.getModel().toString()
        return modelStr.contains("Q3MINI") || modelStr.contains("IM30")
    }

    /**
     * Fires [count] real test pulses on whichever circuit is actually live
     * for this hardware -- Digit IO's Pulse circuit (PIN1, native
     * triggerLogicPulse, same constants DigitIoAdapter's real dispense uses)
     * on Q3mini/IM30 UPT, or the legacy Console-serial hex path
     * (sendTestCmd) on older relay-board hardware where that's still the
     * real dispense path. Added 2026-09-23 to replace unconditional
     * sendTestCmd() calls that tested dead wiring on UPT hardware once wash
     * dispense moved to Digit IO (see docs/wizarpos_upt_integration_spec.md
     * §1.1).
     */
    private fun sendTestPulses(count: Int) {
        if (!isUptDigitIoMachine()) {
            sendTestCmd(if (count >= 8) "AA 01 08 55" else "AA 01 04 55")
            return
        }
        CoroutineScope(Dispatchers.Main).launch {
            val gpio = HardwareFactory.getGpioProvider(this@MainActivity, hardwareVendor)
            var okCount = 0
            repeat(count) {
                if (gpio.triggerLogicPulse(
                        com.goldsky.ssp.dispense.adapter.DigitIoAdapter.PULSE_PORT,
                        com.goldsky.ssp.dispense.adapter.DigitIoAdapter.PULSE_VOLTAGE,
                        com.goldsky.ssp.dispense.adapter.DigitIoAdapter.PULSE_WIDTH_MS,
                        com.goldsky.ssp.dispense.adapter.DigitIoAdapter.PULSE_INTERVAL_MS
                    )
                ) {
                    okCount++
                }
            }
            Toast.makeText(this@MainActivity, "Pulse test: $okCount/$count sent on PIN1", Toast.LENGTH_SHORT).show()
            DiagnosticManager.recordMaintenance(deviceSn, "DASH_RELAY_TEST")
        }
    }

    // --- UI Refinement Animations ---

    private fun startLaserAnimation() {
        val laserLine = findViewById<View>(R.id.view_laser_line) ?: return
        laserAnimator = ObjectAnimator.ofFloat(laserLine, "translationY", 0f, 150f).apply {
            duration = 1500
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopLaserAnimation() {
        laserAnimator?.cancel()
    }

    private fun start3DStatusPulse() {
        val indicator = findViewById<View>(R.id.view_health_indicator) ?: return
        pulseAnimator = ValueAnimator.ofFloat(1f, 1.3f, 1f).apply {
            duration = 2000
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val scale = anim.animatedValue as Float
                indicator.scaleX = scale
                indicator.scaleY = scale
            }
            start()
        }
    }

    private fun stop3DStatusPulse() {
        pulseAnimator?.cancel()
    }

    /**
     * Unified rhythm-based animation for card tapping.
     * Synchronizes card vertical movement with a triple-ripple effect.
     */
    private fun startCoordinatedTapAnimation(dialog: Dialog) {
        val animatedCard = dialog.findViewById<View>(R.id.animated_card) ?: return
        val ring1 = dialog.findViewById<View>(R.id.view_tap_ring_1) ?: return
        val ring2 = dialog.findViewById<View>(R.id.view_tap_ring_2) ?: return
        val ring3 = dialog.findViewById<View>(R.id.view_tap_ring_3) ?: return

        coordinatedTapAnimator = AnimatorSet().apply {
            // 1. Card Movement (1800ms cycle)
            val cardAnim = ObjectAnimator.ofFloat(animatedCard, "translationY", 100f, -60f).apply {
                duration = 1800
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
            }

            // 2. Triple Ripple (timed to trigger at peak of card movement)
            val createRipple = { view: View, delay: Long ->
                AnimatorSet().apply {
                    playTogether(
                        ObjectAnimator.ofFloat(view, "scaleX", 0.8f, 1.8f),
                        ObjectAnimator.ofFloat(view, "scaleY", 0.8f, 1.8f),
                        ObjectAnimator.ofFloat(view, "alpha", 0.8f, 0f)
                    )
                    duration = 1200
                    startDelay = delay
                }
            }

            val ripple1 = createRipple(ring1, 0)
            val ripple2 = createRipple(ring2, 200)
            val ripple3 = createRipple(ring3, 400)

            val rippleGroup = AnimatorSet().apply {
                playTogether(ripple1, ripple2, ripple3)
            }

            // Coordination logic: trigger ripples periodically
            val loopHandler = android.os.Handler(android.os.Looper.getMainLooper())
            val rippleRunnable = object : Runnable {
                override fun run() {
                    if (dialog.isShowing) {
                        rippleGroup.start()
                        loopHandler.postDelayed(this, 2000)
                    }
                }
            }

            play(cardAnim)
            loopHandler.post(rippleRunnable)
            start()
        }
    }

    private fun stopCoordinatedTapAnimation() {
        coordinatedTapAnimator?.cancel()
    }

    private fun animatePrice(textView: TextView, start: Int, end: Int) {
        ValueAnimator.ofInt(start, end).apply {
            duration = 1000
            addUpdateListener { anim ->
                textView.text = "$${anim.animatedValue}"
            }
            start()
        }
    }
}
