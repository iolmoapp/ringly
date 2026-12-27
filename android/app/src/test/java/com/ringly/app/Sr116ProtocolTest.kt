package com.ringly.app

import android.view.KeyEvent
import com.ringly.app.ai.GemMcpClient
import com.ringly.app.ai.GemWebClient
import com.ringly.app.ble.Sr116Protocol
import com.ringly.app.config.GemMcpServerRecord
import com.ringly.app.config.GemSkillRecord
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.PlatformSettings
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.config.VoicePlatformId
import com.ringly.app.health.HealthRepository
import com.ringly.app.health.VitalSummaryRecord
import com.ringly.app.input.RingHidTapMonitor
import com.ringly.app.input.ShizukuPermissionHelper
import com.ringly.app.service.RingForegroundService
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
    fun gemWebProtocolHelpersWorkAccurately() {
        assertEquals("it", GemWebClient.detectLanguage("Ciao, come stanno gli agenti oggi? Quanti passi ho fatto?"))
        assertEquals("en", GemWebClient.detectLanguage("How are my agents doing and what is my ring battery?"))
        assertEquals("it", GemWebClient.detectLanguage("Hello", preferred = "it"))

        // Markdown cleaning for Phone Neural TTS
        assertEquals(
            "Hello world check link here",
            GemWebClient.cleanForSpeech("## **Hello** `world`\n- check [link](https://example.com) here"),
        )

        // Cookie & Copy as cURL extraction + authuser detection
        val curl = "curl 'https://gemini.google.com/u/2/app' -H 'cookie: SAPISID=abc123; __Secure-1PSID=xyz'"
        assertEquals("SAPISID=abc123; __Secure-1PSID=xyz", GemWebClient.extractCookieHeaderFromInput(curl))
        assertEquals("2", GemWebClient.extractAuthuserFromRawInput(curl))
        assertTrue(GemWebClient.hasSigningCookies("SAPISID=abc123; __Secure-1PSID=xyz"))
        assertFalse(GemWebClient.hasSigningCookies("SID=only"))

        // SAPISIDHASH format check
        val auth = GemWebClient.buildSapisidAuthorizationHeader("SAPISID=secret1; __Secure-1PAPISID=secret2", nowSec = 1700000000L)
        assertTrue(auth.contains("SAPISIDHASH 1700000000_"))
        assertTrue(auth.contains("SAPISID1PHASH 1700000000_"))

        // Cookie merge preserves existing keys & updates rotated __Secure-1PSIDTS
        val (merged, changed) = GemWebClient.mergeCookieHeader(
            "SAPISID=a; __Secure-1PSIDTS=old_ts",
            listOf("__Secure-1PSIDTS=new_ts; Path=/; Secure; HttpOnly"),
        )
        assertTrue(changed)
        assertTrue(merged.contains("SAPISID=a"))
        assertTrue(merged.contains("__Secure-1PSIDTS=new_ts"))

        // WebChannel frame parser splits length-prefixed JSON arrays & keeps partial remainder
        val (frames, rem) = GemWebClient.parseWebChannelFrames("18\n[[1,[\"hello\"]]]\n[[2,")
        assertEquals(1, frames.size)
        assertEquals("[[2,", rem)

        // Chat URL formatting strips c_ prefix & respects authuser slot
        assertEquals("https://gemini.google.com/app/1234abcd", GemWebClient.chatUrl("c_1234abcd", "0"))
        assertEquals("https://gemini.google.com/u/1/app/1234abcd", GemWebClient.chatUrl("c_1234abcd", "1"))

        // Idle chat reset logic
        val now = 1_800_000_000_000L
        assertTrue(RingForegroundService.shouldResetGemSession("", "acc1", "acc1", now - 60_000L, now, 30))
        assertTrue(RingForegroundService.shouldResetGemSession("c_1", "acc1", "acc2", now - 60_000L, now, 30))
        assertFalse(RingForegroundService.shouldResetGemSession("c_1", "acc1", "acc1", now - 10 * 60_000L, now, 30))
        assertTrue(RingForegroundService.shouldResetGemSession("c_1", "acc1", "acc1", now - 31 * 60_000L, now, 30))
        assertFalse(RingForegroundService.shouldResetGemSession("c_1", "acc1", "acc1", now - 999 * 60_000L, now, 0))
    }

    @Test
    fun defaultsMatchUserPriorityAndRoutingSpec() {
        val defaults = PlatformSettings()
        assertEquals(
            listOf(VoicePlatformId.PASEO, VoicePlatformId.GEMINI_ASSISTANT),
            defaults.platformPriority,
        )
        assertEquals("Gemini Assistant", VoicePlatformId.GEMINI_ASSISTANT.label)
        assertEquals(VoicePlatformId.GEMINI_ASSISTANT, VoicePlatformId.fromId("phone_assistant"))
        assertEquals(VoicePlatformId.GEMINI_ASSISTANT, VoicePlatformId.fromId("gemini_api"))
        assertEquals(
            listOf(MicSourceId.RING, MicSourceId.EARBUDS, MicSourceId.PHONE),
            defaults.micInputOrder,
        )
        assertEquals(SpeakPolicy.EARBUDS_ONLY, defaults.outputPolicy)
        assertEquals("auto", defaults.gemAccountId)
        assertEquals("auto", defaults.gemModel)
        assertEquals("high", defaults.gemThinkingLevel)
        assertEquals(30, defaults.gemIdleResetMin)
        assertEquals("auto", defaults.paseoThinkingLevel)
        assertEquals("auto", defaults.paseoAccountId)
        assertEquals("/", defaults.paseoProjectPath)
        assertEquals(30, defaults.paseoAutoArchiveMin)
        assertEquals("archive", defaults.paseoAutoArchiveAction)
        assertFalse(defaults.tapsOnlyWhenLocked)
        assertTrue(defaults.holdVoiceEnabled)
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
        val t1 = 1_798_271_999_000L // Periodic 0x0024 record with shared timestamp
        val t2 = 1_798_278_000_000L // Manual Phase 1 (HR) + Phase 2 (SpO2 25s later)
        val t3 = 1_798_281_600_000L // Legacy HR-only record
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
        val dayBase = 1_798_271_999_000L // 2026-12-26 08:59:59
        val recs = listOf(
            VitalSummaryRecord(dayBase - 36_000_000L, 131, 131, 131, manual = false), // previous day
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

        // Manual SpO2-only session at 11:12 backfilled by ring's 11:14:59 5-min flash bucket
        val manualTs = 1_798_279_920_000L
        val flashTs = manualTs + 179_000L
        val target = HealthRepository.findManualBackfillTargetTs(
            flashTsMs = flashTs,
            manualSpo2Timestamps = listOf(manualTs),
            existingHrTimestamps = listOf(dayBase),
        )
        assertEquals(manualTs, target)

        // Already has HR for that manual session -> should NOT return a backfill target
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
        // When tapsOnlyWhenLocked = true and phone is unlocked: 1x-3x ignored, 4x still fires!
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(2, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertTrue(RingForegroundService.shouldIgnoreTapForLockState(3, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(4, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = false))
        // When locked, all 1x-4x fire.
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = true))
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(4, isManualTest = false, tapsOnlyWhenLocked = true, isDeviceLocked = true))
        // Manual UI/ADB tests always bypass lock gating.
        assertFalse(RingForegroundService.shouldIgnoreTapForLockState(1, isManualTest = true, tapsOnlyWhenLocked = true, isDeviceLocked = false))

        // Flash bucket detection distinguishes :59.000 flash rows from live auto/manual sessions.
        assertTrue(HealthRepository.isFlashBucketTimestamp(1_798_289_099_000L)) // 13:44:59.000
        assertFalse(HealthRepository.isFlashBucketTimestamp(1_798_288_810_310L)) // 13:40:10.310 auto session

        // Auto single-sample motion artifacts (1 HR, 0 SpO2) are discarded & retried, while manual or multi-sample saves.
        assertTrue(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 1, spo2SampleCount = 0))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 2, spo2SampleCount = 0))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = false, hrSampleCount = 1, spo2SampleCount = 1))
        assertFalse(RingForegroundService.isUnreliableAutoMotionReading(wasManual = true, hrSampleCount = 1, spo2SampleCount = 0))
    }

    @Test
    fun suppressesRedundantFiveMinuteFlashBucketsWithinConfiguredInterval() {
        val t1419 = 1_798_291_192_000L // 14:19:52 live auto run
        val t1424 = 1_798_291_499_000L // 14:24:59 (+5m07s ring flash echo)
        val t1429 = 1_798_291_799_000L // 14:29:59 (+10m07s ring flash echo)
        val t1519 = 1_798_294_799_000L // 15:19:59 (+60m07s next hour)
        val oneHourGapMs = 55 * 60_000L

        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t1424, listOf(t1419), oneHourGapMs))
        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t1429, listOf(t1419), oneHourGapMs))
        assertFalse(HealthRepository.shouldSuppressStandaloneFlash(t1519, listOf(t1419), oneHourGapMs))

        // Backfill still matches 5m07s delta (14:19:52 -> 14:24:59) cleanly
        val backfillTarget = HealthRepository.findSessionBackfillTargetTs(
            flashTsMs = t1424,
            sessionSpo2Timestamps = listOf(t1419),
            existingHrTimestamps = emptyList(),
        )
        assertEquals(t1419, backfillTarget)

        // Standby HID sleep does NOT drop a healthy STATE_CONNECTED GATT link; screen-ON user disconnect or dead GATT does.
        assertFalse(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = false, gattReallyConnected = true, msSinceHidToggle = 5_000L))
        assertTrue(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = true, gattReallyConnected = true, msSinceHidToggle = 5_000L))
        assertTrue(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = false, gattReallyConnected = false, msSinceHidToggle = 5_000L))
        assertFalse(RingForegroundService.shouldDropGattOnInputRemoval(screenInteractive = true, gattReallyConnected = true, msSinceHidToggle = 500L))

        // Onboard 0x001E PPG interval always stays enabled (15..240m; 240m in manual-only mode).
        assertEquals(60, RingForegroundService.resolveRingOnboardAutoIntervalMin(60))
        assertEquals(15, RingForegroundService.resolveRingOnboardAutoIntervalMin(15))
        assertEquals(240, RingForegroundService.resolveRingOnboardAutoIntervalMin(0))

        // Standalone :59 flash record (20:59:29) within interval+5m (65m) of 19:59:59 manual run is suppressed!
        val t1959 = 1_798_311_599_462L
        val t2059 = 1_798_315_169_000L // +59m29s -> < 65m gap -> MUST suppress!
        val t2110 = 1_798_315_800_000L // +70m00s -> >= 65m true offline gap -> allowed!
        assertTrue(HealthRepository.shouldSuppressStandaloneFlash(t2059, listOf(t1959), 65 * 60_000L))
        assertFalse(HealthRepository.shouldSuppressStandaloneFlash(t2110, listOf(t1959), 65 * 60_000L))

        // HR outlier filter drops spurious 131 bpm warm-up spike while preserving real 74-80 bpm spread.
        val filtered = HealthRepository.filterHrOutliers(listOf(131, 76, 78, 74, 80, 77))
        assertEquals(listOf(76, 78, 74, 80, 77), filtered)
        assertEquals(74, filtered.min())
        assertEquals(80, filtered.max())
    }

    @Test
    fun injectsSkillsAndParsesMcpToolCallsAndSseResponses() {
        val skill = GemSkillRecord(
            id = "skill:concise",
            name = "concise",
            description = "Keep replies brief",
            content = "Reply in 1-2 short sentences.",
            enabled = true,
            source = "skillsly",
        )
        val mcp = GemMcpServerRecord(
            id = "mcp:weather",
            name = "weather",
            transport = "http",
            url = "https://mcp.example.com/sse",
            description = "Live weather tools",
            enabled = true,
            requiresAuth = false,
            source = "mcpsly",
        )
        val promptFirst = GemWebClient.buildPromptWithSkillsAndMcp(
            userPrompt = "What is the weather in Milan?",
            isFirstTurn = true,
            enabledSkills = listOf(skill),
            enabledMcps = listOf(mcp),
            toolNonce = "abcd1234",
        )
        assertTrue(promptFirst.contains("=== ACTIVE SKILLS ==="))
        assertTrue(promptFirst.contains("Reply in 1-2 short sentences."))
        assertTrue(promptFirst.contains("=== CLIENT MCP TOOLS ==="))
        assertTrue(promptFirst.contains("<gem_tool_call_abcd1234>"))

        // Follow-up turn omits re-injecting skills while keeping MCP tool instructions
        val promptFollowup = GemWebClient.buildPromptWithSkillsAndMcp(
            userPrompt = "And tomorrow?",
            isFirstTurn = false,
            enabledSkills = listOf(skill),
            enabledMcps = listOf(mcp),
            toolNonce = "abcd1234",
        )
        assertFalse(promptFollowup.contains("=== ACTIVE SKILLS ==="))
        assertTrue(promptFollowup.contains("=== CLIENT MCP TOOLS ==="))

        // Extracts nonce-bound tool call cleanly & strips tool tags from TTS output
        val replyWithTool = """Checking now. <gem_tool_call_abcd1234>{"name":"mcp_call_tool","arguments":{"server":"weather","tool":"forecast","arguments":{"city":"Milan"}}}</gem_tool_call_abcd1234>"""
        val calls = GemWebClient.extractToolCalls(replyWithTool, "abcd1234")
        assertEquals(1, calls.size)
        assertEquals("mcp_call_tool", calls[0].name)
        assertEquals("weather", calls[0].arguments.optString("server"))
        assertEquals("forecast", calls[0].arguments.optString("tool"))
        assertEquals("Checking now.", GemWebClient.cleanForSpeech(replyWithTool))

        // GemMcpClient parses both plain JSON-RPC and text/event-stream SSE responses
        val jsonObj = GemMcpClient.parseJsonOrSse("""{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"forecast"}]}}""", "application/json")
        assertNotNull(jsonObj)
        assertEquals(1, jsonObj!!.getJSONObject("result").getJSONArray("tools").length())

        val sseRaw = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"21C sunny\"}]}}\n\n"
        val sseObj = GemMcpClient.parseJsonOrSse(sseRaw, "text/event-stream")
        assertNotNull(sseObj)
        assertEquals("21C sunny", sseObj!!.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"))

        // Exact otAQ7b data[15] model parsing + display naming matches Paseo Gemini harness (no "140" bug!)
        val data15 = org.json.JSONArray()
            .put(org.json.JSONArray().put("aaaa1111bbbb2222").put("Neon").put("Neon").put(org.json.JSONArray().put(1).put("140")))
            .put(org.json.JSONArray().put("cccc3333dddd4444").put("Helium").put("Helium"))
            .put(org.json.JSONArray().put("eeee5555ffff6666").put("Auto").put("Adapts to your needs"))
        val otPayload = org.json.JSONArray()
        for (i in 0 until 15) otPayload.put(org.json.JSONObject.NULL)
        otPayload.put(data15)
        val parsedModels = GemWebClient.parseOtAq7bModels(otPayload)
        assertEquals(3, parsedModels.size)
        assertEquals("Gemini Neon", parsedModels[0].title)
        assertEquals("Neon", parsedModels[0].description)
        assertEquals("Gemini Helium", parsedModels[1].title)
        assertEquals("Auto", parsedModels[2].title)
        assertEquals("Adapts to your needs", parsedModels[2].description)

        // Legacy cached "140" titles heal cleanly to Paseo Gemini harness labels
        assertEquals("Gemini Neon", GemWebClient.formatGeminiDisplayName("140", "Neon"))
        assertEquals("Gemini Helium", GemWebClient.formatGeminiDisplayName("140", "Helium"))
        assertEquals("Auto", GemWebClient.formatGeminiDisplayName("140", "Adapts to your needs"))

        // Gemini thinking options are strictly High / Medium / Low
        assertEquals(listOf("high", "medium", "low"), RinglySettingsStore.GEM_THINKING_OPTIONS.map { it.id })
        assertEquals("high", RinglySettingsStore.normalizeGemThinking("auto"))
        assertEquals("high", RinglySettingsStore.normalizeGemThinking("deep"))
        assertEquals("medium", RinglySettingsStore.normalizeGemThinking("medium"))
        assertEquals("low", RinglySettingsStore.normalizeGemThinking("low"))
    }
}
