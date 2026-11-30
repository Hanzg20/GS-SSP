package com.goldsky.ssp.feature.retail.arke

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.UiLanguage

/**
 * Keeps [ArkeWatch] running while Ourea is behind another app or the screen is off, for a store
 * that takes online orders. Started by ArkeAlerts while Ourea is on screen (Android refuses it from
 * the background); declared in the app shell's manifest (type specialUse: no time limit, unlike
 * dataSync). Holds the CPU awake, or the refresh stops with the screen: the tablet is kept on power.
 * Android starts it again if it had to stop the app, but not after a force stop.
 */
class ArkeAlertService : Service() {
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Started again by Android without any screen: what ArkeOrderRepository needs.
        DeviceRepository.init(applicationContext)
        awake = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ourea:online-orders")?.apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ArkeWatch.ensureChannels(this)
            val note = NotificationCompat.Builder(this, ArkeWatch.CHANNEL_WATCH)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle(UiLanguage.wrap(this).getString(R.string.arke_watch_title))
                .setContentIntent(ArkeWatch.openIntent(this))
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTE_ID, note)
        } catch (e: Exception) {
            Log.e(TAG, "can't run in the background: ${e.message}") // Ourea still watches while it is open
            stopSelf()
            return START_NOT_STICKY
        }
        awake?.acquire()
        ArkeWatch.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        awake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ArkeAlertService"
        private const val NOTE_ID = 7100

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ArkeAlertService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "not started: ${e.message}") // tried again later, with Ourea on screen
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ArkeAlertService::class.java))
        }
    }
}
