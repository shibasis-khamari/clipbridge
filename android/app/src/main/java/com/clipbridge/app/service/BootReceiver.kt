package com.clipbridge.app.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.data.SecurePrefs

/**
 * Restarts [ClipBridgeService] after device boot when the phone has already been paired.
 */
class BootReceiver internal constructor(
    private val isPairedProvider: (Context) -> Boolean
) : BroadcastReceiver() {
    constructor() : this(
        isPairedProvider = { ctx ->
            try {
                SecurePrefs(ctx).getPairingPayload() != null
            } catch (_: Exception) {
                false
            }
        }
    )

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        if (!isPairedProvider(context)) {
            return
        }

        val serviceIntent = Intent(context, ClipBridgeService::class.java)
            .setAction(ClipBridgeService.ACTION_START)

        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            DiagnosticLog().warn("Boot FGS start blocked by Android: ${e.message ?: "not allowed"}")
        } catch (e: Exception) {
            DiagnosticLog().warn("Boot FGS start failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
