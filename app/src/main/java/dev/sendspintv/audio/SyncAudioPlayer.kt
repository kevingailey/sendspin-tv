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
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    // Reusable buffers on playback thread
    private val audioTimestamp = AudioTimestamp()
    private var lastValidTsNano = 0L
    private var lastValidTsFrame = 0L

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
            // Cap queue to prevent unbounded memory growth if thread stalls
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
                // Keep chunks strictly before fromTimestampUs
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
    }

    override fun onOutputDelayChanged(outputDelayMs: Int) {
        this.outputDelayMs = outputDelayMs.coerceIn(0, 5000)
    }

    override fun onOutputHoldChanged(held: Boolean) {
        this.outputHeld = held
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
                // Re-fetch next chunk immediately on the new generation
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
        val pcmBytes = if (chunkFormat != null && chunkFormat.codec == "flac") {
            decodeFlacChunk(chunk, chunkFormat) ?: return
        } else {
            chunk.data
        }

        val bytesPerFrame = channels * 2 // 16-bit PCM
        if (pcmBytes.size < bytesPerFrame || pcmBytes.size % bytesPerFrame != 0) return

        val totalFrames = pcmBytes.size / bytesPerFrame
        val chunkDurationUs = totalFrames * 1_000_000L / sampleRate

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
                trimStartFrames = ((overlapUs * sampleRate) / 1_000_000L).toInt().coerceIn(0, totalFrames)
            }
            dropIncomingBeforeServerUs = Long.MIN_VALUE
        }
        if (trimStartFrames >= totalFrames) return

        val effectiveServerTsUs = chunk.timestampUs + (trimStartFrames * 1_000_000L / sampleRate)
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

        val pcmShorts = decodeLittleEndianShorts(
            data = pcmBytes,
            byteOffset = trimStartFrames * bytesPerFrame,
            byteLength = (totalFrames - trimStartFrames) * bytesPerFrame,
        )
        val availableFrames = pcmShorts.size / channels

        if (!streamStartedOnHardware) {
            val leadUs = targetClientUs - nowUs
            if (leadUs < -chunkDurationUs) {
                // Chunk is completely in the past -> drop to catch up
                return
            }
            if (leadUs < 0L) {
                // Partially late -> trim leading prefix in one shot
                val dropFrames = ((-leadUs) * sampleRate / 1_000_000L).toInt()
                if (dropFrames >= availableFrames) return
                val trimmed = pcmShorts.copyOfRange(dropFrames * channels, pcmShorts.size)
                startTrackAndWrite(track, trimmed, effectiveServerTsUs + (dropFrames * 1_000_000L / sampleRate))
                return
            }
            if (leadUs > 500L) {
                // Slightly early -> prepend exact silence frames so sample 0 lands on targetClientUs
                val silenceFrames = (leadUs * sampleRate / 1_000_000L).toInt().coerceAtMost(sampleRate / 2)
                if (silenceFrames > 0) {
                    val silence = ShortArray(silenceFrames * channels)
                    track.play()
                    reportRoutedDeviceIfChanged(track)
                    writeFrames(track, silence)
                    streamStartedOnHardware = true
                    writeAdjustedFrames(track, pcmShorts, correctionFrames = 0)
                    lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
                    return
                }
            }
            startTrackAndWrite(track, pcmShorts, effectiveServerTsUs)
            lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
            return
        }

        // Steady-state sync error calculation
        val predictedPlayTimeUs = estimateNextWritePlayTimeUs(track, nowUs)
        val errorUs = predictedPlayTimeUs - targetClientUs // >0 means late (drop), <0 means early (insert)

        when {
            abs(errorUs) > HARD_SNAP_THRESHOLD_US -> {
                if (errorUs > 0L) {
                    // Running far behind -> drop leading frames or entire chunk
                    val dropFrames = (errorUs * sampleRate / 1_000_000L).toInt()
                    if (dropFrames >= availableFrames) return
                    val trimmed = pcmShorts.copyOfRange(dropFrames * channels, pcmShorts.size)
                    writeAdjustedFrames(track, trimmed, correctionFrames = 0)
                } else {
                    // Running far ahead -> insert exact silence gap
                    val silenceFrames = ((-errorUs) * sampleRate / 1_000_000L).toInt().coerceAtMost(sampleRate / 2)
                    if (silenceFrames > 0) {
                        writeFrames(track, ShortArray(silenceFrames * channels))
                    }
                    writeAdjustedFrames(track, pcmShorts, correctionFrames = 0)
                }
            }
            abs(errorUs) <= DEADBAND_US -> {
                writeAdjustedFrames(track, pcmShorts, correctionFrames = 0)
            }
            else -> {
                // Soft correction: discrete frame drop/duplicate capped at ±0.5% of chunk
                val maxStep = floor(availableFrames * MAX_SPEED_DEVIATION).toInt().coerceAtLeast(1)
                val baseStep = maxOf(1, (21.0 * sampleRate / 1_000_000.0).roundToInt())
                val desiredFrames = (abs(errorUs) * sampleRate / 1_000_000L).toInt().coerceAtLeast(baseStep)
                val step = if (abs(errorUs) > 1_000L) {
                    minOf(maxStep, maxOf(baseStep, desiredFrames / 4))
                } else {
                    minOf(maxStep, baseStep)
                }
                // Negative correction = drop frames (catch up), positive = duplicate frames (slow down)
                val signedCorrection = if (errorUs > 0L) -step else step
                writeAdjustedFrames(track, pcmShorts, correctionFrames = signedCorrection)
            }
        }
        lastSubmittedEndServerUs = chunk.timestampUs + chunkDurationUs
    }

    private fun startTrackAndWrite(track: AudioTrack, samples: ShortArray, startServerTsUs: Long) {
        track.play()
        reportRoutedDeviceIfChanged(track)
        streamStartedOnHardware = true
        writeAdjustedFrames(track, samples, correctionFrames = 0)
        lastSubmittedEndServerUs = startServerTsUs + (samples.size / channels) * 1_000_000L / sampleRate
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
        if (track.getTimestamp(audioTimestamp) && audioTimestamp.nanoTime > 0L) {
            lastValidTsNano = audioTimestamp.nanoTime
            lastValidTsFrame = audioTimestamp.framePosition
        }
        if (lastValidTsNano > 0L) {
            val bufferedFrames = framesWritten - lastValidTsFrame
            val tsUs = lastValidTsNano / 1_000L
            return tsUs + (bufferedFrames * 1_000_000L / sampleRate)
        }
        // Fallback when HAL does not report AudioTimestamp
        val headFrames = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val bufferedFrames = (framesWritten - headFrames).coerceAtLeast(0L)
        return nowUs + (bufferedFrames * 1_000_000L / sampleRate)
    }

    private fun writeAdjustedFrames(track: AudioTrack, samples: ShortArray, correctionFrames: Int) {
        val frameCount = samples.size / channels
        if (frameCount <= 0) return

        val adjusted: ShortArray = when {
            correctionFrames == 0 -> samples
            correctionFrames < 0 -> {
                val drop = (-correctionFrames).coerceAtMost(frameCount - 1)
                if (drop <= 0) samples else dropFramesFromMiddle(samples, frameCount, drop)
            }
            else -> {
                duplicateFramesInMiddle(samples, frameCount, correctionFrames)
            }
        }

        applyPerceptualGainRamp(adjusted)
        writeFrames(track, adjusted)
    }

    private fun dropFramesFromMiddle(samples: ShortArray, frameCount: Int, dropCount: Int): ShortArray {
        val outFrames = frameCount - dropCount
        val out = ShortArray(outFrames * channels)
        val split = outFrames / 2
        System.arraycopy(samples, 0, out, 0, split * channels)
        val tailFrames = outFrames - split
        System.arraycopy(samples, (split + dropCount) * channels, out, split * channels, tailFrames * channels)
        return out
    }

    private fun duplicateFramesInMiddle(samples: ShortArray, frameCount: Int, dupCount: Int): ShortArray {
        val outFrames = frameCount + dupCount
        val out = ShortArray(outFrames * channels)
        val split = frameCount / 2
        System.arraycopy(samples, 0, out, 0, split * channels)
        val refIndex = (split - 1).coerceAtLeast(0) * channels
        for (i in 0 until dupCount) {
            for (c in 0 until channels) {
                out[(split + i) * channels + c] = samples[refIndex + c]
            }
        }
        val tailFrames = frameCount - split
        System.arraycopy(samples, split * channels, out, (split + dupCount) * channels, tailFrames * channels)
        return out
    }

    private fun applyPerceptualGainRamp(samples: ShortArray) {
        val targetGain = if (muted || outputHeld) {
            0.0f
        } else {
            (volume / 100.0).pow(1.5).toFloat().coerceIn(0f, 1f)
        }

        var g = currentGain
        if (abs(g - targetGain) < 1e-4f && abs(targetGain - 1.0f) < 1e-4f) {
            currentGain = 1.0f
            return
        }
        val step = 1.0f / GAIN_RAMP_FRAMES
        val frameCount = samples.size / channels
        for (f in 0 until frameCount) {
            if (g < targetGain) {
                g = minOf(targetGain, g + step)
            } else if (g > targetGain) {
                g = maxOf(targetGain, g - step)
            }
            val base = f * channels
            for (c in 0 until channels) {
                val scaled = (samples[base + c] * g).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                samples[base + c] = scaled.toShort()
            }
        }
        currentGain = g
    }

    private fun writeFrames(track: AudioTrack, samples: ShortArray) {
        var offset = 0
        while (offset < samples.size && running && streamActive) {
            val written = track.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                Log.w(TAG, "AudioTrack.write returned $written")
                break
            }
            offset += written
            framesWritten += (written / channels)
        }
    }

    private fun decodeFlacChunk(chunk: AudioChunk, format: AudioStreamConfig): ByteArray? {
        val header = format.codecHeader ?: return null
        val existing = flacDecoder
        val existingSig = flacHeaderSignature
        val decoder = if (existing != null && existingSig != null && existingSig.contentEquals(header)) {
            existing
        } else {
            existing?.release()
            try {
                FlacChunkDecoder(format.sampleRate, format.channels, header).also {
                    flacDecoder = it
                    flacHeaderSignature = header.copyOf()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to init FLAC decoder", e)
                flacDecoder = null
                flacHeaderSignature = null
                return null
            }
        }
        return try {
            decoder.decodeChunk(chunk.data, chunk.timestampUs)
        } catch (e: Exception) {
            Log.w(TAG, "FLAC chunk decode error: ${e.message}")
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

    private fun decodeLittleEndianShorts(data: ByteArray, byteOffset: Int, byteLength: Int): ShortArray {
        val count = byteLength / 2
        val out = ShortArray(count)
        ByteBuffer.wrap(data, byteOffset, byteLength)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(out)
        return out
    }

    companion object {
        private const val TAG = "SyncAudioPlayer"
        private const val MAX_QUEUED_CHUNKS = 256
        private const val STARTUP_PREFILL_US = 80_000L
        private const val DEADBAND_US = 100L
        private const val HARD_SNAP_THRESHOLD_US = 50_000L
        private const val MAX_SPEED_DEVIATION = 0.005
        private const val GAIN_RAMP_FRAMES = 720 // ~15 ms at 48 kHz
    }
}
