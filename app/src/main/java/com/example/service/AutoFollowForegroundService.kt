package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.AppContainer
import com.example.MainActivity
import com.example.R
import com.example.data.model.AutomationStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AutoFollowForegroundService : Service() {

    companion object {
        private const val CHANNEL_ONGOING_ID = "auto_follow_world_ongoing"
        private const val CHANNEL_ALERT_ID = "auto_follow_world_alert"
        private const val NOTIFICATION_ID = 4077
        private const val ALERT_NOTIFICATION_ID = 4078

        const val ACTION_START = "com.example.action.START_WORLD_AUTO_FOLLOW"
        const val ACTION_STOP = "com.example.action.STOP_WORLD_AUTO_FOLLOW"

        fun start(context: Context) {
            val intent = Intent(context, AutoFollowForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AutoFollowForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private lateinit var manager: WorldAutoFollowManager

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
        manager = AppContainer.get(applicationContext).worldAutoFollowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            manager.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Immediately enter foreground so Android never throws ForegroundServiceDidNotStartInTimeException
        startInForeground(manager.state.value)
        manager.start()
        observeWorldState()
        return START_STICKY
    }

    private fun observeWorldState() {
        if (observerJob?.isActive == true) return
        observerJob = serviceScope.launch {
            var wasRunning = false
            manager.state.collect { state ->
                if (state.isEnabled) {
                    wasRunning = true
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIFICATION_ID, buildOngoingNotification(state))
                } else if (wasRunning) {
                    wasRunning = false
                    if (state.status == AutomationStatus.ERROR ||
                        state.status == AutomationStatus.RATE_LIMITED ||
                        state.gateBlocked
                    ) {
                        postStoppedAlertNotification(state)
                    }
                    ServiceCompat.stopForeground(
                        this@AutoFollowForegroundService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    stopSelf()
                }
            }
        }
    }

    private fun startInForeground(state: WorldAutoFollowUiState) {
        val notification = buildOngoingNotification(state)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun buildOngoingNotification(state: WorldAutoFollowUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, AutoFollowForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (state.lastFollowedUsername != null) {
            "Ochiq dunyo 🇺🇿 • ${state.followedCount} ta obuna"
        } else {
            "Ochiq dunyo — O'zbekiston faol 🇺🇿"
        }

        val bodyText = buildString {
            append(state.statusMessage.ifBlank { "O'zbekiston foydalanuvchilari tekshirilmoqda..." })
            if (state.lastFollowedUsername != null) {
                append("\nOxirgi: @${state.lastFollowedUsername} • Tekshirildi: ${state.checkedCount}")
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ONGOING_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(state.statusMessage.ifBlank { "O'zbekiston profillari tekshirilmoqda..." })
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, "To'xtatish", stopIntent)
            .build()
    }

    private fun postStoppedAlertNotification(state: WorldAutoFollowUiState) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            103,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alert = NotificationCompat.Builder(this, CHANNEL_ALERT_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ochiq dunyo obunasi to'xtatildi")
            .setContentText(state.statusMessage)
            .setStyle(NotificationCompat.BigTextStyle().bigText(state.statusMessage))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(ALERT_NOTIFICATION_ID, alert)
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ongoing = NotificationChannel(
                CHANNEL_ONGOING_ID,
                "Ochiq dunyo avtomatik obuna",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Orqa fonda O'zbekiston profillariga obuna holati"
                setShowBadge(false)
            }
            val alert = NotificationChannel(
                CHANNEL_ALERT_ID,
                "Avto-obuna ogohlantirishlari",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Avto-obuna to'xtaganda yoki limit tugaganda bildirishnoma"
            }
            nm.createNotificationChannel(ongoing)
            nm.createNotificationChannel(alert)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
