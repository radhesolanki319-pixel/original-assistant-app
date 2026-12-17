package com.radhe.assistant.gateway

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Pairing rok ka Android hissa — tark [PairingGuardLogic]
 * me hai (per-sender saza, unchi global seema, §299 wala
 * monotonic+boot+anchor jaal). Yeh hissa sirf ghadi, boot
 * ginati, sthir-samay code tulna aur pakki (commit)
 * storage sambhalta hai.
 *
 * Purani global rok (SettingsStore.tryPair) ab galat
 * koshishon par bulayi hi nahi jati: galat code yahi ruk
 * jata hai, isliye ajnabi ki galtiyaan malik ka darwaza
 * band nahi kar sakti. Sahi code par bulane wala purani
 * rok ko best-effort saaf karne ke liye tryPair bula sakta
 * hai, par uska natija pairing nahi rokega — warna purani
 * global rok (update se pehle lagi hui) sahi code par bhi
 * malik ko roke rakhti, wahi griefing wapas aa jata.
 * Code ki tulna yaha usi tijori wale code se hoti hai jo
 * Settings me dikhta hai; koi naya rahasya nahi banta aur
 * code kahin likha/log nahi hota.
 *
 * Storage apni alag prefs file me hai — stored provider/
 * model/key chunav aur pairing code ko yeh kabhi nahi
 * chhuta. Kharab record (galat type, toota JSON, hadd se
 * bada) usi channel ki rok-ginati saaf karke taaza shuru
 * hota hai: zehreela data darwaza hamesha band nahi
 * karega. Likhai commit() se hai taaki process mare/
 * reboot ho toh ginati peeche na jaye; likhai fail ho toh
 * process-bhar ki yaad rok lagaye rakhti hai.
 */
object PairingGuard {

    private val lock = Any()

    // Process-bhar ki haalat: pehli baar prefs se, phir yahi
    // asal hai (likhai fail ho toh bhi rok isi se chalti hai).
    private val states =
        mutableMapOf<String, PairingGuardLogic.ChannelState>()

    // Aakhri dekha pairing code (sirf yaad me, kahin likha
    // nahi): code badla matlab malik ne Settings se pairing
    // todi ya pairing ho chuki — purani rok-ginati us naye
    // code par nahi chadhegi, yahi malik ka hamesha wala
    // rasta hai. Process restart ke baad yeh pehchan nahi
    // hoti, par rok adhiktam 15 minute ki hai.
    private val lastCodes = mutableMapOf<String, String>()

    /**
     * Ek "/pair CODE" koshish. true = code sahi aur koi rok
     * nahi; bulane wala tab malik bandhe aur code badle.
     * Har raasta Throwable jaal me — galti par darwaza band
     * (false), app kabhi nahi girta, kuch reset nahi hota.
     */
    fun tryPair(
        context: Context,
        channel: String,
        senderId: String,
        given: String,
        expectedCode: String
    ): Boolean = synchronized(lock) {
        try {
            // Code hi na mile (tijori galti) toh sender ko
            // saza nahi — pairing waise bhi nahi hogi.
            if (expectedCode.isBlank() || senderId.isBlank()) {
                return@synchronized false
            }
            val nowWall = System.currentTimeMillis()
            val nowElapsed = SystemClock.elapsedRealtime()
            val boot = bootCount(context)
            var state = states[channel]
                ?: load(context, channel, nowWall, nowElapsed)
            val lastCode = lastCodes[channel]
            if (lastCode != null && lastCode != expectedCode) {
                state = PairingGuardLogic.cleared()
            }
            lastCodes[channel] = expectedCode
            // Sthir-samay tulna (SettingsStore wala hi tareeka);
            // diya code seema-band hai, sahi code 6 ank ka hai.
            val correct = MessageDigest.isEqual(
                given.trim().take(128).toByteArray(Charsets.UTF_8),
                expectedCode.toByteArray(Charsets.UTF_8)
            )
            val outcome = PairingGuardLogic.attempt(
                state, senderId, correct, nowWall, nowElapsed, boot
            )
            states[channel] = outcome.state
            save(context, channel, outcome.state)
            outcome.accepted
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Boot ginati; na mile toh -1 (purane/ajeeb device). */
    private fun bootCount(context: Context): Long = try {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            Settings.Global.BOOT_COUNT, -1
        ).toLong()
    } catch (ignored: Throwable) {
        -1L
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE
        )

    /**
     * Stored haalat padho. Kharab record par sirf is channel
     * ki rok-ginati saaf karke taaza haalat — darwaza
     * hamesha band nahi hoga, aur dusri koi setting/code
     * achhuta rahega.
     */
    private fun load(
        context: Context,
        channel: String,
        nowWall: Long,
        nowElapsed: Long
    ): PairingGuardLogic.ChannelState {
        val raw = try {
            prefs(context).getString(channel, null)
        } catch (ignored: Throwable) {
            null
        } ?: return PairingGuardLogic.cleared()
        if (raw.length > MAX_STORED_CHARS) {
            clearStored(context, channel)
            return PairingGuardLogic.cleared()
        }
        return try {
            val root = JSONObject(raw)
            val senders = mutableMapOf<String, PairingGuardLogic.Bucket>()
            val senderJson = root.optJSONObject("s")
            if (senderJson != null) {
                val keys = senderJson.keys()
                // Seema se zyada entry padhi hi nahi jayengi;
                // sanitize phir bhi band sender pehle rakhta hai.
                var read = 0
                while (keys.hasNext() &&
                    read < PairingGuardLogic.MAX_SENDERS * 4
                ) {
                    val id = keys.next()
                    read++
                    val bucket = senderJson.optJSONObject(id)
                        ?: continue
                    senders[id] = bucketFrom(bucket)
                }
            }
            PairingGuardLogic.sanitize(
                PairingGuardLogic.ChannelState(
                    global = root.optJSONObject("g")
                        ?.let { bucketFrom(it) }
                        ?: PairingGuardLogic.Bucket(),
                    senders = senders
                ),
                nowWall, nowElapsed
            )
        } catch (ignored: Throwable) {
            clearStored(context, channel)
            PairingGuardLogic.cleared()
        }
    }

    private fun bucketFrom(json: JSONObject) =
        PairingGuardLogic.Bucket(
            fails = json.optInt("f", 0),
            windowElapsed = json.optLong("wE", 0L),
            windowBoot = json.optLong("wB", -1L),
            windowWall = json.optLong("wW", 0L),
            lockElapsed = json.optLong("lE", 0L),
            lockBoot = json.optLong("lB", -1L),
            lockRemain = json.optLong("lR", 0L),
            lockWall = json.optLong("lW", 0L)
        )

    private fun bucketJson(bucket: PairingGuardLogic.Bucket) =
        JSONObject()
            .put("f", bucket.fails)
            .put("wE", bucket.windowElapsed)
            .put("wB", bucket.windowBoot)
            .put("wW", bucket.windowWall)
            .put("lE", bucket.lockElapsed)
            .put("lB", bucket.lockBoot)
            .put("lR", bucket.lockRemain)
            .put("lW", bucket.lockWall)

    private fun save(
        context: Context,
        channel: String,
        state: PairingGuardLogic.ChannelState
    ) {
        try {
            val senderJson = JSONObject()
            for ((id, bucket) in state.senders) {
                senderJson.put(id, bucketJson(bucket))
            }
            val raw = JSONObject()
                .put("g", bucketJson(state.global))
                .put("s", senderJson)
                .toString()
            // commit: apply kho jaye (process mara/reboot)
            // toh ginati peeche jaakar andaze dobara mil
            // jate the (§299 wala hi niyam).
            prefs(context).edit().putString(channel, raw).commit()
        } catch (ignored: Throwable) {
            // Likhai fail: process-bhar ki yaad rok rakhegi.
        }
    }

    private fun clearStored(context: Context, channel: String) {
        try {
            prefs(context).edit().remove(channel).commit()
        } catch (ignored: Throwable) {
        }
    }

    private const val PREFS_NAME = "pairing_guard"
    // 64 sender x chhota bucket isse kahin chhota rehta hai.
    private const val MAX_STORED_CHARS = 64_000
}
