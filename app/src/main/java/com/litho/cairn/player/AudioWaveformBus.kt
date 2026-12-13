package com.litho.cairn.player

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Zero-allocation event bus & bounded time-sliced ring buffer forwarding 24-band
 * audio spectrum snapshots from [CairnPlaybackService] to active UI observers.
 */
class AudioWaveformBus {

    fun interface Listener {
        fun onWaveformUpdated(levels: FloatArray)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val latestLevels = FloatArray(BAND_COUNT)

    private val queueLock = Any()
    private val ringLevels = Array(RING_CAPACITY) { FloatArray(BAND_COUNT) }
    private val ringDurationsMs = FloatArray(RING_CAPACITY)
    private var ringHead = 0
    private var ringTail = 0
    private var ringCount = 0
    private var headElapsedMs = 0f

    fun isObserved(): Boolean = listeners.isNotEmpty()

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onWaveformUpdated(latestLevels)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Enqueues a time-sliced spectrum snapshot computed from [durationMs] of decoded PCM audio.
     */
    fun enqueueSlice(levels: FloatArray, durationMs: Float) {
        if (listeners.isEmpty()) return
        val safeDur = durationMs.coerceIn(4f, 60f)
        val count = minOf(levels.size, BAND_COUNT)
        var shouldNotify = false
        synchronized(queueLock) {
            // Keep ring tightly synced to live playback (~240ms cap); drop oldest if full
            if (ringCount >= RING_CAPACITY) {
                ringHead = (ringHead + 1) % RING_CAPACITY
                ringCount--
                headElapsedMs = 0f
            }
            val slot = ringLevels[ringTail]
            for (i in 0 until count) {
                slot[i] = levels[i]
                latestLevels[i] = levels[i]
            }
            ringDurationsMs[ringTail] = safeDur
            ringTail = (ringTail + 1) % RING_CAPACITY
            ringCount++
            if (ringCount == 1) {
                shouldNotify = true
            }
        }
        if (shouldNotify) {
            for (listener in listeners) {
                listener.onWaveformUpdated(latestLevels)
            }
        }
    }

    /**
     * Advances the spectrum ring buffer by [dtMs] on each display Vsync frame and writes
     * smoothly interpolated band levels into [outLevels]. Returns true if fresh queued data was read.
     */
    fun consumeFrame(dtMs: Float, outLevels: FloatArray): Boolean {
        val countOut = minOf(outLevels.size, BAND_COUNT)
        synchronized(queueLock) {
            if (ringCount <= 0) return false

            headElapsedMs += dtMs.coerceIn(1f, 50f)
            // If producer ran far ahead, trim excess backlog smoothly so visuals stay close to audio
            while (ringCount > TARGET_MAX_BUFFERED_SLICES) {
                ringHead = (ringHead + 1) % RING_CAPACITY
                ringCount--
                headElapsedMs = 0f
            }
            while (ringCount > 1 && headElapsedMs >= ringDurationsMs[ringHead]) {
                headElapsedMs -= ringDurationsMs[ringHead]
                ringHead = (ringHead + 1) % RING_CAPACITY
                ringCount--
            }

            val cur = ringLevels[ringHead]
            val curDur = ringDurationsMs[ringHead].coerceAtLeast(1f)
            if (ringCount > 1) {
                val nextIdx = (ringHead + 1) % RING_CAPACITY
                val next = ringLevels[nextIdx]
                val frac = (headElapsedMs / curDur).coerceIn(0f, 1f)
                for (i in 0 until countOut) {
                    outLevels[i] = cur[i] + (next[i] - cur[i]) * frac
                }
            } else {
                for (i in 0 until countOut) {
                    outLevels[i] = cur[i]
                }
                if (headElapsedMs >= curDur) {
                    ringHead = (ringHead + 1) % RING_CAPACITY
                    ringCount = 0
                    headElapsedMs = 0f
                }
            }
            return true
        }
    }

    fun publish(levels: FloatArray) {
        enqueueSlice(levels, 12f)
    }

    fun clear() {
        synchronized(queueLock) {
            ringHead = 0
            ringTail = 0
            ringCount = 0
            headElapsedMs = 0f
            latestLevels.fill(0f)
        }
        if (listeners.isEmpty()) return
        val zeros = FloatArray(BAND_COUNT)
        for (listener in listeners) {
            listener.onWaveformUpdated(zeros)
        }
    }

    companion object {
        const val BAND_COUNT = 24
        private const val RING_CAPACITY = 48
        private const val TARGET_MAX_BUFFERED_SLICES = 20
    }
}
