package com.radhe.assistant.cron

import com.radhe.assistant.providers.jsonTooDeep

import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.StoreGuard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.agent.AssistantAgent
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.ui.JennaActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Samay wale kaam (cron) — Phase 4.
 *
 * Job = ek prompt jo samay par agent ko chalana hai. Ek baar wala
 * (interval 0) ya dohrane wala (kam se kam 15 minute — Android ki
 * seema). Chalana WorkManager ke zimme: app band ho, phone restart
 * ho, kaam phir bhi samay par uthega (battery ke hisaab se thoda
 * idhar-udhar ho sakta hai — imaandar seema).
 *
 * Suraksha: peeche chalte samay ApprovalGate ka handler nahi hota,
 * isliye khatarnak tool (file likhna/mitana, app kholna) apne aap
 * mana ho jayega. Bina user ke dekhe khatarnak kaam kabhi nahi.
 * Natija notification me aur chat history me dono milega.
 */
data class CronJob(
    val id: String,
    val title: String,
    val prompt: String,
    val intervalMinutes: Long,
    val nextRunAt: Long,
    val lastRunAt: Long = 0L,
    val lastResult: String = "",
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    // Daawa (claim) nishan: worker baari pakde toh
    // asal due samay + daawa samay yaha likhta hai,
    // natija likhne par saaf hota hai. Beech me
    // process mare toh scheduleAll isse pehchan kar
    // khabar dega — baari chup-chaap gayab nahi
    // hogi (§346). Dobara chalana nahi hai: tool
    // asar aadha ho chuka ho sakta hai.
    val claimedFor: Long = 0L,
    val claimAt: Long = 0L,
    // Kataar-timeout par dobara lagne ki ginati:
    // turn shuru hi na hua ho (taala kataar me
    // 10 minute beet gaye) toh baari kho ti nahi,
    // stagger ke saath phir lagti hai. Ginati
    // pakki hai taaki har naye alarm par seema
    // taaza na ho jaye; asal natije par 0.
    val queueRetries: Int = 0,
    // Asal ghadi (grid) ka agla bindu, kataar-retry
    // ke samay se alag rakha hua: daawa dohrane wale
    // kaam ka agla grid bindu yaha bhi likhta hai,
    // kataar-timeout nextRunAt ko retry samay par
    // le jaye toh bhi yeh bacha rehta hai — warna
    // retry ka daawa retry samay se nayi ghadi bana
    // deta tha aur roz 09:00 wala kaam hamesha ke
    // liye 09:11+ par khisak jata tha. Asal natije
    // par 0. Purani jobs.json me yeh khana hai hi
    // nahi — optLong se 0, purana bartav waisa hi.
    val nextGridRunAt: Long = 0L
)

/** Jobs ki file — app ke apne folder me, har kaam jaal me. */
class CronStore(context: Context) {

    private val appContext: Context = context.applicationContext

    private val dir: File =
        File(context.applicationContext.filesDir, "cron")
            .apply { mkdirs() }

    private val file: File = File(dir, "jobs.json")

    /**
     * Folder ya file symlink ho toh raasta bahar ka hai:
     * padhai bahar ke kaam laakar chala sakti thi (cron
     * prompt agent turn banta hai), aur folder symlink
     * ho toh atomic likhai bahar ki jobs.json kuchal
     * deti thi. Aisi haalat me suchi kharab wali (null),
     * badlav imaandar mana — bahar ki file kabhi chhuti
     * nahi. Sirf file symlink ho toh badlav par link
     * kinare rakh kar taazi suchi shuru hoti hai
     * (allForChangeLocked), folder symlink par woh bhi
     * nahi — kinare rakhna bahar ki file hata deta.
     */
    private fun symlinkRaasta(): Boolean =
        StoreGuard.isSymlink(dir) || StoreGuard.isSymlink(file)

    // Har jagah CronStore ka NAYA instance banta hai (tool, worker,
    // Jobs screen) — instance wala @Synchronized taala kisi ko
    // rokta hi nahi tha. Do likhai ek saath hon toh ek hi tmp
    // file par takraav aur ek kaam chup-chaap kho sakta tha.
    // Taala ab saajha hai, saare instance ek hi kataar me.
    fun all(): List<CronJob> =
        synchronized(LOCK) { allLocked() ?: emptyList() }

    /**
     * Backup banane ki tasveer (snapshot) isi LOCK me
     * hogi jo saare badlav lete hain. Bahar ho toh backup
     * ke beech worker ka daawa/naya kaam jobs.json badal
     * deta tha aur zip me cron ek samay ka, baaki hisse
     * dusre samay ke aa jate the.
     */
    fun <T> locked(block: () -> T): T =
        synchronized(LOCK) { block() }

    /** Null = file hai par kharab (saare kaam mare) —
     *  all() me yeh "koi kaam nahi" jaisa dikhta tha. */
    fun allOrNull(): List<CronJob>? =
        synchronized(LOCK) { allLocked() }

    /**
     * Null matlab file hai par kharab/na-padh-sakne wali.
     * Badlav wala raasta use "khaali" maan kar saare samay
     * wale kaam nahi mitayega — kharab file kinare rakh kar
     * hi nayi suchi shuru hogi (StoreGuard), warna mana.
     * Dohri/khaali id (restore file) me pehla kaam bachta
     * hai, baaki chhod diye jate hain — warna ek kaam
     * hatana/band karna dohre kaam ko bhi lagta tha aur
     * alarm ki pehchan takrati thi.
     */
    private fun allLocked(): List<CronJob>? = try {
        if (symlinkRaasta()) {
            null
        } else if (dir.exists() && !dir.isDirectory) {
            // filesDir/cron folder ki jagah aam file hai:
            // pehle jobs.json "nahi hai" maan kar suchi
            // khaali dikhti thi aur saare kaam chup-chaap
            // mare rehte the. Yeh kharab haalat hai,
            // khaali suchi nahi.
            null
        } else if (!dir.exists() &&
            !dir.mkdirs() && !dir.isDirectory
        ) {
            // Folder ban hi nahi paya — "koi kaam nahi"
            // ka jhooth nahi, kharab suchi wali khabar.
            null
        } else if (!file.exists()) {
            emptyList()
        } else {
            // §488: teh jaanch parse se pehle (§479).
            val cronText =
                BoundedRead.fileText(file, 4_000_000)
            if (jsonTooDeep(cronText)) {
                throw IllegalStateException(
                    "cron JSON teh hadd se zyada"
                )
            }
            val array = JSONArray(cronText)
            // Seema se zyada kaam ya hadd se lamba
            // prompt/title/id (crafted restore) chup-
            // chaap kat-ta/girta tha aur pehla badlav
            // kata hissa pakka kar deta tha — 200 alarm
            // MAX_JOBS ke bawjud chal sakte the. Asal
            // create() yahi seema lagata hai, isliye
            // aisi file kharab hai: quarantine + bell
            // wala raasta chalega, kata kaam nahi.
            if (array.length() > 200) {
                throw IllegalStateException("cron suchi hadd se badi")
            }
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i)
                    ?: throw IllegalStateException("cron entry kharab")
                if (o.optString("id").length > 64 ||
                    o.optString("title").length > 120 ||
                    o.optString("prompt").length > 4_000
                ) {
                    throw IllegalStateException("cron field hadd se bada")
                }
            }
            (0 until array.length()).mapNotNull { i ->
                try {
                    val o = array.getJSONObject(i)
                    // Field seema-band (restore/haath se bani file
                    // ke liye); seema wahi jo create() lagata hai.
                    CronJob(
                        id = BoundedRead.takeSafe(o.getString("id"), 64),
                        title = BoundedRead.takeSafe(o.optString("title"), 120),
                        prompt = BoundedRead.takeSafe(o.optString("prompt"), 4_000),
                        intervalMinutes = o.optLong("intervalMinutes")
                            .let { if (it <= 0L) 0L else it.coerceIn(15L, 525_600L) },
                        nextRunAt = o.optLong("nextRunAt"),
                        lastRunAt = o.optLong("lastRunAt"),
                        lastResult = BoundedRead.takeSafe(o.optString("lastResult"), 2_000),
                        enabled = o.optBoolean("enabled", true),
                        createdAt = o.optLong("createdAt"),
                        claimedFor = o.optLong("claimedFor"),
                        claimAt = o.optLong("claimAt"),
                        queueRetries = o.optInt("queueRetries")
                            .coerceIn(0, 20),
                        // Ek-baar wale par grid ka koi
                        // matlab nahi (restore file me
                        // pada ho toh bhi 0); negative
                        // bhi 0. Khana na ho toh optLong
                        // 0 deta hai — purani file waisi
                        // hi chalegi.
                        nextGridRunAt =
                            if (o.optLong("intervalMinutes") <= 0L) {
                                0L
                            } else {
                                o.optLong("nextGridRunAt")
                                    .coerceAtLeast(0L)
                            }
                    )
                } catch (ignored: Throwable) {
                    null
                }
            }.filter { it.id.isNotBlank() }
                .distinctBy { it.id }
                .sortedBy { it.nextRunAt }
        }
    } catch (ignored: Throwable) {
        null
    }

    /** Badlav ke liye suchi; kharab file kinare rakh kar khaali,
     *  kinare na rakhe toh null (badlav mana, kaam surakshit).
     *  Sirf LOCK ke andar bulana hai. */
    private fun allForChangeLocked(): List<CronJob>? =
        allLocked()
            ?: if (!StoreGuard.isSymlink(dir) &&
                StoreGuard.quarantine(file)
            ) {
                // Kharab suchi kinare gayi matlab saare
                // purane kaam suchi se gaye. Pehle yeh
                // chup-chaap hota tha: worker ka daawa,
                // naya kaam ya hataana — jo bhi pehle
                // badlav karta, purane kaam bina khabar
                // gayab ho jate the aur scheduleAll ki
                // kharab-suchi bell bhi kabhi nahi aati
                // thi (file ab hai hi nahi, suchi khaali
                // dikhti thi). Bell me imaandar khabar —
                // shade me nahi, woh faisla pending hai.
                try {
                    com.radhe.assistant.core.NewsStore
                        .addThrottled(
                            appContext,
                            "cron_store_quarantined",
                            "🔔",
                            "Samay wale kaam ki suchi kharab thi",
                            "Purani suchi kinare rakh di hai, " +
                                "isliye purane samay wale kaam " +
                                "ab nahi chalenge. Jenna khol " +
                                "kar Jobs me kaam dobara lagao."
                        )
                } catch (ignored: Throwable) {
                }
                emptyList()
            } else {
                null
            }

    /** Likhai fail ho toh false — jhoothi haan kabhi nahi. */
    fun save(job: CronJob): Boolean = synchronized(LOCK) {
        val loaded = allForChangeLocked() ?: return@synchronized false
        writeAll(loaded.filter { it.id != job.id } + job)
    }

    /**
     * Naya kaam seema ke saath, ginati+likhai ek hi taale me.
     * Seema pehle sirf ek tool me thi, taale ke bahar — Jobs
     * screen se bina seema kaam lag jate the aur chat+MCP ek
     * saath 49 par dono nikal sakte the.
     */
    fun saveNew(job: CronJob, maxJobs: Int): Boolean =
        synchronized(LOCK) {
            val jobs = allForChangeLocked()
                ?: return@synchronized false
            // Id pehle se ho toh naya kaam purane ko chup-
            // chaap badal deta tha (id sirf 8 akshar ki hai,
            // takraav mumkin hai) — purana kaam aur uska
            // alarm dono kho jate the. Ab mana; bulane wala
            // nayi id se dobara koshish karega.
            if (jobs.any { it.id == job.id } ||
                jobs.size >= maxJobs
            ) {
                false
            } else {
                writeAll(jobs + job)
            }
        }

    /**
     * Taaza haalat par badlav, ek hi taale me: padhna,
     * badalna, likhna beech me koi aur nahi ghusega.
     * Kaam hata diya gaya ho (ya transform null de, ya
     * likhai fail ho) toh null — purani copy se hata hua
     * kaam zinda, ya band kiya hua phir chalu, nahi hoga.
     */
    fun updateIfPresent(
        id: String,
        // Worker ke apne daawa/retry/natija wale
        // badlav grid jaan-bujh kar rakhte/badte
        // hain, woh yeh sach dekar aayenge. Bahar
        // wala badlav (Jobs screen ka band/chalu,
        // aage ka koi edit) nahi dega — waha purana
        // grid saaf hoga, neeche dekho.
        preserveNextGrid: Boolean = false,
        transform: (CronJob) -> CronJob?
    ): CronJob? = synchronized(LOCK) {
        val jobs = allForChangeLocked()
            ?: return@synchronized null
        val current = jobs.firstOrNull { it.id == id }
            ?: return@synchronized null
        val updated = transform(current)
            ?: return@synchronized null
        // Badlav pehchan badal de toh do kaam ek id par
        // aa sakte the (dusre kaam ki id) — pehchan wahi
        // rahegi jo khoji thi.
        val idSafe = if (updated.id == id) {
            updated
        } else {
            updated.copy(id = id)
        }
        // Band/chalu ya samay/interval badalne wala
        // bahar ka badlav purana grid saath le jata
        // tha: kataar-retry ke beech band karke phir
        // chalu karne par naya samay (abhi+60s) nayi
        // ghadi ka bindu hai, par bacha hua grid agle
        // daawe par purani ghadi wapas le aata tha.
        // Badlav ne grid khud na chhua ho aur chalu/
        // samay/interval me se kuch badla ho toh grid
        // saaf — naya samay hi nayi ghadi banega.
        // Hataana (delete) poori kataar hi hatata
        // hai, waha grid bachne ka sawaal hi nahi.
        val safeUpdated = if (
            !preserveNextGrid &&
            idSafe.nextGridRunAt != 0L &&
            idSafe.nextGridRunAt == current.nextGridRunAt &&
            (idSafe.enabled != current.enabled ||
                idSafe.nextRunAt != current.nextRunAt ||
                idSafe.intervalMinutes !=
                current.intervalMinutes)
        ) {
            idSafe.copy(nextGridRunAt = 0L)
        } else {
            idSafe
        }
        if (writeAll(jobs.filter { it.id != id } + safeUpdated)) {
            safeUpdated
        } else {
            null
        }
    }

    fun delete(id: String): Boolean = synchronized(LOCK) {
        val jobs = allForChangeLocked() ?: return@synchronized false
        val kept = jobs.filter { it.id != id }
        if (kept.size == jobs.size) {
            false
        } else {
            writeAll(kept)
        }
    }

    fun find(id: String): CronJob? =
        all().firstOrNull { it.id == id }

    /** Restore swap ka natija: swap hua ya nahi, swap se
     *  pehle ke id, swap ke baad ke id, aur baad wali
     *  suchi kharab hai kya — alarm reconcile ke liye. */
    data class RestoreSwapResult(
        val swapped: Boolean,
        val previousIds: List<String>,
        val restoredIds: List<String>,
        val restoredCorrupt: Boolean
    )

    /**
     * Backup restore ka cron folder badlav — wahi LOCK
     * ke andar jo baaki saare badlav lete hain. Pehle
     * restore folder ko taale ke bahar rename karta tha:
     * beech me worker ka daawa ya naya kaam purani suchi
     * padh kar swap ke baad wahi purani suchi restored
     * jobs.json par likh sakta tha (restore chup-chaap
     * ulta), ya beech wale pal me likhai cron folder
     * dobara bana deti toh fresh rename aur rollback
     * dono fail hokar purana data old-restore me atka
     * reh jata tha. Pehle/baad ke id bhi usi taale me
     * pakde jate hain, warna beech me bana kaam swap me
     * kho kar bhi uska alarm bacha rehta tha.
     * [deleteTree] symlink ke paar kabhi nahi jata
     * (bulane wale ka no-follow wala hi).
     */
    fun restoreSwap(
        fresh: File,
        old: File,
        deleteTree: (File) -> Unit
    ): RestoreSwapResult = synchronized(LOCK) {
        var previousIds: List<String> = emptyList()
        var swapped = false
        try {
            // Kharab/symlink suchi par pehle ke id pata
            // nahi chal sakte — khaali; unke bache alarm
            // fire hokar daawa-gate par ruk jayenge.
            previousIds = allLocked()?.map { it.id }
                ?: emptyList()
            deleteTree(old)
            swapped = when {
                // Live raasta symlink ho toh sirf link
                // hatao (target chhua nahi jayega) —
                // warna rename uspar fail hota tha aur
                // store hamesha kharab-suchi haalat me
                // atka rehta tha.
                StoreGuard.isSymlink(dir) -> {
                    deleteTree(dir)
                    fresh.renameTo(dir)
                }
                dir.exists() && !dir.renameTo(old) -> false
                fresh.renameTo(dir) -> {
                    deleteTree(old)
                    true
                }
                else -> {
                    if (!dir.exists() &&
                        !StoreGuard.isSymlink(dir) &&
                        old.exists()
                    ) {
                        old.renameTo(dir)
                    }
                    false
                }
            }
        } catch (ignored: Throwable) {
            swapped = false
        }
        val restored = try {
            allLocked()
        } catch (ignored: Throwable) {
            null
        }
        RestoreSwapResult(
            swapped = swapped,
            previousIds = previousIds,
            restoredIds = restored?.map { it.id }
                ?: emptyList(),
            restoredCorrupt = restored == null
        )
    }

    companion object {
        private val LOCK = Any()
    }

    private fun writeAll(jobs: List<CronJob>): Boolean {
        return try {
            val array = JSONArray()
            for (job in jobs) {
                array.put(
                    JSONObject()
                        .put("id", job.id)
                        .put("title", job.title)
                        .put("prompt", job.prompt)
                        .put("intervalMinutes", job.intervalMinutes)
                        .put("nextRunAt", job.nextRunAt)
                        .put("lastRunAt", job.lastRunAt)
                        .put(
                        "lastResult",
                        BoundedRead.takeSafe(job.lastResult, 2000)
                    )
                        .put("enabled", job.enabled)
                        .put("createdAt", job.createdAt)
                        .put("claimedFor", job.claimedFor)
                        .put("claimAt", job.claimAt)
                        .put("queueRetries", job.queueRetries)
                        .put("nextGridRunAt", job.nextGridRunAt)
                )
            }
            // Likhne se thik pehle dobara jaanch: raasta
            // beech me symlink ban gaya ho toh mana.
            !symlinkRaasta() &&
                AtomicWrite.text(file, array.toString())
        } catch (ignored: Throwable) {
            // File na likhe toh bhi app chalegi, par bulane
            // wala jhootha "lag gaya/hat gaya" nahi bolega.
            false
        }
    }
}

/** WorkManager par job lagana / hatana. */
object CronScheduler {

    fun create(
        context: Context,
        title: String,
        prompt: String,
        delayMinutes: Long,
        intervalMinutes: Long
    ): CronJob? {
        // Seema-band: bahut bada delay guna karne par overflow
        // hokar samay peeche ja sakta tha (kaam turant chal
        // padta). Ek saal se zyada ka kaam yaha nahi lagta.
        val safeDelay = delayMinutes.coerceIn(1L, MAX_MINUTES)
        val safeInterval = when {
            intervalMinutes <= 0L -> 0L
            intervalMinutes < MIN_INTERVAL_MINUTES -> MIN_INTERVAL_MINUTES
            else -> intervalMinutes.coerceAtMost(MAX_MINUTES)
        }
        val cleanPrompt = BoundedRead.takeSafe(
            prompt.trim(), MAX_PROMPT_CHARS
        )
        // Id takraav par nayi id se dobara koshish — pehle
        // takraav wala naya kaam purane ko badal deta tha.
        // Suchi bhari/kharab ho toh koshishen jaldi khatm
        // hoti hain aur null jata hai (jhoothi haan nahi).
        repeat(8) {
            val job = CronJob(
                id = UUID.randomUUID().toString().take(8),
                title = BoundedRead.takeSafe(
                    title.trim(), MAX_TITLE_CHARS
                ).ifBlank { BoundedRead.takeSafe(cleanPrompt, 40) },
                prompt = cleanPrompt,
                intervalMinutes = safeInterval,
                nextRunAt = System.currentTimeMillis() +
                    safeDelay * 60_000L
            )
            // Suchi me likha jaye tabhi alarm lagega — warna
            // WorkManager aise kaam ko jagata jo file me hai
            // hi nahi, aur user ko jhoothi haan milti thi.
            if (CronStore(context).saveNew(job, MAX_JOBS)) {
                // Nayi id hai: usi naam ka purana (hata
                // hue kaam ka bacha) worker chal raha ho
                // toh use kaatna hi sahi hai, naye kaam ka
                // alarm uske peeche nahi atkega.
                if (schedule(
                        context, job, replaceRunning = true
                    )
                ) {
                    return job
                }
                // Alarm usi pal fail ho toh kaam wapas hata
                // do: pehle schedule() ka false yaha nigla
                // jata tha aur bulane wala "lag gaya, pehli
                // baar <samay>" bolta tha, jabki alarm tha
                // hi nahi (agle scheduleAll tak, 12 ghante
                // tak late). Ab "nahi laga" imaandar hai,
                // user phir koshish kar sakta hai. Bell
                // schedule() pehle hi baja chuka hai.
                CronStore(context).delete(job.id)
                cancel(context, job.id)
                return null
            }
        }
        return null
    }

    /**
     * true = alarm lag gaya (ya kaam band hai).
     * Pehle fail chup-chaap nigla jata tha aur
     * bulane wala jhoothi "lag gaya" haan bolta tha.
     *
     * REPLACE chalte hue worker ko bhi cancel kar
     * deta hai (scheduleAll wali seekh) — par bahar
     * wala REPLACE raasta yahi istemal karta tha.
     * Ek-baar wala kaam daave par band ho jata hai,
     * isliye chalte hue (10 minute tak) Jobs screen
     * par "CHALU KARO" dikhta hai; use dabane par
     * REPLACE wahi chalta turn beech me kaat deta
     * tha — natija/khabar gayab, aur naya alarm
     * 60 second me wahi kaam dobara chala deta tha
     * (tool ke asar do baar). Worker ki aakhri
     * likhai is haalat ko bachaane ke liye bani thi,
     * par turn wahan pahunchta hi nahi tha. Ab
     * bahar wala REPLACE, worker chal raha ho toh,
     * APPEND_OR_REPLACE ban jata hai: naya alarm
     * chalte turn ke baad lagega, turn katega nahi,
     * aur aakhri likhai taaza haalat se agla alarm
     * pakka karke kataar saaf kar degi.
     * [replaceRunning] sirf unke liye hai jinka
     * kaatna hi sahi hai: naya kaam (create) aur
     * worker khud apni aakhri likhai par (woh turn
     * pura kar chuka hai; REPLACE kataar me atka
     * purana alarm saaf karke agla pakka karta hai).
     */
    fun schedule(
        context: Context,
        job: CronJob,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
        replaceRunning: Boolean = false
    ): Boolean {
        try {
            if (!job.enabled) return true
            // Overflow jaal: restore file me nextRunAt bahut bada
            // (Long.MAX jaisa) ho toh ghataav negative hokar kaam
            // turant chal padta. Ab adhiktam ek saal ki deri.
            val now = System.currentTimeMillis()
            val maxDelayMs = MAX_MINUTES * 60_000L
            val delayMs = when {
                job.nextRunAt <= now -> 1_000L
                job.nextRunAt - now > maxDelayMs -> maxDelayMs
                else -> (job.nextRunAt - now).coerceAtLeast(1_000L)
            }
            val request = OneTimeWorkRequestBuilder<CronWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setInputData(
                    Data.Builder().putString(CronWorker.KEY_JOB_ID, job.id).build()
                )
                .addTag(TAG)
                // Kaam ki pehchan tag me bhi: WorkInfo
                // input data nahi deta, isliye bina iske
                // hata diye kaam ke anath alarm pehchanne
                // ka koi raasta nahi tha (registry hai hi
                // nahi). Ab scheduleAll tag se saare cron
                // alarm gin kar anath saaf kar sakta hai.
                .addTag(jobTag(job.id))
                .build()
            // APPEND sirf asal RUNNING par: chalta turn
            // REPLACE se kat jata tha, isliye uske peeche
            // naya alarm lagega, turn katega nahi.
            // Sirf ENQUEUED/BLOCKED ho toh REPLACE hi
            // rahega — pehle woh bhi APPEND ban jata tha
            // aur paas wala naya alarm door wale purane
            // alarm ke peeche BLOCKED atka rehta tha
            // (roz wala kaam kal ka, band-chalu karke
            // 60 second wala alarm kal tak ruka; cancel
            // async hai, purana ENQUEUED dikhta rehta
            // hai). Kataar wala alarm katna hi sahi hai,
            // naya samay wahi lega.
            // Jaanch fail (null) par bhi APPEND: pehle
            // fail = false maan kar REPLACE chalta turn
            // kaat deta tha aur wahi kaam dobara chalta
            // tha. REPLACE sirf pakke "nahi chal raha"
            // par. replaceRunning wala andar ka raasta
            // (worker ki aakhri likhai) hi REPLACE
            // rakhega.
            val states = if (
                policy == ExistingWorkPolicy.REPLACE &&
                !replaceRunning
            ) {
                workStates(context, job.id)
            } else {
                null
            }
            val effectivePolicy = if (
                policy == ExistingWorkPolicy.REPLACE &&
                !replaceRunning &&
                (states == null ||
                    WorkInfo.State.RUNNING in states)
            ) {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                policy
            }
            val operation = WorkManager
                .getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    workName(job.id), effectivePolicy, request
                )
            // enqueue async hai: asal galti throw nahi
            // hoti, future me dab jati thi — koi dekhta
            // hi nahi tha. Fail par record + bell (24
            // ghante me ek), warna chain chup-chaap marti.
            try {
                operation.result.addListener(
                    {
                        try {
                            // Safal ho toh get() chup-chaap
                            // lautta hai; fail ho toh wahi
                            // exception phenkta hai.
                            operation.result.get()
                            // §454: enqueue 5s timeout par
                            // false lautta tha par operation
                            // cancel nahi hota tha — create
                            // job hata deta, phir alarm der
                            // se lag kar anath reh jata tha.
                            // Der se lagi safalta par taaza
                            // suchi jaancho: kaam gaya/band
                            // ho toh yahi alarm kaat do.
                            // Suchi padhna fail (null) ho
                            // toh haath mat lagao.
                            val jobs = try {
                                CronStore(
                                    context.applicationContext
                                ).allOrNull()
                            } catch (ignored: Throwable) {
                                null
                            }
                            if (jobs != null) {
                                val current = jobs
                                    .firstOrNull {
                                        it.id == job.id
                                    }
                                if (current == null ||
                                    !current.enabled
                                ) {
                                    try {
                                        // §472: seedha
                                        // cancelWorkById chalte
                                        // turn ko kaat sakta tha
                                        // (claim enabled=false
                                        // karta hai, listener
                                        // use band samajh baitha).
                                        // cancel() wala surakshit
                                        // raasta: RUNNING kabhi
                                        // nahi katega.
                                        cancel(context, job.id)
                                    } catch (
                                        ignored: Throwable
                                    ) {
                                    }
                                }
                            }
                        } catch (error: Throwable) {
                            CrashRecorder.record(
                                context,
                                "CronScheduler.enqueue", error
                            )
                            rescheduleBell(context)
                        }
                    },
                    { runnable -> runnable.run() }
                )
            } catch (ignored: Throwable) {
            }
            // Peeche wale thread par asal natija dekh kar
            // hi haan bolo: pehle enqueue fail ho jaye
            // tab bhi "lag gaya" bol diya jata tha, alarm
            // hota hi nahi tha. Main thread par intezaar
            // nahi (screen atakegi) — wahan fail par
            // upar wali bell hi khabar degi.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                try {
                    operation.result.get(5, TimeUnit.SECONDS)
                } catch (error: Throwable) {
                    CrashRecorder.record(
                        context,
                        "CronScheduler.enqueueWait", error
                    )
                    rescheduleBell(context)
                    return false
                }
            }
            return true
        } catch (error: Throwable) {
            // WorkManager na uthe toh job file me hai; agli baar
            // scheduleAll use phir laga dega — par ab fail
            // dikhega bhi, chuppi nahi.
            CrashRecorder.record(
                context, "CronScheduler.schedule", error
            )
            rescheduleBell(context)
            return false
        }
    }

    private fun rescheduleBell(context: Context) {
        try {
            com.radhe.assistant.core.NewsStore.addThrottled(
                context,
                "cron_reschedule_fail",
                "🔔",
                "Samay wale kaam phir nahi lag paye",
                "Tumhare samay wale kaam abhi nahi chal " +
                    "payenge. Jenna khol kar Jobs dekho."
            )
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Aage ke alarm band karo, chal raha turn NAHI.
     * Pehle cancelUniqueWork tha: woh RUNNING worker
     * ko bhi kaat deta tha, isliye kaam chalte-chalte
     * BAND KARO / HATAO (Jobs screen, cron_delete)
     * dabane par turn beech me mar jata tha —
     * CancellationException isStopped ke saath bahar,
     * na natija notification me, na chat history me,
     * jabki worker ki aakhri likhai band/hata haalat
     * ke liye bani hi isliye hai (band band rahe,
     * hata dobara zinda na ho, natija phir bhi aaye).
     * Ab sirf kataar wale (ENQUEUED/BLOCKED) alarm
     * kat-te hain; chal raha turn pura hokar natija
     * dega aur taaza haalat dekh kar aage kuch nahi
     * lagayega. Jaanch async hai (bulane wala aksar
     * UI thread hai, intezaar nahi lagega); jaanch
     * fail ho ya alarm beech me uth jaye toh bhi
     * daawa-gate band/hata kaam ko chalne nahi dega
     * — bacha alarm fire hokar wahi ruk jayega.
     *
     * Daud (race) ka jaal: ENQUEUED dikha alarm
     * cancelWorkById lagne se pehle RUNNING ho jaye
     * toh wahi call chalte turn ko kaat deti thi —
     * WorkManager me "sirf kataar wala kaato" wala
     * atomic raasta hai hi nahi. Isliye ENQUEUED
     * alarm tabhi katega jab uska samay abhi door
     * ho (60 second se zyada): utni der me woh uth
     * hi nahi sakta, cancel pakka kataar par lagega.
     * Samay paas wala alarm chhod diya jata hai —
     * fire hokar daawa-gate par rukega, natija
     * kabhi nahi khoyega. BLOCKED kabhi chala hi
     * nahi hota, use kaatna hamesha surakshit hai.
     * Jaanch do baar hoti hai (dusri taaza tasveer
     * par hi kaat), aur jaanch fail ho jaye toh
     * bacha anath alarm scheduleAll ki sweep saaf
     * kar degi.
     */
    fun cancel(context: Context, id: String) {
        try {
            val manager = WorkManager
                .getInstance(context.applicationContext)
            fun queryAndCancel(secondLook: Boolean) {
                val future = manager
                    .getWorkInfosForUniqueWork(workName(id))
                future.addListener(
                    {
                        try {
                            val infos = future.get()
                            if (!secondLook) {
                                // Pehli tasveer par kuch
                                // kaatne layak ho tabhi dusri
                                // taaza jaanch; kaat dusri par.
                                val now =
                                    System.currentTimeMillis()
                                if (infos.any { info ->
                                        shouldCancelAlarm(
                                            info.state ==
                                                WorkInfo.State
                                                    .BLOCKED,
                                            info.state ==
                                                WorkInfo.State
                                                    .ENQUEUED,
                                            info
                                                .nextScheduleTimeMillis,
                                            now
                                        )
                                    }
                                ) {
                                    queryAndCancel(true)
                                }
                            } else {
                                // Beech me wahi kaam phir
                                // chalu/ban gaya ho toh uska
                                // naya alarm purane cancel se
                                // na kate — taaza suchi hi
                                // faisla karegi. (Cancel ke
                                // saare bulane wale hata/band
                                // haalat par hi bulate hain.)
                                val current = try {
                                    CronStore(
                                        context
                                            .applicationContext
                                    ).find(id)
                                } catch (ignored: Throwable) {
                                    null
                                }
                                if (current != null &&
                                    current.enabled
                                ) {
                                    return@addListener
                                }
                                val now =
                                    System.currentTimeMillis()
                                for (info in infos) {
                                    cancelInfoSafely(
                                        manager, info, now
                                    )
                                }
                            }
                        } catch (ignored: Throwable) {
                        }
                    },
                    { runnable -> runnable.run() }
                )
            }
            queryAndCancel(false)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Alarm kaatna surakshit hai kya — saaf hisaab.
     * BLOCKED: kabhi chala nahi, hamesha haan.
     * ENQUEUED: samay 60 second se door ho tabhi
     * (beech me uth kar chalta turn ban hi nahi
     * sakta). Baaki haalat (RUNNING/khatm): kabhi
     * nahi.
     */
    internal fun shouldCancelAlarm(
        isBlocked: Boolean,
        isEnqueued: Boolean,
        nextScheduleTimeMillis: Long,
        nowMs: Long
    ): Boolean = when {
        isBlocked -> true
        isEnqueued ->
            nextScheduleTimeMillis > nowMs + CANCEL_SAFE_MS
        else -> false
    }

    private fun cancelInfoSafely(
        manager: WorkManager,
        info: WorkInfo,
        nowMs: Long
    ) {
        try {
            if (shouldCancelAlarm(
                    info.state == WorkInfo.State.BLOCKED,
                    info.state == WorkInfo.State.ENQUEUED,
                    info.nextScheduleTimeMillis,
                    nowMs
                )
            ) {
                manager.cancelWorkById(info.id)
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Anath alarm sweep: tag se saare cron alarm gino,
     * jiska kaam suchi me nahi hai ya band hai uska
     * kataar wala alarm saaf karo. Pehle registry hi
     * nahi thi — delete/toggle par cancel fail ho
     * jaye (jaanch gir jaye, samay paas ho) toh anath
     * alarm fire hone tak bacha rehta tha. Ab
     * scheduleAll (app khulna/service/maintenance)
     * aur restore-reconcile dono sweep chalate hain.
     * Chal raha turn kabhi nahi katega (wahi
     * shouldCancelAlarm niyam); taaza suchi har alarm
     * par phir padhi jati hai, taaki beech me bana/
     * chalu hua kaam purani tasveer se na kate.
     * Bina pehchan-tag wale purane alarm (is sudhaar
     * se pehle ke) pehchanne mumkin nahi — woh fire
     * hokar daawa-gate par rukenge ya worker ke
     * agle alarm par tag lag jayega; imaandar seema.
     * Suchi kharab ho toh sweep nahi (ajnabi ko hata
     * hua mat maano).
     */
    fun sweepOrphans(context: Context) {
        try {
            val appContext = context.applicationContext
            val manager = WorkManager.getInstance(appContext)
            val future = manager.getWorkInfosByTag(TAG)
            future.addListener(
                {
                    try {
                        val store = CronStore(appContext)
                        if (store.allOrNull() == null) {
                            return@addListener
                        }
                        val now = System.currentTimeMillis()
                        for (info in future.get()) {
                            // Khatm/chalta alarm sweep ke
                            // kaam ka nahi — suchi padhne
                            // ki mehnat bhi bachegi.
                            if (info.state !=
                                WorkInfo.State.ENQUEUED &&
                                info.state !=
                                WorkInfo.State.BLOCKED
                            ) {
                                continue
                            }
                            val jobId = info.tags
                                .firstOrNull { tag ->
                                    tag.startsWith(JOB_TAG_PREFIX)
                                }
                                ?.removePrefix(JOB_TAG_PREFIX)
                                ?: continue
                            val current = store.find(jobId)
                            if (current != null &&
                                current.enabled
                            ) {
                                // Seema (MAX_JOBS) se bahar
                                // wala chalu kaam bhi nahi
                                // chalega: pehle sweep use
                                // chalu dekh kar chhod deta
                                // tha aur cancel() bhi
                                // chalu par ruk jata tha —
                                // restore/crafted suchi ke
                                // 51ve+ kaam ka bacha alarm
                                // fire hokar chal padta tha.
                                // Taaza suchi par rank
                                // jaancho (scheduleAll wala
                                // hi kram: suchi ke pehle
                                // MAX_JOBS chalu). Samay
                                // paas wala alarm yaha nahi
                                // katega (shouldCancelAlarm)
                                // — woh fire hokar worker ke
                                // rank-gate par rukega.
                                val allowed = store
                                    .allOrNull()
                                    ?.filter { it.enabled }
                                    ?.take(MAX_JOBS)
                                    ?.any { it.id == jobId }
                                if (allowed != false) {
                                    continue
                                }
                            }
                            cancelInfoSafely(manager, info, now)
                        }
                    } catch (ignored: Throwable) {
                    }
                },
                { runnable -> runnable.run() }
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Is id ke kaam ki haalatein alag-alag —
     *  schedule() ko RUNNING aur sirf kataar wala
     *  (ENQUEUED/BLOCKED) alag pehchanna hai: APPEND
     *  sirf RUNNING par, kataar wale par REPLACE
     *  (warna paas wala alarm door wale ke peeche
     *  atka rehta tha). Jaanch fail ho toh null —
     *  bulane wala fail-safe APPEND lega. Seema-band
     *  intezaar, bulane wala thread atka nahi
     *  rahega. */
    private fun workStates(
        context: Context,
        id: String
    ): Set<WorkInfo.State>? {
        // §447: main thread par 500ms intezaar nahi —
        // screen atakti thi (Jobs toggle). Null =
        // jaanch nahi hui, bulane wala fail-safe
        // APPEND lega (chalta turn kabhi nahi katega);
        // Jobs toggle ab peeche ke thread se bulata
        // hai, waha asal jaanch waisi hi hoti hai.
        if (Looper.myLooper() ==
            Looper.getMainLooper()
        ) {
            return null
        }
        return try {
        WorkManager.getInstance(context.applicationContext)
            .getWorkInfosForUniqueWork(workName(id))
            .get(500L, TimeUnit.MILLISECONDS)
            .map { info -> info.state }
            .toSet()
        } catch (ignored: Throwable) {
            null
        }
    }

    /** Is id ka worker abhi chal raha hai ya kataar me
     *  atka hai? Null = jaanch hi fail hui. Seema-band
     *  intezaar — restore wala thread atka nahi rahega. */
    private fun workActive(
        context: Context,
        id: String
    ): Boolean? = try {
        WorkManager.getInstance(context.applicationContext)
            .getWorkInfosForUniqueWork(workName(id))
            .get(500L, TimeUnit.MILLISECONDS)
            .any { info ->
                info.state == WorkInfo.State.RUNNING ||
                    info.state == WorkInfo.State.BLOCKED
            }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Restore ke baad alarm asal suchi se milao. Pehle
     * restore alarm chhuta hi nahi tha aur scheduleAll
     * KEEP policy par hai — isliye same-id kaam ka purana
     * alarm (purana samay) bana rehta tha aur restored
     * samay us purane alarm ke bajne tak, saal bhar bhi,
     * lagu nahi hota tha; hata/band hue kaam ka alarm
     * bhi bacha rehta tha. Ab chalu kaam par REPLACE
     * (taaza samay), hata/band par cancel. Chal raha
     * worker kata nahi jayega: chalu kaam par
     * APPEND_OR_REPLACE (uska aakhri likhai taaza haalat
     * se phir schedule karegi), hata/band par kuch nahi
     * (daawa-gate chain wahi band kar dega). Har id ki
     * haalat taaza padhi jati hai, taaki swap ke baad ka
     * toggle/delete purani snapshot se na kuchle.
     * True = saare chalu alarm lag gaye.
     */
    fun reconcileAfterRestore(
        context: Context,
        previousIds: List<String>,
        restoredIds: List<String>,
        restoredCorrupt: Boolean
    ): Boolean {
        try {
            var queryBroken = false
            fun active(id: String): Boolean {
                if (queryBroken) return false
                val result = workActive(context, id)
                if (result == null) {
                    // Jaanch ek baar fail ho toh baaki id
                    // par intezaar mat karo — purana
                    // bartav (REPLACE/cancel) hi chalega.
                    queryBroken = true
                    return false
                }
                return result
            }
            if (restoredCorrupt) {
                // Restored suchi padhi hi nahi ja sakti:
                // purane alarm band karo (warna woh fire
                // hokar kharab file kinare rakh dete),
                // khabar scheduleAll ki bell degi.
                for (id in previousIds) {
                    if (!active(id)) cancel(context, id)
                }
                scheduleAll(context)
                return false
            }
            val store = CronStore(context)
            var allOk = true
            // MAX_JOBS seema restore raaste par bhi:
            // pehle reconcile har enabled kaam schedule
            // kar deta tha — restore file ke 200 kaam
            // scheduleAll ki 50-seema bypass karke chal
            // padte the. scheduleAll wala hi kram:
            // suchi ke pehle MAX_JOBS enabled hi lagenge,
            // baaki ke alarm kat jayenge.
            val allowedIds = store.allOrNull()
                ?.filter { it.enabled }
                ?.take(MAX_JOBS)
                ?.map { it.id }
                ?.toSet()
            for (id in (previousIds + restoredIds).distinct()) {
                val current = store.find(id)
                if (current != null && current.enabled &&
                    allowedIds != null && id !in allowedIds
                ) {
                    if (!active(id)) cancel(context, id)
                } else if (current != null && current.enabled) {
                    val policy = if (active(id)) {
                        ExistingWorkPolicy.APPEND_OR_REPLACE
                    } else {
                        ExistingWorkPolicy.REPLACE
                    }
                    if (!schedule(context, current, policy)) {
                        allOk = false
                    }
                } else if (!active(id)) {
                    cancel(context, id)
                }
            }
            // Jaane hue id ke bahar ke anath alarm bhi
            // saaf (delete par cancel fail hua ho toh).
            sweepOrphans(context)
            return allOk
        } catch (error: Throwable) {
            CrashRecorder.record(
                context, "CronScheduler.reconcileAfterRestore",
                error
            )
            return false
        }
    }

    data class RescheduleResult(
        val enabled: Int,
        val ok: Int,
        val storeCorrupt: Boolean
    )

    /**
     * App/service uthne par saare chalu job phir se
     * lagao. Natija wapas milta hai — pehle har fail
     * chuppi me tha: kharab suchi par saare kaam mare
     * aur khabar kahin nahi, MaintenanceWorker ka
     * retry bhi mara hua tha (throw kabhi hota hi
     * nahi tha). Bell: suchi kharab ho toh turant,
     * chalu kaam ek bhi na lage aur dusri koshish par
     * bhi wahi ho toh — pal-bhar ki fail par nahi.
     */
    fun scheduleAll(context: Context): RescheduleResult {
        try {
            val store = CronStore(context)
            val jobs = store.allOrNull()
            if (jobs == null) {
                CrashRecorder.record(
                    context, "CronScheduler.scheduleAll",
                    RuntimeException("jobs.json kharab hai")
                )
                try {
                    com.radhe.assistant.core.NewsStore
                        .addThrottled(
                            context,
                            "cron_store_corrupt",
                            "🔔",
                            "Samay wale kaam ki suchi kharab hai",
                            "Tumhare samay wale kaam abhi " +
                                "nahi chal payenge. Jenna " +
                                "khol kar Jobs dekho."
                        )
                } catch (ignored: Throwable) {
                }
                return RescheduleResult(0, 0, true)
            }
            var enabled = 0
            var ok = 0
            // Daawa hua par natija nahi aur samay beet
            // gaya = baari beech me mari. Ek baar khabar
            // do, nishan saaf karo, dobara mat chalao.
            // Taaza daawa (worker abhi chal raha ho
            // sakta hai, 12 minute seema) chhua nahi.
            val claimNowMs = System.currentTimeMillis()
            for (job in jobs) {
                // Bhavishya wala claimAt (ghadi peeche,
                // restore me bada maan) bhi stale hai:
                // pehle ghataav negative reh kar nishan
                // kabhi saaf nahi hota tha aur band
                // ek-baar wala kaam bina khabar mara
                // rehta tha.
                if (job.claimAt > 0L &&
                    (claimNowMs - job.claimAt >
                        12L * 60_000L ||
                        job.claimAt - claimNowMs >
                        12L * 60_000L)
                ) {
                    // Bell sirf tab jab saaf isi call
                    // ne kiya ho: pehle claimAt==0 dekh
                    // kar bell bajti thi, jabki beech
                    // me koi aur daawa pura/saaf kar
                    // chuka ho sakta tha (jhoothi bell).
                    var actuallyCleared = false
                    val cleared = store.updateIfPresent(
                        job.id, preserveNextGrid = true
                    ) { current ->
                        if (current.claimAt == job.claimAt) {
                            actuallyCleared = true
                            current.copy(
                                claimedFor = 0L,
                                claimAt = 0L,
                                // Daawa beech me mara:
                                // nextRunAt pehle hi grid
                                // bindu hai, alag grid
                                // nishan bacha toh agla
                                // daawa use kataar-retry
                                // samajh leta.
                                nextGridRunAt = 0L,
                                lastResult =
                                    "Pichhli baari beech me " +
                                    "ruk gayi — pura hua ya " +
                                    "nahi, pakka nahi."
                            )
                        } else {
                            current
                        }
                    }
                    if (actuallyCleared &&
                        cleared != null &&
                        cleared.claimAt == 0L
                    ) {
                        try {
                            com.radhe.assistant.core
                                .NewsStore.add(
                                    context, "⏰",
                                    SecretGuard.scrub(
                                        job.title
                                    ),
                                    "Samay wala kaam beech " +
                                        "me ruk gaya tha — " +
                                        "pura hua ya nahi, " +
                                        "pakka nahi. Dobara " +
                                        "nahi chalaya, taaki " +
                                        "asar dohra na ho.",
                                    "main"
                                )
                        } catch (ignored: Throwable) {
                        }
                    }
                }
            }
            // Load 200 tak leta hai (data bachane ko),
            // par schedule MAX_JOBS se zyada kabhi nahi:
            // crafted/restore file ke 200 enabled kaam
            // 200 background turn + notification chala
            // sakte the, bina kabhi anumati dabbe se
            // guzre. Bache hue suchi me dikhenge, chalenge
            // nahi; pehle 50 hatane/band karne par hi
            // aage wale jagah payenge.
            var scheduledCount = 0
            for (job in jobs) {
                if (!job.enabled) continue
                if (scheduledCount >= MAX_JOBS) {
                    // Seema se bahar: bacha alarm kataar
                    // se saaf ho (sweepOrphans neeche wahi
                    // rank-jaanch se kaatega; samay-paas
                    // wala worker rank-gate par rukega).
                    continue
                }
                // Samay nikal gaya ho (phone band tha) toh jald
                // chalao (schedule() overdue par 1 second deta
                // hai), par asal nextRunAt file me MAT badlo:
                // pehle yaha now+30s likh jata tha, isliye
                // dohrane wale kaam ki ghadi har restart par
                // khisak jati thi. KEEP policy pehle se lagi
                // koshish ko bhi nahi dhakelti. Snapshot purana
                // ho sakta hai — taaza haalat padho, taaki beech
                // me band/hata kaam wapas na aaye.
                val effective = store.find(job.id)
                if (effective == null || !effective.enabled) continue
                scheduledCount++
                enabled++
                // KEEP: REPLACE chalte hue worker ko bhi cancel
                // kar deta tha — service dobara uthne par beech-
                // turn wala kaam mar kar 30s baad poora dobara
                // chalta tha, tool ke asar do baar. Naya banana/
                // toggle/worker-antar REPLACE hi rahega.
                if (schedule(
                        context, effective,
                        ExistingWorkPolicy.KEEP
                    )
                ) {
                    ok++
                }
            }
            // Lagatar-poori-fail ki ginti prefs me, taaki
            // restart ke paar bache; safalta par saaf.
            try {
                val prefs = context.applicationContext
                    .getSharedPreferences(
                        "cron_health", Context.MODE_PRIVATE
                    )
                if (enabled > 0 && ok == 0) {
                    val streak = prefs.getInt("fail_streak", 0) + 1
                    prefs.edit()
                        .putInt("fail_streak", streak).apply()
                    if (streak >= 2) rescheduleBell(context)
                } else if (prefs.getInt("fail_streak", 0) != 0) {
                    prefs.edit().putInt("fail_streak", 0).apply()
                }
            } catch (ignored: Throwable) {
            }
            // Hata/band kaam ke bache anath alarm bhi
            // yahi saaf hon (tag registry se) — chalta
            // turn sweep kabhi nahi kaategi.
            sweepOrphans(context)
            return RescheduleResult(enabled, ok, false)
        } catch (error: Throwable) {
            CrashRecorder.record(
                context, "CronScheduler.scheduleAll", error
            )
            return RescheduleResult(0, 0, false)
        }
    }

    private fun workName(id: String) = "cron-$id"

    private fun jobTag(id: String) = JOB_TAG_PREFIX + id

    private const val TAG = "assistant-cron"
    private const val JOB_TAG_PREFIX = "cron-job-"

    // ENQUEUED alarm itni der se pehle uth hi nahi
    // sakta — cancel pakka kataar par lagega, chalte
    // turn par kabhi nahi (§308).
    private const val CANCEL_SAFE_MS = 60_000L
    const val MIN_INTERVAL_MINUTES = 15L
    const val MAX_JOBS = 50
    private const val MAX_MINUTES = 525_600L
    private const val MAX_TITLE_CHARS = 120
    private const val MAX_PROMPT_CHARS = 4_000
}

/** Samay aane par agent turn chalane wala worker. */
class CronWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.success()
        val store = CronStore(applicationContext)
        // Pehle daawa (claim), phir kaam: chalne se pehle hi
        // agla samay aage badha do (dohrane wala) ya band kar
        // do (ek-baar wala), ek hi taale me. Pehle daawa nahi
        // tha — kaam 10 minute tak chalta tha aur nextRunAt
        // purana rehta tha, isliye process marne par
        // WorkManager ki dobara koshish, ya service uthne par
        // scheduleAll, wahi kaam dusri baar chala sakta tha
        // (tool ke asar do baar). Ab dusri koshish ko kaam
        // ya toh band milega ya samay aage ka — woh ruk
        // jayegi. Keemat imaandar hai: beech me process mare
        // toh woh baari chhoot sakti hai, dohari nahi chalegi.
        val claimNow = System.currentTimeMillis()
        var scheduledFor = 0L
        // Rank-gate: seema (MAX_JOBS) se bahar wala
        // chalu kaam kabhi nahi chalega, bacha alarm
        // fire ho tab bhi. Jaanch + daawa ek hi
        // store-taale me, warna beech me suchi badal
        // kar rank badal sakta tha. Suchi kharab ho
        // (null) toh purana raasta hi chalega — daawa
        // kharab file kinare rakh kar rukega.
        var beyondCap = false
        val job = store.locked {
            val all = store.allOrNull()
            if (all != null) {
                val current = all.firstOrNull {
                    it.id == jobId
                }
                if (current != null && current.enabled &&
                    all.filter { it.enabled }
                        .take(CronScheduler.MAX_JOBS)
                        .none { it.id == jobId }
                ) {
                    beyondCap = true
                }
            }
            if (beyondCap) {
                null
            } else {
                store.updateIfPresent(
                    jobId, preserveNextGrid = true
                ) { current ->
            scheduledFor = current.nextRunAt
            when {
                !current.enabled -> null
                // Taaza daawa pehle se hai: dusri
                // koshish/worker wahi baari dohra nahi
                // chalayega. Pehle agla grid bindu grace
                // (60s) ke andar ho toh dusra worker use
                // "samay aa gaya" maan kar daawa karke
                // wahi kaam phir chala deta tha, chahe
                // pehla daawa abhi-abhi hua ho. Daawa
                // purana (grace se bahar) ho toh asal
                // retry/chhooti baari waisi hi chalegi.
                current.claimAt > 0L &&
                    claimNow - current.claimAt in
                    0..CLAIM_GRACE_MS -> null
                // Samay abhi aaya nahi (ya pehli koshish daawa
                // kar chuki hai) — yeh koshish nahi chalegi.
                // 1 minute ki chhoot: WorkManager ghadi ke
                // hisaab se zara pehle bhi utha sakta hai.
                current.nextRunAt > claimNow + CLAIM_GRACE_MS -> null
                current.intervalMinutes > 0L -> {
                    // Agla samay asal ghadi (grid) se: pehle
                    // claimNow+interval tha, isliye har baari
                    // period = interval + turn ka samay ho
                    // jata tha aur roz wala kaam roz khisakta
                    // tha. Chhooti baariyan skip, burst nahi.
                    val step = current.intervalMinutes * 60_000L
                    // Kataar-retry wala daawa: nextRunAt
                    // retry samay hai, asal ghadi
                    // nextGridRunAt me bachi hai — agla
                    // bindu wahi se, retry samay se nahi,
                    // warna ghadi hamesha ke liye khisak
                    // jati thi. Grid abhi aage ho toh
                    // wahi; beet gaya ho (retry ghadi ke
                    // paar khinch gaya) toh grid par hi
                    // agla — nextGridAfter scheduled+step
                    // se shuru karta hai, isliye yaha
                    // grid-step dekar wahi natija.
                    // Shartein purane/bache grid se
                    // bachati hain: daawa-nishan pada ho
                    // (claimAt > 0) toh yeh kataar-retry
                    // hai hi nahi, aur grid ek chakkar
                    // se zyada aage ho toh woh is baari
                    // ka bindu ho hi nahi sakta (restore/
                    // purana nishan) — dono par aam
                    // daawa wala hisaab hi chalega.
                    val grid = current.nextGridRunAt
                    val advanced = if (
                        grid > 0L &&
                        current.claimAt == 0L &&
                        grid <= claimNow + step +
                        CLAIM_GRACE_MS
                    ) {
                        if (grid > claimNow) {
                            grid
                        } else {
                            nextGridAfter(
                                grid - step, step, claimNow
                            )
                        }
                    } else {
                        nextGridAfter(
                            current.nextRunAt, step, claimNow
                        )
                    }
                    current.copy(
                        nextRunAt = advanced,
                        // Agla bindu alag se bhi likho:
                        // kataar-timeout nextRunAt ko
                        // retry samay par le jayega,
                        // ghadi yaha bachi rahegi. Turn
                        // phir kataar me atke toh agla
                        // retry daawa bhi yahi se
                        // hisaab karega; asal natije
                        // par yeh saaf ho jata hai.
                        nextGridRunAt = advanced,
                        claimedFor = current.nextRunAt,
                        claimAt = claimNow
                    )
                }
                else -> current.copy(
                    enabled = false,
                    claimedFor = current.nextRunAt,
                    claimAt = claimNow,
                    nextGridRunAt = 0L
                )
                }
            }
            }
        }
        if (beyondCap) {
            // Seema se bahar wala kaam: na chalega, na
            // agla alarm lagega. Pehle MAX_JOBS chalu
            // kaam hatne/band hone par scheduleAll use
            // jagah dega.
            return Result.success()
        }
        if (job == null) {
            // Band/hata hua kaam: kuch nahi. Samay aage ka
            // hai toh us samay ke liye alarm pakka kar do
            // (APPEND: chalti koshish ke baad lagega, use
            // kaatega nahi) — warna daawa karne wali koshish
            // mar gayi ho toh dohrane wala kaam ruk jata.
            val current = store.find(jobId)
            if (current != null && current.enabled &&
                current.nextRunAt > claimNow + CLAIM_GRACE_MS
            ) {
                CronScheduler.schedule(
                    applicationContext, current,
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                )
            } else if (current != null && current.enabled) {
                // Chalu kaam, samay aa chuka, phir bhi daawa
                // null: transform is haalat me null deta hi
                // nahi, matlab daave ki likhai fail hui
                // (jagah bhari aadi). Pehle yaha success
                // laut jata tha — alarm kharch, baari chup-
                // chaap gayab, na natija na khabar. Seema-
                // band dobara koshish: likhai theek hote hi
                // wahi baari chalegi; pakki gadbad par
                // scheduleAll (maintenance/service) overdue
                // kaam phir laga dega.
                if (runAttemptCount < 3) {
                    return Result.retry()
                }
                // Koshishen khatm: baari gayi, par khabar
                // zaroor jayegi — pehle yaha chup-chaap
                // success laut jata tha, na natija na
                // bell, user ko pata hi nahi chalta tha
                // ki kaam chala hi nahi.
                notifyResult(
                    current.id, current.title,
                    "Kaam is baar nahi chal paya — likhai " +
                        "fail hui. Agle chakkar me phir " +
                        "koshish hogi."
                )
            }
            return Result.success()
        }

        // Din-bhar ka budget (§411): dohrane wale
        // kaamon par kul seema. Pehle koi seema
        // thi hi nahi — 50 kaam x 15 minute matlab
        // din bhar back-to-back turn, provider
        // quota bina dekhe khatam. Seema 192/din
        // (do poore 15-minute kaam ke barabar);
        // paar ho toh yeh baari skip, agla grid
        // bindu daave se pehle hi lag chuka hai,
        // khabar din me ek hi baar. Ek-baar wala
        // kaam bahar hai: woh har baar alag
        // anumati se banta hai aur skip hone par
        // hamesha ke liye kho jata.
        if (job.intervalMinutes > 0L) {
            val budget = cronBudgetConsume(
                applicationContext, claimNow
            )
            if (budget == BudgetResult.EXCEEDED ||
                budget == BudgetResult.EXCEEDED_NOTIFIED
            ) {
                val skipText = "Aaj ke samay-wale " +
                    "kaamon ki seema ($MAX_RUNS_PER_DAY) " +
                    "poori ho gayi, isliye yeh baari " +
                    "chhod di gayi. Kal phir chalega."
                try {
                    val updated = store.updateIfPresent(
                        jobId, preserveNextGrid = true
                    ) { current ->
                        if (current.claimAt == job.claimAt) {
                            current.copy(
                                lastRunAt = claimNow,
                                lastResult = skipText,
                                claimedFor = 0L,
                                claimAt = 0L,
                                queueRetries = 0,
                                // Baari khatm (skip):
                                // nextRunAt grid bindu
                                // hi hai, alag nishan
                                // saaf.
                                nextGridRunAt = 0L
                            )
                        } else {
                            current
                        }
                    }
                    if (updated != null && updated.enabled) {
                        CronScheduler.schedule(
                            applicationContext, updated,
                            replaceRunning = true
                        )
                    }
                } catch (ignored: Throwable) {
                }
                if (budget ==
                    BudgetResult.EXCEEDED_NOTIFIED
                ) {
                    notifyResult(
                        job.id, job.title, skipText
                    )
                }
                return Result.success()
            }
        }

        var resultText: String
        var agentSavedAnswer = false
        // Turn shuru hua ya kataar me hi timeout:
        // signalKnown sirf AssistantAgent raaste
        // par sach hai — dusre agent par shuru
        // hone ka saboot nahi, dobara chalana
        // dohra asar kar sakta hai, isliye waha
        // purana fallback hi chalega.
        var turnStarted = false
        var signalKnown = false
        var queueTimeout = false
        try {
            val app = AssistantApp.from(applicationContext)
            // Der ki khabar (§346): phone band/doze ke
            // baad kaam der se chale toh agent ko sach
            // pata ho — purana kaam taaza samajh kar
            // jawab na de. 30 minute se zyada deri ya
            // chhooti baariyan hon tabhi note judta hai.
            val lateMs = claimNow - scheduledFor
            val missed = if (job.intervalMinutes > 0L &&
                scheduledFor > 0L
            ) {
                (lateMs / (job.intervalMinutes * 60_000L))
                    .coerceAtLeast(0L)
            } else {
                0L
            }
            val lateNote = if (scheduledFor > 0L &&
                lateMs > 30L * 60_000L
            ) {
                "(Note: yeh kaam apne samay se " +
                    "${lateMs / 60_000L} minute der se " +
                    "chal raha hai" +
                    (if (missed > 0L) {
                        ", beech ki $missed baari chhoot " +
                            "gayi"
                    } else {
                        ""
                    }) +
                    " — natije me yeh sach saaf bolo.)\n"
            } else {
                ""
            }
            val answer = withTimeoutOrNull(TURN_TIMEOUT_MS) {
                // Jawab ke saath bulbula-save ka sach bhi:
                // key na ho toh hint save hota hi nahi
                // tha, phir bhi "save ho gaya" maan kar
                // natija chat me kabhi aata hi nahi tha.
                val prompt =
                    "[Samay wala kaam: ${job.title}] ${job.prompt}\n" +
                        lateNote +
                        "(Yeh kaam peeche chal raha hai; anumati wala " +
                        "khatarnak tool nahi chalega. Natija saaf, " +
                        "chhota rakho.)"
                val label = "⏰ Samay wala kaam: " + job.title
                val assistant = app.agent as? AssistantAgent
                if (assistant != null) {
                    signalKnown = true
                    assistant.replyWithSaveState(
                        prompt,
                        origin = com.radhe.assistant.agent.TurnOrigin.CRON,
                        storedLabel = label,
                        onTurnStarted = { turnStarted = true }
                    ) { }
                } else {
                    (app.agent.reply(
                        prompt,
                        origin = com.radhe.assistant.agent.TurnOrigin.CRON,
                        storedLabel = label
                    ) { }) to false
                }
            }
            agentSavedAnswer = answer?.second == true
            // Timeout kataar me hua, turn shuru hi
            // nahi hua: baari khoi nahi hai, neeche
            // stagger ke saath dobara lagegi.
            queueTimeout = answer == null &&
                signalKnown && !turnStarted
            resultText = answer?.first ?: "Kaam samay par pura nahi hua (8 minute seema)."
        } catch (error: CancellationException) {
            // Worker khud roka gaya ho (system) toh wahi
            // aage jaye. Par chat turn ne peeche wala kaam
            // roka ho toh kaam chup-chaap gayab nahi hoga:
            // natija likha jayega, khabar bhi jayegi, aur
            // dohrane wala kaam agle samay par phir lagega.
            if (isStopped) {
                // System ne worker roka: daawa agla samay
                // aage badha chuka hai par us samay ka
                // alarm kahin laga nahi — chain agle
                // scheduleAll (12 ghante tak) mari rehti
                // thi. Band/hata kaam par kuch nahi
                // lagega (taaza haalat hi jaanch hai).
                try {
                    val current = store.find(jobId)
                    if (current != null && current.enabled &&
                        current.intervalMinutes > 0L
                    ) {
                        CronScheduler.schedule(
                            applicationContext, current,
                            ExistingWorkPolicy.APPEND_OR_REPLACE
                        )
                    }
                } catch (ignored: Throwable) {
                }
                throw error
            }
            resultText = "Kaam beech me ruk gaya kyunki " +
                "tum chat me aa gaye the — pura nahi hua."
        } catch (error: Throwable) {
            CrashRecorder.record(applicationContext, "CronWorker", error)
            // Raw technical galti notification me nahi —
            // wajah-wali saaf line (chat wala hi jaal).
            resultText = "Kaam fail hua — " +
                com.radhe.assistant.agent.JennaPersona
                    .errorLine(error.message)
        }

        // Kataar-timeout par budget wapas: turn
        // shuru hi nahi hua, par ginati daawe par
        // kat chuki thi — har retry phir kaat ti
        // thi, ek asal baari kai baar gin ti thi
        // aur bina chale bhi din ki seema khatam
        // ho jati thi. Skip ka faisla waisa hi
        // daawe par rahega; sirf kataar-timeout
        // wali katauti wapas hogi.
        if (queueTimeout && job.intervalMinutes > 0L) {
            cronBudgetRefund(applicationContext, claimNow)
        }

        // Kataar-timeout: daawa wapas rakho aur
        // stagger ke saath dobara lagao — pehle
        // kai kaam ek saath daawa karke kataar me
        // 10 minute khade rehte the, phir sab ke
        // sab "samay par pura nahi" bulbula +
        // notification ke saath baari kho dete
        // the, jabki kaam shuru hi nahi hua tha.
        // Stagger id se bandha hai taaki saare
        // kaam ek hi pal phir kataar me na ghusein;
        // ginati seema (MAX_QUEUE_RETRIES) ke baad
        // imaandar fallback bulbula + khabar hi
        // jayegi. Chala hua turn yaha aata hi
        // nahi (turnStarted), dohra asar nahi.
        if (queueTimeout &&
            job.queueRetries < MAX_QUEUE_RETRIES
        ) {
            val retryNow = System.currentTimeMillis()
            val staggerMs = (3L +
                (job.id.hashCode() and Int.MAX_VALUE) % 5L +
                job.queueRetries) * 60_000L
            var restored = false
            val updated = try {
                store.updateIfPresent(
                    jobId, preserveNextGrid = true
                ) { current ->
                    // Taaza haalat jeetegi: daawa ya
                    // agla samay badal gaya ho (user
                    // ne beech me band/chalu/badlav
                    // kiya) toh haath mat lagao.
                    // Dohrane wala band ho toh bhi
                    // nahi (daawa use band karta hi
                    // nahi); ek-baar wala daave se
                    // band hai, wahi phir chalu hoga.
                    if (current.claimAt != job.claimAt ||
                        current.nextRunAt != job.nextRunAt ||
                        (current.intervalMinutes > 0L &&
                            !current.enabled)
                    ) {
                        current
                    } else {
                        restored = true
                        current.copy(
                            enabled = true,
                            nextRunAt = retryNow + staggerMs,
                            // Asal ghadi ka agla bindu
                            // waisa hi bacha rahe: pehle
                            // yeh retry samay hi nextRunAt
                            // ban jata tha aur retry ka
                            // daawa usi se nayi ghadi bana
                            // deta tha (roz 09:00 wala
                            // 09:11+ par khisak jata tha).
                            // Ek-baar wale par yeh 0 hi hai.
                            nextGridRunAt =
                                current.nextGridRunAt,
                            claimedFor = 0L,
                            claimAt = 0L,
                            queueRetries =
                                current.queueRetries + 1,
                            lastResult = "Kataar me " +
                                "intezaar lamba ho gaya, " +
                                "kaam shuru nahi hua tha — " +
                                "thodi der me dobara lagega."
                        )
                    }
                }
            } catch (ignored: Throwable) {
                null
            }
            if (restored && updated != null) {
                // Bulbula/notification nahi: baari
                // abhi bachi hai, khabar tabhi jab
                // asal natija aaye ya seema khatam ho.
                CronScheduler.schedule(
                    applicationContext, updated,
                    replaceRunning = true
                )
                return Result.success()
            }
            // Daawa wapas nahi rakha gaya (likhai
            // fail / haalat badli): neeche imaandar
            // fallback hi jayega.
        }

        // Timeout/rukna/fail par natija chat me bhi
        // bulbula bane — pehle sirf bell/notification
        // tha aur history me akela note reh jata tha.
        // Aadha jawab save hua ho toh yeh fail-line uske
        // baad alag bulbule me imaandari se judti hai.
        if (!agentSavedAnswer) {
            val fallbackSaved = try {
                val app = AssistantApp.from(applicationContext)
                // Session save ke samay taaza pakdo: agent
                // apna session turn shuru hone par (kataar
                // ke baad) pakadta hai, isliye kataar ke
                // dauraan baatcheet badle toh pehle pakda
                // session note ko ek chat me aur fallback
                // natije ko dusri me bhej deta tha. Taaza
                // pakad note wali hi baatcheet deti hai.
                app.sessions.saveMessage(
                    app.sessions.currentSessionId(),
                    "assistant", resultText
                )
            } catch (ignored: Throwable) {
                false
            }
            if (!fallbackSaved) {
                // Bulbula chat me gaya hi nahi — natija
                // aur khabar dono me imaandar line, taaki
                // "chat me milega" wala jhooth na bane.
                resultText += "\n(Chat me yeh bulbula save " +
                    "nahi ho paya — natija yahi hai.)"
            }
        }
        val now = System.currentTimeMillis()
        try {
            // Kaam chalte-chalte (10 minute tak) user use hata
            // ya band kar sakta hai, ya badal sakta hai. Purani
            // copy wapas likhne se hata hua kaam zinda ho jata
            // tha aur band kiya hua phir chalu. Taaza haalat
            // hi jeetegi: hata ho toh kuch nahi likha jayega,
            // band ho toh band hi rahega, badlav bachega —
            // sirf aakhri natija aur agla samay judta hai.
            // Padhna+likhna ek hi taale me: beech me hata/
            // band kiya gaya kaam purani copy se wapas
            // zinda ya chalu nahi hoga.
            val updated = store.updateIfPresent(
                jobId, preserveNextGrid = true
            ) { current ->
                // Daawa-pin: beech me toggle/restore se
                // nextRunAt ya claim badal gaya ho toh
                // taaza haalat jeetegi. Pehle periodic
                // re-enable wali due baari grid-advance
                // se chup-chaap skip ho jati thi aur
                // restore wale kaam ka claim kuchal jata
                // tha.
                val claimMine = current.claimAt == job.claimAt
                val clearClaimedFor =
                    if (claimMine) 0L else current.claimedFor
                val clearClaimAt =
                    if (claimMine) 0L else current.claimAt
                // Grid nishan bhi sirf apne daawe par
                // saaf hoga: beech me naya daawa ho
                // gaya ho toh uski ghadi usi ki hai.
                val clearNextGrid =
                    if (claimMine) 0L
                    else current.nextGridRunAt
                when {
                    !current.enabled -> current.copy(
                        lastRunAt = now, lastResult = resultText,
                        claimedFor = clearClaimedFor,
                        claimAt = clearClaimAt,
                        queueRetries = 0,
                        // Band kaam phir chalu ho toh
                        // naya samay nayi ghadi banega,
                        // purana grid wapas nahi aayega.
                        nextGridRunAt = clearNextGrid
                    )
                    current.intervalMinutes > 0L &&
                        (current.nextRunAt != job.nextRunAt ||
                            current.intervalMinutes !=
                            job.intervalMinutes) ->
                        current.copy(
                            lastRunAt = now,
                            lastResult = resultText,
                            claimedFor = clearClaimedFor,
                            claimAt = clearClaimAt,
                            queueRetries = 0,
                            // Taaza samay/interval jeeta:
                            // purani ghadi ka nishan uspar
                            // lagu nahi, saaf karo.
                            nextGridRunAt = clearNextGrid
                        )
                    current.intervalMinutes > 0L -> {
                        // Agla samay claim ne grid par rakha
                        // hai — yaha now+interval likhne se
                        // turn ka samay har baari jud jata tha.
                        // Sirf tab aage badhao jab grid wala
                        // samay turn ke beech hi nikal gaya ho
                        // (overdue daawa), woh bhi grid par hi,
                        // taaki turant dohra burst na chale.
                        val step =
                            current.intervalMinutes * 60_000L
                        // Hisaab asal ghadi se: kataar-
                        // retry ki seema khatm hone par
                        // bhi yahi raasta aata hai, aur
                        // waha nextRunAt retry samay se
                        // bana ho sakta hai — grid nishan
                        // ho toh wahi asal bindu hai,
                        // warna nextRunAt hi grid hai
                        // (aam daawa). Grid samay abhi
                        // aage ho toh wahi; nikal gaya
                        // ho toh grid par agla.
                        // nextGridAfter scheduled+step
                        // se shuru karta hai, isliye yaha
                        // anchor-step dekar wahi natija.
                        val anchor =
                            if (current.nextGridRunAt > 0L) {
                                current.nextGridRunAt
                            } else {
                                current.nextRunAt
                            }
                        val next = if (anchor > now) {
                            anchor
                        } else {
                            nextGridAfter(
                                anchor - step, step, now
                            )
                        }
                        current.copy(
                            lastRunAt = now,
                            lastResult = resultText,
                            nextRunAt = next,
                            claimedFor = clearClaimedFor,
                            claimAt = clearClaimAt,
                            queueRetries = 0,
                            // Baari khatm: nextRunAt ab
                            // khud grid bindu hai, alag
                            // nishan saaf.
                            nextGridRunAt = clearNextGrid
                        )
                    }
                    // Ek-baar wala: daave ne use band kiya
                    // tha, isliye aam haalat me current band
                    // hi milega aur band hi rahega. Par
                    // current CHALU mile toh matlab user ne
                    // chalte kaam ke beech use phir chalu
                    // kiya (Jobs screen "CHALU KARO", agla
                    // samay +60s) — pehle yaha bina shart
                    // enabled=false likh jata tha aur user
                    // ka phir-chalu chup-chaap kuchal jata
                    // tha, uska alarm aakar band kaam paata
                    // tha. Taaza haalat hi jeetegi: chalu
                    // hai toh chalu aur usi ka samay bachega.
                    else -> current.copy(
                        lastRunAt = now,
                        lastResult = resultText,
                        claimedFor = clearClaimedFor,
                        claimAt = clearClaimAt,
                        queueRetries = 0,
                        nextGridRunAt = clearNextGrid
                    )
                }
            }
            if (updated != null && updated.enabled) {
                // Worker khud hai, turn pura ho chuka:
                // REPLACE kataar me atka purana alarm
                // (toggle/restore wala) saaf karke taaza
                // haalat wala agla alarm pakka karega.
                CronScheduler.schedule(
                    applicationContext, updated,
                    replaceRunning = true
                )
            } else if (updated == null) {
                // Natija-likhai fail hui par kaam chalu hai:
                // agla alarm phir bhi pakka karo, warna
                // dohrane wale kaam ki chain yahi mar jati
                // thi (agle scheduleAll tak, 12 ghante tak
                // chup). Hata/band kaam par find null/band
                // milega — kuch nahi lagega.
                val current = store.find(jobId)
                if (current != null && current.enabled) {
                    CronScheduler.schedule(
                        applicationContext, current,
                        replaceRunning = true
                    )
                }
            }
        } catch (ignored: Throwable) {
        }
        notifyResult(job.id, job.title, resultText)
        return Result.success()
    }

    private fun notifyResult(jobId: String, rawTitle: String, rawText: String) {
        // Shade notification me rahasya-aakar kabhi nahi
        // (bell me NewsStore pehle se rokta tha, yeh raasta
        // khula tha). Asal natija waisa hi dikhega.
        val title = SecretGuard.scrub(rawTitle)
        val text = SecretGuard.scrub(rawText)
        // Bell page ki asal khabar — notification band/
        // gayab ho jaye toh bhi natija ghanti me milega.
        // Bell fail ho toh shade wali khabar phir bhi
        // jaye aur worker galti se fail na ho.
        try {
            com.radhe.assistant.core.NewsStore.add(
                applicationContext, "⏰", title, text, "main"
            )
        } catch (ignored: Throwable) {
        }
        try {
            val manager = applicationContext
                .getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Samay wale kaam",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            // Pehchan job se, naam se nahi: ek jaise naam wale
            // do kaamon ki notification pehle ek-dusre ko kaat
            // deti thi — pehle ka natija dikhta hi nahi tha.
            // Tag har job ka alag, id pakki seema
            // (20000-29999) me — dusri khabron ke id
            // (1001/1003/1004/1005/4711) se takraav
            // nahi, hash ka koi bhi ank waha nahi jayega.
            val notificationTag = "cron-" + jobId
            val notificationId = 20_000 +
                (("cron-" + jobId).hashCode() and
                    Int.MAX_VALUE) % 10_000
            // PendingIntent ki pehchan me extras nahi
            // ginte — har job ka alag data URI, warna
            // ek job ka tap dusre ka intent le leta tha.
            val tap = PendingIntent.getActivity(
                applicationContext, notificationId,
                Intent(applicationContext, JennaActivity::class.java)
                    .setData(
                        Uri.parse(
                            "jenna://cron/" + Uri.encode(jobId)
                        )
                    )
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            fun newBuilder(): Notification.Builder =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(applicationContext, CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(applicationContext)
                }
            // Lock-screen par natija nahi dikhega: kaam ka naam aur
            // jawab niji hai. Band screen par sirf aam khabar.
            val publicVersion = newBuilder()
                .setContentTitle("Jenna")
                .setContentText("Samay wala kaam pura hua")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
            manager.notify(
                notificationTag,
                notificationId,
                newBuilder()
                    .setContentTitle(BoundedRead.takeSafe(title, 120))
                    .setContentText(BoundedRead.takeSafe(text, 120))
                    .setStyle(Notification.BigTextStyle()
                        .bigText(BoundedRead.takeSafe(text, 1000)))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicVersion)
                    .build()
            )
        } catch (ignored: Throwable) {
            // Notification na jaye toh natija chat history me hai hi.
        }
    }

    companion object {
        /**
         * Grid par agla samay: [scheduled] ke baad wala
         * grid bindu jo [now] se aage ho. Restore file me
         * nextRunAt Long.MIN jaisa ho toh seedha ghataav/
         * guna overflow karke agla samay peeche aa jata
         * tha aur kaam turn ke baad turant dohra chal
         * padta tha — hisaab bade ank (BigInteger) se,
         * natija hamesha now se aage aur seema ke andar.
         */
        internal fun nextGridAfter(
            scheduled: Long, step: Long, now: Long
        ): Long {
            if (step <= 0L) return now + 60_000L
            val base = java.math.BigInteger.valueOf(scheduled)
            val stepBig = java.math.BigInteger.valueOf(step)
            val nowBig = java.math.BigInteger.valueOf(now)
            var next = base.add(stepBig)
            if (next <= nowBig) {
                val missed = nowBig.subtract(next)
                    .divide(stepBig).add(java.math.BigInteger.ONE)
                next = next.add(missed.multiply(stepBig))
            }
            val cap = nowBig.add(stepBig)
                .add(java.math.BigInteger.valueOf(60_000L))
            if (next > cap) next = cap
            return next.toLong()
        }

        const val KEY_JOB_ID = "job_id"
        private const val CHANNEL_ID = "assistant_cron"
        // §408: 8 minute — WorkManager ki ~10
        // minute worker seema ke andar claim/
        // setup + antim save/notify ki jagah
        // bache, warna system worker rok deta
        // tha aur natija/queue-retry kho jata tha.
        private const val TURN_TIMEOUT_MS = 8 * 60_000L
        // Kataar-timeout par dobara lagne ki seema:
        // har chakkar 10 minute kataar + stagger,
        // isse zyada matlab kataar kabhi khaali
        // hi nahi hoti — imaandar khabar jayegi.
        private const val MAX_QUEUE_RETRIES = 6
        private const val CLAIM_GRACE_MS = 60_000L
        private const val MAX_RUNS_PER_DAY = 192
        private val BUDGET_LOCK = Any()

        enum class BudgetResult {
            OK, EXCEEDED, EXCEEDED_NOTIFIED
        }

        // Ginati prefs me commit() se: process
        // mare toh bhi ginati peeche nahi jayegi.
        // Padhna+likhna ek taale me, warna do
        // worker ek hi ginati par dono nikal
        // jate. Din badle toh ginati taaza.
        // Likhai fail ho toh kaam chalega —
        // budget suraksha jaal hai, kaam rokne
        // ki wajah nahi banega.
        fun cronBudgetConsume(
            context: Context,
            now: Long
        ): BudgetResult {
            return try {
                synchronized(BUDGET_LOCK) {
                    val prefs = context.applicationContext
                        .getSharedPreferences(
                            "cron_budget",
                            Context.MODE_PRIVATE
                        )
                    val day = java.text.SimpleDateFormat(
                        "yyyy-MM-dd", java.util.Locale.US
                    ).format(java.util.Date(now))
                    // §436: ghadi/timezone peeche jaye toh
                    // din alag dikh kar budget taaza ho
                    // jata tha, aage-peeche karke cap
                    // baar-baar khul sakta tha (RateBudget
                    // §434 wala hi jaal, yaha chhoota tha).
                    // Asal din stored se peeche kabhi nahi.
                    val storedDay =
                        prefs.getString("day", "") ?: ""
                    val effDay = maxOf(day, storedDay)
                    val sameDay = storedDay == effDay &&
                        storedDay.isNotEmpty()
                    val runs = if (sameDay) {
                        prefs.getInt("runs", 0)
                    } else {
                        0
                    }
                    if (runs >= MAX_RUNS_PER_DAY) {
                        val notified = sameDay &&
                            prefs.getBoolean(
                                "notified", false
                            )
                        if (!notified) {
                            prefs.edit()
                                .putString("day", effDay)
                                .putInt("runs", runs)
                                .putBoolean("notified", true)
                                .commit()
                            BudgetResult.EXCEEDED_NOTIFIED
                        } else {
                            BudgetResult.EXCEEDED
                        }
                    } else {
                        prefs.edit()
                            .putString("day", effDay)
                            .putInt("runs", runs + 1)
                            // §438: notified sirf naye
                            // din reset — refund ke baad
                            // wahi din dusri khabar nahi.
                            .putBoolean(
                                "notified",
                                sameDay && prefs.getBoolean(
                                    "notified", false
                                )
                            )
                            .commit()
                        BudgetResult.OK
                    }
                }
            } catch (ignored: Throwable) {
                BudgetResult.OK
            }
        }

        // Kataar-timeout wali katauti wapas — sirf
        // usi din ki ginati par jis din katauti
        // hui thi (aadhi raat paar ho jaye toh
        // naye din ki ginati nahi kategi), aur
        // ginati kabhi negative nahi hogi.
        // notified jhanda waisa hi: din me ek
        // khabar wala niyam nahi badlega.
        fun cronBudgetRefund(context: Context, now: Long) {
            try {
                synchronized(BUDGET_LOCK) {
                    val prefs = context.applicationContext
                        .getSharedPreferences(
                            "cron_budget",
                            Context.MODE_PRIVATE
                        )
                    val day = java.text.SimpleDateFormat(
                        "yyyy-MM-dd", java.util.Locale.US
                    ).format(java.util.Date(now))
                    // §438: sirf wahi din ho tabhi
                    // wapas. Pehle storedDay >= day tha —
                    // kataar-timeout aadhi raat paar
                    // kare aur naye din ki ginati shuru
                    // ho chuki ho toh refund naye din
                    // ki ginati kaat deta tha (cap ek
                    // zyada khul jata). Ghadi-peeche
                    // haal me refund chhootega — surakshit
                    // paksh, ginati zyada hi rahegi.
                    val storedDay =
                        prefs.getString("day", "") ?: ""
                    if (storedDay.isNotEmpty() &&
                        storedDay == day
                    ) {
                        val runs = prefs.getInt("runs", 0)
                        if (runs > 0) {
                            prefs.edit()
                                .putInt("runs", runs - 1)
                                .commit()
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}
