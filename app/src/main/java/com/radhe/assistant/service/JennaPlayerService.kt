package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock

/**
 * §494 Jenna ka apna peeche wala player (fallback).
 *
 * Phone proof 2026-12-21 v191: Sunflower ki asal file
 * mil gayi (MediaStore 987, Lark folder 1189 gaane,
 * anumati mili), par Lark ka media session cold
 * haalat me peeche se jaga hi nahi — browser judai aur
 * media-button service intent dono ke baad session nahi
 * mila, isliye playFromUri bolne ko koi tha hi nahi.
 * Screen saamne nahi khuli, woh sahi raha.
 *
 * User ne pehle Lark wala raasta chuna tha Jenna player
 * ke bajaye, isliye yeh sirf fallback hai: Lark session
 * mile toh Lark hi pehle, na mile ya Lark file na
 * chalaye tabhi Jenna khud peeche bajati hai, aur jawab
 * me saaf bola jata hai gaana Jenna baja rahi hai, Lark
 * nahi. Screen/app/chooser kuch nahi khulta — sirf
 * foreground-service notification (Android ka niyam hai,
 * peeche gaana bajane ke liye lazmi) aur media session,
 * taaki pause/next/previous/now_playing wahi se chalein.
 */
object JennaPlayer {

    data class Song(
        val uri: Uri,
        val title: String,
        val artist: String
    )

    @Volatile
    var current: Song? = null
        private set

    @Volatile
    private var queue: List<Song> = emptyList()

    @Volatile
    private var index: Int = -1

    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private var appContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    var lastError: String? = null
        private set

    val isLoaded: Boolean
        get() = current != null && player != null

    val isPlaying: Boolean
        get() = try {
            player?.isPlaying == true
        } catch (ignored: Throwable) {
            false
        }

    fun positionMs(): Long = try {
        player?.currentPosition?.toLong() ?: -1L
    } catch (ignored: Throwable) {
        -1L
    }

    fun durationMs(): Long = try {
        player?.duration?.toLong() ?: -1L
    } catch (ignored: Throwable) {
        -1L
    }

    /** Kataar set karke chuna gaana peeche bajao. */
    @Synchronized
    fun playQueue(
        context: Context,
        songs: List<Song>,
        startIndex: Int
    ): Boolean {
        if (songs.isEmpty()) return false
        queue = songs
        return playAt(context, startIndex)
    }

    @Synchronized
    fun play(context: Context): Boolean {
        val song = current ?: return false
        if (player == null) {
            val idx = queue.indexOf(song)
            return playAt(context, if (idx >= 0) idx else 0)
        }
        return resume(context)
    }

    @Synchronized
    fun pause() {
        try {
            if (player?.isPlaying == true) player?.pause()
        } catch (ignored: Throwable) {
        }
        publishState()
        JennaPlayerService.refreshNotification()
    }

    @Synchronized
    fun next(context: Context): Boolean {
        if (queue.isEmpty()) return false
        return playAt(context, (index + 1) % queue.size)
    }

    @Synchronized
    fun previous(context: Context): Boolean {
        if (queue.isEmpty()) return false
        // 3 second se aage ho toh wahi gaana shuru se,
        // warna pichhla — aam player wala vyavhaar.
        return if (positionMs() > 3_000L) {
            playAt(context, index)
        } else {
            playAt(
                context,
                (index - 1 + queue.size) % queue.size
            )
        }
    }

    @Synchronized
    fun stop() {
        try {
            player?.stop()
        } catch (ignored: Throwable) {
        }
        try {
            player?.release()
        } catch (ignored: Throwable) {
        }
        player = null
        current = null
        index = -1
        publishState()
        abandonFocus()
    }

    private fun playAt(context: Context, idx: Int): Boolean {
        if (queue.isEmpty()) return false
        val safe = ((idx % queue.size) + queue.size) % queue.size
        val song = queue[safe]
        appContext = context.applicationContext
        lastError = null
        if (!requestFocus(context)) {
            // Focus na mile toh bhi koshish: dusra app
            // baj raha ho toh woh focus kho kar rukega,
            // do awaazein saath nahi bajengi.
        }
        try {
            val old = player
            player = null
            try {
                old?.stop()
            } catch (ignored: Throwable) {
            }
            try {
                old?.release()
            } catch (ignored: Throwable) {
            }
            val fresh = MediaPlayer()
            fresh.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_MUSIC
                    )
                    .build()
            )
            try {
                fresh.setWakeMode(
                    context,
                    PowerManager.PARTIAL_WAKE_LOCK
                )
            } catch (ignored: Throwable) {
            }
            fresh.setDataSource(context, song.uri)
            fresh.setOnCompletionListener {
                // Gaana khatam: kataar ka agla peeche se.
                val ctx = appContext
                if (ctx != null && queue.isNotEmpty()) {
                    synchronized(this@JennaPlayer) {
                        playAt(ctx, index + 1)
                    }
                }
            }
            fresh.setOnErrorListener { _, what, extra ->
                lastError = "player error $what/$extra"
                publishState()
                true
            }
            fresh.prepare()
            fresh.start()
            player = fresh
            current = song
            index = safe
            ensureSession(context)
            publishState()
            JennaPlayerService.start(context)
            JennaPlayerService.refreshNotification()
            return fresh.isPlaying
        } catch (e: Throwable) {
            lastError = e.javaClass.simpleName
            player = null
            current = null
            publishState()
            return false
        }
    }

    private fun resume(context: Context): Boolean {
        appContext = context.applicationContext
        requestFocus(context)
        return try {
            player?.start()
            ensureSession(context)
            publishState()
            JennaPlayerService.start(context)
            JennaPlayerService.refreshNotification()
            player?.isPlaying == true
        } catch (e: Throwable) {
            lastError = e.javaClass.simpleName
            false
        }
    }

    private fun requestFocus(context: Context): Boolean {
        return try {
            val audio = context.getSystemService(
                Context.AUDIO_SERVICE
            ) as? AudioManager ?: return false
            if (Build.VERSION.SDK_INT >= 26) {
                val request = AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN
                ).setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_MUSIC
                        )
                        .build()
                ).setOnAudioFocusChangeListener { change ->
                    // Lark ya koi aur app focus le le toh
                    // Jenna chup ho jaye — do gaane saath
                    // kabhi nahi.
                    if (change ==
                        AudioManager.AUDIOFOCUS_LOSS ||
                        change ==
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        pause()
                    }
                }.build()
                focusRequest = request
                audio.requestAudioFocus(request) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                audio.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun abandonFocus() {
        try {
            val ctx = appContext ?: return
            val audio = ctx.getSystemService(
                Context.AUDIO_SERVICE
            ) as? AudioManager ?: return
            val request = focusRequest
            if (Build.VERSION.SDK_INT >= 26 && request != null) {
                audio.abandonAudioFocusRequest(request)
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Apna media session — pause/next/now_playing aur
     * system ke media button yahi se chalte hain. Naam
     * asal gaane ka, app Jenna: chhupana kuch nahi.
     */
    private fun ensureSession(context: Context) {
        if (session != null) return
        try {
            val created = MediaSession(context, "JennaPlayer")
            created.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    appContext?.let { play(it) }
                }

                override fun onPause() = pause()

                override fun onStop() {
                    stop()
                    JennaPlayerService.stopSelf()
                }

                override fun onSkipToNext() {
                    appContext?.let { next(it) }
                }

                override fun onSkipToPrevious() {
                    appContext?.let { previous(it) }
                }

                override fun onSeekTo(pos: Long) {
                    try {
                        player?.seekTo(pos.toInt())
                    } catch (ignored: Throwable) {
                    }
                    publishState()
                }
            })
            created.isActive = true
            session = created
        } catch (ignored: Throwable) {
            // Session na bane toh bhi gaana bajega;
            // proof player ki asal haalat se hoga.
        }
    }

    fun publishState() {
        val active = session ?: return
        try {
            val song = current
            if (song != null) {
                active.setMetadata(
                    MediaMetadata.Builder()
                        .putString(
                            MediaMetadata.METADATA_KEY_TITLE,
                            song.title
                        )
                        .putString(
                            MediaMetadata.METADATA_KEY_ARTIST,
                            song.artist
                        )
                        .putString(
                            MediaMetadata.METADATA_KEY_MEDIA_ID,
                            song.uri.toString()
                        )
                        .putLong(
                            MediaMetadata.METADATA_KEY_DURATION,
                            durationMs().coerceAtLeast(0L)
                        )
                        .build()
                )
            }
            val state = when {
                song == null -> PlaybackState.STATE_STOPPED
                isPlaying -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
            active.setPlaybackState(
                PlaybackState.Builder()
                    .setState(
                        state,
                        positionMs().coerceAtLeast(0L),
                        if (state == PlaybackState.STATE_PLAYING) {
                            1f
                        } else {
                            0f
                        },
                        SystemClock.elapsedRealtime()
                    )
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_STOP or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackState.ACTION_SEEK_TO
                    )
                    .build()
            )
        } catch (ignored: Throwable) {
        }
    }
}

/**
 * Foreground service sirf isliye ki Android peeche
 * gaana bajane de aur process zinda rahe. Screen par
 * kuch nahi khulta; notification me gaane ka naam aur
 * Jenna saaf dikhta hai.
 */
class JennaPlayerService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        instance = this
        // startForegroundService se aaye hon toh pehle
        // foreground dikhana lazmi hai, warna system
        // app band kar sakta hai — stop par bhi pehle
        // dikha kar fir hatao.
        showForeground()
        when (intent?.action) {
            ACTION_PAUSE -> JennaPlayer.pause()
            ACTION_PLAY -> JennaPlayer.play(this)
            ACTION_NEXT -> JennaPlayer.next(this)
            ACTION_PREVIOUS -> JennaPlayer.previous(this)
            ACTION_STOP -> {
                JennaPlayer.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        refreshNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun showForeground() {
        try {
            val notification = buildNotification(this)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (ignored: Throwable) {
            // Foreground na mile toh bhi player process
            // me bajta rahega; proof asal haalat se hoga.
        }
    }

    companion object {
        private const val CHANNEL_ID = "jenna_player"
        private const val NOTIFICATION_ID = 4941
        const val ACTION_PLAY = "com.radhe.assistant.PLAYER_PLAY"
        const val ACTION_PAUSE = "com.radhe.assistant.PLAYER_PAUSE"
        const val ACTION_NEXT = "com.radhe.assistant.PLAYER_NEXT"
        const val ACTION_PREVIOUS =
            "com.radhe.assistant.PLAYER_PREVIOUS"
        const val ACTION_STOP = "com.radhe.assistant.PLAYER_STOP"

        @Volatile
        private var instance: JennaPlayerService? = null

        fun start(context: Context) {
            try {
                val intent = Intent(
                    context, JennaPlayerService::class.java
                )
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (ignored: Throwable) {
                // Background se foreground service rok lage
                // toh player fir bhi bajega (process door
                // service se zinda hai).
            }
        }

        fun stopSelf() {
            try {
                instance?.stopForeground(STOP_FOREGROUND_REMOVE)
                instance?.stopSelf()
            } catch (ignored: Throwable) {
            }
        }

        fun refreshNotification() {
            val service = instance ?: return
            try {
                val manager = service.getSystemService(
                    Context.NOTIFICATION_SERVICE
                ) as? NotificationManager ?: return
                manager.notify(
                    NOTIFICATION_ID, buildNotification(service)
                )
            } catch (ignored: Throwable) {
            }
        }

        private fun actionIntent(
            context: Context,
            action: String,
            code: Int
        ): PendingIntent {
            val intent = Intent(
                context, JennaPlayerService::class.java
            ).setAction(action)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(
                    context, code, intent, flags
                )
            } else {
                PendingIntent.getService(
                    context, code, intent, flags
                )
            }
        }

        private fun buildNotification(
            context: Context
        ): Notification {
            val manager = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as? NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && manager != null) {
                try {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Jenna gaana",
                            NotificationManager.IMPORTANCE_LOW
                        )
                    )
                } catch (ignored: Throwable) {
                }
            }
            val song = JennaPlayer.current
            val title = song?.title ?: "Jenna"
            val text = when {
                song == null -> "Gaana ruka hai"
                JennaPlayer.isPlaying ->
                    (song.artist.ifBlank { "Jenna peeche baja rahi hai" })
                else -> "Ruka hua hai"
            }
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(JennaPlayer.isPlaying)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_previous,
                        "Pichhla",
                        actionIntent(context, ACTION_PREVIOUS, 1)
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        if (JennaPlayer.isPlaying) {
                            android.R.drawable.ic_media_pause
                        } else {
                            android.R.drawable.ic_media_play
                        },
                        if (JennaPlayer.isPlaying) {
                            "Roko"
                        } else {
                            "Bajao"
                        },
                        actionIntent(
                            context,
                            if (JennaPlayer.isPlaying) {
                                ACTION_PAUSE
                            } else {
                                ACTION_PLAY
                            },
                            2
                        )
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_next,
                        "Agla",
                        actionIntent(context, ACTION_NEXT, 3)
                    ).build()
                )
                .build()
        }
    }
}
