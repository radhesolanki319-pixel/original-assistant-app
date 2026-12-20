package com.radhe.assistant.core

/**
 * Dikhane wala pata: query/fragment ke mulya mite hue,
 * naam bache hue, aur raaste (path) ke token-jaise tukde
 * mite hue. Asal pata kabhi tool natije / anumati dabbe
 * me kachcha nahi jata — query me login/reset token ya
 * key ho, ya magic-link ka token raaste me ho
 * (/reset/<token>), toh woh model/itihaas/screen par
 * goonjta rehta tha. Naam-wala scrub sirf jaane-pehchane
 * naam (token/key/...) pakadta hai, "code"/"x" jaisa
 * naam aur raaste wala token nikal jata tha.
 *
 * Yeh sirf dikhane wala roop hai — asal kaam (page
 * kholna/fetch) asal pate par hi hota hai, isliye
 * yaha zyada kaatna koi kaam nahi todta.
 */
object UrlShown {

    /** Anumati dabbe ke liye manzil: scheme+host+port.
     *  Sirf host dikhane se http (key/prompt saaf
     *  text me) aur https ek jaise dikhte the. */
    fun origin(url: String): String? {
        return try {
            val uri = java.net.URI(url.trim())
            val host = uri.host ?: return null
            val scheme = uri.scheme?.lowercase()
                ?: return null
            scheme + "://" + host +
                if (uri.port > 0) ":" + uri.port else ""
        } catch (ignored: Throwable) {
            null
        }
    }

    // Inke seedha baad wala tukda aam taur par token
    // hota hai (magic/reset/verify/share link).
    private val SENSITIVE_SEGMENTS = setOf(
        "reset", "verify", "verification", "confirm",
        "activate", "magic", "token", "auth", "invite",
        "share", "unsubscribe", "login", "password"
    )

    /**
     * §408: anumati dabbe ke liye POORA pata.
     * shown() query/raaste ke mulya mita deta hai
     * — dabbe me woh roop dikha kar haan lena
     * jhoothi anumati thi: ?x=<rahasya> wala
     * pata masoom dikhta, browser poora bhej
     * deta. Dabba user ke saamne ka pal hai,
     * wahi asal payload dikhega (web_fetch wale
     * jaal jaisa); natija/itihaas me shown() hi
     * jayega. Sirf userinfo (password) mita
     * rehta hai — woh manzil ki pehchan nahi.
     * Ajnabi-akshar host (homograph) ka punycode
     * roop saath dikhega, warna nakli naam asal
     * jaisa padha jata tha.
     */
    fun dialogUrl(url: String): String {
        val noUserInfo = url.replace(
            Regex("(?i)^(https?://)[^/\\s?#]+@"),
            "$1***@"
        )
        val host = try {
            java.net.URI(url.trim()).host
        } catch (ignored: Throwable) {
            null
        }
        val puny = if (host != null &&
            host.any { it.code > 127 }
        ) {
            try {
                java.net.IDN.toASCII(host)
            } catch (ignored: Throwable) {
                null
            }
        } else {
            null
        }
        return noUserInfo + if (puny != null &&
            !puny.equals(host, ignoreCase = true)
        ) {
            "\nAsal host (punycode): " + puny
        } else {
            ""
        }
    }

    fun shown(url: String): String {
        // Password me @ ho toh userinfo aakhri @ par
        // khatam hota hai — pehle @ par rukne se baaki
        // password host jaisa dikh jata tha. Authority
        // pehle / ? # par khatam, uske paar nahi.
        val noUserInfo = url.replace(
            Regex("(?i)^(https?://)[^/\\s?#]+@"), "$1***@"
        )
        val hashAt = noUserInfo.indexOf('#')
        val beforeHash = if (hashAt >= 0) {
            noUserInfo.substring(0, hashAt)
        } else {
            noUserInfo
        }
        val fragment = if (hashAt >= 0) {
            noUserInfo.substring(hashAt + 1)
        } else {
            null
        }
        val queryAt = beforeHash.indexOf('?')
        val base = if (queryAt >= 0) {
            beforeHash.substring(0, queryAt)
        } else {
            beforeHash
        }
        val query = if (queryAt >= 0) {
            beforeHash.substring(queryAt + 1)
        } else {
            null
        }
        fun redactedPairs(pairs: String): String =
            pairs.split('&').joinToString("&") { pair ->
                val eqAt = pair.indexOf('=')
                when {
                    // Naam par bhi wahi seema jo bina-mulya
                    // wale tukde par hai: lamba/ajeeb naam
                    // khud token ho sakta hai ("?<token>=x"
                    // me naam hi rahasya tha).
                    eqAt > 0 -> {
                        val name = pair.substring(0, eqAt)
                        (if (name.matches(
                                Regex("[A-Za-z0-9_.-]{1,32}")
                            )
                        ) {
                            name
                        } else {
                            "***"
                        }) + if (eqAt == pair.lastIndex) {
                            "="
                        } else {
                            "=***"
                        }
                    }
                    // Bina-mulya wala chhota naam (flag/
                    // anchor) waisa hi; lamba/ajeeb tukda
                    // khud token ho sakta hai.
                    pair.matches(Regex("[A-Za-z0-9_.-]{1,32}")) ->
                        pair
                    pair.isEmpty() -> pair
                    else -> "***"
                }
            }
        return redactPath(base) +
            (query?.let { "?" + redactedPairs(it) } ?: "") +
            (fragment?.let { "#" + redactedPairs(it) } ?: "")
    }

    /**
     * Raaste ke token tukde mitao: samvedansheel naam ke
     * baad wala tukda, ya 32+ akshar ka ank+akshar mila
     * tukda (token aakar). Aam slug/naam waisa hi —
     * sirf akshar wala lamba slug token nahi mana jata.
     * Host wala hissa (scheme ke baad pehla tukda)
     * kabhi nahi chhuta.
     */
    private fun redactPath(base: String): String {
        val schemeAt = base.indexOf("://")
        val pathStart = if (schemeAt >= 0) {
            base.indexOf('/', schemeAt + 3)
        } else {
            base.indexOf('/')
        }
        if (pathStart < 0) return base
        val head = base.substring(0, pathStart)
        val segments = base.substring(pathStart).split('/')
        val out = StringBuilder(head)
        var previous = ""
        for ((index, segment) in segments.withIndex()) {
            if (index > 0) out.append('/')
            val bare = segment.substringBefore('.')
            // §438: bindu wala token ("<token>.pdf")
            // poore segment ki jaanch se bach jata
            // tha — har bindu-hisse par jaanch.
            val tokenLike = segment.split('.').any { part ->
                part.length >= 32 &&
                    part.matches(Regex("[A-Za-z0-9_-]+")) &&
                    part.any { it.isDigit() } &&
                    part.any { it.isLetter() }
            }
            val afterSensitive =
                previous.lowercase() in SENSITIVE_SEGMENTS &&
                    segment.length >= 8
            out.append(
                if (tokenLike || afterSensitive) "***" else segment
            )
            previous = bare
        }
        return out.toString()
    }
}
