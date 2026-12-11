package com.goldsky.ssp.aegis.wash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.goldsky.ssp.feature.wash.MainActivity

/**
 * BroadcastReceiver that listens for system boot complete event.
 * Automatically launches MainActivity, locking the terminal into Kiosk mode.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Another of our apps is this terminal's kiosk (it changed jobs, Wash left installed): stay out of its way.
            com.goldsky.ssp.payment.DeviceRepository.anotherAppIsKiosk(context)?.let {
                Log.i("BootReceiver", "$it is the kiosk here, not launching Wash")
                return
            }
            Log.i("BootReceiver", "System Boot Completed. Launching SSP Carwash app...")
            val activityIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(activityIntent)
        }
    }
}
