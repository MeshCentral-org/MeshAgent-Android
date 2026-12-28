package com.meshcentral.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

// The accessibility service. It taps, types and presses buttons for the operator, and can also
// capture the screen on Android 11 and later.
class RemoteTouchService : AccessibilityService() {
    internal val capture by lazy { ScreenshotCapture(this) }
    private val keyboard by lazy { RemoteKeyboard(this) }
    internal val isLocked: Boolean get() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private var gesturePath: Path? = null
    private var lastPoint: Point? = null
    private var pointCount = 0
    private var startedAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingText = StringBuilder()
    private val flushText = Runnable { flushPendingText() }

    // MARK: - Touch State
    private data class PointerEvent(
        val flags: Int, val point: Point, val tapOrigin: Point? = null, val duration: Long = 0
    )
    private val pointerEvents = ArrayDeque<PointerEvent>()
    private var stroke: GestureDescription.StrokeDescription? = null
    private var strokeEnd: Point? = null
    private var gestureInFlight = false
    private var gestureSequence = 0
    private var liveDragStarted = false
    private val gestureTimeout = Runnable {
        if (gestureInFlight) {
            android.util.Log.w("MeshAgentTouch", "Android did not finish a remote gesture; resetting pointer.")
            gestureSequence++
            gestureInFlight = false
            stroke = null
            strokeEnd = null
            resetPointer()
        }
    }
    private var buttonHeld = false
    private var selectingText = false
    private var tapStartedAt: Point? = null
    private var lastTap = -1000L
    private var previousTap = -1000L
    private var lastWheelAt = -1000L

    // MARK: - Service On and Off
    override fun onServiceConnected() {
        AgentController.init(this)
        instance = this
        AgentController.rememberTouchService(wasOn = true)
        AgentNotifications.cancelTouchServiceOff(this)
        settingsFragment?.refreshManagedPreferences()
        // A session may already be waiting after an update or restart.
        AgentController.startDesktop()
    }

    // This only tells us the screen changed. We don't read the event.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = capture.wake()
    override fun onInterrupt() { resetInput() }
    override fun onDestroy() {
        mainHandler.removeCallbacks(flushText)
        mainHandler.removeCallbacks(gestureTimeout)
        gestureSequence++
        pendingText.clear()
        pointerEvents.clear()
        if (instance === this) instance = null
        val pictureStopped = capture.active
        capture.shutdown()
        if (pictureStopped) AgentController.pictureStopped() else AgentController.touchWithdrawn()
        super.onDestroy()
    }

    // MARK: - Turning Mouse Events Into Touches
    internal fun resetPointer() {
        gesturePath = null
        lastPoint = null
        pointCount = 0
        pointerEvents.clear()
        buttonHeld = false
        liveDragStarted = false
        tapStartedAt = null
        selectingText = false
        keyboard.endDragSelection()
        val end = strokeEnd
        if (stroke != null && end != null) {
            pointerEvents.addLast(PointerEvent(0x04, end))
            pumpPointer()
        }
    }

    internal fun resetInput() {
        mainHandler.removeCallbacks(flushText)
        pendingText.clear()
        keyboard.reset()
        resetPointer()
    }

    internal fun handlePointer(flags: Int, point: Point, wheel: Int) {
        // Right click is Back and middle click is Home.
        if (flags == 0x08 || flags == 0x20) {
            performAction(if (flags == 0x08) 27 else 36)
            return
        }
        if (wheel != 0) {
            scrollWheel(point, upward = wheel > 0)
            return
        }
        val now = SystemClock.uptimeMillis()
        when (flags) {
            0x02 -> {
                explainLockScreen()
                keyboard.pointerPressed()
                selectingText = false
                buttonHeld = true
                liveDragStarted = false
                tapStartedAt = point
                startedAt = now
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return
            }
            0x00 -> {
                if (!buttonHeld) return
                if (selectingText) {
                    keyboard.updateDragSelection(point)
                    return
                }
                val press = tapStartedAt
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !liveDragStarted) {
                    if (press == null || (kotlin.math.abs(point.x - press.x) < 4 &&
                            kotlin.math.abs(point.y - press.y) < 4)) return
                    // The lock screen ignores short drags, so send the whole drag on release.
                    if (isLocked && !patternShowing()) return
                    if (keyboard.beginDragSelection(press)) {
                        selectingText = true
                        tapStartedAt = null
                        keyboard.updateDragSelection(point)
                        return
                    }
                    liveDragStarted = true
                    enqueuePointer(PointerEvent(0x02, press))
                }
                if (press != point) tapStartedAt = null
            }
            0x04 -> {
                if (!buttonHeld) return
                buttonHeld = false
                if (selectingText) {
                    selectingText = false
                    keyboard.updateDragSelection(point)
                    keyboard.endDragSelection()
                    return
                }
                if (tapStartedAt == point) {
                    previousTap = lastTap
                    lastTap = now
                }
                val press = tapStartedAt
                tapStartedAt = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !liveDragStarted && press != null) {
                    // Send a click as one complete touch, so it can't get stuck.
                    val duration = (now - startedAt).coerceIn(45L, 700L)
                    enqueuePointer(PointerEvent(0x04, point, tapOrigin = press, duration = duration))
                    return
                }
                liveDragStarted = false
            }
            0x88 -> {
                // A double click usually follows two normal clicks, so only add the missing ones.
                val observedTaps = listOf(previousTap, lastTap).count { now - it <= 450 }
                repeat(2 - observedTaps) {
                    handlePointer(0x02, point, 0)
                    handlePointer(0x04, point, 0)
                }
                return
            }
            else -> return
        }
        enqueuePointer(PointerEvent(flags, point))
    }

    // An unlock pattern has to follow the exact path, not a straight line.
    private fun patternShowing(): Boolean = rootInActiveWindow
        ?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/lockPatternView")?.isNotEmpty() == true

    private fun enqueuePointer(event: PointerEvent) {
        if (event.flags == 0 && pointerEvents.lastOrNull()?.flags == 0) pointerEvents.removeLast()
        if (pointerEvents.size >= 256) {
            resetPointer()
            return
        }
        pointerEvents.addLast(event)
        pumpPointer()
    }

    private fun pumpPointer() {
        if (instance !== this || gestureInFlight) return
        while (!gestureInFlight && pointerEvents.isNotEmpty()) {
            val event = pointerEvents.removeFirst()
            if (event.tapOrigin != null) {
                val path = gesturePathBetween(event.tapOrigin, event.point)
                dispatchStroke(GestureDescription.StrokeDescription(path, 0, event.duration))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                dispatchLivePointer(event)
            } else {
                handleBufferedPointer(event.flags, event.point)
            }
        }
    }

    // MARK: - Scroll Wheel

    private fun scrollWheel(point: Point, upward: Boolean) {
        // Skip extra wheel steps while scrolling, or the page would keep moving afterwards.
        val now = SystemClock.uptimeMillis()
        if (buttonHeld || gestureInFlight || pointerEvents.isNotEmpty() || now - lastWheelAt < 140L) return
        lastWheelAt = now

        val root = rootInActiveWindow
        if (root != null) {
            val result = try {
                scrollAt(root, point, upward, depth = 0)
            } finally {
                root.recycle()
            }
            if (result != WheelScrollResult.NO_TARGET) return
        }

        // Some apps don't offer scrolling, so use a short swipe there.
        val metrics = resources.displayMetrics
        // Keep the swipe short, or it could refresh the page.
        val distance = ((if (upward) 28 else 48) * metrics.density).toInt()
        val endY = (point.y + if (upward) distance else -distance)
            .coerceIn(0, (metrics.heightPixels - 1).coerceAtLeast(0))
        if (endY == point.y) return
        val path = gesturePathBetween(point, Point(point.x, endY))
        dispatchStroke(GestureDescription.StrokeDescription(path, 0, 140))
    }

    private enum class WheelScrollResult { NO_TARGET, AT_EDGE, SCROLLED }

    private fun scrollAt(
        node: AccessibilityNodeInfo, point: Point, upward: Boolean, depth: Int
    ): WheelScrollResult {
        if (depth >= 40 || !node.isVisibleToUser) return WheelScrollResult.NO_TARGET
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.contains(point.x, point.y)) return WheelScrollResult.NO_TARGET

        // Try the inner list first. If it can't scroll any further, try the one around it.
        for (index in node.childCount - 1 downTo 0) {
            val child = node.getChild(index) ?: continue
            val result = try {
                scrollAt(child, point, upward, depth + 1)
            } finally {
                child.recycle()
            }
            if (result == WheelScrollResult.SCROLLED) return result
            if (result == WheelScrollResult.AT_EDGE) {
                val parentResult = scrollNode(node, upward)
                return if (parentResult == WheelScrollResult.NO_TARGET) result else parentResult
            }
        }
        return scrollNode(node, upward)
    }

    private fun scrollNode(node: AccessibilityNodeInfo, upward: Boolean): WheelScrollResult {
        val actions = node.actionList.map { it.id }
        val up = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        val hasVerticalActions = up in actions || down in actions
        val hasHorizontalActions = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actions ||
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actions
        val isWebView = node.className == "android.webkit.WebView"
        if (hasHorizontalActions && !hasVerticalActions && !isWebView) return WheelScrollResult.NO_TARGET

        val forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        val backward = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val hasScrollActions = hasVerticalActions || forward in actions || backward in actions
        // A page that offers no scrolling needs the short swipe instead.
        if (!hasScrollActions && (!node.isScrollable || isWebView)) return WheelScrollResult.NO_TARGET

        val options = if (!isWebView && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, 0.2f) }
        } else null
        val directionalAction = if (upward) up else down
        val genericAction = if (upward) backward else forward
        // Use the scroll actions the app offers first. The list can be out of date after changing direction.
        val directionalAdvertised = directionalAction in actions
        val genericAdvertised = genericAction in actions
        val scrolled = (directionalAdvertised && node.performAction(directionalAction, options)) ||
            (genericAdvertised && node.performAction(genericAction, options)) ||
            (!isWebView && !directionalAdvertised && !genericAdvertised &&
                (node.performAction(directionalAction, options) || node.performAction(genericAction, options)))
        // At the end of a list, stop here. A swipe could refresh the page.
        return if (scrolled) WheelScrollResult.SCROLLED else WheelScrollResult.AT_EDGE
    }

    // MARK: - Sending Touches to Android
    private fun gesturePathBetween(start: Point, end: Point): Path = Path().apply {
        moveTo(start.x.toFloat(), start.y.toFloat())
        if (start != end) lineTo(end.x.toFloat(), end.y.toFloat())
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    private fun dispatchLivePointer(event: PointerEvent) {
        val previous = stroke
        val start = strokeEnd
        val point = event.point
        val keepsFinger = event.flags != 0x04
        val segment = when {
            event.flags == 0x02 -> GestureDescription.StrokeDescription(gesturePathBetween(point, point), 0, 24, true)
            previous != null && start != null -> previous.continueStroke(gesturePathBetween(start, point), 0, 24, keepsFinger)
            else -> return
        }
        stroke = if (keepsFinger) segment else null
        strokeEnd = if (keepsFinger) point else null
        dispatchStroke(segment)
    }

    private fun dispatchStroke(segment: GestureDescription.StrokeDescription) {
        val sequence = ++gestureSequence
        gestureInFlight = dispatchGesture(GestureDescription.Builder().addStroke(segment).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (sequence != gestureSequence) return
                    mainHandler.removeCallbacks(gestureTimeout)
                    gestureInFlight = false
                    pumpPointer()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (sequence != gestureSequence) return
                    stroke = null
                    strokeEnd = null
                    onCompleted(gestureDescription)
                }
            }, mainHandler)
        if (gestureInFlight) {
            mainHandler.postDelayed(gestureTimeout, 1200L)
        } else {
            android.util.Log.w("MeshAgentTouch", "Android rejected a remote gesture.")
            stroke = null
            strokeEnd = null
        }
    }

    // Android 7 can't continue a touch, so send the whole path on release.
    private fun handleBufferedPointer(flags: Int, point: Point) {
        when (flags) {
            0x02 -> {
                gesturePath = Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }
                lastPoint = point
                pointCount = 0
                startedAt = SystemClock.uptimeMillis()
            }
            0x00 -> {
                val path = gesturePath ?: return
                if (point != lastPoint && pointCount < 256) {
                    path.lineTo(point.x.toFloat(), point.y.toFloat())
                    lastPoint = point
                    pointCount++
                }
            }
            0x04 -> {
                val path = gesturePath ?: return
                if (point != lastPoint) path.lineTo(point.x.toFloat(), point.y.toFloat())
                val duration = (SystemClock.uptimeMillis() - startedAt).coerceIn(45L, 700L)
                gesturePath = null
                lastPoint = null
                pointCount = 0
                dispatchStroke(GestureDescription.StrokeDescription(path, 0, duration))
            }
        }
    }

    // MARK: - Keys and the Lock Screen
    // MeshCentral sends normal letters separately from keys like Enter and the arrows.
    internal fun handleKey(key: Int, down: Boolean) {
        flushPendingText()
        if (!canTypeNow()) return
        if (!keyboard.handleKey(key, down) && down) performAction(key)
        capture.wake()
    }

    // Typing on the lock screen is only allowed with unattended access.
    private fun canTypeNow(): Boolean = !isLocked || AgentController.unattendedAccess

    // The PIN pad isn't in the picture, so tell the operator how to unlock.
    private var lockScreenExplainedAt = 0L
    internal fun explainLockScreen() {
        val now = SystemClock.uptimeMillis()
        if (!isLocked || !AgentController.unattendedAccess ||
            (lockScreenExplainedAt != 0L && now - lockScreenExplainedAt < 45_000L)) return
        lockScreenExplainedAt = now
        AgentController.sendDesktopNotice("The device is locked. Android hides the PIN pad from the picture: " +
            "swipe up, then type the PIN or password on your keyboard and press Enter.", seconds = 45)
    }

    // MARK: - Android Buttons
    private fun performAction(key: Int) {
        if (!canTypeNow()) return
        val action = when (key) {
            27 -> GLOBAL_ACTION_BACK
            36 -> GLOBAL_ACTION_HOME
            93 -> GLOBAL_ACTION_RECENTS
            200 -> {
                if (Build.VERSION.SDK_INT >= 34) GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS
                else {
                    resetPointer()
                    runCatching {
                        startActivity(android.content.Intent(android.content.Intent.ACTION_ALL_APPS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure {
                        if (performGlobalAction(GLOBAL_ACTION_HOME)) {
                            mainHandler.postDelayed({
                                if (!AgentController.canContinueRemoteNavigation()) return@postDelayed
                                if (isLocked) return@postDelayed
                                val home = packageManager.resolveActivity(
                                    android.content.Intent(android.content.Intent.ACTION_MAIN)
                                        .addCategory(android.content.Intent.CATEGORY_HOME), 0)
                                    ?.activityInfo?.packageName ?: return@postDelayed
                                if (rootInActiveWindow?.packageName?.toString() != home) return@postDelayed
                                val metrics = resources.displayMetrics
                                val start = Point(metrics.widthPixels / 2, (metrics.heightPixels * 0.85).toInt())
                                val end = Point(start.x, (metrics.heightPixels * 0.25).toInt())
                                dispatchStroke(GestureDescription.StrokeDescription(gesturePathBetween(start, end), 0, 300))
                            }, 350)
                        }
                    }
                    return
                }
            }
            201 -> GLOBAL_ACTION_NOTIFICATIONS
            202 -> GLOBAL_ACTION_QUICK_SETTINGS
            203 -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return
            204 -> GLOBAL_ACTION_POWER_DIALOG
            else -> return
        }
        resetPointer()
        val accepted = performGlobalAction(action)
        android.util.Log.i("MeshAgentTouch", "Android navigation action $action accepted=$accepted")
    }

    // MARK: - Typing Text
    internal fun handleText(text: String) {
        if (text.isEmpty()) return
        if (pendingText.length + text.length > 4096) flushPendingText()
        pendingText.append(text)
        mainHandler.removeCallbacks(flushText)
        mainHandler.postDelayed(flushText, 24L)
    }

    private fun flushPendingText() {
        if (pendingText.isEmpty()) return
        val text = pendingText.toString()
        pendingText.clear()
        mainHandler.removeCallbacks(flushText)
        if (!canTypeNow()) return
        if (!keyboard.typeText(text)) {
            android.util.Log.i("MeshAgentTouch", "Remote text has no focused Android input field.")
        }
        capture.wake()
    }

    companion object {
        // MARK: - Is the Service On?
        internal fun isEnabled(context: Context): Boolean {
            // This can be on in Settings while Android is still starting it.
            val component = ComponentName(context, RemoteTouchService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == component }
        }

        internal var instance: RemoteTouchService? = null
            private set
    }
}
