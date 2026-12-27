package com.tvtouchbridge.server

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.tvtouchbridge.R
import com.tvtouchbridge.TvTouchApp
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.network.NsdHelper
import com.tvtouchbridge.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.random.Random

class TvServerService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): TvServerService = this@TvServerService
    }

    data class TrustedDevice(
        val id: String,
        val name: String,
        val addedAt: Long
    )

    data class ServerState(
        val running: Boolean = false,
        val streaming: Boolean = false,
        val clientConnected: Boolean = false,
        val clientName: String = "",
        val clientDeviceId: String = "",
        val clientTrusted: Boolean = false,
        val trustedCount: Int = 0,
        val autoStartStream: Boolean = true,
        val controlPort: Int = Protocol.DEFAULT_CONTROL_PORT,
        val videoPort: Int = Protocol.DEFAULT_VIDEO_PORT,
        val injectionMode: Protocol.InjectionMode = Protocol.InjectionMode.AUTO,
        val activeBackend: String = "NONE",
        val qualityPreset: Protocol.QualityPreset = Protocol.QualityPreset.MEDIUM,
        val shizukuStatus: String = "Не запущен",
        val accessibilityEnabled: Boolean = false,
        val nsdRegistered: Boolean = false,
        val pinCode: String = "0000"
    )

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Выделенный поток для последовательной инъекции касаний/жестов — не блокирует PING/PONG
    private val inputExecutor = Executors.newSingleThreadExecutor()

    lateinit var shizukuController: ShizukuInputController
        private set
    lateinit var inputDispatcher: InputDispatcher
        private set

    private lateinit var nsdHelper: NsdHelper
    private var controlServerSocket: ServerSocket? = null
    private var videoServerSocket: ServerSocket? = null
    private var audioServerSocket: ServerSocket? = null

    @Volatile
    private var activeControlSocket: Socket? = null
    @Volatile
    private var activeControlOut: DataOutputStream? = null
    @Volatile
    private var activeVideoSocket: Socket? = null
    @Volatile
    private var activeVideoOut: DataOutputStream? = null
    @Volatile
    private var activeAudioSocket: Socket? = null
    @Volatile
    private var activeAudioOut: DataOutputStream? = null

    private var encoder: ScreenCaptureEncoder? = null
    private var audioStreamer: AudioCaptureStreamer? = null

    @Volatile
    var isRunning: Boolean = false
        private set
    @Volatile
    private var isStreaming: Boolean = false
    @Volatile
    private var clientName: String = ""
    @Volatile
    private var clientDeviceId: String = ""
    @Volatile
    private var autoStartStream: Boolean = true
    private val trustedDevices = mutableListOf<TrustedDevice>()
    @Volatile
    private var nsdRegistered: Boolean = false
    @Volatile
    private var currentQuality: Protocol.QualityPreset = Protocol.QualityPreset.MEDIUM
    @Volatile
    private var serverPin: String = "0000"
    @Volatile
    private var currentSessionToken: String? = null

    var onStateListener: ((ServerState) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val prefs = TvTouchApp.prefs(this)
        currentQuality = Protocol.QualityPreset.fromId(prefs.getString(TvTouchApp.KEY_QUALITY_PRESET, null))
        autoStartStream = prefs.getBoolean(TvTouchApp.KEY_AUTO_START_STREAM, true)
        loadTrustedDevices()
        val savedMode = Protocol.InjectionMode.fromId(prefs.getString(TvTouchApp.KEY_INJECTION_MODE, null))
        val savedPin = prefs.getString(TvTouchApp.KEY_SERVER_PIN, null)
        serverPin = if (!savedPin.isNullOrBlank() && savedPin.length == 4 && savedPin.all { it.isDigit() }) {
            savedPin
        } else {
            generatePin().also { prefs.edit().putString(TvTouchApp.KEY_SERVER_PIN, it).apply() }
        }

        shizukuController = ShizukuInputController(this).apply {
            onStateChanged = {
                notifyStateChanged()
                sendStatusToClient()
            }
            init()
        }
        inputDispatcher = InputDispatcher(this, shizukuController).apply {
            preferredMode = savedMode
        }
        nsdHelper = NsdHelper(this)
        TouchAccessibilityService.onAvailabilityChanged = {
            notifyStateChanged()
            sendStatusToClient()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundCompat(withMediaProjection = false, text = "Ожидание подключения телефона…")
                startServers()
            }
            ACTION_STOP -> {
                stopAll()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_START_STREAM -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startForegroundCompat(withMediaProjection = true, text = "Трансляция экрана активна")
                    if (!isRunning) startServers()
                    startScreenCapture(resultCode, resultData)
                }
            }
            ACTION_STOP_STREAM -> {
                stopScreenCapture()
                startForegroundCompat(withMediaProjection = false, text = "Сервер активен (без видео)")
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat(withMediaProjection: Boolean, text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (withMediaProjection) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notif, type)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun startServers() {
        if (isRunning) return
        isRunning = true

        serviceScope.launch {
            try {
                controlServerSocket = ServerSocket(Protocol.DEFAULT_CONTROL_PORT).apply {
                    reuseAddress = true
                }
                val serviceName = Protocol.SERVICE_NAME_PREFIX +
                    NetworkUtils.getDeviceDisplayName().replace(" ", "_")
                nsdHelper.registerServer(serviceName, Protocol.DEFAULT_CONTROL_PORT) { ok ->
                    nsdRegistered = ok
                    notifyStateChanged()
                }
                notifyStateChanged()

                while (isRunning) {
                    val socket = controlServerSocket?.accept() ?: break
                    handleControlClient(socket)
                }
            } catch (_: Throwable) {
            }
        }

        serviceScope.launch {
            try {
                videoServerSocket = ServerSocket(Protocol.DEFAULT_VIDEO_PORT).apply {
                    reuseAddress = true
                }
                while (isRunning) {
                    val socket = videoServerSocket?.accept() ?: break
                    handleVideoClient(socket)
                }
            } catch (_: Throwable) {
            }
        }

        serviceScope.launch {
            try {
                audioServerSocket = ServerSocket(Protocol.DEFAULT_AUDIO_PORT).apply {
                    reuseAddress = true
                }
                while (isRunning) {
                    val socket = audioServerSocket?.accept() ?: break
                    handleAudioClient(socket)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleControlClient(socket: Socket) {
        try {
            activeControlSocket?.close()
        } catch (_: Throwable) {
        }
        activeControlSocket = socket
        socket.tcpNoDelay = true

        serviceScope.launch {
            var out: DataOutputStream? = null
            var authenticated = false
            try {
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

                val (w, h) = getRealScreenSize()
                Protocol.writeJson(
                    out,
                    JSONObject()
                        .put("type", Protocol.MSG_WELCOME)
                        .put("deviceName", NetworkUtils.getDeviceDisplayName())
                        .put("screenWidth", w)
                        .put("screenHeight", h)
                        .put("videoPort", Protocol.DEFAULT_VIDEO_PORT)
                        .put("audioPort", Protocol.DEFAULT_AUDIO_PORT)
                        .put("streaming", isStreaming)
                        .put("injectionMode", inputDispatcher.preferredMode.id)
                        .put("activeBackend", inputDispatcher.getActiveBackendName())
                        .put("qualityPreset", currentQuality.id)
                        .put("pinRequired", true)
                )

                while (isRunning && !socket.isClosed) {
                    val msg = Protocol.readJson(input)
                    if (!authenticated) {
                        if (msg.optString("type") == Protocol.MSG_HELLO) {
                            val providedPin = msg.optString("pin", "").trim()
                            val providedId = msg.optString("deviceId", "").trim()
                            val providedName = msg.optString("deviceName", "Телефон").ifBlank { "Телефон" }
                            val isTrusted = providedId.isNotEmpty() && isDeviceTrusted(providedId)
                            if (isTrusted || providedPin == serverPin) {
                                authenticated = true
                                val token = UUID.randomUUID().toString()
                                currentSessionToken = token
                                activeControlOut = out
                                clientDeviceId = providedId
                                clientName = providedName
                                if (isTrusted) {
                                    updateTrustedDeviceName(providedId, providedName)
                                }
                                Protocol.writeJson(
                                    out,
                                    JSONObject()
                                        .put("type", Protocol.MSG_AUTH_OK)
                                        .put("sessionToken", token)
                                        .put("trusted", isTrusted)
                                )
                                notifyStateChanged()
                                sendStatusToClient()
                                if (autoStartStream && !isStreaming) {
                                    requestScreenCapturePrompt()
                                }
                            } else {
                                Protocol.writeJson(
                                    out,
                                    JSONObject()
                                        .put("type", Protocol.MSG_AUTH_FAILED)
                                        .put("reason", if (providedPin.isEmpty()) {
                                            "Введите 4-значный PIN-код с экрана телевизора"
                                        } else {
                                            "Неверный PIN-код"
                                        })
                                )
                                break
                            }
                        } else {
                            Protocol.writeJson(
                                out,
                                JSONObject()
                                    .put("type", Protocol.MSG_AUTH_FAILED)
                                    .put("reason", "Требуется авторизация по PIN-коду")
                            )
                            break
                        }
                    } else {
                        processControlMessage(msg, out)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (activeControlOut === out) {
                    activeControlOut = null
                    activeControlSocket = null
                    currentSessionToken = null
                    clientName = ""
                    clientDeviceId = ""
                    inputDispatcher.setCursorVisible(false)
                    try {
                        activeVideoSocket?.close()
                    } catch (_: Throwable) {
                    }
                    activeVideoSocket = null
                    activeVideoOut = null
                    try {
                        activeAudioSocket?.close()
                    } catch (_: Throwable) {
                    }
                    activeAudioSocket = null
                    activeAudioOut = null
                }
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                notifyStateChanged()
            }
        }
    }

    private fun handleVideoClient(socket: Socket) {
        serviceScope.launch {
            try {
                socket.soTimeout = 5000
                socket.tcpNoDelay = true
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val tokenLen = input.readInt()
                if (tokenLen !in 1..128) {
                    socket.close()
                    return@launch
                }
                val tokenBytes = ByteArray(tokenLen)
                input.readFully(tokenBytes)
                val providedToken = String(tokenBytes, Charsets.UTF_8)
                val expectedToken = currentSessionToken
                if (expectedToken == null || providedToken != expectedToken) {
                    socket.close()
                    return@launch
                }
                socket.soTimeout = 0

                try {
                    activeVideoSocket?.close()
                } catch (_: Throwable) {
                }
                activeVideoSocket = socket
                try {
                    socket.sendBufferSize = 256 * 1024
                } catch (_: Throwable) {
                }

                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
                activeVideoOut = out

                encoder?.let { enc ->
                    enc.writeMetadata(out)
                    enc.getCachedCodecConfig()?.let { cfg ->
                        sendVideoPacket(out, Protocol.FLAG_CODEC_CONFIG, 0L, cfg)
                    }
                    enc.requestKeyFrame()
                }
            } catch (_: Throwable) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun processControlMessage(msg: JSONObject, out: DataOutputStream) {
        when (msg.optString("type")) {
            Protocol.MSG_HELLO -> {
                clientName = msg.optString("deviceName", "Телефон")
                notifyStateChanged()
                sendStatusToClient()
            }
            Protocol.MSG_TOUCH -> {
                val (w, h) = getRealScreenSize()
                val action = msg.optString("action")
                val actionIndex = msg.optInt("actionIndex", 0)
                val pointers = Protocol.parsePointers(msg)
                inputExecutor.execute {
                    inputDispatcher.dispatchTouch(action, actionIndex, pointers, w, h)
                }
            }
            Protocol.MSG_CURSOR -> {
                val (w, h) = getRealScreenSize()
                val dx = msg.optDouble("dx", 0.0).toFloat()
                val dy = msg.optDouble("dy", 0.0).toFloat()
                val click = msg.optBoolean("click", false)
                val longClick = msg.optBoolean("longClick", false)
                val scrollX = msg.optDouble("scrollX", 0.0).toFloat()
                val scrollY = msg.optDouble("scrollY", 0.0).toFloat()
                val visible = msg.optBoolean("visible", true)
                inputExecutor.execute {
                    inputDispatcher.dispatchCursor(
                        dx = dx,
                        dy = dy,
                        click = click,
                        longClick = longClick,
                        scrollX = scrollX,
                        scrollY = scrollY,
                        visible = visible,
                        screenWidth = w,
                        screenHeight = h
                    )
                }
            }
            Protocol.MSG_KEY -> {
                val key = msg.optString("key")
                inputExecutor.execute {
                    inputDispatcher.dispatchKey(key)
                }
            }
            Protocol.MSG_TEXT -> {
                val text = msg.optString("text")
                inputExecutor.execute {
                    inputDispatcher.dispatchText(text)
                }
            }
            Protocol.MSG_CONFIG -> {
                if (msg.has("injectionMode")) {
                    val mode = Protocol.InjectionMode.fromId(msg.optString("injectionMode"))
                    setInjectionMode(mode)
                }
                if (msg.has("cursorVisible")) {
                    inputDispatcher.setCursorVisible(msg.optBoolean("cursorVisible", false))
                }
                sendStatusToClient()
            }
            Protocol.MSG_REQUEST_KEYFRAME -> {
                encoder?.requestKeyFrame()
            }
            Protocol.MSG_PING -> {
                Protocol.writeJson(
                    out,
                    JSONObject()
                        .put("type", Protocol.MSG_PONG)
                        .put("ts", msg.optLong("ts", 0L))
                )
            }
        }
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        stopScreenCapture()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data) ?: return
        val (w, h) = getRealScreenSize()
        val dpi = resources.displayMetrics.densityDpi

        val enc = ScreenCaptureEncoder(
            mediaProjection = projection,
            displayWidth = w,
            displayHeight = h,
            densityDpi = dpi,
            preset = currentQuality,
            onEncodedPacket = { flags, ptsUs, bytes ->
                val out = activeVideoOut ?: return@ScreenCaptureEncoder
                try {
                    sendVideoPacket(out, flags, ptsUs, bytes)
                } catch (_: Throwable) {
                    try {
                        activeVideoSocket?.close()
                    } catch (_: Throwable) {
                    }
                    activeVideoOut = null
                    activeVideoSocket = null
                }
            },
            onStopped = {
                isStreaming = false
                notifyStateChanged()
                sendStatusToClient()
            }
        )
        encoder = enc
        enc.start()
        isStreaming = true

        activeVideoOut?.let { out ->
            try {
                enc.writeMetadata(out)
            } catch (_: Throwable) {
            }
        }

        // Запускаем захват системного звука ТВ (Android 10+ и RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            val streamer = AudioCaptureStreamer(projection) { buffer, read ->
                val out = activeAudioOut ?: return@AudioCaptureStreamer
                try {
                    sendAudioPacket(out, buffer, read)
                } catch (_: Throwable) {
                    try {
                        activeAudioSocket?.close()
                    } catch (_: Throwable) {
                    }
                    activeAudioOut = null
                    activeAudioSocket = null
                }
            }
            if (streamer.start()) {
                audioStreamer = streamer
                activeAudioOut?.let { out ->
                    try {
                        streamer.writeMetadata(out)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        notifyStateChanged()
        sendStatusToClient()
    }

    private fun handleAudioClient(socket: Socket) {
        serviceScope.launch {
            try {
                socket.soTimeout = 5000
                socket.tcpNoDelay = true
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val tokenLen = input.readInt()
                if (tokenLen !in 1..128) {
                    socket.close()
                    return@launch
                }
                val tokenBytes = ByteArray(tokenLen)
                input.readFully(tokenBytes)
                val providedToken = String(tokenBytes, Charsets.UTF_8)
                val expectedToken = currentSessionToken
                if (expectedToken == null || providedToken != expectedToken) {
                    socket.close()
                    return@launch
                }
                socket.soTimeout = 0

                try {
                    activeAudioSocket?.close()
                } catch (_: Throwable) {
                }
                activeAudioSocket = socket
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 32 * 1024))
                activeAudioOut = out

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    audioStreamer?.writeMetadata(out)
                }
            } catch (_: Throwable) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun sendAudioPacket(out: DataOutputStream, data: ByteArray, size: Int) {
        synchronized(out) {
            out.writeByte(Protocol.AUDIO_FRAME_DATA.toInt())
            out.writeInt(size)
            out.write(data, 0, size)
            out.flush()
        }
    }

    private fun sendVideoPacket(out: DataOutputStream, flags: Int, ptsUs: Long, data: ByteArray) {
        synchronized(out) {
            out.writeByte(Protocol.VIDEO_FRAME_DATA.toInt())
            out.writeByte(flags)
            out.writeLong(ptsUs)
            out.writeInt(data.size)
            out.write(data)
            out.flush()
        }
    }

    fun stopScreenCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            audioStreamer?.stop()
        }
        audioStreamer = null
        encoder?.stop()
        encoder = null
        isStreaming = false
        notifyStateChanged()
        sendStatusToClient()
    }

    fun setInjectionMode(mode: Protocol.InjectionMode) {
        inputDispatcher.preferredMode = mode
        TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_INJECTION_MODE, mode.id).apply()
        notifyStateChanged()
        sendStatusToClient()
    }

    fun setQualityPreset(preset: Protocol.QualityPreset) {
        currentQuality = preset
        TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_QUALITY_PRESET, preset.id).apply()
        notifyStateChanged()
    }

    fun regeneratePin(): String {
        val newPin = generatePin()
        serverPin = newPin
        TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_SERVER_PIN, newPin).apply()
        notifyStateChanged()
        return newPin
    }

    private fun generatePin(): String = Random.nextInt(1000, 10000).toString()

    fun setAutoStartStream(enabled: Boolean) {
        autoStartStream = enabled
        TvTouchApp.prefs(this).edit().putBoolean(TvTouchApp.KEY_AUTO_START_STREAM, enabled).apply()
        notifyStateChanged()
    }

    private fun requestScreenCapturePrompt() {
        try {
            val intent = Intent(this, TvServerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(TvServerActivity.EXTRA_AUTO_REQUEST_STREAM, true)
            }
            startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    private fun loadTrustedDevices() {
        synchronized(trustedDevices) {
            trustedDevices.clear()
            val raw = TvTouchApp.prefs(this).getString(TvTouchApp.KEY_TRUSTED_DEVICES, null) ?: return
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    trustedDevices.add(
                        TrustedDevice(
                            id = id,
                            name = obj.optString("name", "Телефон"),
                            addedAt = obj.optLong("addedAt", System.currentTimeMillis())
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun saveTrustedDevices() {
        val arr = JSONArray()
        synchronized(trustedDevices) {
            for (d in trustedDevices) {
                arr.put(
                    JSONObject()
                        .put("id", d.id)
                        .put("name", d.name)
                        .put("addedAt", d.addedAt)
                )
            }
        }
        TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_TRUSTED_DEVICES, arr.toString()).apply()
    }

    fun isDeviceTrusted(deviceId: String): Boolean {
        if (deviceId.isBlank()) return false
        return synchronized(trustedDevices) {
            trustedDevices.any { it.id == deviceId }
        }
    }

    private fun updateTrustedDeviceName(deviceId: String, name: String) {
        var changed = false
        synchronized(trustedDevices) {
            val idx = trustedDevices.indexOfFirst { it.id == deviceId }
            if (idx >= 0 && trustedDevices[idx].name != name) {
                trustedDevices[idx] = trustedDevices[idx].copy(name = name)
                changed = true
            }
        }
        if (changed) saveTrustedDevices()
    }

    fun toggleCurrentClientFavorite(): Boolean {
        val id = clientDeviceId
        if (id.isBlank()) return false
        val added: Boolean
        synchronized(trustedDevices) {
            val existingIdx = trustedDevices.indexOfFirst { it.id == id }
            if (existingIdx >= 0) {
                trustedDevices.removeAt(existingIdx)
                added = false
            } else {
                trustedDevices.add(
                    TrustedDevice(
                        id = id,
                        name = clientName.ifBlank { "Телефон" },
                        addedAt = System.currentTimeMillis()
                    )
                )
                added = true
            }
        }
        saveTrustedDevices()
        notifyStateChanged()
        return added
    }

    fun removeTrustedDevice(deviceId: String) {
        synchronized(trustedDevices) {
            trustedDevices.removeAll { it.id == deviceId }
        }
        saveTrustedDevices()
        notifyStateChanged()
    }

    fun getTrustedDevices(): List<TrustedDevice> = synchronized(trustedDevices) {
        trustedDevices.toList()
    }

    fun getCurrentState(): ServerState = ServerState(
        running = isRunning,
        streaming = isStreaming,
        clientConnected = currentSessionToken != null &&
            activeControlSocket?.isConnected == true &&
            activeControlSocket?.isClosed == false,
        clientName = clientName,
        clientDeviceId = clientDeviceId,
        clientTrusted = isDeviceTrusted(clientDeviceId),
        trustedCount = synchronized(trustedDevices) { trustedDevices.size },
        autoStartStream = autoStartStream,
        controlPort = Protocol.DEFAULT_CONTROL_PORT,
        videoPort = Protocol.DEFAULT_VIDEO_PORT,
        injectionMode = inputDispatcher.preferredMode,
        activeBackend = inputDispatcher.getActiveBackendName(),
        qualityPreset = currentQuality,
        shizukuStatus = shizukuController.getStatusText(),
        accessibilityEnabled = TouchAccessibilityService.instance != null,
        nsdRegistered = nsdRegistered,
        pinCode = serverPin
    )

    private fun notifyStateChanged() {
        onStateListener?.invoke(getCurrentState())
    }

    private fun sendStatusToClient() {
        val out = activeControlOut ?: return
        val (w, h) = getRealScreenSize()
        serviceScope.launch {
            try {
                Protocol.writeJson(
                    out,
                    JSONObject()
                        .put("type", Protocol.MSG_STATUS)
                        .put("screenWidth", w)
                        .put("screenHeight", h)
                        .put("streaming", isStreaming)
                        .put("injectionMode", inputDispatcher.preferredMode.id)
                        .put("activeBackend", inputDispatcher.getActiveBackendName())
                        .put("qualityPreset", currentQuality.id)
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        TouchAccessibilityService.instance?.let { return it.getScreenSize() }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun stopAll() {
        isRunning = false
        stopScreenCapture()
        nsdHelper.unregisterServer()
        nsdRegistered = false
        try {
            activeControlSocket?.close()
            activeVideoSocket?.close()
            activeAudioSocket?.close()
            controlServerSocket?.close()
            videoServerSocket?.close()
            audioServerSocket?.close()
        } catch (_: Throwable) {
        }
        activeControlSocket = null
        activeControlOut = null
        activeVideoSocket = null
        activeVideoOut = null
        activeAudioSocket = null
        activeAudioOut = null
        clientName = ""
        clientDeviceId = ""
        notifyStateChanged()
    }

    override fun onDestroy() {
        stopAll()
        TouchAccessibilityService.onAvailabilityChanged = null
        shizukuController.release()
        inputExecutor.shutdownNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, TvServerActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "tv_touch_bridge_server"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.tvtouchbridge.action.START_SERVER"
        const val ACTION_STOP = "com.tvtouchbridge.action.STOP_SERVER"
        const val ACTION_START_STREAM = "com.tvtouchbridge.action.START_STREAM"
        const val ACTION_STOP_STREAM = "com.tvtouchbridge.action.STOP_STREAM"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }
}
