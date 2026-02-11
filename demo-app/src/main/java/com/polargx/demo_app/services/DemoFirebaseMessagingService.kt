package com.polargx.demo_app.services

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.library.polargx.PolarFirebaseMessagingService

open class DemoFirebaseMessagingService : FirebaseMessagingService() {
    companion object {
        const val TAG = ">>>DemoFirebaseMessagingService"
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        Log.d(TAG, "onMessageReceived: token=$remoteMessage")
        val isPolarFirebaseMessagingHandled =
            PolarFirebaseMessagingService.handleMessageReceived(this, remoteMessage)
        Log.d(
            TAG,
            "onMessageReceived: isPolarFirebaseMessagingHandled=$isPolarFirebaseMessagingHandled"
        )
    }

    override fun onNewToken(token: String) {
        Log.d(TAG, "onMessageReceived: token=$token")
        PolarFirebaseMessagingService.handleTokenRefresh()
    }

}
