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
 * Wakes RingForegroundService when the paired SR116 smart ring reconnects over Bluetooth ACL,
 * allowing the persistent notification to stay completely hidden while the ring is disconnected.
 */
class RingReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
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
        val savedAddr = runCatching { RinglySettingsStore(context).getRingAddress() }.getOrNull()
        val isOurRing = name.contains("SR116", ignoreCase = true) ||
            (!savedAddr.isNullOrBlank() && savedAddr.equals(address, ignoreCase = true))
        if (!isOurRing) return

        val svcIntent = Intent(context, RingForegroundService::class.java).apply {
            action = RingForegroundService.ACTION_CONNECT_RING
            putExtra(RingForegroundService.EXTRA_ADDRESS, address)
            putExtra(RingForegroundService.EXTRA_STARTED_AS_FGS, true)
        }
        runCatching { ContextCompat.startForegroundService(context, svcIntent) }
    }
}
