package dev.sendspintv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sendspintv.protocol.PairingOverlayState
import dev.sendspintv.protocol.SendspinUiState
import dev.sendspintv.ui.SendspinTvScreen
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private var boundService by mutableStateOf<SendspinService?>(null)
    private var isServiceBound = false
    private val fallbackState = MutableStateFlow(SendspinUiState())

    private var showAppLauncher by mutableStateOf(false)
    private var showSetup by mutableStateOf(false)
    private var screenBlackout by mutableStateOf(false)
    private var lastInteractionAtMs by mutableLongStateOf(System.currentTimeMillis())
    private var centerKeyDownTimeMs = 0L

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as? SendspinService.LocalBinder)?.getService() ?: return
            boundService = service
            service.onActivityForegrounded()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            boundService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep TV display awake and allow automatic screen wake when playback starts
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        configureImmersiveFullscreen()

        // Ensure persistent SendspinService is started and bind to observe live state
        val serviceIntent = Intent(this, SendspinService::class.java)
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (_: Exception) {
            startService(serviceIntent)
        }
        isServiceBound = bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        // Back dismisses active overlays/pairing, or toggles the minimal App Launcher + Settings overlay
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })

        setContent {
            val service = boundService
            val stateFlow = service?.uiState ?: fallbackState
            val uiState by stateFlow.collectAsStateWithLifecycle()

            SendspinTvScreen(
                state = uiState,
                showAppLauncher = showAppLauncher,
                showSetup = showSetup,
                screenBlackout = screenBlackout,
                lastInteractionAtMs = lastInteractionAtMs,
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
                onSaveSettings = { name, mode, port, url, unpaired, blurredBg, showRemaining ->
                    boundService?.clientManager?.applySettings(
                        clientName = name,
                        connectionMode = mode,
                        listenPort = port,
                        manualServerUrl = url,
                        unpairedAccessEnabled = unpaired,
                        blurredBackdropEnabled = blurredBg,
                        showTimeRemaining = showRemaining,
                    )
                },
                onOpenPairingWindow = { boundService?.clientManager?.openPairingWindow() },
                onClearPairings = { boundService?.clientManager?.clearAllPairings() },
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // When SendspinService brings MainActivity back for playback, return cleanly to Now Playing
        showAppLauncher = false
        showSetup = false
        screenBlackout = false
        lastInteractionAtMs = System.currentTimeMillis()
    }

    override fun onResume() {
        super.onResume()
        configureImmersiveFullscreen()
        screenBlackout = false
        lastInteractionAtMs = System.currentTimeMillis()
        boundService?.onActivityForegrounded()
    }

    override fun onPause() {
        boundService?.onActivityBackgrounded()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            configureImmersiveFullscreen()
        }
    }

    override fun onDestroy() {
        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            isServiceBound = false
        }
        boundService = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        lastInteractionAtMs = System.currentTimeMillis()
        if (screenBlackout) {
            if (event.repeatCount == 0) {
                screenBlackout = false
            }
            return true
        }
        val state = boundService?.uiState?.value ?: return super.onKeyDown(keyCode, event)

        if (!showSetup && !showAppLauncher &&
            !state.outChannelHeld &&
            state.pairingOverlay == PairingOverlayState.Hidden &&
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            event.repeatCount == 0 &&
            state.metadata != null
        ) {
            // Night-mode screen-off listening: pure black display while audio continues
            screenBlackout = true
            return true
        }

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
                boundService?.clientManager?.openPairingWindow()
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
        val state = boundService?.uiState?.value ?: return
        when {
            showSetup -> showSetup = false
            state.pairingOverlay != PairingOverlayState.Hidden -> boundService?.clientManager?.cancelPairing()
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
}
