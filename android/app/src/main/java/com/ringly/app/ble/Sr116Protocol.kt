package com.ringly.app.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone

/**
 * Verified JiangYun BLE GATT protocol for the SR116 smart ring (Bluetrum AB2056D).
 *
 * Frame layout (Little-Endian, 10-byte header):
 *   [0..1]  Magic = 0xFCFE (wire bytes: 0xFE, 0xFC, signed short -770)
 *   [2..3]  command (uint16 LE)
 *   [4..5]  totalPackets (uint16 LE; 0 = streaming)
 *   [6..7]  currentPacket (uint16 LE)
 *   [8..9]  dataLength (uint16 LE)
 *   [10..]  payload (dataLength bytes)
 */
object Sr116Protocol {
    const val SERVICE_UUID_HINT = "56FF"
    const val WRITE_CHAR_HINT = "33F3"
    const val NOTIFY_CHAR_HINT = "33F4"
    const val BATTERY_SERVICE_HINT = "180F"
    const val BATTERY_CHAR_HINT = "2A19"

    const val MAGIC_SHORT: Short = -770 // 0xFCFE LE -> [0xFE, 0xFC]
    const val OPUS_FRAME_BYTES = 40

    // Command IDs
    const val CMD_SET_TIME = 0x0001
    const val CMD_VIBRATE_LED = 0x0004
    const val CMD_BATTERY = 0x0006
    const val CMD_HR_START = 0x0007
    const val CMD_HR_STOP = 0x0008
    const val CMD_HR_DATA = 0x000B
    const val CMD_HR_END = 0x0011
    const val CMD_TEMP_CONTROL = 0x0014
    const val CMD_TEMP_DATA = 0x0015
    const val CMD_SPO2_CONTROL = 0x0017
    const val CMD_SPO2_DATA = 0x0018
    const val CMD_SPO2_END = 0x0019
    const val CMD_APP_INFO = 0x001A
    const val CMD_CURRENT_STEPS = 0x001D
    const val CMD_AUTO_HR_SETTING = 0x001E
    const val CMD_STEP_HISTORY = 0x0021
    const val CMD_SLEEP_HISTORY = 0x0022
    const val CMD_HEALTH_HISTORY = 0x0024
    const val CMD_DEVICE_INFO = 0x0025
    const val CMD_BUTTON_EVENT = 0x0028
    const val CMD_STEP_EMPTY = 0x002A
    const val CMD_SLEEP_EMPTY = 0x002B
    const val CMD_HEALTH_EMPTY = 0x002D
    const val CMD_AUDIO_STATE = 0x002F
    const val CMD_AUDIO_CONTROL = 0x0030
    const val CMD_AUDIO_PAUSE = 0x0031
    const val CMD_AUDIO_ONLINE = 0x0032
    const val CMD_AUDIO_AI_DIALOG = 0x0033
    const val CMD_AUDIO_OFFLINE = 0x0034
    const val CMD_OFFLINE_EMPTY = 0x0035
    const val CMD_OFFLINE_CLEAR = 0x0036
    const val CMD_DEVICE_FEATURES = 0x0037
    const val CMD_SHORT_VIDEO_SET = 0x003B
    const val CMD_SHORT_VIDEO_QUERY = 0x003C
    const val CMD_OFFLINE_COUNT = 0x003D
    const val CMD_APP_HEARTBEAT = 0x003E
    const val CMD_STOP_OFFLINE_RECORD = 0x003F
    const val CMD_STOP_OFFLINE_TRANSFER = 0x0040
    const val CMD_CAMERA_SET = 0x0046
    const val CMD_CAMERA_QUERY = 0x0047

    // Audio mode actions for CMD_AUDIO_CONTROL
    const val AUDIO_STOP = 0
    const val AUDIO_ONLINE_RECORDING = 1
    const val AUDIO_AI_DIALOG = 2

    sealed class Packet {
        data class Battery(val percent: Int, val charging: Boolean) : Packet()
        data class DeviceInfo(
            val firmwareVersion: Int,
            val macHex: String,
            val manufacturerCode: String,
            val productModel: String,
        ) : Packet()

        data class DeviceFeatures(
            val remoteRecording: Boolean,
            val recordingStorage: Boolean,
            val classicBt: Boolean,
            val alarmSupported: Boolean,
        ) : Packet()

        /**
         * rawEvent: 1 = pressed/held down, 2 = released (mapped to pressed = false),
         * other positive values = tap/gesture events.
         */
        data class ButtonEvent(val rawValue: Int, val pressed: Boolean?, val gestureCode: Int?) : Packet()

        data class AudioState(val command: Int, val state: Int, val extOrAction: Int) : Packet()

        data class AudioData(
            val command: Int,
            val totalPackets: Int,
            val currentPacket: Int,
            val streaming: Boolean,
            val timestampMs: Long,
            val opusFrames: List<ByteArray>,
        ) : Packet()

        data class HeartRateAck(val opened: Boolean) : Packet()
        data class HeartRate(val timestampMs: Long, val bpm: Int) : Packet()
        data object HeartRateFinished : Packet()
        data class Spo2Ack(val opened: Boolean?) : Packet()
        data class Spo2(val timestampMs: Long, val percent: Int) : Packet()
        data object Spo2Finished : Packet()
        data class Temperature(val timestampMs: Long, val celsius: Double) : Packet()
        data class CurrentSteps(
            val timestampMs: Long,
            val steps: Int,
            val calories: Int,
            val distanceMeters: Int,
        ) : Packet()

        data class StepHistoryEntry(
            val timestampMs: Long,
            val durationSec: Int,
            val steps: Int,
            val calories: Int,
            val distanceMeters: Int,
        )

        data class StepHistory(
            val totalPackets: Int,
            val currentPacket: Int,
            val entries: List<StepHistoryEntry>,
        ) : Packet()

        data class SleepEntry(
            val timestampMs: Long,
            val stage: String, // awake, rem, light, deep
            val moveIntensity: Int,
        )

        data class SleepHistory(
            val totalPackets: Int,
            val currentPacket: Int,
            val entries: List<SleepEntry>,
        ) : Packet()

        data class HealthRecordEntry(
            val timestampMs: Long,
            val heartRate: Int,
            val spo2: Int,
            val temperatureCelsius: Double,
        )

        data class HealthHistory(
            val totalPackets: Int,
            val currentPacket: Int,
            val entries: List<HealthRecordEntry>,
        ) : Packet()

        data class HistoryEmpty(val command: Int, val timestampMs: Long) : Packet()
        data class ShortVideoControl(val enabled: Boolean) : Packet()
        data class CameraControl(val enabled: Boolean) : Packet()
        data class OfflineFileCount(val count: Int) : Packet()
        data class Unknown(val command: Int, val payloadHex: String) : Packet()
    }

    fun buildPacket(
        command: Int,
        totalPackets: Int = 1,
        currentPacket: Int = 1,
        data: ByteArray? = null,
    ): ByteArray {
        val len = data?.size ?: 0
        val buf = ByteBuffer.allocate(10 + len).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(MAGIC_SHORT)
        buf.putShort(command.toShort())
        buf.putShort(totalPackets.toShort())
        buf.putShort(currentPacket.toShort())
        buf.putShort(len.toShort())
        if (data != null && len > 0) buf.put(data)
        return buf.array()
    }

    fun cmdSetTime(nowMillis: Long = System.currentTimeMillis()): ByteArray {
        val tzOffsetMs = TimeZone.getDefault().getOffset(nowMillis)
        val deviceSec = (nowMillis + tzOffsetMs) / 1000L
        val payload = ByteArray(7)
        for (i in 0 until 6) payload[i] = ((deviceSec shr (i * 8)) and 0xFF).toByte()
        payload[6] = 0
        return buildPacket(CMD_SET_TIME, 1, 1, payload)
    }

    fun cmdSetAppInfo(deviceId12: ByteArray = ByteArray(12) { (it + 1).toByte() }): ByteArray {
        val payload = ByteArray(13)
        payload[0] = 0
        System.arraycopy(deviceId12, 0, payload, 1, minOf(12, deviceId12.size))
        return buildPacket(CMD_APP_INFO, 1, 1, payload)
    }

    fun cmdGetBattery(): ByteArray = buildPacket(CMD_BATTERY, 1, 1, byteArrayOf(0, 0))
    fun cmdGetDeviceInfo(): ByteArray = buildPacket(CMD_DEVICE_INFO, 1, 1, ByteArray(0))
    fun cmdQueryFeatures(): ByteArray = buildPacket(CMD_DEVICE_FEATURES, 1, 1, byteArrayOf(0, 0))
    fun cmdHeartbeat(): ByteArray = buildPacket(CMD_APP_HEARTBEAT, 1, 1, null)
    fun cmdVibrateLed(times: Int = 2): ByteArray = buildPacket(CMD_VIBRATE_LED, 1, 1, byteArrayOf(times.toByte()))

    fun cmdControlAudioMode(action: Int): ByteArray =
        buildPacket(CMD_AUDIO_CONTROL, 1, 1, byteArrayOf(action.toByte(), 0))

    fun cmdQueryAudioState(): ByteArray = buildPacket(CMD_AUDIO_STATE, 1, 1, byteArrayOf(0, 0))
    fun cmdOpenHeartRate(): ByteArray = buildPacket(CMD_HR_START, 1, 1, null)
    fun cmdCloseHeartRate(): ByteArray = buildPacket(CMD_HR_STOP, 1, 1, null)

    fun cmdSetAutoHeartRate(enabled: Boolean = true, intervalMinutes: Int = 30): ByteArray =
        buildPacket(
            CMD_AUTO_HR_SETTING,
            1,
            1,
            byteArrayOf(0, 0, 23, 59, if (enabled) 1 else 0, intervalMinutes.toByte()),
        )

    fun cmdOpenCloseSpo2(open: Boolean): ByteArray =
        buildPacket(CMD_SPO2_CONTROL, 1, 1, byteArrayOf(if (open) 1 else 0))

    fun cmdOpenCloseTemperature(open: Boolean): ByteArray =
        buildPacket(CMD_TEMP_CONTROL, 1, 1, byteArrayOf(if (open) 1 else 0))

    fun cmdGetCurrentSteps(): ByteArray = buildPacket(CMD_CURRENT_STEPS, 1, 1, null)
    fun cmdGetStepHistory(dayOffset: Int): ByteArray = buildPacket(CMD_STEP_HISTORY, 1, 1, byteArrayOf(dayOffset.toByte()))
    fun cmdGetSleepHistory(dayOffset: Int): ByteArray = buildPacket(CMD_SLEEP_HISTORY, 1, 1, byteArrayOf(dayOffset.toByte()))
    fun cmdGetHealthHistory(dayOffset: Int): ByteArray = buildPacket(CMD_HEALTH_HISTORY, 1, 1, byteArrayOf(dayOffset.toByte()))

    fun cmdSetShortVideoControl(enabled: Boolean): ByteArray =
        buildPacket(CMD_SHORT_VIDEO_SET, 1, 1, byteArrayOf(if (enabled) 1 else 0))

    fun cmdQueryShortVideoControl(): ByteArray = buildPacket(CMD_SHORT_VIDEO_QUERY, 1, 1, null)

    fun cmdSetCameraControl(enabled: Boolean): ByteArray =
        buildPacket(CMD_CAMERA_SET, 1, 1, byteArrayOf(if (enabled) 1 else 0))

    fun cmdQueryCameraControl(): ByteArray = buildPacket(CMD_CAMERA_QUERY, 1, 1, null)
    fun cmdQueryOfflineAudioCount(): ByteArray = buildPacket(CMD_OFFLINE_COUNT, 1, 1, ByteArray(0))
    fun cmdStopOfflineRecording(): ByteArray = buildPacket(CMD_STOP_OFFLINE_RECORD, 1, 1, ByteArray(0))
    fun cmdGetOfflineAudio(): ByteArray = buildPacket(CMD_AUDIO_OFFLINE, 1, 1, ByteArray(0))

    fun cmdClearOfflineAudio(remainingCount: Int = 0): ByteArray {
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(remainingCount.toShort())
            .array()
        return buildPacket(CMD_OFFLINE_CLEAR, 1, 1, payload)
    }

    private fun readDeviceTimestampMs(buf: ByteBuffer): Long {
        var devSec = 0L
        for (i in 0 until 6) {
            devSec = devSec or ((buf.get().toLong() and 0xFFL) shl (i * 8))
        }
        if (devSec == 0L) return 0L
        val offsetSec = Calendar.getInstance().timeZone.getOffset(devSec * 1000L) / 1000L
        return (devSec - offsetSec) * 1000L
    }

    private fun isAllFF(bytes: ByteArray): Boolean = bytes.all { it == 0xFF.toByte() }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

    fun parsePacket(raw: ByteArray): Packet? {
        if (raw.size < 10) return null
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.short
        if (magic != MAGIC_SHORT) return null

        val cmd = buf.short.toInt() and 0xFFFF
        val totalPackets = buf.short.toInt() and 0xFFFF
        val currentPacket = buf.short.toInt() and 0xFFFF
        val dataLen = buf.short.toInt() and 0xFFFF
        if (raw.size < 10 + dataLen) return null

        val payload = ByteArray(dataLen)
        if (dataLen > 0) buf.get(payload)
        val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

        return when (cmd) {
            CMD_BATTERY -> if (dataLen >= 2) {
                Packet.Battery(
                    percent = (p.get().toInt() and 0xFF).coerceIn(0, 100),
                    charging = (p.get().toInt() and 0xFF) != 0,
                )
            } else null

            CMD_DEVICE_INFO -> if (dataLen >= 12) {
                val fw = p.short.toInt() and 0xFFFF
                val mac = ByteArray(6).also { p.get(it) }
                val mfg = "%04X".format(p.short.toInt() and 0xFFFF)
                val model = "%04X".format(p.short.toInt() and 0xFFFF)
                Packet.DeviceInfo(fw, toHex(mac), mfg, model)
            } else null

            CMD_DEVICE_FEATURES -> if (dataLen >= 2) {
                val remoteRec = (p.get().toInt() and 0xFF) != 0
                val storage = (p.get().toInt() and 0xFF) != 0
                val classicBt = if (dataLen >= 3) (p.get().toInt() and 0xFF) != 0 else false
                val alarm = if (dataLen >= 4) (p.get().toInt() and 0xFF) != 0 else false
                Packet.DeviceFeatures(remoteRec, storage, classicBt, alarm)
            } else null

            CMD_BUTTON_EVENT -> if (dataLen >= 1) {
                val rawVal = p.get().toInt() and 0xFF
                when (rawVal) {
                    1 -> Packet.ButtonEvent(rawVal, pressed = true, gestureCode = null)
                    0, 2 -> Packet.ButtonEvent(rawVal, pressed = false, gestureCode = null)
                    else -> Packet.ButtonEvent(rawVal, pressed = null, gestureCode = rawVal)
                }
            } else null

            CMD_AUDIO_STATE -> if (dataLen >= 2) {
                val state = p.get().toInt() and 0xFF
                val ext = p.get().toInt() and 0xFF
                Packet.AudioState(cmd, state, ext)
            } else null

            CMD_AUDIO_CONTROL, CMD_AUDIO_PAUSE -> if (dataLen >= 2) {
                val action = p.get().toInt() and 0xFF
                val finalState = p.get().toInt() and 0xFF
                Packet.AudioState(cmd, finalState, action)
            } else null

            CMD_AUDIO_ONLINE, CMD_AUDIO_AI_DIALOG, CMD_AUDIO_OFFLINE -> {
                if (p.remaining() < 6) {
                    Packet.AudioData(cmd, totalPackets, currentPacket, totalPackets == 0, 0L, emptyList())
                } else {
                    val ts = readDeviceTimestampMs(p)
                    val frames = ArrayList<ByteArray>()
                    while (p.remaining() >= OPUS_FRAME_BYTES) {
                        val frame = ByteArray(OPUS_FRAME_BYTES)
                        p.get(frame)
                        frames.add(frame)
                    }
                    Packet.AudioData(cmd, totalPackets, currentPacket, totalPackets == 0, ts, frames)
                }
            }

            CMD_HR_START -> Packet.HeartRateAck(opened = true)
            CMD_HR_STOP -> Packet.HeartRateAck(opened = false)
            CMD_HR_END -> Packet.HeartRateFinished

            CMD_HR_DATA -> when {
                dataLen >= 7 -> {
                    val ts = readDeviceTimestampMs(p)
                    val hr = p.get().toInt() and 0xFF
                    Packet.HeartRate(ts, hr)
                }
                dataLen >= 1 -> Packet.HeartRate(0L, p.get().toInt() and 0xFF)
                else -> null
            }

            CMD_SPO2_CONTROL -> {
                val opened = if (dataLen >= 1) (p.get().toInt() and 0xFF) != 0 else null
                Packet.Spo2Ack(opened)
            }

            CMD_SPO2_DATA -> when {
                dataLen >= 7 -> {
                    val ts = readDeviceTimestampMs(p)
                    val spo2 = p.get().toInt() and 0xFF
                    Packet.Spo2(ts, spo2)
                }
                dataLen >= 1 -> Packet.Spo2(0L, p.get().toInt() and 0xFF)
                else -> null
            }

            CMD_SPO2_END -> Packet.Spo2Finished

            CMD_TEMP_DATA -> if (dataLen >= 8) {
                val ts = readDeviceTimestampMs(p)
                val tempRaw = p.short.toInt()
                Packet.Temperature(ts, tempRaw / 100.0)
            } else null

            CMD_CURRENT_STEPS -> if (dataLen >= 14) {
                val ts = readDeviceTimestampMs(p)
                val steps = (p.int.toLong() and 0xFFFFFFFFL).toInt()
                val calories = p.short.toInt() and 0xFFFF
                val distance = p.short.toInt() and 0xFFFF
                Packet.CurrentSteps(ts, steps, calories, distance)
            } else null

            CMD_STEP_HISTORY -> {
                val entries = ArrayList<Packet.StepHistoryEntry>()
                while (p.remaining() >= 16) {
                    val pos = p.position()
                    val chunk = ByteArray(16).also { p.get(it) }
                    if (!isAllFF(chunk)) {
                        p.position(pos)
                        val ts = readDeviceTimestampMs(p)
                        val dur = p.short.toInt() and 0xFFFF
                        val steps = (p.int.toLong() and 0xFFFFFFFFL).toInt()
                        val cal = p.short.toInt() and 0xFFFF
                        val dist = p.short.toInt() and 0xFFFF
                        entries.add(Packet.StepHistoryEntry(ts, dur, steps, cal, dist))
                    }
                }
                Packet.StepHistory(totalPackets, currentPacket, entries)
            }

            CMD_SLEEP_HISTORY -> {
                val entries = ArrayList<Packet.SleepEntry>()
                while (p.remaining() >= 8) {
                    val pos = p.position()
                    val chunk = ByteArray(8).also { p.get(it) }
                    if (!isAllFF(chunk)) {
                        p.position(pos)
                        val ts = readDeviceTimestampMs(p)
                        val quality = p.get().toInt() and 0xFF
                        val move = p.get().toInt() and 0xFF
                        val stage = when (quality) {
                            0, 1 -> "awake"
                            2 -> "rem"
                            3 -> "light"
                            4 -> "deep"
                            else -> "unknown"
                        }
                        entries.add(Packet.SleepEntry(ts, stage, move))
                    }
                }
                Packet.SleepHistory(totalPackets, currentPacket, entries)
            }

            CMD_HEALTH_HISTORY -> {
                val entries = ArrayList<Packet.HealthRecordEntry>()
                while (p.remaining() >= 14) {
                    val pos = p.position()
                    val chunk = ByteArray(14).also { p.get(it) }
                    if (!isAllFF(chunk)) {
                        p.position(pos)
                        val ts = readDeviceTimestampMs(p)
                        val hr = p.get().toInt() and 0xFF
                        val spo2 = p.get().toInt() and 0xFF
                        val tempTenths = p.short.toInt()
                        p.int // reserved 4 bytes
                        entries.add(Packet.HealthRecordEntry(ts, hr, spo2, tempTenths / 10.0))
                    }
                }
                Packet.HealthHistory(totalPackets, currentPacket, entries)
            }

            CMD_STEP_EMPTY, CMD_SLEEP_EMPTY, CMD_HEALTH_EMPTY -> {
                val ts = if (dataLen >= 6) readDeviceTimestampMs(p) else 0L
                Packet.HistoryEmpty(cmd, ts)
            }

            CMD_SHORT_VIDEO_SET, CMD_SHORT_VIDEO_QUERY -> if (dataLen >= 1) {
                Packet.ShortVideoControl((p.get().toInt() and 0xFF) == 1)
            } else null

            CMD_CAMERA_SET, CMD_CAMERA_QUERY -> if (dataLen >= 1) {
                Packet.CameraControl((p.get().toInt() and 0xFF) == 1)
            } else null

            CMD_OFFLINE_COUNT -> if (dataLen >= 2) {
                Packet.OfflineFileCount(p.short.toInt() and 0xFFFF)
            } else null

            else -> Packet.Unknown(cmd, toHex(payload))
        }
    }
}
