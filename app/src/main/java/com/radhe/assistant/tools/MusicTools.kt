package com.radhe.assistant.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.app.SearchManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.service.JennaPlayer
import com.radhe.assistant.service.MusicListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.Normalizer
import kotlin.coroutines.resume

/**
 * Phone ke music app (khaaskar Lark Player) ka control.
 *
 * Do raaste hain:
 * 1) Anumati mili ho (notification access) toh asal media
 *    session milta hai — gaane ka naam/gayak padh sakte
 *    hain aur play/pause/next/previous seedha usi app ko
 *    jata hai. Lark Player chal raha ho toh pehle wahi.
 * 2) Anumati na ho toh bhi play/pause/next/previous media-
 *    button raaste se chalte hain (jo app aakhri me baja,
 *    usi ko), sirf gaane ka naam nahi milta. Tab Kiwi
 *    apni boli me anumati maangti hai, raw English nahi.
 *
 * Band haalat ki seekh (phone par sabit): gaana band ho
 * aur Lark ka process so raha ho toh koi media session
 * hota hi nahi. Tab media-button dabav khaali jagah
 * jata hai aur gaana nahi bajta — isliye play par pehle
 * Lark ko jagaya jata hai (media-browser judai, service
 * ko media-button intent, fir app khol kar session ka
 * intezaar), aur jawab hamesha asal haalat padh kar
 * milta hai. Jhootha "chala diya" kabhi nahi: na baje
 * toh saaf bola jata hai ki gaana shuru nahi hua.
 *
 * v185 phone proof ki seekh: jagane par Lark ka session
 * placeholder haalat me aata hai — metadata "Lark
 * Player / Tap to play", queue aur mediaId khaali.
 * Aisi haalat me play()/prepare() kuch nahi karte,
 * kyunki chalane ko koi gaana load hi nahi hai. Isliye
 * band haalat se play ek seedhi hai, har kadam ke baad
 * asal haalat jaanchti hai: session ke dusre raaste
 * (playFromSearch, skip+play, custom action), fir
 * "Tap to play" notification ka dabav, fir search-play
 * intent, fir accessibility se Lark ke andar play
 * dabana, aakhir me media-button. Jo kadam baja de,
 * wahi jeet; koi na baje toh imaandar jawab.
 *
 * v186 phone proof ki seekh: isMusicActive kisi bhi
 * awaaz (video/notification) par true ho jata hai —
 * uske bharose "gaana baj raha hai" jhooth nikla,
 * user ko awaaz aayi hi nahi. Isliye bajne ka daawa
 * sirf tab hota hai jab Lark session asal me
 * STATE_PLAYING ho AUR metadata me asal gaane ka
 * naam ho (placeholder "Lark Player / Tap to play"
 * naam nahi hai). isMusicActive ab kahin istemal
 * hi nahi hota.
 *
 * §426 peeche-wala control (user shikayat 2026-12-19
 * raat recording): gaana chalane par Lark screen ke
 * saamne khul jata tha. Ab session zinda ho (asal
 * gaana load/paused/playing) toh play/pause/next/
 * previous sirf media session se hota hai, Lark
 * saamne bilkul nahi aata — dabav na chale toh bhi
 * foreground seedhi nahi, imaandar jawab. Sirf cold
 * haalat (placeholder/khaali kataar, session hi
 * nahi) me Lark khulta + tap hota hai, aur gaana
 * bajte hi user wapas usi app par bhej diya jata
 * hai jahan woh pehle tha. Wapas na bhej paye toh
 * jawab me imaandar note.
 *
 * §491 naam se direct gaana (user shikayat
 * 2026-12-21: "Spider-Man wala lagao" par Kiwi
 * next-next karke 13 gaane aage gayi, gaana mila
 * nahi): play_named action session ki playlist
 * kataar (queue) padhta hai, naam match karke
 * skipToQueueItem se seedha wahi gaana lagata hai,
 * peeche se, Lark saamne khule bina.
 *
 * §493 phone proof (2026-12-21 v190): Lark kataar
 * deta hi nahi (cold aur load dono haalat me 0
 * gaane), aur playFromSearch se screen par chooser
 * khul gaya + galat gaana load hua. User ka pakka
 * niyam: sab kuch peeche se, screen/app/chooser
 * khule toh woh kadam nakami hai. Isliye naam wala
 * raasta ab phone ke gaano me asal file dhoondhta
 * hai (MediaStore + Lark folder, READ_MEDIA_AUDIO
 * anumati user dega), mili file Lark session ko
 * playFromUri se peeche chalane ko deta hai.
 * Chooser/activity wala kadam hai hi nahi; cold
 * haalat me bhi Lark activity nahi khulti, sirf
 * browser/media-service se jagana hota hai. Na
 * mile/na baje toh imaandar diagnostic — kataar,
 * MediaStore/folder me kitne gaane dikhe, anumati
 * hai ya nahi, Lark ke khaas button kya hain.
 * Bajne ka proof wahi sakht niyam: STATE_PLAYING
 * + asal naam, aur naam manga hue se match bhi
 * kare, tabhi safalta.
 *
 * §494 phone proof (2026-12-21 v191): Sunflower ki
 * asal file mil gayi (MediaStore 987, Lark folder
 * 1189, anumati mili), par Lark session cold haalat
 * me peeche se jaga hi nahi. Ab jagane me bind +
 * media-button broadcast bhi hai, aur fir bhi session
 * na mile ya Lark file na chalaye toh Kiwi ka apna
 * peeche wala player fallback bajata hai (media
 * session sahit, screen bilkul nahi khulta). Lark
 * mile toh Lark hi pehle; fallback par jawab me saaf
 * bola jata hai gaana Kiwi baja rahi hai, Lark nahi.
 *
 * §496 gaano ki library + galat naam (user order
 * 2026-12-21: "sare song scan kar lo taki tum ko
 * pata chale ki kya hai or kya nahi, main har baar
 * song ka naam batane me mistake karta hu woh bhi
 * tum dekh lena"): scan_library peeche (IO) sare
 * gaane scan karke library banata hai — MediaStore
 * + Lark folder, naam/singer/file, dedup, cache;
 * queue diagnostic me library ki ginati + kuch naam
 * milte hain. play_named usi library par fuzzy match
 * karta hai: spelling galti (sumbar = sombr, artist
 * match title ke sombra se upar), suna-sunaya naam
 * (takit = take it, shabd jod kar), shabd aage-peeche,
 * singer se gaana. Takkar ke do gaane hon toh galat
 * wala chup-chaap nahi bajta — paas wale naam jawab
 * me aate hain, user chunega. Na mile toh sabse paas
 * ke 3-5 naam, sirf "nahi mila" nahi. Scan/rank
 * peeche hota hai, screen kuch nahi khulta, aur
 * takkar/na-mile par bajta gaana chhua bhi nahi jata.
 */
class MusicControlTool(
    private val context: Context,
    // Monotonic (elapsedRealtime) antim ghadi —
    // darwaza relay expiry se bana kar deta hai.
    // 0 ho toh run() apni 75s seema lagata hai.
    deadlineElapsedMs: Long = 0L,
    // §385: darwaza band/chaabi badlav ke baad
    // seedhi ka agla kadam fire na ho — har
    // side-effect kadam fireAllowed se guzarta
    // hai, wahi yeh jaanch bhi karega. Chat
    // wala tool hamesha true deta hai.
    private val stillValid: () -> Boolean = { true }
) : Tool {

    // Bulane wale ki di ghadi (relay har baar
    // taaza tool banata hai). Chat wala tool
    // process bhar ek hi rehta hai — pehle
    // run() ki 75s ghadi instance par pakki
    // reh jati thi aur 75s baad har music
    // kaam hamesha ke liye "samay khatam"
    // bolta tha (v187 Lark proof ka jaal).
    private val callerDeadlineMs = deadlineElapsedMs
    private var deadlineElapsedMs: Long = deadlineElapsedMs

    // Koi side-effect kadam asal me fire hua ya
    // nahi — darwaza isi se outcome_unknown tay
    // karta hai (kataar me samay khatam = kuch
    // fire nahi, blind retry surakshit hai).
    @Volatile
    var firedSideEffect: Boolean = false
        private set

    @Volatile
    private var deadlineHit: Boolean = false

    @Volatile
    private var revokedHit: Boolean = false

    // Is run me Lark asal me khula ya nahi — nakami
    // ka jawab isi par imaandar hoga ("Lark khola"
    // tabhi jab khula ho).
    @Volatile
    private var larkOpened: Boolean = false

    // §410: screen seva (Accessibility) band mili
    // ya nahi — nakami ka jawab asal wajah bolega,
    // sirf "playlist dabao" nahi. v188 phone proof:
    // seedhi ke baaki kadam placeholder session par
    // no-op the aur tap wala kadam seva band hone
    // se chala hi nahi, par jawab me yeh wajah
    // aayi hi nahi.
    @Volatile
    private var screenSevaBand: Boolean = false

    // §426 peeche-wala control: user shikayat
    // (2026-12-19 raat recording) — gaana chalane
    // par Lark screen ke saamne khul jata tha, use
    // chahiye pata bhi na chale, sab peeche ho.
    // Kaam shuru hone se pehle saamne wala app yaad
    // rakho; Lark ko saamne lana pade (sirf cold
    // haalat) toh gaana bajte hi user ko wapas usi
    // app par bhej do. User pehle se Lark me ho toh
    // use wahan se hatana nahi hai.
    @Volatile
    private var previousPackage: String? = null

    @Volatile
    private var userWasInLark: Boolean = false

    // Is run me Lark asal me saamne laya gaya ya
    // nahi (activity/search/view intent) — wapas
    // bhejna tabhi lagega jab saamne aaya ho, ya
    // Lark khud saamne aa gaya ho.
    @Volatile
    private var larkBroughtFront: Boolean = false

    // Ek hi instance par ek samay par ek run: chat
    // wala tool singleton hai aur MCP wahi registry
    // use karta hai — dusra run pehle ki ghadi/nishan
    // reset kar deta tha (seedhi apni seema ke baad
    // bhi kadam fire karti thi, kataar wale run ki
    // 75s kataar me hi jal jati thi). Taala kram
    // hamesha instance -> CONTROL_GATE; run() ke
    // andar run() kabhi mat bulana (deadlock).
    private val instanceGate = Mutex()

    /** Har run taazi haalat se — gate ke andar hi. */
    private fun resetRunState() {
        deadlineElapsedMs = if (callerDeadlineMs > 0L) {
            callerDeadlineMs
        } else {
            SystemClock.elapsedRealtime() + 75_000L
        }
        deadlineHit = false
        revokedHit = false
        firedSideEffect = false
        larkOpened = false
        screenSevaBand = false
        previousPackage = null
        userWasInLark = false
        larkBroughtFront = false
    }

    private fun remainingMs(): Long =
        if (deadlineElapsedMs <= 0L) {
            Long.MAX_VALUE / 4
        } else {
            deadlineElapsedMs -
                SystemClock.elapsedRealtime()
        }

    /**
     * Side-effect kadam tabhi fire ho jab uski
     * jaanch-khidki + jawab-margin bache samay me
     * aa jaye — warna Muse ko timeout milne ke
     * BAAD asar hota tha (sync kadam cancellation
     * nahi sunte). Na mile toh deadlineHit nishan.
     */
    private fun fireAllowed(windowMs: Long): Boolean {
        // Revoke pehle: band darwaze/ purani chaabi
        // par agla kadam kabhi fire nahi hoga,
        // kataar se nikli maang par bhi nahi.
        if (!stillValid()) {
            revokedHit = true
            return false
        }
        if (remainingMs() >= windowMs + 500L) {
            return true
        }
        deadlineHit = true
        return false
    }

    private fun deadlineMessage(): String =
        if (revokedHit) {
            "Darwaza band ho gaya ya chaabi badal " +
                "gayi, gaana wala kaam beech me " +
                "rok diya."
        } else {
            "Samay khatam ho gaya, gaana wala kaam " +
                "poora nahi hua. Phir bolo toh dobara " +
                "koshish karungi."
        }

    override val name = "music_control"
    override val description =
        "Phone ke music app (Lark Player aadi) ko control karo. " +
            "action: now_playing (chal raha gaana batao), play, " +
            "pause, toggle, next, previous, play_named " +
            "(query me gaane ka naam do, jaise 'spider man' — " +
            "naam galat bhi bolo toh library se paas wala " +
            "gaana peeche se lagega, next-next nahi hoga), " +
            "scan_library (phone ke sare gaane peeche scan " +
            "karke library banao/taaza karo), queue (playlist " +
            "kataar + library ke gaane batao), open_lark " +
            "(Lark Player kholo), request_permission " +
            "(gaane ka naam padhne ki anumati wali screen kholo)."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"action":{"type":"string","enum":["now_playing",""" +
            """"play","pause","toggle","next","previous",""" +
            """"play_named","scan_library","queue","open_lark",""" +
            """"request_permission"]},""" +
            """"query":{"type":"string","description":""" +
            """"play_named ke liye gaane ka naam"}},""" +
            """"required":["action"]}"""
    override val needsApproval = true

    // §408: yaad wali haan action-class par hai.
    // Padhna (now_playing) alag chaabi, chalana/
    // rokna/badlana (transport) alag — ek ki haan
    // dusre par nahi lagegi. Lark ya anumati
    // Settings kholna saamne wala badlav hai, uspar
    // yaad kabhi nahi (har baar dabba). Ajnabi
    // action par bhi null. rememberApproval false
    // rehta hai taaki koi purana raasta naam-chaabi
    // na bana le; asal chaabi approvalKey deta hai.
    override val rememberApproval = false

    override fun approvalKey(argsJson: String): String? =
        when (actionOf(argsJson)) {
            // §477: har action ki apni chaabi —
            // "pause" ki yaad-haan se cold-state
            // "play" bina dabbe Lark saamne khol
            // deta tha (open_lark par yaad mana
            // wali hi baat). Ek action ki haan
            // dusre par kabhi nahi.
            "now_playing" -> "music_control:read"
            "play" -> "music_control:play"
            "pause" -> "music_control:pause"
            "toggle" -> "music_control:toggle"
            "next" -> "music_control:next"
            "previous" -> "music_control:previous"
            "play_named" -> "music_control:play_named"
            "queue" -> "music_control:read"
            "scan_library" -> "music_control:read"
            else -> null
        }

    override fun approvalSummary(argsJson: String): String =
        when (actionOf(argsJson)) {
            "now_playing" -> "Chal raha gaana dekhna hai"
            "play" -> "Gaana chalana hai"
            "pause" -> "Gaana rokna hai"
            "toggle" -> "Gaana chalana/rokna hai"
            "next" -> "Agla gaana lagana hai"
            "previous" -> "Pichhla gaana lagana hai"
            "play_named" -> "Naam wala gaana lagana hai: " +
                PromptFence.strip(queryOf(argsJson)).take(80)
            "queue" -> "Playlist kataar ke gaane dekhne hain"
            "scan_library" -> "Phone ke sare gaane scan karne hain"
            "open_lark" -> "Lark Player kholna hai"
            "request_permission" ->
                "Music anumati wali Settings screen kholni hai"
            else -> "Music control chalana hai"
        }

    private fun actionOf(argsJson: String): String =
        ToolArgs.string(ToolArgs.parse(argsJson), "action")
            .trim().lowercase()

    private fun queryOf(argsJson: String): String =
        ToolArgs.string(ToolArgs.parse(argsJson), "query")
            .trim().take(200)

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            // Ghadi/nishan reset gate ke ANDAR: relay
            // ki absolute ghadi kataar me jalna iraada
            // hai (firedSideEffect=false rahe toh blind
            // retry surakshit), par chat run ki 75s
            // asal shuruaat se chalegi, kataar se nahi.
            instanceGate.withLock {
            when (val action = actionOf(argsJson)) {
                "now_playing", "queue", "scan_library" -> {
                    resetRunState()
                    // §478: padhna bhi revoke/ghadi
                    // jaanch se guzre — pehle kataar
                    // (instanceGate) me intezaar ke
                    // beech darwaza band/chaabi badal
                    // jaye toh bhi gaane ka naam band
                    // darwaze wale ko chala jata tha.
                    // Baaki action wala hi niyam.
                    if (fireAllowed(500L)) {
                        if (action == "queue") {
                            queueList()
                        } else if (action == "scan_library") {
                            scanLibraryReport()
                        } else {
                            nowPlaying()
                        }
                    } else {
                        deadlineMessage()
                    }
                }
                "play", "pause", "toggle", "next",
                "previous", "play_named", "open_lark",
                "request_permission" ->
                    // Ek samay par ek hi music kaam: play
                    // seedhi chal rahi ho aur beech me
                    // pause aa jaye toh pause ko "baj hi
                    // nahi raha" ok milta tha, fir seedhi
                    // gaana baja deti thi. Lark/Settings
                    // kholna bhi kataar me hai — seedhi ke
                    // tap-kadam ke saamne wala app beech
                    // me badal jata tha.
                    CONTROL_GATE.withLock {
                        resetRunState()
                        when (action) {
                            "open_lark" ->
                                if (fireAllowed(500L)) {
                                    openLark()
                                } else {
                                    deadlineMessage()
                                }
                            "request_permission" ->
                                if (fireAllowed(500L)) {
                                    requestPermission()
                                } else {
                                    deadlineMessage()
                                }
                            else -> control(
                                action, queryOf(argsJson)
                            )
                        }
                    }
                else -> "Music ka yeh kaam samajh nahi aaya: " +
                    PromptFence.strip(action).take(40)
            }
            }
        }

    /**
     * Anumati chalu hona aur seva asal me judi hona
     * alag baatein hain. App update / force-stop /
     * OEM kill ke baad anumati chalu rehti hai par
     * seva judi nahi hoti — tab session suchi khaali
     * aati thi aur "gaana nahi baj raha" jhootha ok
     * ban jata tha, bajta gaana chalta rehta tha.
     */
    private fun listenerReady(): Boolean =
        MusicListenerService.isEnabled(context) &&
            MusicListenerService.isConnected()

    /** Anumati+seva dono hon toh asal session. */
    private fun sessions(): List<MediaController> {
        if (!listenerReady()) {
            return emptyList()
        }
        return try {
            val manager = context.getSystemService(
                Context.MEDIA_SESSION_SERVICE
            ) as? MediaSessionManager ?: return emptyList()
            manager.getActiveSessions(
                MusicListenerService.component(context)
            ).orEmpty()
        } catch (ignored: Throwable) {
            emptyList()
        }
    }

    /** Ek hi app ke kai session hon toh sabse asal
     *  haalat wala: bajta (naam sahit), fir bajne ki
     *  taraf, fir bina-naam bajta, fir naam wala ruka,
     *  fir pehla. Pehle pehla session hi dekha jata
     *  tha — placeholder pehle ho toh bajta dusra
     *  session chhup jata aur seedhi bajte gaane par
     *  skip/tap chala deti thi. */
    private fun bestOf(
        list: List<MediaController>
    ): MediaController? =
        list.firstOrNull { isPlaying(it) }
            ?: list.firstOrNull { isActive(it) }
            ?: list.firstOrNull { isAudibleState(it) }
            ?: list.firstOrNull { realTitle(it) != null }
            ?: list.firstOrNull()

    /**
     * Kaun sa app control ho, kaam ke hisab se:
     * - pause/toggle: jo asal me baj raha hai wahi
     *   ruke, chahe naam ho ya na ho (Lark bina-naam
     *   baj raha ho aur dusra app naam sahit, toh
     *   dusre ko rok kar ok bolna jhooth tha).
     * - play/next/previous: Lark pehle (roz wali
     *   playlist wahi hai) — Lark ruka ho aur dusra
     *   app baj raha ho toh play dusre par "safal"
     *   bolna galat tha, Lark chalu hi nahi hota tha.
     */
    private fun pickFor(
        action: String,
        list: List<MediaController>
    ): MediaController? {
        val lark = bestOf(
            list.filter { it.packageName == LARK_PACKAGE }
        )
        return when (action) {
            "now_playing" ->
                list.firstOrNull {
                    it.packageName == LARK_PACKAGE &&
                        isPlaying(it)
                }
                    ?: list.firstOrNull { isPlaying(it) }
                    ?: list.firstOrNull {
                        isAudibleState(it)
                    }
                    ?: lark
                    ?: bestOf(list)
            "pause", "toggle" ->
                // Lark khud baj raha ho toh wahi ruke —
                // pehla audible dusra app ho toh galat
                // app rukta tha aur jawab "ruka" bolta
                // tha jabki Lark baj raha hota tha.
                lark?.takeIf { isAudibleState(it) }
                    ?: list.firstOrNull {
                        isAudibleState(it)
                    }
                    ?: lark
                    ?: bestOf(list)
            // play/next/previous sirf Lark: Lark
            // placeholder haalat me ho ya session hi
            // na ho toh dusra bajta app chun lene se
            // wahi bajta rehta tha aur roz wali Lark
            // playlist kabhi shuru hi nahi hoti thi.
            // Lark na mile toh null — upar wala
            // jagane wala raasta (startWithoutSession)
            // Lark ko jaga kar playlist lagayega.
            else -> lark
        }
    }

    private fun pick(
        list: List<MediaController>
    ): MediaController? = pickFor("now_playing", list)

    private fun larkSession(): MediaController? =
        bestOf(
            sessions().filter {
                it.packageName == LARK_PACKAGE
            }
        )

    /** Usi app ka taaza sabse asal session. */
    private fun freshOf(
        controller: MediaController
    ): MediaController =
        bestOf(
            sessions().filter {
                it.packageName == controller.packageName
            }
        ) ?: controller

    /**
     * §426: session zinda hai ya nahi — asal gaana
     * load hai (naam/kataar/mediaId) toh play/pause/
     * next/previous sirf media session se hoga, Lark
     * screen ke saamne bilkul nahi aayega. Placeholder
     * ("Tap to play", khaali kataar) zinda nahi hai —
     * wahi ek cold haalat hai jahan Lark kholna +
     * tap chalega, fir wapas peeche bhej denge.
     */
    private fun sessionLoaded(
        controller: MediaController
    ): Boolean {
        if (realTitle(controller) != null) return true
        val queueId = try {
            controller.queue?.firstOrNull()?.queueId
        } catch (ignored: Throwable) {
            null
        }
        if (queueId != null) return true
        val mediaId = try {
            controller.metadata
                ?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        } catch (ignored: Throwable) {
            null
        }
        return !mediaId.isNullOrBlank()
    }

    /** Saamne wala package, screen seva se; na mile toh null. */
    private fun foregroundPackage(): String? = try {
        ScreenControlService.instance
            ?.foregroundApp()?.second
    } catch (ignored: Throwable) {
        null
    }

    /**
     * §426: kaam se pehle saamne wala app yaad karo.
     * User pehle se Lark me ho toh nishan lagao —
     * use wahan se wapas bhejna nahi hai. Screen
     * seva band ho toh previous null rahega, wapas
     * bhejna back-button par nirbhar hoga.
     */
    private fun capturePreviousApp() {
        if (previousPackage != null || userWasInLark) {
            return
        }
        val pkg = foregroundPackage() ?: return
        if (pkg == LARK_PACKAGE) {
            userWasInLark = true
        } else {
            previousPackage = pkg
        }
    }

    /**
     * §426: Lark saamne aa gaya ho toh user ko wapas
     * usi app par bhej do jahan woh pehle tha, gaana
     * peeche bajta rahega. Pehla raasta pichhle app
     * ko saamne lana (reorder, uski haalat bachi
     * rehti hai), na ho toh accessibility back.
     * Safalta jaanch kar: saamne Lark na raha ho
     * tabhi true. User pehle se Lark me tha ya Lark
     * saamne aaya hi nahi, toh kuch karna hi nahi.
     */
    private suspend fun restorePreviousApp(): Boolean {
        if (userWasInLark) return true
        // Lark khud saamne aata hai toh thodi der se
        // aata hai — turant jaanch par peeche dikhega
        // aur fir pop ho jayega. Chhota intezaar.
        if (previousPackage != null) delay(500L)
        val front = foregroundPackage()
        if (!larkBroughtFront && front != LARK_PACKAGE) {
            return true
        }
        if (front != null && front != LARK_PACKAGE) {
            // Lark peeche ja chuka hai (user khud gaya
            // ya system le gaya) — aur kuch mat karo.
            return true
        }
        if (!stillValid()) {
            revokedHit = true
            return false
        }
        val previous = previousPackage
        if (previous != null && previous != LARK_PACKAGE) {
            val launch = try {
                context.packageManager
                    .getLaunchIntentForPackage(previous)
            } catch (ignored: Throwable) {
                null
            }
            if (launch != null) {
                try {
                    launch.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    context.startActivity(launch)
                    firedSideEffect = true
                    if (awaitLarkBehind()) return true
                } catch (ignored: Throwable) {
                    // Back wala raasta abhi baki hai.
                }
            }
        }
        // Pichhla app na mile/na khule toh back dabao —
        // har dabav se pehle jaancho ki saamne abhi bhi
        // Lark hi hai, warna dabav pichhle app par
        // pad jayega.
        val service = ScreenControlService.instance
            ?: return false
        repeat(2) {
            if (foregroundPackage() != LARK_PACKAGE) {
                return true
            }
            if (!stillValid()) {
                revokedHit = true
                return false
            }
            val result = try {
                service.globalAction(
                    "back",
                    expectedPackage = LARK_PACKAGE,
                    stillValid = stillValid
                )
            } catch (ignored: Throwable) {
                ""
            }
            if (!result.contains("ho gaya")) {
                return false
            }
            firedSideEffect = true
            if (awaitLarkBehind()) return true
        }
        return foregroundPackage() != LARK_PACKAGE
    }

    /** Lark saamne se hate, utna intezaar karo. */
    private suspend fun awaitLarkBehind(): Boolean {
        // Screen seva hi na ho toh jaanch mumkin nahi —
        // launch intent fire ho chuka hai, use hi
        // saboot mano, jhootha nakami-note mat do.
        if (ScreenControlService.instance == null) {
            return true
        }
        repeat(6) {
            delay(250L)
            val front = foregroundPackage()
            if (front != null && front != LARK_PACKAGE) {
                return true
            }
        }
        return false
    }

    /**
     * §426: safal jawab ke saath wapas-bhejna jodo.
     * Wapas na bhej paye toh imaandar note — gaana
     * bajne ka daawa waisa hi sakht rahega, sirf
     * screen wali baat saaf boli jayegi.
     */
    private suspend fun withRestore(message: String): String =
        if (restorePreviousApp()) {
            message
        } else {
            message + " Lark screen par hi reh gaya, " +
                "peeche nahi bhej payi — back dabaa do, " +
                "gaana bajta rahega."
        }

    private fun appLabel(packageName: String): String {
        if (packageName == LARK_PACKAGE) return "Lark Player"
        if (packageName == context.packageName) return "Kiwi"
        return try {
            val info = context.packageManager
                .getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info)
                .toString()
        } catch (ignored: Throwable) {
            packageName
        }
    }

    /**
     * Metadata me asal gaane ka naam, warna null.
     * Placeholder haalat ("Lark Player / Tap to play",
     * khaali/unknown naam) asal naam nahi hai — aisi
     * haalat me chalane ko gaana load hi nahi hota.
     */
    private fun realTitle(controller: MediaController): String? {
        val meta = try {
            controller.metadata
        } catch (ignored: Throwable) {
            null
        } ?: return null
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.trim().orEmpty()
        if (artist.equals("Tap to play", ignoreCase = true)) {
            return null
        }
        val title = meta.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim().orEmpty()
            .ifBlank {
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?.trim().orEmpty()
            }
        if (title.isBlank()) return null
        val placeholder = setOf(
            "lark player", "tap to play", "unknown",
            "unknown title", "<unknown>", "no title"
        )
        if (title.lowercase() in placeholder) return null
        if (title.equals(
                appLabel(controller.packageName),
                ignoreCase = true
            )
        ) {
            return null
        }
        return title
    }

    /**
     * Asal me baj raha hai ya nahi. Sirf STATE_PLAYING
     * kaafi nahi (placeholder session bhi waisa dikh
     * sakta hai) aur isMusicActive toh bilkul nahi
     * (kisi bhi awaaz par true ho jata hai) — asal
     * gaane ka naam metadata me hona lazmi hai.
     */
    private fun isPlaying(controller: MediaController): Boolean =
        try {
            controller.playbackState?.state ==
                PlaybackState.STATE_PLAYING &&
                realTitle(controller) != null
        } catch (ignored: Throwable) {
            false
        }

    /**
     * Gaana bajne ki taraf hai (buffering/connecting
     * samet) — "baj raha hai" ka daawa isse nahi hota
     * (woh isPlaying ka sakht niyam hai), par pause/
     * toggle/rukne ki jaanch me buffering ko "ruka
     * hua" manna jhooth tha: pause ok milta, fir
     * buffered gaana baj uthta tha.
     */
    private fun isActive(controller: MediaController): Boolean =
        try {
            controller.playbackState?.state in setOf(
                PlaybackState.STATE_PLAYING,
                PlaybackState.STATE_BUFFERING,
                PlaybackState.STATE_CONNECTING
            ) && realTitle(controller) != null
        } catch (ignored: Throwable) {
            false
        }

    /**
     * State se bajne ki taraf hai, naam ho ya na ho.
     * Daawa ("baj raha hai") isse kabhi nahi banta —
     * woh isPlaying ka sakht niyam hai. Par pause/
     * toggle/pick me naam-na-hone ko "ruka hua"
     * manna jhooth tha: bina-tag/transition wala
     * gaana STATE_PLAYING me bajta rehta tha aur
     * pause bina dabaye ok mil jata tha.
     */
    private fun isAudibleState(
        controller: MediaController
    ): Boolean = try {
        controller.playbackState?.state in setOf(
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING
        )
    } catch (ignored: Throwable) {
        false
    }

    private fun describe(controller: MediaController): String {
        val meta = try {
            controller.metadata
        } catch (ignored: Throwable) {
            null
        }
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim().orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.trim().orEmpty()
            .ifBlank {
                meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?.trim().orEmpty()
            }
        val app = appLabel(controller.packageName)
        val song = when {
            title.isNotBlank() && artist.isNotBlank() ->
                "\"$title\" — $artist"
            title.isNotBlank() -> "\"$title\""
            else -> "gaane ka naam app ne nahi diya"
        }
        val state = try {
            controller.playbackState?.state
        } catch (ignored: Throwable) {
            null
        }
        return (when {
            isPlaying(controller) -> "Abhi baj raha hai: "
            state == PlaybackState.STATE_PLAYING ->
                // Session bajta dikhta hai par asal gaane
                // ka naam nahi — "baj raha hai" ka
                // daawa nahi, par ruka hua bhi nahi
                // bolenge.
                "Gaana bajta lag raha hai, par naam " +
                    "pakka nahi hai: "
            state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING ->
                "Gaana load ho raha hai: "
            else -> "Ruka hua hai: "
        }) + PromptFence.strip(song).take(200) + " ($app me)"
    }

    private fun permissionHint(): String =
        "Gaane ka naam padhne ke liye mujhe ek anumati " +
            "chahiye 🥺 Phone ki Settings me jaakar Kiwi ko " +
            "notification padhne ki anumati de do, fir main " +
            "chal raha gaana bata bhi dungi aur badal bhi " +
            "dungi. Bina anumati ke bhi play, pause, agla " +
            "aur pichhla gaana main kar sakti hu. " +
            "Anumati wali screen kholne ko bolo toh khol dungi."

    private fun nowPlaying(): String {
        if (!MusicListenerService.isEnabled(context)) {
            return permissionHint()
        }
        if (!MusicListenerService.isConnected()) {
            // Anumati hai, seva judi nahi — khaali
            // suchi ka matlab gaana band nahi hai.
            MusicListenerService.requestRebind(context)
            return "Gaana pakka nahi bata sakti — " +
                "notification seva abhi judi nahi hai. " +
                "Thodi der baad phir poochho, ya " +
                "Settings me Kiwi ki notification " +
                "anumati band karke phir chalu karo."
        }
        // §494 Kiwi fallback baj raha ho aur Lark na
        // baj raha ho toh wahi sach saaf bolo.
        if (JennaPlayer.isPlaying &&
            sessions().none {
                it.packageName == LARK_PACKAGE &&
                    isPlaying(it)
            }
        ) {
            return describeJenna()
        }
        // Session hi nahi toh bajne ka daawa kabhi nahi,
        // chahe phone par koi aur awaaz chal rahi ho.
        val controller = pick(sessions())
            ?: return "Abhi Lark me koi gaana nahi baj " +
                "raha. Lark Player kholne ko bolo toh " +
                "khol dungi 😊"
        return describe(controller)
    }

    /** Session ki asal position (ms), na mile toh -1. */
    private fun positionOf(
        controller: MediaController
    ): Long = try {
        val st = controller.playbackState
        if (st == null || st.position < 0L) {
            -1L
        } else {
            val speed = st.playbackSpeed
            val age = SystemClock.elapsedRealtime() -
                st.lastPositionUpdateTime
            if (speed > 0f && age in 0..10_000L) {
                st.position + (age * speed).toLong()
            } else {
                st.position
            }
        }
    } catch (ignored: Throwable) {
        -1L
    }

    /** Skip se pehle/baad ke gaane ki pehchan. */
    private data class TrackSnap(
        val title: String?,
        val mediaId: String?,
        val queueId: Long?,
        val positionMs: Long
    )

    private fun trackSnap(
        controller: MediaController
    ): TrackSnap {
        val mediaId = try {
            controller.metadata?.getString(
                MediaMetadata.METADATA_KEY_MEDIA_ID
            )?.trim()?.takeIf { it.isNotBlank() }
        } catch (ignored: Throwable) {
            null
        }
        val queueId = try {
            controller.playbackState
                ?.activeQueueItemId
                ?.takeIf { it >= 0L }
        } catch (ignored: Throwable) {
            null
        }
        return TrackSnap(
            title = realTitle(controller),
            mediaId = mediaId,
            queueId = queueId,
            positionMs = positionOf(controller)
        )
    }

    /**
     * Gaana asal me badla kya: alag mediaId/queueId/
     * naam, ya wahi gaana shuru se (repeat/previous
     * par position reset). Kuch load hi na tha aur
     * ab gaana aaya toh woh bhi badlav hai.
     */
    private fun trackChanged(
        before: TrackSnap,
        after: TrackSnap
    ): Boolean {
        if (before.mediaId != null &&
            after.mediaId != null &&
            before.mediaId != after.mediaId
        ) return true
        if (before.queueId != null &&
            after.queueId != null &&
            before.queueId != after.queueId
        ) return true
        if (before.title != null &&
            after.title != null &&
            before.title != after.title
        ) return true
        if (before.title == null &&
            before.mediaId == null &&
            (after.title != null ||
                after.mediaId != null)
        ) return true
        // Wahi gaana dobara shuru: position peeche
        // reset hua. Aage badhna badlav nahi hai.
        return before.positionMs > 3_000L &&
            after.positionMs >= 0L &&
            after.positionMs < before.positionMs - 2_000L
    }

    /**
     * Asal haalat bajne ki ho jaye, utna intezaar karo.
     * Jaanch sirf usi app ke taaza session par hoti hai
     * jise chalaya gaya tha (controller na diya ho toh
     * Lark) — session STATE_PLAYING ho aur metadata me
     * asal gaane ka naam ho, tabhi true. Kisi aur app
     * ki awaaz ya isMusicActive par kabhi nahi.
     */
    private suspend fun awaitPlaying(
        controller: MediaController?,
        timeoutMs: Long = 3000
    ): Boolean {
        val targetPackage = controller?.packageName ?: LARK_PACKAGE
        val deadline = SystemClock.elapsedRealtime() +
            minOf(timeoutMs, maxOf(0L, remainingMs() - 300L))
        // §411 Anti review: STATE_PLAYING + naam ke
        // saath position aage badhta bhi dikhe, tabhi
        // pakka. Kuch player position dete hi nahi
        // (-1) — wahan wahi gaana 900ms tak lagatar
        // bajta dikhe toh proof, warna seedhi aage
        // badh kar bajta gaana badal sakti thi.
        var proofTitle: String? = null
        var proofPos = -1L
        var proofSince = 0L
        while (true) {
            val playing = sessions().firstOrNull {
                it.packageName == targetPackage && isPlaying(it)
            } ?: controller?.takeIf { isPlaying(it) }
            if (playing != null) {
                val title = realTitle(playing)
                val pos = positionOf(playing)
                val now = SystemClock.elapsedRealtime()
                if (title != proofTitle) {
                    proofTitle = title
                    proofPos = pos
                    proofSince = now
                } else if (pos >= 0L && proofPos >= 0L &&
                    pos >= proofPos + 250L &&
                    now - proofSince >= 500L
                ) {
                    return true
                } else if ((pos < 0L || proofPos < 0L) &&
                    now - proofSince >= 900L
                ) {
                    return true
                }
            } else {
                proofTitle = null
                proofPos = -1L
                proofSince = 0L
            }
            if (!stillValid()) {
                revokedHit = true
                return false
            }
            val left = deadline -
                SystemClock.elapsedRealtime()
            if (left <= 0L) return false
            delay(minOf(300L, left))
        }
    }

    /** Asal haalat rukne ki ho jaye, utna intezaar karo. */
    private suspend fun awaitStopped(
        controller: MediaController?,
        timeoutMs: Long = 2500
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() +
            minOf(timeoutMs, maxOf(0L, remainingMs() - 300L))
        while (true) {
            // Rukne ka proof state se: us app ka koi
            // session bajne ki haalat me na ho. Naam
            // gayab hona rukna nahi hai — pehle naam
            // saaf hote hi "ruka" bol dete the, state
            // PLAYING rehte hue bhi.
            val pkg = controller?.packageName
            val playing = sessions().any {
                (pkg == null || it.packageName == pkg) &&
                    isAudibleState(it)
            } || (controller != null &&
                sessions().none {
                    it.packageName == pkg
                } && isAudibleState(controller))
            if (!playing) return true
            if (!stillValid()) {
                revokedHit = true
                return false
            }
            val left = deadline -
                SystemClock.elapsedRealtime()
            if (left <= 0L) return false
            delay(minOf(300L, left))
        }
    }

    /**
     * Session par play dabao. Session band/stopped haalat
     * me ho toh sirf play() aksar kuch nahi karta — pehle
     * kataar ka pehla gaana ya metadata wala gaana uthao,
     * fir play.
     */
    private fun pressPlay(controller: MediaController) {
        val controls = controller.transportControls
        val state = try {
            controller.playbackState?.state
        } catch (ignored: Throwable) {
            null
        }
        if (state == PlaybackState.STATE_NONE ||
            state == PlaybackState.STATE_STOPPED ||
            state == PlaybackState.STATE_ERROR
        ) {
            val queueId = try {
                controller.queue?.firstOrNull()?.queueId
            } catch (ignored: Throwable) {
                null
            }
            val mediaId = try {
                controller.metadata
                    ?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
            } catch (ignored: Throwable) {
                null
            }
            when {
                // Wahi gaana pehle: kataar ke pehle
                // gaane par koodna resume nahi hai —
                // ruka gaana chhod kar dusra baj jata
                // tha. Kataar-jump sirf placeholder
                // (naam hi nahi) par aakhri raasta hai.
                !mediaId.isNullOrBlank() -> {
                    controls.playFromMediaId(mediaId, null)
                    firedSideEffect = true
                }
                queueId != null &&
                    realTitle(controller) == null -> {
                    controls.skipToQueueItem(queueId)
                    firedSideEffect = true
                }
                else -> {
                    controls.prepare()
                    firedSideEffect = true
                }
            }
        }
        controls.play()
        firedSideEffect = true
    }

    private suspend fun control(
        action: String,
        query: String = ""
    ): String {
        // §491: naam wala gaana apna raasta lega —
        // kataar padhna, match, seedha wahi gaana.
        if (action == "play_named") {
            return playNamed(query)
        }
        // Seva judi na ho toh pause/toggle andha hai:
        // session dikhta hi nahi, "koi gaana nahi baj
        // raha" ok jhooth tha aur dabav bhi nahi
        // jata tha. Pause ka ek media-button dabav
        // bhej kar imaandar bina-proof jawab do;
        // toggle andha ulta pad sakta hai, woh nahi.
        if (!listenerReady() &&
            (action == "pause" || action == "toggle")
        ) {
            MusicListenerService.requestRebind(context)
            if (action == "pause" && !fireAllowed(500L)) {
                return deadlineMessage()
            }
            return if (action == "pause" &&
                mediaButton("pause")
            ) {
                "Pause ka dabav bhej diya, par " +
                    "notification seva judi na hone se " +
                    "ruka pakka nahi hai. Awaaz aati " +
                    "rahe toh Lark me rok do, aur " +
                    "Settings me Kiwi ki notification " +
                    "anumati band karke phir chalu karo."
            } else {
                "Gaana pakka nahi rok sakti — " +
                    "notification seva abhi judi nahi " +
                    "hai. Lark me rok do, aur Settings " +
                    "me Kiwi ki notification anumati " +
                    "band karke phir chalu karo."
            }
        }
        // Kataar me intezaar budget kha chuka ho toh
        // pehla dabav hi na jaye.
        if (!fireAllowed(3_000L)) return deadlineMessage()
        // §426: kuch dabane se pehle saamne wala app
        // yaad karo — Lark saamne lana pade toh gaana
        // bajte hi wapas yahin bhej denge.
        capturePreviousApp()
        // §494 Kiwi fallback baj/load ho toh pause/
        // next/previous/play wahi se chalega, jab tak
        // Lark khud na baj raha ho (Lark pehle wala
        // niyam waisa hi hai).
        if (JennaPlayer.isLoaded) {
            val larkNow = larkSession()
            val larkAudible = larkNow?.let {
                isAudibleState(it)
            } ?: false
            val ownRoute = when {
                JennaPlayer.isPlaying && !larkAudible ->
                    true
                !JennaPlayer.isPlaying &&
                    action in setOf(
                        "play", "toggle", "next", "previous"
                    ) &&
                    (larkNow == null ||
                        !sessionLoaded(larkNow)) -> true
                else -> false
            }
            if (ownRoute) {
                return withRestore(ownControl(action))
            }
        }
        val controller = pickFor(action, sessions())
        val wasPlaying = controller?.let {
            isAudibleState(it)
        } ?: false
        if (controller != null) {
            val done = try {
                transport(action, controller)
            } catch (ignored: Throwable) {
                null
            }
            if (done != null) {
                // §426: session se kaam ho gaya — Lark
                // khud saamne aa gaya ho toh wapas
                // pichhle app par bhej do.
                return withRestore(done)
            }
            // Rokna tha aur nahi ruka: play seedhi par
            // girna ulta kaam tha (toggle nakami par gaana
            // dobara baj jata tha) — imaandar nakami do.
            if (action == "pause" ||
                (action == "toggle" && wasPlaying)
            ) {
                return "Gaana rok nahi payi — abhi bhi " +
                    "baj raha ho sakta hai. Ek baar Lark " +
                    "me rok do, fir main sambhal lungi."
            }
            // §426: session zinda hai (asal gaana load)
            // toh foreground seedhi bilkul nahi chalegi
            // — Lark screen ke saamne laana user ko
            // nahi chahiye. Ek aur session-dabav +
            // jaanch, fir imaandar jawab bina Lark
            // khole. Skip dobara nahi hoga (ek next par
            // do gaane wala jaal).
            if (sessionLoaded(controller)) {
                if (fireAllowed(3_000L)) {
                    try {
                        pressPlay(freshOf(controller))
                    } catch (ignored: Throwable) {
                    }
                    if (awaitPlaying(controller)) {
                        return withRestore(
                            describe(freshOf(controller))
                        )
                    }
                    freshOf(controller).takeIf {
                        isAudibleState(it)
                    }?.let {
                        return withRestore(describe(it))
                    }
                }
                if (deadlineHit || revokedHit) {
                    return deadlineMessage()
                }
                return "Gaana session se shuru pakka " +
                    "nahi hua, aur Lark screen ke " +
                    "saamne nahi khola 🫠 Ek baar Lark " +
                    "khol kar gaana chala do, fir play, " +
                    "pause, agla, pichhla sab peeche se " +
                    "main kar dungi."
            }
            // Session placeholder hai ya dabav nahi
            // chala — cold haalat, Lark ko jaga kar
            // dobara koshish, fir imaandar jawab.
        }
        return when (action) {
            "pause" -> pauseWithoutSession()
            // Session par skip ho chuka ho (transport
            // ne dabav diya, bas bajna pakka nahi hua)
            // toh seedhi dobara skip nahi karegi —
            // ek "next" par do gaane aage ja rahe the.
            else -> startWithoutSession(
                action,
                alreadySkipped = controller != null &&
                    (action == "next" || action == "previous")
            )
        }
    }

    /**
     * Session hai toh dabav wahi jaye, fir asal haalat
     * jaanch kar jawab mile. Kaam na bane toh null —
     * upar wala jagane wala raasta chalega.
     */
    private suspend fun transport(
        action: String,
        controller: MediaController
    ): String? {
        val controls = controller.transportControls
        return when (action) {
            "play" -> {
                if (!fireAllowed(3_000L)) {
                    return deadlineMessage()
                }
                pressPlay(controller)
                if (awaitPlaying(controller)) {
                    describe(freshOf(controller))
                } else {
                    // Naam na aaya par session bajne ki
                    // haalat me hai: seedhi dobara
                    // dabav na mare, imaandar jawab do
                    // (describe naam-pakka-nahi bolta
                    // hai, darwaze ka ok bhi nakli naam
                    // par sach nahi hoga).
                    freshOf(controller).takeIf {
                        isAudibleState(it)
                    }?.let { describe(it) }
                }
            }
            "pause" -> {
                if (!isAudibleState(controller)) {
                    "Koi gaana baj hi nahi raha, rokne ko " +
                        "kuch hai hi nahi 😊"
                } else {
                    if (!fireAllowed(2_500L)) {
                        return deadlineMessage()
                    }
                    controls.pause()
                    firedSideEffect = true
                    if (awaitStopped(controller)) {
                        describe(freshOf(controller))
                    } else {
                        null
                    }
                }
            }
            "toggle" -> if (isAudibleState(controller)) {
                transport("pause", controller)
            } else {
                transport("play", controller)
            }
            "next", "previous" -> {
                if (!fireAllowed(3_600L)) {
                    return deadlineMessage()
                }
                // Skip se pehle gaane ki pehchan rakho:
                // pehle wahi gaana bajta rehne par bhi
                // safalta wala describe mil jata tha.
                val before = trackSnap(freshOf(controller))
                if (action == "next") {
                    controls.skipToNext()
                } else {
                    controls.skipToPrevious()
                }
                firedSideEffect = true
                delay(minOf(600L, maxOf(0L, remainingMs())))
                // Ruka hua tha toh agla/pichhla baja bhi do,
                // sirf badal kar chhodna kaam ka nahi.
                val fresh = freshOf(controller)
                if (!isPlaying(fresh) &&
                    fireAllowed(3_000L)
                ) {
                    pressPlay(fresh)
                }
                // Bajne ka proof awaitPlaying hi dega
                // (asal naam + position aage badhta).
                val playing = awaitPlaying(fresh)
                var current = freshOf(fresh)
                var changed = trackChanged(
                    before, trackSnap(current)
                )
                if (!changed) {
                    // Metadata peeche aa sakta hai —
                    // thoda aur dekho, dobara skip
                    // bilkul nahi (ek next, do gaane).
                    val waitUntil =
                        SystemClock.elapsedRealtime() +
                            minOf(
                                1_800L,
                                maxOf(
                                    0L, remainingMs() - 300L
                                )
                            )
                    while (!changed &&
                        SystemClock.elapsedRealtime() <
                        waitUntil
                    ) {
                        delay(300L)
                        current = freshOf(fresh)
                        changed = trackChanged(
                            before, trackSnap(current)
                        )
                    }
                }
                when {
                    changed && playing ->
                        describe(current)
                    changed &&
                        isAudibleState(current) ->
                        // Badlav pakka, bajne ka proof
                        // naam/position se nahi aaya —
                        // describe wahi imaandar bolega.
                        describe(current)
                    changed -> null
                    // Kuch load hi nahi tha aur ab bhi
                    // nahi: cold seedhi jagayegi (skip
                    // dobara nahi hoga, alreadySkipped).
                    before.title == null &&
                        before.mediaId == null &&
                        !isAudibleState(current) -> null
                    else ->
                        // Skip dabaa, par gaana badla
                        // dikha hi nahi — safalta ka
                        // daawa nahi, asal haalat saath.
                        "Gaana badla pakka nahi hua 🫠 " +
                            describe(current)
                }
            }
            else -> null
        }
    }

    /** Playlist kataar ka ek gaana. */
    private data class QueueSong(
        val queueId: Long,
        val title: String,
        val artist: String
    )

    /** §493: phone par mili gaane ki asal file. */
    private data class FileSong(
        val uri: Uri,
        val title: String,
        val artist: String,
        val source: String
    )

    /** Gaane padhne ki anumati hai kya (MediaStore
     *  ya All-files). Bina anumati MediaStore dusre
     *  app ke gaane dikhata hi nahi — wahi asal
     *  wajah ho sakti hai file na milne ki. */
    private fun audioReadGranted(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 30 &&
            Environment.isExternalStorageManager()
        ) {
            true
        } else {
            val permission = if (
                Build.VERSION.SDK_INT >= 33
            ) {
                android.Manifest.permission
                    .READ_MEDIA_AUDIO
            } else {
                android.Manifest.permission
                    .READ_EXTERNAL_STORAGE
            }
            context.checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED
        }
    } catch (ignored: Throwable) {
        false
    }

    /** MediaStore ke saare gaane (naam/gayak/file).
     *  Lark ke download gaane Music folder me hon
     *  toh anumati ke saath yahan dikhenge. */
    private fun mediaStoreSongs(): List<FileSong> {
        val found = ArrayList<FileSong>()
        try {
            val collection =
                MediaStore.Audio.Media
                    .EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DISPLAY_NAME
            )
            context.contentResolver.query(
                collection, projection, null, null, null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(
                    MediaStore.Audio.Media._ID
                )
                val titleCol = cursor.getColumnIndex(
                    MediaStore.Audio.Media.TITLE
                )
                val artistCol = cursor.getColumnIndex(
                    MediaStore.Audio.Media.ARTIST
                )
                val nameCol = cursor.getColumnIndex(
                    MediaStore.Audio.Media.DISPLAY_NAME
                )
                while (cursor.moveToNext() &&
                    found.size < 5000 &&
                    remainingMs() > 5_000L
                ) {
                    val id = if (idCol >= 0) {
                        cursor.getLong(idCol)
                    } else {
                        -1L
                    }
                    if (id < 0L) continue
                    val display = if (nameCol >= 0) {
                        cursor.getString(nameCol)
                            .orEmpty()
                    } else {
                        ""
                    }
                    val title = if (titleCol >= 0) {
                        cursor.getString(titleCol)
                            .orEmpty().trim()
                    } else {
                        ""
                    }.ifBlank {
                        display.substringBeforeLast(".")
                    }
                    if (title.isBlank()) continue
                    val artist = if (artistCol >= 0) {
                        cursor.getString(artistCol)
                            .orEmpty().trim()
                    } else {
                        ""
                    }
                    found += FileSong(
                        uri = Uri.withAppendedPath(
                            collection, id.toString()
                        ),
                        title = title,
                        artist = artist,
                        source = "MediaStore"
                    )
                }
            }
        } catch (ignored: Throwable) {
            // Anumati na ho toh khaali suchi — upar
            // wala diagnostic asal wajah bolega.
        }
        return found
    }

    /** Lark ke jaane-maane folder seedha padho.
     *  All-files anumati ho toh Android ke andar
     *  wala hissa bhi; bina anumati jo dikhe wahi.
     *  Gehrai seemit hai, poora phone nahi ghumega. */
    private fun folderSongs(): List<FileSong> {
        val found = ArrayList<FileSong>()
        val roots = listOf(
            "Music/Lark Player music",
            "Documents/Lark Player",
            "Music",
            "Download"
        )
        val audioExt = setOf(
            "mp3", "m4a", "aac", "ogg", "opus",
            "flac", "wav", "mp4", "webm"
        )
        fun scan(dir: File, depth: Int) {
            if (depth < 0 || found.size >= 5000) return
            val children = try {
                dir.listFiles()
            } catch (ignored: Throwable) {
                null
            } ?: return
            for (child in children) {
                if (found.size >= 5000 ||
                    remainingMs() <= 5_000L
                ) return
                try {
                    if (child.isDirectory) {
                        // Music/Download ke andar sirf
                        // ek teh aur — poora ped nahi.
                        if (depth > 0) scan(child, depth - 1)
                    } else if (
                        child.extension.lowercase() in
                        audioExt && child.length() > 0L
                    ) {
                        found += FileSong(
                            uri = Uri.fromFile(child),
                            title = child.nameWithoutExtension,
                            artist = "",
                            source = "folder"
                        )
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
        val base = try {
            Environment.getExternalStorageDirectory()
        } catch (ignored: Throwable) {
            null
        } ?: return found
        for (root in roots) {
            scan(File(base, root), 2)
        }
        // Ek hi file do raaste se aayi ho toh ek baar.
        return found.distinctBy { it.uri.toString() }
    }

    /** Session ke custom action ke naam — diagnostic
     *  ke liye, taaki pata chale Lark peeche se kya
     *  karne deta hai. */
    private fun customActionNames(
        controller: MediaController?
    ): List<String> = try {
        controller?.playbackState?.customActions
            .orEmpty().map { it.action }.take(12)
    } catch (ignored: Throwable) {
        emptyList()
    }

    /**
     * §493: Lark ko peeche se jagao, activity khole
     * bina — pehle browser judai, fir media service
     * ko media-button intent. User ne saaf mana kiya
     * hai Lark saamne kholna, isliye openLarkActivity
     * wala kadam yahan hai hi nahi. Session na mile
     * toh imaandar mana, chooser/activity kabhi nahi.
     */
    private suspend fun wakeLarkBackground():
        MediaController? {
        larkSession()?.let { return it }
        if (!fireAllowed(4_000L)) return null
        connectBrowser()?.let { return it }
        if (fireAllowed(2_400L)) {
            sendMediaButtonToLarkService()
            repeat(6) {
                delay(minOf(400L, maxOf(0L, remainingMs())))
                larkSession()?.let { return it }
            }
        }
        // §494 aur peeche wale raaste: Lark ki media
        // service ko bind karna (exported ho toh process
        // uth jata hai, screen nahi khulta) aur uske
        // media-button receiver ko seedha broadcast.
        // Activity/chooser wala kadam yahan bhi nahi.
        if (fireAllowed(3_600L)) {
            bindLarkMediaServices()
            broadcastMediaButtonToLark()
            repeat(8) {
                delay(minOf(400L, maxOf(0L, remainingMs())))
                larkSession()?.let { return it }
            }
        }
        if (fireAllowed(4_000L)) {
            connectBrowser()?.let { return it }
        }
        return larkSession()
    }

    /** Lark media service bind karo, judai pakad kar
     *  rakho taaki session zinda rahe. */
    private fun bindLarkMediaServices() {
        for (component in larkMediaServices()) {
            try {
                val intent = Intent().setComponent(component)
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(
                        name: ComponentName?,
                        service: IBinder?
                    ) {
                    }

                    override fun onServiceDisconnected(
                        name: ComponentName?
                    ) {
                    }
                }
                val bound = context.bindService(
                    intent, connection,
                    Context.BIND_AUTO_CREATE
                )
                if (bound) {
                    firedSideEffect = true
                    synchronized(BROWSER_LOCK) {
                        heldConnections += connection
                    }
                }
            } catch (ignored: Throwable) {
                // Exported na ho toh bind mana hoga —
                // agla raasta/fallback chalega.
            }
        }
    }

    /** Lark ke media-button receiver ko seedha play
     *  broadcast — kai player isi se uthte hain. */
    private fun broadcastMediaButtonToLark() {
        val receivers = try {
            context.packageManager.queryBroadcastReceivers(
                Intent(Intent.ACTION_MEDIA_BUTTON)
                    .setPackage(LARK_PACKAGE),
                0
            ).orEmpty()
        } catch (ignored: Throwable) {
            emptyList()
        }
        val targets: List<ComponentName?> =
            if (receivers.isEmpty()) {
                listOf(null)
            } else {
                receivers.mapNotNull { info ->
                    info.activityInfo?.let {
                        ComponentName(it.packageName, it.name)
                    }
                }
            }
        for (target in targets) {
            for (keyAction in listOf(
                KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP
            )) {
                try {
                    val intent =
                        Intent(Intent.ACTION_MEDIA_BUTTON)
                            .putExtra(
                                Intent.EXTRA_KEY_EVENT,
                                KeyEvent(
                                    keyAction,
                                    KeyEvent.KEYCODE_MEDIA_PLAY
                                )
                            )
                    if (target != null) {
                        intent.setComponent(target)
                    } else {
                        intent.setPackage(LARK_PACKAGE)
                    }
                    context.sendBroadcast(intent)
                    firedSideEffect = true
                } catch (ignored: Throwable) {
                    continue
                }
            }
        }
    }

    /** Session ki playlist kataar, naam sahit. Lark
     *  kataar deta hi nahi toh khaali suchi — wahi
     *  diagnostic hai, andaza nahi lagega. */
    private fun queueSongs(
        controller: MediaController
    ): List<QueueSong> = try {
        controller.queue.orEmpty().take(2000).mapNotNull {
            val title = it.description?.title
                ?.toString()?.trim().orEmpty()
            if (title.isBlank()) {
                null
            } else {
                QueueSong(
                    queueId = it.queueId,
                    title = title,
                    artist = it.description?.subtitle
                        ?.toString()?.trim().orEmpty()
                )
            }
        }
    } catch (ignored: Throwable) {
        emptyList()
    }

    /**
     * Naam milane ke liye saaf roop: chhote akshar,
     * nishan/viram hata kar, "spider-man" aur
     * "spider man" ek jaise. Boli ke faltu shabd
     * (wala/gaana/lagao) query se hat jate hain.
     */
    private fun normalizeName(text: String): String {
        val plain = Normalizer.normalize(
            text, Normalizer.Form.NFD
        ).replace(Regex("\\p{Mn}+"), "")
        return plain.lowercase()
            .replace("&", " and ")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    private fun queryTokens(query: String): List<String> {
        val filler = setOf(
            "wala", "wali", "wale", "gaana", "gana",
            "song", "lagao", "bajao", "play", "karo",
            "kar", "do", "na", "toh", "please", "the",
            "a", "an", "mujhe", "sunna", "hai"
        )
        // Dohraya shabd ek baar: "im back im back"
        // asal me "I'm Back" hai, do baar wala naam
        // koi gaana nahi hota.
        return normalizeName(query).split(" ")
            .filter { it.isNotBlank() && it !in filler }
            .distinct()
    }

    /**
     * §496 library ka ek gaana, match ke liye pehle
     * se saaf roop sahit — scan ke samay banta hai,
     * play_named par har baar normalize nahi hota.
     */
    private data class IndexedSong(
        val file: FileSong,
        val titleNorm: String,
        val artistNorm: String,
        val titleTokens: List<String>,
        val artistTokens: List<String>
    )

    private fun indexOf(file: FileSong): IndexedSong {
        val titleNorm = normalizeName(file.title)
        val artistNorm = normalizeName(file.artist)
        return IndexedSong(
            file = file,
            titleNorm = titleNorm,
            artistNorm = artistNorm,
            titleTokens = titleNorm.split(" ")
                .filter { it.isNotBlank() },
            artistTokens = artistNorm.split(" ")
                .filter { it.isNotBlank() }
        )
    }

    /** §496 scan ki hui library — ginati sahit, taaki
     *  diagnostic sach bole kya hai kya nahi. */
    private data class SongLibrary(
        val songs: List<IndexedSong>,
        val mediaCount: Int,
        val folderCount: Int,
        val scannedAtElapsedMs: Long,
        val permissionGranted: Boolean
    )

    /**
     * Sare gaane peeche scan karke library banao.
     * IO par chalta hai, app slow nahi hota. Cache
     * 10 minute taaza rehta hai; force par dobara
     * scan hota hai aur library taaza ho jati hai.
     * Dedup: ek hi naam do raaste (MediaStore +
     * folder) se aaye toh ek hi entry, singer wala
     * aur MediaStore wala pehle. Ek naam ke do alag
     * singer hon toh dono rehte hain.
     */
    private suspend fun songLibrary(
        force: Boolean
    ): SongLibrary = withContext(Dispatchers.IO) {
        synchronized(LIBRARY_LOCK) {
            val cached = cachedLibrary
            val now = SystemClock.elapsedRealtime()
            if (!force && cached != null &&
                now - cached.scannedAtElapsedMs <
                LIBRARY_FRESH_MS
            ) {
                return@synchronized cached
            }
            val media = mediaStoreSongs()
            val folder = folderSongs()
            val byTitle =
                LinkedHashMap<String, MutableList<FileSong>>()
            for (song in media + folder) {
                val key = normalizeName(song.title)
                if (key.isBlank()) continue
                val bucket = byTitle.getOrPut(key) {
                    mutableListOf()
                }
                val artistNorm =
                    normalizeName(song.artist)
                val same = bucket.indexOfFirst { old ->
                    val oldArtist =
                        normalizeName(old.artist)
                    oldArtist.isBlank() ||
                        artistNorm.isBlank() ||
                        oldArtist == artistNorm
                }
                if (same < 0) {
                    bucket += song
                } else {
                    val old = bucket[same]
                    val oldScore =
                        (if (old.artist.isNotBlank()) 2 else 0) +
                            (if (old.source == "MediaStore") 1 else 0)
                    val newScore =
                        (if (song.artist.isNotBlank()) 2 else 0) +
                            (if (song.source == "MediaStore") 1 else 0)
                    if (newScore > oldScore) {
                        bucket[same] = song
                    }
                }
            }
            val songs = byTitle.values.flatten()
                .map { indexOf(it) }
                .sortedBy { it.titleNorm }
            val library = SongLibrary(
                songs = songs,
                mediaCount = media.size,
                folderCount = folder.size,
                scannedAtElapsedMs =
                    SystemClock.elapsedRealtime(),
                permissionGranted = audioReadGranted()
            )
            // Samay ki tangi me scan kata ho toh aadhi
            // library cache me pakki mat karo — agla
            // scan phir pura karega.
            if (remainingMs() > 5_000L) {
                cachedLibrary = library
            }
            library
        }
    }

    /** Library ki ek-line haalat + kuch naam. */
    private fun libraryLine(library: SongLibrary): String {
        val artists = library.songs
            .map { it.artistNorm }
            .filter { it.isNotBlank() }
            .distinct().size
        val sample = if (library.songs.isEmpty()) {
            ""
        } else {
            val step = maxOf(
                1, library.songs.size / 10
            )
            val names = library.songs
                .filterIndexed { index, _ ->
                    index % step == 0
                }
                .take(10)
                .joinToString("; ") { song ->
                    PromptFence.strip(song.file.title)
                        .take(50) +
                        if (song.file.artist.isNotBlank()) {
                            " — " + PromptFence
                                .strip(song.file.artist)
                                .take(30)
                        } else {
                            ""
                        }
                }
            " Kuch naam: $names."
        }
        return "Library me kul ${library.songs.size} " +
            "alag gaane hain (MediaStore me " +
            "${library.mediaCount}, Lark folder me " +
            "${library.folderCount}), $artists singer " +
            "ke naam mile, gaane padhne ki anumati " +
            (if (library.permissionGranted) {
                "hai."
            } else {
                "nahi hai."
            }) + sample
    }

    /** scan_library: force scan, asal ginati jawab me. */
    private suspend fun scanLibraryReport(): String {
        val library = songLibrary(force = true)
        if (library.songs.isEmpty()) {
            return "Gaane scan ho gaye, par library " +
                "khaali mili 🫠 " + libraryLine(library) +
                if (!library.permissionGranted) {
                    " Settings me Kiwi ko gaane/file " +
                        "anumati de do, fir scan karo."
                } else {
                    ""
                }
        }
        return "Gaane scan ho gaye 😌 " +
            libraryLine(library) +
            " Ab naam galat bhi bolo toh paas wala " +
            "gaana dhoondh lungi, takkar ho toh naam " +
            "bata kar poochhungi."
    }

    /** Do shabdon me kitne akshar badalne padte hain. */
    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1,
                    curr[j - 1] + 1,
                    prev[j - 1] + cost
                )
            }
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[b.length]
    }

    /** Vowel hata kar iskeletan: sumbar/sombr dono
     *  "smbr" — suna-sunaya naam aise pakda jata hai. */
    private fun skeleton(word: String): String =
        word.filter { it !in "aeiou" }
            .ifBlank { word }

    /** Ek shabd dusre se kitna milta hai, 0..1. */
    private fun tokenQuality(a: String, b: String): Double {
        if (a == b) return 1.0
        if (minOf(a.length, b.length) >= 3 &&
            (b.startsWith(a) || a.startsWith(b))
        ) {
            return 0.88
        }
        if (a.length >= 4 && b.length >= 4 &&
            skeleton(a) == skeleton(b) &&
            skeleton(a).length >= 3
        ) {
            return 0.84
        }
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0.0
        val distance = editDistance(a, b)
        val similarity = 1.0 - distance.toDouble() / maxLen
        return when {
            distance <= 1 -> maxOf(similarity, 0.82)
            distance == 2 && maxLen >= 5 ->
                maxOf(similarity, 0.72)
            distance == 3 && maxLen >= 8 ->
                maxOf(similarity, 0.62)
            else -> similarity
        }
    }

    /**
     * Naam kitna pakka mila, 0..100. 70 se upar
     * bajane layak, usse neeche sirf "paas wala
     * naam" batane ke kaam ka.
     *
     * Kram: pura naam barabar, saare shabd naam me,
     * singer barabar, saare shabd naam+singer me,
     * shabd-jod barabar (imback = I'm Back), shabd-
     * seema par jod (spiderman = spider man), shabd-
     * shuruaat, fir fuzzy — spelling galti aur
     * suna-sunaya naam (sumbar = sombr; singer wala
     * match naam wale sombra se upar rehta hai, wahi
     * purani galti thi), aur shabd jod kar fuzzy
     * (takit = take it). Ek chhota shabd dusre shabd
     * ke beech me mile toh match nahi — "man" se
     * "manager" wala gaana nahi lagega, aur "sombr"
     * se "sombra" wala bhi nahi.
     */
    private fun scoreSong(
        tokens: List<String>,
        titleNorm: String,
        artistNorm: String,
        titleTokens: List<String>,
        artistTokens: List<String>
    ): Int {
        val raw = scoreSongRaw(
            tokens, titleNorm, artistNorm,
            titleTokens, artistTokens
        )
        if (raw >= 98) return raw
        // Slowed/remix/cover wala version asal gaane
        // se upar na aaye, jab tak user ne wahi na
        // manga ho.
        val versionWords = setOf(
            "slowed", "reverb", "remix", "sped",
            "nightcore", "karaoke", "instrumental",
            "cover", "live", "edit", "mix", "mashup"
        )
        val unaskedVersion = titleTokens.any {
            it in versionWords && it !in tokens
        }
        return if (unaskedVersion) {
            maxOf(0, raw - 8)
        } else {
            raw
        }
    }

    private fun scoreSongRaw(
        tokens: List<String>,
        titleNorm: String,
        artistNorm: String,
        titleTokens: List<String>,
        artistTokens: List<String>
    ): Int {
        if (tokens.isEmpty()) return 0
        val queryNorm = tokens.joinToString(" ")
        val queryCompact = tokens.joinToString("")
        val titleSet = titleTokens.toSet()
        val artistSet = artistTokens.toSet()
        val combinedSet = titleSet + artistSet
        if (titleNorm == queryNorm) return 100
        val titleCompact = titleTokens.joinToString("")
        if (queryCompact.length >= 4 &&
            titleCompact == queryCompact
        ) {
            return 98
        }
        if (tokens.all { it in titleSet }) {
            val extra = (titleTokens.size - tokens.size)
                .coerceAtLeast(0)
            return 97 - minOf(8, extra)
        }
        if (artistNorm.isNotBlank() &&
            artistNorm == queryNorm
        ) {
            return 92
        }
        if (tokens.all { it in combinedSet }) {
            val extra = (titleTokens.size +
                artistTokens.size - tokens.size)
                .coerceAtLeast(0)
            return 91 - minOf(6, extra)
        }
        // Shabd-seema par jod: query ke shabd jod kar
        // naam ke lagatar shabdon ke barabar hon.
        if (queryCompact.length >= 5) {
            var offset = 0
            val starts = HashSet<Int>()
            val ends = HashSet<Int>()
            for (token in titleTokens) {
                starts += offset
                offset += token.length
                ends += offset
            }
            var from = titleCompact.indexOf(queryCompact)
            while (from >= 0) {
                if (from in starts &&
                    from + queryCompact.length in ends
                ) {
                    return 88
                }
                from = titleCompact.indexOf(
                    queryCompact, from + 1
                )
            }
        }
        if (tokens.all { token ->
                token.length >= 3 &&
                    titleTokens.any {
                        it.startsWith(token)
                    }
            }
        ) {
            return 86
        }
        if (tokens.all { token ->
                token.length >= 3 &&
                    combinedSet.any {
                        it.startsWith(token)
                    }
            }
        ) {
            return 84
        }
        // Fuzzy: har bola shabd naam/singer ke kisi
        // shabd se kitna milta hai. Singer se mila
        // shabd zyada wazan rakhta hai — user singer
        // ka naam galat bolta hai, gaane ke naam ke
        // paas wale shabd par galat gaana nahi lagega.
        var qualitySum = 0.0
        var artistHits = 0
        var weakest = 1.0
        for (token in tokens) {
            val titleBest = titleTokens.maxOfOrNull {
                tokenQuality(token, it)
            } ?: 0.0
            val artistBest = artistTokens.maxOfOrNull {
                tokenQuality(token, it)
            } ?: 0.0
            val best = maxOf(titleBest, artistBest)
            if (artistBest >= titleBest &&
                artistBest >= 0.6
            ) {
                artistHits++
            }
            qualitySum += best
            weakest = minOf(weakest, best)
        }
        val avgQuality = qualitySum / tokens.size
        var fuzzy = 0
        if (weakest >= 0.6) {
            fuzzy = (50 + 30 * avgQuality +
                6.0 * artistHits / tokens.size).toInt()
        }
        // Shabd jod kar fuzzy: "takit" asal me
        // "take it" hai — bole shabd jod kar naam ke
        // lagatar shabdon ke jod se milao.
        var compactFuzzy = 0
        if (queryCompact.length >= 5) {
            val combined = titleTokens + artistTokens
            val maxWindow = minOf(
                combined.size, tokens.size + 2
            )
            var bestSimilarity = 0.0
            for (start in combined.indices) {
                var joined = ""
                for (end in start until
                    minOf(combined.size, start + maxWindow)) {
                    joined += combined[end]
                    if (joined.length <
                        queryCompact.length * 0.7 ||
                        joined.length >
                        queryCompact.length * 1.4
                    ) {
                        continue
                    }
                    val similarity = 1.0 -
                        editDistance(queryCompact, joined)
                            .toDouble() /
                        maxOf(queryCompact.length, joined.length)
                    if (similarity > bestSimilarity) {
                        bestSimilarity = similarity
                    }
                }
            }
            if (bestSimilarity >= 0.78) {
                compactFuzzy =
                    (50 + 32 * bestSimilarity).toInt()
            } else if (bestSimilarity >= 0.55) {
                compactFuzzy =
                    (bestSimilarity * 55).toInt()
            }
        }
        val best = maxOf(fuzzy, compactFuzzy)
        if (best > 0) return best
        // Bajane layak nahi, par "paas wala naam"
        // batane ke liye halka score rakho.
        return if (avgQuality >= 0.45) {
            (avgQuality * 55).toInt()
        } else {
            0
        }
    }

    private fun matchScore(
        query: String,
        title: String,
        artist: String
    ): Int {
        val titleNorm = normalizeName(title)
        val artistNorm = normalizeName(artist)
        return scoreSong(
            queryTokens(query),
            titleNorm,
            artistNorm,
            titleNorm.split(" ").filter { it.isNotBlank() },
            artistNorm.split(" ").filter { it.isNotBlank() }
        )
    }

    /** Rank ki hui ummeedwar suchi, sabse pakka pehle. */
    private data class Ranked<T>(
        val item: T,
        val title: String,
        val artist: String,
        val titleNorm: String,
        val score: Int,
        val index: Int
    )

    private fun rankLibrary(
        wanted: String,
        library: SongLibrary
    ): List<Ranked<IndexedSong>> {
        val tokens = queryTokens(wanted)
        return library.songs.withIndex()
            .map { (index, song) ->
                Ranked(
                    item = song,
                    title = song.file.title,
                    artist = song.file.artist,
                    titleNorm = song.titleNorm,
                    score = scoreSong(
                        tokens,
                        song.titleNorm,
                        song.artistNorm,
                        song.titleTokens,
                        song.artistTokens
                    ),
                    index = index
                )
            }
            .filter { it.score > 0 }
            .sortedWith(
                compareByDescending<Ranked<IndexedSong>> {
                    it.score
                }.thenBy { it.index }
            )
    }

    /**
     * §497 ek hi gaane ki do copy ka core naam:
     * bracket wala hissa ("(Spider-Man: Into the
     * Spider-Verse)", "[Official Audio]"), aakhir ke
     * tag shabd (official video/audio/lyrics) aur
     * feat. wala hissa hata kar normalize. Phone par
     * Sunflower ki do copy isi suffix ke farak se
     * takkar ban gayi thi — asal me ek hi gaana tha.
     */
    private fun coreTitleKey(title: String): String {
        var text = title
        repeat(3) {
            text = text.replace(
                Regex(
                    "\\([^()]*\\)|\\[[^\\[\\]]*\\]|" +
                        "\\{[^}]*\\}"
                ),
                " "
            )
        }
        val tokens = normalizeName(text).split(" ")
            .filter { it.isNotBlank() }
            .toMutableList()
        val featAt = tokens.indexOfFirst {
            it == "feat" || it == "ft" ||
                it == "featuring"
        }
        if (featAt > 0) {
            while (tokens.size > featAt) {
                tokens.removeAt(tokens.lastIndex)
            }
        }
        val tagWords = setOf(
            "official", "video", "audio", "lyrics",
            "lyric", "hd", "4k", "full", "visualizer",
            "mv", "song", "music"
        )
        while (tokens.size > 1 &&
            tokens.last() in tagWords
        ) {
            tokens.removeAt(tokens.lastIndex)
        }
        return tokens.joinToString(" ")
            .ifBlank { normalizeName(title) }
    }

    /** Singer ek hi hai ya ek taraf khaali hai. */
    private fun sameArtist(
        first: String,
        second: String
    ): Boolean {
        val firstNorm = normalizeName(first)
        val secondNorm = normalizeName(second)
        if (firstNorm.isBlank() ||
            secondNorm.isBlank() ||
            firstNorm == secondNorm
        ) {
            return true
        }
        val firstTokens = firstNorm.split(" ").toSet()
        val secondTokens = secondNorm.split(" ").toSet()
        return firstTokens.containsAll(secondTokens) ||
            secondTokens.containsAll(firstTokens)
    }

    /**
     * Ek hi gaane ki do copy takkar na banein (§497):
     * core naam barabar aur singer ek/khaali ho toh
     * dusri copy hat jati hai, sabse pakki (upar
     * wali) copy bajti hai. Asal alag gaane — core
     * naam alag, ya ek naam par do alag singer —
     * dono rehte hain, takkar par naam bata kar
     * poochha jayega.
     */
    private fun <T> distinctRanked(
        ranked: List<Ranked<T>>
    ): List<Ranked<T>> {
        val keptArtists =
            HashMap<String, MutableList<String>>()
        return ranked.filter { entry ->
            val core = coreTitleKey(entry.title)
                .ifBlank { entry.titleNorm }
            val artists = keptArtists.getOrPut(core) {
                mutableListOf()
            }
            val duplicate = artists.any {
                sameArtist(it, entry.artist)
            }
            if (!duplicate) artists += entry.artist
            !duplicate
        }
    }

    /** Paas wale naam gin kar batao, user chun sake. */
    private fun candidateNames(
        ranked: List<Ranked<*>>
    ): String = ranked.take(5)
        .mapIndexed { index, song ->
            "${index + 1}. \"" +
                PromptFence.strip(song.title).take(70) +
                "\"" +
                if (song.artist.isNotBlank()) {
                    " — " + PromptFence.strip(song.artist)
                        .take(40)
                } else {
                    ""
                }
        }
        .joinToString("; ")

    /** §494 Kiwi fallback ki asal haalat, saaf shabdon
     *  me — gaana Kiwi baja rahi hai, Lark nahi. */
    private fun describeJenna(): String {
        val song = JennaPlayer.current
            ?: return "Kiwi ke player me koi gaana load nahi hai."
        val naam = "\"" +
            PromptFence.strip(song.title).take(120) + "\"" +
            if (song.artist.isNotBlank()) {
                " — " + PromptFence.strip(song.artist).take(80)
            } else {
                ""
            }
        return if (JennaPlayer.isPlaying) {
            "Abhi baj raha hai: $naam " +
                "(Kiwi peeche baja rahi hai, Lark nahi)"
        } else {
            "Ruka hua hai: $naam " +
                "(Kiwi ke player me, Lark nahi)"
        }
    }

    /** §494 Kiwi player bajne ka sakht proof: wahi
     *  naam, isPlaying, position aage badhta dikhe. */
    private suspend fun awaitJennaPlaying(
        wanted: String,
        timeoutMs: Long = 6000
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() +
            minOf(timeoutMs, maxOf(0L, remainingMs() - 300L))
        var proofPos = -1L
        var proofSince = 0L
        while (true) {
            val song = JennaPlayer.current
            val nameOk = song != null &&
                matchScore(wanted, song.title, song.artist) >=
                PLAY_SCORE_MIN
            if (JennaPlayer.isPlaying && nameOk) {
                val pos = JennaPlayer.positionMs()
                val now = SystemClock.elapsedRealtime()
                if (proofSince == 0L) {
                    proofSince = now
                    proofPos = pos
                } else if (pos >= 0L && proofPos >= 0L &&
                    pos >= proofPos + 250L &&
                    now - proofSince >= 500L
                ) {
                    return true
                } else if ((pos < 0L || proofPos < 0L) &&
                    now - proofSince >= 900L
                ) {
                    return true
                }
            } else {
                proofSince = 0L
                proofPos = -1L
            }
            if (!stillValid()) {
                revokedHit = true
                return false
            }
            val left = deadline -
                SystemClock.elapsedRealtime()
            if (left <= 0L) return false
            delay(minOf(250L, left))
        }
    }

    /**
     * §494 Kiwi ka apna peeche wala player fallback.
     * Sirf tab jab Lark session na mile ya Lark file na
     * chalaye. Kataar phone ke saare gaane (naam se
     * dedup), chuna gaana pehle bajega, next/previous
     * wahi kataar se chalega. Screen kuch nahi khulta.
     * Safalta tabhi jab wahi naam asal me bajta dikhe.
     */
    private suspend fun jennaFallback(
        song: FileSong,
        files: List<FileSong>,
        wanted: String,
        larkBaat: String
    ): String {
        if (!fireAllowed(5_000L)) return deadlineMessage()
        // §497 kataar me bhi ek gaane ki ek hi copy —
        // core naam + singer se dedup, warna next par
        // wahi gaana dobara bajega.
        val keptArtists =
            HashMap<String, MutableList<String>>()
        val queue = ArrayList<JennaPlayer.Song>()
        var startIndex = -1
        // Chuna gaana kataar me pakka pehle mile.
        val ordered = listOf(song) + files.filter {
            it.uri != song.uri
        }
        for (file in ordered) {
            val key = coreTitleKey(file.title)
            if (key.isBlank()) continue
            val artists = keptArtists.getOrPut(key) {
                mutableListOf()
            }
            if (artists.any {
                    sameArtist(it, file.artist)
                }
            ) {
                continue
            }
            artists += file.artist
            if (file.uri == song.uri) {
                startIndex = queue.size
            }
            queue += JennaPlayer.Song(
                file.uri, file.title, file.artist
            )
            if (queue.size >= 2000) break
        }
        if (startIndex < 0) startIndex = 0
        val started = try {
            JennaPlayer.playQueue(context, queue, startIndex)
        } catch (ignored: Throwable) {
            false
        }
        firedSideEffect = true
        if (started && awaitJennaPlaying(song.title)) {
            return describeJenna() + " $larkBaat, isliye " +
                "Kiwi ne khud peeche baja diya — screen " +
                "par kuch nahi khula."
        }
        val wajah = JennaPlayer.lastError?.let {
            " Player ki galti: $it."
        } ?: ""
        return "\"" + PromptFence.strip(wanted).take(80) +
            "\" wala gaana peeche se nahi laga payi 🫠 " +
            "$larkBaat. Kiwi ke apne player se bhi baja " +
            "pakka nahi hua.$wajah Abhi: " + describeJenna()
    }

    /** §494 Kiwi player par play/pause/next/previous,
     *  asal haalat jaanch kar jawab. */
    private suspend fun ownControl(action: String): String {
        if (!fireAllowed(4_000L)) return deadlineMessage()
        val before = JennaPlayer.current?.title
        when (action) {
            "play" -> JennaPlayer.play(context)
            "pause" -> JennaPlayer.pause()
            "toggle" -> if (JennaPlayer.isPlaying) {
                JennaPlayer.pause()
            } else {
                JennaPlayer.play(context)
            }
            "next" -> JennaPlayer.next(context)
            "previous" -> JennaPlayer.previous(context)
            else -> return describeJenna()
        }
        firedSideEffect = true
        delay(minOf(700L, maxOf(0L, remainingMs())))
        if (action == "pause" ||
            (action == "toggle" && !JennaPlayer.isPlaying)
        ) {
            return if (!JennaPlayer.isPlaying) {
                describeJenna()
            } else {
                "Gaana rok nahi payi — abhi bhi baj " +
                    "raha ho sakta hai. " + describeJenna()
            }
        }
        val title = JennaPlayer.current?.title ?: ""
        if (awaitJennaPlaying(title, 4000)) {
            val badla = if ((action == "next" ||
                    action == "previous") &&
                before != null && before == title
            ) {
                " Gaana badla pakka nahi dikha."
            } else {
                ""
            }
            return describeJenna() + badla
        }
        return "Gaana Kiwi ke player se shuru pakka " +
            "nahi hua 🫠 " + describeJenna()
    }

    /** Playlist kataar batao — padhna hi hai, kuch
     *  bajega/badlega nahi. Kataar khaali mile toh
     *  wahi sach, taaki pata chale Lark kataar
     *  deta hai ya nahi. */
    private suspend fun queueList(): String {
        if (!MusicListenerService.isEnabled(context)) {
            return permissionHint()
        }
        if (!MusicListenerService.isConnected()) {
            MusicListenerService.requestRebind(context)
            return "Playlist kataar pakka nahi bata " +
                "sakti — notification seva abhi judi " +
                "nahi hai. Thodi der baad phir poochho."
        }
        // §493 diagnostic: kataar ke saath phone ke
        // gaane kitne dikhte hain aur anumati hai
        // ya nahi — naam wala raasta kahan atka hai
        // ek jaanch me pakka ho jayega.
        val jennaBaat = if (JennaPlayer.isLoaded) {
            " Kiwi player: " + describeJenna()
        } else {
            ""
        }
        // §496 library scan peeche (cache taaza ho
        // toh wahi) — ginati + kuch naam, taaki pata
        // rahe phone me kya hai kya nahi.
        val fileBaat = libraryLine(songLibrary(false))
        val controller = pickFor("play", sessions())
            ?: return "Playlist kataar khaali mili — " +
                "Lark ka session hi nahi mila, gaana " +
                "load hi nahi hai. $fileBaat$jennaBaat"
        val songs = queueSongs(freshOf(controller))
        if (songs.isEmpty()) {
            val actions =
                customActionNames(freshOf(controller))
            val actionBaat = if (actions.isEmpty()) {
                "Lark ke khaas button: koi nahi."
            } else {
                "Lark ke khaas button: " +
                    actions.joinToString(", ") {
                        PromptFence.strip(it).take(40)
                    } + "."
            }
            return "Playlist kataar khaali mili — " +
                "Lark ne kataar ke gaane diye hi nahi. " +
                "$fileBaat $actionBaat$jennaBaat " +
                describe(freshOf(controller))
        }
        val names = songs.take(30).mapIndexed { i, song ->
            "${i + 1}. " +
                PromptFence.strip(song.title).take(70)
        }.joinToString("; ")
        return "Playlist kataar me ${songs.size} gaane " +
            "hain: $names"
    }

    /** Library me sabse pakka naam match, bajane
     *  layak score ke saath hi. */
    private fun bestFileSong(
        wanted: String,
        library: SongLibrary
    ): FileSong? = distinctRanked(
        rankLibrary(wanted, library)
    ).firstOrNull { it.score >= PLAY_SCORE_MIN }
        ?.item?.file

    /**
     * §493: mili hui file Lark session ko peeche se
     * chalane ko do (playFromUri). Chooser/activity
     * wala kadam hai hi nahi — Lark ne file chalayi
     * nahi toh imaandar diagnostic, safalta tabhi
     * jab wahi naam asal me bajta dikhe.
     */
    private suspend fun playFileSong(
        controller: MediaController,
        song: FileSong,
        wanted: String
    ): Pair<Boolean, String> {
        val fresh = freshOf(controller)
        if (!fireAllowed(5_000L)) {
            return false to deadlineMessage()
        }
        try {
            context.grantUriPermission(
                LARK_PACKAGE, song.uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (ignored: Throwable) {
        }
        val extras = Bundle().apply {
            putString(
                MediaMetadata.METADATA_KEY_TITLE,
                song.title
            )
            if (song.artist.isNotBlank()) {
                putString(
                    MediaMetadata.METADATA_KEY_ARTIST,
                    song.artist
                )
            }
        }
        try {
            fresh.transportControls
                .playFromUri(song.uri, extras)
            firedSideEffect = true
            fresh.transportControls.play()
        } catch (ignored: Throwable) {
        }
        val playing = awaitPlaying(fresh, 6000)
        val after = freshOf(fresh)
        val afterTitle = realTitle(after)
        // Proof chune gaane ke asal naam par hai,
        // bole hue galat naam par nahi — warna
        // "sumbar" par sombra baj kar bhi safal
        // bol deta.
        val nameOk = afterTitle != null &&
            matchScore(song.title, afterTitle, "") >=
            PLAY_SCORE_MIN
        return when {
            playing && nameOk -> true to describe(after)
            playing -> false to
                "Manga wala gaana pakka nahi baja 🫠 " +
                    "File mili thi (\"" +
                    PromptFence.strip(song.title).take(80) +
                    "\"), par abhi yeh baj raha hai: " +
                    describe(after)
            else -> {
                val actions = customActionNames(after)
                val actionBaat = if (actions.isEmpty()) {
                    "Lark ne peeche se chalane ka koi " +
                        "khaas button bhi nahi diya."
                } else {
                    "Lark ke khaas button yeh hain: " +
                        actions.joinToString(", ") {
                            PromptFence.strip(it).take(40)
                        } + "."
                }
                false to ("\"" +
                    PromptFence.strip(wanted).take(80) +
                    "\" wala gaana peeche se nahi laga " +
                    "payi 🫠 File mil gayi thi (\"" +
                    PromptFence.strip(song.title).take(80) +
                    "\", ${song.source} se), par Lark ne " +
                    "use peeche se chalaya nahi. " +
                    "$actionBaat Abhi: " + describe(after))
            }
        }
    }

    /**
     * Naam se direct gaana, peeche se. Pehle library
     * scan/rank (galat naam bhi samjhe — §496), fir
     * faisla: takkar ho ya naam na mile toh bajta
     * gaana chhua hi nahi jata, paas wale naam jawab
     * me aate hain. Pakka ek gaana mile toh Lark
     * pehle (kataar skip / playFromUri), na chale
     * toh Kiwi khud peeche bajati hai, saaf bol kar.
     * Safalta tabhi jab wahi gaana asal naam ke saath
     * bajta dikhe. Screen/app/chooser kuch nahi
     * khulta.
     */
    private suspend fun playNamed(query: String): String {
        val wanted = query.trim()
        if (wanted.isBlank() ||
            queryTokens(wanted).isEmpty()
        ) {
            return "Kaunsa gaana lagau, naam khaali hai. " +
                "Gaane ka naam bolo, seedha wahi laga " +
                "dungi."
        }
        if (!fireAllowed(3_000L)) return deadlineMessage()
        capturePreviousApp()
        // §496 pehle library: scan peeche, rank peeche.
        // Naam pakka mile tabhi bajane wala kadam
        // fire hoga.
        var library = songLibrary(force = false)
        var ranked = distinctRanked(
            rankLibrary(wanted, library)
        )
        var top = ranked.firstOrNull()
        if ((top == null || top.score < PLAY_SCORE_MIN) &&
            SystemClock.elapsedRealtime() -
            library.scannedAtElapsedMs > 60_000L &&
            remainingMs() > 20_000L
        ) {
            // Library purani ho sakti hai — ek baar
            // taaza scan karke phir dhoondho.
            library = songLibrary(force = true)
            ranked = distinctRanked(
                rankLibrary(wanted, library)
            )
            top = ranked.firstOrNull()
        }
        // Lark kataar bhi ummeedwar hai, par sirf
        // pehle se zinda session ki — naam pakka hue
        // bina Lark jagaya bhi nahi jayega.
        var controller = pickFor("play", sessions())
        val queueRanked = if (controller != null &&
            sessionLoaded(controller)
        ) {
            val tokens = queryTokens(wanted)
            distinctRanked(
                queueSongs(freshOf(controller))
                    .withIndex()
                    .map { (index, song) ->
                        val titleNorm =
                            normalizeName(song.title)
                        val artistNorm =
                            normalizeName(song.artist)
                        Ranked(
                            item = song,
                            title = song.title,
                            artist = song.artist,
                            titleNorm = titleNorm,
                            score = scoreSong(
                                tokens,
                                titleNorm,
                                artistNorm,
                                titleNorm.split(" ")
                                    .filter { it.isNotBlank() },
                                artistNorm.split(" ")
                                    .filter { it.isNotBlank() }
                            ),
                            index = index
                        )
                    }
                    .filter { it.score > 0 }
                    .sortedWith(
                        compareByDescending<Ranked<QueueSong>> {
                            it.score
                        }.thenBy { it.index }
                    )
            )
        } else {
            emptyList()
        }
        val queueTop = queueRanked.firstOrNull()
        // Takkar jaanch dono suchi mila kar: ek hi
        // naam do jagah ho toh takkar nahi hai.
        val merged = distinctRanked(
            (ranked.map {
                Ranked<Any>(
                    it.item, it.title, it.artist,
                    it.titleNorm, it.score, it.index
                )
            } + queueRanked.map {
                Ranked<Any>(
                    it.item, it.title, it.artist,
                    it.titleNorm, it.score, it.index
                )
            }).sortedByDescending { it.score }
        )
        val mergedTop = merged.firstOrNull()
        if (mergedTop == null ||
            mergedTop.score < PLAY_SCORE_MIN
        ) {
            val paas = merged.filter { it.score >= 35 }
                .take(5)
            val paasBaat = if (paas.isEmpty()) {
                "Paas wala koi naam bhi nahi mila."
            } else {
                "Sabse paas wale naam yeh hain: " +
                    candidateNames(paas) +
                    ". Inme se hai toh pura naam bolo."
            }
            val anumatiBaat =
                if (!library.permissionGranted) {
                    " Gaane padhne ki anumati bhi nahi " +
                        "hai — Settings me Kiwi ko " +
                        "gaane/file anumati de do, fir " +
                        "scan karke naam bolo."
                } else {
                    ""
                }
            return withRestore(
                "\"" + PromptFence.strip(wanted)
                    .take(80) +
                    "\" wala gaana library ke " +
                    "${library.songs.size} gaano me " +
                    "pakka nahi mila 🫠 $paasBaat" +
                    anumatiBaat
            )
        }
        val second = merged.getOrNull(1)
        if (second != null &&
            second.score >= PLAY_SCORE_MIN &&
            mergedTop.score - second.score <=
            AMBIGUITY_MARGIN
        ) {
            val takkar = merged.filter {
                it.score >= PLAY_SCORE_MIN &&
                    mergedTop.score - it.score <=
                    AMBIGUITY_MARGIN + 4
            }.take(5)
            return withRestore(
                "\"" + PromptFence.strip(wanted)
                    .take(80) +
                    "\" se takkar ke gaane mile, galat " +
                    "wala chup-chaap nahi bajaya 🙈 " +
                    candidateNames(takkar) +
                    ". Kaunsa lagau, pura naam bolo."
            )
        }
        val files = library.songs.map { it.file }
        // Kataar wala pakka aur library se upar ho
        // toh Lark kataar se seedha wahi.
        if (queueTop != null &&
            queueTop.score >= PLAY_SCORE_MIN &&
            queueTop.score >= (top?.score ?: 0) &&
            controller != null
        ) {
            val fresh = freshOf(controller)
            val song = queueTop.item
            val currentTitle = realTitle(fresh)
            if (isPlaying(fresh) && currentTitle != null &&
                matchScore(song.title, currentTitle, "") >=
                PLAY_SCORE_MIN &&
                trackSnap(fresh).queueId == song.queueId
            ) {
                return withRestore(describe(fresh))
            }
            if (!fireAllowed(4_000L)) {
                return deadlineMessage()
            }
            try {
                fresh.transportControls
                    .skipToQueueItem(song.queueId)
                firedSideEffect = true
                fresh.transportControls.play()
            } catch (ignored: Throwable) {
            }
            val playing = awaitPlaying(fresh, 6000)
            val after = freshOf(fresh)
            val afterTitle = realTitle(after)
            val nameOk = afterTitle != null &&
                matchScore(song.title, afterTitle, "") >=
                PLAY_SCORE_MIN
            val queueOk =
                trackSnap(after).queueId == song.queueId
            if (playing && (nameOk || queueOk)) {
                if (JennaPlayer.isPlaying) JennaPlayer.pause()
                return withRestore(describe(after))
            }
            val fileBest = bestFileSong(wanted, library)
            if (fileBest != null && !playing) {
                return withRestore(
                    jennaFallback(
                        fileBest, files, wanted,
                        "Lark kataar wala gaana peeche " +
                            "se baja nahi paya"
                    )
                )
            }
            return withRestore(
                if (playing) {
                    "Manga wala gaana pakka nahi " +
                        "baja 🫠 Kataar me \"" +
                        PromptFence.strip(song.title)
                            .take(80) +
                        "\" mila tha, par abhi yeh " +
                        "baj raha hai: " +
                        describe(after)
                } else {
                    "Naam wala gaana kataar me " +
                        "mila (\"" +
                        PromptFence.strip(song.title)
                            .take(80) +
                        "\"), par baja pakka nahi " +
                        "hua 🫠 " + describe(after)
                }
            )
        }
        // Library wala pakka gaana: Lark pehle, na
        // chale toh Kiwi peeche.
        val fileBest = top?.takeIf {
            it.score >= PLAY_SCORE_MIN
        }?.item?.file
            ?: return withRestore(
                "\"" + PromptFence.strip(wanted)
                    .take(80) +
                    "\" wala gaana pakka nahi mila 🫠 " +
                    "Sabse paas wale naam: " +
                    candidateNames(merged.take(5)) + "."
            )
        if (controller == null ||
            !sessionLoaded(controller)
        ) {
            // Cold haalat: Lark ko peeche se jagao,
            // activity khole bina.
            controller = wakeLarkBackground() ?: controller
        }
        if (controller == null) {
            return withRestore(
                jennaFallback(
                    fileBest, files, wanted,
                    "Lark ka session peeche se jaga " +
                        "hi nahi"
                )
            )
        }
        val fresh = freshOf(controller)
        val (larkOk, larkMsg) =
            playFileSong(fresh, fileBest, wanted)
        if (larkOk) {
            if (JennaPlayer.isPlaying) JennaPlayer.pause()
            return withRestore(larkMsg)
        }
        if (deadlineHit || revokedHit) {
            return withRestore(larkMsg)
        }
        // Lark session mila par file chalayi nahi
        // (ya galat gaana baja) — galat gaana baj
        // raha ho toh pehle use roko, fir Kiwi
        // fallback sahi gaana peeche bajayegi.
        val afterFresh = freshOf(fresh)
        if (isAudibleState(afterFresh)) {
            try {
                afterFresh.transportControls.pause()
                firedSideEffect = true
            } catch (ignored: Throwable) {
            }
            delay(minOf(600L, maxOf(0L, remainingMs())))
        }
        return withRestore(
            jennaFallback(
                fileBest, files, wanted,
                "Lark ne file peeche se chalayi nahi"
            )
        )
    }

    /**
     * Bina session pause: Lark session asal me bajta
     * dikhe hi nahi toh rokne ko kuch pakka hai hi
     * nahi. Media-button dabav bhej kar "rok diya"
     * ka daawa nahi hota, kyunki bina session ke asal
     * haalat jaanchi hi nahi ja sakti.
     */
    private fun pauseWithoutSession(): String =
        // Darwaze ka ok isi prefix se banta hai —
        // pehle yeh line alag thi, ek hi haalat par
        // kabhi ok:true kabhi ok:false milta tha.
        "Koi gaana baj hi nahi raha, Lark me bajta " +
            "gaana dikh hi nahi raha 😊"

    /**
     * Bina session play/next/previous: pehle Lark ko
     * jagao, session mile toh wahi se chalao. Fir bhi na
     * baje toh imaandar jawab — jhootha "chala diya" nahi.
     */
    private suspend fun startWithoutSession(
        action: String,
        alreadySkipped: Boolean = false
    ): String {
        val woken = wakeLark()
        var skippedHere = false
        if (woken != null && action != "play" &&
            action != "toggle" && !alreadySkipped
        ) {
            // Agla/pichhla: pehle badlo, fir seedhi se
            // bajao. Skip fire hote hi nishan lagao —
            // seedhi ka skip kadam dusra skip karega
            // warna (ek "next" par do gaane).
            if (fireAllowed(2_400L)) {
                try {
                    if (action == "next") {
                        woken.transportControls.skipToNext()
                    } else {
                        woken.transportControls
                            .skipToPrevious()
                    }
                    firedSideEffect = true
                    skippedHere = true
                    delay(
                        minOf(600L, maxOf(0L, remainingMs()))
                    )
                } catch (ignored: Throwable) {
                }
            }
        }
        if (playLadder(
                woken, action,
                alreadySkipped || skippedHere
            )
        ) {
            // Seedhi tabhi true deti hai jab Lark session
            // asal gaane ke naam ke saath baj raha ho.
            // Seva band ho toh suchi khaali hogi, par
            // jagaya controller wahi proof deta hai.
            val fresh = larkSession() ?: woken
            if (fresh != null && isPlaying(fresh)) {
                // §426: cold haalat me Lark saamne aaya
                // tha — gaana bajte hi user ko wapas
                // usi app par bhej do jahan woh tha.
                return withRestore(describe(fresh))
            }
        }
        if (deadlineHit) return deadlineMessage()
        return if (!listenerReady()) {
            // Seva band ho toh seedhi ke baad wale
            // kadam proof bina bajte gaane par nahi
            // chalaye gaye — baja ho sakta hai, pakka
            // nahi hai. "Shuru nahi hua" jhooth hota.
            "Gaana shuru pakka nahi hai — " +
                "notification seva judi na hone se " +
                "asal haalat dekh nahi payi. Awaaz na " +
                "aaye toh Lark me playlist wala gaana " +
                "dabaa do, aur Settings me Kiwi ki " +
                "notification anumati band karke phir " +
                "chalu karo."
        } else if (larkOpened && screenSevaBand) {
            // §410 asal wajah saaf: band haalat me
            // Lark ke andar play dabana hi aakhri
            // pakka raasta hai aur woh screen seva
            // se hota hai, jo band hai.
            "Lark Player khola, par gaana shuru nahi " +
                "hua 🫠 Kiwi ki screen seva band hai, " +
                "isliye Lark ke andar play main khud " +
                "nahi dabaa payi. Ek baar screen seva " +
                "chalu kar do, fir band haalat se bhi " +
                "gaana main khud laga dungi. Abhi ke " +
                "liye playlist wala gaana ek baar " +
                "dabaa do."
        } else if (larkOpened) {
            "Lark Player khola, par gaana shuru nahi " +
                "hua 🫠 Ek baar Lark me apni playlist " +
                "wala gaana dabaa do, fir play, pause, " +
                "agla, pichhla sab main kar dungi."
        } else {
            // Lark khula hi nahi — "khola" bolna jhooth
            // tha. Asal haalat wahi bolo.
            "Lark Player khul hi nahi paya, isliye " +
                "gaana shuru nahi hua 🫠 Ek baar Lark " +
                "khol kar apni playlist wala gaana " +
                "dabaa do, fir play, pause, agla, " +
                "pichhla sab main kar dungi."
        }
    }

    /**
     * Band haalat se gaana bajane ki seedhi. Har kadam
     * ke baad asal haalat jaanchti hai; baja toh true.
     * Placeholder session ("Tap to play", khaali queue)
     * par akela play() no-op hai, isliye kadam kai hain.
     */
    private suspend fun playLadder(
        controller: MediaController?,
        action: String = "play",
        alreadySkipped: Boolean = false
    ): Boolean {
        // 1) Session ke raaste, ek-ek karke.
        val session = controller ?: larkSession()
        if (session != null) {
            val controls = session.transportControls
            val steps: List<() -> Unit> = listOf(
                { pressPlay(session) },
                {
                    // Khaali khoj = "kuch bhi bajao".
                    // §411 Anti review: audio-focus
                    // extras beasar hai (focus player
                    // khud maangta hai) — §410 wala
                    // extras hata diya, saada null.
                    controls.playFromSearch("", null)
                    firedSideEffect = true
                },
                {
                    controls.prepareFromSearch("", null)
                    firedSideEffect = true
                    controls.play()
                },
                {
                    // Skip sirf tab jab user ne agla/
                    // pichhla maanga ho aur skip abhi
                    // hua na ho. Pehle yeh kadam bina
                    // shart skipToNext karta tha: ek
                    // "next" par do gaane aage, "previous"
                    // par ulta agla, saada "play" par
                    // bina maange gaana badal jata tha.
                    if (!alreadySkipped &&
                        (action == "next" ||
                            action == "previous")
                    ) {
                        when (action) {
                            "next" -> {
                                controls.skipToNext()
                                firedSideEffect = true
                                controls.play()
                            }
                            "previous" -> {
                                controls.skipToPrevious()
                                firedSideEffect = true
                                controls.play()
                            }
                        }
                    }
                },
                {
                    // App ka apna play-jaisa custom
                    // action — sirf pakka play/resume
                    // aakar. Pehle substring "play" tha:
                    // "play_next", "playback_speed",
                    // hatta ki "toggle_display"
                    // (disPLAY) bhi match hokar bina
                    // maange chal sakta tha.
                    val custom = try {
                        session.playbackState?.customActions
                            ?.firstOrNull {
                                val a = it.action
                                    .lowercase()
                                a == "play" ||
                                    a == "resume" ||
                                    a == "toggle_play_pause" ||
                                    a == "play_pause" ||
                                    a.endsWith(".play") ||
                                    a.endsWith("/play") ||
                                    a.endsWith(":play") ||
                                    a.endsWith(".resume") ||
                                    a.endsWith("/resume")
                            }
                    } catch (ignored: Throwable) {
                        null
                    }
                    if (custom != null) {
                        controls.sendCustomAction(
                            custom.action, null
                        )
                        firedSideEffect = true
                    }
                }
            )
            for (step in steps) {
                // Har kadam se pehle ghadi: jaanch-
                // khidki na bache toh kadam fire hi
                // na ho (timeout ke baad asar band).
                if (!fireAllowed(1_800L)) return false
                try {
                    step()
                } catch (ignored: Throwable) {
                }
                if (awaitPlaying(session, 1800)) return true
                // §401: naam na mile par gaana baj raha
                // ho toh seedhi aage nahi badhegi —
                // playFromSearch gaana badal deta aur
                // toggle wala kadam bajta gaana band
                // kar sakta tha.
                if (isAudibleState(freshOf(session))) {
                    return false
                }
            }
        }
        // 1b) §410 Media-browser browse: placeholder
        // session par play/search no-op hai kyunki
        // chalane ko gaana load hi nahi. Lark ka
        // browser ped (playlist/recent/songs) khula
        // ho toh wahan se asal playable mediaId utha
        // kar playFromMediaId chalega — screen seva
        // ke bina bhi. Proof wahi sakht niyam:
        // session STATE_PLAYING + asal gaane ka naam.
        if (fireAllowed(9_000L)) {
            if (browseAndPlay(session)) return true
            val fresh = larkSession() ?: session
            if (fresh != null &&
                isAudibleState(freshOf(fresh))
            ) {
                return false
            }
        }
        // Seva judi na ho toh aage ke kadam (notification
        // tap / search intent / accessibility tap /
        // media-button) proof bina hain — baja hua
        // gaana pehchana nahi jayega aur kadam bajte
        // gaane par chalte rahenge. Session wale kadam
        // controller se proof de sakte the, wahi tak
        // rukna surakshit hai.
        if (!listenerReady()) return false
        // 2) "Tap to play" notification ka dabav.
        if (!fireAllowed(2_500L)) return false
        if (MusicListenerService.firePackagePlay(LARK_PACKAGE)) {
            firedSideEffect = true
            // §426: notification ka contentIntent Lark
            // ko saamne la sakta hai — nishan lagao,
            // wapas-bhejna jaanch kar hi hoga.
            larkBroughtFront = true
            if (awaitPlaying(null, 2500)) return true
        }
        // 3) Search-play intent seedha Lark ko.
        if (!fireAllowed(2_500L)) return false
        if (playFromSearchIntent()) {
            if (awaitPlaying(null, 2500)) return true
        }
        // 4) Accessibility se Lark ke andar play dabao.
        if (!fireAllowed(8_000L)) return false
        if (tapPlayInLark()) {
            if (awaitPlaying(null, 2500)) return true
        }
        // 5) Aakhri koshish: media-button dabav — par
        // sirf tab jab dabav ka nishana Lark pakka ho.
        // Aam dispatchMediaKeyEvent aakhri baje app ko
        // jata hai: Lark ka session hi na ho, ya dusra
        // app bajne ki haalat me ho, toh yeh kadam
        // dusra app baja sakta tha (roz wali playlist
        // ki jagah kuch aur). Lark session maujood ho
        // aur koi dusra app bajne ki haalat me na ho,
        // tabhi yeh kadam chalega; warna chhod do —
        // imaandar nakami upar wala dega.
        if (!fireAllowed(2_000L)) return false
        val allSessions = sessions()
        val larkIsTarget =
            allSessions.any { it.packageName == LARK_PACKAGE } &&
                allSessions.none {
                    it.packageName != LARK_PACKAGE &&
                        isAudibleState(it)
                }
        if (!larkIsTarget) return false
        mediaButton("play")
        return awaitPlaying(null, 2000)
    }

    /**
     * "Gaana bajao" wala search intent Lark ko bhejo —
     * jo player ise samajhta hai woh khud playlist utha
     * kar baja deta hai.
     */
    private fun playFromSearchIntent(): Boolean = try {
        val intent = Intent(
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
        ).setPackage(LARK_PACKAGE)
            .putExtra(SearchManager.QUERY, "")
            .putExtra(
                MediaStore.EXTRA_MEDIA_FOCUS,
                "vnd.android.cursor.item/audio"
            )
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        firedSideEffect = true
        // §426: yeh kadam Lark ko saamne la sakta hai
        // — gaana bajte hi wapas bhejna lagega.
        larkBroughtFront = true
        larkOpened = true
        true
    } catch (ignored: Throwable) {
        false
    }

    /**
     * §410 Media-browser ped se asal gaana uthao.
     * Placeholder session ("Tap to play", khaali
     * queue) par play/search/custom sab no-op hai —
     * chalane ko kuch load hi nahi. Player ka
     * browser ped khula ho toh playlist/recent/
     * favourite wali shakha pehle, fir songs, wahan
     * se playable mediaId par playFromMediaId.
     * Ped band ho ya khaali ho toh chup chaap false —
     * seedhi ke agle kadam chalenge. Daawa kabhi
     * nahi: baja tabhi true jab session asal gaane
     * ke naam ke saath STATE_PLAYING ho.
     */
    private suspend fun browseAndPlay(
        session: MediaController?
    ): Boolean {
        var browser = heldBrowser?.takeIf {
            try {
                it.isConnected
            } catch (ignored: Throwable) {
                false
            }
        }
        if (browser == null) {
            connectBrowser()
            browser = heldBrowser?.takeIf {
                try {
                    it.isConnected
                } catch (ignored: Throwable) {
                    false
                }
            } ?: return false
        }
        val root = try {
            browser.root
        } catch (ignored: Throwable) {
            null
        } ?: return false
        val controller = larkSession() ?: session
            ?: try {
                MediaController(
                    context, browser.sessionToken
                )
            } catch (ignored: Throwable) {
                null
            }
            ?: return false
        val controls = controller.transportControls
        // Proof bhi usi controller par: browser-token
        // wala controller session suchi me nahi hota,
        // aur pehle proofController null reh jata tha —
        // gaana bajte hue bhi awaitPlaying kabhi safal
        // nahi hota tha aur kataar agla ummeedvaar
        // chala deti thi.
        val proofController = controller

        fun branchScore(title: String): Int {
            val t = title.lowercase()
            return when {
                "playlist" in t || "recent" in t ||
                    "history" in t || "favourite" in t ||
                    "favorite" in t || "liked" in t ||
                    "last played" in t -> 3
                "song" in t || "all" in t ||
                    "music" in t -> 2
                "album" in t || "artist" in t ||
                    "folder" in t || "genre" in t -> 1
                else -> 0
            }
        }

        // Shakha kataar: zyada score pehle, kam
        // gehraai pehle. Node/gehraai seema-band —
        // bada ped seedhi ko latka nahi sakta.
        data class Branch(
            val mediaId: String,
            val depth: Int,
            val score: Int
        )
        val queue = ArrayDeque<Branch>()
        queue.addLast(Branch(root, 0, 2))
        val visited = HashSet<String>()
        data class Cand(
            val mediaId: String,
            val score: Int,
            val order: Int,
            val uri: android.net.Uri?
        )
        val candidates = mutableListOf<Cand>()
        var order = 0
        while (queue.isNotEmpty() &&
            visited.size < 40 &&
            candidates.size < 12
        ) {
            if (!stillValid()) {
                revokedHit = true
                return false
            }
            if (remainingMs() < 3_500L) {
                deadlineHit = true
                break
            }
            val branch = queue.maxWithOrNull(
                compareBy<Branch> { it.score }
                    .thenBy { -it.depth }
            ) ?: break
            queue.remove(branch)
            if (!visited.add(branch.mediaId)) continue
            val children = loadChildren(
                browser, branch.mediaId
            ) ?: continue
            for (item in children.take(60)) {
                val id = item.mediaId
                    ?.takeIf { it.isNotBlank() }
                    ?: continue
                val title = item.description?.title
                    ?.toString().orEmpty()
                if (item.isPlayable) {
                    candidates += Cand(
                        id, branch.score, order++,
                        try {
                            item.description?.mediaUri
                        } catch (ignored: Throwable) {
                            null
                        }
                    )
                }
                if (item.isBrowsable &&
                    branch.depth < 3 &&
                    id !in visited
                ) {
                    queue.addLast(
                        Branch(
                            id,
                            branch.depth + 1,
                            maxOf(
                                branchScore(title),
                                // Playlist shakha ke
                                // andar ki playlist bhi
                                // utni hi khaas hai.
                                if (branch.score >= 3) {
                                    3
                                } else {
                                    0
                                }
                            )
                        )
                    )
                }
            }
            // Roz wali (playlist/recent) shakha se
            // gaana mil gaya toh ped aur nahi khodna.
            if (candidates.any { it.score >= 3 }) break
        }
        val ranked = candidates
            .distinctBy { it.mediaId }
            .sortedWith(
                compareByDescending<Cand> { it.score }
                    .thenBy { it.order }
            )
            .take(3)
        for (cand in ranked) {
            val mediaId = cand.mediaId
            if (!fireAllowed(2_800L)) return false
            try {
                controls.playFromMediaId(mediaId, null)
                firedSideEffect = true
            } catch (ignored: Throwable) {
                continue
            }
            if (awaitPlaying(proofController, 2500)) {
                return true
            }
            // §411 Anti: playFromMediaId no-op ho aur
            // browse item apna content URI de raha ho
            // toh wahi URI ACTION_VIEW se seedha Lark
            // ko do (m3u/audio). URI sirf Lark ke apne
            // ped se aaya hai — andaaze wala gaana
            // kabhi nahi, roz wali playlist hi.
            val uri = cand.uri
            if (uri != null &&
                (uri.scheme == "content" ||
                    uri.scheme == "file") &&
                fireAllowed(2_800L) &&
                viewUriInLark(uri)
            ) {
                if (awaitPlaying(proofController, 2500)) {
                    return true
                }
            }
            // Naam bina baj raha ho toh dusra gaana
            // mat chalao — seedhi yahin rukegi.
            val fresh = larkSession() ?: proofController
            if (fresh != null &&
                isAudibleState(freshOf(fresh))
            ) {
                return false
            }
        }
        return false
    }

    /**
     * §411: browse item ka content URI Lark ko
     * ACTION_VIEW se do. Type URI se: .m3u/.m3u8
     * playlist type, warna audio. Grant sirf
     * content URI par, package Lark pakka.
     */
    private fun viewUriInLark(uri: android.net.Uri): Boolean =
        try {
            val path = uri.toString().lowercase()
            val type = when {
                path.endsWith(".m3u") ||
                    path.endsWith(".m3u8") ->
                    "application/vnd.apple.mpegurl"
                else -> "audio/*"
            }
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, type)
                .setPackage(LARK_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (uri.scheme == "content") {
                intent.addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            context.startActivity(intent)
            firedSideEffect = true
            larkOpened = true
            larkBroughtFront = true
            true
        } catch (ignored: Throwable) {
            false
        }

    /** Browser ped ki ek shakha ke bacche, seema ke saath. */
    private suspend fun loadChildren(
        browser: MediaBrowser,
        parentId: String
    ): List<MediaBrowser.MediaItem>? {
        val cap = minOf(
            2_500L, maxOf(0L, remainingMs() - 3_000L)
        )
        if (cap <= 0L) return null
        return withTimeoutOrNull(cap) {
            suspendCancellableCoroutine { cont ->
                val callback = object :
                    MediaBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(
                        parentId: String,
                        children: MutableList<
                            MediaBrowser.MediaItem>
                    ) {
                        try {
                            browser.unsubscribe(parentId)
                        } catch (ignored: Throwable) {
                        }
                        if (cont.isActive) {
                            cont.resume(children.toList())
                        }
                    }

                    override fun onError(parentId: String) {
                        try {
                            browser.unsubscribe(parentId)
                        } catch (ignored: Throwable) {
                        }
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                }
                try {
                    browser.subscribe(parentId, callback)
                } catch (ignored: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
                cont.invokeOnCancellation {
                    try {
                        browser.unsubscribe(parentId)
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * Accessibility anumati mili ho toh Lark khol kar
     * uske andar ka play button dabao — bina user ke
     * haath lagaye. Anumati na ho toh chup chaap false;
     * imaandar jawab upar wala dega.
     */
    private suspend fun tapPlayInLark(): Boolean {
        val service = ScreenControlService.instance
        if (service == null) {
            // §410: seva band hai — yeh asal wajah
            // nakami ke jawab me jayegi, chhupi nahi
            // rahegi (v188 me user ko sirf "playlist
            // dabao" mila, wajah mili hi nahi).
            screenSevaBand = true
            return false
        }
        if (!openLarkActivity()) return false
        // §410: Lark khulne par splash/ad/mini-player
        // der se aata hai — ek hi 1.8s jaanch par
        // play button aksar screen par hota hi nahi
        // tha. Kuch baar, thodi-thodi der par, wahi
        // pakke label khojo (exact hi, "Playlists"
        // kabhi nahi dabega).
        // §411 Anti: exact label fragile hai —
        // anchored regex (play all/shuffle/play/
        // resume/tap to play) + resource-id wala
        // play button. "Playlists" anchored regex
        // se kabhi nahi dabega.
        repeat(4) {
            delay(minOf(1400L, maxOf(0L, remainingMs())))
            if (!fireAllowed(400L)) return false
            val result = try {
                service.tapByPattern(
                    Regex(
                        "(?i)^(play all|shuffle( play)?|" +
                            "play|resume( playing)?|" +
                            "tap to play)$"
                    ),
                    Regex(
                        "(?i)(^|[_/])(btn_?play|play_?btn|" +
                            "play|resume)([_/]|$)"
                    ),
                    LARK_PACKAGE,
                    stillValid = stillValid
                )
            } catch (ignored: Throwable) {
                ""
            }
            if (result.contains("ho gaya")) {
                firedSideEffect = true
                return true
            }
        }
        return false
    }

    /**
     * Lark ko jagao, bina user ke haath lagaye:
     * 1) media-browser judai — app ka session service
     *    uth jata hai aur asal controller milta hai.
     * 2) service ko seedha media-button intent.
     * 3) app khol kar session aane ka intezaar.
     * Jo pehle session de de, wahi controller lautao.
     */
    private suspend fun wakeLark(): MediaController? {
        larkSession()?.let { return it }
        if (!fireAllowed(4_000L)) return null
        connectBrowser()?.let { return it }
        if (fireAllowed(2_400L)) {
            sendMediaButtonToLarkService()
            repeat(6) {
                delay(minOf(400L, maxOf(0L, remainingMs())))
                larkSession()?.let { return it }
            }
        }
        if (!fireAllowed(4_800L)) return null
        openLarkActivity()
        repeat(12) {
            delay(minOf(400L, maxOf(0L, remainingMs())))
            larkSession()?.let { return it }
        }
        if (!fireAllowed(4_000L)) return null
        return connectBrowser()
    }

    /** Lark ke media service hisse (browser/session). */
    private fun larkMediaServices(): List<ComponentName> {
        val found = LinkedHashSet<ComponentName>()
        for (action in listOf(
            "android.media.browse.MediaBrowserService",
            "android.media.session.MediaSessionService"
        )) {
            try {
                val intent = Intent(action).setPackage(LARK_PACKAGE)
                val services = context.packageManager
                    .queryIntentServices(intent, 0)
                for (info in services.orEmpty()) {
                    val service = info.serviceInfo ?: continue
                    found += ComponentName(
                        service.packageName, service.name
                    )
                }
            } catch (ignored: Throwable) {
                // Suchi na mile toh agla raasta chalega.
            }
        }
        return found.toList()
    }

    /**
     * Media-browser se jud kar Lark ka session uthao.
     * Judai pakad kar rakhi jati hai taaki session zinda
     * rahe; purani judai pehle band hoti hai.
     */
    private suspend fun connectBrowser(): MediaController? {
        for (component in larkMediaServices().take(2)) {
            val cap = minOf(
                4000L, maxOf(0L, remainingMs() - 300L)
            )
            if (cap <= 0L) {
                deadlineHit = true
                return null
            }
            val controller = withTimeoutOrNull(cap) {
                suspendCancellableCoroutine<MediaController?> { cont ->
                    var browser: MediaBrowser? = null
                    // Timeout/cancel ke baad der se aaya
                    // onConnected purani judai ko held
                    // bana kar nayi maang ki judai kaat
                    // deta tha. Zinda-nishan + taala:
                    // mari maang ki callback sirf apni
                    // judai band karegi, held ko haath
                    // nahi lagayegi.
                    val alive =
                        java.util.concurrent.atomic
                            .AtomicBoolean(true)
                    val callback = object :
                        MediaBrowser.ConnectionCallback() {
                        override fun onConnected() {
                            val token = try {
                                browser?.sessionToken
                            } catch (ignored: Throwable) {
                                null
                            }
                            if (token == null || !alive.get() ||
                                !cont.isActive
                            ) {
                                try {
                                    browser?.disconnect()
                                } catch (ignored: Throwable) {
                                }
                                if (cont.isActive) {
                                    cont.resume(null)
                                }
                                return
                            }
                            synchronized(BROWSER_LOCK) {
                                if (!alive.get()) {
                                    try {
                                        browser?.disconnect()
                                    } catch (
                                        ignored: Throwable
                                    ) {
                                    }
                                    if (cont.isActive) {
                                        cont.resume(null)
                                    }
                                    return
                                }
                                heldBrowser?.let { old ->
                                    if (old !== browser) {
                                        try {
                                            old.disconnect()
                                        } catch (
                                            ignored: Throwable
                                        ) {
                                        }
                                    }
                                }
                                heldBrowser = browser
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    try {
                                        MediaController(context, token)
                                    } catch (ignored: Throwable) {
                                        null
                                    }
                                )
                            }
                        }

                        override fun onConnectionFailed() {
                            // Nakami par judai band karo:
                            // warna browser service se
                            // bandha rehta aur held mari
                            // judai pakde rehta tha.
                            synchronized(BROWSER_LOCK) {
                                if (heldBrowser === browser) {
                                    heldBrowser = null
                                }
                            }
                            try {
                                browser?.disconnect()
                            } catch (ignored: Throwable) {
                            }
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onConnectionSuspended() {
                            // Suspended bhi wahi: judai
                            // band, held saaf — agli
                            // koshish taazi judai banayegi,
                            // mari judai par nahi atkegi.
                            synchronized(BROWSER_LOCK) {
                                if (heldBrowser === browser) {
                                    heldBrowser = null
                                }
                            }
                            try {
                                browser?.disconnect()
                            } catch (ignored: Throwable) {
                            }
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    browser = try {
                        MediaBrowser(context, component, callback, null)
                    } catch (ignored: Throwable) {
                        null
                    }
                    if (browser == null) {
                        if (cont.isActive) cont.resume(null)
                    } else {
                        try {
                            browser.connect()
                            // Nishan judai asal me shuru
                            // hone ke baad hi — connect
                            // gir jaye toh kuch fire
                            // nahi hua tha.
                            firedSideEffect = true
                        } catch (ignored: Throwable) {
                            try {
                                browser.disconnect()
                            } catch (ignored2: Throwable) {
                            }
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    cont.invokeOnCancellation {
                        synchronized(BROWSER_LOCK) {
                            alive.set(false)
                            if (heldBrowser === browser) {
                                heldBrowser = null
                            }
                        }
                        try {
                            browser?.disconnect()
                        } catch (ignored: Throwable) {
                        }
                    }
                }
            }
            if (controller != null) return controller
        }
        return null
    }

    /**
     * Lark ke media service ko seedha play wala media-
     * button intent bhejo — kai player isi se uthte hain.
     * Background rok lage toh chup chaap agla raasta.
     */
    private fun sendMediaButtonToLarkService() {
        for (component in larkMediaServices()) {
            for (keyAction in listOf(
                KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP
            )) {
                try {
                    val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
                        .setComponent(component)
                        .putExtra(
                            Intent.EXTRA_KEY_EVENT,
                            KeyEvent(
                                keyAction,
                                KeyEvent.KEYCODE_MEDIA_PLAY
                            )
                        )
                    context.startService(intent)
                    firedSideEffect = true
                } catch (ignored: Throwable) {
                    // Ek hisse/dabav ki nakami baaki
                    // ko na roke — agla try karo.
                    continue
                }
            }
        }
    }

    /**
     * Bina anumati wala raasta: media button ka sanket
     * aakhri baje app ko jata hai. Yeh sirf dabav bhejta
     * hai — asal me baja ya nahi, bulane wala jaanchta
     * hai. Yahan se safalta ka daawa kabhi nahi hota.
     */
    private fun mediaButton(action: String): Boolean {
        val keyCode = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        return try {
            val audio = context.getSystemService(
                Context.AUDIO_SERVICE
            ) as? AudioManager ?: return false
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            )
            firedSideEffect = true
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, keyCode)
            )
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun openLarkActivity(): Boolean {
        val launch = try {
            context.packageManager
                .getLaunchIntentForPackage(LARK_PACKAGE)
        } catch (ignored: Throwable) {
            null
        } ?: return false
        return try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            firedSideEffect = true
            larkOpened = true
            larkBroughtFront = true
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun openLark(): String =
        if (openLarkActivity()) {
            "Lark Player khol diya 🎵"
        } else {
            "Lark Player phone par nahi mila ya khula nahi. " +
                "Woh laga ho toh ek baar khol kar gaana chala do."
        }

    private fun requestPermission(): String {
        if (MusicListenerService.isEnabled(context)) {
            if (!MusicListenerService.isConnected()) {
                MusicListenerService.requestRebind(context)
                return "Anumati mili hui hai, par seva " +
                    "abhi judi nahi hai 🫠 Settings me " +
                    "Kiwi ki notification anumati band " +
                    "karke phir chalu karo, fir gaana " +
                    "bata bhi dungi aur badal bhi dungi."
            }
            return "Anumati pehle se mili hui hai 😊 " +
                "Chal raha gaana poochho, bata dungi."
        }
        val opened = MusicListenerService.openSettings(context)
        if (opened) firedSideEffect = true
        return if (opened) {
            "Anumati wali screen khol di hai. Wahan Kiwi " +
                "ko chalu kar do, fir main chal raha gaana " +
                "bata bhi dungi aur badal bhi dungi 🎵"
        } else {
            permissionHint()
        }
    }

    private companion object {
        const val LARK_PACKAGE = "com.dywx.larkplayer"

        // Saare music kaam ek kataar me (tool ki nayi
        // copy bane toh bhi wahi kataar).
        val CONTROL_GATE = Mutex()

        // Media-browser judai pakad kar rakho, warna
        // session fir so sakta hai.
        @Volatile
        var heldBrowser: MediaBrowser? = null

        val BROWSER_LOCK = Any()

        // §494 Lark service bind judaiyaan pakad kar
        // rakho, warna service fir so sakti hai.
        val heldConnections =
            mutableListOf<ServiceConnection>()

        // §496 gaano ki library cache — scan peeche
        // hota hai, play_named wahi padhta hai. Tool
        // ki nayi copy bane toh bhi library wahi.
        val LIBRARY_LOCK = Any()

        @Volatile
        var cachedLibrary: SongLibrary? = null

        const val LIBRARY_FRESH_MS = 10 * 60_000L

        // Isse upar wala match hi bajega; neeche wala
        // sirf paas-wala naam batane ke kaam ka hai.
        const val PLAY_SCORE_MIN = 70

        // Sabse upar wale se itne ke andar dusra
        // gaana ho toh takkar hai — galat wala
        // chup-chaap nahi bajega, naam bata kar
        // poochha jayega.
        const val AMBIGUITY_MARGIN = 4
    }
}
