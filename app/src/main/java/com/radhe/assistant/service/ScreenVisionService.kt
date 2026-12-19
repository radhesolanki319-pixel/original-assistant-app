package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.ui.JennaActivity
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Screen vision ki haalat — chat/agent yahi se taaza frame
 * leta hai. Frame sirf memory me rehta hai, disk par kabhi
 * nahi; service band toh frame bhi saaf.
 */
object ScreenVision {
    @Volatile var running: Boolean = false
        private set
    @Volatile private var frameBase64: String? = null
    @Volatile private var frameAtMs: Long = 0L
    @Volatile private var stopper: (() -> Unit)? = null
    // Har shuruaat ki pehchan: purani shuruaat ka
    // der se khatam hua encode nayi shuruaat me
    // purana frame nahi rakh payega (running jaanch
    // akele nayi shuruaat par pass ho jati thi).
    @Volatile private var session: Long = 0L
    // Aakhri istemaal (shuruaat ya frame padhna):
    // bina istemaal lambe samay chalta vision battery
    // + niji-screen dono ka kharcha hai — service
    // idle seema par khud band ho jati hai.
    @Volatile private var lastUseAtMs: Long = 0L
    // Chalti shuruaat kab puri hui — band ki maang
    // aur nayi shuruaat ka kram yahi tay karta hai
    // (stop() dekho).
    @Volatile private var sessionStartedAtMs: Long = 0L

    internal fun started(stop: () -> Unit): Long {
            startErrorWord = ""
            startErrorAtMs = 0L
            // Nayi shuruaat par purana frame kabhi nahi:
        // band hote samay encode khatam hua frame race
        // me bach gaya ho toh woh nayi screen bankar
        // nahi jayega. Saara haal ek hi taale me —
        // jaanch-aur-likhai ke beech band hona purana
        // frame wapas nahi rakh payega.
        synchronized(this) {
            session++
            frameBase64 = null
            frameAtMs = 0L
            stopper = stop
            running = true
            sessionStartedAtMs =
                SystemClock.elapsedRealtime()
            lastUseAtMs = sessionStartedAtMs
            return session
        }
    }

    internal fun putFrame(base64: String, forSession: Long) {
        // Band hone ke baad khatam hua purana encode frame
        // wapas na rakhe — band matlab frame saaf. Nayi
        // shuruaat ke baad purana encode bhi nahi.
        synchronized(this) {
            if (!running || forSession != session) return
            frameBase64 = base64
            frameAtMs = SystemClock.elapsedRealtime()
        }
    }

    /**
     * Rakha frame hatao (screen ghumi / aakar badla) —
     * purane aakar ka frame nayi screen bankar na jaye.
     * Naya frame resize ke turant baad banta hai; tab tak
     * mangne wala intezaar karta hai (photo bina andaza
     * kabhi nahi).
     */
    internal fun clearFrame() {
        synchronized(this) {
            frameBase64 = null
            frameAtMs = 0L
        }
    }

    internal fun stopped() {
        synchronized(this) {
            running = false
            frameBase64 = null
            frameAtMs = 0L
            stopper = null
            sessionStartedAtMs = 0L
        }
    }

    /**
     * Sabse taaza frame. Umar par mana nahi: screen ruki ho
     * (pause reel, padhna) toh naya frame aata hi nahi, par
     * rakha frame wahi asal screen hai — pehle 15 second
     * baad woh bekaar maan liya jata tha aur photo jati hi
     * nahi thi. Screen badle toh naya frame 250ms ke andar
     * upar likh jata hai (throttle wala aakhri frame bhi
     * pending bankar encode hota hai). Service band hote
     * hi frame saaf ho jata hai.
     */
    fun latestFrame(): String? = synchronized(this) {
        if (!running) {
            null
        } else {
            // Frame maangna hi istemaal hai — idle
            // ghadi yahi se taaza hoti hai.
            lastUseAtMs = SystemClock.elapsedRealtime()
            frameBase64
        }
    }

    /** Kitni der se istemaal nahi hua (ms). */
    internal fun idleMs(): Long = synchronized(this) {
        if (!running || lastUseAtMs == 0L) 0L
        else (SystemClock.elapsedRealtime() - lastUseAtMs)
            .coerceAtLeast(0L)
    }

    /** Frame kitna purana hai (ms), na ho toh -1. */
    fun frameAgeMs(): Long = synchronized(this) {
        // Ek-disha ghadi: phone ki ghadi badle toh
        // umar rinatmak/hazaaron saal nahi hogi.
        if (frameBase64 == null) -1L
        else (SystemClock.elapsedRealtime() - frameAtMs)
            .coerceAtLeast(0L)
    }

    // Shuruaat ke beech aaya band: consent mil gaya,
    // service abhi khadi ho rahi hai, stopper abhi
    // null hai — band ki maang chup-chaap gir jati
    // thi aur vision chalu ho jata tha. Maang yaad
    // rakho; shuruaat puri hote hi service use
    // dekh kar band ho jayegi. §435: 15s ki umar
    // seema hati — system shuruaat der se de aur
    // band uske baad aaye toh band gir jata tha
    // aur capture chalu ho jata tha. Kram hi
    // pakka hai: nayi asal shuruaat markStarting
    // se maang saaf karti hai.
    @Volatile private var startRequestedAtMs: Long = 0L
    @Volatile private var stopRequestedAtMs: Long = 0L

    internal fun markStarting() {
        synchronized(this) {
            startRequestedAtMs =
                SystemClock.elapsedRealtime()
            stopRequestedAtMs = 0L
        }
    }

    internal fun consumeStopRequest(): Boolean =
        synchronized(this) {
            val wanted = stopRequestedAtMs > 0L &&
                stopRequestedAtMs >= startRequestedAtMs
            stopRequestedAtMs = 0L
            wanted
        }

    fun stop() {
        // Faisla ek hi taale me, session pehchan ke
        // saath: pehle stopper taale ke bahar padha
        // jata tha aur band-maang bina-shart likhi
        // jati thi — restart beech me aa jaye toh
        // purana stopper nayi shuruaat par be-asar
        // padta tha (generation jaanch) aur band-maang
        // ya toh kha jati thi (vision chalu reh jata)
        // ya agli asal shuruaat ko maar deti thi.
        // Ab niyam saaf hai:
        // - Chalti shuruaat hai toh usi ka stopper
        //   chalega; band-maang sirf tab likhegi jab
        //   chalti shuruaat se nayi shuruaat kataar me
        //   ho (markStarting uske baad aaya ho) —
        //   restart band ko nahi khayega, aur purani
        //   maang agli shuruaat ko nahi maregi.
        // - Koi shuruaat chal hi nahi rahi, par nayi
        //   shuruaat taaza kataar me hai, toh band-
        //   maang likhegi; shuruaat puri hote hi
        //   consumeStopRequest use band karega.
        // Stopper taale ke BAHAR chalega: woh service
        // ka taala leta hai, aur shuruaat wala raasta
        // service-taala pakad kar yahi taala leta hai
        // (started/consumeStopRequest) — andar chalana
        // ulta kram bankar deadlock kar sakta tha.
        // Pehchan isliye pakki hai: kataar wali nayi
        // shuruaat band-maang se marti hai, aur band
        // ke BAAD maangi gayi shuruaat (markStarting
        // maang saaf karta hai) asal me nayi hai.
        val target: (() -> Unit)?
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            val startInFlight = startRequestedAtMs > 0L &&
                startRequestedAtMs > sessionStartedAtMs
            if (startInFlight) {
                stopRequestedAtMs = now
            }
            target = if (running) stopper else null
        }
        if (target == null) return
        try { target.invoke() } catch (ignored: Throwable) {}
    }

    // Aakhri shuruaat fail hone ki wajah (samay ke
    // saath): restart me purani vision pehle saaf
    // hoti hai, naya token kharab ho toh chalti
    // vision chup-chaap mar jati thi aur khabar
    // sirf "frame nahi aaya" milti thi. Activity
    // yahi padh kar saaf bolti hai.
    @Volatile private var startErrorAtMs: Long = 0L
    @Volatile private var startErrorWord: String = ""

    internal fun noteStartError(word: String) {
        synchronized(this) {
            startErrorWord = word
            startErrorAtMs = SystemClock.elapsedRealtime()
        }
    }

    /** Taaza (30s ke andar) shuruaat-galti, warna khaali. */
    fun recentStartError(): String = synchronized(this) {
        if (startErrorAtMs > 0L &&
            SystemClock.elapsedRealtime() -
            startErrorAtMs < 30_000L
        ) startErrorWord else ""
    }
}

/**
 * Asal screen vision (user order 2026-12-13 raat: "live screen
 * vision abhi bana lo").
 *
 * Rasta Android ka apna hai: user system ke consent dabbe me
 * haan dabata hai (bypass kabhi nahi), phir yeh foreground
 * service MediaProjection se screen ke frame leti hai.
 * Notification hamesha dikhta hai jab tak chal raha hai, usi
 * me band karne ka button hai — chhupa hua dekhna kabhi nahi.
 *
 * Sachi seema: yeh live video nahi hai. Frame lagatar
 * banta hai (har ~250ms me naya, purana turant hat jata
 * hai — atka purana frame kabhi nahi milta); chat me
 * "screen dekho" bolne par sabse taaza frame photo ki
 * tarah agent ko jata hai. Frame lene me delay na ke
 * barabar hai, par model tak photo jaane aur jawab aane
 * me kuch second lagte hi hain — zero delay ka daawa
 * jhooth hoga. Tez reels/game me frame beech ka pal
 * dikhayega, har pal nahi.
 */
class ScreenVisionService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var imageReader: ImageReader? = null
    @Volatile private var visionSession: Long = 0L
    private var thread: HandlerThread? = null
    @Volatile private var lastEncodeAt = 0L
    @Volatile private var stopping = false
    // Har nayi shuruaat ki pehchan: purani projection ka
    // onStop nayi shuruaat ko band na kar de.
    @Volatile private var generation = 0
    // Aakhri asal shuruaat ka startId (taale ke andar
    // hi badalta/padha jata hai): band karna usi
    // startId par hoga, taaki beech me aayi nayi
    // shuruaat purane band se na mare.
    @Volatile private var latestStartId = -1
    private var handler: Handler? = null
    // Throttle me atka aakhri frame: screen ruk jaye toh
    // yahi encode hoga, warna aakhri badlav kabhi dikhta
    // hi nahi tha (purana frame taaza bankar jata tha).
    private var pendingImage: Image? = null
    private var pendingReader: ImageReader? = null
    private var pendingSession: Long = 0L
    private val pendingScheduled = AtomicBoolean(false)
    // Chal raha capture aakar: screen ghume toh isi se
    // tulna karke virtual display ka aakar badla jata hai.
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    @Volatile private var captureDensity = 0
    // Content-resize callback ek baar aa jaye toh aakar
    // ka asal wahi hai (Android 14+): ek-app capture me
    // aakar khidki ka hota hai, aur ghumav par bhi wahi
    // callback aata hai. Tab display-listener wala
    // raasta chup rehta hai, warna woh aakar wapas puri
    // screen par kheench sakta tha (portrait-locked app
    // aade phone par bhi khada hi rehta hai).
    @Volatile private var contentCallbackSeen = false
    private var displayListener: DisplayManager.DisplayListener? = null
    // Virtual display bante-bante aaya content-resize:
    // yaad rakho, bante hi laga do — warna pehla aakar
    // (jaise split-screen ek-app capture) chhut jata tha.
    private var pendingResizeWidth = 0
    private var pendingResizeHeight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * §408: startForegroundService se uthi service
     * ko samay par startForeground bulana lazmi
     * hai — bina bulaye stopSelf Android 12+ par
     * ForegroundServiceDidNotStartInTimeException
     * se app gira deta tha (notification band
     * wala raasta bilkul yahi karta tha). Band
     * hone se pehle bhi pehle foreground, fir band.
     */
    private fun ensureForeground() {
        try {
            createChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.Q
            ) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo
                        .FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(
                    NOTIFICATION_ID, notification
                )
            }
        } catch (ignored: Throwable) {
            // Foreground na bane toh bhi band hona
            // aage badhega; asal wajah upar wala
            // raasta note karega.
        }
    }

    override fun onStartCommand(
        intent: Intent?, flags: Int, startId: Int
    ): Int {
        try {
            if (intent?.action == ACTION_STOP) {
                stopVision(stopStartId = startId)
                // Pehla stop chal raha ho toh stopVision
                // stopping-guard par laut jata hai aur
                // is naye startId par stopSelf kabhi
                // nahi hota tha — purana stopSelf(oldId)
                // naye start ke kaaran be-asar, service
                // zombie reh jati thi. Isi startId par
                // roko; isse nayi shuruaat ho toh woh
                // apne bade startId se bachi rahegi.
                if (stopping) {
                    try {
                        stopSelf(startId)
                    } catch (ignored: Throwable) {
                    }
                }
                return START_NOT_STICKY
            }
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            @Suppress("DEPRECATION")
            val data: Intent? =
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            if (resultCode == 0 || data == null) {
                // Khaali/ajnabi start chalti vision ko
                // na mare: chal rahi ho toh chup-chaap
                // chhodo, warna sirf is start ko roko.
                if (!ScreenVision.running) {
                    ensureForeground()
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            // Dobara shuruaat (dohra consent / band ke turant
            // baad chalu): purane sansadhan pehle saaf, aur
            // stopping jhanda wapas false — warna nayi
            // service band hi nahi hoti thi (stopVision
            // pehle se true dekh kar laut jata tha) aur
            // purani projection/virtual display leak hoti thi.
            // Puri shuruaat ek hi taale me: dusri thread
            // ka stopVision (system onStop / notification
            // band) beech me ghus kar aadhe bane sansadhan
            // saaf karke laut jata tha, phir shuruaat aage
            // badh kar band service ke peeche vision
            // zinda kar deti thi (frame banta rehta,
            // band karne wala koi nahi). Taala reentrant
            // hai — andar ke synchronized surakshit hain.
            synchronized(this) {
                generation++
                stopping = false
                latestStartId = startId
                releaseResources()
                // Android 14 niyam: pehle mediaProjection
                // type ke saath foreground, phir
                // projection maango.
                createChannel()
                // Notification band/channel NONE ho toh
                // shade me "screen dekh rahi hai" aur
                // Band-karo button dikhega hi nahi, par
                // capture chal padta — chhupa dekhna
                // kabhi nahi. Band ho toh shuruaat roko.
                val notifManager = getSystemService(
                    Context.NOTIFICATION_SERVICE
                ) as? NotificationManager
                val channelOff = if (
                    Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.O
                ) {
                    notifManager
                        ?.getNotificationChannel(CHANNEL_ID)
                        ?.importance ==
                        NotificationManager.IMPORTANCE_NONE
                } else {
                    false
                }
                if (notifManager == null ||
                    !notifManager.areNotificationsEnabled() ||
                    channelOff
                ) {
                    ScreenVision.noteStartError(
                        "Screen dekhna shuru nahi kiya: " +
                            "notification band hai, isliye " +
                            "dekhne ki khabar aur band " +
                            "karne ka button dikhega nahi. " +
                            "Phone ki setting me Jenna ki " +
                            "notification chalu karke phir " +
                            "bolo."
                    )
                    ensureForeground()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                ensureForeground()
                startProjection(resultCode, data)
                // Shuruaat ke beech band manga gaya tha
                // toh ab band karo (taala reentrant hai).
                if (ScreenVision.consumeStopRequest()) {
                    stopVision(generation)
                }
            }
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.start", error)
            ScreenVision.noteStartError(
                "Screen dekhna shuru nahi ho paya — " +
                    "permission purani/kharab ho sakti " +
                    "hai, chalti screen-dekhna bhi band " +
                    "ho gaya. Dobara bolo, nayi " +
                    "permission dungi toh dekh lungi."
            )
            stopVision()
        }
        return START_NOT_STICKY
    }

    /**
     * Capture aakar ki seema: sabse lambi side
     * 1280 se zyada nahi, anupaat wahi. Pehle poori
     * screen (1080x2400 tak) har frame bitmap me
     * banti thi aur fir 640 par sikudti thi — encode
     * churn aur battery dono faltu. Frame lene wale
     * ko wahi JPEG milta hai (640 chaudaai wala
     * niyam encode me waisa hi hai), sirf beech ka
     * vishaal bitmap hata hai. Density bhi usi
     * anupaat me ghategi taaki layout ka aakar na
     * badle.
     */
    private fun cappedCapture(
        width: Int, height: Int, density: Int
    ): Triple<Int, Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= MAX_CAPTURE_SIDE) {
            return Triple(width, height, density)
        }
        val scale = MAX_CAPTURE_SIDE.toFloat() / longest
        val w = (width * scale).toInt().coerceAtLeast(64)
        val h = (height * scale).toInt().coerceAtLeast(64)
        val d = if (density > 0) {
            (density * scale).toInt().coerceAtLeast(72)
        } else {
            density
        }
        return Triple(w, h, d)
    }

    /** Phone ki asal screen ka aakar (w, h, density). */
    private fun realSize(): Triple<Int, Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        return Triple(
            metrics.widthPixels.coerceAtLeast(320),
            metrics.heightPixels.coerceAtLeast(320),
            metrics.densityDpi.coerceAtLeast(120)
        )
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val manager = getSystemService(
            Context.MEDIA_PROJECTION_SERVICE
        ) as MediaProjectionManager
        val proj = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("projection nahi mila")
        projection = proj
        val myGeneration = generation
        // Handler pehle: frame, display badlav aur content
        // resize — teeno ek hi thread par, aapas me takraav
        // nahi (pending frame / reader badalna surakshit).
        val handlerThread = HandlerThread("screen-vision")
        handlerThread.start()
        thread = handlerThread
        val h = Handler(handlerThread.looper)
        handler = h
        // Android 14: callback pehle darj, warna virtual
        // display bante hi SecurityException.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // User ne system se band kiya — saaf band karo.
                // Purani projection ka onStop nayi shuruaat
                // ko na mare.
                // Pehchan jaanch aur band ek hi taale me
                // (stopVision ke andar) — beech me nayi
                // shuruaat aa jaye toh purana onStop use
                // band nahi karega.
                stopVision(myGeneration)
            }

            // Android 14+: pakde hue hisse ka aakar badla
            // (screen ghumi, ya ek-app capture ki khidki
            // badli). Purane Android par yeh bulaya hi
            // nahi jata — wahan display listener kaam karta
            // hai. Aakar puri screen se alag ho toh yahi
            // asal aakar hai (partial capture).
            override fun onCapturedContentResize(
                width: Int, height: Int
            ) {
                try {
                    // Density 0: captureDensity pehle se
                    // seema-anupaat wali hai, use asal
                    // aakar ke saath dobara scale karna
                    // use har ghumav par aadha kar deta.
                    resizeCapture(
                        width, height, 0,
                        myGeneration, fromContent = true
                    )
                } catch (ignored: Throwable) {}
            }
        }, h)

        val (rawWidth, rawHeight, rawDensity) = realSize()
        val (width, height, density) = cappedCapture(
            rawWidth, rawHeight, rawDensity
        )
        captureWidth = width
        captureHeight = height
        captureDensity = density
        contentCallbackSeen = false

        val reader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, 2
        )
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            try { onFrame(r) } catch (ignored: Throwable) {}
        }, h)

        // Haalat VD banne se PEHLE chalu: pehla frame
        // handler thread par turant aa sakta hai, aur
        // running=false dekh kar woh gir jata tha —
        // ruki screen par dusra frame aata hi nahi,
        // vision chalu par photo kabhi nahi milti thi.
        // VD na bane toh catch stopVision saaf karega.
        visionSession = ScreenVision.started {
            stopVision(myGeneration)
        }
        virtualDisplay = proj.createVirtualDisplay(
            "JennaScreenVision",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            object : VirtualDisplay.Callback() {
                override fun onPaused() {
                    // Screen band/pause: rakha frame ab
                    // asal screen nahi hai. Pehle woh
                    // bina seema "taaza" bankar jata
                    // rehta tha jabki phone band pada
                    // tha. Frame saaf — photo nahi
                    // milegi, jhoothi photo se behtar.
                    if (myGeneration == generation) {
                        ScreenVision.clearFrame()
                        // §401: throttle me atka pending
                        // frame bhi saaf — warna pause ke
                        // baad purani screen encode hokar
                        // "taaza" bankar wapas zinda ho
                        // jati thi.
                        synchronized(this@ScreenVisionService) {
                            try {
                                pendingImage?.close()
                            } catch (ignored: Throwable) {
                            }
                            pendingImage = null
                            pendingReader = null
                            pendingSession = 0L
                        }
                    }
                }

                override fun onResumed() {
                    // Wapas chalu: agla frame throttle
                    // me na atke.
                    if (myGeneration == generation) {
                        lastEncodeAt = 0L
                    }
                }
            },
            h
        ) ?: throw IllegalStateException("virtual display nahi bana")
        // Bante-bante aaya aakar-badlav ab laga do.
        synchronized(this) {
            val pw = pendingResizeWidth
            val ph = pendingResizeHeight
            pendingResizeWidth = 0
            pendingResizeHeight = 0
            if (pw > 0 && ph > 0) {
                resizeCapture(pw, ph, 0, myGeneration)
            }
        }

        // Screen ghumne par aakar badlo: pehle virtual
        // display shuruaat ke aakar par atka rehta tha —
        // phone aada karne par (reel/video/game) frame
        // khada aakar me sikuda/kata aata tha, akshar
        // padhe nahi jate the, aur ilaaj sirf band-chalu
        // tha. Partial capture me yeh raasta chup rehta
        // hai (content callback aa chuka ho), wahan wahi asal hai.
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                try {
                    if (displayId != Display.DEFAULT_DISPLAY) return
                    if (contentCallbackSeen) return
                    val (w, hh, d) = realSize()
                    resizeCapture(w, hh, d, myGeneration)
                } catch (ignored: Throwable) {}
            }
        }
        displayListener = listener
        try {
            (getSystemService(Context.DISPLAY_SERVICE)
                as DisplayManager)
                .registerDisplayListener(listener, h)
        } catch (ignored: Throwable) {
            // Listener na lage toh bhi vision chalegi —
            // sirf ghumav par aakar purana rahega.
            displayListener = null
        }
        scheduleIdleCheck(myGeneration, h)
    }

    /**
     * Bina istemaal ki seema: frame 60 minute tak koi
     * na maange toh vision khud band — bhool kar chalu
     * chhodi screen battery bhi khaati thi aur niji
     * screen ka frame banta rehta tha. Frame maangna
     * (latestFrame) ghadi taaza karta hai, isliye
     * saath-dekhna/game wala istemaal kabhi beech me
     * nahi katega. Jaanch isi handler par hai; band
     * hone par thread ke saath khud mar jati hai.
     */
    private fun scheduleIdleCheck(gen: Int, h: Handler) {
        try {
            h.postDelayed({
                try {
                    if (gen != generation || stopping) {
                        return@postDelayed
                    }
                    if (ScreenVision.idleMs() >=
                        IDLE_STOP_MS
                    ) {
                        stopVision(gen)
                    } else {
                        scheduleIdleCheck(gen, h)
                    }
                } catch (ignored: Throwable) {}
            }, IDLE_CHECK_MS)
        } catch (ignored: Throwable) {}
    }

    /**
     * Capture ka aakar badlo (screen ghumi / khidki badli).
     * Naya ImageReader naye aakar ka, virtual display wahi
     * — projection dobara nahi mangna padta, consent phir
     * nahi khulta. Purana rakha frame saaf: ulta/sikuda
     * frame nayi screen bankar kabhi na jaye; resize ke
     * turant baad naya frame banta hai.
     */
    private fun resizeCapture(
        width: Int, height: Int, density: Int, gen: Int,
        fromContent: Boolean = false
    ) {
        // Chhoti khidki (floating/ek-app capture) bhi
        // asal aakar hai; 320 se chhoti par purana
        // bada aakar frame ko kheench deta tha.
        if (width < 64 || height < 64) return
        // Seema yahi lagegi: content-resize asal
        // khidki ka aakar deta hai, capture usi
        // anupaat me chhota rahega. Tulna bhi seema
        // wale aakar se hogi, warna har callback
        // naya reader banata rehta.
        val (capWidth, capHeight, capDensity) =
            cappedCapture(width, height, density)
        synchronized(this) {
            if (stopping || gen != generation) return
            // Purani projection ka callback nayi shuruaat
            // ka jhanda nahi lagayega — pehle woh jaanch
            // se pehle lag jata tha aur display-listener
            // wala ghumav hamesha chup ho jata tha.
            if (fromContent && width >= 64 && height >= 64) {
                contentCallbackSeen = true
            }
            val display = virtualDisplay ?: run {
                // Asal aakar yaad rakho; seema bante
                // samay phir lagegi (resizeCapture se
                // hokar hi aayega).
                pendingResizeWidth = width
                pendingResizeHeight = height
                return
            }
            if (capWidth == captureWidth &&
                capHeight == captureHeight
            ) return
            val h = handler ?: return
            val newReader = try {
                ImageReader.newInstance(
                    capWidth, capHeight,
                    PixelFormat.RGBA_8888, 2
                )
            } catch (ignored: Throwable) {
                return
            }
            newReader.setOnImageAvailableListener({ r ->
                try { onFrame(r) } catch (ignored: Throwable) {}
            }, h)
            try {
                display.resize(
                    capWidth, capHeight,
                    if (capDensity > 0) {
                        capDensity
                    } else {
                        captureDensity
                    }
                )
                display.setSurface(newReader.surface)
            } catch (ignored: Throwable) {
                // Aakar na badle toh purana capture chalta
                // rahe — vision band karna isse bura hai.
                try { newReader.close() } catch (ignored2: Throwable) {}
                return
            }
            val oldReader = imageReader
            imageReader = newReader
            captureWidth = capWidth
            captureHeight = capHeight
            if (capDensity > 0) captureDensity = capDensity
            // Purane aakar ka pending frame ab bekaar hai.
            try { pendingImage?.close() } catch (ignored: Throwable) {}
            pendingImage = null
            pendingReader = null
            pendingSession = 0L
            pendingScheduled.set(false)
            // Naya frame throttle me na atke.
            lastEncodeAt = 0L
            ScreenVision.clearFrame()
            try { oldReader?.close() } catch (ignored: Throwable) {}
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (ignored: Throwable) {
            null
        } ?: return
        if (stopping) {
            try { image.close() } catch (ignored: Throwable) {}
            return
        }
        val now = SystemClock.elapsedRealtime()
        val frameSession = visionSession
        // Lagatar taaza frame: 250ms se tez encode phone
        // garam karega. Par throttle me aaya frame phenkna
        // galat tha: screen wahi ruk jaye toh aakhri badlav
        // kabhi encode hi nahi hota tha. Ab woh pending
        // rehta hai aur samay pura hote hi encode hota hai;
        // usse naya aaye toh purana pending band.
        if (now - lastEncodeAt < 250L) {
            synchronized(this) {
                // Band hona jaanch ke baad ho gaya ho toh
                // pending me mat rakho — releaseResources
                // nikal chuka hoga aur image kabhi band
                // nahi hogi (reader ka buffer latka).
                if (stopping) {
                    try { image.close() } catch (ignored: Throwable) {}
                    return
                }
                try { pendingImage?.close() } catch (ignored: Throwable) {}
                pendingImage = image
                pendingReader = reader
                pendingSession = frameSession
            }
            if (pendingScheduled.compareAndSet(false, true)) {
                val delay = 250L - (now - lastEncodeAt) + 10L
                val posted = handler?.postDelayed({
                    pendingScheduled.set(false)
                    val taken = synchronized(this) {
                        val image = pendingImage
                        val takenReader = pendingReader
                        val takenSession = pendingSession
                        pendingImage = null
                        pendingReader = null
                        pendingSession = 0L
                        Triple(image, takenReader, takenSession)
                    }
                    val pending = taken.first
                    if (pending != null && !stopping) {
                        encodeFrame(
                            pending, taken.second, taken.third
                        )
                    } else if (pending != null) {
                        try { pending.close() } catch (ignored: Throwable) {}
                    }
                }, delay) ?: false
                if (!posted) pendingScheduled.set(false)
            }
            return
        }
        encodeFrame(image, reader, frameSession)
    }

    private fun encodeFrame(
        image: Image,
        reader: ImageReader?,
        frameSession: Long
    ) {
        val gen = generation
        var bitmap: Bitmap? = null
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            lastEncodeAt = SystemClock.elapsedRealtime()
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            // Kuch phone par rowStride ummeed se chhota aa
            // sakta hai — tab padding rinatmak bankar bitmap
            // chaudaai hi bigaad deta tha aur har frame
            // chup-chaap gir jata tha.
            val rowPadding =
                (rowStride - pixelStride * image.width)
                    .coerceAtLeast(0)
            // Ajnabi rowStride par padding aasmaan chhu
            // sakti thi — vishaal bitmap OOM se process
            // hila deta tha. Asal padding chhoti hoti
            // hai; seema se zyada ho toh frame chhodo.
            val padPixels =
                if (pixelStride > 0) rowPadding / pixelStride
                else 0
            if (padPixels > 64) return
            val bitmapWidth = image.width + padPixels
            val bmp = Bitmap.createBitmap(
                bitmapWidth, image.height, Bitmap.Config.ARGB_8888
            )
            bitmap = bmp
            bmp.copyPixelsFromBuffer(buffer)
            val crop = if (bitmapWidth != image.width) {
                Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
            } else {
                bmp
            }
            cropped = crop
            // 640 chauda frame: akshar padhe jate hain, photo
            // halki rehti hai — model tak jaldi pahunchti hai.
            val scl = if (crop.width > 640) {
                val h = (crop.height * 640 / crop.width)
                    .coerceAtLeast(1)
                Bitmap.createScaledBitmap(crop, 640, h, true)
            } else {
                crop
            }
            scaled = scl
            // Pehle se jagah: har frame me array
            // badhne ki nakal bachegi.
            val out = ByteArrayOutputStream(64 * 1024)
            val compressed = scl.compress(
                Bitmap.CompressFormat.JPEG, 60, out
            )
            // Encode fail ho toh khaali base64 frame
            // bankar jata tha — photo ki jagah khaali
            // text. Fail = frame hi nahi, agla aayega.
            if (!compressed || out.size() == 0) return
            // Resize ke baad purane aakar ka frame nayi
            // screen bankar na jaye: reader pehchan +
            // service taala (resize wahi taala lekar
            // frame saaf karta hai — kram pakka hai).
            synchronized(this) {
                if (!stopping && gen == generation &&
                    reader === imageReader
                ) {
                    ScreenVision.putFrame(
                        Base64.encodeToString(
                            out.toByteArray(), Base64.NO_WRAP
                        ),
                        frameSession
                    )
                }
            }
        } catch (ignored: Throwable) {
            // Ek frame bigde toh agla aa jayega — service
            // kabhi nahi giregi.
        } finally {
            // Galti wale raaste par bhi bitmap band —
            // pehle recycle sirf safal raaste par tha.
            try {
                if (scaled !== cropped) scaled?.recycle()
            } catch (ignored: Throwable) {}
            try {
                if (cropped !== bitmap) cropped?.recycle()
            } catch (ignored: Throwable) {}
            try { bitmap?.recycle() } catch (ignored: Throwable) {}
            try { image.close() } catch (ignored: Throwable) {}
        }
    }

    /** Sansadhan saaf (band karne par bhi, dobara shuruaat par bhi). */
    private fun releaseResources() = synchronized(this) {
        // Pura band ek taale me: dusri thread par chalta
        // resizeCapture aadhe band sansadhan par kaam na
        // kare aur naya reader band ke baad leak na ho.
        ScreenVision.stopped()
        displayListener?.let { listener ->
            try {
                (getSystemService(Context.DISPLAY_SERVICE)
                    as DisplayManager)
                    .unregisterDisplayListener(listener)
            } catch (ignored: Throwable) {}
        }
        displayListener = null
        contentCallbackSeen = false
        pendingResizeWidth = 0
        pendingResizeHeight = 0
        captureWidth = 0
        captureHeight = 0
        captureDensity = 0
        synchronized(this) {
            try { pendingImage?.close() } catch (ignored: Throwable) {}
            pendingImage = null
            pendingReader = null
            pendingSession = 0L
        }
        pendingScheduled.set(false)
        try { virtualDisplay?.release() } catch (ignored: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (ignored: Throwable) {}
        imageReader = null
        try { projection?.stop() } catch (ignored: Throwable) {}
        projection = null
        handler = null
        try { thread?.quitSafely() } catch (ignored: Throwable) {}
        thread = null
    }

    private fun stopVision(
        expectedGeneration: Int? = null,
        stopStartId: Int? = null
    ) {
        synchronized(this) {
            if (expectedGeneration != null &&
                expectedGeneration != generation
            ) {
                return
            }
            if (stopping) return
            stopping = true
            generation++
            releaseResources()
            // Foreground hatana + stopSelf bhi usi
            // taale ke andar, aur stopSelf usi
            // startId par jis shuruaat ko band kar
            // rahe hain: pehle yeh taale ke bahar
            // bina-startId hota tha — beech me nayi
            // shuruaat aa jaye toh purana band nayi
            // vision ki notification hata kar poori
            // service hi maar deta tha. Nayi
            // shuruaat kataar me ho toh stopSelf
            // (purana startId) system par be-asar
            // rahega aur nayi shuruaat chalegi.
            try {
                if (Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.N
                ) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (ignored: Throwable) {
            }
            val id = stopStartId ?: latestStartId
            try {
                if (id >= 0) stopSelf(id) else stopSelf()
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onDestroy() {
        stopVision()
        super.onDestroy()
    }

    private fun createChannel() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Screen dekhna",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description =
                        "Jenna tumhari screen dekh rahi hai"
                }
            )
        } catch (ignored: Throwable) {}
    }

    private fun buildNotification(): Notification {
        // CLEAR_TOP|SINGLE_TOP: peeche dabi Jenna wahi
        // saamne aaye, upar dusri Jenna na chadhe
        // (JennaActivity singleTop hai). Request code
        // AssistantService wale (0) se alag, taaki dono
        // notification ke tap ek dusre ko na kuchlein.
        val openIntent = PendingIntent.getActivity(
            this, 4712,
            Intent(this, JennaActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenVisionService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Jenna screen dekh rahi hai")
            .setContentText("Band karna ho toh yahi se band karo")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Band karo", stopIntent
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "screen_vision"
        private const val NOTIFICATION_ID = 4711
        private const val ACTION_STOP = "com.radhe.assistant.SCREEN_VISION_STOP"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val MAX_CAPTURE_SIDE = 1280
        private const val IDLE_STOP_MS = 60L * 60_000L
        private const val IDLE_CHECK_MS = 5L * 60_000L

        /** Consent milne ke baad JennaActivity yahi bulati hai. */
        fun start(context: Context, resultCode: Int, data: Intent) {
            ScreenVision.markStarting()
            val intent = Intent(context, ScreenVisionService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
