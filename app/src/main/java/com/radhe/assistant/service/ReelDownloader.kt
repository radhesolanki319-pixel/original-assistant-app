package com.radhe.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import org.json.JSONObject

/**
 * §503 Reel download Kiwi app ke andar (2026-12-22 user order):
 * Instagram/YouTube link copy ya share ho toh full quality
 * download. Asal download Kiwi ke reel-downloader server se
 * hota hai (yt-dlp, sabse badi resolution/fps/bitrate), file
 * phone ke Download/Kiwi folder me save hoti hai. Sirf public
 * video chalega. Design achhuta — yeh peeche ka kaam hai,
 * sirf khabar (notification) aur ek chhota dabba dikhta hai.
 */
object ReelDownloader {

    private const val SERVER =
        "https://kiwi-reel-downloader.onrender.com/download"
    private const val CHANNEL = "kiwi_download"
    private const val NOTIF_ID = 50301
    private val URL_RE = Regex("""https?://[^\s<>"']+""")
    private val HOSTS = listOf(
        "youtube.com", "youtu.be", "instagram.com"
    )

    @Volatile private var busy = false

    /** Text me se Instagram/YouTube link nikaalo, na mile toh null. */
    fun extractLink(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (m in URL_RE.findAll(text)) {
            val raw = m.value.trimEnd('.', ',', ')', ']', '}')
            val host = try {
                Uri.parse(raw).host?.lowercase()
            } catch (ignored: Throwable) {
                null
            } ?: continue
            if (HOSTS.any { host == it || host.endsWith(".$it") }) {
                return raw
            }
        }
        return null
    }

    fun isBusy(): Boolean = busy

    /**
     * Full quality download shuru karo (peeche thread par).
     * Natija khabar me aayega; [onDone] main thread par nahi,
     * apne thread par chalega — UI wala kaam waha mat karo.
     */
    fun download(
        context: Context,
        link: String,
        onDone: (Boolean, String) -> Unit
    ) {
        if (busy) {
            onDone(false, "Ek download pehle se chal raha hai, thodi der ruko")
            return
        }
        busy = true
        val app = context.applicationContext
        Thread {
            var ok = false
            var msg = "Download nahi hua 😕"
            try {
                notify(app, "Reel download ho raha hai ⏳",
                    "Full quality me la rahi hu, thodi der ruko", null, true)
                val saved = fetchAndSave(app, link)
                ok = true
                msg = "Ho gaya ✅ $saved Download/Kiwi me hai"
                notify(app, "Reel download ho gaya ✅",
                    "$saved — dabaa kar dekho", lastUri, false)
            } catch (e: Throwable) {
                msg = (e.message ?: "Download nahi hua 😕").take(220)
                notify(app, "Reel download nahi hua 😕", msg, null, false)
            } finally {
                busy = false
                try { onDone(ok, msg) } catch (ignored: Throwable) {}
            }
        }.apply { isDaemon = true; name = "kiwi-reel-dl" }.start()
    }

    @Volatile private var lastUri: Uri? = null

    private fun fetchAndSave(context: Context, link: String): String {
        val conn = URL(SERVER).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 60_000
        // Render free server soya ho toh jaagne me der lagti
        // hai, badi full-quality file me bhi — lamba intezaar.
        conn.readTimeout = 600_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject()
            .put("url", link)
            .put("quality", "best")
            .toString()
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code != 200) {
            val err = try {
                conn.errorStream?.bufferedReader()?.readText()
            } catch (ignored: Throwable) {
                null
            }
            throw IllegalStateException(
                err?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Server ne mana kar diya ($code), fir try karo"
            )
        }
        var name = "kiwi-reel.mp4"
        val cd = conn.getHeaderField("Content-Disposition") ?: ""
        val m = Regex("""filename\*=UTF-8''([^;]+)""").find(cd)
            ?: Regex("""filename="?([^";]+)"?""").find(cd)
        if (m != null) {
            name = try {
                URLDecoder.decode(m.groupValues[1], "UTF-8")
            } catch (ignored: Throwable) {
                m.groupValues[1]
            }.replace(Regex("""[\\/:*?"<>|]"""), " ").trim()
                .ifEmpty { name }
        }
        if (!name.lowercase().endsWith(".mp4")) name += ".mp4"

        val input = conn.inputStream
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Kiwi"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("File ban nahi payi")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    copy(input, out)
                } ?: throw IllegalStateException("File khul nahi payi")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Throwable) {
                try { resolver.delete(uri, null, null) }
                catch (ignored: Throwable) {}
                throw e
            }
            lastUri = uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                ), "Kiwi"
            )
            dir.mkdirs()
            val file = File(dir, name)
            FileOutputStream(file).use { out -> copy(input, out) }
            lastUri = Uri.fromFile(file)
        }
        return name
    }

    private fun copy(
        input: java.io.InputStream, out: OutputStream
    ) {
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }

    private fun notify(
        context: Context, title: String, text: String,
        openUri: Uri?, ongoing: Boolean
    ) {
        try {
            val manager = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL, "Kiwi download",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(context, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            builder.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
            if (ongoing) builder.setProgress(0, 0, true)
            if (openUri != null) {
                val view = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(openUri, "video/mp4")
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }
                val pi = PendingIntent.getActivity(
                    context, NOTIF_ID, view,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentIntent(pi)
            }
            manager.notify(NOTIF_ID, builder.build())
        } catch (ignored: Throwable) {
        }
    }
}
