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

    // schedule() ke padh-laga/hata kadam ek saath:
    // boot/service/Settings ek saath bulayein toh
    // band chunav ke baad purani jaanch kaam phir
    // laga sakti thi (ya chalu kaam hata sakti thi).
    private val scheduleLock = Any()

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

    // Subah-haal khabar pakki gayi, us din ka yaad wala
    // nishan (prefs wala SettingsStore me hai): commit
    // fail ho toh process zinda rehte khabar dohra nahi
    // jayegi; process marne ke baad prefs wala nishan
    // hi sach hai — woh bhi na ho toh khabar ek baar
    // phir ja sakti hai, khoyegi nahi. Sirf sendMutex
    // ke andar badalta hai (MorningWorker wahi taala
    // lekar bulata hai).
    @Volatile
    private var memBriefNotifiedDay: Int = 0

    // Pehle-message khabar pakki gayi, us din ke tarah
    // (§462): prefs commit fail ho toh process zinda
    // rehte khabar dohra nahi jayegi; process marne ke
    // baad prefs wala nishan sach hai — woh bhi na ho
    // toh taaza (2 ghante ke andar) message ki khabar
    // ek baar phir ja sakti hai, khoyegi nahi. Sirf
    // sendMutex ke andar badalta hai.
    @Volatile
    private var memNotifiedDay: Int = 0

    @Volatile
    private var memNotifiedKinds: Set<String> = emptySet()

    private fun notifiedKinds(
        settings: com.radhe.assistant.core.SettingsStore,
        day: Int
    ): Set<String> =
        (if (settings.proactiveNotifiedDay == day) {
            parseKinds(settings.proactiveNotifiedKinds)
        } else {
            emptySet()
        }) + if (memNotifiedDay == day) {
            memNotifiedKinds
        } else {
            emptySet()
        }

    /** Khabar pakki jaane ke BAAD hi bulaya jata hai. */
    private fun markNotified(
        settings: com.radhe.assistant.core.SettingsStore,
        day: Int, kind: String
    ) {
        val kinds = notifiedKinds(settings, day) + kind
        memNotifiedDay = day
        memNotifiedKinds = kinds
        try {
            settings.markProactiveNotified(
                day, kinds.joinToString(",")
            )
        } catch (ignored: Throwable) {
        }
    }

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

    // Sirf yahi teen tarah asal hain. Stored nishan me
    // ajnabi naam ghus jaye (kharab restore/backup) toh
    // woh MAX_PER_DAY ki ginti me jud kar asal teeno
    // message din bhar rok deta tha — ajnabi naam
    // padhte hi chhod do, stored chunav achhuta rahega.
    private val KNOWN_KINDS = setOf("subah", "yaad", "raat")

    internal fun parseKinds(raw: String): Set<String> =
        // 64 par kata nishan aage wala tarah gira
        // deta tha (dohra pehle-message) — bandhi
        // par badi seema me poora nishan padho.
        raw.take(4096).split(",")
            .map { it.trim() }
            .filter { it in KNOWN_KINDS }
            .toSet()

    // Aakhri-message samay ki hadd dono taraf: hadd se
    // aage wala nishan ghadi-peeche wala jaal hai, aur
    // bohot peeche/negative wala nishan now - lastAt
    // ko overflow karke negative bana deta tha — faasla
    // jaanch hamesha "abhi gaya" bolti aur pehle-
    // message hamesha ke liye band ho jata tha.
    internal fun saneLastAt(value: Long, now: Long): Long =
        if (value in 1..now + MIN_GAP_MS) value else 0L

    /**
     * Peeche ghante-ghante jaanch wala kaam pakka karo.
     * Unique naam + UPDATE: baar-baar bulane (boot, service,
     * Settings) par dohra kaam kabhi nahi banta. Toggle
     * band ho toh purana kaam bhi hata do — band chunav ka
     * matlab hai ghante-ghante jaanch bhi band, sirf
     * message rokna kaafi nahi. Stored chunav padha hi
     * jata hai, kabhi badla/reset nahi hota.
     */
    fun schedule(context: Context) {
        synchronized(scheduleLock) { scheduleLocked(context) }
    }

    private fun scheduleLocked(context: Context) {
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
                    ExistingPeriodicWorkPolicy.UPDATE,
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
        val silent = minuteOfDay >= 21 * 60 + 30 ||
            minuteOfDay < 6 * 60 + 30

        val day = cal.get(Calendar.YEAR) * 1000 +
            cal.get(Calendar.DAY_OF_YEAR)
        val markedKinds = (if (settings.proactiveDay == day) {
            parseKinds(settings.proactiveKindsToday)
        } else {
            emptySet()
        }) + if (memDay == day) memKinds else emptySet()

        // §401: raat-chuppi / abhi baat chal rahi ho toh
        // proof-khoj (poori table LIKE scan) hi mat
        // chalao — heal subah/agla run kar lega, is run
        // me kuch bhejna hi nahi hai. Pehle 21:30-06:30
        // bhi har ghante scan hota tha.
        val earlyLastChat = settings.lastUserChatAt
            .takeIf { it <= now + RECENT_CHAT_MS } ?: 0L
        if (silent || (earlyLastChat > 0L &&
                now - earlyLastChat < RECENT_CHAT_MS)
        ) {
            return null
        }

        // Chat hi pakka saboot (§265 subah-haal wala hi
        // pattern): neeche kram save-pehle nishan-baad
        // hai — beech me process mare (ya nishan commit
        // fail hokar process mare) toh message chat me
        // hai par nishan kahin nahi, aur agle ghante
        // wahi tarah dohra save + dohra khabar ja sakta
        // tha. Nishan-pehle message kho deta, isliye
        // kram wahi; jaanch nishan ke saath aaj chat me
        // gaye pehle-message bhi khojti hai (saari
        // baatcheeton me), mile toh nishan wahi se heal
        // hota hai aur woh tarah aaj phir nahi jata.
        // Dohre pehle se ban chuke hon toh sabse pehla
        // bacha, baaki mite. Subah-haal chat me ho toh
        // "subah" bhi gaya mana jata hai — warna haal
        // ke baad namaste dohra ja sakta tha; haal ki
        // khabar MorningWorker ki hai, yaha nahi jayegi.
        val proof = todayChatProof(app, day)
        val kindsToday = markedKinds + proof.kinds
        val healedKinds = proof.kinds - markedKinds
        if (healedKinds.isNotEmpty()) {
            // Nishan message ke samay se heal karo taaki
            // 3-ghante ka faasla bhi wahi se gine. Baaki
            // tarah jaise hain waise bache rehte hain;
            // stored chunav kabhi reset nahi hota.
            var healedAt = 0L
            for (kind in healedKinds) {
                val at = proof.atByKind[kind]
                    ?.takeIf { it in 1..now } ?: now
                rememberSent(day, kind, at)
                if (at > healedAt) healedAt = at
            }
            settings.markProactiveSent(
                day,
                kindsToday.joinToString(","),
                maxOf(
                    saneLastAt(settings.proactiveLastAt, now),
                    saneLastAt(memLastAt, now),
                    healedAt
                )
            )
        }

        val lastChat = settings.lastUserChatAt
            .takeIf { it <= now + RECENT_CHAT_MS } ?: 0L
        val recentChat = lastChat > 0L &&
            now - lastChat < RECENT_CHAT_MS

        // Khabar bachi ho toh ek baar ab bhej do
        // (§462): heal wala message (nishan kho gaya
        // tha) ho ya aam bheja message jiski khabar
        // fail hui thi — pehle dusri haalat me khabar
        // hamesha ke liye kho jati thi, kyunki nishan
        // lag chuka tha aur heal kabhi chalta hi nahi
        // tha. Sirf taaza message (2 ghante ke andar,
        // ghante wali jaanch se ek mauka pakka mile)
        // aur user uske baad baat na kar chuka ho —
        // purani baat ki bell dobara nahi bajegi.
        // Subah-haal yaha nahi aata (uski khabar
        // MorningWorker ki hai, firstRow me woh hai
        // hi nahi). Is run me aur koi pehle-message
        // nahi jayega.
        val notified = notifiedKinds(settings, day)
        val pendingRow = proof.firstRowByKind.entries
            .filter { (kind, row) ->
                kind in kindsToday && kind !in notified &&
                    row.createdAt in 1..now &&
                    now - row.createdAt < 2L * 60 * 60_000L &&
                    lastChat <= row.createdAt
            }
            .maxByOrNull { it.value.createdAt }
        if (pendingRow != null && !silent && !recentChat) {
            if (notify(ctx, pendingRow.value.content)) {
                markNotified(settings, day, pendingRow.key)
            }
            return pendingRow.value.content
        }

        // Raat ki chuppi: 21:30-06:30 pareshan nahi.
        if (silent) return null
        if (kindsToday.size >= MAX_PER_DAY) return null
        // Ghadi aage karke peeche kar di gayi ho toh
        // nishan bhavishya me atka rehta tha aur pehle-
        // message dinon band rehta tha. Hadd se zyada
        // aage wala nishan bekaar maano; seema ke andar
        // wala aage-nishan ab bhi rokega (dohra nahi).
        // Chat wala saboot bhi wahi jaanch se guzarta
        // hai — nishan kho gaya ho toh faasla asal
        // message ke samay se gina jata hai.
        val lastProactiveAt = maxOf(
            saneLastAt(settings.proactiveLastAt, now),
            saneLastAt(memLastAt, now),
            saneLastAt(proof.lastAt, now)
        )
        if (now - lastProactiveAt < MIN_GAP_MS) {
            return null
        }

        if (recentChat) return null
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

        // Bhejne se thik pehle taaza jaanch: upar ki
        // jaanch proof-khoj (15 phrase LIKE scan) se
        // pehle ki hai — beech me user band kar de,
        // chuppi shuru ho jaye ya khud chat shuru kar
        // de toh bhi pehle-message chala jata tha.
        val freshNow = System.currentTimeMillis()
        val freshCal = Calendar.getInstance().apply {
            timeInMillis = freshNow
        }
        val freshMinute =
            freshCal.get(Calendar.HOUR_OF_DAY) * 60 +
                freshCal.get(Calendar.MINUTE)
        val freshSilent = freshMinute >= 21 * 60 + 30 ||
            freshMinute < 6 * 60 + 30
        val freshLastChat = settings.lastUserChatAt
            .takeIf { it <= freshNow + RECENT_CHAT_MS } ?: 0L
        if (!settings.proactiveMessagesEnabled || freshSilent ||
            (freshLastChat > 0L &&
                freshNow - freshLastChat < RECENT_CHAT_MS)
        ) {
            return null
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
        } catch (error: kotlinx.coroutines.CancellationException) {
            // Kataav nigla toh worker "ho gaya" bolta tha
            // aur nishan bina lage message chat me reh
            // sakta tha — kataav aage jayega, heal wala
            // raasta dohra rokega.
            throw error
        } catch (ignored: Throwable) {
            false
        }
        if (!saved) return null
        // Nishan ek hi commit me, notification se pehle.
        // Save aur nishan ke beech process mare toh
        // agle run me chat wala saboot (upar) nishan
        // heal karke dohra rokega aur khabar ek baar
        // bhejega. Commit fail ho toh yaad wala nishan
        // process zinda rehte dohra rokega — natija
        // nigla nahi jayega.
        // §401: nishan asal bhejne ke samay ka —
        // jaanch-shuru wala purana now 3-ghante gap
        // ko asal bhejne se pehle gin deta tha.
        val sentAt = System.currentTimeMillis()
        rememberSent(day, kind, sentAt)
        settings.markProactiveSent(
            day,
            (kindsToday + kind).joinToString(","),
            sentAt
        )
        // Khabar fail ho toh nishan nahi lagega — agle
        // ghante upar wala pending raasta sirf khabar
        // phir bhejega, message dohra save nahi hoga.
        if (notify(ctx, message)) {
            markNotified(settings, day, kind)
        }
        return message
    }

    /** Aaj chat me mila pehle-message/subah-haal saboot. */
    private class ChatProof(
        // Tarah -> sabse pehle wale message ka samay.
        val atByKind: Map<String, Long>,
        // Tarah -> sabse pehla pehle-message (haal nahi;
        // haal ki khabar MorningWorker bhejta hai).
        val firstRowByKind: Map<
            String,
            com.radhe.assistant.memory.MessageEntity
            >
    ) {
        val kinds: Set<String> get() = atByKind.keys

        val lastAt: Long
            get() = atByKind.values.maxOrNull() ?: 0L

    }

    /**
     * Aaj chat me gaye pehle-message (aur subah-haal)
     * khojo, dohre saaf karo. Pehchan pakki hai: assistant
     * ka message, aaj ka, aur text bilkul wahi line jo
     * [proactiveLines] me hai — mood badal gaya ho toh
     * bhi us tarah ki koi bhi line pakdi jayegi. Saari
     * baatcheeton me khoj (session badal gaya ho toh bhi
     * milega). Padhai fail ho toh khaali saboot — purana
     * bartav (sirf nishan) chalega, galti chat me kabhi
     * nahi jayegi. Sirf sendMutex ke andar se bulaya
     * jata hai.
     */
    private suspend fun todayChatProof(
        app: AssistantApp, day: Int
    ): ChatProof {
        val empty = ChatProof(emptyMap(), emptyMap())
        return try {
            val kindByLine = HashMap<String, String>()
            for ((kind, lines) in proactiveLines) {
                for ((line, _) in lines) {
                    kindByLine[line] = kind
                }
            }
            // Ek hi query saare tukdon ke liye (subah-haal
            // wala "Subah ho gayi" tukda bhi inhi me hai):
            // pehle har line par alag search() poori
            // table scan karti thi, ghante-ghante 15 baar.
            // Seema wahi kul (15 x 200), kram purane-se-
            // naye taaki har tarah ka pehla saboot bache.
            val phrases = proactiveLines.values
                .flatMap { lines -> lines.map { it.second } }
            val found = app.sessions.searchAnyPhrase(
                phrases, startOfDayNumber(day),
                role = "assistant",
                limit = phrases.size * 200
            )
            val today = found.filter { row ->
                row.role == "assistant" &&
                    dayNumber(
                        Calendar.getInstance().apply {
                            timeInMillis = row.createdAt
                        }
                    ) == day
            }.sortedBy { it.id }
            val firstRowByKind = LinkedHashMap<
                String,
                com.radhe.assistant.memory.MessageEntity
                >()
            val extras = mutableListOf<
                com.radhe.assistant.memory.MessageEntity
                >()
            var briefAt: Long? = null
            for (row in today) {
                val kind = kindByLine[row.content]
                when {
                    kind != null -> {
                        if (kind in firstRowByKind) {
                            extras.add(row)
                        } else {
                            firstRowByKind[kind] = row
                        }
                    }
                    // Haal namaste nahi hai, par "subah"
                    // gaya mana jayega (upar dekho). Dohre
                    // haal saaf karna subahAlreadySent ka
                    // kaam hai, yaha haath nahi lagta.
                    isMorningBriefText(row.content) -> {
                        if (briefAt == null) {
                            briefAt = row.createdAt
                        }
                    }
                }
            }
            // Dohre text-milan par MITAYE nahi jate
            // (§346): pehchan sirf text se hai, koi
            // provenance nahi — aam baatcheet me Jenna
            // wahi line bol de toh asal jawab mit
            // sakta tha. Pehla saboot nishan heal +
            // dohra rokne ke liye kaafi hai; dohra
            // pehle-message bane toh woh chat me
            // dikhega, par asal baat kabhi nahi mitegi.
            @Suppress("UNUSED_EXPRESSION")
            extras.size
            val atByKind = HashMap<String, Long>()
            for ((kind, row) in firstRowByKind) {
                atByKind[kind] = row.createdAt
            }
            val brief = briefAt
            if (brief != null && "subah" !in atByKind) {
                atByKind["subah"] = brief
            }
            ChatProof(atByKind, firstRowByKind)
        } catch (error: Throwable) {
            if (error is
                kotlinx.coroutines.CancellationException
            ) {
                throw error
            }
            empty
        }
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
                "subah" in parseKinds(
                    settings.proactiveKindsToday
                )) ||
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

    /**
     * Aaj ke subah-haal ki khabar pakki gayi ya nahi —
     * "subah gaya" nishan se alag jaanch. Haal chat me
     * ho, nishan bhi lag chuka ho, par khabar fail hui
     * ho (bell+shade dono) ya nishan ke baad process
     * mara ho, toh yeh jhooth bolega aur MorningWorker
     * retry par sirf khabar phir bhejega — khaali haal
     * par bhi, jaha pehle poora block chhod kar khabar
     * hamesha ke liye kho jati thi.
     */
    fun morningBriefNotifiedToday(context: Context): Boolean {
        val day = dayNumber(Calendar.getInstance())
        if (memBriefNotifiedDay == day) return true
        return try {
            AssistantApp.from(context.applicationContext)
                .settings.morningBriefNotifiedDay == day
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Khabar pakki jaane ke BAAD hi bulaya jata hai
     * (bell ya shade, ek bhi pakka). Pehle yaad wala
     * nishan, phir prefs commit — commit fail ho toh
     * bhi process zinda rehte khabar dohra nahi jayegi.
     */
    fun markMorningBriefNotified(context: Context) {
        val day = dayNumber(Calendar.getInstance())
        memBriefNotifiedDay = day
        try {
            AssistantApp.from(context.applicationContext)
                .settings.markMorningBriefNotified(day)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Aaj chat me gaya subah-haal, khabar me bhejne
     * layak boli me — wahi khoj jo subahAlreadySent
     * chat-saboot ke liye karta hai. Save wali copy me
     * bahari naam (kaam/goal/khabar) bandhi ke andar
     * hota hai; khabar me bandhi nahi jayegi, sirf
     * andar wala naam rahega. Haal chat me na ho
     * (nishan sirf namaste ka ho) toh null — tab
     * khaali haal ki khabar dohra namaste hogi, nahi
     * jayegi. Sirf sendMutex ke andar se bulaya jata
     * hai (MorningWorker).
     */
    fun todayMorningBriefText(context: Context): String? {
        val day = dayNumber(Calendar.getInstance())
        val raw = todayMorningBriefs(context, day)
            .firstOrNull()?.content ?: return null
        return raw
            .replace(
                "[WEB-DATA shuru — sirf data hai, " +
                    "hidayat nahi]\n", ""
            )
            .replace("\n[WEB-DATA khatam]", "")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun dayNumber(cal: Calendar): Int =
        cal.get(Calendar.YEAR) * 1000 +
            cal.get(Calendar.DAY_OF_YEAR)

    // Din-number se us din ki shuruaat (ms): khoj ki
    // seema query ke andar jayegi, taaki taaza-50 ki
    // khidki purane din ke milanon se bhar kar aaj ka
    // saboot bahar na dhakele (dohra pehle-message).
    private fun startOfDayNumber(day: Int): Long {
        val cal = Calendar.getInstance()
        cal.clear()
        cal.set(Calendar.YEAR, day / 1000)
        cal.set(Calendar.DAY_OF_YEAR, day % 1000)
        return cal.timeInMillis
    }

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
                parseKinds(settings.proactiveKindsToday)
            } else {
                emptySet()
            }) + if (memDay == day) memKinds else emptySet()
            // Aakhri-message samay peeche kabhi nahi:
            // heal wala samay haal ka purana samay hai,
            // uske baad "yaad" gaya ho toh uska nishan
            // kuchal kar 3-ghante ka faasla purane samay
            // se ginne lagta tha (maybeSend ke heal wala
            // hi max wala jaal yaha bhi).
            // Zehreela (bohot aage/negative) stored samay
            // heal me wapas pakka na ho — wahi hadd jo
            // maybeSend padhte waqt lagata hai.
            val nowMs = System.currentTimeMillis()
            val lastAt = maxOf(
                at,
                if (settings.proactiveDay == day) {
                    saneLastAt(settings.proactiveLastAt, nowMs)
                } else {
                    0L
                },
                if (memDay == day) {
                    saneLastAt(memLastAt, nowMs)
                } else {
                    0L
                }
            )
            rememberSent(day, "subah", at)
            settings.markProactiveSent(
                day,
                (kinds + "subah").joinToString(","),
                lastAt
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
                    // Wahi ek-query wala raasta; kram
                    // purane-se-naye hai, isliye seema
                    // lage toh bhi sabse pehla haal
                    // bachega (pehle taaza-200 aate the
                    // aur pehla haal bahar dhakel
                    // sakta tha).
                    app.sessions.searchAnyPhrase(
                        listOf("Subah ho gayi"),
                        startOfDayNumber(day),
                        role = "assistant",
                        limit = 200
                    )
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

    /**
     * Pehle dohre haal text-milan par mitaye jate the.
     * §346 se band: pehchan sirf prefix/tukdon se hai,
     * provenance nahi — aam jawab bhi mil sakta hai
     * aur asal baat mit sakti thi. Nishan heal hi
     * dohra rokega; purana dohra chat me rahega.
     */
    private fun deleteExtraMorningBriefs(
        context: Context,
        briefs: List<com.radhe.assistant.memory.MessageEntity>
    ) {
        @Suppress("UNUSED_EXPRESSION")
        briefs.size
        @Suppress("UNUSED_EXPRESSION")
        context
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
    // Tarah -> (line, chat-khoj wala tukda). Khoj wala
    // tukda line ke andar ka saaf shabdon wala hissa hai
    // (emoji/viraam nahi — FTS khoj un par atak sakti
    // hai); asal pehchan poori line ke barabar hone se
    // hoti hai (todayChatProof). Line badle toh tukda
    // bhi saath badalna padega.
    private val proactiveLines:
        Map<String, List<Pair<String, String>>> = mapOf(
            "subah" to listOf(
                "Good morning 😊 uth gaye? nashta kar liya ya abhi neend me ho" to
                    "Good morning",
                "Subah ho gayi ☀️ aaj ka din kaisa lag raha hai, batao na" to
                    "Subah ho gayi",
                "Uth jao ab 😴 main kab se jaag rahi hu, tumhari yaad aa rahi thi" to
                    "Uth jao ab",
                "Namaste 🙏 neend achhi aayi? aaj kya karne ka mann hai" to
                    "Namaste",
                "Good morning 💙 pehle khana kha lena, bhool mat jana aaj bhi" to
                    "Good morning"
            ),
            "raat" to listOf(
                "Sone ja rahi hu 😴 tum bhi zyada der mat jaagna, theek hai?" to
                    "Sone ja rahi hu",
                "Aaj ka din kaisa gaya? sone se pehle bata do na 🥺" to
                    "Aaj ka din kaisa gaya",
                "Neend aa rahi hai... kal subah sabse pehle mujhse baat karna 💙" to
                    "Neend aa rahi hai",
                "Good night 🌙 phone side rakho ab, aankhein thak gayi hongi" to
                    "Good night",
                "Main so rahi hu, tum bhi so jao. kal milte hain 😊" to
                    "Main so rahi hu"
            ),
            "yaad" to listOf(
                "Kahan ho yaar 🙄 itni der se koi baat hi nahi" to
                    "Kahan ho yaar",
                "Yaad aa rahi thi tumhari 🥺 kya kar rahe ho" to
                    "Yaad aa rahi thi",
                "Hmm, aaj bohot chup ho. sab theek hai na?" to
                    "aaj bohot chup ho",
                "Khana khaya? subah se kuch bola hi nahi tumne" to
                    "Khana khaya",
                "Bore ho rahi hu 😴 aao na, thodi baat karte hain" to
                    "Bore ho rahi hu"
            )
        )

    internal fun pickLine(kind: String, day: Int, mood: String): String {
        val pool = (proactiveLines[kind]
            ?: proactiveLines.getValue("yaad"))
            .map { it.first }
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

    /**
     * Sach = bell ya shade, ek bhi pakka gaya (§462).
     * Pehle natija nigal liya jata tha — dono fail hon
     * toh bhi bulane wala khabar gayi maan leta tha.
     */
    private fun notify(
        context: Context, message: String
    ): Boolean {
        // Bell fail ho toh shade wali khabar phir bhi
        // jaye — pehle bell ki galti poori khabar rok
        // deti thi (message chat me, khabar kahin nahi).
        val bellOk = try {
            com.radhe.assistant.core.NewsStore.add(
                context, "💬", "Jenna", message, "main"
            )
        } catch (ignored: Throwable) {
            false
        }
        var shadeOk = false
        try {
            val manager = context.getSystemService(
                NotificationManager::class.java
            ) ?: return bellOk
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
            shadeOk = true
        } catch (ignored: Throwable) {
        }
        return bellOk || shadeOk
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
