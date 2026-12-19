package io.github.scrcpyweb

import android.content.Context

data class AppSettings(
    val httpPort: Int = 8080,
    val httpsPort: Int = 8443,
    val maxSize: Int = 1280,
    val videoBitRateMbps: Int = 6,
    val maxFps: Int = 60,
    val audioEnabled: Boolean = true,
    val stayAwake: Boolean = true,
    val powerOffOnClose: Boolean = false,
    val requirePin: Boolean = true
)

class AppConfig(context: Context) {
    private val prefs = context.getSharedPreferences("scrcpyweb_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings = AppSettings(
        httpPort = prefs.getInt("http_port", 8080),
        httpsPort = prefs.getInt("https_port", 8443),
        maxSize = prefs.getInt("max_size", 1280),
        videoBitRateMbps = prefs.getInt("video_bitrate_mbps", 6),
        maxFps = prefs.getInt("max_fps", 60),
        audioEnabled = prefs.getBoolean("audio_enabled", true),
        stayAwake = prefs.getBoolean("stay_awake", true),
        powerOffOnClose = prefs.getBoolean("power_off_on_close", false),
        requirePin = prefs.getBoolean("require_pin", true)
    )

    fun save(settings: AppSettings) {
        prefs.edit()
            .putInt("http_port", settings.httpPort)
            .putInt("https_port", settings.httpsPort)
            .putInt("max_size", settings.maxSize)
            .putInt("video_bitrate_mbps", settings.videoBitRateMbps)
            .putInt("max_fps", settings.maxFps)
            .putBoolean("audio_enabled", settings.audioEnabled)
            .putBoolean("stay_awake", settings.stayAwake)
            .putBoolean("power_off_on_close", settings.powerOffOnClose)
            .putBoolean("require_pin", settings.requirePin)
            .apply()
    }
}
