package com.meshcentral.agent

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController


// The home screen. Shows the server and what the agent is doing.
class MainFragment : Fragment() {
    var alert : AlertDialog? = null

    // MARK: - Home Screen Setup
    override fun onCreateView(
            inflater: LayoutInflater, container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.main_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        mainFragment = this
        visibleScreen = 1
        activity?.invalidateOptionsMenu()

        refreshInfo()
        view.findViewById<View>(R.id.homeSettingsButton).setOnClickListener { moveToSettingsPage() }
        view.findViewById<View>(R.id.manualSetupButton).setOnClickListener {
            (activity as? MainActivity)?.promptForServerLink()
        }
        view.findViewById<View>(R.id.stopSharingButton).setOnClickListener {
            (activity as? MainActivity)?.stopProjection()
        }

        view.findViewById<View>(R.id.startSharingButton).setOnClickListener {
            (activity as? MainActivity)?.startProjection()
        }

        view.findViewById<Button>(R.id.agentActionButton).setOnClickListener {
            var serverLink = serverLink;
            if (serverLink == null) {
                if ((activity as? MainActivity)?.canChangeServer != true) return@setOnClickListener
                // Pair with a server.
                if (cameraPresent) {
                    findNavController().navigate(R.id.action_FirstFragment_to_SecondFragment)
                } else {
                    g_mainActivity!!.promptForServerLink()
                }
            } else {
                (activity as? MainActivity)?.toggleAgentConnection(true)
            }
        }

        // The app may have been opened with a pairing link.
        if ((activity != null) && ((activity as MainActivity).intent != null) && ((activity as MainActivity).intent.data != null)) {
            var data: Uri? = (activity as MainActivity).intent.data;
            if (data != null && data.isHierarchical()) {
                var uri: String? = (activity as MainActivity).intent.dataString;
                if (uri != null && isMshStringValid(uri) && (activity as? MainActivity)?.canChangeServer == true) {
                    confirmServerSetup(uri)
                }
            }
        }
    }

    // MARK: - Checking the Pairing Link
    fun isMshStringValid(x: String):Boolean {
        return isMeshServerLinkValid(x)
    }

    // MARK: - Opening Other Screens
    fun moveToScanner() {
        println("moveToScanner $visibleScreen")
        openScreen(R.id.action_FirstFragment_to_SecondFragment)
    }

    fun moveToWebPage(pageUrl: String) {
        println("moveToWebPage $visibleScreen")
        openScreen(R.id.action_FirstFragment_to_webViewFragment)
    }

    fun moveToAuthPage() {
        println("moveToAuthPage $visibleScreen")
        openScreen(R.id.action_FirstFragment_to_authFragment)
    }

    fun moveToSettingsPage() {
        println("moveToSettingsPage $visibleScreen")
        openScreen(R.id.action_FirstFragment_to_settingsFragment)
    }

    // A request can arrive while Android is still changing screens.
    private fun openScreen(action: Int) {
        if (visibleScreen != 1) return
        try { findNavController().navigate(action) } catch (ex: Exception) { println("Unable to open the screen: $ex") }
    }

    private fun getStringEx(resId: Int) : String {
        try { return getString(resId); } catch (ex: Exception) {}
        return "";
    }

    // MARK: - Updating the Home Screen
    fun refreshInfo() {
        val root = view ?: return
        val activity = activity as? MainActivity ?: return
        val agent = meshAgent
        val state = agent?.state ?: 0
        val sharing = AgentController.isDesktopRunning
        val sessions = agent?.tunnels?.toList()?.filter { it.state == 2 && it.usage in listOf(2, 5) }.orEmpty()
        val active = sharing || sessions.isNotEmpty()
        val connecting = state == 1 || state == 2 || (state == 0 && g_retryTimer != null)
        fun color(id: Int) = ContextCompat.getColor(activity, id)
        val primary = color(R.color.home_text)
        val blue = color(R.color.home_blue)
        val red = color(R.color.home_red)
        val green = color(R.color.home_green)
        val neutral = color(R.color.home_fill)
        val statusColor = if (state == 3) green else if (connecting) blue else red
        val server = if (activity.managedConfiguration.managesServer) "Managed by organisation" else getServerHost(serverLink)
        root.findViewById<View>(R.id.serverRow).visibility = if (server == null) View.GONE else View.VISIBLE
        root.findViewById<View>(R.id.serverDivider).visibility = if (server == null) View.GONE else View.VISIBLE
        root.findViewById<TextView>(R.id.serverTitle).text = agent?.serverTitle ?: "Server"
        root.findViewById<TextView>(R.id.serverNameTextView).text = server.orEmpty()

        val detail = when {
            serverLink == null && !activity.canChangeServer -> "Managed server configuration needed."
            serverLink == null -> "Pair with a MeshCentral server to connect."
            state != 3 && activity.connectionFailure != null -> activity.connectionFailure.orEmpty()
            state == 2 -> "Verifying the MeshCentral server."
            state == 1 -> "Establishing a server connection."
            connecting -> "Trying to restore the connection."
            state == 3 -> "Waiting for a support request."
            else -> ""
        }
        root.findViewById<TextView>(R.id.agentStatusTextview).apply {
            text = when {
                state == 2 -> "Authenticating…"
                state == 1 -> "Connecting…"
                connecting -> "Reconnecting…"
                state == 3 -> "Connected"
                else -> "Disconnected"
            }
            textSize = if (active) 17f else 26f
            gravity = if (active) android.view.Gravity.START else android.view.Gravity.CENTER
        }
        root.findViewById<TextView>(R.id.connectionDetail).apply {
            text = detail
            visibility = if (active || detail.isEmpty()) View.GONE else View.VISIBLE
        }
        root.findViewById<View>(R.id.connectionDot).background = circle(statusColor)
        root.findViewById<LinearLayout>(R.id.connectionHero).apply {
            orientation = if (active) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (active) android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.CENTER
            val spacing = dp(if (active) 12 else 20)
            val params = layoutParams as ViewGroup.MarginLayoutParams
            if (params.topMargin != spacing) {
                params.topMargin = spacing
                layoutParams = params
            }
        }
        root.findViewById<View>(R.id.connectionWords).apply {
            val params = layoutParams as LinearLayout.LayoutParams
            params.topMargin = if (active) 0 else dp(12)
            params.marginStart = if (active) dp(12) else 0
            params.width = if (active) 0 else ViewGroup.LayoutParams.MATCH_PARENT
            params.weight = if (active) 1f else 0f
            layoutParams = params
        }
        root.findViewById<ImageView>(R.id.mainImageView).apply {
            val diameter = dp(if (active) 44 else 88)
            val padding = dp(if (active) 9 else 17)
            layoutParams = layoutParams.apply { width = diameter; height = diameter }
            setPadding(padding, padding, padding, padding)
            val logo = agent?.serverImage
            if (logo != null) {
                setImageBitmap(logo)
                imageTintList = null
            } else {
                setImageResource(R.drawable.ic_notification)
                imageTintList = ColorStateList.valueOf(statusColor)
            }
            background = circle(withAlpha(statusColor, 28), withAlpha(statusColor, 85))
        }

        root.findViewById<MaterialButton>(R.id.agentActionButton).apply {
            val actionColor = when {
                connecting -> neutral
                state == 3 -> red
                else -> blue
            }
            val actionText = if (connecting) primary else Color.WHITE
            text = when {
                serverLink == null && activity.canChangeServer && cameraPresent -> getString(R.string.scan_server_qr)
                serverLink == null && activity.canChangeServer -> getString(R.string.manual_setup)
                connecting -> "Cancel"
                state == 3 -> "Disconnect"
                else -> "Connect"
            }
            setIconResource(when {
                serverLink == null && cameraPresent -> R.drawable.ic_camera
                serverLink == null -> R.drawable.ic_home_server
                connecting -> R.drawable.ic_home_cancel
                state == 3 -> R.drawable.ic_home_stop
                else -> R.drawable.ic_home_power
            })
            backgroundTintList = ColorStateList.valueOf(actionColor)
            iconTint = ColorStateList.valueOf(actionText)
            setTextColor(actionText)
            isEnabled = (serverLink != null || activity.canChangeServer) &&
                (AgentController.allowDisconnect || (agent == null && g_retryTimer == null))
            alpha = if (isEnabled) 1f else 0.5f
        }
        root.findViewById<MaterialButton>(R.id.manualSetupButton).apply {
            visibility = if (serverLink == null && activity.canChangeServer && cameraPresent) View.VISIBLE else View.GONE
        }

        root.findViewById<View>(R.id.deviceCard).visibility = if (active) View.GONE else View.VISIBLE
        val name = activity.effectiveDeviceName
        root.findViewById<TextView>(R.id.deviceName).text = name
        root.findViewById<TextView>(R.id.deviceModel).apply {
            text = android.os.Build.MODEL
            visibility = if (name == android.os.Build.MODEL) View.GONE else View.VISIBLE
        }
        root.findViewById<TextView>(R.id.deviceIdentifier).text = android.os.Build.DEVICE
        root.findViewById<TextView>(R.id.deviceSystem).text = "Android ${android.os.Build.VERSION.RELEASE}"

        root.findViewById<View>(R.id.sessionCard).visibility = if (active) View.VISIBLE else View.GONE
        val sessionNames = sessions.mapNotNull { tunnel ->
            tunnel.guestname?.takeIf { it.isNotBlank() }
                ?: agent?.userinfo?.get(tunnel.userid)?.realname
                ?: tunnel.userid?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        }.distinct()
        val hasDesktop = sharing || sessions.any { it.usage == 2 }
        root.findViewById<TextView>(R.id.sessionTitle).text = if (hasDesktop) "Desktop Session" else "Files Session"
        root.findViewById<TextView>(R.id.sessionSummary).apply {
            text = sessionNames.joinToString(", ")
            visibility = if (sessionNames.isEmpty()) View.GONE else View.VISIBLE
        }
        root.findViewById<TextView>(R.id.sessionStatus).apply {
            text = if (sharing) "Screen sharing active" else if (hasDesktop) "Waiting to start screen sharing" else "Active"
            setTextColor(if (sharing) red else color(R.color.home_secondary))
        }
        root.findViewById<View>(R.id.startSharingButton).visibility =
            if (hasDesktop && !sharing && activity.allowScreenSessions) View.VISIBLE else View.GONE
        root.findViewById<MaterialButton>(R.id.stopSharingButton).apply {
            visibility = if (sharing) View.VISIBLE else View.GONE
            backgroundTintList = ColorStateList.valueOf(color(R.color.home_destructive_fill))
            setTextColor(red)
        }

        if (state == 3 && g_auth_url != null && visibleScreen == 1) moveToAuthPage()
        if (state != 3 && visibleScreen == 4) authFragment?.exit()
    }

    // MARK: - Colors and Shapes
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun withAlpha(color: Int, alpha: Int): Int =
        androidx.core.graphics.ColorUtils.setAlphaComponent(color, alpha)

    private fun circle(fill: Int, stroke: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (stroke != null) setStroke(dp(1), stroke)
    }

    // MARK: - Server Pairing
    fun getServerHost(serverLink: String?) : String? {
        if (serverLink == null) return null
        var x : List<String> = serverLink.split(',')
        var serverHost = x[0]
        serverHost = serverHost.substring(5) // Remove mc://
        var i = serverHost.indexOf(':')
        if (i > 0) { serverHost = serverHost.substring(0, i) } // Remove the port number.
        return serverHost
    }

    fun confirmServerSetup(x: String) {
        val builder = AlertDialog.Builder(activity)
        builder.setTitle("MeshCentral Server")
        builder.setMessage("Setup to: ${getServerHost(x)}?")
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            (activity as MainActivity).setMeshServerLink(x)
            (activity as MainActivity).intent.removeExtra("key");
            (activity as MainActivity).intent.action = "";
            (activity as MainActivity).intent.data = null;
        }
        builder.setNeutralButton(android.R.string.cancel) { _, _ ->
            (activity as MainActivity).intent.removeExtra("key");
            (activity as MainActivity).intent.action = "";
            (activity as MainActivity).intent.data = null;
        }
        alert = builder.show()
    }

    // MARK: - Home Screen Cleanup
    override fun onDestroy() {
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        super.onDestroy()
    }
}