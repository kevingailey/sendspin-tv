package dev.sendspintv.protocol

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Measures empirical audio chunk arrival jitter from Sendspin's `send_ahead` field
 * (spec: roles/player/v1.md#measuring-timing-parameters) and outputs debounced
 * `min_buffer_ms` recommendations.
 *
 * Uses a zero-allocation primitive DoubleArray ring buffer and throttled percentile
 * evaluation so recording 10–40 chunks/sec produces zero GC pressure.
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
    private val evalIntervalMs: Long = 1_000L,
) {
    private val ring = DoubleArray(windowSize)
    private val sortScratch = DoubleArray(windowSize)
    private var ringWriteIndex = 0
    private var ringCount = 0

    private var reportedBufferMs: Int = initialMinBufferMs.coerceIn(floorBufferMs, ceilingBufferMs)
    private var lastEvalWallMs: Long = 0L
    private var lastUpdateWallMs: Long = 0L
    private var sustainedCandidateSinceMs: Long = 0L

    @get:Synchronized
    val currentMinBufferMs: Int
        get() = reportedBufferMs

    @Synchronized
    fun reset() {
        ringWriteIndex = 0
        ringCount = 0
        lastEvalWallMs = 0L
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
        if (delayMs < -5_000.0 || delayMs > 10_000.0) return null

        ring[ringWriteIndex] = delayMs
        ringWriteIndex = (ringWriteIndex + 1) % windowSize
        if (ringCount < windowSize) ringCount++

        if (ringCount < minSamplesBeforeAdapt) return null

        // Throttle sorting/percentile evaluation to once per evalIntervalMs (~1 Hz)
        if (lastEvalWallMs != 0L && nowWallMs - lastEvalWallMs < evalIntervalMs) {
            return null
        }
        lastEvalWallMs = nowWallMs

        System.arraycopy(ring, 0, sortScratch, 0, ringCount)
        Arrays.sort(sortScratch, 0, ringCount)
        val median = sortScratch[ringCount / 2]
        val p98Index = ((ringCount - 1) * 0.98).toInt().coerceIn(0, ringCount - 1)
        val p98 = sortScratch[p98Index]

        val tailJitterMs = (p98 - median).coerceAtLeast(0.0)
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
