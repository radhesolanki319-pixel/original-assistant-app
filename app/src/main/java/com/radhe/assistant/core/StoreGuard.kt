package com.radhe.assistant.core

import java.io.File

/**
 * Kharab store file ka jaal.
 *
 * Pehle har store kharab/na-padh-sakne wali file ko "khaali"
 * maan leta tha — phir agla add/save usi khaali suchi ko
 * likh deta tha aur purana saara data (goals, seekh, card,
 * cron kaam) chup-chaap mit jata tha. Ab badlav wala raasta
 * kharab file ko pehle kinare rakhta hai (`.corrupt-<samay>`,
 * kabhi mitata nahi) tabhi nayi suchi shuru hoti hai; kinare
 * rakhna fail ho toh badlav imaandari se mana hota hai.
 */
object StoreGuard {

    /**
     * Kharab file ko alag naam se kinare rakho. True matlab
     * asal jagah ab khaali hai (file thi hi nahi, ya kinare
     * chali gayi) — naya store surakshit shuru ho sakta hai.
     */
    fun quarantine(file: File): Boolean = try {
        if (!file.exists()) {
            true
        } else {
            val parent = file.parentFile
            var moved = false
            var attempt = 0
            while (!moved && attempt < 5) {
                val stamp = System.currentTimeMillis() + attempt
                val aside = File(parent, file.name + ".corrupt-" + stamp)
                if (!aside.exists()) {
                    moved = file.renameTo(aside)
                }
                attempt++
            }
            moved && !file.exists()
        }
    } catch (ignored: Throwable) {
        false
    }
}
