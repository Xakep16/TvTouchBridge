package com.tvtouchbridge.server

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import com.tvtouchbridge.protocol.Protocol

class InputDispatcher(
    context: Context,
    val shizukuController: ShizukuInputController
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    var preferredMode: Protocol.InjectionMode = Protocol.InjectionMode.AUTO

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
        if (shouldUseShizuku()) {
            if (shizukuController.handleTouch(action, actionIndex, pointers, screenWidth, screenHeight)) {
                return
            }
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
        scrollY: Float,
        visible: Boolean
    ) {
        val a11y = TouchAccessibilityService.instance
        val pos = if (a11y != null) {
            a11y.moveCursor(dx, dy, visible)
        } else {
            return
        }

        if (click) {
            if (shouldUseShizuku() && shizukuController.tap(pos.x, pos.y)) return
            a11y.performTap(pos.x, pos.y, 40L)
        } else if (longClick) {
            a11y.performTap(pos.x, pos.y, 550L)
        } else if (kotlin.math.abs(scrollY) > 1f) {
            val startY = pos.y
            val endY = (pos.y - scrollY).coerceAtLeast(10f)
            if (shouldUseShizuku() && shizukuController.swipe(pos.x, startY, pos.x, endY, 160)) return
            a11y.performSwipe(pos.x, startY, pos.x, endY, 160L)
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

        if (shouldUseShizuku() && keyCode != null && shizukuController.sendKey(keyCode)) {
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
        if (shouldUseShizuku() && shizukuController.sendText(text)) return
        TouchAccessibilityService.instance?.inputTextIntoFocusedField(text)
    }
}
