package com.tvtouchbridge.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream

object Protocol {
    const val PROTOCOL_VERSION = 1

    // Порты выбраны вне зарезервированных диапазонов
    const val DEFAULT_CONTROL_PORT = 45201
    const val DEFAULT_VIDEO_PORT = 45202
    const val DEFAULT_AUDIO_PORT = 45203
    const val SERVICE_TYPE = "_tvtouchbridge._tcp."
    const val SERVICE_NAME_PREFIX = "TVTouch-"

    // Типы сообщений канала управления (length-prefixed UTF-8 JSON)
    const val MSG_HELLO = "hello"
    const val MSG_WELCOME = "welcome"
    const val MSG_AUTH_OK = "auth_ok"
    const val MSG_AUTH_FAILED = "auth_failed"
    const val MSG_STATUS = "status"
    const val MSG_TOUCH = "touch"
    const val MSG_CURSOR = "cursor"
    const val MSG_KEY = "key"
    const val MSG_TEXT = "text"
    const val MSG_CONFIG = "config"
    const val MSG_REQUEST_KEYFRAME = "request_keyframe"
    const val MSG_PING = "ping"
    const val MSG_PONG = "pong"

    // Типы бинарных пакетов видеоканала
    const val VIDEO_FRAME_DATA: Byte = 0x01
    const val VIDEO_FRAME_META: Byte = 0x02

    // Типы бинарных пакетов аудиоканала
    const val AUDIO_FRAME_META: Byte = 0x03
    const val AUDIO_FRAME_DATA: Byte = 0x04

    // Флаги видеокадра
    const val FLAG_CODEC_CONFIG: Int = 1 shl 0
    const val FLAG_KEY_FRAME: Int = 1 shl 1

    // Действия тач-событий
    const val ACTION_DOWN = "DOWN"
    const val ACTION_MOVE = "MOVE"
    const val ACTION_UP = "UP"
    const val ACTION_CANCEL = "CANCEL"
    const val ACTION_POINTER_DOWN = "POINTER_DOWN"
    const val ACTION_POINTER_UP = "POINTER_UP"

    // Пресеты качества видео
    enum class QualityPreset(
        val id: String,
        val label: String,
        val maxHeight: Int,
        val fps: Int,
        val bitrateBps: Int
    ) {
        LOW("540p", "540p · 30 fps (быстрее)", 540, 30, 1_800_000),
        MEDIUM("720p", "720p · 30 fps (баланс)", 720, 30, 3_200_000),
        HIGH("1080p", "1080p · 30 fps (чётче)", 1080, 30, 5_500_000);

        companion object {
            fun fromId(id: String?): QualityPreset =
                entries.firstOrNull { it.id == id } ?: MEDIUM
        }
    }

    // Режим инъекции нажатий на ТВ
    enum class InjectionMode(val id: String, val label: String) {
        AUTO("AUTO", "Авто (Shizuku → Accessibility)"),
        ACCESSIBILITY("ACCESSIBILITY", "AccessibilityService"),
        SHIZUKU("SHIZUKU", "Shizuku (InputManager)");

        companion object {
            fun fromId(id: String?): InjectionMode =
                entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    data class TouchPointer(
        val id: Int,
        val x: Float, // нормализовано 0..1
        val y: Float  // нормализовано 0..1
    )

    fun writeJson(out: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        synchronized(out) {
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
        }
    }

    fun readJson(input: DataInputStream): JSONObject {
        val length = input.readInt()
        require(length in 1..(2 * 1024 * 1024)) { "Invalid packet length: $length" }
        val buffer = ByteArray(length)
        input.readFully(buffer)
        return JSONObject(String(buffer, Charsets.UTF_8))
    }

    fun touchMessage(
        action: String,
        pointers: List<TouchPointer>,
        actionIndex: Int = 0,
        downTime: Long = 0L,
        eventTime: Long = System.currentTimeMillis()
    ): JSONObject {
        val arr = JSONArray()
        for (p in pointers) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("x", p.x.coerceIn(0f, 1f).toDouble())
                    .put("y", p.y.coerceIn(0f, 1f).toDouble())
            )
        }
        return JSONObject()
            .put("type", MSG_TOUCH)
            .put("action", action)
            .put("actionIndex", actionIndex)
            .put("downTime", downTime)
            .put("eventTime", eventTime)
            .put("pointers", arr)
    }

    fun parsePointers(json: JSONObject): List<TouchPointer> {
        val arr = json.optJSONArray("pointers") ?: return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    TouchPointer(
                        id = obj.optInt("id", i),
                        x = obj.optDouble("x", 0.0).toFloat().coerceIn(0f, 1f),
                        y = obj.optDouble("y", 0.0).toFloat().coerceIn(0f, 1f)
                    )
                )
            }
        }
    }

    fun cursorMessage(
        dx: Float = 0f,
        dy: Float = 0f,
        click: Boolean = false,
        longClick: Boolean = false,
        scrollX: Float = 0f,
        scrollY: Float = 0f,
        cursorVisible: Boolean = true
    ): JSONObject = JSONObject()
        .put("type", MSG_CURSOR)
        .put("dx", dx.toDouble())
        .put("dy", dy.toDouble())
        .put("click", click)
        .put("longClick", longClick)
        .put("scrollX", scrollX.toDouble())
        .put("scrollY", scrollY.toDouble())
        .put("visible", cursorVisible)

    fun keyMessage(keyName: String): JSONObject = JSONObject()
        .put("type", MSG_KEY)
        .put("key", keyName)

    fun textMessage(text: String): JSONObject = JSONObject()
        .put("type", MSG_TEXT)
        .put("text", text)

    fun configMessage(
        injectionMode: InjectionMode? = null,
        qualityPreset: QualityPreset? = null,
        streamEnabled: Boolean? = null,
        cursorVisible: Boolean? = null
    ): JSONObject = JSONObject().apply {
        put("type", MSG_CONFIG)
        injectionMode?.let { put("injectionMode", it.id) }
        qualityPreset?.let { put("qualityPreset", it.id) }
        streamEnabled?.let { put("streamEnabled", it) }
        cursorVisible?.let { put("cursorVisible", it) }
    }
}
