package com.tvtouchbridge.shizuku

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Запускается внутри привилегированного процесса Shizuku (shell uid 2000 или root uid 0).
 * Использует InputManager.injectInputEvent для мгновенной инъекции мультитач-событий,
 * с резервным fallback на системную утилиту `input` если ROM блокирует рефлексию.
 */
class InputInjectorUserService : IInputInjector.Stub() {

    private var inputManagerInstance: Any? = null
    private var injectMethod: Method? = null
    private var initialized = false

    @SuppressLint("PrivateApi")
    private fun ensureInputManager(): Boolean {
        if (initialized) return injectMethod != null
        initialized = true
        return try {
            val imClass = Class.forName("android.hardware.input.InputManager")
            val getInstance = imClass.getMethod("getInstance")
            inputManagerInstance = getInstance.invoke(null)
            injectMethod = imClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            injectMethod != null
        } catch (_: Throwable) {
            try {
                // Android 14+ fallback: InputManagerGlobal
                val imgClass = Class.forName("android.hardware.input.InputManagerGlobal")
                val getInstance = imgClass.getMethod("getInstance")
                inputManagerInstance = getInstance.invoke(null)
                injectMethod = imgClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                injectMethod != null
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    override fun isInputManagerAvailable(): Boolean = ensureInputManager()

    override fun injectMotion(
        action: Int,
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        downTime: Long,
        eventTime: Long
    ): Boolean {
        if (pointerCount <= 0) return false
        if (!ensureInputManager()) return false

        return try {
            val props = Array(pointerCount) { i ->
                MotionEvent.PointerProperties().apply {
                    id = pointerIds[i]
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(pointerCount) { i ->
                MotionEvent.PointerCoords().apply {
                    x = xs[i]
                    y = ys[i]
                    pressure = 1.0f
                    size = 1.0f
                }
            }
            val now = SystemClock.uptimeMillis()
            val dt = if (downTime > 0L) downTime else now
            val et = if (eventTime > 0L) eventTime else now

            val event = MotionEvent.obtain(
                dt,
                et,
                action,
                pointerCount,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            val result = injectMethod?.invoke(inputManagerInstance, event, INJECT_MODE_ASYNC) as? Boolean ?: false
            event.recycle()
            result
        } catch (_: Throwable) {
            false
        }
    }

    override fun injectTap(x: Float, y: Float): Boolean {
        if (ensureInputManager()) {
            val now = SystemClock.uptimeMillis()
            val down = injectMotion(
                MotionEvent.ACTION_DOWN, 1, intArrayOf(0), floatArrayOf(x), floatArrayOf(y), now, now
            )
            val up = injectMotion(
                MotionEvent.ACTION_UP, 1, intArrayOf(0), floatArrayOf(x), floatArrayOf(y), now, now + 20
            )
            if (down && up) return true
        }
        return runShell("input", "tap", x.toInt().toString(), y.toInt().toString())
    }

    override fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
        return runShell(
            "input", "swipe",
            x1.toInt().toString(),
            y1.toInt().toString(),
            x2.toInt().toString(),
            y2.toInt().toString(),
            durationMs.coerceAtLeast(16).toString()
        )
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (ensureInputManager()) {
            try {
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
                val up = KeyEvent(now, now + 15, KeyEvent.ACTION_UP, keyCode, 0)
                injectMethod?.invoke(inputManagerInstance, down, INJECT_MODE_ASYNC)
                injectMethod?.invoke(inputManagerInstance, up, INJECT_MODE_ASYNC)
                return true
            } catch (_: Throwable) {
            }
        }
        return runShell("input", "keyevent", keyCode.toString())
    }

    override fun injectText(text: String): Boolean {
        // В shell `input text` пробелы кодируются как %s
        val escaped = text.replace(" ", "%s")
        return runShell("input", "text", escaped)
    }

    private fun runShell(vararg cmd: String): Boolean = try {
        val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        process.waitFor() == 0
    } catch (_: Throwable) {
        false
    }

    companion object {
        private const val INJECT_MODE_ASYNC = 0
    }
}
