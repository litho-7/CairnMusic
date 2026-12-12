package com.litho.cairn.lyrics

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.litho.cairn.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pluggable status bar lyric output using the widely adopted Meizu/Flyme ticker notification
 * convention (supported by Flyme, HyperOS/MIUI patches, ColorOS plugins, LyricGetter, etc.).
 */
class StatusBarLyricController(private val appContext: Context) {

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val _enabledFlow = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    val isEnabled: Boolean get() = _enabledFlow.value

    private var channelCreated = false

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabledFlow.value = enabled
        if (!enabled) {
            clear()
        }
    }

    fun toggle(): Boolean {
        val next = !isEnabled
        setEnabled(next)
        return next
    }

    @SuppressLint("MissingPermission")
    fun showLine(line: String) {
        if (!isEnabled || line.isBlank()) return
        if (!canPostNotification()) return

        ensureChannel()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle(appContext.getString(R.string.app_name))
            .setContentText(line)
            .setTicker(line)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        // Meizu / Flyme status bar lyric flags recognized by domestic ROMs & third-party lyric hooks
        notification.flags = notification.flags or FLAG_ALWAYS_SHOW_TICKER or FLAG_ONLY_UPDATE_TICKER
        notification.extras.putString("ticker_icon_switch", "false")

        runCatching {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    fun clear() {
        runCatching {
            notificationManager.cancel(NOTIFICATION_ID)
        }
    }

    private fun canPostNotification(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel() {
        if (channelCreated) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "状态栏歌词",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
        channelCreated = true
    }

    companion object {
        private const val PREFS_NAME = "cairn_prefs"
        private const val KEY_ENABLED = "status_bar_lyric_enabled"
        private const val CHANNEL_ID = "cairn_status_bar_lyric"
        private const val NOTIFICATION_ID = 4102
        private const val FLAG_ALWAYS_SHOW_TICKER = 0x01000000
        private const val FLAG_ONLY_UPDATE_TICKER = 0x02000000
    }
}
