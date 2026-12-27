package com.tvtouchbridge

import android.app.Application
import android.content.Context

class TvTouchApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: TvTouchApp
            private set

        const val PREFS_NAME = "tv_touch_bridge_prefs"
        const val KEY_ROLE = "app_role"
        const val KEY_LAST_IP = "last_server_ip"
        const val KEY_CONTROL_PORT = "last_control_port"
        const val KEY_VIDEO_PORT = "last_video_port"
        const val KEY_INJECTION_MODE = "injection_mode"
        const val KEY_QUALITY_PRESET = "quality_preset"
        const val KEY_START_IN_TOUCHPAD = "start_in_touchpad"
        const val KEY_SERVER_PIN = "server_pin"
        const val KEY_LAST_PIN = "last_pin"
        const val KEY_AUTO_START_SERVER = "auto_start_server"
        const val KEY_AUTO_START_STREAM = "auto_start_stream"
        const val KEY_CLIENT_DEVICE_ID = "client_device_id"
        const val KEY_TRUSTED_DEVICES = "trusted_devices_json"

        fun prefs(context: Context = instance) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun getOrCreateClientDeviceId(context: Context): String {
            val p = prefs(context)
            val existing = p.getString(KEY_CLIENT_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val created = java.util.UUID.randomUUID().toString()
            p.edit().putString(KEY_CLIENT_DEVICE_ID, created).apply()
            return created
        }
    }
}
