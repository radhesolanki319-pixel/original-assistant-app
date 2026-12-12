package com.radhe.assistant.core

import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Seema-band padhai — bahar se aaya jawab kitna bhi bada ho,
 * phone ki memory nahi phulegi.
 *
 * Sabak: `.string()` / `readBytes()` poora jawab memory me
 * lete hain; `.take(500)` uske BAAD lagta hai, isliye bada
 * error page bhi pehle poora utarta tha. Yaha seema padhte
 * samay hi lagti hai — seema se aage ka hissa padha hi
 * nahi jata, connection band ho jata hai.
 */
object BoundedRead {

    /** Stream se adhiktam [maxBytes] padh kar UTF-8 text. */
    fun text(input: InputStream, maxBytes: Int): String {
        val limit = maxBytes.coerceAtLeast(0)
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val want = minOf(buffer.size, limit - out.size())
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            if (read == 0) continue
            out.write(buffer, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /** OkHttp jawab ka seema-band text; body na ho toh khaali. */
    fun text(body: ResponseBody?, maxBytes: Int): String {
        if (body == null) return ""
        return body.byteStream().use { text(it, maxBytes) }
    }

    /** Local file ka seema-band text; badi file kata hua milega,
     *  parse fail par caller ka purana jaal khaali natija dega. */
    fun fileText(file: File, maxBytes: Int): String =
        file.inputStream().use { text(it, maxBytes) }

    /** Jawab sirf band karne ke liye seema-band khaali padhai. */
    fun drain(input: InputStream, maxBytes: Int) {
        val limit = maxBytes.coerceAtLeast(0)
        val buffer = ByteArray(8192)
        var done = 0
        while (done < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - done))
            if (read < 0) break
            if (read == 0) continue
            done += read
        }
    }
}
