package dev.sendspintv.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sendspintv.protocol.ConnectionUiState
import dev.sendspintv.protocol.PairingOverlayState
import dev.sendspintv.protocol.SendspinUiState
import dev.sendspintv.protocol.TrackMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

private val BackgroundBase = Color(0xFF08090C)
private val DefaultAccent = Color(0xFF283655)
private val TextPrimary = Color(0xFFF4F5F8)
private val TextSecondary = Color(0xFFA0A8B8)
private val TextTime = Color(0xFFC6CEDE)
private val TextSubtle = Color(0xFF5A6375)
private const val IDLE_DIM_TIMEOUT_MS = 120_000L

@Composable
fun SendspinTvScreen(
    state: SendspinUiState,
    showAppLauncher: Boolean,
    showSetup: Boolean,
    lastInteractionAtMs: Long,
    onLaunchApp: (LaunchableApp) -> Unit,
    onOpenSetupFromLauncher: () -> Unit,
    onDismissSetup: () -> Unit,
    onSaveSettings: (
        clientName: String,
        connectionMode: dev.sendspintv.crypto.ConnectionMode,
        listenPort: Int,
        manualServerUrl: String,
        unpairedAccessEnabled: Boolean,
    ) -> Unit,
    onOpenPairingWindow: () -> Unit,
    onClearPairings: () -> Unit,
    onOpenAndroidSettings: () -> Unit,
) {
    // Decode artwork & extract calm ambient tint off the UI thread on Dispatchers.Default
    var artworkHolder by remember { mutableStateOf(DecodedArtwork(image = null, accentColor = DefaultAccent)) }
    LaunchedEffect(state.artworkVersion) {
        val rawBytes = state.artworkBytes
        artworkHolder = if (rawBytes == null || rawBytes.isEmpty()) {
            DecodedArtwork(image = null, accentColor = DefaultAccent)
        } else {
            withContext(Dispatchers.Default) {
                decodeArtworkWithAccent(rawBytes)
            }
        }
    }

    val metadata = state.metadata
    val showNowPlaying = metadata != null &&
        (metadata.displayTitle.isNotEmpty() || metadata.displayArtist.isNotEmpty() || artworkHolder.image != null)

    val isPureIdle = !showNowPlaying &&
        !state.isPlaying &&
        !showSetup &&
        !showAppLauncher &&
        !state.outChannelHeld &&
        state.pairingOverlay == PairingOverlayState.Hidden

    // Fade idle screen smoothly to pure black after 2 minutes of inactivity (OLED / dark-room friendly)
    var isIdleDimmed by remember { mutableStateOf(false) }
    LaunchedEffect(isPureIdle, lastInteractionAtMs) {
        isIdleDimmed = false
        if (isPureIdle) {
            delay(IDLE_DIM_TIMEOUT_MS)
            isIdleDimmed = true
        }
    }

    val idleVisibility by animateFloatAsState(
        targetValue = if (isIdleDimmed) 0f else 1f,
        animationSpec = tween(durationMillis = if (isIdleDimmed) 2_000 else 400),
        label = "idleDimAlpha",
    )

    val canvasBackground by animateColorAsState(
        targetValue = if (isIdleDimmed) Color.Black else BackgroundBase,
        animationSpec = tween(durationMillis = if (isIdleDimmed) 2_000 else 400),
        label = "canvasBg",
    )

    val animatedAccent by animateColorAsState(
        targetValue = if (state.outChannelHeld) DefaultAccent else artworkHolder.accentColor,
        animationSpec = tween(durationMillis = 900),
        label = "ambientAccent",
    )

    // Gentle OLED burn-in protection: GPU render-thread shift (±4 px), paused while idle-dimmed
    var burnInPhase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isIdleDimmed) {
        if (isIdleDimmed) return@LaunchedEffect
        while (true) {
            delay(15_000L)
            burnInPhase += 0.13f
        }
    }
    val shiftX = (cos(burnInPhase.toDouble()) * 4.0).toFloat()
    val shiftY = (sin(burnInPhase.toDouble()) * 3.0).toFloat()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBackground),
    ) {
        // Soft ambient radial glow behind the album art side (fades to zero when idle-dimmed)
        val glowScale = if (showNowPlaying || state.outChannelHeld) 1f else idleVisibility
        if (glowScale > 0.001f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            animatedAccent.copy(alpha = 0.28f * glowScale),
                            animatedAccent.copy(alpha = 0.08f * glowScale),
                            Color.Transparent,
                        ),
                        center = Offset(size.width * 0.28f, size.height * 0.50f),
                        radius = size.width * 0.65f,
                    )
                )
            }
        }

        // Spec out-channel hold: while pairing window or dynamic pairing code is active,
        // suspend all server-driven display output and show only pairing state.
        if (state.outChannelHeld) {
            PairingHoldScreen(overlay = state.pairingOverlay)
        } else {
            if (showNowPlaying) {
                NowPlayingContent(
                    metadata = metadata,
                    artworkVersion = state.artworkVersion,
                    artworkImage = artworkHolder.image,
                    serverTimeProvider = state.serverTimeProvider,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = shiftX
                            translationY = shiftY
                        },
                )
            } else if (idleVisibility > 0.001f) {
                IdleScreen(
                    clientName = state.clientName,
                    connection = state.connection,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = idleVisibility
                            translationX = shiftX
                            translationY = shiftY
                        },
                )
            }

            // Non-holding gesture prompt when server initiates dynamic pairing while window is closed
            if (state.pairingOverlay is PairingOverlayState.WaitingForGesture) {
                PairingGestureBanner(
                    serverName = state.pairingOverlay.serverName,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 36.dp),
                )
            }
        }

        if (showAppLauncher && !state.outChannelHeld) {
            AppLauncherOverlay(
                onLaunchApp = onLaunchApp,
                onOpenSendspinSetup = onOpenSetupFromLauncher,
                onOpenAndroidSettings = onOpenAndroidSettings,
            )
        }

        if (showSetup) {
            SetupOverlay(
                state = state,
                onDismiss = onDismissSetup,
                onSave = onSaveSettings,
                onOpenPairingWindow = onOpenPairingWindow,
                onClearPairings = onClearPairings,
                onOpenAndroidSettings = onOpenAndroidSettings,
            )
        }
    }
}

@Composable
private fun NowPlayingContent(
    metadata: TrackMetadata,
    artworkVersion: Long,
    artworkImage: ImageBitmap?,
    serverTimeProvider: () -> Long?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = 40.dp, vertical = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left: Near-fullscreen square album art (isolated from time-ticker recompositions)
        Box(
            modifier = Modifier
                .fillMaxHeight(0.96f)
                .aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = artworkVersion to artworkImage,
                animationSpec = tween(durationMillis = 500),
                label = "artworkCrossfade",
            ) { (_, bmp) ->
                val shape = RoundedCornerShape(18.dp)
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .shadow(28.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
                            .clip(shape)
                            .border(1.dp, Color.White.copy(alpha = 0.08f), shape),
                    )
                } else {
                    ArtworkPlaceholder(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(shape)
                            .background(Color(0xFF12151E))
                            .border(1.dp, Color.White.copy(alpha = 0.06f), shape),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(48.dp))

        // Right: Title, Artist, Time — pure minimal typography
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            if (metadata.displayTitle.isNotEmpty()) {
                Text(
                    text = metadata.displayTitle,
                    color = TextPrimary,
                    fontSize = 40.sp,
                    lineHeight = 48.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (metadata.displayArtist.isNotEmpty()) {
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = metadata.displayArtist,
                    color = TextSecondary,
                    fontSize = 25.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (metadata.progress != null) {
                Spacer(modifier = Modifier.height(40.dp))
                PlaybackTimeSection(
                    metadata = metadata,
                    serverTimeProvider = serverTimeProvider,
                )
            }
        }
    }
}

/**
 * Isolated progress & time composable so ticking only recomposes this tiny subtree
 * instead of recomposing album art, crossfade, title, and artist.
 */
@Composable
private fun PlaybackTimeSection(
    metadata: TrackMetadata,
    serverTimeProvider: () -> Long?,
) {
    val progress = metadata.progress ?: return
    val durationMs = progress.trackDurationMs
    val formattedDuration = remember(durationMs / 1_000L) { formatDuration(durationMs) }

    var currentProgressMs by remember(metadata) {
        mutableLongStateOf(progress.trackProgressMs)
    }

    LaunchedEffect(metadata) {
        fun computeNow(): Long {
            val serverNow = serverTimeProvider()
            return if (serverNow != null) {
                metadata.computeProgressMs(serverNow) ?: progress.trackProgressMs
            } else {
                progress.trackProgressMs
            }
        }

        currentProgressMs = computeNow()
        // When paused (playback_speed == 0), suspend without polling
        if (progress.playbackSpeed == 0) return@LaunchedEffect

        while (true) {
            delay(250L)
            currentProgressMs = computeNow()
        }
    }

    val elapsedSecond = currentProgressMs / 1_000L
    val formattedElapsed = remember(elapsedSecond) { formatDuration(elapsedSecond * 1_000L) }

    if (durationMs > 0L) {
        val fraction = (currentProgressMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.14f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0xFFEAF0FC).copy(alpha = 0.90f)),
            )
        }
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formattedElapsed,
                style = TextStyle(
                    color = TextTime,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            )
            Text(
                text = formattedDuration,
                style = TextStyle(
                    color = TextSecondary.copy(alpha = 0.8f),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Normal,
                    fontFeatureSettings = "tnum",
                ),
            )
        }
    } else {
        Text(
            text = formattedElapsed,
            style = TextStyle(
                color = TextTime,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun IdleScreen(
    clientName: String,
    connection: ConnectionUiState,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(horizontal = 72.dp, vertical = 48.dp),
    ) {
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ArtworkPlaceholder(modifier = Modifier.size(92.dp))
            Spacer(modifier = Modifier.height(28.dp))
            Text(
                text = clientName,
                color = TextPrimary.copy(alpha = 0.92f),
                fontSize = 30.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(10.dp))
            val statusLine = when (connection) {
                is ConnectionUiState.WaitingForServer ->
                    "Ready · ${connection.localIp}:${connection.port}"
                is ConnectionUiState.Connecting ->
                    connection.target
                is ConnectionUiState.Connected -> {
                    val suffix = if (connection.isPaired) "Paired" else "Connected"
                    "${connection.serverName} · $suffix"
                }
                is ConnectionUiState.Error ->
                    connection.message
            }
            Text(
                text = statusLine,
                color = TextSecondary.copy(alpha = 0.78f),
                fontSize = 18.sp,
                fontWeight = FontWeight.Normal,
            )
        }

        Text(
            text = "Press Back for apps & settings · OK for setup",
            color = TextSubtle,
            fontSize = 14.sp,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun PairingHoldScreen(overlay: PairingOverlayState) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BackgroundBase),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(64.dp),
        ) {
            when (overlay) {
                is PairingOverlayState.ShowingCode -> {
                    Text(
                        text = "Pair with ${overlay.serverName}",
                        color = TextSecondary,
                        fontSize = 24.sp,
                    )
                    Spacer(modifier = Modifier.height(28.dp))
                    Text(
                        text = overlay.formattedCode,
                        style = TextStyle(
                            color = TextPrimary,
                            fontSize = 84.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 10.sp,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Spacer(modifier = Modifier.height(28.dp))
                    Text(
                        text = "Enter this code on the server · Press Back to cancel",
                        color = TextSubtle,
                        fontSize = 18.sp,
                    )
                }
                is PairingOverlayState.WaitingWindowOpen -> {
                    val mins = overlay.remainingSeconds / 60
                    val secs = overlay.remainingSeconds % 60
                    Text(
                        text = "Pairing Window Open",
                        color = TextPrimary,
                        fontSize = 34.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "Start pairing from Music Assistant · %d:%02d remaining".format(mins, secs),
                        color = TextSecondary,
                        fontSize = 20.sp,
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = "Press Back to cancel",
                        color = TextSubtle,
                        fontSize = 16.sp,
                    )
                }
                else -> {
                    Text(
                        text = "Pairing…",
                        color = TextPrimary,
                        fontSize = 28.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingGestureBanner(
    serverName: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xE6151924))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
            .padding(horizontal = 28.dp, vertical = 16.dp),
    ) {
        Text(
            text = "$serverName wants to pair · Press OK on your remote to show the pairing code",
            color = TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun ArtworkPlaceholder(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize(0.55f)) {
            val r = size.minDimension / 2f
            drawCircle(
                color = Color.White.copy(alpha = 0.08f),
                radius = r,
                style = Stroke(width = 2.dp.toPx()),
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.14f),
                radius = r * 0.65f,
                style = Stroke(width = 2.dp.toPx()),
            )
            drawCircle(
                color = Color(0xFF7EA6FF).copy(alpha = 0.45f),
                radius = r * 0.28f,
                style = Stroke(width = 2.5.dp.toPx()),
            )
        }
    }
}

private data class DecodedArtwork(
    val image: ImageBitmap?,
    val accentColor: Color,
)

private fun decodeArtworkWithAccent(bytes: ByteArray?): DecodedArtwork {
    if (bytes == null || bytes.isEmpty()) {
        return DecodedArtwork(image = null, accentColor = DefaultAccent)
    }
    val bitmap = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    } ?: return DecodedArtwork(image = null, accentColor = DefaultAccent)

    val accent = extractCalmAccentColor(bitmap)
    return DecodedArtwork(image = bitmap.asImageBitmap(), accentColor = accent)
}

private fun extractCalmAccentColor(bitmap: Bitmap): Color {
    return try {
        val sample = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        val pixels = IntArray(256)
        sample.getPixels(pixels, 0, 16, 0, 0, 16, 16)
        if (sample !== bitmap) sample.recycle()

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0L
        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            // Skip near-black padding bars (spec pads non-square artwork with black)
            if (r + g + b < 36) continue
            rSum += r
            gSum += g
            bSum += b
            count++
        }
        if (count == 0L) DefaultAccent
        else Color(
            red = ((rSum / count) / 255f).coerceIn(0.08f, 0.85f),
            green = ((gSum / count) / 255f).coerceIn(0.08f, 0.85f),
            blue = ((bSum / count) / 255f).coerceIn(0.08f, 0.85f),
        )
    } catch (_: Exception) {
        DefaultAccent
    }
}

internal fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    val sb = StringBuilder(8)
    if (hours > 0L) {
        sb.append(hours).append(':')
        if (minutes < 10L) sb.append('0')
        sb.append(minutes).append(':')
    } else {
        sb.append(minutes).append(':')
    }
    if (seconds < 10L) sb.append('0')
    sb.append(seconds)
    return sb.toString()
}
