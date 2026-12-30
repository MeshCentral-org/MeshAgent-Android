package com.meshcentral.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.security.PrivateKey
import java.security.cert.X509Certificate


// To build the app for one server, put its pairing link here. Users can't change it after that.
// If the link has a $ in it, write \$ instead.
val hardCodedServerLink : String? = null
// Example: "mc://mesh.example.com,SERVER_HASH,DEVICE_GROUP_ID"

// MARK: - Open Screens
var g_mainActivity : MainActivity? = null
var mainFragment : MainFragment? = null
var scannerFragment : ScannerFragment? = null
var webFragment : WebViewFragment? = null
var authFragment : AuthFragment? = null
var settingsFragment: SettingsFragment? = null
var visibleScreen : Int = 1

// MARK: - Server Connection State
var serverLink : String? = null
var meshAgent : MeshAgent? = null
var agentCertificate : X509Certificate? = null
var agentCertificateKey : PrivateKey? = null
var pageUrl : String? = null
var cameraPresent : Boolean = false
var pendingActivities : ArrayList<PendingActivityData> = ArrayList<PendingActivityData>()
var pushMessagingToken : String? = null
var g_autoConnect : Boolean = true
var g_autoConsent : Boolean = false
var g_userDisconnect : Boolean = false // The user tapped Disconnect.
var g_retryTimer: Runnable? = null

// MARK: - Screen Sharing State
@Volatile var g_ScreenCaptureService : ScreenCaptureService? = null
var g_desktop_imageType : Int = 1
var g_desktop_compressionLevel : Int = 40
var g_desktop_scalingLevel : Int = 1024
var g_desktop_frameRateLimiter : Int = 100

// MARK: - Two-Factor Sign-In
var g_auth_url : Uri? = null

class MainActivity : AppCompatActivity() {
    var alert : AlertDialog? = null
    lateinit var notificationManager: NotificationManager

    // MARK: - Managed Settings
    // These live in AgentController so they also work while the app is closed.
    internal val managedConfiguration get() = AgentController.managedConfiguration
    internal val canChangeServer get() = AgentController.canChangeServer
    internal val allowScreenSessions get() = AgentController.allowScreenSessions
    internal val allowFileSessions get() = AgentController.allowFileSessions
    internal val allowRemoteControl get() = AgentController.allowRemoteControl
    internal val effectiveDeviceName get() = AgentController.effectiveDeviceName
    internal val connectionFailure get() = AgentController.connectionFailure

    // MARK: - Device Name
    internal fun saveDeviceName(input: String): Boolean {
        if (!AgentController.saveDeviceName(input)) return false
        settingsFragment?.refreshManagedPreferences()
        return true
    }

    private var launchGuideShown = false
    private var screenSharingGuide: Dialog? = null

    // MARK: - Screen Sharing Help
    internal fun showScreenSharingGuide() {
        if (screenSharingGuide?.isShowing == true) return
        screenSharingGuide = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(R.layout.screen_sharing_guide)
            findViewById<View>(R.id.guideDoneButton).setOnClickListener { dismiss() }
            window?.setBackgroundDrawableResource(R.drawable.home_dialog)
            show()
            // Leave a margin on phones, and don't let the text get too wide on tablets.
            val metrics = resources.displayMetrics
            window?.setLayout(minOf(metrics.widthPixels - (40 * metrics.density).toInt(), (440 * metrics.density).toInt()),
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    // MARK: - Activity Startup
    override fun onResume() {
        super.onResume()
        settingsChanged()
        if (!launchGuideShown && allowScreenSessions && visibleScreen == 1 &&
            managedConfiguration.boolean("ShowScreenSharingGuideOnLaunch") == true &&
            meshAgent?.tunnels?.isNotEmpty() != true && g_auth_url == null) {
            launchGuideShown = true
            showScreenSharingGuide()
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        window.decorView.post {
            if (requestFirstRunPermissions() || permissionRequestInProgress) return@post
            AgentController.activityResumed()
            showTouchServiceOff()
        }
    }

    override fun onPause() {
        super.onPause()
        // Android's screen capture prompt also pauses the app, but the user is already being asked.
        if (AgentController.pendingProjectionTunnel == null) AgentController.activityPaused()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIntentUrl(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AgentController.attachActivity(this)

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= 35) {
            ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.activityRoot)) { view, insets ->
                val safeArea = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
                insets
            }
        }
        setSupportActionBar(findViewById(R.id.toolbar))
        configureHomeAppBar()

        // Set up notifications.
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        openIntentUrl(intent)

        // Load the settings.
        settingsChanged()
        if (g_autoConnect && !g_userDisconnect && (meshAgent == null)) {
            toggleAgentConnection(false)
        }
    }

    // MARK: - Links from Notifications
    private fun openIntentUrl(intent: Intent) {
        if (intent.getStringExtra("wake") == "1") {
            intent.removeExtra("wake")
            val repeated = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            if (!repeated && isPairedServer(serverLink, intent.getStringExtra("shash"))) AgentController.acceptWakeRequest()
            return
        }
        val url = intent.getStringExtra("url") ?: return
        intent.removeExtra("url")
        if (url.lowercase().startsWith("2fa://")) {
            // Ignore it if the app isn't paired.
            if (serverLink == null) return
            // The app was opened from a sign-in request.
            g_auth_url = Uri.parse(url)
            // Connect if needed. The home screen opens the request once connected.
            if (meshAgent == null) toggleAgentConnection(false) else mainFragment?.refreshInfo()
        } else if (url.lowercase().startsWith("http://") || url.lowercase().startsWith("https://")) {
            // Open a web page.
            AgentController.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    @Suppress("DEPRECATION")

    // MARK: - Home Toolbar
    private fun configureHomeAppBar() {
        val host = supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
            as? androidx.navigation.fragment.NavHostFragment ?: return
        val nightMask = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val lightHome = nightMask != android.content.res.Configuration.UI_MODE_NIGHT_YES
        // The theme sets the bar colors. Here we only switch the icons for light or dark mode.
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = lightHome
        bars.isAppearanceLightNavigationBars = lightHome
        val home = host.navController.graph.startDestinationId
        host.navController.addOnDestinationChangedListener { _, destination, _ ->
            val usesOwnHeader = when (destination.id) {
                home, R.id.settingsFragment, R.id.SecondFragment, R.id.aboutFragment,
                R.id.aboutWebsiteFragment, R.id.authFragment -> true
                else -> false
            }
            findViewById<View>(R.id.toolbar).visibility = if (usesOwnHeader) View.GONE else View.VISIBLE
            invalidateOptionsMenu()
        }
    }

    // MARK: - App Menu
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // Add the menu items to the top bar.
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        var item1 = menu.findItem(R.id.action_setup_server);
        item1.isVisible = (visibleScreen == 1) && canChangeServer;
        item1.isEnabled = cameraPresent;
        menu.findItem(R.id.action_clear_server).isVisible = false
        var item3 = menu.findItem(R.id.action_close);
        item3.isVisible = (visibleScreen != 1);
        var item4 = menu.findItem(R.id.action_sharescreen);
        item4.isVisible = false
        var item5 = menu.findItem(R.id.action_stopscreensharing);
        item5.isVisible = AgentController.isDesktopRunning
        var item6 = menu.findItem(R.id.action_manual_setup_server);
        item6.isVisible = (visibleScreen == 1) && (serverLink == null) && canChangeServer
        var item7 = menu.findItem(R.id.action_testAuth);
        item7.isVisible = false
        var item8 = menu.findItem(R.id.action_settings);
        item8.isVisible = (visibleScreen == 1);
        var item9 = menu.findItem(R.id.action_enablepushauthentication);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            item9.isVisible = (notificationManager.areNotificationsEnabled() == false)
        } else {
            item9.isVisible = false
        }
        return true
    }

    // MARK: - Menu Taps
    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // Handle taps on the menu and the top bar.

        if ((item.itemId == R.id.action_setup_server) && canChangeServer) {
            // Open the QR scanner if there is a camera.
            if ((mainFragment != null) && cameraPresent) mainFragment?.moveToScanner()
        }

        if ((item.itemId == R.id.action_clear_server) && canChangeServer) {
            // Remove the server.
            confirmServerClear()
        }

        if (item.itemId == R.id.action_close) {
            // Go back to the home screen.
            returnToMainScreen()
        }

        if (item.itemId == R.id.action_sharescreen) {
            // Start screen sharing.
            startProjection()
        }

        if (item.itemId == R.id.action_stopscreensharing) {
            // Stop screen sharing.
            stopProjection()
        }

        if ((item.itemId == R.id.action_manual_setup_server) && canChangeServer) {
            // Enter the pairing link by hand.
            promptForServerLink()
        }

        if (item.itemId == R.id.action_testAuth) {
            // Open the sign-in approval screen.
            if (mainFragment != null) mainFragment?.moveToAuthPage()
        }

        if (item.itemId == R.id.action_settings) {
            // Open Settings.
            if (mainFragment != null) mainFragment?.moveToSettingsPage()
        }

        if (item.itemId == R.id.action_enablepushauthentication) {
            // Open Android's notification settings for this app.
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            startActivity(intent)
        }

        return when(item.itemId) {
            R.id.action_setup_server -> true
            else -> super.onOptionsItemSelected(item)
        }
    }

    // MARK: - Activity Cleanup
    override fun onDestroy() {
        clipboardPrompt?.dismiss()
        consentPrompt?.dismiss()
        screenSharingGuide?.dismiss()
        remoteTouchSetupDialog?.dismiss()
        remoteTouchConsentDialog?.dismiss()
        AgentController.detachActivity(this)
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        super.onDestroy()
    }

    // MARK: - Results From Android's Prompts
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        println("onActivityResult, requestCode: $requestCode, resultCode: $resultCode")
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQUEST_CODE) {
            val tunnel = AgentController.pendingProjectionTunnel
            AgentController.pendingProjectionTunnel = null
            if (tunnel == null || meshAgent?.tunnels?.contains(tunnel) != true) return
            if (resultCode != RESULT_OK || data == null || !allowScreenSessions) {
                if (tunnel.isConsentPending) AgentController.respondToConsent(tunnel.requestId, false)
                else tunnel.declineShare("denied")
                return
            }

            // Set this first, so approving the session doesn't start another capture.
            AgentController.startingProjectionTunnel = tunnel
            if (tunnel.isConsentPending) AgentController.respondToConsent(tunnel.requestId, true, startCapture = false)
            try {
                ContextCompat.startForegroundService(this, ScreenCaptureService.getStartIntent(this, resultCode, data))
            } catch (error: IllegalStateException) {
                AgentController.startingProjectionTunnel = null
                tunnel.declineShare("Unable to start screen sharing")
                return
            }
            if (!tunnel.inputApproved) requestRemoteTouchConsent(tunnel)
            return
        }

        var pad : PendingActivityData? = null
        for (b in pendingActivities) { if (b.id == requestCode) { pad = b } }

        if (pad != null) {
            if (resultCode == Activity.RESULT_OK) {
                println("File deletion approved")
                pad.tunnel.deleteFileEx(pad)
            } else {
                println("File deletion denied")
                pad.tunnel.deleteFileEx(pad)
            }
            pendingActivities.remove(pad)
        }
    }

    // MARK: - Saving a Server Link
    fun setMeshServerLink(x: String?) {
        AgentController.setMeshServerLink(x)
    }

    // MARK: - In-App Navigation
    fun openUrl(xpageUrl: String) : Boolean {
        if (visibleScreen == 2) return false
        pageUrl = xpageUrl;
        if (visibleScreen == 1) {
            if (mainFragment != null) mainFragment?.moveToWebPage(xpageUrl)
        } else {
            this.runOnUiThread {
                if (webFragment != null) webFragment?.navigate(xpageUrl)
            }
        }
        return true
    }

    fun returnToMainScreen() {
        this.runOnUiThread {
            if (visibleScreen == 2) {
                if (scannerFragment != null) scannerFragment?.exit()
            } else if (visibleScreen == 3) {
                if (webFragment != null) webFragment?.exit()
            } else if (visibleScreen == 4) {
                if (authFragment != null) authFragment?.exit()
            } else if (visibleScreen == 5) {
                if (settingsFragment != null) settingsFragment?.exit()
            }
        }
    }

    // MARK: - Connection Status
    fun refreshInfo() {
        AgentController.refreshInfo()
    }

    // MARK: - Removing a Server
    fun confirmServerClear() {
        if (!canChangeServer) return
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        val builder = AlertDialog.Builder(this)
        builder.setTitle("MeshCentral Server")
        builder.setMessage(getString(R.string.clear_server_setup))
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            this.setMeshServerLink(null)
        }
        builder.setNeutralButton(android.R.string.cancel) { _, _ -> }
        alert = builder.show()
    }

    fun showAlertMessage(title: String, msg: String) {
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        this.runOnUiThread {
            val builder = AlertDialog.Builder(this)
            builder.setTitle(title)
            builder.setMessage(msg)
            builder.setPositiveButton(android.R.string.ok) { _, _ -> run {} }
            alert = builder.show()
        }
    }

    fun getServerHost() : String? = AgentController.getServerHost()

    fun isAgentDisconnected() : Boolean {
        return (meshAgent == null)
    }

    // MARK: - Android Permissions
    private var permissionRequestInProgress = false

    private fun requestFirstRunPermissions(): Boolean {
        val preferences = getSharedPreferences("meshagent", MODE_PRIVATE)
        if (preferences.getBoolean("firstRunPermissionsRequested", false)) return false
        if (permissionRequestInProgress) return true
        preferences.edit().putBoolean("firstRunPermissionsRequested", true).apply()
        return requestAllPermissions(includeCamera = cameraPresent)
    }

    private fun requestAllPermissions(includeCamera: Boolean = false): Boolean {
        if (permissionRequestInProgress) return true
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (includeCamera) permissions.add(Manifest.permission.CAMERA)
        if (allowFileSessions) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.addAll(listOf(Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    permissions.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
            } else {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return false
        permissionRequestInProgress = true
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_ALL_PERMISSIONS)
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_ALL_PERMISSIONS) permissionRequestInProgress = false
    }

    // MARK: - Connecting and Disconnecting
    fun toggleAgentConnection(userInitiated: Boolean) {
        if (userInitiated && meshAgent == null && g_retryTimer == null && serverLink != null) requestAllPermissions()
        AgentController.toggleAgentConnection(userInitiated)
    }

    // MARK: - Manual Pairing
    fun isMshStringValid(x: String): Boolean = isMeshServerLinkValid(x)

    // Ask for the pairing link.
    fun promptForServerLink(onPaired: () -> Unit = {}) {
        if (!canChangeServer) return
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setTitle(getString(R.string.server_pairing_link))

        // The text box.
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        builder.setView(input)

        // The buttons.
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            val link = input.text.toString().trim()
            if (isMshStringValid(link)) {
                if (canChangeServer) {
                    setMeshServerLink(link)
                    onPaired()
                }
            } else {
                indicateInvalidLink()
            }
        }
        builder.setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // Tell the user the link isn't valid.
    fun indicateInvalidLink() {
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setTitle(getString(R.string.invalid_server_pairing_link))

        // The button.
        builder.setPositiveButton(android.R.string.ok) { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // MARK: - Screen Sharing Requests
    private var projectionAllowsRemoteTouch = false

    fun startProjection(requestedTunnel: MeshTunnel? = null) {
        if (requestedTunnel == null) AgentController.shareScreen() else startProjection(requestedTunnel, viewOnly = false)
    }

    private fun startProjection(tunnel: MeshTunnel, viewOnly: Boolean) {
        runOnUiThread {
            if (!allowScreenSessions || AgentController.pendingProjectionTunnel != null ||
                AgentController.startingProjectionTunnel != null || AgentController.isDesktopRunning ||
                meshAgent?.state != 3) return@runOnUiThread
            if (tunnel.usage != 2 || tunnel.state != 2 || meshAgent?.tunnels?.contains(tunnel) != true) return@runOnUiThread

            screenSharingGuide?.dismiss()
            if (!viewOnly && remoteTouchSetupTunnel != null && remoteTouchSetupDialog?.isShowing == true) {
                return@runOnUiThread
            }
            projectionAllowsRemoteTouch = !viewOnly && allowRemoteControl && tunnel.canRequestRemoteTouch()
            if (projectionAllowsRemoteTouch && !RemoteTouchService.isEnabled(this)) {
                showRemoteTouchSetupBeforeShare(tunnel)
                return@runOnUiThread
            }

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // Capture the whole screen, so touches land in the right place.
            val consent = if (Build.VERSION.SDK_INT >= 34 && projectionAllowsRemoteTouch) {
                manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            AgentController.pendingProjectionTunnel = tunnel
            try {
                startActivityForResult(consent, REQUEST_CODE)
            } catch (error: android.content.ActivityNotFoundException) {
                AgentController.pendingProjectionTunnel = null
                tunnel.declineShare("Screen capture consent is unavailable")
            }
        }
    }

    internal fun desktopTunnelRemoved(tunnel: MeshTunnel) {
        if (remoteTouchSetupTunnel === tunnel) remoteTouchSetupDialog?.dismiss()
        if (remoteTouchConsentTunnel === tunnel) remoteTouchConsentDialog?.dismiss()
    }

    // MARK: - Session Requests
    private var consentPrompt: AlertDialog? = null
    private var consentPromptId: String? = null
    internal val isPromptShowing get() = consentPrompt != null || clipboardPrompt != null

    internal fun dismissConsentPrompt(id: String) {
        if (consentPromptId != id) return
        consentPromptId = null
        consentPrompt?.dismiss()
        consentPrompt = null
    }

    // Android asks when a new share starts. We only ask here for files, or when someone joins a share
    // that is already running.
    internal fun showConsent(tunnel: MeshTunnel) {
        if (tunnel.usage == 2 && !AgentController.isDesktopRunning) {
            startProjection(tunnel, viewOnly = false)
            return
        }
        if (consentPromptId == tunnel.requestId || isFinishing || isDestroyed) return
        consentPrompt?.dismiss()
        consentPromptId = tunnel.requestId
        RemoteTouchService.instance?.resetInput()
        consentPrompt = AlertDialog.Builder(this)
            .setTitle(if (tunnel.usage == 2) R.string.screen_share_request_title else R.string.file_request_title)
            .setMessage(tunnel.consentMessage(this))
            .setPositiveButton(R.string.allow_files_once) { _, _ ->
                AgentController.respondToConsent(tunnel.requestId, true, allowInput = true)
            }
            .setNegativeButton(R.string.decline_share_request) { _, _ -> AgentController.respondToConsent(tunnel.requestId, false) }
            .setOnCancelListener { AgentController.respondToConsent(tunnel.requestId, false) }
            .show()
        // Wait a second before Allow works, so a remote tap can't press it.
        consentPrompt?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { allow ->
            allow.isEnabled = false
            allow.postDelayed({ allow.isEnabled = true }, 1000)
        }
    }

    // MARK: - Unattended Access
    // Explain what this turns on before saving it.
    internal fun confirmUnattendedAccess(onAccepted: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.unattended_access)
            .setMessage(R.string.unattended_disclosure)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.unattended_turn_on) { _, _ ->
                onAccepted()
                showUnattendedSetup()
            }
            .show()
    }

    internal fun showUnattendedSetup() {
        val missing = AgentController.missingUnattendedSetup()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.unattended_setup)
        if (missing.isEmpty()) {
            dialog.setMessage(R.string.unattended_setup_ready).setPositiveButton("Done", null).show()
            return
        }
        dialog.setMessage(getString(R.string.unattended_setup_missing, missing.joinToString("\n") { "• " + getString(it) }))
            .setNegativeButton(R.string.remote_touch_setup_later, null)
        when {
            R.string.unattended_missing_accessibility in missing ->
                dialog.setPositiveButton(R.string.open_accessibility_settings) { _, _ -> openAccessibilitySettings() }
            R.string.unattended_missing_battery in missing ->
                dialog.setPositiveButton(R.string.battery_optimization) { _, _ -> openBatterySettings() }
            R.string.unattended_missing_notifications in missing ->
                dialog.setPositiveButton(R.string.unattended_notifications) { _, _ -> openNotificationSettings() }
        }
        dialog.show()
    }

    internal fun openAccessibilitySettings() { AgentController.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

    @SuppressLint("BatteryLife") // The app has to stay reachable for remote support.
    internal fun openBatterySettings() {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (AgentController.isIgnoringBatteryOptimizations() || !AgentController.startActivity(request)) {
            AgentController.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // Samsung has its own list of sleeping apps, separate from Android's battery setting.
    internal fun openSamsungSleepingApps() {
        val neverSleepingApps = Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY")
            .setPackage("com.samsung.android.lool")
            .putExtra("activity_type", 2)
        // Older Samsung phones don't have that screen, so open the app's own settings.
        if (!AgentController.startActivity(neverSleepingApps)) {
            AgentController.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    internal fun openNotificationSettings() {
        AgentController.startActivity(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        })
    }

    // MARK: - Remote Touch
    private var remoteTouchSetupDialog: AlertDialog? = null
    private var remoteTouchSetupTunnel: MeshTunnel? = null
    private var remoteTouchConsentDialog: AlertDialog? = null
    private var remoteTouchConsentTunnel: MeshTunnel? = null

    private fun showRemoteTouchSetupBeforeShare(tunnel: MeshTunnel) {
        remoteTouchSetupDialog?.dismiss()
        remoteTouchSetupTunnel = tunnel
        sendRemoteTouchStatus(tunnel, "Waiting for the device user to set up remote touch or choose view-only sharing…")
        remoteTouchSetupDialog = AlertDialog.Builder(this)
            .setTitle(R.string.remote_touch_setup_title)
            .setMessage(R.string.remote_touch_setup_before_share)
            .setPositiveButton(R.string.open_accessibility_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton(R.string.remote_touch_share_view_only) { _, _ ->
                startProjection(tunnel, viewOnly = true)
            }
            .setNeutralButton(android.R.string.cancel) { _, _ -> tunnel.Stop() }
            .setOnCancelListener { tunnel.Stop() }
            .setOnDismissListener {
                if (remoteTouchSetupTunnel === tunnel) remoteTouchSetupTunnel = null
            }
            .show()
    }

    internal fun showRemoteTouchAccessibilitySetup() {
        if (isFinishing || isDestroyed || remoteTouchSetupDialog?.isShowing == true) return
        remoteTouchSetupDialog = AlertDialog.Builder(this)
            .setTitle(R.string.remote_touch_setup_title)
            .setMessage(R.string.remote_touch_setup_message)
            .setNegativeButton(R.string.remote_touch_setup_later, null)
            .setPositiveButton(R.string.open_accessibility_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .show()
    }

    // Keep asking until the service is on or the user says no, but not during a session or sign-in request.
    private fun showTouchServiceOff() {
        if (isFinishing || isDestroyed || remoteTouchSetupDialog?.isShowing == true || visibleScreen != 1 ||
            g_auth_url != null || meshAgent?.tunnels?.isNotEmpty() == true ||
            !AgentController.touchServiceWasTurnedOff()) return
        remoteTouchSetupDialog = AlertDialog.Builder(this)
            .setTitle(R.string.touch_service_off_title)
            .setMessage(R.string.touch_service_off_message)
            .setNegativeButton(R.string.remote_touch_setup_later) { _, _ ->
                AgentController.rememberTouchService(wasOn = false)
                AgentNotifications.cancelTouchServiceOff(this)
            }
            .setPositiveButton(R.string.open_accessibility_settings) { _, _ -> openAccessibilitySettings() }
            .show()
    }

    private fun requestRemoteTouchConsent(tunnel: MeshTunnel) {
        val blocked = when {
            !projectionAllowsRemoteTouch && allowRemoteControl && tunnel.canRequestRemoteTouch() ->
                "View only: This screen-sharing session was started without remote touch."
            else -> AgentController.remoteInputBlockedReason(tunnel)
        }
        if (blocked != null) {
            sendRemoteTouchStatus(tunnel, blocked)
            return
        }

        sendRemoteTouchStatus(tunnel, "Waiting for the device user to allow remote touch…")
        remoteTouchConsentTunnel = tunnel
        remoteTouchConsentDialog = AlertDialog.Builder(this)
            .setTitle("Allow remote touch?")
            .setMessage(R.string.remote_touch_session_disclosure)
            .setNegativeButton("View only") { _, _ ->
                sendRemoteTouchStatus(tunnel, "View only: The device user declined remote touch.")
            }
            .setOnCancelListener {
                sendRemoteTouchStatus(tunnel, "View only: The device user dismissed the remote touch request.")
            }
            .setPositiveButton("Allow touch") { _, _ ->
                if (tunnel.isDesktopAuthorized && AgentController.remoteInputBlockedReason(tunnel) == null) {
                    tunnel.inputApproved = true
                    sendRemoteTouchStatus(tunnel, "Remote touch allowed for this session.")
                } else {
                    sendRemoteTouchStatus(tunnel, "View only: Remote touch is no longer available for this session.")
                }
            }
            .show()
    }

    private fun sendRemoteTouchStatus(tunnel: MeshTunnel, message: String) {
        android.util.Log.i("MeshAgentTouch", message)
        tunnel.sendConsoleMessage(message)
    }

    // MARK: - Clipboard Requests
    private var clipboardPrompt: AlertDialog? = null

    internal fun reviewClipboardRequest(agent: MeshAgent, tunnel: MeshTunnel, request: JSONObject) {
        val get = request.optString("type") == "getclip"
        if (!hasWindowFocus() || clipboardPrompt != null || request.optInt("tag") == 3) {
            agent.clipboardReply(request, null, false)
            return
        }
        RemoteTouchService.instance?.resetInput()
        clipboardPrompt = AlertDialog.Builder(this)
            .setTitle(R.string.clipboard_request_title)
            .setMessage(if (get) R.string.clipboard_read_request else R.string.clipboard_write_request)
            .setPositiveButton(R.string.allow_files_once) { _, _ ->
                if (meshAgent === agent && tunnel.isDesktopAuthorized && tunnel.canRequestRemoteTouch()) {
                    val text = if (get) AgentController.readClipboard() else null
                    agent.clipboardReply(request, text, get || AgentController.writeClipboard(request.optString("data")))
                } else {
                    agent.clipboardReply(request, null, false)
                }
            }
            .setNegativeButton(R.string.decline_share_request) { _, _ -> agent.clipboardReply(request, null, false) }
            .setOnCancelListener { agent.clipboardReply(request, null, false) }
            .setOnDismissListener { clipboardPrompt = null }
            .show()
        clipboardPrompt?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { button ->
            button.isEnabled = false
            button.postDelayed({ button.isEnabled = true }, 1300)
        }
    }

    internal fun dismissClipboardPrompt() { clipboardPrompt?.dismiss() }

    fun stopProjection() = AgentController.stopSharingByUser()

    // MARK: - Applying Settings Changes
    fun settingsChanged() = AgentController.settingsChanged()

    companion object {
        private const val REQUEST_CODE = 100
        const val REQUEST_ALL_PERMISSIONS = 1
    }
}