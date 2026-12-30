package dev.sendspintv.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Tracks active audio output route (HDMI, Bluetooth, USB, Optical, Speaker) so Sendspin TV
 * can automatically persist and restore per-output `output_delay_ms` values across reboots
 * and route switches (spec: roles/player/v1.md#output-delay).
 */
class AudioRouteMonitor(
    context: Context,
    private val onRouteChanged: (routeKey: String) -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var currentRouteKey: String = DEFAULT_ROUTE_KEY
        private set

    private var callback: AudioDeviceCallback? = null

    fun start() {
        val am = audioManager ?: return
        currentRouteKey = detectPreferredOutputRoute(am)
        if (callback != null) return

        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshRoute()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshRoute()
            }
        }
        callback = cb
        try {
            am.registerAudioDeviceCallback(cb, mainHandler)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        try {
            audioManager?.unregisterAudioDeviceCallback(cb)
        } catch (_: Exception) {
        }
    }

    /** Called by SyncAudioPlayer when AudioTrack reports its actual routed device. */
    fun onTrackRoutedDevice(device: AudioDeviceInfo?) {
        val key = if (device != null) routeKeyForDevice(device) else return
        if (key != currentRouteKey) {
            currentRouteKey = key
            onRouteChanged(key)
        }
    }

    private fun refreshRoute() {
        val am = audioManager ?: return
        val newKey = detectPreferredOutputRoute(am)
        if (newKey != currentRouteKey) {
            currentRouteKey = newKey
            onRouteChanged(newKey)
        }
    }

    private fun detectPreferredOutputRoute(am: AudioManager): String {
        val outputs = try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            return DEFAULT_ROUTE_KEY
        }
        if (outputs.isEmpty()) return DEFAULT_ROUTE_KEY

        // Priority order matching typical Android TV audio routing:
        // Bluetooth A2DP / BLE -> USB audio -> HDMI eARC / ARC / HDMI -> Optical/SPDIF -> Line/Aux -> Built-in Speaker
        val ranked = outputs.sortedBy { priorityForType(it.type) }
        return routeKeyForDevice(ranked.first())
    }

    private fun priorityForType(type: Int): Int {
        if (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET) return 1
        return when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 1
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> 2
            AudioDeviceInfo.TYPE_HDMI_EARC -> 3
            AudioDeviceInfo.TYPE_HDMI_ARC -> 4
            AudioDeviceInfo.TYPE_HDMI -> 5
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> 6
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG -> 7
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 8
            else -> 99
        }
    }

    companion object {
        const val DEFAULT_ROUTE_KEY = "default"

        fun routeKeyForDevice(device: AudioDeviceInfo): String {
            val typeLabel = when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt"
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
                AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi_earc"
                AudioDeviceInfo.TYPE_HDMI_ARC -> "hdmi_arc"
                AudioDeviceInfo.TYPE_HDMI -> "hdmi"
                AudioDeviceInfo.TYPE_LINE_DIGITAL -> "optical"
                AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "analog"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                else -> "type_${device.type}"
            }
            val rawName = device.productName?.toString()?.trim().orEmpty()
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(32)
            return if (rawName.isNotEmpty() && (typeLabel == "bt" || typeLabel == "usb")) {
                "${typeLabel}_$rawName"
            } else {
                typeLabel
            }
        }
    }
}
