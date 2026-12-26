package com.ringly.app.ai

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Direct multimodal Gemini REST client (zero extra dependencies) for pocket/screen-off
 * voice fallback when Paseo daemon is offline. Supports native Italian & English audio input.
 */
object GeminiClient {
    data class Result(
        val ok: Boolean,
        val transcript: String,
        val replyText: String,
        val language: String, // "it" or "en"
        val error: String? = null,
    )

    private val ITALIAN_WORDS = setOf(
        "che", "non", "sono", "come", "stanno", "gli", "agenti", "batteria", "passi",
        "oggi", "ciao", "grazie", "dimmi", "puoi", "per", "con", "nella", "della",
        "tutto", "bene", "fatto", "attivo", "questo", "questa", "ecco", "adesso",
        "ora", "quanti", "quanto", "quale", "dove", "quando", "perche", "anche",
        "molto", "ancora", "sempre", "niente", "nessuno", "mio", "mia", "stato",
        "anello", "battito", "cuore", "sonno", "temperatura", "ossigeno", "momento",
    )

    private val ENGLISH_WORDS = setOf(
        "the", "and", "are", "you", "your", "how", "what", "where", "when", "why",
        "with", "from", "that", "this", "have", "has", "been", "working", "running",
        "idle", "agent", "agents", "battery", "steps", "today", "right", "now",
        "currently", "check", "tell", "please", "thanks", "thank", "yes", "not",
        "there", "here", "doing", "heart", "rate", "sleep", "ring", "status",
    )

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

    fun pcm16ToWav(pcm16: ByteArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm16.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // AudioFormat = PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * 2).toShort())
        header.putShort(16) // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm16.size)
        val out = ByteArrayOutputStream(44 + pcm16.size)
        out.write(header.array())
        out.write(pcm16)
        return out.toByteArray()
    }

    fun askWithAudio(
        apiKey: String,
        model: String,
        pcm16: ByteArray?,
        textPrompt: String?,
        ringContext: String,
        languageHint: String = "auto",
        thinkingLevel: String = "auto",
    ): Result {
        if (apiKey.isBlank()) {
            return Result(false, "", "", "en", "Gemini API key not configured in Platforms")
        }

        val cleanModel = model.trim().ifBlank { "gemini-4-neon" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=${apiKey.trim()}"

        val langInstruction = when (languageHint) {
            "it" -> "Reply strictly in natural Italian."
            "en" -> "Reply strictly in natural English."
            else -> "Match the exact language the user spoke (Italian or English)."
        }

        val systemText = buildString {
            append("You are Ringly's hands-free voice assistant (running in phone fallback mode while Paseo Mac daemon is offline). ")
            append("Reply in 1 to 2 crisp, natural spoken sentences suitable for earbuds. ")
            append("Plain speech only: NO markdown, NO bullet lists, NO emojis. ")
            append(langInstruction)
            if (ringContext.isNotBlank()) {
                append("\nCurrent smart ring telemetry: ").append(ringContext)
            }
        }

        val parts = JSONArray()
        if (!textPrompt.isNullOrBlank()) {
            parts.put(JSONObject().put("text", textPrompt))
        } else if (pcm16 != null && pcm16.isNotEmpty()) {
            val wavB64 = Base64.encodeToString(pcm16ToWav(pcm16, 16000, 1), Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "audio/wav")
                        .put("data", wavB64),
                ),
            )
            parts.put(
                JSONObject().put(
                    "text",
                    "Listen to the audio and respond directly. Return ONLY valid JSON: {\"transcript\":\"...\",\"reply\":\"...\",\"language\":\"it or en\"}",
                ),
            )
        } else {
            return Result(false, "", "", "en", "No audio or text provided")
        }

        val genConfig = JSONObject()
            .put("temperature", 0.4)
            .put("maxOutputTokens", 300)

        // Gemini 3+/4+ uses thinkingLevel; Gemini 2.5 uses mutually-exclusive thinkingBudget.
        val normThink = thinkingLevel.trim().lowercase()
        if (normThink.isNotEmpty() && normThink != "auto") {
            val thinkingConfig = JSONObject()
            if (cleanModel.contains("2.5")) {
                val budget = when (normThink) {
                    "minimal", "off" -> 0
                    "low" -> 1024
                    "medium" -> 4096
                    "high" -> 8192
                    "xhigh", "max" -> 16384
                    else -> 1024
                }
                thinkingConfig.put("thinkingBudget", budget)
            } else {
                thinkingConfig.put("thinkingLevel", if (normThink == "off") "minimal" else normThink)
            }
            genConfig.put("thinkingConfig", thinkingConfig)
        }

        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))),
            )
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)

        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 25_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                val errMsg = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                }.getOrNull() ?: "HTTP $code"
                return@runCatching Result(false, "", "", "en", "Gemini API error: $errMsg")
            }

            val root = JSONObject(raw)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text", "")
                ?.trim()
                .orEmpty()

            if (text.isBlank()) {
                return@runCatching Result(false, "", "", "en", "Empty Gemini response")
            }

            if (textPrompt.isNullOrBlank()) {
                // Parse JSON reply from audio prompt if model followed format.
                val cleaned = text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val parsed = runCatching { JSONObject(cleaned) }.getOrNull()
                if (parsed != null && parsed.has("reply")) {
                    val tr = parsed.optString("transcript", "(voice)")
                    val rep = parsed.optString("reply", "").trim()
                    val langRaw = parsed.optString("language", "").lowercase()
                    val lang = if (langRaw.startsWith("it")) "it" else if (langRaw.startsWith("en")) "en" else detectLanguage(rep, languageHint)
                    return@runCatching Result(true, tr, rep, lang)
                }
            }

            val lang = detectLanguage(text, languageHint)
            Result(true, textPrompt ?: "(voice)", text, lang)
        }.getOrElse { err ->
            Result(false, "", "", "en", "Gemini request failed: ${err.message}")
        }
    }

    /** Fetches live generateContent-capable Gemini models from Google AI Studio for the user's API key. */
    fun fetchAvailableModels(apiKey: String): List<String> {
        if (apiKey.isBlank()) return emptyList()
        return runCatching {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&key=${apiKey.trim()}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) return emptyList()

            val arr = JSONObject(raw).optJSONArray("models") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val name = m.optString("name", "").removePrefix("models/")
                if (!name.startsWith("gemini-")) continue
                if (name.contains("embedding") || name.contains("tts") || name.contains("image") || name.contains("vision")) continue
                val methods = m.optJSONArray("supportedGenerationMethods")
                var supportsGenerate = false
                if (methods != null) {
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") supportsGenerate = true
                    }
                }
                if (supportsGenerate) out.add(name)
            }
            out.sortedWith(
                compareByDescending<String> {
                    when {
                        it.startsWith("gemini-4-neon") -> 49
                        it.startsWith("gemini-4-carbon") -> 48
                        it.startsWith("gemini-4-hydrogen") -> 47
                        it.startsWith("gemini-4-helium") -> 46
                        it.startsWith("gemini-4") -> 45
                        it.startsWith("gemini-helium") -> 42
                        it.startsWith("gemini-3.8") -> 38
                        it.startsWith("gemini-3.6") -> 36
                        it.startsWith("gemini-3.5") -> 35
                        it.startsWith("gemini-3.1") -> 31
                        it.startsWith("gemini-3") -> 30
                        it.contains("latest") -> 28
                        it.startsWith("gemini-2.5") -> 25
                        else -> 10
                    }
                }.thenBy { it },
            ).distinct().take(24)
        }.getOrDefault(emptyList())
    }

    fun testConnection(apiKey: String, model: String, thinkingLevel: String = "auto"): Pair<Boolean, String> {
        val res = askWithAudio(
            apiKey = apiKey,
            model = model,
            pcm16 = null,
            textPrompt = "Reply with only: Connected.",
            ringContext = "",
            languageHint = "en",
            thinkingLevel = thinkingLevel,
        )
        return if (res.ok) true to "Connected ($model)" else false to (res.error ?: "Failed")
    }
}
