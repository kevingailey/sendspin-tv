package dev.sendspintv

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sendspintv.audio.SyncAudioPlayer
import dev.sendspintv.crypto.AndroidConfigStore
import dev.sendspintv.protocol.PairingOverlayState
import dev.sendspintv.protocol.SendspinClientManager
import dev.sendspintv.ui.SendspinTvScreen

class MainActivity : ComponentActivity() {

    private lateinit var configStore: AndroidConfigStore
    private lateinit var audioPlayer: SyncAudioPlayer
    private lateinit var clientManager: SendspinClientManager

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var showAppLauncher by mutableStateOf(false)
    private var showSetup by mutableStateOf(false)
    private var centerKeyDownTimeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep TV display awake while Sendspin TV channel is open
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        configureImmersiveFullscreen()

        configStore = AndroidConfigStore(applicationContext)
        audioPlayer = SyncAudioPlayer()
        clientManager = SendspinClientManager(
            context = applicationContext,
            config = configStore,
            audioSink = audioPlayer,
        )

        setupAudioFocus()
        clientManager.start()

        // Back dismisses active overlays/pairing, or toggles the minimal App Launcher + Settings overlay
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })

        setContent {
            val uiState by clientManager.uiState.collectAsStateWithLifecycle()
            SendspinTvScreen(
                state = uiState,
                showAppLauncher = showAppLauncher,
                showSetup = showSetup,
                onLaunchApp = { app ->
                    showAppLauncher = false
                    try {
                        startActivity(app.launchIntent)
                    } catch (_: Exception) {
                    }
                },
                onOpenSetupFromLauncher = {
                    showAppLauncher = false
                    showSetup = true
                },
                onDismissSetup = { showSetup = false },
                onSaveSettings = { name, mode, port, url, unpaired ->
                    clientManager.applySettings(
                        clientName = name,
                        connectionMode = mode,
                        listenPort = port,
                        manualServerUrl = url,
                        unpairedAccessEnabled = unpaired,
                    )
                },
                onOpenPairingWindow = { clientManager.openPairingWindow() },
                onClearPairings = { clientManager.clearAllPairings() },
                onOpenAndroidSettings = {
                    showAppLauncher = false
                    showSetup = false
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (_: Exception) {
                    }
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        configureImmersiveFullscreen()
        requestAudioFocus()
        clientManager.setAvailable(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            configureImmersiveFullscreen()
        }
    }

    override fun onDestroy() {
        abandonAudioFocus()
        clientManager.destroy()
        audioPlayer.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val state = clientManager.uiState.value

        if (keyCode == KeyEvent.KEYCODE_MENU ||
            keyCode == KeyEvent.KEYCODE_SETTINGS ||
            keyCode == KeyEvent.KEYCODE_INFO
        ) {
            if (!state.outChannelHeld) {
                showAppLauncher = false
                showSetup = !showSetup
                return true
            }
        }

        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.repeatCount == 0) {
                handleBackAction()
            }
            return true
        }

        if (!showSetup && !showAppLauncher &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            if (state.pairingOverlay is PairingOverlayState.WaitingForGesture) {
                // Explicit operator gesture opens the pairing window per Sendspin spec
                clientManager.openPairingWindow()
                return true
            }
            if (event.repeatCount == 0) {
                centerKeyDownTimeMs = System.currentTimeMillis()
                // When idle (nothing playing yet), short press OK opens setup right away
                if (state.metadata == null && !state.outChannelHeld) {
                    showSetup = true
                    return true
                }
            } else if (!state.outChannelHeld && System.currentTimeMillis() - centerKeyDownTimeMs >= 700L) {
                // During playback, long-press OK opens setup without cluttering screen
                showSetup = true
                return true
            }
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun handleBackAction() {
        val state = clientManager.uiState.value
        when {
            showSetup -> showSetup = false
            state.pairingOverlay != PairingOverlayState.Hidden -> clientManager.cancelPairing()
            showAppLauncher -> showAppLauncher = false
            !state.outChannelHeld -> showAppLauncher = true
        }
    }

    private fun configureImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun setupAudioFocus() {
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS -> clientManager.setAvailable(false)
                    AudioManager.AUDIOFOCUS_GAIN -> clientManager.setAvailable(true)
                }
            }
            .build()
    }

    private fun requestAudioFocus() {
        val req = audioFocusRequest ?: return
        try {
            audioManager?.requestAudioFocus(req)
        } catch (_: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        val req = audioFocusRequest ?: return
        try {
            audioManager?.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
        }
    }
}
