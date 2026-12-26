package com.ringly.app.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.units.Percentage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Writes SR116 vitals into Android Health Connect so Google Fit / Android health apps receive them.
 */
object HealthConnectExporter {
    private const val TAG = "HealthConnectExporter"

    val REQUIRED_PERMISSIONS = setOf(
        HealthPermission.getWritePermission(HeartRateRecord::class),
        HealthPermission.getWritePermission(OxygenSaturationRecord::class),
        HealthPermission.getWritePermission(StepsRecord::class),
        HealthPermission.getWritePermission(SleepSessionRecord::class),
    )

    fun isAvailable(context: Context): Boolean =
        HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    suspend fun hasAllPermissions(context: Context): Boolean {
        if (!isAvailable(context)) return false
        return runCatching {
            val granted = HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()
            granted.containsAll(REQUIRED_PERMISSIONS)
        }.getOrDefault(false)
    }

    suspend fun exportRecent(context: Context, repo: HealthRepository): String {
        if (!isAvailable(context)) return "Health Connect not available on this device"
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        val zone = ZoneId.systemDefault()
        val records = ArrayList<Record>()

        if (HealthPermission.getWritePermission(HeartRateRecord::class) in granted) {
            repo.heartRates.values.toList().takeLast(25).forEach { hr ->
                val t = Instant.ofEpochMilli(hr.timestampMs)
                val off = zone.rules.getOffset(t)
                records.add(
                    HeartRateRecord(
                        startTime = t,
                        startZoneOffset = off,
                        endTime = t.plusSeconds(1),
                        endZoneOffset = off,
                        samples = listOf(HeartRateRecord.Sample(t, hr.bpm.toLong())),
                    ),
                )
            }
        }

        if (HealthPermission.getWritePermission(OxygenSaturationRecord::class) in granted) {
            repo.spo2s.values.toList().takeLast(25).forEach { sp ->
                val t = Instant.ofEpochMilli(sp.timestampMs)
                records.add(
                    OxygenSaturationRecord(
                        time = t,
                        zoneOffset = zone.rules.getOffset(t),
                        percentage = Percentage(sp.percent.toDouble()),
                    ),
                )
            }
        }

        if (HealthPermission.getWritePermission(StepsRecord::class) in granted) {
            repo.todaySteps()?.let { day ->
                if (day.steps > 0) {
                    val start = LocalDate.parse(day.date).atStartOfDay(zone).toInstant()
                    val end = Instant.now().coerceAtLeast(start.plusSeconds(60))
                    records.add(
                        StepsRecord(
                            startTime = start,
                            startZoneOffset = zone.rules.getOffset(start),
                            endTime = end,
                            endZoneOffset = zone.rules.getOffset(end),
                            count = day.steps.toLong(),
                        ),
                    )
                }
            }
        }

        if (records.isEmpty()) {
            return if (granted.isEmpty()) "Grant Health Connect permissions first" else "No new records to export"
        }

        return runCatching {
            client.insertRecords(records)
            "Exported ${records.size} records to Health Connect"
        }.getOrElse { err ->
            Log.e(TAG, "Health Connect export failed", err)
            "Export failed: ${err.message}"
        }
    }
}
