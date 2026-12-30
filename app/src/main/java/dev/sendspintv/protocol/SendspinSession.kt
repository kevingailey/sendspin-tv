package dev.sendspintv.protocol

import android.os.Build
import dev.sendspintv.BuildConfig
import dev.sendspintv.audio.AudioRouteMonitor
import dev.sendspintv.audio.FlacHeaderValidator
import dev.sendspintv.crypto.CPaceX25519
import dev.sendspintv.crypto.ConfigStore
import dev.sendspintv.crypto.CryptoPrimitives
import dev.sendspintv.crypto.NoiseKKpsk2Responder
import dev.sendspintv.crypto.NoiseProtocolException
import dev.sendspintv.crypto.NoiseTransport
import dev.sendspintv.crypto.PairingToken
import dev.sendspintv.crypto.PskCategory
import dev.sendspintv.crypto.SendspinCryptoConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

interface RawWebSocketLink {
    fun sendText(text: String): Boolean
    fun sendBinary(bytes: ByteArray): Boolean
    fun close(code: Int = 1000, reason: String = "")
}

interface AudioOutputSink {
    fun onStreamStart(config: AudioStreamConfig, timeFilter: SendspinTimeFilter, outputDelayMs: Int)
    fun onAudioChunk(chunk: AudioChunk)
    fun onStreamClear(fromTimestampUs: Long?)
    fun onStreamEnd()
    fun onVolumeChanged(volume: Int, muted: Boolean)
    fun onOutputDelayChanged(outputDelayMs: Int)
    fun onOutputHoldChanged(held: Boolean)
}

interface SessionCallbacks {
    /**
     * Called when an admissible `server/activate` arrives.
     * Return `true` to admit/apply, or `false` to reject with `concurrent_attempt`.
     */
    fun onArbitrateActivation(
        session: SendspinSession,
        serverId: String,
        activities: Set<String>,
        hasPairingAttemptInProgress: Boolean,
    ): Boolean

    fun onSessionStateUpdated(session: SendspinSession)
    fun onMetadataUpdated(session: SendspinSession, metadata: TrackMetadata?)
    fun onArtworkUpdated(session: SendspinSession, bytes: ByteArray?)
    fun onPairingOverlayChanged(session: SendspinSession, overlay: PairingOverlayState, outChannelHeld: Boolean)
    fun onClientNameChanged(newName: String)
    fun onPlaybackStarted(session: SendspinSession) {}
    fun onVolumeOrMuteChanged(session: SendspinSession, volume: Int, muted: Boolean) {}
    fun onDiagnosticsUpdated(session: SendspinSession, diagnostics: DiagnosticsSnapshot) {}
    fun onSessionClosed(session: SendspinSession, reason: String)
}

/**
 * Full Sendspin v1 protocol session for a single WebSocket connection.
 * Supports `player@v1` (FLAC + PCM), `metadata@v1`, `artwork@v1`, Noise KKpsk2 + re-handshake,
 * pairing_psk + dynamic_pairing_code (CPace-X25519-SHA512), empirical jitter adaptation,
 * per-route output delay, and 2D Kalman time sync.
 */
class SendspinSession(
    private val link: RawWebSocketLink,
    private val config: ConfigStore,
    private val audioSink: AudioOutputSink,
    private val callbacks: SessionCallbacks,
    private val scope: CoroutineScope,
    private val flacSupported: Boolean = true,
    private val routeKeyProvider: () -> String = { AudioRouteMonitor.DEFAULT_ROUTE_KEY },
    private val clockUs: () -> Long = { System.nanoTime() / 1_000L },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val closed = AtomicBoolean(false)
    private val lock = Any()

    val timeFilter = SendspinTimeFilter()
    val jitterEstimator = JitterEstimator()
    private val reassembler = FragmentReassembler()

    private enum class Phase {
        AWAITING_SERVER_INIT,
        AWAITING_NOISE_MSG1,
        AWAITING_SERVER_HELLO,
        AWAITING_FIRST_ACTIVATE,
        ACTIVE,
        REHANDSHAKING,
        CLOSED,
    }

    private var phase: Phase = Phase.AWAITING_SERVER_INIT
    private var clientInitRawBytes: ByteArray? = null
    private var serverInitRawBytes: ByteArray? = null
    private var noiseResponder: NoiseKKpsk2Responder? = null
    private var transport: NoiseTransport? = null

    @Volatile
    var serverId: String? = null
        private set

    @Volatile
    var serverName: String = "Sendspin Server"
        private set

    @Volatile
    var groupName: String = ""
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var isAdmitted: Boolean = false
        private set

    val isPaired: Boolean
        get() = transport?.matchedPskCategory == PskCategory.LONG_TERM

    val activities: Set<String>
        get() = synchronized(lock) { currentActivities.toSet() }

    private var currentActivities: Set<String> = emptySet()
    private var activeRoles: Set<String> = emptySet()
    private var initialStateSent: Boolean = false
    private var clientAvailable: Boolean = true
    private var pairingIndex: Int = 0

    // Active streams
    private var playerStreamActive: Boolean = false
    private var artworkStreamActive: Boolean = false
    private var currentPlayerFormat: AudioStreamConfig? = null

    // Artwork channel 0 reassembly & scheduling
    private var artTransferChannel: Int? = null
    private var artTransferTimestampUs: Long = 0L
    private var artTransferTotalSize: Int = 0
    private var artTransferBuf: ByteArrayOutputStream? = null
    private var currentArtworkBytes: ByteArray? = null
    private var pendingArtworkBytes: ByteArray? = null
    private var pendingArtworkEmptyClear: Boolean = false
    private var pendingArtworkTimestampUs: Long = 0L
    private var pendingArtworkJob: Job? = null

    // Metadata scheduling
    private var currentMetadata: TrackMetadata? = null
    private var pendingMetadata: TrackMetadata? = null
    private var pendingMetadataJob: Job? = null
    private var receivedFirstMetadataForRole: Boolean = false

    // Time sync burst state
    private var timeSyncLoopJob: Job? = null
    private var burstInProgress: Boolean = false
    private var burstResponses: MutableList<TimeSample> = mutableListOf()
    private var pendingPingTimestamp: Long? = null
    private var pingTimeoutJob: Job? = null

    // Pairing window & attempt state
    private var pairingWindowOpenUntilMs: Long = 0L
    private var pairingWindowRoundsUsed: Int = 0
    private var pairingWindowJob: Job? = null
    private var pendingPairingMethod: String? = null
    private var pendingPairingFormat: String? = null
    private var pendingPairingActivationIndex: Int = 0
    private var dynamicAttempt: DynamicPairingAttempt? = null
    private var pskAttemptPendingFinalize: ByteArray? = null
    private var attemptTimeoutJob: Job? = null

    // Provisional 30s timeout per spec
    private var provisionalTimeoutJob: Job? = null

    private data class DynamicPairingAttempt(
        val pairingIndex: Int,
        val format: String,
        val nonceB: ByteArray,
        val commitB: ByteArray,
        var nonceA: ByteArray? = null,
        var derivedDigits: String? = null,
        var derivedQrToken: String? = null,
        var prsBytes: ByteArray? = null,
        var round: Int = 0,
        var currentSid: ByteArray? = null,
        var currentIsk: ByteArray? = null,
        var expectedServerTag: ByteArray? = null,
        var clientTag: ByteArray? = null,
        var candidateLongTermPsk: ByteArray? = null,
        var awaitingServerPairInit: Boolean = true,
        var awaitingServerPairAuth: Boolean = false,
        var awaitingServerPairConfirm: Boolean = false,
        var awaitingServerPairFinalize: Boolean = false,
    )

    val hasPairingAttemptInProgress: Boolean
        get() = synchronized(lock) {
            dynamicAttempt != null || pskAttemptPendingFinalize != null
        }

    fun start() {
        synchronized(lock) {
            if (phase != Phase.AWAITING_SERVER_INIT) return
            val initJson = buildJsonObject {
                put("type", "client/init")
                put("payload", buildJsonObject {
                    put("client_id", config.clientId)
                    put("version", 1)
                    put("suite", SendspinCryptoConstants.SUITE_CHACHAPOLY)
                })
            }.toString()
            clientInitRawBytes = initJson.encodeToByteArray()
            if (!link.sendText(initJson)) {
                closeInternal("Failed to send client/init")
                return
            }
            provisionalTimeoutJob = scope.launch {
                delay(PROVISIONAL_TIMEOUT_MS)
                val shouldDrop = synchronized(lock) { !isAdmitted && !closed.get() }
                if (shouldDrop) {
                    closeInternal("Provisional handshake timeout")
                }
            }
        }
    }

    fun onTextMessage(text: String) {
        if (closed.get()) return
        val rawBytes = text.encodeToByteArray()
        if (rawBytes.size > MAX_CLEARTEXT_BYTES) {
            closeInternal("Cleartext message too large")
            return
        }
        synchronized(lock) {
            if (phase != Phase.AWAITING_SERVER_INIT && phase != Phase.AWAITING_NOISE_MSG1) {
                // Spec: cleartext received after switching to transport mode is a silent failure
                closeInternal("Unexpected cleartext in transport mode")
                return
            }
            val root = parseEnvelope(text) ?: run {
                closeInternal("Malformed cleartext JSON")
                return
            }
            val type = root.type
            val payload = root.payload
            when (phase) {
                Phase.AWAITING_SERVER_INIT -> {
                    when (type) {
                        "server/init" -> handleServerInit(rawBytes, payload)
                        "server/error" -> {
                            val reason = payload["reason"]?.jsonPrimitive?.content ?: "unknown"
                            closeInternal("Server init error: $reason")
                        }
                        else -> closeInternal("Unexpected message $type during init")
                    }
                }
                Phase.AWAITING_NOISE_MSG1 -> {
                    if (type != "noise/handshake") {
                        closeInternal("Expected noise/handshake, got $type")
                        return
                    }
                    handleInitialNoiseMessage1(payload)
                }
                else -> closeInternal("Invalid cleartext phase")
            }
        }
    }

    fun onBinaryMessage(bytes: ByteArray) {
        if (closed.get()) return
        val arrivalClientUs = clockUs()
        synchronized(lock) {
            val activeTransport = transport
            if (activeTransport == null ||
                (phase != Phase.AWAITING_SERVER_HELLO &&
                    phase != Phase.AWAITING_FIRST_ACTIVATE &&
                    phase != Phase.ACTIVE &&
                    phase != Phase.REHANDSHAKING)
            ) {
                closeInternal("Binary message received before transport mode")
                return
            }

            val plaintext = try {
                activeTransport.decrypt(bytes)
            } catch (e: NoiseProtocolException) {
                closeInternal("Noise decrypt failed: ${e.message}")
                return
            }

            // Fast path for unfragmented audio chunks (eliminates intermediate copy in FragmentReassembler)
            if (!reassembler.isInFlight &&
                plaintext.isNotEmpty() &&
                (plaintext[0].toInt() and 0xFF) == SendspinBinaryTypes.AUDIO_CHUNK
            ) {
                try {
                    val rawChunk = BinaryPayloadParser.parseAudioChunkDirect(plaintext, offset = 1, arrivalClientUs = arrivalClientUs)
                    dispatchAudioChunkLocked(rawChunk)
                } catch (e: ProtocolViolationException) {
                    closeInternal("Protocol violation: ${e.message}")
                }
                return
            }

            val assembled = try {
                reassembler.feed(plaintext)
            } catch (e: ProtocolViolationException) {
                closeInternal("Fragment error: ${e.message}")
                return
            } ?: return

            val (msgType, payloadBytes) = assembled
            try {
                when (msgType) {
                    SendspinBinaryTypes.JSON -> {
                        val jsonText = payloadBytes.decodeToString()
                        val env = parseEnvelope(jsonText)
                            ?: throw ProtocolViolationException("Invalid encrypted JSON envelope")
                        handleEncryptedJson(env.type, env.payload, arrivalClientUs)
                    }
                    SendspinBinaryTypes.AUDIO_CHUNK -> {
                        handleBinaryAudioChunk(payloadBytes, arrivalClientUs)
                    }
                    in SendspinBinaryTypes.ARTWORK_CH0..SendspinBinaryTypes.ARTWORK_CH3 -> {
                        handleBinaryArtwork(msgType, payloadBytes)
                    }
                    else -> {
                        // Spec: ignore unimplemented binary message types after initial activation
                    }
                }
            } catch (e: ProtocolViolationException) {
                closeInternal("Protocol violation: ${e.message}")
            } catch (e: Exception) {
                closeInternal("Message handling error: ${e.message}")
            }
        }
    }

    fun onClosedByPeer(reason: String) {
        closeInternal(reason, sendClose = false)
    }

    fun setAvailable(available: Boolean) {
        synchronized(lock) {
            if (clientAvailable == available) return
            clientAvailable = available
            if (!available) {
                audioSink.onStreamEnd()
            }
            if (initialStateSent && phase == Phase.ACTIVE) {
                sendClientState(includeClient = false, includePlayer = false, includeArtwork = false)
            }
        }
    }

    fun onAudioRouteChanged(routeKey: String) {
        synchronized(lock) {
            val newDelayMs = config.getOutputDelayMs(routeKey)
            audioSink.onOutputDelayChanged(newDelayMs)
            if (initialStateSent && phase == Phase.ACTIVE && ROLE_PLAYER in activeRoles) {
                sendClientState(includeClient = false, includePlayer = true, includeArtwork = false)
            }
            emitDiagnosticsLocked()
        }
    }

    fun openPairingWindow() {
        synchronized(lock) {
            if (closed.get()) return
            pairingWindowOpenUntilMs = System.currentTimeMillis() + PAIRING_WINDOW_LIFETIME_MS
            pairingWindowRoundsUsed = 0
            pairingWindowJob?.cancel()
            audioSink.onOutputHoldChanged(true)

            val pendingMethod = pendingPairingMethod
            val pendingFmt = pendingPairingFormat
            if (pendingMethod == "dynamic_pairing_code" && (pendingFmt == "digits" || pendingFmt == "qr_code")) {
                startDynamicPairingAttempt(pendingPairingActivationIndex, pendingFmt)
            } else {
                callbacks.onPairingOverlayChanged(
                    this,
                    PairingOverlayState.WaitingWindowOpen((PAIRING_WINDOW_LIFETIME_MS / 1000L).toInt()),
                    outChannelHeld = true,
                )
            }

            pairingWindowJob = scope.launch {
                while (isActive) {
                    delay(1_000L)
                    val remainingMs = synchronized(lock) { pairingWindowOpenUntilMs - System.currentTimeMillis() }
                    if (remainingMs <= 0L) {
                        synchronized(lock) {
                            if (dynamicAttempt == null) {
                                closePairingWindowLocked()
                            }
                        }
                        break
                    } else {
                        synchronized(lock) {
                            if (dynamicAttempt == null && pendingPairingMethod == null) {
                                callbacks.onPairingOverlayChanged(
                                    this@SendspinSession,
                                    PairingOverlayState.WaitingWindowOpen((remainingMs / 1000L).toInt().coerceAtLeast(1)),
                                    outChannelHeld = true,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun cancelPairingByUser() {
        synchronized(lock) {
            val attempt = dynamicAttempt
            if (attempt != null) {
                sendPairAbort(attempt.pairingIndex, "user_cancelled")
                clearDynamicAttemptLocked()
            } else if (pendingPairingMethod != null) {
                sendPairAbort(pendingPairingActivationIndex, "user_cancelled")
                pendingPairingMethod = null
                pendingPairingFormat = null
            }
            closePairingWindowLocked()
        }
    }

    fun sendGoodbyeAndClose(reason: String) {
        synchronized(lock) {
            if (closed.get()) return
            if (transport != null) {
                sendEncryptedJson("client/goodbye", buildJsonObject { put("reason", reason) })
            }
            closeInternal("Goodbye: $reason")
        }
    }

    // --- Handshake handlers ---

    private fun handleServerInit(rawBytes: ByteArray, payload: JsonObject) {
        val version = payload["version"]?.jsonPrimitive?.intOrNull
        val sid = payload["server_id"]?.jsonPrimitive?.content
        if (version != 1 || sid == null || sid.length != 43) {
            closeInternal("Invalid server/init")
            return
        }
        val serverPubBytes = try {
            CryptoPrimitives.base64UrlDecode(sid)
        } catch (_: Exception) {
            closeInternal("Invalid server_id encoding")
            return
        }
        if (serverPubBytes.size != 32) {
            closeInternal("Invalid server_id key length")
            return
        }

        val initBytes = clientInitRawBytes ?: run {
            closeInternal("Missing client/init bytes")
            return
        }
        serverId = sid
        serverInitRawBytes = rawBytes

        val prologue = ByteArray(initBytes.size + rawBytes.size)
        System.arraycopy(initBytes, 0, prologue, 0, initBytes.size)
        System.arraycopy(rawBytes, 0, prologue, initBytes.size, rawBytes.size)

        noiseResponder = NoiseKKpsk2Responder(
            localStaticPrivate = config.clientPrivateKey,
            localStaticPublic = config.clientPublicKey,
            remoteStaticPublic = serverPubBytes,
            prologue = prologue,
        )
        phase = Phase.AWAITING_NOISE_MSG1
    }

    private fun handleInitialNoiseMessage1(payload: JsonObject) {
        val dataB64 = payload["data"]?.jsonPrimitive?.content ?: run {
            closeInternal("Missing noise/handshake data")
            return
        }
        val msg1Bytes = try {
            CryptoPrimitives.base64UrlDecode(dataB64)
        } catch (_: Exception) {
            closeInternal("Invalid base64url in noise/handshake")
            return
        }
        val responder = noiseResponder ?: run {
            closeInternal("No Noise responder")
            return
        }

        val innerPayloadBytes = try {
            responder.readMessage1(msg1Bytes)
        } catch (e: NoiseProtocolException) {
            closeInternal("Noise msg 1 decrypt failed: ${e.message}")
            return
        }

        val selection = selectPskFromMessage1(innerPayloadBytes, allowSentinelFallback = true)
            ?: run {
                closeInternal("PSK selection failed")
                return
            }

        val (msg2Bytes, newTransport) = try {
            responder.writeMessage2(selection.first, selection.second)
        } catch (e: NoiseProtocolException) {
            closeInternal("Noise msg 2 failed: ${e.message}")
            return
        }
        noiseResponder = null

        val msg2Json = buildJsonObject {
            put("type", "noise/handshake")
            put("payload", buildJsonObject {
                put("data", CryptoPrimitives.base64UrlEncode(msg2Bytes))
            })
        }.toString()
        if (!link.sendText(msg2Json)) {
            newTransport.destroy()
            closeInternal("Failed to send Noise msg 2")
            return
        }

        transport = newTransport
        phase = Phase.AWAITING_SERVER_HELLO
    }

    private fun handleRehandshakeMessage1(payload: JsonObject) {
        val currentTransport = transport ?: run {
            closeInternal("Re-handshake without transport")
            return
        }
        val sid = serverId ?: run {
            closeInternal("Re-handshake without serverId")
            return
        }
        val dataB64 = payload["data"]?.jsonPrimitive?.content ?: run {
            closeInternal("Missing re-handshake data")
            return
        }
        val msg1Bytes = try {
            CryptoPrimitives.base64UrlDecode(dataB64)
        } catch (_: Exception) {
            closeInternal("Malformed re-handshake data")
            return
        }

        val serverPubBytes = CryptoPrimitives.base64UrlDecode(sid)
        val responder = NoiseKKpsk2Responder(
            localStaticPrivate = config.clientPrivateKey,
            localStaticPublic = config.clientPublicKey,
            remoteStaticPublic = serverPubBytes,
            prologue = currentTransport.handshakeHash,
        )
        val innerBytes = try {
            responder.readMessage1(msg1Bytes)
        } catch (e: NoiseProtocolException) {
            closeInternal("Re-handshake msg1 failed: ${e.message}")
            return
        }

        // Spec: NO Sentinel fallback on re-handshake!
        val selection = selectPskFromMessage1(innerBytes, allowSentinelFallback = false)
            ?: run {
                closeInternal("Re-handshake PSK lookup miss")
                return
            }

        val (msg2Bytes, newTransport) = try {
            responder.writeMessage2(selection.first, selection.second)
        } catch (e: NoiseProtocolException) {
            closeInternal("Re-handshake msg2 failed: ${e.message}")
            return
        }

        // Send Noise msg 2 encrypted under OLD transport keys, then switch to NEW keys!
        sendEncryptedJson("noise/handshake", buildJsonObject {
            put("data", CryptoPrimitives.base64UrlEncode(msg2Bytes))
        })

        currentTransport.destroy()
        transport = newTransport
        pairingIndex = 0
        phase = Phase.REHANDSHAKING
    }

    private fun selectPskFromMessage1(
        innerBytes: ByteArray,
        allowSentinelFallback: Boolean,
    ): Pair<ByteArray, PskCategory>? {
        val innerObj = try {
            json.parseToJsonElement(innerBytes.decodeToString()).jsonObject
        } catch (_: Exception) {
            return null
        }
        val pskId = innerObj["psk_id"]?.jsonPrimitive?.content ?: return null
        val pskCatStr = innerObj["psk_category"]?.jsonPrimitive?.content ?: return null
        val pskCategory = PskCategory.fromWire(pskCatStr) ?: return null

        return when (pskCategory) {
            PskCategory.SENTINEL -> {
                if (pskId == SendspinCryptoConstants.SENTINEL_PSK_ID) {
                    SendspinCryptoConstants.SENTINEL_PSK to PskCategory.SENTINEL
                } else {
                    null
                }
            }
            PskCategory.PAIRING -> {
                if (pskId == SendspinCryptoConstants.computePskId(config.pairingPsk)) {
                    config.pairingPsk to PskCategory.PAIRING
                } else if (allowSentinelFallback) {
                    SendspinCryptoConstants.SENTINEL_PSK to PskCategory.SENTINEL
                } else {
                    null
                }
            }
            PskCategory.LONG_TERM -> {
                val match = config.findLongTermPskByPskId(pskId)
                if (match != null) {
                    val (storedServerId, psk) = match
                    // Spec: misbinding (wrong server_id) is ALWAYS a silent failure (never fallback)
                    if (storedServerId != serverId) {
                        return null
                    }
                    psk to PskCategory.LONG_TERM
                } else if (allowSentinelFallback) {
                    SendspinCryptoConstants.SENTINEL_PSK to PskCategory.SENTINEL
                } else {
                    null
                }
            }
        }
    }

    // --- Encrypted JSON dispatch ---

    private fun handleEncryptedJson(type: String, payload: JsonObject, arrivalClientUs: Long) {
        when (phase) {
            Phase.AWAITING_SERVER_HELLO -> {
                if (type != "server/hello") {
                    closeInternal("Expected server/hello, got $type")
                    return
                }
                handleServerHello(payload)
                return
            }
            Phase.AWAITING_FIRST_ACTIVATE, Phase.REHANDSHAKING -> {
                if (type != "server/activate") {
                    closeInternal("Expected server/activate, got $type")
                    return
                }
                handleServerActivate(payload, isFirstActivation = (phase == Phase.AWAITING_FIRST_ACTIVATE))
                return
            }
            Phase.ACTIVE -> Unit
            else -> return
        }

        when (type) {
            "server/activate" -> handleServerActivate(payload, isFirstActivation = false)
            "server/time" -> handleServerTime(payload, arrivalClientUs)
            "group/update" -> handleGroupUpdate(payload)
            "server/state" -> handleServerState(payload)
            "server/command" -> handleServerCommand(payload)
            "stream/start" -> handleStreamStart(payload)
            "stream/clear" -> handleStreamClear(payload)
            "stream/end" -> handleStreamEnd(payload)
            "noise/handshake" -> handleRehandshakeMessage1(payload)
            "server/unpair" -> handleServerUnpair()
            "server/pair-init" -> handleServerPairInit(payload)
            "server/pair-auth" -> handleServerPairAuth(payload)
            "server/pair-confirm" -> handleServerPairConfirm(payload)
            "server/pair-finalize" -> handleServerPairFinalize()
            "pair/abort" -> handleServerPairAbort(payload)
            else -> {
                // Spec forward compatibility: ignore unrecognized message types after initial activation
            }
        }
    }

    private fun handleServerHello(payload: JsonObject) {
        val name = payload["name"]?.jsonPrimitive?.content ?: run {
            closeInternal("server/hello missing name")
            return
        }
        serverName = name.take(64)

        val helloPayload = buildJsonObject {
            put("name", config.clientName)
            put("device_info", buildJsonObject {
                put("product_name", (Build.MODEL ?: "Android TV").take(64))
                put("manufacturer", (Build.MANUFACTURER ?: "Android").take(64))
                put("software_version", BuildConfig.VERSION_NAME.take(64))
            })
            put("supported_roles", buildJsonArray {
                add(JsonPrimitive(ROLE_PLAYER))
                add(JsonPrimitive(ROLE_METADATA))
                add(JsonPrimitive(ROLE_ARTWORK))
            })
            put("player@v1_support", buildJsonObject {
                put("supported_formats", buildJsonArray {
                    if (flacSupported) {
                        add(buildJsonObject {
                            put("codec", "flac")
                            put("channels", 2)
                            put("sample_rate", 48000)
                            put("bit_depth", 16)
                        })
                    }
                    add(buildJsonObject {
                        put("codec", "pcm")
                        put("channels", 2)
                        put("sample_rate", 48000)
                        put("bit_depth", 16)
                    })
                })
                put("buffer_capacity", PLAYER_BUFFER_CAPACITY_BYTES)
            })
            put("supported_pair_methods", buildJsonObject {
                put("pairing_psk", buildJsonObject {
                    put("locations", buildJsonArray { add(JsonPrimitive("device")) })
                })
                put("dynamic_pairing_code", buildJsonObject {
                    put("out_channels", buildJsonArray { add(JsonPrimitive("display")) })
                    put("formats", buildJsonArray {
                        add(JsonPrimitive("digits"))
                        add(JsonPrimitive("qr_code"))
                    })
                })
            })
            put("unpaired_access", buildJsonObject {
                put("enabled", config.unpairedAccessEnabled)
            })
        }

        sendEncryptedJson("client/hello", helloPayload)
        phase = Phase.AWAITING_FIRST_ACTIVATE
    }

    private fun handleServerActivate(payload: JsonObject, isFirstActivation: Boolean) {
        val activitiesElem = payload["activities"] as? JsonArray ?: run {
            closeInternal("server/activate missing activities")
            return
        }
        val newActivities = LinkedHashSet<String>()
        for (elem in activitiesElem) {
            val s = elem.jsonPrimitive.content
            if (s != "playback" && s != "pairing") {
                closeInternal("Invalid activity in server/activate: $s")
                return
            }
            newActivities.add(s)
        }

        val activeRolesElem = payload["active_roles"] as? JsonArray
        val declaredRoles: Set<String> = when {
            activeRolesElem != null -> activeRolesElem.map { it.jsonPrimitive.content }.toSet()
            isFirstActivation -> emptySet()
            else -> activeRoles
        }

        val pskCat = transport?.matchedPskCategory ?: PskCategory.SENTINEL
        val unpairedAllowed = config.unpairedAccessEnabled
        val isAllowedSet = isActivitySetAllowed(pskCat, newActivities, unpairedAllowed)
        val isPlaybackCapable = isActivitySetAllowed(pskCat, newActivities + "playback", unpairedAllowed)
        val effectiveRoles = if (activeRolesElem == null && !isPlaybackCapable) emptySet() else declaredRoles
        val allRolesSupported = effectiveRoles.all { it in SUPPORTED_ROLES }

        // Spec admissibility rules
        if (!isAllowedSet || !allRolesSupported || (!isPlaybackCapable && effectiveRoles.isNotEmpty())) {
            val wouldBeAllowedIfUnpairedEnabled =
                pskCat != PskCategory.LONG_TERM &&
                    !unpairedAllowed &&
                    isActivitySetAllowed(pskCat, newActivities, unpairedAllowed = true) &&
                    allRolesSupported &&
                    (effectiveRoles.isEmpty() || isActivitySetAllowed(pskCat, newActivities + "playback", unpairedAllowed = true))

            if (wouldBeAllowedIfUnpairedEnabled) {
                sendGoodbyeAndClose("pairing_required")
            } else {
                sendGoodbyeAndClose("unauthorized")
            }
            return
        }

        val includesPairing = "pairing" in newActivities
        var pairMethod: String? = null
        var pairFormat: String? = null
        if (includesPairing) {
            pairingIndex++
            val pairingObj = payload["pairing"] as? JsonObject ?: run {
                closeInternal("server/activate missing pairing object")
                return
            }
            pairMethod = pairingObj["method"]?.jsonPrimitive?.content ?: run {
                closeInternal("server/activate missing pairing.method")
                return
            }
            pairFormat = pairingObj["format"]?.jsonPrimitive?.content

            // Cancel any prior pairing attempt
            clearDynamicAttemptLocked()
            pskAttemptPendingFinalize = null

            val methodValidForPsk = when (pskCat) {
                PskCategory.PAIRING -> pairMethod == "pairing_psk"
                PskCategory.SENTINEL -> pairMethod == "dynamic_pairing_code"
                PskCategory.LONG_TERM -> false
            }
            val formatValid = pairMethod != "dynamic_pairing_code" || pairFormat == "digits" || pairFormat == "qr_code"
            if (!methodValidForPsk || !formatValid) {
                sendPairAbort(pairingIndex, "method_not_supported")
                return
            }
        }

        // Arbitrate admission with multi-server manager
        val sid = serverId ?: return
        val admitted = callbacks.onArbitrateActivation(
            session = this,
            serverId = sid,
            activities = newActivities,
            hasPairingAttemptInProgress = hasPairingAttemptInProgress,
        )
        if (!admitted) {
            if (includesPairing) {
                sendPairAbort(pairingIndex, "concurrent_attempt")
                closeInternal("Rejected concurrent pairing attempt")
            } else {
                sendGoodbyeAndClose("concurrent_attempt")
            }
            return
        }

        provisionalTimeoutJob?.cancel()
        provisionalTimeoutJob = null
        isAdmitted = true

        if ("playback" in newActivities) {
            config.lastPlaybackServerId = sid
        }

        // Handle removed roles & cancelled pairing
        val previousRoles = activeRoles
        val removedRoles = previousRoles - effectiveRoles
        if (ROLE_PLAYER in removedRoles || ("playback" !in newActivities && playerStreamActive)) {
            playerStreamActive = false
            audioSink.onStreamEnd()
        }
        if (ROLE_ARTWORK in removedRoles) {
            clearArtworkStateLocked()
        }
        if (ROLE_METADATA in removedRoles) {
            clearMetadataStateLocked()
        }

        if (!includesPairing) {
            clearDynamicAttemptLocked()
            pskAttemptPendingFinalize = null
            pendingPairingMethod = null
            pendingPairingFormat = null
            if (pairingWindowOpenUntilMs <= System.currentTimeMillis()) {
                closePairingWindowLocked()
            }
        }

        currentActivities = newActivities
        activeRoles = effectiveRoles
        phase = Phase.ACTIVE

        if (ROLE_METADATA in effectiveRoles && ROLE_METADATA !in previousRoles) {
            receivedFirstMetadataForRole = false
        }

        callbacks.onSessionStateUpdated(this)

        // Start clock sync if not running yet
        ensureTimeSyncStarted()

        // If time filter already ready (e.g., on subsequent server/activate), send updated client/state
        if (timeFilter.isReady) {
            val addedPlayer = ROLE_PLAYER in effectiveRoles && ROLE_PLAYER !in previousRoles
            val addedArtwork = ROLE_ARTWORK in effectiveRoles && ROLE_ARTWORK !in previousRoles
            if (!initialStateSent && effectiveRoles.isNotEmpty()) {
                sendInitialClientStateLocked()
            } else if (addedPlayer || addedArtwork) {
                sendClientState(
                    includeClient = false,
                    includePlayer = addedPlayer,
                    includeArtwork = addedArtwork,
                )
            }
        }

        // Handle pairing activation
        if (includesPairing) {
            when (pairMethod) {
                "pairing_psk" -> startPairingPskFlowLocked()
                "dynamic_pairing_code" -> {
                    pendingPairingMethod = pairMethod
                    pendingPairingFormat = pairFormat
                    pendingPairingActivationIndex = pairingIndex
                    val windowOpen = System.currentTimeMillis() < pairingWindowOpenUntilMs &&
                        pairingWindowRoundsUsed < MAX_DYNAMIC_ROUNDS
                    if (windowOpen && (pairFormat == "digits" || pairFormat == "qr_code")) {
                        startDynamicPairingAttempt(pairingIndex, pairFormat)
                    } else {
                        sendEncryptedJson("client/pair-pending", buildJsonObject {
                            put("pairing_index", pairingIndex)
                            put("message", "Press OK on your TV remote to show the pairing code")
                        })
                        callbacks.onPairingOverlayChanged(
                            this,
                            PairingOverlayState.WaitingForGesture(serverName),
                            outChannelHeld = false,
                        )
                    }
                }
            }
        }
    }

    private fun isActivitySetAllowed(
        pskCategory: PskCategory,
        activities: Set<String>,
        unpairedAllowed: Boolean,
    ): Boolean = when (pskCategory) {
        PskCategory.LONG_TERM -> activities.isEmpty() || activities == setOf("playback")
        PskCategory.PAIRING, PskCategory.SENTINEL -> {
            if ("playback" in activities) unpairedAllowed else true
        }
    }

    // --- Pairing flows ---

    private fun startPairingPskFlowLocked() {
        val newLongTermPsk = CryptoPrimitives.randomBytes(32)
        pskAttemptPendingFinalize = newLongTermPsk
        sendEncryptedJson("client/pair-init", buildJsonObject {
            put("pairing_index", pairingIndex)
        })
        sendEncryptedJson("client/pair-finalize", buildJsonObject {
            put("long_term_psk", CryptoPrimitives.base64UrlEncode(newLongTermPsk))
        })
        startAttemptTimeout(pairingIndex)
    }

    private fun startDynamicPairingAttempt(pIndex: Int, format: String) {
        val nonceB = CryptoPrimitives.randomBytes(32)
        val commitB = PairingToken.computeCommitB(nonceB)
        dynamicAttempt = DynamicPairingAttempt(
            pairingIndex = pIndex,
            format = format,
            nonceB = nonceB,
            commitB = commitB,
        )
        pendingPairingMethod = null
        pendingPairingFormat = null
        audioSink.onOutputHoldChanged(true)
        sendEncryptedJson("client/pair-init", buildJsonObject {
            put("pairing_index", pIndex)
            put("commit_B", CryptoPrimitives.base64UrlEncode(commitB))
        })
        startAttemptTimeout(pIndex)
    }

    private fun startAttemptTimeout(pIndex: Int) {
        attemptTimeoutJob?.cancel()
        attemptTimeoutJob = scope.launch {
            delay(PAIRING_ATTEMPT_TIMEOUT_MS)
            synchronized(lock) {
                if (dynamicAttempt?.pairingIndex == pIndex || pskAttemptPendingFinalize != null) {
                    sendPairAbort(pIndex, "attempt_timeout")
                    clearDynamicAttemptLocked()
                    pskAttemptPendingFinalize = null
                    closePairingWindowLocked()
                }
            }
        }
    }

    private fun handleServerPairInit(payload: JsonObject) {
        val attempt = dynamicAttempt ?: return
        if (!attempt.awaitingServerPairInit) {
            closeInternal("Unexpected server/pair-init")
            return
        }
        attempt.round++
        pairingWindowRoundsUsed++
        if (attempt.round == 1) {
            val nonceAB64 = payload["nonce_A"]?.jsonPrimitive?.content ?: run {
                closeInternal("server/pair-init round 1 missing nonce_A")
                return
            }
            val nonceA = try {
                CryptoPrimitives.base64UrlDecode(nonceAB64)
            } catch (_: Exception) {
                closeInternal("Invalid nonce_A")
                return
            }
            if (nonceA.size != 32) {
                closeInternal("Invalid nonce_A length")
                return
            }
            val h = transport?.handshakeHash ?: return
            attempt.nonceA = nonceA
            if (attempt.format == "qr_code") {
                val qrBytes = PairingToken.deriveDynamicQrCodeBytes(h, nonceA, attempt.nonceB)
                attempt.prsBytes = qrBytes
                attempt.derivedQrToken = PairingToken.encodeVersion1(qrBytes)
            } else {
                val digits = PairingToken.deriveDynamicDigits(h, nonceA, attempt.nonceB)
                attempt.derivedDigits = digits
                attempt.prsBytes = digits.encodeToByteArray()
            }
        }
        attempt.awaitingServerPairInit = false
        attempt.awaitingServerPairAuth = true
        val overlay = if (attempt.format == "qr_code") {
            PairingOverlayState.ShowingQrCode(serverName, attempt.derivedQrToken ?: "", attempt.round)
        } else {
            PairingOverlayState.ShowingCode(
                serverName,
                PairingToken.formatDigitsForDisplay(attempt.derivedDigits ?: ""),
                attempt.round,
            )
        }
        callbacks.onPairingOverlayChanged(this, overlay, outChannelHeld = true)
    }

    private fun handleServerPairAuth(payload: JsonObject) {
        val attempt = dynamicAttempt ?: return
        if (!attempt.awaitingServerPairAuth) {
            closeInternal("Unexpected server/pair-auth")
            return
        }
        val yaB64 = payload["pake_msg_1"]?.jsonPrimitive?.content ?: run {
            closeInternal("Missing pake_msg_1")
            return
        }
        val ya = try {
            CryptoPrimitives.base64UrlDecode(yaB64)
        } catch (_: Exception) {
            closeInternal("Invalid pake_msg_1")
            return
        }
        val h = transport?.handshakeHash ?: return
        val prs = attempt.prsBytes ?: return
        val sid = CPaceX25519.buildSid(h, attempt.pairingIndex, attempt.round)
        val result = CPaceX25519.runResponderRound(
            prs = prs,
            sid = sid,
            ya = ya,
        ) ?: run {
            closeInternal("CPace low-order or invalid server share")
            return
        }
        attempt.currentSid = sid
        attempt.currentIsk = result.isk
        attempt.expectedServerTag = result.expectedServerTag
        attempt.clientTag = result.clientTag
        attempt.awaitingServerPairAuth = false
        attempt.awaitingServerPairConfirm = true

        sendEncryptedJson("client/pair-auth", buildJsonObject {
            put("pake_msg_2", CryptoPrimitives.base64UrlEncode(result.yb))
        })
    }

    private fun handleServerPairConfirm(payload: JsonObject) {
        val attempt = dynamicAttempt ?: return
        if (!attempt.awaitingServerPairConfirm) {
            closeInternal("Unexpected server/pair-confirm")
            return
        }
        val taB64 = payload["server_kc"]?.jsonPrimitive?.content ?: run {
            closeInternal("Missing server_kc")
            return
        }
        val ta = try {
            CryptoPrimitives.base64UrlDecode(taB64)
        } catch (_: Exception) {
            closeInternal("Invalid server_kc")
            return
        }
        val expectedTa = attempt.expectedServerTag ?: return
        attempt.awaitingServerPairConfirm = false

        if (!CryptoPrimitives.constantTimeEquals(ta, expectedTa)) {
            if (pairingWindowRoundsUsed >= MAX_DYNAMIC_ROUNDS || attempt.round >= MAX_DYNAMIC_ROUNDS) {
                sendPairAbort(attempt.pairingIndex, "pairing_code_mismatch")
                clearDynamicAttemptLocked()
                closePairingWindowLocked()
            } else {
                attempt.awaitingServerPairInit = true
                sendEncryptedJson("client/pair-retry", buildJsonObject {})
            }
            return
        }

        val sid = attempt.currentSid ?: return
        val isk = attempt.currentIsk ?: return
        val tb = attempt.clientTag ?: return
        val newLongTermPsk = CryptoPrimitives.randomBytes(32)
        attempt.candidateLongTermPsk = newLongTermPsk
        attempt.awaitingServerPairFinalize = true

        val wrappedNonceB = CPaceX25519.wrapNonceB(sid, isk, attempt.nonceB)
        val wrappedPsk = CPaceX25519.wrapLongTermPsk(sid, isk, newLongTermPsk)

        sendEncryptedJson("client/pair-confirm", buildJsonObject {
            put("client_kc", CryptoPrimitives.base64UrlEncode(tb))
            put("wrapped_nonce_B", CryptoPrimitives.base64UrlEncode(wrappedNonceB))
        })
        sendEncryptedJson("client/pair-finalize", buildJsonObject {
            put("wrapped_psk", CryptoPrimitives.base64UrlEncode(wrappedPsk))
        })
    }

    private fun handleServerPairFinalize() {
        val sid = serverId ?: return
        val pskToSave = pskAttemptPendingFinalize ?: dynamicAttempt?.takeIf { it.awaitingServerPairFinalize }?.candidateLongTermPsk
        if (pskToSave == null) return

        config.savePairingRecord(sid, pskToSave, activeServerIds = setOf(sid))
        pskAttemptPendingFinalize = null
        clearDynamicAttemptLocked()
        closePairingWindowLocked()
        callbacks.onSessionStateUpdated(this)
    }

    private fun handleServerPairAbort(payload: JsonObject) {
        clearDynamicAttemptLocked()
        pskAttemptPendingFinalize = null
        pendingPairingMethod = null
        pendingPairingFormat = null
        if (pairingWindowOpenUntilMs <= System.currentTimeMillis()) {
            closePairingWindowLocked()
        }
    }

    private fun handleServerUnpair() {
        if (!isPaired) return
        serverId?.let { config.removePairingRecord(it) }
        sendGoodbyeAndClose("unpaired")
    }

    private fun sendPairAbort(pIndex: Int, reason: String) {
        sendEncryptedJson("pair/abort", buildJsonObject {
            put("pairing_index", pIndex)
            put("reason", reason)
        })
    }

    private fun clearDynamicAttemptLocked() {
        attemptTimeoutJob?.cancel()
        attemptTimeoutJob = null
        dynamicAttempt = null
    }

    private fun closePairingWindowLocked() {
        pairingWindowJob?.cancel()
        pairingWindowJob = null
        pairingWindowOpenUntilMs = 0L
        pairingWindowRoundsUsed = 0
        audioSink.onOutputHoldChanged(false)
        callbacks.onPairingOverlayChanged(this, PairingOverlayState.Hidden, outChannelHeld = false)
    }

    // --- Clock synchronization ---

    private fun ensureTimeSyncStarted() {
        if (timeSyncLoopJob != null) return
        timeSyncLoopJob = scope.launch {
            while (isActive && !closed.get()) {
                synchronized(lock) {
                    if (phase == Phase.ACTIVE && !burstInProgress) {
                        startTimeBurstLocked()
                    }
                }
                delay(TIME_SYNC_BURST_INTERVAL_MS)
            }
        }
    }

    private fun startTimeBurstLocked() {
        burstInProgress = true
        burstResponses.clear()
        sendNextBurstPingLocked()
    }

    private fun sendNextBurstPingLocked() {
        if (phase != Phase.ACTIVE || closed.get()) {
            burstInProgress = false
            return
        }
        val t1 = clockUs()
        pendingPingTimestamp = t1
        sendEncryptedJson("client/time", buildJsonObject {
            put("client_transmitted", t1)
        })
        pingTimeoutJob?.cancel()
        pingTimeoutJob = scope.launch {
            delay(TIME_PING_TIMEOUT_MS)
            synchronized(lock) {
                if (pendingPingTimestamp == t1) {
                    // Timeout ends the burst without feeding the filter (spec)
                    pendingPingTimestamp = null
                    burstInProgress = false
                    burstResponses.clear()
                }
            }
        }
    }

    private fun handleServerTime(payload: JsonObject, arrivalClientUs: Long) {
        val t1 = payload["client_transmitted"]?.jsonPrimitive?.longOrNull ?: return
        val t2 = payload["server_received"]?.jsonPrimitive?.longOrNull ?: return
        val t3 = payload["server_transmitted"]?.jsonPrimitive?.longOrNull ?: return
        val t4 = arrivalClientUs

        if (pendingPingTimestamp != t1) return
        pendingPingTimestamp = null
        pingTimeoutJob?.cancel()

        val sample = SendspinTimeFilter.computeExchangeSample(t1, t2, t3, t4)
        burstResponses.add(sample)

        if (burstResponses.size < TIME_SYNC_BURST_SIZE) {
            sendNextBurstPingLocked()
            return
        }

        // Valid burst: pick lowest max_error > 0
        val best = burstResponses.filter { it.maxError > 0L }.minByOrNull { it.maxError }
        burstResponses.clear()
        burstInProgress = false

        if (best != null) {
            timeFilter.update(best.measurement, best.maxError, best.timeAdded)
            if (!initialStateSent && timeFilter.isReady && activeRoles.isNotEmpty() && phase == Phase.ACTIVE) {
                sendInitialClientStateLocked()
            }
            emitDiagnosticsLocked()
        }
    }

    // --- Client state ---

    private fun sendInitialClientStateLocked() {
        initialStateSent = true
        sendClientState(
            includeClient = true,
            includePlayer = ROLE_PLAYER in activeRoles,
            includeArtwork = ROLE_ARTWORK in activeRoles,
        )
    }

    private fun canOfferPairedOnlyCommandsLocked(): Boolean =
        isPaired || !config.hasAnyPairingRecord()

    private fun sendClientState(
        includeClient: Boolean,
        includePlayer: Boolean,
        includeArtwork: Boolean,
    ) {
        val allowPrivileged = canOfferPairedOnlyCommandsLocked()
        val payload = buildJsonObject {
            put("available", clientAvailable)
            if (includeClient) {
                put("client", buildJsonObject {
                    put("supported_commands", buildJsonArray {
                        if (allowPrivileged) add(JsonPrimitive("set_name"))
                    })
                    put("name", config.clientName)
                })
            }
            if (includePlayer && ROLE_PLAYER in activeRoles) {
                val activeDelayMs = config.getOutputDelayMs(routeKeyProvider())
                put("player", buildJsonObject {
                    put("volume", config.volume)
                    put("muted", config.muted)
                    put("output_delay_ms", activeDelayMs)
                    put("required_lead_time_ms", REQUIRED_LEAD_TIME_MS)
                    put("min_buffer_ms", jitterEstimator.currentMinBufferMs)
                    put("supported_commands", buildJsonArray {
                        add(JsonPrimitive("volume"))
                        add(JsonPrimitive("mute"))
                        if (allowPrivileged) add(JsonPrimitive("set_output_delay"))
                    })
                })
            }
            if (includeArtwork && ROLE_ARTWORK in activeRoles) {
                put("artwork", buildJsonObject {
                    put("channels", buildJsonArray {
                        add(buildJsonObject {
                            put("source", "album")
                            put("format", "jpeg")
                            put("width", 1024)
                            put("height", 1024)
                        })
                    })
                })
            }
        }
        sendEncryptedJson("client/state", payload)
    }

    // --- Runtime server messages ---

    private fun handleGroupUpdate(payload: JsonObject) {
        val playbackState = payload["playback_state"]?.jsonPrimitive?.content ?: throw ProtocolViolationException("Missing playback_state")
        val groupId = payload["group_id"]?.jsonPrimitive?.content ?: throw ProtocolViolationException("Missing group_id")
        val name = payload["group_name"]?.jsonPrimitive?.content ?: throw ProtocolViolationException("Missing group_name")
        if (groupId.length != 43) {
            throw ProtocolViolationException("group_id must be 43 base64url chars")
        }
        if (playbackState != "playing" && playbackState != "stopped") {
            throw ProtocolViolationException("Invalid playback_state: $playbackState")
        }
        val wasPlaying = isPlaying
        isPlaying = (playbackState == "playing")
        groupName = name.take(64)
        callbacks.onSessionStateUpdated(this)
        if (!wasPlaying && isPlaying) {
            callbacks.onPlaybackStarted(this)
        }
    }

    private fun handleServerState(payload: JsonObject) {
        val metadataObj = payload["metadata"] as? JsonObject ?: return
        if (ROLE_METADATA !in activeRoles) return

        val ts = metadataObj["timestamp"]?.jsonPrimitive?.longOrNull
            ?: throw ProtocolViolationException("metadata missing timestamp")
        val progressObj = metadataObj["progress"] as? JsonObject
        val progress = progressObj?.let { p ->
            TrackProgress(
                trackProgressMs = p["track_progress"]?.jsonPrimitive?.longOrNull
                    ?: throw ProtocolViolationException("progress missing track_progress"),
                trackDurationMs = p["track_duration"]?.jsonPrimitive?.longOrNull
                    ?: throw ProtocolViolationException("progress missing track_duration"),
                playbackSpeed = p["playback_speed"]?.jsonPrimitive?.intOrNull
                    ?: throw ProtocolViolationException("progress missing playback_speed"),
            )
        }

        val metadata = TrackMetadata(
            timestampUs = ts,
            title = metadataObj["title"]?.jsonPrimitive?.content,
            artist = metadataObj["artist"]?.jsonPrimitive?.content,
            albumArtist = metadataObj["album_artist"]?.jsonPrimitive?.content,
            album = metadataObj["album"]?.jsonPrimitive?.content,
            year = metadataObj["year"]?.jsonPrimitive?.intOrNull,
            track = metadataObj["track"]?.jsonPrimitive?.intOrNull,
            progress = progress,
        )

        val applyImmediately = !receivedFirstMetadataForRole ||
            !timeFilter.isReady ||
            timeFilter.computeClientTime(ts) <= clockUs()

        receivedFirstMetadataForRole = true
        pendingMetadataJob?.cancel()
        pendingMetadataJob = null

        if (applyImmediately) {
            pendingMetadata = null
            currentMetadata = metadata
            callbacks.onMetadataUpdated(this, metadata)
        } else {
            pendingMetadata = metadata
            val delayUs = (timeFilter.computeClientTime(ts) - clockUs()).coerceAtLeast(0L)
            pendingMetadataJob = scope.launch {
                delay(delayUs / 1_000L)
                synchronized(lock) {
                    if (pendingMetadata === metadata && !closed.get()) {
                        pendingMetadata = null
                        currentMetadata = metadata
                        callbacks.onMetadataUpdated(this@SendspinSession, metadata)
                    }
                }
            }
        }
    }

    private fun handleServerCommand(payload: JsonObject) {
        val clientCmd = payload["client"] as? JsonObject
        if (clientCmd != null && canOfferPairedOnlyCommandsLocked()) {
            val cmd = clientCmd["command"]?.jsonPrimitive?.content
            if (cmd == "set_name") {
                val newName = clientCmd["name"]?.jsonPrimitive?.content
                if (!newName.isNullOrBlank()) {
                    config.clientName = newName
                    sendClientState(includeClient = true, includePlayer = false, includeArtwork = false)
                    callbacks.onClientNameChanged(config.clientName)
                }
            }
        }

        val playerCmd = payload["player"] as? JsonObject
        if (playerCmd != null && ROLE_PLAYER in activeRoles) {
            val cmd = playerCmd["command"]?.jsonPrimitive?.content
            var changed = false
            when (cmd) {
                "volume" -> {
                    val v = playerCmd["volume"]?.jsonPrimitive?.intOrNull
                    if (v != null && v in 0..100) {
                        config.volume = v
                        audioSink.onVolumeChanged(config.volume, config.muted)
                        callbacks.onVolumeOrMuteChanged(this, config.volume, config.muted)
                        changed = true
                    }
                }
                "mute" -> {
                    val m = playerCmd["mute"]?.jsonPrimitive?.booleanOrNull
                    if (m != null) {
                        config.muted = m
                        audioSink.onVolumeChanged(config.volume, config.muted)
                        callbacks.onVolumeOrMuteChanged(this, config.volume, config.muted)
                        changed = true
                    }
                }
                "set_output_delay" -> {
                    if (canOfferPairedOnlyCommandsLocked()) {
                        val d = playerCmd["output_delay_ms"]?.jsonPrimitive?.intOrNull
                        if (d != null && d in 0..5000) {
                            config.setOutputDelayMs(routeKeyProvider(), d)
                            audioSink.onOutputDelayChanged(d)
                            changed = true
                        }
                    }
                }
            }
            if (changed) {
                sendClientState(includeClient = false, includePlayer = true, includeArtwork = false)
                emitDiagnosticsLocked()
            }
        }
    }

    private fun handleStreamStart(payload: JsonObject) {
        val playerObj = payload["player"] as? JsonObject
        if (playerObj != null && ROLE_PLAYER in activeRoles && "playback" in currentActivities) {
            val codec = playerObj["codec"]?.jsonPrimitive?.content ?: throw ProtocolViolationException("Missing codec")
            val sampleRate = playerObj["sample_rate"]?.jsonPrimitive?.intOrNull ?: throw ProtocolViolationException("Missing sample_rate")
            val channels = playerObj["channels"]?.jsonPrimitive?.intOrNull ?: throw ProtocolViolationException("Missing channels")
            val bitDepth = playerObj["bit_depth"]?.jsonPrimitive?.intOrNull ?: throw ProtocolViolationException("Missing bit_depth")
            val codecHeaderB64 = playerObj["codec_header"]?.jsonPrimitive?.content

            val validatedHeader: ByteArray? = when {
                codec == "pcm" && sampleRate == 48000 && channels == 2 && bitDepth == 16 -> {
                    if (codecHeaderB64 != null) {
                        throw ProtocolViolationException("PCM stream/start must not include codec_header")
                    }
                    null
                }
                codec == "flac" && flacSupported && sampleRate == 48000 && channels == 2 && bitDepth == 16 -> {
                    FlacHeaderValidator.decodeAndValidate(
                        codecHeaderBase64 = codecHeaderB64,
                        expectedSampleRate = sampleRate,
                        expectedChannels = channels,
                        expectedBitDepth = bitDepth,
                    )
                }
                else -> throw ProtocolViolationException(
                    "Server selected unsupported format: $codec $sampleRate/$channels/$bitDepth"
                )
            }

            val wasStreamActive = playerStreamActive
            val cfg = AudioStreamConfig(codec, sampleRate, channels, bitDepth, validatedHeader)
            currentPlayerFormat = cfg
            playerStreamActive = true
            val activeDelayMs = config.getOutputDelayMs(routeKeyProvider())
            audioSink.onStreamStart(cfg, timeFilter, activeDelayMs)
            audioSink.onVolumeChanged(config.volume, config.muted)
            if (!wasStreamActive) {
                jitterEstimator.reset()
                callbacks.onPlaybackStarted(this)
            }
            emitDiagnosticsLocked()
        }

        val artworkObj = payload["artwork"] as? JsonObject
        if (artworkObj != null && ROLE_ARTWORK in activeRoles) {
            val channelsArr = artworkObj["channels"] as? JsonArray ?: throw ProtocolViolationException("Missing artwork channels")
            val ch0 = channelsArr.firstOrNull()?.jsonObject
            val source = ch0?.get("source")?.jsonPrimitive?.content ?: "none"
            artworkStreamActive = true
            if (source == "none") {
                currentArtworkBytes = null
                pendingArtworkBytes = null
                pendingArtworkJob?.cancel()
                callbacks.onArtworkUpdated(this, null)
            }
        }
    }

    private fun handleStreamClear(payload: JsonObject) {
        val roles = (payload["roles"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet()
        val clearPlayer = roles == null || "player" in roles
        if (clearPlayer && playerStreamActive) {
            val fromTs = payload["from_timestamp"]?.jsonPrimitive?.longOrNull
            audioSink.onStreamClear(fromTs)
        }
    }

    private fun handleStreamEnd(payload: JsonObject) {
        val roles = (payload["roles"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet()
        val endPlayer = roles == null || "player" in roles
        val endArtwork = roles == null || "artwork" in roles
        if (endPlayer && playerStreamActive) {
            playerStreamActive = false
            audioSink.onStreamEnd()
            emitDiagnosticsLocked()
        }
        if (endArtwork && artworkStreamActive) {
            clearArtworkStateLocked()
        }
    }

    private fun handleBinaryAudioChunk(payloadWithoutType: ByteArray, arrivalClientUs: Long) {
        val rawChunk = BinaryPayloadParser.parseAudioChunk(payloadWithoutType, arrivalClientUs)
        dispatchAudioChunkLocked(rawChunk)
    }

    private fun dispatchAudioChunkLocked(rawChunk: AudioChunk) {
        if (!playerStreamActive || ROLE_PLAYER !in activeRoles || "playback" !in currentActivities) return
        if (!clientAvailable) return

        val chunk = rawChunk.copy(format = currentPlayerFormat)
        val adaptedMinBufferMs = jitterEstimator.recordChunk(chunk, timeFilter)
        if (adaptedMinBufferMs != null && initialStateSent && phase == Phase.ACTIVE) {
            sendClientState(includeClient = false, includePlayer = true, includeArtwork = false)
            emitDiagnosticsLocked()
        }
        audioSink.onAudioChunk(chunk)
    }

    private fun emitDiagnosticsLocked() {
        val route = routeKeyProvider()
        val cfg = currentPlayerFormat
        val codecLabel = if (playerStreamActive && cfg != null) {
            "${cfg.codec.uppercase()} ${cfg.sampleRate / 1000}kHz/${cfg.bitDepth}b"
        } else {
            "Idle"
        }
        val stdUs = timeFilter.offsetStdDevUs
        val uncertaintyMs = if (timeFilter.isReady && stdUs.isFinite()) stdUs / 1_000.0 else null
        callbacks.onDiagnosticsUpdated(
            this,
            DiagnosticsSnapshot(
                activeCodec = codecLabel,
                clockUncertaintyMs = uncertaintyMs,
                minBufferMs = jitterEstimator.currentMinBufferMs,
                audioRoute = route,
                outputDelayMs = config.getOutputDelayMs(route),
            ),
        )
    }

    private fun handleBinaryArtwork(msgType: Int, payloadWithoutType: ByteArray) {
        val frame = BinaryPayloadParser.parseArtworkFrame(msgType, payloadWithoutType)
        if (!artworkStreamActive || ROLE_ARTWORK !in activeRoles) return

        when (frame) {
            is ArtworkFrame.Announce -> {
                if (artTransferChannel != null) {
                    throw ProtocolViolationException("Artwork announce while transfer in flight")
                }
                if (frame.channel == 0) {
                    pendingArtworkJob?.cancel()
                    pendingArtworkJob = null
                    pendingArtworkBytes = null
                    pendingArtworkEmptyClear = false
                }
                if (frame.totalSize == 0) {
                    // Empty image clears artwork at timestamp
                    if (frame.channel == 0) {
                        scheduleOrApplyArtworkLocked(bytes = null, isEmptyClear = true, timestampUs = frame.timestampUs)
                    }
                } else {
                    artTransferChannel = frame.channel
                    artTransferTimestampUs = frame.timestampUs
                    artTransferTotalSize = frame.totalSize
                    artTransferBuf = if (frame.channel == 0 && frame.totalSize <= MAX_ARTWORK_IMAGE_BYTES) {
                        ByteArrayOutputStream(frame.totalSize)
                    } else {
                        null
                    }
                }
            }
            is ArtworkFrame.Part -> {
                val activeCh = artTransferChannel
                    ?: throw ProtocolViolationException("Artwork part with no transfer in flight")
                if (activeCh != frame.channel) {
                    throw ProtocolViolationException("Artwork part channel mismatch")
                }
                val buf = artTransferBuf
                val newSize = (buf?.size() ?: 0) + frame.data.size
                if (buf != null) {
                    if (newSize > artTransferTotalSize) {
                        throw ProtocolViolationException("Artwork part exceeds total_size")
                    }
                    buf.write(frame.data)
                    if (newSize == artTransferTotalSize) {
                        val imageBytes = buf.toByteArray()
                        val ts = artTransferTimestampUs
                        artTransferChannel = null
                        artTransferBuf = null
                        if (clientAvailable) {
                            scheduleOrApplyArtworkLocked(bytes = imageBytes, isEmptyClear = false, timestampUs = ts)
                        }
                    }
                } else {
                    // Discarded oversized or non-ch0 image — still count bytes
                    artTransferTotalSize -= frame.data.size
                    if (artTransferTotalSize < 0) {
                        throw ProtocolViolationException("Artwork part exceeds total_size")
                    }
                    if (artTransferTotalSize == 0) {
                        artTransferChannel = null
                    }
                }
            }
            is ArtworkFrame.Cancel -> {
                if (artTransferChannel == frame.channel) {
                    artTransferChannel = null
                    artTransferBuf = null
                }
                if (frame.channel == 0) {
                    pendingArtworkJob?.cancel()
                    pendingArtworkJob = null
                    pendingArtworkBytes = null
                    pendingArtworkEmptyClear = false
                }
            }
        }
    }

    private fun scheduleOrApplyArtworkLocked(bytes: ByteArray?, isEmptyClear: Boolean, timestampUs: Long) {
        val nowUs = clockUs()
        val targetClientUs = if (timeFilter.isReady) timeFilter.computeClientTime(timestampUs) else nowUs
        if (targetClientUs <= nowUs) {
            currentArtworkBytes = if (isEmptyClear) null else bytes
            callbacks.onArtworkUpdated(this, currentArtworkBytes)
        } else {
            pendingArtworkBytes = bytes
            pendingArtworkEmptyClear = isEmptyClear
            pendingArtworkTimestampUs = timestampUs
            val delayMs = ((targetClientUs - nowUs) / 1_000L).coerceAtLeast(0L)
            pendingArtworkJob?.cancel()
            pendingArtworkJob = scope.launch {
                delay(delayMs)
                synchronized(lock) {
                    if (pendingArtworkTimestampUs == timestampUs && !closed.get()) {
                        currentArtworkBytes = if (pendingArtworkEmptyClear) null else pendingArtworkBytes
                        pendingArtworkBytes = null
                        callbacks.onArtworkUpdated(this@SendspinSession, currentArtworkBytes)
                    }
                }
            }
        }
    }

    private fun clearArtworkStateLocked() {
        artworkStreamActive = false
        artTransferChannel = null
        artTransferBuf = null
        pendingArtworkJob?.cancel()
        pendingArtworkJob = null
        pendingArtworkBytes = null
        currentArtworkBytes = null
        callbacks.onArtworkUpdated(this, null)
    }

    private fun clearMetadataStateLocked() {
        pendingMetadataJob?.cancel()
        pendingMetadataJob = null
        pendingMetadata = null
        currentMetadata = null
        receivedFirstMetadataForRole = false
        callbacks.onMetadataUpdated(this, null)
    }

    // --- Sending helpers ---

    private fun sendEncryptedJson(type: String, payload: JsonObject) {
        val activeTransport = transport ?: return
        val jsonStr = buildJsonObject {
            put("type", type)
            put("payload", payload)
        }.toString()
        val frames = FragmentReassembler.encodeMessage(SendspinBinaryTypes.JSON, jsonStr.encodeToByteArray())
        for (plain in frames) {
            val encrypted = try {
                activeTransport.encrypt(plain)
            } catch (e: NoiseProtocolException) {
                closeInternal("Encrypt failed: ${e.message}")
                return
            }
            if (!link.sendBinary(encrypted)) {
                closeInternal("WebSocket binary send failed")
                return
            }
        }
    }

    private data class JsonEnvelope(val type: String, val payload: JsonObject)

    private fun parseEnvelope(text: String): JsonEnvelope? {
        val obj = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            return null
        } ?: return null
        val typeElem = obj["type"] as? JsonPrimitive ?: return null
        if (!typeElem.isString) return null
        val payloadElem = obj["payload"] as? JsonObject ?: return null
        return JsonEnvelope(typeElem.content, payloadElem)
    }

    private fun closeInternal(reason: String, sendClose: Boolean = true) {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            phase = Phase.CLOSED
            provisionalTimeoutJob?.cancel()
            timeSyncLoopJob?.cancel()
            pingTimeoutJob?.cancel()
            pendingMetadataJob?.cancel()
            pendingArtworkJob?.cancel()
            attemptTimeoutJob?.cancel()
            pairingWindowJob?.cancel()
            noiseResponder?.destroy()
            noiseResponder = null
            transport?.destroy()
            transport = null
            if (playerStreamActive) {
                playerStreamActive = false
                audioSink.onStreamEnd()
            }
            audioSink.onOutputHoldChanged(false)
        }
        if (sendClose) {
            try {
                link.close(1000, reason.take(64))
            } catch (_: Exception) {
            }
        }
        callbacks.onSessionClosed(this, reason)
    }

    companion object {
        const val ROLE_PLAYER = "player@v1"
        const val ROLE_METADATA = "metadata@v1"
        const val ROLE_ARTWORK = "artwork@v1"
        val SUPPORTED_ROLES = setOf(ROLE_PLAYER, ROLE_METADATA, ROLE_ARTWORK)

        const val PLAYER_BUFFER_CAPACITY_BYTES = 1_048_576
        const val REQUIRED_LEAD_TIME_MS = 250
        const val MIN_BUFFER_MS = 200

        private const val MAX_CLEARTEXT_BYTES = 16_384
        private const val MAX_ARTWORK_IMAGE_BYTES = 8 * 1024 * 1024
        private const val PROVISIONAL_TIMEOUT_MS = 30_000L
        private const val TIME_SYNC_BURST_SIZE = 8
        private const val TIME_SYNC_BURST_INTERVAL_MS = 5_000L
        private const val TIME_PING_TIMEOUT_MS = 2_000L
        private const val PAIRING_WINDOW_LIFETIME_MS = 5 * 60 * 1000L
        private const val PAIRING_ATTEMPT_TIMEOUT_MS = 2 * 60 * 1000L
        private const val MAX_DYNAMIC_ROUNDS = 20
    }
}
