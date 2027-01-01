package com.neoiptv.player

import android.content.Context

enum class NeoTheme(
    val label: String,
    val bg: Int,
    val panel: Int,
    val panel2: Int,
    val accent: Int,
    val highlight: Int
) {
    CINEMA("Neo Sinema", 0xFF07111B.toInt(), 0xFF111F2E.toInt(),
        0xFF1C3444.toInt(), 0xFF167C82.toInt(), 0xFF54E9E1.toInt()),
    NIGHT("Gece", 0xFF0B1020.toInt(), 0xFF1A2236.toInt(),
        0xFF242E48.toInt(), 0xFF6451D8.toInt(), 0xFFB9AEFF.toInt()),
    PURPLE("Mor", 0xFF170D24.toInt(), 0xFF2C203F.toInt(),
        0xFF43305B.toInt(), 0xFF8A42B8.toInt(), 0xFFDDB9FF.toInt()),
    BLUE("Okyanus", 0xFF071825.toInt(), 0xFF142C40.toInt(),
        0xFF21485C.toInt(), 0xFF196EA5.toInt(), 0xFF9ADFFF.toInt()),
    AMOLED("AMOLED", 0xFF000000.toInt(), 0xFF151515.toInt(),
        0xFF292929.toInt(), 0xFF3E6962.toInt(), 0xFFA5EBD4.toInt())
}

enum class NeoBuffer(
    val label: String,
    val minMs: Int,
    val maxMs: Int,
    val startMs: Int,
    val rebufferMs: Int,
    val stallMs: Long
) {
    FAST("Hızlı", 8000, 20000, 1000, 2000, 25000L),
    BALANCED("Dengeli", 15000, 35000, 1500, 3000, 35000L),
    STABLE("Kararlı", 30000, 60000, 2500, 5000, 45000L)
}

enum class NeoDecoder(val label: String, val shortLabel: String) {
    AUTO("Otomatik", "Otomatik"),
    STANDARD("Standart (donanım öncelikli)", "Standart"),
    COMPATIBLE("Uyumlu (senkron decoder)", "Uyum"),
    SOFTWARE("Yazılım öncelikli", "Yazılım öncelikli")
}

enum class NeoEngine(val label: String, val shortLabel: String) {
    AUTO("Otomatik (ExoPlayer → LibVLC)", "Otomatik"),
    EXO("ExoPlayer", "ExoPlayer"),
    VLC("LibVLC", "LibVLC")
}

enum class NeoVlcOutput(val label: String) {
    AUTO("Otomatik (TextureView öncelikli)"),
    TEXTURE("TextureView"),
    SURFACE("SurfaceView")
}

class NeoSettings(context: Context) {
    private val prefs = context.getSharedPreferences("neo_31_settings", Context.MODE_PRIVATE)

    var theme: NeoTheme
        get() = NeoTheme.values().firstOrNull { it.name == prefs.getString("theme", "") }
            ?: NeoTheme.CINEMA
        set(value) { prefs.edit().putString("theme", value.name).apply() }

    var buffer: NeoBuffer
        get() = NeoBuffer.values().firstOrNull { it.name == prefs.getString("buffer", "") }
            ?: NeoBuffer.BALANCED
        set(value) { prefs.edit().putString("buffer", value.name).apply() }

    var engine: NeoEngine
        get() = NeoEngine.values().firstOrNull { it.name == prefs.getString("playback_engine", "") }
            ?: NeoEngine.AUTO
        set(value) { prefs.edit().putString("playback_engine", value.name).apply() }

    var vlcOutput: NeoVlcOutput
        get() = NeoVlcOutput.values().firstOrNull { it.name == prefs.getString("vlc_video_output", "") }
            ?: NeoVlcOutput.AUTO
        set(value) { prefs.edit().putString("vlc_video_output", value.name).apply() }

    var vlcHardware: Boolean
        get() = prefs.getBoolean("vlc_hardware", false)
        set(value) { prefs.edit().putBoolean("vlc_hardware", value).apply() }

    var decoder: NeoDecoder
        get() = NeoDecoder.values().firstOrNull { it.name == prefs.getString("decoder_mode", "") }
            ?: NeoDecoder.AUTO
        set(value) { prefs.edit().putString("decoder_mode", value.name).apply() }

    var autoReconnect: Boolean
        get() = prefs.getBoolean("auto_reconnect", true)
        set(value) { prefs.edit().putBoolean("auto_reconnect", value).apply() }

    // Opt-in: never change episodes automatically for existing installations.
    var autoNextEpisode: Boolean
        get() = prefs.getBoolean("auto_next_episode", false)
        set(value) { prefs.edit().putBoolean("auto_next_episode", value).apply() }

    var autoNextSeconds: Int
        get() = prefs.getInt("auto_next_seconds", 8).let { if (it in listOf(5, 8, 15)) it else 8 }
        set(value) {
            if (value in listOf(5, 8, 15)) prefs.edit().putInt("auto_next_seconds", value).apply()
        }

    var resumeLive: Boolean
        get() = prefs.getBoolean("resume_live", false)
        set(value) { prefs.edit().putBoolean("resume_live", value).apply() }

    var pictureMode: Int
        get() = prefs.getInt("picture_mode", 0).coerceIn(0, 2)
        set(value) { prefs.edit().putInt("picture_mode", value.coerceIn(0, 2)).apply() }

    // Sıfır: oynatıcı kontrolleri kendiliğinden gizlenmez.
    var controlSeconds: Int
        get() = prefs.getInt("control_seconds", 5).let {
            if (it in listOf(0, 3, 5, 8)) it else 5
        }
        set(value) {
            if (value in listOf(0, 3, 5, 8)) prefs.edit().putInt("control_seconds", value).apply()
        }

    fun lockedCategories(profileId: String): Set<String> =
        prefs.getStringSet("live_locks:$profileId", emptySet())?.toSet() ?: emptySet()

    fun setLockedCategories(profileId: String, categories: Set<String>) {
        prefs.edit().putStringSet("live_locks:$profileId", categories.toSet()).apply()
    }
}
