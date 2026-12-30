package dev.sendspintv.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import dev.sendspintv.protocol.ProtocolViolationException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64

data class FlacStreamInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
)

/**
 * Pure-JVM validator for Sendspin's required 42-byte FLAC `codec_header`
 * (`fLaC` marker + 38-byte STREAMINFO metadata block, ignoring last-metadata-block flag).
 */
object FlacHeaderValidator {
    const val HEADER_LENGTH = 42

    fun decodeAndValidate(
        codecHeaderBase64: String?,
        expectedSampleRate: Int,
        expectedChannels: Int,
        expectedBitDepth: Int,
    ): ByteArray {
        if (codecHeaderBase64.isNullOrEmpty()) {
            throw ProtocolViolationException("FLAC stream/start missing codec_header")
        }
        val raw = try {
            Base64.getDecoder().decode(codecHeaderBase64)
        } catch (_: Exception) {
            throw ProtocolViolationException("Invalid Base64 in FLAC codec_header")
        }
        val info = parseHeader(raw)
        if (info.sampleRate != expectedSampleRate ||
            info.channels != expectedChannels ||
            info.bitDepth != expectedBitDepth
        ) {
            throw ProtocolViolationException(
                "FLAC STREAMINFO (${info.sampleRate}Hz/${info.channels}ch/${info.bitDepth}b) " +
                    "does not match stream/start (${expectedSampleRate}Hz/${expectedChannels}ch/${expectedBitDepth}b)"
            )
        }
        return raw
    }

    fun parseHeader(raw: ByteArray): FlacStreamInfo {
        if (raw.size != HEADER_LENGTH) {
            throw ProtocolViolationException("FLAC codec_header must be 42 bytes, got ${raw.size}")
        }
        if (raw[0] != 'f'.code.toByte() ||
            raw[1] != 'L'.code.toByte() ||
            raw[2] != 'a'.code.toByte() ||
            raw[3] != 'C'.code.toByte()
        ) {
            throw ProtocolViolationException("FLAC codec_header missing fLaC marker")
        }
        // Ignore bit 7 (last-metadata-block flag) per Sendspin spec
        val blockType = raw[4].toInt() and 0x7F
        if (blockType != 0) {
            throw ProtocolViolationException("FLAC metadata block type must be STREAMINFO (0), got $blockType")
        }
        val blockLen = ((raw[5].toInt() and 0xFF) shl 16) or
            ((raw[6].toInt() and 0xFF) shl 8) or
            (raw[7].toInt() and 0xFF)
        if (blockLen != 34) {
            throw ProtocolViolationException("FLAC STREAMINFO block length must be 34, got $blockLen")
        }

        val b18 = raw[18].toInt() and 0xFF
        val b19 = raw[19].toInt() and 0xFF
        val b20 = raw[20].toInt() and 0xFF
        val b21 = raw[21].toInt() and 0xFF

        val sampleRate = (b18 shl 12) or (b19 shl 4) or (b20 ushr 4)
        val channels = ((b20 ushr 1) and 0x07) + 1
        val bitDepth = (((b20 and 0x01) shl 4) or (b21 ushr 4)) + 1

        return FlacStreamInfo(sampleRate = sampleRate, channels = channels, bitDepth = bitDepth)
    }

    /** Returns a copy of the 42-byte header with the last-metadata-block bit set for MediaCodec csd-0. */
    fun toMediaCodecCsd(rawHeader42: ByteArray): ByteArray {
        val copy = rawHeader42.copyOf()
        copy[4] = (copy[4].toInt() or 0x80).toByte()
        return copy
    }
}

/**
 * Wraps Android's built-in AOSP FLAC `MediaCodec` decoder to decode whole Sendspin FLAC chunks
 * into 16-bit little-endian interleaved PCM bytes.
 */
class FlacChunkDecoder(
    private val sampleRate: Int,
    private val channels: Int,
    header42: ByteArray,
) {
    private val csd0 = FlacHeaderValidator.toMediaCodecCsd(header42)
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
        }
        val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        mc.configure(format, null, null, 0)
        mc.start()
        codec = mc
    }

    /**
     * Decodes a chunk containing one or more complete FLAC frames into raw 16-bit LE PCM bytes.
     */
    fun decodeChunk(flacBytes: ByteArray, ptsUs: Long): ByteArray {
        val mc = codec ?: return ByteArray(0)
        if (flacBytes.isEmpty()) return ByteArray(0)

        val out = ByteArrayOutputStream(flacBytes.size * 3)
        var inputQueued = false
        var idleAttempts = 0

        while (!inputQueued || idleAttempts < 3) {
            if (!inputQueued) {
                val inIdx = mc.dequeueInputBuffer(5_000L)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(flacBytes)
                        mc.queueInputBuffer(inIdx, 0, flacBytes.size, ptsUs.coerceAtLeast(0L), 0)
                        inputQueued = true
                    }
                }
            }

            val outIdx = mc.dequeueOutputBuffer(bufferInfo, if (out.size() == 0) 8_000L else 1_000L)
            when {
                outIdx >= 0 -> {
                    val outBuf = mc.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val chunk = ByteArray(bufferInfo.size)
                        outBuf.get(chunk)
                        out.write(chunk)
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                    idleAttempts = 0
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // Format updated, continue draining
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (inputQueued) {
                        if (out.size() > 0) break
                        idleAttempts++
                    }
                }
            }
        }
        return out.toByteArray()
    }

    fun flush() {
        try {
            codec?.flush()
        } catch (e: Exception) {
            Log.w(TAG, "FLAC decoder flush failed: ${e.message}")
        }
    }

    fun release() {
        val mc = codec ?: return
        codec = null
        try {
            mc.stop()
        } catch (_: Exception) {
        }
        try {
            mc.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "FlacChunkDecoder"
        private const val MAX_INPUT_SIZE = 256 * 1024

        fun isAvailable(): Boolean {
            return try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos.any { info ->
                    !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_FLAC, ignoreCase = true) }
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
