package com.radhe.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.radhe.assistant.core.CrashRecorder

/**
 * Phone restart ya naya APK lagne ke baad peeche wali service
 * apne aap wapas uthaye.
 *
 * Pehle service sirf Jenna screen khulne par uthti thi — phone
 * band-chalu ho ya update lage toh gateway/Telegram/wake word
 * tab tak mare rehte the jab tak user app na khole, aur user
 * ko pata bhi nahi chalta tha. Cron WorkManager se bach jata
 * tha, baaki sab nahi.
 *
 * Sirf service uthata hai; agent ab bhi lazy hai, startup
 * halka wala niyam waisa hi. Galti ho toh record, app kabhi
 * is wajah se nahi giregi.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        try {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_BOOT_COMPLETED &&
                action != Intent.ACTION_MY_PACKAGE_REPLACED
            ) {
                return
            }
            val ctx = context?.applicationContext ?: return
            try {
                // Restart/update ke baad automation bhi khud
                // wapas: sambhal, build jaanch, subah ka haal
                // (scheduleMorning, unique naam + KEEP —
                // dohra subah-wala kaam nahi banta).
                com.radhe.assistant.automation.AutomationEngine
                    .schedule(ctx)
            } catch (ignored: Throwable) {
            }
            try {
                // Jenna ke pehle-message wali ghante-ghante
                // jaanch bhi boot par hi pakki — pehle yeh
                // sirf AssistantService ke thread se lagti
                // thi, service uthne se roki jaye toh jaanch
                // app khulne tak mari rehti thi. Toggle band
                // ho toh schedule() khud kaam hata deta hai;
                // unique naam + KEEP se dohra kabhi nahi.
                ProactiveMessages.schedule(ctx)
            } catch (ignored: Throwable) {
            }
            // Boot/update par peeche se foreground service
            // uthana Android 12+ par aam taur par roka jata
            // hai. Koshish phir bhi hoti hai (kuch phone
            // ijazat dete hain); rok lage toh start() khud
            // tap wali khabar bhej deta hai aur Jenna
            // khulte hi service uth jati hai. Woh rok
            // crash nahi hai — record nahi hoti, warna
            // wahi report chat me leak hoti thi.
            AssistantService.start(ctx)
        } catch (error: Throwable) {
            // Yaha sirf asal anjaani galti aati hai.
            // Darwaze chup-chaap mare nahi rahenge — tap
            // wali khabar aayegi, Jenna khulte hi service
            // uth jayegi. Detail sirf andar ki file me.
            try {
                context?.let {
                    CrashRecorder.record(it, "BootReceiver", error)
                    AssistantService.notifyTapToOpen(it)
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}
