package com.meshcentral.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import java.util.concurrent.Executors

// Shares the screen through the accessibility service, so Android doesn't ask each time. Android allows
// one picture a second on Android 11 and about three after that. Protected screens stay black.
internal class ScreenshotCapture(private val service: RemoteTouchService) : RemoteDesktopProvider {
    private val handler = Handler(Looper.getMainLooper())
    // Make the images on another thread, so remote touch stays quick.
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "MeshScreenshot") }
    private val encoder = DesktopFrameEncoder()
    @Volatile var active = false
        private set
    @Volatile private var frameWidth = 0
    @Volatile private var frameHeight = 0
    // Counts requests, so a late picture can't replace a newer one.
    @Volatile private var sequence = 0
    @Volatile private var idleDelay = MIN_DELAY_MS
    private var waiting = false
    private var lastRequestAt = 0L
    private val androidInterval = screenshotIntervalMs(Build.VERSION.SDK_INT)
    // The connection is slow, so big changes may be sent at lower quality.
    @Volatile private var linkBusy = false
    private var errorReported = false
    private val takePicture = Runnable { capture() }

    // Sometimes Android never answers. Try again, or the picture would freeze.
    private val watchdog = Runnable {
        if (!waiting) return@Runnable
        sequence++
        waiting = false
        encoder.requestFullFrame()
        schedule()
    }

    override val width: Int get() = if (frameWidth > 0) frameWidth else service.resources.displayMetrics.widthPixels
    override val height: Int get() = if (frameHeight > 0) frameHeight else service.resources.displayMetrics.heightPixels

    // MARK: - Starting and Stopping
    @RequiresApi(Build.VERSION_CODES.R)
    fun start() {
        if (active) return
        active = true
        errorReported = false
        frameWidth = 0
        frameHeight = 0
        idleDelay = MIN_DELAY_MS
        encoder.requestFullFrame()
        AgentController.desktopStarted()
        service.explainLockScreen()
        capture()
        meshAgent?.sendConsoleResponse("Started unattended display sharing", null)
    }

    fun stop() {
        if (!active) return
        active = false
        sequence++
        waiting = false
        handler.removeCallbacks(takePicture)
        handler.removeCallbacks(watchdog)
        meshAgent?.sendConsoleResponse("Stopped unattended display sharing", null)
        AgentController.refreshInfo()
    }

    fun shutdown() {
        stop()
        executor.shutdown()
    }

    override fun requestFullFrame() {
        encoder.requestFullFrame()
        handler.post { wake() }
    }

    // The screen changed, so take the next picture as soon as Android allows.
    fun wake() {
        if (!active) return
        idleDelay = MIN_DELAY_MS
        if (waiting) return
        schedule()
    }

    // MARK: - Taking Pictures
    private fun capture() {
        if (!active || waiting || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (AgentController.desktopBacklog() >= MAX_BACKLOG) {
            linkBusy = true
            handler.removeCallbacks(takePicture)
            handler.postDelayed(takePicture, BACKLOG_POLL_MS)
            return
        }
        waiting = true
        lastRequestAt = SystemClock.uptimeMillis()
        val request = ++sequence
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, Answer(request))
        } catch (error: RuntimeException) {
            failed(request, error.message ?: "request refused")
        }
    }

    private fun schedule() {
        if (!active) return
        handler.removeCallbacks(takePicture)
        val interval = maxOf(g_desktop_frameRateLimiter.toLong(), idleDelay, androidInterval)
        handler.postDelayed(takePicture, nextPictureDelay(lastRequestAt, SystemClock.uptimeMillis(), interval))
    }

    private fun finished(request: Int) {
        handler.post {
            if (request != sequence) return@post
            handler.removeCallbacks(watchdog)
            waiting = false
            schedule()
        }
    }

    // We asked too soon, so try again in a moment instead of waiting a full turn.
    private fun askedTooSoon(request: Int) {
        handler.post {
            if (request != sequence) return@post
            lastRequestAt = SystemClock.uptimeMillis() - androidInterval + RETRY_MS
        }
        finished(request)
    }

    private fun failed(request: Int, reason: String) {
        handler.post {
            if (request != sequence) return@post
            Log.w("MeshAgent", "Unable to capture the screen: $reason")
            idleDelay = (idleDelay * 2).coerceAtMost(MAX_IDLE_MS)
            if (!errorReported) {
                errorReported = true
                AgentController.sendDesktopNotice("Unable to capture the screen: $reason")
            }
        }
        finished(request)
    }

    // MARK: - Handling Each Picture
    @RequiresApi(Build.VERSION_CODES.R)
    private inner class Answer(private val request: Int) : AccessibilityService.TakeScreenshotCallback {
        override fun onFailure(errorCode: Int) {
            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) askedTooSoon(request)
            else failed(request, "Android error $errorCode")
        }

        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
            var picture: Bitmap? = null
            try {
                if (!active || request != sequence) return
                picture = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)?.let { hardware ->
                    hardware.copy(Bitmap.Config.ARGB_8888, false).also { hardware.recycle() }
                } ?: error("Android returned no picture")
                if (frameWidth != picture.width || frameHeight != picture.height) {
                    frameWidth = picture.width
                    frameHeight = picture.height
                    AgentController.updateDesktopSize()
                    encoder.requestFullFrame()
                }
                val scale = g_desktop_scalingLevel
                if (scale != 1024 && scale > 0) {
                    val scaled = Bitmap.createScaledBitmap(picture, (picture.width * scale / 1024).coerceAtLeast(1),
                        (picture.height * scale / 1024).coerceAtLeast(1), true)
                    if (scaled !== picture) picture.recycle()
                    picture = scaled
                }
                val allowDraft = linkBusy
                linkBusy = false
                val changed = encoder.encode(picture, allowDraft) {
                    if (active && request == sequence) AgentController.sendDesktopData(it)
                }
                idleDelay = if (changed) MIN_DELAY_MS else (idleDelay * 2).coerceAtMost(MAX_IDLE_MS)
                if (request != sequence) encoder.requestFullFrame()
                handler.post { errorReported = false }
                finished(request)
            } catch (error: Exception) {
                failed(request, error.message ?: error.javaClass.simpleName)
            } catch (error: OutOfMemoryError) {
                failed(request, "not enough memory")
            } finally {
                picture?.recycle()
                screenshot.hardwareBuffer.close()
            }
        }
    }

    // MARK: - Timings
    private companion object {
        const val MIN_DELAY_MS = 100L
        const val MAX_IDLE_MS = 2_000L // A change wakes the capture sooner. This is for changes Android doesn't report.
        const val BACKLOG_POLL_MS = 30L
        const val RETRY_MS = 60L
        const val WATCHDOG_MS = 4_000L
        const val MAX_BACKLOG = 65_535L
    }
}
