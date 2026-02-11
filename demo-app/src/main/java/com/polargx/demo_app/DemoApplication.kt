package com.polargx.demo_app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.OnCompleteListener
import com.google.firebase.messaging.FirebaseMessaging
import com.library.polargx.PolarApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class DemoApplication : Application() {
    companion object {
        const val TAG = ">>>DemoApplication"
        const val NOTIFICATION_CHANNEL_ID = "demo_push_channel"
        const val NOTIFICATION_CHANNEL_NAME = "Push Notifications"
    }

    override fun onCreate() {
        super.onCreate()

        startKoin {
            androidContext(this@DemoApplication)
        }

        // Create notification channel for push notifications

        PolarApp.isLoggingEnabled = true
        PolarApp.initialize(
            application = this,
//            appId = "25a9fed0-6936-47d3-8ac1-2a3a716fbbff",
//            apiKey = "dev_FGmgxH9saC9lwTUIxPqvh6cRShudkDnl8uqPbbGf",
            appId = BuildConfig.POLAR_APP_ID,
            apiKey = "dev_${BuildConfig.POLAR_API_KEY}",
            onLinkClickHandler = { link, data, error ->
                Log.d("Polar", "\n[DEMO] detect clicked: $link, data: $data, error: $error\n")
            }
        )
        sendLatestFCMTokenTask()
    }

    fun sendLatestFCMTokenTask() {
        FirebaseMessaging.getInstance().token
            .addOnCompleteListener(OnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Log.d(TAG, "fetchFCMTokenFailed: ex=${task.exception}")
                    return@OnCompleteListener
                }

                // Get new FCM registration token
                val token = task.result
                PolarApp.shared.setGCM(token)
            })
            .addOnFailureListener {
                Log.d(TAG, "fetchFCMTokenFailed:: ex=$it")
            }
    }
}
