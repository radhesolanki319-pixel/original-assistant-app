package com.radhe.assistant.core

import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import okhttp3.Dns

/**
 * Bahari pate ki suraksha jaanch — ek jagah, sab raasto ke liye.
 *
 * Web se aaya pata (khoj natija, page ka link, plugin ghoshna)
 * agent ko phone ke andar ya ghar ke network tak nahi le jana
 * chahiye: apna gateway (127.0.0.1:8643), router, ya koi local
 * seva web_fetch/plugin ke raaste se nahi khulegi. User ke apne
 * chune raaste (Settings ka provider pata, dikhai dene wala
 * browser) is jaanch se bahar hain — wahan chunav user ka hai.
 */
object UrlGuard {

    /** Pata http/https hai, host hai, aur userinfo ka jaal nahi. */
    fun parseHttp(url: String): URI? = try {
        val uri = URI(url.trim())
        val scheme = uri.scheme?.lowercase(Locale.US)
        if ((scheme == "http" || scheme == "https") &&
            !uri.host.isNullOrBlank() && uri.userInfo == null &&
            // Hadd-bada port wala pata "public" bankar
            // nikal jata tha, judav par hi girta tha.
            (uri.port == -1 || uri.port in 1..65535)
        ) {
            uri
        } else {
            null
        }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Pata http hai aur host bahar ka hai kya (§483,
     * JennaTools se yaha aaya taaki MCP bhi wahi
     * jaal use kare). http sirf asal local pate par
     * chalega: localhost, .local naam, ya private
     * IP ka seedha number wala roop. Naam resolve
     * karke nahi jaanchte — bahar ka naam kal ko
     * private pate par ghum sakta hai (rebinding).
     * Samajh na aaye toh bahar ka maano.
     */
    fun isPlainHttpPublic(base: String): Boolean {
        val parsed = try {
            URI(base.trim())
        } catch (ignored: Throwable) {
            return false
        }
        if (!parsed.scheme.equals("http", ignoreCase = true)) {
            return false
        }
        val host = parsed.host?.lowercase(Locale.US)
            ?.trimEnd('.').orEmpty()
        if (host.isBlank()) return true
        if (host == "localhost" || host.endsWith(".local")) {
            return false
        }
        val isIpLiteral = host.matches(
            Regex("[0-9]+(\\.[0-9]+){3}")
        ) || host.contains(":")
        if (!isIpLiteral) return true
        return try {
            !isPrivateAddress(
                InetAddress.getByName(host)
            )
        } catch (ignored: Throwable) {
            true
        }
    }

    /**
     * Host ghar/local network ka hai kya — naam resolve karke.
     * Resolve hi na ho toh surakshit taraf: private maano.
     */
    fun isPrivateHost(host: String): Boolean = try {
        val lower = host.lowercase(Locale.US).trimEnd('.')
            .removeSurrounding("[", "]")
        if (lower == "localhost" || lower.endsWith(".localhost") ||
            lower.endsWith(".local") ||
            lower.endsWith(".internal") || lower.endsWith(".home") ||
            // Uljha ank-pata (0x7f000001, 127.1) browser
            // loopback bana deta hai — DNS bharose mat chhodo
            // (isLiteralPrivateHost wala hi niyam).
            isObfuscatedNumericHost(lower)
        ) {
            true
        } else {
            val addresses = InetAddress.getAllByName(lower)
            addresses.isEmpty() || addresses.any { isPrivateAddress(it) }
        }
    } catch (ignored: Throwable) {
        true
    }

    /**
     * Naam asal me local pate par resolve hota hai kya.
     * Resolve fail = false (anjaan ko private kehna
     * browser_open jaise user-chune raaste ko offline
     * me band kar deta); judav par asal jaanch phir
     * hoti hai. DNS-rebinding wala naam (public naam,
     * local pata) yahi pakadta hai.
     */
    fun resolvesToPrivate(host: String): Boolean = try {
        val lower = host.lowercase(Locale.US).trimEnd('.')
            .removeSurrounding("[", "]")
        if (isLiteralPrivateHost(lower)) {
            true
        } else {
            InetAddress.getAllByName(lower)
                .any { isPrivateAddress(it) }
        }
    } catch (ignored: Throwable) {
        false
    }

    fun isPrivateAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress || address.isAnyLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        // Java/Android ke taiyaar jaanch kuch asal private
        // hisse chhod dete hain (JDK par jaancha: fd00::1,
        // 100.64.0.1 sab par paancho jaanch false aayi) —
        // isliye byte-dar-byte CIDR jaanch bhi hai. ULA
        // (fc00::/7, ghar ke router ka pata) aur CGNAT
        // (100.64/10, Tailscale/ISP ke peeche ke device)
        // web_fetch/download/plugin se khul sakte the.
        val bytes = address.address
        val b = IntArray(bytes.size) { bytes[it].toInt() and 0xFF }
        if (b.size == 4) return isPrivateV4(b, 0)
        if (b.size != 16) return true
        // IPv4-mapped (::ffff:a.b.c.d) — kuch raasto par
        // 16-byte roop me hi rehta hai, andar wala v4 jaancho.
        if (b.take(10).all { it == 0 } && b[10] == 0xFF && b[11] == 0xFF) {
            return isPrivateV4(b, 12)
        }
        // IPv4-compatible (::a.b.c.d, jaise ::7f00:1 =
        // 127.0.0.1) aur IPv4-translated (::ffff:0:a.b.c.d)
        // par Java ki saari jaanch false aati hai (JDK par
        // naapa) — pehle yeh roop private pehchane hi nahi
        // jate the: browser_open ke dabbe me LOCAL chetaavni
        // nahi aati thi aur naam-judav (rebinding) me bhi
        // yahi pata nikal jata tha. Andar wala v4 jaancho.
        if (b.take(12).all { it == 0 }) {
            return isPrivateV4(b, 12)
        }
        if (b.take(8).all { it == 0 } && b[8] == 0xFF &&
            b[9] == 0xFF && b[10] == 0 && b[11] == 0
        ) {
            return isPrivateV4(b, 12)
        }
        // 64:ff9b:1::/48 local-use NAT64 — andar ghusa v4
        // local seva tak ja sakta hai, aam web ke liye nahi.
        if (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF &&
            b[3] == 0x9B && b[4] == 0 && b[5] == 1
        ) {
            return true
        }
        if (b[0] and 0xFE == 0xFC) return true // fc00::/7 ULA
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D &&
            b[3] == 0xB8
        ) {
            return true // 2001:db8::/32 dastavezi, asal nahi
        }
        // 64:ff9b::/96 NAT64 — andar ghusa v4 private ho
        // sakta hai; aam web pate ke liye iski zaroorat nahi.
        if (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF &&
            b[3] == 0x9B && b.drop(4).take(8).all { it == 0 }
        ) {
            return true
        }
        return false
    }

    private fun isPrivateV4(b: IntArray, at: Int): Boolean {
        val a = b[at]
        val c = b[at + 1]
        // Saare private hisse yahi likhe hain: seedhe v4 par
        // Java ki jaanch (loopback/site/link-local) kuch
        // hisse pehle pakad leti hai, par IPv6 ke andar
        // ghuse v4 (mapped/compatible/translated) par woh
        // jaanch false aati hai — pehle 127/10/172.16/
        // 192.168/169.254 wale ghuse pate nikal jate the.
        return a == 0 || // 0.0.0.0/8 "is network"
            a == 10 || // 10/8 private
            a == 127 || // 127/8 loopback
            (a == 172 && c in 16..31) || // 172.16/12 private
            (a == 192 && c == 168) || // 192.168/16 private
            (a == 169 && c == 254) || // 169.254/16 link-local
            (a == 100 && c in 64..127) || // 100.64/10 CGNAT
            (a == 192 && c == 0 && b[at + 2] == 0) || // 192.0.0/24
            (a == 192 && c == 0 && b[at + 2] == 2) || // TEST-NET-1
            (a == 198 && (c == 18 || c == 19)) || // 198.18/15
            (a == 198 && c == 51 && b[at + 2] == 100) || // TEST-NET-2
            (a == 203 && c == 0 && b[at + 2] == 113) || // TEST-NET-3
            a in 224..239 || // 224/4 multicast (ghuse v4 par Java jaanch false)
            a >= 240 // 240/4 rakha hua (broadcast samet)
    }

    /** Sirf aam internet ka http/https pata chalega. */
    fun isPublicHttpUrl(url: String): Boolean {
        val uri = parseHttp(url) ?: return false
        val host = uri.host ?: return false
        return !isPrivateHost(host)
    }

    /**
     * Plugin ka pata: https kahin bhi, http sirf phone ke andar
     * ke asal loopback par. Prefix jaanch nahi — host ki poori
     * pehchan, taaki "127.0.0.1.evil.com" ya
     * "127.0.0.1@evil.com" jaise pate nikal na jayein.
     */
    fun isPluginUrlAllowed(url: String): Boolean {
        val uri = parseHttp(url) ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')
            ?: return false
        // https bhi ghar/local network par nahi jayega —
        // pehle https://192.168.x.x ya https://127.0.0.1
        // seedha nikal jata tha. Naam wala pata judav par
        // pluginDns se jaancha jata hai (rebinding jaal).
        if (scheme == "https") return !isLiteralPrivateHost(host)
        return host == "127.0.0.1" || host == "localhost" ||
            host == "::1"
    }

    /**
     * Host bina DNS ke hi local/private hai kya — local naam
     * ya seedha IP pata. Naam resolve nahi karte (suchi
     * padhne par network nahi lagna chahiye); naam wala
     * jaal judav par DNS se band hota hai.
     */
    fun isLiteralPrivateHost(host: String): Boolean {
        val lower = host.lowercase(Locale.US).trimEnd('.')
            .removeSurrounding("[", "]")
        if (lower == "localhost" || lower.endsWith(".localhost") ||
            lower.endsWith(".local") ||
            lower.endsWith(".internal") || lower.endsWith(".home")
        ) {
            return true
        }
        // Uljha ank-pata (0x7f000001, 2130706433, 0177.0.0.1,
        // 127.1): Chromium inhe 127.0.0.1 bana deta hai par
        // InetAddress nahi — pehle yeh "private nahi" nikal
        // jate the aur anumati dabbe me asal manzil chhupti
        // thi. Saaf chaar-hisso wala pata hi aam hai; baaki
        // ank-roop surakshit taraf: private maano.
        if (isObfuscatedNumericHost(lower)) return true
        val isIpLiteral = lower.contains(':') ||
            lower.matches(Regex("[0-9.]+"))
        if (!isIpLiteral) return false
        return try {
            isPrivateAddress(InetAddress.getByName(lower))
        } catch (ignored: Throwable) {
            true
        }
    }

    /**
     * Host ank me uljha IP roop hai kya — hex (0x…), akela
     * bada ank, aage-shunya (octal) hisse, ya chaar se kam
     * hisse. Saaf "a.b.c.d" (har hissa 0-255, aage shunya
     * nahi) uljha nahi hai. Naam wala host (akshar) bhi nahi.
     */
    fun isObfuscatedNumericHost(host: String): Boolean {
        val lower = host.lowercase(Locale.US).trimEnd('.')
            .removeSurrounding("[", "]")
        if (lower.contains(':')) return false
        val parts = lower.split('.')
        if (parts.any { it.isEmpty() }) return false
        val numeric = parts.all {
            it.matches(Regex("0[xX][0-9a-fA-F]+")) ||
                it.matches(Regex("[0-9]+"))
        }
        if (!numeric) return false
        if (parts.size != 4) return true
        return parts.any {
            it.startsWith("0x") || it.startsWith("0X") ||
                (it.length > 1 && it.startsWith("0")) ||
                (it.toIntOrNull() ?: 999) > 255
        }
    }

    /**
     * Plugin ke liye DNS jaal: sirf asal localhost chhuta
     * hai (http loopback wala raasta), baaki har private
     * judav band — naam pehle public, judte samay private
     * (rebinding) ho toh bhi connection nahi banega.
     */
    val pluginDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase(Locale.US)
                .trimEnd('.').removeSurrounding("[", "]")
            if (lower == "localhost") return Dns.SYSTEM.lookup(hostname)
            if (lower.endsWith(".localhost") ||
                lower.endsWith(".local") ||
                lower.endsWith(".internal") ||
                lower.endsWith(".home")
            ) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            if (isObfuscatedNumericHost(lower)) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() ||
                addresses.any { isPrivateAddress(it) }
            ) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            return addresses
        }
    }

    /**
     * MCP server ke liye DNS jaal. User ne anumati dabbe me
     * jo pata dekha, wahi chalega: pata khud dikhai dene
     * wala local ho (192.168.x.x, router.local, localhost)
     * toh woh user ka chuna ghar ka server hai, chalega.
     * Par public lagne wala naam judte samay private pate
     * par ghum jaye (DNS rebinding) toh token/args ghar ke
     * network ki kisi seva tak nahi jayenge.
     */
    fun dnsForApprovedUrl(url: String): Dns {
        val approvedHost = parseHttp(url)?.host
            ?.lowercase(Locale.US)?.trimEnd('.')
            ?.removeSurrounding("[", "]").orEmpty()
        val visiblyLocal = approvedHost.isNotEmpty() &&
            isLiteralPrivateHost(approvedHost)
        return object : Dns {
            override fun lookup(
                hostname: String
            ): List<InetAddress> {
                val lower = hostname.lowercase(Locale.US)
                    .trimEnd('.')
                    .removeSurrounding("[", "]")
                if (visiblyLocal && lower == approvedHost) {
                    return Dns.SYSTEM.lookup(hostname)
                }
                return publicOnlyDns.lookup(hostname)
            }
        }
    }

    /**
     * OkHttp ke liye DNS jaal: naam pehle public nikle aur
     * judte samay private ho jaye (DNS rebinding) toh bhi
     * connection nahi banega — jaanch asal judav par hoti hai.
     */
    val publicOnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase(Locale.US)
                .trimEnd('.').removeSurrounding("[", "]")
            if (lower == "localhost" || lower.endsWith(".localhost") ||
                lower.endsWith(".local") ||
                lower.endsWith(".internal") || lower.endsWith(".home")
            ) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            if (isObfuscatedNumericHost(lower)) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() ||
                addresses.any { isPrivateAddress(it) }
            ) {
                throw UnknownHostException(
                    "Local pata band hai: $hostname"
                )
            }
            return addresses
        }
    }
}
