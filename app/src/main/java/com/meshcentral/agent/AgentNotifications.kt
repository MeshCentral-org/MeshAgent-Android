package com.meshcentral.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

// All the notifications the agent shows while the app may be closed.
internal object AgentNotifications {
    // MARK: - Channels and IDs
    private const val SCREEN_REQUEST_CHANNEL = "mesh_agent_screen_share_requests"
    private const val FILE_REQUEST_CHANNEL = "file_requests"
    private const val LINK_CHANNEL = "chat_requests"
    private const val WAKE_CHANNEL = "wake_requests"
    private const val SESSION_CHANNEL = "mesh_agent_session"
    private const val CONSENT_ID = 105
    private const val SESSION_ID = 107
    private const val MESSAGE_ID = 0
    private const val SETUP_ID = 108
    private const val TOUCH_SERVICE_OFF_ID = 109
    private const val LINK_ID = 110
    private const val WAKE_ID = 111
    private const val WAKE_TIMEOUT_MS = 10 * 60_000L

    // MARK: - Building Notifications
    private fun post(context: Context, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    private fun channel(context: Context, id: String, name: String, importance: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(id, name, importance))
    }

    fun openApp(context: Context, requestCode: Int = 0, url: String? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (url != null) intent.putExtra("url", url)
        return PendingIntent.getActivity(context, requestCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    // MARK: - Session Requests
    fun showConsent(context: Context, tunnel: MeshTunnel, canApprove: Boolean) {
        val desktop = tunnel.usage == 2
        val channel = if (desktop) SCREEN_REQUEST_CHANNEL else FILE_REQUEST_CHANNEL
        val title = context.getString(if (desktop) R.string.screen_share_request_title else R.string.file_request_title)
        channel(context, channel, context.getString(if (desktop) R.string.screen_share_request_channel
            else R.string.file_request_title), NotificationManager.IMPORTANCE_HIGH)
        val message = if (desktop && !canApprove) context.getString(R.string.screen_share_request_body)
            else tunnel.consentMessage(context)
        val open = openApp(context, CONSENT_ID)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(tunnel.consentTimeoutMs)
        if (canApprove) {
            // The phone has to be unlocked before anyone can tap Allow.
            builder.addAction(NotificationCompat.Action.Builder(0, context.getString(R.string.allow_files_once),
                AgentConnectionService.consentIntent(context, tunnel.requestId, approve = true))
                .setAuthenticationRequired(true).build())
        } else {
            builder.addAction(0, context.getString(R.string.review_share_request), open)
        }
        builder.addAction(0, context.getString(R.string.decline_share_request),
            AgentConnectionService.consentIntent(context, tunnel.requestId, approve = false))
        post(context, CONSENT_ID, builder.build())
    }

    fun cancelConsent(context: Context) = NotificationManagerCompat.from(context).cancel(CONSENT_ID)

    // MARK: - Active Session
    // Android doesn't show its own sign when the accessibility service shares the screen.
    fun updateSession(context: Context) {
        val names = if (AgentController.showSessionNotification) sessionNames(context) else emptyList()
        if (names.isEmpty()) {
            cancelSession(context)
            return
        }
        channel(context, SESSION_CHANNEL, context.getString(R.string.session_active_title), NotificationManager.IMPORTANCE_DEFAULT)
        val text = context.getString(R.string.session_connected, names.joinToString(", "))
        val builder = NotificationCompat.Builder(context, SESSION_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.session_active_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
        if (!AgentController.enterpriseEnforced && AgentController.authorizedDesktopTunnels().isNotEmpty()) {
            builder.addAction(0, context.getString(R.string.stopsharescreen), AgentConnectionService.stopSharingIntent(context))
        }
        post(context, SESSION_ID, builder.build())
    }

    fun cancelSession(context: Context) = NotificationManagerCompat.from(context).cancel(SESSION_ID)

    private fun sessionNames(context: Context): List<String> = meshAgent?.tunnels
        ?.filter { it.isSessionAuthorized && it.usage in listOf(2, 5) }
        ?.map { it.operatorName(context) }?.distinct().orEmpty()

    // MARK: - Setup Reminders
    // An operator is waiting, but this device can't share its screen yet.
    fun showSetupNeeded(context: Context) = showMessage(context, context.getString(R.string.unattended_needs_setup_title),
        context.getString(R.string.unattended_needs_setup_body), null, SETUP_ID)

    fun cancelSetupNeeded(context: Context) = NotificationManagerCompat.from(context).cancel(SETUP_ID)

    // Tapping this opens the app, which shows how to turn the service back on.
    fun showTouchServiceOff(context: Context) = showMessage(context, context.getString(R.string.touch_service_off_title),
        context.getString(R.string.touch_service_off_notification), null, TOUCH_SERVICE_OFF_ID)

    fun cancelTouchServiceOff(context: Context) = NotificationManagerCompat.from(context).cancel(TOUCH_SERVICE_OFF_ID)

    // MARK: - Chats and Links
    // MeshCentral starts a chat by sending a link to its messenger page.
    fun showLink(context: Context, url: String, sender: String) {
        val chat = isChatLink(url)
        val name = sender.ifBlank { context.getString(R.string.link_unknown_sender) }
        val text = if (chat) context.getString(R.string.chat_request_body, name)
            else context.getString(R.string.link_request_body, name, url)
        channel(context, LINK_CHANNEL, context.getString(R.string.chat_request_channel), NotificationManager.IMPORTANCE_HIGH)
        post(context, LINK_ID, NotificationCompat.Builder(context, LINK_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (chat) R.string.chat_request_title else R.string.link_request_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(context, url.hashCode(), url))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build())
    }

    // MARK: - Connection Requests
    // An operator wants to connect, but the user has to agree first.
    fun showWakeRequest(context: Context) {
        val text = context.getString(R.string.wake_request_body)
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("wake", "1")
            .putExtra("shash", serverLink?.split(',')?.getOrNull(1))
        channel(context, WAKE_CHANNEL, context.getString(R.string.wake_request_channel), NotificationManager.IMPORTANCE_HIGH)
        post(context, WAKE_ID, NotificationCompat.Builder(context, WAKE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.wake_request_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(context, WAKE_ID, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(WAKE_TIMEOUT_MS)
            .setAutoCancel(true)
            .build())
    }

    fun cancelWakeRequest(context: Context) = NotificationManagerCompat.from(context).cancel(WAKE_ID)

    // MARK: - Messages
    fun showMessage(context: Context, title: String?, body: String?, url: String?, id: Int = MESSAGE_ID) {
        val channel = context.getString(R.string.default_notification_channel_id)
        channel(context, channel, "MeshCentral Agent Channel", NotificationManager.IMPORTANCE_DEFAULT)
        // Each sign-in request keeps its own link, so a new one can't replace it.
        val pending = openApp(context, url?.let { Uri.parse(it).hashCode() } ?: 1, url)
        post(context, id, NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title ?: context.getString(R.string.app_name))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build())
    }
}

internal fun isChatLink(url: String): Boolean = url.substringBefore('?').endsWith("/messenger") &&
    url.substringAfter('?', "").split('&').any { it.startsWith("id=meshmessenger/") }
