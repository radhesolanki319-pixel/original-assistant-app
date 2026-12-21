package com.radhe.assistant.gateway

import com.radhe.assistant.providers.jsonTooDeep

import com.radhe.assistant.core.BoundedRead
import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * WhatsApp darwaza (Phase 6 bacha hissa) — Cloud API webhook.
 *
 * Imaandar seema: Meta ka webhook seedha phone tak nahi aata.
 * Yeh receiver gateway (127.0.0.1:8643/whatsapp/webhook) par
 * hai; beech me ek HTTPS tunnel/relay lagega jo Meta ki request
 * yaha bheje. Tunnel user apni pasand se lagayega — app khud
 * bahar ka darwaza nahi kholti.
 *
 * Suraksha niyam (baaki darwazon wale hi):
 * - Verify token mile tabhi Meta ki jaanch (hub.challenge) pass.
 * - App secret lazmi hai: bina secret ke signature jaanch
 *   ho hi nahi sakti aur "from" number sirf body ka ek
 *   field hai — koi bhi malik ka number likh kar nakli
 *   message bhej sakta tha. Secret na ho toh darwaza band.
 * - Sirf malik ka number (Settings me dala hua). Baaki sab
 *   chup-chaap ignore — ajnabi ko jawab hi nahi.
 * - Ek webhook me aaye saare malik-message ek-ek karke
 *   chalte hain (pehle sirf pehla uth ta tha, baaki kho
 *   jate the; ajnabi pehle ho toh malik wala bhi kho jata).
 * - Message id se dohra rok: chalte kaam ka daawa memory
 *   me, pura hone par aakhri 500 id ke hash yaad me —
 *   process beech me mare toh Meta ka dohra message phir
 *   chal sakega. Sirf 30 yaad rakhne par 31ve message ke
 *   baad purana signed webhook dobara chala kar wahi
 *   kaam phir karwaya ja sakta tha (replay). Bina-id wala
 *   message bhi number+samay+text ke hash se rukta hai,
 *   aur hafta-bhar purana timestamp wala message mana
 *   hai — pakda hua purana webhook hamesha nahi chalega.
 * - Meta ko turant jawab; agent turn peeche chalta hai.
 *   Setting adhoori ho (token/phone id/malik number) toh
 *   agent chalaye bina 503 — Meta dobara bhejega, jawab
 *   khoyega nahi. Status/ajnabi par hamesha 200.
 * - Khatarnak tool peeche anumati handler na hone se mana.
 * - Token sirf Authorization header me, URL me kabhi nahi.
 */
object WhatsAppGateway {

    // Bhejne ki streak: aana (webhook signature) aur
    // jaana (token) alag hain — token band ho toh aana
    // chalta rehta, jawab chup-chaap atakta tha.
    private val failWatch = GatewayFailWatch("WhatsApp")

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        // Webhook local gateway server par aata hai —
        // server band/uth raha ho toh setting puri hone
        // par bhi "taiyaar" jhooth hai.
        val serverWord = GatewayServer.statusWord()
        when {
            settings.whatsappToken.isBlank() ->
                "WhatsApp: band (token Settings me dalo)"
            settings.whatsappOwnerNumber.isBlank() ->
                "WhatsApp: malik ka number baki hai"
            settings.whatsappPhoneNumberId.isBlank() ->
                "WhatsApp: phone number id baki hai"
            settings.whatsappAppSecret.isBlank() ->
                "WhatsApp: band (app secret Settings me dalo — " +
                    "bina uske nakli message aa sakta hai)"
            serverWord == "shuru ho raha hai" ->
                "WhatsApp: local darwaza shuru ho raha hai — " +
                    "webhook uske baad chalega"
            serverWord != "chal raha hai" ->
                "WhatsApp: local darwaza band hai — " +
                    "service uthne par webhook chalega"
            failWatch.isSendFailing() ->
                "WhatsApp: jawab bhejna atka hai"
            else -> {
                val pending = ReplyOutbox.pendingCount(context, "whatsapp")
                if (pending > 0) {
                    "WhatsApp: taiyaar, $pending jawab bhejna baki hai"
                } else {
                    "WhatsApp: taiyaar (tunnel se webhook jodo)"
                }
            }
        }
    } catch (ignored: Throwable) {
        "WhatsApp: haal nahi mila"
    }

    /**
     * Meta ki pehli jaanch: GET ?hub.mode=subscribe&
     * hub.verify_token=...&hub.challenge=...
     * Sahi ho toh challenge wapas, warna null.
     */
    fun verifyChallenge(context: Context, query: String): String? {
        return try {
            val params = parseQuery(query)
            if (params["hub.mode"] != "subscribe") return null
            val expected = AssistantApp.from(context)
                .settings.whatsappVerifyToken()
            val given = params["hub.verify_token"] ?: return null
            // Khaali expected par khaali given match
            // nahi hoga (vault fail haalat) (§397).
            if (expected.isBlank() || given.isBlank()) return null
            if (!java.security.MessageDigest.isEqual(
                    given.toByteArray(StandardCharsets.UTF_8),
                    expected.toByteArray(StandardCharsets.UTF_8)
                )
            ) {
                return null
            }
            params["hub.challenge"]?.takeIf { it.isNotBlank() }
        } catch (ignored: Throwable) {
            null
        }
    }

    /**
     * Webhook POST. Turant lautta hai, asal kaam peeche ke
     * thread par. Natija HTTP ank hai: 200 = mil gaya
     * (status/ajnabi bhi yahi — unpar Meta ko dobara
     * bhejne ko nahi kehna), 403 = signature galat,
     * 503 = setting adhoori ya scan seema paar, Meta
     * dobara bheje toh message khoyega nahi.
     */
    fun onWebhook(
        context: Context,
        body: String,
        signatureHeader: String
    ): Int {
        val appContext = context.applicationContext
        return try {
            val settings = AssistantApp.from(appContext).settings
            val secret = settings.whatsappAppSecret
            // Secret na ho toh signature jaanch mumkin nahi
            // aur "from" sirf body ka field hai — nakli
            // malik-message ka darwaza band rakho.
            if (secret.isBlank() ||
                !signatureOk(secret, body, signatureHeader)
            ) {
                return 403
            }
            flushOutboxAsync(appContext)
            val owner = settings.whatsappOwnerNumber
            if (owner.isBlank()) {
                // Malik number hi nahi dala: text message
                // aaya ho toh 200 dekar use hamesha ke liye
                // mat khao — 503 par Meta dobara bhejega,
                // tab tak number dal jaye toh jawab jayega.
                // Sirf status wali khabar par 200 hi sahi.
                if (!hasTextMessage(body)) return 200
                bellIncompleteConfig(appContext)
                return 503
            }
            // Malik ka filter scan ke andar hi: pehle kul 20
            // (ajnabi samet) uthakar baad me filter karne se
            // 21va malik-message chup-chaap kho jata tha aur
            // Meta ko 200 milne se dobara bhi nahi aata tha.
            // Ab malik ke saare message uthte hain (body
            // pehle hi 200KB band hai, aur signature+malik
            // jaanch ke baad bheed sirf malik ki apni ho
            // sakti hai); kul scan ki seema ajnabi bheed
            // par ab bhi hai.
            val (mine, truncated) = parseIncoming(
                body, owner, settings.whatsappPhoneNumberId
            )
            if (mine.isEmpty()) {
                // Ajnabi/status: chup ignore. §467:
                // scan kata ho tab bhi 503 nahi — Meta
                // wahi payload dobara bhejega aur scan
                // wahi jagah katega, peeche wala
                // message kabhi aage nahi badhega;
                // sirf retry loop banta tha.
                return 200
            }
            // Jawab ja hi nahi sakta (token khaali ya phone
            // id ka aakar galat) toh daawa/agent chalana
            // bekaar hai: pehle agent chalta, bhejna fail
            // hota, aur 200 mil chuka hone se Meta dobara
            // bhi nahi bhejta tha — jawab hamesha ke liye
            // kho jata tha. Ab pehle jaanch, adhoori
            // setting par 503 (Meta dobara bhejega) aur
            // bell par imaandar khabar.
            val token = settings.whatsappToken
            val phoneId = settings.whatsappPhoneNumberId
            if (token.isBlank() ||
                !phoneId.matches(Regex("[0-9]{5,20}"))
            ) {
                bellIncompleteConfig(appContext)
                return 503
            }
            // Ek saath seema-band batch thread: pehle har
            // webhook apna thread khada karta tha — signed
            // bheed (Meta dobara-bhejna / tunnel) hazaaron
            // thread kataar me khade kar sakti thi, har ek
            // 10-minute turn ke intezaar me. Jagah na ho
            // toh daawa kiye bina 503 — Meta dobara bhejega.
            if (!batchSlots.tryAcquire()) return 503
            var slotHeld = true
            try {
            // Dohra rok: pura hue id yaad me hain, chalte hue
            // ka daawa memory me. Daawa pehle (dohra webhook
            // beech me aaye toh dusra turn nahi), pakki yaad
            // handle ke BAAD (process beech me mare toh Meta
            // ka dohra message khoya nahi jayega).
            val claimed = synchronized(claimLock) {
                val done = recentIds(settings).toSet()
                val seen = mutableSetOf<String>()
                // Nishan hash me rakha jata hai (500 tak
                // jagah bhi kam lagti hai). Purani asal-id
                // wali yaad bhi jaanch me hai taaki badlav
                // ke turant baad purana message na chale.
                // Bina-id wala message pehle har baar naya
                // maana jata tha — ab uska bhi nishan hai.
                val picked = mine.filter {
                    val key = dedupeKey(it)
                    key !in done && it.id !in done &&
                        key !in claimedIds && seen.add(key)
                }
                // Ek batch me seema-band message: 200KB body
                // me hazaar chhote message aa sakte the aur
                // ek thread unhe ghanton chalata rehta.
                // Baaki daawa kiye bina chhodo, 503 par Meta
                // dobara bhejega aur woh agle batch me aayenge.
                val batch = picked.take(MAX_BATCH_MESSAGES)
                batch.forEach { claimedIds.add(dedupeKey(it)) }
                batch to (picked.size > batch.size)
            }
            val (fresh, batchTruncated) = claimed
            if (fresh.isEmpty()) {
                // §467: scan kata ho par jo mil sakta
                // tha sab dohra-rok me hai — Meta wahi
                // payload dobara bhejega, scan kram
                // pakka hai, kataav wahi jagah hoga:
                // 503 sirf retry loop banata tha aur
                // peeche wala message phir bhi kabhi
                // nahi milta tha. 200 dekar loop todo
                // (batchTruncated wala raasta dedupe
                // se aage badhta hai, yeh nahi).
                return 200
            }
            try {
            Thread {
              try {
                for (incoming in fresh) {
                    var handled = false
                    try {
                        // Id tabhi yaad hoga jab jawab gaya
                        // ho ya outbox me pakka rakha gaya ho;
                        // dono fail ho toh Meta ka dobara
                        // message phir chal sakega (jawab
                        // khoyega nahi).
                        handled = handleMessage(
                            appContext, incoming.text, incoming.from,
                            token, phoneId, owner
                        )
                    } catch (error: Throwable) {
                        CrashRecorder.record(
                            appContext, "WhatsAppGateway.handle", error
                        )
                    } finally {
                        synchronized(claimLock) {
                            claimedIds.remove(dedupeKey(incoming))
                            if (handled) {
                                // Yaad likhai gire toh batch ke
                                // bache message aur unke daawe
                                // atke rehte the — galti yahi
                                // niglo, dohra-rok ka bacha
                                // hissa Meta ke dobara par hai.
                                try {
                                    rememberId(
                                        settings, dedupeKey(incoming)
                                    )
                                } catch (ignored: Throwable) {
                                }
                            }
                        }
                    }
                }
              } finally {
                batchSlots.release()
              }
            }.apply { isDaemon = true; start() }
            } catch (ignored: Throwable) {
                // Thread na uthe toh daawa kholo — pehle
                // claimedIds me nishan hamesha ke liye atka
                // rehta tha aur Meta ka dobara message bhi
                // dohra samajh kar kho jata tha.
                synchronized(claimLock) {
                    fresh.forEach {
                        claimedIds.remove(dedupeKey(it))
                    }
                }
                return 503
            }
            slotHeld = false
            // Scan/batch seema paar hui ho toh peeche chhupa
            // malik-message dobara mangao; jo chal chuke
            // hain woh dohra-rok se phir nahi chalenge.
            if (truncated || batchTruncated) 503 else 200
            } finally {
                if (slotHeld) batchSlots.release()
            }
        } catch (ignored: Throwable) {
            200 // kharab body par bhi Meta ko atkao mat
        }
    }

    /** Adhoori WhatsApp setting ki bell khabar (din me
     *  ek baar) — message dobara aayega, par setting
     *  theek karna user ke haath me hai. */
    private fun bellIncompleteConfig(context: Context) {
        try {
            com.radhe.assistant.core.NewsStore.addThrottled(
                context,
                "whatsapp_incomplete_config",
                "🔔",
                "WhatsApp jawab nahi ja sakta",
                "WhatsApp message aaya par token, phone " +
                    "number id ya malik ka number Settings " +
                    "me adhoora hai. Theek kar do — message " +
                    "dobara aayega, jawab tab jayega."
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Body me koi text message hai kya (status se alag).
     *  Malik number na dala ho tab kaam aata hai. */
    private fun hasTextMessage(body: String): Boolean = try {
        if (jsonTooDeep(body)) throw IllegalArgumentException()
        val entries = JSONObject(body).optJSONArray("entry")
        var found = false
        var scanned = 0
        if (entries != null) {
            outer@ for (i in 0 until entries.length()) {
                val changes = entries.optJSONObject(i)
                    ?.optJSONArray("changes") ?: continue
                for (j in 0 until changes.length()) {
                    val messages = changes.optJSONObject(j)
                        ?.optJSONObject("value")
                        ?.optJSONArray("messages") ?: continue
                    for (k in 0 until messages.length()) {
                        if (++scanned > MAX_SCAN) break@outer
                        val message =
                            messages.optJSONObject(k) ?: continue
                        if (message.optString("type") == "text" &&
                            message.optJSONObject("text")
                                ?.optString("body")
                                ?.isNotBlank() == true
                        ) {
                            found = true
                            break@outer
                        }
                    }
                }
            }
        }
        found
    } catch (ignored: Throwable) {
        false
    }

    private val claimLock = Any()
    private val claimedIds = mutableSetOf<String>()

    /** Pura hue aakhri id (purani ek-id wali value bhi chalegi). */
    private fun recentIds(
        settings: com.radhe.assistant.core.SettingsStore
    ): List<String> = settings.whatsappLastMessageId
        .split('\n').map { it.trim() }.filter { it.isNotBlank() }

    private fun rememberId(
        settings: com.radhe.assistant.core.SettingsStore,
        key: String
    ) {
        val kept = (recentIds(settings) + key).distinct()
            .takeLast(MAX_REMEMBERED_IDS)
        settings.whatsappLastMessageId = kept.joinToString("\n")
    }

    /** Dohra-rok ka nishan: id ka hash, id na ho toh
     *  number+samay+text ka hash. */
    private fun dedupeKey(incoming: Incoming): String {
        val raw = if (incoming.id.isNotBlank()) {
            "id:" + incoming.id
        } else {
            "noid:" + incoming.from + "|" +
                incoming.timestamp + "|" + incoming.text
        }
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
            .take(24)
    }

    private data class Incoming(
        val id: String,
        val from: String,
        val text: String,
        val timestamp: Long
    )

    /**
     * Webhook me malik ke saare text message. Malik par
     * ginati ki cap nahi hai — pehle 20 ke baad wale
     * chup-chaap kho jate the (200 milne se Meta dobara
     * bhi nahi bhejta tha). Body 200KB band hai aur
     * signature+malik jaanch ke baad bheed sirf malik ki
     * apni ho sakti hai. Kul scan seema-band hai taaki
     * ajnabi bheed CPU na khaye; seema paar ho toh dusra
     * hissa true — bulane wala Meta ko dobara bhejne ko
     * kahega, peeche chhupa malik-message khoyega nahi.
     */
    private fun parseIncoming(
        body: String,
        owner: String,
        phoneNumberId: String
    ): Pair<List<Incoming>, Boolean> {
        val out = mutableListOf<Incoming>()
        if (jsonTooDeep(body)) return out to false
        val root = JSONObject(body)
        val entries = root.optJSONArray("entry")
            ?: return out to false
        var scanned = 0
        for (i in 0 until entries.length()) {
            val changes = entries.optJSONObject(i)
                ?.optJSONArray("changes") ?: continue
            for (j in 0 until changes.length()) {
                val value = changes.optJSONObject(j)
                    ?.optJSONObject("value") ?: continue
                // Sirf apne number par aaya message:
                // ek hi app secret/webhook dusre number
                // ki khabar bhi la sakta hai — woh change
                // poora ignore, warna jawab apne number
                // se jata aur turn ajnabi number ki baat
                // par chalta. Phone id khaali ho toh
                // agent aage waise bhi nahi chalta
                // (503 wala jaal), isliye waha parse
                // sirf "text hai kya" jaanch ke liye hai.
                if (phoneNumberId.isNotBlank() &&
                    value.optJSONObject("metadata")
                        ?.optString("phone_number_id", "") !=
                        phoneNumberId
                ) {
                    continue
                }
                val messages = value.optJSONArray("messages") ?: continue
                for (k in 0 until messages.length()) {
                    if (++scanned > MAX_SCAN) return out to true
                    val message = messages.optJSONObject(k) ?: continue
                    if (message.optString("type") != "text") continue
                    val from = message.optString("from")
                        .filter { it.isDigit() }
                    if (from != owner) continue
                    val text = message.optJSONObject("text")
                        ?.optString("body")?.trim().orEmpty()
                    if (text.isBlank()) continue
                    // Purana timestamp = pakda hua purana
                    // webhook dobara chalaya gaya (replay)
                    // ya Meta ki hadd se zyada der wali
                    // koshish. Hafta bhar se purana, ya ek
                    // din se zyada aage ka, message mana.
                    // Timestamp na ho toh nishan wala jaal
                    // phir bhi kaam karega.
                    val stamp = message.optString("timestamp")
                        .toLongOrNull() ?: 0L
                    if (stamp > 0L) {
                        val nowSec = System.currentTimeMillis() / 1000
                        if (nowSec - stamp > MAX_MESSAGE_AGE_SEC ||
                            stamp - nowSec > MAX_MESSAGE_FUTURE_SEC
                        ) continue
                    }
                    out.add(
                        Incoming(
                            id = message.optString("id").take(256),
                            from = from,
                            // §445: kata hua nahi
                            // chalega — poora text,
                            // seema jaanch handle me
                            // (body pehle hi band hai).
                            text = text,
                            timestamp = stamp
                        )
                    )
                }
            }
        }
        return out to false
    }

    /** true = jawab gaya ya outbox me rakha gaya.
     *  [to] wahi number hai jisne bheja tha — turn chalte
     *  Settings me malik number badal jaye toh jawab naye
     *  number par nahi jayega. */
    private fun handleMessage(
        context: Context, text: String, to: String,
        token: String, phoneId: String, owner: String
    ): Boolean {
        val app = AssistantApp.from(context)
        // Batch chalte token/phone/malik badal gaya ho
        // toh purane batch ka turn nahi chalega (jawab
        // naye token se purane number par ja sakta tha,
        // aur turn ke asar bhi hote the). false = id
        // yaad nahi hoga; Meta dobara bheje toh naye
        // config par jaanch phir hogi.
        val settings = app.settings
        if (settings.whatsappToken != token ||
            settings.whatsappPhoneNumberId != phoneId ||
            settings.whatsappOwnerNumber != owner
        ) {
            return false
        }
        // §445: seema paar message kata hua turn
        // nahi chalega (§397 wala niyam) — imaandar
        // chhota jawab, aur dedupe phir bhi aage
        // (true): bhejna+outbox dono fail ho toh
        // bhi Meta ka dohra wahi message loop
        // nahi banayega.
        if (text.length > BoundedRead.MAX_GATEWAY_IN_CHARS) {
            sendReply(
                context,
                "Message bahut lamba hai " +
                    "(${BoundedRead.MAX_GATEWAY_IN_CHARS} " +
                    "akshar seema) — chhota karke " +
                    "bhejo, kata hua nahi chalaungi.",
                to, token, phoneId, owner
            )
            return true
        }
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    // §377: Telegram wala hi nishan —
                    // pehle WhatsApp text bina label ke
                    // poora user-bulbula bankar save hota
                    // tha, in-app message se alag pehchana
                    // hi nahi jata tha.
                    app.agent.reply(
                        "[WhatsApp se] $text\n" +
                            "(Jawab saaf, chhota rakho. " +
                            "Khatarnak tool peeche nahi " +
                            "chalega.)",
                        origin = com.radhe.assistant.agent.TurnOrigin.OWNER_GATEWAY,
                        storedLabel = "📩 WhatsApp se: " +
                            BoundedRead.takeSafe(
                                text.replace(
                                    Regex("\\s+"), " "
                                ).trim(), 80
                            )
                    ) { }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "WhatsAppGateway.turn", error)
            null
        }
        val reply = answer?.trim().takeUnless { it.isNullOrBlank() }
            ?: "Jawab nahi ban paya — app khol kar dekho."
        return sendReply(context, reply, to, token, phoneId, owner)
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail
     * (ya setting adhoori hai — tab bhi id yaad nahi hoga).
     * [token]/[phoneId]/[owner] batch shuru wale bandhe
     * hain: turn chalte config badal jaye toh jawab naye
     * token/phone se purane number par nahi jayega
     * (baaki darwazon wala hi niyam — pehle yaha Settings
     * taaza padh kar wahi ho jata tha).
     */
    private fun sendReply(
        context: Context, reply: String, to: String,
        token: String, phoneId: String, owner: String
    ): Boolean {
        val settings = AssistantApp.from(context).settings
        if (to != owner ||
            settings.whatsappToken != token ||
            settings.whatsappPhoneNumberId != phoneId ||
            settings.whatsappOwnerNumber != owner
        ) {
            return false
        }
        // Phone-number id sirf ank: seedha Graph pate me
        // judta hai, "../" wala id token ko dusre raaste
        // par le ja sakta tha.
        if (token.isBlank() || owner.isBlank() ||
            !phoneId.matches(Regex("[0-9]{5,20}"))
        ) return false
        failWatch.onConfig(token + "|" + phoneId + "|" + owner)
        val clean = BoundedRead.gatewayText(reply)
        val (remaining, failKind) =
            sendChunks(context, token, phoneId, owner, clean)
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, failKind)
        return ReplyOutbox.enqueue(
            context, "whatsapp", owner,
            ReplyOutbox.guardOf(token, phoneId, owner), remaining
        )
    }

    /** Tukde kram se; pehla fail ruk jata hai.
     *  Pehla hissa null = sab gaya, warna bacha hua
     *  text; dusra hissa fail ki kism. Kism yahi se
     *  lautti hai — pehle saajha lastSendFailKind tha
     *  aur ek saath chalte batch/flush thread ek
     *  dusre ki kism badal dete the (AUTH wali fail
     *  TRANSIENT gin jati, bell der se aati thi).
     *  Har tukde se pehle config jaanch: beech me
     *  token/phone/malik badle toh bache tukde purane
     *  number par nahi jayenge. */
    private fun sendChunks(
        context: Context,
        token: String,
        phoneId: String,
        owner: String,
        clean: String
    ): Pair<String?, FailKind> {
        val settings = AssistantApp.from(context).settings
        var rest = clean
        while (rest.isNotEmpty()) {
            if (settings.whatsappToken != token ||
                settings.whatsappPhoneNumberId != phoneId ||
                settings.whatsappOwnerNumber != owner
            ) {
                return rest to FailKind.TRANSIENT
            }
            val chunk = if (rest.length <= MAX_CHUNK) {
                rest
            } else {
                val cut = rest.lastIndexOf('\n', MAX_CHUNK)
                    .takeIf { it > MAX_CHUNK / 2 }
                    ?: rest.lastIndexOf(' ', MAX_CHUNK)
                        .takeIf { it > MAX_CHUNK / 2 }
                    ?: BoundedRead.chunkEnd(rest, 0, MAX_CHUNK)
                rest.substring(0, cut)
            }
            val failKind = postMessage(token, phoneId, owner, chunk)
            if (failKind != null) {
                return rest to failKind
            }
            rest = rest.substring(chunk.length).trimStart()
        }
        return null to FailKind.TRANSIENT
    }

    private val flushing = AtomicBoolean(false)

    /**
     * Outbox ke bache jawab peeche ke thread par phir
     * bhejo. WhatsApp ka koi polling chakkar nahi hai,
     * isliye service ka rakhwala aur har webhook ise
     * jagata hai. Ek samay par ek hi flush.
     */
    fun flushOutboxAsync(context: Context) {
        if (!flushing.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            try {
                val settings = AssistantApp.from(appContext).settings
                val token = settings.whatsappToken
                val phoneId = settings.whatsappPhoneNumberId
                val owner = settings.whatsappOwnerNumber
                if (token.isNotBlank() && owner.isNotBlank() &&
                    phoneId.matches(Regex("[0-9]{5,20}"))
                ) {
                    failWatch.onConfig(
                        token + "|" + phoneId + "|" + owner
                    )
                    val guard = ReplyOutbox.guardOf(token, phoneId, owner)
                    val due = ReplyOutbox.due(appContext, "whatsapp", guard, 3)
                    var anySent = false
                    var anyFailed = false
                    var failKind = FailKind.TRANSIENT
                    for ((idx, entry) in due.withIndex()) {
                        // Beech me token/phone/malik badla
                        // toh bachi entry purane number ko
                        // nahi jayegi; agla flush naye
                        // guard se purani saaf karega.
                        if (settings.whatsappToken != token ||
                            settings.whatsappPhoneNumberId !=
                                phoneId ||
                            settings.whatsappOwnerNumber != owner
                        ) {
                            due.drop(idx).forEach {
                                ReplyOutbox.release(
                                    appContext, it.id, it.lease
                                )
                            }
                            break
                        }
                        val (remaining, kind) = sendChunks(
                            appContext, token, phoneId, owner, entry.text
                        )
                        if (remaining == null) {
                            anySent = true
                            ReplyOutbox.remove(
                                appContext, entry.id,
                                entry.lease
                            )
                        } else {
                            anyFailed = true
                            failKind = kind
                            ReplyOutbox.defer(
                                appContext, entry.id,
                                remaining, entry.lease
                            )
                        }
                    }
                    if (anySent) failWatch.onSendSuccess(appContext)
                    else if (anyFailed) {
                        failWatch.onSendFailure(appContext, failKind)
                    }
                }
            } catch (ignored: Throwable) {
            } finally {
                flushing.set(false)
            }
        }.apply {
            isDaemon = true
            name = "whatsapp-outbox"
            try {
                start()
            } catch (ignored: Throwable) {
                // Thread na uthe toh nishan kholo — warna
                // flushing hamesha true rehta aur outbox
                // kabhi phir bheja hi nahi jata tha.
                flushing.set(false)
            }
        }
    }

    /** null = gaya; warna fail ki kism. */
    private fun postMessage(
        token: String,
        phoneId: String,
        to: String,
        text: String
    ): FailKind? {
        return try {
            val payload = JSONObject()
                .put("messaging_product", "whatsapp")
                .put("to", to)
                .put("type", "text")
                .put("text", JSONObject().put("body", text))
            val request = Request.Builder()
                .url(
                    "https://graph.facebook.com/" +
                        "$GRAPH_VERSION/$phoneId/messages"
                )
                .header("Authorization", "Bearer $token")
                .post(
                    payload.toString()
                        .toRequestBody("application/json".toMediaType())
                )
                .build()
            // Natija seema-band padh kar band karo. Kul
            // callTimeout hai, isliye slow-drip jawab thread
            // ko phansa nahi sakta — pehle
            // HttpURLConnection ka readTimeout har tukde par
            // taaza ho jata tha. Safalta asal me jaancho:
            // pehle HTTP galti bhi chup-chaap nigal jati thi
            // aur jawab kho jata tha.
            http.newCall(request).execute().use { response ->
                val raw = BoundedRead.text(response.body, 65_536)
                if (!response.isSuccessful) {
                    // Meta ki galti ka ank padho (sirf
                    // kism ke liye, khabar me kabhi nahi):
                    // 190 token band, 131047 24-ghante
                    // khidki band, 131031 account band —
                    // khud theek nahi honge.
                    val code = try {
                        if (jsonTooDeep(raw)) throw IllegalArgumentException()
                        JSONObject(raw)
                            .optJSONObject("error")
                            ?.optInt("code", 0) ?: 0
                    } catch (ignored: Throwable) {
                        0
                    }
                    return@use if (
                        response.code == 401 ||
                        response.code == 403 ||
                        code == 190 || code == 131047 ||
                        code == 131031
                    ) {
                        FailKind.AUTH
                    } else {
                        FailKind.TRANSIENT
                    }
                }
                null
            }
        } catch (ignored: Throwable) {
            FailKind.TRANSIENT
        }
    }

    // Redirect band: token wala header ghuma kar dusre
    // host par nahi jayega.
    private val http: OkHttpClient = OkHttpClient.Builder()
        // §408: bhejna POST khud dobara nahi jayega
        // (dohra reply chunk); loop-level retry hai.
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** X-Hub-Signature-256: sha256=<hex HMAC of raw body>. */
    fun signatureOk(secret: String, body: String, header: String): Boolean {
        return try {
            val given = header.trim().removePrefix("sha256=")
            if (given.isBlank()) return false
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(
                SecretKeySpec(
                    secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"
                )
            )
            val expected = mac.doFinal(body.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            // Samay-barabar tulna — aadha milan pehle pata na chale.
            java.security.MessageDigest.isEqual(
                expected.toByteArray(StandardCharsets.UTF_8),
                given.lowercase().toByteArray(StandardCharsets.UTF_8)
            )
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue
            val key = pair.substringBefore("=")
            val value = pair.substringAfter("=", "")
            val decodedKey = URLDecoder.decode(key, "UTF-8")
            // Dohra khana (hub.verify_token do baar) —
            // aakhri wala chup-chaap jeet jata tha
            // (tunnel/proxy smuggling jaal). Mana karo:
            // khaali map par jaanch waise hi fail hogi.
            if (decodedKey in result) return emptyMap()
            result[decodedKey] =
                URLDecoder.decode(value, "UTF-8")
        }
        return result
    }

    private const val GRAPH_VERSION = "v21.0"
    private const val MAX_CHUNK = 4000
    private const val MAX_SCAN = 2000
    private const val MAX_REMEMBERED_IDS = 500
    private const val MAX_MESSAGE_AGE_SEC = 7L * 24 * 3600
    private const val MAX_MESSAGE_FUTURE_SEC = 24L * 3600
    private const val TURN_TIMEOUT_MS = 10 * 60 * 1000L
    private const val MAX_BATCH_MESSAGES = 20
    private val batchSlots =
        java.util.concurrent.Semaphore(4)
}
