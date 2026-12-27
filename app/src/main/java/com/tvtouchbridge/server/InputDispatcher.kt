package com.tvtouchbridge.server

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import com.tvtouchbridge.protocol.Protocol
import kotlin.math.abs

class InputDispatcher(
    context: Context,
    val shizukuController: ShizukuInputController
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    var preferredMode: Protocol.InjectionMode = Protocol.InjectionMode.AUTO

    @Volatile
    private var cursorX = -1f
    @Volatile
    private var cursorY = -1f

    fun getActiveBackendName(): String {
        val shizukuReady = shizukuController.isReady()
        val a11yReady = TouchAccessibilityService.instance != null
        return when (preferredMode) {
            Protocol.InjectionMode.SHIZUKU -> if (shizukuReady) "SHIZUKU" else "NONE"
            Protocol.InjectionMode.ACCESSIBILITY -> if (a11yReady) "ACCESSIBILITY" else "NONE"
            Protocol.InjectionMode.AUTO -> when {
                shizukuReady -> "SHIZUKU"
                a11yReady -> "ACCESSIBILITY"
                else -> "NONE"
            }
        }
    }

    private fun shouldUseShizuku(): Boolean = when (preferredMode) {
        Protocol.InjectionMode.SHIZUKU -> shizukuController.isReady()
        Protocol.InjectionMode.ACCESSIBILITY -> false
        Protocol.InjectionMode.AUTO -> shizukuController.isReady()
    }

    fun dispatchTouch(
        action: String,
        actionIndex: Int,
        pointers: List<Protocol.TouchPointer>,
        screenWidth: Int,
        screenHeight: Int
    ) {
        // Не смешиваем Shizuku и AccessibilityService на одном жесте — это вызывало фантомные нажатия и лаги
        if (shouldUseShizuku()) {
            shizukuController.handleTouch(action, actionIndex, pointers, screenWidth, screenHeight)
            return
        }
        if (preferredMode != Protocol.InjectionMode.SHIZUKU) {
            TouchAccessibilityService.instance?.handleTouch(action, pointers, screenWidth, screenHeight)
        }
    }

    fun dispatchCursor(
        dx: Float,
        dy: Float,
        click: Boolean,
        longClick: Boolean,
        scrollX: Float = 0f,
        scrollY: Float = 0f,
        visible: Boolean,
        screenWidth: Int,
        screenHeight: Int
    ) {
        val wf = screenWidth.coerceAtLeast(100).toFloat()
        val hf = screenHeight.coerceAtLeast(100).toFloat()
        if (cursorX < 0f || cursorY < 0f) {
            cursorX = wf / 2f
            cursorY = hf / 2f
        }
        cursorX = (cursorX + dx).coerceIn(0f, wf - 1f)
        cursorY = (cursorY + dy).coerceIn(0f, hf - 1f)

        val useShizuku = shouldUseShizuku()
        val a11y = TouchAccessibilityService.instance

        // Обновляем визуальный курсор только если AccessibilityService реально подключён
        if (a11y != null) {
            a11y.setCursorPosition(cursorX, cursorY, visible)
        }

        val px = cursorX
        val py = cursorY

        if (click) {
            if (useShizuku) {
                shizukuController.tap(px, py)
            } else {
                a11y?.performTap(px, py, 40L)
            }
        } else if (longClick) {
            if (useShizuku) {
                shizukuController.longPress(px, py, 700L)
            } else {
                a11y?.performTap(px, py, 700L)
            }
        } else if (abs(scrollX) > 0.001f || abs(scrollY) > 0.001f) {
            val rawDeltaX = if (abs(scrollX) <= 2f) scrollX * wf * 1.8f else scrollX
            val rawDeltaY = if (abs(scrollY) <= 2f) scrollY * hf * 1.8f else scrollY
            val maxMoveX = wf * 0.6f
            val maxMoveY = hf * 0.6f
            val moveX = rawDeltaX.coerceIn(-maxMoveX, maxMoveX)
            val moveY = rawDeltaY.coerceIn(-maxMoveY, maxMoveY)

            val minX = wf * 0.12f
            val maxX = wf * 0.88f
            val minY = hf * 0.12f
            val maxY = hf * 0.88f
            var startX = px.coerceIn(minX, maxX)
            var startY = py.coerceIn(minY, maxY)
            var endX = startX - moveX
            var endY = startY - moveY
            if (endX < minX) {
                startX = (startX + (minX - endX)).coerceAtMost(maxX)
                endX = minX
            } else if (endX > maxX) {
                startX = (startX - (endX - maxX)).coerceAtLeast(minX)
                endX = maxX
            }
            if (endY < minY) {
                startY = (startY + (minY - endY)).coerceAtMost(maxY)
                endY = minY
            } else if (endY > maxY) {
                startY = (startY - (endY - maxY)).coerceAtLeast(minY)
                endY = maxY
            }

            if (useShizuku) {
                shizukuController.swipe(startX, startY, endX, endY, 200)
            } else {
                a11y?.performSwipe(startX, startY, endX, endY, 200L)
            }
        }
    }

    fun setCursorVisible(visible: Boolean) {
        TouchAccessibilityService.instance?.setCursorVisible(visible)
    }

    fun dispatchKey(keyName: String) {
        when (keyName) {
            "VOLUME_UP" -> {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_SHOW_UI
                )
                return
            }
            "VOLUME_DOWN" -> {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                return
            }
        }

        val keyCode = when (keyName) {
            "BACK" -> KeyEvent.KEYCODE_BACK
            "HOME" -> KeyEvent.KEYCODE_HOME
            "RECENTS" -> KeyEvent.KEYCODE_APP_SWITCH
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "DEL" -> KeyEvent.KEYCODE_DEL
            else -> null
        }

        if (shouldUseShizuku() && keyCode != null) {
            shizukuController.sendKey(keyCode)
            return
        }
        val a11y = TouchAccessibilityService.instance
        if (a11y != null && a11y.performGlobalKey(keyName)) return
        if (keyCode != null) {
            shizukuController.sendKey(keyCode)
        }
    }

    fun dispatchText(text: String) {
        if (text.isEmpty()) return
        if (shouldUseShizuku()) {
            shizukuController.sendText(text)
            return
        }
        TouchAccessibilityService.instance?.inputTextIntoFocusedField(text)
    }
}
