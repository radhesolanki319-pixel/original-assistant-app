package com.radhe.assistant.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.radhe.assistant.core.BoundedRead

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
        // Khud wapas judne ki koshish: update/OEM kill
        // ke baad anumati chalu hote hue bhi seva kati
        // reh jati thi, aur notification padhne wala
        // raasta rebind maangta hi nahi tha.
        try {
            requestRebind(component(this))
        } catch (ignored: Throwable) {
        }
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
        /** Seva asal me judi hai ya nahi — khaali
         *  suchi aur judi-na-hona alag baatein hain. */
        fun isConnected(): Boolean = instance != null

        /** Ek notification — text kata ho toh nishan saath. */
        data class NotificationItem(
            val app: String,
            val title: String,
            val text: String,
            val textTruncated: Boolean
        )

        /**
         * Kul ginati + bheji gayi suchi (seema 30).
         * [failed] sach ho toh padhna hi nahi ho paya —
         * khaali suchi ka matlab "koi notification nahi"
         * bilkul nahi hai, bulane wala imaandari se
         * galti batayega.
         */
        data class NotificationList(
            val total: Int,
            val items: List<NotificationItem>,
            val failed: Boolean = false
        )

        fun activeNotifications(): NotificationList {
            val service = instance
                ?: return NotificationList(
                    0, emptyList(), failed = true
                )
            return try {
                // §425: lamba text poora toString karne
                // se pehle kataav — ek badi notification
                // megabytes copy karwa deti thi jabki
                // jawab me sirf 500 akshar jate hain.
                fun bounded(
                    cs: CharSequence?, max: Int
                ): String {
                    if (cs == null) return ""
                    // §436: kataav emoji jodi beech me
                    // na tode — aadha akshar JSON me
                    // bigda hua jata tha.
                    var end = minOf(cs.length, max)
                    if (end in 1 until cs.length &&
                        cs[end - 1].isHighSurrogate()
                    ) {
                        end -= 1
                    }
                    return cs.subSequence(0, end)
                        .toString().trim()
                }
                val sorted = service.activeNotifications
                    .orEmpty()
                    .filter { sbn ->
                        // Group-summary asal message ka
                        // dohra hai; apni notification
                        // khabar nahi hai.
                        sbn.packageName != service.packageName &&
                            (sbn.notification.flags and
                                android.app.Notification
                                    .FLAG_GROUP_SUMMARY) == 0
                    }
                    // Ongoing (media/download) peeche —
                    // asal message suchi se bahar na dhakele.
                    .sortedWith(
                        compareBy<android.service.notification
                            .StatusBarNotification> { it.isOngoing }
                            .thenByDescending { it.postTime }
                    )
                val total = sorted.size
                // §425: sirf pehli 90 ka text padho —
                // jawab 30 ka hai, poori shade padhna
                // bekaar ka bojh tha. Khaali wali
                // hatne ke baad bhi 30 milne ki jagah
                // rakhi hai.
                val all = sorted.take(90)
                    .map { sbn ->
                        val extras = sbn.notification.extras
                        val title = bounded(
                            extras.getCharSequence(
                                "android.title"
                            ), 400
                        )
                        var text = bounded(
                            extras.getCharSequence(
                                "android.text"
                            ), 2000
                        ).ifBlank {
                            bounded(
                                extras.getCharSequence(
                                    "android.bigText"
                                ), 2000
                            )
                        }
                        // MessagingStyle (WhatsApp/Telegram)
                        // ka asal message android.messages
                        // me hota hai; InboxStyle ka
                        // textLines me. Sirf summary line
                        // ("5 messages") khabar nahi hai.
                        try {
                            val msgs = extras
                                .getParcelableArray("android.messages")
                            val last = msgs?.lastOrNull()
                                as? android.os.Bundle
                            val asal = bounded(
                                last?.getCharSequence("text"),
                                2000
                            )
                            if (asal.isNotBlank()) text = asal
                        } catch (ignored: Throwable) {
                        }
                        if (text.isBlank()) {
                            try {
                                val lines = extras
                                    .getCharSequenceArray(
                                        "android.textLines"
                                    )
                                text = bounded(
                                    lines?.lastOrNull(), 2000
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                        val app = try {
                            val info = service.packageManager
                                .getApplicationInfo(sbn.packageName, 0)
                            service.packageManager
                                .getApplicationLabel(info).toString()
                        } catch (ignored: Throwable) {
                            sbn.packageName
                        }
                        NotificationItem(
                            app,
                            BoundedRead.takeSafe(title, 200),
                            BoundedRead.takeSafe(text, 500),
                            // Kata nishan kaatne se pehle
                            // ki lambai se — baad me pata
                            // hi nahi chalta tha.
                            text.length > 500
                        )
                    }
                    .filter {
                        it.title.isNotBlank() ||
                            it.text.isNotBlank()
                    }
                NotificationList(total, all.take(30))
            } catch (ignored: Throwable) {
                NotificationList(
                    0, emptyList(), failed = true
                )
            }
        }

        /**
         * Kisi app ki notification ka play dabav chalao.
         * Lark Player band haalat me "Tap to play" wali
         * notification rakhta hai — us par tap karne se
         * hi gaana shuru hota hai, session ka play() wahan
         * kuch nahi karta (queue khaali hoti hai). Isliye
         * pehle notification ka play action, na mile toh
         * notification par tap wala raasta (contentIntent)
         * chalaya jata hai. Asal me baja ya nahi, bulane
         * wala haalat padh kar jaanchta hai.
         */
        fun firePackagePlay(packageName: String): Boolean {
            val service = instance ?: return false
            return try {
                val mine = service.activeNotifications.orEmpty()
                    .filter { it.packageName == packageName }
                    .sortedByDescending { it.postTime }
                for (sbn in mine) {
                    // Sirf media notification: Lark ki
                    // download/promo notification ka
                    // contentIntent dabane se galat page
                    // saamne aa jata tha (game ke beech
                    // foreground-steal) aur gaana bhi
                    // nahi bajta tha.
                    val notif = sbn.notification
                    // Asal media pehchan alag, sirf
                    // title-match alag: pehle "tap to
                    // play" title wali koi bhi
                    // notification (promo/download bhi)
                    // media maan li jati thi aur uska
                    // contentIntent dab jata tha — galat
                    // page saamne, gaana phir bhi nahi.
                    val isTransport =
                        notif.category ==
                            android.app.Notification
                                .CATEGORY_TRANSPORT ||
                        notif.extras?.containsKey(
                            android.app.Notification
                                .EXTRA_MEDIA_SESSION
                        ) == true
                    val titleMatch =
                        notif.extras?.getString(
                            android.app.Notification.EXTRA_TITLE
                        )?.contains(
                            "tap to play", ignoreCase = true
                        ) == true
                    if (!isTransport && !titleMatch) continue
                    val actions = notif.actions
                    // Exact-ish play: "Play next" jaisa
                    // action asal play ki jagah skip
                    // kar sakta tha.
                    val play = actions?.firstOrNull { action ->
                        val title = action.title?.toString()
                            ?.trim().orEmpty()
                        title.equals("play", true) ||
                            title.equals("tap to play", true)
                    }
                    // Title-match akela ho toh sirf asal
                    // play action chalega, contentIntent
                    // kabhi nahi. contentIntent wala
                    // raasta sirf pakki media
                    // (transport/session) notification ka
                    // hai — Lark ki "Tap to play" wali
                    // asal notification wahi hoti hai.
                    val intent = play?.actionIntent
                        ?: (if (isTransport) {
                            notif.contentIntent
                        } else {
                            null
                        })
                        ?: continue
                    try {
                        intent.send()
                        return true
                    } catch (ignored: Throwable) {
                        // Yeh notification nahi chali,
                        // agli koshish karo.
                    }
                }
                false
            } catch (ignored: Throwable) {
                false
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

        /**
         * Anumati chalu par seva judi na ho toh system
         * ko phir jodne ko bolo. Band gali thi: "anumati
         * pehle se mili hai" aata tha aur seva kabhi
         * judti hi nahi thi.
         */
        fun requestRebind(context: Context) {
            try {
                if (isEnabled(context) && !isConnected()) {
                    NotificationListenerService
                        .requestRebind(component(context))
                }
            } catch (ignored: Throwable) {
            }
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
