package com.tvtouchbridge.server

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.tvtouchbridge.protocol.Protocol
import kotlin.math.hypot

class TouchAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var cursorView: CursorOverlayView? = null
    private var cursorParams: WindowManager.LayoutParams? = null

    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorVisible = false

    // Состояние для реального перетаскивания и мультитач-жестов
    private val activePointerPaths = mutableMapOf<Int, MutableList<PointF>>()
    private var gestureStartTime = 0L
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastStrokePoint: PointF? = null
    private var lastStrokeTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = resources.displayMetrics
        cursorX = metrics.widthPixels / 2f
        cursorY = metrics.heightPixels / 2f
        onAvailabilityChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        removeCursorOverlay()
        if (instance === this) {
            instance = null
        }
        onAvailabilityChanged?.invoke(false)
        super.onDestroy()
    }

    fun getScreenSize(): Pair<Int, Int> {
        val wm = windowManager ?: return resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }

    fun handleTouch(
        action: String,
        pointers: List<Protocol.TouchPointer>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (pointers.isEmpty()) return false
        val maxW = (screenWidth - 1).coerceAtLeast(1).toFloat()
        val maxH = (screenHeight - 1).coerceAtLeast(1).toFloat()

        mainHandler.post {
            when (action) {
                Protocol.ACTION_DOWN -> {
                    activePointerPaths.clear()
                    activeStroke = null
                    gestureStartTime = System.currentTimeMillis()
                    val p = pointers[0]
                    val pt = PointF((p.x * maxW).coerceIn(0f, maxW), (p.y * maxH).coerceIn(0f, maxH))
                    activePointerPaths[p.id] = mutableListOf(pt)
                    lastStrokePoint = pt
                    lastStrokeTime = gestureStartTime
                    // Для одиночного касания начинаем continuing stroke (Android 8+)
                    val path = Path().apply { moveTo(pt.x, pt.y) }
                    activeStroke = GestureDescription.StrokeDescription(path, 0, 16, true)
                    dispatchSafe(activeStroke)
                }

                Protocol.ACTION_POINTER_DOWN -> {
                    // Переключаемся на режим накопления мультитач-жеста (dispatch при UP)
                    activeStroke = null
                    for (p in pointers) {
                        val pt = PointF((p.x * maxW).coerceIn(0f, maxW), (p.y * maxH).coerceIn(0f, maxH))
                        activePointerPaths.getOrPut(p.id) { mutableListOf() }.add(pt)
                    }
                }

                Protocol.ACTION_MOVE -> {
                    for (p in pointers) {
                        val pt = PointF((p.x * maxW).coerceIn(0f, maxW), (p.y * maxH).coerceIn(0f, maxH))
                        activePointerPaths.getOrPut(p.id) { mutableListOf() }.add(pt)
                    }
                    // В режиме одного пальца отправляем продолжение линии в реальном времени
                    if (pointers.size == 1 && activePointerPaths.size == 1) {
                        val p = pointers[0]
                        val nextPt = PointF((p.x * maxW).coerceIn(0f, maxW), (p.y * maxH).coerceIn(0f, maxH))
                        val prev = lastStrokePoint
                        val stroke = activeStroke
                        val now = System.currentTimeMillis()
                        if (stroke != null && prev != null && (now - lastStrokeTime >= 24 || hypot(nextPt.x - prev.x, nextPt.y - prev.y) >= 12f)) {
                            val segment = Path().apply {
                                moveTo(prev.x, prev.y)
                                lineTo(nextPt.x, nextPt.y)
                            }
                            val dur = (now - lastStrokeTime).coerceIn(16L, 60L)
                            try {
                                val nextStroke = stroke.continueStroke(segment, 0, dur, true)
                                activeStroke = nextStroke
                                lastStrokePoint = nextPt
                                lastStrokeTime = now
                                dispatchSafe(nextStroke)
                            } catch (_: Throwable) {
                                activeStroke = null
                            }
                        }
                    }
                }

                Protocol.ACTION_UP, Protocol.ACTION_CANCEL -> {
                    val stroke = activeStroke
                    val prev = lastStrokePoint
                    if (stroke != null && prev != null && activePointerPaths.size == 1) {
                        val p = pointers[0]
                        val endPt = PointF((p.x * maxW).coerceIn(0f, maxW), (p.y * maxH).coerceIn(0f, maxH))
                        val segment = Path().apply {
                            moveTo(prev.x, prev.y)
                            lineTo(endPt.x, endPt.y)
                        }
                        try {
                            val endStroke = stroke.continueStroke(segment, 0, 16, false)
                            dispatchSafe(endStroke)
                        } catch (_: Throwable) {
                            dispatchMultiTouchPaths()
                        }
                    } else {
                        // Мультитач (например pinch-to-zoom) или fallback
                        dispatchMultiTouchPaths()
                    }
                    activeStroke = null
                    lastStrokePoint = null
                    activePointerPaths.clear()
                }
            }
        }
        return true
    }

    private fun dispatchMultiTouchPaths() {
        if (activePointerPaths.isEmpty()) return
        val builder = GestureDescription.Builder()
        val elapsed = (System.currentTimeMillis() - gestureStartTime).coerceIn(40L, 1200L)
        var added = 0
        for ((_, pts) in activePointerPaths) {
            if (pts.isEmpty()) continue
            val path = Path().apply {
                moveTo(pts.first().x, pts.first().y)
                if (pts.size == 1) {
                    lineTo(pts.first().x + 0.5f, pts.first().y + 0.5f)
                } else {
                    for (i in 1 until pts.size) {
                        lineTo(pts[i].x, pts[i].y)
                    }
                }
            }
            try {
                builder.addStroke(GestureDescription.StrokeDescription(path, 0, elapsed))
                added++
            } catch (_: Throwable) {
            }
        }
        if (added > 0) {
            try {
                dispatchGesture(builder.build(), null, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dispatchSafe(stroke: GestureDescription.StrokeDescription?) {
        if (stroke == null) return
        try {
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
        }
    }

    fun performTap(x: Float, y: Float, durationMs: Long = 35L): Boolean {
        val (w, h) = getScreenSize()
        val px = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val py = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val path = Path().apply {
            moveTo(px, py)
            lineTo(px + 0.5f, py + 0.5f)
        }
        return try {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 220L): Boolean {
        val (w, h) = getScreenSize()
        val maxW = (w - 1).coerceAtLeast(1).toFloat()
        val maxH = (h - 1).coerceAtLeast(1).toFloat()
        val path = Path().apply {
            moveTo(x1.coerceIn(1f, maxW), y1.coerceIn(1f, maxH))
            lineTo(x2.coerceIn(1f, maxW), y2.coerceIn(1f, maxH))
        }
        return try {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(20L, 1500L)))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    fun moveCursor(dx: Float, dy: Float, visible: Boolean): PointF {
        val (w, h) = getScreenSize()
        cursorX = (cursorX + dx).coerceIn(0f, (w - 1).coerceAtLeast(1).toFloat())
        cursorY = (cursorY + dy).coerceIn(0f, (h - 1).coerceAtLeast(1).toFloat())
        setCursorVisible(visible)
        mainHandler.post { updateCursorPosition() }
        return PointF(cursorX, cursorY)
    }

    fun getCursorPosition(): PointF = PointF(cursorX, cursorY)

    fun setCursorVisible(visible: Boolean) {
        if (cursorVisible == visible && cursorView != null) return
        cursorVisible = visible
        mainHandler.post {
            if (visible) {
                ensureCursorOverlay()
                cursorView?.visibility = View.VISIBLE
                updateCursorPosition()
            } else {
                cursorView?.visibility = View.GONE
            }
        }
    }

    private fun ensureCursorOverlay() {
        if (cursorView != null) return
        val wm = windowManager ?: return
        val sizePx = (28 * resources.displayMetrics.density).toInt()
        val view = CursorOverlayView(this)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cursorX.toInt() - sizePx / 2
            y = cursorY.toInt() - sizePx / 2
        }
        try {
            wm.addView(view, params)
            cursorView = view
            cursorParams = params
        } catch (_: Throwable) {
        }
    }

    private fun updateCursorPosition() {
        val view = cursorView ?: return
        val params = cursorParams ?: return
        val wm = windowManager ?: return
        val half = params.width / 2
        params.x = cursorX.toInt() - half
        params.y = cursorY.toInt() - half
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private fun removeCursorOverlay() {
        val view = cursorView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
        }
        cursorView = null
        cursorParams = null
    }

    fun performGlobalKey(keyName: String): Boolean = when (keyName) {
        "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        else -> false
    }

    fun inputTextIntoFocusedField(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val existing = focused.text?.toString().orEmpty()
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private class CursorOverlayView(service: TouchAccessibilityService) : View(service) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 79, 140, 255)
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
        }
    }

    companion object {
        @Volatile
        var instance: TouchAccessibilityService? = null
            private set

        var onAvailabilityChanged: ((Boolean) -> Unit)? = null
    }
}
