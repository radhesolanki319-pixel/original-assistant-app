package com.radhe.assistant.core

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Bell page ki asal khabar-store (2026-12-16).
 *
 * Pehle ghanti page par 5 namuna khabar (bike service,
 * photo ready, email...) har baar dikhti thi — asal app
 * me bhi, laal dot ke saath — kyunki peeche koi store
 * juda hi nahi tha. Ab jo khabar asal me banti hai
 * (samay wala kaam pura, subah ka haal, naya build,
 * Jenna ka pehle-message) wahi yaha judti hai, padhi/
 * na-padhi haalat restart ke baad bhi bachi rehti hai,
 * aur khaali ho toh page imaandar khaali dikhta hai.
 *
 * Seema: zyada se zyada 50 khabar, title 120 / body 600
 * akshar. Kharab file StoreGuard se kinare rakhi jati
 * hai — purani khabar chup-chaap mit-ti nahi. Har
 * raasta Throwable jaal me: khabar-store fail ho toh
 * bhi notification/chat par asar nahi.
 */
object NewsStore {

    private const val MAX_ITEMS = 50
    private const val MAX_TITLE = 120
    private const val MAX_BODY = 600
    private const val DEDUPE_WINDOW_MS = 6 * 60 * 60_000L

    // Throttle ka yaad wala nishan: prefs commit fail
    // ho (jagah bhari) toh uska natija pehle nigal
    // liya jata tha aur wahi khabar phir jud sakti
    // thi. Process zinda rehte yeh rokega; prefs
    // wala nishan restart ke paar ka hai. Sirf
    // addThrottled/clearThrottle (taale ke andar)
    // chhute hain.
    private val memThrottle = mutableMapOf<String, Long>()

    // Bell dabane par khulne wale page — sirf yahi naam
    // chalenge, bahar ka likha target kabhi nahi.
    private val TARGETS = setOf(
        "main", "feed", "ideas", "goals", "library"
    )

    data class Item(
        val id: Long,
        val icon: String,
        val title: String,
        val body: String,
        val ts: Long,
        val read: Boolean,
        val target: String,
        val url: String = ""
    )

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, "news.json")

    /** Null matlab file hai par kharab — badlav wala
     *  raasta use khaali maan kar purana nahi mitayega. */
    @Synchronized
    private fun loadOrNull(context: Context): List<Item>? = try {
        val f = file(context)
        // File symlink ho toh bahar ki khabar bell me
        // dikhegi aur badlav par store me pakki ho jayegi.
        // Kharab-file wala raasta: badlav par link kinare
        // (sirf link hatta hai, bahar ki file achhuti),
        // phir taazi suchi.
        if (StoreGuard.isSymlink(f)) {
            null
        } else if (!f.exists()) {
            emptyList()
        } else {
            // §488: teh jaanch parse se pehle (§479).
            val newsText = BoundedRead.fileText(f, 500_000)
            if (jsonTooDeep(newsText)) {
                throw IllegalStateException(
                    "news JSON teh hadd se zyada"
                )
            }
            val arr = JSONArray(newsText)
            // §401: file-kram ke pehle 50 hi padhne se
            // 51vi ke baad wali nayi khabar bhi pehle
            // badlav par chup-chaap mit jati thi. File
            // seema (500KB) ke andar saari parse karo,
            // ts-kram se nayi MAX_ITEMS neeche bachegi.
            val parsed = (0 until minOf(arr.length(), 2_000))
                .mapNotNull { i ->
                    val obj = arr.optJSONObject(i)
                        ?: return@mapNotNull null
                    val rawTitle = BoundedRead.takeSafe(
                        obj.optString("title"), MAX_TITLE
                    )
                    val rawBody = BoundedRead.takeSafe(
                        obj.optString("body"), MAX_BODY
                    )
                    // Restore/banayi file ki khabar bhi
                    // add() wale rahasya-jaal se guzre —
                    // pehle woh seedhi bell me dikh jati thi.
                    val title = if (
                        SecretGuard.looksSecret(rawTitle)
                    ) {
                        "Jenna ki khabar"
                    } else {
                        rawTitle
                    }
                    if (title.isBlank()) {
                        null
                    } else {
                        Item(
                            id = obj.optLong("id"),
                            icon = BoundedRead.takeSafe(
                                obj.optString("icon"), 4
                            ).ifBlank { "🔔" },
                            title = title,
                            body = if (
                                SecretGuard.looksSecret(
                                    rawTitle + " " + rawBody
                                )
                            ) {
                                "Natija chat me hai."
                            } else {
                                rawBody
                            },
                            ts = obj.optLong("ts"),
                            read = obj.optBoolean("read"),
                            target = obj.optString("target")
                                .takeIf { it in TARGETS }
                                ?: "main",
                            // 600 se lamba pata kaato mat:
                            // kata hua pata dusra (toota)
                            // URL ban jata tha — khaali
                            // chhodo, kata kabhi save nahi.
                            url = obj.optString("url")
                                .takeIf { it.length <= 600 }
                                ?.let {
                                    BoundedRead.takeSafe(it, 600)
                                }
                                .orEmpty()
                                .takeIf {
                                    // Load par DNS nahi:
                                    // isPublicHttpUrl har
                                    // khabar ke liye naam
                                    // resolve karta tha aur
                                    // poora store taale me
                                    // atka rehta tha. Add par
                                    // asal jaanch ho chuki
                                    // hoti hai; yaha sirf
                                    // dikhai dene wala local
                                    // pata roko.
                                    val uri =
                                        UrlGuard.parseHttp(it)
                                    uri != null &&
                                        !UrlGuard
                                            .isLiteralPrivateHost(
                                                uri.host.orEmpty()
                                            )
                                } ?: ""
                        )
                    }
                }
            // Dohre/khaali id theek karo, warna ek khabar
            // padhi karne par dusri bhi padhi ho jati thi.
            val ordered = parsed.sortedByDescending { it.ts }
                .take(MAX_ITEMS)
            var nextId = ordered.maxOfOrNull { it.id } ?: 0L
            val seen = mutableSetOf<Long>()
            ordered.map { item ->
                if (item.id > 0L && seen.add(item.id)) {
                    item
                } else {
                    // Naya id pehle se maujood id se takraye
                    // toh do khabar ek id par reh jati thi
                    // (LearningGraph wala hi jaal) — khaali
                    // id tak badho.
                    do {
                        nextId = if (nextId >= Long.MAX_VALUE - 1L) {
                            System.currentTimeMillis()
                        } else {
                            nextId + 1L
                        }
                    } while (nextId in seen)
                    seen.add(nextId)
                    item.copy(id = nextId)
                }
            }
        }
    } catch (ignored: Throwable) {
        null
    }

    @Synchronized
    private fun loadForChange(context: Context): List<Item>? =
        loadOrNull(context)
            ?: if (StoreGuard.quarantine(file(context))) {
                emptyList()
            } else {
                null
            }

    @Synchronized
    private fun save(context: Context, items: List<Item>): Boolean =
        try {
            val arr = JSONArray()
            for (item in items.take(MAX_ITEMS)) {
                arr.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("icon", item.icon)
                        .put("title", item.title)
                        .put("body", item.body)
                        .put("ts", item.ts)
                        .put("read", item.read)
                        .put("target", item.target)
                        .put("url", item.url)
                )
            }
            // Likhne se thik pehle dobara symlink jaanch;
            // latka (dangling) link chalega — rename link
            // ko hi badalta hai, bahar file banti nahi.
            val target = file(context)
            (!StoreGuard.isSymlink(target) || !target.exists()) &&
                AtomicWrite.text(target, arr.toString())
        } catch (ignored: Throwable) {
            false
        }

    /**
     * Nayi asal khabar jodo (sabse upar). Wahi title+body
     * wali khabar pehle se na-padhi padi ho toh dohra
     * nahi judta — worker do baar uth jaye toh bhi ek hi
     * khabar dikhegi. Natija: jud gayi ya pehle se thi.
     */
    fun add(
        context: Context,
        icon: String,
        title: String,
        body: String,
        target: String = "main",
        url: String? = null
    ): Boolean = try {
        // Safai store ke taale ke bahar hogi; taala
        // sirf padhna-dohra-likhna sambhalega. Pehle
        // poora add() taale me tha aur pate ki jaanch
        // DNS karti thi: ek latka DNS bell padhna,
        // padhi karna, har dusri khabar — sab atka
        // deta tha (load wala jaal aadha band tha).
        // Rahasya jaisi khabar bell/backup me nahi jayegi —
        // asal natija chat me hai hi, bell sirf ishara karega.
        val secret = SecretGuard.looksSecret(title + " " + body)
        val cleanTitle = if (SecretGuard.looksSecret(title)) {
            "Jenna ki khabar"
        } else {
            BoundedRead.takeSafe(title.trim(), MAX_TITLE)
        }
        val cleanBody = if (secret) {
            "Natija chat me hai."
        } else {
            BoundedRead.takeSafe(body.trim(), MAX_BODY)
        }
        // Yaha DNS nahi (load wala hi niyam): DNS fail
        // ho toh isPublicHttpUrl surakshit taraf private
        // bolta tha aur download link hamesha ke liye
        // gir jata tha, khabar phir bhi "jud gayi" —
        // naya-build ki khabar dobara jaati hi nahi.
        // Asal DNS jaanch tap par hoti hai
        // (openNewsUrl); yaha sirf dikhai dene wala
        // local pata roko.
        // 600 se lamba pata (signed link aam hai)
        // kaat kar jaanchne se kata roop sahi URL
        // lagta tha aur wahi toota pata save ho
        // jata tha. Lamba ho toh pata khaali —
        // kata hua kabhi nahi.
        val cleanUrl = url?.trim()
            ?.takeIf { it.length <= 600 }
            ?.let { BoundedRead.takeSafe(it, 600) }
            ?.takeIf {
                val uri = UrlGuard.parseHttp(it)
                uri != null &&
                    !UrlGuard.isLiteralPrivateHost(
                        uri.host.orEmpty()
                    )
            } ?: ""
        if (cleanTitle.isBlank()) {
            false
        } else synchronized(this) {
            val items = loadForChange(context)
            val now = System.currentTimeMillis()
            if (items == null) {
                false
            } else if (items.any {
                    // Dohra rok sirf 6 ghante ki khidki me —
                    // roz ek jaisa natija aaye toh nayi khabar
                    // hamesha ke liye nigal nahi jayegi.
                    // Pata bhi mile tabhi dohra: naya build
                    // wali khabar ka text ek jaisa hota hai,
                    // sirf download pata badla hota hai —
                    // pata alag ho toh nayi khabar judni
                    // chahiye, purani par "mil gayi" nahi.
                    // Bhavishya ke samay wali khabar (ghadi
                    // aage karke bani, phir peeche) dohra rok
                    // ko utne din atka deti thi — hadd se
                    // aage wala samay khidki me nahi gina
                    // jayega (Feed wale stamp wala hi jaal).
                    !it.read && it.title == cleanTitle &&
                        it.body == cleanBody &&
                        it.url == cleanUrl &&
                        it.ts <= now + 60_000L &&
                        now - it.ts < DEDUPE_WINDOW_MS
                }
            ) {
                true
            } else {
                // Hadd-badi id par +1 lapet kar negative ho
                // jata tha aur now wali id maujood khabar se
                // takra sakti thi — khaali id pakki karo.
                var id = maxOf(
                    now,
                    (items.maxOfOrNull { it.id } ?: 0L)
                        .let {
                            if (it >= Long.MAX_VALUE - 1L) 0L
                            else it + 1L
                        }
                )
                val existingIds = items.map { it.id }.toSet()
                while (id in existingIds) id++
                save(
                    context,
                    listOf(
                        Item(
                            id = id,
                            icon = BoundedRead.takeSafe(
                                icon.trim(), 4
                            )
                                .ifBlank { "🔔" },
                            title = cleanTitle,
                            body = cleanBody,
                            ts = now,
                            read = false,
                            target = target.takeIf {
                                it in TARGETS
                            } ?: "main",
                            url = cleanUrl
                        )
                    ) + items
                )
            }
        }
    } catch (ignored: Throwable) {
        false
    }

    /**
     * Wahi khabar 24 ghante me ek hi baar — padhi hui
     * khabar par dohra rok khatam ho jata hai, isliye
     * lagatar-fail wali khabar (cron phir-lagana aadi)
     * har koshish par phir jud sakti thi. Aakhri
     * khabar ka samay prefs me, restart ke paar bhi.
     */
    @Synchronized
    fun addThrottled(
        context: Context,
        key: String,
        icon: String,
        title: String,
        body: String
    ): Boolean = try {
        val prefs = context.applicationContext
            .getSharedPreferences("news_throttle", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = maxOf(
            prefs.getLong(key, 0L),
            memThrottle[key] ?: 0L
        )
        // Bhavishya wala nishan (ghadi aage karke lagi
        // khabar, phir ghadi peeche) 24 ghante ki rok ko
        // utne din atka deta tha — hadd se aage wala
        // nishan bekaar maano, naya nishan usi par
        // likha jayega.
        if (last <= now + 60_000L &&
            now - last < 24 * 60 * 60_000L
        ) {
            false
        } else if (add(context, icon, title, body)) {
            // Commit pakka: apply() ka nishan process
            // marne par disk tak pahuncha hi nahi toh
            // restart ke paar wali rok toot jati thi aur
            // wahi khabar phir jud sakti thi (pehle-
            // message wale nishan wala hi pattern).
            // Commit fail bhi ho toh yaad wala nishan
            // is process me dohra rokega.
            memThrottle[key] = now
            prefs.edit().putLong(key, now).commit()
            true
        } else {
            false
        }
    } catch (ignored: Throwable) {
        false
    }

    /** Throttle saaf — haalat theek ho jaye toh agli
     *  baar bigadne par khabar phir aa sake (24 ghante
     *  ki chuppi theek hue ke baad na lage). */
    @Synchronized
    fun clearThrottle(context: Context, key: String) {
        try {
            memThrottle.remove(key)
            // Commit pakka: apply() wali safai process
            // marne par disk tak na pahunche toh purani
            // rok bachi rehti thi aur agli bigdi haalat
            // ki khabar 24 ghante chup rehti thi.
            context.applicationContext
                .getSharedPreferences(
                    "news_throttle", Context.MODE_PRIVATE
                ).edit().remove(key).commit()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Bell page ke liye asal suchi JSON me (nayi pehle).
     * File kharab ho toh padhte hi kinare rakho aur
     * {"items":[],"corrupt":true} bhejo — pehle kharab
     * file par bhi "koi khabar nahi" ka jhooth dikhta
     * tha aur na-padhi khabar chup-chaap gayab lagti thi,
     * quarantine agle likhne tak atka rehta tha.
     */
    @Synchronized
    fun listJson(context: Context): String = try {
        val loaded = loadOrNull(context)
        if (loaded == null) {
            StoreGuard.quarantine(file(context))
            "{\"items\":[],\"corrupt\":true}"
        } else {
        val arr = JSONArray()
        for (item in loaded) {
            arr.put(
                JSONObject()
                    .put("id", item.id.toString())
                    .put("icon", item.icon)
                    .put("title", item.title)
                    .put("body", item.body)
                    .put("ts", item.ts)
                    .put("read", item.read)
                    .put("target", item.target)
                    .put("url", item.url)
            )
        }
        arr.toString()
        }
    } catch (ignored: Throwable) {
        "[]"
    }

    /** Ek khabar padhi karo; natija taaza suchi ya khaali. */
    @Synchronized
    fun markRead(context: Context, id: Long): String = try {
        val items = loadForChange(context)
        if (items == null || items.none { it.id == id }) {
            ""
        } else if (save(
                context,
                items.map {
                    if (it.id == id) it.copy(read = true) else it
                }
            )
        ) {
            listJson(context)
        } else {
            ""
        }
    } catch (ignored: Throwable) {
        ""
    }

    /** Saari khabar padhi karo; natija taaza suchi ya khaali. */
    @Synchronized
    fun markAllRead(context: Context): String = try {
        val items = loadForChange(context)
        if (items == null) {
            ""
        } else if (items.all { it.read }) {
            listJson(context)
        } else if (save(
                context,
                items.map { it.copy(read = true) }
            )
        ) {
            listJson(context)
        } else {
            ""
        }
    } catch (ignored: Throwable) {
        ""
    }
}
