package com.radhe.assistant.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import com.radhe.assistant.ui.ChatActivity
import com.radhe.assistant.ui.JennaActivity

/**
 * Kiwi khud call kare (§498 kadam 4): relay hukum
 * /muse/call {action:ring} yaha aata hai.
 *
 * Raasta: CallEngine.startIncoming (ghanti haalat) ->
 * full-screen notification (app band ho toh screen
 * par incoming page, na khule toh shade me Uthao/
 * Kaato) -> uthane par wahi callscreen, mic khula.
 * Ghanti 45 second, jawab na mile toh CallSession
 * tick band kar deta hai.
 *
 * Tala (app-lock): notification par niji baat kabhi
 * nahi — sirf "Kiwi call kar rahi hai". Wajah
 * (reason) notification/intent me nahi jati; uthane
 * ke baad Kiwi awaaz me khud bolti hai, tala khulne
 * ke baad hi.
 */
object CallRing {

    const val EXTRA_INCOMING = "kiwi_incoming_call"
    const val EXTRA_ACCEPT = "kiwi_accept_call"
    private const val ACTION_DECLINE =
        "com.radhe.assistant.CALL_DECLINE"
    private const val CHANNEL_ID = "kiwi_call"
    private const val NOTIFICATION_ID = 7741

    @Volatile
    private var ringtone: Ringtone? = null

    /** Uthane par bolne wali wajah; tala par chhupi. */
    @Volatile
    var pendingReason: String = ""
        private set

    private val ringListener = object : CallEngine.Listener {
        override fun onState(state: CallState, muted: Boolean) {
            // Uth gayi ya haalat badli: ghanti/khabar band.
            if (state != CallState.RINGING) dismiss(lastContext)
        }

        override fun onHeard(text: String, final: Boolean) {}
        override fun onReply(text: String) {}

        override fun onRing(start: Boolean) {
            if (start) startSound(lastContext)
            else dismiss(lastContext)
        }

        override fun onEnded(line: String?) {
            dismiss(lastContext)
        }
    }

    @Volatile
    private var lastContext: Context? = null

    /**
     * Ghanti shuru karo. Natija imaandar: pehle se
     * call chal rahi ho toh busy, ghanti lagi toh
     * ringing. Screen asal me khuli ya nahi, yeh
     * phone proof se hi pakka hoga — yaha daawa nahi.
     */
    fun ring(context: Context, reason: String): String {
        return try {
            val ctx = context.applicationContext
            lastContext = ctx
            if (CallEngine.active) return "busy"
            pendingReason = reason.trim().take(300)
            val ok = CallEngine.startIncoming(ctx, ringListener)
            if (!ok) {
                pendingReason = ""
                return "failed"
            }
            notifyIncoming(ctx)
            "ringing"
        } catch (ignored: Throwable) {
            pendingReason = ""
            "failed"
        }
    }

    /** Wajah ek baar le lo (uthane par bolne ke liye). */
    fun takeReason(): String {
        val reason = pendingReason
        pendingReason = ""
        return reason
    }

    /** Ghanti ki awaaz + khabar band (uthaya/kaata/band). */
    fun dismiss(context: Context?) {
        stopSound()
        try {
            val ctx = context ?: lastContext ?: return
            val manager = ctx.getSystemService(
                NotificationManager::class.java
            )
            manager?.cancel(NOTIFICATION_ID)
        } catch (ignored: Throwable) {
        }
    }

    private fun startSound(context: Context?) {
        try {
            val ctx = context ?: return
            if (ringtone?.isPlaying == true) return
            val uri = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_RINGTONE
            ) ?: RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            ) ?: return
            val tone = RingtoneManager.getRingtone(ctx, uri)
                ?: return
            if (Build.VERSION.SDK_INT >= 28) {
                tone.isLooping = true
            }
            ringtone = tone
            tone.play()
        } catch (ignored: Throwable) {
        }
    }

    private fun stopSound() {
        try {
            ringtone?.stop()
        } catch (ignored: Throwable) {
        }
        ringtone = null
    }

    private fun incomingIntent(
        context: Context,
        accept: Boolean
    ): Intent {
        val intent = Intent(context, JennaActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            .putExtra(EXTRA_INCOMING, true)
        if (accept) intent.putExtra(EXTRA_ACCEPT, true)
        // Sirf apne token wala raasta: ajnabi app nakli
        // incoming extra bhej kar call screen nahi
        // khol sakti (wake wala hi niyam).
        try {
            ChatActivity.markInternal(context, intent)
        } catch (ignored: Throwable) {
        }
        return intent
    }

    private fun notifyIncoming(context: Context) {
        try {
            val manager = context.getSystemService(
                NotificationManager::class.java
            ) ?: return
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.O
            ) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Kiwi ki call",
                    NotificationManager.IMPORTANCE_HIGH
                )
                channel.description =
                    "Kiwi khud call kare toh ghanti"
                manager.createNotificationChannel(channel)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(
                context, 41,
                incomingIntent(context, accept = false),
                flags
            )
            val accept = PendingIntent.getActivity(
                context, 42,
                incomingIntent(context, accept = true),
                flags
            )
            val decline = PendingIntent.getBroadcast(
                context, 43,
                Intent(context, CallActionReceiver::class.java)
                    .setAction(ACTION_DECLINE),
                flags
            )
            fun builder(): Notification.Builder =
                if (Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.O
                ) {
                    Notification.Builder(context, CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
                }
            // Lock-screen par sirf itna: wajah/niji baat nahi.
            val publicVersion = builder()
                .setContentTitle("Kiwi")
                .setContentText("Kiwi call kar rahi hai")
                .setSmallIcon(
                    android.R.drawable.sym_call_incoming
                )
                .build()
            val notification = builder()
                .setContentTitle("Kiwi")
                .setContentText("Kiwi call kar rahi hai")
                .setSmallIcon(
                    android.R.drawable.sym_call_incoming
                )
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setOngoing(true)
                .setAutoCancel(false)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .addAction(
                    android.R.drawable.sym_call_outgoing,
                    "Uthao", accept
                )
                .addAction(
                    android.R.drawable.sym_call_missed,
                    "Kaato", decline
                )
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.O
            ) {
                // Ghanti ka samay pura: khabar khud hate.
                notification.setTimeoutAfter(45_000L)
            }
            manager.notify(NOTIFICATION_ID, notification.build())
        } catch (ignored: Throwable) {
        }
    }

    /** Shade se Kaato: ghanti band, screen nahi khulegi. */
    class CallActionReceiver : BroadcastReceiver() {
        override fun onReceive(
            context: Context?,
            intent: Intent?
        ) {
            try {
                if (intent?.action == ACTION_DECLINE) {
                    pendingReason = ""
                    CallEngine.decline()
                    dismiss(context)
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}
