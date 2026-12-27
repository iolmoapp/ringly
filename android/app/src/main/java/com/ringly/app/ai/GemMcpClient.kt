package com.ringly.app.ai

import com.ringly.app.config.GemMcpServerRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native zero-dependency JSON-RPC 2.0 Streamable HTTP / SSE MCP client for Ringly Android.
 * Allows Gemini Assistant to discover and invoke remote HTTP/SSE MCP server tools locally
 * from the phone without requiring Paseo or desktop stdio runtimes.
 */
object GemMcpClient {
    private const val PROTOCOL_VERSION = "2024-11-05"
    private val nextRpcId = AtomicInteger(1)

    data class ToolInfo(
        val name: String,
        val description: String,
        val inputSchema: JSONObject,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", inputSchema)
    }

    data class RpcOutcome(
        val ok: Boolean,
        val result: JSONObject? = null,
        val sessionId: String? = null,
        val error: String? = null,
    )

    private fun postJsonRpc(
        urlStr: String,
        payload: JSONObject,
        authHeader: String,
        sessionId: String?,
        readTimeoutMs: Int = 25_000,
    ): RpcOutcome {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json, text/event-stream")
                setRequestProperty("User-Agent", "Ringly-MCP/1.3.1")
                if (!sessionId.isNullOrBlank()) {
                    setRequestProperty("Mcp-Session-Id", sessionId)
                }
                if (authHeader.isNotBlank()) {
                    val trimmed = authHeader.trim()
                    val colon = trimmed.indexOf(':')
                    if (colon > 0 && !trimmed.startsWith("Bearer ", ignoreCase = true) && !trimmed.startsWith("Basic ", ignoreCase = true)) {
                        setRequestProperty(trimmed.substring(0, colon).trim(), trimmed.substring(colon + 1).trim())
                    } else {
                        val valStr = if (trimmed.startsWith("Bearer ", ignoreCase = true) || trimmed.startsWith("Basic ", ignoreCase = true)) {
                            trimmed
                        } else {
                            "Bearer $trimmed"
                        }
                        setRequestProperty("Authorization", valStr)
                    }
                }
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                setRequestProperty("Content-Length", bytes.size.toString())
                outputStream.use { it.write(bytes) }
            }
            try {
                val status = conn.responseCode
                val respSession = conn.getHeaderField("Mcp-Session-Id")?.trim() ?: sessionId
                val contentType = conn.contentType?.lowercase().orEmpty()
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val raw = if (stream != null) {
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                } else {
                    ""
                }
                if (status !in 200..299) {
                    return@runCatching RpcOutcome(false, sessionId = respSession, error = "HTTP $status: ${raw.take(200)}")
                }
                if (raw.isBlank()) {
                    return@runCatching RpcOutcome(true, result = JSONObject(), sessionId = respSession)
                }
                val jsonObj = parseJsonOrSse(raw, contentType)
                    ?: return@runCatching RpcOutcome(false, sessionId = respSession, error = "Invalid MCP response")
                val errObj = jsonObj.optJSONObject("error")
                if (errObj != null) {
                    val msg = errObj.optString("message", errObj.toString())
                    return@runCatching RpcOutcome(false, sessionId = respSession, error = msg)
                }
                RpcOutcome(true, result = jsonObj.optJSONObject("result") ?: jsonObj, sessionId = respSession)
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            RpcOutcome(false, error = err.message ?: err.javaClass.simpleName)
        }
    }

    internal fun parseJsonOrSse(raw: String, contentType: String): JSONObject? {
        val trimmed = raw.trim()
        if (!contentType.contains("event-stream") && trimmed.startsWith("{")) {
            return runCatching { JSONObject(trimmed) }.getOrNull()
        }
        var lastObj: JSONObject? = null
        val dataLines = StringBuilder()
        fun flushEvent() {
            val s = dataLines.toString().trim()
            dataLines.setLength(0)
            if (s.startsWith("{")) {
                runCatching { JSONObject(s) }.getOrNull()?.let { obj ->
                    if (obj.has("result") || obj.has("error")) lastObj = obj
                    else if (lastObj == null) lastObj = obj
                }
            }
        }
        for (line in raw.lines()) {
            when {
                line.startsWith("data:") -> {
                    if (dataLines.isNotEmpty()) dataLines.append('\n')
                    dataLines.append(line.removePrefix("data:").trim())
                }
                line.isBlank() -> flushEvent()
            }
        }
        flushEvent()
        if (lastObj != null) return lastObj
        if (trimmed.startsWith("{")) return runCatching { JSONObject(trimmed) }.getOrNull()
        return null
    }

    private fun initializeSession(urlStr: String, authHeader: String): Pair<String?, String?> {
        val initReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", nextRpcId.getAndIncrement())
            .put("method", "initialize")
            .put(
                "params",
                JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "Ringly").put("version", "1.3.1")),
            )
        val initRes = postJsonRpc(urlStr, initReq, authHeader, sessionId = null, readTimeoutMs = 15_000)
        if (!initRes.ok) return null to (initRes.error ?: "MCP initialize failed")

        val notifyReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/initialized")
        runCatching { postJsonRpc(urlStr, notifyReq, authHeader, initRes.sessionId, readTimeoutMs = 5_000) }
        return initRes.sessionId to null
    }

    fun listTools(server: GemMcpServerRecord, authHeader: String): Pair<List<ToolInfo>, String?> {
        val (sessionId, initErr) = initializeSession(server.url, authHeader)
        if (initErr != null) return emptyList<ToolInfo>() to initErr

        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", nextRpcId.getAndIncrement())
            .put("method", "tools/list")
            .put("params", JSONObject())
        val res = postJsonRpc(server.url, req, authHeader, sessionId, readTimeoutMs = 20_000)
        if (!res.ok) return emptyList<ToolInfo>() to (res.error ?: "tools/list failed")

        val arr = res.result?.optJSONArray("tools") ?: JSONArray()
        val out = ArrayList<ToolInfo>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val name = t.optString("name", "").trim()
            if (name.isEmpty()) continue
            out.add(
                ToolInfo(
                    name = name,
                    description = t.optString("description", "").trim(),
                    inputSchema = t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"),
                ),
            )
        }
        return out to null
    }

    fun callTool(
        server: GemMcpServerRecord,
        authHeader: String,
        toolName: String,
        arguments: JSONObject,
    ): Pair<String, Boolean> {
        val (sessionId, initErr) = initializeSession(server.url, authHeader)
        if (initErr != null) return "MCP error (${server.name}): $initErr" to false

        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", nextRpcId.getAndIncrement())
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", toolName)
                    .put("arguments", arguments),
            )
        val res = postJsonRpc(server.url, req, authHeader, sessionId, readTimeoutMs = 45_000)
        if (!res.ok) return "MCP error (${server.name}/$toolName): ${res.error}" to false

        val resultObj = res.result ?: return "OK" to true
        val contentArr = resultObj.optJSONArray("content")
        val text = if (contentArr != null) {
            val parts = ArrayList<String>()
            for (i in 0 until contentArr.length()) {
                val block = contentArr.optJSONObject(i) ?: continue
                val t = block.optString("text", "")
                if (t.isNotBlank()) parts.add(t)
            }
            parts.joinToString("\n").ifBlank { resultObj.toString() }
        } else {
            resultObj.toString()
        }
        val isErr = resultObj.optBoolean("isError", false)
        return text.take(12_000) to !isErr
    }
}
