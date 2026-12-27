package com.tvtouchbridge.client

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.tvtouchbridge.databinding.ActivityRemoteControlBinding
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs
import kotlin.math.hypot

class RemoteControlActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityRemoteControlBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var host: String = ""
    private var controlPort: Int = Protocol.DEFAULT_CONTROL_PORT
    private var videoPort: Int = Protocol.DEFAULT_VIDEO_PORT
    private var audioPort: Int = Protocol.DEFAULT_AUDIO_PORT
    private var pinCode: String = ""
    @Volatile
    private var sessionToken: String? = null
    @Volatile
    private var authFailedReason: String? = null

    @Volatile
    private var controlSocket: Socket? = null
    @Volatile
    private var controlOut: DataOutputStream? = null
    @Volatile
    private var videoSocket: Socket? = null
    @Volatile
    private var videoDecoder: H264VideoDecoder? = null
    @Volatile
    private var audioSocket: Socket? = null
    private var audioPlayer: PcmAudioPlayer? = null
    private var audioJob: Job? = null
    @Volatile
    private var audioEnabled: Boolean = false

    @Volatile
    private var tvWidth: Int = 1920
    @Volatile
    private var tvHeight: Int = 1080
    @Volatile
    private var videoWidth: Int = 0
    @Volatile
    private var videoHeight: Int = 0
    @Volatile
    private var activeBackend: String = "—"
    @Volatile
    private var currentInjectionMode: Protocol.InjectionMode = Protocol.InjectionMode.AUTO
    @Volatile
    private var touchpadMode: Boolean = false
    @Volatile
    private var tvStreaming: Boolean = false

    private var pingJob: Job? = null
    private var lastTouchMoveSentAt = 0L

    // Состояние тачпада
    private val uiHandler = Handler(Looper.getMainLooper())
    private var padTouchSlopPx = 24f
    private var padDownX = 0f
    private var padDownY = 0f
    private var padLastX = 0f
    private var padLastY = 0f
    private var padDownTime = 0L
    private var padMoved = false
    private var padLongPressFired = false
    private var padTwoFingerScroll = false
    private var padLastScrollX = 0f
    private var padLastScrollY = 0f
    private var padScrollAccX = 0f
    private var padScrollAccY = 0f
    private var lastScrollSentAt = 0L
    private val padLongPressRunnable = Runnable {
        if (!padMoved && !padTwoFingerScroll && !padLongPressFired) {
            padLongPressFired = true
            sendJson(Protocol.cursorMessage(longClick = true, cursorVisible = true))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteControlBinding.inflate(layoutInflater)
        setContentView(binding.root)
        padTouchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat().coerceAtLeast(16f)
        hideSystemBars()

        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        controlPort = intent.getIntExtra(EXTRA_CONTROL_PORT, Protocol.DEFAULT_CONTROL_PORT)
        pinCode = intent.getStringExtra(EXTRA_PIN).orEmpty()
        touchpadMode = intent.getBooleanExtra(EXTRA_START_TOUCHPAD, false)

        if (host.isEmpty()) {
            finish()
            return
        }

        binding.surfaceView.holder.addCallback(this)
        binding.videoContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updateVideoSurfaceSize()
            }
        }
        updateModeUi()
        setupControls()
        setupTouchListeners()
        updateVideoSurfaceSize()

        // Всегда пробуем подключиться сразу: избранные телефоны проходят без PIN
        connectControlChannel()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupControls() {
        binding.btnToggleToolbar.setOnClickListener {
            setToolbarVisible(binding.toolbarPanel.visibility != View.VISIBLE)
        }
        binding.btnHideToolbar.setOnClickListener {
            setToolbarVisible(false)
        }
        binding.btnShowToolbar.setOnClickListener {
            setToolbarVisible(true)
        }

        binding.btnSwitchMode.setOnClickListener {
            touchpadMode = !touchpadMode
            updateModeUi()
            sendJson(Protocol.configMessage(cursorVisible = touchpadMode))
            if (!touchpadMode) {
                sendJson(JSONObject().put("type", Protocol.MSG_REQUEST_KEYFRAME))
            }
        }

        binding.btnBack.setOnClickListener { sendJson(Protocol.keyMessage("BACK")) }
        binding.btnHome.setOnClickListener { sendJson(Protocol.keyMessage("HOME")) }
        binding.btnRecents.setOnClickListener { sendJson(Protocol.keyMessage("RECENTS")) }
        binding.btnVolDown.setOnClickListener { sendJson(Protocol.keyMessage("VOLUME_DOWN")) }
        binding.btnVolUp.setOnClickListener { sendJson(Protocol.keyMessage("VOLUME_UP")) }
        binding.btnToggleAudio.setOnClickListener {
            audioEnabled = !audioEnabled
            binding.btnToggleAudio.text = if (audioEnabled) "🔊 Звук" else "🔇 Звук"
            if (audioEnabled) {
                connectAudioChannel()
            } else {
                stopAudioChannel()
            }
        }
        binding.btnKeyboard.setOnClickListener { showTextInputDialog() }
        binding.btnBackend.setOnClickListener { showBackendDialog() }
        binding.btnDisconnect.setOnClickListener { finish() }
    }

    private fun setToolbarVisible(visible: Boolean) {
        binding.toolbarPanel.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnShowToolbar.visibility = if (visible) View.GONE else View.VISIBLE
        binding.btnToggleToolbar.text = if (visible) "Скрыть" else "Панель"
    }

    private fun updateModeUi() {
        if (touchpadMode) {
            binding.touchOverlay.visibility = View.GONE
            binding.touchpadView.visibility = View.VISIBLE
            binding.btnSwitchMode.text = "Экран ТВ"
            binding.tvVideoHint.visibility = View.GONE
        } else {
            binding.touchpadView.visibility = View.GONE
            binding.touchOverlay.visibility = View.VISIBLE
            binding.btnSwitchMode.text = "Тачпад"
            binding.tvVideoHint.visibility = if (tvStreaming) View.GONE else View.VISIBLE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchListeners() {
        // Режим полноценного сенсорного экрана (маппинг координат с учётом letterbox/pillarbox)
        binding.touchOverlay.setOnTouchListener { view, event ->
            val actionMasked = event.actionMasked
            val actionStr = when (actionMasked) {
                MotionEvent.ACTION_DOWN -> Protocol.ACTION_DOWN
                MotionEvent.ACTION_POINTER_DOWN -> Protocol.ACTION_POINTER_DOWN
                MotionEvent.ACTION_MOVE -> Protocol.ACTION_MOVE
                MotionEvent.ACTION_POINTER_UP -> Protocol.ACTION_POINTER_UP
                MotionEvent.ACTION_UP -> Protocol.ACTION_UP
                MotionEvent.ACTION_CANCEL -> Protocol.ACTION_CANCEL
                else -> return@setOnTouchListener false
            }

            // Лёгкий троттлинг MOVE (~60 Гц) чтобы не перегружать канал
            val now = System.currentTimeMillis()
            if (actionMasked == MotionEvent.ACTION_MOVE && now - lastTouchMoveSentAt < 14L) {
                return@setOnTouchListener true
            }
            if (actionMasked == MotionEvent.ACTION_MOVE) {
                lastTouchMoveSentAt = now
            }

            val pointers = ArrayList<Protocol.TouchPointer>(event.pointerCount)
            for (i in 0 until event.pointerCount) {
                val (nx, ny) = mapToNormalizedTvPoint(
                    view.width.toFloat(),
                    view.height.toFloat(),
                    event.getX(i),
                    event.getY(i)
                )
                pointers.add(Protocol.TouchPointer(event.getPointerId(i), nx, ny))
            }

            sendJson(
                Protocol.touchMessage(
                    action = actionStr,
                    pointers = pointers,
                    actionIndex = event.actionIndex,
                    downTime = event.downTime,
                    eventTime = event.eventTime
                )
            )
            true
        }

        // Режим тачпада (относительный курсор + тап + долгое нажатие + прокрутка двумя пальцами)
        binding.touchpadView.setOnTouchListener { padView, event ->
            val minChunkPx = 38f * resources.displayMetrics.density
            val minFlushPx = 12f * resources.displayMetrics.density

            fun sendAccumulatedScroll(force: Boolean) {
                val dist = hypot(padScrollAccX, padScrollAccY)
                val now = System.currentTimeMillis()
                val readyByChunk = dist >= minChunkPx && now - lastScrollSentAt >= 230L
                val readyByFlush = force && dist >= minFlushPx
                if (!readyByChunk && !readyByFlush) return

                var sx = -padScrollAccX / padView.width.coerceAtLeast(1).toFloat()
                var sy = -padScrollAccY / padView.height.coerceAtLeast(1).toFloat()
                // Лёгкая привязка к доминирующей оси для ровной прокрутки списков/каруселей ТВ
                if (abs(sx) > abs(sy) * 1.35f) {
                    sy = 0f
                } else if (abs(sy) > abs(sx) * 1.35f) {
                    sx = 0f
                }
                padScrollAccX = 0f
                padScrollAccY = 0f
                lastScrollSentAt = now
                if (abs(sx) > 0.001f || abs(sy) > 0.001f) {
                    sendJson(Protocol.cursorMessage(scrollX = sx, scrollY = sy, cursorVisible = true))
                }
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    uiHandler.removeCallbacks(padLongPressRunnable)
                    padDownX = event.x
                    padDownY = event.y
                    padLastX = event.x
                    padLastY = event.y
                    padDownTime = System.currentTimeMillis()
                    padMoved = false
                    padLongPressFired = false
                    padTwoFingerScroll = false
                    padScrollAccX = 0f
                    padScrollAccY = 0f
                    uiHandler.postDelayed(padLongPressRunnable, 450L)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        uiHandler.removeCallbacks(padLongPressRunnable)
                        padTwoFingerScroll = true
                        padMoved = true
                        padScrollAccX = 0f
                        padScrollAccY = 0f
                        padLastScrollX = (event.getX(0) + event.getX(1)) / 2f
                        padLastScrollY = (event.getY(0) + event.getY(1)) / 2f
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (padTwoFingerScroll) {
                        if (event.pointerCount >= 2) {
                            val avgX = (event.getX(0) + event.getX(1)) / 2f
                            val avgY = (event.getY(0) + event.getY(1)) / 2f
                            padScrollAccX += avgX - padLastScrollX
                            padScrollAccY += avgY - padLastScrollY
                            padLastScrollX = avgX
                            padLastScrollY = avgY
                            sendAccumulatedScroll(force = false)
                        }
                    } else if (event.pointerCount == 1) {
                        val dx = (event.x - padLastX) * 1.9f
                        val dy = (event.y - padLastY) * 1.9f
                        padLastX = event.x
                        padLastY = event.y
                        if (hypot(event.x - padDownX, event.y - padDownY) > padTouchSlopPx) {
                            padMoved = true
                            uiHandler.removeCallbacks(padLongPressRunnable)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastTouchMoveSentAt >= 16L && (abs(dx) > 0.5f || abs(dy) > 0.5f)) {
                            lastTouchMoveSentAt = now
                            sendJson(Protocol.cursorMessage(dx = dx, dy = dy, cursorVisible = true))
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (padTwoFingerScroll && event.pointerCount <= 2) {
                        sendAccumulatedScroll(force = true)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    uiHandler.removeCallbacks(padLongPressRunnable)
                    if (padTwoFingerScroll) {
                        sendAccumulatedScroll(force = true)
                    } else {
                        val elapsed = System.currentTimeMillis() - padDownTime
                        if (!padLongPressFired && !padMoved) {
                            if (elapsed >= 450L) {
                                sendJson(Protocol.cursorMessage(longClick = true, cursorVisible = true))
                            } else {
                                sendJson(Protocol.cursorMessage(click = true, cursorVisible = true))
                            }
                        }
                    }
                    padTwoFingerScroll = false
                    padScrollAccX = 0f
                    padScrollAccY = 0f
                }
                MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(padLongPressRunnable)
                    padTwoFingerScroll = false
                    padScrollAccX = 0f
                    padScrollAccY = 0f
                }
            }
            true
        }
    }

    private fun getEffectiveVideoAspect(): Float {
        val w = if (videoWidth > 0 && videoHeight > 0) videoWidth else tvWidth
        val h = if (videoWidth > 0 && videoHeight > 0) videoHeight else tvHeight
        return w.coerceAtLeast(1).toFloat() / h.coerceAtLeast(1).toFloat()
    }

    private fun updateVideoSurfaceSize() {
        val containerW = binding.videoContainer.width
        val containerH = binding.videoContainer.height
        if (containerW <= 0 || containerH <= 0) return

        val videoAspect = getEffectiveVideoAspect()
        val containerAspect = containerW.toFloat() / containerH.toFloat()

        val targetW: Int
        val targetH: Int
        if (containerAspect > videoAspect) {
            // Pillarbox (чёрные полосы слева и справа)
            targetH = containerH
            targetW = (containerH * videoAspect).toInt().coerceAtLeast(1)
        } else {
            // Letterbox (чёрные полосы сверху и снизу)
            targetW = containerW
            targetH = (containerW / videoAspect).toInt().coerceAtLeast(1)
        }

        val lp = binding.surfaceView.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER)) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            binding.surfaceView.layoutParams = lp
        }
    }

    private fun mapToNormalizedTvPoint(
        viewW: Float,
        viewH: Float,
        x: Float,
        y: Float
    ): Pair<Float, Float> {
        if (viewW <= 0f || viewH <= 0f) {
            return 0f to 0f
        }
        val tvAspect = getEffectiveVideoAspect()
        val viewAspect = viewW / viewH
        val drawW: Float
        val drawH: Float
        val offsetX: Float
        val offsetY: Float
        if (viewAspect > tvAspect) {
            // Pillarbox (чёрные полосы слева и справа)
            drawH = viewH
            drawW = viewH * tvAspect
            offsetX = (viewW - drawW) / 2f
            offsetY = 0f
        } else {
            // Letterbox (чёрные полосы сверху и снизу)
            drawW = viewW
            drawH = viewW / tvAspect
            offsetX = 0f
            offsetY = (viewH - drawH) / 2f
        }
        val nx = ((x - offsetX) / drawW).coerceIn(0f, 1f)
        val ny = ((y - offsetY) / drawH).coerceIn(0f, 1f)
        return nx to ny
    }

    private fun connectControlChannel() {
        scope.launch {
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, controlPort), 5000)
                socket.tcpNoDelay = true
                controlSocket = socket

                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                controlOut = out

                Protocol.writeJson(
                    out,
                    JSONObject()
                        .put("type", Protocol.MSG_HELLO)
                        .put("deviceId", com.tvtouchbridge.TvTouchApp.getOrCreateClientDeviceId(this@RemoteControlActivity))
                        .put("deviceName", NetworkUtils.getDeviceDisplayName())
                        .put("pin", pinCode)
                )

                while (isActive && !socket.isClosed) {
                    val msg = Protocol.readJson(input)
                    handleServerMessage(msg)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && authFailedReason == null) {
                        Toast.makeText(
                            this@RemoteControlActivity,
                            "Соединение потеряно: ${e.message ?: "ошибка сети"}",
                            Toast.LENGTH_SHORT
                        ).show()
                        finish()
                    }
                }
            }
        }
    }

    private fun handleServerMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            Protocol.MSG_WELCOME -> {
                tvWidth = msg.optInt("screenWidth", 1920).coerceAtLeast(1)
                tvHeight = msg.optInt("screenHeight", 1080).coerceAtLeast(1)
                videoPort = msg.optInt("videoPort", Protocol.DEFAULT_VIDEO_PORT)
                audioPort = msg.optInt("audioPort", Protocol.DEFAULT_AUDIO_PORT)
                tvStreaming = msg.optBoolean("streaming", false)
                activeBackend = msg.optString("activeBackend", "NONE")
                currentInjectionMode = Protocol.InjectionMode.fromId(msg.optString("injectionMode"))
                runOnUiThread {
                    updateStatusBadge(null)
                    updateModeUi()
                    updateVideoSurfaceSize()
                }
            }
            Protocol.MSG_AUTH_OK -> {
                authFailedReason = null
                sessionToken = msg.optString("sessionToken", "")
                if (touchpadMode) {
                    sendJson(Protocol.configMessage(cursorVisible = true))
                }
                startPingLoop()
                connectVideoChannel()
                if (audioEnabled) {
                    connectAudioChannel()
                }
            }
            Protocol.MSG_AUTH_FAILED -> {
                val reason = msg.optString("reason", "Неверный PIN-код")
                authFailedReason = reason
                try {
                    controlSocket?.close()
                } catch (_: Throwable) {
                }
                runOnUiThread {
                    if (!isFinishing) {
                        promptPinAndConnect(reason)
                    }
                }
            }
            Protocol.MSG_STATUS -> {
                tvWidth = msg.optInt("screenWidth", tvWidth).coerceAtLeast(1)
                tvHeight = msg.optInt("screenHeight", tvHeight).coerceAtLeast(1)
                tvStreaming = msg.optBoolean("streaming", tvStreaming)
                activeBackend = msg.optString("activeBackend", activeBackend)
                currentInjectionMode = Protocol.InjectionMode.fromId(msg.optString("injectionMode"))
                runOnUiThread {
                    updateStatusBadge(null)
                    updateModeUi()
                    updateVideoSurfaceSize()
                }
            }
            Protocol.MSG_PONG -> {
                val ts = msg.optLong("ts", 0L)
                val rtt = if (ts > 0L) System.currentTimeMillis() - ts else null
                runOnUiThread { updateStatusBadge(rtt) }
            }
        }
    }

    private fun promptPinAndConnect(message: String) {
        val input = EditText(this).apply {
            hint = "4-значный PIN с экрана ТВ"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
        }
        AlertDialog.Builder(this)
            .setTitle("Авторизация по PIN-коду")
            .setMessage(message)
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Подключить") { _, _ ->
                pinCode = input.text?.toString()?.trim().orEmpty()
                authFailedReason = null
                com.tvtouchbridge.TvTouchApp.prefs(this)
                    .edit()
                    .putString(com.tvtouchbridge.TvTouchApp.KEY_LAST_PIN, pinCode)
                    .apply()
                connectControlChannel()
            }
            .setNegativeButton("Отмена") { _, _ -> finish() }
            .show()
    }

    private fun connectVideoChannel() {
        val token = sessionToken ?: return
        scope.launch {
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, videoPort), 5000)
                socket.tcpNoDelay = true
                socket.receiveBufferSize = 256 * 1024
                videoSocket = socket

                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val tokenBytes = token.toByteArray(Charsets.UTF_8)
                out.writeInt(tokenBytes.size)
                out.write(tokenBytes)
                out.flush()

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
                while (isActive && !socket.isClosed) {
                    val frameType = input.readByte()
                    when (frameType) {
                        Protocol.VIDEO_FRAME_META -> {
                            val w = input.readInt()
                            val h = input.readInt()
                            @Suppress("UNUSED_VARIABLE")
                            val fps = input.readInt()
                            tvStreaming = true
                            videoWidth = w
                            videoHeight = h
                            videoDecoder?.configure(w, h)
                            runOnUiThread {
                                updateModeUi()
                                updateVideoSurfaceSize()
                            }
                        }
                        Protocol.VIDEO_FRAME_DATA -> {
                            val flags = input.readByte().toInt() and 0xFF
                            val ptsUs = input.readLong()
                            val size = input.readInt()
                            if (size in 1..(8 * 1024 * 1024)) {
                                val data = ByteArray(size)
                                input.readFully(data)
                                videoDecoder?.decodeFrame(flags, ptsUs, data)
                            }
                        }
                        else -> break
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                sendJson(
                    JSONObject()
                        .put("type", Protocol.MSG_PING)
                        .put("ts", System.currentTimeMillis())
                )
                delay(2000L)
            }
        }
    }

    private fun sendJson(json: JSONObject) {
        val out = controlOut ?: return
        scope.launch {
            try {
                Protocol.writeJson(out, json)
            } catch (_: Throwable) {
            }
        }
    }

    private fun updateStatusBadge(rttMs: Long?) {
        val pingPart = if (rttMs != null) " · ${rttMs} мс" else ""
        binding.tvStatusMini.text = "$activeBackend$pingPart"
    }

    private fun showTextInputDialog() {
        val input = EditText(this).apply {
            hint = "Введите текст для отправки на ТВ"
        }
        AlertDialog.Builder(this)
            .setTitle("Отправить текст на ТВ")
            .setView(input)
            .setPositiveButton("Отправить") { _, _ ->
                val text = input.text?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    sendJson(Protocol.textMessage(text))
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showBackendDialog() {
        val modes = Protocol.InjectionMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val currentIdx = modes.indexOf(currentInjectionMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Способ инъекции нажатий на ТВ")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = modes[which]
                currentInjectionMode = chosen
                sendJson(Protocol.configMessage(injectionMode = chosen))
                dialog.dismiss()
            }
            .show()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        videoDecoder = H264VideoDecoder(holder.surface)
        sendJson(JSONObject().put("type", Protocol.MSG_REQUEST_KEYFRAME))
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder?.release()
        videoDecoder = null
    }

    private fun connectAudioChannel() {
        val token = sessionToken ?: return
        stopAudioChannel()
        val player = PcmAudioPlayer()
        audioPlayer = player
        audioJob = scope.launch {
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, audioPort), 5000)
                socket.tcpNoDelay = true
                socket.receiveBufferSize = 64 * 1024
                audioSocket = socket

                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val tokenBytes = token.toByteArray(Charsets.UTF_8)
                out.writeInt(tokenBytes.size)
                out.write(tokenBytes)
                out.flush()

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 32 * 1024))
                while (isActive && !socket.isClosed && audioEnabled) {
                    val frameType = input.readByte()
                    when (frameType) {
                        Protocol.AUDIO_FRAME_META -> {
                            val sr = input.readInt()
                            val ch = input.readInt()
                            player.configure(sr, ch)
                        }
                        Protocol.AUDIO_FRAME_DATA -> {
                            val size = input.readInt()
                            if (size in 1..(256 * 1024)) {
                                val data = ByteArray(size)
                                input.readFully(data)
                                player.write(data, size)
                            }
                        }
                        else -> break
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopAudioChannel() {
        audioJob?.cancel()
        audioJob = null
        try {
            audioSocket?.close()
        } catch (_: Throwable) {
        }
        audioSocket = null
        audioPlayer?.release()
        audioPlayer = null
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(padLongPressRunnable)
        pingJob?.cancel()
        stopAudioChannel()
        try {
            controlSocket?.close()
            videoSocket?.close()
        } catch (_: Throwable) {
        }
        videoDecoder?.release()
        videoDecoder = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_CONTROL_PORT = "extra_control_port"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_START_TOUCHPAD = "extra_start_touchpad"
    }
}
