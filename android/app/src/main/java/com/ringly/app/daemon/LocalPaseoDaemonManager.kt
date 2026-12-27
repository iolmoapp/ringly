package com.ringly.app.daemon

import android.content.Context
import android.system.Os
import android.util.Log
import com.ringly.app.config.RinglySettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.zip.GZIPInputStream

enum class LocalDaemonState {
    STOPPED,
    EXTRACTING,
    STARTING,
    RUNNING,
    ERROR,
}

data class LocalDaemonStatus(
    val state: LocalDaemonState = LocalDaemonState.STOPPED,
    val detail: String = "Stopped",
    val listenAddress: String = LocalPaseoDaemonManager.LISTEN_ADDR,
    val password: String = "",
    val relayEnabled: Boolean = false,
    val pairingUrl: String = "",
    val pid: Long = -1L,
    val recentLogs: List<String> = emptyList(),
)

/**
 * Runs a full embedded `@getpaseo/server` daemon directly inside Ringly on Android ARM64.
 *
 * Uses patched Node 24 LTS (`libnode_bin.so`), `libesbuild.so`, `libgit_bin.so`, and NDK C
 * trampolines from `nativeLibraryDir` (targetSdk 35 W^X compliant), with `ringly` plugin
 * pre-installed and a Keystore-backed daemon password so the official Paseo Android app on
 * the same phone can connect cleanly to `127.0.0.1:6767` (or via optional Relay).
 */
class LocalPaseoDaemonManager(
    private val context: Context,
    private val store: RinglySettingsStore,
    private val onStatusChanged: (LocalDaemonStatus) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    private val daemonDir = File(context.filesDir, "paseo-daemon")
    private val binDir = File(daemonDir, "bin")
    private val gitCoreDir = File(daemonDir, "git-core")
    private val paseoHomeDir = File(context.filesDir, "paseo-home")
    private val userHomeDir = File(context.filesDir, "paseo-user-home")
    private val localBinDir = File(userHomeDir, ".local/bin")
    private val localShareDir = File(userHomeDir, ".local/share")
    private val workspaceDir = File(context.filesDir, "workspace")
    private val tmpDir = File(context.cacheDir, "paseo-tmp")

    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    @Volatile private var process: Process? = null
    @Volatile private var wantRunning = false
    @Volatile private var relayEnabledFlag = false
    @Volatile private var hostNameValue = RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME
    @Volatile private var currentStatus = LocalDaemonStatus()
    private var supervisorJob: Job? = null

    fun currentStatus(): LocalDaemonStatus = currentStatus
    fun isRunning(): Boolean = currentStatus.state == LocalDaemonState.RUNNING

    fun start(relayEnabled: Boolean, hostName: String = hostNameValue) {
        relayEnabledFlag = relayEnabled
        hostNameValue = hostName.trim().ifBlank { RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME }
        wantRunning = true
        if (supervisorJob?.isActive == true && (currentStatus.state == LocalDaemonState.STARTING || currentStatus.state == LocalDaemonState.RUNNING)) {
            return
        }
        supervisorJob?.cancel()
        supervisorJob = scope.launch {
            runSupervisorLoop()
        }
    }

    fun stop() {
        wantRunning = false
        supervisorJob?.cancel()
        supervisorJob = null
        destroyProcess()
        emitStatus(LocalDaemonState.STOPPED, "Stopped", pid = -1L)
    }

    fun restart(relayEnabled: Boolean, hostName: String = hostNameValue) {
        relayEnabledFlag = relayEnabled
        hostNameValue = hostName.trim().ifBlank { RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME }
        wantRunning = false
        supervisorJob?.cancel()
        destroyProcess()
        wantRunning = true
        supervisorJob = scope.launch {
            delay(300L)
            runSupervisorLoop()
        }
    }

    fun setHostName(name: String) {
        val clean = name.trim().ifBlank { RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME }
        val changed = clean != hostNameValue
        hostNameValue = clean
        scope.launch {
            runCatching { writeHostNameFile() }
            if (changed && wantRunning) {
                appendLog("Renamed embedded Paseo daemon hostname -> $clean; restarting daemon")
                restart(relayEnabledFlag, clean)
            }
        }
    }

    fun setPassword(password: String) {
        val clean = password.trim()
        store.setLocalDaemonPassword(clean)
        scope.launch {
            runCatching {
                val hash = ensureBcryptHash(clean)
                writeOrUpdateConfigJson(hash, relayEnabledFlag)
            }
            if (wantRunning) {
                appendLog(if (clean.isEmpty()) "Cleared local daemon password (open on 127.0.0.1:6767); restarting" else "Updated local daemon password; restarting")
                restart(relayEnabledFlag, hostNameValue)
            } else {
                emitStatus(currentStatus.state, currentStatus.detail, password = clean)
            }
        }
    }

    fun setRelayEnabled(enabled: Boolean) {
        relayEnabledFlag = enabled
        scope.launch {
            runCatching {
                val pw = store.getLocalDaemonPassword()
                val hash = ensureBcryptHash(pw)
                writeOrUpdateConfigJson(hash, enabled)
            }
            if (wantRunning) {
                restart(enabled, hostNameValue)
            } else {
                emitStatus(currentStatus.state, currentStatus.detail, relayEnabled = enabled)
            }
        }
    }

    fun fetchPairingLink(onResult: (String, String?) -> Unit) {
        scope.launch {
            val res = runCatching {
                val nodeBin = File(nativeLibDir, "libnode_bin.so")
                val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
                if (!nodeBin.exists() || !cliEntry.exists()) {
                    throw IllegalStateException("Local Paseo runtime not ready yet")
                }
                val pb = ProcessBuilder(
                    nodeBin.absolutePath,
                    cliEntry.absolutePath,
                    "daemon",
                    "pair",
                    "--relay",
                    "--json",
                    "--home",
                    paseoHomeDir.absolutePath,
                )
                applyDaemonEnvironment(pb.environment())
                val p = pb.start()
                val out = p.inputStream.bufferedReader().readText().trim()
                val errOut = p.errorStream.bufferedReader().readText().trim()
                p.waitFor()
                val jsonStart = out.indexOf('{')
                val jsonStr = if (jsonStart >= 0) out.substring(jsonStart) else out
                val obj = JSONObject(jsonStr)
                val url = obj.optString("url", "").ifBlank { obj.optString("connectionUri", "") }
                if (url.isBlank()) {
                    throw IllegalStateException(obj.optString("message", (out.ifBlank { errOut }).take(180)))
                }
                url
            }
            res.onSuccess { url ->
                emitStatus(currentStatus.state, currentStatus.detail, pairingUrl = url)
                onResult(url, null)
            }.onFailure { err ->
                onResult("", err.message ?: "Failed generating pairing link")
            }
        }
    }

    fun release() {
        stop()
    }

    private suspend fun runSupervisorLoop() {
        var backoffMs = 2_000L
        while (wantRunning && scope.isActive) {
            try {
                val nodeBin = File(nativeLibDir, "libnode_bin.so")
                if (!nodeBin.exists()) {
                    emitStatus(
                        LocalDaemonState.ERROR,
                        "Embedded Node binary missing (build APK with prepare-embedded-paseo.mjs)",
                    )
                    return
                }

                ensureRuntimeExtracted()
                ensureSymlinks()

                emitStatus(LocalDaemonState.STARTING, "Preparing Paseo config…")
                writeHostNameFile()
                val password = store.getLocalDaemonPassword()
                val bcryptHash = ensureBcryptHash(password)
                writeOrUpdateConfigJson(bcryptHash, relayEnabledFlag)

                val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
                if (!cliEntry.exists()) {
                    emitStatus(LocalDaemonState.ERROR, "Paseo CLI bundle missing after extraction")
                    return
                }

                // Clear stale lock/pid files if previous process was force-killed by OS.
                File(paseoHomeDir, "daemon.pid").delete()
                File(paseoHomeDir, "daemon.lock").delete()

                emitStatus(LocalDaemonState.STARTING, "Starting Paseo daemon ($hostNameValue) on $LISTEN_ADDR…", password = password)
                val pb = ProcessBuilder(
                    nodeBin.absolutePath,
                    cliEntry.absolutePath,
                    "daemon",
                    "run",
                    "--home",
                    paseoHomeDir.absolutePath,
                )
                pb.directory(workspaceDir)
                applyDaemonEnvironment(pb.environment())
                pb.redirectErrorStream(true)

                val proc = pb.start()
                process = proc
                val pid = extractPid(proc)
                appendLog("Started libnode_bin.so (pid=$pid, host=$hostNameValue, auth=${password.isNotBlank()}) listening on $LISTEN_ADDR")

                // Drain stdout/stderr concurrently so pipe buffer never blocks.
                val readerJob = scope.launch {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                            var line: String?
                            while (br.readLine().also { line = it } != null) {
                                val l = line?.trim().orEmpty()
                                if (l.isNotEmpty()) appendLog(l)
                            }
                        }
                    }
                }

                // Wait up to 60s for 127.0.0.1:6767 to start accepting connections (first boot compiles plugins).
                val startedAt = System.currentTimeMillis()
                var listening = false
                while (wantRunning && proc.isAlive && System.currentTimeMillis() - startedAt < 60_000L) {
                    if (isPortOpen("127.0.0.1", LISTEN_PORT)) {
                        listening = true
                        break
                    }
                    delay(350L)
                }

                if (listening && proc.isAlive) {
                    backoffMs = 2_000L
                    emitStatus(
                        LocalDaemonState.RUNNING,
                        "Running on $LISTEN_ADDR",
                        password = password,
                        relayEnabled = relayEnabledFlag,
                        pid = pid,
                    )
                    if (relayEnabledFlag) {
                        fetchPairingLink { _, _ -> }
                    }
                }

                val exitCode = proc.waitFor()
                readerJob.cancel()
                process = null
                appendLog("Paseo daemon exited (code=$exitCode)")

                if (!wantRunning) {
                    emitStatus(LocalDaemonState.STOPPED, "Stopped", pid = -1L)
                    return
                }
                emitStatus(
                    LocalDaemonState.ERROR,
                    "Daemon exited ($exitCode) — restarting in ${backoffMs / 1000}s…",
                    pid = -1L,
                )
            } catch (err: Throwable) {
                appendLog("ERROR: ${err.message}")
                if (!wantRunning) return
                emitStatus(
                    LocalDaemonState.ERROR,
                    "Start failed: ${err.message?.take(90) ?: err.javaClass.simpleName}",
                    pid = -1L,
                )
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
        }
    }

    private fun ensureRuntimeExtracted() {
        val desiredVersion = runCatching {
            context.assets.open("paseo-daemon/runtime-version.txt").bufferedReader().use { it.readText().trim() }
        }.getOrDefault("unknown")
        val versionStamp = File(daemonDir, ".version")
        val existingVersion = if (versionStamp.exists()) runCatching { versionStamp.readText().trim() }.getOrNull() else null
        if (existingVersion == desiredVersion && File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo").exists()) {
            return
        }

        emitStatus(LocalDaemonState.EXTRACTING, "Unpacking embedded Paseo daemon (first launch ~10s)…")
        appendLog("Extracting runtime.tgz ($desiredVersion)…")
        daemonDir.deleteRecursively()
        daemonDir.mkdirs()

        context.assets.open("paseo-daemon/runtime.tgz").use { raw ->
            GZIPInputStream(BufferedInputStream(raw, 65536)).use { gz ->
                extractTar(gz, daemonDir)
            }
        }
        versionStamp.writeText(desiredVersion)
        appendLog("Extracted embedded Paseo runtime ($desiredVersion)")
    }

    private fun ensureSymlinks() {
        binDir.mkdirs()
        localBinDir.mkdirs()
        localShareDir.mkdirs()
        gitCoreDir.mkdirs()
        paseoHomeDir.mkdirs()
        userHomeDir.mkdirs()
        workspaceDir.mkdirs()
        tmpDir.mkdirs()

        val toolTargets = listOf(
            "node" to "libnode_bin.so",
            "npm" to "libnpm_bin.so",
            "npx" to "libnpx_bin.so",
            "paseo" to "libpaseo_bin.so",
            "esbuild" to "libesbuild.so",
            "git" to "libgit_bin.so",
            "bun" to "libbun_bin.so",
            "rg" to "librg_bin.so",
            "claude" to "libclaude_bin.so",
            "codex" to "libcodex_bin.so",
            "opencode" to "libopencode_bin.so",
            "pi" to "libpi_bin.so",
            "agy" to "libagy_bin.so",
            "gem" to "libgem_bin.so",
        )
        val links = ArrayList<Pair<File, File>>()
        for ((name, libName) in toolTargets) {
            val target = File(nativeLibDir, libName)
            links.add(File(binDir, name) to target)
            links.add(File(localBinDir, name) to target)
        }
        links.add(File(gitCoreDir, "git-remote-https") to File(nativeLibDir, "libgit_remote_https.so"))
        links.add(File(gitCoreDir, "git-remote-http") to File(nativeLibDir, "libgit_remote_https.so"))

        // Expose bundled Gem CLI at ~/.local/share/gem so Antigravitly detects it as installed cleanly.
        val gemDir = File(daemonDir, "providers/gem")
        if (gemDir.exists()) {
            links.add(File(localShareDir, "gem") to gemDir)
        }

        // Link OpenCode's Android ARM64 native ELFs back into providers/opencode/ (targetSdk 35 W^X compliant).
        val opencodeDir = File(daemonDir, "providers/opencode")
        val nativeLinksFile = File(opencodeDir, ".native-links.json")
        if (nativeLinksFile.exists()) {
            runCatching {
                val mapObj = JSONObject(nativeLinksFile.readText())
                val keys = mapObj.keys()
                while (keys.hasNext()) {
                    val fileName = keys.next()
                    val libName = mapObj.optString(fileName, "")
                    if (fileName.isNotBlank() && libName.isNotBlank()) {
                        links.add(File(opencodeDir, fileName) to File(nativeLibDir, libName))
                    }
                }
            }.onFailure { Log.w(TAG, "Failed reading opencode .native-links.json: ${it.message}") }
        }

        for ((link, target) in links) {
            if (!target.exists()) continue
            runCatching { link.delete() }
            runCatching { Os.symlink(target.absolutePath, link.absolutePath) }
                .onFailure { Log.w(TAG, "symlink ${link.name} -> ${target.name} failed: ${it.message}") }
        }
    }

    private fun writeHostNameFile() {
        paseoHomeDir.mkdirs()
        val clean = hostNameValue.trim().ifBlank { RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME }
        File(paseoHomeDir, "host-name.txt").writeText("$clean\n")
    }

    private fun ensureBcryptHash(password: String): String {
        if (password.isBlank()) return ""
        val cached = store.getLocalDaemonPasswordHash()
        if (cached.startsWith("\$2") && cached.length >= 59) return cached

        val nodeBin = File(nativeLibDir, "libnode_bin.so")
        val pb = ProcessBuilder(
            nodeBin.absolutePath,
            "-e",
            "const b=require(process.env.RINGLY_DAEMON_DIR+'/node_modules/bcryptjs');process.stdout.write(b.hashSync(process.env.RINGLY_PW,8));",
        )
        val env = pb.environment()
        applyDaemonEnvironment(env)
        env["RINGLY_PW"] = password
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val errOut = p.errorStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        val hash = Regex("\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}").find(out)?.value.orEmpty()
        if (code != 0 || hash.isEmpty()) {
            throw IllegalStateException("bcrypt hash failed (code=$code): ${(errOut.ifBlank { out }).take(180)}")
        }
        store.saveLocalDaemonPasswordHash(hash)
        return hash
    }

    private fun writeOrUpdateConfigJson(bcryptHash: String, relayEnabled: Boolean) {
        val configFile = File(paseoHomeDir, "config.json")
        val existingJson = if (configFile.exists()) runCatching { configFile.readText() }.getOrNull() else null
        val antigravitlyDir = File(daemonDir, "plugins/antigravitly")
        val updated = buildConfigJson(
            existingJson = existingJson,
            bcryptHash = bcryptHash,
            relayEnabled = relayEnabled,
            ringlyPluginPath = File(daemonDir, "plugins/ringly").absolutePath,
            antigravitlyPluginPath = if (antigravitlyDir.exists()) antigravitlyDir.absolutePath else "",
        )
        val tmp = File(paseoHomeDir, "config.json.tmp")
        tmp.writeText(updated)
        tmp.renameTo(configFile)
    }

    private fun applyDaemonEnvironment(env: MutableMap<String, String>) {
        val certPath = File(daemonDir, "cert.pem").absolutePath
        env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
        env["RINGLY_LIB_DIR"] = nativeLibDir.absolutePath
        env["RINGLY_DAEMON_DIR"] = daemonDir.absolutePath
        env["ESBUILD_BINARY_PATH"] = File(nativeLibDir, "libesbuild.so").absolutePath
        env["PASEO_HOME"] = paseoHomeDir.absolutePath
        env["PASEO_HOST_NAME"] = hostNameValue
        env["HOME"] = userHomeDir.absolutePath
        env["XDG_CONFIG_HOME"] = File(userHomeDir, ".config").absolutePath
        env["XDG_DATA_HOME"] = File(userHomeDir, ".local/share").absolutePath
        env["XDG_CACHE_HOME"] = File(tmpDir, "xdg-cache").absolutePath
        env["NPM_CONFIG_CACHE"] = File(tmpDir, "npm-cache").absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["TMP"] = tmpDir.absolutePath
        env["SSL_CERT_FILE"] = certPath
        env["NODE_EXTRA_CA_CERTS"] = certPath
        env["GIT_SSL_CAINFO"] = certPath
        env["GIT_EXEC_PATH"] = gitCoreDir.absolutePath
        env["GIT_TEMPLATE_DIR"] = File(daemonDir, "git-templates").absolutePath
        env["ANTIGRAVITLY_GEM_BIN"] = File(binDir, "gem").absolutePath
        env["ANTIGRAVITLY_NODE_BIN"] = File(binDir, "node").absolutePath
        env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
        env["OPENCODE_PTY_SOCKET_DIR"] = tmpDir.absolutePath
        env["AGY_CLI_FORCE_FILE_TOKEN_STORAGE"] = "1"
        env["PATH"] = "${binDir.absolutePath}:${localBinDir.absolutePath}:/system/bin:/vendor/bin"
        env["SHELL"] = "/system/bin/sh"
        env["NODE_OPTIONS"] = "--max-old-space-size=768"
    }

    private fun destroyProcess() {
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroy() }
            runCatching {
                Thread.sleep(250L)
                if (p.isAlive) p.destroyForcibly()
            }
        }
    }

    private fun isPortOpen(host: String, port: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 500)
            true
        }
    }.getOrDefault(false)

    private fun extractPid(proc: Process): Long = runCatching {
        val field = proc.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(proc) as? Number)?.toLong() ?: -1L
    }.getOrDefault(-1L)

    private fun appendLog(line: String) {
        Log.i(TAG, line)
        synchronized(logLines) {
            while (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
            logLines.addLast(line.take(260))
        }
    }

    private fun emitStatus(
        state: LocalDaemonState,
        detail: String,
        password: String = store.getLocalDaemonPassword(),
        relayEnabled: Boolean = relayEnabledFlag,
        pairingUrl: String = currentStatus.pairingUrl,
        pid: Long = currentStatus.pid,
    ) {
        val logsSnap = synchronized(logLines) { logLines.toList() }
        val next = LocalDaemonStatus(
            state = state,
            detail = detail,
            listenAddress = LISTEN_ADDR,
            password = password,
            relayEnabled = relayEnabled,
            pairingUrl = pairingUrl,
            pid = pid,
            recentLogs = logsSnap,
        )
        currentStatus = next
        onStatusChanged(next)
    }

    companion object {
        private const val TAG = "LocalPaseoDaemon"
        const val LISTEN_PORT = 6767
        const val LISTEN_ADDR = "127.0.0.1:$LISTEN_PORT"
        const val LOOPBACK_WS_URL = "ws://$LISTEN_ADDR/ws"
        private const val MAX_LOG_LINES = 80

        /**
         * Merges embedded Ringly phone-daemon invariants into `$PASEO_HOME/config.json`
         * while preserving any user-installed plugins, providers, or agent settings.
         */
        fun buildConfigJson(
            existingJson: String?,
            bcryptHash: String,
            relayEnabled: Boolean,
            ringlyPluginPath: String,
            antigravitlyPluginPath: String = "",
        ): String {
            val root = existingJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

            val daemon = root.optJSONObject("daemon") ?: JSONObject()
            daemon.put("listen", LISTEN_ADDR)
            if (bcryptHash.isNotBlank()) {
                val auth = daemon.optJSONObject("auth") ?: JSONObject()
                auth.put("password", bcryptHash)
                daemon.put("auth", auth)
            } else {
                val existingAuth = daemon.optJSONObject("auth")
                if (existingAuth != null) {
                    existingAuth.remove("password")
                    if (existingAuth.length() == 0) {
                        daemon.remove("auth")
                    } else {
                        daemon.put("auth", existingAuth)
                    }
                }
            }
            val relay = daemon.optJSONObject("relay") ?: JSONObject()
            relay.put("enabled", relayEnabled)
            daemon.put("relay", relay)
            root.put("daemon", daemon)

            // Disable desktop ONNX speech auto-downloads (Ringly uses on-device Android Neural STT/TTS).
            val features = root.optJSONObject("features") ?: JSONObject()
            val dictation = features.optJSONObject("dictation") ?: JSONObject()
            dictation.put("enabled", false)
            features.put("dictation", dictation)
            root.put("features", features)

            root.put("pluginsEnabled", true)
            val plugins = root.optJSONObject("plugins") ?: JSONObject()
            plugins.put(
                "ringly",
                JSONObject()
                    .put("source", "directory")
                    .put("path", ringlyPluginPath)
                    .put("enabled", true),
            )
            if (antigravitlyPluginPath.isNotBlank()) {
                plugins.put(
                    "antigravitly",
                    JSONObject()
                        .put("source", "directory")
                        .put("path", antigravitlyPluginPath)
                        .put("enabled", true),
                )
            }
            root.put("plugins", plugins)

            return root.toString(2) + "\n"
        }

        /** Pure-Kotlin POSIX/USTAR/GNU-longname/PAX tar extractor (handles files, dirs, symlinks safely). */
        internal fun extractTar(input: InputStream, destDir: File) {
            val header = ByteArray(512)
            val buf = ByteArray(32768)
            val canonicalRoot = destDir.canonicalPath
            var nextLongName: String? = null
            var nextLongLink: String? = null

            while (true) {
                val read = readFully(input, header, 512)
                if (read < 512 || header.all { it.toInt() == 0 }) break

                val typeFlag = header[156].toInt().toChar()
                val rawName = parseTarString(header, 0, 100)
                val prefix = parseTarString(header, 345, 155)
                val rawLink = parseTarString(header, 157, 100)
                val size = parseTarOctal(header, 124, 12)
                val mode = parseTarOctal(header, 100, 8).toInt()

                if (typeFlag == 'L' || typeFlag == 'K') {
                    val data = readExactBytes(input, size.toInt())
                    skipPadding(input, size)
                    val text = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    if (typeFlag == 'L') nextLongName = text else nextLongLink = text
                    continue
                }
                if (typeFlag == 'x' || typeFlag == 'g') {
                    val data = readExactBytes(input, size.toInt())
                    skipPadding(input, size)
                    if (typeFlag == 'x') {
                        val pax = parsePaxHeaders(String(data, Charsets.UTF_8))
                        pax["path"]?.let { nextLongName = it }
                        pax["linkpath"]?.let { nextLongLink = it }
                    }
                    continue
                }

                val entryName = (nextLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName)
                    .removePrefix("./")
                    .trimStart('/')
                val linkTarget = nextLongLink ?: rawLink
                nextLongName = null
                nextLongLink = null

                if (entryName.isEmpty() || entryName == ".") {
                    skipBytes(input, size)
                    skipPadding(input, size)
                    continue
                }

                val outFile = File(destDir, entryName)
                val canonicalOut = outFile.canonicalPath
                if (canonicalOut != canonicalRoot && !canonicalOut.startsWith("$canonicalRoot${File.separator}")) {
                    skipBytes(input, size)
                    skipPadding(input, size)
                    continue
                }

                when (typeFlag) {
                    '5' -> {
                        outFile.mkdirs()
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                    '2' -> {
                        outFile.parentFile?.mkdirs()
                        outFile.delete()
                        runCatching { Os.symlink(linkTarget, outFile.absolutePath) }
                            .recoverCatching {
                                java.nio.file.Files.createSymbolicLink(
                                    outFile.toPath(),
                                    java.nio.file.Paths.get(linkTarget),
                                )
                            }
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                    '0', '\u0000' -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var remaining = size
                            while (remaining > 0L) {
                                val chunk = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (chunk <= 0) throw EOFException("Unexpected EOF extracting $entryName")
                                fos.write(buf, 0, chunk)
                                remaining -= chunk
                            }
                        }
                        if ((mode and 0x49) != 0) outFile.setExecutable(true, false)
                        skipPadding(input, size)
                    }
                    else -> {
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                }
            }
        }

        private fun parseTarString(buf: ByteArray, off: Int, len: Int): String {
            var end = off
            val limit = off + len
            while (end < limit && buf[end].toInt() != 0) end++
            return String(buf, off, end - off, Charsets.UTF_8)
        }

        private fun parseTarOctal(buf: ByteArray, off: Int, len: Int): Long {
            val s = parseTarString(buf, off, len).trim()
            if (s.isEmpty()) return 0L
            return s.toLongOrNull(8) ?: 0L
        }

        private fun parsePaxHeaders(text: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (line in text.lines()) {
                val sp = line.indexOf(' ')
                if (sp <= 0) continue
                val kv = line.substring(sp + 1)
                val eq = kv.indexOf('=')
                if (eq > 0) out[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
            return out
        }

        private fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
            var total = 0
            while (total < len) {
                val n = input.read(buf, total, len - total)
                if (n < 0) break
                total += n
            }
            return total
        }

        private fun readExactBytes(input: InputStream, len: Int): ByteArray {
            val out = ByteArray(len)
            val n = readFully(input, out, len)
            return if (n == len) out else out.copyOf(n)
        }

        private fun skipBytes(input: InputStream, count: Long) {
            var rem = count
            val scratch = ByteArray(4096)
            while (rem > 0L) {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                if (n <= 0) break
                rem -= n
            }
        }

        private fun skipPadding(input: InputStream, size: Long) {
            val mod = (size % 512L).toInt()
            if (mod != 0) skipBytes(input, (512 - mod).toLong())
        }
    }
}
