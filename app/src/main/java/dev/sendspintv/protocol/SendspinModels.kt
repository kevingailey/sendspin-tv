package dev.sendspintv.protocol

import dev.sendspintv.crypto.ConnectionMode

data class TrackProgress(
    val trackProgressMs: Long,
    val trackDurationMs: Long,
    val playbackSpeed: Int, // multiplier * 1000 (1000 = 1.0x, 0 = paused)
)

data class TrackMetadata(
    val timestampUs: Long,
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val year: Int? = null,
    val track: Int? = null,
    val progress: TrackProgress? = null,
) {
    /** Best display string for artist/podcast show (Audiobookshelf podcasts often populate album or albumArtist). */
    val displayArtist: String
        get() = artist?.takeIf { it.isNotBlank() }
            ?: albumArtist?.takeIf { it.isNotBlank() }
            ?: album?.takeIf { it.isNotBlank() }
            ?: ""

    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() } ?: ""

    fun computeProgressMs(currentServerTimeUs: Long): Long? {
        val p = progress ?: return null
        val elapsedUs = currentServerTimeUs - timestampUs
        val calculated = p.trackProgressMs + (elapsedUs.toDouble() * p.playbackSpeed.toDouble() / 1_000_000.0).toLong()
        return if (p.trackDurationMs > 0L) {
            calculated.coerceIn(0L, p.trackDurationMs)
        } else {
            calculated.coerceAtLeast(0L)
        }
    }
}

data class AudioStreamConfig(
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
    val codecHeader: ByteArray? = null,
)

data class AudioChunk(
    val timestampUs: Long,
    val sendAheadUs: Long,
    val arrivalClientUs: Long,
    val data: ByteArray,
    val format: AudioStreamConfig? = null,
)

sealed interface ConnectionUiState {
    data class WaitingForServer(val localIp: String, val port: Int) : ConnectionUiState
    data class Connecting(val target: String) : ConnectionUiState
    data class Connected(
        val serverName: String,
        val isPaired: Boolean,
        val groupName: String = "",
        val isPlaying: Boolean = false,
    ) : ConnectionUiState
    data class Error(val message: String) : ConnectionUiState
}

sealed interface PairingOverlayState {
    data object Hidden : PairingOverlayState
    data class WaitingForGesture(val serverName: String) : PairingOverlayState
    data class ShowingCode(
        val serverName: String,
        val formattedCode: String,
        val round: Int,
    ) : PairingOverlayState
    data class ShowingQrCode(
        val serverName: String,
        val token: String,
        val round: Int,
    ) : PairingOverlayState
    data class WaitingWindowOpen(val remainingSeconds: Int) : PairingOverlayState
}

data class DiagnosticsSnapshot(
    val activeCodec: String = "Idle",
    val clockUncertaintyMs: Double? = null,
    val minBufferMs: Int = SendspinSession.MIN_BUFFER_MS,
    val audioRoute: String = "default",
    val outputDelayMs: Int = 0,
)

data class VolumeToastEvent(
    val volume: Int,
    val muted: Boolean,
    val eventId: Long,
)

data class SendspinUiState(
    val clientName: String = "Sendspin TV",
    val connectionMode: ConnectionMode = ConnectionMode.SERVER_INITIATED,
    val listenPort: Int = 8928,
    val manualServerUrl: String = "",
    val unpairedAccessEnabled: Boolean = true,
    val blurredBackdropEnabled: Boolean = true,
    val showTimeRemaining: Boolean = false,
    val pairedServerCount: Int = 0,
    val pairingToken: String = "",
    val connection: ConnectionUiState = ConnectionUiState.WaitingForServer("...", 8928),
    val metadata: TrackMetadata? = null,
    val artworkBytes: ByteArray? = null,
    val artworkVersion: Long = 0L,
    val isPlaying: Boolean = false,
    val volumeToast: VolumeToastEvent? = null,
    val diagnostics: DiagnosticsSnapshot = DiagnosticsSnapshot(),
    val pairingOverlay: PairingOverlayState = PairingOverlayState.Hidden,
    val outChannelHeld: Boolean = false,
    val serverTimeProvider: () -> Long? = { null },
)
