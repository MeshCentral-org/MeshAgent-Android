package com.meshcentral.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.preference.PreferenceManager
import com.google.firebase.messaging.FirebaseMessaging
import okio.ByteString
import org.json.JSONObject

// What screen sharing needs from either way of capturing the screen.
internal interface RemoteDesktopProvider {
    val width: Int
    val height: Int
    fun requestFullFrame()
}

// The main part of the agent. It works without the app being open, so sessions can start in the
// background or after a restart. MainActivity only shows what happens here.
@SuppressLint("StaticFieldLeak") // detachActivity() clears the activity.
object AgentController {
    // MARK: - Names and Timings
    private const val TAG = "MeshAgent"
    private const val DEVICE_NAME_KEY = "deviceName"
    private const val TOUCH_SERVICE_WAS_ON_KEY = "touchServiceWasOn"
    private const val INITIAL_RETRY_DELAY_MS = 10_000L
    private const val MAX_RETRY_DELAY_MS = 300_000L
    // Services like Cloudflare close a connection after about 100 quiet seconds.
    private const val KEEP_ALIVE_MS = 60_000L
    private const val CONNECT_TIMEOUT_MS = 60_000L
    private const val CONNECT_AWAKE_MS = 20_000L
    // Google Play warns about apps that keep the phone awake for 2 hours a day, so keep this short.
    private const val KEEP_ALIVE_AWAKE_MS = 1_000L
    private const val NOTICE_TIMEOUT_SECONDS = 8
    private const val SCREEN_AWAKE_MS = 60_000L
    private const val SCREEN_AWAKE_REFRESH_MS = 15_000L
    private const val MAX_CAPTURE_WAITS = 12

    private lateinit var appContext: Context
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activity: MainActivity? = null

    // MARK: - Startup
    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        managedConfiguration = ManagedConfiguration.read(appContext)
        serverLink = configuredServerLink()
        loadPreferences()
        cameraPresent = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)

        val batteryEvents = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(appContext, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { meshAgent?.batteryStateChanged(intent) }
        }, batteryEvents, ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(appContext, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { settingsChanged() }
        }, IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .registerOnSharedPreferenceChangeListener(preferenceListener)
        runCatching {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                pushMessagingToken = token
                meshAgent?.sendCoreInfo()
            }
        }.onFailure { Log.w(TAG, "Push messaging is unavailable", it) }
    }

    fun getApplicationContext(): Context = appContext
    val contentResolver: ContentResolver get() = appContext.contentResolver

    fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post { action() }
    }

    // MARK: - The Open Screen
    fun attachActivity(owner: MainActivity) {
        init(owner)
        activity = owner
        g_mainActivity = owner
    }

    fun detachActivity(owner: MainActivity) {
        if (activity !== owner) return
        activity = null
        g_mainActivity = null
    }

    private fun resumedActivity(): MainActivity? =
        activity?.takeIf { it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !it.isFinishing }

    // Show any waiting request, or finish starting a session that was approved.
    fun activityResumed() {
        if (consentPending) showPendingConsent(force = true) else startDesktop()
    }

    // If the user leaves without answering, move the request to a notification.
    fun activityPaused() {
        mainHandler.post { if (consentPending && resumedActivity() == null) showPendingConsent(force = true) }
    }

    // MARK: - Settings
    internal var managedConfiguration = ManagedConfiguration()
        private set
    val enterpriseEnforced: Boolean get() = BuildConfig.ENTERPRISE_ENFORCED
    internal val canChangeServer get() = !managedConfiguration.managesServer && hardCodedServerLink == null
    internal val allowScreenSessions get() = managedConfiguration.boolean("AllowScreenSessions") ?: true
    internal val allowFileSessions get() = managedConfiguration.boolean("AllowFileSessions") ?: true
    internal val allowRemoteControl get() = managedConfiguration.boolean("AllowRemoteControl")
        ?: (enterpriseEnforced || preference("pref_remote_control", false))

    // Unattended access has its own setting. Automatic file access must not turn it on, because people
    // switched that on when it was only for files.
    internal val unattendedAccess get() = managedConfiguration.boolean("AllowUnattendedAccess")
        ?: (enterpriseEnforced || preference("pref_unattended_access", false))
    internal val showSessionNotification get() =
        managedConfiguration.effectiveBoolean(appContext, "ShowActiveSessions", "pref_session_notification", true)
    internal val allowDisconnect get() = !enterpriseEnforced && managedConfiguration.boolean("AllowDisconnect") != false
    internal val startAfterRestart get() = unattendedAccess ||
        managedConfiguration.effectiveBoolean(appContext, "LaunchOnStartup", "pref_launch_on_startup", false)
    private var wasUnattended = false
    private var touchWasAllowed = false

    private fun preference(key: String, default: Boolean): Boolean =
        PreferenceManager.getDefaultSharedPreferences(appContext).getBoolean(key, default)

    // MARK: - Device Name
    internal val effectiveDeviceName: String
        get() = managedConfiguration.deviceName
            ?: agentPreferences().getString(DEVICE_NAME_KEY, null)
            ?: Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL

    internal fun saveDeviceName(input: String): Boolean {
        val name = input.trim()
        if (name.isEmpty() || name.length > 64 || ManagedConfiguration.read(appContext).deviceName != null) return false
        agentPreferences().edit().putString(DEVICE_NAME_KEY, name).apply()
        refreshInfo()
        return true
    }

    private fun agentPreferences(): SharedPreferences =
        appContext.getSharedPreferences("meshagent", Context.MODE_PRIVATE)

    // MARK: - Loading and Applying Settings
    private fun loadPreferences() {
        g_autoConnect = enterpriseEnforced ||
            managedConfiguration.effectiveBoolean(appContext, "AutoConnect", "pref_autoconnect", false)
        g_autoConsent = managedConfiguration.effectiveBoolean(appContext, "AutoAcceptSessions", "pref_autoconsent", false)
        // If the admin no longer allows Disconnect, forget an earlier one.
        if (!allowDisconnect && preference("pref_user_disconnect", false)) setUserDisconnected(false)
        g_userDisconnect = allowDisconnect && preference("pref_user_disconnect", false)
        wasUnattended = unattendedAccess
        touchWasAllowed = allowRemoteControl
    }

    // Keep this in a variable. Android forgets the listener otherwise.
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "pref_autoconnect", "pref_autoconsent", "pref_unattended_access", "pref_remote_control",
            "pref_session_notification" -> settingsChanged()
        }
    }

    // Use the managed link first, then the one built into the app, then the one the user saved.
    private fun configuredServerLink(): String? {
        if (managedConfiguration.managesServer) return managedConfiguration.serverLink?.takeIf(::isMeshServerLinkValid)
        return hardCodedServerLink ?: agentPreferences().getString("qrmsh", null)
    }

    fun settingsChanged() {
        runOnMain {
            val previousDeviceName = managedConfiguration.deviceName
            managedConfiguration = ManagedConfiguration.read(appContext)
            val configuredLink = configuredServerLink()
            if (configuredLink != serverLink || previousDeviceName != managedConfiguration.deviceName) {
                stopProjection()
                meshAgent?.Stop()
                meshAgent = null
                serverLink = configuredLink
                connectionFailure = null
                setUserDisconnected(false)
            }
            val unattendedTurnedOff = wasUnattended && !unattendedAccess
            val touchTurnedOff = touchWasAllowed && !allowRemoteControl
            loadPreferences()
            meshAgent?.tunnels?.forEach { tunnel ->
                val blocked = (!allowScreenSessions && tunnel.usage == 2) ||
                    (!allowFileSessions && tunnel.usage in listOf(5, 10))
                // End sessions that started without asking if that is no longer allowed.
                if (blocked || (unattendedTurnedOff && tunnel.autoApproved && tunnel.consentPromptRequired())) tunnel.Stop()
            }
            if (!allowRemoteControl) resetRemoteInput()
            if (touchTurnedOff) touchWithdrawn()
            if (!allowScreenSessions) stopProjection()
            if (!g_autoConnect) {
                stopRetryTimer()
            } else if (meshAgent == null && !g_userDisconnect && g_retryTimer == null && serverLink != null) {
                toggleAgentConnection(false)
            }
            AgentConnectionService.sync(appContext)
            settingsFragment?.refreshManagedPreferences()
            refreshInfo()
        }
    }

    fun setMeshServerLink(link: String?) {
        if (serverLink == link || !canChangeServer) return
        stopProjection()
        meshAgent?.Stop()
        meshAgent = null
        serverLink = link
        connectionFailure = null
        agentPreferences().edit().putString("qrmsh", link).apply()
        stopRetryTimer()
        setUserDisconnected(false)
        if (g_autoConnect && link != null) toggleAgentConnection(false)
        AgentConnectionService.sync(appContext)
        settingsFragment?.refreshManagedPreferences()
        refreshInfo()
    }

    // MARK: - Reading the Pairing Link
    fun getServerHost(): String? = serverLink?.split(',')?.get(0)?.drop(5)
    private fun getServerHash(): String? = serverLink?.split(',')?.getOrNull(1)?.let(Uri::decode)
    private fun getDevGroup(): String? = serverLink?.split(',')?.getOrNull(2)?.let(Uri::decode)

    // MARK: - Unattended Setup
    val allFilesAccessAvailable: Boolean
        get() = BuildConfig.ALL_FILES_ACCESS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun hasAllFilesAccess(): Boolean =
        allFilesAccessAvailable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    fun isIgnoringBatteryOptimizations(): Boolean =
        (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .isIgnoringBatteryOptimizations(appContext.packageName)

    val isSamsungDevice: Boolean get() = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    fun areNotificationsEnabled(): Boolean = NotificationManagerCompat.from(appContext).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    // Android turns the accessibility service off after a force stop or reinstall, and only the user can
    // turn it back on. Remember that it was on so we can ask.
    internal fun rememberTouchService(wasOn: Boolean) {
        agentPreferences().edit().putBoolean(TOUCH_SERVICE_WAS_ON_KEY, wasOn).apply()
    }

    internal fun touchServiceWasTurnedOff(): Boolean = (allowRemoteControl || unattendedAccess) &&
        agentPreferences().getBoolean(TOUCH_SERVICE_WAS_ON_KEY, unattendedAccess) &&
        !RemoteTouchService.isEnabled(appContext)

    // What is still needed before someone can connect with nobody at the device.
    internal fun missingUnattendedSetup(): List<Int> = buildList {
        if (serverLink == null) add(R.string.unattended_missing_server)
        if (!g_autoConnect) add(R.string.unattended_missing_autoconnect)
        if (!RemoteTouchService.isEnabled(appContext)) add(R.string.unattended_missing_accessibility)
        if (!allowRemoteControl) add(R.string.unattended_missing_touch)
        if (!isIgnoringBatteryOptimizations()) add(R.string.unattended_missing_battery)
        if (!areNotificationsEnabled()) add(R.string.unattended_missing_notifications)
    }

    // MARK: - Connecting and Disconnecting
    internal var connectionFailure: String? = null
        private set
    private var retryDelayMs = INITIAL_RETRY_DELAY_MS

    fun shouldAutoStart(): Boolean = serverLink != null && g_autoConnect && !g_userDisconnect

    fun toggleAgentConnection(userInitiated: Boolean) {
        if (userInitiated) connectionFailure = null
        if (userInitiated && meshAgent == null && g_retryTimer != null) {
            disconnectAgent()
            return
        }
        if (meshAgent == null && serverLink != null) {
            val host = getServerHost() ?: return
            val hash = getServerHash() ?: return
            val group = getDevGroup() ?: return
            if (!AgentIdentity.load(appContext)) {
                connectionFailure = "Couldn’t load this device’s identity."
                refreshInfo()
                return
            }
            if (userInitiated) {
                setUserDisconnected(false)
                retryDelayMs = INITIAL_RETRY_DELAY_MS
            }
            meshAgent = MeshAgent(host, hash, group)
            meshAgent?.Start()
        } else if (meshAgent != null) {
            if (userInitiated) {
                disconnectAgent()
            } else {
                stopProjection()
                meshAgent?.Stop()
            }
        }
        refreshInfo()
    }

    // Remember that the user disconnected, so we don't reconnect by ourselves, even after a restart.
    internal fun disconnectAgent() {
        if (!allowDisconnect) return
        setUserDisconnected(true)
        stopRetryTimer()
        stopProjection()
        meshAgent?.Stop()
        meshAgent = null
        AgentConnectionService.sync(appContext)
        refreshInfo()
    }

    private fun setUserDisconnected(disconnected: Boolean) {
        g_userDisconnect = disconnected && allowDisconnect
        PreferenceManager.getDefaultSharedPreferences(appContext).edit()
            .putBoolean("pref_user_disconnect", g_userDisconnect).apply()
    }

    // MARK: - Connection Problems
    internal fun reportConnectionFailure(agent: MeshAgent, error: Throwable) {
        runOnMain {
            if (meshAgent !== agent) return@runOnMain
            connectionFailure = if (error is javax.net.ssl.SSLException) {
                "Couldn’t establish a secure connection."
            } else {
                "Couldn’t reach the MeshCentral server."
            }
            refreshInfo()
        }
    }

    internal fun reportAuthenticationFailure(agent: MeshAgent) {
        runOnMain {
            if (meshAgent !== agent) return@runOnMain
            // Nobody is there to tap Connect on an unattended device, so keep trying slowly.
            // This is safe because the device identity is only sent after the server is checked.
            if (!unattendedAccess && allowDisconnect) {
                g_userDisconnect = true
                stopRetryTimer()
            }
            connectionFailure = "Couldn’t verify the MeshCentral server."
            refreshInfo()
        }
    }

    // MARK: - Connection State Changes
    fun agentStateChanged(agent: MeshAgent) {
        runOnMain {
            if (meshAgent !== agent) return@runOnMain
            if (agent.state == 1) connectionAlarm.schedule(CONNECT_TIMEOUT_MS)
            if (agent.state == 3) {
                AgentNotifications.cancelWakeRequest(appContext)
                connectionFailure = null
                retryDelayMs = INITIAL_RETRY_DELAY_MS
                connectionAlarm.schedule(KEEP_ALIVE_MS)
                stayAwake(KEEP_ALIVE_AWAKE_MS)
            }
            if (agent.state == 0) {
                meshAgent = null
                connectionAlarm.cancel()
            }
            if (meshAgent?.state == 2 || g_userDisconnect || !g_autoConnect) stopRetryTimer()
            else if (meshAgent == null && g_retryTimer == null && serverLink != null) startRetryTimer()
            // The next try has its own alarm, so the phone can sleep until then.
            if (meshAgent == null && connectionWakeLock.isHeld) connectionWakeLock.release()
            AgentConnectionService.sync(appContext)
            refreshInfo()
        }
    }

    // MARK: - Staying Connected While the Phone Sleeps
    private val retryAlarm by lazy { WakeAlarm(appContext, "MeshAgent:retry") { g_retryTimer?.run() } }
    private val connectionAlarm by lazy { WakeAlarm(appContext, "MeshAgent:connection") { checkConnection() } }
    private val connectionWakeLock by lazy {
        appContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeshAgent:connection")
            .apply { setReferenceCounted(false) }
    }

    // Keep the phone awake just long enough to use the network. The screen stays off.
    private fun stayAwake(durationMs: Long) {
        connectionWakeLock.acquire(durationMs)
    }

    private fun checkConnection() {
        val agent = meshAgent ?: return
        if (agent.state == 3) {
            stayAwake(KEEP_ALIVE_AWAKE_MS)
            connectionAlarm.schedule(KEEP_ALIVE_MS)
            agent.sendKeepAlive()
        } else {
            // Still not signed in. Give up on this try and start a new one.
            connectionFailure = "Couldn’t reach the MeshCentral server."
            stayAwake(KEEP_ALIVE_AWAKE_MS)
            agent.abandonConnection()
        }
    }

    // MARK: - Trying Again After a Lost Connection
    // Wait longer after each failure so we don't drain the battery.
    private fun startRetryTimer() {
        val retry = Runnable {
            g_retryTimer = null
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
            stayAwake(CONNECT_AWAKE_MS)
            if (meshAgent == null && shouldAutoStart()) toggleAgentConnection(false)
            AgentConnectionService.sync(appContext)
        }
        g_retryTimer = retry
        retryAlarm.schedule(retryDelayMs)
    }

    internal fun stopRetryTimer() {
        retryAlarm.cancel()
        g_retryTimer = null
    }

    // The network is back, so try now instead of waiting.
    internal fun retryConnectionNow() {
        val retry = g_retryTimer ?: return
        if (g_userDisconnect || !g_autoConnect || meshAgent != null) return
        retryAlarm.cancel()
        retryDelayMs = INITIAL_RETRY_DELAY_MS
        retry.run()
    }

    // MARK: - When an Operator Wakes the Device
    internal fun wakeUp() {
        if (meshAgent != null) {
            if (meshAgent?.state == 3) checkConnection()
            return
        }
        // The user disconnected or connects by hand, so ask first.
        if (!shouldAutoStart()) {
            AgentNotifications.showWakeRequest(appContext)
            return
        }
        stayAwake(CONNECT_AWAKE_MS)
        if (g_retryTimer != null) retryConnectionNow() else toggleAgentConnection(false)
        AgentConnectionService.sync(appContext)
    }

    // The user tapped the notification, so connect even if they disconnected before.
    internal fun acceptWakeRequest() {
        if (meshAgent != null || serverLink == null) return
        if (g_retryTimer != null) retryConnectionNow() else toggleAgentConnection(true)
    }

    fun refreshInfo() {
        runOnMain {
            mainFragment?.refreshInfo()
            activity?.invalidateOptionsMenu()
            AgentConnectionService.instance?.updateNotifications()
        }
    }

    // MARK: - Session Approval
    private val consentRequests = ConsentRequests<MeshTunnel>()
    private val consentTimeouts = HashMap<String, Runnable>()
    private var displayedConsentId: String? = null
    internal val consentPending get() = consentRequests.first() != null

    internal fun requestConsent(tunnel: MeshTunnel) {
        runOnMain {
            if (!tunnel.isConsentPending || consentRequests.contains(tunnel.requestId)) return@runOnMain
            consentRequests.add(tunnel.requestId, tunnel)
            RemoteTouchService.instance?.resetInput()
            val timeout = Runnable {
                if (tunnel.acceptsOnTimeout()) respondToConsent(tunnel.requestId, true, allowInput = true)
                else respondToConsent(tunnel.requestId, false,
                    reason = if (tunnel.usage == 2) "Screen sharing request expired" else "File request expired")
            }
            consentTimeouts[tunnel.requestId] = timeout
            mainHandler.postDelayed(timeout, tunnel.consentTimeoutMs)
            showPendingConsent()
        }
    }

    internal fun respondToConsent(
        id: String, approved: Boolean, allowInput: Boolean = false, startCapture: Boolean = true, reason: String? = null
    ) {
        runOnMain {
            val tunnel = removeConsentRequest(id) ?: return@runOnMain
            if (approved) {
                tunnel.approveConsent(allowInput, startCapture)
            } else {
                tunnel.denyConsent(reason ?: if (tunnel.usage == 2) "Screen sharing declined" else "File access declined")
            }
            showPendingConsent()
            refreshInfo()
        }
    }

    private fun removeConsentRequest(id: String): MeshTunnel? {
        val tunnel = consentRequests.remove(id) ?: return null
        consentTimeouts.remove(id)?.let { mainHandler.removeCallbacks(it) }
        if (displayedConsentId == id) {
            displayedConsentId = null
            AgentNotifications.cancelConsent(appContext)
            activity?.dismissConsentPrompt(id)
        }
        return tunnel
    }

    private fun showPendingConsent(force: Boolean = false) {
        val tunnel = consentRequests.first() ?: return
        if (!force && displayedConsentId == tunnel.requestId) return
        displayedConsentId = tunnel.requestId
        val screen = resumedActivity()
        if (screen != null) {
            AgentNotifications.cancelConsent(appContext)
            screen.showConsent(tunnel)
        } else {
            // Android's screen capture prompt needs the app open. Only show Allow on the notification when
            // the session can start without that prompt.
            val canApprove = tunnel.usage != 2 || isDesktopRunning || screenshotsAvailable
            AgentNotifications.showConsent(appContext, tunnel, canApprove)
        }
    }

    // MARK: - Screen Sharing
    internal var pendingProjectionTunnel: MeshTunnel? = null // Waiting for Android's screen capture prompt.
    internal var startingProjectionTunnel: MeshTunnel? = null // Approved, but the service hasn't started yet.
    private var captureWaits = 0
    private val captureWait = Runnable { startDesktop() }

    private val screenshotCapture get() = RemoteTouchService.instance?.capture
    private val screenshotsAvailable
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && RemoteTouchService.instance != null
    val isDesktopRunning: Boolean get() = g_ScreenCaptureService != null || screenshotCapture?.active == true
    private val isDesktopUsable: Boolean
        get() = g_ScreenCaptureService?.isStopping == false || screenshotCapture?.active == true

    internal fun desktopProvider(): RemoteDesktopProvider? =
        g_ScreenCaptureService ?: screenshotCapture?.takeIf { it.active }

    internal fun authorizedDesktopTunnels(): List<MeshTunnel> =
        meshAgent?.tunnels?.filter { it.isDesktopAuthorized }.orEmpty()

    // The session is approved, so start sharing or join what is already running.
    internal fun desktopAuthorized(tunnel: MeshTunnel) {
        runOnMain {
            if (!tunnel.isDesktopAuthorized) return@runOnMain
            tunnel.applyDesktopSettings()
            if (isDesktopUsable) attachDesktop(tunnel) else startDesktop()
        }
    }

    private fun attachDesktop(tunnel: MeshTunnel) {
        keepScreenAwake()
        tunnel.sendConsoleMessage(null)
        tunnel.updateDesktopDisplaySize()
        desktopProvider()?.requestFullFrame()
        if (tunnel.inputApproved) {
            remoteInputBlockedReason(tunnel)?.let { tunnel.sendConsoleMessage(it, timeoutSeconds = NOTICE_TIMEOUT_SECONDS) }
        }
    }

    internal fun desktopStarted() {
        runOnMain {
            AgentNotifications.cancelSetupNeeded(appContext)
            val viewers = authorizedDesktopTunnels()
            if (viewers.isEmpty()) stopProjection() else viewers.forEach(::attachDesktop)
            refreshInfo()
        }
    }

    // Use the accessibility service if it's on, because it needs nobody at the device. Otherwise use
    // Android's screen capture, which someone has to accept with the app open.
    fun startDesktop() {
        runOnMain {
            mainHandler.removeCallbacks(captureWait)
            val tunnel = authorizedDesktopTunnels().firstOrNull()
            if (tunnel == null || !allowScreenSessions || meshAgent?.state != 3 || isDesktopRunning ||
                pendingProjectionTunnel != null || startingProjectionTunnel != null) return@runOnMain
            keepScreenAwake()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val capture = screenshotCapture
                if (capture != null) {
                    captureWaits = 0
                    capture.start()
                    return@runOnMain
                }
                // After an update or restart, Android can take a few seconds to start the service again.
                if (RemoteTouchService.isEnabled(appContext) && captureWaits < MAX_CAPTURE_WAITS) {
                    captureWaits++
                    mainHandler.postDelayed(captureWait, 500)
                    return@runOnMain
                }
            }
            captureWaits = 0
            val screen = resumedActivity()
            if (screen != null) {
                screen.startProjection(tunnel)
                return@runOnMain
            }
            tunnel.sendConsoleMessage(appContext.getString(R.string.unattended_viewer_needs_setup))
            AgentNotifications.showSetupNeeded(appContext)
        }
    }

    // Used by the Share Screen button and the kvmstart command.
    fun shareScreen() {
        runOnMain { if (consentPending) showPendingConsent(force = true) else startDesktop() }
    }

    // MARK: - Stopping Screen Sharing
    fun stopProjection() {
        runOnMain {
            mainHandler.removeCallbacks(captureWait)
            captureWaits = 0
            resetRemoteInput()
            releaseScreenAwake()
            screenshotCapture?.stop()
            if (g_ScreenCaptureService != null) appContext.startService(ScreenCaptureService.getStopIntent(appContext))
        }
    }

    // Close the viewers too, or they would sit waiting for a picture.
    fun stopSharingByUser() {
        runOnMain {
            meshAgent?.tunnels?.filter { it.usage == 2 && it.state == 2 }?.forEach { it.Stop() }
            stopProjection()
            refreshInfo()
        }
    }

    internal fun tunnelRemoved(owner: MeshAgent, tunnel: MeshTunnel) {
        runOnMain {
            removeConsentRequest(tunnel.requestId)
            if (tunnel.usage == 2) {
                activity?.desktopTunnelRemoved(tunnel)
                if (tunnel.inputApproved) resetRemoteInput()
                if (owner.tunnels.none { it.isDesktopAuthorized }) {
                    AgentNotifications.cancelSetupNeeded(appContext)
                    mainHandler.removeCallbacks(captureWait)
                    captureWaits = 0
                    releaseScreenAwake()
                    screenshotCapture?.stop()
                    g_ScreenCaptureService?.stopAfterLastViewer(owner)
                }
            }
            showPendingConsent()
            refreshInfo()
        }
    }

    // MARK: - Sending Frames to Viewers
    // How much data the slowest viewer still has to receive.
    internal fun desktopBacklog(): Long =
        authorizedDesktopTunnels().maxOfOrNull { it._webSocket?.queueSize() ?: 0L } ?: 0L

    internal fun sendDesktopData(data: ByteString) {
        for (tunnel in authorizedDesktopTunnels()) tunnel._webSocket?.send(data)
    }

    internal fun updateDesktopSize() = authorizedDesktopTunnels().forEach { it.updateDesktopDisplaySize() }

    // Show a message over the picture for every viewer.
    internal fun sendDesktopNotice(message: String, seconds: Int = NOTICE_TIMEOUT_SECONDS) {
        for (tunnel in authorizedDesktopTunnels()) tunnel.sendConsoleMessage(message, timeoutSeconds = seconds)
    }

    // MARK: - Remote Input
    internal fun remoteInputBlockedReason(tunnel: MeshTunnel): String? = when {
        !allowRemoteControl -> "View only: Allow remote touch is off in Mesh Agent settings."
        !tunnel.canRequestRemoteTouch() -> "View only: MeshCentral did not grant full remote-control rights for this session."
        RemoteTouchService.instance == null -> "View only: Android's Mesh Agent remote touch accessibility service is not connected."
        else -> null
    }

    // Tell operators who had control why it stopped.
    internal fun touchWithdrawn() {
        for (tunnel in authorizedDesktopTunnels()) {
            if (!tunnel.inputApproved || !tunnel.canRequestRemoteTouch()) continue
            remoteInputBlockedReason(tunnel)?.let { tunnel.sendConsoleMessage(it, timeoutSeconds = NOTICE_TIMEOUT_SECONDS) }
        }
    }

    // This message stays up because the picture is frozen until the service is back.
    internal fun pictureStopped() {
        for (tunnel in authorizedDesktopTunnels()) {
            tunnel.sendConsoleMessage("Screen sharing paused: Mesh Agent's accessibility service was turned off on the device.")
        }
    }

    // Block input while a request is on screen, so operators can't approve themselves.
    private fun canUseRemoteInput(tunnel: MeshTunnel): Boolean =
        !consentPending && activity?.isPromptShowing != true && tunnel.inputApproved && tunnel.isDesktopAuthorized &&
            allowRemoteControl && allowScreenSessions && isDesktopUsable &&
            meshAgent?.tunnels?.contains(tunnel) == true && tunnel.canRequestRemoteTouch()

    internal fun canContinueRemoteNavigation(): Boolean = authorizedDesktopTunnels().any(::canUseRemoteInput)

    private fun withRemoteInput(tunnel: MeshTunnel, action: (RemoteTouchService) -> Unit) {
        runOnMain {
            if (!canUseRemoteInput(tunnel)) return@runOnMain
            keepScreenAwake()
            RemoteTouchService.instance?.let(action)
        }
    }

    internal fun receiveRemoteKey(tunnel: MeshTunnel, key: Int, down: Boolean) =
        withRemoteInput(tunnel) { it.handleKey(key, down) }

    internal fun receiveRemoteText(tunnel: MeshTunnel, text: String) {
        if (text.length <= 4096) withRemoteInput(tunnel) { it.handleText(text) }
    }

    internal fun receiveRemotePointer(tunnel: MeshTunnel, flags: Int, x: Int, y: Int, wheelDelta: Int) =
        withRemoteInput(tunnel) { service ->
            val screen = desktopProvider() ?: return@withRemoteInput
            val scale = g_desktop_scalingLevel
            if (scale <= 0 || screen.width <= 0 || screen.height <= 0) return@withRemoteInput
            // A drag can end outside the picture, so keep it on the screen.
            val target = Point((x * 1024 / scale).coerceIn(0, screen.width - 1),
                (y * 1024 / scale).coerceIn(0, screen.height - 1))
            service.handlePointer(flags, target, wheelDelta)
        }

    private fun resetRemoteInput() {
        activity?.dismissClipboardPrompt()
        RemoteTouchService.instance?.resetInput()
    }

    // MARK: - Keeping the Screen On
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var screenAwakeSince = 0L

    // A sleeping screen is black and ignores touches. Wake it for the session and for a minute after
    // each remote action, then let it sleep as usual.
    @Suppress("DEPRECATION")
    private fun keepScreenAwake() {
        val now = SystemClock.uptimeMillis()
        if (screenAwakeSince != 0L && now - screenAwakeSince < SCREEN_AWAKE_REFRESH_MS) return
        screenAwakeSince = now
        try {
            val lock = screenWakeLock ?: (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "MeshAgent:remoteSession"
            ).also {
                it.setReferenceCounted(false)
                screenWakeLock = it
            }
            // Holding the lock already would not turn the screen back on, so release it first.
            if (lock.isHeld) lock.release()
            lock.acquire(SCREEN_AWAKE_MS)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to keep the screen on", error)
        }
    }

    private fun releaseScreenAwake() {
        screenAwakeSince = 0L
        runCatching { screenWakeLock?.takeIf { it.isHeld }?.release() }
    }

    // MARK: - Clipboard
    internal fun handleClipboard(agent: MeshAgent, request: JSONObject) {
        runOnMain {
            val requester = request.optString("userid")
            val tunnel = authorizedDesktopTunnels().firstOrNull {
                canUseRemoteInput(it) && (requester.isEmpty() || it.userid == requester)
            }
            val get = request.optString("type") == "getclip"
            val text = if (request.isNull("data")) null else request.optString("data")
            if (meshAgent !== agent || tunnel == null || (!get && (text == null || text.length > 65536))) {
                agent.clipboardReply(request, null, false)
            } else if (!tunnel.autoApproved) {
                val screen = resumedActivity()
                if (screen != null) screen.reviewClipboardRequest(agent, tunnel, request)
                else agent.clipboardReply(request, null, false)
            } else if (get) {
                val clip = readClipboard()
                // Tag 3 is an automatic check, so stay quiet. Tell a person who pressed the button why it failed.
                if (clip == null && request.optInt("tag") != 3) {
                    tunnel.sendConsoleMessage("Android only shares the clipboard while Mesh Agent is open on the device.",
                        timeoutSeconds = NOTICE_TIMEOUT_SECONDS)
                }
                agent.clipboardReply(request, clip, clip != null)
            } else {
                agent.clipboardReply(request, null, writeClipboard(text.orEmpty()))
            }
        }
    }

    private val clipboard get() = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    internal fun readClipboard(): String? = runCatching {
        clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(appContext)?.toString()
    }.getOrNull()

    internal fun writeClipboard(text: String): Boolean = runCatching {
        clipboard.setPrimaryClip(ClipData.newPlainText("Mesh Agent", text))
    }.isSuccess

    // MARK: - Actions Requested by the Server
    fun showAlertMessage(title: String, msg: String) {
        runOnMain {
            val screen = resumedActivity()
            if (screen != null) screen.showAlertMessage(title, msg)
            else AgentNotifications.showMessage(appContext, title, msg, null)
        }
    }

    fun showToastMessage(msg: String) {
        runOnMain {
            Toast.makeText(appContext, msg, Toast.LENGTH_LONG).apply {
                setGravity(Gravity.CENTER, 0, 300)
                show()
            }
        }
    }

    fun openUrl(url: String): Boolean {
        activity?.let { return it.openUrl(url) }
        return startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    // Open a chat or page sent by the server. Returns true if it opened right away.
    fun openServerLink(url: String, sender: String): Boolean {
        // Android blocks new screens from the background unless the accessibility service is running.
        val service = RemoteTouchService.instance
        val inUse = service != null && !service.isLocked &&
            appContext.getSystemService(PowerManager::class.java).isInteractive
        if ((resumedActivity() != null || inUse) && startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))) return true
        AgentNotifications.showLink(appContext, url, sender)
        return false
    }

    fun startActivity(intent: Intent): Boolean = runCatching {
        activity?.startActivity(intent) ?: appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { Log.w(TAG, "Unable to open the requested screen: ${it.javaClass.simpleName}") }.isSuccess

    fun returnToMainScreen() { activity?.returnToMainScreen() }

    // Android's delete prompt needs the app open.
    fun launchIntentSender(sender: IntentSender, requestCode: Int): Boolean {
        val screen = activity ?: return false
        return runCatching { screen.startIntentSenderForResult(sender, requestCode, null, 0, 0, 0, null) }.isSuccess
    }
}

// MARK: - Pairing Link Check
internal fun isMeshServerLinkValid(value: String): Boolean {
    val parts = value.split(',')
    return value.startsWith("mc://") && parts.size >= 3 && parts[0].length >= 8 && parts[0].contains('.') &&
        parts[1].length >= 3 && parts[2].length >= 3
}
