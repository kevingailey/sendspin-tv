package dev.sendspintv.protocol

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Measures empirical audio chunk arrival jitter from Sendspin's `send_ahead` field
 * (spec: roles/player/v1.md#measuring-timing-parameters) and outputs debounced
 * `min_buffer_ms` recommendations.
 */
class JitterEstimator(
    private val initialMinBufferMs: Int = SendspinSession.MIN_BUFFER_MS,
    private val floorBufferMs: Int = 150,
    private val ceilingBufferMs: Int = 1500,
    private val baseMarginMs: Int = 120,
    private val windowSize: Int = 150,
    private val minSamplesBeforeAdapt: Int = 30,
    private val hysteresisMs: Int = 40,
    private val minUpdateIntervalMs: Long = 15_000L,
) {
    private val samplesMs = ArrayDeque<Double>(windowSize)
    private var reportedBufferMs: Int = initialMinBufferMs.coerceIn(floorBufferMs, ceilingBufferMs)
    private var lastUpdateWallMs: Long = 0L
    private var sustainedCandidateSinceMs: Long = 0L

    @get:Synchronized
    val currentMinBufferMs: Int
        get() = reportedBufferMs

    @Synchronized
    fun reset() {
        samplesMs.clear()
        sustainedCandidateSinceMs = 0L
    }

    /**
     * Records a chunk arrival using spec formula:
     * `delay = arrival - compute_client_time(timestamp - send_ahead)`
     *
     * Ignores saturation sentinels `0` and `0xFFFFFFFF` (4294967295) per spec.
     * Returns the new `min_buffer_ms` if a debounced update should be reported to the server,
     * or `null` if unchanged.
     */
    @Synchronized
    fun recordChunk(
        chunk: AudioChunk,
        timeFilter: SendspinTimeFilter,
        nowWallMs: Long = System.currentTimeMillis(),
    ): Int? {
        if (!timeFilter.isReady) return null
        if (chunk.sendAheadUs == 0L || chunk.sendAheadUs == SATURATED_SEND_AHEAD_US) {
            return null
        }

        val serverTransmitUs = chunk.timestampUs - chunk.sendAheadUs
        val expectedClientTransmitUs = timeFilter.computeClientTime(serverTransmitUs)
        val delayMs = (chunk.arrivalClientUs - expectedClientTransmitUs) / 1_000.0
        // Ignore obviously bogus outliers from clock resets
        if (delayMs < -5_000.0 || delayMs > 10_000.0) return null

        if (samplesMs.size >= windowSize) {
            samplesMs.removeFirst()
        }
        samplesMs.addLast(delayMs)

        if (samplesMs.size < minSamplesBeforeAdapt) return null

        val sorted = samplesMs.sorted()
        val median = sorted[sorted.size / 2]
        val p98Index = ((sorted.size - 1) * 0.98).toInt().coerceIn(0, sorted.lastIndex)
        val p98 = sorted[p98Index]

        // Jitter spread above median (handles slight constant network/clock asymmetry) + safety margin
        val tailJitterMs = (p98 - median).coerceAtLeast(0.0)
        // Quantize to 25ms steps to avoid noisy tiny changes
        val rawTarget = ceil((tailJitterMs + baseMarginMs) / 25.0).toInt() * 25
        val targetBufferMs = rawTarget.coerceIn(floorBufferMs, ceilingBufferMs)

        if (abs(targetBufferMs - reportedBufferMs) < hysteresisMs) {
            sustainedCandidateSinceMs = 0L
            return null
        }

        if (sustainedCandidateSinceMs == 0L) {
            sustainedCandidateSinceMs = nowWallMs
            return null
        }

        val sustainedMs = nowWallMs - sustainedCandidateSinceMs
        val sinceLastUpdateMs = nowWallMs - lastUpdateWallMs
        if (sustainedMs >= SUSTAINED_SHIFT_MS && (lastUpdateWallMs == 0L || sinceLastUpdateMs >= minUpdateIntervalMs)) {
            reportedBufferMs = targetBufferMs
            lastUpdateWallMs = nowWallMs
            sustainedCandidateSinceMs = 0L
            return reportedBufferMs
        }
        return null
    }

    companion object {
        const val SATURATED_SEND_AHEAD_US = 4_294_967_295L
        private const val SUSTAINED_SHIFT_MS = 8_000L
    }
}
