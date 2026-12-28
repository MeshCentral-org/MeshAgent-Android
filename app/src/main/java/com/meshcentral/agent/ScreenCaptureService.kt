package com.meshcentral.agent

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.Image.Plane
import android.media.ImageReader
import android.media.ImageReader.OnImageAvailableListener
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Display
import androidx.core.util.Pair
import okio.ByteString


// MARK: - Screen Sharing Service
// Shares the screen with Android's own capture, which the user has to accept.
class ScreenCaptureService : Service(), RemoteDesktopProvider {
    private var mMediaProjection: MediaProjection? = null
    private var mImageReader: ImageReader? = null
    private var mHandler: Handler? = null
    private lateinit var captureThread: HandlerThread
    private var captureAgent: MeshAgent? = null
    @Volatile internal var isStopping = false
        private set
    private var stoppedAfterLastViewer = false
    private var mVirtualDisplay: VirtualDisplay? = null
    private var mDensity = 0
    var mWidth = 0
    var mHeight = 0

    override val width: Int get() = mWidth
    override val height: Int get() = mHeight

    // Sends only the parts of the screen that changed.
    private val encoder = DesktopFrameEncoder()
    private var lastFrame: Bitmap? = null
    private var fullFrameRequested = true
    private var lastFullRefreshAt = -1000L
    // The newest picture. Kept until we can send it, so the last one is never lost.
    private var pendingImage: Image? = null
    private var lastFrameAt = 0L
    // The connection is slow, so big changes may be sent at lower quality.
    private var linkBusy = false
    private val nextFrame = Runnable { processFrame() }

    // Sends the lower quality parts again once the screen stops moving.
    private val sharpenFrame = object : Runnable {
        override fun run() {
            val frame = lastFrame ?: return
            if (isStopping || pendingImage != null || !encoder.hasDrafts) return
            if (AgentController.desktopBacklog() >= MAX_BACKLOG) {
                mHandler?.postDelayed(this, BACKLOG_POLL_MS)
                return
            }
            encoder.encode(frame, sink = ::sendFrame)
        }
    }

    private fun dropPendingImage() {
        mHandler?.removeCallbacks(nextFrame)
        mHandler?.removeCallbacks(sharpenFrame)
        pendingImage?.close()
        pendingImage = null
    }

    // MARK: - Sending a Full Picture Again
    private val refreshFrame = object : Runnable {
        override fun run() {
            if (!fullFrameRequested || mImageReader == null || lastFrame == null) return
            val now = android.os.SystemClock.uptimeMillis()
            val delay = (lastFullRefreshAt + 1000 - now).coerceAtLeast(0L)
            if (delay > 0 || AgentController.desktopBacklog() >= 65535) {
                mHandler?.postDelayed(this, delay.coerceAtLeast(250L))
                return
            }
            encoder.requestFullFrame()
            encoder.encode(lastFrame ?: return, sink = ::sendFrame)
            fullFrameRequested = false
            lastFullRefreshAt = now
        }
    }

    override fun requestFullFrame() {
        mHandler?.post {
            fullFrameRequested = true
            mHandler?.removeCallbacks(refreshFrame)
            refreshFrame.run()
        }
    }

    // MARK: - Sending Pictures
    private inner class ImageAvailableListener : OnImageAvailableListener {

        override fun onImageAvailable(reader: ImageReader) {
            if (meshAgent == null) {
                AgentController.stopProjection()
                return
            }

            if (isStopping || reader !== mImageReader) return
            try {
                val newest = reader.acquireLatestImage() ?: return
                pendingImage?.close()
                pendingImage = newest
            } catch (e: Exception) {
                e.printStackTrace()
                return
            }
            processFrame()
        }
    }

    // Send the newest picture, or wait if the connection isn't ready.
    private fun processFrame() {
        mHandler?.removeCallbacks(nextFrame)
        if (isStopping || pendingImage == null) return
        val now = android.os.SystemClock.uptimeMillis()
        var delay = nextPictureDelay(lastFrameAt, now, g_desktop_frameRateLimiter.toLong().coerceIn(20L, 1000L))
        if (AgentController.desktopBacklog() >= MAX_BACKLOG) {
            linkBusy = true
            delay = maxOf(delay, BACKLOG_POLL_MS)
        }
        if (delay > 0) {
            mHandler?.postDelayed(nextFrame, delay)
            return
        }
        lastFrameAt = now

        var bitmap: Bitmap? = null
        val image = pendingImage
        pendingImage = null
        try {
            if ((image != null) && (meshAgent?.tunnels?.getOrNull(0) != null)) {
                val planes: Array<Plane> = image.getPlanes()
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * image.width

                // Use the size of the picture, because the screen may have rotated since.
                bitmap = Bitmap.createBitmap(image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888)
                bitmap!!.copyPixelsFromBuffer(buffer)

                // Make it smaller if the viewer asked for that.
                if (g_desktop_scalingLevel != 1024) {
                    val newWidth = (image.width * g_desktop_scalingLevel) / 1024
                    val newHeight = (image.height * g_desktop_scalingLevel) / 1024
                    bitmap = getResizedBitmap(bitmap, newWidth, newHeight)
                }

                if (lastFrame?.width != bitmap!!.width || lastFrame?.height != bitmap.height) fullFrameRequested = true
                if (fullFrameRequested) {
                    encoder.requestFullFrame()
                    lastFullRefreshAt = android.os.SystemClock.uptimeMillis()
                }
                mHandler?.removeCallbacks(sharpenFrame)
                encoder.encode(bitmap, linkBusy, ::sendFrame)
                linkBusy = false
                if (encoder.hasDrafts) mHandler?.postDelayed(sharpenFrame, SHARPEN_DELAY_MS)
                fullFrameRequested = false
                lastFrame?.recycle()
                lastFrame = bitmap
                bitmap = null
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        if (bitmap != null) { bitmap.recycle() }
        if (image != null) { image.close() }
    }

    private fun sendFrame(data: ByteString) {
        if (!isStopping) AgentController.sendDesktopData(data)
    }

    // MARK: - Resizing Pictures
    private fun getResizedBitmap(bm: Bitmap, newWidth: Int, newHeight: Int): Bitmap? {
        val width = bm.width
        val height = bm.height
        val scaleWidth = newWidth.toFloat() / width
        val scaleHeight = newHeight.toFloat() / height
        val matrix = Matrix()
        matrix.postScale(scaleWidth, scaleHeight)
        val resizedBitmap = Bitmap.createBitmap(bm, 0, 0, width, height, matrix, false)
        if (resizedBitmap !== bm) bm.recycle()
        return resizedBitmap
    }

    // MARK: - Screen Rotation
    private val mainHandler = Handler(Looper.getMainLooper())

    // Called once the screen has turned.
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            // The new size can arrive a little late, so check twice.
            mainHandler.removeCallbacks(resizeForScreen)
            mainHandler.postDelayed(resizeForScreen, 200)
            mainHandler.postDelayed(resizeForScreen, 800)
        }
    }

    // Keep the capture the user accepted and just change its size.
    private val resizeForScreen = Runnable {
        val metrics = Resources.getSystem().displayMetrics
        if (isStopping || mMediaProjection == null || mVirtualDisplay == null) return@Runnable
        if (metrics.widthPixels == mWidth && metrics.heightPixels == mHeight) return@Runnable
        try {
            createVirtualDisplay()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // MARK: - When Android Ends Screen Sharing
    private inner class MediaProjectionStopCallback : MediaProjection.Callback() {
        override fun onStop() {
            mVirtualDisplay?.release()
            mVirtualDisplay = null
            dropPendingImage()
            mImageReader?.close()
            mImageReader = null
            mHandler?.removeCallbacks(refreshFrame)
            lastFrame?.recycle()
            lastFrame = null
            (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
            mainHandler.removeCallbacks(resizeForScreen)
            mMediaProjection?.unregisterCallback(this)
            mMediaProjection = null

            Handler(Looper.getMainLooper()).post {
                val owner = captureAgent
                captureAgent = null
                if (g_ScreenCaptureService === this@ScreenCaptureService) {
                    g_ScreenCaptureService = null
                    if (!stoppedAfterLastViewer) {
                        owner?.tunnels?.filter { it.usage == 2 }?.forEach { it.Stop() }
                    }
                    owner?.sendConsoleResponse("Stopped display sharing", sessionid = null)
                    AgentController.refreshInfo()
                }
                stopSelf()
                if (stoppedAfterLastViewer) {
                    // Someone connected while this was stopping, so start again.
                    AgentController.startDesktop()
                }
            }
        }
    }

    // MARK: - Starting the Service
    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()

        captureThread = HandlerThread("MeshScreenCapture").apply { start() }
        mHandler = Handler(captureThread.looper)
    }

    override fun onDestroy() {
        captureThread.quitSafely()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        if (ScreenCaptureService.Companion.isStartCommand(intent)) {
            // Show the notification.
            val notification: Pair<Int, Notification> = NotificationUtils.getNotification(this)
            startForeground(notification.first!!, notification.second)
            // Start capturing.
            val resultCode = intent.getIntExtra(ScreenCaptureService.Companion.RESULT_CODE, Activity.RESULT_CANCELED)
            val data = intent.getParcelableExtra<Intent>(ScreenCaptureService.Companion.DATA)
            val tunnel = AgentController.startingProjectionTunnel
            if (tunnel?.isDesktopAuthorized == true && AgentController.allowScreenSessions) startProjection(resultCode, data)
            AgentController.startingProjectionTunnel = null
            if (g_ScreenCaptureService !== this) {
                stopSelf()
                AgentController.startDesktop()
            }
        } else if (ScreenCaptureService.Companion.isStopCommand(intent)) {
            stopProjection()
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // MARK: - Starting and Stopping Screen Capture
    private fun startProjection(resultCode: Int, data: Intent?) {
        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        if (mMediaProjection == null) {
            try {
                mMediaProjection = mpManager.getMediaProjection(resultCode, data!!)
            } catch (ex: Exception) {
                // TODO: tell the operator that screen sharing couldn't start.
            }
            if (mMediaProjection != null) {
                // How sharp the screen is.
                mDensity = Resources.getSystem().displayMetrics.densityDpi

                // Create the capture at the size of the screen.
                createVirtualDisplay()

                (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, mainHandler)

                captureAgent = meshAgent
                g_ScreenCaptureService = this
                sendAgentConsole("Started display sharing")
                AgentController.desktopStarted()
                captureAgent?.let { owner ->
                    if (owner.tunnels.none { it.isDesktopAuthorized }) stopAfterLastViewer(owner)
                }
            }
        }
    }

    private fun sendAgentConsole(r: String) {
        if (meshAgent != null) {
            meshAgent!!.sendConsoleResponse(r, sessionid = null)
        }
    }

    private fun stopProjection(lastViewerLeft: Boolean = false) {
        if (isStopping) {
            if (!lastViewerLeft) stoppedAfterLastViewer = false
            return
        }
        stoppedAfterLastViewer = lastViewerLeft
        isStopping = true
        mHandler?.post { mMediaProjection?.stop() }
    }

    @SuppressLint("WrongConstant")
    private fun createVirtualDisplay() {
        // The size of the screen.
        mWidth = Resources.getSystem().displayMetrics.widthPixels
        mHeight = Resources.getSystem().displayMetrics.heightPixels

        sendAgentConsole("Screen: $mWidth x $mHeight")
        AgentController.updateDesktopSize()

        val previousReader = mImageReader
        val reader = ImageReader.newInstance(mWidth, mHeight, PixelFormat.RGBA_8888, 3)
        val display = mVirtualDisplay
        if (display == null) {
            mMediaProjection!!.registerCallback(MediaProjectionStopCallback(), mHandler)
            mVirtualDisplay = mMediaProjection!!.createVirtualDisplay(SCREENCAP_NAME, mWidth, mHeight,
                mDensity, virtualDisplayFlags, reader.surface, null, mHandler)
        } else {
            display.resize(mWidth, mHeight, mDensity)
            display.surface = reader.surface
        }
        mImageReader = reader
        mHandler?.post {
            dropPendingImage()
            previousReader?.close()
        }
        reader.setOnImageAvailableListener(ImageAvailableListener(), mHandler)
    }

    // MARK: - Start and Stop Commands
    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val RESULT_CODE = "RESULT_CODE"
        private const val DATA = "DATA"
        private const val ACTION = "ACTION"
        private const val START = "START"
        private const val STOP = "STOP"
        private const val SCREENCAP_NAME = "screencap"
        private const val MAX_BACKLOG = 65_535L
        private const val BACKLOG_POLL_MS = 15L
        private const val SHARPEN_DELAY_MS = 300L
        fun getStartIntent(context: Context?, resultCode: Int, data: Intent?): Intent {
            val intent = Intent(context, ScreenCaptureService::class.java)
            intent.putExtra(ScreenCaptureService.Companion.ACTION, ScreenCaptureService.Companion.START)
            intent.putExtra(ScreenCaptureService.Companion.RESULT_CODE, resultCode)
            intent.putExtra(ScreenCaptureService.Companion.DATA, data)
            return intent
        }

        fun getStopIntent(context: Context?): Intent {
            val intent = Intent(context, ScreenCaptureService::class.java)
            intent.putExtra(ScreenCaptureService.Companion.ACTION, ScreenCaptureService.Companion.STOP)
            return intent
        }

        private fun isStartCommand(intent: Intent): Boolean {
            return (intent.hasExtra(ScreenCaptureService.Companion.RESULT_CODE) && intent.hasExtra(ScreenCaptureService.Companion.DATA)
                    && intent.hasExtra(ScreenCaptureService.Companion.ACTION) && intent.getStringExtra(ScreenCaptureService.Companion.ACTION) == ScreenCaptureService.Companion.START)
        }

        private fun isStopCommand(intent: Intent): Boolean {
            return intent.hasExtra(ScreenCaptureService.Companion.ACTION) && intent.getStringExtra(ScreenCaptureService.Companion.ACTION) == ScreenCaptureService.Companion.STOP
        }

        private val virtualDisplayFlags: Int
        private get() = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
    }

    // MARK: - When Viewers Leave
    internal fun stopAfterLastViewer(owner: MeshAgent) {
        if (captureAgent === owner) stopProjection(lastViewerLeft = true)
    }
}
