package com.camtether.app

import android.content.Context
import com.camtether.app.net.Proto
import com.camtether.app.net.ServerInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Настройки приложения (SharedPreferences). */
class Settings(context: Context) {
    val context: Context = context.applicationContext
    private val sp = this.context.getSharedPreferences("camtether", Context.MODE_PRIVATE)

    /** Высота кадра: 480, 720 или 1080 (ширина — 16:9 или ближайшая, что умеет камера). */
    var resolution: Int
        get() = sp.getInt("res", 720).takeIf { it in RESOLUTIONS } ?: 720
        set(v) = sp.edit().putInt("res", v).apply()
    var fps: Int
        get() = sp.getInt("fps", 30).takeIf { it in FPS } ?: 30
        set(v) = sp.edit().putInt("fps", v).apply()
    /** Качество: 0 — экономно, 1 — обычное, 2 — высокое (множитель битрейта). */
    var quality: Int
        get() = sp.getInt("quality", 1).coerceIn(0, 2)
        set(v) = sp.edit().putInt("quality", v.coerceIn(0, 2)).apply()
    /** "back" или "front". */
    var facing: String
        get() = sp.getString("facing", "back").takeIf { it == "front" } ?: "back"
        set(v) = sp.edit().putString("facing", v).apply()
    /** Стабилизация изображения (если камера умеет): чуть больше задержка, зато без дрожи в руке. */
    var stabilization: Boolean
        get() = sp.getBoolean("stab", false)
        set(v) = sp.edit().putBoolean("stab", v).apply()

    /** Битрейт для размера и частоты кадров, бит/с. */
    fun bitrate(w: Int, h: Int, fps: Int): Int {
        val base = w.toLong() * h * fps * 0.11 // ≈ 3 Мбит/с для 720p30
        val k = when (quality) { 0 -> 0.55; 2 -> 1.8; else -> 1.0 }
        return (base * k).toInt().coerceIn(500_000, 25_000_000)
    }

    var port: Int
        get() = sp.getInt("port", Proto.DEFAULT_PORT)
        set(v) = sp.edit().putInt("port", v).apply()
    val discoveryPort get() = port + 1

    /** Постоянный идентификатор телефона для сервера. */
    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also { sp.edit().putString("deviceId", it).apply() }

    var lastServerKey: String?
        get() = sp.getString("lastServer", null)
        set(v) = sp.edit().putString("lastServer", v).apply()

    var lastServerId: String?
        get() = sp.getString("lastServerId", null)
        set(v) = sp.edit().putString("lastServerId", v).apply()

    /** Токен доступа, выданный сервером (по id сервера). */
    fun token(serverId: String): String? = sp.getString("token:$serverId", null)
    fun setToken(serverId: String, token: String) = sp.edit().putString("token:$serverId", token).apply()

    var manualServers: List<ServerInfo>
        get() = try {
            val arr = JSONArray(sp.getString("manual", "[]"))
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                ServerInfo(o.optString("name"), o.getString("host"), o.optInt("port", Proto.DEFAULT_PORT), o.optString("id"), ServerInfo.Source.Manual)
            }
        } catch (_: Exception) { emptyList() }
        set(list) {
            val arr = JSONArray()
            list.forEach { arr.put(JSONObject().put("name", it.name).put("host", it.host).put("port", it.port).put("id", it.id)) }
            sp.edit().putString("manual", arr.toString()).apply()
        }

    fun addManual(s: ServerInfo) {
        manualServers = (manualServers.filter { it.key != s.key } + s.copy(source = ServerInfo.Source.Manual, pairKey = null)).takeLast(20)
    }

    fun removeManual(key: String) {
        manualServers = manualServers.filter { it.key != key }
    }

    /** Запомнить имя и id сервера для ручной записи (после успешного подключения). */
    fun updateManual(key: String, name: String, id: String) {
        val list = manualServers
        if (list.none { it.key == key }) return
        manualServers = list.map { if (it.key == key) it.copy(name = name, id = id) else it }
    }

    companion object {
        val RESOLUTIONS = listOf(480, 720, 1080)
        val FPS = listOf(24, 30, 60)
    }
}
