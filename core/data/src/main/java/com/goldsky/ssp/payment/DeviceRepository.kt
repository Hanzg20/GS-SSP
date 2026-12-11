package com.goldsky.ssp.payment

import android.content.Context
import android.util.Log
import io.github.jan.supabase.gotrue.auth
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
private data class VerticalParams(val p_vertical: String)

@Serializable
private data class VerticalResult(val success: Boolean, val changed: Boolean? = null, val message: String? = null)

@Serializable
private data class RegisteredSn(val sn: String)

@Serializable
data class DeviceRegistration(
    val sn: String,
    val app_version: String,
    val status: String = "ONLINE",
    val last_seen: String? = null,
    // Independently sold units this terminal drives (Aegis Timer: 1 or 2,
    // docs/migrations/2026-10-06_devices_service_units.sql). Null is left out
    // of the upsert, so apps that don't report it never overwrite it.
    val service_units: Int? = null
)

@Serializable
private data class SyncDeviceIdentityParams(
    val p_sn: String,
    val p_secret_key: String? = null
)

@Serializable
data class SyncDeviceIdentityResult(
    val success: Boolean,
    val message: String? = null,
    val org_id: String? = null,
    val is_active: Boolean? = null,
    val secret_key: String? = null
)

/**
 * Handles device identification and cloud registration with Supabase.
 */
object DeviceRepository {
    private const val TAG = "DeviceRepository"
    internal const val PREFS_NAME = "device_repo_prefs"
    private const val KEY_TOKEN = "auth_token"
    internal const val KEY_DEVICE_SN = "device_sn"
    internal const val KEY_DEVICE_SECRET = "device_secret"
    private const val KEY_ORG_ID = "org_id"
    private const val KEY_HARDWARE_VENDOR = "hardware_vendor"
    private const val KEY_RETAIL_MODE = "retail_mode"
    private const val KEY_STORE_NAME = "store_name"
    private const val KEY_STORE_ADDR = "store_addr"
    private const val KEY_STORE_PHONE = "store_phone"
    private const val KEY_TAX_RATE = "tax_rate"
    private const val KEY_TIPS_ENABLED = "tips_enabled"
    private const val KEY_BUSINESS_TYPE = "business_type"
    private const val KEY_KITCHEN_PRINTER = "kitchen_printer"
    private const val KEY_KITCHEN_PAPER = "kitchen_paper"
    private const val KEY_PDF_PRINTER = "pdf_printer"
    private const val KEY_KITCHEN_DISPLAY = "kitchen_display"
    private const val KEY_KITCHEN_STATION = "kitchen_station"
    private const val KEY_RECEIPT_PRINTER = "receipt_printer"
    private const val KEY_DRAWER_PRINTER = "drawer_printer"
    private const val KEY_SCAN_SITE = "scan_site_url"
    private const val KEY_NUVEI_APP_ID = "nuvei_app_id"
    private const val KEY_REGION = "region"
    private const val KEY_THEME_STYLE = "theme_style"
    private const val KEY_TERMINAL_IP = "terminal_ip"
    private const val KEY_EYE_ROTATION = "eye_rotation"

    enum class UiThemeStyle { CLASSIC, CYBER }

    private var appContext: Context? = null
    private var cachedToken: String? = null

    /**
     * Must be called once (e.g. from MainActivity.onCreate) before relying on
     * a persisted token surviving process restarts.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        // Every card answer (sanitised; approved, declined or failed) onto its transaction row:
        // the bank's own ids and reasons. Queued in filesDir when it can't land now.
        val filesDir = context.applicationContext.filesDir
        com.goldsky.ssp.payment.hardware.PaymentResponses.listener = { ref, type, answer ->
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                TransactionRepository.recordAcquirerResponse(ref, type, answer, filesDir)
            }
        }
        cachedToken = prefs()?.getString(KEY_TOKEN, null)
        com.goldsky.ssp.common.CoreConfig.region = getRegion()
        com.goldsky.ssp.payment.wizarpos.WizarPosSocketClient.targetHost = getTerminalIp()
    }

    /**
     * Always prefers the live token from SupabaseClientProvider's session
     * (auto-refreshed by the supabase-kt SDK in the background) over the
     * SharedPreferences snapshot below -- a long-running kiosk process must
     * never keep using a token that expired hours ago just because it was
     * cached once at startup. The persisted value is only a fallback for the
     * narrow window before any sign-in has happened yet in this process.
     */
    fun getAuthToken(): String? =
        SupabaseClientProvider.client.auth.currentAccessTokenOrNull() ?: cachedToken

    /**
     * Persists the hardware/simulated SN resolved in MainActivity so
     * background components without their own DAL access (e.g.
     * HeartbeatWorker, which runs as an independent WorkManager job) can
     * still identify the device instead of falling back to a placeholder.
     */
    fun persistDeviceSn(sn: String) {
        prefs()?.edit()?.putString(KEY_DEVICE_SN, sn)?.apply()
    }

    fun getPersistedDeviceSn(): String? = prefs()?.getString(KEY_DEVICE_SN, null)

    fun persistDeviceSecret(secret: String) {
        prefs()?.edit()?.putString(KEY_DEVICE_SECRET, secret)?.apply()
    }

    fun getPersistedDeviceSecret(): String? = prefs()?.getString(KEY_DEVICE_SECRET, null)

    /**
     * The identity secret another of our apps on this terminal holds for [sn], other than
     * [notThis] (DeviceSecretProvider; only apps signed like this one answer). Null when
     * none has one.
     */
    private fun siblingSecret(sn: String, notThis: String?): String? {
        val ctx = appContext ?: return null
        for (pkg in DeviceSecretProvider.APPS) {
            if (pkg == ctx.packageName) continue
            val secret = runCatching {
                ctx.contentResolver.query(DeviceSecretProvider.uri(pkg), null, null, null, null)?.use { c ->
                    if (c.moveToFirst() && c.getString(0) == sn) c.getString(1) else null
                }
            }.getOrNull()
            if (secret != null && secret != notThis) {
                Log.i(TAG, "Using the device secret held by $pkg")
                return secret
            }
        }
        return null
    }

    fun persistHardwareVendor(vendor: String) {
        prefs()?.edit()?.putString(KEY_HARDWARE_VENDOR, vendor)?.apply()
    }

    fun getPersistedHardwareVendor(): String = prefs()?.getString(KEY_HARDWARE_VENDOR, com.goldsky.ssp.DeviceAdapter.getRecommendedVendor()) 
            ?: com.goldsky.ssp.DeviceAdapter.getRecommendedVendor()

    fun persistTerminalIp(ip: String) {
        prefs()?.edit()?.putString(KEY_TERMINAL_IP, ip)?.apply()
        com.goldsky.ssp.payment.wizarpos.WizarPosSocketClient.targetHost = ip
    }

    fun getTerminalIp(): String =
        prefs()?.getString(KEY_TERMINAL_IP, "127.0.0.1") ?: "127.0.0.1"

    fun persistEyeRotation(degrees: Int) {
        prefs()?.edit()?.putInt(KEY_EYE_ROTATION, degrees)?.apply()
    }

    /** 0 or 180 only (upright / upside down); an older 90/270 counts as 0. */
    fun getEyeRotation(): Int = if (prefs()?.getInt(KEY_EYE_ROTATION, 0) == 180) 180 else 0

    fun persistRetailMode(mode: com.goldsky.ssp.model.RetailMode) {
        prefs()?.edit()?.putString(KEY_RETAIL_MODE, mode.name)?.apply()
    }

    fun getPersistedRetailMode(): com.goldsky.ssp.model.RetailMode {
        val name = prefs()?.getString(KEY_RETAIL_MODE, com.goldsky.ssp.model.RetailMode.QUICK_PAY.name)
        return try {
            com.goldsky.ssp.model.RetailMode.valueOf(name ?: com.goldsky.ssp.model.RetailMode.QUICK_PAY.name)
        } catch (e: Exception) {
            com.goldsky.ssp.model.RetailMode.QUICK_PAY
        }
    }

    fun persistStoreName(name: String) {
        prefs()?.edit()?.putString(KEY_STORE_NAME, name)?.apply()
    }

    fun getStoreName(): String = prefs()?.getString(KEY_STORE_NAME, "GOLDSKY SSP") ?: "GOLDSKY SSP"

    fun persistStoreAddress(addr: String) {
        prefs()?.edit()?.putString(KEY_STORE_ADDR, addr)?.apply()
    }

    fun getStoreAddress(): String = prefs()?.getString(KEY_STORE_ADDR, "123 Business St, Ottawa") ?: "123 Business St, Ottawa"

    fun persistStorePhone(phone: String) {
        prefs()?.edit()?.putString(KEY_STORE_PHONE, phone)?.apply()
    }

    fun getStorePhone(): String = prefs()?.getString(KEY_STORE_PHONE, "+1 613-000-0000") ?: "+1 613-000-0000"

    fun persistTaxRate(rate: Float) {
        prefs()?.edit()?.putFloat(KEY_TAX_RATE, rate)?.apply()
    }

    fun getTaxRate(): Float = prefs()?.getFloat(KEY_TAX_RATE, 0.0f) ?: 0.0f

    /**
     * What this counter sells (Settings > Business type). QUICK_SERVICE adds a
     * restaurant counter's steps to checkout: dine-in / take-out, an order note,
     * an order (call) number, and a kitchen ticket.
     */
    enum class BusinessType { RETAIL, QUICK_SERVICE, DINE_IN }

    fun getBusinessType(): BusinessType =
        prefs()?.getString(KEY_BUSINESS_TYPE, null)?.let { runCatching { BusinessType.valueOf(it) }.getOrNull() } ?: BusinessType.RETAIL

    fun persistBusinessType(type: BusinessType) {
        prefs()?.edit()?.putString(KEY_BUSINESS_TYPE, type.name)?.apply()
    }

    /** "host" or "host:port" of the kitchen's network printer (ESC/POS); null = print on this terminal. */
    fun getKitchenPrinter(): String? = prefs()?.getString(KEY_KITCHEN_PRINTER, null)?.trim()?.ifBlank { null }
    fun getKitchenPrinterHost(): String? = getKitchenPrinter()?.substringBefore(':')?.ifBlank { null }
    fun getKitchenPrinterPort(): Int = getKitchenPrinter()?.substringAfter(':', "")?.toIntOrNull() ?: NetworkKitchenPrinter.DEFAULT_PORT
    /** Base URL of the Ourea Scan site the table QR codes open (<site>/?t=<token>); null = not set. */
    fun getScanSiteUrl(): String? = prefs()?.getString(KEY_SCAN_SITE, null)?.trim()?.trimEnd('/')?.ifBlank { null }
    fun persistScanSiteUrl(value: String) {
        prefs()?.edit()?.putString(KEY_SCAN_SITE, value.trim())?.apply()
    }

    fun persistKitchenPrinter(value: String) {
        prefs()?.edit()?.putString(KEY_KITCHEN_PRINTER, value.trim())?.apply()
    }

    /**
     * Kitchen tickets on paper too (default), or on the kitchen display only. Even when
     * off, a ticket prints if no kitchen display has been on in the last 2 minutes or it
     * couldn't be sent (KitchenRepository / ReceiptPrinterManager).
     */
    fun isKitchenPaper(): Boolean = prefs()?.getBoolean(KEY_KITCHEN_PAPER, true) ?: true
    fun persistKitchenPaper(on: Boolean) { prefs()?.edit()?.putBoolean(KEY_KITCHEN_PAPER, on)?.apply() }

    /** Until the store sets it: an app on hardware with no printer of its own (Ourea's tablets) says true. */
    @Volatile var pdfPrinterDefault = false
    /** "No printer: save as PDF" (PdfPrinter): prints with no network printer set become PDF files. */
    fun isPdfPrinter(): Boolean = prefs()?.getBoolean(KEY_PDF_PRINTER, pdfPrinterDefault) ?: pdfPrinterDefault
    fun persistPdfPrinter(on: Boolean) { prefs()?.edit()?.putBoolean(KEY_PDF_PRINTER, on)?.apply() }

    /** This terminal is the kitchen display (Ourea opens on the tickets, no sign-in). */
    fun isKitchenDisplay(): Boolean = prefs()?.getBoolean(KEY_KITCHEN_DISPLAY, false) ?: false
    fun persistKitchenDisplay(on: Boolean) { prefs()?.edit()?.putBoolean(KEY_KITCHEN_DISPLAY, on)?.commit() }

    /** Kitchen station: the menu categories this kitchen display shows; empty = all (the only screen / the pass). */
    fun getKitchenStation(): Set<String> = prefs()?.getStringSet(KEY_KITCHEN_STATION, null)?.toSet() ?: emptySet()
    fun persistKitchenStation(categories: Set<String>) { prefs()?.edit()?.putStringSet(KEY_KITCHEN_STATION, categories)?.apply() }

    /** "host" or "host:port" of the receipt printer the cash drawer is plugged into (ESC/POS); null = no drawer. */
    fun getDrawerPrinter(): String? = prefs()?.getString(KEY_DRAWER_PRINTER, null)?.trim()?.ifBlank { null }
    fun getDrawerPrinterHost(): String? = getDrawerPrinter()?.substringBefore(':')?.ifBlank { null }
    fun getDrawerPrinterPort(): Int = getDrawerPrinter()?.substringAfter(':', "")?.toIntOrNull() ?: NetworkKitchenPrinter.DEFAULT_PORT
    /**
     * "host" or "host:port" of the customer receipt printer on the network (ESC/POS) -- what a
     * tablet without a printer of its own (Ourea on the Lenovo) prints receipts, refunds and the
     * day report on. Not set: the drawer's printer if there is one, else this terminal's own.
     */
    fun getReceiptPrinter(): String? =
        prefs()?.getString(KEY_RECEIPT_PRINTER, null)?.trim()?.ifBlank { null } ?: getDrawerPrinter()
    fun getReceiptPrinterHost(): String? = getReceiptPrinter()?.substringBefore(':')?.ifBlank { null }
    fun getReceiptPrinterPort(): Int = getReceiptPrinter()?.substringAfter(':', "")?.toIntOrNull() ?: NetworkKitchenPrinter.DEFAULT_PORT
    fun getReceiptPrinterSetting(): String = prefs()?.getString(KEY_RECEIPT_PRINTER, null)?.trim() ?: ""
    fun persistReceiptPrinter(value: String) {
        prefs()?.edit()?.putString(KEY_RECEIPT_PRINTER, value.trim())?.apply()
    }

    fun persistDrawerPrinter(value: String) {
        prefs()?.edit()?.putString(KEY_DRAWER_PRINTER, value.trim())?.apply()
    }

    fun persistTipsEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_TIPS_ENABLED, enabled)?.apply()
    }

    /**
     * Whether checkout asks for a tip. Until set explicitly: on only for
     * RESTAURANT mode -- a store sale (line-busting, delivery) has no tip step.
     */
    fun isTipsEnabled(): Boolean {
        val default = getPersistedRetailMode() == com.goldsky.ssp.model.RetailMode.RESTAURANT ||
            getBusinessType() != BusinessType.RETAIL
        return prefs()?.getBoolean(KEY_TIPS_ENABLED, default) ?: default
    }

    fun persistNuveiAppId(id: String) {
        prefs()?.edit()?.putString(KEY_NUVEI_APP_ID, id)?.apply()
    }

    fun getNuveiAppId(): String = prefs()?.getString(KEY_NUVEI_APP_ID, "") ?: ""

    fun persistRegion(region: String) {
        prefs()?.edit()?.putString(KEY_REGION, region)?.apply()
        com.goldsky.ssp.common.CoreConfig.region = region
    }

    fun getRegion(): String {
        val region = prefs()?.getString(KEY_REGION, "CA") ?: "CA"
        com.goldsky.ssp.common.CoreConfig.region = region
        return region
    }

    fun getCurrencySymbol(): String = if (getRegion() == "CA") "$ CAD" else "$ USD"

    // Bumped after each successful identity sync: the device's org is known
    // (and RLS passes) only from then on, so org-scoped lists fetched earlier
    // -- the staff list on a first launch -- are fetched again.
    private val _identityVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val identityVersion: kotlinx.coroutines.flow.StateFlow<Int> = _identityVersion

    // Bumped when an identity sync finds this device in a different store than
    // before (moved in Cael, cmp_assign_device): what the terminal has cached
    // -- staff, catalog, a cart in progress -- belongs to the old store, so
    // the shell asks staff to reload. The staff list is dropped right away.
    private val _storeChanges = kotlinx.coroutines.flow.MutableStateFlow(0)
    val storeChanges: kotlinx.coroutines.flow.StateFlow<Int> = _storeChanges

    /** The shell reloaded for the new store: stop asking (the process lives on across the reload). */
    fun storeChangeHandled() { _storeChanges.value = 0 }

    // Bumped on every theme change; the UI keys its tree on it so a switch in
    // Settings repaints every screen at once (they read getThemeStyle() directly).
    private val _themeVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val themeVersion: kotlinx.coroutines.flow.StateFlow<Int> = _themeVersion

    fun persistThemeStyle(style: UiThemeStyle) {
        prefs()?.edit()?.putString(KEY_THEME_STYLE, style.name)?.apply()
        _themeVersion.value++
    }

    fun getThemeStyle(): UiThemeStyle {
        val name = prefs()?.getString(KEY_THEME_STYLE, UiThemeStyle.CYBER.name)
        return runCatching { UiThemeStyle.valueOf(name ?: UiThemeStyle.CYBER.name) }.getOrDefault(UiThemeStyle.CYBER)
    }

    /**
     * The org this device belongs to now, asked from the server: a store move in Cael
     * changes it, and the SYNC_CONFIG sent after a move fetched the OLD org's config
     * with the persisted id (and fell back to the cache) until the app restarted
     * (255, 2026-10-21). Falls back to the persisted id when offline.
     */
    suspend fun refreshOrgId(sn: String): String? = syncDeviceIdentity(sn)?.org_id ?: getPersistedOrgId()

    private fun persistOrgId(orgId: String?) {
        if (orgId == null) return
        prefs()?.edit()?.putString(KEY_ORG_ID, orgId)?.apply()
    }

    /**
     * The tenant this device belongs to, resolved via [syncDeviceIdentity].
     * Null until that call has succeeded at least once (e.g. a brand new
     * device not yet assigned to a location by an admin).
     */
    fun getPersistedOrgId(): String? = prefs()?.getString(KEY_ORG_ID, null)

    private fun prefs() = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Ensures the app's ONE shared anonymous session (owned by
     * SupabaseClientProvider) is established, then mirrors its access token
     * into SharedPreferences as a cold-start fallback for [getAuthToken].
     *
     * Previously this did its own independent POST /auth/v1/signup, which
     * created a SECOND, different anonymous user from the one
     * SupabaseClientProvider signs in. sync_device_identity() -- called with
     * THIS class's token -- populated device_auth_map for that first UID,
     * but TransactionRepository/VipRepository/ShadowManager/etc all
     * authenticate via SupabaseClientProvider.client and so ran as the
     * SECOND UID, which device_auth_map never knew about. Every RLS policy
     * scoped through device_auth_map (transactions, heartbeats, shadows...)
     * silently denied those repositories even after a "successful" identity
     * sync -- confirmed live: transactions INSERT kept getting rejected with
     * "new row violates row-level security policy" while sync_device_identity
     * itself reported success, because the two were never the same identity.
     */
    suspend fun authenticateDevice(): Boolean = withContext(Dispatchers.IO) {
        SupabaseClientProvider.ensureAuthenticated()
        val token = getAuthToken()
        if (token == null) {
            Log.e(TAG, "Auth error: no active Supabase session")
            return@withContext false
        }
        cachedToken = token
        prefs()?.edit()?.putString(KEY_TOKEN, token)?.apply()
        Log.i(TAG, "Device authenticated anonymously. UserID: ${SupabaseClientProvider.client.auth.currentSessionOrNull()?.user?.id}")
        true
    }

    /**
     * Registers the device or updates its online status in Supabase.
     */
    /**
     * Writes this terminal's remote-lock state to devices.remote_locked so CMP
     * can show it (docs/migrations/2026-09-24_device_remote_lock.sql). Before
     * this, the lock existed only in the terminal's own prefs: CMP could send
     * LOCK but never tell whether a terminal was actually locked. Best-effort:
     * a failure (offline, column not migrated yet) is logged and the next
     * LOCK/UNLOCK or startup reports again.
     */
    suspend fun reportRemoteLock(sn: String, locked: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (sn.isBlank()) return@withContext false
        try {
            val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                .format(java.util.Date())
            SupabaseClientProvider.client.postgrest["devices"].update({
                set("remote_locked", locked)
                set("remote_lock_changed_at", now)
            }) {
                filter { eq("sn", sn) }
            }
            Log.i(TAG, "Reported remote_locked=$locked for $sn")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to report remote lock state: ${e.message}")
            false
        }
    }

    suspend fun registerDevice(sn: String, appVersion: String, serviceUnits: Int? = null): Boolean = withContext(Dispatchers.IO) {
        try {
            authenticateDevice()
            appContext?.let { ctx ->
                anotherAppIsKiosk(ctx)?.let { home ->
                    // Its version / service units would overwrite the kiosk app's on the devices row.
                    Log.i(TAG, "Not registering $appVersion: $home is this terminal's kiosk")
                    return@withContext false
                }
            }

            val registration = DeviceRegistration(sn, appVersion, service_units = serviceUnits)
            // An upsert must be able to read the row it writes, and since 2026-10-13
            // (devices_rls_lockdown) a session only reads the row it is linked to: a brand-new
            // device was refused and never got registered. New = plain insert (nothing read back).
            val registered = retryWithBackoff(times = 3) {
                val table = SupabaseClientProvider.client.postgrest["devices"]
                val linked = table.select(io.github.jan.supabase.postgrest.query.Columns.raw("sn")) { filter { eq("sn", sn) } }
                    .decodeList<RegisteredSn>().isNotEmpty()
                if (linked) { table.upsert(registration, onConflict = "sn"); true }
                else try { table.insert(registration); true } catch (e: Exception) {
                    // Already there, not linked to this session (yet): sync_device_identity decides.
                    if (e.message?.contains("duplicate key") == true) false else throw e
                }
            }
            if (registered) Log.i(TAG, "Device $sn registered successfully.")
            else Log.w(TAG, "Device $sn is already registered; this session isn't linked to it yet.")
            registered
        } catch (e: Exception) {
            Log.e(TAG, "Registration error after retries: ${e.message}")
            false
        }
    }

    /**
     * Links this device's auth session to its device_auth_map row (via the
     * sync_device_identity RPC, SECURITY DEFINER) -- required for every
     * device-scoped RLS policy in the schema to pass -- and returns the
     * device's current org_id/is_active in the same round trip. Replaces the
     * old checkDeviceActive() raw SELECT, which needed its own RLS policy on
     * devices that never existed.
     *
     * is_active null (network failure, or RPC-level failure e.g. device not
     * yet provisioned) must be treated by callers as "unknown, leave current
     * lock state alone", never as "locked", so a transient blip or an
     * unprovisioned device can't false-positive lock a legitimate device.
     */
    /**
     * Tells the server which Aegis app this terminal runs (devices.vertical_type, own row only:
     * device_set_vertical, docs/migrations/2026-11-03_device_set_vertical.sql). A terminal moved
     * from one app to another (255: Wash -> Vend, 2026-11-03) otherwise keeps the old type, and
     * the store's publish checks treat it as the wrong kind of terminal. Call after
     * [syncDeviceIdentity] (the RPC needs the device_auth_map link). False = not recorded.
     */
    suspend fun reportVertical(vertical: String): Boolean = withContext(Dispatchers.IO) {
        appContext?.let { ctx ->
            anotherAppIsKiosk(ctx)?.let { home ->
                Log.i(TAG, "Not reporting $vertical: $home is this terminal's kiosk")
                return@withContext false
            }
        }
        try {
            val r = SupabaseClientProvider.client.postgrest.rpc("device_set_vertical", VerticalParams(p_vertical = vertical))
                .decodeAs<VerticalResult>()
            if (r.success) { if (r.changed == true) Log.i(TAG, "Terminal type now $vertical") }
            else Log.w(TAG, "device_set_vertical($vertical) rejected: ${r.message}")
            r.success
        } catch (e: Exception) {
            Log.w(TAG, "device_set_vertical failed: ${e.message}")
            false
        }
    }

    /**
     * The package of ANOTHER of our apps when it is this terminal's default HOME (the kiosk), else
     * null (this app is HOME, or no app of ours is). A terminal can keep a second Aegis app
     * installed after it changed jobs (253, 2026-12-11: Wash left next to Timer when it moved to the
     * vacuum); that app still starts at boot, and its registerDevice / reportVertical turned the
     * devices row back to WASH 1.1.16 while Timer ran the vacuum. Only the kiosk app reports.
     */
    fun anotherAppIsKiosk(context: Context): String? = runCatching {
        val home = context.packageManager.resolveActivity(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
        home?.takeIf { it != context.packageName && it in DeviceSecretProvider.APPS }
    }.getOrNull()

    suspend fun syncDeviceIdentity(sn: String): SyncDeviceIdentityResult? = withContext(Dispatchers.IO) {
        try {
            authenticateDevice()
            // None of our own yet: another of our apps on this terminal may already hold it.
            val storedSecret = getPersistedDeviceSecret() ?: siblingSecret(sn, null)
            suspend fun link(secret: String?): SyncDeviceIdentityResult =
                SupabaseClientProvider.client.postgrest.rpc(
                    "sync_device_identity",
                    SyncDeviceIdentityParams(p_sn = sn, p_secret_key = secret)
                ).decodeAs()
            var result = link(storedSecret)
            if (!result.success && result.message == "invalid_secret") {
                // Ours is stale (the other app claimed first, or Cael reset it and it re-claimed).
                siblingSecret(sn, storedSecret)?.let { result = link(it); if (result.success) persistDeviceSecret(it) }
            }
            if (!result.success) {
                Log.w(TAG, "sync_device_identity rejected: ${result.message}")
                return@withContext null
            }
            
            // If the server returned a secret (always does on success), store it
            result.secret_key?.let { persistDeviceSecret(it) }
            
            val previousOrg = getPersistedOrgId()
            persistOrgId(result.org_id)
            if (previousOrg != null && result.org_id != null && result.org_id != previousOrg) {
                Log.w(TAG, "Device moved to another store: $previousOrg -> ${result.org_id}")
                StaffRepository.forgetStore()
                DiscountPresetRepository.forgetStore()
                _storeChanges.value++
            }
            // The heartbeats RLS needs the device_auth_map row this RPC just
            // made, so a first-launch heartbeat sent before now was rejected:
            // send one now that it will pass (every shell runs this at start).
            appContext?.let { AdManager.onlineNow(it, force = true) }
            _identityVersion.value++
            result
        } catch (e: Exception) {
            Log.w(TAG, "Device identity sync failed: ${e.message}")
            null
        }
    }
}
