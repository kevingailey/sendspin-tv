package dev.sendspintv.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import dev.sendspintv.audio.AudioRouteMonitor
import dev.sendspintv.audio.FlacChunkDecoder
import dev.sendspintv.crypto.ConfigStore
import dev.sendspintv.crypto.ConnectionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.WebSocketServer
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.java_websocket.WebSocket as JavaWs

/**
 * Manages the Sendspin network transport (server-initiated WebSocket + mDNS advertisement by default,
 * or optional client-initiated OkHttp WebSocket + mDNS discovery) and coordinates active sessions.
 */
class SendspinClientManager(
    private val context: Context,
    private val config: ConfigStore,
    private val audioSink: AudioOutputSink,
    private val routeKeyProvider: () -> String = { AudioRouteMonitor.DEFAULT_ROUTE_KEY },
    private val onPlaybackStartedCallback: () -> Unit = {},
) : SessionCallbacks {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val flacSupported: Boolean = FlacChunkDecoder.isAvailable()
    private val stableServerTimeProvider: () -> Long? = ::currentServerTimeUs

    private val _uiState = MutableStateFlow(buildInitialUiState())
    val uiState: StateFlow<SendspinUiState> = _uiState.asStateFlow()

    private val sessionLock = Any()
    @Volatile
    private var admittedSession: SendspinSession? = null
    private val provisionalSessions = ConcurrentHashMap<JavaWs, SendspinSession>()

    private var wsServer: SendspinWebSocketServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRecoveryJob: Job? = null
    @Volatile
    private var lastKnownIp: String = resolveLocalIpv4()
    @Volatile
    private var networkWasLost: Boolean = false

    private var clientJob: Job? = null
    private var activeClientWebSocket: WebSocket? = null
    private var discoveredServerUrl: String? = null

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var isStarted = false

    fun start() {
        if (isStarted) return
        isStarted = true
        acquireMulticastLock()
        registerNetworkCallback()
        startCurrentMode()
    }

    fun stop() {
        isStarted = false
        unregisterNetworkCallback()
        stopCurrentMode(goodbyeReason = "shutdown")
        releaseMulticastLock()
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    fun setAvailable(available: Boolean) {
        synchronized(sessionLock) {
            admittedSession?.setAvailable(available)
        }
    }

    fun onAudioRouteChanged(routeKey: String) {
        synchronized(sessionLock) {
            admittedSession?.onAudioRouteChanged(routeKey)
        }
        _uiState.update { current ->
            current.copy(
                diagnostics = current.diagnostics.copy(
                    audioRoute = routeKey,
                    outputDelayMs = config.getOutputDelayMs(routeKey),
                )
            )
        }
    }

    fun openPairingWindow() {
        synchronized(sessionLock) {
            val session = admittedSession ?: provisionalSessions.values.firstOrNull()
            session?.openPairingWindow()
        }
    }

    fun cancelPairing() {
        synchronized(sessionLock) {
            admittedSession?.cancelPairingByUser()
            provisionalSessions.values.forEach { it.cancelPairingByUser() }
        }
    }

    fun applySettings(
        clientName: String,
        connectionMode: ConnectionMode,
        listenPort: Int,
        manualServerUrl: String,
        unpairedAccessEnabled: Boolean,
        blurredBackdropEnabled: Boolean,
        showTimeRemaining: Boolean,
    ) {
        val nameChanged = config.clientName != clientName.trim()
        val modeChanged = config.connectionMode != connectionMode
        val portChanged = config.listenPort != listenPort
        val urlChanged = config.manualServerUrl != manualServerUrl.trim()
        val unpairedChanged = config.unpairedAccessEnabled != unpairedAccessEnabled

        config.clientName = clientName
        config.connectionMode = connectionMode
        config.listenPort = listenPort
        config.manualServerUrl = manualServerUrl
        config.unpairedAccessEnabled = unpairedAccessEnabled
        config.blurredBackdropEnabled = blurredBackdropEnabled
        config.showTimeRemaining = showTimeRemaining

        _uiState.update {
            it.copy(
                clientName = config.clientName,
                connectionMode = config.connectionMode,
                listenPort = config.listenPort,
                manualServerUrl = config.manualServerUrl,
                unpairedAccessEnabled = config.unpairedAccessEnabled,
                blurredBackdropEnabled = config.blurredBackdropEnabled,
                showTimeRemaining = config.showTimeRemaining,
                pairedServerCount = config.getPairingRecords().size,
            )
        }

        if (isStarted && (nameChanged || modeChanged || portChanged || urlChanged || unpairedChanged)) {
            val goodbye = if (unpairedChanged && !unpairedAccessEnabled) "pairing_required" else "restart"
            stopCurrentMode(goodbyeReason = goodbye)
            startCurrentMode()
        }
    }

    fun clearAllPairings() {
        config.clearAllPairingRecords()
        _uiState.update { it.copy(pairedServerCount = 0) }
        if (isStarted) {
            stopCurrentMode(goodbyeReason = "restart")
            startCurrentMode()
        }
    }

    private fun startCurrentMode() {
        refreshMetadataAndUiOnDisconnect()
        when (config.connectionMode) {
            ConnectionMode.SERVER_INITIATED -> startServerInitiatedMode()
            ConnectionMode.CLIENT_INITIATED -> startClientInitiatedMode()
        }
    }

    private fun stopCurrentMode(goodbyeReason: String) {
        unregisterMdnsService()
        stopMdnsDiscovery()

        clientJob?.cancel()
        clientJob = null
        activeClientWebSocket?.close(1000, goodbyeReason)
        activeClientWebSocket = null

        synchronized(sessionLock) {
            admittedSession?.sendGoodbyeAndClose(goodbyeReason)
            admittedSession = null
            provisionalSessions.values.forEach { it.sendGoodbyeAndClose(goodbyeReason) }
            provisionalSessions.clear()
        }

        try {
            wsServer?.stop(500)
        } catch (_: Exception) {
        }
        wsServer = null
    }

    // --- Server-initiated mode (spec recommended) ---

    private fun startServerInitiatedMode() {
        val port = config.listenPort
        val localIp = resolveLocalIpv4()
        _uiState.update {
            it.copy(
                connection = ConnectionUiState.WaitingForServer(localIp, port),
                metadata = null,
                artworkBytes = null,
                isPlaying = false,
            )
        }

        try {
            val server = SendspinWebSocketServer(port).apply {
                isReuseAddr = true
                connectionLostTimeout = 30
                start()
            }
            wsServer = server
            registerMdnsService(port)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start WebSocket server on port $port", e)
            _uiState.update {
                it.copy(connection = ConnectionUiState.Error("Port $port unavailable: ${e.message}"))
            }
        }
    }

    private inner class SendspinWebSocketServer(port: Int) : WebSocketServer(InetSocketAddress(port)) {

        override fun onWebsocketHandshakeReceivedAsServer(
            conn: JavaWs,
            draft: Draft,
            request: ClientHandshake,
        ): ServerHandshakeBuilder {
            val path = request.resourceDescriptor ?: ""
            val cleanPath = path.substringBefore('?')
            if (cleanPath != SENDSPIN_PATH) {
                throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "Invalid Sendspin path")
            }
            // Spec connection.md: MUST reject upgrade carrying an Origin header
            if (request.hasFieldValue("Origin")) {
                throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "Origin header forbidden")
            }
            return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
        }

        override fun onOpen(conn: JavaWs, handshake: ClientHandshake) {
            val link = object : RawWebSocketLink {
                override fun sendText(text: String): Boolean = try {
                    if (conn.isOpen) {
                        conn.send(text)
                        true
                    } else false
                } catch (_: Exception) {
                    false
                }

                override fun sendBinary(bytes: ByteArray): Boolean = try {
                    if (conn.isOpen) {
                        conn.send(bytes)
                        true
                    } else false
                } catch (_: Exception) {
                    false
                }

                override fun close(code: Int, reason: String) {
                    try {
                        conn.close(code, reason)
                    } catch (_: Exception) {
                    }
                }
            }

            val session = SendspinSession(
                link = link,
                config = config,
                audioSink = audioSink,
                callbacks = this@SendspinClientManager,
                scope = scope,
                flacSupported = flacSupported,
                routeKeyProvider = routeKeyProvider,
            )
            provisionalSessions[conn] = session
            session.start()
        }

        override fun onMessage(conn: JavaWs, message: String) {
            provisionalSessions[conn]?.onTextMessage(message)
        }

        override fun onMessage(conn: JavaWs, message: ByteBuffer) {
            val bytes = ByteArray(message.remaining())
            message.get(bytes)
            provisionalSessions[conn]?.onBinaryMessage(bytes)
        }

        override fun onClose(conn: JavaWs, code: Int, reason: String, remote: Boolean) {
            val session = provisionalSessions.remove(conn)
            session?.onClosedByPeer("Closed ($code): $reason")
        }

        override fun onError(conn: JavaWs?, ex: Exception) {
            Log.w(TAG, "WebSocket server error: ${ex.message}")
            if (conn != null) {
                provisionalSessions.remove(conn)?.onClosedByPeer("Error: ${ex.message}")
            }
        }

        override fun onStart() {
            Log.i(TAG, "Sendspin server listening on port $port at $SENDSPIN_PATH")
        }
    }

    private fun registerMdnsService(port: Int) {
        val manager = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = config.clientName
            serviceType = "_sendspin._tcp."
            setPort(port)
            setAttribute("path", SENDSPIN_PATH)
            setAttribute("name", config.clientName)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered: ${serviceInfo.serviceName} on port $port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registerService error", e)
        }
    }

    private fun unregisterMdnsService() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager?.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    // --- Client-initiated mode (optional fallback) ---

    private fun startClientInitiatedMode() {
        val manual = config.manualServerUrl
        if (manual.isBlank()) {
            startMdnsServerDiscovery()
        }
        clientJob = scope.launch {
            var backoffMs = 1_000L
            while (isActive && isStarted && config.connectionMode == ConnectionMode.CLIENT_INITIATED) {
                val targetUrl = config.manualServerUrl.ifBlank { discoveredServerUrl }
                if (targetUrl.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(connection = ConnectionUiState.Connecting("Discovering Sendspin server…"))
                    }
                    delay(1_500L)
                    continue
                }
                _uiState.update {
                    it.copy(connection = ConnectionUiState.Connecting(targetUrl))
                }
                val closedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
                connectClientWebSocket(targetUrl) {
                    closedSignal.complete(Unit)
                }
                closedSignal.await()
                if (!isActive) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(10_000L)
            }
        }
    }

    private fun connectClientWebSocket(url: String, onDone: () -> Unit) {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            _uiState.update { it.copy(connection = ConnectionUiState.Error("Invalid URL: $url")) }
            onDone()
            return
        }

        var sessionRef: SendspinSession? = null
        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val link = object : RawWebSocketLink {
                    override fun sendText(text: String): Boolean = webSocket.send(text)
                    override fun sendBinary(bytes: ByteArray): Boolean = webSocket.send(bytes.toByteString())
                    override fun close(code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                }
                val session = SendspinSession(
                    link = link,
                    config = config,
                    audioSink = audioSink,
                    callbacks = this@SendspinClientManager,
                    scope = scope,
                    flacSupported = flacSupported,
                    routeKeyProvider = routeKeyProvider,
                )
                sessionRef = session
                session.start()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                sessionRef?.onTextMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                sessionRef?.onBinaryMessage(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                sessionRef?.onClosedByPeer("Closed ($code): $reason")
                onDone()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                sessionRef?.onClosedByPeer("Failure: ${t.message}")
                onDone()
            }
        })
        activeClientWebSocket = ws
    }

    private fun startMdnsServerDiscovery() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("_sendspin-server")) {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            if (info.host.isLoopbackAddress || info.host.isAnyLocalAddress) return
                            val pathBytes = info.attributes["path"]
                            val path = pathBytes?.decodeToString()?.takeIf { it.startsWith("/") } ?: SENDSPIN_PATH
                            discoveredServerUrl = "ws://$host:${info.port}$path"
                        }
                    })
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        try {
            manager.discoverServices("_sendspin-server._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS discoverServices error", e)
        }
    }

    private fun stopMdnsDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }

    // --- SessionCallbacks (Multi-server admission per connection.md) ---

    override fun onArbitrateActivation(
        session: SendspinSession,
        serverId: String,
        activities: Set<String>,
        hasPairingAttemptInProgress: Boolean,
    ): Boolean {
        val displaced: SendspinSession?
        synchronized(sessionLock) {
            val current = admittedSession
            if (current == null || current === session) {
                admittedSession = session
                return true
            }

            // Same server_id on provisional connection always wins against existing admitted connection
            if (current.serverId == serverId) {
                displaced = current
                admittedSession = session
            } else if (current.hasPairingAttemptInProgress) {
                // Spec exception: connection with pairing attempt in progress is never displaced
                return false
            } else {
                val incomingRank = activityRank(activities)
                val currentRank = activityRank(current.activities)
                val wins = when {
                    incomingRank > currentRank -> true
                    incomingRank < currentRank -> false
                    incomingRank == 0 -> {
                        val lastPb = config.lastPlaybackServerId
                        serverId == lastPb && current.serverId != lastPb
                    }
                    else -> true
                }
                if (!wins) return false
                displaced = current
                admittedSession = session
            }
        }

        displaced?.sendGoodbyeAndClose("another_server")
        return true
    }

    private fun activityRank(activities: Set<String>): Int = when {
        "playback" in activities -> 2
        "pairing" in activities -> 1
        else -> 0
    }

    private fun currentServerTimeUs(): Long? {
        val session = admittedSession ?: return null
        return if (session.timeFilter.isReady) {
            session.timeFilter.computeServerTime(System.nanoTime() / 1_000L)
        } else null
    }

    override fun onSessionStateUpdated(session: SendspinSession) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        _uiState.update {
            it.copy(
                pairedServerCount = config.getPairingRecords().size,
                isPlaying = session.isPlaying,
                connection = ConnectionUiState.Connected(
                    serverName = session.serverName,
                    isPaired = session.isPaired,
                    groupName = session.groupName,
                    isPlaying = session.isPlaying,
                ),
            )
        }
    }

    override fun onMetadataUpdated(session: SendspinSession, metadata: TrackMetadata?) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        _uiState.update { it.copy(metadata = metadata) }
    }

    override fun onArtworkUpdated(session: SendspinSession, bytes: ByteArray?) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        _uiState.update {
            it.copy(
                artworkBytes = bytes,
                artworkVersion = it.artworkVersion + 1L,
            )
        }
    }

    override fun onPairingOverlayChanged(
        session: SendspinSession,
        overlay: PairingOverlayState,
        outChannelHeld: Boolean,
    ) {
        _uiState.update {
            it.copy(
                pairingOverlay = overlay,
                outChannelHeld = outChannelHeld,
            )
        }
    }

    override fun onClientNameChanged(newName: String) {
        _uiState.update { it.copy(clientName = newName) }
        if (config.connectionMode == ConnectionMode.SERVER_INITIATED && isStarted) {
            unregisterMdnsService()
            registerMdnsService(config.listenPort)
        }
    }

    override fun onPlaybackStarted(session: SendspinSession) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        onPlaybackStartedCallback()
    }

    override fun onVolumeOrMuteChanged(session: SendspinSession, volume: Int, muted: Boolean) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        _uiState.update { current ->
            val nextId = (current.volumeToast?.eventId ?: 0L) + 1L
            current.copy(volumeToast = VolumeToastEvent(volume = volume, muted = muted, eventId = nextId))
        }
    }

    override fun onDiagnosticsUpdated(session: SendspinSession, diagnostics: DiagnosticsSnapshot) {
        synchronized(sessionLock) {
            if (admittedSession !== session) return
        }
        _uiState.update { it.copy(diagnostics = diagnostics) }
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scheduleNetworkRecovery(reason = "available")
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                scheduleNetworkRecovery(reason = "link_changed")
            }

            override fun onLost(network: Network) {
                networkWasLost = true
            }
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            connectivityManager?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun scheduleNetworkRecovery(reason: String) {
        if (!isStarted) return
        networkRecoveryJob?.cancel()
        networkRecoveryJob = scope.launch {
            delay(1_500L)
            if (!isStarted) return@launch
            val newIp = resolveLocalIpv4()
            val ipChanged = newIp != "0.0.0.0" && newIp != lastKnownIp
            val recovered = networkWasLost && newIp != "0.0.0.0"
            if (!ipChanged && !recovered) return@launch

            Log.i(TAG, "Network recovery ($reason): $lastKnownIp -> $newIp")
            lastKnownIp = newIp
            networkWasLost = false

            when (config.connectionMode) {
                ConnectionMode.SERVER_INITIATED -> {
                    // Refresh mDNS advertisement & displayed IP without disrupting an already healthy session
                    unregisterMdnsService()
                    registerMdnsService(config.listenPort)
                    val isConnected = synchronized(sessionLock) { admittedSession != null }
                    if (!isConnected) {
                        _uiState.update {
                            it.copy(connection = ConnectionUiState.WaitingForServer(newIp, config.listenPort))
                        }
                    }
                }
                ConnectionMode.CLIENT_INITIATED -> {
                    val isConnected = synchronized(sessionLock) { admittedSession != null }
                    if (!isConnected) {
                        stopMdnsDiscovery()
                        clientJob?.cancel()
                        clientJob = null
                        startClientInitiatedMode()
                    }
                }
            }
        }
    }

    override fun onSessionClosed(session: SendspinSession, reason: String) {
        val wasAdmitted: Boolean
        synchronized(sessionLock) {
            wasAdmitted = (admittedSession === session)
            if (wasAdmitted) {
                admittedSession = null
            }
        }
        if (wasAdmitted) {
            refreshMetadataAndUiOnDisconnect()
        }
    }

    private fun refreshMetadataAndUiOnDisconnect() {
        val conn = when (config.connectionMode) {
            ConnectionMode.SERVER_INITIATED -> ConnectionUiState.WaitingForServer(
                localIp = resolveLocalIpv4(),
                port = config.listenPort,
            )
            ConnectionMode.CLIENT_INITIATED -> ConnectionUiState.Connecting(
                target = config.manualServerUrl.ifBlank { "Discovering Sendspin server…" },
            )
        }
        _uiState.update {
            it.copy(
                connection = conn,
                metadata = null,
                artworkBytes = null,
                isPlaying = false,
                pairingOverlay = PairingOverlayState.Hidden,
                outChannelHeld = false,
            )
        }
    }

    private fun buildInitialUiState(): SendspinUiState {
        val route = routeKeyProvider()
        return SendspinUiState(
            clientName = config.clientName,
            connectionMode = config.connectionMode,
            listenPort = config.listenPort,
            manualServerUrl = config.manualServerUrl,
            unpairedAccessEnabled = config.unpairedAccessEnabled,
            blurredBackdropEnabled = config.blurredBackdropEnabled,
            showTimeRemaining = config.showTimeRemaining,
            pairedServerCount = config.getPairingRecords().size,
            pairingToken = config.pairingToken,
            connection = ConnectionUiState.WaitingForServer(resolveLocalIpv4(), config.listenPort),
            diagnostics = DiagnosticsSnapshot(
                audioRoute = route,
                outputDelayMs = config.getOutputDelayMs(route),
            ),
            serverTimeProvider = stableServerTimeProvider,
        )
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("sendspin_mdns")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun resolveLocalIpv4(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
            "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    companion object {
        private const val TAG = "SendspinClientManager"
        const val SENDSPIN_PATH = "/sendspin"
    }
}
