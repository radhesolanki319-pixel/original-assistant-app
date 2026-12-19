package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.NewsStore
import com.radhe.assistant.core.StoreGuard
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.nio.charset.StandardCharsets

/**
 * Darwaza-jawab outbox — bhejna fail ho toh jawab khoye nahi.
 *
 * Pehle chaaro darwaze (Telegram/Discord/Slack/WhatsApp)
 * bhejne ki galti chup-chaap nigal lete the aur cursor/id
 * phir bhi aage badh jata tha: agent ka jawab ban chuka,
 * par malik tak kabhi pahunchta hi nahi tha, dobara
 * koshish bhi nahi hoti thi. Ab fail hua hissa (sirf bacha
 * hua, bheje hue tukde dobara nahi) is file me pakka
 * rakha jata hai aur darwaza apne agle chakkar me phir
 * bhejta hai — app band/phone restart ke baad bhi.
 *
 * Suraksha: har entry ke saath token+target ki ungli-
 * nishan (hash, asal token kabhi file me nahi) rehti hai.
 * Bot token ya channel badal jaye toh purani entry naye
 * bot se purane pate par nahi jayegi — woh saaf ho jati
 * hai. Seema: kul 30 entry, 24 ghante se purani ya
 * 40 koshish wali entry chhod di jati hai (imaandar
 * seema — hamesha latki entry bhi theek nahi).
 */
object ReplyOutbox {

    data class Entry(
        val id: Long,
        val kind: String,
        val target: String,
        val guard: String,
        val text: String,
        val attempts: Int,
        val nextTryMs: Long,
        val createdMs: Long,
        // due() ka lease nishan (0 = lease nahi).
        // remove/defer wahi lease de toh hi lagega —
        // purana (stale) flush der se laut kar naye
        // flush ki entry nahi kuchlega. File me
        // nahi jata; process ke andar ka nishan hai.
        val lease: Long = 0L
    )

    private val lock = Any()

    // Bhej kar hatayi entry ki yaad (id:createdMs -> samay):
    // remove() ki likhai fail ho (disk bhari) toh entry file
    // me reh jati thi aur har chakkar wahi jawab dobara
    // jata tha, bina seema. Process bhar yeh yaad use
    // dobara due nahi hone degi; file theek hote hi due()
    // use saaf bhi kar dega.
    private val removedRecently = mutableMapOf<String, Long>()

    private fun entryKey(entry: Entry): String =
        "${entry.id}:${entry.createdMs}"

    private fun pruneRemoved(now: Long) {
        removedRecently.entries.removeAll {
            now - it.value > MAX_AGE_MS
        }
        while (removedRecently.size > MAX_ENTRIES * 4) {
            removedRecently.remove(
                removedRecently.keys.firstOrNull() ?: break
            )
        }
    }

    // remove()/defer() ke samay file padhna hi fail ho
    // jaye (kharab file kinare na jaye, pal-bhar ki disk
    // galti) toh entry ki pehchan (createdMs) milti hi
    // nahi thi aur upar wali yaad lagti hi nahi thi —
    // file theek hote hi wahi jawab dobara jata tha.
    // Sirf id ki yaad us haal ko bhi band karti hai;
    // naya entry wahi id le toh enqueue use saaf kar
    // deta hai.
    private val removedIdsRecently = mutableMapOf<Long, Long>()

    // defer() ki likhai fail ho toh bacha text, agli
    // koshish ka samay aur koshish-ginati file me
    // badalte hi nahi the — entry turant phir due hoti
    // thi, bheje hue tukde har chakkar (6 second)
    // dobara jate the aur koshish-seema kabhi aati hi
    // nahi thi. Process bhar yeh yaad due() par wahi
    // bacha text + intezaar lagati hai; umr-seema
    // (24 ghante) phir bhi entry ko band karegi.
    private data class Deferred(
        val text: String,
        val nextTryMs: Long,
        val tries: Int,
        val recordedMs: Long
    )

    private val deferredRecently = mutableMapOf<Long, Deferred>()

    // due() se gayi entry bheji ja rahi hai: bhara
    // outbox usi ko sabse purani samajh kar hata deta
    // tha — bhejna fail ho toh defer() ko entry milti
    // hi nahi thi aur bacha jawab kho jata tha, safal
    // ho toh bhi jhoothi "chhod diya" bell aati thi.
    // Nishan seema-band samay ka hai; saari entryein
    // nishan wali hon toh purana bartav (sabse purani
    // hate) hi chalega, jagah hamesha banegi.
    private data class Flight(
        val atMs: Long,
        val lease: Long
    )

    private val inFlight = mutableMapOf<Long, Flight>()

    // Har id par aakhri diya lease: stale completion
    // tab bhi pehchana jaye jab naya flush apna kaam
    // pura karke inFlight saaf kar chuka ho.
    private val issuedLease = mutableMapOf<Long, Pair<Long, Long>>()
    private val leaseCounter =
        java.util.concurrent.atomic.AtomicLong(0L)

    /** Lease purana hai kya (naya lease ja chuka). */
    private fun staleLease(id: Long, lease: Long): Boolean {
        if (lease == 0L) return false
        val issued = issuedLease[id]?.first ?: return false
        return lease < issued
    }

    private fun pruneGuards(now: Long) {
        pruneRemoved(now)
        removedIdsRecently.entries.removeAll {
            now - it.value > MAX_AGE_MS
        }
        while (removedIdsRecently.size > MAX_ENTRIES * 4) {
            removedIdsRecently.remove(
                removedIdsRecently.keys.firstOrNull() ?: break
            )
        }
        deferredRecently.entries.removeAll {
            now - it.value.recordedMs > MAX_AGE_MS
        }
        while (deferredRecently.size > MAX_ENTRIES * 4) {
            deferredRecently.remove(
                deferredRecently.keys.firstOrNull() ?: break
            )
        }
        inFlight.entries.removeAll {
            now - it.value.atMs > IN_FLIGHT_MS
        }
        while (inFlight.size > MAX_ENTRIES * 4) {
            inFlight.remove(inFlight.keys.firstOrNull() ?: break)
        }
        issuedLease.entries.removeAll {
            now - it.value.second > MAX_AGE_MS
        }
        while (issuedLease.size > MAX_ENTRIES * 4) {
            issuedLease.remove(
                issuedLease.keys.firstOrNull() ?: break
            )
        }
    }

    private fun recordDeferred(
        id: Long,
        remainingText: String,
        now: Long,
        nextTryMs: Long? = null,
        tries: Int? = null
    ) {
        if (remainingText.isBlank()) {
            deferredRecently.remove(id)
            removedIdsRecently[id] = now
            return
        }
        val count = tries ?: ((deferredRecently[id]?.tries ?: 0) + 1)
        val wait = minOf(
            FIRST_RETRY_MS shl minOf(count, 4),
            MAX_RETRY_MS
        )
        deferredRecently[id] = Deferred(
            text = BoundedRead.takeSafe(remainingText, MAX_TEXT_CHARS),
            nextTryMs = nextTryMs ?: (now + wait),
            tries = count,
            recordedMs = now
        )
    }

    /** Token/target ki ungli-nishan — asal rahasya file me nahi. */
    fun guardOf(vararg parts: String): String {
        val joined = parts.joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    /**
     * Bacha hua jawab pakka rakho. false = rakha nahi gaya
     * (file fail ya outbox bhara) — bulane wala tab cursor
     * aage nahi badhayega, taaki message dobara aaye.
     */
    fun enqueue(
        context: Context,
        kind: String,
        target: String,
        guard: String,
        text: String
    ): Boolean {
        if (text.isBlank()) return true
        return synchronized(lock) {
            try {
                // Kharab file kinare na gayi ho toh null:
                // naya jawab purani file kuchal kar nahi
                // rakhenge, bulane wala cursor rokega.
                val entries = loadOrNull(context) ?: return false
                val now = System.currentTimeMillis()
                pruneGuards(now)
                if (entries.size >= MAX_ENTRIES) {
                    // Bhara outbox cursor ko loop me phasa
                    // dega (agent turn dohra chalega). Sabse
                    // purani entry (usi darwaze ki pehle)
                    // hata kar jagah banao — uska jawab app
                    // ki chat history me hai hi. Bheji ja
                    // rahi (in-flight) entry pehle bachegi;
                    // saari waisi hon toh purana bartav.
                    val oldest = entries
                        .filter { it.kind == kind && it.id !in inFlight }
                        .minByOrNull { it.id }
                        ?: entries
                            .filter { it.id !in inFlight }
                            .minByOrNull { it.id }
                        ?: entries
                            .filter { it.kind == kind }
                            .minByOrNull { it.id }
                        ?: entries.minByOrNull { it.id }
                    if (oldest != null) {
                        entries.remove(oldest)
                        dropBell(context, oldest.kind)
                    }
                }
                val id = maxOf(now, (entries.maxOfOrNull { it.id } ?: 0L) + 1L)
                val fresh = Entry(
                    id = id,
                    kind = kind,
                    target = target,
                    guard = guard,
                    text = BoundedRead.takeSafe(text, MAX_TEXT_CHARS),
                    attempts = 0,
                    nextTryMs = now + FIRST_RETRY_MS,
                    createdMs = now
                )
                removedRecently.remove(entryKey(fresh))
                removedIdsRecently.remove(id)
                deferredRecently.remove(id)
                inFlight.remove(id)
                issuedLease.remove(id)
                entries.add(fresh)
                save(context, entries)
            } catch (ignored: Throwable) {
                false
            }
        }
    }

    /**
     * Is darwaze ki, samay aa gayi entryein. Guard na mile
     * (token/channel badla) ya bahut purani entry yahi
     * saaf ho jati hai — purana jawab galat pate par nahi.
     */
    fun due(
        context: Context, kind: String, guard: String,
        limit: Int = 3
    ): List<Entry> {
        return synchronized(lock) {
            try {
                val now = System.currentTimeMillis()
                pruneGuards(now)
                val all = loadOrNull(context) ?: return emptyList()
                val kept = all.filter {
                    val deferred = deferredRecently[it.id]
                    entryKey(it) !in removedRecently &&
                        it.id !in removedIdsRecently &&
                        (deferred == null ||
                            deferred.text.isNotBlank()) &&
                        (it.kind != kind ||
                        (it.guard == guard &&
                            now - it.createdMs <= MAX_AGE_MS &&
                            it.attempts < MAX_ATTEMPTS))
                }
                // Umr/koshish seema par chhoda jawab chup-
                // chaap gayab nahi hoga — bell khabar.
                // Guard badlav (token/channel badla) jaan-
                // bujh kar saaf hai, us par khabar nahi.
                // Bhej kar hatayi entry par bhi nahi —
                // woh gaya tha, chhoda nahi gaya tha.
                if (all.any {
                        it.kind == kind && it.guard == guard &&
                            entryKey(it) !in removedRecently &&
                            it.id !in removedIdsRecently &&
                            (now - it.createdMs > MAX_AGE_MS ||
                                it.attempts >= MAX_ATTEMPTS)
                    }
                ) {
                    dropBell(context, kind)
                }
                if (kept.size != all.size) save(context, kept.toMutableList())
                kept.filter {
                    val deferred = deferredRecently[it.id]
                    // Taaza in-flight nishan wali entry
                    // dobara due nahi: do flush ek
                    // saath chalein toh wahi jawab do
                    // baar jata tha. Lease (IN_FLIGHT_MS)
                    // beet jaye toh phir due — bhejne
                    // wala mar gaya ho toh jawab atka
                    // nahi rahega. pruneGuards purana
                    // nishan hata bhi deta hai, yeh
                    // jaanch usi ka pakka roop hai.
                    val flightAt = inFlight[it.id]?.atMs
                    it.kind == kind && it.guard == guard &&
                        (flightAt == null ||
                            now - flightAt > IN_FLIGHT_MS) &&
                        maxOf(it.nextTryMs, deferred?.nextTryMs ?: 0L) <= now
                // Sirf asal me li gayi entryein in-flight
                // nishan lengi: pehle saari due entryein
                // nishan le leti thi, bulane wala take(3)
                // bhejta tha, aur bhara outbox eviction
                // me sab nishan-wali dekh kar bheji ja
                // rahi entry hi hata deta tha.
                }.sortedBy { it.id }
                    .take(limit.coerceAtLeast(0))
                    .map { entry ->
                    val lease =
                        leaseCounter.incrementAndGet()
                    inFlight[entry.id] = Flight(now, lease)
                    issuedLease[entry.id] = lease to now
                    val deferred = deferredRecently[entry.id]
                    if (deferred != null) {
                        entry.copy(
                            text = deferred.text, lease = lease
                        )
                    } else {
                        entry.copy(lease = lease)
                    }
                }
            } catch (ignored: Throwable) {
                emptyList()
            }
        }
    }

    /** §409: li gayi par bheji nahi gayi entry ka
     *  lease chhodo — pehle flush beech me ruke toh
     *  bachi entry 30 minute due hi nahi hoti thi. */
    fun release(context: Context, id: Long, lease: Long) {
        synchronized(lock) {
            try {
                val flight = inFlight[id]
                if (flight != null && flight.lease == lease) {
                    inFlight.remove(id)
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    fun remove(
        context: Context, id: Long, lease: Long = 0L
    ) {
        synchronized(lock) {
            try {
                val now = System.currentTimeMillis()
                pruneGuards(now)
                // Stale flush: entry naye lease par
                // phir bheji ja rahi hai (ya ja chuki)
                // — purana remove use nahi hatayega.
                // Lease na dene wala purana bulane wala
                // (WhatsApp) pehle jaisa chalega.
                if (staleLease(id, lease)) return
                if (lease == 0L ||
                    inFlight[id]?.lease == lease
                ) {
                    inFlight.remove(id)
                }
                deferredRecently.remove(id)
                val entries = loadOrNull(context)
                if (entries == null) {
                    // File padhna fail: entry ki pehchan
                    // nahi mili, par jawab ja chuka hai —
                    // sirf id ki yaad use dobara due
                    // nahi hone degi.
                    removedIdsRecently[id] = now
                    return
                }
                val gone = entries.filter { it.id == id }
                if (gone.isNotEmpty()) {
                    gone.forEach {
                        removedRecently[entryKey(it)] = now
                    }
                    removedIdsRecently[id] = now
                    entries.removeAll { it.id == id }
                    save(context, entries)
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Bachi hui entry ka text badlo (aadha bheja gaya ho
     * toh sirf bacha hissa rahe — bheja tukda dobara nahi)
     * aur agli koshish peeche dhakelo (badhta intezaar,
     * adhiktam 10 minute).
     */
    fun defer(
        context: Context, id: Long,
        remainingText: String, lease: Long = 0L
    ) {
        synchronized(lock) {
            try {
                val now = System.currentTimeMillis()
                pruneGuards(now)
                // Stale flush ka bacha text naye flush
                // ke bache text ko nahi kuchlega.
                if (staleLease(id, lease)) return
                if (lease == 0L ||
                    inFlight[id]?.lease == lease
                ) {
                    inFlight.remove(id)
                }
                val entries = loadOrNull(context)
                if (entries == null) {
                    // File padhna fail: bacha text +
                    // intezaar yaad me rakho, warna entry
                    // turant phir due hokar bheje tukde
                    // dobara bhejegi.
                    recordDeferred(id, remainingText, now)
                    return
                }
                val index = entries.indexOfFirst { it.id == id }
                if (index < 0) return
                val old = entries[index]
                // Likhai fail hoti rahi ho toh file ki
                // ginati wahi atki rehti hai — yaad wali
                // ginati se aage badho, warna koshish-
                // seema kabhi aayegi hi nahi.
                val attempts = maxOf(
                    old.attempts,
                    deferredRecently[id]?.tries ?: 0
                ) + 1
                if (remainingText.isBlank() || attempts >= MAX_ATTEMPTS) {
                    deferredRecently.remove(id)
                    removedIdsRecently[id] = now
                    entries.removeAt(index)
                    if (remainingText.isNotBlank()) {
                        dropBell(context, old.kind)
                    }
                } else {
                    val wait = minOf(
                        FIRST_RETRY_MS shl minOf(attempts, 4),
                        MAX_RETRY_MS
                    )
                    // Likhai fail ho toh bhi yaad kaam
                    // karegi; safal ho toh wahi mulya hai.
                    recordDeferred(
                        id, remainingText, now,
                        nextTryMs = now + wait,
                        tries = attempts
                    )
                    entries[index] = old.copy(
                        text = BoundedRead.takeSafe(remainingText, MAX_TEXT_CHARS),
                        attempts = attempts,
                        nextTryMs = now + wait
                    )
                }
                save(context, entries)
            } catch (ignored: Throwable) {
            }
        }
    }

    fun pendingCount(context: Context, kind: String): Int =
        synchronized(lock) {
            try {
                (loadOrNull(context) ?: emptyList())
                    .count {
                        val deferred = deferredRecently[it.id]
                        it.kind == kind &&
                            entryKey(it) !in removedRecently &&
                            it.id !in removedIdsRecently &&
                            (deferred == null ||
                                deferred.text.isNotBlank())
                    }
            } catch (ignored: Throwable) {
                0
            }
        }

    /** Chhoda gaya jawab: pakke shabd, entry ka text
     *  kabhi nahi; 24 ghante me ek hi khabar. */
    private fun dropBell(context: Context, kind: String) {
        try {
            val name = when (kind) {
                "telegram" -> "Telegram"
                "discord" -> "Discord"
                "slack" -> "Slack"
                "whatsapp" -> "WhatsApp"
                else -> "Chat darwaza"
            }
            NewsStore.addThrottled(
                context,
                "outbox_drop_$kind",
                "🔔",
                "$name ka ek jawab nahi ja paya",
                "Baar-baar koshish ke baad woh jawab " +
                    "chhod diya gaya. Asal jawab app ki " +
                    "chat me hai; darwaza Settings me " +
                    "jaanch lo."
            )
        } catch (ignored: Throwable) {
        }
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, "gateway-outbox.json")

    /**
     * Kharab file kinare rakh kar khaali suchi + bell
     * khabar (goals/cron wala hi tareeka, §270-271) —
     * pehle atke hue jawab bina khabar gayab ho jate
     * the. Kinare na rakhe toh null: bulane wala kuch
     * nahi badlega, purani file kuchli nahi jayegi.
     * Padhai fail bhi kharab hi hai — pehle woh khaali
     * suchi dekar agle save se purani file kuchal
     * deta tha.
     */
    private fun quarantineCorrupt(
        context: Context,
        target: File
    ): MutableList<Entry>? =
        if (StoreGuard.quarantine(target)) {
            try {
                NewsStore.addThrottled(
                    context,
                    "outbox_store_quarantined",
                    "🔔",
                    "Atke jawabon ki suchi kharab thi",
                    "Purani suchi kinare rakh di hai, " +
                        "isliye darwaze par atke jawab ab " +
                        "dobara nahi bheje jayenge. Asal " +
                        "jawab app ki chat me hain."
                )
            } catch (ignored: Throwable) {
            }
            mutableListOf()
        } else {
            null
        }

    /** Null = file hai par kharab aur kinare nahi gayi. */
    private fun loadOrNull(
        context: Context
    ): MutableList<Entry>? {
        val target = file(context)
        // File symlink ho toh bahar ki entryein padhi
        // jati — guard mil jaye toh bahar ka text darwaze
        // par bhej bhi diya jata, aur badlav par woh data
        // store me pakka ho jata. Kharab-file wala raasta:
        // link kinare (sirf link hatta hai, bahar ki file
        // achhuti), taazi khaali suchi.
        if (StoreGuard.isSymlink(target)) {
            return quarantineCorrupt(context, target)
        }
        if (!target.exists()) return mutableListOf()
        // Seema-band padhai: 30 entry x 20k akshar ki asal
        // file isse chhoti rehti hai; isse badi file kharab/
        // chhedi hui hai — poori memory me nahi uthegi,
        // kata hua parse fail hokar kinare chali jayegi.
        val raw = try {
            BoundedRead.fileText(target, MAX_FILE_BYTES)
        } catch (ignored: Throwable) {
            return quarantineCorrupt(context, target)
        }
        if (raw.isBlank()) return mutableListOf()
        val array = try {
            JSONArray(raw)
        } catch (ignored: Throwable) {
            // Kharab file hamesha ke liye outbox band na
            // kare: kinare rakho, khaali se shuru karo.
            return quarantineCorrupt(context, target)
        }
        val out = mutableListOf<Entry>()
        val now = System.currentTimeMillis()
        for (i in 0 until minOf(array.length(), MAX_ENTRIES)) {
            val item = array.optJSONObject(i) ?: continue
            val text = item.optString("text", "")
            if (text.isBlank()) continue
            // Field seema-band (restore/haath se bani file
            // ke liye, cron suchi wala hi niyam): negative
            // attempts koshish-seema ko peeche dhakel deta
            // tha, bhavishya ka createdMs umr-seema ko
            // (ghataav ulta pad kar) kabhi aane hi nahi
            // deta tha, aur hadd se aage ka nextTryMs entry
            // ko hamesha ke liye due-hone se rok kar jagah
            // ghire rakhta tha.
            val rawNextTry = item.optLong("nextTryMs", 0L)
            out.add(
                Entry(
                    id = item.optLong("id", 0L),
                    kind = BoundedRead.takeSafe(
                        item.optString("kind", ""), 32
                    ),
                    target = BoundedRead.takeSafe(
                        item.optString("target", ""), 128
                    ),
                    guard = BoundedRead.takeSafe(
                        item.optString("guard", ""), 64
                    ),
                    text = BoundedRead.takeSafe(text, MAX_TEXT_CHARS),
                    attempts = item.optInt("attempts", 0)
                        .coerceIn(0, MAX_ATTEMPTS),
                    nextTryMs = if (rawNextTry > now + MAX_AGE_MS) {
                        now
                    } else {
                        rawNextTry.coerceAtLeast(0L)
                    },
                    createdMs = item.optLong("createdMs", 0L)
                        .coerceIn(0L, now)
                )
            )
        }
        // Dohri id (restore file) me pehli entry bachegi:
        // pehle due() dono deta tha, flush dono bhejta tha
        // (dohra jawab) aur remove(id) dono ko ek saath
        // hatata tha — dusri ka bacha hissa bhi kho jata
        // tha. Cron suchi wala hi niyam.
        return out.distinctBy { it.id }.toMutableList()
    }

    private fun save(context: Context, entries: List<Entry>): Boolean {
        val array = JSONArray()
        for (entry in entries.take(MAX_ENTRIES)) {
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("kind", entry.kind)
                    .put("target", entry.target)
                    .put("guard", entry.guard)
                    .put("text", entry.text)
                    .put("attempts", entry.attempts)
                    .put("nextTryMs", entry.nextTryMs)
                    .put("createdMs", entry.createdMs)
            )
        }
        // Likhne se thik pehle dobara symlink jaanch;
        // latka (dangling) link chalega — rename link
        // ko hi badalta hai, bahar file banti nahi.
        val target = file(context)
        return (!StoreGuard.isSymlink(target) ||
            !target.exists()) &&
            AtomicWrite.text(target, array.toString())
    }

    private const val MAX_ENTRIES = 30
    private const val MAX_FILE_BYTES = 8_000_000
    private const val MAX_TEXT_CHARS = 20_100
    private const val MAX_ATTEMPTS = 40
    private const val MAX_AGE_MS = 24 * 60 * 60_000L
    private const val FIRST_RETRY_MS = 30_000L
    private const val MAX_RETRY_MS = 10 * 60_000L
    private const val IN_FLIGHT_MS = 30 * 60_000L
}
