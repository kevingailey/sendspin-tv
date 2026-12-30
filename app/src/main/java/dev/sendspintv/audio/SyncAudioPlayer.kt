package dev.sendspintv.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import dev.sendspintv.protocol.AudioChunk
import dev.sendspintv.protocol.AudioOutputSink
import dev.sendspintv.protocol.AudioStreamConfig
import dev.sendspintv.protocol.SendspinTimeFilter
import java.util.Arrays
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Synchronized 48 kHz / 16-bit stereo PCM & FLAC AudioTrack player implementing Sendspin's
 * timestamp scheduling, DAC clock tracking, smooth perceptual volume ramp, and
 * discrete frame insert/drop soft drift correction (spec: roles/player/v1.md).
 *
 * Uses pre-allocated scratch buffers on the audio thread for zero steady-state GC churn.
 */
class SyncAudioPlayer(
    private val clockUs: () -> Long = { System.nanoTime() / 1_000L },
    private val onRoutedDeviceChanged: ((AudioDeviceInfo?) -> Unit)? = null,
) : AudioOutputSink {

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val chunkQueue = ArrayDeque<AudioChunk>()

    @Volatile
    private var running = false
    private var playbackThread: Thread? = null

    @Volatile
    private var streamActive = false

    @Volatile
    private var activeTimeFilter: SendspinTimeFilter? = null

    @Volatile
    private var sampleRate = 48_000

    @Volatile
    private var channels = 2

    @Volatile
    private var outputDelayMs = 0

    @Volatile
    private var volume = 100

    @Volatile
    private var muted = false

    @Volatile
    private var outputHeld = false

    @Volatile
    private var targetGain = 1.0f

    @Volatile
    private var generation = 0L

    // Guarded by playbackThread + queueLock reset
    private var audioTrack: AudioTrack? = null
    private var flacDecoder: FlacChunkDecoder? = null
    private var flacHeaderSignature: ByteArray? = null
    private var framesWritten = 0L
    private var streamStartedOnHardware = false
    private var lastSubmittedEndServerUs = Long.MIN_VALUE
    private var dropIncomingBeforeServerUs = Long.MIN_VALUE
    private var currentGain = 1.0f
    private var lastReportedRoutedDeviceId = -1

    // Reusable scratch buffers on playback thread (zero per-chunk allocation)
    private var pcmScratch = ShortArray(INITIAL_SCRATCH_SAMPLES)
    private var adjustedScratch = ShortArray(INITIAL_SCRATCH_SAMPLES)
    private val silenceScratch = ShortArray(SILENCE_SLICE_SAMPLES)

    private val audioTimestamp = AudioTimestamp()
    private var lastValidTsNano = 0L
    private var lastValidTsFrame = 0L
    private var lastTsQueryUs = 0L

    override fun onStreamStart(
        config: AudioStreamConfig,
        timeFilter: SendspinTimeFilter,
        outputDelayMs: Int,
    ) {
        queueLock.withLock {
            this.sampleRate = config.sampleRate
            this.channels = config.channels
            this.activeTimeFilter = timeFilter
            this.outputDelayMs = outputDelayMs
            if (!streamActive) {
                streamActive = true
                generation++
                chunkQueue.clear()
                dropIncomingBeforeServerUs = Long.MIN_VALUE
                ensureThreadStartedLocked()
            }
            queueNotEmpty.signalAll()
        }
    }

    override fun onAudioChunk(chunk: AudioChunk) {
        if (!streamActive) return
        queueLock.withLock {
            if (!streamActive) return
            while (chunkQueue.size >= MAX_QUEUED_CHUNKS) {
                chunkQueue.removeFirst()
            }
            chunkQueue.addLast(chunk)
            queueNotEmpty.signal()
        }
    }

    override fun onStreamClear(fromTimestampUs: Long?) {
        queueLock.withLock {
            if (fromTimestampUs == null) {
                chunkQueue.clear()
                generation++
                dropIncomingBeforeServerUs = Long.MIN_VALUE
                queueNotEmpty.signalAll()
            } else {
                val kept = ArrayDeque<AudioChunk>(chunkQueue.size)
                for (c in chunkQueue) {
                    if (c.timestampUs < fromTimestampUs) {
                        kept.addLast(c)
                    }
                }
                chunkQueue.clear()
                chunkQueue.addAll(kept)
                if (lastSubmittedEndServerUs > fromTimestampUs) {
                    dropIncomingBeforeServerUs = lastSubmittedEndServerUs
                }
                queueNotEmpty.signalAll()
            }
        }
    }

    override fun onStreamEnd() {
        queueLock.withLock {
            streamActive = false
            chunkQueue.clear()
            generation++
            dropIncomingBeforeServerUs = Long.MIN_VALUE
            queueNotEmpty.signalAll()
        }
    }

    override fun onVolumeChanged(volume: Int, muted: Boolean) {
        this.volume = volume.coerceIn(0, 100)
        this.muted = muted
        recomputeTargetGain()
    }

    override fun onOutputDelayChanged(outputDelayMs: Int) {
        this.outputDelayMs = outputDelayMs.coerceIn(0, 5000)
    }

    override fun onOutputHoldChanged(held: Boolean) {
        this.outputHeld = held
        recomputeTargetGain()
    }

    private fun recomputeTargetGain() {
        targetGain = if (muted || outputHeld) {
            0.0f
        } else {
            (volume / 100.0).pow(1.5).toFloat().coerceIn(0f, 1f)
        }
    }

    fun release() {
        queueLock.withLock {
            streamActive = false
            running = false
            chunkQueue.clear()
            generation++
            queueNotEmpty.signalAll()
        }
        try {
            playbackThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        playbackThread = null
    }

    private fun ensureThreadStartedLocked() {
        if (running && playbackThread?.isAlive == true) return
        running = true
        val t = Thread(::playbackLoop, "SendspinAudio")
        playbackThread = t
        t.start()
    }

    private fun playbackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Exception) {
        }

        var localGen = -1L

        while (running) {
            var chunk: AudioChunk? = null
            var active = false
            var currentGen = 0L

            queueLock.withLock {
                while (running && (!streamActive || chunkQueue.isEmpty()) && generation == localGen) {
                    queueNotEmpty.awaitNanos(50_000_000L)
                }
                active = streamActive
                currentGen = generation
                if (active && currentGen == localGen && chunkQueue.isNotEmpty()) {
                    chunk = chunkQueue.removeFirst()
                }
            }

            if (!running) break

            if (currentGen != localGen) {
                localGen = currentGen
                resetHardwareTrack(keepAllocated = active)
                if (!active) continue
                continue
            }

            if (!active) {
                resetHardwareTrack(keepAllocated = false)
                continue
            }

            val nextChunk = chunk ?: continue
            processChunk(nextChunk, localGen)
        }

        resetHardwareTrack(keepAllocated = false)
    }

    private fun processChunk(chunk: AudioChunk, expectedGen: Long) {
        val filter = activeTimeFilter ?: return
        val chunkFormat = chunk.format

        val pcmBytes: ByteArray
        val pcmByteLen: Int
        if (chunkFormat != null && chunkFormat.codec == "flac") {
            val decoder = ensureFlacDecoder(chunkFormat) ?: return
            val len = try {
                decoder.decodeChunkIntoScratch(chunk.data, chunk.timestampUs)
            } catch (e: Exception) {
                Log.w(TAG, "FLAC chunk decode error: ${e.message}")
                return
            }
            if (len <= 0) return
            pcmBytes = decoder.pcmScratch
            pcmByteLen = len
        } else {
            pcmBytes = chunk.data
            pcmByteLen = chunk.data.size
        }

        val ch = channels
        val sr = sampleRate
        val bytesPerFrame = ch * 2 // 16-bit PCM
        if (pcmByteLen < bytesPerFrame || pcmByteLen % bytesPerFrame != 0) return

        val totalFrames = pcmByteLen / bytesPerFrame
        val chunkDurationUs = totalFrames * 1_000_000L / sr

        // Handle partial stream/clear overlap with already-submitted hardware audio
        var trimStartFrames = 0
        val dropBefore = dropIncomingBeforeServerUs
        if (dropBefore != Long.MIN_VALUE) {
            val chunkEndServerUs = chunk.timestampUs + chunkDurationUs
            if (chunkEndServerUs <= dropBefore) {
                return
            }
            if (chunk.timestampUs < dropBefore) {
                val overlapUs = dropBefore - chunk.timestampUs
                trimStartFrames = ((overlapUs * sr) / 1_000_000L).toInt().coerceIn(0, totalFrames)
            }
            dropIncomingBeforeServerUs = Long.MIN_VALUE
        }
        if (trimStartFrames >= totalFrames) return

        val effectiveServerTsUs = chunk.timestampUs + (trimStartFrames * 1_000_000L / sr)
        val targetClientUs = filter.computeClientTime(effectiveServerTsUs) - (outputDelayMs * 1_000L)

        // Wait until we are within pre-fill window before writing startup audio
        if (!streamStartedOnHardware) {
            while (running && streamActive && generation == expectedGen) {
                val nowUs = clockUs()
                val waitUs = targetClientUs - nowUs - STARTUP_PREFILL_US
                if (waitUs <= 0L) break
                val sleepMs = (waitUs / 1_000L).coerceIn(1L, 25L)
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (!running || !streamActive || generation != expectedGen) return
        }

        val track = ensureAudioTrack() ?: return
        val nowUs = clockUs()

        val availableFrames = totalFrames - trimStartFrames
        val availableSamples = availableFrames * ch
        decodeLittleEndianIntoScratch(
            data = pcmBytes,
            byteOffset = trimStartFrames * bytesPerFrame,
            sampleCount = availableSamples,
        )

        if (!streamStartedOnHardware) {
            val leadUs = targetClientUs - nowUs
            if (leadUs < -chunkDurationUs) {
                return
            }
            if (leadUs < 0L) {
                val dropFrames = ((-leadUs) * sr / 1_000_000L).toInt()
                if (dropFrames >= availableFrames) return
                val startSample = dropFrames * ch
                startTrackAndWrite(
                    track = track,
                    samples = pcmScratch,
                    sampleOffset = startSample,
                    sampleCount = availableSamples - startSample,
                    startServerTsUs = effectiveServerTsUs + (dropFrames * 1_000_000L / sr),
                )
                return
            }
            if (leadUs > 500L) {
                val silenceFrames = (leadUs * sr / 1_000_000L).toInt().coerceAtMost(sr / 2)
                if (silenceFrames > 0) {
                    track.play()
                    reportRoutedDeviceIfChanged(track)
                    writeSilenceFrames(track, silenceFrames)
                    streamStartedOnHardware = true
                    writeAdjustedFrames(track, pcmScratch, 0, availableSamples, correctionFrames = 0)
                    lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
                    return
                }
            }
            startTrackAndWrite(track, pcmScratch, 0, availableSamples, effectiveServerTsUs)
            lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
            return
        }

        // Steady-state sync error calculation
        val predictedPlayTimeUs = estimateNextWritePlayTimeUs(track, nowUs)
        val errorUs = predictedPlayTimeUs - targetClientUs

        when {
            abs(errorUs) > HARD_SNAP_THRESHOLD_US -> {
                if (errorUs > 0L) {
                    val dropFrames = (errorUs * sr / 1_000_000L).toInt()
                    if (dropFrames >= availableFrames) return
                    val startSample = dropFrames * ch
                    writeAdjustedFrames(track, pcmScratch, startSample, availableSamples - startSample, correctionFrames = 0)
                } else {
                    val silenceFrames = ((-errorUs) * sr / 1_000_000L).toInt().coerceAtMost(sr / 2)
                    if (silenceFrames > 0) {
                        writeSilenceFrames(track, silenceFrames)
                    }
                    writeAdjustedFrames(track, pcmScratch, 0, availableSamples, correctionFrames = 0)
                }
            }
            abs(errorUs) <= DEADBAND_US -> {
                writeAdjustedFrames(track, pcmScratch, 0, availableSamples, correctionFrames = 0)
            }
            else -> {
                val maxStep = floor(availableFrames * MAX_SPEED_DEVIATION).toInt().coerceAtLeast(1)
                val baseStep = maxOf(1, (21.0 * sr / 1_000_000.0).roundToInt())
                val desiredFrames = (abs(errorUs) * sr / 1_000_000L).toInt().coerceAtLeast(baseStep)
                val step = if (abs(errorUs) > 1_000L) {
                    minOf(maxStep, maxOf(baseStep, desiredFrames / 4))
                } else {
                    minOf(maxStep, baseStep)
                }
                val signedCorrection = if (errorUs > 0L) -step else step
                writeAdjustedFrames(track, pcmScratch, 0, availableSamples, correctionFrames = signedCorrection)
            }
        }
        lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
    }

    private fun startTrackAndWrite(
        track: AudioTrack,
        samples: ShortArray,
        sampleOffset: Int,
        sampleCount: Int,
        startServerTsUs: Long,
    ) {
        track.play()
        reportRoutedDeviceIfChanged(track)
        streamStartedOnHardware = true
        writeAdjustedFrames(track, samples, sampleOffset, sampleCount, correctionFrames = 0)
        lastSubmittedEndServerUs = startServerTsUs + (sampleCount / channels) * 1_000_000L / sampleRate
    }

    private fun reportRoutedDeviceIfChanged(track: AudioTrack) {
        val cb = onRoutedDeviceChanged ?: return
        val routed = try {
            track.routedDevice
        } catch (_: Exception) {
            null
        } ?: return
        if (routed.id != lastReportedRoutedDeviceId) {
            lastReportedRoutedDeviceId = routed.id
            cb(routed)
        }
    }

    private fun estimateNextWritePlayTimeUs(track: AudioTrack, nowUs: Long): Long {
        // Throttle HAL/Binder getTimestamp IPC to once every ~100 ms
        if (lastValidTsNano == 0L || nowUs - lastTsQueryUs >= TIMESTAMP_QUERY_INTERVAL_US) {
            lastTsQueryUs = nowUs
            if (track.getTimestamp(audioTimestamp) && audioTimestamp.nanoTime > 0L) {
                lastValidTsNano = audioTimestamp.nanoTime
                lastValidTsFrame = audioTimestamp.framePosition
            }
        }
        if (lastValidTsNano > 0L) {
            val bufferedFrames = framesWritten - lastValidTsFrame
            val tsUs = lastValidTsNano / 1_000L
            return tsUs + (bufferedFrames * 1_000_000L / sampleRate)
        }
        val headFrames = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val bufferedFrames = (framesWritten - headFrames).coerceAtLeast(0L)
        return nowUs + (bufferedFrames * 1_000_000L / sampleRate)
    }

    private fun writeAdjustedFrames(
        track: AudioTrack,
        samples: ShortArray,
        sampleOffset: Int,
        sampleCount: Int,
        correctionFrames: Int,
    ) {
        val ch = channels
        val frameCount = sampleCount / ch
        if (frameCount <= 0) return

        val outBuf: ShortArray
        val outOffset: Int
        val outCount: Int

        when {
            correctionFrames == 0 -> {
                outBuf = samples
                outOffset = sampleOffset
                outCount = sampleCount
            }
            correctionFrames < 0 -> {
                val drop = (-correctionFrames).coerceAtMost(frameCount - 1)
                if (drop <= 0) {
                    outBuf = samples
                    outOffset = sampleOffset
                    outCount = sampleCount
                } else {
                    outCount = dropFramesIntoAdjustedScratch(samples, sampleOffset, frameCount, drop, ch)
                    outBuf = adjustedScratch
                    outOffset = 0
                }
            }
            else -> {
                outCount = duplicateFramesIntoAdjustedScratch(samples, sampleOffset, frameCount, correctionFrames, ch)
                outBuf = adjustedScratch
                outOffset = 0
            }
        }

        applyPerceptualGainRamp(outBuf, outOffset, outCount, ch)
        writeFrames(track, outBuf, outOffset, outCount)
    }

    private fun dropFramesIntoAdjustedScratch(
        samples: ShortArray,
        sampleOffset: Int,
        frameCount: Int,
        dropCount: Int,
        ch: Int,
    ): Int {
        val outFrames = frameCount - dropCount
        val outSamples = outFrames * ch
        ensureAdjustedCapacity(outSamples)
        val split = outFrames / 2
        System.arraycopy(samples, sampleOffset, adjustedScratch, 0, split * ch)
        val tailFrames = outFrames - split
        System.arraycopy(
            samples,
            sampleOffset + (split + dropCount) * ch,
            adjustedScratch,
            split * ch,
            tailFrames * ch,
        )
        return outSamples
    }

    private fun duplicateFramesIntoAdjustedScratch(
        samples: ShortArray,
        sampleOffset: Int,
        frameCount: Int,
        dupCount: Int,
        ch: Int,
    ): Int {
        val outFrames = frameCount + dupCount
        val outSamples = outFrames * ch
        ensureAdjustedCapacity(outSamples)
        val split = frameCount / 2
        System.arraycopy(samples, sampleOffset, adjustedScratch, 0, split * ch)
        val refIndex = sampleOffset + (split - 1).coerceAtLeast(0) * ch
        for (i in 0 until dupCount) {
            val dst = (split + i) * ch
            for (c in 0 until ch) {
                adjustedScratch[dst + c] = samples[refIndex + c]
            }
        }
        val tailFrames = frameCount - split
        System.arraycopy(
            samples,
            sampleOffset + split * ch,
            adjustedScratch,
            (split + dupCount) * ch,
            tailFrames * ch,
        )
        return outSamples
    }

    private fun applyPerceptualGainRamp(samples: ShortArray, sampleOffset: Int, sampleCount: Int, ch: Int) {
        val target = targetGain
        var g = currentGain

        // Fast path: unity gain (common case on TVs controlled by AVR/TV remote)
        if (abs(g - target) < 1e-4f && abs(target - 1.0f) < 1e-4f) {
            currentGain = 1.0f
            return
        }
        // Fast path: steady mute/hold -> zero fill without per-sample multiplication
        if (abs(g - target) < 1e-4f && target == 0.0f) {
            currentGain = 0.0f
            Arrays.fill(samples, sampleOffset, sampleOffset + sampleCount, 0.toShort())
            return
        }

        val step = 1.0f / GAIN_RAMP_FRAMES
        val frameCount = sampleCount / ch
        for (f in 0 until frameCount) {
            if (g < target) {
                g = minOf(target, g + step)
            } else if (g > target) {
                g = maxOf(target, g - step)
            }
            val base = sampleOffset + f * ch
            for (c in 0 until ch) {
                val scaled = (samples[base + c] * g).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                samples[base + c] = scaled.toShort()
            }
        }
        currentGain = g
    }

    private fun writeSilenceFrames(track: AudioTrack, totalFrames: Int) {
        var remainingSamples = totalFrames * channels
        while (remainingSamples > 0 && running && streamActive) {
            val slice = minOf(remainingSamples, silenceScratch.size)
            writeFrames(track, silenceScratch, 0, slice)
            remainingSamples -= slice
        }
    }

    private fun writeFrames(track: AudioTrack, samples: ShortArray, startOffset: Int, count: Int) {
        var writtenTotal = 0
        while (writtenTotal < count && running && streamActive) {
            val written = track.write(
                samples,
                startOffset + writtenTotal,
                count - writtenTotal,
                AudioTrack.WRITE_BLOCKING,
            )
            if (written <= 0) {
                Log.w(TAG, "AudioTrack.write returned $written")
                break
            }
            writtenTotal += written
            framesWritten += (written / channels)
        }
    }

    private fun decodeLittleEndianIntoScratch(data: ByteArray, byteOffset: Int, sampleCount: Int) {
        ensurePcmCapacity(sampleCount)
        var bIdx = byteOffset
        val dst = pcmScratch
        for (s in 0 until sampleCount) {
            val lo = data[bIdx].toInt() and 0xFF
            val hi = data[bIdx + 1].toInt()
            dst[s] = ((hi shl 8) or lo).toShort()
            bIdx += 2
        }
    }

    private fun ensurePcmCapacity(requiredSamples: Int) {
        if (pcmScratch.size >= requiredSamples) return
        var newCap = pcmScratch.size
        while (newCap < requiredSamples) newCap = newCap shl 1
        pcmScratch = ShortArray(newCap)
    }

    private fun ensureAdjustedCapacity(requiredSamples: Int) {
        if (adjustedScratch.size >= requiredSamples) return
        var newCap = adjustedScratch.size
        while (newCap < requiredSamples) newCap = newCap shl 1
        adjustedScratch = ShortArray(newCap)
    }

    private fun ensureFlacDecoder(format: AudioStreamConfig): FlacChunkDecoder? {
        val header = format.codecHeader ?: return null
        val existing = flacDecoder
        val existingSig = flacHeaderSignature
        if (existing != null && existingSig != null && existingSig.contentEquals(header)) {
            return existing
        }
        existing?.release()
        return try {
            FlacChunkDecoder(format.sampleRate, format.channels, header).also {
                flacDecoder = it
                flacHeaderSignature = header.copyOf()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to init FLAC decoder", e)
            flacDecoder = null
            flacHeaderSignature = null
            null
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let { if (it.state == AudioTrack.STATE_INITIALIZED) return it }
        resetHardwareTrack(keepAllocated = false)

        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val targetBuf = maxOf(minBuf * 4, sampleRate * channels * 2 * 200 / 1000)

        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            framesWritten = 0L
            streamStartedOnHardware = false
            lastValidTsNano = 0L
            lastValidTsFrame = 0L
            lastTsQueryUs = 0L
            track
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioTrack", e)
            null
        }
    }

    private fun resetHardwareTrack(keepAllocated: Boolean) {
        val track = audioTrack
        framesWritten = 0L
        streamStartedOnHardware = false
        lastValidTsNano = 0L
        lastValidTsFrame = 0L
        lastTsQueryUs = 0L
        lastSubmittedEndServerUs = Long.MIN_VALUE
        lastReportedRoutedDeviceId = -1
        if (keepAllocated) {
            flacDecoder?.flush()
        } else {
            flacDecoder?.release()
            flacDecoder = null
            flacHeaderSignature = null
        }
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                if (!keepAllocated) {
                    track.release()
                    audioTrack = null
                }
            } catch (_: Exception) {
                try {
                    track.release()
                } catch (_: Exception) {
                }
                audioTrack = null
            }
        }
    }

    companion object {
        private const val TAG = "SyncAudioPlayer"
        private const val MAX_QUEUED_CHUNKS = 256
        private const val INITIAL_SCRATCH_SAMPLES = 8192
        private const val SILENCE_SLICE_SAMPLES = 4096
        private const val STARTUP_PREFILL_US = 80_000L
        private const val TIMESTAMP_QUERY_INTERVAL_US = 100_000L
        private const val DEADBAND_US = 100L
        private const val HARD_SNAP_THRESHOLD_US = 50_000L
        private const val MAX_SPEED_DEVIATION = 0.005
        private const val GAIN_RAMP_FRAMES = 720 // ~15 ms at 48 kHz
    }
}
