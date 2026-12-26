package com.hrhabib.androidai.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.hrhabib.androidai.DeviceProfile

/** Android glue: reads the real phone configuration into [DeviceProfile]. */
object AndroidDeviceInfo {

    fun profile(context: Context): DeviceProfile {
        val totalRamBytes = try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(info)
            info.totalMem
        } catch (_: Exception) {
            Runtime.getRuntime().maxMemory()
        }

        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val androidVersion = (Build.VERSION.RELEASE ?: "?") + " (API " + Build.VERSION.SDK_INT + ")"
        val deviceModel = ((Build.MANUFACTURER ?: "") + " " + (Build.MODEL ?: "")).trim()
            .ifEmpty { "Android device" }

        return DeviceProfile(
            totalRamBytes = totalRamBytes,
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            abi = abi,
            androidVersion = androidVersion,
            deviceModel = deviceModel,
        )
    }
}
