package dev.sendspintv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Starts [SendspinService] automatically at boot so the TV box is immediately discoverable
 * by Music Assistant even if Sendspin TV is not currently the active Home launcher.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, SendspinService::class.java),
                )
            } catch (_: Exception) {
            }
        }
    }
}
