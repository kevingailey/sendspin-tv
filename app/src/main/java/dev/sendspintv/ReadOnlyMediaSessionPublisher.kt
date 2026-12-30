package dev.sendspintv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import dev.sendspintv.protocol.SendspinUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Publishes read-only Now Playing metadata and playback state to Android's system [MediaSession]
 * so Home Assistant's Android TV integration, HDMI-CEC, and ADB can observe what is playing
 * without adding any on-screen controls or handling remote transport commands locally.
 */
class ReadOnlyMediaSessionPublisher(
    context: Context,
    private val uiStateFlow: StateFlow<SendspinUiState>,
    private val scope: CoroutineScope,
) {
    private val mediaSession: MediaSession = MediaSession(context, "SendspinTV").apply {
        // Read-only: all transport controls come from the Sendspin server
        setCallback(null)
    }

    private var collectJob: Job? = null
    private var lastArtworkVersion: Long = -1L
    private var cachedArtworkBitmap: Bitmap? = null

    fun start() {
        if (collectJob != null) return
        collectJob = scope.launch(Dispatchers.Default) {
            uiStateFlow.collectLatest { state ->
                publish(state)
            }
        }
    }

    fun release() {
        collectJob?.cancel()
        collectJob = null
        cachedArtworkBitmap?.recycle()
        cachedArtworkBitmap = null
        try {
            mediaSession.isActive = false
            mediaSession.release()
        } catch (_: Exception) {
        }
    }

    private fun publish(state: SendspinUiState) {
        val meta = state.metadata
        val hasMedia = meta != null &&
            (meta.displayTitle.isNotEmpty() || meta.displayArtist.isNotEmpty() || state.artworkBytes != null)

        if (!hasMedia && !state.isPlaying) {
            mediaSession.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(0L)
                    .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                    .build()
            )
            mediaSession.setMetadata(null)
            mediaSession.isActive = false
            return
        }

        // Decode & downsample artwork to <= 512px for safe Binder IPC (avoids TransactionTooLargeException)
        if (state.artworkVersion != lastArtworkVersion) {
            lastArtworkVersion = state.artworkVersion
            val old = cachedArtworkBitmap
            cachedArtworkBitmap = decodeSmallBitmap(state.artworkBytes)
            if (old != null && old !== cachedArtworkBitmap) {
                old.recycle()
            }
        }

        val metadataBuilder = MediaMetadata.Builder()
        if (meta != null) {
            if (meta.displayTitle.isNotEmpty()) {
                metadataBuilder.putString(MediaMetadata.METADATA_KEY_TITLE, meta.displayTitle)
            }
            if (meta.displayArtist.isNotEmpty()) {
                metadataBuilder.putString(MediaMetadata.METADATA_KEY_ARTIST, meta.displayArtist)
            }
            val album = meta.album?.takeIf { it.isNotBlank() }
            if (album != null) {
                metadataBuilder.putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            }
            val durationMs = meta.progress?.trackDurationMs ?: 0L
            if (durationMs > 0L) {
                metadataBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            }
        }
        cachedArtworkBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
            }
        }

        val progress = meta?.progress
        val speedFloat = (progress?.playbackSpeed ?: if (state.isPlaying) 1000 else 0) / 1000f
        val serverNow = state.serverTimeProvider()
        val positionMs = when {
            meta != null && serverNow != null -> meta.computeProgressMs(serverNow) ?: 0L
            progress != null -> progress.trackProgressMs
            else -> 0L
        }
        val pbState = when {
            state.isPlaying && speedFloat > 0f -> PlaybackState.STATE_PLAYING
            hasMedia -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }

        try {
            mediaSession.isActive = true
            mediaSession.setMetadata(metadataBuilder.build())
            mediaSession.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(0L)
                    .setState(pbState, positionMs, if (pbState == PlaybackState.STATE_PLAYING) speedFloat else 0f)
                    .build()
            )
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession update failed: ${e.message}")
        }
    }

    private fun decodeSmallBitmap(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > MAX_IPC_ART_PX) {
                sampleSize = sampleSize shl 1
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "ReadOnlyMediaSession"
        private const val MAX_IPC_ART_PX = 512
    }
}
