package dev.sendspintv.protocol

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Two-dimensional Kalman filter for Sendspin clock synchronization (spec: messaging.md).
 * Tracks `offset` (server_time - client_time in microseconds) and `drift` (rate of change of offset).
 */
class SendspinTimeFilter(
    private val processStdDev: Double = 0.0,
    private val driftProcessStdDev: Double = 1e-11,
    private val forgetFactor: Double = 2.0,
    private val adaptiveCutoff: Double = 3.0,
    private val minSamples: Int = 100,
    private val driftSignificanceThreshold: Double = 2.0,
    private val maxErrorScale: Double = 0.5,
) {
    private var offset: Double = 0.0
    private var drift: Double = 0.0
    private var pOo: Double = Double.POSITIVE_INFINITY
    private var pOd: Double = 0.0
    private var pDd: Double = 0.0
    private var lastUpdate: Long = 0L
    private var sampleCount: Int = 0
    private var useDrift: Boolean = false

    @get:Synchronized
    val count: Int
        get() = sampleCount

    @get:Synchronized
    val isReady: Boolean
        get() = sampleCount >= 1

    @get:Synchronized
    val offsetStdDevUs: Double
        get() = if (pOo.isFinite()) sqrt(pOo) else Double.POSITIVE_INFINITY

    @Synchronized
    fun reset() {
        offset = 0.0
        drift = 0.0
        pOo = Double.POSITIVE_INFINITY
        pOd = 0.0
        pDd = 0.0
        lastUpdate = 0L
        sampleCount = 0
        useDrift = false
    }

    /**
     * Feeds a single server/time exchange into the filter.
     * Returns the computed `max_error` in microseconds, or -1 if discarded.
     */
    @Synchronized
    fun updateFromExchange(t1: Long, t2: Long, t3: Long, t4: Long): Long {
        // Integer division truncating toward zero per spec
        val measurement = ((t2 - t1) + (t3 - t4)) / 2L
        val maxError = ((t4 - t1) - (t3 - t2)) / 2L
        val timeAdded = t4
        if (!update(measurement, maxError, timeAdded)) return -1L
        return maxError
    }

    @Synchronized
    fun update(measurement: Long, maxError: Long, timeAdded: Long): Boolean {
        if (maxError <= 0L || (sampleCount > 0 && timeAdded <= lastUpdate)) {
            return false
        }
        val dt = (timeAdded - lastUpdate).toDouble()
        lastUpdate = timeAdded

        val std = maxErrorScale * maxError.toDouble()
        val r = std * std

        if (sampleCount == 0) {
            offset = measurement.toDouble()
            pOo = r
            drift = 0.0
            sampleCount = 1
            return true
        }

        if (sampleCount == 1) {
            drift = (measurement.toDouble() - offset) / dt
            pDd = (pOo + r) / (dt * dt)
            offset = measurement.toDouble()
            pOo = r
            sampleCount = 2
            return true
        }

        // Predict
        val offsetP = offset + drift * dt
        var pOoP = pOo + 2.0 * pOd * dt + pDd * dt * dt + (processStdDev * processStdDev) * dt
        var pOdP = pOd + pDd * dt
        var pDdP = pDd + (driftProcessStdDev * driftProcessStdDev) * dt

        val y = measurement.toDouble() - offsetP
        if (sampleCount < minSamples) {
            sampleCount++
        } else if (abs(y) > adaptiveCutoff * maxError.toDouble()) {
            val ff2 = forgetFactor * forgetFactor
            pOoP *= ff2
            pOdP *= ff2
            pDdP *= ff2
        }

        // Correct
        val s = pOoP + r
        val kO = pOoP / s
        val kD = pOdP / s
        offset = offsetP + kO * y
        drift += kD * y
        pOo = pOoP - kO * pOoP
        pOd = pOdP - kD * pOoP
        pDd = pDdP - kD * pOdP

        useDrift = (drift * drift) > (driftSignificanceThreshold * driftSignificanceThreshold * pDd)
        return true
    }

    @Synchronized
    fun computeServerTime(tClientUs: Long): Long {
        val d = if (useDrift) drift else 0.0
        return tClientUs + roundHalfAwayFromZero(offset + d * (tClientUs - lastUpdate).toDouble())
    }

    @Synchronized
    fun computeClientTime(tServerUs: Long): Long {
        val d = if (useDrift) drift else 0.0
        return roundHalfAwayFromZero((tServerUs.toDouble() - offset + d * lastUpdate.toDouble()) / (1.0 + d))
    }

    companion object {
        fun computeExchangeSample(t1: Long, t2: Long, t3: Long, t4: Long): TimeSample {
            val measurement = ((t2 - t1) + (t3 - t4)) / 2L
            val maxError = ((t4 - t1) - (t3 - t2)) / 2L
            return TimeSample(measurement = measurement, maxError = maxError, timeAdded = t4)
        }

        /** Spec: round to nearest integer, halves rounded away from zero. */
        internal fun roundHalfAwayFromZero(value: Double): Long {
            return if (value >= 0.0) {
                floor(value + 0.5).toLong()
            } else {
                -floor(-value + 0.5).toLong()
            }
        }
    }
}

data class TimeSample(
    val measurement: Long,
    val maxError: Long,
    val timeAdded: Long,
)
