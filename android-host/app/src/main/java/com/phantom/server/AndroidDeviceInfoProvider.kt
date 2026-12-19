package com.phantom.server

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import java.io.IOException

/**
 * [DeviceInfoProvider] backed by real Android APIs.
 *
 * Every value is read live at request time:
 * - Identity from [Build] fields.
 * - Battery from the sticky [Intent.ACTION_BATTERY_CHANGED] broadcast.
 * - Internal storage from [StatFs] on the data directory.
 * - Shared storage from [StorageStatsManager] (API 26+, no permission
 *   needed for the primary volume's totals).
 *
 * Nothing is cached across requests and nothing is hardcoded: if Android
 * cannot report a value, the response says so (percent -1, null storage)
 * instead of inventing a number.
 */
class AndroidDeviceInfoProvider(private val context: Context) : DeviceInfoProvider {

    override fun getDeviceInfo(): DeviceInfoResponse {
        return DeviceInfoResponse(
            model = Build.MODEL,
            manufacturer = Build.MANUFACTURER,
            device = Build.DEVICE,
            androidVersion = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            battery = readBattery(),
            internalStorage = readInternalStorage(),
            externalStorage = readExternalStorage(),
        )
    }

    override fun deviceUptimeMillis(): Long = SystemClock.elapsedRealtime()

    private fun readBattery(): BatteryInfo {
        val intent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ) ?: return BatteryInfo(percent = -1, charging = false, chargingSource = "unknown")

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale) else -1

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        val source = when {
            plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "ac"
            plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "usb"
            plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "wireless"
            plugged == 0 -> "none"
            else -> "unknown"
        }
        return BatteryInfo(percent = percent, charging = charging, chargingSource = source)
    }

    private fun readInternalStorage(): StorageInfo {
        val stat = StatFs(Environment.getDataDirectory().path)
        return StorageInfo(
            totalBytes = stat.blockSizeLong * stat.blockCountLong,
            availableBytes = stat.blockSizeLong * stat.availableBlocksLong,
            label = "Internal storage",
        )
    }

    private fun readExternalStorage(): StorageInfo? {
        return try {
            val statsManager = context.getSystemService(StorageStatsManager::class.java)
                ?: return null
            val total = statsManager.getTotalBytes(StorageManager.UUID_DEFAULT)
            val free = statsManager.getFreeBytes(StorageManager.UUID_DEFAULT)
            StorageInfo(
                totalBytes = total,
                availableBytes = free,
                label = "Shared storage",
            )
        } catch (_: IOException) {
            // Volume unavailable (e.g. adopted storage quirks): report null
            // rather than a fabricated number.
            null
        } catch (_: SecurityException) {
            null
        }
    }
}
