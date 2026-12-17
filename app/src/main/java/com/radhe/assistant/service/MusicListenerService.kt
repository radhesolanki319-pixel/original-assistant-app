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

    companion object {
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
