package com.radhe.assistant.core

/**
 * Rahasya jaisi line pehchano — yaad/seekh me kabhi nahi
 * jayegi, kyunki yaad har turn model ko jati hai. Pehle yeh
 * jaanch sirf background review me thi; memory_save /
 * learning_add se model rahasya seedha yaad me daal sakta
 * tha. Ab teeno raaste ek hi jaanch se guzarte hain.
 */
object SecretGuard {

    fun looksSecret(line: String): Boolean {
        val lower = line.lowercase()
        val banned = listOf(
            "password", "api key", "api_key", "otp", "secret",
            "token", "card number", "cvv", "pin code", "पासवर्ड"
        )
        if (banned.any { it in lower }) return true
        // Lambi ank-shrankhala (card/phone/OTP jaisi) bhi nahi.
        if (Regex("\\d[\\d\\s-]{7,}\\d").containsMatchIn(line)) {
            return true
        }
        // Key-aakar wali cheez bina "key/token" shabd ke bhi
        // rahasya hai: mashhoor upasarg, JWT, Bearer, aur lambi
        // mili-juli ank-akshar shrinkhala (hex/base64 jaisi).
        // Sirf akshar wali lambi shrinkhala (file naam/URL hisa)
        // nahi roki jati — ank+akshar dono lazmi hain.
        if (Regex(
                "(?i)(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|" +
                    "github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|" +
                    "xox[baprs]-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{20,}|" +
                    "eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}|" +
                    "bearer\\s+[A-Za-z0-9._-]{16,})"
            ).containsMatchIn(line)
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
}
