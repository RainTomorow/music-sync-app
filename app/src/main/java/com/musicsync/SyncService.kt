package com.musicsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SyncService : Service() {

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val CHANNEL_ID = "sync_channel"
    private val NOTIFICATION_ID = 1

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Music Sync Progress",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        
        val modeStr = intent.getStringExtra("MODE") ?: return START_NOT_STICKY
        val mode = SyncMode.valueOf(modeStr)
        val useSdCard = intent.getBooleanExtra("USE_SD", false)
        val sdCardUriStr = intent.getStringExtra("SD_URI")
        val sdCardUri = sdCardUriStr?.let { Uri.parse(it) }

        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), 
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val initialNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Music Sync")
            .setContentText("Starting sync...")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(pendingIntent)
            .setProgress(100, 0, true)
            .build()
        
        startForeground(NOTIFICATION_ID, initialNotification)
        SyncState.isSyncing.value = true
        
        serviceScope.launch {
            try {
                val notificationManager = getSystemService(NotificationManager::class.java)
                val builder = NotificationCompat.Builder(this@SyncService, CHANNEL_ID)
                    .setContentTitle("Music Sync")
                    .setSmallIcon(android.R.drawable.ic_popup_sync)
                    .setContentIntent(pendingIntent)
                    .setOngoing(true)

                syncMusic(this@SyncService, sdCardUri, useSdCard, mode) { status, percent ->
                    SyncState.logs.value = status
                    SyncState.progress.value = percent
                    
                    builder.setContentText(status)
                    if (percent > 0f) {
                        builder.setProgress(100, (percent * 100).toInt(), false)
                    } else {
                        builder.setProgress(100, 0, true)
                    }
                    notificationManager.notify(NOTIFICATION_ID, builder.build())
                }
                
                SyncState.logs.value = "Sync complete!"
                SyncState.progress.value = 1f
                notificationManager.notify(NOTIFICATION_ID, NotificationCompat.Builder(this@SyncService, CHANNEL_ID)
                    .setContentTitle("Music Sync")
                    .setContentText("Sync Complete!")
                    .setSmallIcon(android.R.drawable.ic_popup_sync)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .build())
                    
            } catch (e: Exception) {
                SyncState.logs.value = "Error: ${e.message}"
            } finally {
                SyncState.isSyncing.value = false
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
        
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceJob.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
