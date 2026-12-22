package com.radhe.assistant.gateway

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.SystemClock
import android.os.Environment
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.StoreGuard
import com.radhe.assistant.service.MusicListenerService
import com.radhe.assistant.service.ScreenVision
import com.radhe.assistant.tools.MusicControlTool
import com.radhe.assistant.voice.CallRing
import com.radhe.assistant.voice.WakeWordEngine
import com.radhe.assistant.tools.OpenAppTool
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Muse ke andar aane ka darwaza (user order 2026-12-17:
 * "andar aana ka rasta banao").
 *
 * Tailscale raasta deta hai, par phone par sunne wala koi
 * chahiye — yahi woh hai. Alag port (8644), alag chaabi,
 * maujooda local gateway (127.0.0.1:8643) achhuta.
 *
 * Suraksha ki paratein:
 * 1) Pehle se BAND — user Settings > Muse Connection se
 *    khud chalu kare tabhi sunta hai.
 * 2) Sirf private/Tailscale pate se aane wali maang —
 *    bahar ke internet ka pata seedha mana.
 * 3) Har maang par chaabi (Bearer token) lazmi, bina
 *    chaabi kuch nahi, /health bhi nahi. Tulna
 *    constant-time, galat chaabi par thodi der ki rok.
 * 4) Chaabi tijori (KeyVault) me, chat/log me kabhi nahi.
 *
 * Darwaze (sab par chaabi):
 * - GET  /muse/status        zinda, version, battery, gaana
 * - POST /muse/music         {action} music_control se
 * - POST /muse/open-app      {name, package?} app kholo
 * - GET  /muse/notifications anumati ho toh taaza suchna
 * - GET  /muse/files?path=   phone storage suchi
 *   (path storage root se; root=download/documents bhi)
 * - GET  /muse/file?path=    file padho (text, ya
 *   format=base64&offset=&max= tukdo me download)
 * - POST /muse/file          {action: write|mkdir|
 *   delete|rename|install|update|update_status, ...}
 *   write text/base64 (append tukdo me upload),
 *   install system installer kholta hai (user tap),
 *   update naya release APK peeche download karta hai
 * - POST /muse/message       {text} Kiwi ko bolo, jawab lo
 * - POST /muse/provider-key  {url, model, key}
 *   FreeLLMAPI key tijori me (§504); sirf wahi host,
 *   pehle se key ho toh overwrite nahi, key jawab/
 *   log me kabhi nahi.
 * - POST /muse/call          {action:ring, reason?}
 *   Kiwi khud call kare: ghanti + incoming screen,
 *   uthane par awaaz me baat (§501). Wajah tala/
 *   notification par nahi dikhti.
 * - POST /muse/screen        {action} screen padho/chalao
 *   (read|tap_text|tap_xy|type|scroll|global; Accessibility
 *   seva user ne chalu ki ho tabhi, rahasya dabbe band)
 */
object MuseDoorServer {

    const val PORT = 8644

    /**
     * Dispatch ka natija. [notStarted] sach matlab
     * kaam shuru hi nahi hua (chaabi/epoch/busy/
     * deadline/seva-band mana) — relay aisi maang ko
     * idempotency cache/dedup me nahi rakhega,
     * wahi chaabi se asal retry chal sakegi. Kaam
     * shuru hone ke baad ka natija (outcome_unknown
     * samet) hamesha cache wala hai.
     */
    data class DispatchResult(
        val code: Int,
        val json: String,
        val notStarted: Boolean = false
    )

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    private var claimed = false

    @Volatile
    private var generation = 0L

    // Darwaza band / chaabi badlav par badhta hai.
    // Chalta lamba kaam (message turn) isse dekh kar
    // turant rukta hai — pehle band karne ke baad bhi
    // purani chaabi wala kaam pura ho jata tha.
    @Volatile
    private var doorEpoch = 0L

    /** Relay/socket maang ack/body se pehle yahi
     *  epoch pakdegi; beech me band/chaabi-badlav
     *  ho toh dispatch use mana karega. Socket
     *  bind fail ho tab bhi relay chale, isliye
     *  running jhanda nahi, epoch hi jaanch hai. */
    fun currentEpoch(): Long = doorEpoch

    /** Chalte darwaza-kaam turant roko (band/chaabi badlav). */
    fun revokeInFlight() {
        doorEpoch++
        // Pura hue cached natije saaf: band/chaabi
        // badlav ke baad purana jawab naye darwaze
        // par replay nahi hoga. Chal rahe (code
        // null) nishan bache rahenge, taaki wahi
        // kaam dohra na chale; disk wala pura-nishan
        // bhi dedup rok rakhega (409 unknown).
        synchronized(doorSeen) {
            doorSeen.entries.removeAll {
                it.value.code != null
            }
        }
    }

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    // Aakhri baar darwaza kyun nahi khula — dabbe me
    // imaandar haalat dikhane ko (chaabi kabhi nahi).
    @Volatile
    private var lastStartError: String = ""

    fun lastErrorWord(): String = lastStartError

    // Galat chaabi ki rok: ek pate se lagatar galti ho
    // toh kuch der jawab hi nahi (chaabi andaza rok).
    private val authFails = mutableMapOf<String, Pair<Int, Long>>()

    // §504 provider-key jaanch+save ek hi taale me:
    // do maang ek saath aayein toh dusri pehli ki
    // rakhi key ko overwrite na kare.
    private val providerKeyLock = Any()

    // Seedha darwaza idempotency (X-Idempotency-Key):
    // relay raaste par dedup MuseRelayClient ki
    // seen/persisted suchi karti hai, par seedhe
    // darwaze par wahi chaabi dobara bhejne se
    // side-effect kaam (music/screen/open-app/
    // message) do baar ho jata tha. Yahi wahi
    // jaal: yaad me cached natija, disk par sirf
    // shuru/pura nishan + fingerprint (jawab body
    // disk par kabhi nahi — restart ke baad dohra
    // aaye toh outcome_unknown, kaam dobara nahi).
    // Chaabi ka hash hi rakha jata hai, asal
    // chaabi nahi. Header na ho toh purana bartav.
    private class DoorSeenEntry(
        var code: Int?,
        var json: String?,
        var completedAtMs: Long,
        val fingerprint: String
    )

    private class DoorPersistedEntry(
        var done: Boolean,
        var atMs: Long,
        val fingerprint: String
    )

    private val doorSeen = LinkedHashMap<String, DoorSeenEntry>()
    private val doorPersisted =
        LinkedHashMap<String, DoorPersistedEntry>()
    private var doorPersistedLoaded = false
    private val doorPersistLock = Any()

    private fun sha256Hex(raw: String): String {
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
    }

    private fun doorFingerprint(
        method: String, path: String,
        query: String, body: String
    ): String = sha256Hex(
        method + "\n" + path + "\n" + query + "\n" + body
    )

    /** doorSeen taale ke andar bulao. */
    private fun pruneDoorSeenLocked() {
        val now = System.currentTimeMillis()
        val cutoff = now - 24L * 60 * 60 * 1000
        doorPersisted.entries.removeAll { it.value.atMs < cutoff }
        while (doorPersisted.size > 256) {
            val oldestDone = doorPersisted.entries
                .filter { it.value.done }
                .minByOrNull { it.value.atMs } ?: break
            doorPersisted.remove(oldestDone.key)
        }
        doorSeen.entries.removeAll {
            it.value.code != null &&
                it.value.completedAtMs < cutoff
        }
        while (doorSeen.size > 128) {
            val oldest = doorSeen.entries
                .filter { it.value.code != null }
                .minByOrNull { it.value.completedAtMs }
                ?: break
            doorSeen.remove(oldest.key)
        }
    }

    /** doorSeen taale ke andar bulao; ek hi baar padhta hai. */
    private fun loadDoorPersistedLocked(context: Context) {
        if (doorPersistedLoaded) return
        doorPersistedLoaded = true
        try {
            val file = File(context.filesDir, "door-seen.json")
            if (!file.isFile || file.length() > 262_144L) return
            val seenText =
                file.readText(StandardCharsets.UTF_8)
            if (jsonTooDeep(seenText)) return
            val root = JSONObject(seenText)
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                if (id.isBlank() || id.length > 200) continue
                val entry = root.optJSONObject(id) ?: continue
                doorPersisted[id] = DoorPersistedEntry(
                    done = entry.optBoolean("d", false),
                    atMs = entry.optLong("t", 0L),
                    fingerprint = entry.optString("f", "")
                )
            }
            pruneDoorSeenLocked()
        } catch (ignored: Throwable) {
            doorPersisted.clear()
        }
    }

    private fun persistDoorSeen(context: Context): Boolean =
        synchronized(doorPersistLock) {
            try {
                val text = synchronized(doorSeen) {
                    pruneDoorSeenLocked()
                    val root = JSONObject()
                    for ((id, entry) in doorPersisted) {
                        root.put(
                            id,
                            JSONObject()
                                .put("d", entry.done)
                                .put("t", entry.atMs)
                                .put("f", entry.fingerprint)
                        )
                    }
                    root.toString()
                }
                val dir = context.filesDir
                val tmp = File(dir, "door-seen.tmp")
                java.io.FileOutputStream(tmp).use { out ->
                    out.write(text.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                val target = File(dir, "door-seen.json")
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return@synchronized false
                }
                true
            } catch (ignored: Throwable) {
                false
            }
        }

    private fun doorUnknownResult(): DispatchResult =
        DispatchResult(
            409,
            JSONObject()
                .put("ok", false)
                .put("outcome_unknown", true)
                .put(
                    "error",
                    "Yahi idempotency chaabi wala kaam " +
                        "pehle ho chuka hai ya chal raha " +
                        "hai — haalat jaancho, blind " +
                        "retry mat karo."
                ).toString()
        )

    private fun doorMismatchResult(): DispatchResult =
        DispatchResult(
            409,
            JSONObject()
                .put("ok", false)
                .put("outcome_unknown", true)
                .put(
                    "error",
                    "Yahi idempotency chaabi pehle alag " +
                        "kaam par lag chuki hai — nayi " +
                        "chaabi se bhejo, blind retry " +
                        "mat karo."
                ).toString()
        )

    /**
     * Maujood entry ka natija, warna null.
     * doorSeen taale ke andar bulao (load ho chuka ho).
     */
    private fun doorSeenResultLocked(
        cacheKey: String, fingerprint: String
    ): DispatchResult? {
        val entry = doorSeen[cacheKey]
        if (entry != null) {
            if (entry.fingerprint.isNotBlank() &&
                entry.fingerprint != fingerprint
            ) {
                return doorMismatchResult()
            }
            val code = entry.code
            val json = entry.json
            return if (code != null && json != null) {
                DispatchResult(code, json)
            } else {
                // Kaam chal raha hai: dohra mat chalao.
                doorUnknownResult()
            }
        }
        val persisted = doorPersisted[cacheKey]
            ?: return null
        if (persisted.fingerprint.isNotBlank() &&
            persisted.fingerprint != fingerprint
        ) {
            return doorMismatchResult()
        }
        // Restart ke baad dohra: jawab body disk par
        // nahi bachi, outcome_unknown hi imaandar hai.
        val unknown = doorUnknownResult()
        doorSeen[cacheKey] = DoorSeenEntry(
            unknown.code, unknown.json,
            System.currentTimeMillis(),
            persisted.fingerprint.ifBlank { fingerprint }
        )
        return unknown
    }

    /** Cached/dohra natija ho toh woh, warna null. */
    private fun lookupDoorSeen(
        context: Context, cacheKey: String,
        fingerprint: String
    ): DispatchResult? = synchronized(doorSeen) {
        loadDoorPersistedLocked(context)
        pruneDoorSeenLocked()
        doorSeenResultLocked(cacheKey, fingerprint)
    }

    /**
     * Kaam shuru karne se pehle nishan pakka karo.
     * Null = nishan lag gaya, kaam chal sakta hai.
     * Warna woh natija jo caller ko jayega (dohra/
     * mismatch, ya nishan na lagne par imaandar
     * notStarted mana — bina dohra-rok ke
     * side-effect nahi chalega).
     */
    private fun reserveDoorSeen(
        context: Context, cacheKey: String,
        fingerprint: String
    ): DispatchResult? {
        synchronized(doorSeen) {
            loadDoorPersistedLocked(context)
            pruneDoorSeenLocked()
            doorSeenResultLocked(cacheKey, fingerprint)
                ?.let { return it }
            doorSeen[cacheKey] =
                DoorSeenEntry(null, null, 0L, fingerprint)
            doorPersisted[cacheKey] = DoorPersistedEntry(
                done = false,
                atMs = System.currentTimeMillis(),
                fingerprint = fingerprint
            )
        }
        if (!persistDoorSeen(context)) {
            synchronized(doorSeen) {
                doorSeen.remove(cacheKey)
                doorPersisted.remove(cacheKey)
            }
            persistDoorSeen(context)
            return DispatchResult(
                503,
                errorJson(
                    "Dohra-rok nishan nahi laga, kaam " +
                        "shuru nahi kiya. Phir bhejo."
                ),
                notStarted = true
            )
        }
        return null
    }

    private fun completeDoorSeen(
        context: Context, cacheKey: String,
        fingerprint: String, result: DispatchResult
    ) {
        synchronized(doorSeen) {
            if (result.notStarted) {
                // Kaam shuru hi nahi hua: nishan hatao,
                // wahi chaabi se asal retry chalegi.
                doorSeen.remove(cacheKey)
                doorPersisted.remove(cacheKey)
            } else {
                doorSeen[cacheKey] = DoorSeenEntry(
                    result.code, result.json,
                    System.currentTimeMillis(), fingerprint
                )
                doorPersisted[cacheKey]?.let {
                    it.done = true
                    it.atMs = System.currentTimeMillis()
                }
            }
            pruneDoorSeenLocked()
        }
        persistDoorSeen(context)
    }

    fun statusWord(): String = synchronized(this) {
        when {
            running -> "chal raha hai"
            claimed -> "shuru ho raha hai"
            else -> "band hai"
        }
    }

    /** Settings ke hisaab se chalu/band rakho (idempotent). */
    fun refresh(context: Context) {
        // §385: padhai + faisla ek hi taale me —
        // pehle watchdog purana enabled=true padh
        // kar atka rehta tha aur user ke band
        // karne ke BAAD start() bula deta tha,
        // darwaza Settings Off par bhi khul jata
        // tha. start/stop ka daawa bhi yahi taala
        // leta hai (reentrant), isliye kram pakka.
        synchronized(this) {
            val enabled = try {
                AssistantApp.from(context).settings.museDoorEnabled
            } catch (ignored: Throwable) {
                false
            }
            if (enabled) start(context) else stop()
        }
    }

    fun start(context: Context) {
        val gen: Long
        synchronized(this) {
            if (running || claimed) return
            claimed = true
            gen = ++generation
        }
        val appContext = context.applicationContext
        try {
            val thread = Thread {
                var own: ServerSocket? = null
                try {
                    // Sab interface par bandho (wildcard)
                    // taaki Tailscale VPN (100.x), ghar ka
                    // Wi-Fi aur loopback teeno milein; asal
                    // rok neeche hai — private pata +
                    // chaabi, dono lazmi. reuseAddress taaki
                    // band karke turant chalu karne par purana
                    // bandha pata rukawat na bane.
                    val socket = ServerSocket()
                    socket.reuseAddress = true
                    socket.bind(
                        java.net.InetSocketAddress(PORT), 16
                    )
                    own = socket
                    synchronized(this@MuseDoorServer) {
                        if (gen != generation) {
                            try { socket.close() } catch (ignored: Throwable) {}
                            return@Thread
                        }
                        serverSocket = socket
                        running = true
                        lastStartError = ""
                    }
                    var acceptFails = 0
                    while (!socket.isClosed) {
                        val client = try {
                            socket.accept().also { acceptFails = 0 }
                        } catch (ignored: Throwable) {
                            if (socket.isClosed || ++acceptFails > 20) break
                            try { Thread.sleep(250L) } catch (ignored2: Throwable) {}
                            continue
                        }
                        if (gen != generation) {
                            try { client.close() } catch (ignored: Throwable) {}
                            break
                        }
                        if (!slots.tryAcquire()) {
                            try { client.close() } catch (ignored: Throwable) {}
                            continue
                        }
                        try {
                            Thread {
                                try {
                                    handle(appContext, client, gen)
                                } finally {
                                    slots.release()
                                }
                            }.apply { isDaemon = true; start() }
                        } catch (ignored: Throwable) {
                            slots.release()
                            try { client.close() } catch (ignored2: Throwable) {}
                        }
                    }
                } catch (error: Throwable) {
                    if (gen == generation) {
                        // Watchdog baar-baar koshish karega;
                        // crash record sirf pehli fail par,
                        // warna asal crash report dab jayegi.
                        val pehliFail = lastStartError.isBlank()
                        lastStartError =
                            error.javaClass.simpleName +
                                (error.message?.let { ": $it" } ?: "")
                        if (pehliFail) {
                            CrashRecorder.record(
                                appContext, "MuseDoor.start", error
                            )
                        }
                    }
                } finally {
                    synchronized(this@MuseDoorServer) {
                        if (gen == generation) {
                            running = false
                            claimed = false
                            serverSocket = null
                        }
                        if (serverThread === Thread.currentThread()) {
                            serverThread = null
                        }
                    }
                    try { own?.close() } catch (ignored: Throwable) {}
                }
            }
            thread.isDaemon = true
            thread.name = "muse-door"
            // §385: thread saunpna + start ek hi
            // taale me — beech me stop() aaye toh
            // thread shuru hi nahi hoga (pehle woh
            // bind ki daud me ghus kar naye start
            // ka bind gira deta tha, darwaza agli
            // rakhwala-cycle tak mara rehta tha).
            synchronized(this) {
                if (gen == generation) {
                    serverThread = thread
                    thread.start()
                }
            }
        } catch (ignored: Throwable) {
            synchronized(this) {
                if (gen == generation) claimed = false
            }
        }
    }

    fun stop() {
        revokeInFlight()
        val socket: ServerSocket?
        val thread: Thread?
        synchronized(this) {
            generation++
            running = false
            claimed = false
            socket = serverSocket
            serverSocket = null
            thread = serverThread
            serverThread = null
        }
        try { socket?.close() } catch (ignored: Throwable) {}
        try {
            if (thread != null && thread !== Thread.currentThread()) {
                thread.join(500L)
            }
        } catch (ignored: Throwable) {}
    }

    /**
     * Phone ke private/Tailscale pate naam ke saath
     * (Settings me dikhane ko), Tailscale sabse pehle.
     *
     * Asal wajah jo v182 me mili: sirf
     * NetworkInterface ginne se Android par VPN (tun)
     * wala Tailscale pata aksar dikhta hi nahi, aur
     * mobile-data wala 172.17 pata akele reh jata tha —
     * user ko wahi dikha, Muse us pate tak pahunch hi
     * nahi sakti. Isliye asal raasta
     * ConnectivityManager hai: har network ke
     * LinkProperties se pata, aur TRANSPORT_VPN se
     * pehchan ki yeh Tailscale hai. NetworkInterface
     * sirf peeche ka sahara hai.
     */
    fun labeledAddresses(
        context: Context
    ): List<Pair<String, String>> {
        // pata -> (darja, naam); chhota darja pehle.
        val found = linkedMapOf<String, Pair<Int, String>>()
        fun offer(ip: String, rank: Int, label: String) {
            val old = found[ip]
            if (old == null || rank < old.first) {
                found[ip] = rank to label
            }
        }
        try {
            val cm = context.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as? ConnectivityManager
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network)
                    val props = cm.getLinkProperties(network)
                        ?: continue
                    val vpn = caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN
                    ) == true
                    val wifi = caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI
                    ) == true
                    val cell = caps?.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR
                    ) == true
                    for (link in props.linkAddresses) {
                        val addr = link.address
                        if (addr !is Inet4Address) continue
                        if (!isPrivate(addr)) continue
                        val ip = addr.hostAddress ?: continue
                        when {
                            vpn && isTailscale(addr) ->
                                offer(ip, 0, "Tailscale")
                            vpn -> offer(ip, 1, "VPN")
                            wifi -> offer(ip, 2, "Wi-Fi")
                            cell -> offer(ip, 4, "Mobile data")
                            else -> offer(ip, 3, "Ghar ka network")
                        }
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address) continue
                    if (!isPrivate(addr)) continue
                    val ip = addr.hostAddress ?: continue
                    if (isTailscale(addr)) {
                        offer(ip, 0, "Tailscale")
                    } else {
                        offer(ip, 5, "Phone ka pata")
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
        return found.entries
            .sortedWith(
                compareBy({ it.value.first }, { it.key })
            )
            .map { it.value.second to it.key }
    }

    /** Tailscale CGNAT pata: 100.64.0.0/10. */
    private fun isTailscale(addr: InetAddress): Boolean {
        val bytes = addr.address
        if (bytes.size != 4) return false
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        return a == 100 && b in 64..127
    }

    /** Sirf ghar/Tailscale ke pate — bahar ka internet mana. */
    private fun isPrivate(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress) return true
        if (isTailscale(addr)) return true
        val bytes = addr.address
        if (bytes.size == 16) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            // IPv6 ULA fd00::/8 (Tailscale fd7a:... bhi
            // yahi hai) — Java ka isSiteLocalAddress ise
            // nahi pakadta, woh sirf purana fec0::/10 hai.
            if (a == 0xFD || a == 0xFC) return true
            // Link-local fe80::/10.
            if (a == 0xFE && (b and 0xC0) == 0x80) return true
        }
        return false
    }

    private fun handle(context: Context, client: Socket, gen: Long) {
        // Pre-auth per-IP seema 2 (kul slot 16 hi hain):
        // ek pata slow-header/bina-chaabi connection
        // bhar kar asal Muse ko bahar nahi rakhega.
        // Chaabi sahi hote hi ginati chhut jati hai —
        // asal kaam is seema me nahi ginta.
        val preAuthKey = client.inetAddress?.hostAddress ?: "?"
        val preAuthHeld = synchronized(preAuthByIp) {
            val n = preAuthByIp[preAuthKey] ?: 0
            if (n >= 2) {
                false
            } else {
                preAuthByIp[preAuthKey] = n + 1
                true
            }
        }
        if (!preAuthHeld) {
            try {
                respond(
                    client, 429,
                    errorJson("Bahut maang ek saath hain, thodi der ruko.")
                )
            } catch (ignored: Throwable) {
            }
            try { client.close() } catch (ignored: Throwable) {}
            return
        }
        var preAuthReleased = false
        fun releasePreAuth() {
            if (preAuthReleased) return
            preAuthReleased = true
            synchronized(preAuthByIp) {
                val n = (preAuthByIp[preAuthKey] ?: 1) - 1
                if (n <= 0) {
                    preAuthByIp.remove(preAuthKey)
                } else {
                    preAuthByIp[preAuthKey] = n
                }
            }
        }
        // Epoch header/body se pehle: padhne ke
        // beech band/chaabi-badlav ho toh dispatch
        // mana karega (gen jaanch ke saath-saath).
        val epochAtStart = doorEpoch
        try {
            val remote = client.inetAddress
            if (remote == null || !isPrivate(remote)) {
                respond(client, 403, errorJson("Yeh darwaza sirf ghar/Tailscale ke liye hai."))
                return
            }
            client.soTimeout = 30_000
            // Header ki seema chhoti: bina chaabi wali
            // slow connection 16 ke 16 slot lambe samay
            // tak rok kar asal Muse ko bahar nahi rakh
            // sakti. Asal Muse header turant bhejti hai.
            val deadline = System.currentTimeMillis() + 5_000L
            val input = BufferedInputStream(client.getInputStream())
            // Khaali band kabhi nahi: jo bhi ho, saaf
            // jawab mile taaki Muse ko pata chale darwaza
            // zinda hai aur galti kahan hai.
            val requestLine = readLine(input, client, deadline)
            if (requestLine.isNullOrBlank()) {
                respond(client, 400, errorJson("Maang samajh nahi aayi. Sahi raasta: GET /muse/status, chaabi ke saath."))
                return
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                respond(client, 400, errorJson("Maang samajh nahi aayi. Sahi raasta: GET /muse/status, chaabi ke saath."))
                return
            }
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            val query = parts[1].substringAfter("?", "")

            var contentLength = 0L
            var seenContentLength = false
            var seenAuthorization = false
            var chunked = false
            var authorization = ""
            var idempotencyKey = ""
            var seenIdempotencyKey = false
            var expectContinue = false
            var headerLines = 0
            while (true) {
                val line = readLine(input, client, deadline)
                if (line == null) {
                    respond(client, 400, errorJson("Maang adhoori aayi."))
                    return
                }
                if (line.isEmpty()) break
                if (++headerLines > 64) {
                    respond(client, 400, errorJson("Header bahut zyada hain."))
                    return
                }
                val lower = line.lowercase()
                when {
                    lower.startsWith("content-length:") -> {
                        // Dohra header = framing jaal,
                        // GatewayServer wala hi niyam.
                        if (seenContentLength) {
                            respond(client, 400, errorJson("Maang ki framing galat hai."))
                            return
                        }
                        seenContentLength = true
                        contentLength = line.substringAfter(":").trim()
                            .toLongOrNull() ?: -1L
                    }
                    lower.startsWith("authorization:") -> {
                        if (seenAuthorization) {
                            respond(client, 400, errorJson("Maang ki framing galat hai."))
                            return
                        }
                        seenAuthorization = true
                        authorization = line.substringAfter(":").trim()
                    }
                    lower.startsWith("x-idempotency-key:") -> {
                        if (seenIdempotencyKey) {
                            respond(client, 400, errorJson("Maang ki framing galat hai."))
                            return
                        }
                        seenIdempotencyKey = true
                        idempotencyKey =
                            line.substringAfter(":").trim()
                    }
                    lower.startsWith("transfer-encoding:") &&
                        lower.contains("chunked") ->
                        chunked = true
                    lower.startsWith("expect:") &&
                        lower.contains("100-continue") ->
                        expectContinue = true
                }
            }
            if (chunked) {
                // Chunked body yaha padhi nahi jati —
                // chup-chaap khaali body par kaam chalane
                // se saaf mana behtar hai.
                respond(client, 400, errorJson("Chunked maang yaha nahi chalti — Content-Length ke saath bhejo."))
                return
            }
            // Chaabi body padhne se PEHLE: galat chaabi
            // wali slow body slot nahi rokegi. Galti
            // ginati wahi authGate karta hai jo dispatch
            // use karta hai — andaza lagana dheema hi
            // rahega, tez nahi hoga.
            val authFail = authGate(
                context, authorization,
                remote.hostAddress ?: "?"
            )
            if (authFail != null) {
                respond(client, authFail.first, authFail.second)
                return
            }
            // Chaabi sahi — pre-auth ginati chhodo.
            releasePreAuth()
            if (expectContinue) {
                try {
                    val out = client.getOutputStream()
                    out.write(
                        "HTTP/1.1 100 Continue\r\n\r\n"
                            .toByteArray(StandardCharsets.UTF_8)
                    )
                    out.flush()
                } catch (ignored: Throwable) {
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                respond(client, 413, errorJson("Body bahut badi hai."))
                return
            }
            val bodyDeadline =
                System.currentTimeMillis() + 30_000L
            val bodyBytes = ByteArray(contentLength.toInt())
            var read = 0
            while (read < bodyBytes.size) {
                armTimeout(client, bodyDeadline)
                val n = input.read(bodyBytes, read, bodyBytes.size - read)
                if (n < 0) {
                    respond(client, 400, errorJson("Maang adhoori aayi."))
                    return
                }
                read += n
            }
            val body = String(bodyBytes, StandardCharsets.UTF_8)

            if (gen != generation) {
                respond(client, 503, errorJson("Darwaza band ho raha hai."))
                return
            }
            // Client beech me kat jaye toh chalta
            // kaam ruke: socket EOF rakhwala
            // (GatewayServer DisconnectWatch wala
            // niyam). Body puri padh chuke hain,
            // isliye aage aaya byte kachra hai aur
            // EOF matlab caller gaya. Aadha-band
            // (shutdownOutput) karne wala client
            // bhi kata mana jayega — Content-Length
            // framing me uski zaroorat nahi padti.
            val watch = DisconnectWatch(client, input)
            watch.start()
            val (code, json) = try {
                dispatch(
                    context, method, path, query, body,
                    authorization, remote.hostAddress ?: "?",
                    idempotencyKey = idempotencyKey,
                    isCancelled = {
                        watch.disconnected.get()
                    },
                    expectedEpoch = epochAtStart
                )
            } finally {
                watch.stop()
            }
            respond(client, code, json)
        } catch (error: Throwable) {
            // Ek kharab connection darwaza nahi girayega,
            // par khaali band bhi nahi hoga — saaf jawab.
            try {
                respond(
                    client, 500,
                    errorJson("Darwaze ke andar galti hui, phir try karo.")
                )
            } catch (ignored: Throwable) {
            }
        } finally {
            releasePreAuth()
            try { client.close() } catch (ignored: Throwable) {}
        }
    }

    /**
     * Maang ka asal kaam — seedha darwaza (Tailscale/LAN)
     * aur relay (MuseRelayClient) dono yahi chalate hain,
     * taaki chaabi ki jaanch aur raaste ek hi jagah rahein.
     * Relay se aayi maang par bhi chaabi yahi jaanchti hai.
     */
    /**
     * Chaabi jaanch ek hi jagah: safal ho toh null,
     * warna (code, jawab). Chaabi pehle, rok baad me:
     * sahi chaabi wali asal Muse kabhi band na ho.
     * Relay ki saari maang ek hi remoteKey par gin ti
     * hain — pehle rok lagne se chaabi-badlav ke beech
     * atki galat maangein sahi Muse ko bhi 5 minute
     * band kar deti thi. Rok sirf galat koshish dheema
     * kare.
     */
    private fun authGate(
        context: Context,
        authorization: String,
        remoteKey: String
    ): Pair<Int, String>? {
        val settings = AssistantApp.from(context).settings
        if (!settings.museDoorEnabled) {
            return 403 to errorJson("Darwaza band hai.")
        }
        if (!tokenMatches(authorization, settings.museToken())) {
            if (authLocked(remoteKey)) {
                return 429 to errorJson("Bahut galat koshish — thodi der ruko.")
            }
            noteAuthFail(remoteKey)
            return 401 to errorJson("Chaabi galat ya gayab hai.")
        }
        synchronized(authFails) { authFails.remove(remoteKey) }
        return null
    }

    fun dispatch(
        context: Context,
        method: String,
        path: String,
        query: String,
        body: String,
        authorization: String,
        remoteKey: String,
        deadlineMs: Long = 0L,
        // Seedha darwaza: X-Idempotency-Key header.
        // Relay raasta khaali bhejta hai (waha dedup
        // MuseRelayClient ki suchi karti hai).
        idempotencyKey: String = "",
        // Caller kat gaya (seedha socket EOF ya
        // relay cancel khabar): chalta kaam ruke,
        // shuru na hua ho toh shuru hi na ho.
        isCancelled: () -> Boolean = { false },
        // Ack/body padhne se pehle pakda epoch.
        // -1 = bulane wale ne nahi pakda (purana
        // raasta); warna beech me band/chaabi-
        // badlav par kaam shuru hi nahi hoga —
        // pehle dispatch taaza epoch pakad leta
        // tha aur band ke baad bhi side-effect
        // ho jata tha.
        expectedEpoch: Long = -1L
    ): DispatchResult {
        if (expectedEpoch >= 0L &&
            expectedEpoch != doorEpoch
        ) {
            return DispatchResult(
                403,
                errorJson(
                    "Darwaza band ho gaya ya chaabi " +
                        "badal gayi."
                ),
                notStarted = true
            )
        }
        // Chaabi har maang par — bina chaabi kuch nahi.
        // Seedha darwaza body se pehle bhi yahi jaanch
        // karta hai; safal jaanch do baar hona harmless
        // hai, galat koshish ek hi baar gin ti hai kyunki
        // pehli jaanch par hi maang ruk jati hai.
        // Epoch chaabi-jaanch se PEHLE pakdo: jaanch ke
        // beech chaabi badal jaye toh purani chaabi wali
        // maang nayi epoch pakad kar dono jaanch paar
        // kar jati thi — radd hui chaabi par kaam pura.
        val epoch = if (expectedEpoch >= 0L) {
            expectedEpoch
        } else {
            doorEpoch
        }
        val authFail = authGate(context, authorization, remoteKey)
        if (authFail != null) {
            return DispatchResult(
                authFail.first, authFail.second,
                notStarted = true
            )
        }
        val sideEffect = method == "POST" && path in
            setOf(
                "/muse/music", "/muse/open-app",
                "/muse/message", "/muse/screen",
                "/muse/file", "/muse/call",
                "/muse/provider-key"
            )
        val idemKey = idempotencyKey.trim()
        if (idemKey.length > 200) {
            return DispatchResult(
                400,
                errorJson(
                    "Idempotency chaabi bahut lambi hai."
                ),
                notStarted = true
            )
        }
        // Dedup sirf side-effect raaston par: padhai
        // (status/files/notifications) har baar
        // taaza hi sahi hai, cached purani haalat
        // jhooth hogi.
        val useIdem = idemKey.isNotEmpty() && sideEffect
        val fingerprint = if (useIdem) {
            doorFingerprint(method, path, query, body)
        } else {
            ""
        }
        val cacheKey = if (useIdem) sha256Hex(idemKey) else ""
        if (isCancelled()) {
            return DispatchResult(
                503,
                errorJson(
                    "Caller kat gaya, kaam shuru nahi kiya."
                ),
                notStarted = true
            )
        }
        // Dohra pehle yahi ruke: gate ki jagah bhi
        // nahi gherega, cached natija turant milega.
        if (useIdem) {
            lookupDoorSeen(context, cacheKey, fingerprint)
                ?.let { return it }
        }
        // Ek saath kaam ki seema: relay raasta socket
        // wale 16 slots ko bypass karta tha, har maang
        // naya thread banati thi. Message ek hi chale
        // (agent turn ek hai), baaki kaam kul 4.
        val gate = if (path == "/muse/message") {
            messageGate
        } else {
            workGate
        }
        if (!gate.tryAcquire()) {
            return DispatchResult(
                429,
                errorJson(
                    "Darwaza abhi busy hai — thodi der baad phir bhejo."
                ),
                notStarted = true
            )
        }
        try {
            // Auth aur kaam ke beech darwaza band/chaabi
            // badal gayi ho toh kaam shuru hi na ho.
            if (epoch != doorEpoch) {
                return DispatchResult(
                    403,
                    errorJson(
                        "Darwaza band ho gaya ya chaabi badal gayi."
                    ),
                    notStarted = true
                )
            }
            // Side-effect wale kaam expiry ke paas
            // shuru hi na hon — Muse ko fail milne ke
            // baad asar + retry par dohra asar hota tha.
            // Har raaste ki apni kam-se-kam kaam-waqt
            // seema (jawab bhejne ke 5s alag): message
            // turn ko 10s, screen/open-app ko 3s —
            // usse kam bacha ho toh shuru hi mat karo,
            // warna kaam beech me kat kar
            // outcome_unknown banta tha. Music ki
            // purani 5s wali seema waisi hi.
            val floorMs = when (path) {
                "/muse/message" -> 15_000L
                "/muse/screen", "/muse/open-app" -> 8_000L
                else -> 5_000L
            }
            if (sideEffect && deadlineMs > 0L &&
                deadlineMs - System.currentTimeMillis() <=
                floorMs
            ) {
                return DispatchResult(
                    503,
                    errorJson(
                        "Maang der se pahunchi, kaam shuru " +
                            "nahi kiya. Phir bhejo."
                    ),
                    notStarted = true
                )
            }
            if (isCancelled()) {
                return DispatchResult(
                    503,
                    errorJson(
                        "Caller kat gaya, kaam shuru " +
                            "nahi kiya."
                    ),
                    notStarted = true
                )
            }
            // Nishan gate/epoch/deadline jaanch ke
            // BAAD: busy/mana par nishan lage toh
            // wahi chaabi ki retry cached mana par
            // atki rehti aur asal kaam kabhi chalta
            // hi nahi. Reserve par dohra phir jaancha
            // jata hai (do maang ek saath aayi hon).
            if (useIdem) {
                reserveDoorSeen(context, cacheKey, fingerprint)
                    ?.let { return it }
            }
            val result = try {
                dispatchAuthed(
                    context, method, path, query, body,
                    remoteKey, epoch, deadlineMs,
                    isCancelled
                )
            } catch (ignored: Throwable) {
                // Nishan lag chuka hai: entry atki na
                // rahe, outcome_unknown cached rahe —
                // asar ho chuka ho sakta hai.
                val failed = DispatchResult(
                    500,
                    JSONObject()
                        .put("ok", false)
                        .put("outcome_unknown", sideEffect)
                        .put(
                            "error",
                            "Darwaze ke andar galti hui, " +
                                "phir try karo."
                        ).toString()
                )
                if (useIdem) {
                    completeDoorSeen(
                        context, cacheKey, fingerprint,
                        failed
                    )
                }
                return failed
            }
            // Kaam ke beech darwaza band/chaabi badal
            // gayi ho toh jawab purani chaabi par nahi
            // jayega; asar ho chuka ho sakta hai, isliye
            // outcome_unknown saaf — blind retry nahi.
            val finalResult = if (epoch != doorEpoch) {
                // Side-effect: kaam shuru ho chuka tha —
                // notStarted nahi, cache wala
                // outcome_unknown hi, blind retry nahi.
                // Sirf padhai: asar kuch hua hi nahi,
                // isliye notStarted — warna yeh 403
                // relay/disk dedup me done bankar wahi
                // chaabi ki retry TTL bhar yahi replay
                // karti aur taaza padhai kabhi chalti
                // hi nahi. Jawab phir bhi 403 hi hai:
                // purani chaabi par padha data nahi
                // jayega, retry nayi epoch par chalegi.
                // doorSeen par asar nahi: useIdem sirf
                // side-effect par hai, wahan
                // notStarted hamesha false rahega.
                DispatchResult(
                    403,
                    JSONObject()
                        .put("ok", false)
                        .put("outcome_unknown", sideEffect)
                        .put(
                            "error",
                            "Darwaza band ho gaya ya chaabi " +
                                "badal gayi."
                        ).toString(),
                    notStarted = !sideEffect
                )
            } else {
                // notStarted waisa hi aage: seva-band/
                // budget-khatam mana cache me nahi
                // atkega, wahi chaabi retry chalegi.
                result
            }
            if (useIdem) {
                completeDoorSeen(
                    context, cacheKey, fingerprint,
                    finalResult
                )
            }
            return finalResult
        } finally {
            gate.release()
        }
    }

    private fun dispatchAuthed(
        context: Context,
        method: String,
        path: String,
        query: String,
        body: String,
        remoteKey: String,
        epoch: Long,
        deadlineMs: Long,
        isCancelled: () -> Boolean = { false }
    ): DispatchResult {
        return when {
            // /status aur / bhi wahi haalat — Muse
            // pehle wahi try karti hai, khaali/404 par
            // darwaza mara hua lagta tha. Chaabi in
            // par bhi lazmi hai (upar jaanch ho chuki).
            method == "GET" && (path == "/muse/status" ||
                path == "/status" || path == "/" ||
                path == "/muse/health") ->
                DispatchResult(200, status(context).toString())
            // §492: puri body ek jaanch me — aankh,
            // kaan, muh, haath, pair, dimag ka haal.
            method == "GET" && path == "/muse/body" ->
                DispatchResult(200, body(context).toString())
            method == "POST" && path == "/muse/music" ->
                music(
                    context, body, deadlineMs, epoch,
                    isCancelled
                )
            method == "POST" && path == "/muse/open-app" ->
                DispatchResult(
                    200,
                    openApp(
                        context, body, epoch, deadlineMs,
                        isCancelled
                    ).toString()
                )
            method == "GET" && path == "/muse/notifications" ->
                DispatchResult(
                    200, notifications(context).toString()
                )
            method == "GET" && path == "/muse/files" ->
                DispatchResult(200, files(query).toString())
            method == "GET" && path == "/muse/file" ->
                DispatchResult(200, fileRead(query).toString())
            method == "POST" && path == "/muse/file" ->
                DispatchResult(
                    200,
                    fileAction(
                        context, body, epoch, isCancelled
                    ).toString()
                )
            method == "POST" && path == "/muse/message" ->
                DispatchResult(
                    200,
                    message(
                        context, body, remoteKey, epoch,
                        deadlineMs, isCancelled
                    ).toString()
                )
            method == "POST" && path == "/muse/call" ->
                DispatchResult(
                    200, call(context, body).toString()
                )
            method == "POST" && path == "/muse/provider-key" ->
                providerKey(context, body)
            method == "POST" && path == "/muse/screen" ->
                screen(
                    body, epoch, deadlineMs, isCancelled
                )
            else -> DispatchResult(
                404,
                errorJson(
                    "Darwaza nahi mila: " +
                        "${PromptFence.strip(method)} " +
                        PromptFence.strip(path) +
                        ". Sahi raaste: GET /muse/status, " +
                        "POST /muse/music, POST /muse/open-app, " +
                        "GET /muse/notifications, " +
                        "GET /muse/files, GET/POST /muse/file, " +
                        "POST /muse/message, " +
                        "POST /muse/call, " +
                        "POST /muse/provider-key, " +
                        "POST /muse/screen."
                )
            )
        }
    }

    private fun status(context: Context): JSONObject {
        val version = try {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (ignored: Throwable) {
            ""
        }
        val battery = try {
            val intent = context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) level * 100 / scale else -1
        } catch (ignored: Throwable) {
            -1
        }
        val music = try {
            runBlocking {
                withTimeoutOrNull(5_000L) {
                    MusicControlTool(context)
                        .run("""{"action":"now_playing"}""")
                } ?: ""
            }
        } catch (ignored: Throwable) {
            ""
        }
        // §508: battery bandish se chhoot hai ya nahi —
        // chhoot na ho toh phone peeche ki service sula
        // deta hai aur relay ghanto chup rehta hai.
        // Asal haalat yahi se pakki hogi, andaaza nahi.
        val batteryUnrestricted = try {
            val power = context.getSystemService(
                Context.POWER_SERVICE
            ) as? android.os.PowerManager
            power?.isIgnoringBatteryOptimizations(
                context.packageName
            ) ?: false
        } catch (ignored: Throwable) {
            false
        }
        return JSONObject()
            .put("ok", true)
            .put("jenna", "zinda hai")
            .put("version", version)
            .put("battery", battery)
            .put("battery_unrestricted", batteryUnrestricted)
            .put("music", music)
            .put("port", PORT)
    }

    /**
     * §492 puri body ka haal ek jaanch me (user order
     * 2026-12-21: "aankhen muh haath pair awaaz sab
     * kuch ho puri body ho"). Har hissa imaandar:
     * jo band hai woh band, jo user ke tap/setup par
     * atka hai woh saaf. Key/token ki value kabhi
     * nahi — dimag me sirf setup hai ya nahi.
     */
    private fun body(context: Context): JSONObject {
        val base = status(context)
        val settings = try {
            AssistantApp.from(context).settings
        } catch (ignored: Throwable) {
            null
        }
        val screenSeva = try {
            ScreenControlService.instance != null
        } catch (ignored: Throwable) {
            false
        }
        val visionChalRaha = try {
            ScreenVision.running
        } catch (ignored: Throwable) {
            false
        }
        val frameUmar = try {
            ScreenVision.frameAgeMs()
        } catch (ignored: Throwable) {
            -1L
        }
        val wakeHaal = try {
            WakeWordEngine.statusLine(context)
        } catch (ignored: Throwable) {
            "Wake word: haal nahi mila"
        }
        val micAnumati = try {
            WakeWordEngine.hasMicPermission(context)
        } catch (ignored: Throwable) {
            false
        }
        val dimagSetup = try {
            val snap = settings?.providerSnapshot()
            snap != null && (snap.apiKey.isNotBlank() ||
                snap.fallbacks.any { it.apiKey.isNotBlank() })
        } catch (ignored: Throwable) {
            false
        }
        val dimagModel = try {
            settings?.providerSnapshot()?.model.orEmpty()
        } catch (ignored: Throwable) {
            ""
        }
        val fileAnumati = try {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                Environment.isExternalStorageManager()
        } catch (ignored: Throwable) {
            false
        }
        val notificationSeva = try {
            MusicListenerService.isEnabled(context)
        } catch (ignored: Throwable) {
            false
        }
        val body = JSONObject()
            // Aankh: screen padhna (seva) + live frame.
            .put("aankh_screen_seva", screenSeva)
            .put("aankh_vision_chal_raha", visionChalRaha)
            .put("aankh_frame_umar_ms", frameUmar)
            // Kaan: wake word + mic anumati.
            .put("kaan_wake", wakeHaal)
            .put("kaan_mic_anumati", micAnumati)
            // Muh: jawab awaaz me aata hai ya nahi.
            .put(
                "muh_awaaz_jawab",
                settings?.voiceReply ?: false
            )
            // Haath: tap/type wali seva wahi screen seva.
            .put("haath_tap_seva", screenSeva)
            // Pair: gaana/app wala hissa status ke music me.
            .put("pair_gaana", base.optString("music"))
            .put("notification_seva", notificationSeva)
            .put("file_anumati", fileAnumati)
            // Dimag: setup hai ya nahi, model ka naam.
            .put("dimag_setup", dimagSetup)
            .put("dimag_model", dimagModel)
        return base.put("body", body)
    }

    /**
     * §501 Kiwi khud call kare. Sirf ring: uthana/
     * kaatna user ke haath me hai, darwaze se call
     * uthayi nahi ja sakti. Wajah notification par
     * nahi jati; uthane ke baad Kiwi bolti hai.
     */
    private fun call(
        context: Context,
        body: String
    ): JSONObject {
        val parsed = try {
            if (jsonTooDeep(body)) throw IllegalArgumentException()
            JSONObject(body)
        } catch (ignored: Throwable) {
            JSONObject()
        }
        val action = parsed.optString("action")
            .trim().lowercase()
        if (action != "ring") {
            return JSONObject().put("ok", false)
                .put(
                    "error",
                    "Call ka sirf ring wala kaam hai."
                )
        }
        val reason = parsed.optString("reason")
            .trim().take(300)
        return when (CallRing.ring(context, reason)) {
            "ringing" -> JSONObject().put("ok", true)
                .put("call", "ringing")
                .put(
                    "note",
                    "Ghanti baj rahi hai; uthana user ke " +
                        "haath me hai, 45 second me band."
                )
            "busy" -> JSONObject().put("ok", false)
                .put("call", "busy")
                .put(
                    "error",
                    "Pehle se call chal rahi hai."
                )
            else -> JSONObject().put("ok", false)
                .put("call", "failed")
                .put("error", "Ghanti nahi lagi.")
        }
    }

    /**
     * §504 FreeLLMAPI key darwaze se (user order
     * 2026-12-22: key woh khud nahi daal payega,
     * "tum daal do"). Key sirf chaabi-authenticated
     * darwaze/relay se aayegi — chat, APK, repo me
     * kabhi nahi, aur jawab/error/log me bhi kabhi
     * nahi; sirf keySet/host/model batega. Sirf
     * FreeLLMAPI host allow hai, pata hamesha pakka
     * canonical roop me save hoga. Pehle se koi key
     * set ho toh overwrite kabhi nahi (stored
     * provider/key niyam) — alreadySet jawab.
     * Save Settings wale hi raaste se
     * (saveProviderProfile): key Android Keystore
     * tijori me, pata/model/prakar ek hi taale me.
     */
    private fun providerKey(
        context: Context,
        body: String
    ): DispatchResult {
        val parsed = try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            JSONObject(body)
        } catch (ignored: Throwable) {
            return DispatchResult(
                400,
                errorJson("Body sahi JSON nahi hai.")
            )
        }
        val canonicalUrl =
            "https://freellmapi-backup.onrender.com/v1"
        val rawUrl = parsed.optString("url").trim()
        if (rawUrl.isNotBlank()) {
            val uri = try {
                java.net.URI(rawUrl)
            } catch (ignored: Throwable) {
                null
            }
            val pathOk = uri?.path in
                setOf("", "/", "/v1", "/v1/")
            if (uri == null ||
                uri.scheme?.lowercase() != "https" ||
                uri.host?.lowercase() !=
                    "freellmapi-backup.onrender.com" ||
                uri.userInfo != null ||
                (uri.port != -1 && uri.port != 443) ||
                !pathOk || uri.query != null ||
                uri.fragment != null
            ) {
                return DispatchResult(
                    400,
                    errorJson(
                        "Sirf FreeLLMAPI wala pata " +
                            "chalega: " + canonicalUrl
                    )
                )
            }
        }
        val model = parsed.optString("model").trim()
            .ifBlank { "claude-sonnet-5.5" }
        val key = parsed.optString("key").trim()
        if (key.isBlank()) {
            return DispatchResult(
                400, errorJson("Key khaali hai.")
            )
        }
        if (key.length > 4096) {
            return DispatchResult(
                400, errorJson("Key bahut lambi hai.")
            )
        }
        val settings = try {
            AssistantApp.from(context).settings
        } catch (ignored: Throwable) {
            null
        } ?: return DispatchResult(
            500,
            errorJson("Settings nahi mili, phir try karo.")
        )
        synchronized(providerKeyLock) {
            if (settings.apiKey.isNotBlank()) {
                return DispatchResult(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("alreadySet", true)
                        .put("keySet", true)
                        .toString()
                )
            }
            val saved = settings.saveProviderProfile(
                url = canonicalUrl,
                modelName = model,
                kindId = "openai",
                key = key
            )
            if (!saved || settings.apiKey.isBlank()) {
                return DispatchResult(
                    500,
                    errorJson(
                        "Key save nahi hui, phir try karo."
                    )
                )
            }
            return DispatchResult(
                200,
                JSONObject()
                    .put("ok", true)
                    .put("alreadySet", false)
                    .put("keySet", true)
                    .put(
                        "host",
                        "freellmapi-backup.onrender.com"
                    )
                    .put(
                        "model",
                        settings.model.ifBlank { model }
                    )
                    .toString()
            )
        }
    }

    private fun music(
        context: Context,
        body: String,
        deadlineMs: Long,
        epoch: Long,
        isCancelled: () -> Boolean = { false }
    ): DispatchResult {
        val parsed = try {
            if (jsonTooDeep(body)) throw IllegalArgumentException()
            JSONObject(body)
        } catch (ignored: Throwable) {
            JSONObject()
        }
        val action = parsed.optString("action")
            .trim().lowercase()
        // §491: play_named ke liye gaane ka naam.
        val query = parsed.optString("query")
            .trim().take(200)
        if (action !in MUSIC_ACTIONS) {
            return DispatchResult(
                200,
                JSONObject().put("ok", false)
                    .put(
                        "error",
                        "Music ka yeh kaam samajh nahi aaya."
                    ).toString()
            )
        }
        val budget = musicBudgetMs(deadlineMs)
        // Tool ko monotonic antim ghadi do — seedhi
        // har kadam se pehle wahi jaanchegi, kataar
        // ka intezaar bhi usi me gina jayega.
        val tool = MusicControlTool(
            context,
            SystemClock.elapsedRealtime() + budget,
            // §385: revoke beech me ho toh seedhi
            // ka agla kadam fire nahi hoga.
            stillValid = {
                epoch == doorEpoch && !isCancelled()
            }
        )
        val result = if (budget <= 0L) {
            "Samay khatam ho gaya, gaana wala kaam " +
                "poora nahi hua. Phir bolo toh dobara " +
                "koshish karungi."
        } else try {
            runBlocking {
                // Band haalat wali play seedhi (jagana +
                // session/notification/search/accessibility
                // kadam, har kadam par asal jaanch) 10s se
                // kahin lambi chal sakti hai — purani 10s
                // seema baad wale kadam tak pahunchne hi
                // nahi deti thi. 75s poori seedhi ko jagah
                // deta hai; safalta pehle mile toh jawab
                // pehle hi aa jata hai.
                withTimeoutOrNull(budget) {
                    tool.run(
                        JSONObject().put("action", action)
                            .put("query", query).toString()
                    )
                } ?: "Music ka jawab samay par nahi aaya."
            }
        } catch (ignored: Throwable) {
            "Music control nahi chala."
        }
        // ok asal natije se — nakami par bhi ok:true
        // Muse ko jhootha "ho gaya" bolta tha.
        val ok = musicOk(action, result)
        val out = JSONObject().put("ok", ok)
            .put("result", result)
        if (!ok) out.put("error", result)
        if ((result ==
                "Music ka jawab samay par nahi aaya." ||
                result.startsWith("Samay khatam")) &&
            tool.firedSideEffect
        ) {
            // Seedhi ka kadam fire ho chuka hai aur
            // asar der se aa sakta hai — blind retry
            // toggle ulta / next dohra karega. Kuch
            // fire hi na hua ho (kataar me samay
            // khatam) toh retry surakshit hai, jhootha
            // outcome_unknown nahi lagega.
            out.put("outcome_unknown", true)
        }
        // Budget khatam par tool chala hi nahi, koi
        // asar nahi hua — notStarted, wahi chaabi
        // se retry chalegi, mana cache me nahi atkega.
        return DispatchResult(
            200, out.toString(),
            notStarted = budget <= 0L
        )
    }

    private fun openApp(
        context: Context,
        body: String,
        epoch: Long,
        deadlineMs: Long,
        isCancelled: () -> Boolean = { false }
    ): JSONObject {
        val json = try {
            if (jsonTooDeep(body)) throw IllegalArgumentException()
            JSONObject(body)
        } catch (ignored: Throwable) {
            JSONObject()
        }
        val name = json.optString("name").trim()
        val pkg = json.optString("package").trim()
        if (name.isBlank() && pkg.isBlank()) {
            return JSONObject().put("ok", false)
                .put("error", "Kaunsa app kholu, naam khaali hai.")
        }
        if (name.length > 100 || pkg.length > 200) {
            // Kaat kar milta-julta dusra app kholna
            // andaza hai — saaf mana.
            return JSONObject().put("ok", false).put(
                "error",
                "App ka naam/package bahut lamba hai."
            )
        }
        val result = try {
            runBlocking {
                withTimeoutOrNull(
                    cappedBudgetMs(deadlineMs, 15_000L)
                ) {
                    OpenAppTool(
                        context,
                        stillValid = {
                            epoch == doorEpoch &&
                                !isCancelled()
                        }
                    ).run(
                        JSONObject()
                            .put("name", name)
                            .put("package", pkg)
                            .toString()
                    )
                } ?: "App khulne ka jawab samay par nahi aaya."
            }
        } catch (ignored: Throwable) {
            "App nahi khula."
        }
        val ok = result.startsWith("App khol diya:")
        val out = JSONObject().put("ok", ok)
            .put("result", result)
        // Khula package jawab me bandha hai — caller
        // ko pata chale asal me kaunsa app khula.
        val openedPackage = Regex(
            "\\(([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)\\)"
        ).find(result)?.groupValues?.getOrNull(1)
        if (openedPackage != null) {
            out.put("package", openedPackage)
        }
        if (!ok) {
            out.put("error", result)
            if (result.startsWith("App kholne bheja:")) {
                // Launch bheja gaya, saamne aana pakka
                // nahi — blind retry dohra launch karega.
                out.put("outcome_unknown", true)
            }
        }
        return out
    }

    /**
     * Screen mana: status wahi 200, body wahi
     * ok:false + error. [notStarted] sirf seva-band
     * jaise asthayi mana par — galat maang wala
     * mana pakka hai, woh cache me hi rahega.
     */
    private fun screenMana(
        error: String,
        notStarted: Boolean = false
    ): DispatchResult = DispatchResult(
        200,
        JSONObject().put("ok", false)
            .put("error", error).toString(),
        notStarted = notStarted
    )

    /**
     * Screen padho/chalao (user ka phone-control order).
     * Asal kaam ScreenControlService ka hai — usi ke rahasya
     * jaal (password/OTP/card dabba padhna/type dono mana)
     * waisi hi lagte hain, yahan koi raasta unke aas-paas
     * nahi jata. Seva user ne Accessibility settings se
     * chalu na ki ho toh imaandar mana, jhootha ok nahi.
     */
    private fun screen(
        body: String,
        epoch: Long,
        deadlineMs: Long,
        isCancelled: () -> Boolean = { false }
    ): DispatchResult {
        val stillValid = {
            epoch == doorEpoch && !isCancelled()
        }
        val json = try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            JSONObject(body)
        } catch (ignored: Throwable) {
            return screenMana("Screen ki maang samajh nahi aayi.")
        }
        val action = json.optString("action").trim().lowercase()
        if (action !in SCREEN_ACTIONS) {
            return screenMana(
                "Screen ka yeh kaam samajh nahi aaya. " +
                    "Sahi action: read, tap_text, tap_xy, " +
                    "type, scroll, global, vision_frame."
            )
        }
        // §492 aankh: live frame relay se. Vision
        // user ke consent tap se hi chalta hai —
        // chal raha ho toh taaza frame chaabi ke
        // peeche jata hai, na chal raha ho toh
        // imaandar mana, consent bypass kabhi nahi.
        // Screen seva (tap wali) iske liye lazmi
        // nahi, isliye uski jaanch se pehle.
        if (action == "vision_frame") {
            if (!stillValid()) {
                return screenMana(
                    "Darwaza band ho gaya ya chaabi " +
                        "badal gayi.",
                    notStarted = true
                )
            }
            val frame = try {
                ScreenVision.latestFrame()
            } catch (ignored: Throwable) {
                null
            }
            if (frame.isNullOrBlank()) {
                return screenMana(
                    "Screen vision chal nahi raha — " +
                        "frame nahi mila. Kiwi me " +
                        "\"screen dekho\" bolo aur " +
                        "permission wala dabba haan " +
                        "karo, fir frame milega.",
                    notStarted = true
                )
            }
            // Relay jawab seema ke andar rahe:
            // 640 chauda JPEG aam taur par isse
            // chhota hota hai, bada frame kata
            // hua nahi jayega, saaf mana hoga.
            if (frame.length > 700_000) {
                return screenMana(
                    "Screen frame bahut bada hai, " +
                        "relay se nahi gaya. Ek pal " +
                        "baad phir maango."
                )
            }
            return DispatchResult(
                200,
                JSONObject().put("ok", true)
                    .put("action", action)
                    .put("frame_base64", frame)
                    .put(
                        "frame_umar_ms",
                        try {
                            ScreenVision.frameAgeMs()
                        } catch (ignored: Throwable) {
                            -1L
                        }
                    )
                    .toString()
            )
        }
        val service = ScreenControlService.instance
            // Seva band: kaam shuru hi nahi hua, koi
            // asar nahi. notStarted taaki mana
            // idempotency cache me na atke — user
            // seva chalu kare toh wahi chaabi se
            // retry asal me chale, purana mana
            // replay na ho.
            ?: return screenMana(
                "Screen control seva band hai. Phone ki " +
                    "Settings > Accessibility me Kiwi ki " +
                    "screen seva chalu karo, phir try karo.",
                notStarted = true
            )
        // Input seema pehle, seva baad me — badi/ajnabi
        // maang seva tak jaye hi nahi.
        val text = json.optString("text")
        val name = json.optString("name").trim().lowercase()
        val x = if (json.has("x")) json.optInt("x", -1) else -1
        val y = if (json.has("y")) json.optInt("y", -1) else -1
        when (action) {
            "tap_text" -> {
                if (text.isBlank()) {
                    return screenMana("Tap ke liye text khaali hai.")
                }
                if (text.length > 200) {
                    // Chup-chaap kaat kar aadha text
                    // khojna galat cheez daba sakta tha
                    // — saaf mana, kaata nahi gaya.
                    return screenMana(
                        "Tap ka text bahut lamba hai " +
                            "(200 akshar se zyada) — " +
                            "chhota karke bhejo, kaata " +
                            "hua text chalaya nahi gaya."
                    )
                }
            }
            "tap_xy" -> if (x !in 0..10_000 || y !in 0..10_000) {
                return screenMana(
                    "Tap ka bindu sahi nahi hai (x, y " +
                        "0 se 10000 ke beech do)."
                )
            }
            "type" -> {
                if (text.isEmpty()) {
                    return screenMana("Type ke liye text khaali hai.")
                }
                if (text.length > 4_000) {
                    // Aadha text likh kar ok bolna
                    // jhoothi haan hai — saaf mana,
                    // kuch likha nahi gaya.
                    return screenMana(
                        "Type ka text bahut lamba hai " +
                            "(4,000 akshar se zyada) — " +
                            "tukdo me bhejo, kaata hua " +
                            "text likha nahi gaya."
                    )
                }
            }
            "global" -> if (name !in SCREEN_GLOBAL_ACTIONS) {
                return screenMana(
                    "Phone ka yeh button samajh nahi aaya. " +
                        "Sahi name: back, home, recents, " +
                        "notifications."
                )
            }
        }
        val append = json.optBoolean("append", false)
        val forward = json.optBoolean("forward", true)
        // Muse jis app ko padh kar aayi hai, tap/type
        // usi app par lage — beech me saamne wali app
        // badal jaye toh kaam nayi app me nahi ghusega.
        val expectedPackage = json
            .optString("expected_package").trim()
            .takeIf { it.isNotBlank() }
        // Tap/type/scroll/global bina expected_package
        // ke usi app me lagta jo us pal saamne hai —
        // der se pahunchi maang galat (banking) app me
        // ghus sakti thi. Pehle read karke package lo.
        if (action != "read" && expectedPackage == null) {
            return screenMana(
                "expected_package lazmi hai — pehle " +
                    "screen read karke saamne wali app " +
                    "ka package bhejo."
            )
        }
        val out = try {
            runBlocking {
                withTimeoutOrNull(
                    cappedBudgetMs(deadlineMs, 15_000L)
                ) {
                    when (action) {
                        "read" -> screenResult(
                            action, service.readScreen(expectedPackage)
                        )
                        "tap_text" -> screenResult(
                            action,
                            service.tapByText(
                                text, expectedPackage,
                                stillValid = stillValid
                            )
                        )
                        "tap_xy" -> {
                            val (tapped, tapReason) =
                                service.tapAt(
                                    x, y, expectedPackage,
                                    stillValid = stillValid
                                )
                            if (tapped) {
                                JSONObject().put("ok", true)
                                    .put("action", action)
                                    .put(
                                        "result",
                                        "Bindu ($x, $y) par " +
                                            "tap ho gaya."
                                    )
                            } else {
                                JSONObject().put("ok", false).put(
                                    "error",
                                    tapReason.ifBlank {
                                        "Tap nahi hua — bindu " +
                                            "screen ke bahar ho " +
                                            "sakta hai, pehle " +
                                            "read karo."
                                    }
                                )
                            }
                        }
                        "type" -> screenResult(
                            action,
                            service.typeText(
                                text, append,
                                expectedPackage,
                                stillValid = stillValid
                            )
                        )
                        "scroll" -> screenResult(
                            action, service.scrollScreen(
                                forward, expectedPackage,
                                stillValid = stillValid
                            )
                        )
                        else -> screenResult(
                            action, service.globalAction(
                                name, expectedPackage,
                                stillValid = stillValid
                            )
                        )
                    }
                } ?: JSONObject().put("ok", false)
                    // Tap/type dispatch hokar jawab atka ho
                    // sakta hai — retry par wahi kaam dohra
                    // hoga, isliye haal anjaan saaf bolo
                    // (music/open-app wala hi niyam).
                    .put("outcome_unknown", true).put(
                    "error",
                    "Screen ka jawab samay par nahi aaya."
                )
            }
        } catch (ignored: Throwable) {
            // Galti ka varnan bahar nahi (screen ka text
            // usme ghus sakta tha) — bas imaandar mana.
            JSONObject().put("ok", false)
                .put("error", "Screen control nahi chala.")
        }
        return DispatchResult(200, out.toString())
    }

    /**
     * Relay maang ki antim ghadi (expiresAt) paas ho
     * toh seedhi utni hi chalegi jitna samay bacha hai
     * (jawab bhejne ke liye 5s chhod kar) — warna Muse
     * ko fail milne ke baad bhi gaana baj jata tha aur
     * retry par ulta asar hota tha. Seedha darwaza
     * (deadline 0) poori 75s seedhi pata hai.
     */
    /**
     * Relay deadline se bandha kaam-budget: bacha
     * samay minus jawab bhejne ke 5s, purani seema
     * se zyada kabhi nahi. Seedha darwaza
     * (deadline 0) purani seema hi pata hai.
     * Shuru ki floor jaanch dispatch me hai, isliye
     * yaha budget sakaratmak hi aayega.
     */
    private fun cappedBudgetMs(
        deadlineMs: Long,
        capMs: Long
    ): Long {
        if (deadlineMs <= 0L) return capMs
        val remaining = deadlineMs -
            System.currentTimeMillis() - 5_000L
        return remaining.coerceIn(1L, capMs)
    }

    private fun musicBudgetMs(deadlineMs: Long): Long {
        if (deadlineMs <= 0L) return 75_000L
        val remaining = deadlineMs - System.currentTimeMillis()
        // Expired/paas wali maang ko 1s budget dekar
        // kaam shuru karna band — upar wala guard
        // pehle hi rokta hai, yeh dusri deewar hai.
        if (remaining <= 5_000L) return 0L
        return (remaining - 5_000L).coerceAtMost(75_000L)
    }

    /**
     * Music ka ok asal haalat se: play/next/previous
     * tabhi ok jab jawab asal bajne ka ho (session +
     * asal gaane ka naam — §335), pause tabhi jab ruka
     * ho ya baj hi na raha ho, open_lark tabhi jab khula
     * ho. now_playing padhna hai — jawab mila toh ok,
     * anumati na ho toh nakami saaf dikhe.
     */
    private fun musicOk(action: String, result: String): Boolean =
        when (action) {
            "play", "next", "previous", "play_named" ->
                result.startsWith("Abhi baj raha hai:")
            "queue" ->
                result.startsWith("Playlist kataar")
            "scan_library" ->
                result.startsWith("Gaane scan ho gaye") &&
                    !result.contains("library khaali")
            "toggle" ->
                result.startsWith("Abhi baj raha hai:") ||
                    result.startsWith("Ruka hua hai:") ||
                    result.startsWith("Koi gaana baj hi nahi raha")
            "pause" ->
                result.startsWith("Ruka hua hai:") ||
                    result.startsWith("Koi gaana baj hi nahi raha")
            "open_lark" ->
                result.startsWith("Lark Player khol diya")
            "now_playing" ->
                !result.startsWith(
                    "Gaane ka naam padhne ke liye"
                ) &&
                    !result.startsWith(
                        "Gaana pakka nahi"
                    ) &&
                    result != "Music ka jawab samay par nahi aaya." &&
                    result != "Music control nahi chala."
            else -> false
        }

    /**
     * Screen ka ok bhi asal natije se — pehle har
     * jawab ok:true tha, chahe click/type/scroll
     * nakam hi kyun na hua ho.
     */
    private fun screenResult(
        action: String,
        result: String
    ): JSONObject {
        val ok = when (action) {
            // §451: asal mana-text "Saamne wali
            // app/screen badal gayi…" hai
            // (ScreenControlService.readScreen) —
            // purana prefix kabhi milta hi nahi tha,
            // app badli ho toh bhi ok:true jata tha.
            "read" ->
                !result.startsWith("Screen padh nahi paya") &&
                    !result.startsWith("Screen padhne me galti") &&
                    !result.startsWith(
                        "Saamne wali app/screen badal"
                    )
            "tap_text" ->
                result.endsWith("par click ho gaya.") ||
                    result.endsWith("par tap ho gaya.")
            "type" -> result == "Text likh diya gaya."
            "scroll" -> result.contains("ghum gayi")
            "global" -> result.endsWith("ho gaya.")
            else -> false
        }
        val out = JSONObject().put("ok", ok)
            .put("action", action)
            .put("result", result)
        if (!ok) out.put("error", result)
        return out
    }

    private fun notifications(context: Context): JSONObject {
        if (!MusicListenerService.isEnabled(context)) {
            return JSONObject().put("ok", false).put(
                "error",
                "Notification padhne ki anumati nahi mili hai. " +
                    "Settings me Kiwi ko woh anumati de do."
            )
        }
        if (!MusicListenerService.isConnected()) {
            return JSONObject().put("ok", false).put(
                "error",
                "Notification seva abhi judi nahi hai — " +
                    "khaali suchi ka matlab yeh nahi ki " +
                    "koi notification hai hi nahi. Thodi " +
                    "der baad phir dekho."
            )
        }
        val result = MusicListenerService.activeNotifications()
        if (result.failed) {
            // Padhna fail hua: khaali suchi ko "koi
            // notification nahi" kehna jhooth hoga.
            return JSONObject().put("ok", false).put(
                "error",
                "Notification padhne me galti ho gayi — " +
                    "yeh khaali suchi nahi hai, asal haalat " +
                    "pata nahi chali. Thodi der baad phir dekho."
            )
        }
        val array = JSONArray()
        for (item in result.items) {
            array.put(
                JSONObject()
                    .put("app", item.app)
                    .put("title", item.title)
                    .put("text", item.text)
                    .put("text_truncated", item.textTruncated)
            )
        }
        // count kul hai, shown bheji gayi — pehle
        // count sirf bheji gayi ginati thi, 30 se
        // zyada hon toh baaki chhup jate the.
        return JSONObject().put("ok", true)
            .put("count", result.total)
            .put("shown", array.length())
            .put("truncated", result.total > array.length())
            .put("notifications", array)
    }

    /**
     * §470 user order: sab kuch dikhna chahiye.
     * Root phone storage hai (/storage/emulated/0);
     * download/documents purane naam bhi chalte hain.
     * Chaabi jaisi file (SECRET_NAME) phir bhi band —
     * woh user ki suraksha hai, seema report me saaf.
     * Asal anumati Android deta hai: All files access
     * na ho toh kuch folder khulenge hi nahi, jawab
     * imaandar hoga (all_files_access khana).
     */
    private fun safeRoot(name: String): File? {
        return try {
            when (name.lowercase()) {
                "", "storage", "phone", "root" ->
                    Environment.getExternalStorageDirectory()
                "download", "downloads" ->
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    )
                "documents", "document" ->
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOCUMENTS
                    )
                else -> null
            }
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun allFilesAccess(): Boolean {
        return try {
            Build.VERSION.SDK_INT < 30 ||
                Environment.isExternalStorageManager()
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun queryParams(query: String): Map<String, String> {
        return query.split('&').mapNotNull {
            val kv = it.split('=', limit = 2)
            if (kv.size == 2) {
                try {
                    URLDecoder.decode(kv[0], "UTF-8") to
                        URLDecoder.decode(kv[1], "UTF-8")
                } catch (ignored: Throwable) {
                    null
                }
            } else {
                null
            }
        }.toMap()
    }

    /** Raasta storage ke andar bandho; chaabi-file band. */
    private fun safePath(rootName: String, rawRel: String): File? {
        val root = safeRoot(rootName) ?: return null
        var rel = rawRel.trim().replace('\\', '/')
        // Poora pata diya ho toh storage wala hissa kaato.
        val rootPath0 = try {
            root.canonicalPath
        } catch (ignored: Throwable) {
            return null
        }
        if (rel == rootPath0) rel = ""
        if (rel.startsWith(rootPath0 + "/")) {
            rel = rel.removePrefix(rootPath0 + "/")
        }
        rel = rel.trimStart('/')
        if (rel.split('/').any {
                it == ".." || SECRET_NAME.containsMatchIn(it)
            }
        ) {
            return null
        }
        val target = if (rel.isBlank()) root else File(root, rel)
        val targetPath = try {
            target.canonicalPath
        } catch (ignored: Throwable) {
            return null
        }
        if (targetPath != rootPath0 &&
            !targetPath.startsWith(rootPath0 + File.separator)
        ) {
            return null
        }
        if (targetPath != rootPath0) {
            val asalRel = targetPath
                .removePrefix(rootPath0 + File.separator)
            if (asalRel.split(File.separator).any {
                    SECRET_NAME.containsMatchIn(it)
                }
            ) {
                return null
            }
        }
        return target
    }

    private fun safeFile(query: String): File? {
        val params = queryParams(query)
        return safePath(
            params["root"] ?: "storage",
            params["path"] ?: ""
        )
    }

    private fun files(query: String): JSONObject {
        val dir = safeFile(query)
            ?: return JSONObject().put("ok", false)
                .put("error", "Yeh jagah darwaze ke bahar hai.")
        if (!dir.exists()) {
            return JSONObject().put("ok", false)
                .put("error", "Folder nahi mila.")
        }
        if (dir.isFile) {
            return JSONObject().put("ok", true)
                .put("file", dir.name).put("size", dir.length())
        }
        val array = JSONArray()
        // §463: Download/Documents me hazaaron file
        // ho sakti hain — listFiles() poora array +
        // sort ke har tulna par stat (lastModified)
        // gate permit pakde rakhta tha. Ab stream
        // se ek-ek, sirf taaza 100 rakhe, mtime ek
        // baar; scan seema paar ho toh truncated sach.
        val top = ArrayList<Pair<File, Long>>()
        var scanned = 0
        var eligible = 0
        var scanCapped = false
        try {
            java.nio.file.Files.newDirectoryStream(
                dir.toPath()
            ).use { stream ->
                for (path in stream) {
                    if (++scanned > 20_000) {
                        scanCapped = true
                        break
                    }
                    val name = path.fileName?.toString()
                        ?: continue
                    if (SECRET_NAME.containsMatchIn(name)) {
                        continue
                    }
                    eligible++
                    val child = path.toFile()
                    val mtime = child.lastModified()
                    if (top.size < 100) {
                        top.add(child to mtime)
                    } else {
                        var oldest = 0
                        for (i in 1 until top.size) {
                            if (top[i].second <
                                top[oldest].second
                            ) {
                                oldest = i
                            }
                        }
                        if (mtime > top[oldest].second) {
                            top[oldest] = child to mtime
                        }
                    }
                }
            }
        } catch (ignored: Throwable) {
            return JSONObject().put("ok", false)
                .put("all_files_access", allFilesAccess())
                .put(
                    "error",
                    if (allFilesAccess()) {
                        "Folder padha nahi gaya — khaali " +
                            "hai, yeh pakka nahi hai."
                    } else {
                        "Folder nahi khula — Kiwi ko " +
                            "All files access anumati nahi " +
                            "hai. Settings > Muse " +
                            "Connection se anumati do."
                    }
                )
        }
        val children = top
            .sortedByDescending { it.second }
            .map { it.first }
        for (child in children) {
            array.put(
                JSONObject()
                    .put("name", child.name)
                    .put("folder", child.isDirectory)
                    .put("size", if (child.isFile) child.length() else 0)
            )
        }
        return JSONObject().put("ok", true)
            .put("path", dir.absolutePath)
            .put("all_files_access", allFilesAccess())
            .put("count", array.length())
            .put("truncated", scanCapped || eligible > 100)
            .put("files", array)
    }

    /**
     * File padho / download karo. Chhoti text file
     * seedhi; badi/binary format=base64&offset=&max=
     * tukdo me (har tukda seema-band, kata-note ke
     * saath next_offset) — poori file tukda-tukda
     * Kiwi tak aa sakti hai.
     */
    private fun fileRead(query: String): JSONObject {
        val params = queryParams(query)
        val file = safeFile(query)
            ?: return JSONObject().put("ok", false)
                .put("error", "Yeh file darwaze ke bahar hai.")
        if (!file.isFile) {
            return JSONObject().put("ok", false)
                .put("all_files_access", allFilesAccess())
                .put("error", "File nahi mili.")
        }
        val size = file.length()
        if (params["format"]?.lowercase() == "base64") {
            val offset = params["offset"]?.toLongOrNull()
                ?.coerceAtLeast(0L) ?: 0L
            val max = (params["max"]?.toIntOrNull()
                ?: MAX_CHUNK_BYTES)
                .coerceIn(1, MAX_CHUNK_BYTES)
            if (offset > size) {
                return JSONObject().put("ok", false)
                    .put("error", "Offset file se aage hai.")
            }
            return try {
                val bytes = java.io.RandomAccessFile(
                    file, "r"
                ).use { raf ->
                    raf.seek(offset)
                    val want = minOf(
                        max.toLong(), size - offset
                    ).toInt()
                    val buf = ByteArray(want)
                    var got = 0
                    while (got < want) {
                        val n = raf.read(buf, got, want - got)
                        if (n < 0) break
                        got += n
                    }
                    if (got == want) buf else buf.copyOf(got)
                }
                val next = offset + bytes.size
                JSONObject().put("ok", true)
                    .put("name", file.name)
                    .put("path", file.absolutePath)
                    .put("size", size)
                    .put("offset", offset)
                    .put("bytes", bytes.size)
                    .put("next_offset", next)
                    .put("done", next >= size)
                    .put("truncated", next < size)
                    .put(
                        "base64",
                        Base64.encodeToString(
                            bytes, Base64.NO_WRAP
                        )
                    )
            } catch (ignored: Throwable) {
                JSONObject().put("ok", false)
                    .put("all_files_access", allFilesAccess())
                    .put("error", "File padhi nahi gayi.")
            }
        }
        if (size > MAX_FILE_BYTES) {
            return JSONObject().put("ok", false)
                .put("size", size)
                .put(
                    "error",
                    "File badi hai — format=base64 ke " +
                        "tukdo me download karo."
                )
        }
        val text = try {
            file.inputStream().use { input ->
                val cap = (MAX_FILE_BYTES + 1).toInt()
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (buffer.size() < cap) {
                    val read = input.read(
                        chunk, 0,
                        minOf(chunk.size, cap - buffer.size())
                    )
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                }
                val bytes = buffer.toByteArray()
                if (bytes.size > MAX_FILE_BYTES) {
                    return JSONObject().put("ok", false)
                        .put(
                            "error",
                            "File bahut badi hai, tukdo " +
                                "me download karo."
                        )
                }
                String(bytes, StandardCharsets.UTF_8)
            }
        } catch (ignored: Throwable) {
            return JSONObject().put("ok", false)
                .put("error", "File padhi nahi gayi (text file hai na?).")
        }
        return JSONObject().put("ok", true)
            .put("name", file.name)
            .put("path", file.absolutePath)
            .put("size", size).put("text", text)
    }

    private fun fileError(msg: String): JSONObject =
        JSONObject().put("ok", false)
            .put("all_files_access", allFilesAccess())
            .put("error", msg)

    /**
     * §470 file kaam: write (upload, append tukde),
     * mkdir, delete, rename/move, install, update.
     * Sab chaabi ke peeche (dispatch pehle jaanchta
     * hai) aur side-effect dedup me hai — dohra
     * retry wahi kaam dobara nahi karega.
     */
    private fun fileAction(
        context: Context,
        body: String,
        epoch: Long = -1L,
        isCancelled: () -> Boolean = { false }
    ): JSONObject {
        // §472: darwaza band/chaabi badli/caller kata
        // toh file kaam bhi rukega — pehle lamba
        // delete/install/update revoke ke baad bhi
        // pura ho jata tha.
        fun alive(): Boolean =
            (epoch < 0L || epoch == doorEpoch) &&
                !isCancelled()
        if (!alive()) {
            return fileError("Darwaza band ho gaya.")
        }
        val json = try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            JSONObject(body)
        } catch (ignored: Throwable) {
            return fileError("File ka kaam samajh nahi aaya.")
        }
        val action = json.optString("action")
            .trim().lowercase()
        if (action == "update") {
            return startUpdate(context, epoch)
        }
        if (action == "update_status") {
            return updateStatus(context)
        }
        val rootName = json.optString("root", "storage")
        val target = safePath(
            rootName, json.optString("path")
        ) ?: return fileError("Yeh jagah darwaze ke bahar hai.")
        val dest = if (action == "rename" ||
            action == "move"
        ) {
            safePath(rootName, json.optString("to"))
                ?: return fileError(
                    "Nayi jagah darwaze ke bahar hai."
                )
        } else {
            null
        }
        // §474: taala sirf write-write par tha —
        // wahi file par delete/rename/install
        // bina taale ke chalta tha: append chalte
        // delete ho jaye toh file delete ke baad
        // phir ban jati thi, dono jawab ok. Ab
        // poora action target (rename me dest bhi,
        // patti hamesha badhte kram me — deadlock
        // nahi) ki patti-taale me chalta hai.
        return try {
            withFileLocks(listOfNotNull(target, dest)) {
            when (action) {
                "write" -> fileWrite(json, target, ::alive)
                "mkdir" -> {
                    if (target.isDirectory) {
                        JSONObject().put("ok", true)
                            .put("path", target.absolutePath)
                            .put("note", "Folder pehle se hai.")
                    } else if (target.mkdirs()) {
                        JSONObject().put("ok", true)
                            .put("path", target.absolutePath)
                    } else {
                        fileError(
                            "Folder nahi bana — anumati " +
                                "ya raasta jaancho."
                        )
                    }
                }
                "delete" -> fileDelete(json, target, ::alive)
                "rename", "move" -> {
                    val dest = dest!!
                    if (!target.exists()) {
                        fileError("File/folder nahi mila.")
                    } else if (
                        target.canonicalPath ==
                            dest.canonicalPath
                    ) {
                        // §471: apne upar hi rename/move
                        // (idempotent retry) par overwrite
                        // pehle wahi file mita deta tha,
                        // phir rename fail — file gayab.
                        // Wahi jagah hai toh kaam ho chuka.
                        JSONObject().put("ok", true)
                            .put("path", dest.absolutePath)
                            .put("note", "Wahi jagah hai.")
                    } else if (dest.exists() &&
                        !json.optBoolean("overwrite")
                    ) {
                        fileError(
                            "Wahan pehle se hai — " +
                                "overwrite sach karo."
                        )
                    } else if (!alive()) {
                        fileError("Darwaza band ho gaya.")
                    } else {
                        dest.parentFile?.mkdirs()
                        // §474: pehle dest mit-ta tha,
                        // phir rename fail ho toh dest
                        // gaya aur jawab sirf "nahi
                        // badli" kehta tha (§473 wala
                        // jaal, rename branch bacha
                        // tha). Ab atomic badlav:
                        // fail par dest achhuta.
                        val moved = try {
                            java.nio.file.Files.move(
                                target.toPath(),
                                dest.toPath(),
                                java.nio.file
                                    .StandardCopyOption
                                    .REPLACE_EXISTING
                            )
                            true
                        } catch (ignored: Throwable) {
                            false
                        }
                        if (moved ||
                            (!dest.exists() &&
                                target.renameTo(dest))
                        ) {
                            JSONObject().put("ok", true)
                                .put("path", dest.absolutePath)
                        } else {
                            fileError("Naam/jagah nahi badli.")
                        }
                    }
                }
                "install" -> fileInstall(
                    context, target, ::alive
                )
                else -> fileError(
                    "File ka yeh kaam samajh nahi aaya."
                )
            }
            }
        } catch (ignored: Throwable) {
            fileError("File ka kaam pura nahi hua.")
        }
    }

    // §472: ek file par ek samay ek hi likhai —
    // samanantar tukde ghul-mil kar file bigaad
    // dete the, jawab phir bhi ok aata tha.
    // §473: pehle har alag raaste ka taala hamesha
    // ke liye map me rehta tha — lambi umar wale
    // darwaze me alag-alag naam mint karke memory
    // bina seema badhti thi (mana hone wali likhai
    // par bhi entry banti thi). Ab 64 patti-taale:
    // ek file hamesha ek hi patti par, ginati bandhi.
    private val fileWriteStripes = Array(64) { Any() }

    private fun fileStripeIndex(target: File): Int {
        val lockKey = try {
            target.canonicalPath
        } catch (ignored: Throwable) {
            target.absolutePath
        }
        return (lockKey.hashCode() and Int.MAX_VALUE) %
            fileWriteStripes.size
    }

    private fun <T> withFileLocks(
        files: List<File>,
        block: () -> T
    ): T {
        val stripes = files.map { fileStripeIndex(it) }
            .distinct().sorted()
        fun go(i: Int): T =
            if (i >= stripes.size) {
                block()
            } else {
                synchronized(fileWriteStripes[stripes[i]]) {
                    go(i + 1)
                }
            }
        return go(0)
    }

    private fun fileWrite(
        json: JSONObject,
        target: File,
        alive: () -> Boolean = { true }
    ): JSONObject {
        // Taala fileAction pehle se liye hai (§474);
        // yaha dobara lena reentrant hai, suraksha
        // ke liye rakha hai.
        val lock =
            fileWriteStripes[fileStripeIndex(target)]
        return synchronized(lock) {
            fileWriteLocked(json, target, alive)
        }
    }

    private fun fileWriteLocked(
        json: JSONObject,
        target: File,
        alive: () -> Boolean
    ): JSONObject {
        if (target.isDirectory) {
            return fileError("Yeh folder hai, file nahi.")
        }
        val append = json.optBoolean("append")
        if (target.exists() && !append &&
            !json.optBoolean("overwrite")
        ) {
            return fileError(
                "File pehle se hai — overwrite ya " +
                    "append sach karo."
            )
        }
        val bytes: ByteArray = when {
            json.has("base64") -> try {
                Base64.decode(
                    json.optString("base64"),
                    Base64.DEFAULT
                )
            } catch (ignored: Throwable) {
                return fileError("Base64 samajh nahi aaya.")
            }
            json.has("text") ->
                json.optString("text")
                    .toByteArray(StandardCharsets.UTF_8)
            else -> return fileError(
                "Likhne ko kuch nahi diya (text/base64)."
            )
        }
        if (bytes.size > MAX_CHUNK_BYTES) {
            return fileError(
                "Ek tukda bahut bada hai — chhote " +
                    "tukdo me append karo."
            )
        }
        // §472: append par offset lazmi jaanch —
        // timeout ke baad wahi tukda dobara append
        // ho jata tha aur file chup-chaap bigad
        // jati thi. offset na diya ho toh purana
        // bartav (peeche ki sangati), diya ho toh
        // asal lambai se milna hi chahiye; jawab me
        // size milta hai, wahi agla offset hai.
        if (append && json.has("offset")) {
            val want = json.optLong("offset", -1L)
            val have = if (target.exists()) {
                target.length()
            } else {
                0L
            }
            if (want != have) {
                return fileError(
                    "Offset nahi mila — file abhi " +
                        have + " byte hai, wahi se " +
                        "bhejo."
                ).put("size", have)
            }
        }
        if (!alive()) {
            return fileError("Darwaza band ho gaya.")
        }
        target.parentFile?.mkdirs()
        return try {
            // §473: overwrite seedha target par hota
            // tha — beech me fail (jagah khatam, app
            // mara, revoke) toh purani file bhi gayi
            // aur nayi aadhi bachi, jawab phir bhi
            // galti wala. Ab tmp+fsync+rename: purani
            // file tabhi badalti hai jab nayi poori
            // taiyaar ho. Canonical raasta isliye ki
            // storage ke andar ka symlink-folder bhi
            // pehle jaisa chale (safePath jaanch chuka).
            // Append me fail par lambai wapas purani
            // par kaat dete hain — aadha tukda chipka
            // nahi rehta.
            if (append) {
                val raf = java.io.RandomAccessFile(
                    target, "rw"
                )
                val origLen = raf.length()
                try {
                    raf.seek(origLen)
                    raf.write(bytes)
                    raf.fd.sync()
                } catch (failure: Throwable) {
                    try {
                        raf.setLength(origLen)
                        raf.fd.sync()
                    } catch (ignored: Throwable) {
                    }
                    throw failure
                } finally {
                    try {
                        raf.close()
                    } catch (ignored: Throwable) {
                    }
                }
            } else {
                val canon = target.canonicalFile
                val parent = canon.parentFile
                    ?: return fileError(
                        "File nahi likhi gayi — anumati " +
                            "ya jagah jaancho."
                    )
                parent.mkdirs()
                var tmp: File? = null
                for (n in 0 until 100) {
                    val candidate = File(
                        parent,
                        ".jenna-tmp-" +
                            java.util.UUID.randomUUID() +
                            ".tmp"
                    )
                    if (candidate.createNewFile()) {
                        tmp = candidate
                        break
                    }
                }
                val ready = tmp ?: return fileError(
                    "File nahi likhi gayi — anumati " +
                        "ya jagah jaancho."
                )
                try {
                    java.io.FileOutputStream(ready)
                        .use { stream ->
                            stream.write(bytes)
                            stream.flush()
                            try {
                                stream.fd.sync()
                            } catch (ignored: Throwable) {
                            }
                        }
                    if (!ready.renameTo(canon)) {
                        ready.delete()
                        return fileError(
                            "File nahi likhi gayi — " +
                                "anumati ya jagah jaancho."
                        )
                    }
                } catch (failure: Throwable) {
                    try {
                        ready.delete()
                    } catch (ignored: Throwable) {
                    }
                    throw failure
                }
            }
            JSONObject().put("ok", true)
                .put("path", target.absolutePath)
                .put("size", target.length())
                .put("written", bytes.size)
        } catch (ignored: Throwable) {
            fileError(
                "File nahi likhi gayi — anumati " +
                    "ya jagah jaancho."
            )
        }
    }

    private fun fileDelete(
        json: JSONObject,
        target: File,
        alive: () -> Boolean = { true }
    ): JSONObject {
        val storage = safeRoot("storage")
        // Storage jad aur Android folder kabhi nahi —
        // ek galat maang poora phone saaf na kare.
        // §472: Download/Documents jad bhi waisi hi
        // surakshit — root=download,path="" par poora
        // Download ud jata tha.
        val protectedRoots = listOfNotNull(
            storage,
            storage?.let { File(it, "Android") },
            safeRoot("download"),
            safeRoot("documents")
        ).mapNotNull {
            try {
                it.canonicalPath
            } catch (ignored: Throwable) {
                null
            }
        }
        if (target.canonicalPath in protectedRoots) {
            return fileError("Yeh jagah mitayi nahi jayegi.")
        }
        if (!target.exists()) {
            return fileError("File/folder nahi mila.")
        }
        if (target.isDirectory &&
            !json.optBoolean("recursive")
        ) {
            val empty = target.list()?.isEmpty() ?: false
            if (!empty) {
                return fileError(
                    "Folder khaali nahi hai — andar " +
                        "samet mitana ho toh recursive " +
                        "sach karo."
                )
            }
        }
        var count = 0
        var failed = 0
        var skipped = 0
        // §474: recursive wipe gehre folder par
        // StackOverflow deta tha (aadha delete
        // peeche) aur listFiles poora folder ek
        // saath memory me lata tha — 20,000 seema
        // ginati par thi, array pehle ban jata
        // tha. Ab kataar (stack) se ghumo,
        // DirectoryStream ek-ek karke, seema
        // bandhi suchi ulta kram me mitao.
        // §472 niyam waisa hi: andar ki
        // chaabi-file/symlink nahi mitegi.
        val order = ArrayList<File>()
        val stack = ArrayList<Pair<File, Boolean>>()
        stack.add(target to true)
        while (stack.isNotEmpty()) {
            if (order.size + skipped > 20_000) break
            val (f, top) =
                stack.removeAt(stack.size - 1)
            if (!alive()) {
                failed++
                break
            }
            if (!top &&
                (SECRET_NAME.containsMatchIn(f.name) ||
                    StoreGuard.isSymlink(f))
            ) {
                skipped++
                continue
            }
            order.add(f)
            if (f.isDirectory &&
                !StoreGuard.isSymlink(f)
            ) {
                try {
                    java.nio.file.Files
                        .newDirectoryStream(f.toPath())
                        .use { stream ->
                            for (child in stream) {
                                if (order.size +
                                    stack.size > 20_000
                                ) {
                                    break
                                }
                                stack.add(
                                    child.toFile() to false
                                )
                            }
                        }
                } catch (ignored: Throwable) {
                    failed++
                }
            }
        }
        for (f in order.asReversed()) {
            if (!alive()) {
                failed++
                break
            }
            if (f.delete()) count++ else failed++
        }
        return if (!target.exists()) {
            JSONObject().put("ok", true)
                .put("path", target.absolutePath)
                .put("deleted", count)
        } else {
            fileError(
                "Poora nahi mita ($count mite, " +
                    "$failed bache, $skipped chaabi/" +
                    "link wale chhode) — anumati " +
                    "jaancho."
            ).put("deleted", count)
                .put("skipped", skipped)
        }
    }

    /**
     * APK install: system installer khulta hai,
     * aakhri tap user ka hi hoga — Android bina
     * tap install nahi deta, jawab imaandar hai.
     * Anumati (unknown apps) na ho toh wahi
     * settings khul jati hai.
     */
    private fun fileInstall(
        context: Context,
        target: File,
        alive: () -> Boolean = { true }
    ): JSONObject {
        if (!target.isFile ||
            !target.name.endsWith(".apk", true)
        ) {
            return fileError("APK file nahi mili.")
        }
        val canInstall = try {
            Build.VERSION.SDK_INT < 26 ||
                context.packageManager
                    .canRequestPackageInstalls()
        } catch (ignored: Throwable) {
            false
        }
        if (!canInstall) {
            try {
                context.startActivity(
                    Intent(
                        Settings
                            .ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse(
                            "package:" + context.packageName
                        )
                    ).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                )
            } catch (ignored: Throwable) {
            }
            return fileError(
                "Install anumati band hai — settings " +
                    "khol di hai, Kiwi ko anumati " +
                    "dekar phir bolo."
            ).put("needs_user_tap", true)
        }
        // §474: copy par na aakar seema thi, na
        // jagah jaanch, na beech me alive jaanch —
        // bada APK disk bhar deta tha, caller kat
        // jaye toh bhi copy poori hoti thi, aur
        // har install ki copy cache me jama hoti
        // thi (Kiwi APK ~500MB, hafte me kai GB).
        // Update wala hi hisaab: 1.2GB chhat,
        // jagah pehle, tukdo me copy har tukde
        // par alive jaanch, purani copy sirf
        // sabse nayi ek bachegi.
        val apkSize = target.length()
        if (apkSize > 1_200_000_000L) {
            return fileError("APK bahut bada hai.")
        }
        return try {
            // Installer ko sirf cache/install ki copy
            // milegi (ApkProvider, read-only).
            val dir = File(context.cacheDir, "install")
            dir.mkdirs()
            if (dir.usableSpace in 1 until
                apkSize + 16_000_000L
            ) {
                return fileError(
                    "Phone me jagah kam hai — " +
                        "kuch jagah khaali karo."
                )
            }
            try {
                val old = dir.listFiles()
                    ?.filter {
                        it.isFile &&
                            it.name.endsWith(".apk", true)
                    }
                    ?.sortedByDescending {
                        it.lastModified()
                    }
                    ?: emptyList()
                old.drop(1).forEach { it.delete() }
            } catch (ignored: Throwable) {
            }
            // §471: asal naam me jagah/koshthak/badi
            // .APK ho toh ApkProvider copy dene se
            // mana kar deta tha — installer khulta
            // tha par file nahi milti thi, jawab
            // phir bhi ok. Copy ka naam hamesha
            // saaf aakar ka rakho.
            val copy = File(
                dir,
                "install-" + java.util.UUID.randomUUID() +
                    ".apk"
            )
            var copied = 0L
            var copyOk = true
            target.inputStream().use { input ->
                copy.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!alive()) {
                            copyOk = false
                            break
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > 1_200_000_000L) {
                            copyOk = false
                            break
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!copyOk || !alive()) {
                copy.delete()
                return fileError(
                    if (alive()) {
                        "APK bahut bada hai."
                    } else {
                        "Darwaza band ho gaya."
                    }
                )
            }
            val uri = Uri.parse(
                "content://" + context.packageName +
                    ".apk/" + Uri.encode(copy.name)
            )
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(
                        uri,
                        "application/vnd.android" +
                            ".package-archive"
                    )
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
            )
            JSONObject().put("ok", true)
                .put("path", target.absolutePath)
                .put("needs_user_tap", true)
                .put(
                    "note",
                    "Installer khul gaya — Install " +
                        "dabana user ka kaam hai."
                )
        } catch (ignored: Throwable) {
            fileError("Installer nahi khula.")
        }
    }

    @Volatile
    private var updateState: String = "idle"

    /**
     * Kiwi update: GitHub latest release ka APK
     * peeche Download/Kiwi-update.apk me utarta
     * hai; haalat update_status se, fir install
     * action se installer (user tap). Download
     * lamba hai isliye maang turant laut ti hai.
     */
    private fun startUpdate(
        context: Context,
        epoch: Long = -1L
    ): JSONObject {
        synchronized(this) {
            if (updateState == "downloading") {
                return JSONObject().put("ok", true)
                    .put("state", updateState)
                    .put("note", "Update pehle se utar raha hai.")
            }
            updateState = "downloading"
        }
        val app = context.applicationContext
        Thread {
            try {
                val api = java.net.URL(
                    "https://api.github.com/repos/" +
                        "radhesolanki319-pixel/" +
                        "original-assistant-app/" +
                        "releases/latest"
                )
                val conn = api.openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.setRequestProperty(
                    "Accept", "application/vnd.github+json"
                )
                conn.setRequestProperty(
                    "User-Agent", "KiwiDoor/1.0"
                )
                // §473: API jawab bandha hua — bina
                // seema readBytes() bade/kharab jawab
                // par memory bhar deta tha.
                val body = conn.inputStream.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16_384)
                    // §476: kul deadline bhi — sirf
                    // per-read timeout par slow-drip
                    // jawab thread + "downloading"
                    // haalat hamesha atka sakta tha.
                    val apiDeadline =
                        System.currentTimeMillis() +
                            60_000L
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        if (System.currentTimeMillis() >
                            apiDeadline
                        ) {
                            throw java.io.IOException(
                                "api-too-slow"
                            )
                        }
                        buf.write(chunk, 0, n)
                        if (buf.size() > 1_000_000) {
                            throw java.io.IOException(
                                "api-too-big"
                            )
                        }
                    }
                    String(
                        buf.toByteArray(),
                        StandardCharsets.UTF_8
                    )
                }
                if (jsonTooDeep(body)) {
                    throw java.io.IOException(
                        "api-teh"
                    )
                }
                val assets = JSONObject(body)
                    .optJSONArray("assets")
                var apkUrl = ""
                var apkSize = -1L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i)
                            ?: continue
                        if (a.optString("name")
                                .endsWith(".apk", true)
                        ) {
                            apkUrl = a.optString(
                                "browser_download_url"
                            )
                            apkSize = a.optLong("size", -1L)
                            break
                        }
                    }
                }
                if (!apkUrl.startsWith("https://")) {
                    updateState = "failed:no-apk"
                    return@Thread
                }
                val dest = File(
                    Environment
                        .getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        ),
                    "Kiwi-update.apk"
                )
                dest.parentFile?.mkdirs()
                // §473: tmp ka pakka naam user ki usi
                // naam wali file kuchal/mita deta tha;
                // download bina byte-seema aur bina kul
                // samay-seema tha — bada asset storage
                // bhar deta, dheema-drip server update
                // ko hamesha "downloading" par atka
                // deta (agla update kabhi shuru hi
                // nahi). Ab andaza-na-lage tmp naam,
                // asset size (+slack) ya 1.2GB chhat,
                // 30 minute kul seema, jagah pehle
                // jaanchi hui.
                // §476: 1.2GB chhat har haal me —
                // pehle size report hone par asset
                // apni chhat khud tay kar deta tha
                // (bada/compromised asset Download
                // me saari khaali jagah bhar sakta
                // tha).
                if (apkSize > 1_200_000_000L) {
                    updateState = "failed:too-big"
                    return@Thread
                }
                val byteCap = if (apkSize > 0L) {
                    minOf(
                        apkSize + 1_000_000L,
                        1_200_000_000L
                    )
                } else {
                    1_200_000_000L
                }
                val usable = try {
                    dest.parentFile?.usableSpace ?: -1L
                } catch (ignored: Throwable) {
                    -1L
                }
                if (usable in 1 until byteCap) {
                    updateState = "failed:space"
                    return@Thread
                }
                var tmp: File? = null
                for (n in 0 until 100) {
                    val candidate = File(
                        dest.parentFile,
                        ".jenna-tmp-update-" +
                            java.util.UUID.randomUUID() +
                            ".tmp"
                    )
                    if (candidate.createNewFile()) {
                        tmp = candidate
                        break
                    }
                }
                val tmpFile = tmp ?: run {
                    updateState = "failed:tmp"
                    return@Thread
                }
                val dl = java.net.URL(apkUrl)
                    .openConnection()
                    as java.net.HttpURLConnection
                dl.connectTimeout = 15_000
                dl.readTimeout = 60_000
                dl.setRequestProperty(
                    "User-Agent", "KiwiDoor/1.0"
                )
                try {
                    dl.inputStream.use { input ->
                        tmpFile.outputStream().use { out ->
                            val chunk = ByteArray(65_536)
                            var total = 0L
                            val deadline =
                                System.currentTimeMillis() +
                                    30 * 60_000L
                            while (true) {
                                val n = input.read(chunk)
                                if (n < 0) break
                                total += n
                                if (total > byteCap ||
                                    System.currentTimeMillis() >
                                    deadline
                                ) {
                                    throw java.io.IOException(
                                        "update-too-big-or-slow"
                                    )
                                }
                                out.write(chunk, 0, n)
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    try {
                        tmpFile.delete()
                    } catch (ignored: Throwable) {
                    }
                    throw failure
                }
                if (tmpFile.length() < 100_000L) {
                    tmpFile.delete()
                    updateState = "failed:small"
                    return@Thread
                }
                // §472: revoke ke baad update dest
                // nahi badlega.
                if (epoch >= 0L && epoch != doorEpoch) {
                    tmpFile.delete()
                    updateState = "failed:revoked"
                    return@Thread
                }
                // §473: pehle dest mita kar rename
                // hota tha — rename fail toh purana
                // achha APK bhi gaya. Ab atomic
                // badlav, fail par dest achhuta aur
                // tmp saaf.
                val moved = try {
                    java.nio.file.Files.move(
                        tmpFile.toPath(), dest.toPath(),
                        java.nio.file.StandardCopyOption
                            .REPLACE_EXISTING
                    )
                    true
                } catch (ignored: Throwable) {
                    tmpFile.renameTo(dest)
                }
                if (!moved) {
                    try {
                        tmpFile.delete()
                    } catch (ignored: Throwable) {
                    }
                }
                updateState = if (moved) {
                    "ready:" + dest.absolutePath
                } else {
                    "failed:rename"
                }
            } catch (ignored: Throwable) {
                updateState = "failed:network"
            }
        }.apply {
            isDaemon = true
            // §476: thread start fail ho toh
            // "downloading" restart tak atka
            // rehta tha, agla update kabhi
            // shuru hi nahi hota tha.
            try {
                start()
            } catch (ignored: Throwable) {
                updateState = "failed:thread"
            }
        }
        return JSONObject()
            .put("ok", updateState == "downloading")
            .put("state", updateState)
            .put(
                "note",
                if (updateState == "downloading") {
                    "Naya APK peeche utar raha hai — " +
                        "update_status se dekho, " +
                        "taiyaar ho toh install bolo."
                } else {
                    "Update shuru nahi ho paya — " +
                        "dobara koshish karo."
                }
            )
    }

    private fun updateStatus(context: Context): JSONObject {
        val dest = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            ),
            "Kiwi-update.apk"
        )
        return JSONObject().put("ok", true)
            .put("state", updateState)
            .put("apk_path", dest.absolutePath)
            .put(
                "apk_size",
                if (dest.isFile) dest.length() else 0L
            )
            .put("needs_user_tap", true)
    }

    /**
     * Kiwi ko message bhejo, jawab lo — peeche se
     * Kiwi is body ko chalaye. as_kiwi=true ho toh
     * text seedha Kiwi ke jawab ke roop me chat
     * bulbule me lag jata hai, dimag setup ho ya na
     * ho, screen saamne khule bina.
     */
    private fun message(
        context: Context,
        body: String,
        remoteKey: String,
        epoch: Long,
        deadlineMs: Long,
        isCancelled: () -> Boolean = { false }
    ): JSONObject {
        val text = try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            JSONObject(body).optString("text").trim()
        } catch (ignored: Throwable) {
            ""
        }
        if (text.isBlank()) {
            return JSONObject().put("ok", false)
                .put("error", "Message khaali hai.")
        }
        if (text.length > 32_000) {
            // Chup-chaap kaat kar aadha kaam karwana
            // jhoothi haan jaisa hai — saaf mana karo.
            return JSONObject().put("ok", false).put(
                "error",
                "Message bahut lamba hai (32,000 akshar " +
                    "se zyada) — chhota karke bhejo, " +
                    "kaata hua hissa chalaya nahi gaya."
            )
        }
        val asKiwi = try {
            val parsed = JSONObject(body)
            parsed.optBoolean("as_kiwi", false) ||
                parsed.optString("mode").trim()
                    .lowercase() == "kiwi"
        } catch (ignored: Throwable) {
            false
        }
        val app = AssistantApp.from(context)
        if (asKiwi) {
            val saved = try {
                runBlocking {
                    val sessionId =
                        app.sessions.currentSessionId()
                    app.sessions.saveMessage(
                        sessionId, "assistant", text
                    )
                }
            } catch (ignored: Throwable) {
                false
            }
            return if (saved) {
                JSONObject().put("ok", true)
                    .put(
                        "result",
                        "Kiwi ka message chat me lag " +
                            "gaya, screen nahi khula."
                    )
            } else {
                JSONObject().put("ok", false)
                    .put(
                        "error",
                        "Kiwi ka message chat me nahi " +
                            "lag paya."
                    )
            }
        }
        var kata = false
        var revoked = false
        var clientGone = false
        val answer = try {
            // Relay par Muse ka intezaar 280s hai —
            // usse lamba turn jawab kho deta tha aur
            // retry par dohra kaam hota tha. Relay
            // raaste par seema 240s, seedha darwaza 600s.
            val seemaMs = cappedBudgetMs(
                deadlineMs,
                if (remoteKey == "relay") {
                    240_000L
                } else {
                    10 * 60_000L
                }
            )
            runBlocking {
                withTimeoutOrNull(seemaMs) {
                    coroutineScope {
                        // storedLabel lazmi: Muse ki
                        // hidayat user ke bulbule bankar
                        // chat me na ghuse, sirf chhota
                        // note bache (cron/Telegram wala
                        // hi niyam).
                        val turn = async {
                            app.agent.reply(
                                text,
                                origin = com.radhe.assistant.agent.TurnOrigin.MUSE,
                                storedLabel =
                                    "🔌 Muse Connection se: " +
                                        text.take(80)
                            ) { }
                        }
                        // Darwaza band / chaabi badlav
                        // beech me ho toh turn turant
                        // kata — purani chaabi ka kaam
                        // band darwaze ke baad pura na ho.
                        while (!turn.isCompleted) {
                            if (epoch != doorEpoch) {
                                revoked = true
                                turn.cancel()
                                break
                            }
                            // Caller kat gaya (seedha
                            // socket EOF / relay cancel
                            // khabar): turn wahi ruke,
                            // mare jawab par kaam aage
                            // nahi badhega.
                            if (isCancelled()) {
                                clientGone = true
                                turn.cancel()
                                break
                            }
                            delay(400L)
                        }
                        if (revoked || clientGone) {
                            null
                        } else {
                            turn.await()
                        }
                    }
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            // User beech me chat kare toh peeche wala
            // turn katna aam baat hai, crash nahi.
            kata = true
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "MuseDoor.message", error)
            null
        }
        return if (answer == null) {
            JSONObject().put("ok", false)
                // Turn ke andar tool ke side-effect ho
                // chuke ho sakte hain — retry dohra kaam
                // karega, haal anjaan saaf bolo.
                .put("outcome_unknown", true)
                .put(
                    "error",
                    when {
                        revoked ->
                            "Darwaza band ho gaya ya " +
                                "chaabi badal gayi, kaam " +
                                "beech me rok diya."
                        clientGone ->
                            "Caller kat gaya, kaam beech " +
                                "me rok diya — kuch kaam " +
                                "ho chuka ho sakta hai, " +
                                "bina jaanche phir mat bhejo."
                        kata ->
                            "Chat chal rahi thi, isliye " +
                                "yeh kaam kata. Beech me " +
                                "kuch kaam ho chuka ho " +
                                "sakta hai — bina jaanche " +
                                "phir mat bhejo."
                        else ->
                        "Kiwi ka jawab samay par nahi aaya."
                    }
                )
        } else {
            JSONObject().put("ok", true).put("answer", answer)
        }
    }

    private fun authLocked(key: String): Boolean = synchronized(authFails) {
        val entry = authFails[key] ?: return false
        entry.first >= 10 &&
            System.currentTimeMillis() - entry.second < 5 * 60_000L
    }

    private fun noteAuthFail(key: String) {
        synchronized(authFails) {
            val now = System.currentTimeMillis()
            val old = authFails[key]
            val count = if (old != null &&
                now - old.second < 5 * 60_000L
            ) {
                old.first + 1
            } else {
                1
            }
            authFails[key] = count to now
            // §399: poora map saaf karne se 65 alias
            // lockout ginati dho dete the — sirf sabse
            // purana nikalo.
            while (authFails.size > 64) {
                val oldest = authFails.entries
                    .minByOrNull { it.value.second }?.key
                    ?: break
                authFails.remove(oldest)
            }
        }
    }

    private fun tokenMatches(authorization: String, token: String): Boolean {
        if (token.isEmpty()) return false
        val split = authorization.indexOf(' ')
        if (split <= 0) return false
        if (!authorization.substring(0, split)
                .equals("Bearer", ignoreCase = true)
        ) {
            return false
        }
        val given = authorization.substring(split + 1).trim()
        return java.security.MessageDigest.isEqual(
            given.toByteArray(StandardCharsets.UTF_8),
            token.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun armTimeout(client: Socket, deadlineMs: Long) {
        val left = deadlineMs - System.currentTimeMillis()
        if (left <= 0) throw IllegalStateException("dheere")
        client.soTimeout = left.coerceAtMost(30_000L).toInt().coerceAtLeast(1)
    }

    private fun readLine(
        input: BufferedInputStream,
        client: Socket,
        deadlineMs: Long
    ): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            armTimeout(client, deadlineMs)
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                bytes.write(b)
                if (bytes.size() > 8192) return null
            }
        }
        return bytes.toString("UTF-8")
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    private fun respond(client: Socket, code: Int, json: String) {
        // Likhai ki seema: jawab padhna band kar dene
        // wala client slot hamesha nahi rokega
        // (soTimeout likhai par nahi lagta). 60s me
        // likhai na khatm ho toh socket band.
        val likhaiKhatm =
            java.util.concurrent.atomic.AtomicBoolean(false)
        // Watchdog ka reference rakho: jawab khatm
        // hote hi interrupt, warna har jawab ke peeche
        // 60s sone wala thread latka rehta tha aur tez
        // bina-chaabi maangon par thread jama hokar
        // OOM kar sakte the (GatewayServer wala niyam).
        var watchdog: Thread? = null
        try {
            watchdog = Thread {
                try {
                    Thread.sleep(60_000L)
                    if (!likhaiKhatm.get()) {
                        try { client.close() } catch (ignored: Throwable) {}
                    }
                } catch (ignored: Throwable) {
                }
            }.apply { isDaemon = true; start() }
        } catch (ignored: Throwable) {
        }
        try {
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            val reason = when (code) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                413 -> "Payload Too Large"
                429 -> "Too Many Requests"
                500 -> "Internal Server Error"
                503 -> "Service Unavailable"
                else -> "OK"
            }
            val head = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = client.getOutputStream()
            out.write(head.toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (ignored: Throwable) {
        } finally {
            likhaiKhatm.set(true)
            try { watchdog?.interrupt() } catch (ignored: Throwable) {}
        }
    }

    /**
     * Socket EOF rakhwala (GatewayServer wala
     * niyam): body padhne ke baad client kat
     * jaye toh nishan lagta hai, chalta kaam
     * stillValid/message-poll se rukta hai.
     * Request ke baad aaya kachra seema tak
     * phenka jata hai; seema paar ho toh bhi
     * kata mana jayega.
     */
    private class DisconnectWatch(
        private val client: Socket,
        private val input: BufferedInputStream
    ) {
        val disconnected =
            java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        private var stopped = false

        fun start() {
            try {
                Thread {
                    var extra = 0
                    while (!stopped) {
                        try {
                            client.soTimeout = 1_000
                            val buf = ByteArray(8192)
                            val n = input.read(buf)
                            if (n < 0) {
                                if (!stopped) {
                                    disconnected.set(true)
                                }
                                return@Thread
                            }
                            extra += n
                            if (extra > 65_536) {
                                disconnected.set(true)
                                return@Thread
                            }
                        } catch (
                            timeout: java.net.SocketTimeoutException
                        ) {
                            // Client zinda hai, phir jaancho.
                        } catch (ignored: Throwable) {
                            if (!stopped) {
                                disconnected.set(true)
                            }
                            return@Thread
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "door-disconnect-watch"
                    start()
                }
            } catch (ignored: Throwable) {
                // Rakhwala na uthe toh purana bartav:
                // kaam pura hoga, jawab likhai par
                // kataav pakda jayega.
            }
        }

        fun stop() {
            stopped = true
        }
    }

    private val MUSIC_ACTIONS = setOf(
        "now_playing", "play", "pause", "toggle",
        "next", "previous", "play_named", "queue",
        "scan_library",
        "open_lark"
    )
    private val SCREEN_ACTIONS = setOf(
        "read", "tap_text", "tap_xy", "type", "scroll",
        "global", "vision_frame"
    )
    private val SCREEN_GLOBAL_ACTIONS = setOf(
        "back", "home", "recents", "notifications"
    )
    private val SECRET_NAME = Regex(
        "(?i)(key|token|secret|password|passwd|credential" +
            // §483: passphrase/seed-phrase/mnemonic
            // pehle darwaze se khule the — seed shabd
            // saade shabd hain, content-scrub bhi
            // nahi pakadta. BackupTools wali suchi.
            "|passphrase|passcode|mnemonic" +
            "|seed[-_ ]?phrase|recovery[-_ ]?phrase" +
            "|\\.env|keystore|auth\\." +
            // §473: asal keystore file ke aam naam
            // (release.jks, upload.p12...) "keystore"
            // shabd bina aate hain — BackupTools wali
            // hi suchi, warna chaabi download/delete
            // ho jati thi. §483: peeche backup
            // pratyay (release.jks.bak) bhi band.
            "|\\.(jks|p12|pfx|p8|ppk|kdbx|keystore|pem|key|cer|asc|gpg|age)" +
            "(\\.(bak|old|orig|tmp|copy|save|swp)|~)?$" +
            "|cookie|session\\.|id_rsa|id_ed25519" +
            "|^pass\\.|^env\\.)"
    )
    private const val MAX_BODY = 200_000L
    private const val MAX_FILE_BYTES = 200_000L
    // Ek tukda: relay body 200KB hai, base64 phula
    // kar bhi andar rahe.
    private const val MAX_CHUNK_BYTES = 120_000
    private val slots = java.util.concurrent.Semaphore(16)
    // Pre-auth (chaabi jaanch se pehle) per-IP ginati.
    private val preAuthByIp = mutableMapOf<String, Int>()
    private val workGate = java.util.concurrent.Semaphore(4)
    private val messageGate = java.util.concurrent.Semaphore(1)
}
