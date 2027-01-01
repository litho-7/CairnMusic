package com.litho.cairn.player

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LyricFontSize(val label: String, val activeSp: Float, val inactiveSp: Float, val translationSp: Float) {
    SMALL("小", 20f, 16f, 12f),
    MEDIUM("中", 24f, 18f, 14f),
    LARGE("大", 28f, 22f, 14f);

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

enum class WaveformDisplayMode(val label: String) {
    OFF("关闭"),
    COVER_ONLY("仅封面页"),
    LYRICS_ONLY("仅歌词页"),
    BOTH("封面与歌词页均显示");

    val isEnabled: Boolean get() = this != OFF

    fun isVisibleIn(showingLyrics: Boolean): Boolean = when (this) {
        OFF -> false
        COVER_ONLY -> !showingLyrics
        LYRICS_ONLY -> showingLyrics
        BOTH -> true
    }

    companion object {
        fun fromName(name: String?): WaveformDisplayMode? =
            entries.firstOrNull { it.name == name }
    }
}

enum class PlayMode(val label: String) {
    LIST_REPEAT("列表循环"),
    SINGLE_REPEAT("单曲循环"),
    SHUFFLE("随机播放");

    companion object {
        fun fromName(name: String?): PlayMode =
            entries.firstOrNull { it.name == name } ?: LIST_REPEAT
    }
}

data class ShufflePreference(
    /** Horizontal axis: -1f (rarely played) to +1f (frequently played). */
    val familiarity: Float = 0f,
    /** Vertical axis: -1f (style jump) to +1f (style similar). */
    val similarity: Float = 0f
) {
    fun clamped(): ShufflePreference = ShufflePreference(
        familiarity = familiarity.coerceIn(-1f, 1f),
        similarity = similarity.coerceIn(-1f, 1f)
    )
}

/**
 * Lightweight SharedPreferences-backed configuration for the Player & Lyrics UI.
 */
class PlayerPreferences(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _dynamicBackground = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC_BG, false))
    val dynamicBackground: StateFlow<Boolean> = _dynamicBackground.asStateFlow()

    private val _waveformDisplayMode = MutableStateFlow(loadInitialWaveformMode())
    val waveformDisplayMode: StateFlow<WaveformDisplayMode> = _waveformDisplayMode.asStateFlow()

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

    private val _pullToDismissEnabled = MutableStateFlow(prefs.getBoolean(KEY_PULL_TO_DISMISS, false))
    val pullToDismissEnabled: StateFlow<Boolean> = _pullToDismissEnabled.asStateFlow()

    private val _tapLyricToSeek = MutableStateFlow(prefs.getBoolean(KEY_TAP_LYRIC_TO_SEEK, false))
    val tapLyricToSeek: StateFlow<Boolean> = _tapLyricToSeek.asStateFlow()

    private val _lyricDepth = MutableStateFlow(prefs.getBoolean(KEY_LYRIC_DEPTH, false))
    val lyricDepth: StateFlow<Boolean> = _lyricDepth.asStateFlow()

    private val _lyricKaraokeLift = MutableStateFlow(prefs.getBoolean(KEY_LYRIC_KARAOKE_LIFT, true))
    val lyricKaraokeLift: StateFlow<Boolean> = _lyricKaraokeLift.asStateFlow()

    private val _lyricVerbatimGradient = MutableStateFlow(prefs.getBoolean(KEY_LYRIC_VERBATIM_GRADIENT, true))
    val lyricVerbatimGradient: StateFlow<Boolean> = _lyricVerbatimGradient.asStateFlow()

    private val _lyricsCompactControls = MutableStateFlow(prefs.getBoolean(KEY_LYRICS_COMPACT_CONTROLS, false))
    val lyricsCompactControls: StateFlow<Boolean> = _lyricsCompactControls.asStateFlow()

    private val _lyricOffsetMs = MutableStateFlow(prefs.getLong(KEY_LYRIC_OFFSET_MS, 0L))
    val lyricOffsetMs: StateFlow<Long> = _lyricOffsetMs.asStateFlow()

    private val _playMode = MutableStateFlow(
        PlayMode.fromName(prefs.getString(KEY_PLAY_MODE, PlayMode.LIST_REPEAT.name))
    )
    val playMode: StateFlow<PlayMode> = _playMode.asStateFlow()

    private val _shufflePreference = MutableStateFlow(
        ShufflePreference(
            familiarity = prefs.getFloat(KEY_SHUFFLE_FAMILIARITY, 0f),
            similarity = prefs.getFloat(KEY_SHUFFLE_SIMILARITY, 0f)
        ).clamped()
    )
    val shufflePreference: StateFlow<ShufflePreference> = _shufflePreference.asStateFlow()

    private fun loadInitialWaveformMode(): WaveformDisplayMode {
        val savedName = prefs.getString(KEY_WAVEFORM_DISPLAY_MODE, null)
        WaveformDisplayMode.fromName(savedName)?.let { return it }
        return if (prefs.getBoolean(KEY_WAVEFORM, false)) {
            WaveformDisplayMode.COVER_ONLY
        } else {
            WaveformDisplayMode.OFF
        }
    }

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

    fun setWaveformDisplayMode(mode: WaveformDisplayMode) {
        if (_waveformDisplayMode.value == mode) return
        prefs.edit()
            .putString(KEY_WAVEFORM_DISPLAY_MODE, mode.name)
            .putBoolean(KEY_WAVEFORM, mode.isEnabled)
            .apply()
        _waveformDisplayMode.value = mode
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

    fun setPullToDismissEnabled(enabled: Boolean) {
        if (_pullToDismissEnabled.value == enabled) return
        prefs.edit().putBoolean(KEY_PULL_TO_DISMISS, enabled).apply()
        _pullToDismissEnabled.value = enabled
    }

    fun togglePullToDismissEnabled(): Boolean {
        val next = !_pullToDismissEnabled.value
        setPullToDismissEnabled(next)
        return next
    }

    fun setTapLyricToSeek(enabled: Boolean) {
        if (_tapLyricToSeek.value == enabled) return
        prefs.edit().putBoolean(KEY_TAP_LYRIC_TO_SEEK, enabled).apply()
        _tapLyricToSeek.value = enabled
    }

    fun toggleTapLyricToSeek(): Boolean {
        val next = !_tapLyricToSeek.value
        setTapLyricToSeek(next)
        return next
    }

    fun setLyricDepth(enabled: Boolean) {
        if (_lyricDepth.value == enabled) return
        prefs.edit().putBoolean(KEY_LYRIC_DEPTH, enabled).apply()
        _lyricDepth.value = enabled
    }

    fun setLyricKaraokeLift(enabled: Boolean) {
        if (_lyricKaraokeLift.value == enabled) return
        prefs.edit().putBoolean(KEY_LYRIC_KARAOKE_LIFT, enabled).apply()
        _lyricKaraokeLift.value = enabled
    }

    fun setLyricVerbatimGradient(enabled: Boolean) {
        if (_lyricVerbatimGradient.value == enabled) return
        prefs.edit().putBoolean(KEY_LYRIC_VERBATIM_GRADIENT, enabled).apply()
        _lyricVerbatimGradient.value = enabled
    }

    fun setLyricsCompactControls(compact: Boolean) {
        if (_lyricsCompactControls.value == compact) return
        prefs.edit().putBoolean(KEY_LYRICS_COMPACT_CONTROLS, compact).apply()
        _lyricsCompactControls.value = compact
    }

    fun toggleLyricsCompactControls(): Boolean {
        val next = !_lyricsCompactControls.value
        setLyricsCompactControls(next)
        return next
    }

    fun setLyricOffsetMs(offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-15_000L, 15_000L)
        if (_lyricOffsetMs.value == clamped) return
        prefs.edit().putLong(KEY_LYRIC_OFFSET_MS, clamped).apply()
        _lyricOffsetMs.value = clamped
    }

    fun adjustLyricOffsetMs(deltaMs: Long): Long {
        val next = (_lyricOffsetMs.value + deltaMs).coerceIn(-15_000L, 15_000L)
        setLyricOffsetMs(next)
        return next
    }

    fun setPlayMode(mode: PlayMode) {
        if (_playMode.value == mode) return
        prefs.edit().putString(KEY_PLAY_MODE, mode.name).apply()
        _playMode.value = mode
    }

    fun setShufflePreference(preference: ShufflePreference) {
        val clamped = preference.clamped()
        if (_shufflePreference.value == clamped) return
        prefs.edit()
            .putFloat(KEY_SHUFFLE_FAMILIARITY, clamped.familiarity)
            .putFloat(KEY_SHUFFLE_SIMILARITY, clamped.similarity)
            .apply()
        _shufflePreference.value = clamped
    }

    companion object {
        private const val PREFS_NAME = "cairn_player_prefs"
        private const val KEY_DYNAMIC_BG = "dynamic_background"
        private const val KEY_WAVEFORM = "waveform_enabled"
        private const val KEY_WAVEFORM_DISPLAY_MODE = "waveform_display_mode"
        private const val KEY_SHOW_TRANSLATION = "show_lyric_translation"
        private const val KEY_LYRIC_FONT_SIZE = "lyric_font_size"
        private const val KEY_LYRIC_ALIGNMENT = "lyric_alignment"
        private const val KEY_PULL_TO_DISMISS = "pull_to_dismiss_enabled"
        private const val KEY_TAP_LYRIC_TO_SEEK = "tap_lyric_to_seek"
        private const val KEY_LYRIC_DEPTH = "lyric_depth"
        private const val KEY_LYRIC_KARAOKE_LIFT = "lyric_karaoke_lift"
        private const val KEY_LYRIC_VERBATIM_GRADIENT = "lyric_verbatim_gradient"
        private const val KEY_LYRICS_COMPACT_CONTROLS = "lyrics_compact_controls"
        private const val KEY_LYRIC_OFFSET_MS = "lyric_offset_ms"
        private const val KEY_PLAY_MODE = "play_mode"
        private const val KEY_SHUFFLE_FAMILIARITY = "shuffle_familiarity"
        private const val KEY_SHUFFLE_SIMILARITY = "shuffle_similarity"
    }
}
