package com.ringly.app.ai

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.random.Random

/**
 * Native Kotlin port of Gem CLI's zero-dependency BG3 WebChannel v8 protocol
 * (https://github.com/iolmoapp/gem — MIT).
 *
 * Talks directly to gemini.google.com & geminiweb-pa.clients6.google.com using
 * the user's Google session cookies (synced via Antigravitly/Paseo E2EE or pasted
 * locally in Android Keystore) so voice turns persist as real Gemini app chats
 * with multi-turn continuation and idle-reset support.
 */
object GemWebClient {

    const val GEM_ORIGIN = "https://gemini.google.com"
    const val GEM_DEFAULT_PA_HOST = "https://geminiweb-pa.clients6.google.com"
    const val GEM_GQL_SUB_SIGNATURE = "2//jkyLeqbh5nmFyM/1TSaWdaQv9jYNtCq858xN60Xi+M="
    const val GEM_GQL_OPERATION_NAME = "graphqlSubscriptionChatTransportSubscription"
    const val GEM_CHROME_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private val GEM_CLIENT_CAPABILITIES_IDS = intArrayOf(4, 33, 22, 6, 16, 19, 20, 38)
    private val TERMINAL_PHASES = setOf(
        "COMPLETED",
        "FAILED",
        "STOPPED",
        "HANDED_OFF",
        "REQUIRES_CLIENT_ACTION",
    )

    private val LEADING_CANNED_BOILERPLATE_RE = Regex(
        """^\s*(?:I['’]m having a hard time fulfilling your request\.\s*Can I help you with something else instead\?|I seem to be encountering an error\.\s*Can I try something else for you\?|I encountered an error doing what you asked\.\s*Could you try again\?(?:\s*I['’]ll need your permission to turn on the Workspace app\.)?|I['’]ll need your permission to turn on the Workspace app\.)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val MODE_CATEGORY_SPECS: Map<String, Pair<String, Int>> = mapOf(
        "auto" to ("MODE_CATEGORY_AUTO" to 4),
        "fast" to ("MODE_CATEGORY_FAST" to 1),
        "fast-dynamic" to ("MODE_CATEGORY_FAST_DYNAMIC_THINKING" to 5),
        "thinking" to ("MODE_CATEGORY_THINKING" to 2),
        "pro" to ("MODE_CATEGORY_PRO" to 3),
        "flash-lite" to ("MODE_CATEGORY_FLASH_LITE" to 6),
        "flash-plus" to ("MODE_CATEGORY_FLASH_PLUS" to 7),
        "ultra" to ("MODE_CATEGORY_ULTRA" to 8),
    )

    private val MODE_CATEGORY_INT_TO_ENUM: Map<Int, String> =
        MODE_CATEGORY_SPECS.values.associate { (name, num) -> num to name }

    private val MODE_CATEGORY_ENUM_TO_INT: Map<String, Int> =
        MODE_CATEGORY_SPECS.values.associate { (name, num) -> name to num }

    private val EFFORT_SPECS: Map<String, Pair<String, Int>> = mapOf(
        "auto" to ("THINKING_LEVEL_UNSPECIFIED" to 0),
        "unspecified" to ("THINKING_LEVEL_UNSPECIFIED" to 0),
        "low" to ("THINKING_LEVEL_STANDARD" to 1),
        "standard" to ("THINKING_LEVEL_STANDARD" to 1),
        "medium" to ("THINKING_LEVEL_MEDIUM" to 4),
        "high" to ("THINKING_LEVEL_EXTENDED" to 2),
        "extended" to ("THINKING_LEVEL_EXTENDED" to 2),
        "xhigh" to ("THINKING_LEVEL_EXTENDED" to 2),
        "max" to ("THINKING_LEVEL_EXTENDED" to 2),
        "deep" to ("THINKING_LEVEL_DEEP_THINK" to 3),
    )

    private val ITALIAN_WORDS = setOf(
        "che", "non", "sono", "come", "stanno", "gli", "agenti", "batteria", "passi",
        "oggi", "ciao", "grazie", "dimmi", "puoi", "per", "con", "nella", "della",
        "tutto", "bene", "fatto", "attivo", "questo", "questa", "ecco", "adesso",
        "ora", "quanti", "quanto", "quale", "dove", "quando", "perche", "anche",
        "molto", "ancora", "sempre", "niente", "nessuno", "mio", "mia", "stato",
        "anello", "battito", "cuore", "sonno", "ossigeno", "momento", "sì", "si",
    )

    private val ENGLISH_WORDS = setOf(
        "the", "and", "are", "you", "your", "how", "what", "where", "when", "why",
        "with", "from", "that", "this", "have", "has", "been", "working", "running",
        "idle", "agent", "agents", "battery", "steps", "today", "right", "now",
        "currently", "check", "tell", "please", "thanks", "thank", "yes", "not",
        "there", "here", "doing", "heart", "rate", "sleep", "ring", "status",
    )

    data class GemModelInfo(
        val id: String,
        val title: String,
        val description: String = title,
        val modeCategory: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("description", description)
            .put("mode_category", modeCategory)

        companion object {
            fun fromJson(o: JSONObject): GemModelInfo? {
                val id = o.optString("id", "").trim()
                val title = o.optString("title", "").trim()
                if (id.isEmpty() && title.isEmpty()) return null
                return GemModelInfo(
                    id = id.ifEmpty { title.lowercase() },
                    title = title.ifEmpty { id },
                    description = o.optString("description", title).ifBlank { title },
                    modeCategory = o.optString("mode_category", o.optString("category", "")).trim(),
                )
            }
        }
    }

    data class GemSessionState(
        val email: String,
        val authuser: String = "0",
        val bl: String,
        val apiKey: String,
        val fSid: String,
        val snlm0e: String,
        val serverToken: String,
        val pagePath: String = "/app",
        val agentSupported: Boolean = false,
        val accountLocale: String = "en",
        val rpcPrefix: String = "/_/BardChatUi",
        val paHost: String = GEM_DEFAULT_PA_HOST,
        val gqlSubSignature: String = GEM_GQL_SUB_SIGNATURE,
        val availableModels: List<GemModelInfo> = emptyList(),
        val syncedAtSec: Long = System.currentTimeMillis() / 1000L,
    ) {
        fun toJson(): JSONObject {
            val modelsArr = JSONArray()
            availableModels.forEach { modelsArr.put(it.toJson()) }
            return JSONObject()
                .put("logged_in", true)
                .put("synced_at", syncedAtSec)
                .put("email", email)
                .put("authuser", authuser)
                .put("bl", bl)
                .put("api_key", apiKey)
                .put("f_sid", fSid)
                .put("snlm0e", snlm0e)
                .put("server_token", serverToken)
                .put("page_path", pagePath)
                .put("agent_supported", agentSupported)
                .put("account_locale", accountLocale)
                .put("rpc_prefix", rpcPrefix)
                .put("pa_host", paHost)
                .put("gql_sub_signature", gqlSubSignature)
                .put("available_models", modelsArr)
        }

        companion object {
            fun fromJson(o: JSONObject?): GemSessionState? {
                if (o == null) return null
                val email = o.optString("email", "").trim().lowercase()
                val bl = o.optString("bl", "").trim()
                val snlm0e = o.optString("snlm0e", "").trim()
                if (bl.isEmpty() || snlm0e.isEmpty()) return null
                val arr = o.optJSONArray("available_models")
                val models = ArrayList<GemModelInfo>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i)?.let { GemModelInfo.fromJson(it) }
                        if (m != null) models.add(m)
                    }
                }
                val slot = o.optString("authuser", "0").trim().ifBlank { "0" }
                return GemSessionState(
                    email = email,
                    authuser = slot,
                    bl = bl,
                    apiKey = o.optString("api_key", "").trim(),
                    fSid = o.optString("f_sid", "").trim(),
                    snlm0e = snlm0e,
                    serverToken = o.optString("server_token", "").trim(),
                    pagePath = o.optString("page_path", "/app").ifBlank { "/app" },
                    agentSupported = o.optBoolean("agent_supported", false),
                    accountLocale = o.optString("account_locale", "en").ifBlank { "en" },
                    rpcPrefix = o.optString("rpc_prefix", if (slot == "0") "/_/BardChatUi" else "/u/$slot/_/BardChatUi"),
                    paHost = o.optString("pa_host", GEM_DEFAULT_PA_HOST).ifBlank { GEM_DEFAULT_PA_HOST },
                    gqlSubSignature = o.optString("gql_sub_signature", GEM_GQL_SUB_SIGNATURE).ifBlank { GEM_GQL_SUB_SIGNATURE },
                    availableModels = models,
                    syncedAtSec = o.optLong("synced_at", 0L),
                )
            }
        }
    }

    data class GemTurnResult(
        val ok: Boolean,
        val text: String,
        val spokenText: String,
        val language: String,
        val conversationId: String = "",
        val requestId: String = "",
        val responseId: String = "",
        val modelDisplay: String = "",
        val sessionExpired: Boolean = false,
        val error: String? = null,
    )

    internal data class ModelRouting(
        val modeId: String,
        val modeCatEnum: String,
        val modeCatNum: Int,
        val displayName: String,
    )

    internal data class FrameSnapshot(
        var phase: String = "",
        var isResponseComplete: Boolean = false,
        val errors: MutableList<JSONObject> = ArrayList(),
        var conversationId: String = "",
        var requestId: String = "",
        var responseId: String = "",
        var modelAttributionName: String = "",
        var text: String = "",
    )

    private data class HttpResult(
        val status: Int,
        val headers: Map<String, List<String>>,
        val text: String,
    ) {
        fun firstHeader(name: String): String {
            val hit = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            return hit?.value?.firstOrNull()?.trim().orEmpty()
        }

        fun setCookies(): List<String> =
            headers.entries.firstOrNull { it.key.equals("set-cookie", ignoreCase = true) }?.value ?: emptyList()
    }

    // --- Language detection & Markdown-to-speech cleaning ---

    fun detectLanguage(text: String, preferred: String = "auto"): String {
        if (preferred == "it" || preferred == "en") return preferred
        val lower = text.lowercase()
        var itScore = lower.count { it in "àèéìòù" } * 2
        var enScore = 0
        Regex("[\\p{L}]+").findAll(lower).forEach { m ->
            val w = m.value
            if (w in ITALIAN_WORDS) itScore += 1
            if (w in ENGLISH_WORDS) enScore += 1
        }
        return if (itScore > enScore && itScore >= 1) "it" else "en"
    }

    fun cleanForSpeech(markdown: String, maxChars: Int = 900): String {
        var s = markdown.trim()
        if (s.isEmpty()) return ""
        s = s.replace(Regex("<gem_tool_call_[a-f0-9]+>[\\s\\S]*?</gem_tool_call_[a-f0-9]+>", RegexOption.IGNORE_CASE), " ")
        s = s.replace(Regex("```[\\s\\S]*?```"), " ")
        s = s.replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
        s = s.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("(?m)^#{1,6}\\s+"), "")
        s = s.replace(Regex("(?m)^\\s*[-*•]\\s+"), "")
        s = s.replace(Regex("[*_`~>]"), "")
        s = s.replace(Regex("https?://\\S+"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.length <= maxChars) return s
        val cut = s.lastIndexOf('.', maxChars).takeIf { it > maxChars / 2 } ?: maxChars
        return s.substring(0, cut).trim()
    }

    // --- Cookie parsing, cURL extraction, rotation & SAPISIDHASH ---

    fun extractCookieHeaderFromInput(rawInput: String): String {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return ""
        val curlHeader = Regex("""(?:-H|--header)\s+(['"])\s*cookie:\s*([\s\S]*?)\1""", RegexOption.IGNORE_CASE).find(raw)
        if (curlHeader != null) {
            return curlHeader.groupValues[2].replace(Regex("\\r?\\n"), " ").trim()
        }
        val curlCookieFlag = Regex("""(?:-b|--cookie)\s+(['"])([\s\S]*?)\1""", RegexOption.IGNORE_CASE).find(raw)
        if (curlCookieFlag != null) {
            return curlCookieFlag.groupValues[2].replace(Regex("\\r?\\n"), " ").trim()
        }
        return raw.replace(Regex("^cookie:\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\r?\\n"), " ")
            .trim()
    }

    fun extractAuthuserFromRawInput(rawInput: String): String? {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return null
        Regex("""https?://gemini\.google\.com/u/(\d+)(?:/|[?#\s"'`]|$)""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it.toString() }
        Regex("""x-goog-authuser\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it.toString() }
        Regex("""[?&]authuser=(\d+)\b""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it.toString() }
        return null
    }

    fun parseCookieHeader(cookieHeader: String): LinkedHashMap<String, String> {
        val jar = LinkedHashMap<String, String>()
        for (part in cookieHeader.split(";")) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) jar[name] = value
        }
        return jar
    }

    fun hasSigningCookies(cookieHeader: String): Boolean {
        val jar = parseCookieHeader(cookieHeader)
        return !jar["SAPISID"].isNullOrBlank() ||
            !jar["__Secure-3PAPISID"].isNullOrBlank() ||
            !jar["__Secure-1PAPISID"].isNullOrBlank()
    }

    fun mergeCookieHeader(existingCookie: String, setCookies: List<String>): Pair<String, Boolean> {
        val jar = parseCookieHeader(existingCookie)
        var changed = false
        for (raw in setCookies) {
            val firstPair = raw.substringBefore(';').trim()
            val eq = firstPair.indexOf('=')
            if (eq <= 0) continue
            val name = firstPair.substring(0, eq).trim()
            val value = firstPair.substring(eq + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (jar[name] != value) {
                jar[name] = value
                changed = true
            }
        }
        val merged = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return merged to changed
    }

    fun buildSapisidAuthorizationHeader(
        cookie: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val jar = parseCookieHeader(cookie)
        val pairs = listOf(
            "SAPISIDHASH" to (jar["SAPISID"] ?: jar["__Secure-3PAPISID"]),
            "SAPISID1PHASH" to jar["__Secure-1PAPISID"],
            "SAPISID3PHASH" to jar["__Secure-3PAPISID"],
        )
        return pairs.mapNotNull { (scheme, secret) ->
            if (secret.isNullOrBlank()) null
            else "$scheme ${nowSec}_${sha1Hex("$nowSec $secret $GEM_ORIGIN")}"
        }.joinToString(" ")
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    // --- Protobuf varint builders for x-goog-ext-* headers ---

    private fun encodeVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value and 0xFFFFFFFFL
        while (v >= 0x80L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
        return out.toByteArray()
    }

    private fun pv(field: Int, value: Int): ByteArray =
        concatBytes(encodeVarint(((field shl 3) or 0).toLong()), encodeVarint(value.toLong()))

    private fun pb(field: Int, data: ByteArray): ByteArray =
        concatBytes(encodeVarint(((field shl 3) or 2).toLong()), encodeVarint(data.size.toLong()), data)

    private fun ps(field: Int, value: String): ByteArray =
        pb(field, value.toByteArray(Charsets.UTF_8))

    private fun pp(field: Int, values: IntArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (v in values) body.write(encodeVarint(v.toLong()))
        return pb(field, body.toByteArray())
    }

    private fun concatBytes(vararg arrays: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (a in arrays) out.write(a)
        return out.toByteArray()
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun buildGemExtHeaders(
        bl: String,
        turnId: String,
        locale: String = "en",
        timezone: String = TimeZone.getDefault().id.ifBlank { "UTC" },
        modeCategoryNum: Int = 0,
        thinkingLevelNum: Int = 0,
        modeId: String = "",
    ): Map<String, String> {
        val parts = ByteArrayOutputStream()
        parts.write(pv(1, 1))
        if (modeId.isNotEmpty()) parts.write(ps(5, modeId))
        parts.write(ps(7, locale.ifBlank { "en" }))
        parts.write(pp(9, GEM_CLIENT_CAPABILITIES_IDS))
        if (modeCategoryNum > 0) parts.write(pv(15, modeCategoryNum))
        if (thinkingLevelNum > 0) parts.write(pv(16, thinkingLevelNum))
        parts.write(ps(17, UUID.randomUUID().toString()))
        parts.write(pb(18, ps(1, bl)))
        parts.write(ps(28, timezone.ifBlank { "UTC" }))

        return linkedMapOf(
            "x-goog-ext-525001261-bin" to b64(parts.toByteArray()),
            "x-goog-ext-73010989-bin" to b64(pv(1, 0)),
            "x-goog-ext-525005358-bin" to b64(concatBytes(ps(1, turnId), pv(2, 1))),
            "x-goog-ext-73010990-bin" to b64(concatBytes(pv(1, 0), pv(2, 0), pv(3, 0))),
        )
    }

    private fun buildGemAuthHeaderLines(
        cookie: String,
        authuser: String,
        apiKey: String,
        serverToken: String,
    ): List<String> {
        val lines = ArrayList<String>()
        val sapisid = buildSapisidAuthorizationHeader(cookie)
        if (sapisid.isNotEmpty()) lines.add("Authorization:$sapisid")
        lines.add("X-Goog-AuthUser:$authuser")
        lines.add("X-Goog-Api-Key:$apiKey")
        lines.add("X-Client-Protocol:webchannel")
        if (serverToken.isNotEmpty()) lines.add("X-Server-Token:$serverToken")
        return lines
    }

    // --- HTTP helper ---

    private fun urlEncode(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun formEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    private fun wrapDecodedStream(stream: InputStream, contentEncoding: String?): InputStream {
        val enc = contentEncoding?.lowercase()?.trim().orEmpty()
        return when (enc) {
            "gzip" -> GZIPInputStream(stream)
            "deflate" -> InflaterInputStream(stream)
            else -> stream
        }
    }

    private fun httpRequest(
        urlStr: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        followRedirects: Boolean = false,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 20_000,
    ): HttpResult {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = followRedirects
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", GEM_CHROME_UA)
            setRequestProperty("Accept-Encoding", "gzip, deflate")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                val bytes = body.toByteArray(Charsets.UTF_8)
                setRequestProperty("Content-Length", bytes.size.toString())
                outputStream.use { it.write(bytes) }
            }
        }
        return try {
            val status = conn.responseCode
            val rawHeaders = LinkedHashMap<String, List<String>>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v != null) rawHeaders[k] = v
            }
            if (status in 300..399 && !followRedirects) {
                HttpResult(status, rawHeaders, "")
            } else {
                val rawStream = if (status in 200..299) conn.inputStream else conn.errorStream
                val text = if (rawStream != null) {
                    wrapDecodedStream(rawStream, conn.contentEncoding).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    ""
                }
                HttpResult(status, rawHeaders, text)
            }
        } finally {
            conn.disconnect()
        }
    }

    // --- Cookie rotation & WIZ_global_data session sync ---

    fun rotateGoogleCookies(cookie: String): Pair<Boolean, String> {
        if (cookie.isBlank()) return false to cookie
        return runCatching {
            val res = httpRequest(
                urlStr = "https://accounts.google.com/RotateCookies",
                method = "POST",
                headers = mapOf(
                    "Cookie" to cookie,
                    "Content-Type" to "application/json",
                    "Origin" to "https://accounts.google.com",
                    "Referer" to "https://accounts.google.com/",
                ),
                body = """[000,"-000000000000000000"]""",
                followRedirects = false,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 12_000,
            )
            if (res.status !in 200..299) return@runCatching false to cookie
            val (merged, _) = mergeCookieHeader(cookie, res.setCookies())
            true to merged
        }.getOrDefault(false to cookie)
    }

    private fun readWizJsonString(wiz: String, key: String): String {
        val m = Regex(""""$key"\s*:\s*("(?:[^"\\]|\\.)*")""").find(wiz) ?: return ""
        return runCatching {
            JSONArray("[${m.groupValues[1]}]").getString(0).trim()
        }.getOrDefault("")
    }

    internal data class WizData(
        val email: String,
        val reportedSlot: String?,
        val snlm0e: String,
        val bl: String,
        val fSid: String,
        val apiKey: String,
        val serverToken: String,
        val paHost: String,
        val locale: String,
    )

    internal fun parseFullWizData(html: String): WizData {
        val idx = html.indexOf("WIZ_global_data")
        val wiz = if (idx >= 0) html.substring(idx, (idx + 400_000).coerceAtMost(html.length)) else html
        val reportedSlot = Regex(""""QrtxK"\s*:\s*"?(\d+)"?""").find(wiz)?.groupValues?.getOrNull(1)
            ?.toIntOrNull()?.toString()
        val paHost = readWizJsonString(wiz, "GK6dn").trimEnd('/').ifEmpty { GEM_DEFAULT_PA_HOST }
        val locale = readWizJsonString(wiz, "TuX5cc").ifEmpty { "en" }
        return WizData(
            email = readWizJsonString(wiz, "oPEP7c"),
            reportedSlot = reportedSlot,
            snlm0e = readWizJsonString(wiz, "SNlM0e"),
            bl = readWizJsonString(wiz, "cfb2h"),
            fSid = readWizJsonString(wiz, "FdrFJe"),
            apiKey = readWizJsonString(wiz, "d2zJAe"),
            serverToken = readWizJsonString(wiz, "PI9WOb"),
            paHost = paHost,
            locale = locale,
        )
    }

    /**
     * Matches Antigravitly / Paseo Gemini harness display naming:
     * "Neon" -> "Gemini Neon", "Helium" -> "Gemini Helium", "Auto" -> "Auto".
     * Also heals legacy cached numeric titles (e.g. "140") from their description.
     */
    fun formatGeminiDisplayName(rawTitle: String, fallbackDesc: String = ""): String {
        val t = rawTitle.trim()
        val d = fallbackDesc.trim()
        val candidate = when {
            t.isNotEmpty() && !t.all { it.isDigit() } -> t
            d.equals("Adapts to your needs", ignoreCase = true) || d.contains("adapts", ignoreCase = true) -> "Auto"
            d.isNotEmpty() && d.length <= 24 && !d.contains(" ") -> d
            else -> "Auto"
        }
        if (candidate.equals("auto", ignoreCase = true) || candidate.equals("gemini auto", ignoreCase = true)) {
            return "Auto"
        }
        if (candidate.startsWith("gemini ", ignoreCase = true) || candidate.equals("gemini", ignoreCase = true)) {
            return candidate
        }
        return "Gemini $candidate"
    }

    /**
     * Parses Google BardChatUi `otAQ7b` payload (`data[15]`) exactly like Gem CLI / Antigravitly:
     * each item is `[id, title, description, ..., item[17] = modeCategoryInt]`.
     */
    internal fun parseOtAq7bModels(payload: JSONArray): List<GemModelInfo> {
        val list = payload.optJSONArray(15) ?: return emptyList()
        val out = ArrayList<GemModelInfo>()
        val seenIds = HashSet<String>()
        for (i in 0 until list.length()) {
            val item = list.optJSONArray(i) ?: continue
            if (item.length() < 3) continue
            val id = item.optString(0, "").trim()
            if (id.isEmpty() || !seenIds.add(id)) continue
            val rawTitle = item.optString(1, "").trim()
            val rawDesc = item.optString(2, "").trim()
            val catNum = if (!item.isNull(17)) item.optInt(17, -1) else -1
            val modeCat = MODE_CATEGORY_INT_TO_ENUM[catNum].orEmpty()
            val displayName = formatGeminiDisplayName(rawTitle, rawDesc)
            out.add(
                GemModelInfo(
                    id = id,
                    title = displayName,
                    description = rawDesc.ifBlank { displayName },
                    modeCategory = modeCat,
                ),
            )
        }
        return out
    }

    fun fetchGemAvailableModels(
        cookie: String,
        authuser: String,
        bl: String,
        fSid: String,
        snlm0e: String,
        rpcPrefix: String,
    ): List<GemModelInfo> {
        val prefix = rpcPrefix.ifBlank { if (authuser == "0") "/_/BardChatUi" else "/u/$authuser/_/BardChatUi" }
        val reqid = ((System.currentTimeMillis() % 900_000L) + 100_000L).toString()
        val qs = formEncode(
            linkedMapOf(
                "rpcids" to "otAQ7b",
                "source-path" to "/app",
                "bl" to bl,
                "f.sid" to fSid,
                "hl" to "en-US",
                "_reqid" to reqid,
                "rt" to "c",
            ),
        )
        val fReq = """[[["otAQ7b","[]",null,"generic"]]]"""
        val body = formEncode(linkedMapOf("f.req" to fReq, "at" to snlm0e))
        val res = runCatching {
            httpRequest(
                urlStr = "$GEM_ORIGIN$prefix/data/batchexecute?$qs",
                method = "POST",
                headers = mapOf(
                    "Cookie" to cookie,
                    "X-Goog-AuthUser" to authuser,
                    "Origin" to GEM_ORIGIN,
                    "Referer" to "$GEM_ORIGIN/",
                    "X-Same-Domain" to "1",
                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                ),
                body = body,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 12_000,
            )
        }.getOrNull() ?: return emptyList()
        if (res.status != 200) return emptyList()

        val cleaned = res.text.replaceFirst(Regex("""^\s*\)\]\}'\s*"""), "")
        for (rawLine in cleaned.lines()) {
            val line = rawLine.trim()
            if (!line.startsWith("[")) continue
            val parsed = runCatching { JSONArray(line) }.getOrNull() ?: continue
            for (i in 0 until parsed.length()) {
                val item = parsed.optJSONArray(i) ?: continue
                if (item.optString(0) == "wrb.fr" && item.optString(1) == "otAQ7b") {
                    val inner = item.optString(2, "")
                    if (inner.startsWith("[")) {
                        val payload = runCatching { JSONArray(inner) }.getOrNull()
                        if (payload != null) {
                            val models = parseOtAq7bModels(payload)
                            if (models.isNotEmpty()) return models
                        }
                    }
                }
            }
        }
        return emptyList()
    }

    data class SyncResult(
        val ok: Boolean,
        val state: GemSessionState? = null,
        val updatedCookie: String = "",
        val error: String? = null,
    )

    fun syncGeminiSessionState(cookie: String, slot: String = "0"): SyncResult {
        val cleanCookie = extractCookieHeaderFromInput(cookie)
        if (cleanCookie.isBlank() || !hasSigningCookies(cleanCookie)) {
            return SyncResult(false, error = "Missing Google session cookies — sync from Paseo or paste Cookie/cURL")
        }
        val authuser = (slot.trim().toIntOrNull() ?: 0).coerceAtLeast(0).toString()
        val basePrefix = if (authuser == "0") "" else "/u/$authuser"
        val reqHeaders = mapOf(
            "Cookie" to cleanCookie,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
        )

        var activeCookie = cleanCookie
        var html = ""
        var pagePath = "/app"
        var agentSupported = false

        val agentRes = runCatching {
            httpRequest("$GEM_ORIGIN$basePrefix/agent", headers = reqHeaders, followRedirects = false)
        }.getOrNull()
        if (agentRes != null && agentRes.status == 200 && agentRes.text.contains("WIZ_global_data")) {
            html = agentRes.text
            pagePath = "/agent"
            agentSupported = true
            activeCookie = mergeCookieHeader(activeCookie, agentRes.setCookies()).first
        } else {
            val appRes = runCatching {
                httpRequest("$GEM_ORIGIN$basePrefix/app", headers = reqHeaders, followRedirects = false)
            }.getOrElse { err ->
                return SyncResult(false, updatedCookie = activeCookie, error = "Network error: ${err.message}")
            }
            if (appRes.status in 300..399) {
                return SyncResult(false, updatedCookie = activeCookie, error = "Gemini session expired — refresh from Paseo or paste fresh Cookie")
            }
            html = appRes.text
            activeCookie = mergeCookieHeader(activeCookie, appRes.setCookies()).first
        }

        val wiz = parseFullWizData(html)
        if (wiz.email.isEmpty() || wiz.snlm0e.isEmpty() || wiz.bl.isEmpty()) {
            return SyncResult(false, updatedCookie = activeCookie, error = "Gemini session expired or not signed in")
        }
        val confirmedSlot = wiz.reportedSlot ?: authuser
        val rpcPrefix = if (confirmedSlot == "0") "/_/BardChatUi" else "/u/$confirmedSlot/_/BardChatUi"
        val models = fetchGemAvailableModels(
            cookie = activeCookie,
            authuser = confirmedSlot,
            bl = wiz.bl,
            fSid = wiz.fSid,
            snlm0e = wiz.snlm0e,
            rpcPrefix = rpcPrefix,
        )
        val state = GemSessionState(
            email = wiz.email.lowercase(),
            authuser = confirmedSlot,
            bl = wiz.bl,
            apiKey = wiz.apiKey,
            fSid = wiz.fSid,
            snlm0e = wiz.snlm0e,
            serverToken = wiz.serverToken,
            pagePath = pagePath,
            agentSupported = agentSupported,
            accountLocale = wiz.locale.ifBlank { "en" },
            rpcPrefix = rpcPrefix,
            paHost = wiz.paHost,
            availableModels = models,
            syncedAtSec = System.currentTimeMillis() / 1000L,
        )
        return SyncResult(true, state = state, updatedCookie = activeCookie)
    }

    // --- Model resolution & WebChannel frame parsing ---

    internal fun resolveModelRouting(requestedModel: String?, state: GemSessionState): ModelRouting {
        val models = state.availableModels
        val raw = requestedModel?.trim().orEmpty()
        val lower = raw.lowercase()
            .replace(Regex("^(?:gemini|antigravitly)[/:]"), "")
            .replace(Regex("^gemini(?:[- ]4)?[- ]"), "")
        val hex16 = Regex("^[a-f0-9]{16}$", RegexOption.IGNORE_CASE)

        fun pickRecord(rec: GemModelInfo): ModelRouting {
            val catEnum = rec.modeCategory.ifBlank { "MODE_CATEGORY_AUTO" }
            return ModelRouting(
                modeId = if (hex16.matches(rec.id)) rec.id else "",
                modeCatEnum = catEnum,
                modeCatNum = MODE_CATEGORY_ENUM_TO_INT[catEnum] ?: 4,
                displayName = rec.title.ifBlank { rec.description.ifBlank { raw.ifBlank { "Gemini" } } },
            )
        }

        if (raw.isNotEmpty() && hex16.matches(raw)) {
            val exact = models.firstOrNull { it.id.equals(raw, ignoreCase = true) }
            return if (exact != null) pickRecord(exact)
            else ModelRouting(raw, "MODE_CATEGORY_PRO", 3, raw)
        }

        if (lower.isNotEmpty()) {
            val byTitle = models.firstOrNull {
                val t = it.title.lowercase()
                t == lower || t.contains(lower) || lower.contains(t)
            }
            if (byTitle != null) return pickRecord(byTitle)

            val spec = MODE_CATEGORY_SPECS[lower]
            if (spec != null) {
                val byCat = models.firstOrNull { it.modeCategory == spec.first }
                if (byCat != null) return pickRecord(byCat)
                return ModelRouting("", spec.first, spec.second, raw)
            }
        }

        if (models.isNotEmpty()) return pickRecord(models.first())
        return ModelRouting("", "MODE_CATEGORY_AUTO", 4, raw.ifBlank { "Gemini Auto" })
    }

    private fun stripLeadingCannedBoilerplate(text: String): String {
        var cur = text
        while (true) {
            val m = LEADING_CANNED_BOILERPLATE_RE.find(cur) ?: break
            cur = cur.substring(m.range.last + 1)
        }
        return cur
    }

    private fun extractAstText(node: Any?, out: MutableList<String>, depth: Int = 0) {
        if (depth > 14 || node == null) return
        when (node) {
            is String -> out.add(node)
            is JSONArray -> {
                for (i in 0 until node.length()) extractAstText(node.opt(i), out, depth + 1)
            }
            is JSONObject -> {
                val t = node.optString("text", "")
                if (t.isNotEmpty()) out.add(t)
                val md = node.optString("markdown", "")
                if (md.isNotEmpty()) out.add(md)
                for (k in listOf("constrainedChildren", "children", "nodes", "parts", "elements")) {
                    if (node.has(k)) extractAstText(node.opt(k), out, depth + 1)
                }
            }
        }
    }

    internal fun extractGemFrameSnapshot(item: JSONObject): FrameSnapshot {
        val snap = FrameSnapshot()
        item.optJSONArray("errors")?.let { arr ->
            for (i in 0 until arr.length()) {
                val e = arr.opt(i)
                when (e) {
                    is JSONObject -> snap.errors.add(e)
                    is String -> if (e.isNotBlank()) snap.errors.add(JSONObject().put("message", e.trim()))
                }
            }
        }
        item.optJSONObject("error")?.let { snap.errors.add(it) }

        val gen = item.optJSONObject("data")?.optJSONObject("generate") ?: return snap
        snap.phase = gen.optString("phase", "")
        gen.optJSONObject("error")?.let { snap.errors.add(it) }
        gen.optString("conversationId", "").takeIf { it.isNotEmpty() }?.let { snap.conversationId = it }
        gen.optString("requestId", "").takeIf { it.isNotEmpty() }?.let { snap.requestId = it }

        val turn = gen.optJSONObject("turn") ?: return snap
        turn.optJSONObject("currentTurnIdentifiers")?.let { cti ->
            cti.optString("conversationId", "").takeIf { it.isNotEmpty() }?.let { snap.conversationId = it }
            cti.optString("requestId", "").takeIf { it.isNotEmpty() }?.let { snap.requestId = it }
            cti.optString("responseId", "").takeIf { it.isNotEmpty() }?.let { snap.responseId = it }
        }

        val resp = turn.optJSONObject("response") ?: turn
        resp.optString("selectedResponseId", "").takeIf { it.isNotEmpty() }?.let { snap.responseId = it }
        resp.optString("modelAttributionName", "").trim().takeIf { it.isNotEmpty() }?.let { snap.modelAttributionName = it }

        val mrList = resp.optJSONArray("modelResponses")
        var chosen: JSONObject? = null
        if (mrList != null && mrList.length() > 0) {
            val selId = resp.optString("selectedResponseId", "")
            if (selId.isNotEmpty()) {
                for (i in 0 until mrList.length()) {
                    val m = mrList.optJSONObject(i)
                    if (m != null && m.optString("responseId") == selId) {
                        chosen = m
                        break
                    }
                }
            }
            if (chosen == null) chosen = mrList.optJSONObject(0)
        }

        if (chosen != null) {
            if (snap.responseId.isEmpty()) {
                chosen.optString("responseId", "").takeIf { it.isNotEmpty() }?.let { snap.responseId = it }
            }
            if (chosen.optJSONObject("completeness")?.optString("state") == "STATE_COMPLETE") {
                snap.isResponseComplete = true
            }
            val rawText = extractResponseText(chosen)
            if (rawText.isNotEmpty()) {
                snap.text = stripLeadingCannedBoilerplate(rawText)
            }
        }

        if (snap.text.isEmpty()) {
            val spr = resp.optJSONObject("selectedParsedResponse")
            val children = spr?.optJSONArray("constrainedChildren")
            if (children != null) {
                val parts = ArrayList<String>()
                extractAstText(children, parts)
                val joined = parts.joinToString("").trim()
                if (joined.isNotEmpty()) snap.text = stripLeadingCannedBoilerplate(joined)
            }
        }
        return snap
    }

    private fun extractResponseText(chosen: JSONObject): String {
        val md = chosen.opt("markdownResponse")
        when (md) {
            is String -> if (md.isNotBlank()) return md
            is JSONObject -> md.optString("text", "").takeIf { it.isNotBlank() }?.let { return it }
        }
        val tr = chosen.opt("textResponse")
        when (tr) {
            is String -> if (tr.isNotBlank()) return tr
            is JSONObject -> tr.optString("text", "").takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    internal fun parseWebChannelFrames(buf: String): Pair<List<JSONArray>, String> {
        val frames = ArrayList<JSONArray>()
        var pos = 0
        val n = buf.length
        while (pos < n) {
            while (pos < n && (buf[pos] == ' ' || buf[pos] == '\t' || buf[pos] == '\r' || buf[pos] == '\n')) pos++
            if (pos >= n) break

            if (buf[pos] in '0'..'9') {
                val nl = buf.indexOf('\n', pos)
                if (nl == -1) break
                val line = buf.substring(pos, nl).trim()
                if (line.all { it in '0'..'9' }) {
                    pos = nl + 1
                    continue
                }
            }

            if (buf[pos] != '[') {
                val nl = buf.indexOf('\n', pos)
                if (nl == -1) break
                pos = nl + 1
                continue
            }

            var depth = 0
            var inString = false
            var escaped = false
            var end = -1
            for (i in pos until n) {
                val ch = buf[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inString = false
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) {
                                end = i + 1
                                break
                            }
                        }
                    }
                }
            }
            if (end == -1) break
            runCatching { JSONArray(buf.substring(pos, end)) }.getOrNull()?.let { frames.add(it) }
            pos = end
        }
        return frames to buf.substring(pos)
    }

    // --- BG3 WebChannel v8 streaming turn (persists chat & supports multi-turn conversationId) ---

    fun streamGemTurn(
        prompt: String,
        state: GemSessionState,
        cookie: String,
        modelId: String = "auto",
        effort: String = "high",
        conversationId: String? = null,
        languageHint: String = "auto",
        onTextDelta: ((accumulated: String) -> Unit)? = null,
    ): GemTurnResult {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            return GemTurnResult(false, "", "", "en", error = "Empty prompt")
        }

        val authuser = (state.authuser.trim().toIntOrNull() ?: 0).coerceAtLeast(0).toString()
        val paHost = state.paHost.trimEnd('/').ifEmpty { GEM_DEFAULT_PA_HOST }
        val endpoint = "$paHost/v1/executeGraphqlStream"
        val authuserQs = if (authuser != "0") "&authuser=${urlEncode(authuser)}" else ""

        val modelInfo = resolveModelRouting(modelId, state)
        val effortKey = effort.trim().lowercase().ifEmpty { "high" }
        val (thinkingEnum, thinkingNum) = EFFORT_SPECS[effortKey] ?: ("THINKING_LEVEL_EXTENDED" to 2)
        val useRemy = state.agentSupported
        val featureEnum = if (useRemy) "FEATURE_MODE_REMY" else ""
        val turnId = UUID.randomUUID().toString()
        val locale = state.accountLocale.ifBlank { "en" }
        val timezone = TimeZone.getDefault().id.ifBlank { "UTC" }

        val extHeaders = buildGemExtHeaders(
            bl = state.bl,
            turnId = turnId,
            locale = locale,
            timezone = timezone,
            modeCategoryNum = modelInfo.modeCatNum,
            thinkingLevelNum = thinkingNum,
            modeId = modelInfo.modeId,
        )
        val authHdrLines = buildGemAuthHeaderLines(cookie, authuser, state.apiKey, state.serverToken)
        val initHdrLines = buildList {
            addAll(authHdrLines)
            add("X-WebChannel-Content-Type:application/json")
            extHeaders.forEach { (k, v) -> add("$k:$v") }
        }
        val encodedAuthHdrs = urlEncode(authHdrLines.joinToString("") { "$it\r\n" })
        val encodedInitHdrs = urlEncode(initHdrLines.joinToString("") { "$it\r\n" })

        val identifiersObj = JSONObject()
        val existingConv = conversationId?.trim().orEmpty()
        if (existingConv.isNotEmpty()) {
            // Empirically verified on BG3 WebChannel v8: passing conversationId alone continues
            // the exact same Gemini conversation with server-side memory (including responseId yields 1061).
            identifiersObj.put("conversationId", existingConv)
        }

        val reqObj = JSONObject()
            .put("query", JSONObject().put("text", cleanPrompt).put("isZeroStatePrompt", false))
            .put("enableTokenStreaming", true)
            .put("disableQuiz", false)
            .put("clientCapabilities", JSONArray().put("AST").put("MULTI_MODE_PICKER"))
            .put("isAgentChat", featureEnum.isNotEmpty())
            .put("clientTurnId", turnId)
            .put("identifiers", identifiersObj)
        if (featureEnum.isNotEmpty()) reqObj.put("userSelectedFeatureMode", featureEnum)
        if (modelInfo.modeId.isNotEmpty()) reqObj.put("requestedModeId", modelInfo.modeId)
        if (modelInfo.modeCatEnum != "MODE_CATEGORY_UNSPECIFIED") {
            reqObj.put("requestedModeCategory", modelInfo.modeCatEnum)
        }
        if (thinkingEnum != "THINKING_LEVEL_UNSPECIFIED") {
            reqObj.put("requestedThinkingLevel", thinkingEnum)
        }

        val clientMeta = JSONObject()
            .put("locale", locale)
            .put("requestSource", "SOURCE_UNSPECIFIED")
            .put("turnId", turnId)
        if (modelInfo.modeId.isNotEmpty()) clientMeta.put("modeId", modelInfo.modeId)

        val req0 = JSONObject().put(
            "sessionRequest",
            JSONObject().put(
                "initialRequest",
                JSONObject()
                    .put("clientSessionTimeUsec", "0")
                    .put("clientMetadata", clientMeta)
                    .put(
                        "sessionStart",
                        JSONObject().put(
                            "bard",
                            JSONObject()
                                .put("requestTemplate", reqObj)
                                .put("interactionMode", "BARD_INTERACTION_MODE_CLASSIC"),
                        ),
                    ),
            ),
        ).toString()

        val variables = JSONObject()
            .put("input", JSONObject().put("request", reqObj).put("clientTurnId", turnId))
            .put("turnConnections", JSONArray())
            .put("sidebarConnections", JSONArray())
            .put("isAgentDirectMessage", false)

        val req1 = JSONObject().put(
            "start",
            JSONObject()
                .put("subscriptionId", "1")
                .put("persistedQueryId", state.gqlSubSignature.ifBlank { GEM_GQL_SUB_SIGNATURE })
                .put("operationName", GEM_GQL_OPERATION_NAME)
                .put("variablesJson", variables.toString()),
        ).toString()

        val baseRid = 10_000 + Random.nextInt(79_000)
        val baseHeaders = mapOf(
            "Origin" to GEM_ORIGIN,
            "Referer" to "$GEM_ORIGIN/",
            "Cookie" to cookie,
        )
        val formHeaders = baseHeaders + ("Content-Type" to "application/x-www-form-urlencoded")

        val handshakeUrl =
            "$endpoint?VER=8&RID=$baseRid&CVER=22&X-HTTP-Session-Id=gsessionid&%24httpHeaders=$encodedInitHdrs&t=1$authuserQs"
        val hs = runCatching {
            httpRequest(handshakeUrl, method = "POST", headers = formHeaders, body = "count=0")
        }.getOrElse { err ->
            return GemTurnResult(false, "", "", "en", error = "Handshake error: ${err.message}")
        }
        if (hs.status == 401 || hs.status == 403) {
            return GemTurnResult(false, "", "", "en", sessionExpired = true, error = "Gemini session expired (HTTP ${hs.status})")
        }
        val gsid = hs.firstHeader("x-http-session-id")
        val sid = Regex(""""c","([^"]+)"""").find(hs.text)?.groupValues?.getOrNull(1).orEmpty()
        if (gsid.isEmpty() || sid.isEmpty()) {
            return GemTurnResult(false, "", "", "en", error = "Gemini handshake failed (HTTP ${hs.status})")
        }

        val backUrl =
            "$endpoint?gsessionid=${urlEncode(gsid)}&VER=8&RID=rpc&SID=${urlEncode(sid)}&AID=0&CI=0&TYPE=xmlhttp&%24httpHeaders=$encodedAuthHdrs&t=1$authuserQs"
        val fwdUrl =
            "$endpoint?gsessionid=${urlEncode(gsid)}&VER=8&SID=${urlEncode(sid)}&RID=${baseRid + 1}&AID=0&%24httpHeaders=$encodedAuthHdrs&t=1$authuserQs"
        val fwdBody = "count=2&ofs=0&req0___data__=${urlEncode(req0)}&req1___data__=${urlEncode(req1)}"

        var bestText = ""
        var outConvId = existingConv
        var outReqId = ""
        var outRespId = ""
        var modelDisplay = modelInfo.displayName
        val allErrors = ArrayList<JSONObject>()
        var sawTerminal = false
        var sawResponseComplete = false
        var sawAuthError = false

        fun inspectStatusError(obj: JSONObject): Boolean {
            val sm = obj.optJSONObject("__sm__") ?: return false
            fun walk(node: Any?) {
                when (node) {
                    is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
                    is JSONObject -> {
                        node.optJSONObject("error")?.let { errObj ->
                            allErrors.add(errObj)
                            val code = errObj.optInt("code", 0)
                            if (code == 401 || code == 403 || code == 1061) sawAuthError = true
                            sawTerminal = true
                        }
                    }
                }
            }
            walk(sm.opt("status"))
            return true
        }

        fun consumeFrames(frames: List<JSONArray>) {
            for (frame in frames) {
                for (i in 0 until frame.length()) {
                    val entry = frame.optJSONArray(i) ?: continue
                    if (entry.length() < 2) continue
                    val payloadAny = entry.opt(1)
                    if (payloadAny is JSONObject) {
                        inspectStatusError(payloadAny)
                        continue
                    }
                    val payload = payloadAny as? JSONArray ?: continue
                    if (payload.length() == 1 && payload.optString(0) == "close") {
                        sawTerminal = true
                        continue
                    }
                    for (j in 0 until payload.length()) {
                        val obj = payload.optJSONObject(j) ?: continue
                        if (inspectStatusError(obj)) continue
                        if (obj.has("complete")) sawTerminal = true
                        val payloadJson = obj.optJSONObject("event")?.optString("payloadJson", "").orEmpty()
                        if (payloadJson.isEmpty()) continue
                        val parsedObj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: continue
                        val snap = extractGemFrameSnapshot(parsedObj)
                        if (snap.conversationId.isNotEmpty()) outConvId = snap.conversationId
                        if (snap.requestId.isNotEmpty()) outReqId = snap.requestId
                        if (snap.responseId.isNotEmpty()) outRespId = snap.responseId
                        if (snap.modelAttributionName.isNotEmpty()) modelDisplay = snap.modelAttributionName
                        if (snap.errors.isNotEmpty()) {
                            allErrors.addAll(snap.errors)
                            for (errRec in snap.errors) {
                                val code = errRec.optInt("code", 0)
                                val msg = errRec.optString("message", "").lowercase()
                                if (code == 401 || code == 403 || code == 1061 || msg.contains("does not have permission")) {
                                    sawAuthError = true
                                }
                            }
                            sawTerminal = true
                        }
                        if (snap.phase in TERMINAL_PHASES) sawTerminal = true
                        if (snap.isResponseComplete) sawResponseComplete = true
                        else if (snap.phase == "STREAMING" && snap.text.length > bestText.length) {
                            sawResponseComplete = false
                        }
                        if (snap.text.length > bestText.length) {
                            bestText = snap.text
                            onTextDelta?.invoke(bestText)
                        }
                    }
                }
            }
        }

        val backConnRef = AtomicReference<HttpURLConnection?>()
        val fwdDispatched = AtomicBoolean(false)
        val fwdError = AtomicReference<String?>(null)
        val fwdAuthExpired = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)

        fun dispatchForward() {
            if (!fwdDispatched.compareAndSet(false, true)) return
            Thread({
                val r = runCatching {
                    httpRequest(fwdUrl, method = "POST", headers = formHeaders, body = fwdBody)
                }.getOrElse { err ->
                    fwdError.set("Forward error: ${err.message}")
                    runCatching { backConnRef.get()?.disconnect() }
                    return@Thread
                }
                if (r.status == 401 || r.status == 403) {
                    fwdAuthExpired.set(true)
                    fwdError.set("Gemini rejected auth (HTTP ${r.status})")
                    runCatching { backConnRef.get()?.disconnect() }
                } else if (r.status !in 200..299) {
                    fwdError.set("Gemini forward failed (HTTP ${r.status})")
                    runCatching { backConnRef.get()?.disconnect() }
                }
            }, "RinglyGemForward").start()
        }

        // Open backchannel GET stream, then dispatch forward POST once headers arrive (or after 200ms).
        val readerThread = Thread({
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(backUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 90_000
                    setRequestProperty("User-Agent", GEM_CHROME_UA)
                    baseHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                backConnRef.set(conn)
                val status = conn.responseCode
                if (status == 401 || status == 403) {
                    sawAuthError = true
                    fwdError.set("Gemini stream rejected auth (HTTP $status)")
                    return@Thread
                }
                dispatchForward()

                val inp = BufferedInputStream(wrapDecodedStream(conn.inputStream, conn.contentEncoding), 8192)
                val chunkBuf = ByteArray(4096)
                var textBuf = ""
                while (true) {
                    val read = inp.read(chunkBuf)
                    if (read <= 0) break
                    textBuf += String(chunkBuf, 0, read, Charsets.UTF_8)
                    val (frames, rem) = parseWebChannelFrames(textBuf)
                    textBuf = rem
                    if (frames.isNotEmpty()) {
                        consumeFrames(frames)
                        if (sawTerminal && (sawResponseComplete || bestText.isNotBlank() || allErrors.isNotEmpty())) {
                            break
                        }
                        if (sawResponseComplete && bestText.isNotBlank()) {
                            break
                        }
                    }
                }
                if (textBuf.isNotBlank()) {
                    consumeFrames(parseWebChannelFrames(textBuf).first)
                }
            } catch (err: Throwable) {
                if (!sawTerminal && !sawResponseComplete && bestText.isBlank() && fwdError.get() == null) {
                    fwdError.set(err.message ?: err.javaClass.simpleName)
                }
            } finally {
                runCatching { conn?.disconnect() }
                doneLatch.countDown()
            }
        }, "RinglyGemBackchannel")
        readerThread.start()

        // Fallback trigger so forward POST fires even if server holds backchannel headers until request arrives.
        Thread({
            Thread.sleep(220L)
            if (doneLatch.count > 0) dispatchForward()
        }, "RinglyGemFwdKick").start()

        val completed = doneLatch.await(95, TimeUnit.SECONDS)
        if (!completed) {
            runCatching { backConnRef.get()?.disconnect() }
            if (bestText.isBlank()) {
                return GemTurnResult(false, "", "", "en", error = "Gemini Assistant timed out")
            }
        }

        if ((sawAuthError || fwdAuthExpired.get()) && bestText.isBlank()) {
            return GemTurnResult(
                ok = false,
                text = "",
                spokenText = "",
                language = "en",
                sessionExpired = true,
                error = "Gemini session expired — refresh from Paseo or paste fresh Cookie",
            )
        }
        val fErr = fwdError.get()
        if (bestText.isBlank()) {
            val upstreamMsg = allErrors.firstOrNull()?.optString("message", "").orEmpty()
            return GemTurnResult(
                ok = false,
                text = "",
                spokenText = "",
                language = "en",
                error = upstreamMsg.ifBlank { fErr ?: "Empty Gemini response" },
            )
        }

        val lang = detectLanguage(bestText, languageHint)
        val spoken = cleanForSpeech(bestText)
        return GemTurnResult(
            ok = true,
            text = bestText.trim(),
            spokenText = spoken.ifBlank { bestText.trim() },
            language = lang,
            conversationId = outConvId,
            requestId = outReqId,
            responseId = outRespId,
            modelDisplay = modelDisplay,
        )
    }

    fun chatUrl(conversationId: String, authuser: String = "0"): String {
        val cleanId = conversationId.trim().removePrefix("c_")
        val prefix = if (authuser == "0" || authuser.isBlank()) "" else "/u/$authuser"
        return if (cleanId.isNotEmpty()) "$GEM_ORIGIN$prefix/app/$cleanId" else "$GEM_ORIGIN$prefix/app"
    }

    /**
     * Permanently deletes a Gemini Web conversation via BardChatUi `GzXR5e` batchexecute
     * (exact port of Gem CLI protocol.mjs deleteGeminiWebConversation).
     */
    fun deleteGeminiWebConversation(
        conversationId: String,
        cookie: String,
        slot: String = "0",
        snlm0e: String = "",
        bl: String = "",
        fSid: String = "",
        rpcPrefix: String = "",
        sourcePath: String = "/app",
    ): Boolean {
        val cleanId = conversationId.trim()
        if (!Regex("^c_[0-9a-f]{8,}$", RegexOption.IGNORE_CASE).matches(cleanId)) return false
        if (cookie.isBlank()) return false

        val authuser = (slot.trim().toIntOrNull() ?: 0).coerceAtLeast(0).toString()
        val defaultPrefix = if (authuser == "0") "" else "/u/$authuser"
        val prefix = rpcPrefix.trim().ifEmpty { "$defaultPrefix/_/BardChatUi" }
        val reqid = ((System.currentTimeMillis() % 900_000L) + 100_000L).toString()
        val qsParams = linkedMapOf(
            "rpcids" to "GzXR5e",
            "source-path" to sourcePath.ifBlank { "/app" },
            "hl" to "en-US",
            "_reqid" to reqid,
            "rt" to "c",
        )
        if (bl.isNotBlank()) qsParams["bl"] = bl
        if (fSid.isNotBlank()) qsParams["f.sid"] = fSid
        val fReq = JSONArray().put(
            JSONArray().put(
                JSONArray()
                    .put("GzXR5e")
                    .put(JSONArray().put(cleanId).toString())
                    .put(JSONObject.NULL)
                    .put("generic"),
            ),
        ).toString()
        val formParams = linkedMapOf("f.req" to fReq)
        if (snlm0e.isNotBlank()) formParams["at"] = snlm0e

        val res = runCatching {
            httpRequest(
                urlStr = "$GEM_ORIGIN$prefix/data/batchexecute?${formEncode(qsParams)}",
                method = "POST",
                headers = mapOf(
                    "Cookie" to cookie,
                    "X-Goog-AuthUser" to authuser,
                    "Origin" to GEM_ORIGIN,
                    "Referer" to "$GEM_ORIGIN$defaultPrefix${sourcePath.ifBlank { "/app" }}",
                    "X-Same-Domain" to "1",
                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                ),
                body = formEncode(formParams),
                connectTimeoutMs = 10_000,
                readTimeoutMs = 10_000,
            )
        }.getOrNull() ?: return false
        if (res.status != 200) return false
        return res.text.contains(""""wrb.fr","GzXR5e"""") && !res.text.contains("""["er"""")
    }

    data class ParsedToolCall(
        val name: String,
        val arguments: JSONObject,
    )

    fun generateToolNonce(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    fun buildPromptWithSkillsAndMcp(
        userPrompt: String,
        isFirstTurn: Boolean,
        enabledSkills: List<com.ringly.app.config.GemSkillRecord>,
        enabledMcps: List<com.ringly.app.config.GemMcpServerRecord>,
        toolNonce: String?,
    ): String {
        val sections = ArrayList<String>()

        if (isFirstTurn && enabledSkills.isNotEmpty()) {
            val sb = StringBuilder("=== ACTIVE SKILLS ===\nFollow these user skill instructions when relevant:\n")
            if (enabledSkills.size <= 6) {
                for (skill in enabledSkills) {
                    sb.append("\n## Skill: ").append(skill.name)
                    if (skill.description.isNotBlank()) sb.append(" — ").append(skill.description)
                    sb.append('\n').append(skill.content.trim().take(4000)).append('\n')
                }
            } else {
                // Compact catalog for larger synced Skillsly sets so every enabled skill fits comfortably in one turn.
                var budget = 22_000
                for (skill in enabledSkills) {
                    val desc = skill.description.ifBlank {
                        skill.content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(240)
                    }
                    val line = "\n- ${skill.name}: ${desc.take(300)}"
                    if (budget - line.length < 0) break
                    sb.append(line)
                    budget -= line.length
                }
                sb.append('\n')
            }
            sb.append("=== END SKILLS ===")
            sections.add(sb.toString())
        }

        if (enabledMcps.isNotEmpty() && !toolNonce.isNullOrBlank()) {
            val openTag = "<gem_tool_call_$toolNonce>"
            val closeTag = "</gem_tool_call_$toolNonce>"
            val serversList = enabledMcps.joinToString("\n") { s ->
                val desc = if (s.description.isNotBlank()) " — ${s.description}" else ""
                "- ${s.name} (${s.transport.uppercase()}): ${s.url}$desc"
            }
            sections.add(
                """
                === CLIENT MCP TOOLS ===
                You have live access to these remote MCP servers via the user's phone:
                $serversList

                Available tool calls:
                1. {"name":"mcp_list_tools","arguments":{"server":"<server_name>"}}
                2. {"name":"mcp_call_tool","arguments":{"server":"<server_name>","tool":"<tool_name>","arguments":{...}}}

                Only emit tool calls when you actually need data/actions from one of these servers.
                Format EVERY tool call strictly as: $openTag{"name":"...","arguments":{...}}$closeTag
                Do NOT wrap tool calls in markdown code fences. After emitting tool call(s), stop and wait for tool results.
                === END CLIENT MCP TOOLS ===
                """.trimIndent(),
            )
        }

        sections.add(userPrompt.trim())
        return sections.joinToString("\n\n")
    }

    fun extractToolCalls(text: String, nonce: String): List<ParsedToolCall> {
        if (nonce.isBlank()) return emptyList()
        val re = Regex("""<gem_tool_call_${Regex.escape(nonce)}>\s*([\s\S]*?)\s*</gem_tool_call_${Regex.escape(nonce)}>""")
        val out = ArrayList<ParsedToolCall>()
        for (m in re.findAll(text)) {
            val rawJson = m.groupValues[1].trim()
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: continue
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) continue
            val args = obj.optJSONObject("arguments") ?: JSONObject()
            out.add(ParsedToolCall(name, args))
        }
        return out
    }
}
