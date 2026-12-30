package dev.sendspintv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sendspintv.crypto.ConnectionMode
import dev.sendspintv.protocol.SendspinUiState

/**
 * Hidden on-demand D-Pad setup overlay (only opened via Menu / Settings / OK when idle).
 */
@Composable
fun SetupOverlay(
    state: SendspinUiState,
    onDismiss: () -> Unit,
    onSave: (
        clientName: String,
        connectionMode: ConnectionMode,
        listenPort: Int,
        manualServerUrl: String,
        unpairedAccessEnabled: Boolean,
        blurredBackdropEnabled: Boolean,
        showTimeRemaining: Boolean,
    ) -> Unit,
    onOpenPairingWindow: () -> Unit,
    onClearPairings: () -> Unit,
    onOpenAndroidSettings: () -> Unit,
) {
    var nameText by remember(state.clientName) { mutableStateOf(state.clientName) }
    var mode by remember(state.connectionMode) { mutableStateOf(state.connectionMode) }
    var portText by remember(state.listenPort) { mutableStateOf(state.listenPort.toString()) }
    var urlText by remember(state.manualServerUrl) { mutableStateOf(state.manualServerUrl) }
    var unpairedEnabled by remember(state.unpairedAccessEnabled) { mutableStateOf(state.unpairedAccessEnabled) }
    var blurredBackdrop by remember(state.blurredBackdropEnabled) { mutableStateOf(state.blurredBackdropEnabled) }
    var showRemaining by remember(state.showTimeRemaining) { mutableStateOf(state.showTimeRemaining) }

    val saveFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        saveFocus.requestFocus()
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color(0xFFF4F5F8),
        unfocusedTextColor = Color(0xFFD6DCE8),
        focusedBorderColor = Color(0xFF7EA6FF),
        unfocusedBorderColor = Color(0xFF2D3548),
        focusedLabelColor = Color(0xFF7EA6FF),
        unfocusedLabelColor = Color(0xFF8A94A8),
        cursorColor = Color(0xFF7EA6FF),
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xCC040508)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.68f)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF11141D))
                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp))
                .padding(32.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Sendspin TV Setup",
                color = Color(0xFFF4F5F8),
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
            )

            OutlinedTextField(
                value = nameText,
                onValueChange = { nameText = it },
                label = { Text("Player Name (shown in Music Assistant)") },
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Connection:",
                    color = Color(0xFFA0A8B8),
                    fontSize = 15.sp,
                )
                ModeChip(
                    label = "Auto (mDNS Listen)",
                    selected = mode == ConnectionMode.SERVER_INITIATED,
                    onClick = { mode = ConnectionMode.SERVER_INITIATED },
                )
                ModeChip(
                    label = "Connect to Server",
                    selected = mode == ConnectionMode.CLIENT_INITIATED,
                    onClick = { mode = ConnectionMode.CLIENT_INITIATED },
                )
            }

            if (mode == ConnectionMode.SERVER_INITIATED) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("Listen Port (default 8928)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(0.45f),
                )
            } else {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = { Text("Server URL (leave blank for mDNS, or ws://ip:8927/sendspin)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Allow Unpaired Access",
                        color = Color(0xFFF4F5F8),
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Lets Music Assistant approve & play immediately without pairing",
                        color = Color(0xFF7D8699),
                        fontSize = 13.sp,
                    )
                }
                Switch(
                    checked = unpairedEnabled,
                    onCheckedChange = { unpairedEnabled = it },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Blurred Art Background",
                        color = Color(0xFFF4F5F8),
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Full-bleed dimmed blurred cover art behind Now Playing",
                        color = Color(0xFF7D8699),
                        fontSize = 13.sp,
                    )
                }
                Switch(
                    checked = blurredBackdrop,
                    onCheckedChange = { blurredBackdrop = it },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Show Time Remaining",
                        color = Color(0xFFF4F5F8),
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Display -mm:ss time left instead of total episode length",
                        color = Color(0xFF7D8699),
                        fontSize = 13.sp,
                    )
                }
                Switch(
                    checked = showRemaining,
                    onCheckedChange = { showRemaining = it },
                )
            }

            // Live audio & clock diagnostics strip (invisible during playback)
            val diag = state.diagnostics
            val clockText = diag.clockUncertaintyMs?.let { "±%.1f ms".format(it) } ?: "Syncing…"
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0D14))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Diagnostics",
                    color = Color(0xFF9AA4B8),
                    fontSize = 13.sp,
                )
                Text(
                    text = "Codec: ${diag.activeCodec}   ·   Clock: $clockText   ·   Buffer: ${diag.minBufferMs} ms",
                    style = TextStyle(
                        color = Color(0xFFD0D9EA),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                )
                Text(
                    text = "Audio Route: ${diag.audioRoute}   ·   Output Delay: ${diag.outputDelayMs} ms",
                    style = TextStyle(
                        color = Color(0xFFB4C0D6),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                )
            }

            // Pairing controls & token
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0D14))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Paired servers: ${state.pairedServerCount}  ·  Pairing Token (SP:0)",
                    color = Color(0xFF9AA4B8),
                    fontSize = 13.sp,
                )
                Text(
                    text = state.pairingToken,
                    style = TextStyle(
                        color = Color(0xFFD0D9EA),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onOpenPairingWindow()
                        },
                    ) {
                        Text("Open Pairing Window", color = Color(0xFFD6E0F5))
                    }
                    if (state.pairedServerCount > 0) {
                        OutlinedButton(onClick = onClearPairings) {
                            Text("Clear Pairings", color = Color(0xFFFF9A9A))
                        }
                    }
                    OutlinedButton(onClick = onOpenAndroidSettings) {
                        Text("TV Settings", color = Color(0xFFA0A8B8))
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onDismiss) {
                        Text("Cancel", color = Color(0xFFA0A8B8))
                    }
                    Button(
                        onClick = {
                            val parsedPort = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: 8928
                            onSave(nameText, mode, parsedPort, urlText, unpairedEnabled, blurredBackdrop, showRemaining)
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF3A66CC),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.focusRequester(saveFocus),
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    if (selected) {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF2B4A8F),
                contentColor = Color.White,
            ),
        ) {
            Text(label, fontSize = 14.sp)
        }
    } else {
        OutlinedButton(onClick = onClick) {
            Text(label, color = Color(0xFFA0A8B8), fontSize = 14.sp)
        }
    }
}
