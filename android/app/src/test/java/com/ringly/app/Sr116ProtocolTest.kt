package com.ringly.app

import android.view.KeyEvent
import com.ringly.app.ble.Sr116Protocol
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.PaseoHostProfile
import com.ringly.app.config.PlatformSettings
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.daemon.LocalPaseoDaemonManager
import com.ringly.app.health.HealthRepository
import com.ringly.app.health.VitalSummaryRecord
import com.ringly.app.input.RingHidTapMonitor
import com.ringly.app.input.ShizukuPermissionHelper
import com.ringly.app.relay.PaseoRelayBridge
import com.ringly.app.service.RingForegroundService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Sr116ProtocolTest {
    @Test
    fun heartbeatMatchesExactLoraFitHex() {
        assertEquals("FEFC3E00010001000000", Sr116Protocol.toHex(Sr116Protocol.cmdHeartbeat()))
    }

    @Test
    fun parseButtonPressAndRelease() {
        val pressRaw = Sr116Protocol.buildPacket(Sr116Protocol.CMD_BUTTON_EVENT, 1, 1, byteArrayOf(1))
        val press = Sr116Protocol.parsePacket(pressRaw) as Sr116Protocol.Packet.ButtonEvent
        assertEquals(true, press.pressed)

        val releaseRaw = Sr116Protocol.buildPacket(Sr116Protocol.CMD_BUTTON_EVENT, 1, 1, byteArrayOf(2))
        val release = Sr116Protocol.parsePacket(releaseRaw) as Sr116Protocol.Packet.ButtonEvent
        assertEquals(false, release.pressed)
    }

    @Test
    fun parseBatteryAndAudioOpusFrames() {
        val batRaw = Sr116Protocol.buildPacket(Sr116Protocol.CMD_BATTERY, 1, 1, byteArrayOf(93, 0))
        val bat = Sr116Protocol.parsePacket(batRaw) as Sr116Protocol.Packet.Battery
        assertEquals(93, bat.percent)
        assertFalse(bat.charging)

        val payload = ByteArray(6 + 80) { i -> (i and 0xFF).toByte() }
        val audRaw = Sr116Protocol.buildPacket(Sr116Protocol.CMD_AUDIO_AI_DIALOG, 0, 1, payload)
        val aud = Sr116Protocol.parsePacket(audRaw) as Sr116Protocol.Packet.AudioData
        assertTrue(aud.streaming)
        assertEquals(2, aud.opusFrames.size)
        assertEquals(40, aud.opusFrames[0].size)
    }

    @Test
    fun parseCameraControlAndOfflineCommands() {
        val camOn = Sr116Protocol.cmdSetCameraControl(true)
        val parsed = Sr116Protocol.parsePacket(camOn) as Sr116Protocol.Packet.CameraControl
        assertTrue(parsed.enabled)

        val stopOffline = Sr116Protocol.cmdStopOfflineRecording()
        assertEquals("FEFC3F00010001000000", Sr116Protocol.toHex(stopOffline))
    }

    @Test
    fun defaultsMatchMultiHostPaseoOnlySpec() {
        val defaults = PlatformSettings()
        assertEquals(2, defaults.paseoHosts.size)
        assertEquals("Paseo Host", defaults.activeHost().name)
        assertFalse(defaults.activeHost().isLocalDaemon)
        assertFalse(defaults.activeHost().userRenamed)
        assertTrue(defaults.paseoHosts[1].isLocalDaemon)
        assertEquals("Local", defaults.paseoHosts[1].name)
        assertEquals(LocalPaseoDaemonManager.LOOPBACK_WS_URL, defaults.paseoHosts[1].pairingUrl)
        assertTrue(defaults.localDaemonEnabled)
        assertFalse(defaults.localDaemonRelayEnabled)
        assertEquals("http://127.0.0.1:6767/__ringly_bridge__/paseo-bridge.html", PaseoRelayBridge.BRIDGE_VIRTUAL_URL)

        assertEquals(
            listOf(MicSourceId.RING, MicSourceId.EARBUDS, MicSourceId.PHONE),
            defaults.micInputOrder,
        )
        assertEquals(SpeakPolicy.EARBUDS_ONLY, defaults.outputPolicy)
        assertEquals("auto", defaults.activeHost().paseoThinkingLevel)
        assertEquals("auto", defaults.activeHost().paseoAccountId)
        assertEquals("/", defaults.activeHost().paseoProjectPath)
        assertEquals(30, defaults.activeHost().paseoAutoArchiveMin)
        assertEquals("archive", defaults.activeHost().paseoAutoArchiveAction)
        assertFalse(defaults.tapsOnlyWhenLocked)
        assertTrue(defaults.holdVoiceEnabled)
        assertTrue(GestureAction.SWITCH_PASEO_HOST in GestureAction.TAP_ACTIONS)
        assertEquals(GestureAction.TASKER_ONLY, defaults.holdStartAction)
        assertEquals(GestureAction.TASKER_ONLY, defaults.holdEndAction)
        assertEquals(GestureAction.TASKER_ONLY, defaults.tap1Action)
        assertEquals(GestureAction.TASKER_ONLY, defaults.tap2Action)
        assertEquals(GestureAction.TASKER_ONLY, defaults.tap3Action)
        assertEquals(GestureAction.TASKER_ONLY, defaults.tap4Action)
        assertTrue(defaults.autoHealthExportDaily)
        assertTrue(defaults.taskerBroadcastsEnabled)
        assertEquals(60, defaults.vitalsIntervalMin)
        assertEquals(defaults.vitalsIntervalMin, defaults.hrIntervalMin)
        assertEquals(defaults.vitalsIntervalMin, defaults.spo2IntervalMin)
    }

    @Test
    fun cyclesUnlimitedPaseoHostsAndSerializesMetaWithoutSecrets() {
        val h1 = PaseoHostProfile(
            id = "mac",
            name = "MacBook Pro",
            pairingUrl = "https://relay.example/1",
            password = "s1",
            userRenamed = false,
            discoveredHostname = "MacBook Pro",
        )
        val h2 = PaseoHostProfile(id = RinglySettingsStore.LOCAL_HOST_ID, name = "Local", isLocalDaemon = true)
        val h3 = PaseoHostProfile(id = "vps", name = "Work VPS", pairingUrl = "ws://10.0.0.5:6767/ws", password = "s3", userRenamed = true)
        val cfg = PlatformSettings(paseoHosts = listOf(h1, h2, h3), activePaseoHostId = "mac")

        assertEquals("Local", cfg.nextHostAfter("mac").name)
        assertEquals("Work VPS", cfg.nextHostAfter(RinglySettingsStore.LOCAL_HOST_ID).name)
        assertEquals("MacBook Pro", cfg.nextHostAfter("vps").name)

        // Updating active host or non-active host modifies only that host
        val updated = cfg.withActiveHostUpdated { it.copy(paseoModel = "gemini/auto") }
            .withHostUpdated("vps") { it.copy(paseoModel = "claude/sonnet") }
        assertEquals("gemini/auto", updated.activeHost().paseoModel)
        assertEquals("auto", updated.paseoHosts[1].paseoModel)
        assertEquals("claude/sonnet", updated.hostById("vps")?.paseoModel)

        // Meta JSON omits pairingUrl and password; local daemon always resolves loopback URL
        val meta1 = h1.toMetaJson()
        assertFalse(meta1.has("pairingUrl"))
        assertFalse(meta1.has("password"))
        val round1 = PaseoHostProfile.fromMetaJson(meta1, "https://relay.example/1", "s1")!!
        assertEquals("MacBook Pro", round1.name)
        assertEquals("MacBook Pro", round1.discoveredHostname)
        assertFalse(round1.userRenamed)
        assertEquals("https://relay.example/1", round1.pairingUrl)
        assertEquals("s1", round1.password)

        val metaLocal = h2.toMetaJson()
        val roundLocal = PaseoHostProfile.fromMetaJson(metaLocal, "ws://wrong", "localpw")!!
        assertTrue(roundLocal.isLocalDaemon)
        assertEquals("Local", roundLocal.name)
        assertEquals(LocalPaseoDaemonManager.LOOPBACK_WS_URL, roundLocal.pairingUrl)
        assertEquals("localpw", roundLocal.password)
    }

    @Test
    fun localDaemonConfigPreservesUserPluginsAndEnforcesPhoneInvariants() {
        val existing = JSONObject()
            .put(
                "plugins",
                JSONObject().put(
                    "custom-plugin",
                    JSONObject().put("source", "npm").put("enabled", true),
                ),
            )
            .put("customTopKey", "keep-me")
            .toString()

        val outStr = LocalPaseoDaemonManager.buildConfigJson(
            existingJson = existing,
            bcryptHash = "\$2a\$08\$abcdefghijklmnopqrstuv1234567890123456789012345678901",
            relayEnabled = true,
            ringlyPluginPath = "/data/user/0/com.ringly.app/files/paseo-daemon/plugins/ringly",
            antigravitlyPluginPath = "/data/user/0/com.ringly.app/files/paseo-daemon/plugins/antigravitly",
        )
        val out = JSONObject(outStr)

        assertEquals("keep-me", out.getString("customTopKey"))
        assertEquals("127.0.0.1:6767", out.getJSONObject("daemon").getString("listen"))
        assertTrue(out.getJSONObject("daemon").getJSONObject("relay").getBoolean("enabled"))
        assertTrue(out.getJSONObject("daemon").getJSONObject("auth").getString("password").startsWith("\$2a\$08\$"))
        assertFalse(out.getJSONObject("features").getJSONObject("dictation").getBoolean("enabled"))
        assertTrue(out.getBoolean("pluginsEnabled"))

        val plugins = out.getJSONObject("plugins")
        assertTrue(plugins.has("custom-plugin"))
        assertEquals("directory", plugins.getJSONObject("ringly").getString("source"))
        assertEquals(
            "/data/user/0/com.ringly.app/files/paseo-daemon/plugins/ringly",
            plugins.getJSONObject("ringly").getString("path"),
        )
        assertTrue(plugins.getJSONObject("ringly").getBoolean("enabled"))
        assertEquals("directory", plugins.getJSONObject("antigravitly").getString("source"))
        assertTrue(plugins.getJSONObject("antigravitly").getBoolean("enabled"))

        // Empty bcryptHash removes daemon.auth.password so local daemon runs without password
        val openStr = LocalPaseoDaemonManager.buildConfigJson(
            existingJson = outStr,
            bcryptHash = "",
            relayEnabled = false,
            ringlyPluginPath = "/data/user/0/com.ringly.app/files/paseo-daemon/plugins/ringly",
            antigravitlyPluginPath = "/data/user/0/com.ringly.app/files/paseo-daemon/plugins/antigravitly",
        )
        val open = JSONObject(openStr)
        assertFalse(open.getJSONObject("daemon").has("auth"))
        assertFalse(open.getJSONObject("daemon").getJSONObject("relay").getBoolean("enabled"))
        assertTrue(open.getJSONObject("plugins").has("custom-plugin"))
        assertTrue(open.getJSONObject("plugins").has("antigravitly"))
    }

    @Test
    fun extractsRealEmbeddedRuntimeArchiveCleanly() {
        val archive = java.io.File("src/main/assets/paseo-daemon/runtime.tgz")
        if (!archive.exists()) return
        val tmpOut = java.nio.file.Files.createTempDirectory("ringly-tar-test").toFile()
        try {
            archive.inputStream().buffered().use { raw ->
                java.util.zip.GZIPInputStream(raw).use { gz ->
                    LocalPaseoDaemonManager.extractTar(gz, tmpOut)
                }
            }
            assertTrue(java.io.File(tmpOut, "node_modules/@getpaseo/cli/bin/paseo").exists())
            assertTrue(java.io.File(tmpOut, "node_modules/@getpaseo/server/package.json").exists())
            assertTrue(java.io.File(tmpOut, "node_modules/bcryptjs/package.json").exists())
            assertTrue(java.io.File(tmpOut, "npm/bin/npm-cli.js").exists())
            assertTrue(java.io.File(tmpOut, "plugins/ringly/paseo-plugin.json").exists())
            assertTrue(java.io.File(tmpOut, "plugins/antigravitly/paseo-plugin.json").exists())
            assertTrue(java.io.File(tmpOut, "providers/claude/cli.js").exists())
            assertTrue(java.io.File(tmpOut, "providers/pi/node_modules/@mariozechner/pi-coding-agent/dist/cli.js").exists())
            assertTrue(java.io.File(tmpOut, "providers/gem/bin/gem.mjs").exists())
            assertTrue(java.io.File(tmpOut, "providers/opencode/index.js").exists())
            assertTrue(java.io.File(tmpOut, "providers/opencode/.native-links.json").exists())
            assertTrue(java.io.File(tmpOut, "cert.pem").exists())
            val hostNameJs = java.io.File(tmpOut, "node_modules/@getpaseo/server/dist/server/server/host-name.js").readText()
            assertTrue(hostNameJs.contains("host-name.txt"))
            assertTrue(hostNameJs.contains("\"Local\""))
        } finally {
            tmpOut.deleteRecursively()
        }
    }

    @Test
    fun parsesAndClassifiesPocoF7RingHidGestures() {
        val keyLogLine =
            "W/MiuiInputKeyEventLog( 1806): keyCode:24 down:true eventTime:3377896 downTime:3377896 policyFlags:22000000 flags:8 metaState:0 deviceId:10 isScreenOn:true keyguardActive:false repeatCount:0"
        val ev1 = RingHidTapMonitor.parseLogLine(keyLogLine)
        assertNotNull(ev1)
        assertEquals(10, ev1!!.deviceId)
        assertEquals(24, ev1.keyCode)

        val motionDown =
            "I/MIUIInput( 1806): [MotionEvent] notifyMotion - eventTime=8462976465000, deviceId=10, source=0x1002, policyFlags=0x1, action=0x0, flags=0x0, downTime=8462976465000"
        val evDown = RingHidTapMonitor.parseLogLine(motionDown)
        assertNotNull(evDown)
        assertTrue(evDown!!.isMotion)
        assertFalse(evDown.isUp)

        val motionUp =
            "I/MIUIInput( 1806): [MotionEvent] notifyMotion - eventTime=8463145286000, deviceId=10, source=0x1002, policyFlags=0x0, action=0x1, flags=0x0, downTime=8462976465000"
        val evUp = RingHidTapMonitor.parseLogLine(motionUp)
        assertNotNull(evUp)
        assertTrue(evUp!!.isMotion && evUp.isUp)
        assertEquals(169L, evUp.eventTimeMs - evUp.downTimeMs)

        // Duration, KeyCode (3x = VOLUME_UP), & directional vector classification
        assertEquals(3, RingHidTapMonitor.classifyKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(2, RingHidTapMonitor.classifyKeyCode(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(1, RingHidTapMonitor.classifyBackgroundMotionDuration(119L))
        assertEquals(1, RingHidTapMonitor.classifyBackgroundMotionDuration(134L))
        assertEquals(2, RingHidTapMonitor.classifyBackgroundMotionDuration(148L))
        assertEquals(2, RingHidTapMonitor.classifyBackgroundMotionDuration(165L))
        assertEquals(1, RingHidTapMonitor.classifyMotionGesture(0f, -200f, 118L, 3))
        assertEquals(2, RingHidTapMonitor.classifyMotionGesture(0f, 200f, 120L, 3))
        assertEquals(3, RingHidTapMonitor.classifyMotionGesture(-200f, 0f, 120L, 3))
        assertEquals(4, RingHidTapMonitor.classifyMotionGesture(200f, 0f, 120L, 3))

        val keyUpLine =
            "W/MiuiInputKeyEventLog( 1806): keyCode:24 down:false eventTime:3377910 downTime:3377896 policyFlags:22000000 flags:8 metaState:0 deviceId:10 isScreenOn:true keyguardActive:false repeatCount:0"
        assertNull(RingHidTapMonitor.parseLogLine(keyUpLine))
    }

    @Test
    fun formatsShizukuGrantErrorsClearly() {
        val hyperOsMsg = ShizukuPermissionHelper.formatGrantError(
            "ERR(255): SecurityException: Granting permission requires android.permission.GRANT_RUNTIME_PERMISSIONS",
        )
        assertTrue(hyperOsMsg.contains("USB debugging (Security settings)"))
        assertEquals(
            "adb shell pm grant com.ringly.app android.permission.READ_LOGS",
            ShizukuPermissionHelper.ADB_GRANT_CMD,
        )
        assertEquals("custom failure", ShizukuPermissionHelper.formatGrantError("ERR: custom failure"))
    }

    @Test
    fun formatsPersistentNotificationHealthStats() {
        assertEquals(
            "♥ 72 bpm · 3,420 steps · SpO2 98%",
            RingForegroundService.formatNotificationHealthLine(72, 3420, 98),
        )
        assertEquals(
            "♥ -- bpm · -- steps · SpO2 --%",
            RingForegroundService.formatNotificationHealthLine(null, null, null),
        )
    }

    @Test
    fun coalescesBurstVitalMeasurementsIntoMinAvgMaxLogs() {
        val base = 1_798_236_134_000L
        val raw = listOf(
            // Legacy burst from one manual session (seconds apart -> coalesces into 1 record)
            VitalSummaryRecord(base, 80, 80, 80, false),
            VitalSummaryRecord(base + 2_000L, 76, 76, 76, false),
            VitalSummaryRecord(base + 8_000L, 84, 84, 84, false),
            // Separate later manual measurement (10 min later -> stays distinct with its own min/avg/max)
            VitalSummaryRecord(base + 600_000L, 72, 68, 76, true),
        )
        val out = HealthRepository.coalesceVitalSeries(raw)
        assertEquals(2, out.size)
        assertEquals(base + 8_000L, out[0].timestampMs)
        assertEquals(76, out[0].min)
        assertEquals(80, out[0].avg)
        assertEquals(84, out[0].max)
        assertTrue(out[0].manual)

        assertEquals(base + 600_000L, out[1].timestampMs)
        assertEquals(68, out[1].min)
        assertEquals(72, out[1].avg)
        assertEquals(76, out[1].max)
        assertTrue(out[1].manual)

        // Short live HR / SpO2 packets without 6-byte timestamp still parse cleanly
        val shortHr = Sr116Protocol.parsePacket(Sr116Protocol.buildPacket(Sr116Protocol.CMD_HR_DATA, 1, 1, byteArrayOf(78)))
        assertEquals(78, (shortHr as Sr116Protocol.Packet.HeartRate).bpm)
        val shortSpo2 = Sr116Protocol.parsePacket(Sr116Protocol.buildPacket(Sr116Protocol.CMD_SPO2_DATA, 1, 1, byteArrayOf(98)))
        assertEquals(98, (shortSpo2 as Sr116Protocol.Packet.Spo2).percent)

        // HR ACK (0x0007), HR Stop ACK (0x0008), HR End (0x0011), SpO2 ACK (0x0017) parse cleanly
        val hrAck = Sr116Protocol.parsePacket(Sr116Protocol.cmdOpenHeartRate()) as Sr116Protocol.Packet.HeartRateAck
        assertTrue(hrAck.opened)
        val hrStopAck = Sr116Protocol.parsePacket(Sr116Protocol.cmdCloseHeartRate()) as Sr116Protocol.Packet.HeartRateAck
        assertFalse(hrStopAck.opened)
        val hrEnd = Sr116Protocol.parsePacket(Sr116Protocol.buildPacket(Sr116Protocol.CMD_HR_END, 1, 1, null))
        assertTrue(hrEnd is Sr116Protocol.Packet.HeartRateFinished)
        val spAck = Sr116Protocol.parsePacket(Sr116Protocol.cmdOpenCloseSpo2(true)) as Sr116Protocol.Packet.Spo2Ack
        assertEquals(true, spAck.opened)
    }

    @Test
    fun combinesHeartRateAndOxygenIntoSingleChronologicalVitalsRecord() {
        val t1 = 1_798_271_999_000L
        val t2 = 1_798_278_000_000L
        val t3 = 1_798_281_600_000L
        val hrs = listOf(
            VitalSummaryRecord(t1, 76, 76, 76, manual = false),
            VitalSummaryRecord(t2, 78, 74, 82, manual = true),
            VitalSummaryRecord(t3, 81, 79, 84, manual = false),
        )
        val spo2s = listOf(
            VitalSummaryRecord(t1, 99, 99, 99, manual = false),
            VitalSummaryRecord(t2 + 25_000L, 98, 98, 99, manual = true),
        )
        val combined = HealthRepository.combineVitalSeries(hrs, spo2s)
        assertEquals(3, combined.size)

        assertEquals(t1, combined[0].timestampMs)
        assertEquals(76, combined[0].hrAvg)
        assertEquals(99, combined[0].spo2)
        assertFalse(combined[0].manual)

        assertEquals(t2 + 25_000L, combined[1].timestampMs)
        assertEquals(74, combined[1].hrMin)
        assertEquals(78, combined[1].hrAvg)
        assertEquals(82, combined[1].hrMax)
        assertEquals(98, combined[1].spo2)
        assertTrue(combined[1].manual)

        assertEquals(t3, combined[2].timestampMs)
        assertEquals(81, combined[2].hrAvg)
        assertNull(combined[2].spo2)
    }

    @Test
    fun computesDailyHrSummaryAndBackfillsManualSessionFromFlashBucket() {
        val dayBase = 1_798_271_999_000L
        val recs = listOf(
            VitalSummaryRecord(dayBase - 36_000_000L, 131, 131, 131, manual = false),
            VitalSummaryRecord(dayBase, 68, 68, 68, manual = false),
            VitalSummaryRecord(dayBase + 3_600_000L, 76, 74, 80, manual = true),
            VitalSummaryRecord(dayBase + 7_200_000L, 92, 92, 92, manual = false),
        )
        val summary = HealthRepository.computeDayHrSummary(recs)
        assertNotNull(summary)
        assertEquals(3, summary!!.count)
        assertEquals(68, summary.min)
        assertEquals(79, summary.avg)
        assertEquals(92, summary.max)

        val manualTs = 1_798_279_920_000L
        val flashTs = manualTs + 179_000L
        val target = HealthRepository.findManualBackfillTargetTs(
            flashTsMs = flashTs,
            manualSpo2Timestamps = listOf(manualTs),
            existingHrTimestamps = listOf(dayBase),
        )
        assertEquals(manualTs, target)

        val alreadyFilled = HealthRepository.findManualBackfillTargetTs(
            flashTsMs = flashTs,
            manualSpo2Timestamps = listOf(manualTs),
            existingHrTimestamps = listOf(dayBase, manualTs),
        )
        assertNull(alreadyFilled)
    }

    @Test
    fun triggersSecondHrPulsePassWhenSamplesAreFlatOrTooFew() {
        assertFalse(RingForegroundService.needsHrSpreadPass(emptyList(), spreadPassUsed = false))
        assertTrue(RingForegroundService.needsHrSpreadPass(listOf(67), spreadPassUsed = false))
        assertTrue(RingForegroundService.needsHrSpreadPass(listOf(67, 67, 67, 67, 67), spreadPassUsed = false))
        assertTrue(RingForegroundService.needsHrSpreadPass(listOf(67, 70), spreadPassUsed = false))
        assertFalse(RingForegroundService.needsHrSpreadPass(listOf(67, 70, 68), spreadPassUsed = false))
        assertFalse(RingForegroundService.needsHrSpreadPass(listOf(67, 67), spreadPassUsed = true))
    }

    @Test
    fun lockScreenGatingAllows4xTapWhileBlocking1xTo3xUnlocked() {
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(2, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(3, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(4, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = true))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(4, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = true))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = true, tapsOnlyWhenLocked = true, isDeviceLocked = false))

        assertTrue(HealthRepository.isFlashBucketTimestamp(1_798_289_099_000L))
        assertFalse(HealthRepository.isFlashBucketTimestamp(1_798_288_810_310L))

        assertTrue(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 1, spo2SampleCount = 0))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 2, spo2SampleCount = 0))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 1, spo2SampleCount = 1))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = true, hrSampleCount = 1, spo2SampleCount = 0))
    }

    @Test
    fun suppressesRedundantFiveMinuteFlashBucketsWithinConfiguredInterval() {
        val t1419 = 1_798_291_192_000L
        val t1424 = 1_798_291_499_000L
        val t1429 = 1_798_291_799_000L
        val t1519 = 1_798_294_799_000L
        val oneHourGapMs = 55 * 60_000L

        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t1424, listOf(t1419), oneHourGapMs))
        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t1429, listOf(t1419), oneHourGapMs))
        assertFalse(HealthRepository.shouldSuppressStandaloneFlash(t1519, listOf(t1419), oneHourGapMs))

        val backfillTarget = HealthRepository.findSessionBackfillTargetTs(
            flashTsMs = t1424,
            sessionSpo2Timestamps = listOf(t1419),
            existingHrTimestamps = emptyList(),
        )
        assertEquals(t1419, backfillTarget)

        assertFalse(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = false, gattReallyConnected = true, msSinceHidToggle = 5_000L))
        assertTrue(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = true, gattReallyConnected = true, msSinceHidToggle = 5_000L))
        assertTrue(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = false, gattReallyConnected = false, msSinceHidToggle = 5_000L))
        assertFalse(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = true, gattReallyConnected = true, msSinceHidToggle = 500L))

        assertEquals(60, RingForegroundService.resolveRingOnboardAutoIntervalMin(60))
        assertEquals(15, RingForegroundService.resolveRingOnboardAutoIntervalMin(15))
        assertEquals(240, RingForegroundService.resolveRingOnboardAutoIntervalMin(0))

        val t1959 = 1_798_311_599_462L
        val t2059 = 1_798_315_169_000L
        val t2110 = 1_798_315_800_000L
        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t2059, listOf(t1959), 65 * 60_000L))
        assertFalse(HealthRepository.shouldSuppressStandaloneFlash(t2110, listOf(t1959), 65 * 60_000L))

        val filtered = HealthRepository.filterHrOutliers(listOf(131, 76, 78, 74, 80, 77))
        assertEquals(listOf(76, 78, 74, 80, 77), filtered)
        assertEquals(74, filtered.min())
        assertEquals(80, filtered.max())
    }
}
