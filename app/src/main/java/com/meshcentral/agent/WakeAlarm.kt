package com.meshcentral.agent

import android.app.AlarmManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

// Runs something after a delay, even if the phone is asleep. A normal timer stops while it sleeps.
// Use it from the main thread.
internal class WakeAlarm(context: Context, private val tag: String, private val action: () -> Unit) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val fallback = Runnable { fire() }
    private val listener = AlarmManager.OnAlarmListener { fire() }
    private var dueAt = 0L // 0 means nothing is planned

    // MARK: - Setting and Cancelling
    fun schedule(delayMs: Long) {
        cancel()
        dueAt = SystemClock.elapsedRealtime() + delayMs
        try {
            // Used this way, exact alarms don't need a permission.
            alarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, dueAt, tag, listener, handler)
        } catch (error: RuntimeException) {
            Log.w("MeshAgent", "Android did not accept the $tag alarm", error)
        }
        // Android can delay alarms, so also use a normal timer while the phone is awake.
        handler.postDelayed(fallback, delayMs)
    }

    fun cancel() {
        dueAt = 0L
        alarmManager.cancel(listener)
        handler.removeCallbacks(fallback)
    }

    // MARK: - When the Time Is Up
    private fun fire() {
        // Ignore an alarm that was cancelled or moved just before it went off.
        if (dueAt == 0L || SystemClock.elapsedRealtime() < dueAt) return
        cancel()
        action()
    }
}
