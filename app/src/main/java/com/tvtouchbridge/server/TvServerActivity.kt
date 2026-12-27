package com.tvtouchbridge.server

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tvtouchbridge.databinding.ActivityTvServerBinding
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.protocol.Protocol

class TvServerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTvServerBinding
    private var serverService: TvServerService? = null
    private var serviceBound = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startServer() }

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
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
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
        binding.btnRegeneratePin.setOnClickListener {
            serverService?.regeneratePin()
        }

        binding.btnToggleServer.requestFocus()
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
    }
}
