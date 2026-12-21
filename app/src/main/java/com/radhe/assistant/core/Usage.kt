package com.radhe.assistant.core

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.tools.Tool
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/**
 * Model usage hisaab (Hermes usage/cost ka roop).
 *
 * Har provider jawab me token ginati de toh yaha jama hoti hai —
 * din + model ke hisaab se. Paisa (cost) ka andaza nahi lagate:
 * har company ke daam alag hain aur badalte rehte hain, jhootha
 * hisaab imaandar nahi. Sirf asal token ginati jo server ne di.
 * Server ginati na de toh kuch nahi judta — khaali hisaab saaf
 * batata hai.
 *
 * Server sirf kul ginati (total_tokens) de, bheje/aaye ka
 * bantwara na de, toh kul alag khane (total_only) me judta
 * hai — bantwara andaaz se kabhi nahi banta. Bantwara poora
 * aaya ho toh kul wahi baat dohrata hai, alag se nahi judta
 * (dohri ginati nahi).
 *
 * Call fail/cancel ho jaye par server usage bhej chuka ho
 * toh woh kharcha bhi hisaab me aata hai (UsageLedger):
 * kharcha asal me hua tha, jawab na aana use mitata nahi.
 *
 * Likhai chhoti file me, synchronized + atomic (tmp + rename).
 * Record kabhi jawab ko nahi rokta: har raasta Throwable jaal me.
 */
object UsageRecorder {

    @Volatile
    private var appContext: Context? = null

    /** App shuru hone par ek baar — sirf context rakha jata hai. */
    fun init(context: Context) {
        try {
            appContext = context.applicationContext
        } catch (ignored: Throwable) {
        }
    }

    /**
     * [totalOnlyTokens] sirf woh kul ginati hai jiska
     * bheje/aaye bantwara server ne diya hi nahi —
     * bantwara poora aaya ho toh bulane wala kul yaha
     * bhejta hi nahi (UsageLedger dekho), warna wahi
     * token do baar jud jate.
     */
    fun record(
        model: String,
        promptTokens: Int?,
        completionTokens: Int?,
        totalOnlyTokens: Int? = null
    ) {
        try {
            val context = appContext ?: return
            val prompt = (promptTokens ?: 0)
                .coerceAtLeast(0)
            val completion = (completionTokens ?: 0)
                .coerceAtLeast(0)
            val totalOnly = (totalOnlyTokens ?: 0)
                .coerceAtLeast(0)
            if (prompt <= 0 && completion <= 0 &&
                totalOnly <= 0
            ) return
            UsageStore.add(
                context,
                // Model khane me galti se key chipki ho
                // toh woh hisaab file me pakki nahi
                // bachegi (Diagnostics.safeModel wala
                // hi jaal): scrub sirf pakke aakar
                // kaat-ta hai, aam key-aakar naam
                // looksSecret se pehle hi chhup jayega.
                if (SecretGuard.looksSecret(model)) {
                    "(chhupa hua)"
                } else {
                    BoundedRead.takeSafe(
                        SecretGuard.scrub(
                            model.ifBlank { "unknown" }
                        ), 80
                    )
                },
                prompt,
                completion,
                totalOnly
            )
        } catch (ignored: Throwable) {
            // Hisaab fail ho toh bhi jawab chalega.
        }
    }
}

/**
 * Ek model call (ya Anthropic ke jude segmenton wale
 * ek turn) ka usage khata.
 *
 * Pehle record sirf safal natije par hota tha: server
 * usage bhej chuka ho aur phir call fail/cancel ho
 * jaye toh asal kharcha hisaab se gayab ho jata tha.
 * Ab client stream padhte hue ginati yaha rakhta hai
 * aur call ke har ant par — safal, fail, cancel —
 * finally me [recordOnce] bulata hai. Record ek hi
 * baar hota hai, isliye safal natije ke baad upar
 * wala jaal (safety-stop aadi) phenke toh bhi dohri
 * ginati nahi banti, aur cancel par aadha jawab pura
 * bhi nahi banta — sirf khata band hota hai, galti/
 * rukna waisa hi aage jata hai.
 *
 * Ginati assignment hai, jod nahi: kuch server har
 * chunk me badhti kul ginati bhejte hain. Anthropic
 * ke har segment ka khata [addSegment] se judta hai
 * (har segment alag HTTP call hai, uski ginati usi
 * ki kul hai).
 */
class UsageLedger(private val model: String) {

    var promptTokens: Int? = null
    var completionTokens: Int? = null

    /** Server ki kul ginati (total_tokens aadi), jaisi aayi. */
    var totalTokens: Int? = null

    // Segmenton se aayi woh kul ginati jiska bantwara
    // nahi aaya tha — bantware wale khano se alag,
    // warna dusre segment ka bantwara use nigal leta.
    private var segmentTotalOnlyTokens = 0
    private var recorded = false

    /**
     * Ek segment ka khata isme jodo — segment ke har
     * ant par ek hi baar (bulane wale ka finally).
     */
    fun addSegment(segment: UsageLedger) {
        val (prompt, completion, totalOnly) =
            segment.normalized()
        promptTokens = sumTokens(promptTokens, prompt)
        completionTokens =
            sumTokens(completionTokens, completion)
        segmentTotalOnlyTokens = saturatingAdd(
            segmentTotalOnlyTokens, totalOnly ?: 0
        )
    }

    /** Khata band karo: hisaab me ek hi baar jodo. */
    fun recordOnce() {
        if (recorded) return
        recorded = true
        val (prompt, completion, totalOnly) = normalized()
        UsageRecorder.record(
            model, prompt, completion,
            saturatingAdd(
                totalOnly ?: 0, segmentTotalOnlyTokens
            ).takeIf { it > 0 }
        )
    }

    /**
     * (bheje, aaye, kul-bina-bantwara) roop.
     * Bantwara poora aaya ho toh kul wahi baat hai —
     * alag se nahi judta. Bantwara adhura ho aur kul
     * aaya ho toh sirf kul judta hai: aadha bantwara
     * rakh kar baaki andaaz se bharna jhootha hisaab
     * hota, aur dono rakhne se dohri ginati banti.
     * Kul jaane hue bantware ke jod se bhi chhota ho
     * toh server ki ginati aapas me takrati hai —
     * jaana hua bantwara rakho, kul chhodo.
     * Ulti (negative) ginati kachra hai, khaali maano.
     */
    private fun normalized(): Triple<Int?, Int?, Int?> {
        val prompt = promptTokens?.takeIf { it >= 0 }
        val completion =
            completionTokens?.takeIf { it >= 0 }
        val total = totalTokens?.takeIf { it > 0 }
        if (total == null ||
            (prompt != null && completion != null)
        ) {
            return Triple(prompt, completion, null)
        }
        val known = (prompt ?: 0).toLong() +
            (completion ?: 0).toLong()
        return if (total.toLong() >= known) {
            Triple(null, null, total)
        } else {
            Triple(prompt, completion, null)
        }
    }

    private fun sumTokens(a: Int?, b: Int?): Int? =
        if (a == null && b == null) {
            null
        } else {
            saturatingAdd(a ?: 0, b ?: 0)
        }

    private fun saturatingAdd(a: Int, b: Int): Int {
        val sum = a.toLong() + b.toLong()
        return when {
            sum > Int.MAX_VALUE -> Int.MAX_VALUE
            sum < 0 -> 0
            else -> sum.toInt()
        }
    }
}

object UsageStore {

    private const val MAX_DAYS = 60
    private const val MAX_MODELS_PER_DAY = 100

    // §458: padhai-seema byte me hai, isliye likhai ki
    // seema bhi byte me aur padhai-seema se surakshit
    // neeche — pehle trim akshar ginata tha, gair-ASCII
    // naam byte me bade padte the aur likhi file agli
    // padhai me kat kar kharab maan li jati thi.
    private const val MAX_READ_BYTES = 4_000_000
    private const val MAX_WRITE_BYTES = 3_500_000

    private fun file(context: Context): File =
        File(context.filesDir, "usage.json")

    /**
     * Backup restore ka file-badlav isi monitor me hoga
     * jo @Synchronized add leta hai. Bahar ho toh har
     * model call ke baad aane wala hisaab purana jod
     * padh kar swap ke baad wahi purana hisaab restored
     * usage.json par likh deta tha — restore ulta, aur
     * beech wala hisaab bhi ajeeb jagah judta tha.
     */
    @Synchronized
    fun <T> locked(block: () -> T): T = block()

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    @Synchronized
    fun add(
        context: Context, model: String,
        prompt: Int, completion: Int,
        totalOnly: Int = 0
    ) {
        try {
            // Kharab file ko khaali maan kar upar likhne se
            // purana hisaab mit jata tha — pehle kinare rakho;
            // kinare na rakhe toh is baar hisaab chhodo, file
            // waisi ki waisi bachi rahegi.
            // §458: seema se badi ya na-padh-sakne (IO)
            // file kharab nahi hai — use kinare rakhne se
            // sahi purana hisaab bhi quarantine ho jata
            // tha. Aisi haalat me file achhuti, sirf is
            // baar ka hisaab chhod do.
            val (existing, readState) = readState(context)
            if (readState == ReadState.UNREADABLE) return
            val root = existing ?: run {
                if (!StoreGuard.quarantine(file(context))) return
                // Kinare rakhte hi bell me imaandar khabar
                // (cron wala hi tareeka, §270) — pehle
                // pehla hisaab purani ginati bina khabar
                // gayab kar deta tha. Shade me nahi, woh
                // faisla pending hai.
                try {
                    NewsStore.addThrottled(
                        context,
                        "usage_store_quarantined",
                        "🔔",
                        "Usage hisaab ki file kharab thi",
                        "Purana hisaab kinare rakh diya " +
                            "hai, isliye purani token " +
                            "ginati ab nahi dikhegi. Naya " +
                            "hisaab yahi se shuru hoga."
                    )
                } catch (ignored: Throwable) {
                }
                JSONObject()
            }
            val day = today()
            val days = root.optJSONObject("days") ?: JSONObject()
            val dayObject = days.optJSONObject(day) ?: JSONObject()
            // Server har baar naya model-naam bheje toh file
            // phool kar padhai-seema se bahar ho jati thi.
            val safeModel = if (dayObject.has(model) ||
                dayObject.length() < MAX_MODELS_PER_DAY
            ) model else "anya-model"
            val entry = dayObject.optJSONObject(safeModel) ?: JSONObject()
            // File ki ginati hadd se badi/ulti (kharab ya
            // banayi file) ho toh jod lapet kar ginati
            // ulti (negative) ho jati thi — pehle seema
            // me rakho, jod hadd par atke, lapte nahi.
            val prevCalls = entry.optInt("calls").coerceAtLeast(0)
            entry.put(
                "calls",
                if (prevCalls >= Int.MAX_VALUE) {
                    Int.MAX_VALUE
                } else {
                    prevCalls + 1
                }
            )
            fun addTokens(prev: Long, add: Int): Long {
                val base = prev.coerceAtLeast(0L)
                val inc = add.coerceAtLeast(0)
                return if (base > Long.MAX_VALUE - inc) {
                    Long.MAX_VALUE
                } else {
                    base + inc
                }
            }
            entry.put(
                "prompt",
                addTokens(entry.optLong("prompt"), prompt)
            )
            entry.put(
                "completion",
                addTokens(entry.optLong("completion"), completion)
            )
            // Sirf kul ginati wala khana alag: bantwara
            // server ne diya hi nahi tha, isliye yeh
            // bheje/aaye me ghusaya nahi jata. Purani
            // file me yeh khana nahi hai — optLong
            // waha 0 dega, purana hisaab waisa hi.
            entry.put(
                "total_only",
                addTokens(entry.optLong("total_only"), totalOnly)
            )
            dayObject.put(safeModel, entry)
            days.put(day, dayObject)
            // Purane din kaato — file phoolti nahi rahegi.
            // Aaj ka din kabhi nahi katega: bhavishya ke
            // 60 din file me hon (ghadi aage karke bane)
            // toh kram me aaj peeche pad kar abhi-juda
            // hisaab yahi mit jata tha.
            val keys = mutableListOf<String>()
            val iterator = days.keys()
            while (iterator.hasNext()) keys.add(iterator.next())
            val excess = keys.size - MAX_DAYS
            if (excess > 0) {
                keys.sorted().filter { it != day }
                    .take(excess).forEach { days.remove(it) }
            }
            root.put("days", days)
            // §401: likhi file padhai-seema (4MB) ke
            // andar rahe — restore wali bhari file ek
            // add se seema paar karke agle add par
            // quarantine na ho. Sabse purane din pehle
            // katein, aaj kabhi nahi.
            // §458: naap akshar me nahi, UTF-8 byte me
            // (padhai-seema byte ki hai). Sirf aaj bache
            // aur phir bhi bada ho toh pehle ajnabi
            // root khane, phir aaj ke model khane
            // (abhi-juda model bacha kar) katein —
            // pehle wahi haalat me seema-paar file
            // likh jati thi aur agla add poora hisaab
            // quarantine kar deta tha.
            fun serializedBytes(): Int =
                root.toString()
                    .toByteArray(Charsets.UTF_8).size
            var currentBytes = serializedBytes()
            while (currentBytes > MAX_WRITE_BYTES) {
                val dayKeys = mutableListOf<String>()
                val dayIter = days.keys()
                while (dayIter.hasNext()) {
                    dayKeys.add(dayIter.next())
                }
                val oldest = dayKeys.sorted()
                    .firstOrNull { it != day } ?: break
                days.remove(oldest)
                currentBytes = serializedBytes()
            }
            if (currentBytes > MAX_WRITE_BYTES) {
                val rootKeys = mutableListOf<String>()
                val rootIter = root.keys()
                while (rootIter.hasNext()) {
                    rootKeys.add(rootIter.next())
                }
                rootKeys.filter { it != "days" }
                    .forEach { root.remove(it) }
                currentBytes = serializedBytes()
            }
            if (currentBytes > MAX_WRITE_BYTES) {
                val modelKeys = mutableListOf<String>()
                val modelIter = dayObject.keys()
                while (modelIter.hasNext()) {
                    modelKeys.add(modelIter.next())
                }
                // Bade khane pehle katein, taaki kam
                // model khone padein. Andaza byte me
                // hai; asal naap har chakkar me phir
                // hota hai, isliye andaza chhota pade
                // toh agla chakkar aur kaatega.
                val candidates = modelKeys
                    .filter { it != safeModel }
                    .map { key ->
                        key to (
                            key.toByteArray(
                                Charsets.UTF_8
                            ).size +
                                (dayObject.opt(key)
                                    ?.toString()
                                    ?.toByteArray(
                                        Charsets.UTF_8
                                    )?.size ?: 0)
                            )
                    }
                    .sortedByDescending { it.second }
                var index = 0
                while (index < candidates.size) {
                    val excess = currentBytes -
                        MAX_WRITE_BYTES
                    if (excess <= 0) break
                    var covered = 0
                    while (index < candidates.size &&
                        covered < excess
                    ) {
                        dayObject.remove(
                            candidates[index].first
                        )
                        covered += candidates[index].second
                        index++
                    }
                    currentBytes = serializedBytes()
                }
            }
            if (currentBytes > MAX_WRITE_BYTES) {
                // Abhi-jude model ke ajnabi khane bhi
                // girao — ginati wale chaar khane hi
                // asal hisaab hain.
                val entryKeys = mutableListOf<String>()
                val entryIter = entry.keys()
                while (entryIter.hasNext()) {
                    entryKeys.add(entryIter.next())
                }
                entryKeys.filter {
                    it !in setOf(
                        "calls", "prompt",
                        "completion", "total_only"
                    )
                }.forEach { entry.remove(it) }
                currentBytes = serializedBytes()
            }
            // §458: seema-paar file kabhi mat likho —
            // phir bhi badi ho toh is baar ka hisaab
            // chhod do, purani file waisi ki waisi
            // bachi rahegi.
            if (currentBytes > MAX_WRITE_BYTES) return
            write(context, root)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Padhai ki haalat: OK = hisaab mila (file na ho
     * toh khaali), CORRUPT = JSON kharab/symlink
     * (kinare rakhne layak), UNREADABLE = seema se
     * badi ya IO galti (file achhuti rahegi, §458).
     */
    private enum class ReadState { OK, CORRUPT, UNREADABLE }

    private fun readState(
        context: Context
    ): Pair<JSONObject?, ReadState> = try {
        val target = file(context)
        // File symlink ho toh padhai bahar ki hogi (bahar
        // ka hisaab report/tool me, aur add par woh data
        // store me pakka ho jata). Kharab-file wala raasta:
        // badlav par link kinare (sirf link hatta hai,
        // bahar ki file waisi ki waisi), phir taaza hisaab.
        if (StoreGuard.isSymlink(target)) {
            null to ReadState.CORRUPT
        } else if (target.exists()) {
            // §401: 60 din x 100 model x lambe naam
            // 1MB paar kar sakte the — kata JSON
            // kharab maan kar poora hisaab
            // quarantine ho jata tha.
            // §458: kata-nishan ke saath padho —
            // seema-paar sahi file kata JSON bankar
            // kharab nahi maan li jayegi, woh
            // UNREADABLE hai aur achhuti rahegi.
            val (text, truncated) =
                target.inputStream().use { input ->
                    BoundedRead.textWithTruncation(
                        input, MAX_READ_BYTES
                    )
                }
            if (truncated) {
                null to ReadState.UNREADABLE
            } else if (jsonTooDeep(text)) {
                // §489: gehri teh wala crafted file
                // parse par StackOverflow deta tha aur
                // UNREADABLE bankar kabhi quarantine
                // nahi hota tha — har hisaab par wahi
                // girna. Teh-fail asal kharab hai.
                null to ReadState.CORRUPT
            } else {
                JSONObject(text) to ReadState.OK
            }
        } else {
            JSONObject() to ReadState.OK
        }
    } catch (ignored: JSONException) {
        // Asal kharab JSON hi kinare rakhne layak hai.
        null to ReadState.CORRUPT
    } catch (ignored: IOException) {
        // §458: IO galti par file kharab saabit nahi
        // hoti — achhuti rakho, quarantine nahi.
        null to ReadState.UNREADABLE
    } catch (ignored: Throwable) {
        null to ReadState.UNREADABLE
    }

    /** Null = file hai par kharab/na-padh-sakne wali. */
    private fun readOrNull(context: Context): JSONObject? =
        readState(context).first

    private fun write(context: Context, root: JSONObject) {
        // Rename fail ho toh purana hisaab surakshit; is baar
        // ka hisaab chhod diya jata hai, jawab nahi rukta.
        // Likhne se thik pehle dobara symlink jaanch: padhai
        // ke baad link aa gaya ho toh bahar ka data pakka
        // nahi hoga. Latka (dangling) link chalega — rename
        // link ko hi badalta hai, bahar file banti nahi.
        val target = file(context)
        if (!StoreGuard.isSymlink(target) || !target.exists()) {
            AtomicWrite.text(target, root.toString())
        }
    }

    /** Saaf hisaab text — aaj + pichhle 7 din + kul. */
    @Synchronized
    fun report(context: Context): String {
        return try {
            // Kharab file "koi hisaab nahi" nahi hai —
            // pehle read() khaali dekar wahi jhooth bolta
            // tha. Khaali hisaab asal haalat hai, uspar
            // neeche wali saaf line hi aayegi.
            val root = readOrNull(context)
                ?: return "Usage hisaab ki file kharab hai — " +
                    "purani token ginati padhi nahi ja " +
                    "rahi. Backup se wapas lao; naya " +
                    "hisaab agle jawab se phir judna " +
                    "shuru hoga."
            val days = root.optJSONObject("days")
                ?: return "Abhi tak koi usage hisaab nahi hai. " +
                    "Kuch server token ginati bhejte hi nahi — " +
                    "ginati aayegi toh yaha judti jayegi."
            val keys = mutableListOf<String>()
            val iterator = days.keys()
            while (iterator.hasNext()) keys.add(iterator.next())
            if (keys.isEmpty()) {
                return "Abhi tak koi usage hisaab nahi hai."
            }
            val sorted = keys.sorted()
            val builder = StringBuilder()
            fun appendDay(day: String) {
                val dayObject = days.optJSONObject(day) ?: return
                var calls = 0L
                var prompt = 0L
                var completion = 0L
                var totalOnly = 0L
                val models = mutableListOf<String>()
                // File ki ulti/badi ginati kul ko ulti
                // nahi karegi (add wala hi jaal): har
                // ginati seema me, kul jod hadd par
                // atke, lapte nahi.
                fun satAdd(total: Long, value: Long): Long {
                    val inc = value.coerceAtLeast(0L)
                    return if (total > Long.MAX_VALUE - inc) {
                        Long.MAX_VALUE
                    } else {
                        total + inc
                    }
                }
                val modelIterator = dayObject.keys()
                while (modelIterator.hasNext()) {
                    val model = modelIterator.next()
                    val entry = dayObject.optJSONObject(model) ?: continue
                    calls = satAdd(
                        calls,
                        entry.optInt("calls").toLong()
                    )
                    prompt = satAdd(
                        prompt, entry.optLong("prompt")
                    )
                    completion = satAdd(
                        completion,
                        entry.optLong("completion")
                    )
                    totalOnly = satAdd(
                        totalOnly,
                        entry.optLong("total_only")
                    )
                    // Dikhayi kataar seema-band: add par
                    // 100 model ki seema hai, par bani hui
                    // file me hazaaron model hon toh report
                    // (tool natija) phool jata tha. Kul
                    // ginati upar saari judti hai, kataar
                    // pehle 100 ki hi banti hai.
                    if (models.size < MAX_MODELS_PER_DAY) {
                        val modelTotalOnly = entry
                            .optLong("total_only")
                            .coerceAtLeast(0L)
                        // Purani/restore file me rahasya-
                        // aakar model-naam pada ho toh
                        // report (tool natija) me nahi
                        // jayega — record wala hi jaal.
                        val shownModel = if (
                            SecretGuard.looksSecret(model)
                        ) {
                            "(chhupa hua)"
                        } else {
                            BoundedRead.takeSafe(
                                PromptFence.strip(
                                    SecretGuard.scrub(model)
                                ), 80
                            )
                        }
                        models.add(
                            "$shownModel: ${entry.optInt("calls").coerceAtLeast(0)} call, " +
                                "${entry.optLong("prompt").coerceAtLeast(0L)} bheje + " +
                                "${entry.optLong("completion").coerceAtLeast(0L)} aaye token" +
                                if (modelTotalOnly > 0) {
                                    " + $modelTotalOnly kul " +
                                        "token (bantwara " +
                                        "server ne nahi diya)"
                                } else {
                                    ""
                                }
                        )
                    }
                }
                // Din ki kunji file se aati hai — usme
                // nayi line/bandhi-nishan ho toh report
                // (tool natija) me jhoothi line nahi banegi.
                builder.append(
                    BoundedRead.takeSafe(PromptFence.strip(day), 32)
                )
                    .append(" — ").append(calls).append(" call, ")
                    .append(prompt).append(" bheje + ")
                    .append(completion).append(" aaye")
                if (totalOnly > 0) {
                    builder.append(" + ").append(totalOnly)
                        .append(
                            " kul (bantwara server ne " +
                                "nahi diya)"
                        )
                }
                builder.append(" = ")
                    .append(
                        satAdd(
                            satAdd(prompt, completion),
                            totalOnly
                        )
                    ).append(" token\n")
                models.sorted().forEach {
                    builder.append("  ").append(it).append('\n')
                }
            }
            builder.append("Aaj ka hisaab:\n")
            if (today() in sorted) appendDay(today())
            else builder.append("Aaj abhi koi ginati nahi aayi.\n")
            val recent = sorted.takeLast(7)
            if (recent.size > 1 || (recent.size == 1 && recent[0] != today())) {
                builder.append("\nPichhle din:\n")
                recent.filter { it != today() }.forEach { appendDay(it) }
            }
            builder.append(
                "\nNote: yeh sirf woh token hain jo server ne " +
                    "bataye — fail/ruki call par server ne " +
                    "ginati bheji ho toh woh bhi judti hai. " +
                    "Paisa ka hisaab yaha nahi " +
                    "lagta — daam har company ke alag hote hain."
            )
            builder.toString().trim()
        } catch (error: Throwable) {
            "Usage hisaab padhna fail hua: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
        }
    }
}

/** usage_report tool — user puche toh hisaab saaf shabdon me. */
class UsageReportTool(private val context: Context) : Tool {
    override val name = "usage_report"
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
    // §382: cron me read-only chalega (natija sirf
    // apni chat/notification me); gateway/MCP nahi.
    override val cronReadAllowed = true
    override val description =
        "Model usage ka hisaab dekho: aaj aur pichhle dinon me " +
            "kitni call aur kitne token (bheje + aaye) lage, " +
            "model ke hisaab se. User kharcha/usage/token puche " +
            "tab use karo. Paisa ka andaza kabhi mat lagao — " +
            "sirf token ginati batao."

    override suspend fun run(argsJson: String): String = try {
        UsageStore.report(context)
    } catch (error: Throwable) {
        "Usage hisaab fail hua: " +
            PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                .ifBlank { error.javaClass.simpleName }
    }
}
