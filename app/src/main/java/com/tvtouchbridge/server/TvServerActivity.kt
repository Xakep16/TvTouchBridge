package com.tvtouchbridge.server

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tvtouchbridge.MainActivity
import com.tvtouchbridge.TvTouchApp
import com.tvtouchbridge.databinding.ActivityTvServerBinding
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.protocol.Protocol

class TvServerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTvServerBinding
    private var serverService: TvServerService? = null
    private var serviceBound = false
    private var pendingAutoStreamRequest = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startServer() }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { launchScreenCaptureIntent() }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, TvServerService::class.java).apply {
                action = TvServerService.ACTION_START_STREAM
                putExtra(TvServerService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(TvServerService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Захват экрана отменён", Toast.LENGTH_SHORT).show()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? TvServerService.LocalBinder ?: return
            serverService = binder.getService().also { svc ->
                svc.onStateListener = { state -> runOnUiThread { renderState(state) } }
                renderState(svc.getCurrentState())
                if (pendingAutoStreamRequest) {
                    pendingAutoStreamRequest = false
                    maybeLaunchScreenCapture(svc)
                }
            }
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverService?.onStateListener = null
            serverService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvServerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvIpAddress.text = "IP: ${NetworkUtils.getPrimaryLocalIp()}  ·  Порты: ${Protocol.DEFAULT_CONTROL_PORT} / ${Protocol.DEFAULT_VIDEO_PORT}"

        binding.btnToggleServer.setOnClickListener {
            val running = serverService?.isRunning == true
            if (running) {
                stopServer()
            } else {
                ensureNotificationAndStart()
            }
        }

        binding.btnToggleStream.setOnClickListener {
            val streaming = serverService?.getCurrentState()?.streaming == true
            if (streaming) {
                val intent = Intent(this, TvServerService::class.java).apply {
                    action = TvServerService.ACTION_STOP_STREAM
                }
                startService(intent)
            } else {
                requestAudioAndLaunchCapture()
            }
        }

        binding.btnAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Не удалось открыть настройки спец. возможностей", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnShizuku.setOnClickListener {
            val ctrl = serverService?.shizukuController
            if (ctrl == null) {
                Toast.makeText(this, "Сначала запустите сервер", Toast.LENGTH_SHORT).show()
            } else if (!ctrl.isShizukuRunning()) {
                Toast.makeText(this, "Shizuku не запущен на этом устройстве", Toast.LENGTH_SHORT).show()
            } else {
                ctrl.requestPermission()
                renderState(serverService!!.getCurrentState())
            }
        }

        binding.btnInjectionMode.setOnClickListener { showInjectionModeDialog() }
        binding.btnQuality.setOnClickListener { showQualityDialog() }
        binding.btnAutoStart.setOnClickListener { toggleAutoStart() }
        binding.btnFavoriteClient.setOnClickListener { handleFavoriteCardClick() }
        binding.btnQuickFavorite.setOnClickListener { handleFavoriteCardClick() }
        binding.btnGrantProjectMedia.setOnClickListener { grantProjectMediaViaShizuku() }
        binding.btnAutoStartStream.setOnClickListener { toggleAutoStartStream() }
        binding.btnChangeRole.setOnClickListener {
            TvTouchApp.prefs(this).edit().remove(TvTouchApp.KEY_ROLE).apply()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_FORCE_ROLE_PICKER, true)
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
            finish()
        }
        binding.btnRegeneratePin.setOnClickListener {
            serverService?.regeneratePin()
        }

        TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_ROLE, "tv").apply()
        renderAutoStartState()
        renderAutoStartStreamState()
        renderProjectMediaState()
        if (intent?.getBooleanExtra(EXTRA_AUTO_REQUEST_STREAM, false) == true) {
            intent.removeExtra(EXTRA_AUTO_REQUEST_STREAM)
            pendingAutoStreamRequest = true
        }
        binding.btnToggleServer.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_REQUEST_STREAM, false)) {
            intent.removeExtra(EXTRA_AUTO_REQUEST_STREAM)
            val svc = serverService
            if (svc != null) {
                maybeLaunchScreenCapture(svc)
            } else {
                pendingAutoStreamRequest = true
            }
        }
    }

    private fun maybeLaunchScreenCapture(svc: TvServerService) {
        if (svc.getCurrentState().streaming) return
        Toast.makeText(this, "Подключён телефон — запуск трансляции экрана", Toast.LENGTH_SHORT).show()
        requestAudioAndLaunchCapture()
    }

    private fun requestAudioAndLaunchCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchScreenCaptureIntent()
        }
    }

    private fun launchScreenCaptureIntent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, TvServerService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (serviceBound) {
            serverService?.onStateListener = null
            unbindService(connection)
            serviceBound = false
        }
        super.onStop()
    }

    private fun ensureNotificationAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startServer()
        }
    }

    private fun startServer() {
        val intent = Intent(this, TvServerService::class.java).apply {
            action = TvServerService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopServer() {
        val intent = Intent(this, TvServerService::class.java).apply {
            action = TvServerService.ACTION_STOP
        }
        startService(intent)
    }

    private fun showInjectionModeDialog() {
        val svc = serverService ?: return
        val modes = Protocol.InjectionMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val currentIdx = modes.indexOf(svc.getCurrentState().injectionMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Способ передачи нажатий")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                svc.setInjectionMode(modes[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun showQualityDialog() {
        val svc = serverService ?: return
        val presets = Protocol.QualityPreset.entries
        val labels = presets.map { it.label }.toTypedArray()
        val currentIdx = presets.indexOf(svc.getCurrentState().qualityPreset).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Качество трансляции экрана")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                svc.setQualityPreset(presets[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun renderState(state: TvServerService.ServerState) {
        binding.tvIpAddress.text =
            "IP: ${NetworkUtils.getPrimaryLocalIp()}  ·  Порты: ${state.controlPort} / ${state.videoPort}"

        binding.tvStatusBadge.text = when {
            !state.running -> "● Остановлен"
            state.clientConnected -> "● Подключён: ${state.clientName.ifBlank { "Телефон" }}"
            else -> "● Ожидание подключения…" + if (state.nsdRegistered) " (mDNS активен)" else ""
        }
        binding.tvStatusBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    !state.running -> com.tvtouchbridge.R.color.text_secondary
                    state.clientConnected -> com.tvtouchbridge.R.color.success
                    else -> com.tvtouchbridge.R.color.warning
                }
            )
        )

        binding.btnToggleServer.text = if (state.running) "Остановить сервер" else "Запустить сервер"
        binding.btnToggleStream.text =
            if (state.streaming) "Остановить трансляцию экрана" else "Включить трансляцию экрана (H.264)"

        binding.tvA11yStatus.text = if (state.accessibilityEnabled) "Включён" else "Выключен — нажмите для настройки"
        binding.tvShizukuStatus.text = state.shizukuStatus
        binding.tvInjectionMode.text = "${state.injectionMode.label}  [активен: ${state.activeBackend}]"
        binding.tvQuality.text = state.qualityPreset.label
        binding.tvPinCode.text = state.pinCode
        renderAutoStartState()
        renderAutoStartStreamState()
        renderProjectMediaState()

        if (state.clientConnected && state.clientDeviceId.isNotBlank()) {
            val label = state.clientName.ifBlank { "Телефон" }
            binding.btnQuickFavorite.visibility = android.view.View.VISIBLE
            if (state.clientTrusted) {
                binding.btnQuickFavorite.text = "★ В избранном"
                binding.tvFavoriteTitle.text = "★ $label в избранном"
                binding.tvFavoriteStatus.text = "Пускает без PIN даже после смены кода · нажмите для управления"
                binding.tvFavoriteStatus.setTextColor(ContextCompat.getColor(this, com.tvtouchbridge.R.color.success))
            } else {
                binding.btnQuickFavorite.text = "☆ В избранное"
                binding.tvFavoriteTitle.text = "☆ Добавить «$label» в избранное"
                binding.tvFavoriteStatus.text = "Нажмите, чтобы телефон подключался без PIN-кода"
                binding.tvFavoriteStatus.setTextColor(ContextCompat.getColor(this, com.tvtouchbridge.R.color.warning))
            }
        } else if (state.clientConnected) {
            binding.btnQuickFavorite.visibility = android.view.View.GONE
            binding.tvFavoriteTitle.text = "Избранные телефоны (${state.trustedCount})"
            binding.tvFavoriteStatus.text = "Обновите приложение на телефоне — текущая версия не передаёт ID устройства"
            binding.tvFavoriteStatus.setTextColor(ContextCompat.getColor(this, com.tvtouchbridge.R.color.warning))
        } else {
            binding.btnQuickFavorite.visibility = android.view.View.GONE
            binding.tvFavoriteTitle.text = "Избранные телефоны (${state.trustedCount})"
            binding.tvFavoriteStatus.text = if (state.trustedCount > 0) {
                "Подключаются без PIN-кода · нажмите, чтобы управлять"
            } else {
                "Нет избранных устройств — подключите телефон и добавьте его"
            }
            binding.tvFavoriteStatus.setTextColor(ContextCompat.getColor(this, com.tvtouchbridge.R.color.text_secondary))
        }
    }

    private fun isProjectMediaAllowed(): Boolean = try {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow("android:project_media", Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow("android:project_media", Process.myUid(), packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }

    private fun renderProjectMediaState() {
        val allowed = isProjectMediaAllowed()
        val shizukuReady = serverService?.shizukuController?.isReady() == true
        binding.tvProjectMediaStatus.text = when {
            allowed -> "Выдано ✓ — системный диалог захвата экрана не потребуется"
            shizukuReady -> "Не выдано — нажмите, чтобы выполнить PROJECT_MEDIA allow через Shizuku"
            else -> "Не выдано — требуется запущенный и разрешённый Shizuku"
        }
        binding.tvProjectMediaStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (allowed) com.tvtouchbridge.R.color.success else com.tvtouchbridge.R.color.text_secondary
            )
        )
    }

    private fun grantProjectMediaViaShizuku() {
        val ctrl = serverService?.shizukuController
        if (ctrl == null || !ctrl.isReady()) {
            Toast.makeText(this, "Сначала запустите сервер и разрешите Shizuku", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = ctrl.grantProjectMediaPermission(packageName)
            runOnUiThread {
                if (ok) {
                    Toast.makeText(this, "Разрешение PROJECT_MEDIA выдано!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Не удалось выдать PROJECT_MEDIA на этой прошивке", Toast.LENGTH_SHORT).show()
                }
                renderProjectMediaState()
            }
        }.start()
    }

    private fun handleFavoriteCardClick() {
        val svc = serverService ?: run {
            Toast.makeText(this, "Сначала запустите сервер", Toast.LENGTH_SHORT).show()
            return
        }
        val state = svc.getCurrentState()
        if (state.clientConnected && state.clientDeviceId.isNotBlank()) {
            if (!state.clientTrusted) {
                val added = svc.toggleCurrentClientFavorite()
                if (added) {
                    Toast.makeText(this, "Телефон добавлен в избранное (без PIN)", Toast.LENGTH_SHORT).show()
                }
                return
            }
            AlertDialog.Builder(this)
                .setTitle(state.clientName.ifBlank { "Телефон" })
                .setItems(arrayOf("Убрать из избранного", "Все избранные (${state.trustedCount})")) { _, which ->
                    if (which == 0) {
                        svc.toggleCurrentClientFavorite()
                        Toast.makeText(this, "Телефон удалён из избранного", Toast.LENGTH_SHORT).show()
                    } else {
                        showTrustedDevicesDialog(svc)
                    }
                }
                .show()
        } else {
            showTrustedDevicesDialog(svc)
        }
    }

    private fun showTrustedDevicesDialog(svc: TvServerService) {
        val list = svc.getTrustedDevices()
        if (list.isEmpty()) {
            Toast.makeText(this, "Список избранных телефонов пуст", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { "★ ${it.name}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Избранные телефоны (нажмите, чтобы удалить)")
            .setItems(labels) { _, which ->
                val target = list[which]
                svc.removeTrustedDevice(target.id)
                Toast.makeText(this, "Удалён: ${target.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun isAutoStartStreamEnabled(): Boolean =
        TvTouchApp.prefs(this).getBoolean(TvTouchApp.KEY_AUTO_START_STREAM, true)

    private fun toggleAutoStartStream() {
        val next = !isAutoStartStreamEnabled()
        val svc = serverService
        if (svc != null) {
            svc.setAutoStartStream(next)
        } else {
            TvTouchApp.prefs(this).edit().putBoolean(TvTouchApp.KEY_AUTO_START_STREAM, next).apply()
        }
        renderAutoStartStreamState()
    }

    private fun renderAutoStartStreamState() {
        val enabled = isAutoStartStreamEnabled()
        binding.tvAutoStartStreamStatus.text = if (enabled) {
            "Включена — при подключении телефона автоматически запрашивается трансляция"
        } else {
            "Выключена — запускается только вручную"
        }
        binding.tvAutoStartStreamStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) com.tvtouchbridge.R.color.success else com.tvtouchbridge.R.color.text_secondary
            )
        )
    }

    private fun isAutoStartEnabled(): Boolean =
        TvTouchApp.prefs(this).getBoolean(TvTouchApp.KEY_AUTO_START_SERVER, true)

    private fun toggleAutoStart() {
        val next = !isAutoStartEnabled()
        TvTouchApp.prefs(this).edit().putBoolean(TvTouchApp.KEY_AUTO_START_SERVER, next).apply()
        renderAutoStartState()
    }

    private fun renderAutoStartState() {
        val enabled = isAutoStartEnabled()
        binding.tvAutoStartStatus.text = if (enabled) {
            "Включён — сервер стартует в фоне при включении ТВ"
        } else {
            "Выключен — запускается только вручную"
        }
        binding.tvAutoStartStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) com.tvtouchbridge.R.color.success else com.tvtouchbridge.R.color.text_secondary
            )
        )
    }

    companion object {
        const val EXTRA_AUTO_REQUEST_STREAM = "extra_auto_request_stream"
    }
}
