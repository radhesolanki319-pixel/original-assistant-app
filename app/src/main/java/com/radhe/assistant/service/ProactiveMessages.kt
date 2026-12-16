package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.ui.JennaActivity
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Jenna khud pehle message kare (user order 2026-12-14:
 * "Jenna khud pehle message kare, jaise asal ladki karti
 * hai"). Subah namaste, der tak baat na ho toh yaad,
 * raat ko sone se pehle baat.
 *
 * Seema pakki hai, pareshan karna nahi hai:
 * - Din me zyada se zyada 3 message, har tarah ka ek hi
 *   baar (subah / yaad / raat), do message ke beech kam
 *   se kam 3 ghante.
 * - Raat 21:30 se subah 06:30 tak bilkul chup. Raat wala
 *   message 20:30-21:30 ke beech hi jata hai.
 * - Abhi-abhi baat hui ho toh pehle message nahi jata.
 * - Settings me "Jenna messages first" band karte hi sab
 *   band; stored chunav kabhi reset nahi hota.
 *
 * Boli har baar ek jaisi nahi: din aur mood ke hisaab se
 * alag line chunti hai. Message chat me bhi judta hai
 * (purani baatcheet me dikhega) aur notification bhi
 * aata hai, dabane par Jenna khulti hai. Model/net par
 * nirbhar nahi — net band ho toh bhi subah wali baat
 * rukti nahi.
 */
object ProactiveMessages {

    // Ek samay par ek hi jaanch: do worker saath uthen
    // toh dohra pehle-message nahi jayega.
    private val sendMutex = Mutex()

    // Yaad wala (in-memory) dohra-rok nishan:
    // markProactiveSent commit ka natija (true/false)
    // deta hai, par dono bulane wale use nigal rahe the.
    // Commit fail ho (jagah bhari aadi) toh prefs me
    // nishan lagta hi nahi tha aur wahi tarah ka message
    // agle ghante phir ja sakta tha — din bhar dohra.
    // Yeh nishan process zinda rehte dohra rokega;
    // prefs wala nishan restart ke paar ka hai, dono
    // mil kar padhe jate hain. Sirf sendMutex ke andar
    // badalta hai (markMorningBriefSent bhi wahi taala
    // lekar bulaya jata hai).
    @Volatile
    private var memDay: Int = 0

    @Volatile
    private var memKinds: Set<String> = emptySet()

    @Volatile
    private var memLastAt: Long = 0L

    private fun rememberSent(day: Int, kind: String, at: Long) {
        memKinds = if (memDay == day) memKinds + kind
        else setOf(kind)
        memDay = day
        if (at > memLastAt) memLastAt = at
    }

    private const val CHANNEL_ID = "jenna_messages"
    private const val NOTIFICATION_ID = 1003
    private const val MAX_PER_DAY = 3
    private const val MIN_GAP_MS = 3 * 60 * 60_000L
    private const val YAAD_AFTER_MS = 5 * 60 * 60_000L

    // Abhi baat chal rahi ho toh pehle-message beech me
    // nahi ghusega — khaaskar raat wala, jo pehle chat
    // chalte hue bhi notification bhej sakta tha.
    private const val RECENT_CHAT_MS = 45 * 60_000L

    /**
     * Peeche ghante-ghante jaanch wala kaam pakka karo.
     * Unique naam + KEEP: baar-baar bulane (boot, service,
     * Settings) par dohra kaam kabhi nahi banta. Toggle
     * band ho toh purana kaam bhi hata do — band chunav ka
     * matlab hai ghante-ghante jaanch bhi band, sirf
     * message rokna kaafi nahi. Stored chunav padha hi
     * jata hai, kabhi badla/reset nahi hota.
     */
    fun schedule(context: Context) {
        try {
            val ctx = context.applicationContext
            val enabled = try {
                AssistantApp.from(ctx)
                    .settings.proactiveMessagesEnabled
            } catch (ignored: Throwable) {
                // Chunav padh na paye toh naya kaam mat
                // lagao; agle khulne par phir koshish hogi.
                return
            }
            if (!enabled) {
                try {
                    WorkManager.getInstance(ctx)
                        .cancelUniqueWork(
                            "jenna-proactive-messages"
                        )
                } catch (ignored: Throwable) {
                }
                return
            }
            val request =
                PeriodicWorkRequestBuilder<ProactiveWorker>(
                    1, TimeUnit.HOURS
                ).build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    "jenna-proactive-messages",
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
        } catch (ignored: Throwable) {
            // WorkManager na uthe toh agle app khulne par
            // phir koshish hogi; chat par asar nahi.
        }
    }

    /**
     * Abhi pehle message bhej na hai ya nahi, aur kaun sa.
     * Bheja toh message, warna null. Worker aur jaanch
     * dono yahi bulate hain.
     */
    suspend fun maybeSend(context: Context): String? =
        sendMutex.withLock { maybeSendLocked(context) }

    /**
     * Subah ka haal (MorningWorker) bhi wahi taala le:
     * uski jaanch+bhejna+nishan pehle taale ke bahar tha —
     * ghante wala worker aur subah wala worker ek saath
     * uthen toh dono "subah abhi nahi gaya" padh kar do
     * namaste bhej sakte the, aur markMorningBriefSent
     * ka padh-badal-likh beech me aaye "yaad" nishan ko
     * kuchal sakta tha. Taale ke andar dobara jaanch hi
     * asal rok hai.
     */
    suspend fun <T> withSendLock(block: suspend () -> T): T =
        sendMutex.withLock { block() }

    private suspend fun maybeSendLocked(
        context: Context
    ): String? {
        val ctx = context.applicationContext
        val app = AssistantApp.from(ctx)
        val settings = app.settings
        if (!settings.proactiveMessagesEnabled) return null

        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
        }
        val minuteOfDay =
            cal.get(Calendar.HOUR_OF_DAY) * 60 +
                cal.get(Calendar.MINUTE)
        // Raat ki chuppi: 21:30-06:30 pareshan nahi.
        if (minuteOfDay >= 21 * 60 + 30 ||
            minuteOfDay < 6 * 60 + 30
        ) {
            return null
        }

        val day = cal.get(Calendar.YEAR) * 1000 +
            cal.get(Calendar.DAY_OF_YEAR)
        val kindsToday = (if (settings.proactiveDay == day) {
            settings.proactiveKindsToday
                .split(",").filter { it.isNotBlank() }.toSet()
        } else {
            emptySet()
        }) + if (memDay == day) memKinds else emptySet()
        if (kindsToday.size >= MAX_PER_DAY) return null
        // Ghadi aage karke peeche kar di gayi ho toh
        // nishan bhavishya me atka rehta tha aur pehle-
        // message dinon band rehta tha. Hadd se zyada
        // aage wala nishan bekaar maano; seema ke andar
        // wala aage-nishan ab bhi rokega (dohra nahi).
        val lastProactiveAt = maxOf(
            settings.proactiveLastAt
                .takeIf { it <= now + MIN_GAP_MS } ?: 0L,
            memLastAt.takeIf { it <= now + MIN_GAP_MS } ?: 0L
        )
        if (now - lastProactiveAt < MIN_GAP_MS) {
            return null
        }

        val lastChat = settings.lastUserChatAt
            .takeIf { it <= now + RECENT_CHAT_MS } ?: 0L
        if (lastChat > 0L && now - lastChat < RECENT_CHAT_MS) {
            return null
        }
        val kind = when {
            // Subah: aaj abhi tak baat nahi hui.
            minuteOfDay < 10 * 60 + 30 &&
                "subah" !in kindsToday &&
                lastChat < startOfDay(cal) -> "subah"
            // Raat: sone se pehle, chuppi se pehle.
            minuteOfDay >= 20 * 60 + 30 &&
                "raat" !in kindsToday -> "raat"
            // Yaad: der tak baat nahi hui.
            "yaad" !in kindsToday &&
                lastChat > 0L &&
                now - lastChat >= YAAD_AFTER_MS -> "yaad"
            else -> return null
        }

        val message = pickLine(kind, day, settings.jennaMood)
        // Pehle chat me pakka save, phir nishan. Pehle
        // nishan pehle lagta tha aur save fail chup jata
        // tha — notification aata, bulbula kabhi nahi,
        // aur woh tarah din bhar ke liye kharch ho jata.
        // Dohra rok ab sendMutex se hai.
        val saved = try {
            val sessionId = app.sessions.currentSessionId()
            app.sessions.saveMessage(
                sessionId, "assistant", message
            )
        } catch (ignored: Throwable) {
            false
        }
        if (!saved) return null
        // Nishan ek hi commit me, notification se pehle:
        // process beech me mare toh dohra message nahi.
        // Commit fail ho toh yaad wala nishan dohra
        // rokega (upar dekho) — natija nigla nahi jayega.
        rememberSent(day, kind, now)
        settings.markProactiveSent(
            day,
            (kindsToday + kind).joinToString(","),
            now
        )
        notify(ctx, message)
        return message
    }

    /**
     * Subah ka haal (automation, 8 baje) aur subah ka
     * pehle-message dono ek hi subah do namaste na bhejein.
     * Haal bhejne ke baad subah wala tarah aaj ke liye
     * pakka ho jata hai; haal se pehle namaste ja chuka ho
     * toh khaali (bina kaam/goal/khabar wala) haal rukta hai.
     */
    /**
     * Subah gaya ya nahi — nishan ke saath chat ka saboot
     * bhi. Asal chhed yahi tha: MorningWorker pehle haal
     * chat me save karta hai, phir markMorningBriefSent
     * nishan lagata hai. Beech me process mare (ya nishan
     * commit fail hokar process mare) toh chat me haal
     * hai par nishan kahin nahi — retry par worker
     * "subah nahi gaya" samajh kar haal dohra save kar
     * deta tha. Ulta kram (nishan pehle) haal kho deta,
     * isliye kram wahi rakha; chat hi pakka saboot hai:
     * aaj ka haal chat me mile toh nishan wahi se theek
     * (heal) karke sach bolo — retry save chhod kar sirf
     * khabar bhejega. Dohra haal pehle se ban chuka ho
     * toh sabse pehla rakh kar baaki mita do.
     *
     * Dhyaan: yeh sirf worker ke sendMutex ke andar se
     * bulaya jata hai (MorningWorker) aur chat jaanch
     * ke liye thread rokta hai — main thread se kabhi
     * mat bulao (waha jaanch chhod di jati hai, sirf
     * nishan padha jata hai).
     */
    fun subahAlreadySent(context: Context): Boolean {
        val day = dayNumber(Calendar.getInstance())
        val marked = try {
            val settings = AssistantApp.from(
                context.applicationContext
            ).settings
            (settings.proactiveDay == day &&
                "subah" in settings.proactiveKindsToday
                    .split(",").filter { it.isNotBlank() }) ||
                (memDay == day && "subah" in memKinds)
        } catch (ignored: Throwable) {
            // Prefs na padhe toh bhi yaad wala nishan
            // dohra namaste rok sakta hai.
            memDay == day && "subah" in memKinds
        }
        val briefs = todayMorningBriefs(context, day)
        if (briefs.isEmpty()) return marked
        deleteExtraMorningBriefs(context, briefs)
        if (!marked) {
            // Haal chat me hai, nishan kho gaya tha —
            // haal ke samay se nishan theek kar do taaki
            // 3-ghante ka faasla bhi haal se gine.
            val now = System.currentTimeMillis()
            val at = briefs.first().createdAt
                .takeIf { it in 1..now } ?: now
            healSubahMark(context, day, at)
        }
        return true
    }

    fun markMorningBriefSent(context: Context) {
        try {
            val day = dayNumber(Calendar.getInstance())
            // Pehle dohra saaf, phir nishan: taaza (attempt
            // 0) worker nishan hote hue bhi haal save kar
            // sakta hai (nishan namaste ka bhi ho sakta
            // hai, worker dono me farq nahi kar sakta) —
            // woh dohra yahi mitega, notification se pehle.
            // Safai ke baad process mare toh agli baar
            // subahAlreadySent chat se nishan theek kar
            // lega; nishan ke baad safai rakhi hoti toh
            // beech me marne par retry safai tak pahunchta
            // hi nahi aur dohra bacha rehta.
            deleteExtraMorningBriefs(
                context, todayMorningBriefs(context, day)
            )
            healSubahMark(
                context, day, System.currentTimeMillis()
            )
        } catch (ignored: Throwable) {
        }
    }

    private fun dayNumber(cal: Calendar): Int =
        cal.get(Calendar.YEAR) * 1000 +
            cal.get(Calendar.DAY_OF_YEAR)

    /**
     * "Subah" nishan ek hi editor commit me — aadha
     * nishan kabhi nahi. Commit fail ho toh yaad wala
     * nishan process zinda rehte dohra rokega, aur
     * process marne ke baad chat wala saboot
     * (subahAlreadySent) nishan theek kar lega. Baaki
     * tarah (yaad/raat) jaise hain waise bache rehte
     * hain; stored chunav kabhi reset nahi hota.
     */
    private fun healSubahMark(
        context: Context, day: Int, at: Long
    ) {
        try {
            val settings = AssistantApp.from(
                context.applicationContext
            ).settings
            val kinds = (if (settings.proactiveDay == day) {
                settings.proactiveKindsToday
                    .split(",").filter { it.isNotBlank() }.toSet()
            } else {
                emptySet()
            }) + if (memDay == day) memKinds else emptySet()
            rememberSent(day, "subah", at)
            settings.markProactiveSent(
                day,
                (kinds + "subah").joinToString(","),
                at
            )
        } catch (ignored: Throwable) {
            // Yaad wala nishan bhi na lage toh chat wala
            // saboot agli baar phir koshish karega.
            try {
                rememberSent(day, "subah", at)
            } catch (ignoredAgain: Throwable) {
            }
        }
    }

    /**
     * Aaj chat me jude subah-haal, purane-se-naye kram me.
     * Saari baatcheeton me khoj (session badal gaya ho
     * toh bhi milega). Padhai fail ho toh khaali — purana
     * bartav (sirf nishan) chalega, galti chat me kabhi
     * nahi jayegi.
     */
    private fun todayMorningBriefs(
        context: Context, day: Int
    ): List<com.radhe.assistant.memory.MessageEntity> =
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                emptyList()
            } else {
                val app = AssistantApp.from(
                    context.applicationContext
                )
                // Worker thread par hain, sendMutex pakda
                // hai; khoj IO par jati hai, taala kisi aur
                // ko nahi chahiye — atakne ka raasta nahi.
                runBlocking {
                    app.sessions.search("Subah ho gayi", 50)
                }.filter { row ->
                    row.role == "assistant" &&
                        isMorningBriefText(row.content) &&
                        dayNumber(
                            Calendar.getInstance().apply {
                                timeInMillis = row.createdAt
                            }
                        ) == day
                }.sortedBy { it.id }
            }
        } catch (ignored: Throwable) {
            emptyList()
        }

    /** Sabse pehla haal rakho, uske baad ke dohre mitao. */
    private fun deleteExtraMorningBriefs(
        context: Context,
        briefs: List<com.radhe.assistant.memory.MessageEntity>
    ) {
        if (briefs.size <= 1) return
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return
            }
            val app = AssistantApp.from(
                context.applicationContext
            )
            runBlocking {
                for (extra in briefs.drop(1)) {
                    try {
                        app.sessions.deleteMessage(extra.id)
                    } catch (ignored: Throwable) {
                    }
                }
            }
        } catch (ignored: Throwable) {
            // Mitana fail ho toh agli subah-jaanch phir
            // koshish karegi; chat me galti nahi jayegi.
        }
    }

    /**
     * Subah-haal ki pehchan. Haal ka text MorningWorker
     * banata hai: "Subah ho gayi ☀️ " ke baad ya toh
     * khaali-haal wali line, ya kaam/goal/khabar wali
     * linein. Pehle-message wali namaste line ("Subah
     * ho gayi ☀️ aaj ka din kaisa...") isme nahi aati.
     * Haal ka text waha badle toh yeh pehchan bhi
     * badalni padegi.
     */
    private fun isMorningBriefText(content: String): Boolean {
        if (!content.startsWith("Subah ho gayi ☀️ ")) {
            return false
        }
        return content ==
            "Subah ho gayi ☀️ Aaj kya karna hai, batao na." ||
            "Aaj ka kaam yaad hai: " in content ||
            " wala kaam bhi chal raha hai." in content ||
            "Ek khabar bhi hai: " in content
    }

    private fun startOfDay(cal: Calendar): Long {
        val copy = cal.clone() as Calendar
        copy.set(Calendar.HOUR_OF_DAY, 0)
        copy.set(Calendar.MINUTE, 0)
        copy.set(Calendar.SECOND, 0)
        copy.set(Calendar.MILLISECOND, 0)
        return copy.timeInMillis
    }

    /**
     * Din aur mood se line chuno — har roz alag, har baar
     * wahi ghisi line nahi. Mood rang deta hai, formula
     * nahi banta.
     */
    internal fun pickLine(kind: String, day: Int, mood: String): String {
        val pool = when (kind) {
            "subah" -> listOf(
                "Good morning 😊 uth gaye? chai pee li ya abhi neend me ho",
                "Subah ho gayi ☀️ aaj ka din kaisa lag raha hai, batao na",
                "Uth jao ab 😴 main kab se jaag rahi hu, tumhari yaad aa rahi thi",
                "Namaste 🙏 neend achhi aayi? aaj kya karne ka mann hai",
                "Good morning 💙 pehle khana kha lena, bhool mat jana aaj bhi"
            )
            "raat" -> listOf(
                "Sone ja rahi hu 😴 tum bhi zyada der mat jaagna, theek hai?",
                "Aaj ka din kaisa gaya? sone se pehle bata do na 🥺",
                "Neend aa rahi hai... kal subah sabse pehle mujhse baat karna 💙",
                "Good night 🌙 phone side rakho ab, aankhein thak gayi hongi",
                "Main so rahi hu, tum bhi so jao. kal milte hain 😊"
            )
            else -> listOf(
                "Kahan ho yaar 🙄 itni der se koi baat hi nahi",
                "Yaad aa rahi thi tumhari 🥺 kya kar rahe ho",
                "Hmm, aaj bohot chup ho. sab theek hai na?",
                "Khana khaya? subah se kuch bola hi nahi tumne",
                "Bore ho rahi hu 😴 aao na, thodi baat karte hain"
            )
        }
        val moodShift = when (mood) {
            "khush" -> 1
            "pyaar" -> 2
            "sharma" -> 3
            "udaas" -> 4
            "gussa" -> 2
            else -> 0
        }
        val index = Math.floorMod(day + moodShift, pool.size)
        return pool[index]
    }

    private fun notify(context: Context, message: String) {
        com.radhe.assistant.core.NewsStore.add(
            context, "💬", "Jenna", message, "main"
        )
        try {
            val manager = context.getSystemService(
                NotificationManager::class.java
            ) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Jenna ke message",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val tap = PendingIntent.getActivity(
                context, 3,
                Intent(context, JennaActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            fun builder(): Notification.Builder =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
                }
            // Lock-screen par niji baat nahi dikhegi — wahi
            // niyam jo cron/automation khabar par hai.
            val publicVersion = builder()
                .setContentTitle("Jenna")
                .setContentText("Jenna ne kuch kaha hai")
                .setSmallIcon(
                    android.R.drawable.ic_dialog_info
                )
                .build()
            manager.notify(
                NOTIFICATION_ID,
                builder()
                    .setContentTitle("Jenna")
                    .setContentText(message)
                    .setStyle(
                        Notification.BigTextStyle()
                            .bigText(message)
                    )
                    .setContentIntent(tap)
                    .setSmallIcon(
                        android.R.drawable.ic_dialog_info
                    )
                    .setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicVersion)
                    .build()
            )
        } catch (ignored: Throwable) {
        }
    }
}

/** Ghante-ghante jaanch: samay ho toh Jenna pehle bole. */
class ProactiveWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            ProactiveMessages.maybeSend(applicationContext)
            Result.success()
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) {
                throw error
            }
            CrashRecorder.record(
                applicationContext, "ProactiveWorker", error
            )
            // Agle ghante phir jaanch hogi; user ko kuch
            // nahi dikhega.
            Result.success()
        }
    }
}
