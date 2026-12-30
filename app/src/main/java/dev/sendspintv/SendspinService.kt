package dev.sendspintv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.sendspintv.audio.AudioRouteMonitor
import dev.sendspintv.audio.SyncAudioPlayer
import dev.sendspintv.crypto.AndroidConfigStore
import dev.sendspintv.protocol.SendspinClientManager
import dev.sendspintv.protocol.SendspinUiState
import dev.sendspintv.update.OtaUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow

/**
 * Persistent foreground service that owns the Sendspin WebSocket listener, mDNS advertisement,
 * audio route monitor, and synchronized AudioTrack player so the TV box stays always discoverable
 * and snaps back to the foreground automatically when Music Assistant starts playback.
 */
class SendspinService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SendspinService = this@SendspinService
    }

    private val binder = LocalBinder()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var configStore: AndroidConfigStore
    private lateinit var routeMonitor: AudioRouteMonitor
    private lateinit var audioPlayer: SyncAudioPlayer
    private lateinit var mediaSessionPublisher: ReadOnlyMediaSessionPublisher
    lateinit var clientManager: SendspinClientManager
        private set

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var powerManager: PowerManager? = null

    val uiState: StateFlow<SendspinUiState>
        get() = clientManager.uiState

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        startForegroundCompat()

        powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        configStore = AndroidConfigStore(applicationContext)
        OtaUpdater(applicationContext).cleanupCachedUpdates()

        routeMonitor = AudioRouteMonitor(applicationContext) { routeKey ->
            Log.i(TAG, "Audio output route changed to: $routeKey")
            clientManager.onAudioRouteChanged(routeKey)
        }

        audioPlayer = SyncAudioPlayer(
            onRoutedDeviceChanged = { device ->
                routeMonitor.onTrackRoutedDevice(device)
            },
        )

        clientManager = SendspinClientManager(
            context = applicationContext,
            config = configStore,
            audioSink = audioPlayer,
            routeKeyProvider = { routeMonitor.currentRouteKey },
            onPlaybackStartedCallback = ::onRemotePlaybackStarted,
        )

        setupAudioFocus()
        routeMonitor.start()
        clientManager.start()
        mediaSessionPublisher = ReadOnlyMediaSessionPublisher(
            context = applicationContext,
            uiStateFlow = clientManager.uiState,
            scope = serviceScope,
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mediaSessionPublisher.release()
        serviceScope.cancel()
        abandonAudioFocus()
        routeMonitor.stop()
        clientManager.destroy()
        audioPlayer.release()
        super.onDestroy()
    }

    fun onActivityForegrounded() {
        isActivityVisible = true
        requestAudioFocus()
        clientManager.setAvailable(true)
    }

    fun onActivityBackgrounded() {
        isActivityVisible = false
    }

    private fun onRemotePlaybackStarted() {
        requestAudioFocus()
        clientManager.setAvailable(true)
        wakeScreenBriefly()

        if (!isActivityVisible) {
            try {
                val launchIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
                startActivity(launchIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not auto-foreground MainActivity: ${e.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly() {
        val pm = powerManager ?: return
        try {
            val wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "sendspintv:playback_wake",
            )
            wakeLock.acquire(5_000L)
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire skipped: ${e.message}")
        }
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

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sendspin TV Service",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.message}")
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sendspin TV")
            .setContentText("Ready to receive audio")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    companion object {
        private const val TAG = "SendspinService"
        private const val CHANNEL_ID = "sendspin_tv_playback"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isActivityVisible: Boolean = false
            private set
    }
}
