package com.tvtouchbridge.server

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.view.MotionEvent
import com.tvtouchbridge.protocol.Protocol
import com.tvtouchbridge.shizuku.IInputInjector
import com.tvtouchbridge.shizuku.InputInjectorUserService
import rikka.shizuku.Shizuku

class ShizukuInputController(private val context: Context) {

    @Volatile
    private var injector: IInputInjector? = null

    @Volatile
    private var bound = false

    @Volatile
    private var currentDownTime = 0L

    var onStateChanged: (() -> Unit)? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, InputInjectorUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("input_injector")
            .debuggable(false)
            .version(Protocol.PROTOCOL_VERSION + 1)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            injector = IInputInjector.Stub.asInterface(service)
            bound = injector != null
            onStateChanged?.invoke()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            injector = null
            bound = false
            onStateChanged?.invoke()
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            bindServiceIfPossible()
        }
        onStateChanged?.invoke()
    }

    fun init() {
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            if (isPermitted()) {
                bindServiceIfPossible()
            }
        } catch (_: Throwable) {
        }
    }

    fun release() {
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            if (bound) {
                Shizuku.unbindUserService(userServiceArgs, connection, true)
            }
        } catch (_: Throwable) {
        } finally {
            injector = null
            bound = false
        }
    }

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isPermitted(): Boolean = try {
        isShizukuRunning() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun isReady(): Boolean = injector != null && isPermitted()

    fun requestPermission() {
        try {
            if (!isShizukuRunning()) return
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindServiceIfPossible()
            } else {
                Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION)
            }
        } catch (_: Throwable) {
        }
    }

    fun bindServiceIfPossible() {
        if (bound || !isPermitted()) return
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (_: Throwable) {
        }
    }

    fun getStatusText(): String = when {
        !isShizukuRunning() -> "Не запущен"
        !isPermitted() -> "Нет разрешения"
        injector == null -> "Подключение…"
        else -> {
            val nativeOk = try {
                injector?.isInputManagerAvailable == true
            } catch (_: Throwable) {
                false
            }
            if (nativeOk) "Активен (InputManager)" else "Активен (shell fallback)"
        }
    }

    fun handleTouch(
        action: String,
        actionIndex: Int,
        pointers: List<Protocol.TouchPointer>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val svc = injector ?: return false
        if (pointers.isEmpty()) return false

        val count = pointers.size
        val ids = IntArray(count) { pointers[it].id }
        val xs = FloatArray(count) { pointers[it].x * screenWidth }
        val ys = FloatArray(count) { pointers[it].y * screenHeight }

        val now = SystemClock.uptimeMillis()
        val motionAction = when (action) {
            Protocol.ACTION_DOWN -> {
                currentDownTime = now
                MotionEvent.ACTION_DOWN
            }
            Protocol.ACTION_POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (actionIndex.coerceIn(0, count - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            Protocol.ACTION_MOVE -> MotionEvent.ACTION_MOVE
            Protocol.ACTION_POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (actionIndex.coerceIn(0, count - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            Protocol.ACTION_UP -> MotionEvent.ACTION_UP
            Protocol.ACTION_CANCEL -> MotionEvent.ACTION_CANCEL
            else -> return false
        }

        return try {
            val ok = svc.injectMotion(motionAction, count, ids, xs, ys, currentDownTime, now)
            if (action == Protocol.ACTION_UP || action == Protocol.ACTION_CANCEL) {
                currentDownTime = 0L
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun tap(x: Float, y: Float): Boolean = try {
        injector?.injectTap(x, y) == true
    } catch (_: Throwable) {
        false
    }

    fun longPress(x: Float, y: Float, durationMs: Long = 700L): Boolean {
        val svc = injector ?: return false
        return try {
            val downTime = SystemClock.uptimeMillis()
            val downOk = svc.injectMotion(
                MotionEvent.ACTION_DOWN, 1, intArrayOf(0),
                floatArrayOf(x), floatArrayOf(y), downTime, downTime
            )
            if (!downOk) return false
            Thread.sleep(durationMs.coerceIn(450L, 1500L))
            val upOk = svc.injectMotion(
                MotionEvent.ACTION_UP, 1, intArrayOf(0),
                floatArrayOf(x), floatArrayOf(y), downTime, SystemClock.uptimeMillis()
            )
            upOk
        } catch (_: Throwable) {
            false
        }
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean = try {
        injector?.injectSwipe(x1, y1, x2, y2, durationMs) == true
    } catch (_: Throwable) {
        false
    }

    fun sendKey(keyCode: Int): Boolean = try {
        injector?.injectKeyEvent(keyCode) == true
    } catch (_: Throwable) {
        false
    }

    fun sendText(text: String): Boolean = try {
        injector?.injectText(text) == true
    } catch (_: Throwable) {
        false
    }

    fun grantProjectMediaPermission(packageName: String = context.packageName): Boolean = try {
        injector?.grantProjectMediaPermission(packageName) == true
    } catch (_: Throwable) {
        false
    }

    companion object {
        private const val REQ_SHIZUKU_PERMISSION = 4201
    }
}
