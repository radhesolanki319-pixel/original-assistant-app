package com.radhe.assistant.core

import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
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

    /** Ek SSE line ki seema — isse badi line stream kaat deti hai. */
    const val MAX_STREAM_LINE_BYTES = 1_000_000

    /** Poore model stream ki seema (akshar) — rukta-na jawab
     *  memory/DB nahi phulayega; kata jawab imaandari se dikhega. */
    const val MAX_STREAM_TOTAL_CHARS = 8_000_000L

    /** Ek turn me adhiktam tool maangein. */
    const val MAX_TOOL_CALLS = 32

    /** Bahar ke darwaze (Telegram/Discord/Slack/WhatsApp) se
     *  aaya ek message adhiktam itna — bada text agent turn
     *  aur DB dono phula sakta tha. */
    const val MAX_GATEWAY_IN_CHARS = 32_000

    /** Bahar bheja jawab adhiktam itna — warna 8M-akshar jawab
     *  hazaaron API call ban jata (rate-limit + thread phasa). */
    const val MAX_GATEWAY_OUT_CHARS = 20_000

    /** Gateway jawab seema-band, kata ho toh imaandar note ke saath. */
    fun gatewayText(text: String): String {
        if (text.length <= MAX_GATEWAY_OUT_CHARS) return text
        var cut = MAX_GATEWAY_OUT_CHARS
        // Emoji jaisi jodi beech me na toote — aadha
        // akshar bahar ke darwaze par kharab dikhta hai.
        if (text[cut - 1].isHighSurrogate()) cut -= 1
        return text.take(cut) +
            "\n... [Jawab bahut lamba tha, yaha kata gaya — " +
            "poora jawab app ki chat me hai.]"
    }

    /**
     * Tukda kahan khatm ho: seema par kata hua tukda emoji
     * jaisi surrogate jodi beech me na tode — aadha akshar
     * JSON/UTF-8 me "?" ban jata tha aur jawab kharab
     * dikhta tha (gatewayText ka jaal sirf 20k kata par tha,
     * 1900/3500/4000 wale tukdo par nahi).
     */
    fun chunkEnd(text: String, start: Int, maxChars: Int): Int {
        // Seema 0/negative ho toh tukda khaali — pehle
        // 1 akshar phir bhi nikal jata tha (seema
        // lapetna), aur start+maxChars lapet (overflow)
        // bhi sakta tha. Start bhi bandha hua.
        val safeStart = start.coerceIn(0, text.length)
        if (maxChars <= 0) return safeStart
        var end = safeStart +
            minOf(maxChars, text.length - safeStart)
        if (end < text.length && end > safeStart &&
            text[end - 1].isHighSurrogate()
        ) {
            end -= 1
        }
        return if (end > safeStart) {
            end
        } else {
            minOf(safeStart + 1, text.length)
        }
    }

    /** Seema par kata text emoji jodi beech me na tode. */
    fun takeSafe(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        return text.substring(0, chunkEnd(text, 0, maxChars))
    }

    /** Aakhri hissa lete samay aadha akshar shuru me na aaye. */
    fun takeLastSafe(text: String, maxChars: Int): String {
        // Negative seema par substring phenkta tha.
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        if (start < text.length && text[start].isLowSurrogate()) {
            start += 1
        }
        return text.substring(start)
    }

    /**
     * Stream se ek line seema-band. EOF par null. Line seema
     * se badi ho toh IOException — caller kata stream sambhalta
     * hai (jo text aa chuka woh bachta hai, app nahi girti).
     * Buffered stream do, warna byte-byte padhai dheemi hogi.
     */
    fun line(input: InputStream, maxBytes: Int): String? {
        val limit = maxBytes.coerceIn(1, Int.MAX_VALUE - 1)
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        // Kachche byte bhi gino: pehle '\r' seema me
        // gin ta hi nahi tha — server sirf '\r' bheje
        // toh line kabhi seema par rukti hi nahi thi,
        // thread phansa rehta tha. Ek trailing '\r'
        // (CRLF) ki chhoot hai, usse zyada mana.
        var raw = 0
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0) null
                else String(out.toByteArray(), StandardCharsets.UTF_8)
            }
            if (b == '\n'.code) break
            raw++
            if (raw > limit + 1) {
                throw java.io.IOException("Stream line seema se badi hai")
            }
            if (b != '\r'.code) {
                if (out.size() >= limit) {
                    throw java.io.IOException("Stream line seema se badi hai")
                }
                out.write(b)
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /** Stream se adhiktam [maxBytes] padh kar UTF-8 text. */
    fun text(input: InputStream, maxBytes: Int): String {
        val limit = maxBytes.coerceAtLeast(0)
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val want = minOf(buffer.size, limit - out.size())
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            // Contract todne wala stream 0 deta rahe toh
            // chakkar hamesha phansa rehta tha.
            if (read == 0) break
            out.write(buffer, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /** OkHttp jawab ka seema-band text; body na ho toh khaali. */
    fun text(body: ResponseBody?, maxBytes: Int): String {
        if (body == null) return ""
        return body.byteStream().use { text(it, maxBytes) }
    }

    /**
     * §450: seema-band text kata-nishan ke saath —
     * dusra hissa sach ho toh seema ke peeche aur
     * byte bache the, jawab kata hai. Sirf lambai
     * seema ke barabar hona kata hona nahi hai
     * (jawab thik seema par bhi khatam ho sakta
     * hai), isliye seema bharne par ek byte aur
     * parakh kar pakka karte hain. Baaki caller
     * purane text() par hi rehte hain.
     */
    fun textWithTruncation(
        input: InputStream,
        maxBytes: Int
    ): Pair<String, Boolean> {
        val limit = maxBytes.coerceAtLeast(0)
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val want = minOf(buffer.size, limit - out.size())
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            // Contract todne wala stream 0 deta rahe toh
            // chakkar hamesha phansa rehta tha.
            if (read == 0) break
            out.write(buffer, 0, read)
        }
        // Seema bhari ho toh peeche kuch bacha hai
        // ya nahi, ek byte parakh kar pakka karo.
        // Seema na bhari ho toh stream khatam ho
        // chuka hai, kata kuch nahi.
        val truncated = out.size() >= limit &&
            input.read() >= 0
        return String(
            out.toByteArray(), StandardCharsets.UTF_8
        ) to truncated
    }

    /** OkHttp jawab ka seema-band text kata-nishan
     *  ke saath; body na ho toh khaali, kata nahi. */
    fun textWithTruncation(
        body: ResponseBody?,
        maxBytes: Int
    ): Pair<String, Boolean> {
        if (body == null) return "" to false
        return body.byteStream().use {
            textWithTruncation(it, maxBytes)
        }
    }

    /** Stream se adhiktam [maxBytes] kachche byte. */
    fun bytes(input: InputStream, maxBytes: Int): ByteArray {
        val limit = maxBytes.coerceAtLeast(0)
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val want = minOf(buffer.size, limit - out.size())
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            // Contract todne wala stream 0 deta rahe toh
            // chakkar hamesha phansa rehta tha.
            if (read == 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** Local file ke adhiktam [maxBytes] kachche byte. */
    fun fileBytes(file: File, maxBytes: Int): ByteArray =
        file.inputStream().use { bytes(it, maxBytes) }

    /**
     * File ka aakhri hissa (taaza baat) seema-band — yaad
     * jaisi file me shuru ka hissa padhna taaza baat kho
     * deta. Beech se kata pehla tukda line ke saath chhod
     * diya jata hai taaki aadha akshar/shabd na ghuse.
     */
    fun fileTailText(file: File, maxBytes: Int): String {
        val limit = maxBytes.coerceAtLeast(0)
        if (limit == 0) return ""
        val length = file.length()
        if (length <= limit) return fileText(file, limit)
        val raw = RandomAccessFile(file, "r").use { raf ->
            raf.seek(length - limit)
            val buffer = ByteArray(limit)
            var done = 0
            while (done < limit) {
                val read = raf.read(buffer, done, limit - done)
                if (read < 0) break
                done += read
            }
            if (done == limit) buffer else buffer.copyOf(done)
        }
        val text = String(raw, StandardCharsets.UTF_8)
        val firstBreak = text.indexOf('\n')
        // §434: newline hi na ho toh poora tail ek
        // kati hui line hai — aadha shabd/yaad
        // prompt me poori baat bankar na jaye.
        return if (firstBreak >= 0) {
            text.substring(firstBreak + 1)
        } else {
            ""
        }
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
            // Contract todne wala stream 0 deta rahe toh
            // chakkar hamesha phansa rehta tha.
            if (read == 0) break
            done += read
        }
    }
}
