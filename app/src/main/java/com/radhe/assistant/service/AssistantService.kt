package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.app.PendingIntent
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.cron.CronScheduler
import com.radhe.assistant.gateway.GatewayServer
import com.radhe.assistant.gateway.DiscordGateway
import com.radhe.assistant.gateway.SlackGateway
import com.radhe.assistant.gateway.TelegramGateway
import com.radhe.assistant.ui.ChatActivity
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.voice.WakeWordEngine

/**
 * Peeche zinda rehne wali service.
 *
 * Sabak: notification static hai — service khulte hi agent ya koi
 * bhaari cheez nahi chhuti. startForeground bhi Throwable jaal me.
 */
class AssistantService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            createChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                try {
                    val settings = AssistantApp.from(this).settings
                    if (settings.wakeWordEnabled &&
                        WakeWordEngine.hasMicPermission(this) &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ) {
                        type = type or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                } catch (ignored: Throwable) {
                }
                try {
                    startForeground(NOTIFICATION_ID, notification, type)
                } catch (ignored: Throwable) {
                    // Mic type roka jaye toh saadi service hi sahi —
                    // app kabhi is wajah se band nahi hogi.
                    startForeground(
                        NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Throwable) {
            CrashRecorder.record(this, "AssistantService.onCreate", error)
        }
        // Phase 4: gateway server + cron phir-lagana peeche ke
        // thread par — startup halka rehta hai, agent ab bhi lazy.
        Thread {
            try {
                GatewayServer.start(this)
            } catch (ignored: Throwable) {
            }
            try {
                TelegramGateway.start(this)
            } catch (ignored: Throwable) {
            }
            try {
                DiscordGateway.start(this)
            } catch (ignored: Throwable) {
            }
            try {
                SlackGateway.start(this)
            } catch (ignored: Throwable) {
            }
            try {
                CronScheduler.scheduleAll(this)
            } catch (ignored: Throwable) {
            }
            try {
                // Wake word default band hai; chalu+anumati ho
                // tabhi sunna shuru hoga (main thread par).
                WakeWordEngine.refresh(this)
            } catch (ignored: Throwable) {
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Assistant",
                NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, ChatActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder
            .setContentTitle("Assistant")
            .setContentText("Assistant zinda hai")
            .setContentIntent(tap)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "assistant_service"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, AssistantService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
