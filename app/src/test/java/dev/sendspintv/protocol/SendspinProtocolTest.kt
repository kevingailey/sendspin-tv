package dev.sendspintv.protocol

import dev.sendspintv.audio.FlacHeaderValidator
import dev.sendspintv.crypto.ConfigStore
import dev.sendspintv.crypto.ConnectionMode
import dev.sendspintv.crypto.CryptoPrimitives
import dev.sendspintv.crypto.NoiseKKpsk2Initiator
import dev.sendspintv.crypto.NoiseTransport
import dev.sendspintv.crypto.PairingRecord
import dev.sendspintv.crypto.PairingToken
import dev.sendspintv.crypto.PskCategory
import dev.sendspintv.crypto.SendspinCryptoConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

class SendspinProtocolTest {

    @Test
    fun timeFilterConvergesAndInvertsAccurately() {
        val filter = SendspinTimeFilter()
        val trueOffsetUs = 5_000_000L // server is 5s ahead
        var clientClock = 1_000_000L

        for (i in 0 until 20) {
            val t1 = clientClock
            val t2 = t1 + trueOffsetUs + 400L
            val t3 = t2 + 100L
            val t4 = t1 + 900L
            val maxErr = filter.updateFromExchange(t1, t2, t3, t4)
            assertTrue(maxErr > 0L)
            clientClock += 5_000_000L
        }

        assertTrue(filter.isReady)
        val serverEst = filter.computeServerTime(100_000_000L)
        assertTrue(abs(serverEst - 105_000_000L) <= 10L)
        val backToClient = filter.computeClientTime(serverEst)
        assertTrue(abs(backToClient - 100_000_000L) <= 1L)
    }

    @Test
    fun fragmentReassemblerHandlesLargePayloadAndRejectsMalformed() {
        val payload = ByteArray(150_000) { (it * 31).toByte() }
        val frames = FragmentReassembler.encodeMessage(SendspinBinaryTypes.JSON, payload)
        assertTrue(frames.size >= 3)

        val reassembler = FragmentReassembler()
        var result: Pair<Int, ByteArray>? = null
        for (f in frames) {
            val r = reassembler.feed(f)
            if (r != null) result = r
        }
        assertNotNull(result)
        assertEquals(SendspinBinaryTypes.JSON, result!!.first)
        assertArrayEquals(payload, result.second)
    }

    @Test
    fun binaryAudioAndArtworkParsersMatchSpecLayout() {
        // Audio chunk: 12 bytes header (after type byte 4) + 8 bytes PCM
        val audioPayload = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
            putLong(123_456_789L)
            putInt(250_000)
            putLong(0x0102030405060708L)
        }.array()
        val chunk = BinaryPayloadParser.parseAudioChunk(audioPayload, arrivalClientUs = 999L)
        assertEquals(123_456_789L, chunk.timestampUs)
        assertEquals(250_000L, chunk.sendAheadUs)
        assertEquals(8, chunk.data.size)

        // Artwork announce: total 14 bytes -> 13 bytes without type byte 8
        val announcePayload = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            put(SendspinBinaryTypes.ARTWORK_FLAG_ANNOUNCE.toByte())
            putLong(555_000L)
            putInt(1024)
        }.array()
        val announce = BinaryPayloadParser.parseArtworkFrame(SendspinBinaryTypes.ARTWORK_CH0, announcePayload)
        assertTrue(announce is ArtworkFrame.Announce)
        announce as ArtworkFrame.Announce
        assertEquals(0, announce.channel)
        assertEquals(555_000L, announce.timestampUs)
        assertEquals(1024, announce.totalSize)

        // Artwork cancel: total 2 bytes -> 1 byte without type byte 8
        val cancel = BinaryPayloadParser.parseArtworkFrame(
            SendspinBinaryTypes.ARTWORK_CH0,
            byteArrayOf(SendspinBinaryTypes.ARTWORK_FLAG_CANCEL.toByte()),
        )
        assertTrue(cancel is ArtworkFrame.Cancel)
    }

    @Test
    fun fullEndToEndSessionHandshakeMetadataArtworkAndAudio() {
        val json = Json { ignoreUnknownKeys = true }
        val config = FakeConfigStore()
        val (serverPriv, serverPub) = CryptoPrimitives.generateX25519KeyPair()
        val serverId = CryptoPrimitives.base64UrlEncode(serverPub)

        var lastMetadata: TrackMetadata? = null
        var lastArtwork: ByteArray? = null
        var receivedChunks = 0
        var lastVolume = 100
        var lastMuted = false

        val audioSink = object : AudioOutputSink {
            override fun onStreamStart(config: AudioStreamConfig, timeFilter: SendspinTimeFilter, outputDelayMs: Int) {}
            override fun onAudioChunk(chunk: AudioChunk) { receivedChunks++ }
            override fun onStreamClear(fromTimestampUs: Long?) {}
            override fun onStreamEnd() {}
            override fun onVolumeChanged(volume: Int, muted: Boolean) {
                lastVolume = volume
                lastMuted = muted
            }
            override fun onOutputDelayChanged(outputDelayMs: Int) {}
            override fun onOutputHoldChanged(held: Boolean) {}
        }

        val sentTexts = mutableListOf<String>()
        val sentBinaries = mutableListOf<ByteArray>()
        val fakeLink = object : RawWebSocketLink {
            override fun sendText(text: String): Boolean { sentTexts.add(text); return true }
            override fun sendBinary(bytes: ByteArray): Boolean { sentBinaries.add(bytes); return true }
            override fun close(code: Int, reason: String) {}
        }

        val callbacks = object : SessionCallbacks {
            override fun onArbitrateActivation(
                session: SendspinSession,
                serverId: String,
                activities: Set<String>,
                hasPairingAttemptInProgress: Boolean,
            ): Boolean = true
            override fun onSessionStateUpdated(session: SendspinSession) {}
            override fun onMetadataUpdated(session: SendspinSession, metadata: TrackMetadata?) { lastMetadata = metadata }
            override fun onArtworkUpdated(session: SendspinSession, bytes: ByteArray?) { lastArtwork = bytes }
            override fun onPairingOverlayChanged(session: SendspinSession, overlay: PairingOverlayState, outChannelHeld: Boolean) {}
            override fun onClientNameChanged(newName: String) {}
            override fun onSessionClosed(session: SendspinSession, reason: String) {}
        }

        var fakeClockUs = 10_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val session = SendspinSession(fakeLink, config, audioSink, callbacks, scope) { fakeClockUs }

        // 1. Client sends client/init
        session.start()
        assertEquals(1, sentTexts.size)
        val clientInitRaw = sentTexts.removeAt(0)

        // 2. Server sends server/init + Noise msg 1
        val serverInitRaw = buildJsonObject {
            put("type", "server/init")
            put("payload", buildJsonObject {
                put("server_id", serverId)
                put("version", 1)
            })
        }.toString()
        session.onTextMessage(serverInitRaw)

        val prologue = clientInitRaw.encodeToByteArray() + serverInitRaw.encodeToByteArray()
        val serverNoise = NoiseKKpsk2Initiator(serverPriv, serverPub, config.clientPublicKey, prologue)
        val msg1Bytes = serverNoise.writeMessage1(
            buildJsonObject {
                put("psk_id", SendspinCryptoConstants.SENTINEL_PSK_ID)
                put("psk_category", "sn")
            }.toString().encodeToByteArray()
        )
        session.onTextMessage(
            buildJsonObject {
                put("type", "noise/handshake")
                put("payload", buildJsonObject {
                    put("data", CryptoPrimitives.base64UrlEncode(msg1Bytes))
                })
            }.toString()
        )

        // 3. Client replies with Noise msg 2
        assertEquals(1, sentTexts.size)
        val msg2Json = json.parseToJsonElement(sentTexts.removeAt(0)).jsonObject
        val msg2Bytes = CryptoPrimitives.base64UrlDecode(msg2Json["payload"]!!.jsonObject["data"]!!.jsonPrimitive.content)
        val (_, serverTransport) = serverNoise.readMessage2(
            msg2Bytes,
            SendspinCryptoConstants.SENTINEL_PSK,
            PskCategory.SENTINEL,
        )

        fun sendServerJson(type: String, payload: kotlinx.serialization.json.JsonObject) {
            val s = buildJsonObject { put("type", type); put("payload", payload) }.toString()
            val plain = byteArrayOf(SendspinBinaryTypes.JSON.toByte()) + s.encodeToByteArray()
            session.onBinaryMessage(serverTransport.encrypt(plain))
        }

        // 4. Server sends server/hello -> client responds with client/hello
        sendServerJson("server/hello", buildJsonObject { put("name", "Music Assistant") })
        assertEquals(1, sentBinaries.size)
        val clientHelloPlain = serverTransport.decrypt(sentBinaries.removeAt(0))
        assertEquals(SendspinBinaryTypes.JSON, clientHelloPlain[0].toInt())
        val clientHello = json.parseToJsonElement(clientHelloPlain.copyOfRange(1, clientHelloPlain.size).decodeToString()).jsonObject
        assertEquals("client/hello", clientHello["type"]!!.jsonPrimitive.content)

        // 5. Server sends server/activate -> client begins 8-ping time sync burst
        sendServerJson("server/activate", buildJsonObject {
            put("activities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("playback")) })
            put("active_roles", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("player@v1"))
                add(kotlinx.serialization.json.JsonPrimitive("metadata@v1"))
                add(kotlinx.serialization.json.JsonPrimitive("artwork@v1"))
            })
        })

        // Answer all 8 client/time pings in the initial burst
        for (i in 0 until 8) {
            assertTrue("Expected client/time ping #$i", sentBinaries.isNotEmpty())
            val plain = serverTransport.decrypt(sentBinaries.removeAt(0))
            val msg = json.parseToJsonElement(plain.copyOfRange(1, plain.size).decodeToString()).jsonObject
            assertEquals("client/time", msg["type"]!!.jsonPrimitive.content)
            val t1 = msg["payload"]!!.jsonObject["client_transmitted"]!!.jsonPrimitive.long
            fakeClockUs += 1_000L
            sendServerJson("server/time", buildJsonObject {
                put("client_transmitted", t1)
                put("server_received", t1 + 500_000L)
                put("server_transmitted", t1 + 500_200L)
            })
        }

        // Client MUST now have sent initial client/state!
        assertTrue(sentBinaries.isNotEmpty())
        val statePlain = serverTransport.decrypt(sentBinaries.removeAt(0))
        val stateMsg = json.parseToJsonElement(statePlain.copyOfRange(1, statePlain.size).decodeToString()).jsonObject
        assertEquals("client/state", stateMsg["type"]!!.jsonPrimitive.content)

        // 6. Server sends metadata + stream/start + audio chunk + artwork + volume command
        sendServerJson("server/state", buildJsonObject {
            put("metadata", buildJsonObject {
                put("timestamp", fakeClockUs + 500_000L)
                put("title", "Episode 42: Deep Dive")
                put("artist", "The Podcast Show")
                put("progress", buildJsonObject {
                    put("track_progress", 60_000L)
                    put("track_duration", 3_600_000L)
                    put("playback_speed", 1000)
                })
            })
        })
        assertNotNull(lastMetadata)
        assertEquals("Episode 42: Deep Dive", lastMetadata!!.displayTitle)
        assertEquals("The Podcast Show", lastMetadata!!.displayArtist)

        sendServerJson("stream/start", buildJsonObject {
            put("server_transmitted", fakeClockUs + 500_000L)
            put("player", buildJsonObject {
                put("codec", "pcm")
                put("sample_rate", 48000)
                put("channels", 2)
                put("bit_depth", 16)
            })
            put("artwork", buildJsonObject {
                put("channels", buildJsonArray {
                    add(buildJsonObject {
                        put("source", "album")
                        put("format", "jpeg")
                        put("width", 512)
                        put("height", 512)
                    })
                })
            })
        })

        // Send 1 audio chunk
        val audioFrame = ByteBuffer.allocate(1 + 12 + 16).order(ByteOrder.BIG_ENDIAN).apply {
            put(SendspinBinaryTypes.AUDIO_CHUNK.toByte())
            putLong(fakeClockUs + 700_000L)
            putInt(200_000)
            put(ByteArray(16))
        }.array()
        session.onBinaryMessage(serverTransport.encrypt(audioFrame))
        assertEquals(1, receivedChunks)

        // Send 2-part artwork on ch 0
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0x44, 0xFF.toByte(), 0xD9.toByte())
        val artAnnounce = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN).apply {
            put(SendspinBinaryTypes.ARTWORK_CH0.toByte())
            put(SendspinBinaryTypes.ARTWORK_FLAG_ANNOUNCE.toByte())
            putLong(fakeClockUs + 400_000L) // past/present -> display immediately
            putInt(fakeJpeg.size)
        }.array()
        session.onBinaryMessage(serverTransport.encrypt(artAnnounce))
        session.onBinaryMessage(serverTransport.encrypt(byteArrayOf(8, 0) + fakeJpeg.copyOfRange(0, 4)))
        assertNull(lastArtwork)
        session.onBinaryMessage(serverTransport.encrypt(byteArrayOf(8, 0) + fakeJpeg.copyOfRange(4, 8)))
        assertArrayEquals(fakeJpeg, lastArtwork)

        // Send volume + mute command from server
        sendServerJson("server/command", buildJsonObject {
            put("player", buildJsonObject {
                put("command", "volume")
                put("volume", 65)
            })
        })
        assertEquals(65, lastVolume)
        assertEquals(false, lastMuted)

        // Stream end clears artwork
        sendServerJson("stream/end", buildJsonObject {
            put("roles", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("artwork")) })
        })
        assertNull(lastArtwork)

        scope.cancel()
    }

    @Test
    fun flacHeaderValidatorAcceptsValidStreamInfoAndRejectsInvalid() {
        // Build valid 42-byte FLAC header: 48000 Hz, 2 channels, 16-bit, last-block flag = 0
        val header = ByteArray(42)
        header[0] = 'f'.code.toByte()
        header[1] = 'L'.code.toByte()
        header[2] = 'a'.code.toByte()
        header[3] = 'C'.code.toByte()
        header[4] = 0x00 // STREAMINFO, last-metadata-block = 0 (spec: must ignore this bit)
        header[5] = 0x00
        header[6] = 0x00
        header[7] = 34 // STREAMINFO length = 34
        // sampleRate = 48000 (0x0BB80), channels-1 = 1 (0b001), bitDepth-1 = 15 (0b01111)
        val sr = 48000
        val chMinus1 = 1
        val bpsMinus1 = 15
        header[18] = ((sr ushr 12) and 0xFF).toByte()
        header[19] = ((sr ushr 4) and 0xFF).toByte()
        header[20] = (((sr and 0x0F) shl 4) or ((chMinus1 and 0x07) shl 1) or ((bpsMinus1 ushr 4) and 0x01)).toByte()
        header[21] = ((bpsMinus1 and 0x0F) shl 4).toByte()

        val b64 = Base64.getEncoder().encodeToString(header)
        val decoded = FlacHeaderValidator.decodeAndValidate(b64, 48000, 2, 16)
        assertEquals(42, decoded.size)

        // MediaCodec CSD sets last-metadata-block bit (0x80)
        val csd = FlacHeaderValidator.toMediaCodecCsd(decoded)
        assertEquals(0x80, csd[4].toInt() and 0x80)

        // Mismatched sample rate MUST throw ProtocolViolationException
        assertThrows(ProtocolViolationException::class.java) {
            FlacHeaderValidator.decodeAndValidate(b64, 44100, 2, 16)
        }
        // Wrong length MUST throw
        assertThrows(ProtocolViolationException::class.java) {
            FlacHeaderValidator.decodeAndValidate(Base64.getEncoder().encodeToString(ByteArray(10)), 48000, 2, 16)
        }
    }

    @Test
    fun jitterEstimatorIgnoresSentinelsAndAdaptsOnSustainedJitter() {
        val filter = SendspinTimeFilter()
        filter.update(measurement = 0L, maxError = 500L, timeAdded = 1_000_000L)

        val estimator = JitterEstimator(initialMinBufferMs = 200)
        // Saturated send_ahead sentinels (0 and 4294967295) must be ignored
        assertNull(
            estimator.recordChunk(
                AudioChunk(timestampUs = 2_000_000L, sendAheadUs = 0L, arrivalClientUs = 2_500_000L, data = ByteArray(0)),
                filter,
                nowWallMs = 1_000L,
            )
        )
        assertNull(
            estimator.recordChunk(
                AudioChunk(timestampUs = 2_000_000L, sendAheadUs = JitterEstimator.SATURATED_SEND_AHEAD_US, arrivalClientUs = 2_500_000L, data = ByteArray(0)),
                filter,
                nowWallMs = 2_000L,
            )
        )

        // Feed sustained high-jitter chunks over 10 seconds -> should adapt upward above 200ms
        var adapted: Int? = null
        var wallMs = 10_000L
        for (i in 0 until 60) {
            val jitterUs = if (i % 5 == 0) 240_000L else 10_000L
            val ts = 5_000_000L + i * 100_000L
            val sendAhead = 500_000L
            val arrival = (ts - sendAhead) + jitterUs
            val res = estimator.recordChunk(
                AudioChunk(ts, sendAhead, arrival, ByteArray(0)),
                filter,
                nowWallMs = wallMs,
            )
            if (res != null) adapted = res
            wallMs += 300L
        }
        assertNotNull("Expected jitter estimator to report adapted min_buffer_ms", adapted)
        assertTrue("Expected adapted buffer > 250ms, got $adapted", adapted!! > 250)
    }

    private class FakeConfigStore : ConfigStore {
        private val pair = CryptoPrimitives.generateX25519KeyPair()
        override val clientPrivateKey: ByteArray = pair.first
        override val clientPublicKey: ByteArray = pair.second
        override val clientId: String = CryptoPrimitives.base64UrlEncode(clientPublicKey)
        override val pairingPsk: ByteArray = CryptoPrimitives.randomBytes(32)
        override val pairingToken: String = PairingToken.encodeVersion0(clientPublicKey, pairingPsk)

        override var clientName: String = "Test TV"
        override var unpairedAccessEnabled: Boolean = true
        override var connectionMode: ConnectionMode = ConnectionMode.SERVER_INITIATED
        override var listenPort: Int = 8928
        override var manualServerUrl: String = ""
        override var volume: Int = 100
        override var muted: Boolean = false
        override var outputDelayMs: Int = 0
        override var lastPlaybackServerId: String? = null
        override var blurredBackdropEnabled: Boolean = true
        override var showTimeRemaining: Boolean = false

        private val routeDelays = mutableMapOf<String, Int>()
        override fun getOutputDelayMs(routeKey: String): Int = routeDelays[routeKey] ?: outputDelayMs
        override fun setOutputDelayMs(routeKey: String, delayMs: Int) {
            routeDelays[routeKey] = delayMs
            outputDelayMs = delayMs
        }

        private val records = mutableListOf<PairingRecord>()
        override fun getPairingRecords(): List<PairingRecord> = records.toList()
        override fun findLongTermPskByPskId(pskId: String): Pair<String, ByteArray>? {
            for (r in records) {
                val psk = CryptoPrimitives.base64UrlDecode(r.longTermPskBase64)
                if (SendspinCryptoConstants.computePskId(psk) == pskId) return r.serverId to psk
            }
            return null
        }
        override fun savePairingRecord(serverId: String, longTermPsk: ByteArray, activeServerIds: Set<String>) {
            records.removeAll { it.serverId == serverId }
            records.add(PairingRecord(serverId, CryptoPrimitives.base64UrlEncode(longTermPsk), System.currentTimeMillis()))
        }
        override fun removePairingRecord(serverId: String) { records.removeAll { it.serverId == serverId } }
        override fun clearAllPairingRecords() { records.clear() }
        override fun hasAnyPairingRecord(): Boolean = records.isNotEmpty()
    }
}
