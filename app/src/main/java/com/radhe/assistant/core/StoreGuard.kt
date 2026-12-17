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
     * Symlink hai kya? Jaanch fail ho toh haan maano — shak
     * par bahar ka raasta kholna surakshit nahi hai
     * (Plugins wala hi pattern). Store ki file/folder
     * symlink ho toh padhai bahar ka data (settings/key
     * area tak) la sakti hai, aur folder symlink ho toh
     * atomic likhai ka tmp+rename bahar ki file kuchal
     * deta hai — isliye store symlink par imaandar mana
     * karte hain, asal file kabhi chhuti nahi.
     */
    fun isSymlink(file: File): Boolean = try {
        java.nio.file.Files.isSymbolicLink(file.toPath())
    } catch (ignored: Throwable) {
        true
    }

    /**
     * Kharab file ko alag naam se kinare rakho. True matlab
     * asal jagah ab khaali hai (file thi hi nahi, ya kinare
     * chali gayi) — naya store surakshit shuru ho sakta hai.
     */
    fun quarantine(file: File): Boolean = try {
        // Parent folder khud symlink ho toh rename usi
        // ke paar hota hai: bahar ki asal file kinare
        // chali jati thi aur bell "kinare rakh di"
        // bolta tha, aur file gayab ho toh true par
        // caller ki nayi likhai bhi bahar jati thi.
        // Kuch store (cron/mcp/yaad) folder jaanch
        // khud karte hain, par jaal yahi pakka hona
        // chahiye — jaanch aur rename ke beech folder
        // badal jaye ya koi caller jaanch bhool jaye
        // toh bhi bahar ki file kabhi nahi chhutegi.
        // Imaandar false: badlav mana, asal data
        // waisa ka waisa, bell jhooth nahi.
        val parent = file.parentFile
        if (parent != null && isSymlink(parent)) {
            false
        } else if (!file.exists() && !isSymlink(file)) {
            // File thi hi nahi: asal jagah khaali hai.
            // Toota (dangling) symlink yahan nahi aata:
            // exists() false bolta hai par link disk
            // par hai. Use "file thi hi nahi" maan kar
            // true lautane se caller bell me "kinare
            // rakh diya" jhooth bolta tha, link wahi
            // rehta tha, aur save par symlink jaanch
            // wale store (goals/cron/memory) har baar
            // atak jate the. Link bhi asal file ki
            // tarah kinare jayega: rename sirf link
            // hatata hai, uske paar ki file kabhi
            // nahi chhuti.
            true
        } else {
            var moved = false
            var attempt = 0
            while (!moved && attempt < 5) {
                val stamp = System.currentTimeMillis() + attempt
                val aside = File(parent, file.name + ".corrupt-" + stamp)
                // Kinare wali jagah par toota symlink pada
                // ho toh exists() use bhi gayab bolta hai
                // aur rename use kuchal deta — woh naam
                // chhodo, agla lo.
                if (!aside.exists() && !isSymlink(aside)) {
                    // renameTo jaanch ke baad bani aside
                    // file ko kuchal deta tha; bina-badle
                    // move par woh naam chhut jayega aur
                    // agla naam aazmaya jayega.
                    moved = try {
                        java.nio.file.Files.move(
                            file.toPath(), aside.toPath()
                        )
                        true
                    } catch (ignored: Throwable) {
                        false
                    }
                }
                attempt++
            }
            moved && !file.exists() && !isSymlink(file)
        }
    } catch (ignored: Throwable) {
        false
    }
}
