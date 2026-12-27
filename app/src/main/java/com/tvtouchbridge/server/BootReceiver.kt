package com.tvtouchbridge.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.tvtouchbridge.TvTouchApp
import com.tvtouchbridge.network.NetworkUtils

/**
 * Запускает ТВ-сервер в фоне при загрузке устройства, если включён автозапуск
 * и устройство работает в режиме телевизора (или определено как Android TV).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val prefs = TvTouchApp.prefs(context)
        val savedRole = prefs.getString(TvTouchApp.KEY_ROLE, null)
        val isTvMode = savedRole == "tv" || (savedRole == null && NetworkUtils.isTvDevice(context))
        val autoStart = prefs.getBoolean(TvTouchApp.KEY_AUTO_START_SERVER, isTvMode)

        if (!isTvMode || !autoStart) return

        val serviceIntent = Intent(context, TvServerService::class.java).apply {
            this.action = TvServerService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (_: Throwable) {
            // На Android 15+ (targetSdk 35+) запуск dataSync FGS из BOOT_COMPLETED может быть ограничен системой
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
