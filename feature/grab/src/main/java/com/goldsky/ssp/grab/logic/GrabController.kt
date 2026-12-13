package com.goldsky.ssp.grab.logic

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

/**
 * The open-door cabinet's own system (lock, door switch, cameras / scales, recognition), as Aegis Grab
 * sees it. Our API: docs/partner/grab_controller_api.md -- the terminal calls, JSON, times in ms,
 * unknown fields ignored, one session id is one door opening (asked again = the same session).
 */
interface GrabController {
    val description: String
    val connected: Boolean

    @Serializable
    data class Status(
        val ready: Boolean = false,
        /** CLOSED / OPEN. */
        val door: String = "CLOSED",
        val locked: Boolean = true,
        val temp_c: Double? = null,
        val message: String? = null,
    )

    @Serializable
    data class OpenRequest(
        val session_id: String,
        /** The hold: what the customer can take at most, in cents. */
        val max_cents: Int,
        val currency: String,
        val terminal_sn: String,
        /** The door unlocks until then; not opened by then = NOT_OPENED (nothing taken). */
        val open_by_ms: Long,
    )

    @Serializable
    data class Item(
        val sku: String? = null,
        val product_id: String? = null,
        val name: String? = null,
        val quantity: Int = 0,  // a count: 2.0 is still refused, so a cabinet can't charge half an item
        /** False = the recognition isn't sure of this line (charged only if sure: owner 2026-12-12). */
        val sure: Boolean = true,
    )

    @Serializable
    data class Media(val url: String, val kind: String? = null)

    @Serializable
    data class Session(
        val session_id: String = "",
        /** OPENING, OPEN, CLOSED, RECOGNIZING, DONE, NOT_OPENED, FAILED. */
        val state: String = "",
        // Informational numbers as Double: a cabinet that writes 5000.0 must not lose its whole
        // answer over them (grab-sim did, 2026-12-12).
        val door_open_ms: Double? = null,
        val items: List<Item> = emptyList(),
        val needs_review: Boolean = false,
        val media: List<Media> = emptyList(),
        val weight_before_g: Double? = null,
        val weight_after_g: Double? = null,
        val message: String? = null,
    ) {
        val done get() = state == "DONE"
        val ended get() = state == "DONE" || state == "NOT_OPENED" || state == "FAILED"
    }

    /** Null = no answer. */
    suspend fun status(): Status?
    /** True = unlocked (or already open for this session); false = refused / no answer. */
    suspend fun open(request: OpenRequest): Pair<Boolean, String?>
    /** Null = no answer. */
    suspend fun session(id: String): Session?

    /** No cabinet set up: never ready, nothing opens. */
    object NotConnected : GrabController {
        override val description = "未设置开门柜识别系统"
        override val connected = false
        override suspend fun status(): Status? = null
        override suspend fun open(request: OpenRequest) = false to "no cabinet"
        override suspend fun session(id: String): Session? = null
    }

    class Http(private val baseUrl: String, private val token: String?) : GrabController {
        override val description = "开门柜 $baseUrl"
        override val connected = true

        override suspend fun status(): Status? = io {
            val (c, body) = call("GET", "/grab/v1/status", null, 3_000)
            if (c == 200) json.decodeFromString<Status>(body) else null
        }

        override suspend fun open(request: OpenRequest): Pair<Boolean, String?> = io {
            val (c, body) = call("POST", "/grab/v1/sessions", json.encodeToString(request), 5_000)
            val s = runCatching { json.decodeFromString<Session>(body) }.getOrNull()
            (c in 200..299 && s?.state != "FAILED") to s?.message
        } ?: (false to "no answer")

        override suspend fun session(id: String): Session? = io {
            val (c, body) = call("GET", "/grab/v1/sessions/" + java.net.URLEncoder.encode(id, "UTF-8"), null, 3_000)
            if (c == 200) json.decodeFromString<Session>(body).takeIf { it.session_id == id } else null
        }

        private suspend fun <T> io(block: () -> T?): T? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching(block).onFailure { Log.w(TAG, "$baseUrl: ${it.message}") }.getOrNull()
        }

        private fun call(method: String, path: String, body: String?, timeoutMs: Int): Pair<Int, String> {
            val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 3_000
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("Accept", "application/json")
                token?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                return code to text
            } finally {
                conn.disconnect()
            }
        }
    }

    companion object {
        private const val TAG = "GrabController"
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun prefs(context: Context) = context.getSharedPreferences("grab_controller", Context.MODE_PRIVATE)
        fun url(context: Context) = prefs(context).getString("url", "").orEmpty()
        fun token(context: Context) = prefs(context).getString("token", "").orEmpty()

        fun save(context: Context, url: String, token: String) {
            val u = url.trim().let { if (it.isBlank() || it.contains("://")) it else "http://$it" }
            prefs(context).edit().putString("url", u).putString("token", token.trim()).apply()
        }

        fun load(context: Context): GrabController {
            val url = url(context).takeIf { it.isNotBlank() } ?: return NotConnected
            return Http(url, token(context))
        }
    }
}
