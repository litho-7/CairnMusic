package com.litho.cairn.player

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.pow

enum class EqPreset(
    val id: String,
    val label: String,
    val bandsDb: List<Float>
) {
    FLAT("flat", "平坦", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
    POP("pop", "流行", listOf(-1f, 1.5f, 3.5f, 3f, 1f, -0.5f, 1.5f, 2.5f, 2f, 1f)),
    ROCK("rock", "摇滚", listOf(4f, 3f, 1.5f, -1f, -1.5f, 0.5f, 2.5f, 3.5f, 4f, 3.5f)),
    BASS("bass", "重低音", listOf(6f, 5f, 3.5f, 1.5f, 0f, 0f, 0f, 0f, 0f, 0f)),
    VOCAL("vocal", "人声", listOf(-2f, -1.5f, -0.5f, 1.5f, 3.5f, 4f, 3f, 1.5f, 0f, -1f)),
    CLASSICAL("classical", "古典", listOf(3f, 2f, 1f, 0f, -0.5f, 0f, 1f, 2.5f, 3.5f, 3f)),
    ELECTRONIC("electronic", "电子", listOf(4.5f, 3.5f, 1f, -1f, 0f, 1.5f, 2f, 3.5f, 4.5f, 4f)),
    JAZZ("jazz", "爵士", listOf(2.5f, 1.5f, 0.5f, 1.5f, -1f, -1f, 0f, 1.5f, 2.5f, 2f)),
    SOFT("soft", "轻柔", listOf(1.5f, 1f, 0.5f, 0f, -0.5f, -1f, -1.5f, -2f, -2.5f, -3f)),
    CUSTOM("custom", "自定义", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f));

    companion object {
        val BUILT_IN: List<EqPreset> = entries.filterNot { it == CUSTOM }
        val BUILT_IN_IDS: Set<String> = BUILT_IN.mapTo(HashSet()) { it.id }

        fun fromId(id: String?): EqPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FLAT

        fun isCustomPresetId(id: String?): Boolean =
            !id.isNullOrBlank() && id.startsWith(CustomEqPreset.ID_PREFIX)

        fun isBuiltInId(id: String?): Boolean =
            !id.isNullOrBlank() && id in BUILT_IN_IDS
    }
}

/**
 * Editable 10-band equalizer scheme (covers both editable default schemes and user-created schemes).
 */
data class CustomEqPreset(
    val id: String,
    val name: String,
    val bandsDb: List<Float>,
    val updatedAtMs: Long = 0L
) {
    val isDefaultScheme: Boolean
        get() = EqPreset.isBuiltInId(id)

    val normalizedBands: List<Float>
        get() = List(AudioEffectsConfig.BAND_COUNT) { idx ->
            bandsDb.getOrElse(idx) { 0f }.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        }

    fun formatCurveSummary(): String {
        val bands = normalizedBands
        val low = (bands[0] + bands[1] + bands[2]) / 3f
        val mid = (bands[3] + bands[4] + bands[5] + bands[6]) / 4f
        val high = (bands[7] + bands[8] + bands[9]) / 3f
        return "低 ${formatSignedDb(low)} · 中 ${formatSignedDb(mid)} · 高 ${formatSignedDb(high)} dB"
    }

    private fun formatSignedDb(value: Float): String {
        val rounded = (value * 10f).toInt() / 10f
        return when {
            abs(rounded) < 0.05f -> "0.0"
            rounded > 0f -> String.format(Locale.US, "+%.1f", rounded)
            else -> String.format(Locale.US, "%.1f", rounded)
        }
    }

    companion object {
        const val ID_PREFIX = "user:"
        const val MAX_NAME_LENGTH = 24
        const val MAX_PRESET_COUNT = 48

        fun newId(): String = "$ID_PREFIX${UUID.randomUUID().toString().replace("-", "").take(12)}"

        fun sanitizeName(raw: String): String = raw.trim().take(MAX_NAME_LENGTH)

        fun defaultBuiltInSchemes(): List<CustomEqPreset> = EqPreset.BUILT_IN.map { preset ->
            CustomEqPreset(
                id = preset.id,
                name = preset.label,
                bandsDb = preset.bandsDb,
                updatedAtMs = 0L
            )
        }
    }
}

/**
 * Dependency-free JSON serializer/parser for [CustomEqPreset] lists (works on Android and pure JVM).
 */
object CustomEqPresetCodec {

    fun encode(presets: List<CustomEqPreset>): String = buildString(256) {
        append('[')
        presets.take(CustomEqPreset.MAX_PRESET_COUNT).forEachIndexed { idx, item ->
            if (idx > 0) append(',')
            append("{\"id\":")
            append(quote(item.id))
            append(",\"name\":")
            append(quote(item.name))
            append(",\"bands\":[")
            append(item.normalizedBands.joinToString(",") { formatBand(it) })
            append("],\"updatedAt\":")
            append(item.updatedAtMs.coerceAtLeast(0L))
            append('}')
        }
        append(']')
    }

    fun decode(rawJson: String?): List<CustomEqPreset> {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()
        return runCatching {
            val arr = MiniJsonArrayParser(trimmed).parseArray()
            val out = ArrayList<CustomEqPreset>(arr.size)
            val seenIds = HashSet<String>()
            for (elem in arr) {
                val obj = elem as? Map<*, *> ?: continue
                val rawId = (obj["id"] as? String)?.trim().orEmpty()
                val id = when {
                    EqPreset.isBuiltInId(rawId) -> rawId
                    rawId.startsWith(CustomEqPreset.ID_PREFIX) && rawId.length > CustomEqPreset.ID_PREFIX.length -> rawId
                    else -> CustomEqPreset.newId()
                }
                if (!seenIds.add(id)) continue
                val name = CustomEqPreset.sanitizeName((obj["name"] as? String).orEmpty())
                if (name.isEmpty()) continue
                val rawBands = (obj["bands"] as? List<*>).orEmpty()
                if (rawBands.size != AudioEffectsConfig.BAND_COUNT) continue
                val bands = rawBands.mapNotNull { b ->
                    when (b) {
                        is Number -> b.toFloat()
                        is String -> b.trim().toFloatOrNull()
                        else -> null
                    }?.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
                }
                if (bands.size != AudioEffectsConfig.BAND_COUNT) continue
                val updatedAt = when (val t = obj["updatedAt"]) {
                    is Number -> t.toLong().coerceAtLeast(0L)
                    is String -> t.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    else -> 0L
                }
                out.add(CustomEqPreset(id = id, name = name, bandsDb = bands, updatedAtMs = updatedAt))
                if (out.size >= CustomEqPreset.MAX_PRESET_COUNT) break
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun formatBand(v: Float): String {
        val clamped = v.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        return if (abs(clamped - clamped.toInt()) < 0.001f) {
            clamped.toInt().toString()
        } else {
            String.format(Locale.US, "%.1f", clamped)
        }
    }

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private class MiniJsonArrayParser(private val text: String) {
        private var pos = 0

        fun parseArray(): List<Any?> {
            skipWs()
            if (pos >= text.length || text[pos] != '[') return emptyList()
            pos++
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(parseValue())
                skipWs()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun parseObject(): Map<String, Any?> {
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos >= text.length || text[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                pos++
                map[key] = parseValue()
                skipWs()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= text.length) throw IllegalArgumentException("Unexpected end")
            return when (text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char at $pos")
            }
        }

        private fun parseString(): String {
            if (pos >= text.length || text[pos] != '"') throw IllegalArgumentException("Expected '\"' at $pos")
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= text.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val code = text.substring(pos, pos + 4).toInt(16)
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Bad escape \\$esc")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun parseLiteral(lit: String, value: Any?): Any? {
            if (text.startsWith(lit, pos)) {
                pos += lit.length
                return value
            }
            throw IllegalArgumentException("Invalid literal at $pos")
        }

        private fun skipWs() {
            while (pos < text.length && text[pos] in charArrayOf(' ', '\t', '\r', '\n')) pos++
        }
    }
}

enum class LoudnessTarget(
    val lufs: Float,
    val label: String
) {
    QUIET(-16.0f, "轻柔"),
    NORMAL(-14.0f, "标准"),
    LOUD(-11.0f, "响亮");

    companion object {
        fun fromLufs(lufs: Float): LoudnessTarget =
            entries.minByOrNull { abs(it.lufs - lufs) } ?: NORMAL
    }
}

data class AudioEffectsConfig(
    val musicVolumePercent: Int = DEFAULT_VOLUME_PERCENT,
    val loudnessEnabled: Boolean = false,
    val loudnessTargetLufs: Float = LoudnessTarget.NORMAL.lufs,
    val equalizerEnabled: Boolean = false,
    val eqPresetId: String = EqPreset.FLAT.id,
    val eqBandGainsDb: List<Float> = EqPreset.FLAT.bandsDb
) {
    val normalizedBands: List<Float>
        get() = List(BAND_COUNT) { idx ->
            eqBandGainsDb.getOrElse(idx) { 0f }.coerceIn(MIN_BAND_DB, MAX_BAND_DB)
        }

    val isEqActive: Boolean
        get() = equalizerEnabled && normalizedBands.any { abs(it) >= 0.05f }

    val isBypassed: Boolean
        get() = musicVolumePercent == DEFAULT_VOLUME_PERCENT && !loudnessEnabled && !isEqActive

    val isDefault: Boolean
        get() = musicVolumePercent == DEFAULT_VOLUME_PERCENT &&
            !loudnessEnabled &&
            !equalizerEnabled &&
            eqPresetId == EqPreset.FLAT.id &&
            normalizedBands.all { abs(it) < 0.05f }

    /**
     * Converts 0..150% UI volume to linear gain:
     * - 0%: mute (0.0)
     * - 1..100%: smooth perceptual curve (x^1.8)
     * - 101..150%: smooth preamp boost up to +6.0 dB (protected by DSP soft limiter)
     */
    fun masterGainLinear(): Float {
        val clamped = musicVolumePercent.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)
        return when {
            clamped <= 0 -> 0f
            clamped <= 100 -> (clamped / 100.0).pow(1.8).toFloat()
            else -> {
                val boostDb = ((clamped - 100) / 50.0) * MAX_PREAMP_BOOST_DB
                10.0.pow(boostDb / 20.0).toFloat()
            }
        }
    }

    fun formatVolumeLabel(): String {
        val clamped = musicVolumePercent.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)
        return if (clamped > 100) {
            val boostDb = ((clamped - 100) / 50.0) * MAX_PREAMP_BOOST_DB
            String.format(Locale.US, "%d%% (+%.1f dB)", clamped, boostDb)
        } else {
            "$clamped%"
        }
    }

    fun resolvePresetLabel(schemes: List<CustomEqPreset> = emptyList()): String {
        schemes.firstOrNull { it.id == eqPresetId }?.let { return it.name }
        if (EqPreset.isCustomPresetId(eqPresetId)) {
            return EqPreset.CUSTOM.label
        }
        return EqPreset.fromId(eqPresetId).label
    }

    fun formatSummary(schemes: List<CustomEqPreset> = emptyList()): String {
        val parts = ArrayList<String>(3)
        if (musicVolumePercent != DEFAULT_VOLUME_PERCENT) {
            parts.add("音量 $musicVolumePercent%")
        }
        if (loudnessEnabled) {
            parts.add("响度统一")
        }
        if (equalizerEnabled) {
            parts.add(resolvePresetLabel(schemes))
        }
        return if (parts.isEmpty()) "默认" else parts.joinToString(" · ")
    }

    companion object {
        const val BAND_COUNT = 10
        const val MIN_BAND_DB = -12f
        const val MAX_BAND_DB = 12f
        const val MIN_VOLUME_PERCENT = 0
        const val DEFAULT_VOLUME_PERCENT = 100
        const val MAX_VOLUME_PERCENT = 150
        const val MAX_PREAMP_BOOST_DB = 6.0

        val BAND_FREQUENCIES_HZ = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        val BAND_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    }
}

/**
 * SharedPreferences store for in-app audio gain, loudness normalization, 10-band EQ,
 * scratchpad custom curve, and unified editable EQ scheme catalog (including built-ins).
 */
class AudioEffectsPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _customPresets = MutableStateFlow(loadOrInitSchemes())
    val customPresets: StateFlow<List<CustomEqPreset>> = _customPresets.asStateFlow()

    private var customScratchBands: List<Float> = loadCustomScratchBands()

    private val _config = MutableStateFlow(loadConfig(_customPresets.value))
    val config: StateFlow<AudioEffectsConfig> = _config.asStateFlow()

    fun setMusicVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(AudioEffectsConfig.MIN_VOLUME_PERCENT, AudioEffectsConfig.MAX_VOLUME_PERCENT)
        update(_config.value.copy(musicVolumePercent = clamped))
    }

    fun setLoudnessEnabled(enabled: Boolean) {
        update(_config.value.copy(loudnessEnabled = enabled))
    }

    fun setLoudnessTarget(target: LoudnessTarget) {
        update(_config.value.copy(loudnessTargetLufs = target.lufs))
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        update(_config.value.copy(equalizerEnabled = enabled))
    }

    fun applyPreset(preset: EqPreset) {
        if (preset == EqPreset.CUSTOM) {
            val gains = if (hasSavedCustomScratch()) {
                customScratchBands
            } else {
                val current = _config.value.normalizedBands
                saveCustomScratchBands(current)
                current
            }
            update(
                _config.value.copy(
                    equalizerEnabled = true,
                    eqPresetId = EqPreset.CUSTOM.id,
                    eqBandGainsDb = gains
                )
            )
            return
        }
        val managed = _customPresets.value.firstOrNull { it.id == preset.id }
        val gains = managed?.normalizedBands ?: preset.bandsDb
        update(
            _config.value.copy(
                equalizerEnabled = true,
                eqPresetId = preset.id,
                eqBandGainsDb = gains
            )
        )
    }

    fun applyCustomPreset(presetId: String): CustomEqPreset? {
        val preset = _customPresets.value.firstOrNull { it.id == presetId } ?: return null
        update(
            _config.value.copy(
                equalizerEnabled = true,
                eqPresetId = preset.id,
                eqBandGainsDb = preset.normalizedBands
            )
        )
        return preset
    }

    fun saveCurrentAsCustomPreset(rawName: String): CustomEqPreset? {
        val name = CustomEqPreset.sanitizeName(rawName)
        if (name.isEmpty()) return null
        val currentList = _customPresets.value
        if (currentList.size >= CustomEqPreset.MAX_PRESET_COUNT) return null
        val created = CustomEqPreset(
            id = CustomEqPreset.newId(),
            name = name,
            bandsDb = _config.value.normalizedBands,
            updatedAtMs = System.currentTimeMillis()
        )
        saveCustomPresets(currentList + created)
        update(
            _config.value.copy(
                equalizerEnabled = true,
                eqPresetId = created.id,
                eqBandGainsDb = created.normalizedBands
            )
        )
        return created
    }

    fun overwriteCustomPresetWithCurrent(presetId: String): CustomEqPreset? {
        return updateSchemeBands(presetId, _config.value.normalizedBands)
    }

    fun updateSchemeBands(presetId: String, bandsDb: List<Float>): CustomEqPreset? {
        val currentList = _customPresets.value
        val idx = currentList.indexOfFirst { it.id == presetId }
        if (idx < 0) return null
        val normalized = List(AudioEffectsConfig.BAND_COUNT) { i ->
            bandsDb.getOrElse(i) { 0f }.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        }
        val updatedItem = currentList[idx].copy(
            bandsDb = normalized,
            updatedAtMs = System.currentTimeMillis()
        )
        val nextList = currentList.toMutableList().apply { this[idx] = updatedItem }
        saveCustomPresets(nextList)
        update(
            _config.value.copy(
                equalizerEnabled = true,
                eqPresetId = updatedItem.id,
                eqBandGainsDb = updatedItem.normalizedBands
            )
        )
        return updatedItem
    }

    fun renameCustomPreset(presetId: String, rawNewName: String): CustomEqPreset? {
        val name = CustomEqPreset.sanitizeName(rawNewName)
        if (name.isEmpty()) return null
        val currentList = _customPresets.value
        val idx = currentList.indexOfFirst { it.id == presetId }
        if (idx < 0) return null
        val renamed = currentList[idx].copy(name = name, updatedAtMs = System.currentTimeMillis())
        val nextList = currentList.toMutableList().apply { this[idx] = renamed }
        saveCustomPresets(nextList)
        if (_config.value.eqPresetId == presetId) {
            _config.value = _config.value.copy()
        }
        return renamed
    }

    fun deleteCustomPreset(presetId: String): Pair<CustomEqPreset, Int>? {
        val currentList = _customPresets.value
        val idx = currentList.indexOfFirst { it.id == presetId }
        if (idx < 0) return null
        val removed = currentList[idx]
        val nextList = currentList.toMutableList().apply { removeAt(idx) }
        saveCustomPresets(nextList)
        if (_config.value.eqPresetId == presetId) {
            val currentBands = _config.value.normalizedBands
            saveCustomScratchBands(currentBands)
            update(_config.value.copy(eqPresetId = EqPreset.CUSTOM.id, eqBandGainsDb = currentBands))
        }
        return removed to idx
    }

    fun restoreCustomPreset(preset: CustomEqPreset, index: Int = 0, activate: Boolean = false) {
        val currentList = _customPresets.value
        if (currentList.any { it.id == preset.id }) return
        if (currentList.size >= CustomEqPreset.MAX_PRESET_COUNT) return
        val nextList = currentList.toMutableList()
        nextList.add(index.coerceIn(0, nextList.size), preset)
        saveCustomPresets(nextList)
        if (activate) {
            applyCustomPreset(preset.id)
        }
    }

    /**
     * Restores all 9 default built-in schemes to their factory names & curves while preserving
     * any user-created (`user:...`) schemes.
     */
    fun restoreDefaultBuiltInPresets() {
        val userOnly = _customPresets.value.filter { !it.isDefaultScheme }
        val restored = (CustomEqPreset.defaultBuiltInSchemes() + userOnly)
            .take(CustomEqPreset.MAX_PRESET_COUNT)
        saveCustomPresets(restored)
        val activeId = _config.value.eqPresetId
        val activeMatch = restored.firstOrNull { it.id == activeId }
        if (activeMatch != null) {
            update(_config.value.copy(eqBandGainsDb = activeMatch.normalizedBands))
        }
    }

    fun suggestNewPresetName(): String {
        val existing = _customPresets.value.mapTo(HashSet()) { it.name }
        val userCount = _customPresets.value.count { !it.isDefaultScheme }
        var n = userCount + 1
        while (n <= 99) {
            val candidate = "自定义方案 $n"
            if (candidate !in existing) return candidate
            n++
        }
        return "自定义方案"
    }

    fun exportCustomPresetsJson(): String? =
        CustomEqPresetCodec.encode(_customPresets.value)

    fun importCustomPresetsJson(rawJson: String?) {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return
        val decoded = CustomEqPresetCodec.decode(trimmed)
        if (decoded.isEmpty()) return
        val hasBuiltInEntries = decoded.any { it.isDefaultScheme }
        if (hasBuiltInEntries) {
            // Unified catalog backup: restore exact imported list + keep any extra local user schemes.
            val merged = LinkedHashMap<String, CustomEqPreset>()
            for (item in decoded) merged[item.id] = item
            for (existing in _customPresets.value) {
                if (!existing.isDefaultScheme && existing.id !in merged && merged.size < CustomEqPreset.MAX_PRESET_COUNT) {
                    merged[existing.id] = existing
                }
            }
            saveCustomPresets(merged.values.toList())
        } else {
            // Legacy backup containing only `user:...` schemes: append to current catalog.
            val merged = LinkedHashMap<String, CustomEqPreset>()
            for (existing in _customPresets.value) merged[existing.id] = existing
            for (item in decoded) {
                if (merged.size < CustomEqPreset.MAX_PRESET_COUNT || item.id in merged) {
                    merged[item.id] = item
                }
            }
            saveCustomPresets(merged.values.toList())
        }
    }

    fun resolvePresetLabel(presetId: String = _config.value.eqPresetId): String =
        _config.value.copy(eqPresetId = presetId).resolvePresetLabel(_customPresets.value)

    fun formatSummary(): String = _config.value.formatSummary(_customPresets.value)

    fun setBandGain(bandIndex: Int, gainDb: Float, keepPresetId: String? = null) {
        if (bandIndex !in 0 until AudioEffectsConfig.BAND_COUNT) return
        val clamped = gainDb.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        val next = _config.value.normalizedBands.toMutableList()
        next[bandIndex] = clamped
        val targetId = keepPresetId ?: EqPreset.CUSTOM.id
        if (targetId == EqPreset.CUSTOM.id) {
            saveCustomScratchBands(next)
        }
        update(
            _config.value.copy(
                equalizerEnabled = true,
                eqPresetId = targetId,
                eqBandGainsDb = next
            )
        )
    }

    fun setAllBands(
        gainsDb: List<Float>,
        presetId: String = EqPreset.CUSTOM.id,
        enabled: Boolean = _config.value.equalizerEnabled
    ) {
        val normalized = List(AudioEffectsConfig.BAND_COUNT) { idx ->
            gainsDb.getOrElse(idx) { 0f }.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        }
        val resolvedId = resolveValidPresetId(presetId, _customPresets.value)
        if (resolvedId == EqPreset.CUSTOM.id) {
            saveCustomScratchBands(normalized)
        }
        update(
            _config.value.copy(
                equalizerEnabled = enabled,
                eqPresetId = resolvedId,
                eqBandGainsDb = normalized
            )
        )
    }

    fun replaceConfig(next: AudioEffectsConfig) {
        val resolvedId = resolveValidPresetId(next.eqPresetId, _customPresets.value)
        val sanitized = AudioEffectsConfig(
            musicVolumePercent = next.musicVolumePercent.coerceIn(
                AudioEffectsConfig.MIN_VOLUME_PERCENT,
                AudioEffectsConfig.MAX_VOLUME_PERCENT
            ),
            loudnessEnabled = next.loudnessEnabled,
            loudnessTargetLufs = LoudnessTarget.fromLufs(next.loudnessTargetLufs).lufs,
            equalizerEnabled = next.equalizerEnabled,
            eqPresetId = resolvedId,
            eqBandGainsDb = next.normalizedBands
        )
        if (resolvedId == EqPreset.CUSTOM.id) {
            saveCustomScratchBands(sanitized.normalizedBands)
        }
        update(sanitized)
    }

    fun resetAll() {
        val flatId = if (_customPresets.value.any { it.id == EqPreset.FLAT.id }) {
            EqPreset.FLAT.id
        } else {
            EqPreset.CUSTOM.id
        }
        update(AudioEffectsConfig(eqPresetId = flatId, eqBandGainsDb = EqPreset.FLAT.bandsDb))
    }

    private fun resolveValidPresetId(rawId: String?, schemeList: List<CustomEqPreset>): String {
        if (!rawId.isNullOrBlank()) {
            if (rawId == EqPreset.CUSTOM.id) return EqPreset.CUSTOM.id
            if (schemeList.any { it.id == rawId }) return rawId
        }
        return EqPreset.CUSTOM.id
    }

    private fun hasSavedCustomScratch(): Boolean = prefs.contains(KEY_CUSTOM_SCRATCH_BANDS)

    private fun saveCustomScratchBands(bands: List<Float>) {
        val normalized = List(AudioEffectsConfig.BAND_COUNT) { idx ->
            bands.getOrElse(idx) { 0f }.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB)
        }
        customScratchBands = normalized
        prefs.edit().putString(KEY_CUSTOM_SCRATCH_BANDS, normalized.joinToString(",")).apply()
    }

    private fun loadCustomScratchBands(): List<Float> =
        parseBandCsv(prefs.getString(KEY_CUSTOM_SCRATCH_BANDS, null)) ?: EqPreset.FLAT.bandsDb

    private fun saveCustomPresets(nextList: List<CustomEqPreset>) {
        _customPresets.value = nextList
        prefs.edit()
            .putBoolean(KEY_SCHEMES_CATALOG_V2, true)
            .putString(KEY_CUSTOM_PRESETS_JSON, CustomEqPresetCodec.encode(nextList))
            .apply()
    }

    private fun loadOrInitSchemes(): List<CustomEqPreset> {
        val initializedV2 = prefs.getBoolean(KEY_SCHEMES_CATALOG_V2, false)
        val decoded = CustomEqPresetCodec.decode(prefs.getString(KEY_CUSTOM_PRESETS_JSON, null))
        if (initializedV2) {
            return decoded
        }
        // Migrate fresh or legacy v1 installs into unified editable catalog (9 built-ins + legacy user schemes).
        val merged = LinkedHashMap<String, CustomEqPreset>()
        for (def in CustomEqPreset.defaultBuiltInSchemes()) {
            merged[def.id] = def
        }
        for (legacy in decoded) {
            merged[legacy.id] = legacy
        }
        val initial = merged.values.toList().take(CustomEqPreset.MAX_PRESET_COUNT)
        prefs.edit()
            .putBoolean(KEY_SCHEMES_CATALOG_V2, true)
            .putString(KEY_CUSTOM_PRESETS_JSON, CustomEqPresetCodec.encode(initial))
            .apply()
        return initial
    }

    private fun update(next: AudioEffectsConfig) {
        _config.value = next
        prefs.edit()
            .putInt(KEY_VOLUME_PERCENT, next.musicVolumePercent)
            .putBoolean(KEY_LOUDNESS_ENABLED, next.loudnessEnabled)
            .putFloat(KEY_LOUDNESS_TARGET_LUFS, next.loudnessTargetLufs)
            .putBoolean(KEY_EQ_ENABLED, next.equalizerEnabled)
            .putString(KEY_EQ_PRESET_ID, next.eqPresetId)
            .putString(KEY_EQ_BANDS, next.normalizedBands.joinToString(","))
            .apply()
    }

    private fun loadConfig(schemeList: List<CustomEqPreset>): AudioEffectsConfig {
        val vol = prefs.getInt(KEY_VOLUME_PERCENT, AudioEffectsConfig.DEFAULT_VOLUME_PERCENT)
            .coerceIn(AudioEffectsConfig.MIN_VOLUME_PERCENT, AudioEffectsConfig.MAX_VOLUME_PERCENT)
        val loudnessEnabled = prefs.getBoolean(KEY_LOUDNESS_ENABLED, false)
        val targetLufs = LoudnessTarget.fromLufs(
            prefs.getFloat(KEY_LOUDNESS_TARGET_LUFS, LoudnessTarget.NORMAL.lufs)
        ).lufs
        val eqEnabled = prefs.getBoolean(KEY_EQ_ENABLED, false)
        val presetId = resolveValidPresetId(prefs.getString(KEY_EQ_PRESET_ID, EqPreset.FLAT.id), schemeList)
        val parsedBands = parseBandCsv(prefs.getString(KEY_EQ_BANDS, null))
            ?: schemeList.firstOrNull { it.id == presetId }?.normalizedBands
            ?: EqPreset.fromId(presetId).bandsDb
        return AudioEffectsConfig(
            musicVolumePercent = vol,
            loudnessEnabled = loudnessEnabled,
            loudnessTargetLufs = targetLufs,
            equalizerEnabled = eqEnabled,
            eqPresetId = presetId,
            eqBandGainsDb = parsedBands
        )
    }

    private fun parseBandCsv(raw: String?): List<Float>? =
        raw?.split(',')
            ?.mapNotNull { it.trim().toFloatOrNull() }
            ?.takeIf { it.size == AudioEffectsConfig.BAND_COUNT }
            ?.map { it.coerceIn(AudioEffectsConfig.MIN_BAND_DB, AudioEffectsConfig.MAX_BAND_DB) }

    companion object {
        private const val PREFS_NAME = "cairn_audio_effects"
        private const val KEY_VOLUME_PERCENT = "music_volume_percent"
        private const val KEY_LOUDNESS_ENABLED = "loudness_enabled"
        private const val KEY_LOUDNESS_TARGET_LUFS = "loudness_target_lufs"
        private const val KEY_EQ_ENABLED = "eq_enabled"
        private const val KEY_EQ_PRESET_ID = "eq_preset_id"
        private const val KEY_EQ_BANDS = "eq_bands"
        private const val KEY_CUSTOM_SCRATCH_BANDS = "eq_custom_scratch_bands"
        private const val KEY_CUSTOM_PRESETS_JSON = "eq_custom_presets_json"
        private const val KEY_SCHEMES_CATALOG_V2 = "eq_schemes_catalog_v2"
    }
}
