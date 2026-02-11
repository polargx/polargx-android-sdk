package com.library.polargx

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.library.polargx.api.ApiService
import com.library.polargx.data.links.LinksRepository
import com.library.polargx.data.links.remote.track_link.TrackLinkClickRequest
import com.library.polargx.data.links.local.update_link.UpdateLinkClickRequest
import com.library.polargx.data.push.PushRepository
import com.library.polargx.data.push.model.PushEventModel
import com.library.polargx.di.polarModule
import com.library.polargx.helpers.DateTimeUtils
import com.library.polargx.helpers.FileStorage
import com.library.polargx.helpers.Logger
import com.library.polargx.listener.PolarInitListener
import com.library.polargx.models.LinkDataModel
import com.library.polargx.models.TrackEventModel
import com.library.polargx.models.push.PushToken
import com.library.polargx.session.DeregisterPushQueue
import com.library.polargx.session.TrackingEventQueue
import com.library.polargx.session.TrackingPushEventQueue
import com.library.polargx.session.UserSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.core.context.startKoin
import java.net.URI
import java.util.Calendar
import java.util.Date
import java.util.UUID
import kotlin.coroutines.resume

typealias UntrackedEvent = Triple<String, String, Map<String, Any?>>

fun interface OnLinkClickHandler {
    fun onLinkClick(link: String?, data: Map<String, Any?>?, error: Exception?)
}

private class InternalPolarApp(
    val application: Application,
    val appId: String,
    override var apiKey: String,
    val onLinkClickHandler: OnLinkClickHandler
) : PolarApp(), KoinComponent {

    private val apiService by inject<ApiService>()
    private val linksRepository by inject<LinksRepository>()

    private var mLastLink: LinkDataModel? = null
    private var mLastListener: PolarInitListener? = null

    private var mGetLinkJob: Job? = null

    /**
     * The storage location to save user data and events (belong to SDK).
     */
    private val appDirectory by lazy {
        FileStorage.getSDKDirectory(application).appendingSubDirectory(appId)
    }

    private var currentUserSession: UserSession? = null
    private val otherUserSessions = mutableListOf<UserSession>()

    private var pendingEvents = arrayListOf<UntrackedEvent>()
    private var pendingPushEvents = arrayListOf<PushEventModel>()

    private var deregisterPushQueue: DeregisterPushQueue? = null
    private var currentPushToken: PushToken? = null

    init {
        if (apiKey.startsWith("dev_")) {
            apiKey = apiKey.substring(4)
            Configuration.Env = DevEnvConfiguration(isDebugging = false)

        } else if (apiKey.startsWith("deb_")) {
            apiKey = apiKey.substring(4)
            Configuration.Env = DevEnvConfiguration(isDebugging = true)
        }

        pendingEvents.ensureCapacity(pendingEventsCapacity)
        pendingPushEvents.ensureCapacity(pendingEventsCapacity)

        startInject()
        startInitializingApp()
    }

    private fun isKoinStarted(): Boolean {
        return GlobalContext.getOrNull() != null
    }

    fun startInject() {
        try {
            if (isKoinStarted()) {
                loadKoinModules(polarModule)
                return
            }
            startKoin {
                androidLogger()
                androidContext(application)
                modules(polarModule)
            }
        } catch (e: Exception) {
            Logger.e(TAG, "startInject error: ${e.message}")
        }
    }

    private fun getPackageName(): String? {
        return application.packageName
//        return "com.vintagewalk.longevity.staging"
    }

    fun startInitializingApp() {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                // Register activity lifecycle callbacks to detect notification opens
                registerNotificationOpenTracker()

                startTrackingAppLifeCycle()

                deregisterPushQueue = DeregisterPushQueue(
                    packageName = getPackageName(),
                    organizationUnid = appId,
                    file = appDirectory.file("pending_users_deregister_push.json"),
                )

                val pendingEventFiles = FileStorage
                    .listFiles(appDirectory)
                    .filter { it.startsWith("events_") }
                startResolvingPendingEvents(pendingEventFiles)

                val pushPendingEventFiles = FileStorage
                    .listFiles(appDirectory)
                    .filter { it.startsWith("push_events_") }
                startResolvingPushPendingEvents(pushPendingEventFiles)
            } catch (e: Exception) {
                Logger.e(TAG, "startInitializingApp: $e")
            }
        }
    }

    // Cache the launcher activity class name
    private val launcherActivityClassName: String? by lazy {
        val intent = application.packageManager.getLaunchIntentForPackage(application.packageName)
        intent?.component?.className
    }

    /**
     * Registers ActivityLifecycleCallbacks to silently detect when the app is opened
     * from a notification click and track the "opened" event.
     */
    private fun registerNotificationOpenTracker() {
        try {
            application.registerActivityLifecycleCallbacks(object :
                Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    try {
                        // Only check the launcher activity
                        if (activity.javaClass.name == launcherActivityClassName) {
                            checkAndTrackNotificationOpen(activity.intent)
                        }
                    } catch (e: Exception) {
                        Logger.e(TAG, "onActivityCreated error: ${e.message}")
                    }
                }

                override fun onActivityStarted(activity: Activity) {}

                override fun onActivityResumed(activity: Activity) {}

                override fun onActivityPaused(activity: Activity) {}

                override fun onActivityStopped(activity: Activity) {}

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

                override fun onActivityDestroyed(activity: Activity) {}
            })
        } catch (e: Exception) {
            Logger.e(TAG, "registerNotificationOpenTracker error: ${e.message}")
        }
    }

    /**
     * Checks if the intent contains push notification data and tracks the "opened" event
     */
    private fun checkAndTrackNotificationOpen(intent: Intent?) {
        try {
            if (intent == null) return
            val userUnid = intent.getStringExtra(PolarConstants.Push.USER_UNID_KEY)
            val pushUnid = intent.getStringExtra(PolarConstants.Push.PUSH_UNID_KEY)
            if (pushUnid.isNullOrEmpty()) return

            Logger.d(TAG, "Notification opened detected: pushUnid=$pushUnid")

            // Track the opened event
            trackPush(
                userUnid = userUnid,
                pushUnid = pushUnid,
                action = PushEventModel.Action.opened
            )

            // Remove the extra to prevent re-tracking on configuration changes
            intent.removeExtra(PolarConstants.Push.USER_UNID_KEY)
            intent.removeExtra(PolarConstants.Push.PUSH_UNID_KEY)
        } catch (e: Exception) {
            Logger.e(TAG, "checkAndTrackNotificationOpen error: ${e.message}")
        }
    }

    override fun bind(uri: Uri?, listener: PolarInitListener?) {
        Logger.d(TAG, "bind: uri=$uri")
        if (mGetLinkJob?.isActive == true) {
            mGetLinkJob?.cancel()
        }
        mGetLinkJob = CoroutineScope(Dispatchers.IO).launch {
            mLastListener = listener
            try {
                val isFirstTimeLaunch = linksRepository.isFirstTimeLaunch()
                if (isFirstTimeLaunch) {
                    linksRepository.setFirstTimeLaunch(false)
                }
                if (uri == null && isFirstTimeLaunch) {
                    val referrerUrl = fetchInstallReferrer()
                    Logger.d(TAG, "bind: referrerUrl=$referrerUrl")
                    matchLinkClick(referrerUrl)
                    return@launch
                }
                handleOpeningURL(uri)
            } catch (ex: Exception) {
                withContext(Dispatchers.Main) {
                    onLinkClickHandler.onLinkClick(null, null, ex)
                    mLastListener?.onInitFinished(null, ex)
                }
            }
        }
    }

    override fun reBind(uri: Uri?, listener: PolarInitListener?) {
        Logger.d(TAG, "reBind: uri=$uri")
        if (mGetLinkJob?.isActive == true) {
            mGetLinkJob?.cancel()
        }
        mGetLinkJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                mLastListener = listener
                handleOpeningURL(uri)
            } catch (ex: Exception) {
                withContext(Dispatchers.Main) {
                    onLinkClickHandler.onLinkClick(null, null, ex)
                    mLastListener?.onInitFinished(null, ex)
                }
            }
        }
    }

    override fun getCurrentUserSession(): UserSession? {
        return currentUserSession
    }

    /**
     * Set userID and attributes:
     * - Create current user session if needed
     * - Backup user session into the otherUserSessions to keep running for sending events
     */
    override fun updateUser(userID: String?, attributes: Map<String, Any?>?) {
        Logger.d(TAG, "updateUser: userID=$userID")
        setUser(userID = userID, attributes = attributes)
    }

    private fun setUser(userID: String?, attributes: Map<String, Any?>?) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                currentUserSession?.let { userSession ->
                    if (userSession.userID != userID) {
                        currentUserSession = null
                        otherUserSessions.add(userSession)

                        userSession.invalidate()

                        deregisterPushQueue?.push(userSession.userID)
                        deregisterPushQueue?.startDeregisteringPushIfNeeded()
                    }
                }

                var events = mutableListOf<UntrackedEvent>()
                var pushEvents = mutableListOf<PushEventModel>()
                var pushToken: PushToken? = null
                if (currentUserSession == null && userID != null) {
                    val eventsFileName = "events_${Date().time}_${UUID.randomUUID()}.json"
                    val eventsFile = appDirectory.file(eventsFileName)

                    val pushEventsFileName = "push_events_${Date().time}_${UUID.randomUUID()}.json"
                    val pushEventsFile = appDirectory.file(pushEventsFileName)
                    Logger.d(TAG, "TrackingEvents stored in `${eventsFile.absolutePath}`")

                    events = pendingEvents
                    pendingEvents = arrayListOf()
                    pendingEvents.ensureCapacity(pendingEventsCapacity)

                    pushEvents = pendingPushEvents
                    pendingPushEvents = arrayListOf()
                    pendingPushEvents.ensureCapacity(pendingEventsCapacity)

                    pushToken = currentPushToken

                    val sessionStartedAt = Calendar.getInstance()
                    val sessionStartedAtStr = DateTimeUtils.calendarToString(
                        source = sessionStartedAt,
                        format = PolarConstants.DateTime.BackendDateTimeMsFormat,
                        timeZone = PolarConstants.DateTime.utcTimeZone,
                    )
                    currentUserSession = UserSession(
                        organizationUnid = appId,
                        packageName = getPackageName(),
                        userID = userID,
                        trackingFileStorage = eventsFile,
                        trackingPushFileStorage = pushEventsFile,
                        sessionStartedAt = sessionStartedAtStr
                    )
                    currentUserSession?.track(
                        listOf(
                            TrackEventModel(
                                organizationUnid = appId,
                                userID = userID,
                                eventName = PolarConstants.InternalEvent.USER_SESSION_START,
                                eventTime = sessionStartedAtStr,
                                data = mutableMapOf()
                            )
                        )
                    )
                }
                currentUserSession?.trackEvents(events)
                currentUserSession?.trackPush(pushEvents)
                pushToken?.let {
                    currentUserSession?.setPushToken(
                        context = application,
                        pushToken = pushToken
                    )
                }
                currentUserSession?.setAttributes(attributes ?: emptyMap())
            } catch (e: Exception) {
                Logger.e(TAG, "setUser: $e")
            }
        }
    }

    override fun setGCM(fcmToken: String?) {
        if (fcmToken.isNullOrEmpty()) return
        setPushToken(
            pushToken = PushToken.GCM(token = fcmToken)
        )
    }

    private fun setPushToken(pushToken: PushToken) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                currentPushToken = pushToken
                currentUserSession?.let { userSession ->
                    userSession.setPushToken(
                        context = application,
                        pushToken = pushToken
                    )
                }
                deregisterPushQueue?.setPushToken(pushToken)
            } catch (e: Exception) {
                Logger.e(TAG, "setPushToken: $e")
            }
        }
    }

    override fun trackEvent(name: String, attributes: Map<String, Any?>) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                Logger.d(TAG, "trackEvent: name=$name, attributes=$attributes")
                val date = DateTimeUtils.dateToString(
                    source = Date(),
                    format = PolarConstants.DateTime.BackendDateTimeMsFormat,
                    timeZone = PolarConstants.DateTime.utcTimeZone,
                )
                val userSession = currentUserSession
                if (userSession != null) {
                    val events = listOf(UntrackedEvent(name, date, attributes))
                    userSession.trackEvents(events)
                } else {
                    if (pendingEvents.size == pendingEventsCapacity) {
                        pendingEvents.removeAt(0)
                    }
                    pendingEvents.add(UntrackedEvent(name, date, attributes))
                }
            } catch (e: Exception) {
                Logger.e(TAG, "trackEvent: name=$name, attributes=$attributes, e=$e")
            }
        }
    }

    override fun trackPush(
        userUnid: String?,
        pushUnid: String?,
        @PushEventModel.Action action: String?
    ) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                Logger.d(TAG, "trackPush: userUnid=$userUnid, pushUnid=$pushUnid, action=$action")
                val eventTime = Calendar.getInstance()
                val eventTimeStr = DateTimeUtils.calendarToString(
                    source = eventTime,
                    format = PolarConstants.DateTime.BackendDateTimeMsFormat,
                    timeZone = PolarConstants.DateTime.utcTimeZone,
                )
                val event = PushEventModel(
                    organizationUnid = appId,
                    userID = userUnid,
                    pushUnid = pushUnid,
                    action = action,
                    eventTime = eventTimeStr,
                )
                val userSession = currentUserSession
                if (userSession != null) {
                    val events = listOf(event)
                    userSession.trackPush(events)
                } else {
                    if (pendingPushEvents.size == pendingEventsCapacity) {
                        pendingPushEvents.removeAt(0)
                    }
                    pendingPushEvents.add(event)
                }
            } catch (e: Throwable) {
                Logger.e(
                    TAG,
                    "trackPush: userUnid=$userUnid, pushUnid=$pushUnid, action=$action, e=$e"
                )
            }
        }
    }

    private suspend fun matchLinkClick(url: String?) {
        if (url.isNullOrEmpty()) {
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(null, null, null)
                mLastListener?.onInitFinished(null, null)
            }
            return
        }
        val params = url.split("&").associate {
            val parts = it.split("=")
            parts[0] to parts.getOrElse(1) { "" }
        }
        val utmSource = params["__utm_source"]
        val subdomain = params["__subdomain"]
        val slug = params["__slug"]
        val clid = params["__clid"]
        if (utmSource != "polar") {
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(null, null, null)
                mLastListener?.onInitFinished(null, null)
            }
            return
        }
        if (subdomain.isNullOrEmpty() && slug.isNullOrEmpty()) {
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(null, null, null)
                mLastListener?.onInitFinished(null, null)
            }
            return
        }

        val clickTime = DateTimeUtils.dateToString(
            Date(),
            PolarConstants.DateTime.BackendDateTimeMsFormat,
            PolarConstants.DateTime.utcTimeZone,
        )

        try {
            mLastLink = apiService.getLinkData(domain = subdomain, slug = slug)

            val linkUrl = getHttpsUrl(mLastLink?.url)
            if (!validateSupportingURL(linkUrl)) {
                withContext(Dispatchers.Main) {
                    onLinkClickHandler.onLinkClick(null, null, null)
                    mLastListener?.onInitFinished(null, null)
                }
                return
            }

            val trackRequest = TrackLinkClickRequest(
                domain = subdomain,
                slug = slug,
                trackType = TrackLinkClickRequest.TrackType.APP_CLICK,
                clickTime = clickTime,
                fingerprint = TrackLinkClickRequest.Fingerprint.ANDROID_SDK,
                deviceData = mapOf(),
                additionalData = mapOf(),
            )

            val clickUnid: String?
            if (clid.isNullOrEmpty()) {
                val linkClick = apiService.trackLinkClick(trackRequest)
                clickUnid = linkClick?.unid
                val request = UpdateLinkClickRequest(sdkUsed = true)
                apiService.updateLinkClick(clickUnid, request)
            } else {
                val request = UpdateLinkClickRequest(sdkUsed = true)
                clickUnid = clid
                apiService.updateLinkClick(clickUnid, request)
            }
            trackEvent(
                name = PolarConstants.InternalEvent.LINK_CLICK,
                attributes = mapOf(
                    "link" to url,
                    "clickUnid" to clickUnid
                )
            )
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(linkUrl, mLastLink?.data?.content, null)
                mLastListener?.onInitFinished(mLastLink?.data?.content, null)
            }
        } catch (ex: Exception) {
            val linkUrl = getHttpsUrl(mLastLink?.url)
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(linkUrl, null, ex)
                mLastListener?.onInitFinished(null, ex)
            }
        }
    }

    private fun startTrackingAppLifeCycle() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {

            }

            override fun onStart(owner: LifecycleOwner) {
                trackEvent(
                    name = PolarConstants.InternalEvent.APP_OPEN,
                    attributes = mapOf()
                )
            }

            override fun onResume(owner: LifecycleOwner) {
                trackEvent(
                    name = PolarConstants.InternalEvent.APP_ACTIVE,
                    attributes = mapOf()
                )
            }

            override fun onPause(owner: LifecycleOwner) {
                trackEvent(
                    name = PolarConstants.InternalEvent.APP_INACTIVE,
                    attributes = mapOf()
                )
            }

            override fun onStop(owner: LifecycleOwner) {
                trackEvent(
                    name = PolarConstants.InternalEvent.APP_CLOSE,
                    attributes = mapOf()
                )
            }

            override fun onDestroy(owner: LifecycleOwner) {
                trackEvent(
                    name = PolarConstants.InternalEvent.APP_TERMINATE,
                    attributes = mapOf()
                )
            }
        })
    }

    private suspend fun startResolvingPendingEvents(
        pendingEventFiles: List<String>,
    ) = withContext(Dispatchers.IO) {
        try {
            pendingEventFiles.forEach { pendingEventFile ->
                try {
                    val file = appDirectory.file(pendingEventFile)
                    val eventQueue = TrackingEventQueue(file)

                    if (eventQueue.events.isEmpty()) {
                        FileStorage.remove(pendingEventFile, appDirectory)
                        return@forEach
                    }

                    eventQueue.setReady(true)
                    eventQueue.sendEventsIfNeeded()

                    if (eventQueue.events.isEmpty()) {
                        FileStorage.remove(pendingEventFile, appDirectory)
                    }
                } catch (e: Exception) {
                    Logger.e(TAG, "startResolvingPendingEvents file error: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Logger.e(TAG, "startResolvingPendingEvents error: ${e.message}")
        }
    }

    private suspend fun startResolvingPushPendingEvents(
        pushPendingEventFiles: List<String>,
    ) = withContext(Dispatchers.IO) {
        try {
            pushPendingEventFiles.forEach { pushPendingEventFile ->
                try {
                    val file = appDirectory.file(pushPendingEventFile)
                    val eventQueue = TrackingPushEventQueue(file)

                    if (eventQueue.events.isEmpty()) {
                        FileStorage.remove(pushPendingEventFile, appDirectory)
                        return@forEach
                    }

                    eventQueue.setReady(true)
                    eventQueue.sendEventsIfNeeded()

                    if (eventQueue.events.isEmpty()) {
                        FileStorage.remove(pushPendingEventFile, appDirectory)
                    }
                } catch (e: Exception) {
                    Logger.e(TAG, "startResolvingPushPendingEvents file error: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Logger.e(TAG, "startResolvingPushPendingEvents error: ${e.message}")
        }
    }

    private suspend fun handleOpeningURL(uri: Uri?) {
        try {
            val supportedBaseDomains = Configuration.Env.supportedBaseDomains
            val domain = uri?.host
            if (domain?.endsWith(supportedBaseDomains) != true) {
//                withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(null, null, null)
                mLastListener?.onInitFinished(null, null)
//                }
                return
            }
            val subDomain = domain.replace(supportedBaseDomains, "")
            val slug = uri.path?.replace("/", "") ?: ""

            val clickTime = DateTimeUtils.dateToString(
                Date(),
                PolarConstants.DateTime.BackendDateTimeMsFormat,
                PolarConstants.DateTime.utcTimeZone,
            )
            mLastLink = apiService.getLinkData(domain = subDomain, slug = slug)

            val trackRequest = TrackLinkClickRequest(
                domain = subDomain,
                slug = slug,
                trackType = TrackLinkClickRequest.TrackType.APP_CLICK,
                clickTime = clickTime,
                fingerprint = TrackLinkClickRequest.Fingerprint.ANDROID_SDK,
                deviceData = mapOf(),
                additionalData = mapOf(),
            )
            val clid = uri.getQueryParameter("__clid")

            val clickUnid: String?
            if (clid.isNullOrEmpty()) {
                val linkClick = apiService.trackLinkClick(trackRequest)
                clickUnid = linkClick?.unid
                val request = UpdateLinkClickRequest(sdkUsed = true)
                apiService.updateLinkClick(clickUnid, request)
            } else {
                val request = UpdateLinkClickRequest(sdkUsed = true)
                clickUnid = clid
                apiService.updateLinkClick(clid, request)
            }
            trackEvent(
                name = PolarConstants.InternalEvent.LINK_CLICK,
                attributes = mapOf(
                    "link" to uri.path,
                    "clickUnid" to clickUnid
                )
            )
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(uri.toString(), mLastLink?.data?.content, null)
                mLastListener?.onInitFinished(mLastLink?.data?.content, null)
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                onLinkClickHandler.onLinkClick(uri.toString(), null, e)
                mLastListener?.onInitFinished(null, e)
            }
        }
    }

    private suspend fun fetchInstallReferrer(): String? = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val referrerClient = InstallReferrerClient.newBuilder(application).build()
            referrerClient.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    val referrerUrl = when (responseCode) {
                        InstallReferrerClient.InstallReferrerResponse.OK -> {
                            try {
                                referrerClient.installReferrer.installReferrer
                            } catch (ex: Exception) {
                                null
                            }
                        }

                        else -> null
                    }
                    referrerClient.endConnection()
                    continuation.resume(referrerUrl)
                }

                override fun onInstallReferrerServiceDisconnected() {
                    continuation.resume(null)
                }
            })
            continuation.invokeOnCancellation {}
        }
    }

    private fun getHttpsUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return if (!url.startsWith("http://") || !url.startsWith("https://")) {
            "https://$url"
        } else {
            url
        }
    }

    private fun validateSupportingURL(url: String?): Boolean {
        return try {
            val supportDomains = Configuration.Env.supportedBaseDomains
            val host = URI(url).host ?: return false
            host == supportDomains || host.endsWith(supportDomains)
        } catch (e: Exception) {
            false
        }
    }
}

open class PolarApp {
    open var apiKey = "invalid"
    open fun bind(uri: Uri?, listener: PolarInitListener?) {}
    open fun reBind(uri: Uri?, listener: PolarInitListener?) {}
    open fun getCurrentUserSession(): UserSession? {
        return null
    }

    open fun updateUser(userID: String?, attributes: Map<String, Any?>?) {}
    open fun setGCM(fcmToken: String?) {}
    open fun trackEvent(name: String, attributes: Map<String, Any?>) {}
    open fun trackPush(
        userUnid: String?,
        pushUnid: String?,
        @PushEventModel.Action action: String?
    ) {
    }

    companion object {
        const val TAG = ">>>Polar"

        @JvmStatic
        var isLoggingEnabled = false

        @JvmStatic
        val pendingEventsCapacity = 100

        @JvmStatic
        val minimumIntervalForSendingUserAttributesInMillis = 1000L

        @Volatile
        private var _shared: PolarApp? = null

        @JvmStatic
        val shared: PolarApp
            get() = _shared ?: synchronized(this) { // Ensure thread-safe
                _shared ?: run {
                    Logger.e(TAG, "Polar App hasn't initialized!")
                    PolarApp()
                }
            }

        @JvmStatic
        fun initialize(
            application: Application,
            appId: String,
            apiKey: String,
            onLinkClickHandler: OnLinkClickHandler
        ) {
            _shared = InternalPolarApp(
                application = application,
                appId = appId,
                apiKey = apiKey,
                onLinkClickHandler = onLinkClickHandler
            )
        }
    }
}