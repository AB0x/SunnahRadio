package com.ab0x.sunnahradio

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun s(k: String, d: String) = p.getString(k, d) ?: d
    private fun put(k: String, v: String) = p.edit().putString(k, v).apply()
    private fun putB(k: String, v: Boolean) = p.edit().putBoolean(k, v).apply()

    var platform: String get() = s("platform", Logic.YOUTUBE); set(v) = put("platform", v)
    var autoFallback: Boolean get() = p.getBoolean("auto_fallback", true); set(v) = putB("auto_fallback", v)
    var dataSaver: Boolean get() = p.getBoolean("data_saver", true); set(v) = putB("data_saver", v)
    var sourceUrl: String get() = s("source_url", ""); set(v) = put("source_url", v)
    var lastVideoUrl: String get() = s("last_video_url", ""); set(v) = put("last_video_url", v)
    var lastXUrl: String get() = s("last_x_url", ""); set(v) = put("last_x_url", v)
}

/** Logcat + a small rotating log file (Android/data/com.ab0x.sunnahradio/files/sunnahradio.log). */
object L {
    private var file: File? = null
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        file = File(dir, "sunnahradio.log").also {
            if (it.length() > 512_000) it.renameTo(File(dir, "sunnahradio.old.log"))
        }
    }

    @Synchronized private fun write(level: String, msg: String) {
        Log.println(if (level == "E") Log.ERROR else if (level == "W") Log.WARN else Log.INFO, "SunnahRadio", msg)
        try { file?.appendText("${fmt.format(Date())} $level $msg\n") } catch (_: Exception) {}
    }

    fun i(m: String) = write("I", m)
    fun w(m: String) = write("W", m)
    fun e(m: String, t: Throwable? = null) = write("E", m + (t?.let { "\n" + Log.getStackTraceString(it) } ?: ""))
}
