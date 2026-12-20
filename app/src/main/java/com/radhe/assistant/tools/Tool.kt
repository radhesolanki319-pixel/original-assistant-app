package com.radhe.assistant.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Auzaar (tool) ka aakar. Har tool lazy banta hai aur uski galti
 * agent loop pakadta hai — tool kabhi app nahi girayega.
 *
 * Khatarnak tool (file likhna/mitana, app kholna) pehle user se
 * anumati mangta hai — ApprovalGate dekho. Padhne wale tool
 * (file padhna, web dekhna) bina anumati chalte hain.
 */
interface Tool {
    val name: String
    val description: String

    /** Model ko bataya jaane wala parameter naksha (JSON schema text). */
    val parametersJson: String
        get() = "{\"type\":\"object\",\"properties\":{}}"

    /** Sach ho toh chalane se pehle user ki anumati lagegi. */
    val needsApproval: Boolean
        get() = false

    /**
     * Peeche wale turn (cron/Telegram/gateway) me chal
     * sakta hai kya. Kuch padhne wale tool anumati nahi
     * maangte, par unka natija rahasya-bhara ho sakta
     * hai (workspace khoj, process output) — cron
     * prompt har baari bina dekhe woh utha kar chat/
     * notification me la sakta tha (§345). Aise tool
     * par false: peeche band, saamne waisa hi; MCP
     * jaise bahari bulave par anumati dabba lagega.
     */
    val backgroundAllowed: Boolean
        get() = true

    /**
     * §382: sirf cron turn me chal sakta hai kya, jab
     * backgroundAllowed false ho. Cron ka prompt malik
     * ka banaya hota hai (anumati dabbe me poora dikh
     * kar) aur natija sirf apni chat/notification me
     * jata hai — isliye kuch sach-much read-only
     * auzaar (file/yaad/skill padhna, suchi dekhna)
     * cron ko milte hain. Malik-gateway/Muse ko nahi:
     * waha jawab bahari channel me jata hai. MCP
     * bulave par bhi nahi — waha anumati dabba hi
     * raasta hai. Default false; likhne/badlav wala
     * auzaar ispar kabhi true nahi hoga. Cron me yeh
     * auzaar chalte hi us turn ki web khoj/fetch band
     * ho jati hai (padha data query/pate me bhar kar
     * bahar na jaye — WebTools.TurnScope dekho).
     */
    val cronReadAllowed: Boolean
        get() = false

    /**
     * "Ek baar haan" permission mode me is tool ki haan yaad
     * rakhi jaye ya nahi. Terminal jaise tool par false —
     * waha har command alag hota hai, har baar dabba khulega.
     */
    val rememberApproval: Boolean
        get() = true

    /**
     * §408: yaad wali haan ki chaabi. Default tool
     * ka naam hai (rememberApproval false ho toh
     * null = har baar dabba). Ek tool ke andar
     * alag-alag khatre wale action hon (music:
     * padhna vs chalana vs app/Settings kholna)
     * toh tool action-class chaabi dega — ek
     * class ki haan dusri class par nahi lagegi,
     * aur jin action par yaad kabhi nahi chahiye
     * wahan null. Chaabi me model ka diya kachcha
     * text kabhi nahi — sirf pakki class-naam,
     * warna har alag spelling nayi chaabi bana
     * kar yaad-bhandar bhar degi.
     */
    fun approvalKey(argsJson: String): String? =
        if (rememberApproval) name else null

    /** Anumati dabbe me dikhne wali saaf ek-line baat. */
    fun approvalSummary(argsJson: String): String = name

    /**
     * Anumati se pehle ki taiyaari (async): kuch tool asal
     * manzil pehle jaanch kar dabbe me wahi dikhate hain jo
     * sach me hoga (browser click/type). Default: wahi
     * purana summary. Taiyaari me abortResult mile toh
     * dabba khulta hi nahi — kaam hona hi nahi hai toh
     * haan maangna jhoothi anumati hai.
     */
    suspend fun prepareApproval(argsJson: String): PreparedApproval =
        try {
            PreparedApproval(dialogDetail = approvalSummary(argsJson))
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            // Summary bante-bante gire toh dabbe me sirf tool
            // ka naam dikha kar haan lena jhoothi anumati hai
            // (asal target/content user ne dekha hi nahi) —
            // kaam roko, nayi koshish par taaza dabba bane.
            PreparedApproval(
                dialogDetail = name,
                abortResult = "Kaam ki asal baat anumati dabbe " +
                    "ke liye taiyaar nahi ho payi, isliye yeh " +
                    "kaam nahi hua. Dobara koshish karo."
            )
        }

    /** Taiyaari ke baad chalana; default seedha run(). */
    suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String = run(argsJson)

    /** Haan na mile toh taiyaari saaf karo (pin hatana aadi). */
    suspend fun discardPrepared(prepared: PreparedApproval) {}

    /**
     * Tool chalao. args model ka diya JSON text hai.
     * Natija saaf text; galti par imaandar wajah text me hi.
     */
    suspend fun run(argsJson: String): String
}

/**
 * Anumati taiyaari ka natija. denialDetail model ko jata
 * hai — usme page ki pehchan (host/naam/raasta) kabhi
 * nahi, warna "na" bolne par bhi user kahan hai woh
 * khul jata tha. token taiyaari ko run se bandhta hai.
 */
class PreparedApproval(
    val dialogDetail: String,
    val denialDetail: String =
        "User ne anumati nahi di, isliye yeh kaam nahi hua.",
    val abortResult: String? = null,
    val token: String? = null
)

/** Tools ki suchi — agent loop sirf isse baat karta hai. */
interface ToolRegistry {
    fun all(): List<Tool>
    fun find(name: String): Tool?
}

/** Saadi suchi wali registry. */
class ListToolRegistry(private val tools: List<Tool>) : ToolRegistry {
    override fun all(): List<Tool> = tools
    override fun find(name: String): Tool? = tools.firstOrNull { it.name == name }
}

/** Khaali registry — test/stub ke liye. */
class EmptyToolRegistry : ToolRegistry {
    override fun all(): List<Tool> = emptyList()
    override fun find(name: String): Tool? = null
}

/**
 * Anumati darwaza. Saamne wali screen apna handler lagati hai
 * (dabba dikhakar haan/na leti hai; ui/ApprovalUi dekho).
 * Handler na ho — app peeche ho ya koi screen saamne na ho —
 * toh jawab NA hai: bina user ke dekhe khatarnak kaam kabhi
 * nahi hoga. Yeh jaan-bujh kar surakshit default hai.
 *
 * Ek samay par ek hi dabba (Mutex): chat turn aur MCP server
 * ka tool ek saath anumati mangein toh dabbe ek ke upar ek
 * nahi chadhenge. Jawab 3 minute me na aaye toh na — atka
 * dabba turn ko hamesha ke liye nahi rokega.
 */
/**
 * Dabbe ke ek-line hisse (raasta/naam/pata/query/
 * title): andar ka newline nakli kataar ("Note:
 * surakshit hai") bana kar asal baat ke neeche
 * jhoothi line ghusa sakta tha. Saara whitespace
 * ek jagah me sikudo. Sirf ek-line hisso par —
 * content/prompt/code/SMS body jaisa asal
 * multiline text waisa hi dikhega.
 */
internal fun dialogOneLine(text: String): String =
    text.replace(Regex("\\s+"), " ").trim()

/**
 * Dabbe ka text saaf: disha-badalne wale (bidi),
 * zero-width aur control akshar hatao (\n/\t bache).
 * Command/URL/code me U+202E jaisa akshar daal kar
 * dabbe me dikhne wala kram asal se alag banaya ja
 * sakta tha — user kuch aur dekh kar haan deta,
 * chalta kuch aur. Chat safai yeh karti thi, dabba
 * nahi; ab ek jagah, saare tool surakshit.
 */
internal fun dialogSafe(text: String): String {
    // §420: Char-dar-Char jaanch supplementary akshar
    // (tag U+E0000.., variation selector U+E0100..,
    // FORMAT) ko kabhi pakad hi nahi sakti thi — Char
    // ka code 0xFFFF se upar jata hi nahi, surrogate
    // jodi ke dono hisse har jaanch paar kar jate the.
    // Ab code point-dar-code point jaanch.
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        i += Character.charCount(cp)
        when {
            // U+0085/U+2028/U+2029/U+061C kuch renderer
            // me nayi kataar/kram badalte hain — jagah.
            cp == 0x0085 || cp == 0x2028 ||
                cp == 0x2029 || cp == 0x061C ->
                out.append(' ')
            cp == '\n'.code || cp == '\t'.code ->
                out.appendCodePoint(cp)
            cp >= 0x20 && cp != 0x7F &&
                cp !in 0x200B..0x200F &&
                cp != 0xFEFF && cp != 0x00AD &&
                cp != 0x2060 &&
                cp !in 0x202A..0x202E &&
                cp !in 0x2066..0x2069 &&
                cp !in 0xE0000..0xE007F &&
                cp !in 0xFE00..0xFE0F &&
                cp !in 0xE0100..0xE01EF &&
                Character.getType(cp) !=
                    Character.FORMAT.toInt() ->
                out.appendCodePoint(cp)
            // Baaki adrishya/control akshar gir jayega.
        }
    }
    return out.toString()
}

object ApprovalGate {

    @Volatile
    var handler: (suspend (title: String, detail: String) -> Boolean)? = null

    /**
     * Peeche wala turn (cron/Telegram/gateway) chal raha hai
     * toh ginati > 0. App saamne khula ho toh bhi peeche wala
     * kaam anumati dabba nahi kholega — dabbe par source
     * likha nahi hota tha, user use chat ka kaam samajh kar
     * haan dabaa sakta tha, aur dabba 3 minute turn bhi
     * rokta tha. Peeche ke kaam ke liye jawab hamesha NA.
     */
    val backgroundTurns =
        java.util.concurrent.atomic.AtomicInteger(0)

    private val gateMutex = DialogGateMutex.mutex

    /**
     * Permission mode (Settings): chalu ho toh is app-session
     * me jis tool ko ek baar haan mili, usi tool par dobara
     * dabba nahi khulta. Yaad sirf process tak hai — app band
     * toh sab bhool. Screen saamne na ho (handler null) toh
     * yaad ke bawjood jawab NA: peeche bina dekhe khatarnak
     * kaam kabhi nahi, yeh niyam mode se nahi badalta.
     */
    @Volatile
    var oncePerSession: Boolean = false
        set(value) {
            field = value
            if (!value) approvedTools.clear()
        }

    private val approvedTools: MutableSet<String> =
        java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        )

    /**
     * Dabba khul bhi sakta hai ya nahi — taiyaari (page
     * padhna aadi) se pehle jaancho, warna peeche wala
     * turn bina anumati ke page chhu lega aur phir na
     * milega.
     */
    fun canRequest(): Boolean =
        backgroundTurns.get() == 0 && handler != null

    suspend fun request(
        title: String,
        detail: String,
        toolKey: String? = null
    ): Boolean {
        if (backgroundTurns.get() > 0) return false
        val current = handler ?: return false
        if (oncePerSession && toolKey != null &&
            toolKey in approvedTools
        ) {
            // Yaad wali haan bhi sirf tab, jab wahi screen abhi
            // saamne ho. Beech me screen peeche chali gayi ho
            // (handler badla/khatam) toh jawab na — bina dekhe
            // khatarnak kaam wala niyam yaad par bhi lagega.
            // Peeche wala turn isi pal shuru hua ho toh bhi na:
            // upar wali jaanch ke baad ginati badal sakti hai.
            return handler === current &&
                backgroundTurns.get() == 0
        }
        return try {
            // Kul seema kataar samet: pehle dabba kataar me
            // 3 minute atka reh kar phir khul sakta tha —
            // purane kaam par haan, jab user ka dhyaan kahin
            // aur hai. 3 minute me dabba+haan na ho toh na.
            withTimeoutOrNull(TIMEOUT_MS) {
                gateMutex.withLock {
                    // Kataar me intezaar karte screen peeche chali
                    // gayi ho, ya peeche wala turn shuru ho gaya
                    // ho, toh purane handler par dabba nahi.
                    if (handler !== current ||
                        backgroundTurns.get() > 0
                    ) {
                        false
                    } else {
                        val ok = current(
                            dialogSafe(title),
                            dialogSafe(detail)
                        )
                        // Seema kat chuki ho aur handler kataav
                        // na maane toh der wali haan yaad me
                        // nahi jayegi — jawab na hi rahega.
                        currentCoroutineContext().ensureActive()
                        if (ok && oncePerSession && toolKey != null) {
                            approvedTools.add(toolKey)
                        }
                        ok
                    }
                }
            } ?: false
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            false
        }
    }

    private const val TIMEOUT_MS = 180_000L
}

/**
 * Saare dabbe (anumati + sawaal) ek hi kataar me — do dabbe
 * ek ke upar ek kabhi nahi chadhenge, chahe chat turn ho ya
 * MCP server ka tool.
 */
object DialogGateMutex {
    val mutex = Mutex()
}

/**
 * Sawaal darwaza (ask_user tool). Saamne wali screen handler
 * lagati hai; handler na ho toh jawab null — peeche chalta
 * kaam user ke intezaar me atka nahi rahega. 3 minute seema,
 * anumati wala hi niyam.
 */
object AskUserGate {

    @Volatile
    var handler: (suspend (question: String, options: List<String>, multiSelect: Boolean) -> String?)? =
        null

    suspend fun request(
        question: String,
        options: List<String>,
        multiSelect: Boolean = false
    ): String? {
        // Peeche wala turn sawaal dabba bhi nahi kholega —
        // anumati wala hi niyam.
        if (ApprovalGate.backgroundTurns.get() > 0) return null
        val current = handler ?: return null
        return try {
            // Anumati wala hi niyam: kul seema kataar samet,
            // warna purana sawaal der se khul kar atakta tha.
            withTimeoutOrNull(TIMEOUT_MS) {
                DialogGateMutex.mutex.withLock {
                    if (handler !== current ||
                        ApprovalGate.backgroundTurns.get() > 0
                    ) {
                        null
                    } else {
                        val answer = current(
                            dialogSafe(question),
                            options.map { dialogSafe(it) },
                            multiSelect
                        )
                        // Seema kat chuki ho aur handler
                        // kataav na maane toh der wala jawab
                        // purane sawaal ka hai — anumati
                        // wala hi jaal, yaha bacha tha.
                        currentCoroutineContext().ensureActive()
                        answer
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            null
        }
    }

    private const val TIMEOUT_MS = 180_000L
}
