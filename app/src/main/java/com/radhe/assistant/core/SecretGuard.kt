package com.radhe.assistant.core

/**
 * Rahasya jaisi line pehchano — yaad/seekh me kabhi nahi
 * jayegi, kyunki yaad har turn model ko jati hai. Pehle yeh
 * jaanch sirf background review me thi; memory_save /
 * learning_add se model rahasya seedha yaad me daal sakta
 * tha. Ab teeno raaste ek hi jaanch se guzarte hain.
 */
object SecretGuard {

    // Base64-aakar ka rahasya (+ / = wala): pehle jaal
    // me + / bahar the, isliye aisi key tukdo me toot
    // kar nikal jati thi. Seema-jaanch: token kisi bade
    // naam/raaste ke beech se shuru na ho (akshar, + /,
    // ., -, _ ke seedha baad wala tukda usi naam ka
    // hissa hai — URL ka "com/<raasta>" aise hi bachta
    // hai). = ke baad wala mulya phir bhi pakda jayega.
    private val BASE64_TOKEN = Regex(
        "(?<![A-Za-z0-9+/._-])[A-Za-z0-9+/]{32,}={0,2}" +
            "(?![A-Za-z0-9+/=])"
    )

    /**
     * Base64 token asal me rahasya-aakar hai kya: ank,
     * bada aur chhota akshar teeno lazmi (aam shabd/
     * slug/UUID isse bachte hain — UUID ke tukde -
     * se tootte hain, slug me bada akshar nahi hota).
     * URL/raasta bhi bachana hai: / se shuru ya //
     * wala tukda pata hai; kai / wale chhote-tukdo
     * wale raaste (src/main/java/...) bhi nahi katega
     * — par + ya = padding ho toh woh raasta nahi,
     * base64 hi hai. Ek / wala lamba tukda rahasya
     * mana jayega (raaste se alag pehchan mumkin nahi).
     */
    private fun isBase64Secret(token: String): Boolean {
        if (!token.any { it.isDigit() } ||
            !token.any { it.isUpperCase() } ||
            !token.any { it.isLowerCase() }
        ) {
            return false
        }
        if (token.startsWith("/") || "//" in token) {
            return false
        }
        val slashes = token.count { it == '/' }
        if (slashes >= 2 && '+' !in token &&
            !token.endsWith("=") &&
            token.split('/').all { it.length <= 24 }
        ) {
            return false
        }
        return true
    }

    fun looksSecret(line: String): Boolean {
        val lower = line.lowercase()
        val banned = listOf(
            "password", "api key", "api_key",
            "secret_key", "aws_secret_access_key",
            "credentials",
            "card number", "pin code", "पासवर्ड"
        )
        if (banned.any { it in lower }) return true
        // camelCase / bina-separator naam: apiKey,
        // accessToken, clientSecret, x-api-key pehle
        // jaal se nikal jate the (shabd-seema wali
        // jaanch me bada akshar seema todta tha).
        if (Regex(
                "(?i)(api[ _-]?key|access[ _-]?token|" +
                    "refresh[ _-]?token|client[ _-]?secret|" +
                    "private[ _-]?key|x-api-key|" +
                    "authorization\\s*[:=])"
            ).containsMatchIn(line)
        ) {
            return true
        }
        // Chhote shabd shabd-seema par hi: pehle "hotpot"
        // me otp aur "secretary" me secret mil jata tha
        // aur aam baat yaad me ruk jati thi. api_token
        // jaisa roop ab bhi pakda jayega (_ akshar nahi).
        if (Regex(
                "(?<![a-z])(?:otp|secret|token|cvv|pin|" +
                    "passcode|passwd)(?![a-z])"
            ).containsMatchIn(lower)
        ) {
            return true
        }
        // Lambi ank-shrankhala (card/phone/OTP jaisi) bhi
        // nahi — par asal tareekh (2026-12-17) rahasya
        // nahi hai; pehle tareekh wali har baat yaad/
        // seekh me ruk jati thi.
        val withoutDates = line.replace(
            Regex(
                "\\b(?:19|20)\\d{2}-(?:0[1-9]|1[0-2])-" +
                    "(?:0[1-9]|[12]\\d|3[01])\\b"
            ), " "
        )
        if (Regex("\\d[\\d\\s-]{7,}\\d")
                .containsMatchIn(withoutDates)
        ) {
            return true
        }
        // Key-aakar wali cheez bina "key/token" shabd ke bhi
        // rahasya hai: mashhoor upasarg, JWT, Bearer, aur lambi
        // mili-juli ank-akshar shrinkhala (hex/base64 jaisi).
        // Sirf akshar wali lambi shrinkhala (file naam/URL hisa)
        // nahi roki jati — ank+akshar dono lazmi hain.
        if (Regex(
                "(?i)(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|" +
                    "(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|" +
                    "whsec_[A-Za-z0-9]{16,}|" +
                    "github_pat_[A-Za-z0-9_]{20,}|" +
                    "(?:AKIA|ASIA)[0-9A-Z]{16}|" +
                    "xox[baprs]-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{20,}|" +
                    "AQ\\.[A-Za-z0-9_-]{20,}|" +
                    "gsk_[A-Za-z0-9]{20,}|" +
                    "gh[pousr]_[A-Za-z0-9]{20,}|EAA[A-Za-z0-9]{20,}|" +
                    "ya29\\.[A-Za-z0-9_-]{10,}|1//[A-Za-z0-9_-]{20,}|" +
                    "eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}|" +
                    "bearer\\s+[A-Za-z0-9._-]{16,})"
            ).containsMatchIn(line)
        ) {
            return true
        }
        // Base64-aakar (+ / = wala) bhi rahasya hai —
        // raasta/URL bachane ki shartein isBase64Secret
        // me hain.
        if (BASE64_TOKEN.findAll(line).any {
                isBase64Secret(it.value)
            }
        ) {
            return true
        }
        // '/' jaan-bujh kar bahar: repo/file raasta key nahi hai.
        return Regex("[A-Za-z0-9_-]{32,}").findAll(line).any {
            val token = it.value
            token.any { ch -> ch.isDigit() } &&
                token.any { ch -> ch.isLetter() }
        }
    }

    /**
     * Chat me chipki key ka aakar mita do — rakhi hui copy,
     * title, model ko jaane wala text aur export ke liye.
     * Sirf pakke rahasya-aakar katein; aam vaakya, chhota
     * code aur bina-naam wala ank waisa hi rahega. Screen
     * par user ka bulbula isse nahi badalta.
     */
    fun scrub(text: String): String {
        var s = text
        // PEM private key ka poora hissa: naam-wala jaal
        // "PRIVATE KEY-----" par rukta tha aur base64
        // body waisi ki waisi bach jati thi. Band wala
        // nishan kata ho toh ant tak saaf.
        s = s.replace(
            Regex(
                "(?is)-----BEGIN [A-Z ]*PRIVATE KEY-----" +
                    ".*?(?:-----END [A-Z ]*PRIVATE KEY-----|\\z)"
            ), "***"
        )
        // Cookie header ka mulya (session=...; ...) —
        // naam-wala jaal use pakadta hi nahi tha.
        // §486: "=" se pehle wala hissa seema-band —
        // ek kataar me hazaaron "cookie:" aur "=" na
        // ho toh har koshish kataar-ant tak backtrack
        // karti thi (chaukor CPU, scrub har save par).
        // Asal cookie naam isse kahin chhota hota hai.
        s = s.replace(
            Regex(
                "(?i)(cookie\\s*[:=]\\s*)" +
                    "[^\\r\\n=]{0,128}=[^\\r\\n]*"
            ),
            "$1***"
        )
        // Quote me band mulya me jagah ho sakti hai
        // ("password": "correct horse") — aam jaal
        // pehle shabd par ruk kar baaki chhod deta tha.
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|" +
                    "access[ _-]?token|refresh[ _-]?token|access[ _-]?key|session[ _-]?id|client[ _-]?secret|token|secret|password|" +
                    "passwd|passcode|(?<![A-Za-z])(?:pwd|pass)|otp|pin|authorization|" +
                    "x-api-key|x-goog-api-key|x-session-id)" +
                    "[\"']?\\s*[:=]\\s*\")[^\"]*(\")"
            ), "$1***$2"
        )
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|" +
                    "access[ _-]?token|refresh[ _-]?token|access[ _-]?key|session[ _-]?id|client[ _-]?secret|token|secret|password|" +
                    "passwd|passcode|(?<![A-Za-z])(?:pwd|pass)|otp|pin|authorization|" +
                    "x-api-key|x-goog-api-key|x-session-id)" +
                    "[\"']?\\s*[:=]\\s*')[^']*(')"
            ), "$1***$2"
        )
        // Bearer mulya me base64 ke +/= bhi hote hain —
        // pehle woh wahi ruk jata tha aur baaki hissa
        // rahasya bankar bach jata tha.
        s = s.replace(
            Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{16,}"),
            "$1***"
        )
        // "Authorization: Basic <base64>" me aam jaal sirf
        // "Basic" shabd ko mulya samajh kar mitata tha,
        // asal credential peeche bach jata tha.
        s = s.replace(
            Regex(
                "(?i)(authorization[\"']?\\s*[:=]\\s*[\"']?" +
                    "(?:bearer|basic|token)\\s+)[^\\s\"',}]+"
            ), "$1***"
        )
        // Naam ke baad quote (JSON roop "api_key": "…")
        // bhi jaal me hai — pehle woh quote jaanch tod
        // deta tha aur aam-aakar wala rahasya bach jata tha.
        // §451: naam-suchi quote wali suchi se mili
        // hui — pehle access_key/session_id (aur
        // pwd/pass) yahan gayab the, bina-quote roop
        // (session_id=…) kachcha bach jata tha.
        // Zyada-kaatne ka jaal nahi: naam ke baad
        // [:=] lazmi hai (quote wale jaal wali hi
        // seema), isliye aam boli ka "pass ho gaya"
        // achhuta rehta hai; "pass" lambe naamo
        // (password/passwd/passcode) ke baad hai
        // taaki woh pehle milein, aur unse pehle
        // akshar na ho — "compass: north" jaisi aam
        // baat me ghusa "pass" mulya nahi kaatega
        // ("db_pass=" phir bhi katega).
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|" +
                    "access[ _-]?token|refresh[ _-]?token|access[ _-]?key|session[ _-]?id|client[ _-]?secret|token|secret|password|" +
                    "passwd|passcode|(?<![A-Za-z])(?:pwd|pass)|otp|pin|authorization|" +
                    "x-api-key|x-goog-api-key|x-session-id)" +
                    "[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',}]+"
            ), "$1***"
        )
        s = s.replace(
            Regex(
                "(?i)([#?&;](?:key|api[ _-]?key|access[ _-]?token|" +
                    "refresh[ _-]?token|id[_-]?token|auth[_-]?token|secret[ _-]?key|" +
                    "token|client[ _-]?secret|secret|password|passwd|" +
                    "private[ _-]?key|signature|sig|auth|" +
                    "session[ _-]?id|session|cookie|code|otp|pin|pwd|pass|access[ _-]?key|bearer|refresh|" +
                    "sid|csrf(?:[_-]?token)?|jwt|credentials?|" +
                    "x-amz-signature|x-goog-signature|" +
                    "awsaccesskeyid|hmac)=)[^&\\s\"']+"
            ), "$1***"
        )
        // Password me @ ho toh userinfo authority ke
        // aakhri @ par khatam hota hai — pehle @ par
        // rukne se baaki password bach jata tha.
        // Authority pehle / ? # par khatam hoti hai.
        // Har scheme ka userinfo: postgres://user:pass@
        // aur redis://:pass@ pehle bach jate the.
        // §486: scheme seema-band — bina-seema wala
        // hissa lambe bina-jagah token (base64/log)
        // ke har bindu se ant tak backtrack karta tha
        // (naapa 20k token = 1.9s, chaukor). Asal
        // scheme 32 akshar se lamba hota hi nahi.
        s = s.replace(
            Regex(
                "(?i)([a-z][a-z0-9+.-]{0,31}://)" +
                    "[^/\\s?#]+@"
            ), "$1***@"
        )
        // Bina-quote password kai shabd ka ho sakta hai
        // (password = correct horse battery) — aam
        // jaal pehle shabd par rukta tha, baaki bachta
        // tha. Kataar ke ant (ya , ; }) tak saaf.
        s = s.replace(
            Regex(
                "(?i)((?:password|passwd|passcode)" +
                    "[\"']?\\s*[:=]\\s*)[^\\r\\n,;}]+"
            ), "$1***"
        )
        // §409: aam boli wala roop — "the api key
        // is Ab3d...", "password is ..." pehle
        // nikal jata tha (jaal :/= maangta tha).
        // Mulya me ank lazmi (aam shabd "expired"
        // aadi nahi katega); password kai-shabd
        // kataar-ant tak.
        s = s.replace(
            Regex(
                "(?i)((?:api[_ ]?key|access[_ ]?key|" +
                    "private[_ ]?key|secret|token)" +
                    "\\s+is\\s+)" +
                    "(?=[^\\s]*\\d)" +
                    "[A-Za-z0-9._~+/=-]{8,}"
            ), "$1***"
        )
        s = s.replace(
            Regex(
                "(?i)((?:password|passwd|passcode)" +
                    "\\s+is\\s+)[^\\r\\n,;}]{8,}"
            ), "$1***"
        )
        // Card number: Luhn-valid 13-19 ank hi katega,
        // aam lamba ank (order/tracking) bachega.
        s = s.replace(
            Regex("\\b\\d(?:[ -]?\\d){12,18}\\b")
        ) { match ->
            val digits = match.value.filter { it.isDigit() }
            var sum = 0
            var doubleIt = false
            for (ch in digits.reversed()) {
                var d = ch - '0'
                if (doubleIt) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                doubleIt = !doubleIt
            }
            if (digits.length in 13..19 && sum % 10 == 0) {
                "***"
            } else {
                match.value
            }
        }
        s = s.replace(
            Regex("(?i)bot\\d{6,}:[A-Za-z0-9_-]{20,}"), "bot***"
        )
        s = s.replace(
            Regex("\\b\\d{6,}:[A-Za-z0-9_-]{20,}\\b"), "***"
        )
        s = s.replace(
            Regex(
                "\\b(?:sk-(?:proj-)?[A-Za-z0-9_-]{16,}|" +
                    "(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|" +
                    "whsec_[A-Za-z0-9]{16,}|" +
                    "gh[pousr]_[A-Za-z0-9]{20,}|" +
                    "github_pat_[A-Za-z0-9_]{20,}|" +
                    "xox[baprs]-[A-Za-z0-9-]{10,}|" +
                    "gsk_[A-Za-z0-9]{20,}|" +
                    "AIza[A-Za-z0-9_-]{20,}|AQ\\.[A-Za-z0-9_-]{20,}|" +
                    "(?:AKIA|ASIA)[0-9A-Z]{16}|" +
                    "EAA[A-Za-z0-9]{20,}|" +
                    "ya29\\.[A-Za-z0-9_-]{10,}|" +
                    "1//[A-Za-z0-9_-]{20,})\\b"
            ), "***"
        )
        s = s.replace(
            Regex(
                "\\beyJ[A-Za-z0-9_-]{10,}\\." +
                    "[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"
            ), "***"
        )
        // AWS secret jaisa 40-akshar base64 (bina naam
        // ke): bade+chhote akshar aur ank teeno hon
        // tabhi — aam shabd/raasta nahi katega.
        s = s.replace(
            Regex(
                "(?<![A-Za-z0-9/+=])[A-Za-z0-9/+]{40}" +
                    "(?![A-Za-z0-9/+=])"
            )
        ) { match ->
            val token = match.value
            if (token.any { it.isDigit() } &&
                token.any { it.isUpperCase() } &&
                token.any { it.isLowerCase() }
            ) {
                "***"
            } else {
                token
            }
        }
        // Base64-aakar (+ / = wala) bina naam ke bhi:
        // ank+bada+chhota akshar teeno hon tabhi, aur
        // URL/raasta isBase64Secret ki sharton se bache.
        s = s.replace(BASE64_TOKEN) { match ->
            if (isBase64Secret(match.value)) {
                "***"
            } else {
                match.value
            }
        }
        // looksSecret wala aam jaal scrub me bhi: 32+
        // akshar, ank+akshar dono — bina naam/upasarg
        // wali key (64-hex samet) pehle read_file/
        // search_files se waisi hi nikal jati thi.
        // Keemat: lamba hash bhi katega (manzoor).
        // UUID-aakar aur chhote-akshar hyphen slug
        // (URL/file naam) bachega — woh pehchan hai,
        // rahasya nahi.
        s = s.replace(Regex("[A-Za-z0-9_-]{32,}")) { match ->
            val token = match.value
            val uuidShape = Regex(
                "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-" +
                    "[0-9a-f]{4}-[0-9a-f]{12}"
            ).matches(token)
            val slugShape = '-' in token && '_' !in token &&
                token.none { it.isUpperCase() }
            if (!uuidShape && !slugShape &&
                token.any { it.isDigit() } &&
                token.any { it.isLetter() }
            ) {
                "***"
            } else {
                token
            }
        }
        return s
    }
}

/**
 * Chipki hui key ki safai. User key kahin se copy karke
 * chipkata hai — aas-paas ke quote, "Bearer " upasarg, ya
 * beech me tooti line/space saath aa jati hai. Aisi key
 * header me jaate hi OkHttp mana kar deta tha ya server
 * 400 deta tha, aur wajah "key galat" jaisi lagti thi jabki
 * asal key sahi thi. Asal API key me space/quote kabhi
 * nahi hota, isliye woh hata dena surakshit hai.
 */
object SecretClean {

    fun clean(value: String): String {
        var result = value.trim()
        // Chipkaya hua "Bearer xxx" roop.
        // "Bearer\t..." / "Bearer: ..." roop bhi: pehle
        // sirf ek-jagah wala roop kat-ta tha, baaki me
        // neeche ki jagah-safai "Bearer" ko key se
        // chipka deti thi aur asal key bigad jati thi.
        result = result.replace(
            Regex("(?i)^bearer[\\s:]+"), ""
        ).trim()
        // Aas-paas ke quote/backtick (ek ya dohre).
        while (result.length >= 2 &&
            ((result.first() == '"' && result.last() == '"') ||
                (result.first() == '\'' && result.last() == '\'') ||
                (result.first() == '`' && result.last() == '`'))
        ) {
            result = result.substring(1, result.length - 1).trim()
        }
        // Beech ki tooti line/space/tab — key me kabhi nahi.
        return result.filterNot { it.isWhitespace() }
    }

    /** Backup pool: har key alag saaf, alag karne wale nishan bache. */
    fun cleanPool(value: String): String =
        value.split(',', '\n', ';')
            .map { clean(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
}
