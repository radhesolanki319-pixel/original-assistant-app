package com.radhe.assistant.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.app.SearchManager
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.service.MusicListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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
 *    usi ko), sirf gaane ka naam nahi milta. Tab Jenna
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
 */
class MusicControlTool(private val context: Context) : Tool {
    override val name = "music_control"
    override val description =
        "Phone ke music app (Lark Player aadi) ko control karo. " +
            "action: now_playing (chal raha gaana batao), play, " +
            "pause, toggle, next, previous, open_lark " +
            "(Lark Player kholo), request_permission " +
            "(gaane ka naam padhne ki anumati wali screen kholo)."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"action":{"type":"string","enum":["now_playing",""" +
            """"play","pause","toggle","next","previous",""" +
            """"open_lark","request_permission"]}},""" +
            """"required":["action"]}"""
    override val needsApproval = true

    // Ek baar haan mil jaye toh is session me dobara dabba
    // nahi — gaana badalna roz ka chhota kaam hai.
    override val rememberApproval = true

    override fun approvalSummary(argsJson: String): String =
        when (actionOf(argsJson)) {
            "now_playing" -> "Chal raha gaana dekhna hai"
            "play" -> "Gaana chalana hai"
            "pause" -> "Gaana rokna hai"
            "toggle" -> "Gaana chalana/rokna hai"
            "next" -> "Agla gaana lagana hai"
            "previous" -> "Pichhla gaana lagana hai"
            "open_lark" -> "Lark Player kholna hai"
            "request_permission" ->
                "Music anumati wali Settings screen kholni hai"
            else -> "Music control chalana hai"
        }

    private fun actionOf(argsJson: String): String =
        ToolArgs.string(ToolArgs.parse(argsJson), "action")
            .trim().lowercase()

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            when (val action = actionOf(argsJson)) {
                "now_playing" -> nowPlaying()
                "play", "pause", "toggle", "next", "previous" ->
                    // Ek samay par ek hi music kaam: play
                    // seedhi chal rahi ho aur beech me
                    // pause aa jaye toh pause ko "baj hi
                    // nahi raha" ok milta tha, fir seedhi
                    // gaana baja deti thi. Kataar me lagega,
                    // asal haalat par chalega.
                    CONTROL_GATE.withLock { control(action) }
                "open_lark" -> openLark()
                "request_permission" -> requestPermission()
                else -> "Music ka yeh kaam samajh nahi aaya: " +
                    PromptFence.strip(action).take(40)
            }
        }

    /** Anumati ho toh asal session, warna khaali suchi. */
    private fun sessions(): List<MediaController> {
        if (!MusicListenerService.isEnabled(context)) {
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

    /**
     * Kaun sa app control ho: Lark Player pehle, fir jo
     * baj raha hai, fir jo aakhri me baja.
     */
    private fun pick(list: List<MediaController>): MediaController? =
        list.firstOrNull {
            it.packageName == LARK_PACKAGE && isPlaying(it)
        }
            ?: list.firstOrNull { isPlaying(it) }
            ?: list.firstOrNull { it.packageName == LARK_PACKAGE }
            ?: list.firstOrNull()

    private fun larkSession(): MediaController? =
        sessions().firstOrNull { it.packageName == LARK_PACKAGE }

    /** Usi app ka taaza session, na mile toh purana hi. */
    private fun freshOf(
        controller: MediaController
    ): MediaController =
        sessions().firstOrNull {
            it.packageName == controller.packageName
        } ?: controller

    private fun appLabel(packageName: String): String {
        if (packageName == LARK_PACKAGE) return "Lark Player"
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
                // ka naam nahi — daawa nahi karenge.
                "Gaana shuru hua pakka nahi hai: "
            state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING ->
                "Gaana load ho raha hai: "
            else -> "Ruka hua hai: "
        }) + PromptFence.strip(song).take(200) + " ($app me)"
    }

    private fun permissionHint(): String =
        "Gaane ka naam padhne ke liye mujhe ek anumati " +
            "chahiye 🥺 Phone ki Settings me jaakar Jenna ko " +
            "notification padhne ki anumati de do, fir main " +
            "chal raha gaana bata bhi dungi aur badal bhi " +
            "dungi. Bina anumati ke bhi play, pause, agla " +
            "aur pichhla gaana main kar sakti hu. " +
            "Anumati wali screen kholne ko bolo toh khol dungi."

    private fun nowPlaying(): String {
        if (!MusicListenerService.isEnabled(context)) {
            return permissionHint()
        }
        // Session hi nahi toh bajne ka daawa kabhi nahi,
        // chahe phone par koi aur awaaz chal rahi ho.
        val controller = pick(sessions())
            ?: return "Abhi Lark me koi gaana nahi baj " +
                "raha. Lark Player kholne ko bolo toh " +
                "khol dungi 😊"
        return describe(controller)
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
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val fresh = sessions()
                .firstOrNull { it.packageName == targetPackage }
            if (fresh != null && isPlaying(fresh)) return true
            if (controller != null && isPlaying(controller)) {
                return true
            }
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
            delay(300)
        }
    }

    /** Asal haalat rukne ki ho jaye, utna intezaar karo. */
    private suspend fun awaitStopped(
        controller: MediaController?,
        timeoutMs: Long = 2500
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val fresh = controller?.let { target ->
                sessions().firstOrNull {
                    it.packageName == target.packageName
                }
            } ?: controller
            val playing = fresh?.let { isActive(it) } ?: false
            if (!playing) return true
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
            delay(300)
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
                queueId != null -> controls.skipToQueueItem(queueId)
                !mediaId.isNullOrBlank() ->
                    controls.playFromMediaId(mediaId, null)
                else -> controls.prepare()
            }
        }
        controls.play()
    }

    private suspend fun control(action: String): String {
        val controller = pick(sessions())
        val wasPlaying = controller?.let { isActive(it) } ?: false
        if (controller != null) {
            val done = try {
                transport(action, controller)
            } catch (ignored: Throwable) {
                null
            }
            if (done != null) return done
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
            // Session mar gaya ya dabav nahi chala — Lark
            // ko jaga kar dobara koshish, fir imaandar jawab.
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
                pressPlay(controller)
                if (awaitPlaying(controller)) {
                    describe(freshOf(controller))
                } else {
                    null
                }
            }
            "pause" -> {
                if (!isActive(controller)) {
                    "Koi gaana baj hi nahi raha, rokne ko " +
                        "kuch hai hi nahi 😊"
                } else {
                    controls.pause()
                    if (awaitStopped(controller)) {
                        describe(freshOf(controller))
                    } else {
                        null
                    }
                }
            }
            "toggle" -> if (isActive(controller)) {
                transport("pause", controller)
            } else {
                transport("play", controller)
            }
            "next", "previous" -> {
                if (action == "next") {
                    controls.skipToNext()
                } else {
                    controls.skipToPrevious()
                }
                delay(600)
                // Ruka hua tha toh agla/pichhla baja bhi do,
                // sirf badal kar chhodna kaam ka nahi.
                val fresh = freshOf(controller)
                if (!isPlaying(fresh)) pressPlay(fresh)
                if (awaitPlaying(fresh)) {
                    describe(freshOf(fresh))
                } else {
                    null
                }
            }
            else -> null
        }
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
        if (woken != null && action != "play" &&
            action != "toggle" && !alreadySkipped
        ) {
            // Agla/pichhla: pehle badlo, fir seedhi se bajao.
            try {
                if (action == "next") {
                    woken.transportControls.skipToNext()
                } else {
                    woken.transportControls.skipToPrevious()
                }
                delay(600)
            } catch (ignored: Throwable) {
            }
        }
        if (playLadder(woken)) {
            // Seedhi tabhi true deti hai jab Lark session
            // asal gaane ke naam ke saath baj raha ho.
            val fresh = larkSession()
            if (fresh != null && isPlaying(fresh)) {
                return describe(fresh)
            }
        }
        return "Lark Player khola, par gaana shuru nahi " +
            "hua 🫠 Ek baar Lark me apni playlist wala " +
            "gaana dabaa do, fir play, pause, agla, " +
            "pichhla sab main kar dungi."
    }

    /**
     * Band haalat se gaana bajane ki seedhi. Har kadam
     * ke baad asal haalat jaanchti hai; baja toh true.
     * Placeholder session ("Tap to play", khaali queue)
     * par akela play() no-op hai, isliye kadam kai hain.
     */
    private suspend fun playLadder(
        controller: MediaController?
    ): Boolean {
        // 1) Session ke raaste, ek-ek karke.
        val session = controller ?: larkSession()
        if (session != null) {
            val controls = session.transportControls
            val steps: List<() -> Unit> = listOf(
                { pressPlay(session) },
                {
                    // Khaali khoj = "kuch bhi bajao" —
                    // kai player is par aakhri/playlist
                    // utha lete hain.
                    controls.playFromSearch("", null)
                },
                {
                    val extras = Bundle().apply {
                        putString(
                            MediaStore.EXTRA_MEDIA_FOCUS,
                            "vnd.android.cursor.item/audio"
                        )
                    }
                    controls.prepareFromSearch("", extras)
                    controls.play()
                },
                {
                    controls.skipToNext()
                    controls.play()
                },
                {
                    // App ka apna play-jaisa custom action.
                    val custom = try {
                        session.playbackState?.customActions
                            ?.firstOrNull {
                                it.action.contains(
                                    "play", ignoreCase = true
                                )
                            }
                    } catch (ignored: Throwable) {
                        null
                    }
                    if (custom != null) {
                        controls.sendCustomAction(
                            custom.action, null
                        )
                    }
                }
            )
            for (step in steps) {
                try {
                    step()
                } catch (ignored: Throwable) {
                }
                if (awaitPlaying(session, 1800)) return true
            }
        }
        // 2) "Tap to play" notification ka dabav.
        if (MusicListenerService.firePackagePlay(LARK_PACKAGE)) {
            if (awaitPlaying(null, 2500)) return true
        }
        // 3) Search-play intent seedha Lark ko.
        if (playFromSearchIntent()) {
            if (awaitPlaying(null, 2500)) return true
        }
        // 4) Accessibility se Lark ke andar play dabao.
        if (tapPlayInLark()) {
            if (awaitPlaying(null, 2500)) return true
        }
        // 5) Aakhri koshish: media-button dabav.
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
        true
    } catch (ignored: Throwable) {
        false
    }

    /**
     * Accessibility anumati mili ho toh Lark khol kar
     * uske andar ka play button dabao — bina user ke
     * haath lagaye. Anumati na ho toh chup chaap false;
     * imaandar jawab upar wala dega.
     */
    private suspend fun tapPlayInLark(): Boolean {
        val service = ScreenControlService.instance
            ?: return false
        if (!openLarkActivity()) return false
        delay(1800)
        for (label in listOf("Play", "Tap to play")) {
            val result = try {
                service.tapByText(label, LARK_PACKAGE)
            } catch (ignored: Throwable) {
                ""
            }
            if (result.contains("ho gaya")) return true
            delay(400)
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
        connectBrowser()?.let { return it }
        sendMediaButtonToLarkService()
        repeat(6) {
            delay(400)
            larkSession()?.let { return it }
        }
        openLarkActivity()
        repeat(12) {
            delay(400)
            larkSession()?.let { return it }
        }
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
            val controller = withTimeoutOrNull(4000) {
                suspendCancellableCoroutine<MediaController?> { cont ->
                    var browser: MediaBrowser? = null
                    val callback = object :
                        MediaBrowser.ConnectionCallback() {
                        override fun onConnected() {
                            val token = try {
                                browser?.sessionToken
                            } catch (ignored: Throwable) {
                                null
                            }
                            if (token == null) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            heldBrowser?.let { old ->
                                try {
                                    old.disconnect()
                                } catch (ignored: Throwable) {
                                }
                            }
                            heldBrowser = browser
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
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onConnectionSuspended() {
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
                        } catch (ignored: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    cont.invokeOnCancellation {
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
                } catch (ignored: Throwable) {
                    return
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
            return "Anumati pehle se mili hui hai 😊 " +
                "Chal raha gaana poochho, bata dungi."
        }
        return if (MusicListenerService.openSettings(context)) {
            "Anumati wali screen khol di hai. Wahan Jenna " +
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
    }
}
