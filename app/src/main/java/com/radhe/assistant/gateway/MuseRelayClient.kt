package com.radhe.assistant.gateway

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Bina Tailscale app ke andar aane ka raasta
 * (user order 2026-12-17: "Tailscale app kyun install
 * karun, yeh andar aane wala rasta toh tum Jenna se
 * bana rahi ho na").
 *
 * Jenna khud relay server se lambi judai (long-poll)
 * rakhti hai. Muse relay par wahi maang bhejti hai jo
 * woh seedhe darwaze par bhejti thi, relay use Jenna
 * tak pahuncha deta hai, jawab wapas le jata hai.
 * Phone par koi alag app nahi, ghar ka pata jaanne ki
 * zaroorat nahi — Jenna bahar judti hai, isliye mobile
 * data/NAT ke peeche bhi chalta hai.
 *
 * Suraksha waisi hi: Muse Connection band ho toh yeh
 * bhi band. Chaabi poll aur jawab dono par jati hai,
 * relay sirf uska hash rakhta hai, aur maang Jenna tak
 * pahunche toh chaabi yahan dobara jaanchti hai
 * (MuseDoorServer.dispatch). Chaabi log me kabhi nahi.
 *
 * Relay code repo ke relay/ folder me hai, user ke
 * Render par muft chalta hai (jenna-relay).
 */
object MuseRelayClient {

    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    private var lastErrorWord: String = ""

    fun lastErrorWord(): String = lastErrorWord

    fun statusWord(): String = when {
        // Aakhri safal poll 40s se purana ho toh "judi
        // hai" jhooth hai — network marne par bhi wahi
        // dikhta rehta tha.
        connected &&
            System.currentTimeMillis() - lastPollOkMs < 40_000L ->
            "relay se judi hai"
        lastErrorWord ==
            "relay-dusri-jenna-judi-hai" ->
            "dusri Jenna pehle se judi hai"
        claimed -> "relay se jud rahi hai"
        else -> "relay band hai"
    }

    @Volatile
    private var lastPollOkMs = 0L

    @Volatile
    private var claimed = false

    @Volatile
    private var generation = 0L

    // Is judai ki pehchan: do Jenna ek hi chaabi se
    // juden toh relay pehli ko rakhta hai, dusri ko
    // 409 deta hai — pehle dono ek-dusre ko hata kar
    // tez ghumti thi aur maang galat phone ja sakti
    // thi. Nayi judai = nayi pehchan.
    @Volatile
    private var instanceId: String =
        java.util.UUID.randomUUID().toString()
    private var thread: Thread? = null

    // Maang id -> entry (payload null = kaam chal
    // raha hai; completedAtMs = jawab taiyaar hone
    // ka samay, purani entry hatane ki umar-jaanch
    // ke liye). Relay poll-jawab kho jane par maang
    // dobara bhej sakta hai (ack na mile toh); yahi
    // suchi dohra kaam rok ti hai — chal raha ho toh
    // sirf ack dobara, jawab taiyaar ho toh wahi
    // jawab dobara.
    private class SeenEntry(
        var payload: ByteArray?,
        var completedAtMs: Long,
        // Kaam ki ungli-nishan: wahi id par alag kaam
        // aaye toh cached jawab nahi, 409 jayega
        // (disk wale raaste par yeh pehle se tha,
        // yaad wale par nahi tha).
        val fingerprint: String = ""
    )

    private val seen = LinkedHashMap<String, SeenEntry>()

    // Relay cancel khabar: ack ho chuki maang ka
    // caller kat jaye (ya intezaar khatam ho)
    // toh relay agle poll par {cancelled:[id]}
    // bhejta hai. Nishan yaha rehta hai, chalta
    // answer() use dispatch ke isCancelled me
    // deta hai — message turn / music / screen /
    // open-app beech me rukte hain. Kaam khatam
    // hote hi nishan hat jata hai taaki wahi
    // idempotency id ki asal retry zeher na
    // khaye; 10 minute purana nishan bhi bekaar.
    private val cancelledIds =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    // §450: cancel khabar ki pakki raseed — relay
    // ab raseed maangega, warna wahi cancel khabar
    // har poll par dohrati rahegi (ya kho jayegi).
    // Jo id asal me cancelledIds me record ho
    // jayein, woh yaha pending-ack me rehti hain;
    // agla poll unhe x-cancel-ack-ids header me
    // bhejta hai. Ack pending se tabhi hatega jab
    // woh poll asal me safal 200 jawab le aaye —
    // network fail par ack bacha rahega, relay
    // cancel dobara bhejega aur phone dobara ack
    // karega (idempotent: cancelledIds map wahi
    // hai, dohra nishan nuksan nahi karta).
    // Seema-band: ginati cap + 10 minute umar,
    // header hamesha seema me (neeche snapshot).
    // Purana relay yeh header ignore kar dega,
    // koi nuksan nahi.
    private val pendingCancelAck =
        LinkedHashMap<String, Long>()

    private fun noteCancelled(ids: org.json.JSONArray) {
        val now = System.currentTimeMillis()
        cancelledIds.entries.removeAll {
            now - it.value > 600_000L
        }
        val recorded = LinkedHashSet<String>()
        for (i in 0 until ids.length()) {
            val id = ids.optString(i)
            if (id.isNotBlank() && id.length <= 200) {
                cancelledIds[id] = now
                recorded.add(id)
            }
        }
        while (cancelledIds.size > 256) {
            val oldest = cancelledIds.entries
                .minByOrNull { it.value }?.key ?: break
            cancelledIds.remove(oldest)
        }
        // §450: sirf wahi id ack ke liye rakho jo
        // seema-trim ke baad bhi asal me record
        // hain — jo nishan laga hi nahi, uski
        // raseed jhooth hogi aur relay cancel
        // bhejna band kar dega.
        synchronized(pendingCancelAck) {
            prunePendingCancelAckLocked(now)
            for (id in recorded) {
                if (cancelledIds.containsKey(id)) {
                    // Dobara aayi khabar par umar
                    // taaza aur kataar me peeche —
                    // purani entry pehle ack hogi.
                    pendingCancelAck.remove(id)
                    pendingCancelAck[id] = now
                }
            }
            while (pendingCancelAck.size > 256) {
                val oldest = pendingCancelAck.keys
                    .firstOrNull() ?: break
                pendingCancelAck.remove(oldest)
            }
        }
    }

    /** pendingCancelAck taale ke andar bulao. */
    private fun prunePendingCancelAckLocked(now: Long) {
        // Umar khatam ack gir jaye toh nuksan nahi:
        // relay cancel khabar dobara bhejega aur
        // phone use phir record karke ack karega.
        pendingCancelAck.entries.removeAll {
            now - it.value > 600_000L
        }
    }

    /**
     * §450: is poll ke header me jaane wale ack
     * id — header lambai seema me bandhe (id 200
     * akshar tak ke ho sakte hain; bina seema
     * header relay/proxy ki header-seema tod
     * sakta tha). Seema se bahar bache id pending
     * me rehte hain, agle poll par jayenge.
     */
    private fun pendingCancelAckSnapshot(): List<String> {
        synchronized(pendingCancelAck) {
            prunePendingCancelAckLocked(
                System.currentTimeMillis()
            )
            val picked = ArrayList<String>()
            var headerChars = 0
            for (id in pendingCancelAck.keys) {
                val extra = id.length +
                    if (picked.isEmpty()) 0 else 1
                if (headerChars + extra > 4_000) break
                headerChars += extra
                picked.add(id)
            }
            return picked
        }
    }

    /**
     * §450: poll safal 200 le aaya, toh sirf wahi
     * ack pending se hatao jo us poll ke header
     * me asal me gaye the — poll ke beech aaye
     * naye cancel id is raseed me nahi the, woh
     * agle poll par jayenge.
     */
    private fun confirmCancelAck(sentIds: List<String>) {
        if (sentIds.isEmpty()) return
        synchronized(pendingCancelAck) {
            for (id in sentIds) {
                pendingCancelAck.remove(id)
            }
        }
    }

    // Pakki (disk wali) dedup: upar wali suchi sirf
    // process ki yaad me thi — phone process mare
    // (OOM/update/reboot) toh relay wahi id dobara
    // bhejta tha aur kaam (message/music/open-app)
    // do baar ho jata tha. Ab kaam shuru hone se
    // PEHLE id ka nishan disk par pakka hota hai
    // (started), pura hone par done. Jawab body disk
    // par kabhi nahi (notification/file content) —
    // restart ke baad dohra aaye toh outcome_unknown
    // jawab jayega, kaam dobara nahi hoga. Band/
    // chaabi-badlav par bhi yeh nahi mitta: id ya toh
    // relay ki nayi UUID hai ya chaabi-bandhi
    // idempotency id, purani chaabi ka jawab isse
    // leak nahi hota. 24 ghante baad entry marti hai
    // (caller ki retry seema usse chhoti hai).
    private class PersistedEntry(
        var done: Boolean,
        var atMs: Long,
        val fingerprint: String
    )

    private val persistedSeen =
        LinkedHashMap<String, PersistedEntry>()
    private var persistedLoaded = false
    private val persistLock = Any()

    private fun fingerprintOf(request: JSONObject): String {
        val raw = request.optString("method", "GET") +
            "\n" + request.optString("path", "/") +
            "\n" + request.optString("query", "") +
            "\n" + request.optString("body", "")
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
    }

    /** seen taale ke andar bulao. */
    private fun prunePersistedLocked() {
        val now = System.currentTimeMillis()
        val iterator = persistedSeen.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.atMs >
                24L * 60 * 60 * 1000
            ) {
                iterator.remove()
            }
        }
        // Seema: sabse purane done pehle hato; started
        // umar se pehle kabhi nahi (woh dohra-rok hai).
        while (persistedSeen.size > 256) {
            val oldestDone = persistedSeen.entries
                .filter { it.value.done }
                .minByOrNull { it.value.atMs } ?: break
            persistedSeen.remove(oldestDone.key)
        }
    }

    /** seen taale ke andar bulao; ek hi baar padhta hai. */
    private fun loadPersistedLocked(context: Context) {
        if (persistedLoaded) return
        persistedLoaded = true
        try {
            val file = java.io.File(
                context.filesDir, "relay-seen.json"
            )
            if (!file.isFile || file.length() > 262_144L) {
                return
            }
            val seenText =
                file.readText(StandardCharsets.UTF_8)
            if (jsonTooDeep(seenText)) return
            val root = JSONObject(seenText)
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                if (id.isBlank() || id.length > 200) continue
                val entry = root.optJSONObject(id) ?: continue
                persistedSeen[id] = PersistedEntry(
                    done = entry.optBoolean("d", false),
                    atMs = entry.optLong("t", 0L),
                    fingerprint = entry.optString("f", "")
                )
            }
            prunePersistedLocked()
        } catch (ignored: Throwable) {
            // Tooti file = khaali suchi; agla persist
            // use saaf roop me dobara likh dega.
            persistedSeen.clear()
        }
    }

    /**
     * Disk par pakka karo (tmp + fsync + rename).
     * Snapshot seen taale me, likhai persistLock me —
     * do likhaiyaan ulta kram me nahi padengi.
     */
    private fun persistSeen(context: Context): Boolean =
        synchronized(persistLock) {
            try {
                val text = synchronized(seen) {
                    prunePersistedLocked()
                    val root = JSONObject()
                    for ((id, entry) in persistedSeen) {
                        root.put(
                            id,
                            JSONObject()
                                .put("d", entry.done)
                                .put("t", entry.atMs)
                                .put("f", entry.fingerprint)
                        )
                    }
                    root.toString()
                }
                val dir = context.filesDir
                val tmp = java.io.File(dir, "relay-seen.tmp")
                java.io.FileOutputStream(tmp).use { out ->
                    out.write(
                        text.toByteArray(StandardCharsets.UTF_8)
                    )
                    out.flush()
                    out.fd.sync()
                }
                val target = java.io.File(dir, "relay-seen.json")
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return@synchronized false
                }
                true
            } catch (ignored: Throwable) {
                false
            }
        }

    // Ek saath jawab-thread ki seema: pehle har maang
    // bina seema naya thread banati thi. Slot na mile
    // toh na ack, na thread — relay maang dobara
    // bhejega, kaam khoyega nahi.
    private val answerSlots =
        java.util.concurrent.Semaphore(8)

    /**
     * Suchi seema me rakho: sabse purane taiyaar jawab
     * pehle hato, chal raha kaam (null) kabhi nahi —
     * hata toh redelivery par wahi kaam dobara chalega.
     * Pehle sirf sabse purani entry hat ti thi; woh chal
     * raha kaam ho toh suchi bina seema badhti thi.
     */
    private fun trimSeen() {
        synchronized(seen) {
            // Ginati ke saath kul-bytes seema bhi:
            // 64 jawab x 900 KB ~57 MB heap me hamesha
            // pada rehta tha (notification/file wale
            // jawab samet) — kam-RAM phone par OOM.
            // Par taaza taiyaar jawab turant hatana
            // khatarnak hai: relay ki redelivery usi
            // beech aaye toh entry gayab dekh kar wahi
            // kaam dobara chalega. Isliye ~300s se
            // purana taiyaar jawab hi aam seema (64 /
            // 8 MB) par hatega. Keemat: bheed me suchi
            // kuch der seema se upar reh sakti hai.
            // Sirf sakht seema (256 entry / 16 MB)
            // umar-jaanch todti hai — wahan OOM ka
            // khatra dohre kaam se bada hai; woh bachi
            // hui keemat jaan-bujh kar hai, kyunki
            // itni bheed me redelivery ka woh pal
            // pakadna mushkil hai par mumkin hai.
            val now = System.currentTimeMillis()
            var totalBytes = seen.values.sumOf {
                it.payload?.size?.toLong() ?: 0L
            }
            val iterator = seen.entries.iterator()
            while ((seen.size > 64 ||
                    totalBytes > 8L * 1024 * 1024) &&
                iterator.hasNext()
            ) {
                val entry = iterator.next().value
                val value = entry.payload ?: continue
                val hardCap = seen.size > 256 ||
                    totalBytes > 16L * 1024 * 1024
                if (!hardCap &&
                    now - entry.completedAtMs <= 300_000L
                ) {
                    continue
                }
                totalBytes -= value.size
                iterator.remove()
            }
        }
    }

    /** Settings ke hisaab se chalu/band rakho (idempotent). */
    fun refresh(context: Context) {
        // §385: padhai + faisla ek hi taale me
        // (MuseDoorServer.refresh wala hi jaal —
        // purani padhai par band ke baad start).
        synchronized(this) {
            val enabled = try {
                AssistantApp.from(context).settings.museDoorEnabled
            } catch (ignored: Throwable) {
                false
            }
            if (enabled) start(context) else stop()
        }
    }

    fun start(context: Context) {
        val gen: Long
        synchronized(this) {
            if (claimed) return
            claimed = true
            gen = ++generation
            // instanceId process bhar ek hi: har start
            // par nayi pehchan banne se band/chalu ke
            // beech purana poll (40s tak relay par atka)
            // aur naya poll takrate the — relay khud ko
            // dusri Jenna samajh kar 409 deta tha.
        }
        val appContext = context.applicationContext
        // Thread banana/start fail ho (native-thread
        // OOM) toh claimed hamesha sach reh jata tha
        // aur watchdog ka har refresh bekaar — relay
        // process restart tak mari rehti thi. Fail
        // par claim wapas (GatewayServer wala jaal).
        try { val t =
            Thread {
            var backoffMs = 2_000L
            try {
                while (gen == generation) {
                    val settings = try {
                        AssistantApp.from(appContext).settings
                    } catch (ignored: Throwable) {
                        null
                    }
                    if (settings == null || !settings.museDoorEnabled) break
                    val base = settings.museRelayUrl
                    val token = settings.museToken()
                    if (base.isBlank() || token.isBlank()) break
                    try {
                        // Chaabi sirf https par jayegi —
                        // saade http pate par kabhi nahi.
                        if (!base.startsWith("https://")) {
                            throw IllegalStateException(
                                "relay-pata-https-nahi"
                            )
                        }
                        val pollStartedAt =
                            android.os.SystemClock
                                .elapsedRealtime()
                        val request = poll(base, token)
                        // §385: band ke baad lauta purana
                        // poll connected=true na lagaye —
                        // status jhootha "judi hai" bolta
                        // tha jabki relay band thi.
                        if (gen == generation) {
                            connected = true
                            lastPollOkMs =
                                System.currentTimeMillis()
                            lastErrorWord = ""
                        }
                        backoffMs = 2_000L
                        // Cancel khabar maang nahi hai:
                        // nishan lagao, answer thread
                        // mat banao, poll aage chalao.
                        val cancelIds =
                            request?.optJSONArray("cancelled")
                        if (cancelIds != null &&
                            gen == generation
                        ) {
                            noteCancelled(cancelIds)
                        } else if (request != null && gen == generation &&
                            answerSlots.tryAcquire()
                        ) {
                            // Maang ka kaam alag thread par —
                            // lamba message poll ko na roke,
                            // agli maang bhi aa sake. Slot
                            // na mile toh upar hi ruk gaya:
                            // na ack gaya, na thread bana —
                            // relay maang dobara bhejega.
                            try {
                                Thread {
                                    try {
                                        answer(appContext, base, token, request, gen)
                                    } catch (ignored: Throwable) {
                                    } finally {
                                        answerSlots.release()
                                    }
                                }.apply { isDaemon = true; start() }
                            } catch (ignored: Throwable) {
                                // Thread bana hi nahi —
                                // slot wapas, ack bhi nahi
                                // gaya, relay dobara bhejega.
                                answerSlots.release()
                            }
                        }
                        // Turant 204/khaali jawab par tight
                        // poll chakkar na ghume (relay/
                        // battery par bojh): do poll ke
                        // beech kam-se-kam 1.5s ka antar.
                        // Lamba hold/maang wala poll pehle
                        // hi isse zyada le chuka hota hai,
                        // waha deri nahi lagegi.
                        val pollTookMs =
                            android.os.SystemClock
                                .elapsedRealtime() -
                                pollStartedAt
                        if (pollTookMs < 1_500L &&
                            gen == generation
                        ) {
                            try {
                                Thread.sleep(
                                    1_500L - pollTookMs
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    } catch (error: Throwable) {
                        // Purani peedhi ka thread nayi
                        // judai ki haalat na bigade.
                        if (gen == generation) {
                            connected = false
                            lastErrorWord =
                                error.message?.takeIf {
                                    it.startsWith("relay")
                                } ?: error.javaClass.simpleName
                        }
                        try {
                            Thread.sleep(backoffMs)
                        } catch (ignored: Throwable) {
                        }
                        backoffMs =
                            (backoffMs * 2).coerceAtMost(60_000L)
                    }
                }
            } finally {
                synchronized(this@MuseRelayClient) {
                    if (gen == generation) {
                        claimed = false
                        connected = false
                    }
                    if (thread === Thread.currentThread()) {
                        thread = null
                    }
                }
            }
        }
        t.isDaemon = true
        t.name = "muse-relay"
        // §385: saunpna + start ek hi taale me —
        // beech me stop() aaye toh purana poll
        // thread shuru hi nahi hoga.
        synchronized(this) {
            if (gen == generation) {
                thread = t
                t.start()
            }
        }
        } catch (ignored: Throwable) {
            synchronized(this) {
                if (gen == generation) {
                    claimed = false
                    thread = null
                }
            }
        }
    }

    fun stop() {
        synchronized(this) {
            generation++
            claimed = false
            connected = false
            thread = null
        }
        // Band/chaabi-badlav par taiyaar jawab cache
        // saaf — purani chaabi ke jawab (notification/
        // file content) nayi peedhi me pade na rahein.
        // Chal raha kaam (null) rehta hai taaki wahi
        // kaam dohra na chale.
        synchronized(seen) {
            val iterator = seen.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.payload != null) {
                    iterator.remove()
                }
            }
        }
        // §379: band/chaabi-badlav par pending pairing
        // bhi saaf — purana code dinon baad taaza
        // window ke saath phir register nahi hoga.
        // (Pairing khud rotation ke baad stop() bulati
        // hai, pending uske baad banta hai — woh nahi
        // mitega.)
        pendingPairCode = null
        pendingPairToken = null
        pendingPairAtMs = 0L
        // §450: band/chaabi-badlav par pending
        // cancel-ack bhi saaf — purani chaabi ke
        // kamre ke id nayi chaabi ke poll par
        // nahi jayenge. Nuksan nahi: wahi chaabi
        // se phir judne par relay cancel khabar
        // dobara bhejega (raseed mili hi nahi)
        // aur phone phir record karke ack karega.
        synchronized(pendingCancelAck) {
            pendingCancelAck.clear()
        }
        // Poll apne timeout (90s readTimeout) par
        // khud niklega aur generation badla dekh
        // kar band ho jayega; jawab gen-jaanch se
        // purani chaabi par kabhi nahi jayega.
    }

    /**
     * §379: chalu pairing code relay par turant maro —
     * darwaza band karna ya nayi chaabi banana ab asal
     * revoke hai, code 10 minute claimable nahi rehta.
     * token diya ho toh usi (purani) chaabi ki entry
     * mitegi, warna maujooda chaabi ki. Peeche thread
     * me, fail ho toh code apni 10-minute umar par
     * khud marega (imaandar seema).
     */
    fun cancelPairing(context: Context, token: String? = null) {
        pendingPairCode = null
        pendingPairToken = null
        pendingPairAtMs = 0L
        val appContext = context.applicationContext
        Thread {
            try {
                val settings =
                    AssistantApp.from(appContext).settings
                val base = settings.museRelayUrl
                val chaabi = token ?: settings.museToken()
                if (base.startsWith("https://") &&
                    chaabi.isNotBlank()
                ) {
                    val conn = open("$base/pair/cancel", chaabi)
                    conn.readTimeout = 15_000
                    withOverallDeadline(conn, 20_000L) {
                        conn.outputStream.use {
                            it.write(ByteArray(0))
                        }
                        try {
                            (if (conn.responseCode in 200..299) {
                                conn.inputStream
                            } else {
                                conn.errorStream
                            })?.use {
                                BoundedRead.drain(it, 65_536)
                            }
                        } catch (ignored: Throwable) {
                        }
                        conn.disconnect()
                    }
                }
            } catch (ignored: Throwable) {
            }
        }.apply {
            isDaemon = true
            name = "jenna-pair-cancel"
            start()
        }
    }

    /**
     * Relay par maang ka intezaar. Maang aaye toh uska
     * JSON, khaali (204) ho toh null. Render muft plan
     * soya ho toh pehla poll jagane me der lag sakti
     * hai, isliye timeout lamba rakha hai.
     */
    private fun poll(base: String, token: String): JSONObject? {
        val conn = open("$base/door/poll", token, ack = true)
        // §450: har poll par cancel-raseed ki
        // capability batao, aur pending ack id
        // header me bhejo. Purana relay dono header
        // ignore kar dega. Ack pending se yaha
        // nahi hat ta — sirf swikrit poll ke safal
        // jawab (200/204, neeche) par, warna
        // network fail par raseed kho jati aur
        // relay cancel bhejna band kar deta jabki
        // khabar phone tak pakki nahi thi.
        conn.setRequestProperty("x-cancel-ack", "1")
        val cancelAckIds = pendingCancelAckSnapshot()
        if (cancelAckIds.isNotEmpty()) {
            conn.setRequestProperty(
                "x-cancel-ack-ids",
                cancelAckIds.joinToString(",")
            )
        }
        conn.readTimeout = 90_000
        // Kul 120s: Render jagna + 25s hold + jawab
        // isme sama jata hai, slow-drip nahi latkega.
        return withOverallDeadline(conn, 120_000L) {
        try {
            conn.outputStream.use { it.write(ByteArray(0)) }
            val code = conn.responseCode
            if (code == 204) {
                // §450: 204 bhi swikrit poll hai —
                // relay ack hisaab poll swikar karte
                // hi kar leta hai (409/429 par nahi),
                // isliye 204 milna raseed pakki hai.
                // Pehle ack sirf 200 par hat ta tha,
                // khaali pollon par wahi ack 10 minute
                // tak har baar dohrata rehta tha.
                confirmCancelAck(cancelAckIds)
                return null
            }
            if (code == 409) {
                throw IllegalStateException(
                    "relay-dusri-jenna-judi-hai"
                )
            }
            if (code != 200) {
                throw IllegalStateException("relay $code")
            }
            // Relay se aayi maang seema-band padho —
            // bada jawab yaad na bhare. Relay body
            // 200 KB leta hai par poll me JSON-escape
            // hokar woh ~1.2 MB tak phool sakti hai
            // (quote/newline bhari message) — 512 KB
            // seema par aisi maang har redelivery par
            // atakti thi, isliye seema 1.4 MB hai.
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 1_400_000) {
                        throw IllegalStateException(
                            "relay-jawab-bada"
                        )
                    }
                }
                out.toByteArray()
            }
            val text = String(bytes, StandardCharsets.UTF_8)
            if (text.isBlank()) {
                // §450: 200 asal me aa gaya, is poll
                // ke header wale ack pakke hue.
                confirmCancelAck(cancelAckIds)
                return null
            }
            if (jsonTooDeep(text)) {
                throw IllegalStateException(
                    "relay-jawab-teh"
                )
            }
            val parsed = JSONObject(text)
            // §450: 200 jawab pura padha/parse hua,
            // tabhi ack pending se hate — beech me
            // kata jawab (network/parse fail) par
            // ack bacha rahega aur agle poll par
            // dobara jayega (relay ke liye dohra
            // ack be-asar hai).
            confirmCancelAck(cancelAckIds)
            return parsed
        } finally {
            conn.disconnect()
        }
        }
    }

    private fun answer(
        context: Context,
        base: String,
        token: String,
        request: JSONObject,
        gen: Long
    ) {
        // Door band/chaabi badal (stop/start) ke baad
        // purani peedhi ka jawab purani chaabi wale
        // kamre me kabhi nahi jayega.
        if (gen != generation) return
        val id = request.optString("id")
        // §476: id par lambai seema — bada id
        // persistedSeen me ghus kar relay-seen
        // file loader ki seema (256KB/200 akshar)
        // se paar kar deta tha; restart par poora
        // dedup gayab, side-effect dohra chal
        // sakta tha. Aisi maang chalegi hi nahi,
        // ack bhi nahi (relay asal id hi bhejta
        // hai, woh chhoti hoti hai).
        if (id.isBlank() || id.length > 200) return
        // Galti par cache hone wala jawab pehle se
        // taiyaar: entry ghusne ke baad kuch bhi gire
        // toh entry null (chal raha) hamesha ke liye
        // atki na rahe — redelivery par sirf ack milta
        // rehta aur jawab kabhi nahi aata tha.
        val unknownPayload = JSONObject()
            .put("id", id)
            .put("status", 500)
            .put(
                "body",
                "{\"ok\":false,\"outcome_unknown\":true," +
                    "\"error\":\"Darwaze ke andar galti " +
                    "hui — kaam hua ya nahi pakka nahi, " +
                    "blind retry mat karo, pehle haalat " +
                    "jaancho.\"}"
            )
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        // Dohra aayi maang: kaam dobara kabhi nahi.
        // Yaad wali suchi pehle; wahan na ho toh disk
        // wali (process marne ke baad wahi id phir
        // aayi ho) — us par jawab body nahi bachi,
        // isliye outcome_unknown jayega. Wahi id par
        // alag kaam (fingerprint alag) bhi nahi
        // chalega: caller ne idempotency chaabi galat
        // dohra di hai, imaandar 409 wala unknown.
        val mismatchPayload = JSONObject()
            .put("id", id)
            .put("status", 409)
            .put(
                "body",
                "{\"ok\":false," +
                    "\"outcome_unknown\":true," +
                    "\"error\":\"Yahi id pehle " +
                    "alag kaam par lag chuki " +
                    "hai — nayi idempotency " +
                    "chaabi se bhejo, blind " +
                    "retry mat karo.\"}"
            )
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        val fingerprint = fingerprintOf(request)
        val duplicate: Boolean
        val cached: ByteArray?
        var duplicateMismatch = false
        synchronized(seen) {
            loadPersistedLocked(context)
            duplicate = seen.containsKey(id)
            val existingFingerprint =
                seen[id]?.fingerprint ?: ""
            duplicateMismatch = duplicate &&
                existingFingerprint.isNotBlank() &&
                existingFingerprint != fingerprint
            cached = seen[id]?.payload
            if (!duplicate) {
                val persisted = persistedSeen[id]
                if (persisted == null) {
                    seen[id] = SeenEntry(null, 0L, fingerprint)
                    persistedSeen[id] = PersistedEntry(
                        done = false,
                        atMs = System.currentTimeMillis(),
                        fingerprint = fingerprint
                    )
                } else {
                    val mismatch =
                        persisted.fingerprint.isNotBlank() &&
                            persisted.fingerprint != fingerprint
                    val payload = if (mismatch) {
                        mismatchPayload
                    } else {
                        unknownPayload
                    }
                    seen[id] = SeenEntry(
                        payload, System.currentTimeMillis(),
                        persisted.fingerprint
                            .ifBlank { fingerprint }
                    )
                }
            }
        }
        if (duplicate) {
            if (gen != generation) return
            ack(base, token, id)
            if (duplicateMismatch) {
                // Wahi id, alag kaam: cached safalta
                // jhooth hogi — imaandar 409.
                if (gen == generation) {
                    sendReply(
                        base, token, mismatchPayload, gen
                    )
                }
            } else if (cached != null &&
                gen == generation
            ) {
                sendReply(base, token, cached, gen)
            }
            return
        }
        // Disk se aaya dohra: seen me unknown jawab
        // pad chuka hai, wahi bhej kar ruk jao.
        val diskDuplicate = synchronized(seen) {
            seen[id]?.payload
        }
        if (diskDuplicate != null) {
            if (gen != generation) return
            ack(base, token, id)
            if (gen == generation) {
                sendReply(base, token, diskDuplicate, gen)
            }
            return
        }
        var completed = false
        // Kaam shuru hi nahi hua (expiry / darwaze ki
        // pre-work mana): jawab cache/dedup me nahi
        // rakhenge, wahi chaabi se asal retry chalegi.
        var notStarted = false
        try {
            // Kaam shuru hone se PEHLE disk nishan pakka:
            // beech me process mare toh dohra aane par
            // kaam dobara nahi chalega. Nishan na lage
            // toh badlav wala kaam (POST aadi) shuru hi
            // nahi hoga — bina dohra-rok ke side-effect
            // nahi; sirf padhai (GET) aage badhegi.
            val persistedOk = persistSeen(context)
            if (!persistedOk &&
                !request.optString("method", "GET")
                    .equals("GET", ignoreCase = true)
            ) {
                // Kaam shuru hi nahi hua — nishan dono
                // jagah se hatao, warna wahi chaabi ki
                // retry cached unknown par atki rehti
                // aur asal kaam kabhi chalta hi nahi.
                synchronized(seen) {
                    seen.remove(id)
                    persistedSeen.remove(id)
                }
                persistSeen(context)
                if (gen == generation) {
                    ack(base, token, id)
                    sendReply(base, token, unknownPayload, gen)
                }
                completed = true
                return
            }
            // Kaam shuru karne se pehle ack — relay ko pata
            // chale maang mil gayi, dobara na bheje. Ack
            // kho bhi jaye toh upar wali suchi dohra kaam
            // rok ti hai.
            // §409: ack par 410 = relay par intezaar
            // hi nahi bacha (caller kat gaya / relay
            // restart) — kaam shuru karna cancel ke
            // baad side-effect tha. 404 (purana relay)
            // / network galti par purana bartav.
            // Epoch ack se pehle pakdo: ack ke beech
            // darwaza band/chaabi badle toh dispatch
            // mana karega — pehle woh taaza epoch
            // pakad kar band ke baad bhi side-effect
            // kar deta tha.
            val epochAtStart = MuseDoorServer.currentEpoch()
            if (ack(base, token, id) == 410) {
                synchronized(seen) {
                    seen.remove(id)
                    persistedSeen.remove(id)
                }
                persistSeen(context)
                completed = true
                return
            }
            // Ack ke beech relay band/chalu ho gaya
            // ho toh kaam shuru hi mat karo; nishan
            // hatao taaki nayi peedhi me asal retry
            // chal sake (410 wala hi bartav).
            if (gen != generation) {
                synchronized(seen) {
                    seen.remove(id)
                    persistedSeen.remove(id)
                }
                persistSeen(context)
                completed = true
                return
            }
            // Muse ka intezaar khatam ho chuka ho toh kaam
            // shuru hi mat karo — warna Muse ko "fail"
            // milne ke baad bhi side-effect ho jata tha aur
            // retry par kaam do baar hota tha.
            // Relay serverNow bhejta hai: bacha TTL phone
            // ki ghadi par lagao — phone/server ghadi ka
            // farak seedhi ko expiry ke paar nahi le
            // jayega. Purana relay ho toh expiresAt seedha.
            val rawExpiresAt = request.optLong("expiresAt", 0L)
            val serverNow = request.optLong("serverNow", 0L)
            val expiresAt = if (rawExpiresAt > 0L &&
                serverNow > 0L
            ) {
                System.currentTimeMillis() +
                    (rawExpiresAt - serverNow)
            } else {
                rawExpiresAt
            }
            val (code, json) = if (
                expiresAt > 0 &&
                System.currentTimeMillis() > expiresAt
            ) {
                notStarted = true
                503 to """{"ok":false,"error":"Maang der se pahunchi, kaam shuru nahi kiya. Phir bhejo."}"""
            } else {
                try {
                    val dispatched = MuseDoorServer.dispatch(
                        context,
                        request.optString("method", "GET"),
                        request.optString("path", "/"),
                        request.optString("query", ""),
                        request.optString("body", ""),
                        request.optString("authorization", ""),
                        "relay",
                        expiresAt,
                        isCancelled = {
                            val at = cancelledIds[id]
                            at != null &&
                                System.currentTimeMillis() - at <=
                                600_000L
                        },
                        expectedEpoch = epochAtStart
                    )
                    // Darwaze ki pre-work mana (chaabi/
                    // epoch/busy/deadline): kaam shuru
                    // hi nahi hua, cache/dedup me nahi
                    // rakhenge.
                    notStarted = dispatched.notStarted
                    dispatched.code to dispatched.json
                } catch (ignored: Throwable) {
                    500 to """{"ok":false,"error":"Darwaze ke andar galti hui, phir try karo."}"""
                }
            }
            // Bada jawab relay par atak/toot jata tha aur
            // Muse 280s latki rehti thi — seema paar ho toh
            // saaf galti bhejo. Seema BYTES me hai: relay
            // 1 MB byte leta hai, Hindi akshar 3 byte ka
            // hota hai — akshar ginne par 400k akshar wala
            // jawab yaha pass hokar relay par 400 khata tha
            // aur jawab kho jata tha.
            fun payloadOf(body: String): ByteArray {
                val obj = JSONObject()
                    .put("id", id)
                    .put("status", code)
                    .put("body", body)
                // Kaam shuru hi nahi hua ho toh relay
                // ko saaf batao: woh is mana ko done
                // store karke wahi chaabi ki retry
                // TTL bhar yahi replay na kare, asal
                // retry chal sake. Flag sirf tabhi
                // jata hai; purana relay use nazar-
                // andaaz kar dega.
                if (notStarted) obj.put("notStarted", true)
                return obj.toString()
                    .toByteArray(StandardCharsets.UTF_8)
            }
            var payload = payloadOf(json)
            if (payload.size > 900_000) {
                payload = payloadOf(
                    """{"ok":false,"error":"Jenna ka jawab bahut bada tha, darwaze se nahi gaya. Chhota hissa maango."}"""
                )
            }
            // Peedhi badal gayi ho (band/chaabi-badlav)
            // toh jawab cache me mat rakho — nayi peedhi
            // purani chaabi ka jawab kabhi na de. Chal
            // raha nishan hatao, kaam pura ho chuka hai.
            synchronized(seen) {
                if (gen == generation && !notStarted) {
                    seen[id] = SeenEntry(
                        payload, System.currentTimeMillis(),
                        fingerprint
                    )
                } else {
                    seen.remove(id)
                }
                // Disk nishan: kaam pura = done (peedhi
                // badli ho tab bhi, kaam ho chuka hai).
                // Kaam shuru hi nahi hua ho (expiry /
                // darwaze ki pre-work mana) toh nishan
                // hatao taaki wahi chaabi se asal
                // retry chal sake — pehle jawab cache
                // me atka rehta tha aur retry kabhi
                // asal kaam tak pahunchti hi nahi thi.
                if (notStarted) {
                    persistedSeen.remove(id)
                } else {
                    persistedSeen[id]?.let {
                        it.done = true
                        it.atMs = System.currentTimeMillis()
                    }
                }
            }
            persistSeen(context)
            trimSeen()
            if (gen == generation) {
                sendReply(base, token, payload, gen)
            }
            completed = true
        } finally {
            // Cancel nishan ka kaam khatam: hatao,
            // warna wahi id ki retry shuru hote hi
            // kat jayegi.
            cancelledIds.remove(id)
            if (!completed) {
                // Entry ab bhi null hai toh use cached
                // 500 outcome_unknown se badlo — hatao
                // kabhi nahi, warna redelivery par wahi
                // kaam dobara chalega jiska asar pakka
                // nahi hai. Entry pehle hi taiyaar jawab
                // wali ho (sendReply gira ho) toh wahi
                // rehne do; peedhi badlav par hati ho
                // toh wapas mat ghusao.
                synchronized(seen) {
                    val entry = seen[id]
                    if (entry != null && entry.payload == null) {
                        entry.payload = unknownPayload
                        entry.completedAtMs =
                            System.currentTimeMillis()
                    }
                    persistedSeen[id]?.let {
                        it.done = true
                        it.atMs = System.currentTimeMillis()
                    }
                }
                persistSeen(context)
                trimSeen()
            }
        }
    }

    /** Maang mil gayi — relay dobara na bheje. Best-effort.
     *  HTTP code wapas (410 = intezaar khatam, kaam
     *  shuru mat karo; 0 = pata nahi). */
    private fun ack(base: String, token: String, id: String): Int {
        return try {
            val conn = open("$base/door/ack", token)
            // Ack kaam shuru hone se pehle jata hai —
            // atka ack asal kaam ko der karta tha aur
            // expiry kha jata tha, isliye seema chhoti.
            conn.connectTimeout = 3_000
            conn.readTimeout = 3_000
            withOverallDeadline(conn, 6_000L) {
                try {
                    val body = JSONObject().put("id", id)
                        .toString()
                        .toByteArray(StandardCharsets.UTF_8)
                    conn.outputStream.use { it.write(body) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
        } catch (ignored: Throwable) {
            // Purana relay ack nahi jaanta (404) ya
            // network atka — dohra-rok suchi sambhalegi.
            0
        }
    }

    private fun sendReply(
        base: String,
        token: String,
        payload: ByteArray,
        gen: Long
    ) {
        // Jawab bhejna fail ho toh 3 koshish — kaam
        // phone par ho chuka hota hai, jawab kho jaye
        // toh Muse dobara bhejegi aur kaam do baar
        // hoga. Relay par dohra jawab surakshit hai
        // (waiter na mile toh ok).
        // 3 koshish par jawab kho jata tha aur Muse
        // 280s latak kar nayi id se retry karti thi
        // (kaam dohra). Ab ~2 minute tak backoff se
        // koshish; relay ka reply-redelivery bhi
        // cached jawab mangta rahega. 410 = relay
        // par intezaar hi nahi bacha, ruk jao.
        var delayMs = 2_000L
        val replyDeadline =
            System.currentTimeMillis() + 120_000L
        var attempt = 0
        while (System.currentTimeMillis() < replyDeadline) {
            attempt++
            if (gen != generation) return
            try {
                val conn = open("$base/door/reply", token)
                conn.readTimeout = 30_000
                val replyCode =
                    withOverallDeadline(conn, 35_000L) {
                        try {
                            conn.outputStream.use {
                                it.write(payload)
                            }
                            conn.responseCode
                        } finally {
                            conn.disconnect()
                        }
                    }
                // Sirf 2xx asal safalta hai — 400/401/413
                // par bhi pehle "ho gaya" maan kar retry
                // band ho jati thi aur jawab kho jata tha,
                // kaam phone par ho chuka hota tha.
                if (replyCode in 200..299) return
                if (replyCode == 410) return
                throw IllegalStateException(
                    "relay-reply-$replyCode"
                )
            } catch (ignored: Throwable) {
                if (System.currentTimeMillis() +
                    delayMs < replyDeadline
                ) {
                    try {
                        Thread.sleep(delayMs)
                    } catch (ignored2: Throwable) {
                    }
                    delayMs = (delayMs * 2)
                        .coerceAtMost(15_000L)
                }
            }
        }
    }

    /**
     * Ek-baar pairing code: user Settings me "Kiwi ko
     * jodo" dabaye toh 12-akshar code banta hai, relay
     * par chaabi ke saath register hota hai, code
     * screen par dikhta hai. User sirf code Kiwi ko
     * deta hai — chaabi chat/screenshot me kabhi nahi
     * jati. Code 10 minute chalega, ek claim par mar
     * jayega. Natija callback par: code ya null.
     */
    // Ek samay ek hi pairing (§377): double-tap par do
    // thread rotation/register ka kram ulta kar dete
    // the aur screen wala code mari chaabi deta tha.
    // Dono pairingLock ke peeche hain: claim, purani
    // claim chheenna aur chhodna ek saath pakke hon,
    // warna chheen-ne wala aur purana thread ek
    // dusre ki claim saaf kar sakte the.
    private val pairingLock = Any()
    private var pairingBusy = false
    private var pairingStartedAtMs = 0L

    // Register fail ho jaye toh wahi code+chaabi yaad
    // rehte hain (§377): agla tap rotation dobara kiye
    // bina wahi code phir register karega — har koshish
    // par chaabi badal-badal kar Kiwi aur door nahi hogi.
    @Volatile
    private var pendingPairCode: String? = null

    @Volatile
    private var pendingPairToken: String? = null

    // §379: pending code ki umar — 10 minute se purana
    // pending phir register nahi hoga.
    @Volatile
    private var pendingPairAtMs: Long = 0L

    fun requestPairingCode(
        context: Context,
        onResult: (String?) -> Unit
    ) {
        val appContext = context.applicationContext
        // Claim ka samay hi pehchan hai. Healthy pairing
        // ~35 second me khatam hoti hai; 120 second se
        // purani claim atki hui hai (thread mara/latka)
        // — naya tap use chheen sakta hai, warna pairing
        // app restart tak mari rehti thi.
        val claimStartedAtMs: Long
        synchronized(pairingLock) {
            val now = System.currentTimeMillis()
            if (pairingBusy &&
                now - pairingStartedAtMs <= 120_000L
            ) {
                claimStartedAtMs = -1L
            } else {
                pairingBusy = true
                pairingStartedAtMs = now
                claimStartedAtMs = now
            }
        }
        if (claimStartedAtMs < 0L) {
            try {
                onResult(null)
            } catch (ignored: Throwable) {
            }
            return
        }
        // Thread banna/shuru hona bhi gir sakta hai
        // (yaad bhar jaye toh) — pehle woh galti claim
        // chhodti hi nahi thi aur pairing hamesha ke
        // liye band ho jati thi.
        val pairingThread = try {
            Thread {
                var code: String? = null
                try {
                    val settings =
                        AssistantApp.from(appContext).settings
                    val base = settings.museRelayUrl
                    // Jaanch pehle, rotation baad me (§377):
                    // door band ya pata https na ho toh purani
                    // chaabi marne ka koi matlab nahi — pehle
                    // rotation ho jata tha, fail par Kiwi kat
                    // jati thi aur nayi chaabi kisi ke paas
                    // nahi hoti thi. Chaabi+code saade http
                    // par kabhi nahi jayenge.
                    if (base.startsWith("https://") &&
                        settings.museDoorEnabled
                    ) {
                        val pendingCode = pendingPairCode
                        val pendingToken = pendingPairToken
                        val reuse = pendingCode != null &&
                            pendingToken != null &&
                            pendingToken == settings.museToken() &&
                            System.currentTimeMillis() -
                                pendingPairAtMs < 600_000L
                        val token = if (reuse) {
                            pendingToken!!
                        } else {
                            // §385: revoke rotate se PEHLE —
                            // chalta kaam purani chaabi par
                            // nayi chaabi banne ke baad bhi
                            // pura na ho.
                            try {
                                MuseDoorServer.revokeInFlight()
                            } catch (ignored: Throwable) {
                            }
                            // Pairing par chaabi nayi banti
                            // hai — purani (screenshot/chat me
                            // gayi ho toh woh bhi) turant
                            // bekaar, Kiwi ko sirf nayi milti
                            // hai.
                            settings.rotateMuseToken()
                        }
                        if (token.isNotBlank()) {
                            if (!reuse) {
                                stop()
                                refresh(appContext)
                            }
                            val raw = if (reuse) {
                                pendingCode!!
                            } else {
                                val alphabet =
                                    "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
                                val random =
                                    java.security.SecureRandom()
                                buildString {
                                    repeat(12) {
                                        append(
                                            alphabet[random.nextInt(
                                                alphabet.length
                                            )]
                                        )
                                    }
                                }
                            }
                            // Register se pehle yaad rakho —
                            // network mare toh agla tap wahi
                            // code dobara bhejega.
                            pendingPairCode = raw
                            pendingPairToken = token
                            pendingPairAtMs =
                                System.currentTimeMillis()
                            val conn = open("$base/pair/register", token)
                            conn.readTimeout = 30_000
                            val body = JSONObject()
                                .put("code", raw).toString()
                            val status =
                                withOverallDeadline(conn, 35_000L) {
                                    conn.outputStream.use {
                                        it.write(
                                            body.toByteArray(
                                                StandardCharsets.UTF_8
                                            )
                                        )
                                    }
                                    val code = conn.responseCode
                                    try {
                                        (if (code in 200..299) {
                                            conn.inputStream
                                        } else {
                                            conn.errorStream
                                        })?.use {
                                            BoundedRead.drain(
                                                it, 65_536
                                            )
                                        }
                                    } catch (ignored: Throwable) {
                                    }
                                    conn.disconnect()
                                    code
                                }
                            if (status in 200..299 &&
                                (!settings.museDoorEnabled ||
                                    settings.museToken() != token)
                            ) {
                                // §379: register chalte darwaza
                                // band ho gaya ya chaabi badal
                                // gayi — code screen par nahi
                                // milega aur relay par bhi
                                // turant marega, warna band
                                // darwaze ke peeche claimable
                                // code pada rehta.
                                pendingPairCode = null
                                pendingPairToken = null
                                pendingPairAtMs = 0L
                                cancelPairing(appContext, token)
                            } else if (status in 200..299) {
                                // Safal code dobara tap par
                                // phir nahi milega — agla tap
                                // nayi chaabi + naya code
                                // banayega (leak hue code ka
                                // ilaaj yahi hai).
                                pendingPairCode = null
                                pendingPairToken = null
                                pendingPairAtMs = 0L
                                code = raw.chunked(4)
                                    .joinToString("-")
                            } else if (status == 409) {
                                // §449: code claim ho chuka
                                // ya chalu hai — pending
                                // rakha toh reuse-shart wahi
                                // mara code 600s tak bhejti
                                // rehti. Bhool jao, agla tap
                                // nayi chaabi + naya code
                                // banayega.
                                pendingPairCode = null
                                pendingPairToken = null
                                pendingPairAtMs = 0L
                            }
                        }
                    }
                } catch (ignored: Throwable) {
                    code = null
                } finally {
                    releasePairing(claimStartedAtMs)
                }
                try {
                    onResult(code)
                } catch (ignored: Throwable) {
                }
            }.apply {
                isDaemon = true
                name = "jenna-pairing"
            }
        } catch (ignored: Throwable) {
            releasePairing(claimStartedAtMs)
            try {
                onResult(null)
            } catch (ignoredAgain: Throwable) {
            }
            return
        }
        try {
            pairingThread.start()
        } catch (ignored: Throwable) {
            releasePairing(claimStartedAtMs)
            try {
                onResult(null)
            } catch (ignoredAgain: Throwable) {
            }
        }
    }

    // Sirf apni claim chhodta hai: samay na mile toh
    // claim kisi naye tap ne chheen li hai — purana
    // thread use saaf karke teesri pairing ko andar
    // nahi ghusne dega.
    private fun releasePairing(claimStartedAtMs: Long) {
        synchronized(pairingLock) {
            if (pairingBusy &&
                pairingStartedAtMs == claimStartedAtMs
            ) {
                pairingBusy = false
                pairingStartedAtMs = 0L
            }
        }
    }

    /**
     * Kul samay-seema: readTimeout sirf ek read ki
     * seema hai — dheere-dheere boond-boond jawab
     * (slow-drip) poll thread ko hamesha latka sakta
     * tha. Watchdog kul seema par connection kaat
     * deta hai; padhai galti degi aur bulane wala
     * imaandar retry/backoff karega.
     */
    private inline fun <T> withOverallDeadline(
        conn: HttpURLConnection,
        deadlineMs: Long,
        block: () -> T
    ): T {
        val done =
            java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                Thread.sleep(deadlineMs)
                if (!done.get()) conn.disconnect()
            } catch (ignored: Throwable) {
            }
        }
        watchdog.isDaemon = true
        watchdog.name = "jenna-relay-deadline"
        watchdog.start()
        try {
            return block()
        } finally {
            done.set(true)
            watchdog.interrupt()
        }
    }

    private fun open(
        url: String,
        token: String,
        ack: Boolean = false
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        // Redirect kabhi follow nahi: 307/308 par jawab
        // body (notification/screen text) dusre host
        // ko ja sakta tha, same-host par bearer token
        // bacha rehta tha. 3xx = imaandar fail.
        conn.instanceFollowRedirects = false
        conn.doOutput = true
        conn.connectTimeout = 20_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        // Relay ko batao: yeh Jenna ack bhejti hai,
        // ack na mile toh maang dobara bhej sakte ho.
        // Purani Jenna yeh nahi bhejti, uske liye
        // dobara bhejna band rehta hai.
        if (ack) {
            conn.setRequestProperty("X-Door-Ack", "1")
            conn.setRequestProperty(
                "X-Door-Instance", instanceId
            )
        }
        conn.setRequestProperty(
            "Content-Type", "application/json; charset=utf-8"
        )
        return conn
    }
}
