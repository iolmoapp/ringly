package com.ringly.app.service

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.ringly.app.config.RinglySettingsStore

/**
 * Wakes RingForegroundService when:
 * 1) the paired SR116 smart ring connects over Bluetooth ACL,
 * 2) the user swipes the app/notification away while the ring is paired (ACTION_ENSURE_SERVICE),
 * 3) the phone finishes booting or Ringly updates (BOOT_COMPLETED / MY_PACKAGE_REPLACED), or
 * 4) the anchored periodic vitals (HR + SpO2) alarm fires (ACTION_AUTO_MEASURE_VITALS).
 *
 * RingForegroundService automatically hides the persistent notification after 12s if the ring
 * is not actually connected, preserving the ring-connected-only notification policy.
 */
class RingReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val savedAddr = runCatching { RinglySettingsStore(context).getRingAddress() }.getOrNull()

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (Build.VERSION.SDK_INT >= 31 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
                @Suppress("DEPRECATION")
                val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                val address = device?.address ?: return
                val name = runCatching { device.name }.getOrNull().orEmpty()
                val isOurRing = name.contains("SR116", ignoreCase = true) ||
                    (!savedAddr.isNullOrBlank() && savedAddr.equals(address, ignoreCase = true))
                if (!isOurRing) return

                startServiceFgs(context, RingForegroundService.ACTION_CONNECT_RING, address)
            }

            RingForegroundService.ACTION_RESTORE_NOTIFICATION -> {
                if (savedAddr.isNullOrBlank()) return
                startServiceFgs(context, RingForegroundService.ACTION_RESTORE_NOTIFICATION, savedAddr)
            }

            RingForegroundService.ACTION_ENSURE_SERVICE,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                if (savedAddr.isNullOrBlank()) return
                startServiceFgs(context, RingForegroundService.ACTION_ENSURE_SERVICE, savedAddr)
            }

            RingForegroundService.ACTION_AUTO_MEASURE_VITALS -> {
                if (savedAddr.isNullOrBlank()) return
                startServiceFgs(context, RingForegroundService.ACTION_AUTO_MEASURE_VITALS, savedAddr)
            }

            RingForegroundService.ACTION_GEMINI_IDLE_EXPIRE -> {
                val svcIntent = Intent(context, RingForegroundService::class.java).apply {
                    this.action = RingForegroundService.ACTION_GEMINI_IDLE_EXPIRE
                }
                runCatching { context.startService(svcIntent) }
            }
        }
    }

    private fun startServiceFgs(context: Context, serviceAction: String, address: String?) {
        val svcIntent = Intent(context, RingForegroundService::class.java).apply {
            action = serviceAction
            if (!address.isNullOrBlank()) putExtra(RingForegroundService.EXTRA_ADDRESS, address)
            putExtra(RingForegroundService.EXTRA_STARTED_AS_FGS, true)
        }
        runCatching { ContextCompat.startForegroundService(context, svcIntent) }
    }
}
