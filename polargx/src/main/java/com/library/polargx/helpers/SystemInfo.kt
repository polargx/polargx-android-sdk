package com.library.polargx.helpers

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.library.polargx.extension.getAppVersion
import com.library.polargx.extension.getDeviceModel
import com.library.polargx.extension.getOsVersion

object SystemInfo {

    private const val TAG = ">>>SystemInfo"

    fun Context?.isNotificationEnabled(): Boolean {
        return try {
            if (this == null) return false
            NotificationManagerCompat.from(this).areNotificationsEnabled()
        } catch (e: Exception) {
            Logger.e(TAG, "isNotificationEnabled error: ${e.message}")
            false
        }
    }

    fun getTrackingDeviceInfo(context: Context?): Map<String, Any?>? {
        return try {
            if (context == null) return null
            mapOf(
                "OSName" to "Android",
                "OSVersion" to context.getOsVersion(),
                "model" to context.getDeviceModel(),
                "SDKVersion" to context.getOsVersion(),
                "appVersion" to context.getAppVersion(),
                "appBundleId" to context.packageName,
                "notificationEnabled" to context.isNotificationEnabled()
            )
        } catch (e: Exception) {
            Logger.e(TAG, "getTrackingDeviceInfo error: ${e.message}")
            null
        }
    }
}