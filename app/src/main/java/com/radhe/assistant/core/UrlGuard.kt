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
            !uri.host.isNullOrBlank() && uri.userInfo == null
        ) {
            uri
        } else {
            null
        }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Host ghar/local network ka hai kya — naam resolve karke.
     * Resolve hi na ho toh surakshit taraf: private maano.
     */
    fun isPrivateHost(host: String): Boolean = try {
        val lower = host.lowercase(Locale.US).trimEnd('.')
        if (lower == "localhost" || lower.endsWith(".local") ||
            lower.endsWith(".internal") || lower.endsWith(".home")
        ) {
            true
        } else {
            val addresses = InetAddress.getAllByName(host)
            addresses.isEmpty() || addresses.any { isPrivateAddress(it) }
        }
    } catch (ignored: Throwable) {
        true
    }

    fun isPrivateAddress(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress || address.isAnyLocalAddress ||
            address.isMulticastAddress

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
        if (lower == "localhost" || lower.endsWith(".local") ||
            lower.endsWith(".internal") || lower.endsWith(".home")
        ) {
            return true
        }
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
     * Plugin ke liye DNS jaal: sirf asal localhost chhuta
     * hai (http loopback wala raasta), baaki har private
     * judav band — naam pehle public, judte samay private
     * (rebinding) ho toh bhi connection nahi banega.
     */
    val pluginDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase(Locale.US).trimEnd('.')
            if (lower == "localhost") return Dns.SYSTEM.lookup(hostname)
            if (lower.endsWith(".local") ||
                lower.endsWith(".internal") ||
                lower.endsWith(".home")
            ) {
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
     * OkHttp ke liye DNS jaal: naam pehle public nikle aur
     * judte samay private ho jaye (DNS rebinding) toh bhi
     * connection nahi banega — jaanch asal judav par hoti hai.
     */
    val publicOnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase(Locale.US).trimEnd('.')
            if (lower == "localhost" || lower.endsWith(".local") ||
                lower.endsWith(".internal") || lower.endsWith(".home")
            ) {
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
