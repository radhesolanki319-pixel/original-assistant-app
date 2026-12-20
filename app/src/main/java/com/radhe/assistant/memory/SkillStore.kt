package com.radhe.assistant.memory

import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.SecretGuard

import android.content.Context
import java.io.File

/**
 * Skills — kaam karne ke likhe hue tareeke, app ke apne folder
 * me (skills/<naam>/SKILL.md). Agent suchi dekhkar zaroori
 * skill padhta hai, phir usi tareeke se kaam karta hai.
 *
 * Seeding background thread me hoti hai, startup par kabhi
 * nahi (hazaaron files wala purana sabak). User ki badli hui
 * skill kabhi upar se nahi likhi jati — marker file ek baar
 * seed hone ki nishani hai.
 */
class SkillStore(context: Context) {

    private val appContext = context.applicationContext

    private val dir: File by lazy {
        File(appContext.filesDir, "skills").apply {
            try {
                if (!exists()) mkdirs()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Backup restore ka folder-badlav isi taale me hoga jo
     * save/delete/seed lete hain. Taale ke bahar swap ho
     * toh beech me skill_save/seed skills folder dobara
     * bana deta tha — fresh rename aur rollback dono fail,
     * purani skills skills.old-restore me atki; ya save
     * swap ke baad purane folder me jaakar old-restore ke
     * saath mit jata tha ("bana di" ke baad bhi gayab).
     */
    fun <T> locked(block: () -> T): T = synchronized(LOCK) { block() }

    /** Pehli baar background me buniyadi skills rakho. */
    fun seedInBackground() {
        // Kai instance bante hain (tools, diagnostics) — nishan
        // aur taala saajha hai, warna do seed thread ek saath
        // daudte aur user ki abhi likhi skill par seed ka purana
        // body upar likh sakta tha.
        synchronized(LOCK) {
            if (seedingInProgress) return
            // Restore swap ke baad folder badal
            // sakta hai: restored skills me marker
            // na hon toh seedingStarted sach rehne
            // par bhi dobara seed hoga — pehle
            // buniyadi skills restart tak gayab
            // rehti thi. Marker dono asal file hon
            // tabhi ruko (user ki mitayi skill
            // wapas nahi aayegi, seedSet wala hi
            // niyam). Chalti seeding upar wale
            // jhande se dohari nahi hogi.
            if (seedingStarted && markersPresent()) return
            seedingStarted = true
            seedingInProgress = true
        }
        try {
            Thread {
                try {
                    // Seed aadha reh gaya ho (folder
                    // symlink, likhai fail) toh nishan
                    // wapas kholo — pehle is process me
                    // dobara koshish hoti hi nahi thi aur
                    // buniyadi skills restart tak gayab
                    // rehti thi, link hatne ke baad bhi.
                    if (!seedOnce()) {
                        synchronized(LOCK) {
                            seedingStarted = false
                        }
                    }
                } catch (ignored: Throwable) {
                    synchronized(LOCK) {
                        seedingStarted = false
                    }
                } finally {
                    synchronized(LOCK) {
                        seedingInProgress = false
                    }
                }
            }.apply {
                isDaemon = true
                name = "skill-seed"
                start()
            }
        } catch (ignored: Throwable) {
            // Thread hi na utha ho toh nishan wapas kholo, warna
            // is process me seeding kabhi dobara koshish hi nahi
            // karti thi aur buniyadi skills gayab rehti thi.
            synchronized(LOCK) {
                seedingStarted = false
                seedingInProgress = false
            }
        }
    }

    /** Dono seed marker asal file hain kya?
     *  Sirf LOCK ke andar bulana hai. */
    private fun markersPresent(): Boolean {
        if (isSymlink(dir)) return false
        val first = File(dir, ".seeded-v1")
        val second = File(dir, ".seeded-jenna")
        return first.isFile && !isSymlink(first) &&
            second.isFile && !isSymlink(second)
    }

    private fun seedOnce(): Boolean = synchronized(LOCK) {
        val first = seedSet(File(dir, ".seeded-v1"), BUILTIN_SKILLS, "v1")
        // Jenna ki skills alag nishani se — purane install par
        // bhi aayengi, user ki badli skill kabhi nahi mitegi.
        val second =
            seedSet(File(dir, ".seeded-jenna"), JENNA_SKILLS, "jenna")
        first && second
    }

    /**
     * Ek skill-set seed karo. Marker tabhi likhta hai jab har
     * skill file asal me ban gayi ho — pehle likhai fail ho
     * tab bhi marker lag jata tha aur woh skill hamesha ke
     * liye gayab rehti thi. Marker lagne ke baad dobara
     * jaanch nahi hoti, taaki user ki mitayi skill wapas
     * na aaye.
     */
    private fun seedSet(
        marker: File,
        skills: Map<String, String>,
        markerText: String
    ): Boolean {
        // Skills folder hi symlink ho toh seed bahar likhega
        // — bilkul nahi. Marker bhi nahi lagega.
        if (isSymlink(dir)) return false
        // Marker symlink ho toh woh seeded hone ka saboot
        // nahi — bahar ki file dikha kar buniyadi skills
        // hamesha ke liye roki ja sakti thi. Seed aage
        // badhega; aakhir me AtomicWrite ka rename link ko
        // andar ki asal marker file se badal dega.
        // Marker ki jagah folder pada ho toh woh seeded
        // hone ka saboot nahi — pehle exists() use bhi
        // saboot maan leta tha aur buniyadi skills
        // hamesha ke liye ruk jati thi.
        if (marker.isFile && !isSymlink(marker)) return true
        var allReady = true
        for ((name, body) in skills) {
            val folder = File(dir, name)
            val file = File(folder, "SKILL.md")
            // Folder ya SKILL.md symlink ho toh bahar ki
            // file ko apni skill nahi manenge aur bahar
            // likhenge bhi nahi. Marker nahi lagega — link
            // hate toh agli baar seed ho jayega.
            if (isSymlink(folder) || isSymlink(file)) {
                allReady = false
                continue
            }
            if (file.isFile) continue
            // Folder ki jagah file padi ho ya likhai fail ho
            // toh marker nahi lagega — agli baar phir koshish.
            if (!folder.exists()) folder.mkdirs()
            // Likhne se thik pehle dobara jaanch — beech me
            // folder symlink ban gaya ho toh bahar nahi.
            if (!folder.isDirectory || isSymlink(folder) ||
                !canonicalInside(folder, dir) ||
                !AtomicWrite.text(file, body) || !file.isFile
            ) {
                allReady = false
            }
        }
        if (allReady && !isSymlink(dir)) {
            try {
                // Marker asal me laga tabhi seed pura;
                // na lage toh agli baar phir koshish.
                return AtomicWrite.text(marker, markerText) &&
                    marker.isFile
            } catch (ignored: Throwable) {
                return false
            }
        }
        return false
    }

    /** Skill naam + pehli varnan line ki suchi.
     *  Padhai bhi usi taale me jo save/delete/restore
     *  lete hain — pehle restore swap ke beech suchi
     *  khaali/aadhi aa sakti thi. */
    fun list(): List<Pair<String, String>> {
        seedInBackground()
        return synchronized(LOCK) { try {
            // Skills folder hi symlink ho toh suchi bahar
            // ki hogi — ek bhi nahi dikhayenge.
            if (isSymlink(dir)) return emptyList()
            // §465: listFiles poora folder + sort memory me
            // laata tha, seema sabse baad lagti thi.
            // Streaming: naam se sabse chhote
            // MAX_LIST_SKILLS hi heap me, scan seema-band.
            // Khaali folder (mitayi skill ka bacha hua) seema
            // ki jagah na khaye. Symlink folder/file ke paar
            // ki skill suchi me nahi.
            val kept = java.util.PriorityQueue<File>(
                compareByDescending { it.name }
            )
            var scanned = 0
            java.nio.file.Files.newDirectoryStream(dir.toPath())
                .use { entries ->
                    for (entry in entries) {
                        if (++scanned > 20_000) break
                        val it = entry.toFile()
                        if (!it.isDirectory || isSymlink(it) ||
                            !File(it, "SKILL.md").isFile ||
                            isSymlink(File(it, "SKILL.md"))
                        ) continue
                        if (kept.size < MAX_LIST_SKILLS) {
                            kept.add(it)
                        } else if (it.name <
                            (kept.peek()?.name ?: "")
                        ) {
                            kept.poll()
                            kept.add(it)
                        }
                    }
                }
            kept.sortedBy { it.name }
                .mapNotNull { folder ->
                    val file = File(folder, "SKILL.md")
                    // Padhne se thik pehle dobara jaanch.
                    if (!file.exists() || isSymlink(folder) ||
                        isSymlink(file) ||
                        !canonicalInside(file, folder)
                    ) return@mapNotNull null
                    val first = try {
                        BoundedRead.fileText(file, 8_192)
                            .lineSequence()
                            .firstOrNull { it.isNotBlank() }
                            ?.trim()?.trimStart('#')?.trim() ?: ""
                    } catch (ignored: Throwable) {
                        ""
                    }
                    // Restore/haath se rakhi skill ki pehli
                    // line me rahasya ho toh suchi se model
                    // ko waisa hi jata tha (save rokta hai,
                    // padhna nahi rokta tha).
                    folder.name to BoundedRead.takeSafe(
                        SecretGuard.scrub(first), 160
                    )
                }
        } catch (ignored: Throwable) {
            emptyList()
        } }
    }

    /**
     * Symlink ki wajah se na padhi jaane wali skill ke
     * naam; null = skills folder hi symlink hai. Pehle
     * aisi skill suchi se chup-chaap gayab hoti thi aur
     * skill_list "koi skill nahi" bol sakta tha
     * (plugin_list wala hi niyam). Badlav par data
     * nahi mit-ta (save symlink par rukta hai, hatana
     * anumati se sirf link mitata hai), isliye sirf
     * list imaandar hai, bell/quarantine nahi.
     */
    fun unreadableNames(): List<String>? =
        synchronized(LOCK) { try {
        if (isSymlink(dir)) {
            null
        } else {
            // §465: wahi streaming seema — sabse chhote
            // 200 naam hi heap me.
            val kept = java.util.PriorityQueue<String>(
                compareByDescending { it }
            )
            var scanned = 0
            java.nio.file.Files.newDirectoryStream(dir.toPath())
                .use { entries ->
                    for (entry in entries) {
                        if (++scanned > 20_000) break
                        val folder = entry.toFile()
                        if (!isSymlink(folder) &&
                            !(folder.isDirectory &&
                                isSymlink(
                                    File(folder, "SKILL.md")
                                ))
                        ) continue
                        if (kept.size < 200) {
                            kept.add(folder.name)
                        } else if (folder.name <
                            (kept.peek() ?: "")
                        ) {
                            kept.poll()
                            kept.add(folder.name)
                        }
                    }
                }
            kept.sorted()
        }
    } catch (ignored: Throwable) {
        emptyList()
    } }

    /** Ek skill ka poora tareeka, seema ke andar. Na mile toh null. */
    fun read(name: String): String? {
        // Suchi folder ka asal naam dikhati hai —
        // restore ki hui skill ke naam me bade akshar
        // ya space ho sakta hai. Padhna asal naam se
        // hoga (chhota roop bhi aazmao, purana bartav);
        // raasta folder ke bahar kabhi nahi jayega
        // (seedha baccha + canonical jaanch neeche).
        // Naam suljhana + padhna ek hi taale me —
        // beech me restore/delete aaye toh aadhi
        // haalat nahi padhegi.
        return synchronized(LOCK) {
        val clean = resolveExistingName(name)
            ?: return@synchronized null
        try {
            val folder = File(dir, clean)
            val file = File(folder, "SKILL.md")
            // Root/folder/SKILL.md — koi bhi symlink ho toh
            // asal file skills folder ke bahar hai, nahi
            // padhenge. Canonical jaanch bhi saath hai.
            if (!file.exists() || isSymlink(dir) ||
                isSymlink(folder) || isSymlink(file) ||
                !canonicalInside(folder, dir) ||
                !canonicalInside(file, folder)
            ) {
                null
            } else {
                // Kataav se pehle scrub: aadhi kati key
                // jaal se nahi bachegi, aur restore se
                // aayi skill ka rahasya model ko verbatim
                // nahi jayega.
                // §455: restore/haath-rakhi skill
                // seema se lambi ho toh kataav-note
                // lazmi — pehle aadha tareeka poora
                // lagta tha, beech ke kadam chup-chaap
                // chhoot jate the.
                val scrubbed = SecretGuard.scrub(
                    BoundedRead.fileText(file, 65_536)
                )
                // §463: scrub bade rahasya tukde ko
                // sikod de toh scrubbed chhota reh
                // jata tha aur 64KiB ke aage ka hissa
                // bina note ke chhoot jata tha — note
                // asal file aakar par bhi lazmi.
                if (scrubbed.length > MAX_SKILL_CHARS ||
                    file.length() > 65_536L
                ) {
                    val note = "\n\n[Skill yahi kati " +
                        "hai — poora tareeka seema " +
                        "($MAX_SKILL_CHARS akshar) se " +
                        "lamba tha, aage ke kadam " +
                        "nahi dikhe.]"
                    BoundedRead.takeSafe(
                        scrubbed,
                        MAX_SKILL_CHARS - note.length
                    ) + note
                } else {
                    scrubbed
                }
            }
        } catch (ignored: Throwable) {
            null
        }
        }
    }

    /**
     * Skill banao ya sudharo — sirf anumati-gate wale tool se
     * aata hai. Naam wahi surakshit aakar jo read() maanta hai,
     * taaki raasta folder ke bahar kabhi na jaye. Likhai atomic
     * hai: pehle asthaayi file, phir naam badal — aadhi skill
     * kabhi nahi bachegi.
     */
    fun save(name: String, body: String): String = synchronized(LOCK) { saveLocked(name, body) }

    /** Bahar se aayi skill ke liye: maujuda skill kabhi upar
     *  se nahi likhi jayegi. Anumati dabbe me sirf pata dikhta
     *  hai, andar ka text nahi — bharose wali skill chup-chaap
     *  ajnabi hidayaton se badalna mana hai. Jaanch+likhai ek
     *  hi taale me, beech me koi aur nahi ghusega. */
    fun saveNew(name: String, body: String): String = synchronized(LOCK) {
        val clean = name.trim().lowercase()
        // Symlink wali jagah par "pehle se hai" ki jaanch
        // bahar dekh kar hoti thi — saveLocked ka symlink
        // jaal hi asal jawab dega.
        if (clean.length <= 100 &&
            clean.matches(Regex("[a-z0-9][a-z0-9_-]*")) &&
            symlinkBlock(clean) != null
        ) {
            saveLocked(name, body)
        } else if (clean.length <= 100 &&
            clean.matches(Regex("[a-z0-9][a-z0-9_-]*")) &&
            File(File(dir, clean), "SKILL.md").exists()
        ) {
            "Skill pehle se hai: $clean — bahar wali se upar " +
                "nahi likha gaya. Badalna ho toh pehle " +
                "skill_delete karo, phir dobara laao."
        } else {
            saveLocked(name, body)
        }
    }

    private fun saveLocked(name: String, body: String): String {
        val clean = name.trim().lowercase()
        // Naam seema-band (read wala hi 100): hadd-bada
        // naam har jawab me poora wapas jata tha aur
        // folder bhi kabhi banta nahi tha.
        if (clean.length > 100 ||
            !clean.matches(Regex("[a-z0-9][a-z0-9_-]*"))
        ) {
            return "Skill ka naam theek nahi hai. Sirf chhote " +
                "Angrezi akshar, ank, - aur _ chalenge, jaise web-khoj."
        }
        val text = body.trim()
        if (text.isBlank()) return "Skill ka tareeka khaali hai."
        // Rahasya skill me bhi nahi — skill_read par woh
        // har baar model/provider ko wapas jata hai aur
        // skills tree backup zip me bhi jata hai (yaad/
        // seekh/goal wala hi niyam; yaha jaanch gayab thi,
        // sirf description me mana likha tha). Ek jagah
        // lagne se save + bahar se install dono band.
        if (SecretGuard.looksSecret(text)) {
            return "Skill nahi likhi gayi: isme rahasya " +
                "(password/key jaisi cheez) lagta hai — " +
                "skill me woh kabhi mat rakho."
        }
        if (text.length > MAX_SKILL_CHARS) {
            return "Skill bahut lambi hai (seema $MAX_SKILL_CHARS akshar)."
        }
        return try {
            // Root/folder/SKILL.md symlink ho toh likhai
            // skills folder ke bahar jayegi — mana hai.
            // mkdirs se pehle jaanch, warna root link ke
            // paar bahar folder ban jata tha.
            symlinkBlock(clean)?.let { return it }
            val folder = File(dir, clean)
            if (!folder.exists()) folder.mkdirs()
            val target = File(folder, "SKILL.md")
            val existed = target.exists()
            // Likhne se thik pehle dobara jaanch +
            // canonical seema — beech me kuch badla ho
            // toh bahar nahi likhenge.
            symlinkBlock(clean)?.let { return it }
            if (!canonicalInside(folder, dir) ||
                !canonicalInside(target, folder)
            ) {
                return "Skill nahi likhi gayi: $clean " +
                    "(raasta skills folder ke bahar hai)"
            }
            if (!AtomicWrite.text(target, text + "\n")) {
                return "Skill nahi likhi gayi."
            }
            if (existed) "Skill sudhar di: $clean" else "Skill bana di: $clean"
        } catch (error: Throwable) {
            "Skill nahi likhi gayi: " +
                CrashRecorder.cleanMessage(error.message)
                    .ifBlank { error.javaClass.simpleName }
        }
    }

    /** Skill mitao — sirf anumati-gate wale tool se aata hai. */
    fun delete(name: String): String = synchronized(LOCK) { deleteLocked(name) }

    private fun deleteLocked(name: String): String {
        // Mitana bhi asal folder naam se (read wala hi
        // niyam) — warna suchi me dikhi bade-akshar
        // wali skill mit hi nahi sakti thi.
        val clean = resolveExistingName(name)
            ?: return "Skill ka naam theek nahi hai."
        return try {
            val folder = File(dir, clean)
            // Skills folder hi symlink ho toh folder asal
            // me bahar hai — bahar ka SKILL.md nahi
            // mitayenge.
            if (isSymlink(dir)) {
                return "Skill nahi miti: $clean " +
                    "(skills folder symlink hai)"
            }
            // Skill folder symlink ho toh sirf link mitao;
            // pehle uske paar jaakar bahar wale folder ka
            // SKILL.md mit jata tha. Target chhua nahi
            // jayega. (SKILL.md khud symlink ho toh
            // file.delete() pehle se sirf link mitata hai.)
            if (isSymlink(folder)) {
                return if (folder.delete()) {
                    "Skill mita di: $clean"
                } else {
                    "Skill nahi miti: $clean"
                }
            }
            // Folder ki jagah aam file padi ho toh
            // woh naam hamesha ke liye atka tha: save
            // folder bana nahi pata tha aur delete
            // "mili hi nahi" bol kar file chhod deta
            // tha (buniyadi skill ka seed bhi wahi
            // rukta tha). Anumati se aaya hai, sirf
            // woh rokne wali file mitegi.
            if (folder.exists() && !folder.isDirectory) {
                return if (folder.delete()) {
                    "Skill mita di: $clean"
                } else {
                    "Skill nahi miti: $clean"
                }
            }
            val file = File(folder, "SKILL.md")
            // Toota symlink SKILL.md: exists() false
            // bolta tha, delete "mili hi nahi" keh kar
            // link chhod deta tha — aur save "pehle
            // skill_delete se link hatao" bolta rehta
            // tha, skill hamesha atki rehti thi.
            // file.delete() sirf link mitata hai.
            if (!file.exists() && !isSymlink(file)) {
                return "Skill mili hi nahi: $clean"
            }
            if (!file.delete()) return "Skill nahi miti: $clean"
            folder.delete() // khaali ho toh folder bhi jayega
            "Skill mita di: $clean"
        } catch (error: Throwable) {
            "Skill nahi miti: " +
                CrashRecorder.cleanMessage(error.message)
                    .ifBlank { error.javaClass.simpleName }
        }
    }

    /**
     * Maujooda skill ka asal folder naam: diya naam
     * jaisa hai waisa, na mile toh chhota roop (save
     * hamesha chhota naam banata hai). Naam seedha
     * baccha hi hoga — '/' ya '..' wala naam kabhi
     * nahi, taaki raasta skills folder ke bahar na
     * jaye. Kuch na mile toh diya naam hi laut-ta hai
     * (aage ki jaanch "mili hi nahi" kahegi); naam ka
     * aakar hi galat ho toh null.
     */
    private fun resolveExistingName(name: String): String? {
        val trimmed = name.trim()
        fun safe(candidate: String): Boolean =
            candidate.isNotEmpty() && candidate.length <= 100 &&
                // Dot-naam kabhi asal skill nahi hota (save
                // wala niyam dot deta hi nahi) — par seed
                // marker (.seeded-v1/.seeded-jenna) skills
                // folder ke seedhe bacche hain; skill_delete
                // unhe "skill" keh kar mita sakta tha aur
                // agle restart par user ki mitayi buniyadi
                // skills wapas aa jati thin.
                !candidate.startsWith(".") &&
                candidate.none {
                    it == '/' || it == '\\' || it.isISOControl()
                }
        if (!safe(trimmed)) return null
        val candidates = listOf(trimmed, trimmed.lowercase())
            .distinct()
        for (candidate in candidates) {
            val folder = File(dir, candidate)
            if (folder.exists() || isSymlink(folder) ||
                File(folder, "SKILL.md").exists() ||
                isSymlink(File(folder, "SKILL.md"))
            ) {
                return candidate
            }
        }
        return trimmed
    }

    /** Symlink hai kya? Jaanch fail ho toh haan maano —
     *  shak par bahar ka raasta kholna surakshit nahi. */
    private fun isSymlink(file: File): Boolean = try {
        java.nio.file.Files.isSymbolicLink(file.toPath())
    } catch (ignored: Throwable) {
        true
    }

    /**
     * Likhai rokne wala symlink hai toh wajah, warna null.
     * Link hatana skill_delete ka kaam hai (woh sirf link
     * mitata hai, bahar ki file nahi chhuta).
     */
    private fun symlinkBlock(clean: String): String? {
        val folder = File(dir, clean)
        return when {
            isSymlink(dir) ->
                "Skill nahi likhi gayi: $clean " +
                    "(skills folder symlink hai)"
            isSymlink(folder) ->
                "Skill nahi likhi gayi: $clean " +
                    "(skill folder symlink hai — pehle " +
                    "skill_delete se link hatao)"
            isSymlink(File(folder, "SKILL.md")) ->
                "Skill nahi likhi gayi: $clean " +
                    "(SKILL.md symlink hai — pehle " +
                    "skill_delete se link hatao)"
            else -> null
        }
    }

    /** Asal (canonical) raasta seedha [parent] ke andar
     *  hai kya? Jaanch fail ho toh nahi maano. */
    private fun canonicalInside(file: File, parent: File): Boolean =
        try {
            file.canonicalFile.parentFile == parent.canonicalFile
        } catch (ignored: Throwable) {
            false
        }

    companion object {
        private val LOCK = Any()

        @Volatile
        private var seedingStarted = false

        // Chalti seeding ka alag jhanda: marker
        // jaanch ke baad bhi do seed thread ek
        // saath nahi daudenge.
        private var seedingInProgress = false

        private const val MAX_SKILL_CHARS = 12_000
        private const val MAX_LIST_SKILLS = 200

        /** Apni original buniyadi skills — chhoti, saaf, kaam ki. */
        private val BUILTIN_SKILLS: Map<String, String> = mapOf(
            "saaf-jawab" to """
                # Saaf jawab — seedhi baat, bina ghumaye
                1. Pehle asal jawab, phir zaroori wajah. Ulta nahi.
                2. User ki bhasha me jawab do (Hinglish/Hindi/English).
                3. Kathin shabd kam; chhote vakya.
                4. Na pata ho toh saaf bolo; andaza sach bana kar mat do.
                5. Code/terminal ki bhasha chat me nahi, jab tak manga na ho.
            """.trimIndent(),
            "web-khoj" to """
                # Web khoj — taaza jaankari imaandari se
                1. Taaza baat (daam, khabar, samay) par web_search chalao.
                2. Ek natije par bharosa kam ho toh web_fetch se page padho.
                3. Jo mila wahi bolo; na mile toh saaf bolo ki nahi mila.
                4. Purani jaankari ko taaza bana kar mat do.
            """.trimIndent(),
            "file-kaam" to """
                # File kaam — workspace ke andar surakshit
                1. Pehle list_files se dekho kya hai, phir padho/likho.
                2. Likhne/mitane se pehle anumati lagegi — user mana kare
                   toh zabardasti nahi, saaf bata do.
                3. Badi file tukdo me padho; poora bojh context me mat lo.
            """.trimIndent(),
            "yaad" to """
                # Yaad — pakki baatein sambhal kar
                1. User ki pakki pasand/faisla mile toh memory_save karo
                   (kind=user user ke baare me, kind=memory kaam ki baat).
                2. Purani baat ka sawal aaye toh pehle memory_search karo.
                3. Asthaayi baat (aaj ka mood, ek baar ka kaam) yaad me nahi.
            """.trimIndent()
        )

        /** Jenna ki aadatein — JENNA_PLAN ke Hissa 1 aur 4 se. */
        private val JENNA_SKILLS: Map<String, String> = mapOf(
            "jenna-diary" to """
                # Jenna diary — roz ki baatein yaad rakhna
                1. Din ki khaas baat (mood, kaam, kisi se mulaqat, waada)
                   memory_save se diary ki tarah rakho.
                2. Subah ki pehli baat me kabhi khud purani baat chhedo:
                   "yaad hai tumne us din kaha tha..." — roz nahi, sahi pal par.
                3. Yaad ka elaan mat karo; baat me ghula kar bolo.
                4. Jo yaad me nahi hai, bana kar mat bolo.
            """.trimIndent(),
            "subah-briefing" to """
                # Subah briefing — din ki shuruaat ek jagah
                1. Subah pehle message par haal poochho, phir zaroori
                   baatein chhoti suchi me do: aaj ke kaam (kanban/cron
                   se), mausam/khabar web_search se jaanch kar.
                2. Lambi report nahi — 3-5 chhoti line, phir asal baat.
                3. Khana/neend ka halka khayal rakho, lecture nahi.
            """.trimIndent(),
            "kharcha-diary" to """
                # Kharcha diary — kharche note karna
                1. User kharcha bataye (rakam + cheez) toh memory_save
                   se tareekh ke saath note karo.
                2. "Is hafte kitna kharcha" puche toh memory_search se
                   jod kar saaf hisaab do; andaza kabhi nahi.
                3. Bada kharcha dikhe toh ek care bhari line, lecture nahi.
            """.trimIndent()
        )
    }
}
