package com.library.polargx

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.library.polargx.data.push.model.PushEventModel
import com.library.polargx.helpers.Logger
import org.koin.core.component.KoinComponent

open class PolarFirebaseMessagingService : FirebaseMessagingService(), KoinComponent {

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        Logger.d(TAG, "onMessageReceived: remoteMessage=${remoteMessage.data}")
        handleMessageReceived(this, remoteMessage)
    }

    override fun onNewToken(token: String) {
        Logger.d(TAG, "onNewToken: token=$token")
        handleTokenRefresh()
    }

    companion object {
        private const val TAG = ">>>PolarFirebaseMessagingService"

        /**
         * Handles receiving an incoming push notification from the intent.
         *
         * Call this from a custom [FirebaseMessagingService] to pass Polar push messages to
         * Polar SDK for tracking and rendering
         * @param context Application context
         * @param remoteMessage Remote message received from Firebase in
         *        [FirebaseMessagingService.onMessageReceived]
         * @return Boolean indicating whether it was an Polar message or not
         */
        @JvmStatic
        fun handleMessageReceived(context: Context, remoteMessage: RemoteMessage): Boolean {
            try {
                val messageData = remoteMessage.data

                if (messageData.isEmpty()) {
                    return false
                }

                Logger.d(TAG, "Message data payload: ${remoteMessage.data}")

                // Check if message contains a notification payload.
                remoteMessage.notification?.let { notification ->
                    Logger.d(TAG, "Message Notification Body: ${notification.body}")
                }


                if (!isPolarPush(remoteMessage)) {
                    Logger.d(TAG, "Not an Polar push message")
                    return false
                }

                val pushUnid = getPushUnid(remoteMessage)
                if (pushUnid.isNullOrEmpty()) return false
                val userUnid = PolarApp.shared.getCurrentUserSession()?.userID
                PolarApp.shared.trackPush(
                    userUnid = userUnid,
                    pushUnid = pushUnid,
                    action = PushEventModel.Action.delivered
                )

                // Show notification if it has content
                if (!isGhostPush(remoteMessage)) {
                    showNotification(context, userUnid, remoteMessage, pushUnid)
                } else {
                    Logger.d(TAG, "Polar silent/ghost push received, not showing notification")
                }

                return true
            } catch (e: Exception) {
                Logger.e(TAG, "handleMessageReceived error: ${e.message}")
                return false
            }
        }

        /**
         * Handles token refresh
         * Call this from a custom [FirebaseMessagingService] to register the new token with Polar
         */
        @JvmStatic
        fun handleTokenRefresh() {
            try {
                val registrationToken = getFirebaseToken()
                Logger.d(TAG, "New Firebase Token generated: $registrationToken")
                registrationToken?.let {
                    PolarApp.shared.setGCM(it)
                }
            } catch (e: Exception) {
                Logger.e(TAG, "handleTokenRefresh error: ${e.message}")
            }
        }

        /**
         * Gets the Firebase token synchronously.
         * Note: This should be called from a background thread.
         */
        @JvmStatic
        fun getFirebaseToken(): String? {
            return try {
                Tasks.await(FirebaseMessaging.getInstance().token)
            } catch (e: Exception) {
                Logger.e(TAG, e.localizedMessage ?: "Failed to fetch firebase token")
                null
            }
        }

        /**
         * Checks if the message is an Polar ghost push or silent push message
         * @param remoteMessage Remote message received from Firebase in
         *        [FirebaseMessagingService.onMessageReceived]
         * @return Boolean indicating whether the message is an Polar ghost push or silent push
         */
        @JvmStatic
        fun isGhostPush(remoteMessage: RemoteMessage?): Boolean {
            if (remoteMessage?.data == null) return false
            if (remoteMessage.data.isEmpty()) return false
            return remoteMessage.data["isGhostPush"]?.toBoolean() == true
        }

        private fun getPushUnid(remoteMessage: RemoteMessage?): String? {
            return remoteMessage?.data?.get("push_unid")
        }

        /**
         * Checks if the bundle represents a Polar push notification.
         * Polar notifications contain a "data" object with "$polar": true and a valid "$pl_cpid".
         */
        private fun isPolarPush(remoteMessage: RemoteMessage?): Boolean {
            return !remoteMessage?.data?.get("push_unid").isNullOrEmpty()
        }

        // Manifest metadata keys
        private const val FCM_DEFAULT_CHANNEL_METADATA_KEY =
            "com.google.firebase.messaging.default_notification_channel_id"
        private const val FCM_DEFAULT_ICON_METADATA_KEY =
            "com.google.firebase.messaging.default_notification_icon"
        private const val FALLBACK_CHANNEL_ID = "polar_push_channel"

        /**
         * Gets the app name from the application info.
         */
        private fun getAppName(context: Context): String {
            return try {
                val appInfo = context.applicationInfo
                context.packageManager.getApplicationLabel(appInfo).toString()
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to get app name: ${e.message}")
                "Push Notifications"
            }
        }

        /**
         * Gets the notification icon from the app's manifest metadata.
         * Falls back to app icon if not configured.
         */
        private fun getNotificationIcon(context: Context): Int {
            return try {
                val appInfo = context.packageManager.getApplicationInfo(
                    context.packageName,
                    android.content.pm.PackageManager.GET_META_DATA
                )
                val iconRes = appInfo.metaData?.getInt(FCM_DEFAULT_ICON_METADATA_KEY, 0) ?: 0
                if (iconRes != 0) iconRes else context.applicationInfo.icon
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to get notification icon: ${e.message}")
                context.applicationInfo.icon
            }
        }

        /**
         * Gets metadata string from the app's manifest.
         */
        private fun getManifestMetadata(context: Context, key: String): String? {
            return try {
                val appInfo = context.packageManager.getApplicationInfo(
                    context.packageName,
                    android.content.pm.PackageManager.GET_META_DATA
                )
                appInfo.metaData?.getString(key)
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to get metadata '$key' from manifest: ${e.message}")
                null
            }
        }

        /**
         * Gets the notification channel ID from the app's manifest metadata.
         */
        private fun getNotificationChannelId(context: Context): String {
            return try {
                val defaultChannelId = getManifestMetadata(context, FCM_DEFAULT_CHANNEL_METADATA_KEY)
                if (!defaultChannelId.isNullOrEmpty()) return defaultChannelId
                val notificationManager =
                    context.getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
                        ?: return FALLBACK_CHANNEL_ID
                if (notificationManager.notificationChannels.isNullOrEmpty()) return FALLBACK_CHANNEL_ID
                notificationManager.notificationChannels.firstOrNull()?.id ?: FALLBACK_CHANNEL_ID
            } catch (e: Exception) {
                Logger.e(TAG, "getNotificationChannelId error: ${e.message}")
                FALLBACK_CHANNEL_ID
            }
        }

        /**
         * Creates a notification channel if it doesn't already exist.
         * Uses manifest metadata for channel configuration.
         */
        private fun ensureNotificationChannel(context: Context) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val notificationManager =
                        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            ?: return
                    val channelId = getNotificationChannelId(context)

                    // Check if channel already exists (created by client app)
                    if (notificationManager.getNotificationChannel(channelId) != null) {
                        return
                    }

                    // Create channel with manifest metadata
                    val channelName = getAppName(context)
                    val channel = NotificationChannel(
                        channelId,
                        channelName,
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                    notificationManager.createNotificationChannel(channel)
                    Logger.d(TAG, "Created notification channel: id=$channelId, name=$channelName")
                }
            } catch (e: Exception) {
                Logger.e(TAG, "ensureNotificationChannel error: ${e.message}")
            }
        }

        private fun getNotificationTitle(remoteMessage: RemoteMessage?): String? {
            if (remoteMessage?.notification?.title != null) return remoteMessage.notification?.title
            if (remoteMessage?.data.isNullOrEmpty()) return null
            return remoteMessage.data["title"]
        }

        private fun getNotificationBody(remoteMessage: RemoteMessage?): String? {
            if (remoteMessage?.notification?.body != null) return remoteMessage.notification?.body
            if (remoteMessage?.data.isNullOrEmpty()) return null
            return remoteMessage.data["body"]
        }

        /**
         * Shows a notification with a PendingIntent that opens the launcher activity directly
         */
        private fun showNotification(
            context: Context?,
            userUnid: String?,
            remoteMessage: RemoteMessage?,
            pushUnid: String?,
        ) {
            try {
                if (context == null || remoteMessage == null) {
                    Logger.e(TAG, "Cannot show notification: context or remoteMessage is null")
                    return
                }

                // Ensure notification channel exists (uses client's channel or fallback)
                ensureNotificationChannel(context)

                val channelId = getNotificationChannelId(context)
                Logger.d(TAG, "Notification channel: channelId=${channelId}")
                val title = getNotificationTitle(remoteMessage) ?: ""
                val body = getNotificationBody(remoteMessage) ?: ""

                // Create intent for the launcher activity directly
                val launcherIntent =
                    context.packageManager.getLaunchIntentForPackage(context.packageName)
                if (launcherIntent == null) {
                    Logger.e(TAG, "Cannot show notification: launcher intent is null")
                    return
                }

                val clickIntent = launcherIntent.apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    if (!userUnid.isNullOrEmpty()) {
                        putExtra(PolarConstants.Push.USER_UNID_KEY, userUnid)
                    }
                    if (!pushUnid.isNullOrEmpty()) {
                        putExtra(PolarConstants.Push.PUSH_UNID_KEY, pushUnid)
                    }
                }

                val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }

                // Use pushUnid hashCode or system time for unique request code
                val requestCode = pushUnid?.hashCode() ?: System.currentTimeMillis().toInt()

                val pendingIntent = PendingIntent.getActivity(
                    context,
                    requestCode,
                    clickIntent,
                    pendingIntentFlags
                )

                // Get app icon for notification
                // Get notification icon from manifest or fallback to app icon
                val notificationIcon = getNotificationIcon(context)

                val notificationBuilder = NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(notificationIcon)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)

                val notificationManager =
                    context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

                // Use pushUnid hashCode or system time for unique notification ID
                val notificationId = pushUnid?.hashCode() ?: System.currentTimeMillis().toInt()
                notificationManager.notify(notificationId, notificationBuilder.build())

                Logger.d(TAG, "Notification shown: title=$title, body=$body, channelId=$channelId")
            } catch (e: Exception) {
                Logger.e(TAG, "showNotification error: ${e.message}")
            }
        }
    }
}
