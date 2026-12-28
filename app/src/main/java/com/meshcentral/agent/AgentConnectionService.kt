package com.meshcentral.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

// Keeps the app connected in the background and shows the connection notification.
internal class AgentConnectionService : Service() {
    private var foreground = false

    // MARK: - Network Changes
    // Reconnect right away when the network comes back.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            android.os.Handler(mainLooper).post {
                AgentController.retryConnectionNow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AgentController.init(this)
        instance = this
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }

    // MARK: - Starting the Service
    override fun onBind(intent: Intent?): IBinder? = null

    // MARK: - Notification Buttons and Restarts
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val consentId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        when (intent?.action) {
            ACTION_DISCONNECT -> AgentController.disconnectAgent()
            // The notification already says what is being allowed, including control.
            ACTION_APPROVE -> consentId?.let { AgentController.respondToConsent(it, true, allowInput = true) }
            ACTION_DECLINE -> consentId?.let { AgentController.respondToConsent(it, false) }
            ACTION_STOP_SHARING -> AgentController.stopSharingByUser()
            else -> {
                showConnectionNotification()
                // Nothing is connected yet after a restart, an update, or Android closing the app.
                if (meshAgent == null && g_retryTimer == null && AgentController.shouldAutoStart()) {
                    AgentController.toggleAgentConnection(false)
                }
            }
        }
        updateNotifications()
        if (!hasConnectionWork()) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    // MARK: - Connection Notification
    private fun showConnectionNotification() {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, connectionNotification(), serviceType)
        foreground = true
    }

    internal fun updateNotifications() {
        if (foreground) showConnectionNotification()
        AgentNotifications.updateSession(this)
    }

    private fun connectionNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.agent_connection_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnect = PendingIntent.getService(
            this, 0, Intent(this, AgentConnectionService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (meshAgent?.state == 3) R.string.agent_connection_notification
                else R.string.agent_connection_waiting))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (AgentController.allowDisconnect) {
            builder.addAction(R.drawable.ic_home_stop, getString(R.string.agent_connection_disconnect), disconnect)
        }
        return builder.build()
    }

    // MARK: - Stopping the Service
    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        requested = false
        foreground = false
        if (instance === this) instance = null
        AgentNotifications.cancelSession(this)
        // A new connection may have started while this was stopping, so check again.
        sync(this)
        super.onDestroy()
    }

    // MARK: - Starting and Stopping From Other Files
    companion object {
        private const val CHANNEL_ID = "mesh_agent_connection"
        private const val NOTIFICATION_ID = 104
        private const val ACTION_DISCONNECT = "com.meshcentral.agent.DISCONNECT"
        private const val ACTION_APPROVE = "com.meshcentral.agent.APPROVE_SESSION"
        private const val ACTION_DECLINE = "com.meshcentral.agent.DECLINE_SESSION"
        private const val ACTION_STOP_SHARING = "com.meshcentral.agent.STOP_SHARING"
        private const val EXTRA_REQUEST_ID = "requestId"
        private var requested = false
        internal var instance: AgentConnectionService? = null
            private set

        // Each request has its own id, so a button can't answer the wrong request.
        fun consentIntent(context: Context, id: String, approve: Boolean): PendingIntent = PendingIntent.getService(
            context, 0, Intent(context, AgentConnectionService::class.java)
                .setAction(if (approve) ACTION_APPROVE else ACTION_DECLINE)
                .setData(android.net.Uri.fromParts("mesh-request", id, null))
                .putExtra(EXTRA_REQUEST_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)

        fun stopSharingIntent(context: Context): PendingIntent = PendingIntent.getService(
            context, 0, Intent(context, AgentConnectionService::class.java).setAction(ACTION_STOP_SHARING),
            PendingIntent.FLAG_IMMUTABLE)

        // Start the agent without opening the app.
        fun startInBackground(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, AgentConnectionService::class.java))
                requested = true
            } catch (error: IllegalStateException) {
                Log.w("MeshAgent", "Android did not allow the connection foreground service to start", error)
            }
        }

        // A failed connection still counts here, because it is about to try again.
        private fun hasConnectionWork() = !g_userDisconnect && (meshAgent != null || g_retryTimer != null)

        // Start or stop this service to match the connection. Call it on the main thread.
        fun sync(context: Context) {
            val shouldRun = hasConnectionWork()
            if (requested == shouldRun) return
            val app = context.applicationContext
            if (shouldRun) {
                startInBackground(app)
            } else {
                requested = false
                app.stopService(Intent(app, AgentConnectionService::class.java))
            }
        }
    }
}
