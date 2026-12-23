package dev.glide.android.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.glide.android.GlideApp
import dev.glide.android.model.ActionCommand
import dev.glide.android.model.UiBounds
import dev.glide.android.model.UiElement
import dev.glide.android.model.UiSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Core Android AccessibilityService powering Glide without root or ADB:
 * - Indexes the live UI tree (`#1`, `#2`, ...)
 * - Executes taps, long-presses, text entry, scrolls, swipes, and global navigation
 * - Masks sensitive password bounding boxes on optional screenshots (Android 11+)
 * - Hosts the floating Voice Pill, Guide reticle, and Safety Confirmation Card
 */
class GlideAccessibilityService : AccessibilityService() {

    private var currentActivity: String = ""
    private val lastUiChangeMs = AtomicLong(0L)
    private val nodeIndex = mutableMapOf<Int, AccessibilityNodeInfo>()
    var overlayHud: OverlayHudController? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance.value = this
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val app = application as GlideApp
        overlayHud = OverlayHudController(
            context = this,
            windowManager = wm,
            onStopRequested = { app.agentController.emergencyStop("Overlay STOP tapped") },
            onPillTapped = { app.agentController.toggleVoiceLive() },
            onConfirmApprove = { app.agentController.resolveConfirmation(approved = true) },
            onConfirmDeny = { app.agentController.resolveConfirmation(approved = false) },
        ).also { it.attachPill() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            currentActivity = event.className?.toString().orEmpty()
            lastUiChangeMs.set(System.currentTimeMillis())
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            lastUiChangeMs.set(System.currentTimeMillis())
        }
    }

    /**
     * Waits briefly for the active window to update and settle after an action
     * before re-observing for the next autonomous step.
     */
    suspend fun waitForUiSettle(sinceMs: Long, maxWaitMs: Long = 900L) {
        val deadline = System.currentTimeMillis() + maxWaitMs.coerceIn(250L, 3000L)
        // Initial reaction gap so Android finishes dispatching tap/launch
        delay(180L)
        var sawChange = lastUiChangeMs.get() > sinceMs
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            val last = lastUiChangeMs.get()
            if (last > sinceMs) sawChange = true
            if (sawChange && now - last >= 180L) return
            delay(80L)
        }
    }

    override fun onInterrupt() {
        (application as? GlideApp)?.agentController?.emergencyStop("Accessibility interrupted")
    }

    override fun onDestroy() {
        overlayHud?.detachAll()
        overlayHud = null
        nodeIndex.clear()
        _instance.value = null
        super.onDestroy()
    }

    fun captureSnapshot(): UiSnapshot {
        nodeIndex.clear()
        val root = rootInActiveWindow
        val metrics = resources.displayMetrics
        val elements = mutableListOf<UiElement>()
        var nextId = 1

        if (root != null) {
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 28 || elements.size >= 140) return
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val text = node.text?.toString().orEmpty()
                val desc = node.contentDescription?.toString().orEmpty()
                val viewId = node.viewIdResourceName.orEmpty()
                val isEditable = node.isEditable
                val isClickable = node.isClickable
                val isScrollable = node.isScrollable
                val isPassword = node.isPassword
                val meaningful = node.isVisibleToUser &&
                    rect.width() > 0 && rect.height() > 0 &&
                    (text.isNotBlank() || desc.isNotBlank() || isClickable || isEditable || isScrollable || isPassword)

                if (meaningful) {
                    val id = nextId++
                    nodeIndex[id] = node
                    elements.add(
                        UiElement(
                            id = id,
                            className = node.className?.toString().orEmpty(),
                            text = text,
                            contentDesc = desc,
                            viewId = viewId,
                            bounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom),
                            clickable = isClickable,
                            editable = isEditable,
                            scrollable = isScrollable,
                            checkable = node.isCheckable,
                            checked = readChecked(node),
                            focused = node.isFocused,
                            isPassword = isPassword,
                            enabled = node.isEnabled,
                        ),
                    )
                }
                for (i in 0 until node.childCount) {
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)
        }

        return UiSnapshot(
            packageName = root?.packageName?.toString().orEmpty(),
            activityName = currentActivity,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            elements = elements,
        )
    }

    /**
     * Captures a screenshot (Android 11+) and blacks out all sensitive bounding boxes
     * before returning base64 JPEG data.
     */
    suspend fun captureMaskedScreenshot(maskedBounds: List<UiBounds>): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val b64 = runCatching {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                ?: return@runCatching null
                            val mutable = hwBitmap.copy(Bitmap.Config.ARGB_8888, true)
                            hwBitmap.recycle()
                            result.hardwareBuffer.close()
                            if (maskedBounds.isNotEmpty()) {
                                val canvas = Canvas(mutable)
                                val black = Paint().apply {
                                    color = Color.BLACK
                                    style = Paint.Style.FILL
                                }
                                maskedBounds.forEach { b ->
                                    canvas.drawRect(
                                        b.left.toFloat(),
                                        b.top.toFloat(),
                                        b.right.toFloat(),
                                        b.bottom.toFloat(),
                                        black,
                                    )
                                }
                            }
                            val scale = 720f / mutable.width.coerceAtLeast(1)
                            val scaled = if (scale < 1f) {
                                Bitmap.createScaledBitmap(
                                    mutable,
                                    (mutable.width * scale).toInt(),
                                    (mutable.height * scale).toInt(),
                                    true,
                                ).also { mutable.recycle() }
                            } else {
                                mutable
                            }
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                            scaled.recycle()
                            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        }.getOrNull()
                        if (cont.isActive) cont.resume(b64)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }

    fun executeAction(cmd: ActionCommand, snapshot: UiSnapshot): Pair<Boolean, String> {
        return when (cmd.verb.uppercase()) {
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK) to "BACK"
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME) to "HOME"
            "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS) to "RECENTS"
            "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) to "NOTIFICATIONS"
            "QUICK_SETTINGS" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS) to "QUICK_SETTINGS"
            "TAP" -> performTap(cmd, snapshot, longPress = false)
            "LONG_PRESS" -> performTap(cmd, snapshot, longPress = true)
            "TYPE" -> performType(cmd)
            "SCROLL" -> performScroll(cmd, snapshot)
            "SWIPE" -> performSwipe(
                cmd.x ?: 0,
                cmd.y ?: 0,
                cmd.x2 ?: 0,
                cmd.y2 ?: 0,
                (cmd.durationMs ?: 300).toLong(),
            )
            "LAUNCH" -> launchPackage(cmd.text.orEmpty())
            "OPEN" -> launchAppByName(cmd.text.orEmpty())
            else -> true to cmd.toDsl()
        }
    }

    private fun performTap(cmd: ActionCommand, snapshot: UiSnapshot, longPress: Boolean): Pair<Boolean, String> {
        val targetId = cmd.targetId
        if (targetId != null) {
            val node = nodeIndex[targetId]
            if (node != null && node.isClickable) {
                val ok = node.performAction(
                    if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK,
                )
                if (ok) return true to "${cmd.verb} #$targetId (node)"
            }
            val el = snapshot.findElement(targetId)
                ?: return false to "Element #$targetId not found"
            return dispatchTapGesture(el.bounds.centerX, el.bounds.centerY, if (longPress) 650L else 60L)
        }
        val x = cmd.x ?: return false to "Missing tap coordinates"
        val y = cmd.y ?: return false to "Missing tap coordinates"
        return dispatchTapGesture(x, y, if (longPress) 650L else 60L)
    }

    private fun dispatchTapGesture(x: Int, y: Int, durationMs: Long): Pair<Boolean, String> {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return ok to "gesture ($x,$y)"
    }

    private fun performType(cmd: ActionCommand): Pair<Boolean, String> {
        val text = cmd.text.orEmpty()
        val node = cmd.targetId?.let { nodeIndex[it] }
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false to "No editable target found"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return ok to if (ok) "Typed ${text.length} chars" else "ACTION_SET_TEXT failed"
    }

    private fun performScroll(cmd: ActionCommand, snapshot: UiSnapshot): Pair<Boolean, String> {
        val dir = cmd.direction ?: "down"
        val node = cmd.targetId?.let { nodeIndex[it] }
        if (node != null && node.isScrollable) {
            val action = if (dir == "up" || dir == "left") {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            if (node.performAction(action)) return true to "Scrolled $dir (node)"
        }
        val w = snapshot.screenWidth
        val h = snapshot.screenHeight
        val cx = w / 2
        val cy = h / 2
        val span = h / 3
        return when (dir) {
            "up" -> performSwipe(cx, cy - span / 2, cx, cy + span / 2, 320L)
            "left" -> performSwipe(w / 4, cy, (w * 3) / 4, cy, 300L)
            "right" -> performSwipe((w * 3) / 4, cy, w / 4, cy, 300L)
            else -> performSwipe(cx, cy + span / 2, cx, cy - span / 2, 320L)
        }
    }

    private fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Pair<Boolean, String> {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return ok to "swiped ($x1,$y1)->($x2,$y2)"
    }

    private fun launchPackage(pkg: String): Pair<Boolean, String> {
        if (pkg.isBlank()) return false to "Empty package name"
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return false to "Package not found: $pkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true to "Launched $pkg"
    }

    private fun launchAppByName(name: String): Pair<Boolean, String> {
        if (name.isBlank()) return false to "Empty app name"
        val query = name.lowercase()
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull {
            it.loadLabel(packageManager).toString().lowercase() == query
        } ?: apps.firstOrNull {
            it.loadLabel(packageManager).toString().lowercase().contains(query)
        } ?: return false to "App not found: $name"
        return launchPackage(match.activityInfo.packageName)
    }

    @Suppress("DEPRECATION")
    private fun readChecked(node: AccessibilityNodeInfo): Boolean = node.isChecked

    companion object {
        private val _instance = MutableStateFlow<GlideAccessibilityService?>(null)
        val instance: StateFlow<GlideAccessibilityService?> = _instance
    }
}
