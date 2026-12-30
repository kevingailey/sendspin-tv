package dev.sendspintv.protocol

import dev.sendspintv.crypto.SendspinCryptoConstants
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sendspin binary framing, fragmentation (type 1), audio chunk (type 4), and artwork (types 8-11)
 * codec per messaging.md, roles/player/v1.md, and roles/artwork/v1.md.
 */
object SendspinBinaryTypes {
    const val JSON = 0
    const val FRAGMENT = 1
    const val AUDIO_CHUNK = 4
    const val ARTWORK_CH0 = 8
    const val ARTWORK_CH3 = 11

    const val FRAG_FLAG_LAST = 0x01
    const val FRAG_FLAG_FIRST = 0x02
    const val FRAG_FLAGS_RESERVED = 0xFC

    const val ARTWORK_FLAG_CANCEL = 0x01
    const val ARTWORK_FLAG_ANNOUNCE = 0x02
    const val ARTWORK_FLAGS_RESERVED = 0xFC
    const val MAX_ARTWORK_MSG_BYTES = 65519
    const val MAX_REASSEMBLY_BYTES = 16 * 1024 * 1024
}

class ProtocolViolationException(message: String) : Exception(message)

/**
 * Reassembles Sendspin type-1 fragmented messages per direction.
 * Enforces all malformed-sequence checks from messaging.md#fragmentation.
 */
class FragmentReassembler(
    private val maxSizeBytes: Int = SendspinBinaryTypes.MAX_REASSEMBLY_BYTES,
) {
    private var inFlightOrigType: Int? = null
    private var buffer: ByteArrayOutputStream? = null

    val isInFlight: Boolean
        get() = inFlightOrigType != null

    fun reset() {
        inFlightOrigType = null
        buffer = null
    }

    /**
     * Feeds a decrypted Noise plaintext (byte 0 = binary message type).
     * Returns a complete `(messageType, payloadWithoutTypeByte)` or `null` if more fragments are needed.
     */
    fun feed(plaintext: ByteArray): Pair<Int, ByteArray>? {
        if (plaintext.isEmpty()) {
            throw ProtocolViolationException("Empty AEAD plaintext")
        }
        val msgType = plaintext[0].toInt() and 0xFF
        if (msgType != SendspinBinaryTypes.FRAGMENT) {
            if (inFlightOrigType != null) {
                throw ProtocolViolationException("Non-fragment binary message while fragmented message in flight")
            }
            return msgType to plaintext.copyOfRange(1, plaintext.size)
        }

        if (plaintext.size < 2) {
            throw ProtocolViolationException("Fragment missing flags byte")
        }
        val flags = plaintext[1].toInt() and 0xFF
        if ((flags and SendspinBinaryTypes.FRAG_FLAGS_RESERVED) != 0) {
            throw ProtocolViolationException("Fragment has nonzero reserved flag bits")
        }
        val isFirst = (flags and SendspinBinaryTypes.FRAG_FLAG_FIRST) != 0
        val isLast = (flags and SendspinBinaryTypes.FRAG_FLAG_LAST) != 0

        val dataOffset: Int
        if (isFirst) {
            if (inFlightOrigType != null) {
                throw ProtocolViolationException("First fragment received while another is in flight")
            }
            if (plaintext.size < 3) {
                throw ProtocolViolationException("First fragment missing orig_type byte")
            }
            val origType = plaintext[2].toInt() and 0xFF
            if (origType == SendspinBinaryTypes.FRAGMENT) {
                throw ProtocolViolationException("Fragment orig_type cannot be 1")
            }
            inFlightOrigType = origType
            buffer = ByteArrayOutputStream()
            dataOffset = 3
        } else {
            if (inFlightOrigType == null) {
                throw ProtocolViolationException("Continuation fragment with no message in flight")
            }
            dataOffset = 2
        }

        val buf = buffer!!
        val chunkLen = plaintext.size - dataOffset
        if (buf.size() + chunkLen > maxSizeBytes) {
            reset()
            throw ProtocolViolationException("Fragmented message exceeded max size")
        }
        if (chunkLen > 0) {
            buf.write(plaintext, dataOffset, chunkLen)
        }

        return if (isLast) {
            val orig = inFlightOrigType!!
            val complete = buf.toByteArray()
            reset()
            orig to complete
        } else {
            null
        }
    }

    companion object {
        /**
         * Encodes `(messageType, payload)` into one or more Noise plaintexts (each <= 65519 bytes).
         */
        fun encodeMessage(messageType: Int, payload: ByteArray): List<ByteArray> {
            val maxSinglePayload = SendspinCryptoConstants.MAX_TRANSPORT_PLAINTEXT_BYTES - 1
            if (payload.size <= maxSinglePayload) {
                val out = ByteArray(1 + payload.size)
                out[0] = messageType.toByte()
                System.arraycopy(payload, 0, out, 1, payload.size)
                return listOf(out)
            }

            val firstCap = SendspinCryptoConstants.MAX_TRANSPORT_PLAINTEXT_BYTES - 3
            val nextCap = SendspinCryptoConstants.MAX_TRANSPORT_PLAINTEXT_BYTES - 2
            val frames = ArrayList<ByteArray>()
            var offset = 0
            var first = true
            while (offset < payload.size) {
                val cap = if (first) firstCap else nextCap
                val len = minOf(cap, payload.size - offset)
                val last = (offset + len) >= payload.size
                var flags = 0
                if (first) flags = flags or SendspinBinaryTypes.FRAG_FLAG_FIRST
                if (last) flags = flags or SendspinBinaryTypes.FRAG_FLAG_LAST

                val frame = if (first) {
                    ByteArray(3 + len).also {
                        it[0] = SendspinBinaryTypes.FRAGMENT.toByte()
                        it[1] = flags.toByte()
                        it[2] = messageType.toByte()
                        System.arraycopy(payload, offset, it, 3, len)
                    }
                } else {
                    ByteArray(2 + len).also {
                        it[0] = SendspinBinaryTypes.FRAGMENT.toByte()
                        it[1] = flags.toByte()
                        System.arraycopy(payload, offset, it, 2, len)
                    }
                }
                frames.add(frame)
                offset += len
                first = false
            }
            return frames
        }
    }
}

sealed interface ArtworkFrame {
    val channel: Int

    data class Announce(override val channel: Int, val timestampUs: Long, val totalSize: Int) : ArtworkFrame
    data class Part(override val channel: Int, val data: ByteArray) : ArtworkFrame
    data class Cancel(override val channel: Int) : ArtworkFrame
}

object BinaryPayloadParser {
    /**
     * Parses a binary audio chunk payload (after byte 0 type=4 was stripped).
     * Total original message >= 13 bytes -> payloadWithoutType >= 12 bytes.
     */
    fun parseAudioChunk(payloadWithoutType: ByteArray, arrivalClientUs: Long): AudioChunk =
        parseAudioChunkDirect(payloadWithoutType, offset = 0, arrivalClientUs = arrivalClientUs)

    /**
     * Zero-ByteBuffer, single-copy audio chunk parser reading the 12-byte big-endian header
     * directly from [buffer] starting at [offset] (use offset = 1 for unfragmented plaintext).
     */
    fun parseAudioChunkDirect(buffer: ByteArray, offset: Int, arrivalClientUs: Long): AudioChunk {
        if (buffer.size - offset < 12) {
            throw ProtocolViolationException("Audio chunk shorter than 13 bytes")
        }
        val timestampUs = ((buffer[offset].toLong() and 0xFFL) shl 56) or
            ((buffer[offset + 1].toLong() and 0xFFL) shl 48) or
            ((buffer[offset + 2].toLong() and 0xFFL) shl 40) or
            ((buffer[offset + 3].toLong() and 0xFFL) shl 32) or
            ((buffer[offset + 4].toLong() and 0xFFL) shl 24) or
            ((buffer[offset + 5].toLong() and 0xFFL) shl 16) or
            ((buffer[offset + 6].toLong() and 0xFFL) shl 8) or
            (buffer[offset + 7].toLong() and 0xFFL)
        val sendAheadUs = ((buffer[offset + 8].toLong() and 0xFFL) shl 24) or
            ((buffer[offset + 9].toLong() and 0xFFL) shl 16) or
            ((buffer[offset + 10].toLong() and 0xFFL) shl 8) or
            (buffer[offset + 11].toLong() and 0xFFL)
        val audioBytes = buffer.copyOfRange(offset + 12, buffer.size)
        return AudioChunk(
            timestampUs = timestampUs,
            sendAheadUs = sendAheadUs,
            arrivalClientUs = arrivalClientUs,
            data = audioBytes,
        )
    }

    /**
     * Parses a binary artwork message (types 8..11, after byte 0 was stripped).
     */
    fun parseArtworkFrame(msgType: Int, payloadWithoutType: ByteArray): ArtworkFrame {
        val totalLen = 1 + payloadWithoutType.size
        if (totalLen < 2 || totalLen > SendspinBinaryTypes.MAX_ARTWORK_MSG_BYTES) {
            throw ProtocolViolationException("Invalid artwork message length: $totalLen")
        }
        val channel = msgType - SendspinBinaryTypes.ARTWORK_CH0
        val flags = payloadWithoutType[0].toInt() and 0xFF
        if ((flags and SendspinBinaryTypes.ARTWORK_FLAGS_RESERVED) != 0) {
            throw ProtocolViolationException("Artwork frame has nonzero reserved flags")
        }
        val isCancel = (flags and SendspinBinaryTypes.ARTWORK_FLAG_CANCEL) != 0
        val isAnnounce = (flags and SendspinBinaryTypes.ARTWORK_FLAG_ANNOUNCE) != 0
        if (isCancel && isAnnounce) {
            throw ProtocolViolationException("Artwork frame sets both cancel and announce")
        }
        return when {
            isCancel -> {
                if (totalLen != 2) throw ProtocolViolationException("Artwork cancel message must be 2 bytes")
                ArtworkFrame.Cancel(channel)
            }
            isAnnounce -> {
                if (totalLen != 14) throw ProtocolViolationException("Artwork announce message must be 14 bytes")
                val bb = ByteBuffer.wrap(payloadWithoutType, 1, 12).order(ByteOrder.BIG_ENDIAN)
                val ts = bb.long
                val sizeUnsigned = bb.int.toLong() and 0xFFFFFFFFL
                if (sizeUnsigned > Int.MAX_VALUE) {
                    throw ProtocolViolationException("Artwork size exceeds limit")
                }
                ArtworkFrame.Announce(channel, ts, sizeUnsigned.toInt())
            }
            else -> {
                val data = payloadWithoutType.copyOfRange(1, payloadWithoutType.size)
                ArtworkFrame.Part(channel, data)
            }
        }
    }
}
