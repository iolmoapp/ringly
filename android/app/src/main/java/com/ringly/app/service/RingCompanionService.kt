package com.ringly.app.service

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/**
 * Official Android 12+ CompanionDeviceService bound by the OS whenever the associated SR116 ring
 * is in BLE range/connected. Grants system-level exemption to wake and keep RingForegroundService
 * alive from background even after task swipe or reboot.
 */
@RequiresApi(Build.VERSION_CODES.S)
class RingCompanionService : CompanionDeviceService() {

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        super.onDeviceAppeared(associationInfo)
        val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            associationInfo.deviceMacAddress?.toString()
        } else {
            null
        }
        Log.i(TAG, "Companion SR116 appeared ($addr) — promoting RingForegroundService")
        wakeRingService(addr)
    }

    @Deprecated("Deprecated in API 33")
    override fun onDeviceAppeared(address: String) {
        super.onDeviceAppeared(address)
        Log.i(TAG, "Companion SR116 appeared legacy ($address) — promoting RingForegroundService")
        wakeRingService(address)
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        super.onDeviceDisappeared(associationInfo)
        Log.i(TAG, "Companion SR116 disappeared")
    }

    @Deprecated("Deprecated in API 33")
    override fun onDeviceDisappeared(address: String) {
        super.onDeviceDisappeared(address)
        Log.i(TAG, "Companion SR116 disappeared legacy ($address)")
    }

    private fun wakeRingService(address: String?) {
        val intent = Intent(this, RingForegroundService::class.java).apply {
            action = RingForegroundService.ACTION_CONNECT_RING
            if (!address.isNullOrBlank()) putExtra(RingForegroundService.EXTRA_ADDRESS, address)
            putExtra(RingForegroundService.EXTRA_STARTED_AS_FGS, true)
        }
        runCatching {
            ContextCompat.startForegroundService(this, intent)
        }.onFailure { err ->
            Log.w(TAG, "Failed to start RingForegroundService from CompanionDeviceService: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "RingCompanionService"
    }
}
