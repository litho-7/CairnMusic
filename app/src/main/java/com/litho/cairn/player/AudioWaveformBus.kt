package com.litho.cairn.player

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Zero-allocation event bus forwarding 24-band audio spectrum levels from
 * [CairnPlaybackService] to active UI observers when the waveform option is enabled.
 */
class AudioWaveformBus {

    fun interface Listener {
        fun onWaveformUpdated(levels: FloatArray)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val latestLevels = FloatArray(BAND_COUNT)

    fun isObserved(): Boolean = listeners.isNotEmpty()

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onWaveformUpdated(latestLevels)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun publish(levels: FloatArray) {
        val count = minOf(levels.size, BAND_COUNT)
        for (i in 0 until count) {
            latestLevels[i] = levels[i]
        }
        if (listeners.isEmpty()) return
        val snapshot = latestLevels.copyOf()
        for (listener in listeners) {
            listener.onWaveformUpdated(snapshot)
        }
    }

    fun clear() {
        latestLevels.fill(0f)
        if (listeners.isEmpty()) return
        val zeros = FloatArray(BAND_COUNT)
        for (listener in listeners) {
            listener.onWaveformUpdated(zeros)
        }
    }

    companion object {
        const val BAND_COUNT = 24
    }
}
