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
import android.util.Base64
import android.util.DisplayMetrics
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

    internal fun started(stop: () -> Unit) {
        stopper = stop
        running = true
    }

    internal fun putFrame(base64: String) {
        frameBase64 = base64
        frameAtMs = System.currentTimeMillis()
    }

    internal fun stopped() {
        running = false
        frameBase64 = null
        frameAtMs = 0L
        stopper = null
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
    fun latestFrame(): String? {
        if (!running) return null
        return frameBase64
    }

    /** Frame kitna purana hai (ms), na ho toh -1. */
    fun frameAgeMs(): Long =
        if (frameBase64 == null) -1L
        else System.currentTimeMillis() - frameAtMs

    fun stop() {
        try { stopper?.invoke() } catch (ignored: Throwable) {}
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
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    @Volatile private var lastEncodeAt = 0L
    @Volatile private var stopping = false
    // Har nayi shuruaat ki pehchan: purani projection ka
    // onStop nayi shuruaat ko band na kar de.
    @Volatile private var generation = 0
    private var handler: Handler? = null
    // Throttle me atka aakhri frame: screen ruk jaye toh
    // yahi encode hoga, warna aakhri badlav kabhi dikhta
    // hi nahi tha (purana frame taaza bankar jata tha).
    private var pendingImage: Image? = null
    private val pendingScheduled = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?, flags: Int, startId: Int
    ): Int {
        try {
            if (intent?.action == ACTION_STOP) {
                stopVision()
                return START_NOT_STICKY
            }
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            @Suppress("DEPRECATION")
            val data: Intent? =
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            if (resultCode == 0 || data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            // Dobara shuruaat (dohra consent / band ke turant
            // baad chalu): purane sansadhan pehle saaf, aur
            // stopping jhanda wapas false — warna nayi
            // service band hi nahi hoti thi (stopVision
            // pehle se true dekh kar laut jata tha) aur
            // purani projection/virtual display leak hoti thi.
            generation++
            stopping = false
            releaseResources()
            // Android 14 niyam: pehle mediaProjection type ke
            // saath foreground, phir projection maango.
            createChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            startProjection(resultCode, data)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.start", error)
            stopVision()
        }
        return START_NOT_STICKY
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val manager = getSystemService(
            Context.MEDIA_PROJECTION_SERVICE
        ) as MediaProjectionManager
        val proj = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("projection nahi mila")
        projection = proj
        // Android 14: callback pehle darj, warna virtual
        // display bante hi SecurityException.
        val myGeneration = generation
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // User ne system se band kiya — saaf band karo.
                // Purani projection ka onStop nayi shuruaat
                // ko na mare.
                if (myGeneration == generation) stopVision()
            }
        }, null)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(320)
        val height = metrics.heightPixels.coerceAtLeast(320)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, 2
        )
        imageReader = reader
        val handlerThread = HandlerThread("screen-vision")
        handlerThread.start()
        thread = handlerThread
        val h = Handler(handlerThread.looper)
        handler = h
        reader.setOnImageAvailableListener({ r ->
            try { onFrame(r) } catch (ignored: Throwable) {}
        }, h)

        virtualDisplay = proj.createVirtualDisplay(
            "JennaScreenVision",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        ) ?: throw IllegalStateException("virtual display nahi bana")
        ScreenVision.started { stopVision() }
    }

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (ignored: Throwable) {
            null
        } ?: return
        val now = System.currentTimeMillis()
        // Lagatar taaza frame: 250ms se tez encode phone
        // garam karega. Par throttle me aaya frame phenkna
        // galat tha: screen wahi ruk jaye toh aakhri badlav
        // kabhi encode hi nahi hota tha. Ab woh pending
        // rehta hai aur samay pura hote hi encode hota hai;
        // usse naya aaye toh purana pending band.
        if (now - lastEncodeAt < 250L) {
            synchronized(this) {
                try { pendingImage?.close() } catch (ignored: Throwable) {}
                pendingImage = image
            }
            if (pendingScheduled.compareAndSet(false, true)) {
                val delay = 250L - (now - lastEncodeAt) + 10L
                val posted = handler?.postDelayed({
                    pendingScheduled.set(false)
                    val pending = synchronized(this) {
                        val taken = pendingImage
                        pendingImage = null
                        taken
                    }
                    if (pending != null && !stopping) {
                        encodeFrame(pending)
                    } else if (pending != null) {
                        try { pending.close() } catch (ignored: Throwable) {}
                    }
                }, delay) ?: false
                if (!posted) pendingScheduled.set(false)
            }
            return
        }
        encodeFrame(image)
    }

    private fun encodeFrame(image: Image) {
        try {
            lastEncodeAt = System.currentTimeMillis()
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmapWidth = image.width +
                if (pixelStride > 0) rowPadding / pixelStride else 0
            val bitmap = Bitmap.createBitmap(
                bitmapWidth, image.height, Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = if (bitmapWidth != image.width) {
                Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            } else {
                bitmap
            }
            // 640 chauda frame: akshar padhe jate hain, photo
            // halki rehti hai — model tak jaldi pahunchti hai.
            val scaled = if (cropped.width > 640) {
                val h = (cropped.height * 640 / cropped.width)
                    .coerceAtLeast(1)
                Bitmap.createScaledBitmap(cropped, 640, h, true)
            } else {
                cropped
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
            ScreenVision.putFrame(
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            )
            if (scaled !== cropped) scaled.recycle()
            if (cropped !== bitmap) cropped.recycle()
            bitmap.recycle()
        } catch (ignored: Throwable) {
            // Ek frame bigde toh agla aa jayega — service
            // kabhi nahi giregi.
        } finally {
            try { image.close() } catch (ignored: Throwable) {}
        }
    }

    /** Sansadhan saaf (band karne par bhi, dobara shuruaat par bhi). */
    private fun releaseResources() {
        ScreenVision.stopped()
        synchronized(this) {
            try { pendingImage?.close() } catch (ignored: Throwable) {}
            pendingImage = null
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

    private fun stopVision() {
        if (stopping) return
        stopping = true
        generation++
        releaseResources()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (ignored: Throwable) {}
        try { stopSelf() } catch (ignored: Throwable) {}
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
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, JennaActivity::class.java),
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

        /** Consent milne ke baad JennaActivity yahi bulati hai. */
        fun start(context: Context, resultCode: Int, data: Intent) {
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
