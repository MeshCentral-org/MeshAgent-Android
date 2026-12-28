package com.meshcentral.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat

// Starts the agent after the device restarts or the app updates.
class StartupReceiver : BroadcastReceiver() {
    // MARK: - After Android Restarts or the App Updates
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AgentController.init(context)
        if (AgentController.touchServiceWasTurnedOff()) AgentNotifications.showTouchServiceOff(context)
        if (!AgentController.startAfterRestart) return
        if (AgentController.shouldAutoStart()) {
            AgentConnectionService.startInBackground(context)
            return
        }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            context.startActivity(launch)
            return
        }

        // Newer Android versions don't let us open the app, so show a notification instead.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("startup", "Device startup", NotificationManager.IMPORTANCE_DEFAULT))
        val openApp = PendingIntent.getActivity(context, 0, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(401, NotificationCompat.Builder(context, "startup")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Open Mesh Agent")
            .setContentText("Tap to open Mesh Agent after restarting your device.")
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build())
    }
}
