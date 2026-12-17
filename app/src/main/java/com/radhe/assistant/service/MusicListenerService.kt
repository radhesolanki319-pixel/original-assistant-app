package com.radhe.assistant.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Music control ki chaabi. Android dusre app ka chal raha
 * gaana (naam/gayak) aur uska media session tabhi deta hai
 * jab user Settings me Jenna ko notification padhne ki
 * anumati de. Yeh service khud koi notification padhti/
 * rakhti nahi — sirf anumati ka darwaza hai, asal kaam
 * MusicControlTool MediaSessionManager se karta hai.
 * Anumati band ho toh play/pause/next/previous phir bhi
 * media-button raaste se chalte hain, sirf gaane ka naam
 * nahi milta.
 */
class MusicListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: MusicListenerService? = null

        /**
         * Taaza notification (app, title, text) — sirf
         * Muse darwaze ke liye, chaabi ke peeche. Anumati
         * na ho ya service judi na ho toh khaali suchi.
         * Kuch rakha nahi jata, usi pal padha jata hai.
         */
        fun activeNotifications(): List<Triple<String, String, String>> {
            val service = instance ?: return emptyList()
            return try {
                service.activeNotifications.orEmpty()
                    .sortedByDescending { it.postTime }
                    .take(30)
                    .map { sbn ->
                        val extras = sbn.notification.extras
                        val title = extras
                            .getCharSequence("android.title")
                            ?.toString()?.trim().orEmpty()
                        val text = extras
                            .getCharSequence("android.text")
                            ?.toString()?.trim().orEmpty()
                            .ifBlank {
                                extras.getCharSequence("android.bigText")
                                    ?.toString()?.trim().orEmpty()
                            }
                        val app = try {
                            val info = service.packageManager
                                .getApplicationInfo(sbn.packageName, 0)
                            service.packageManager
                                .getApplicationLabel(info).toString()
                        } catch (ignored: Throwable) {
                            sbn.packageName
                        }
                        Triple(app, title.take(200), text.take(500))
                    }
                    .filter { it.second.isNotBlank() || it.third.isNotBlank() }
            } catch (ignored: Throwable) {
                emptyList()
            }
        }

        fun component(context: Context): ComponentName =
            ComponentName(context, MusicListenerService::class.java)

        /** User ne notification anumati di hai ya nahi. */
        fun isEnabled(context: Context): Boolean = try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            val mine = component(context).flattenToString()
            val mineShort = component(context).flattenToShortString()
            enabled.split(':').any {
                it.equals(mine, ignoreCase = true) ||
                    it.equals(mineShort, ignoreCase = true)
            }
        } catch (ignored: Throwable) {
            false
        }

        /** Anumati wali Settings screen kholo. */
        fun openSettings(context: Context): Boolean = try {
            val intent = Intent(
                "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (ignored: Throwable) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            } catch (ignoredAgain: Throwable) {
                false
            }
        }
    }
}
