package com.goldsky.ssp.payment

import android.os.SystemClock
import android.util.Log
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.gotrue.Auth
import io.github.jan.supabase.gotrue.SessionStatus
import io.github.jan.supabase.gotrue.auth
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.storage.Storage
import io.ktor.client.*
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import java.util.concurrent.TimeUnit

/** The SDK refreshes the 1 h token with 12 min left. With less than this left, its timer is late. */
internal const val REFRESH_LATE_MS = 5 * 60_000L
/** Looked at this often while awake: not every request goes through ensureAuthenticated (card sales don't). */
private const val REFRESH_CHECK_MS = 15_000L
/** Between two tries of our own (the order watch asks every 8 s). */
internal const val REFRESH_AGAIN_MS = 10_000L

/** Whether to refresh now, by the clock on the wall. [sinceTry] = ms since our last try (sleep counted); null = none yet. */
internal fun refreshDue(expiresAt: Long, now: Long, sinceTry: Long?): Boolean =
    expiresAt - now < REFRESH_LATE_MS && (sinceTry == null || sinceTry >= REFRESH_AGAIN_MS)

/**
 * Singleton provider for the Supabase client.
 */
object SupabaseClientProvider {
    private const val TAG = "SupabaseClientProvider"

    // Industrial Connection Pool: limit concurrent connections to conserve 
    // memory on 2GB RAM terminals.
    private val industrialPool = ConnectionPool(5, 5, TimeUnit.MINUTES)

    val client = createSupabaseClient(
        supabaseUrl = SupabaseConfig.URL,
        supabaseKey = SupabaseConfig.KEY
    ) {
        httpEngine = OkHttp.create {
            config {
                connectionPool(industrialPool)
                connectTimeout(15, TimeUnit.SECONDS)
                readTimeout(30, TimeUnit.SECONDS)
            }
        }
        install(Postgrest)
        install(Auth) {
            // Keep the session in memory across our app going to the background. With
            // the lifecycle callbacks on, Auth reloads the session from storage when the
            // app comes back to the front, and a request made in that moment went out
            // with only the publishable key: RLS matched nothing, silently. Seen twice
            // on 255 (2026-10-21): a card sale's PENDING insert as PAYWizard's screen came
            // up, and a command's final status right after the scanner page closed --
            // both are other apps' screens covering ours for seconds, the normal case
            // on these terminals. Token refresh keeps running (alwaysAutoRefresh).
            enableLifecycleCallbacks = false
        }
        install(Realtime)
        install(Storage)
    }

    /**
     * Drops every pooled connection. Call when the network changes: a pooled
     * socket from the old network is dead, and a request written to it sits
     * out the full read timeout (Wi-Fi off/on on the Q2: the first heartbeat
     * after reconnecting hung ~30 s).
     */
    fun dropConnections() = industrialPool.evictAll()

    private val functionsHttpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectionPool(industrialPool)
                // 小海狸 looks things up several times before answering (apex-assistant
                // tool loop): OkHttp's default 10 s read timeout cut it off.
                readTimeout(60, TimeUnit.SECONDS)
            }
        }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    /**
     * Invokes a Supabase Edge Function under supabase/functions/<name> and
     * returns the raw response. Callers decode the body themselves since
     * each function's response shape differs.
     */
    suspend fun invokeFunction(name: String, body: Any): HttpResponse {
        authMutex.withLock { refreshIfLate() }
        return functionsHttpClient.post("${SupabaseConfig.URL}/functions/v1/$name") {
            header("apikey", SupabaseConfig.KEY)
            header("Authorization", "Bearer ${client.auth.currentAccessTokenOrNull() ?: SupabaseConfig.KEY}")
            header("Content-Type", "application/json")
            setBody(body)
        }
    }

    /**
     * The Auth plugin above was previously installed but never actually
     * signed in, so every postgrest/realtime call through [client] (used by
     * TransactionRepository, ShadowManager, QrPaymentRepository,
     * VipRepository, RemoteCommandManager) ran as the `anon` role rather
     * than `authenticated` -- silently defeating any RLS policy scoped to
     * `TO authenticated`. Must be called (and awaited) once before those
     * repositories are used; Supabase-kt persists the resulting session, so
     * this is a no-op on subsequent app launches.
     */
    // One sign-in at a time: several start-up jobs (catalog, staff, replay,
    // heartbeat) call this at once.
    private val authMutex = kotlinx.coroutines.sync.Mutex()

    // The SDK's retry delay (10 s) plus one refresh within our connect timeout (15 s).
    private const val SESSION_RETRY_WAIT_MS = 30_000L

    private var refreshTriedAt: Long? = null

    /**
     * The SDK's refresh timer stands still while the device sleeps, so a device that woke up kept sending an
     * expired token for up to 48 more minutes awake: every request refused ("JWT expired"), a new online order
     * never rang (Ourea tablet off its charger, 2026-12-01). Refreshes here when that timer is late, which also
     * starts it again. A failure keeps the session (the SDK decides when it is lost). Hold [authMutex].
     */
    private suspend fun refreshIfLate() {
        val session = client.auth.currentSessionOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        if (!refreshDue(session.expiresAt.toEpochMilliseconds(), System.currentTimeMillis(), refreshTriedAt?.let { now - it })) return
        refreshTriedAt = now
        try {
            // Not cut off halfway by a screen closing: the old refresh token is already used up by then.
            withContext(NonCancellable) { client.auth.refreshCurrentSession() }
            Log.i(TAG, "The session's own refresh was late (the device slept?): refreshed")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the type: an SDK error's message also holds the request's headers.
            Log.w(TAG, "Late session refresh failed, trying again soon: ${e.javaClass.simpleName}")
        } finally {
            // Counted from the end of the try: the calls queued behind a slow one don't each wait for another.
            refreshTriedAt = SystemClock.elapsedRealtime()
        }
    }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (true) {
                delay(REFRESH_CHECK_MS)
                try { authMutex.withLock { refreshIfLate() } } catch (e: Exception) { Log.w(TAG, "session check: ${e.javaClass.simpleName}") }
            }
        }
    }

    suspend fun ensureAuthenticated() {
        val signedInNow = authMutex.withLock {
            // The saved session loads asynchronously; checking before it has means
            // "no session" on every launch, and racing callers each signed in a new
            // anonymous user -- one Q2 collected 47 in a day, and a write made
            // while the session had just flipped to an unlinked one matched 0
            // rows under RLS (failed sales stuck PENDING, 2026-10-10).
            runCatching { client.auth.awaitInitialization() }
            // A saved session whose refresh couldn't reach Supabase (Wi-Fi not up yet
            // after a power cut) reads as NetworkError, and currentSessionOrNull() is
            // null then -- but the SDK still holds it and retries every 10 s. Signing in
            // here made a throwaway anonymous user each time, overwritten by that retry
            // seconds later (254: one per offline start-up, 255 collected 292).
            if (client.auth.sessionStatus.value is SessionStatus.NetworkError) {
                Log.i(TAG, "Saved session's refresh is retrying; waiting for it instead of signing in")
                withTimeoutOrNull(SESSION_RETRY_WAIT_MS) {
                    client.auth.sessionStatus.first {
                        it is SessionStatus.Authenticated || it is SessionStatus.NotAuthenticated
                    }
                }
            }
            if (client.auth.currentSessionOrNull() != null) {
                refreshIfLate()
                return@withLock false
            }
            // Still unreachable: the saved session is kept, and its retry takes over.
            if (client.auth.sessionStatus.value is SessionStatus.NetworkError) {
                Log.w(TAG, "Supabase still unreachable; keeping the saved session")
                return@withLock false
            }
            try {
                client.auth.signInAnonymously()
                Log.i(TAG, "Signed in anonymously for postgrest/realtime access")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Anonymous sign-in failed: ${e.message}")
                false
            }
        }
        // A fresh anonymous sign-in is a NEW auth user that device_auth_map
        // has never heard of: every RLS policy scoped through it (transactions,
        // heartbeats, shadows) then silently matches zero rows -- seen live
        // 2026-09-20, card payments approved by the terminal but left PENDING
        // in the database. Re-link it right away instead of waiting for the
        // next app launch. Outside the lock: the re-link calls back into
        // ensureAuthenticated(), and the Mutex isn't re-entrant -- holding it
        // here deadlocked every fresh install (Ourea emulator, 2026-10-10).
        if (signedInNow) relinkDeviceIdentity()
    }

    /** Re-binds the current auth session to this device (device_auth_map). No-op before first registration. */
    suspend fun relinkDeviceIdentity() {
        val sn = DeviceRepository.getPersistedDeviceSn() ?: return
        try {
            DeviceRepository.syncDeviceIdentity(sn)
            Log.i(TAG, "Re-linked auth session to device $sn")
        } catch (e: Exception) {
            Log.e(TAG, "Re-link failed: ${e.message}")
        }
    }
}
