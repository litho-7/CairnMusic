package com.litho.cairn.player

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LyricFontSize(val label: String, val activeSp: Float, val inactiveSp: Float, val translationSp: Float) {
    SMALL("小", 20f, 14f, 12f),
    MEDIUM("中", 24f, 16f, 14f),
    LARGE("大", 28f, 18f, 14f);

    companion object {
        fun fromName(name: String?): LyricFontSize =
            entries.firstOrNull { it.name == name } ?: MEDIUM
    }
}

enum class LyricAlignment(val label: String) {
    LEFT("左对齐"),
    CENTER("居中");

    companion object {
        fun fromName(name: String?): LyricAlignment =
            entries.firstOrNull { it.name == name } ?: LEFT
    }
}

/**
 * Lightweight SharedPreferences-backed configuration for the redesigned Player & Lyrics UI.
 */
class PlayerPreferences(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _dynamicBackground = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC_BG, false))
    val dynamicBackground: StateFlow<Boolean> = _dynamicBackground.asStateFlow()

    private val _waveformEnabled = MutableStateFlow(prefs.getBoolean(KEY_WAVEFORM, false))
    val waveformEnabled: StateFlow<Boolean> = _waveformEnabled.asStateFlow()

    private val _showTranslation = MutableStateFlow(prefs.getBoolean(KEY_SHOW_TRANSLATION, true))
    val showTranslation: StateFlow<Boolean> = _showTranslation.asStateFlow()

    private val _lyricFontSize = MutableStateFlow(
        LyricFontSize.fromName(prefs.getString(KEY_LYRIC_FONT_SIZE, LyricFontSize.MEDIUM.name))
    )
    val lyricFontSize: StateFlow<LyricFontSize> = _lyricFontSize.asStateFlow()

    private val _lyricAlignment = MutableStateFlow(
        LyricAlignment.fromName(prefs.getString(KEY_LYRIC_ALIGNMENT, LyricAlignment.LEFT.name))
    )
    val lyricAlignment: StateFlow<LyricAlignment> = _lyricAlignment.asStateFlow()

    fun setDynamicBackground(enabled: Boolean) {
        if (_dynamicBackground.value == enabled) return
        prefs.edit().putBoolean(KEY_DYNAMIC_BG, enabled).apply()
        _dynamicBackground.value = enabled
    }

    fun toggleDynamicBackground(): Boolean {
        val next = !_dynamicBackground.value
        setDynamicBackground(next)
        return next
    }

    fun setWaveformEnabled(enabled: Boolean) {
        if (_waveformEnabled.value == enabled) return
        prefs.edit().putBoolean(KEY_WAVEFORM, enabled).apply()
        _waveformEnabled.value = enabled
    }

    fun toggleWaveformEnabled(): Boolean {
        val next = !_waveformEnabled.value
        setWaveformEnabled(next)
        return next
    }

    fun setShowTranslation(show: Boolean) {
        if (_showTranslation.value == show) return
        prefs.edit().putBoolean(KEY_SHOW_TRANSLATION, show).apply()
        _showTranslation.value = show
    }

    fun toggleShowTranslation(): Boolean {
        val next = !_showTranslation.value
        setShowTranslation(next)
        return next
    }

    fun setLyricFontSize(size: LyricFontSize) {
        if (_lyricFontSize.value == size) return
        prefs.edit().putString(KEY_LYRIC_FONT_SIZE, size.name).apply()
        _lyricFontSize.value = size
    }

    fun setLyricAlignment(alignment: LyricAlignment) {
        if (_lyricAlignment.value == alignment) return
        prefs.edit().putString(KEY_LYRIC_ALIGNMENT, alignment.name).apply()
        _lyricAlignment.value = alignment
    }

    companion object {
        private const val PREFS_NAME = "cairn_player_prefs"
        private const val KEY_DYNAMIC_BG = "dynamic_background"
        private const val KEY_WAVEFORM = "waveform_enabled"
        private const val KEY_SHOW_TRANSLATION = "show_lyric_translation"
        private const val KEY_LYRIC_FONT_SIZE = "lyric_font_size"
        private const val KEY_LYRIC_ALIGNMENT = "lyric_alignment"
    }
}
