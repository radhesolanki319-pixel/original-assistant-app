package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.app.PendingIntent
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.NewsStore
import com.radhe.assistant.cron.CronScheduler
import com.radhe.assistant.gateway.GatewayServer
import com.radhe.assistant.gateway.MuseDoorServer
import com.radhe.assistant.gateway.MuseRelayClient
import com.radhe.assistant.gateway.DiscordGateway
import com.radhe.assistant.gateway.SlackGateway
import com.radhe.assistant.gateway.TelegramGateway
import com.radhe.assistant.gateway.WhatsAppGateway
import com.radhe.assistant.ui.JennaActivity
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.voice.WakeWordEngine

/**
 * Peeche zinda rehne wali service.
 *
 * Sabak: notification static hai — service khulte hi agent ya koi
 * bhaari cheez nahi chhuti. startForeground bhi Throwable jaal me.
 */
class AssistantService : Service() {

    @Volatile
    private var watchdogAlive = false

    // Rakhwale ki peedhi: purana thread marte-marte
    // naye rakhwale ka nishan na khole (dohra
    // rakhwala), aur mara thread nishan atka na
    // chhode (rakhwala kabhi wapas nahi).
    @Volatile
    private var watchdogGeneration = 0

    @Volatile
    private var foregroundType = 0

    @Volatile
    private var foregroundFailed = false

    // onCreate wala peeche-thread service marne ke
    // baad darwaze na uthaye — band service ke peeche
    // gateway/wake chalte rehna galat haalat thi.
    @Volatile
    private var serviceAlive = false

    // Android 15 dataSync samay-seema (onTimeout) lagi
    // ho toh yeh instance mar raha hai: beech me aaya
    // onStartCommand rakhwala/wake/foreground phir na
    // uthaye, warna timeout -> restart -> timeout ka
    // chakkar banega. Taaza instance par yeh false
    // hai, isliye Jenna kholne par service aam raaste
    // se phir uth jati hai.
    @Volatile
    private var timedOut = false

    // Timeout wale instance par aaya start khaya nahi
    // jayega: nishan lag jayega aur onDestroy me
    // taaza instance uth jayega.
    @Volatile
    private var pendingRestart = false

    override fun onBind(intent: Intent?): IBinder? = null

    /** Zinda ho tabhi, lifecycle taale ke andar. */
    private fun ifAlive(block: () -> Unit) {
        synchronized(lifecycleLock) {
            if (serviceAlive && !timedOut) block()
        }
    }

    override fun onCreate() {
        super.onCreate()
        var foreground = false
        try {
            createChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                try {
                    val settings = AssistantApp.from(this).settings
                    if (settings.wakeWordEnabled &&
                        WakeWordEngine.hasMicPermission(this) &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ) {
                        type = type or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                } catch (ignored: Throwable) {
                }
                // Ek-ek karke saade raaste: mic+dataSync, sirf
                // dataSync, phir bina type. Pehle dusri koshish
                // bhi fail ho toh galti bahar jaati thi aur
                // service bina foreground ke latki rehti thi —
                // system use maar deta aur peeche ke darwaze
                // chup-chaap mare rehte the.
                val types = listOf(
                    type,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                ).distinct()
                for (attempt in types) {
                    try {
                        startForeground(
                            NOTIFICATION_ID, notification, attempt
                        )
                        foreground = true
                        foregroundType = attempt
                        break
                    } catch (ignored: Throwable) {
                    }
                }
                if (!foreground) {
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                        foreground = true
                    } catch (ignored: Throwable) {
                    }
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                foreground = true
            }
        } catch (error: Throwable) {
            CrashRecorder.record(this, "AssistantService.onCreate", error)
        }
        if (!foreground) {
            // Foreground na bane toh latki service ka koi matlab
            // nahi: band karo aur user ko tap wali khabar do —
            // Jenna khulte hi service phir uth jayegi. Chuppi
            // me mare darwaze sabse bura haal hai.
            CrashRecorder.record(
                this,
                "AssistantService.foreground",
                RuntimeException("startForeground har raaste par fail")
            )
            foregroundFailed = true
            lastStartFailure = "foreground"
            notifyTapToOpen(this, "foreground")
            try { stopSelf() } catch (ignored: Throwable) {}
            return
        }
        serviceAlive = true
        running = true
        lastStartFailure = null
        // Phase 4: gateway server + cron phir-lagana peeche ke
        // thread par — startup halka rehta hai, agent ab bhi lazy.
        Thread {
            // Har darwaze se pehle zinda-jaanch: pehle sirf
            // shuru me aur wake se pehle jaanch thi — beech
            // me service band ho jaye (system ne maara /
            // stopSelf) toh baaki darwaze band service ke
            // peeche uth jate the, wahi galat haalat jise
            // serviceAlive rokne ke liye bana tha. Samay
            // wale kaam (cron/feed/proactive) service ke
            // bina bhi sahi hain, woh aage chalte rahenge.
            try {
                ifAlive { GatewayServer.start(this) }
            } catch (ignored: Throwable) {
            }
            // Muse darwaza sirf user ke chalu karne par.
            try {
                ifAlive {
                    MuseDoorServer.refresh(this)
                    MuseRelayClient.refresh(this)
                }
            } catch (ignored: Throwable) {
            }
            try {
                ifAlive { TelegramGateway.start(this) }
            } catch (ignored: Throwable) {
            }
            try {
                ifAlive { DiscordGateway.start(this) }
            } catch (ignored: Throwable) {
            }
            try {
                ifAlive { SlackGateway.start(this) }
            } catch (ignored: Throwable) {
            }
            try {
                CronScheduler.scheduleAll(this)
                lastCronScheduleAllAt.set(
                    android.os.SystemClock.elapsedRealtime()
                )
            } catch (ignored: Throwable) {
            }
            try {
                // Feed ki khabar 6 ghante par peeche taaza.
                com.radhe.assistant.feed.FeedEngine.schedule(this)
            } catch (ignored: Throwable) {
            }
            try {
                // Jenna khud pehle message kare: ghante-ghante
                // jaanch, seema ProactiveMessages me pakki.
                ProactiveMessages.schedule(this)
            } catch (ignored: Throwable) {
            }
            try {
                // Wake word default band hai; chalu+anumati ho
                // tabhi sunna shuru hoga (main thread par).
                // onCreate me mic-type fail hua ho toh
                // yaha ek koshish aur — warna engine
                // bina mic-type ke chalu ho jata tha.
                ifAlive {
                    ensureForegroundType()
                    WakeWordEngine.refresh(this)
                }
            } catch (ignored: Throwable) {
            }
        }.apply {
            isDaemon = true
            try {
                start()
            } catch (ignored: Throwable) {
                // Thread na uthe toh service phir bhi
                // foreground rahe; watchdog darwaze
                // uthane ki koshish karega.
            }
        }
        startWatchdog()
    }

    /**
     * Darwaza-rakhwala: gateway ya koi chat darwaza beech
     * me mar jaye (bind fail, thread galti) toh pehle woh
     * app dobara khulne tak mara rehta tha — bahar se
     * "Jenna jawab nahi de rahi" aur wajah kahin nahi.
     * Ab service zinda rehte har minute jaanch hoti hai;
     * sab start() idempotent hain (chalta darwaza dobara
     * nahi khulta). Lagatar fail par intezaar badhta hai
     * (1 -> 10 minute) taaki port bandha ho toh crash
     * report ka dher na lage. Agent yaha bhi nahi chhuta.
     */
    private fun startWatchdog() {
        val generation: Int
        synchronized(this) {
            // Samay-seema par band ho rahi service ke
            // peeche rakhwala kabhi phir na uthe.
            if (watchdogAlive || timedOut) return
            watchdogAlive = true
            generation = ++watchdogGeneration
        }
        val appContext = applicationContext
        Thread {
          try {
            var waitMs = 60_000L
            var gatewayDownStreak = 0
            while (watchdogAlive &&
                generation == watchdogGeneration
            ) {
                try {
                    Thread.sleep(waitMs)
                } catch (ignored: Throwable) {
                    break
                }
                if (!watchdogAlive ||
                    generation != watchdogGeneration
                ) {
                    break
                }
                var allUp = true
                // §385: har start lifecycle taale ke
                // andar, peedhi-jaanch samet — band
                // service ke peeche kuch phir zinda
                // nahi hoga.
                try {
                    synchronized(lifecycleLock) {
                        if (watchdogAlive &&
                            generation == watchdogGeneration &&
                            !GatewayServer.running
                        ) {
                            allUp = false
                            GatewayServer.start(appContext)
                        }
                    }
                } catch (ignored: Throwable) {
                    allUp = false
                }
                // Muse darwaza Settings ke hisaab se —
                // chalu ho aur mar gaya ho toh phir uthao,
                // band kiya ho toh band hi rakho.
                try {
                    synchronized(lifecycleLock) {
                        if (watchdogAlive &&
                            generation == watchdogGeneration
                        ) {
                            MuseDoorServer.refresh(appContext)
                            MuseRelayClient.refresh(appContext)
                        }
                    }
                } catch (ignored: Throwable) {
                }
                // Local darwaza lagatar band rahe (do baar
                // uthane ki koshish ke baad bhi) toh bell me
                // khabar — pehle wajah sirf crash record me
                // dab jati thi. Pakke shabd, dohra rok ke
                // saath; ek pal ki rukawat par khabar nahi.
                if (GatewayServer.running) {
                    gatewayDownStreak = 0
                } else {
                    gatewayDownStreak++
                    if (gatewayDownStreak == 3) {
                        try {
                            NewsStore.add(
                                appContext,
                                "🔔",
                                "Jenna ka local darwaza band hai",
                                "Dusri app se Jenna tak ka " +
                                    "raasta abhi nahi khul " +
                                    "raha. Jenna khol kar " +
                                    "dekho.",
                                "main"
                            )
                        } catch (ignored: Throwable) {
                        }
                    }
                }
                // Chakkar ke beech service band ho gayi ho
                // toh baaki darwaze band service ke peeche
                // na uthen — jaanch sirf chakkar ke shuru
                // me thi, ek start() der lagaye toh baaki
                // sab bina jaanch uth jate the.
                if (!watchdogAlive ||
                    generation != watchdogGeneration
                ) {
                    break
                }
                // Chat darwazon ka running haal bahar nahi
                // dikhta; start() khud daawa jaanchta hai.
                // §385: sab lifecycle taale ke andar.
                try {
                    synchronized(lifecycleLock) {
                        if (watchdogAlive &&
                            generation == watchdogGeneration
                        ) {
                            TelegramGateway.start(appContext)
                            DiscordGateway.start(appContext)
                            SlackGateway.start(appContext)
                            // WhatsApp ka polling chakkar
                            // nahi hai; outbox me bacha
                            // jawab rakhwala hi phir
                            // bhejwayega.
                            WhatsAppGateway
                                .flushOutboxAsync(appContext)
                        }
                    }
                } catch (ignored: Throwable) {
                }
                // Wake word bhi rakhwale ke paas: anumati
                // baad me mili ho, seva baad me aayi ho ya
                // engine atak gaya ho — har minute refresh
                // use jaga dega. Pehle band-pada wake app
                // dobara khulne tak mara rehta tha. Band
                // service ke peeche mic kabhi nahi khulega.
                try {
                    synchronized(lifecycleLock) {
                        if (watchdogAlive &&
                            generation == watchdogGeneration
                        ) {
                            // Mic anumati baad me mili ho
                            // toh foreground type bhi yahi
                            // taaza ho — pehle sirf
                            // onStartCommand type badalta
                            // tha, rakhwala engine chalu
                            // kar deta tha par type
                            // dataSync hi rehta tha aur
                            // peeche mic band rehta tha
                            // (galat wajah: "anumati nahi").
                            ensureForegroundType()
                            WakeWordEngine.refresh(appContext)
                        }
                    }
                } catch (ignored: Throwable) {
                }
                waitMs = if (allUp) {
                    60_000L
                } else {
                    minOf(waitMs * 2, 600_000L)
                }
            }
          } catch (ignored: Throwable) {
            // Rakhwala kisi bhi wajah mare, nishan
            // finally me khulega — agla onStartCommand
            // use phir lagayega.
          } finally {
            synchronized(this@AssistantService) {
                if (generation == watchdogGeneration) {
                    watchdogAlive = false
                }
            }
          }
        }.apply {
            isDaemon = true
            name = "gateway-watchdog"
            try {
                start()
            } catch (ignored: Throwable) {
                // Thread na uthe toh nishan kholo, taaki
                // agla onStartCommand phir koshish kare —
                // pehle watchdogAlive true atka rehta tha.
                synchronized(this@AssistantService) {
                    if (generation == watchdogGeneration) {
                        watchdogAlive = false
                    }
                }
            }
        }
    }

    /**
     * Saare darwaze asal me band karo — pehle sirf
     * running/watchdog nishan band hota tha aur gateway/
     * Telegram/Discord/Slack band service ke peeche chalte
     * rehte the. Har stop apne Throwable jaal me: ek gire
     * toh baaki phir bhi band honge. Chalta agent turn
     * nahi katega, sirf naya kaam uthna band hoga; service
     * dobara uthne par onCreate/watchdog inhe phir chalu
     * kar dega (stop ke baad start pakka hai).
     */
    private fun stopGateways() {
        try {
            GatewayServer.stop()
        } catch (ignored: Throwable) {
        }
        try {
            MuseDoorServer.stop()
            MuseRelayClient.stop()
        } catch (ignored: Throwable) {
        }
        try {
            TelegramGateway.stop()
        } catch (ignored: Throwable) {
        }
        try {
            DiscordGateway.stop()
        } catch (ignored: Throwable) {
        }
        try {
            SlackGateway.stop()
        } catch (ignored: Throwable) {
        }
    }

    override fun onDestroy() {
        // §385: band-karna lifecycle taale me —
        // peeche wala start ya toh isse pehle ho
        // chuka hoga (yeh use band karega) ya
        // iske baad jaanch par ruk jayega.
        synchronized(lifecycleLock) {
            serviceAlive = false
            running = false
            synchronized(this) {
                watchdogAlive = false
                watchdogGeneration++
            }
            stopGateways()
            // Mic foreground seva gayi toh sunna bhi
            // band — pehle engine bina mic-seva ke
            // chalta rehta tha.
            try {
                WakeWordEngine.stop()
            } catch (ignored: Throwable) {
            }
        }
        // Timeout wale instance par aaya start khaya
        // gaya tha — instance marte hi taaza instance
        // utha do, warna Jenna kholne par bhi service
        // band rehti thi. Nishan sirf tab lagta hai
        // jab asal start aaya ho, isliye timeout ->
        // restart ka chakkar apne aap nahi banta.
        if (pendingRestart) {
            pendingRestart = false
            try {
                start(applicationContext)
            } catch (ignored: Throwable) {
            }
        }
        super.onDestroy()
    }

    /**
     * Android 15 (API 35) samay-seema ka jaal.
     *
     * dataSync foreground service ko 24 ghante me kul
     * 6 ghante ki seema hai (targetSdk 35 par). Seema
     * poori ho toh system yeh bulata hai; kuch hi
     * second me service band na ho toh system use
     * galti ke saath gira deta hai. Isliye yaha pehle
     * nishan band, phir foreground chhodna aur
     * stopSelf, khabar sabse baad me.
     *
     * compileSdk abhi 34 hai, isliye override nahi
     * lagaya — SDK 34 me yeh method hai hi nahi aur
     * override compile gira deta. Naam aur signature
     * bilkul API 35 wale Service jaisa hai, isliye
     * Android 15 par framework ise khud bula lega;
     * purane phone par yeh sirf ek aam method hai,
     * kabhi bulaya nahi jayega. compileSdk 35 karte
     * samay override lagana hai (Kotlin tab khud
     * galti dikha kar yaad dila dega).
     */
    fun onTimeout(startId: Int, fgsType: Int) {
        // Pehle nishan: rakhwala aur beech me aaya
        // onStartCommand ab kuch phir nahi uthayega,
        // isliye turant restart ka chakkar nahi
        // banega. running=false isliye bhi zaroori
        // hai ki Jenna khulte hi onResume service
        // taaze instance par phir utha de.
        // §385: lifecycle taale me (onDestroy wala
        // hi niyam) — rakhwala band ke baad kuch
        // phir zinda nahi karega, warna samay-seema
        // ka maksad hi bekaar tha.
        synchronized(lifecycleLock) {
            timedOut = true
            serviceAlive = false
            running = false
            lastStartFailure = "timeout"
            synchronized(this) {
                watchdogAlive = false
                watchdogGeneration++
            }
            // Darwaze asal me band: local gateway ka
            // socket band, chat darwazon ki poll
            // cancel — band service ke peeche naya
            // kaam nahi uthega. Chalta turn nahi
            // katega. Yeh sab seema-band hai, isliye
            // kuch-second wali seema me atakta nahi.
            stopGateways()
            // Mic sunna band — foreground seva ja
            // rahi hai, peeche mic khula nahi rehna
            // chahiye. onDestroy me bhi hai; dohra
            // band surakshit hai.
            try {
                WakeWordEngine.stop()
            } catch (ignored: Throwable) {
            }
        }
        // Dono alag jaal me — ek gire toh dusra phir
        // bhi chale, service latki na rahe.
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Throwable) {
        }
        foregroundType = 0
        try {
            stopSelf()
        } catch (ignored: Throwable) {
        }
        // Chuppi nahi: wajah ke saath tap wali
        // khabar. Yeh ummeed wali system-rok hai,
        // crash nahi — CrashRecorder me nahi jayegi.
        try {
            notifyTapToOpen(this, "timeout")
        } catch (ignored: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (foregroundFailed) {
            // Foreground bana hi nahi aur stopSelf ho chuka
            // hai — START_STICKY dene par system service
            // ko baar-baar uthata rehta, har baar wahi fail
            // aur wahi khabar. Jenna khulne par taazi
            // koshish hogi.
            return START_NOT_STICKY
        }
        if (timedOut) {
            // Samay-seema par band ho rahi service ko
            // beech me aaya start phir zinda na kare:
            // START_STICKY/rakhwala/wake/foreground
            // yaha se dobara chalu hue toh timeout ->
            // restart -> timeout ka chakkar aur khabar
            // ka dher banega. Jenna khulne par taaza
            // instance aam raaste se uthega. stopSelf
            // dohra isliye ki onTimeout wala kisi
            // wajah gira ho toh band hona phir bhi
            // pakka ho.
            // Yeh start khaya nahi jayega: onDestroy
            // me taaza instance uth jayega.
            pendingRestart = true
            try { stopSelf() } catch (ignored: Throwable) {}
            return START_NOT_STICKY
        }
        // Watchdog thread kabhi na utha ho / mar gaya ho
        // toh yahi se phir lagao (daawa andar pakka hai,
        // dohra kabhi nahi).
        if (!watchdogAlive) startWatchdog()
        // Jenna dobara khulne par samay wale kaam phir
        // pakke karo (5 minute ki seema ke saath, peeche
        // ke thread par): scheduleAll pehle sirf service
        // ke onCreate me tha — service pehle se zinda ho
        // toh app khulna use bulata hi nahi tha. Backup
        // restore ke baad naye id wale kaam (restore wala
        // sandesh khud kehta hai "app band karke phir
        // kholo") aur khoya hua alarm, dono agle
        // maintenance (12 ghante tak) atke rehte the.
        // KEEP policy hai: chalta worker nahi katega,
        // laga alarm dohra nahi hoga.
        // Ek-disha ghadi: phone ki ghadi peeche ho jaye
        // toh 5-minute seema ghanto tak scheduleAll
        // rokti rehti thi.
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val lastMs = lastCronScheduleAllAt.get()
        if (nowMs - lastMs >= 5 * 60_000L &&
            lastCronScheduleAllAt.compareAndSet(lastMs, nowMs)
        ) {
            val appContext = applicationContext
            Thread {
                try {
                    CronScheduler.scheduleAll(appContext)
                } catch (ignored: Throwable) {
                }
            }.apply {
                isDaemon = true
                try {
                    start()
                } catch (ignored: Throwable) {
                    // Thread na uthe toh nishan wapas —
                    // agla khulna phir koshish karega,
                    // 5 minute chuppi nahi lagegi.
                    lastCronScheduleAllAt.compareAndSet(
                        nowMs, lastMs
                    )
                }
            }
        }
        // Jenna dobara khulne / Settings save par service
        // yahi aati hai: mic type taaza karo (wake baad me
        // chalu hua ho toh Android 14 peeche mic band kar
        // sakta tha) aur wake engine jaga do.
        try {
            ifAlive {
                ensureForegroundType()
                WakeWordEngine.refresh(this)
            }
        } catch (ignored: Throwable) {
        }
        return START_STICKY
    }

    private fun ensureForegroundType() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        var desired = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            val settings = AssistantApp.from(this).settings
            if (settings.wakeWordEnabled &&
                WakeWordEngine.hasMicPermission(this) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                desired = desired or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        } catch (ignored: Throwable) {
        }
        if (desired == foregroundType) return
        try {
            createChannel()
            startForeground(
                NOTIFICATION_ID, buildNotification(), desired
            )
            foregroundType = desired
        } catch (ignored: Throwable) {
            // Type na badle toh purani foreground haalat
            // waisi hi rakho — service girana nahi hai.
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Jenna",
                NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        // CLEAR_TOP|SINGLE_TOP: peeche dabi Jenna wahi
        // saamne aaye, upar dusri Jenna na chadhe
        // (JennaActivity singleTop hai).
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, JennaActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder
            .setContentTitle("Jenna")
            .setContentText("Jenna yahi hai")
            .setContentIntent(tap)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    companion object {
        // §385: service ke jeevan ka ek hi taala.
        // Peeche wale thread (onCreate/rakhwala)
        // jaanch karke start bulate the aur beech
        // me onDestroy/onTimeout sab band kar deta
        // tha — fir start band service ke peeche
        // darwaze phir zinda kar deta tha, band
        // karne wala koi nahi (rakhwala bhi mar
        // chuka). Ab jaanch+start aur band-karna
        // ek hi taale me hain: ya start band se
        // pehle hoga (band use band karega) ya
        // band ke baad jaanch fail hogi.
        private val lifecycleLock = Any()

        // Service asal me chal rahi hai kya — screen
        // saamne aane par dobara koshish isi se tay hoti
        // hai, jhootha 'chal raha hai' kahin nahi dikhta.
        @Volatile
        private var running = false

        val isRunning: Boolean
            get() = running

        // Aakhri fail ki wajah ka chhota naam:
        // "not_allowed" (Android ne peeche se roka),
        // "foreground" (foreground nahi bana) ya
        // "timeout" (Android 15 samay-seema poori).
        @Volatile
        var lastStartFailure: String? = null
            private set

        private const val CHANNEL_ID = "assistant_service"
        private const val NOTIFICATION_ID = 1001

        // Aakhri scheduleAll (app khulne wala) kab hua —
        // har onStartCommand par file/WorkManager na
        // thoke, isliye 5 minute ki seema.
        // Shuru me seema se peeche: elapsedRealtime
        // boot ke turant baad chhota hota hai, 0 rakhne
        // se pehla scheduleAll 5 minute ruk jata tha.
        private val lastCronScheduleAllAt =
            java.util.concurrent.atomic.AtomicLong(-300_000L)

        /**
         * Service uthane ki koshish. Android 12+ peeche se
         * (boot/update receiver, background) foreground
         * service uthane se rokta hai —
         * ForegroundServiceStartNotAllowedException. Yeh
         * ummeed wali rok hai, crash nahi: pehle yahi galti
         * crash-report bankar chat me raw stack trace ke
         * saath leak hui thi (2026-12-16 phone video).
         * Ab rok lage toh tap wali khabar jati hai aur
         * Jenna khulte hi service aam raaste se uth jati
         * hai; galti record nahi hoti. Dusri asal galti
         * upar wale jaal ke liye aage badhti hai.
         * Lautaata hai: service uthne gayi ya nahi.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, AssistantService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (error: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException
                // (API 31+) IllegalStateException ki hi
                // santaan hai; purane phone par woh class
                // hai hi nahi, isliye naam se pehchan.
                val notAllowed =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        error.javaClass.name ==
                        "android.app." +
                        "ForegroundServiceStartNotAllowedException"
                if (!notAllowed) throw error
                lastStartFailure = "not_allowed"
                try {
                    notifyTapToOpen(context, "not_allowed")
                } catch (ignored: Throwable) {
                }
                false
            }
        }

        /**
         * Service peeche se na uth paye (restart/update par
         * Android rok de, foreground na bane, ya Android 15
         * samay-seema par use band kar de) toh chuppi
         * nahi — tap wali khabar. Jenna khulte hi service
         * aam raaste se phir uth jati hai.
         */
        fun notifyTapToOpen(
            context: Context,
            reason: String? = null
        ) {
            // Wajah saaf shabdon me, Jenna ki boli me —
            // pehle sirf 'shuru nahi ho payi' tha, kyun
            // woh kahin nahi tha.
            val effectiveReason = reason ?: lastStartFailure
            val why = when (effectiveReason) {
                "not_allowed" ->
                    "Android ne peeche se shuru hone " +
                        "se roka hai. Jenna kholo, " +
                        "peeche ka kaam phir shuru ho " +
                        "jayega."
                "foreground" ->
                    "Peeche wali service ban nahi " +
                        "payi. Jenna kholo, main phir " +
                        "koshish karungi."
                "timeout" ->
                    "Android ne peeche chalne ki " +
                        "samay-seema poori kar di " +
                        "hai, isliye peeche wali " +
                        "service aur uske darwaze " +
                        "band ho gaye hain. " +
                        "Jenna kholo, woh phir shuru " +
                        "ho jayegi."
                else ->
                    "Jenna kholo, peeche ka kaam phir " +
                        "shuru ho jayega."
            }
            // Samay-seema par service chal rahi thi aur
            // band hui hai — 'shuru nahi ho payi' waha
            // jhooth hota, isliye title bhi wajah ke
            // hisaab se.
            val title = if (effectiveReason == "timeout") {
                "Jenna peeche ruk gayi hai"
            } else {
                "Jenna peeche shuru nahi ho payi"
            }
            // Bell me bhi khabar: notification band ho toh
            // tap wali khabar dikhti hi nahi thi aur peeche
            // ke darwaze chup-chaap mare rehte the. Shabd
            // pakke aur saade hain (dohra rok lagega).
            try {
                NewsStore.add(
                    context,
                    "🔔",
                    title,
                    why,
                    "main"
                )
            } catch (ignored: Throwable) {
            }
            try {
                val ctx = context.applicationContext
                val manager = ctx.getSystemService(
                    NotificationManager::class.java
                ) ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Jenna",
                            NotificationManager.IMPORTANCE_LOW
                        )
                    )
                }
                val tap = PendingIntent.getActivity(
                    ctx, 1,
                    Intent(ctx, JennaActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    ),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                val builder =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        Notification.Builder(ctx, CHANNEL_ID)
                    } else {
                        @Suppress("DEPRECATION")
                        Notification.Builder(ctx)
                    }
                manager.notify(
                    TAP_NOTIFICATION_ID,
                    builder
                        .setContentTitle("Jenna")
                        .setContentText(
                            "$title — kholne ke liye dabao"
                        )
                        .setContentIntent(tap)
                        .setSmallIcon(
                            android.R.drawable.ic_dialog_info
                        )
                        .setAutoCancel(true)
                        .build()
                )
            } catch (ignored: Throwable) {
            }
        }

        private const val TAP_NOTIFICATION_ID = 1002
    }
}
