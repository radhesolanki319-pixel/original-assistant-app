package com.radhe.assistant.gateway

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Discord + Slack darwaze (Phase 6 ke bache hisse).
 *
 * Dono REST polling se chalte hain — phone par koi public server
 * ya webhook nahi chahiye. Ek chuna hua channel hi padha jata
 * hai. Suraksha Telegram wali hi hai:
 * - Bot token Keystore tijori me, kabhi log nahi hota.
 * - Pehle pairing: Settings ka 6-ank code us channel me
 *   "/pair CODE" bhejne wala malik banta hai, code badal jata hai.
 * - Malik ke alawa har kisi ko chup-chaap ignore.
 * - Khatarnak tool peeche anumati handler na hone se apne aap
 *   mana — bina dekhe khatarnak kaam kabhi nahi.
 * - Pehli baar chalne par purane message nahi padhe jate (sirf
 *   nishan lag jata hai) — purani baat par dohra jawab nahi.
 * - Har kadam Throwable jaal me; thread app kabhi nahi girayega.
 *
 * Discord note: bot ke liye Developer Portal me "Message Content
 * Intent" chalu karna padega, warna message ka text khaali
 * aayega. Slack note: bot ko channel me bulana padega aur
 * channels:history + chat:write anumati chahiye.
 */

/**
 * Polling darwaze ka stop/restart jaal (Telegram, Discord,
 * Slack teeno ka saanjha).
 *
 * - Har start ek nayi peedhi (generation) daawa karta hai;
 *   stop peedhi badha deta hai, isliye purana thread naye
 *   start ki running/haalat kabhi nahi chhuega.
 * - Stop sirf poll/fetch wali HTTP call cancel karta hai
 *   (lambi long-poll turant niklegi) aur neend tukdo me
 *   peedhi jaanchti hai — chalta agent turn ya jawab
 *   bhejna beech me nahi katega, sirf naya chakkar/message
 *   uthna band hoga.
 * - Ek permit: stop ke turant baad restart ho toh naya
 *   thread purane ke poori tarah nikalne tak poll nahi
 *   karega, warna dono ek hi message par dohra turn
 *   chala sakte the. Purana turn chal raha ho toh naya
 *   polling utni der rukega — waisa hi jaisa stop na
 *   hua hota (ek hi thread tha).
 */
/** Polling darwaze ki asal haalat — status isi se banta
 *  hai, sirf daawe (running) se nahi. Daawa milte hi
 *  running true ho jata tha, par permit purane turn ke
 *  paas ho toh naya thread polling karta hi nahi tha —
 *  status phir bhi "chalu" bolta tha (§318 bacha point). */
internal enum class GatewayPollState {
    /** Permit is peedhi ke paas hai, polling asal me hai. */
    POLLING,

    /** Daawa hai par permit purani peedhi ke paas hai —
     *  purana kaam khatam hote hi polling shuru hogi. */
    WAITING_OLD,

    /** Daawa hai, permit khaali hai, thread uth raha hai. */
    STARTING,

    /** Stop ho chuka, par purana thread permit liye
     *  chalta kaam/jawab khatam kar raha hai. */
    FINISHING,

    /** Band hai, koi thread permit liye nahi hai. */
    STOPPED
}

internal class GatewayPollGate {

    val running = AtomicBoolean(false)

    private val generation = AtomicLong(0L)
    private val permit = Semaphore(1)

    @Volatile
    private var pollCall: Call? = null

    // Permit kis peedhi ke paas hai / polling kis peedhi
    // ki asal me chal rahi hai. Dono sirf synchronized
    // me badalte hain, aur har badlav apni peedhi se
    // bandha hai — purana thread nayi haalat nahi
    // bigadta.
    private var holderGen: Long? = null
    private var pollingGen: Long? = null

    /** Daawa mile toh peedhi, warna null (pehle se chalu). */
    fun claim(): Long? = synchronized(this) {
        if (running.get()) {
            null
        } else {
            running.set(true)
            pollingGen = null
            generation.incrementAndGet()
        }
    }

    fun stop() {
        val call: Call?
        synchronized(this) {
            generation.incrementAndGet()
            running.set(false)
            // Polling band; holderGen purani peedhi ka
            // bana rehta hai taaki status "purana kaam
            // khatam ho raha hai" imaandari se bole,
            // jab tak woh thread permit na chhode.
            pollingGen = null
            call = pollCall
            pollCall = null
        }
        try {
            call?.cancel()
        } catch (ignored: Throwable) {
        }
    }

    fun isCurrent(gen: Long): Boolean = gen == generation.get()

    /** Ek pal ki asal haalat, daud (race) ke bina. */
    fun state(): GatewayPollState = synchronized(this) {
        val gen = generation.get()
        when {
            running.get() && pollingGen == gen ->
                GatewayPollState.POLLING
            running.get() && holderGen != null &&
                holderGen != gen ->
                GatewayPollState.WAITING_OLD
            running.get() -> GatewayPollState.STARTING
            holderGen != null -> GatewayPollState.FINISHING
            else -> GatewayPollState.STOPPED
        }
    }

    /** Thread khatm: sirf apni peedhi ka nishan kholo. */
    fun finish(gen: Long) {
        synchronized(this) {
            if (isCurrent(gen)) {
                running.set(false)
                if (pollingGen == gen) pollingGen = null
            }
        }
    }

    /**
     * Polling ka permit lo; peedhi purani pad jaye toh
     * intezaar chhod do. true mile toh release(gen)
     * lazmi hai, chahe peedhi beech me purani ho gayi
     * ho. Permit milte hi holder nishan lagta hai;
     * polling nishan sirf tab jab peedhi ab bhi wahi
     * ho — stop ke baad mila permit status ko "chalu"
     * nahi banayega.
     */
    fun acquire(gen: Long): Boolean {
        var acquired = false
        try {
            while (!acquired && isCurrent(gen)) {
                acquired = permit.tryAcquire(
                    200L, TimeUnit.MILLISECONDS
                )
            }
        } catch (ignored: Throwable) {
        }
        if (acquired) {
            synchronized(this) {
                holderGen = gen
                if (isCurrent(gen)) pollingGen = gen
            }
        }
        return acquired
    }

    fun release(gen: Long) {
        // Sirf permit-dhaarak peedhi hi chhodegi: dohra
        // ya purani peedhi ka release permit ki ginati
        // badha kar dohre poll ka darwaza nahi kholega.
        val own = synchronized(this) { holderGen == gen }
        if (!own) return
        try {
            permit.release()
        } catch (ignored: Throwable) {
        }
        // Nishan sirf apni peedhi ke kholo: permit
        // chhutte hi naya thread use lekar apna nishan
        // laga chuka ho toh purana release use nahi
        // mitayega.
        synchronized(this) {
            if (holderGen == gen) holderGen = null
            if (pollingGen == gen) pollingGen = null
        }
    }

    /** Neend tukdo me: stop par jaldi jaago. false = rukna hai. */
    fun sleepUnlessStopped(gen: Long, ms: Long): Boolean {
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (isCurrent(gen)) {
            val leftMs =
                (deadline - System.nanoTime()) / 1_000_000L
            if (leftMs <= 0L) return true
            try {
                Thread.sleep(minOf(leftMs, 200L))
            } catch (ignored: Throwable) {
                if (!isCurrent(gen)) return false
            }
        }
        return false
    }

    /**
     * Poll/fetch call darj karo taaki stop use cancel kar
     * sake. Stop pehle ho chuka ho toh call yahi cancel —
     * band darwaze ki fetch aage nahi badhegi. Jawab
     * bhejne wali call yaha kabhi darj nahi hoti.
     */
    fun register(call: Call, gen: Long) {
        synchronized(this) {
            if (isCurrent(gen)) {
                pollCall = call
            } else {
                try {
                    call.cancel()
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    fun unregister(call: Call) {
        synchronized(this) {
            if (pollCall === call) pollCall = null
        }
    }
}

private val JSON_MEDIA = "application/json".toMediaType()
private const val TURN_TIMEOUT_MS = 10 * 60_000L

/**
 * Message ki pehchan asal aakar ki hai kya. Kharab jawab
 * (proxy/tunnel ki gadbad, aadha JSON) me id khaali ya
 * ank-na-ho toh woh cursor me likh jata tha: Discord par
 * after=abc har agla fetch 400 par gira kar darwaza hamesha
 * ke liye band kar deta tha, Slack par oldest=abc wahi
 * karta tha. Khaali id wala message cursor aage badhata hi
 * nahi tha, isliye wahi message har chakkar (6 second)
 * dohra turn chalata rehta tha. Aisa message chhod do —
 * turn bhi nahi, cursor bhi nahi.
 */
private fun validDiscordId(id: String): Boolean =
    (id.toLongOrNull() ?: 0L) > 0L

private fun validSlackTs(ts: String): Boolean =
    ts.matches(Regex("[0-9]{1,20}(\\.[0-9]{1,20})?"))

private fun newHttp(): OkHttpClient = OkHttpClient.Builder()
    // §408: bhejna POST khud dobara nahi jayega
    // (dohra reply chunk); loop-level retry hai.
    .retryOnConnectionFailure(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    // Kul seema: slow-drip server har tukde par
    // readTimeout taaza karke call phansa nahi sakta.
    .callTimeout(45, TimeUnit.SECONDS)
    // Redirect band: Discord/Slack bot token ghuma kar
    // dusre host par nahi jayega.
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/** Agent se jawab — Telegram darwaze wala hi tareeka. */
private fun agentAnswer(context: Context, source: String, text: String): String =
    try {
        runBlocking {
            withTimeoutOrNull(TURN_TIMEOUT_MS) {
                AssistantApp.from(context).agent.reply(
                    "[$source se] $text\n" +
                        "(Jawab saaf, chhota rakho. Khatarnak tool " +
                        "peeche nahi chalega.)",
                    origin = com.radhe.assistant.agent.TurnOrigin.OWNER_GATEWAY,
                    storedLabel = "📩 $source se: " +
                        text.replace(
                            Regex("\\s+"), " "
                        ).trim().let {
                            BoundedRead.takeSafe(it, 80)
                        }
                ) { }
            }
        } ?: "Jawab me der ho gayi (10 minute seema). Phir koshish karo."
    } catch (error: CancellationException) {
        // Chat turn ne peeche wala turn roka (chal raha
        // ho ya kataar me) — yeh crash nahi hai, crash
        // record me nahi jayega; imaandar wajah jayegi.
        "Main abhi chat me busy hu — thodi der me phir bolo."
    } catch (error: Throwable) {
        CrashRecorder.record(context, "$source.reply", error)
        com.radhe.assistant.agent.JennaPersona
            .errorLine(error.message)
    }

object DiscordGateway {

    private val gate = GatewayPollGate()
    @Volatile private var lastError: String = ""
    @Volatile private var lastFailKind: FailKind = FailKind.TRANSIENT
    @Volatile private var botUserId: String = ""
    // Channel public hai ya nahi: true/false, null =
    // maloom nahi. Sirf pakka private (false) par
    // pairing aur malik ka turn/jawab chalta hai —
    // public ya maloom-na-ho dono par band
    // (fail-closed), warna code/jawab sabko dikhte.
    @Volatile private var channelPublic: Boolean? = null
    @Volatile private var channelCheckedAt = 0L
    private val failWatch = GatewayFailWatch("Discord")
    @Volatile private var lastSendFailKind: FailKind =
        FailKind.TRANSIENT

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        // Asal haalat ek pal me pakdo (Telegram wala hi
        // niyam): permit purane turn ke paas ho toh
        // polling ruki hai, status "chalu" nahi bolega.
        val state = gate.state()
        val base = when {
            settings.discordBotToken.isBlank() ||
                !settings.discordChannelId
                    .matches(Regex("[0-9]{5,25}")) ->
                "Discord: band (Settings me token + channel id dalo)"
            state == GatewayPollState.WAITING_OLD -> {
                val pending = ReplyOutbox.pendingCount(context, "discord")
                "Discord: intezaar me hai — purana kaam " +
                    "khatam hote hi shuru hoga" +
                    if (pending > 0) {
                        ", $pending jawab bhejna baki hai"
                    } else {
                        ""
                    }
            }
            state == GatewayPollState.FINISHING ->
                "Discord: band hai — purana kaam khatam " +
                    "ho raha hai, naya message nahi uthega"
            failWatch.isFailing() ->
                "Discord: atka hai ($lastError)"
            failWatch.isSendFailing() ->
                "Discord: jawab bhejna atka hai"
            settings.discordOwnerId.isBlank() ->
                "Discord: token hai, pairing baki hai"
            state == GatewayPollState.POLLING -> {
                val pending = ReplyOutbox.pendingCount(context, "discord")
                if (pending > 0) {
                    "Discord: chalu, $pending jawab bhejna baki hai"
                } else {
                    "Discord: chalu, malik juda hai"
                }
            }
            state == GatewayPollState.STARTING ->
                "Discord: shuru ho raha hai"
            lastError.isNotBlank() ->
                "Discord: band hai ($lastError) — " +
                    "service phir uthayegi"
            else ->
                "Discord: band hai — service uthne par chalu hoga"
        }
        base + when (channelPublic) {
            true ->
                " ⚠ channel public hai — jawab roke gaye hain," +
                    " private channel ya DM use karo"
            null ->
                " ⚠ channel private hai ya nahi maloom nahi —" +
                    " pairing aur jawab band hain, private" +
                    " channel/DM" +
                    " aur sahi scope jaancho"
            else -> ""
        }
    } catch (ignored: Throwable) {
        "Discord: haal maloom nahi"
    }

    fun start(context: Context) {
        val gen = gate.claim() ?: return
        val appContext = context.applicationContext
        try {
            Thread {
                var acquired = false
                try {
                    acquired = gate.acquire(gen)
                    if (acquired && gate.isCurrent(gen)) {
                        pollLoop(appContext, gen)
                    }
                } catch (error: Throwable) {
                    // Stop ke baad purane thread ki galti
                    // crash nahi hai.
                    if (gate.isCurrent(gen)) {
                        CrashRecorder.record(
                            appContext, "DiscordGateway", error
                        )
                    }
                } finally {
                    if (acquired) gate.release(gen)
                    gate.finish(gen)
                }
            }.apply { isDaemon = true; name = "discord-gateway"; start() }
        } catch (ignored: Throwable) {
            // Thread na uthe toh daawa kholo — warna running
            // hamesha true rehta aur rakhwala darwaza kabhi
            // dobara utha hi nahi pata tha.
            gate.finish(gen)
        }
    }

    /**
     * Darwaza asal me band karo: naya chakkar/message
     * nahi uthega, atki fetch cancel hogi, neend jaldi
     * tootegi. Chalta turn/jawab nahi katega — woh khatm
     * hokar cursor/outbox pakka karke thread niklega.
     * Stop ke baad start() phir chalega (permit purane
     * thread ke nikalne tak naye ko roke rakhega).
     */
    fun stop() {
        try {
            gate.stop()
        } catch (ignored: Throwable) {
        }
    }

    private fun pollLoop(context: Context, gen: Long) {
        val settings = AssistantApp.from(context).settings
        val http = newHttp()
        var backoffMs = 2_000L
        while (gate.isCurrent(gen)) {
            try {
                val token = settings.discordBotToken
                val channel = settings.discordChannelId
                // Channel id pate me seedha judta hai —
                // "../" ya "#" wala id bot token ko dusre
                // Discord raaste par le ja sakta tha
                // (WhatsApp phone id wala hi jaal). Sirf
                // ank wala snowflake chalega.
                if (token.isBlank() ||
                    !channel.matches(Regex("[0-9]{5,25}"))
                ) {
                    failWatch.onSuccess()
                    failWatch.onSendReset()
                    lastError = ""
                    if (!gate.sleepUnlessStopped(gen, 15_000L)) {
                        return
                    }
                    continue
                }
                if (failWatch.onConfig(token + "|" + channel)) {
                    backoffMs = 2_000L
                    botUserId = ""
                    channelPublic = null
                    channelCheckedAt = 0L
                }
                if (botUserId.isBlank()) {
                    val me = get(http, token, "users/@me", gen)
                    botUserId = me?.optString("id", "") ?: ""
                }
                checkChannelPublic(
                    http, token, channel, gen,
                    ownerId = settings.discordOwnerId
                )
                flushOutbox(context, http, token, channel, gen)
                if (!gate.isCurrent(gen)) return
                lastFailKind = FailKind.TRANSIENT
                val last = settings.discordLastMessageId
                // Khaali channel par pehli jaanch ke baad
                // cursor khaali rehta hai par jaanch ho chuki
                // hoti hai — uske baad aaya har message naya
                // hai, "purani baat" nahi.
                val baselineDone = settings.discordBaselineDone
                // limit=20 par 20-se-zyada naye message kho jate
                // the (cursor naye par kud jata, beech wale gayab).
                // Ab 100 ke panne before= se peeche tak jodte hain
                // jab tak purana nishan na mil jaye (adhiktam
                // 10 panne = 1000 message; usse bada backlog ho
                // toh beech ka hissa chhoot sakta hai).
                val collected = mutableListOf<JSONObject>()
                var beforeId: String? = null
                var fetchFailed = false
                var pages = 0
                while (pages < 10 && gate.isCurrent(gen)) {
                    // Discord me after/before ek saath mana hai
                    // (mutually exclusive) — pehla panna after=
                    // se, uske baad ke sirf before= se. Dono
                    // saath bhejne par dusra panna invalid tha
                    // aur 100+ backlog par darwaza atak jata tha.
                    val path = "channels/$channel/messages?limit=100" +
                        when {
                            beforeId != null -> "&before=$beforeId"
                            last.isNotBlank() -> "&after=$last"
                            else -> ""
                        }
                    val raw = getRaw(http, token, path, gen)
                    if (raw == null) {
                        fetchFailed = true
                        break
                    }
                    if (jsonTooDeep(raw)) {
                        fetchFailed = true; break
                    }
                    val batch = JSONArray(raw)
                    val batchList = (0 until batch.length())
                        .mapNotNull { batch.optJSONObject(it) }
                    if (batchList.isEmpty()) break
                    // before= wala panna purane nishan se peeche
                    // ke message bhi la sakta hai — woh dohra
                    // turn nahi chalenge, yahi chhod do. Poora
                    // panna purana ho toh aage panne bekaar hain.
                    val lastId = last.toLongOrNull() ?: 0L
                    val freshBatch = if (last.isBlank()) batchList
                    else batchList.filter {
                        (it.optString("id", "0").toLongOrNull() ?: 0L) > lastId
                    }
                    if (freshBatch.isEmpty()) break
                    collected.addAll(freshBatch)
                    pages++
                    // Jaanch se pehle sirf taaza panna kaafi
                    // hai (purani baat chhodni hai); jaanch
                    // ke baad khaali cursor par bhi panne
                    // jodo, warna 100 se zyada naye message
                    // me sabse purane kho jayenge.
                    if (batchList.size < 100 ||
                        (last.isBlank() && !baselineDone)
                    ) break
                    val oldest = batchList.minOfOrNull {
                        it.optString("id", "0").toLongOrNull() ?: 0L
                    } ?: 0L
                    if (oldest <= (last.toLongOrNull() ?: 0L)) break
                    beforeId = oldest.toString()
                }
                if (fetchFailed) {
                    // Beech ka panna fail: aadha backlog chalaya
                    // toh cursor kud kar bache message kho dega —
                    // poora dobara laao, backoff ke saath.
                    // Fetch cancel stop se hui ho toh yeh
                    // fail nahi hai — nayi peedhi ki haalat
                    // purana thread nahi bigadega.
                    if (!gate.isCurrent(gen)) return
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    failWatch.onFailure(context, lastFailKind)
                    if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                        return
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                if (!gate.isCurrent(gen)) return
                backoffMs = 2_000L
                lastError = ""
                failWatch.onSuccess()
                run {
                    // Discord naye-se-purana deta hai; purane se
                    // naye ki taraf chalo taaki kram sahi rahe.
                    val sorted = collected
                        .distinctBy { it.optString("id", "") }
                        .sortedBy { it.optString("id", "0").toLongOrNull() ?: 0L }
                    if (last.isBlank() && !baselineDone) {
                        // Pehli baar: purani baat par jawab nahi,
                        // sirf aakhri nishan laga do. Channel
                        // khaali ho toh cursor khaali rahega,
                        // par jaanch ka nishan lag jayega —
                        // warna malik ka pehla message ("/pair
                        // CODE") bhi purani baat samajh kar
                        // chhod diya jata tha.
                        // Nishan sirf asal id par: aakhri
                        // message ki id kharab ho toh peeche
                        // ki asal id hi nishan hai, warna
                        // cursor zehreela ho jata tha.
                        val baselineId =
                            sorted.lastOrNull {
                                validDiscordId(
                                    it.optString("id", "")
                                )
                            }?.optString("id", "") ?: ""
                        // Fetch chalte token/channel badla
                        // ho toh Settings ka reset (cursor
                        // khaali + jaanch saaf) purane
                        // channel ke nishan se nahi kuchlega.
                        val configCurrent =
                            settings.discordBotToken == token &&
                                settings.discordChannelId == channel
                        if (configCurrent &&
                            baselineId.isNotBlank()) {
                            settings.discordLastMessageId =
                                baselineId
                        }
                        // Jaanch ka nishan hamesha: asal id
                        // wala nishan upar lag chuka hai, aur
                        // kharab-id wale message agle chakkar
                        // me bhi bina turn chhod diye jate
                        // hain — purani baat dohra nahi
                        // chalegi. Pehle aakhri id khaali ho
                        // toh nishan lagta hi nahi tha aur
                        // asal message bhi baseline me atke
                        // rehte the.
                        if (configCurrent) {
                            settings.discordBaselineDone = true
                        }
                    } else {
                        for (message in sorted) {
                            // Stop ke baad naya message/turn
                            // nahi uthega; bache message
                            // cursor na badhne se restart par
                            // phir aayenge, khoyenge nahi.
                            if (!gate.isCurrent(gen)) return
                            // Kharab id: turn bhi nahi, cursor
                            // bhi nahi (upar validDiscordId
                            // wali wajah). Baad ke asal
                            // message cursor ko iske paar le
                            // jayenge.
                            if (!validDiscordId(
                                    message.optString("id", "")
                                )
                            ) {
                                continue
                            }
                            // Cursor turn se PEHLE pakka
                            // (started/consumed nishan):
                            // jawab bhejna aur outbox me
                            // rakhna dono fail ho jayein toh
                            // wahi message har 6 second me
                            // poora agent turn dobara chalata
                            // tha — tool wale asar bhi dohre.
                            // Ab har message zyada se zyada
                            // ek baar chalega; bhejna fail
                            // ho toh batch rukega, par wahi
                            // message phir nahi uthega.
                            val startedId =
                                message.optString("id", "")
                            if (startedId.isNotBlank()) {
                                settings.setDiscordCursorIfCurrent(
                                    token, channel, startedId
                                )
                            }
                            var consumed = true
                            try {
                                consumed = handle(
                                    context, http, token, channel,
                                    message, gen
                                )
                            } catch (error: Throwable) {
                                CrashRecorder.record(
                                    context, "DiscordGateway.handle", error
                                )
                            }
                            if (consumed) {
                                // Khaali id cursor ko khaali
                                // karke poora batch dohra
                                // chala deta tha — sirf asal
                                // id par hi aage badho.
                                val mid =
                                    message.optString("id", "")
                                // Turn chalte token/channel
                                // badla ho toh purana cursor
                                // Settings ke reset ko nahi
                                // kuchlega — warna naye
                                // channel ke message chhoot
                                // jate the.
                                if (mid.isNotBlank()) {
                                    settings
                                        .setDiscordCursorIfCurrent(
                                            token, channel, mid
                                        )
                                }
                            } else {
                                lastError = "jawab bhejna/rakhna fail"
                                break
                            }
                        }
                    }
                }
                if (!gate.sleepUnlessStopped(gen, 6_000L)) {
                    return
                }
            } catch (error: Throwable) {
                // Stop se cancel hui fetch yaha girti hai —
                // woh fail/crash nahi, chup-chaap niklo.
                if (!gate.isCurrent(gen)) return
                lastError = error.javaClass.simpleName
                if (error !is InterruptedException) {
                    failWatch.onFailure(context, FailKind.TRANSIENT)
                }
                if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                    return
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    /** true = khatam (cursor aage); false = jawab bhejna
     *  aur outbox me rakhna dono fail, cursor ruke. */
    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject,
        gen: Long
    ): Boolean {
        val author = message.optJSONObject("author") ?: return true
        val authorId = author.optString("id", "")
        if (authorId.isBlank() || authorId == botUserId) return true
        if (author.optBoolean("bot", false)) return true
        // §445: kata hua nahi chalega — poora text
        // rakho, seema jaanch malik pakka hone ke
        // baad hai (ajnabi ko jawab nahi jata).
        val text = message.optString("content", "").trim()
        if (text.isBlank()) return true
        // §409: din-bhar purana backlog ek saath
        // execute nahi hoga — gateway/phone band
        // rehne ke baad purane command ka intent
        // khatam ho chuka hota hai. 24 ghante se
        // purana message chup-chaap chhodo (cursor
        // aage badhega). Timestamp na mile toh
        // purana bartav.
        val stampMs = try {
            java.time.Instant.parse(
                message.optString("timestamp", "")
            ).toEpochMilli()
        } catch (ignored: Throwable) {
            0L
        }
        if (stampMs > 0L &&
            System.currentTimeMillis() - stampMs >
            86_400_000L
        ) {
            return true
        }

        val settings = AssistantApp.from(context).settings
        // Batch chalte token/channel badal gaya ho toh
        // purane channel ka message turn bhi nahi chalega
        // (jawab pehle se rukta tha, turn ke asar nahi);
        // pairing ki galat koshish naye config ki rok me
        // bhi nahi ginegi.
        if (settings.discordBotToken != token ||
            settings.discordChannelId != channel
        ) {
            return true
        }
        val owner = settings.discordOwnerId
        if (owner.isBlank()) {
            // /pair aate hi taazi public-jaanch: ghante
            // purani "private" yaad par pairing nahi —
            // channel beech me public ho gaya ho toh
            // code sabko dikh chuka hoga.
            if (text.startsWith("/pair")) {
                checkChannelPublic(
                    http, token, channel, gen, force = true,
                    // §467: /pair bhejne wale ka apna
                    // member-overwrite leak nahi hai —
                    // code sirf use aur bot ko dikhta
                    // hai. Pehle aam private channel
                    // (@everyone deny + malik allow)
                    // hamesha public gina jata tha aur
                    // pairing kabhi hoti hi nahi thi.
                    exemptMemberId = authorId
                )
            }
            // §399: jaanch fail (unknown) par bhi
            // pairing band — pehle fail-open tha, code
            // public channel me dikha ho toh koi bhi
            // pehle malik ban sakta tha.
            if (channelPublic != false &&
                text.startsWith("/pair")
            ) {
                // Public channel me dikha code mar do aur
                // pairing yahi roko — warna koi bhi dekh
                // kar malik ban sakta tha.
                // Jawab yaha bheja nahi jata: owner-jaal
                // use rokega aur outbox me atka dega.
                // Chetaavni Jobs/Engine status me dikhti hai.
                settings.rotateDiscordPairCode()
                return true
            }
            // Rok per-sender hai (PairingGuard, Telegram
            // wala hi niyam): ajnabi ki galat koshishon se
            // malik ka darwaza band nahi hoga.
            val code = text.removePrefix("/pair").trim()
            // Edit kiya message pairing nahi karega:
            // shared channel me hamlaawar purana
            // placeholder edit karke malik ke /pair se
            // pehle (purani id) malik ban sakta tha.
            val edited = !message.isNull("edited_timestamp")
            if (!edited && text.startsWith("/pair") &&
                code.isNotBlank() &&
                PairingGuard.tryPair(
                    context, "discord", authorId,
                    code, settings.discordPairCode()
                ) &&
                // Token/channel/code/malik jaanch +
                // likhai + code badalna ek hi taale
                // me: beech me badlav ho toh purani
                // pairing naye par nahi chadhegi.
                settings.pairDiscordIfCurrent(
                    token, channel, code, authorId
                )
            ) {
                send(context, http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.",
                    authorId, gen)
            }
            return true
        }
        if (authorId != owner) return true // ajnabi: chup
        // §409: channel pairing ke baad public ho
        // gaya ho toh malik ke message par bhi turn/
        // jawab nahi — jawab yaad-bhara ho sakta hai
        // aur sabko dikhega. Jaanch 5 minute me
        // taaza hoti hai (neeche). Maloom-na-ho
        // (null) bhi rok hai, pairing wala hi
        // fail-closed niyam: jaanch kabhi safal hi
        // na hui ho ya taazi jaanch fail ho, private
        // pakka hue bina turn nahi chalega. Wajah
        // status line me dikhti hai.
        if (channelPublic != false) {
            lastError =
                "channel private hai ya nahi maloom " +
                    "nahi — jawab roka hai"
            return true
        }
        // §445: seema paar message kata hua turn
        // nahi chalega (§397 wala niyam) — imaandar
        // chhota jawab, cursor phir bhi aage (true;
        // cursor turn se pehle hi badh chuka hai,
        // bhejna fail ho toh bhi loop nahi).
        if (text.length > BoundedRead.MAX_GATEWAY_IN_CHARS) {
            send(context, http, token, channel,
                "Message bahut lamba hai " +
                    "(${BoundedRead.MAX_GATEWAY_IN_CHARS} " +
                    "akshar seema) — chhota karke " +
                    "bhejo, kata hua nahi chalaungi.",
                owner, gen)
            return true
        }
        if (text == "/start" || text == "/help") {
            send(context, http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.",
                owner, gen)
            return true
        }
        return send(
            context, http, token, channel,
            agentAnswer(context, "Discord", text), owner, gen
        )
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail.
     * Discord seema 2000 akshar — lambe jawab tukdo me,
     * pehla fail ruk jata hai (kram nahi tootega).
     */
    private fun send(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        text: String,
        owner: String,
        gen: Long
    ): Boolean {
        // Turn chalte token/channel badal gaya ho toh
        // jawab purane channel me nahi jayega (waha ke
        // baaki sadasya padh sakte the) — khatam maano,
        // jawab chat me hai hi.
        val settings = AssistantApp.from(context).settings
        if (settings.discordBotToken != token ||
            settings.discordChannelId != channel ||
            owner.isBlank() ||
            settings.discordOwnerId != owner ||
            // §409: public channel me jawab/outbox
            // kabhi nahi (turn ke beech khul gaya ho).
            channelPublic == true
        ) {
            return true
        }
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        if (channelPublic == null) {
            // Maloom-na-ho par jawab bhejna fail-open
            // tha; ab outbox me rakho — private pakka
            // hote hi flush bhejega, pakka na ho toh
            // jawab channel me jayega hi nahi.
            lastError =
                "channel private hai ya nahi maloom " +
                    "nahi — jawab roka hai"
            return ReplyOutbox.enqueue(
                context, "discord", channel,
                ReplyOutbox.guardOf(token, channel, owner),
                clean
            )
        }
        val remaining = sendChunks(
            context, http, token, channel, clean, owner, gen
        )
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, lastSendFailKind)
        lastError = "jawab bhejna fail, dobara koshish hogi"
        return ReplyOutbox.enqueue(
            context, "discord", channel,
            ReplyOutbox.guardOf(token, channel, owner), remaining
        )
    }

    /** null = sab gaya, warna bacha hua text. Har tukde
     *  se pehle config jaanch: tukdo ke beech token/
     *  channel badle toh bache tukde purane channel me
     *  nahi jayenge (send() ki shuru wali jaanch akele
     *  kaafi nahi thi). */
    private fun sendChunks(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        clean: String,
        owner: String,
        gen: Long
    ): String? {
        val settings = AssistantApp.from(context).settings
        var start = 0
        while (start < clean.length) {
            // Stop ho gaya ho toh bacha jawab outbox me
            // jayega (send() ka raasta), purane thread se
            // aage nahi bheja jayega.
            if (!gate.isCurrent(gen)) {
                return clean.substring(start)
            }
            if (settings.discordBotToken != token ||
                settings.discordChannelId != channel ||
                owner.isBlank() ||
                settings.discordOwnerId != owner ||
                // §415: flushOutbox send() ko bypass
                // karke seedha yaha aata tha — channel
                // public ho jaye toh outbox ka yaad-
                // bhara jawab public me chala jata tha.
                // Har tukde se pehle yahi jaanch.
                // Maloom-na-ho (null) par bhi bacha
                // jawab outbox me hi rahega, private
                // pakka hone tak nahi jayega.
                channelPublic != false
            ) {
                lastSendFailKind = FailKind.TRANSIENT
                return clean.substring(start)
            }
            val end = BoundedRead.chunkEnd(clean, start, 1900)
            // Mention/embed band: jawab me @everyone ya
            // private link ka preview poore channel ko
            // nahi jayega (flags 4 = embeds suppress).
            val body = JSONObject()
                .put("content", clean.substring(start, end))
                .put(
                    "allowed_mentions",
                    JSONObject().put(
                        "parse", org.json.JSONArray()
                    )
                )
                .put("flags", 4)
            val request = Request.Builder()
                .url("https://discord.com/api/v10/channels/$channel/messages")
                .header("Authorization", "Bot $token")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
            val ok = try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastError = if (response.code == 429) {
                            "rate limit"
                        } else {
                            "HTTP ${response.code}"
                        }
                        // Likhna band (403) / channel gaya
                        // (404) padhne ke safal hone par bhi
                        // pakki galti hai.
                        lastSendFailKind = if (
                            response.code == 401 ||
                            response.code == 403 ||
                            response.code == 404
                        ) {
                            FailKind.AUTH
                        } else {
                            FailKind.TRANSIENT
                        }
                    }
                    response.isSuccessful
                }
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                lastSendFailKind = FailKind.TRANSIENT
                false
            }
            if (!ok) return clean.substring(start)
            start = end
        }
        return null
    }

    /** Outbox ke bache jawab phir bhejo (ek chakkar me 3). */
    private fun flushOutbox(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        gen: Long
    ) {
        try {
            val settings = AssistantApp.from(context).settings
            // Pairing khatam ho chuki ho toh bacha jawab
            // channel me bilkul nahi jayega.
            val owner = settings.discordOwnerId
            if (owner.isBlank()) return
            // §461: channel private pakka na ho toh
            // due() hi mat lo — bina bheje defer
            // attempts jalata tha aur jawab ~5
            // ghante me drop ho jata tha, asal me
            // ek bhi send nahi hua hota tha.
            if (channelPublic != false) return
            val guard =
                ReplyOutbox.guardOf(token, channel, owner)
            var anySent = false
            var anyFailed = false
            val dueEntries =
                ReplyOutbox.due(context, "discord", guard, 3)
            for ((idx, entry) in dueEntries.withIndex()) {
                if (!gate.isCurrent(gen)) {
                    // §409: bachi entry ka lease chhodo,
                    // warna 30 minute due nahi hogi.
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                if (settings.discordBotToken != token ||
                    settings.discordChannelId != channel
                ) {
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                val remaining =
                    sendChunks(
                        context, http, token, channel,
                        entry.text, owner, gen
                    )
                if (remaining == null) {
                    anySent = true
                    ReplyOutbox.remove(
                        context, entry.id, entry.lease
                    )
                } else if (remaining == entry.text &&
                    channelPublic != false
                ) {
                    // §461: beech me channel public/
                    // maloom-na-ho gaya, ek tukda bhi
                    // nahi gaya — defer se attempts
                    // mat jalao, lease chhod kar ruko.
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                } else {
                    anyFailed = true
                    ReplyOutbox.defer(
                        context, entry.id, remaining,
                        entry.lease
                    )
                }
            }
            if (anySent) failWatch.onSendSuccess(context)
            else if (anyFailed) {
                failWatch.onSendFailure(context, lastSendFailKind)
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Channel public/private jaanch (5 minute me ek baar).
     *  Sirf 1-1 DM (type 1) private; group DM (type 3)
     *  me aur log hote hain — private nahi. Guild
     *  channel tab private jab @everyone ko
     *  VIEW_CHANNEL (1024) deny ho aur kisi role ya
     *  sadasya (member overwrite) ko VIEW na mila ho.
     *  Jaanch fail = maloom nahi, pairing/jawab band. */
    private fun checkChannelPublic(
        http: OkHttpClient, token: String,
        channel: String, gen: Long,
        force: Boolean = false,
        exemptMemberId: String = "",
        ownerId: String = ""
    ) {
        val now = System.currentTimeMillis()
        // §409: ghante wali yaad par public-hua
        // channel jawab leta rehta tha — 5 minute.
        if (!force &&
            now - channelCheckedAt < 300_000L
        ) return
        channelCheckedAt = now
        val savedError = lastError
        val savedKind = lastFailKind
        val info = get(http, token, "channels/$channel", gen)
        // Yeh jaanch optional hai — iski galti asal
        // polling ki haalat nahi bigadegi.
        lastError = savedError
        lastFailKind = savedKind
        if (info == null) {
            // §399: fail par ghanta bhar unknown nahi —
            // 5 minute me dobara jaanch. Purani
            // "private" yaad bhi nahi bachegi: taazi
            // jaanch fail = maloom nahi, pairing band.
            channelPublic = null
            channelCheckedAt = now - 240_000L
            return
        }
        channelPublic = try {
            val type = info.optInt("type", -1)
            when {
                type == 1 -> false
                type == 3 -> true
                type < 0 -> null
                else -> {
                    val guildId = info.optString("guild_id", "")
                    val overwrites =
                        info.optJSONArray("permission_overwrites")
                    var everyoneDenied = false
                    var roleCanView = false
                    // §467: VIEW wale role id jama karo —
                    // bot ka managed role leak nahi hai,
                    // faisla roles jaanch ke baad hoga.
                    val viewRoleIds = mutableSetOf<String>()
                    if (overwrites != null && guildId.isNotBlank()) {
                        for (i in 0 until overwrites.length()) {
                            val ow = overwrites.optJSONObject(i)
                                ?: continue
                            if (ow.optString("id", "") == guildId) {
                                val deny = ow.optString("deny", "0")
                                    .toLongOrNull() ?: 0L
                                everyoneDenied =
                                    deny and 1024L != 0L
                            } else if (ow.optInt("type", -1) == 0 ||
                                (ow.optInt("type", -1) == 1 &&
                                    ow.optString("id", "") !=
                                        botUserId &&
                                    ow.optString("id", "") !=
                                        ownerId &&
                                    ow.optString("id", "") !=
                                        exemptMemberId)
                            ) {
                                // §467: malik / /pair bhejne
                                // wale ka member-overwrite
                                // bhi bot jaisa hi chhoota
                                // hai — warna aam private
                                // channel hamesha public.
                                // §399: role ko VIEW mila ho
                                // toh code saare role-sadasyo
                                // ko dikhta hai; kisi sadasya
                                // ko member-overwrite se VIEW
                                // mila ho toh use bhi dikhta
                                // hai — private nahi ginenga.
                                // Bot ka apna overwrite leak
                                // nahi hai, woh chhoota hai.
                                val allow = ow.optString(
                                    "allow", "0"
                                ).toLongOrNull() ?: 0L
                                if (allow and 1024L != 0L) {
                                    if (ow.optInt(
                                            "type", -1
                                        ) == 0
                                    ) {
                                        viewRoleIds.add(
                                            ow.optString(
                                                "id", ""
                                            )
                                        )
                                    } else {
                                        roleCanView = true
                                    }
                                }
                            }
                        }
                    }
                    // §409: Administrator (8) wala role
                    // overwrites ko bypass karta hai —
                    // aisa role ho toh channel asal me
                    // private nahi, chahe overwrites
                    // band dikhein. Roles na milein toh
                    // purana overwrite-natija hi rahega
                    // (pairing par fail-closed jaal
                    // alag hai).
                    var adminRole = false
                    if (guildId.isNotBlank() &&
                        everyoneDenied
                    ) {
                        try {
                            val raw = getRaw(
                                http, token,
                                "guilds/$guildId/roles", gen
                            )
                            val roles = if (raw == null ||
                                jsonTooDeep(raw)
                            ) {
                                null
                            } else {
                                org.json.JSONArray(raw)
                            }
                            if (roles == null) {
                                // §467: VIEW-role hai par
                                // roles mile nahi — managed
                                // (bot) hai ya sabka, pata
                                // nahi: fail-closed public.
                                if (viewRoleIds.isNotEmpty()) {
                                    roleCanView = true
                                }
                            } else {
                                val seenRoleIds =
                                    mutableSetOf<String>()
                                for (i in 0 until
                                    roles.length()) {
                                    val role = roles
                                        .optJSONObject(i)
                                        ?: continue
                                    val roleId = role
                                        .optString("id", "")
                                    if (roleId == guildId) {
                                        continue
                                    }
                                    seenRoleIds.add(roleId)
                                    // §467/§482: sirf apne
                                    // bot ka managed role
                                    // (tags.bot_id == apni
                                    // id) leak nahi. Booster/
                                    // Twitch/YouTube aur dusre
                                    // bot ke managed role
                                    // saikdo sadasyo ke paas
                                    // hote hain — unka VIEW
                                    // public hi hai, warna
                                    // pairing code/jawab
                                    // sabko dikhta tha.
                                    val ownBotRole =
                                        botUserId.isNotBlank() &&
                                            role.optJSONObject(
                                                "tags"
                                            )?.optString(
                                                "bot_id", ""
                                            ) == botUserId
                                    if (roleId in viewRoleIds &&
                                        !ownBotRole
                                    ) {
                                        roleCanView = true
                                    }
                                    val perms = role
                                        .optString(
                                            "permissions", "0"
                                        ).toLongOrNull() ?: 0L
                                    if (perms and 8L != 0L) {
                                        adminRole = true
                                    }
                                }
                                // VIEW-role suchi me hi
                                // nahi mila — pata nahi
                                // kiska hai, fail-closed.
                                if (viewRoleIds.any {
                                        it !in seenRoleIds
                                    }
                                ) {
                                    roleCanView = true
                                }
                            }
                        } catch (ignored: Throwable) {
                            // §476: roles fetch throw
                            // kare (network/parse) toh
                            // bhi fail-closed — pehle
                            // catch khaali tha, galat
                            // "private" faisla 5 minute
                            // cache reh kar jawab/pair
                            // code public channel me
                            // leak kar sakta tha.
                            if (viewRoleIds.isNotEmpty()) {
                                roleCanView = true
                            }
                            adminRole = true
                        }
                        lastError = savedError
                        lastFailKind = savedKind
                    }
                    !everyoneDenied || roleCanView ||
                        adminRole
                }
            }
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun get(
        http: OkHttpClient, token: String, path: String, gen: Long
    ): JSONObject? {
        val raw = getRaw(http, token, path, gen) ?: return null
        if (jsonTooDeep(raw)) return null
        return try {
            JSONObject(raw)
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun getRaw(
        http: OkHttpClient, token: String, path: String, gen: Long
    ): String? {
        val request = Request.Builder()
            .url("https://discord.com/api/v10/$path")
            .header("Authorization", "Bot $token")
            .get()
            .build()
        val call = http.newCall(request)
        gate.register(call, gen)
        try {
        call.execute().use { response ->
            if (response.code == 429) {
                // Rate limit: Discord jitna kahe utna ruko.
                val retry = try {
                    val retryText =
                        BoundedRead.text(response.body, 65_536)
                    if (jsonTooDeep(retryText)) {
                        throw IllegalArgumentException()
                    }
                    JSONObject(retryText)
                        .optDouble("retry_after", 5.0)
                } catch (ignored: Throwable) {
                    5.0
                }
                lastError = "rate limit"
                lastFailKind = FailKind.TRANSIENT
                gate.sleepUnlessStopped(
                    gen,
                    (retry * 1000).toLong()
                        .coerceIn(1_000L, 60_000L)
                )
                return null
            }
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                // 401 token galat, 403 pahunch nahi,
                // 404 channel galat — khud theek nahi honge.
                lastFailKind = if (response.code == 401 ||
                    response.code == 403 || response.code == 404
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            return BoundedRead.text(response.body, 4_000_000)
        }
        } finally {
            gate.unregister(call)
        }
    }
}

object SlackGateway {

    private val gate = GatewayPollGate()
    @Volatile private var lastError: String = ""
    @Volatile private var lastFailKind: FailKind = FailKind.TRANSIENT
    @Volatile private var botUserId: String = ""
    @Volatile private var channelPublic: Boolean? = null
    @Volatile private var channelCheckedAt = 0L
    private val failWatch = GatewayFailWatch("Slack")
    @Volatile private var lastSendFailKind: FailKind =
        FailKind.TRANSIENT

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        // Asal haalat ek pal me pakdo (Telegram wala hi
        // niyam): permit purane turn ke paas ho toh
        // polling ruki hai, status "chalu" nahi bolega.
        val state = gate.state()
        val base = when {
            settings.slackBotToken.isBlank() ||
                settings.slackChannelId.isBlank() ->
                "Slack: band (Settings me token + channel id dalo)"
            state == GatewayPollState.WAITING_OLD -> {
                val pending = ReplyOutbox.pendingCount(context, "slack")
                "Slack: intezaar me hai — purana kaam " +
                    "khatam hote hi shuru hoga" +
                    if (pending > 0) {
                        ", $pending jawab bhejna baki hai"
                    } else {
                        ""
                    }
            }
            state == GatewayPollState.FINISHING ->
                "Slack: band hai — purana kaam khatam " +
                    "ho raha hai, naya message nahi uthega"
            failWatch.isFailing() ->
                "Slack: atka hai ($lastError)"
            failWatch.isSendFailing() ->
                "Slack: jawab bhejna atka hai"
            settings.slackOwnerId.isBlank() ->
                "Slack: token hai, pairing baki hai"
            state == GatewayPollState.POLLING -> {
                val pending = ReplyOutbox.pendingCount(context, "slack")
                if (pending > 0) {
                    "Slack: chalu, $pending jawab bhejna baki hai"
                } else {
                    "Slack: chalu, malik juda hai"
                }
            }
            state == GatewayPollState.STARTING ->
                "Slack: shuru ho raha hai"
            lastError.isNotBlank() ->
                "Slack: band hai ($lastError) — " +
                    "service phir uthayegi"
            else ->
                "Slack: band hai — service uthne par chalu hoga"
        }
        base + when (channelPublic) {
            true ->
                " ⚠ channel public hai — jawab roke gaye hain," +
                    " private channel ya DM use karo"
            null ->
                " ⚠ channel private hai ya nahi maloom nahi —" +
                    " pairing aur jawab band hain, private" +
                    " channel/DM" +
                    " aur sahi scope jaancho"
            else -> ""
        }
    } catch (ignored: Throwable) {
        "Slack: haal maloom nahi"
    }

    fun start(context: Context) {
        val gen = gate.claim() ?: return
        val appContext = context.applicationContext
        try {
            Thread {
                var acquired = false
                try {
                    acquired = gate.acquire(gen)
                    if (acquired && gate.isCurrent(gen)) {
                        pollLoop(appContext, gen)
                    }
                } catch (error: Throwable) {
                    // Stop ke baad purane thread ki galti
                    // crash nahi hai.
                    if (gate.isCurrent(gen)) {
                        CrashRecorder.record(
                            appContext, "SlackGateway", error
                        )
                    }
                } finally {
                    if (acquired) gate.release(gen)
                    gate.finish(gen)
                }
            }.apply { isDaemon = true; name = "slack-gateway"; start() }
        } catch (ignored: Throwable) {
            // Thread na uthe toh daawa kholo — warna running
            // hamesha true rehta aur rakhwala darwaza kabhi
            // dobara utha hi nahi pata tha.
            gate.finish(gen)
        }
    }

    /**
     * Darwaza asal me band karo: naya chakkar/message
     * nahi uthega, atki fetch cancel hogi, neend jaldi
     * tootegi. Chalta turn/jawab nahi katega — woh khatm
     * hokar cursor/outbox pakka karke thread niklega.
     * Stop ke baad start() phir chalega (permit purane
     * thread ke nikalne tak naye ko roke rakhega).
     */
    fun stop() {
        try {
            gate.stop()
        } catch (ignored: Throwable) {
        }
    }

    private fun pollLoop(context: Context, gen: Long) {
        val settings = AssistantApp.from(context).settings
        val http = newHttp()
        var backoffMs = 2_000L
        while (gate.isCurrent(gen)) {
            try {
                val token = settings.slackBotToken
                val channel = settings.slackChannelId
                if (token.isBlank() || channel.isBlank()) {
                    failWatch.onSuccess()
                    failWatch.onSendReset()
                    lastError = ""
                    if (!gate.sleepUnlessStopped(gen, 15_000L)) {
                        return
                    }
                    continue
                }
                if (failWatch.onConfig(token + "|" + channel)) {
                    backoffMs = 2_000L
                    botUserId = ""
                    channelPublic = null
                    channelCheckedAt = 0L
                }
                if (botUserId.isBlank()) {
                    val me = call(http, token, "auth.test", JSONObject(), gen)
                    botUserId = me?.optString("user_id", "") ?: ""
                }
                checkChannelPublic(http, token, channel, gen)
                flushOutbox(context, http, token, channel, gen)
                if (!gate.isCurrent(gen)) return
                lastFailKind = FailKind.TRANSIENT
                val last = settings.slackLastTs
                // Discord wala hi niyam: khaali channel ki
                // pehli jaanch ke baad aaya message naya hai.
                val baselineDone = settings.slackBaselineDone
                // limit=20 par 20-se-zyada naye message kho jate
                // the. Ab 100 ke panne next_cursor se peeche tak
                // (adhiktam 10 panne = 1000; usse bada backlog ho
                // toh beech ka hissa chhoot sakta hai).
                val collected = mutableListOf<JSONObject>()
                var cursor: String? = null
                var fetchFailed = false
                var pages = 0
                while (pages < 10 && gate.isCurrent(gen)) {
                    val params = JSONObject()
                        .put("channel", channel)
                        .put("limit", 100)
                    if (last.isNotBlank()) {
                        params.put("oldest", last).put("inclusive", false)
                    }
                    if (cursor != null) params.put("cursor", cursor)
                    val result = call(
                        http, token, "conversations.history",
                        params, gen
                    )
                    if (result == null) {
                        fetchFailed = true
                        break
                    }
                    val batch = result.optJSONArray("messages")
                    if (batch != null) {
                        for (i in 0 until batch.length()) {
                            batch.optJSONObject(i)?.let { collected.add(it) }
                        }
                    }
                    pages++
                    if ((last.isBlank() && !baselineDone) ||
                        !result.optBoolean("has_more", false)
                    ) {
                        break
                    }
                    cursor = result.optJSONObject("response_metadata")
                        ?.optString("next_cursor", "")
                        ?.takeIf { it.isNotBlank() } ?: break
                }
                if (fetchFailed) {
                    // Aadha backlog nahi chalega — cursor kud kar
                    // bache message kho dega. Poora dobara, backoff.
                    // Fetch cancel stop se hui ho toh yeh
                    // fail nahi hai — nayi peedhi ki haalat
                    // purana thread nahi bigadega.
                    if (!gate.isCurrent(gen)) return
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    failWatch.onFailure(context, lastFailKind)
                    if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                        return
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                if (!gate.isCurrent(gen)) return
                backoffMs = 2_000L
                lastError = ""
                failWatch.onSuccess()
                val sorted = collected
                    .distinctBy { it.optString("ts", "") }
                    .sortedBy { it.optString("ts", "").toDoubleOrNull() ?: 0.0 }
                if (last.isBlank() && !baselineDone) {
                    // Pehli baar purani baat chhodo, sirf
                    // nishan lagao; channel khaali ho toh
                    // jaanch ka nishan hi kaafi hai taaki
                    // pehla "/pair CODE" gayab na ho.
                    // Discord wala hi niyam: nishan sirf
                    // asal ts par, warna cursor zehreela.
                    val baselineTs =
                        sorted.lastOrNull {
                            validSlackTs(it.optString("ts", ""))
                        }?.optString("ts", "") ?: ""
                    // Discord wala hi niyam: fetch chalte
                    // token/channel badla ho toh purana
                    // nishan Settings ke reset ko nahi
                    // kuchlega.
                    val configCurrent =
                        settings.slackBotToken == token &&
                            settings.slackChannelId == channel
                    if (configCurrent &&
                        baselineTs.isNotBlank()) {
                        settings.slackLastTs = baselineTs
                    }
                    // Discord wala hi niyam: kharab-ts
                    // wale message bina turn chhutte hain,
                    // isliye jaanch ka nishan hamesha
                    // lagega, purani baat dohra nahi
                    // chalegi.
                    if (configCurrent) {
                        settings.slackBaselineDone = true
                    }
                } else {
                    for (message in sorted) {
                        // Stop ke baad naya message/turn
                        // nahi uthega; bache message
                        // cursor na badhne se restart par
                        // phir aayenge, khoyenge nahi.
                        if (!gate.isCurrent(gen)) return
                        // Kharab ts: turn bhi nahi, cursor
                        // bhi nahi (validSlackTs wali wajah).
                        if (!validSlackTs(
                                message.optString("ts", "")
                            )
                        ) {
                            continue
                        }
                        // Discord wala hi niyam: cursor
                        // turn se PEHLE pakka, warna jawab
                        // bhejna + outbox dono fail hone
                        // par wahi message har 6 second me
                        // poora agent turn dobara chalata
                        // tha. Ab har message ek hi baar.
                        val startedTs =
                            message.optString("ts", "")
                        if (startedTs.isNotBlank()) {
                            settings.setSlackCursorIfCurrent(
                                token, channel, startedTs
                            )
                        }
                        var consumed = true
                        try {
                            consumed = handle(
                                context, http, token, channel,
                                message, gen
                            )
                        } catch (error: Throwable) {
                            CrashRecorder.record(
                                context, "SlackGateway.handle", error
                            )
                        }
                        if (consumed) {
                            val mts = message.optString("ts", "")
                            if (mts.isNotBlank()) {
                                settings.setSlackCursorIfCurrent(
                                    token, channel, mts
                                )
                            }
                        } else {
                            lastError = "jawab bhejna/rakhna fail"
                            break
                        }
                    }
                }
                if (!gate.sleepUnlessStopped(gen, 6_000L)) {
                    return
                }
            } catch (error: Throwable) {
                // Stop se cancel hui fetch yaha girti hai —
                // woh fail/crash nahi, chup-chaap niklo.
                if (!gate.isCurrent(gen)) return
                lastError = error.javaClass.simpleName
                if (error !is InterruptedException) {
                    failWatch.onFailure(context, FailKind.TRANSIENT)
                }
                if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                    return
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    /** true = khatam (cursor aage); false = jawab bhejna
     *  aur outbox me rakhna dono fail, cursor ruke. */
    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject,
        gen: Long
    ): Boolean {
        // Bot ke apne aur system message chhodo.
        if (message.has("bot_id")) return true
        if (message.optString("subtype", "").isNotBlank()) return true
        val userId = message.optString("user", "")
        if (userId.isBlank() || userId == botUserId) return true
        // §445: Discord wala hi niyam — poora text,
        // seema jaanch malik pakka hone ke baad.
        val text = message.optString("text", "").trim()
        if (text.isBlank()) return true
        // §409: Discord wala hi backlog jaal —
        // 24 ghante se purana message execute nahi.
        val stampSec = message.optString("ts", "")
            .toDoubleOrNull() ?: 0.0
        if (stampSec > 0.0 &&
            System.currentTimeMillis() / 1000.0 -
            stampSec > 86_400.0
        ) {
            return true
        }

        val settings = AssistantApp.from(context).settings
        // Discord wala hi niyam: config badla ho toh
        // purane channel ka turn/pairing-koshish nahi.
        if (settings.slackBotToken != token ||
            settings.slackChannelId != channel
        ) {
            return true
        }
        val owner = settings.slackOwnerId
        if (owner.isBlank()) {
            // Discord wala hi niyam: /pair par taazi
            // jaanch, purani yaad nahi chalegi.
            if (text.startsWith("/pair")) {
                checkChannelPublic(
                    http, token, channel, gen, force = true
                )
            }
            if (channelPublic != false &&
                text.startsWith("/pair")
            ) {
                settings.rotateSlackPairCode()
                return true
            }
            // Rok per-sender hai (PairingGuard, Telegram
            // wala hi niyam): ajnabi ki galat koshishon se
            // malik ka darwaza band nahi hoga.
            val code = text.removePrefix("/pair").trim()
            // Discord wala hi jaal: edit kiya message
            // pairing nahi karega (purani ts pehle aati
            // hai, code channel me dikh hi jata hai).
            val edited = message.has("edited")
            if (!edited && text.startsWith("/pair") &&
                code.isNotBlank() &&
                PairingGuard.tryPair(
                    context, "slack", userId,
                    code, settings.slackPairCode()
                ) &&
                // Token/channel/code/malik jaanch +
                // likhai + code badalna ek hi taale me.
                settings.pairSlackIfCurrent(
                    token, channel, code, userId
                )
            ) {
                send(context, http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.",
                    userId, gen)
            }
            return true
        }
        if (userId != owner) return true // ajnabi: chup
        // §415: Discord wala hi niyam — pairing DM
        // me hui ho aur baad me channel public/
        // group ki daal di jaye toh malik ke message
        // par bhi turn/jawab nahi (jawab sabko
        // dikhega). Pehle Slack par yeh jaanch thi
        // hi nahi. Maloom-na-ho (null) bhi rok hai,
        // pairing wala hi fail-closed niyam: private
        // pakka hue bina turn nahi chalega. Wajah
        // status line me dikhti hai.
        if (channelPublic != false) {
            lastError =
                "channel private hai ya nahi maloom " +
                    "nahi — jawab roka hai"
            return true
        }
        // §445: Discord wala hi niyam — seema paar
        // message kata hua turn nahi chalega, imaandar
        // chhota jawab, cursor phir bhi aage (true;
        // cursor turn se pehle hi badh chuka hai,
        // bhejna fail ho toh bhi loop nahi).
        if (text.length > BoundedRead.MAX_GATEWAY_IN_CHARS) {
            send(context, http, token, channel,
                "Message bahut lamba hai " +
                    "(${BoundedRead.MAX_GATEWAY_IN_CHARS} " +
                    "akshar seema) — chhota karke " +
                    "bhejo, kata hua nahi chalaungi.",
                owner, gen)
            return true
        }
        if (text == "/start" || text == "/help") {
            send(context, http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.",
                owner, gen)
            return true
        }
        return send(
            context, http, token, channel,
            agentAnswer(context, "Slack", text), owner, gen
        )
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail.
     * Tukde kram se, pehla fail ruk jata hai.
     */
    private fun send(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        text: String,
        owner: String,
        gen: Long
    ): Boolean {
        // Discord wala hi niyam: turn chalte token/
        // channel badla ho toh jawab purane channel
        // me nahi jayega — khatam maano.
        val settings = AssistantApp.from(context).settings
        if (settings.slackBotToken != token ||
            settings.slackChannelId != channel ||
            owner.isBlank() ||
            settings.slackOwnerId != owner ||
            // §415: public/group channel me jawab/
            // outbox kabhi nahi (Discord wala niyam).
            channelPublic == true
        ) {
            return true
        }
        // <!channel>/<!here>/<@ID> poore channel ko
        // ping karte hain — jawab me aaye toh sirf
        // text bankar jayein, ping bankar nahi.
        val clean = BoundedRead.gatewayText(
            text.ifBlank { "(khaali jawab)" }
        ).replace(
            Regex("<([!@][^>]{0,80})>"), "&lt;$1&gt;"
        )
        if (channelPublic == null) {
            // Discord wala hi niyam: maloom-na-ho par
            // jawab outbox me, private pakka hote hi
            // flush bhejega.
            lastError =
                "channel private hai ya nahi maloom " +
                    "nahi — jawab roka hai"
            return ReplyOutbox.enqueue(
                context, "slack", channel,
                ReplyOutbox.guardOf(token, channel, owner),
                clean
            )
        }
        val remaining = sendChunks(
            context, http, token, channel, clean, owner, gen
        )
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, lastSendFailKind)
        lastError = "jawab bhejna fail, dobara koshish hogi"
        return ReplyOutbox.enqueue(
            context, "slack", channel,
            ReplyOutbox.guardOf(token, channel, owner), remaining
        )
    }

    /** null = sab gaya, warna bacha hua text. Har tukde
     *  se pehle config jaanch (Discord wala hi niyam). */
    private fun sendChunks(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        clean: String,
        owner: String,
        gen: Long
    ): String? {
        val settings = AssistantApp.from(context).settings
        var start = 0
        while (start < clean.length) {
            // Discord wala hi niyam: stop par bacha jawab
            // outbox me, purane thread se aage nahi.
            if (!gate.isCurrent(gen)) {
                return clean.substring(start)
            }
            if (settings.slackBotToken != token ||
                settings.slackChannelId != channel ||
                owner.isBlank() ||
                settings.slackOwnerId != owner ||
                // §415: flushOutbox send() bypass
                // karta tha — har tukde par jaanch,
                // warna outbox jawab public channel
                // me leak hota tha. Maloom-na-ho
                // (null) par bhi bacha jawab outbox
                // me hi rahega (Discord wala niyam).
                channelPublic != false
            ) {
                lastSendFailKind = FailKind.TRANSIENT
                return clean.substring(start)
            }
            val end = BoundedRead.chunkEnd(clean, start, 3500)
            val ok = try {
                val sent = call(
                    http, token, "chat.postMessage",
                    JSONObject()
                        .put("channel", channel)
                        .put("text", clean.substring(start, end))
                        // Link preview band (Discord flags
                        // wala hi niyam); mention wala
                        // hissa neeche escape hota hai.
                        .put("unfurl_links", false)
                        .put("unfurl_media", false)
                ) != null
                // call() ne galti ki kism pehchan li hai
                // (not_in_channel aadi = pakki) — fetch ki
                // safalta use mitane se pehle yahi pakdo.
                if (!sent) lastSendFailKind = lastFailKind
                sent
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                lastSendFailKind = FailKind.TRANSIENT
                false
            }
            if (!ok) return clean.substring(start)
            start = end
        }
        return null
    }

    /** Outbox ke bache jawab phir bhejo (ek chakkar me 3). */
    private fun flushOutbox(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        gen: Long
    ) {
        try {
            val settings = AssistantApp.from(context).settings
            // Pairing khatam ho chuki ho toh bacha jawab
            // channel me bilkul nahi jayega.
            val owner = settings.slackOwnerId
            if (owner.isBlank()) return
            // §461: Discord wala hi niyam — channel
            // private pakka na ho toh due() nahi,
            // bina bheje attempts nahi jalenge.
            if (channelPublic != false) return
            val guard =
                ReplyOutbox.guardOf(token, channel, owner)
            var anySent = false
            var anyFailed = false
            val dueEntries =
                ReplyOutbox.due(context, "slack", guard, 3)
            for ((idx, entry) in dueEntries.withIndex()) {
                if (!gate.isCurrent(gen)) {
                    // §409: bachi entry ka lease chhodo,
                    // warna 30 minute due nahi hogi.
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                if (settings.slackBotToken != token ||
                    settings.slackChannelId != channel
                ) {
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                val remaining =
                    sendChunks(
                        context, http, token, channel,
                        entry.text, owner, gen
                    )
                if (remaining == null) {
                    anySent = true
                    ReplyOutbox.remove(
                        context, entry.id, entry.lease
                    )
                } else if (remaining == entry.text &&
                    channelPublic != false
                ) {
                    // §461: beech me channel public/
                    // maloom-na-ho gaya, ek tukda bhi
                    // nahi gaya — defer se attempts
                    // mat jalao, lease chhod kar ruko.
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                } else {
                    anyFailed = true
                    ReplyOutbox.defer(
                        context, entry.id, remaining,
                        entry.lease
                    )
                }
            }
            if (anySent) failWatch.onSendSuccess(context)
            else if (anyFailed) {
                failWatch.onSendFailure(context, lastSendFailKind)
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Channel public/private jaanch (5 minute me ek baar).
     *  Sirf is_im (1-1 DM) private hai: is_private
     *  channel aur is_mpim group DM me aur sadasya
     *  hote hain, code/jawab unhe bhi dikhta hai.
     *  Scope na ho toh jaanch fail = maloom nahi,
     *  pairing/jawab band (Discord wala niyam). */
    private fun checkChannelPublic(
        http: OkHttpClient, token: String,
        channel: String, gen: Long,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force &&
            now - channelCheckedAt < 300_000L
        ) return
        channelCheckedAt = now
        val savedError = lastError
        val savedKind = lastFailKind
        val info = call(
            http, token, "conversations.info",
            JSONObject().put("channel", channel), gen
        )
        lastError = savedError
        lastFailKind = savedKind
        val ch = info?.optJSONObject("channel")
        if (ch == null) {
            // Discord wala hi niyam: fail = maloom
            // nahi, purani private yaad nahi bachegi.
            channelPublic = null
            channelCheckedAt = now - 240_000L
            return
        }
        channelPublic =
            !ch.optBoolean("is_im", false)
    }

    /** Slack Web API — token sirf header me, URL me kabhi nahi. */
    private fun call(
        http: OkHttpClient, token: String, method: String,
        body: JSONObject, pollGen: Long? = null
    ): JSONObject? {
        val request = Request.Builder()
            .url("https://slack.com/api/$method")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = http.newCall(request)
        // Sirf poll/fetch call stop par cancel hogi;
        // chat.postMessage (jawab) kabhi nahi.
        if (pollGen != null) gate.register(call, pollGen)
        try {
        call.execute().use { response ->
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                lastFailKind = if (response.code == 401 ||
                    response.code == 403
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            val parsed = try {
                val slackText =
                    BoundedRead.text(response.body, 4_000_000)
                if (jsonTooDeep(slackText)) {
                    throw IllegalArgumentException()
                }
                JSONObject(slackText)
            } catch (ignored: Throwable) {
                return null
            }
            if (!parsed.optBoolean("ok", false)) {
                // Server ki di galti status line me dikhti
                // hai — seema-band rakho, poora jawab waha
                // kabhi nahi aayega.
                lastError = parsed.optString("error", "API mana")
                    .take(64)
                // Token/channel wali galti khud theek nahi
                // hogi; ratelimited aadi pal-bhar ki hai.
                lastFailKind = if (lastError in setOf(
                        "invalid_auth", "not_authed",
                        "token_revoked", "account_inactive",
                        "channel_not_found", "not_in_channel",
                        "missing_scope", "is_archived"
                    )
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            return parsed
        }
        } finally {
            if (pollGen != null) gate.unregister(call)
        }
    }
}
