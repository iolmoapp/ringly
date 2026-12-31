package com.ringly.app

import android.view.KeyEvent
import com.ringly.app.ble.Sr116Protocol
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.PaseoHostProfile
import com.ringly.app.config.PlatformSettings
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.SpeakPolicy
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

        val releaseZeroRaw = Sr116Protocol.buildPacket(Sr116Protocol.CMD_BUTTON_EVENT, 1, 1, byteArrayOf(0))
        val releaseZero = Sr116Protocol.parsePacket(releaseZeroRaw) as Sr116Protocol.Packet.ButtonEvent
        assertEquals(false, releaseZero.pressed)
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
        assertTrue(defaults.paseoHosts.isEmpty())
        assertNull(defaults.activeHostOrNull())
        assertNull(defaults.nextHostAfter())
        assertEquals("http://127.0.0.1:6767/__ringly_bridge__/paseo-bridge.html", PaseoRelayBridge.BRIDGE_VIRTUAL_URL)

        val defaultHost = PaseoHostProfile(id = RinglySettingsStore.DEFAULT_REMOTE_HOST_ID, name = "Paseo Host")
        assertEquals(
            listOf(MicSourceId.RING, MicSourceId.EARBUDS, MicSourceId.PHONE),
            defaults.micInputOrder,
        )
        assertEquals(SpeakPolicy.EARBUDS_ONLY, defaults.outputPolicy)
        assertEquals("auto", defaultHost.paseoThinkingLevel)
        assertEquals("auto", defaultHost.paseoAccountId)
        assertEquals("/", defaultHost.paseoProjectPath)
        assertEquals(30, defaultHost.paseoAutoArchiveMin)
        assertEquals("archive", defaultHost.paseoAutoArchiveAction)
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
            discoveredHostname = "MacBook Pro",
        )
        val h2 = PaseoHostProfile(id = "phone", name = "Local", pairingUrl = "ws://127.0.0.1:6767/ws")
        val h3 = PaseoHostProfile(id = "vps", name = "Work VPS", pairingUrl = "ws://10.0.0.5:6767/ws", password = "s3")
        val cfg = PlatformSettings(paseoHosts = listOf(h1, h2, h3), activePaseoHostId = "mac")

        assertEquals("Local", cfg.nextHostAfter("mac")?.name)
        assertEquals("Work VPS", cfg.nextHostAfter("phone")?.name)
        assertEquals("MacBook Pro", cfg.nextHostAfter("vps")?.name)
        assertTrue(h2.isLoopbackEndpoint())
        assertFalse(h1.isLoopbackEndpoint())

        // Updating active host or non-active host modifies only that host
        val updated = cfg.withActiveHostUpdated { it.copy(paseoModel = "gemini/auto") }
            .withHostUpdated("vps") { it.copy(paseoModel = "claude/sonnet") }
        assertEquals("gemini/auto", updated.activeHostOrNull()?.paseoModel)
        assertEquals("auto", updated.paseoHosts[1].paseoModel)
        assertEquals("claude/sonnet", updated.hostById("vps")?.paseoModel)

        // Meta JSON omits pairingUrl and password and defaults permission mode to full_access
        assertEquals("full_access", h1.paseoPermissionMode)
        val meta1 = h1.copy(paseoPermissionMode = "plan").toMetaJson()
        assertFalse(meta1.has("pairingUrl"))
        assertFalse(meta1.has("password"))
        assertEquals("plan", meta1.getString("paseoPermissionMode"))
        val round1 = PaseoHostProfile.fromMetaJson(meta1, "https://relay.example/1", "s1")!!
        assertEquals("MacBook Pro", round1.name)
        assertEquals("MacBook Pro", round1.discoveredHostname)
        assertEquals("https://relay.example/1", round1.pairingUrl)
        assertEquals("s1", round1.password)
        assertEquals("plan", round1.paseoPermissionMode)
        // Missing paseoPermissionMode in older saved JSON defaults safely to full_access
        meta1.remove("paseoPermissionMode")
        val legacyRound = PaseoHostProfile.fromMetaJson(meta1, "https://relay.example/1", "s1")!!
        assertEquals("full_access", legacyRound.paseoPermissionMode)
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

        // Banner lines must NEVER falsely mark the logcat stream as approved!
        assertFalse(RingHidTapMonitor.isRealSystemInputLogLine("--------- beginning of main"))
        assertFalse(RingHidTapMonitor.isRealSystemInputLogLine("I/RingForegroundService( 1594): [BLE] Connected"))
        assertTrue(RingHidTapMonitor.isRealSystemInputLogLine(motionDown))
        assertTrue(RingHidTapMonitor.isRealSystemInputLogLine(keyLogLine))

        // Shizuku uid-2000 relay pre-filter forwards only actionable input & evgrab lines
        assertFalse(com.ringly.app.input.ShizukuGrantUserService.shouldForwardHidLogLine("--------- beginning of main"))
        assertFalse(com.ringly.app.input.ShizukuGrantUserService.shouldForwardHidLogLine(keyUpLine))
        assertTrue(com.ringly.app.input.ShizukuGrantUserService.shouldForwardHidLogLine(motionDown))
        assertTrue(com.ringly.app.input.ShizukuGrantUserService.shouldForwardHidLogLine(motionUp))
        assertTrue(com.ringly.app.input.ShizukuGrantUserService.shouldForwardHidLogLine(keyLogLine))
        assertTrue(com.ringly.app.input.ShizukuGrantUserService.shouldForwardEvgrabLine("EVGRAB_READY"))
        assertTrue(com.ringly.app.input.ShizukuGrantUserService.shouldForwardEvgrabLine("EVGRAB_MOTION dx=0 dy=-240 dur=122 moves=4 time=9900"))
        assertFalse(com.ringly.app.input.ShizukuGrantUserService.shouldForwardEvgrabLine("random stderr line"))

        // Linux evdev EVIOCGRAB parsing (suppresses SR116 Short Video Controls at kernel level)
        assertEquals(RingHidTapMonitor.ParsedEvgrabEvent.Ready, RingHidTapMonitor.parseEvgrabLine("EVGRAB_READY"))
        assertEquals(RingHidTapMonitor.ParsedEvgrabEvent.Fallback, RingHidTapMonitor.parseEvgrabLine("EVGRAB_FALLBACK"))
        val evMotion = RingHidTapMonitor.parseEvgrabLine("EVGRAB_MOTION dx=4 dy=-310 dur=124 moves=5 time=55123")
            as RingHidTapMonitor.ParsedEvgrabEvent.Motion
        assertEquals(4, evMotion.dx)
        assertEquals(-310, evMotion.dy)
        assertEquals(124L, evMotion.durationMs)
        assertEquals(5, evMotion.moves)
        assertEquals(1, RingHidTapMonitor.classifyMotionGesture(evMotion.dx.toFloat(), evMotion.dy.toFloat(), evMotion.durationMs, evMotion.moves))

        val evKey = RingHidTapMonitor.parseEvgrabLine("EVGRAB_KEY code=115 time=55200")
            as RingHidTapMonitor.ParsedEvgrabEvent.Key
        assertEquals(115, evKey.linuxKeyCode)
        assertEquals(KeyEvent.KEYCODE_VOLUME_UP, evKey.androidKeyCode)
        assertEquals(3, RingHidTapMonitor.classifyKeyCode(evKey.androidKeyCode))
        assertEquals(KeyEvent.KEYCODE_VOLUME_DOWN, RingHidTapMonitor.mapLinuxKeyCode(114))
        assertEquals(KeyEvent.KEYCODE_BACK, RingHidTapMonitor.mapLinuxKeyCode(158))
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
    fun coalescesBurstVitalMeasurementsIntoSettledLogsWithoutFlippingAutoToManual() {
        val base = 1_798_236_134_000L
        val raw = listOf(
            // Auto burst from one session (seconds apart -> coalesces into 1 settled Auto record)
            VitalSummaryRecord(base, 80, 80, 80, false),
            VitalSummaryRecord(base + 2_000L, 76, 76, 76, false),
            VitalSummaryRecord(base + 8_000L, 84, 84, 84, false),
            // Separate later manual measurement (10 min later -> stays distinct & Manual)
            VitalSummaryRecord(base + 600_000L, 72, 68, 76, true),
        )
        val out = HealthRepository.coalesceVitalSeries(raw)
        assertEquals(2, out.size)
        assertEquals(base + 8_000L, out[0].timestampMs)
        assertEquals(80, out[0].min)
        assertEquals(80, out[0].avg)
        assertEquals(80, out[0].max)
        assertFalse(out[0].manual)

        assertEquals(base + 600_000L, out[1].timestampMs)
        assertEquals(72, out[1].min)
        assertEquals(72, out[1].avg)
        assertEquals(72, out[1].max)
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
    fun computesDailyHrAndSpo2SummariesUsingSettledLoraFitFormula() {
        val dayBase = 1_798_271_999_000L
        val recs = listOf(
            VitalSummaryRecord(dayBase - 36_000_000L, 131, 131, 131, manual = false),
            VitalSummaryRecord(dayBase, 68, 68, 68, manual = false),
            // Legacy polluted min/max (53..103) must NOT corrupt daily min/max; only settled avg (76) counts!
            VitalSummaryRecord(dayBase + 3_600_000L, 76, 53, 103, manual = true),
            VitalSummaryRecord(dayBase + 7_200_000L, 92, 92, 92, manual = false),
        )
        val summary = HealthRepository.computeDayHrSummary(recs)
        assertNotNull(summary)
        assertEquals(3, summary!!.count)
        assertEquals(68, summary.min)
        assertEquals(79, summary.avg)
        assertEquals(92, summary.max)
        assertEquals(92, summary.latest)

        val spo2Recs = listOf(
            VitalSummaryRecord(dayBase, 97, 97, 97, manual = false),
            VitalSummaryRecord(dayBase + 3_600_000L, 99, 99, 99, manual = true),
            VitalSummaryRecord(dayBase + 7_200_000L, 98, 98, 98, manual = false),
        )
        val spo2Summary = HealthRepository.computeDaySpo2Summary(spo2Recs)
        assertNotNull(spo2Summary)
        assertEquals(3, spo2Summary!!.count)
        assertEquals(97, spo2Summary.min)
        assertEquals(98, spo2Summary.avg)
        assertEquals(99, spo2Summary.max)
        assertEquals(98, spo2Summary.latest)

        // Settled HR drops warm-up first frame (>=4 samples) & rejects >15 bpm spikes
        assertEquals(77, HealthRepository.computeSettledHr(listOf(53, 76, 78, 74, 80, 131)))
        assertEquals(75, HealthRepository.computeSettledHr(listOf(75)))
        assertEquals(98, HealthRepository.computeSettledSpo2(listOf(98, 99, 98, 88)))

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
    fun identifiesFlashBucketTimestamps() {
        assertTrue(HealthRepository.isFlashBucketTimestamp(1_798_289_099_000L))
        assertFalse(HealthRepository.isFlashBucketTimestamp(1_798_288_810_310L))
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

        assertEquals(true to 60, RingForegroundService.resolveRingOnboardAutoConfig(60))
        assertEquals(true to 15, RingForegroundService.resolveRingOnboardAutoConfig(15))
        assertEquals(true to 240, RingForegroundService.resolveRingOnboardAutoConfig(360))
        assertEquals(false to 30, RingForegroundService.resolveRingOnboardAutoConfig(0))
        assertEquals(60, RingForegroundService.resolveRingOnboardAutoIntervalMin(60))
        assertEquals(15, RingForegroundService.resolveRingOnboardAutoIntervalMin(15))
        assertEquals(0, RingForegroundService.resolveRingOnboardAutoIntervalMin(0))

        // Auto-vitals scheduling never fires 60s after app open when prior anchor expired or manual-only.
        val now = 1_800_000_000_000L
        assertEquals(0L, RingForegroundService.computeNextAutoVitalsAtMs(now, intervalMin = 0, anchorMs = now - 3_600_000L))
        assertEquals(now + 60 * 60_000L, RingForegroundService.computeNextAutoVitalsAtMs(now, intervalMin = 60, anchorMs = 0L))
        assertEquals(now + 60 * 60_000L, RingForegroundService.computeNextAutoVitalsAtMs(now, intervalMin = 60, anchorMs = now - 2 * 3_600_000L))
        assertEquals(now + 40 * 60_000L, RingForegroundService.computeNextAutoVitalsAtMs(now, intervalMin = 60, anchorMs = now - 20 * 60_000L))
        assertEquals(now + 15 * 60_000L, RingForegroundService.computeNextAutoVitalsAtMs(now, intervalMin = 15, anchorMs = now - 15 * 60_000L))

        // Only a fresh explicit manual request (<= 30s) may start once BLE connects.
        assertFalse(RingForegroundService.shouldStartPendingManualVitalsOnConnect(0L, now))
        assertTrue(RingForegroundService.shouldStartPendingManualVitalsOnConnect(now - 5_000L, now))
        assertTrue(RingForegroundService.shouldStartPendingManualVitalsOnConnect(now - 30_000L, now))
        assertFalse(RingForegroundService.shouldStartPendingManualVitalsOnConnect(now - 31_000L, now))
        assertFalse(RingForegroundService.shouldStartPendingManualVitalsOnConnect(now + 1_000L, now))

        // Backfilling an unpaired onboard reading (00:44:16) must NOT be blocked by an unrelated complete session 106s earlier (00:42:30).
        val t004230 = 1_798_674_150_059L
        val t004416 = 1_798_674_256_000L
        val t004459 = 1_798_674_299_000L
        assertEquals(
            t004416,
            HealthRepository.findSessionBackfillTargetTs(
                flashTsMs = t004459,
                sessionSpo2Timestamps = listOf(t004230, t004416),
                existingHrTimestamps = listOf(t004230),
            ),
        )

        // Post-session trailing packets: ignore duplicates, backfill missing partner metric, pass through fresh onboard packets.
        assertEquals(
            RingForegroundService.PostSessionVitalAction.IGNORE_TRAILING_ECHO,
            RingForegroundService.classifyPostSessionVital(now + 15_000L, now, now - 40_000L, alreadyHasMetric = true),
        )
        assertEquals(
            RingForegroundService.PostSessionVitalAction.BACKFILL_SESSION,
            RingForegroundService.classifyPostSessionVital(now + 15_000L, now, now - 40_000L, alreadyHasMetric = false),
        )
        assertEquals(
            RingForegroundService.PostSessionVitalAction.UNSOLICITED,
            RingForegroundService.classifyPostSessionVital(now + 35_000L, now, now - 40_000L, alreadyHasMetric = false),
        )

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

    @Test
    fun normalizesQuietRingMicPcm16AndRejectsSilence() {
        // Silence should return null immediately.
        val silent = ByteArray(3200)
        assertNull(com.ringly.app.audio.OnDeviceSpeechTranscriber.normalizePcm16ForSpeech(silent))

        // Quiet ring mic signal (~400 peak with +200 DC offset) should center and boost toward ~65% full scale.
        val sampleCount = 1600
        val quiet = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = 200 + if (i % 2 == 0) 400 else -400
            quiet[i * 2] = (s and 0xFF).toByte()
            quiet[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val boosted = com.ringly.app.audio.OnDeviceSpeechTranscriber.normalizePcm16ForSpeech(quiet)
        assertNotNull(boosted)
        var maxAbs = 0
        for (i in 0 until sampleCount) {
            val lo = boosted!![i * 2].toInt() and 0xFF
            val hi = boosted[i * 2 + 1].toInt()
            val v = kotlin.math.abs((hi shl 8) or lo)
            if (v > maxAbs) maxAbs = v
        }
        assertTrue("Expected boosted peak >= 15000, got $maxAbs", maxAbs >= 15_000)
    }
}
