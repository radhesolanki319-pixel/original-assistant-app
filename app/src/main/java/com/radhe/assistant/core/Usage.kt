package com.radhe.assistant.core

import android.content.Context
import com.radhe.assistant.tools.Tool
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

    fun record(model: String, promptTokens: Int?, completionTokens: Int?) {
        try {
            val context = appContext ?: return
            val prompt = promptTokens ?: 0
            val completion = completionTokens ?: 0
            if (prompt <= 0 && completion <= 0) return
            UsageStore.add(
                context,
                BoundedRead.takeSafe(
                    SecretGuard.scrub(
                        model.ifBlank { "unknown" }
                    ), 80
                ),
                prompt.coerceAtLeast(0),
                completion.coerceAtLeast(0)
            )
        } catch (ignored: Throwable) {
            // Hisaab fail ho toh bhi jawab chalega.
        }
    }
}

object UsageStore {

    private const val MAX_DAYS = 60
    private const val MAX_MODELS_PER_DAY = 100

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
    fun add(context: Context, model: String, prompt: Int, completion: Int) {
        try {
            // Kharab file ko khaali maan kar upar likhne se
            // purana hisaab mit jata tha — pehle kinare rakho;
            // kinare na rakhe toh is baar hisaab chhodo, file
            // waisi ki waisi bachi rahegi.
            val root = readOrNull(context) ?: run {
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
            write(context, root)
        } catch (ignored: Throwable) {
        }
    }

    /** Null = file hai par kharab/na-padh-sakne wali. */
    private fun readOrNull(context: Context): JSONObject? = try {
        val target = file(context)
        // File symlink ho toh padhai bahar ki hogi (bahar
        // ka hisaab report/tool me, aur add par woh data
        // store me pakka ho jata). Kharab-file wala raasta:
        // badlav par link kinare (sirf link hatta hai,
        // bahar ki file waisi ki waisi), phir taaza hisaab.
        if (StoreGuard.isSymlink(target)) {
            null
        } else if (target.exists()) {
            JSONObject(BoundedRead.fileText(target, 1_000_000))
        } else {
            JSONObject()
        }
    } catch (ignored: Throwable) {
        null
    }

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
                    // Dikhayi kataar seema-band: add par
                    // 100 model ki seema hai, par bani hui
                    // file me hazaaron model hon toh report
                    // (tool natija) phool jata tha. Kul
                    // ginati upar saari judti hai, kataar
                    // pehle 100 ki hi banti hai.
                    if (models.size < MAX_MODELS_PER_DAY) {
                        models.add(
                            "${BoundedRead.takeSafe(PromptFence.strip(SecretGuard.scrub(model)), 80)}: ${entry.optInt("calls").coerceAtLeast(0)} call, " +
                                "${entry.optLong("prompt").coerceAtLeast(0L)} bheje + " +
                                "${entry.optLong("completion").coerceAtLeast(0L)} aaye token"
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
                    .append(completion).append(" aaye = ")
                    .append(
                        if (prompt >
                            Long.MAX_VALUE - completion
                        ) {
                            Long.MAX_VALUE
                        } else {
                            prompt + completion
                        }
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
                    "jawab me bataye. Paisa ka hisaab yaha nahi " +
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
