package com.goldsky.ssp.grab

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.goldsky.ssp.DeviceAdapter
import com.goldsky.ssp.common.TtsManager
import com.goldsky.ssp.flex.ui.FlexPinDialog
import com.goldsky.ssp.flex.ui.theme.FlexTheme
import com.goldsky.ssp.grab.logic.GrabController
import com.goldsky.ssp.grab.ui.GrabScreen
import com.goldsky.ssp.grab.ui.GrabStrings
import com.goldsky.ssp.grab.ui.GrabTechScreen
import com.goldsky.ssp.grab.ui.spoken
import com.goldsky.ssp.payment.AdManager
import com.goldsky.ssp.payment.ConfigManager
import com.goldsky.ssp.payment.DeviceAccessManager
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.DiagnosticManager
import com.goldsky.ssp.payment.LauncherClaim
import com.goldsky.ssp.payment.RemoteCommandManager
import com.goldsky.ssp.payment.ShadowManager
import com.goldsky.ssp.payment.SupabaseClientProvider
import com.goldsky.ssp.payment.hardware.HardwareFactory
import com.goldsky.ssp.payment.hardware.IHardwareProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.system.exitProcess

/**
 * Aegis Grab: the card terminal on an AI open-door fridge ([GrabViewModel]). The unattended-kiosk
 * shell is Aegis Flex's: HOME + boot recovery, config / technician PIN from Cael, remote lock / sync,
 * heartbeat, idle ads, crash restart, technician panel behind the four corners + PIN.
 */
class MainActivity : com.goldsky.ssp.ui.BaseAdActivity() {

    private val viewModel: GrabViewModel by viewModels()
    private var deviceSn = ""
    private val showPinState = mutableStateOf(false)
    private val techState = mutableStateOf(false)
    private val techEntry = com.goldsky.ssp.ui.CornerSequence()
    private var watchdogJob: Job? = null
    private val idle get() = viewModel.idle

    override fun onCreate(savedInstanceState: Bundle?) {
        setupCrashHandler()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        DeviceRepository.init(this)
        DeviceAccessManager.init(this)
        TtsManager.registerLifecycle(this, this)
        applyLock()

        val vendor = DeviceAdapter.getRecommendedVendor()
        DeviceRepository.persistHardwareVendor(vendor)
        val hardware = HardwareFactory.getHardwareProvider(vendor)
        deviceSn = runCatching { hardware.getSerialNumber(this) }.getOrDefault("")
        if (deviceSn.isNotBlank()) DeviceRepository.persistDeviceSn(deviceSn)
        syncIdentityAndConfig()

        LauncherClaim.ensureDefault(this, vendor)
        com.goldsky.ssp.ui.BootFrontGuard.install(this)
        com.goldsky.ssp.ui.PayWizardGuard.start(this) { idle }
        if (deviceSn.isNotBlank()) {
            RemoteCommandManager.startListening(this, deviceSn, vendor, object : RemoteCommandManager.CommandListener {
                override fun onSyncRequested() { lifecycleScope.launch { loadConfig(DeviceRepository.refreshOrgId(deviceSn)) } }
                override fun onLockRequested(locked: Boolean) = applyLock()
                override fun isIdleForScannerTest() = idle
                override suspend fun onSetControllerRequested(url: String, token: String, flow: String?): Pair<Boolean, String> {
                    if (!idle) return false to "Not changed: a session is in progress -- try again"
                    viewModel.setController(url, token)
                    viewModel.checkController()
                    return true to "${viewModel.controller.description} -- ${viewModel.controllerDetail.value}"
                }
                override suspend fun onBringToFrontRequested(): Pair<Boolean, String>? {
                    if (!com.goldsky.ssp.ui.KioskRecall.handles(application)) return null
                    if (!idle) return false to "Not run: a session is in progress"
                    return com.goldsky.ssp.ui.KioskRecall.bringBack(application, this@MainActivity.javaClass)
                }
            })
            ShadowManager.startSync(this, deviceSn)
        }
        AdManager.init(this)
        startWatchdog(hardware)
        speak()
        lifecycleScope.launch { viewModel.state.collect { if (idle) resetAdTimer() } }

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        setContent {
            var showPin by showPinState
            var tech by techState
            val ready by viewModel.controllerReady.collectAsState()
            val detail by viewModel.controllerDetail.collectAsState()
            val shelf by viewModel.shelf.collectAsState()
            BackHandler(enabled = true) { if (tech) tech = false }
            FlexTheme {
                if (tech) GrabTechScreen(
                    version = version, deviceSn = deviceSn, controller = viewModel.controller.description,
                    ready = ready, detail = detail, url = GrabController.url(this),
                    onSetController = viewModel::setController,
                    onTest = { lifecycleScope.launch { viewModel.checkController() } },
                    products = shelf.size,
                    onSystemCheck = { openAway(com.goldsky.ssp.ui.SystemCheckActivity::class.java) },
                    onPaymentTests = { openAway(com.goldsky.ssp.ui.PaymentTestActivity::class.java) },
                    onExit = { tech = false },
                ) else GrabScreen(viewModel)
                if (showPin) FlexPinDialog(onDismiss = { showPin = false }) { pin ->
                    val expected = ConfigManager.getConfig()?.settings?.maintenance_pin
                    if (!com.goldsky.ssp.ui.TechPin.isValid(expected)) Toast.makeText(
                        this, "No 6-8 digit technician PIN set for this store -- set it in Cael", Toast.LENGTH_LONG,
                    ).show()
                    com.goldsky.ssp.ui.TechPin.accepts(pin, expected).also { ok -> if (ok) { showPin = false; tech = true } }
                }
            }
        }
    }

    private fun syncIdentityAndConfig() {
        loadConfig(DeviceRepository.getPersistedOrgId())
        if (deviceSn.isBlank()) return
        lifecycleScope.launch {
            SupabaseClientProvider.ensureAuthenticated()
            val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
            DeviceRepository.registerDevice(deviceSn, version)
            val identity = DeviceRepository.syncDeviceIdentity(deviceSn)
            if (identity != null) DeviceRepository.reportVertical(GrabViewModel.VERTICAL)
            DeviceAccessManager.applyActiveState(identity?.is_active)
            applyLock()
            identity?.org_id?.let { loadConfig(it) }
        }
    }

    private fun loadConfig(orgId: String?) {
        lifecycleScope.launch {
            val config = ConfigManager.loadConfig(this@MainActivity, orgId)
            TtsManager.setLocale(config.settings.locale_tag)
            viewModel.refreshItems()
        }
    }

    private fun openAway(screen: Class<*>) {
        viewModel.setAway(true)
        runCatching { startActivity(Intent(this, screen)) }.onFailure { viewModel.setAway(false) }
    }

    /** Each screen's words three times, in the screen's language (as Flex). */
    private fun speak() {
        lifecycleScope.launch {
            var last: String? = null
            var french: Boolean? = null
            kotlinx.coroutines.flow.combine(viewModel.state, viewModel.french) { st, fr -> st to fr }.collect { (st, fr) ->
                val line = if (techState.value) null else spoken(st, GrabStrings(fr))
                if (line == last) return@collect
                last = line
                if (line == null) { TtsManager.cancelRepeat(); return@collect }
                if (french != fr) {
                    french = fr
                    TtsManager.setLocale(if (fr) "fr-CA" else ConfigManager.getConfig()?.settings?.locale_tag ?: "en-US")
                    delay(500)
                }
                withTimeoutOrNull(10_000) { while (!TtsManager.isReady()) delay(200) }
                TtsManager.speakRepeated(line)
            }
        }
    }

    private fun applyLock() = viewModel.setLocked(DeviceAccessManager.isLocked())

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            val root = window.decorView
            if (!idle || techState.value || showPinState.value) techEntry.reset()
            else if (techEntry.onDown(ev.rawX, ev.rawY, root.width, root.height, android.os.SystemClock.elapsedRealtime())) {
                showPinState.value = true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        viewModel.setAway(false)
    }

    override fun isCarWashSessionActive(): Boolean = !idle || techState.value || showPinState.value

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Report the crash, relaunch; a session under way is finished on the next start (GrabViewModel.recover). */
    private fun setupCrashHandler() {
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            Log.e(TAG, "Crash, restarting", throwable)
            runCatching {
                val job = DiagnosticManager.reportError(deviceSn, "APP_CRASH", severity = "CRITICAL", trace = throwable.stackTraceToString())
                runBlocking { withTimeoutOrNull(2000) { job.join() } }
            }
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            exitProcess(1)
        }
    }

    private fun startWatchdog(hardware: IHardwareProvider) {
        watchdogJob?.cancel()
        watchdogJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { hardware.feedWatchdog() }
                delay(15_000)
            }
        }
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        RemoteCommandManager.stopListening()
        super.onDestroy()
    }

    private companion object { const val TAG = "AegisGrab" }
}
