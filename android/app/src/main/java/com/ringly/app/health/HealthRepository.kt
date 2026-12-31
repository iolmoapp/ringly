package com.ringly.app.health

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class HeartRatePoint(
    val timestampMs: Long,
    val bpm: Int,
    val minBpm: Int = bpm,
    val maxBpm: Int = bpm,
    val manual: Boolean = false,
)

data class Spo2Point(
    val timestampMs: Long,
    val percent: Int,
    val minPercent: Int = percent,
    val maxPercent: Int = percent,
    val manual: Boolean = false,
)

data class VitalSummaryRecord(
    val timestampMs: Long,
    val avg: Int,
    val min: Int,
    val max: Int,
    val manual: Boolean = false,
)

/** Daily (or latest day's) Min / Avg / Max / Latest summary across all readings of that day (LoraFit formula). */
data class DayVitalSummary(
    val dayKey: String,
    val count: Int,
    val min: Int,
    val avg: Int,
    val max: Int,
    val latest: Int,
)

typealias DayHrSummary = DayVitalSummary

/** Unified chronological vitals record pairing Heart Rate (Min/Avg/Max) + Blood Oxygen in one entry. */
data class CombinedVitalRecord(
    val timestampMs: Long,
    val hrAvg: Int?,
    val hrMin: Int?,
    val hrMax: Int?,
    val spo2: Int?,
    val manual: Boolean = false,
)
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
    fun addHeartRate(
        timestampMs: Long,
        bpm: Int,
        minBpm: Int = bpm,
        maxBpm: Int = bpm,
        manual: Boolean = false,
    ) {
        if (bpm !in 30..240) return
        val ts = if (timestampMs > 0) timestampMs else System.currentTimeMillis()
        val lo = minBpm.coerceIn(30, 240).coerceAtMost(bpm)
        val hi = maxBpm.coerceIn(30, 240).coerceAtLeast(bpm)
        val prev = heartRates[ts]
        heartRates[ts] = if (prev != null && !manual) {
            HeartRatePoint(
                timestampMs = ts,
                bpm = bpm,
                minBpm = minOf(prev.minBpm, lo),
                maxBpm = maxOf(prev.maxBpm, hi),
                manual = prev.manual,
            )
        } else {
            HeartRatePoint(ts, bpm, lo, hi, manual)
        }
        trimMap(heartRates, 500)
        save()
    }

    @Synchronized
    fun addSpo2(
        timestampMs: Long,
        percent: Int,
        minPercent: Int = percent,
        maxPercent: Int = percent,
        manual: Boolean = false,
    ) {
        if (percent !in 50..100) return
        val ts = if (timestampMs > 0) timestampMs else System.currentTimeMillis()
        val lo = minPercent.coerceIn(50, 100).coerceAtMost(percent)
        val hi = maxPercent.coerceIn(50, 100).coerceAtLeast(percent)
        val prev = spo2s[ts]
        spo2s[ts] = if (prev != null && !manual) {
            Spo2Point(
                timestampMs = ts,
                percent = percent,
                minPercent = minOf(prev.minPercent, lo),
                maxPercent = maxOf(prev.maxPercent, hi),
                manual = prev.manual,
            )
        } else {
            Spo2Point(ts, percent, lo, hi, manual)
        }
        trimMap(spo2s, 500)
        save()
    }

    /**
     * Ingests a 5-minute flash bucket record (0x0024, e.g. :x4:59 / :x9:59).
     * 1) If a recent live measurement session (manual OR automatic) within the same 5-minute window missed
     *    HR or SpO2, backfills the missing value directly into that session row without creating a duplicate.
     * 2) Otherwise, suppresses redundant 5-minute ring flash echoes whenever another measurement already
     *    exists within minAutoGapMs (or when auto-measuring is disabled / manual-only).
     */
    @Synchronized
    fun ingestFlashHealthEntry(
        timestampMs: Long,
        heartRate: Int,
        spo2: Int,
        minAutoGapMs: Long = 0L,
        allowStandaloneFlash: Boolean = true,
    ): Boolean {
        val validHr = heartRate in 30..240
        val validSpo2 = spo2 in 50..100
        if (!validHr && !validSpo2) return false
        val ts = if (timestampMs > 0L) timestampMs else System.currentTimeMillis()

        var backfilled = false
        val hrBackfillTargetTs = when {
            validHr && spo2s.containsKey(ts) && !heartRates.containsKey(ts) -> ts
            validHr -> findSessionBackfillTargetTs(
                flashTsMs = ts,
                sessionSpo2Timestamps = spo2s.values.filter { !isFlashBucketTimestamp(it.timestampMs) }.map { it.timestampMs },
                existingHrTimestamps = heartRates.keys.toList(),
            )
            else -> null
        }
        if (hrBackfillTargetTs != null && validHr) {
            val wasManual = spo2s[hrBackfillTargetTs]?.manual == true
            heartRates[hrBackfillTargetTs] = HeartRatePoint(
                timestampMs = hrBackfillTargetTs,
                bpm = heartRate,
                minBpm = heartRate,
                maxBpm = heartRate,
                manual = wasManual,
            )
            trimMap(heartRates, 500)
            backfilled = true
        }

        // Symmetric backfill: if a recent session or onboard reading captured HR without SpO2, fill O2 into that same row.
        val spo2BackfillTargetTs = when {
            validSpo2 && heartRates.containsKey(ts) && !spo2s.containsKey(ts) -> ts
            validSpo2 -> findSessionBackfillTargetTs(
                flashTsMs = ts,
                sessionSpo2Timestamps = heartRates.values.filter { !isFlashBucketTimestamp(it.timestampMs) }.map { it.timestampMs },
                existingHrTimestamps = spo2s.keys.toList(),
            )
            else -> null
        }
        if (spo2BackfillTargetTs != null && validSpo2) {
            val wasManual = heartRates[spo2BackfillTargetTs]?.manual == true
            spo2s[spo2BackfillTargetTs] = Spo2Point(
                timestampMs = spo2BackfillTargetTs,
                percent = spo2,
                minPercent = spo2,
                maxPercent = spo2,
                manual = wasManual,
            )
            trimMap(spo2s, 500)
            backfilled = true
        }

        if (backfilled) {
            save()
            return true
        }

        if (!allowStandaloneFlash) return false

        // Skip duplicating a 5-minute flash bucket echo if we already have a live session or any measurement
        // within the configured auto-interval gap (prevents 5-minute flash bursts like 14:19 / 14:24 / 14:29).
        val allExistingTs = (heartRates.keys + spo2s.keys).toList()
        if (shouldSuppressStandaloneFlash(ts, allExistingTs, minAutoGapMs)) return false

        if (validHr) addHeartRate(ts, heartRate)
        if (validSpo2) addSpo2(ts, spo2)
        return false
    }

    /** Replaces an in-progress unified measurement session record (HR + SpO2) at one shared timestamp. */
    @Synchronized
    fun upsertSessionVitals(
        previousTsMs: Long,
        newTsMs: Long,
        hrAvg: Int?,
        hrMin: Int?,
        hrMax: Int?,
        spo2Avg: Int?,
        spo2Min: Int?,
        spo2Max: Int?,
        manual: Boolean,
    ): Long {
        val validHr = hrAvg != null && hrAvg in 30..240
        val validSpo2 = spo2Avg != null && spo2Avg in 50..100
        if (!validHr && !validSpo2) return previousTsMs
        if (previousTsMs > 0L) {
            heartRates.remove(previousTsMs)
            spo2s.remove(previousTsMs)
        }
        val ts = if (newTsMs > 0L) newTsMs else System.currentTimeMillis()
        if (validHr && hrAvg != null) {
            val lo = (hrMin ?: hrAvg).coerceIn(30, 240).coerceAtMost(hrAvg)
            val hi = (hrMax ?: hrAvg).coerceIn(30, 240).coerceAtLeast(hrAvg)
            heartRates[ts] = HeartRatePoint(ts, hrAvg, lo, hi, manual = manual)
            trimMap(heartRates, 500)
        }
        if (validSpo2 && spo2Avg != null) {
            val lo = (spo2Min ?: spo2Avg).coerceIn(50, 100).coerceAtMost(spo2Avg)
            val hi = (spo2Max ?: spo2Avg).coerceIn(50, 100).coerceAtLeast(spo2Avg)
            spo2s[ts] = Spo2Point(ts, spo2Avg, lo, hi, manual = manual)
            trimMap(spo2s, 500)
        }
        save()
        return ts
    }

    /** Removes a provisional single-sample session record when an automatic run ended on motion artifact. */
    @Synchronized
    fun removeSessionVitals(tsMs: Long) {
        if (tsMs <= 0L) return
        val removedHr = heartRates.remove(tsMs) != null
        val removedSpo2 = spo2s.remove(tsMs) != null
        if (removedHr || removedSpo2) save()
    }

    /** Replaces an in-progress manual measurement session record in place so sample #1 saves immediately with zero duplicates. */
    @Synchronized
    fun upsertSessionHeartRate(
        previousTsMs: Long,
        newTsMs: Long,
        avgBpm: Int,
        minBpm: Int,
        maxBpm: Int,
    ): Long {
        if (avgBpm !in 30..240) return previousTsMs
        if (previousTsMs > 0L) heartRates.remove(previousTsMs)
        val ts = if (newTsMs > 0L) newTsMs else System.currentTimeMillis()
        val lo = minBpm.coerceIn(30, 240).coerceAtMost(avgBpm)
        val hi = maxBpm.coerceIn(30, 240).coerceAtLeast(avgBpm)
        heartRates[ts] = HeartRatePoint(ts, avgBpm, lo, hi, manual = true)
        trimMap(heartRates, 500)
        save()
        return ts
    }

    @Synchronized
    fun upsertSessionSpo2(
        previousTsMs: Long,
        newTsMs: Long,
        avgPercent: Int,
        minPercent: Int,
        maxPercent: Int,
    ): Long {
        if (avgPercent !in 50..100) return previousTsMs
        if (previousTsMs > 0L) spo2s.remove(previousTsMs)
        val ts = if (newTsMs > 0L) newTsMs else System.currentTimeMillis()
        val lo = minPercent.coerceIn(50, 100).coerceAtMost(avgPercent)
        val hi = maxPercent.coerceIn(50, 100).coerceAtLeast(avgPercent)
        spo2s[ts] = Spo2Point(ts, avgPercent, lo, hi, manual = true)
        trimMap(spo2s, 500)
        save()
        return ts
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
    fun latestHeartRate(): HeartRatePoint? =
        coalescedHeartRates().lastOrNull()?.let { HeartRatePoint(it.timestampMs, it.avg, it.min, it.max, it.manual) }

    @Synchronized
    fun latestSpo2(): Spo2Point? =
        coalescedSpo2s().lastOrNull()?.let { Spo2Point(it.timestampMs, it.avg, it.min, it.max, it.manual) }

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
    fun coalescedHeartRates(): List<VitalSummaryRecord> = coalesceVitalSeries(
        sortedHeartRates().map { VitalSummaryRecord(it.timestampMs, it.bpm, it.minBpm, it.maxBpm, it.manual) },
    )

    @Synchronized
    fun coalescedSpo2s(): List<VitalSummaryRecord> = coalesceVitalSeries(
        sortedSpo2s().map { VitalSummaryRecord(it.timestampMs, it.percent, it.minPercent, it.maxPercent, it.manual) },
    )

    @Synchronized
    fun coalescedCombinedVitals(): List<CombinedVitalRecord> =
        combineVitalSeries(coalescedHeartRates(), coalescedSpo2s())

    @Synchronized
    fun latestVitalTimestampMs(): Long = maxOf(
        latestHeartRate()?.timestampMs ?: 0L,
        latestSpo2()?.timestampMs ?: 0L,
    )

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
        batteryUnrestricted: Boolean = false,
        autostartConfigured: Boolean = false,
        companionBound: Boolean = false,
        activeHostName: String = "",
        hostCount: Int = 1,
        measuringHr: Boolean = false,
        measuringSpo2: Boolean = false,
        vitalsStatusText: String = "",
        nextVitalsAutoAt: Long = 0L,
        syncingSteps: Boolean = false,
        syncingSleep: Boolean = false,
    ): String {
        val root = JSONObject()
        val dev = JSONObject().apply {
            deviceName?.let { put("name", it) }
            address?.let { put("address", it) }
            if (connected && battery != null) put("battery", battery)
            charging?.let { put("charging", it) }
            firmware?.let { put("firmware", it) }
            put("micMode", micMode)
            put("connected", connected)
            put("findingRing", findingRing)
            put("earbudsConnected", earbudsConnected)
            put("earbudsHasMic", earbudsHasMic)
            put("readLogsGranted", readLogsGranted)
            put("batteryUnrestricted", batteryUnrestricted)
            put("autostartConfigured", autostartConfigured)
            put("companionBound", companionBound)
            if (activeHostName.isNotBlank()) put("activeHostName", activeHostName)
            put("hostCount", hostCount)
            put("measuringHr", measuringHr)
            put("measuringSpo2", measuringSpo2)
            if (vitalsStatusText.isNotBlank()) put("vitalsStatusText", vitalsStatusText)
            if (nextVitalsAutoAt > 0L) put("nextVitalsAutoAt", nextVitalsAutoAt)
            put("syncingSteps", syncingSteps)
            put("syncingSleep", syncingSleep)
            put("lastSeenAt", System.currentTimeMillis())
        }
        root.put("device", dev)

        val hrArr = JSONArray()
        coalescedHeartRates().takeLast(120).forEach {
            hrArr.put(
                JSONObject()
                    .put("timestamp", it.timestampMs)
                    .put("bpm", it.avg)
                    .put("min", it.min)
                    .put("max", it.max)
                    .put("manual", it.manual),
            )
        }
        if (hrArr.length() > 0) root.put("heartRate", hrArr)

        val spo2Arr = JSONArray()
        coalescedSpo2s().takeLast(120).forEach {
            spo2Arr.put(
                JSONObject()
                    .put("timestamp", it.timestampMs)
                    .put("percent", it.avg)
                    .put("min", it.min)
                    .put("max", it.max)
                    .put("manual", it.manual),
            )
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
                heartRates.values.forEach {
                    put(
                        JSONObject()
                            .put("t", it.timestampMs)
                            .put("v", it.bpm)
                            .put("min", it.minBpm)
                            .put("max", it.maxBpm)
                            .put("man", it.manual),
                    )
                }
            })
            obj.put("spo2", JSONArray().apply {
                spo2s.values.forEach {
                    put(
                        JSONObject()
                            .put("t", it.timestampMs)
                            .put("v", it.percent)
                            .put("min", it.minPercent)
                            .put("max", it.maxPercent)
                            .put("man", it.manual),
                    )
                }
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
                    val v = o.getInt("v")
                    heartRates[o.getLong("t")] = HeartRatePoint(
                        timestampMs = o.getLong("t"),
                        bpm = v,
                        minBpm = o.optInt("min", v),
                        maxBpm = o.optInt("max", v),
                        manual = o.optBoolean("man", false),
                    )
                }
            }
            obj.optJSONArray("spo2")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val v = o.getInt("v")
                    spo2s[o.getLong("t")] = Spo2Point(
                        timestampMs = o.getLong("t"),
                        percent = v,
                        minPercent = o.optInt("min", v),
                        maxPercent = o.optInt("max", v),
                        manual = o.optBoolean("man", false),
                    )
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

    companion object {
        /** SR116 0x0024 onboard flash buckets always end at exact second :59.000 (59s mod 60s, 0ms). */
        fun isFlashBucketTimestamp(tsMs: Long): Boolean =
            tsMs > 0L && (tsMs % 1_000L) == 0L && ((tsMs / 1_000L) % 60L) == 59L

        /**
         * Finds a recent unpaired HR-only or SpO2-only session within the same 5-minute SR116 flash bucket
         * (e.g., session at 00:44:16 -> flash bucket at 00:44:59) without letting an unrelated already-complete
         * nearby session block backfill.
         */
        fun findSessionBackfillTargetTs(
            flashTsMs: Long,
            sessionSpo2Timestamps: List<Long>,
            existingHrTimestamps: List<Long>,
        ): Long? {
            val primarySet = sessionSpo2Timestamps.toSet()
            val partnerSet = existingHrTimestamps.toSet()
            val claimedPartners = HashSet<Long>()
            val pairedPrimaries = HashSet<Long>()
            for (p in sessionSpo2Timestamps) {
                if (p in partnerSet) {
                    pairedPrimaries.add(p)
                    claimedPartners.add(p)
                }
            }
            for (p in sessionSpo2Timestamps) {
                if (p in pairedPrimaries) continue
                val nearbyMatch = existingHrTimestamps
                    .filter { it !in claimedPartners && it !in primarySet && kotlin.math.abs(it - p) <= 45_000L }
                    .minByOrNull { kotlin.math.abs(it - p) }
                if (nearbyMatch != null) {
                    pairedPrimaries.add(p)
                    claimedPartners.add(nearbyMatch)
                }
            }
            return sessionSpo2Timestamps
                .filter { sessionTs ->
                    sessionTs !in pairedPrimaries &&
                        (flashTsMs - sessionTs) in -60_000L..(5 * 60_000L + 30_000L)
                }
                .maxOrNull()
        }

        /**
         * Filters single-frame PPG lock spikes (e.g. a lone 131 bpm warm-up artifact among settled 74-80 bpm pulses).
         * When >= 3 readings exist, drops any sample deviating > maxMedianDeltaBpm from the median.
         */
        fun filterHrOutliers(samples: List<Int>, maxMedianDeltaBpm: Int = 15): List<Int> {
            val valid = samples.filter { it in 30..240 }
            if (valid.size < 3) return valid
            val sorted = valid.sorted()
            val median = sorted[sorted.size / 2]
            val kept = valid.filter { kotlin.math.abs(it - median) <= maxMedianDeltaBpm }
            return if (kept.isNotEmpty()) kept else valid
        }

        /**
         * Computes one clean settled Heart Rate BPM from a live measurement pass (matching LoraFit's single reading):
         * drops initial PPG warm-up frame when >= 4 readings exist, rejects >15 bpm spikes from median, and rounds mean.
         */
        fun computeSettledHr(samples: List<Int>): Int? {
            val valid = samples.filter { it in 30..240 }
            if (valid.isEmpty()) return null
            val trimmed = if (valid.size >= 4) valid.drop(1) else valid
            val filtered = filterHrOutliers(trimmed, maxMedianDeltaBpm = 15)
            return filtered.average().roundToInt()
        }

        /**
         * Computes one clean settled Blood Oxygen (%) from a live measurement pass:
         * rejects >4% spikes from median when >= 3 samples exist, and rounds mean.
         */
        fun computeSettledSpo2(samples: List<Int>): Int? {
            val valid = samples.filter { it in 50..100 }
            if (valid.isEmpty()) return null
            if (valid.size < 3) return valid.average().roundToInt()
            val sorted = valid.sorted()
            val median = sorted[sorted.size / 2]
            val kept = valid.filter { kotlin.math.abs(it - median) <= 4 }.ifEmpty { valid }
            return kept.average().roundToInt()
        }

        /**
         * Returns true when a standalone 5-minute ring flash bucket should be skipped because another
         * measurement already exists within the configured auto-interval gap (min 5m30s bucket dedup).
         */
        fun shouldSuppressStandaloneFlash(
            flashTsMs: Long,
            existingTimestamps: List<Long>,
            minAutoGapMs: Long,
        ): Boolean {
            val effectiveGap = maxOf(5 * 60_000L + 30_000L, minAutoGapMs)
            return existingTimestamps.any { existingTs ->
                kotlin.math.abs(flashTsMs - existingTs) < effectiveGap
            }
        }

        fun findManualBackfillTargetTs(
            flashTsMs: Long,
            manualSpo2Timestamps: List<Long>,
            existingHrTimestamps: List<Long>,
        ): Long? = findSessionBackfillTargetTs(flashTsMs, manualSpo2Timestamps, existingHrTimestamps)

        /**
         * Computes Min / Avg / Max / Latest across all settled readings of the latest recorded calendar day
         * (exact LoraFit daily KPI formula — uses each reading's settled value, never raw burst outliers).
         */
        fun computeDayVitalSummary(
            records: List<VitalSummaryRecord>,
            dayKeyFmt: SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US),
        ): DayVitalSummary? {
            if (records.isEmpty()) return null
            val sorted = records.sortedBy { it.timestampMs }
            val latestDay = dayKeyFmt.format(Date(sorted.last().timestampMs))
            val sameDay = sorted.filter { dayKeyFmt.format(Date(it.timestampMs)) == latestDay }
            if (sameDay.isEmpty()) return null
            val values = sameDay.map { it.avg }
            return DayVitalSummary(
                dayKey = latestDay,
                count = sameDay.size,
                min = values.min(),
                avg = values.average().roundToInt(),
                max = values.max(),
                latest = values.last(),
            )
        }

        fun computeDayHrSummary(
            records: List<VitalSummaryRecord>,
            dayKeyFmt: SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US),
        ): DayVitalSummary? = computeDayVitalSummary(records, dayKeyFmt)

        fun computeDaySpo2Summary(
            records: List<VitalSummaryRecord>,
            dayKeyFmt: SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US),
        ): DayVitalSummary? = computeDayVitalSummary(records, dayKeyFmt)

        /**
         * Groups rapid per-second burst packets from a single measurement session (<= 90s apart)
         * into one clean settled chronological record (never falsely flips Auto sessions to Manual).
         */
        fun coalesceVitalSeries(
            samples: List<VitalSummaryRecord>,
            burstWindowMs: Long = 90_000L,
        ): List<VitalSummaryRecord> {
            if (samples.isEmpty()) return emptyList()
            val sorted = samples.sortedBy { it.timestampMs }
            val out = ArrayList<VitalSummaryRecord>()
            var group = ArrayList<VitalSummaryRecord>()

            fun flushGroup() {
                if (group.isEmpty()) return
                val latestTs = group.last().timestampMs
                val settled = group.map { it.avg }.average().roundToInt()
                val isManual = group.any { it.manual }
                out.add(VitalSummaryRecord(latestTs, settled, settled, settled, isManual))
                group = ArrayList()
            }

            for (pt in sorted) {
                if (group.isEmpty()) {
                    group.add(pt)
                } else {
                    val prev = group.last()
                    // Keep separate manual sessions or periodic readings > burstWindowMs apart distinct.
                    val sameBurst = (pt.timestampMs - prev.timestampMs) <= burstWindowMs &&
                        !(pt.manual && prev.manual)
                    if (sameBurst) {
                        group.add(pt)
                    } else {
                        flushGroup()
                        group.add(pt)
                    }
                }
            }
            flushGroup()
            return out
        }

        /**
         * Merges HR and SpO2 chronological records into unified Min/Avg/Max + Oxy rows.
         * Matches exact shared timestamps (0x0024 periodic records & unified manual sessions) or
         * adjacent sequential HR -> SpO2 phases within pairWindowMs.
         */
        fun combineVitalSeries(
            hrList: List<VitalSummaryRecord>,
            spo2List: List<VitalSummaryRecord>,
            pairWindowMs: Long = 120_000L,
        ): List<CombinedVitalRecord> {
            val usedSpo2 = BooleanArray(spo2List.size)
            val out = ArrayList<CombinedVitalRecord>()

            for (hr in hrList) {
                var bestIdx = -1
                var bestDelta = Long.MAX_VALUE
                for (i in spo2List.indices) {
                    if (usedSpo2[i]) continue
                    val delta = kotlin.math.abs(spo2List[i].timestampMs - hr.timestampMs)
                    if (delta <= pairWindowMs && delta < bestDelta) {
                        bestDelta = delta
                        bestIdx = i
                    }
                }
                if (bestIdx >= 0) {
                    usedSpo2[bestIdx] = true
                    val sp = spo2List[bestIdx]
                    out.add(
                        CombinedVitalRecord(
                            timestampMs = maxOf(hr.timestampMs, sp.timestampMs),
                            hrAvg = hr.avg,
                            hrMin = hr.min,
                            hrMax = hr.max,
                            spo2 = sp.avg,
                            manual = hr.manual || sp.manual,
                        ),
                    )
                } else {
                    out.add(
                        CombinedVitalRecord(
                            timestampMs = hr.timestampMs,
                            hrAvg = hr.avg,
                            hrMin = hr.min,
                            hrMax = hr.max,
                            spo2 = null,
                            manual = hr.manual,
                        ),
                    )
                }
            }

            for (i in spo2List.indices) {
                if (!usedSpo2[i]) {
                    val sp = spo2List[i]
                    out.add(
                        CombinedVitalRecord(
                            timestampMs = sp.timestampMs,
                            hrAvg = null,
                            hrMin = null,
                            hrMax = null,
                            spo2 = sp.avg,
                            manual = sp.manual,
                        ),
                    )
                }
            }

            return out.sortedBy { it.timestampMs }
        }
    }
}
