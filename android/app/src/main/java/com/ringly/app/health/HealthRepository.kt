package com.ringly.app.health

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HeartRatePoint(val timestampMs: Long, val bpm: Int)
data class Spo2Point(val timestampMs: Long, val percent: Int)
data class StepDayRecord(val date: String, val steps: Int, val distanceMeters: Int, val calories: Int)
data class SleepDayRecord(
    val date: String,
    val totalMinutes: Int,
    val deepMinutes: Int,
    val lightMinutes: Int,
    val remMinutes: Int,
    val awakeMinutes: Int,
)

data class PttLogEntry(
    val turnId: String,
    val timestampMs: Long,
    val source: String,
    val transcript: String,
    val replyText: String,
    val status: String,
    val error: String? = null,
)

/**
 * Local JSON store on the POCO F7 for SR116 health data + voice turns, and builds
 * clean Ringly health sync payloads for Paseo Relay.
 */
class HealthRepository(context: Context) {
    private val file = File(context.filesDir, "ringly_health.json")
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    val heartRates = LinkedHashMap<Long, HeartRatePoint>()
    val spo2s = LinkedHashMap<Long, Spo2Point>()
    val stepsByDate = LinkedHashMap<String, StepDayRecord>()
    val sleepByDate = LinkedHashMap<String, SleepDayRecord>()
    val recentTurns = ArrayList<PttLogEntry>()

    // Scratch buffer for incremental sleep packets per day.
    private val sleepRawByDate = HashMap<String, MutableMap<Long, String>>()

    init {
        load()
    }

    @Synchronized
    fun addHeartRate(timestampMs: Long, bpm: Int) {
        if (bpm !in 30..240) return
        val ts = if (timestampMs > 0) timestampMs else System.currentTimeMillis()
        heartRates[ts] = HeartRatePoint(ts, bpm)
        trimMap(heartRates, 500)
        save()
    }

    @Synchronized
    fun addSpo2(timestampMs: Long, percent: Int) {
        if (percent !in 50..100) return
        val ts = if (timestampMs > 0) timestampMs else System.currentTimeMillis()
        spo2s[ts] = Spo2Point(ts, percent)
        trimMap(spo2s, 500)
        save()
    }

    @Synchronized
    fun updateSteps(
        timestampMs: Long,
        steps: Int,
        distanceMeters: Int,
        calories: Int,
        authoritative: Boolean = false,
    ) {
        val date = dayFmt.format(Date(if (timestampMs > 0) timestampMs else System.currentTimeMillis()))
        val prev = stepsByDate[date]
        if (authoritative || prev == null || steps > prev.steps) {
            stepsByDate[date] = StepDayRecord(date, steps, distanceMeters, calories)
            save()
        }
    }

    @Synchronized
    fun addSleepPoint(timestampMs: Long, stage: String) {
        if (timestampMs <= 0) return
        val date = dayFmt.format(Date(timestampMs))
        val map = sleepRawByDate.getOrPut(date) { LinkedHashMap() }
        map[timestampMs] = stage
        // SR116 logs sleep samples at 5-minute granularity (or timestamp deltas).
        val sorted = map.entries.sortedBy { it.key }
        var deep = 0
        var light = 0
        var rem = 0
        var awake = 0
        for (i in sorted.indices) {
            val deltaMin = if (i + 1 < sorted.size) {
                ((sorted[i + 1].key - sorted[i].key) / 60_000L).toInt().coerceIn(1, 15)
            } else {
                5
            }
            when (sorted[i].value) {
                "deep" -> deep += deltaMin
                "light" -> light += deltaMin
                "rem" -> rem += deltaMin
                else -> awake += deltaMin
            }
        }
        sleepByDate[date] = SleepDayRecord(
            date = date,
            totalMinutes = deep + light + rem,
            deepMinutes = deep,
            lightMinutes = light,
            remMinutes = rem,
            awakeMinutes = awake,
        )
        save()
    }

    @Synchronized
    fun recordTurn(entry: PttLogEntry) {
        recentTurns.removeAll { it.turnId == entry.turnId && entry.turnId.isNotEmpty() }
        recentTurns.add(0, entry)
        while (recentTurns.size > 30) recentTurns.removeAt(recentTurns.lastIndex)
        save()
    }

    @Synchronized
    fun latestHeartRate(): HeartRatePoint? = heartRates.values.maxByOrNull { it.timestampMs }

    @Synchronized
    fun latestSpo2(): Spo2Point? = spo2s.values.maxByOrNull { it.timestampMs }

    @Synchronized
    fun todaySteps(): StepDayRecord? {
        val today = dayFmt.format(Date())
        return stepsByDate[today] ?: stepsByDate.values.maxByOrNull { it.date }
    }

    @Synchronized
    fun latestSleep(): SleepDayRecord? = sleepByDate.values.maxByOrNull { it.date }

    @Synchronized
    fun sortedHeartRates(): List<HeartRatePoint> = heartRates.values.sortedBy { it.timestampMs }

    @Synchronized
    fun sortedSpo2s(): List<Spo2Point> = spo2s.values.sortedBy { it.timestampMs }

    @Synchronized
    fun sortedSteps(): List<StepDayRecord> = stepsByDate.values.sortedBy { it.date }

    @Synchronized
    fun sortedSleeps(): List<SleepDayRecord> = sleepByDate.values.sortedBy { it.date }

    @Synchronized
    fun buildRinglySyncJson(
        deviceName: String?,
        address: String?,
        battery: Int?,
        charging: Boolean?,
        firmware: String?,
        micMode: String,
        connected: Boolean,
        findingRing: Boolean = false,
        earbudsConnected: Boolean = false,
        earbudsHasMic: Boolean = false,
        readLogsGranted: Boolean = false,
        measuringHr: Boolean = false,
        measuringSpo2: Boolean = false,
        syncingSteps: Boolean = false,
        syncingSleep: Boolean = false,
    ): String {
        val root = JSONObject()
        val dev = JSONObject().apply {
            deviceName?.let { put("name", it) }
            address?.let { put("address", it) }
            battery?.let { put("battery", it) }
            charging?.let { put("charging", it) }
            firmware?.let { put("firmware", it) }
            put("micMode", micMode)
            put("connected", connected)
            put("findingRing", findingRing)
            put("earbudsConnected", earbudsConnected)
            put("earbudsHasMic", earbudsHasMic)
            put("readLogsGranted", readLogsGranted)
            put("measuringHr", measuringHr)
            put("measuringSpo2", measuringSpo2)
            put("syncingSteps", syncingSteps)
            put("syncingSleep", syncingSleep)
            put("lastSeenAt", System.currentTimeMillis())
        }
        root.put("device", dev)

        val hrArr = JSONArray()
        heartRates.values.sortedBy { it.timestampMs }.takeLast(120).forEach {
            hrArr.put(JSONObject().put("timestamp", it.timestampMs).put("bpm", it.bpm))
        }
        if (hrArr.length() > 0) root.put("heartRate", hrArr)

        val spo2Arr = JSONArray()
        spo2s.values.sortedBy { it.timestampMs }.takeLast(120).forEach {
            spo2Arr.put(JSONObject().put("timestamp", it.timestampMs).put("percent", it.percent))
        }
        if (spo2Arr.length() > 0) root.put("spo2", spo2Arr)

        val stepArr = JSONArray()
        stepsByDate.values.sortedBy { it.date }.takeLast(14).forEach {
            stepArr.put(
                JSONObject()
                    .put("date", it.date)
                    .put("steps", it.steps)
                    .put("distanceMeters", it.distanceMeters)
                    .put("calories", it.calories),
            )
        }
        if (stepArr.length() > 0) root.put("steps", stepArr)

        val sleepArr = JSONArray()
        sleepByDate.values.sortedBy { it.date }.takeLast(14).forEach {
            sleepArr.put(
                JSONObject()
                    .put("date", it.date)
                    .put("totalMinutes", it.totalMinutes)
                    .put("deepMinutes", it.deepMinutes)
                    .put("lightMinutes", it.lightMinutes)
                    .put("remMinutes", it.remMinutes)
                    .put("awakeMinutes", it.awakeMinutes),
            )
        }
        if (sleepArr.length() > 0) root.put("sleep", sleepArr)

        return root.toString()
    }

    private fun <T> trimMap(map: LinkedHashMap<Long, T>, max: Int) {
        while (map.size > max) {
            val firstKey = map.keys.firstOrNull() ?: break
            map.remove(firstKey)
        }
    }

    private fun save() {
        runCatching {
            val obj = JSONObject()
            obj.put("hr", JSONArray().apply {
                heartRates.values.forEach { put(JSONObject().put("t", it.timestampMs).put("v", it.bpm)) }
            })
            obj.put("spo2", JSONArray().apply {
                spo2s.values.forEach { put(JSONObject().put("t", it.timestampMs).put("v", it.percent)) }
            })
            obj.put("steps", JSONArray().apply {
                stepsByDate.values.forEach {
                    put(JSONObject().put("d", it.date).put("s", it.steps).put("m", it.distanceMeters).put("c", it.calories))
                }
            })
            obj.put("sleep", JSONArray().apply {
                sleepByDate.values.forEach {
                    put(
                        JSONObject()
                            .put("d", it.date)
                            .put("tot", it.totalMinutes)
                            .put("deep", it.deepMinutes)
                            .put("light", it.lightMinutes)
                            .put("rem", it.remMinutes)
                            .put("awake", it.awakeMinutes),
                    )
                }
            })
            obj.put("turns", JSONArray().apply {
                recentTurns.forEach {
                    put(
                        JSONObject()
                            .put("id", it.turnId)
                            .put("t", it.timestampMs)
                            .put("src", it.source)
                            .put("tr", it.transcript)
                            .put("rep", it.replyText)
                            .put("st", it.status)
                            .put("err", it.error ?: ""),
                    )
                }
            })
            file.writeText(obj.toString())
        }
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val obj = JSONObject(file.readText())
            obj.optJSONArray("hr")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    heartRates[o.getLong("t")] = HeartRatePoint(o.getLong("t"), o.getInt("v"))
                }
            }
            obj.optJSONArray("spo2")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    spo2s[o.getLong("t")] = Spo2Point(o.getLong("t"), o.getInt("v"))
                }
            }
            obj.optJSONArray("steps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    stepsByDate[o.getString("d")] =
                        StepDayRecord(o.getString("d"), o.getInt("s"), o.optInt("m"), o.optInt("c"))
                }
            }
            obj.optJSONArray("sleep")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    sleepByDate[o.getString("d")] = SleepDayRecord(
                        o.getString("d"),
                        o.getInt("tot"),
                        o.optInt("deep"),
                        o.optInt("light"),
                        o.optInt("rem"),
                        o.optInt("awake"),
                    )
                }
            }
            obj.optJSONArray("turns")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    recentTurns.add(
                        PttLogEntry(
                            o.optString("id"),
                            o.optLong("t"),
                            o.optString("src"),
                            o.optString("tr"),
                            o.optString("rep"),
                            o.optString("st"),
                            o.optString("err").ifBlank { null },
                        ),
                    )
                }
            }
        }
    }
}
