package com.radhe.assistant.agent

/**
 * Agent ka darwaza. UI sirf isse baat karti hai; andar ka dimag
 * (loop, tools, providers) iske peeche badalta rahega.
 *
 * Sabak: engine LAZY banta hai — pehle message par. App khulte hi
 * kuch bhaari nahi banta, warna wahi purana startup crash.
 */
/**
 * Turn kahan se aaya (§382). Pehle sirf background/
 * isolated do jhande the — cron, malik-gateway
 * (Telegram/Discord/Slack/WhatsApp) aur Muse door ek
 * hi bucket me the, isliye cron ko woh read-only
 * auzaar bhi nahi milte the jo sirf apni chat/
 * notification me natija dete hain, kyunki wahi
 * dheel gateway par channel me data bhej deti.
 * Ab har raasta apna naam rakhta hai:
 * - FOREGROUND: saamne wali chat.
 * - CRON: malik ka banaya samay-wala kaam; natija
 *   sirf apni chat + notification me. Kuch read-only
 *   auzaar extra (Tool.cronReadAllowed).
 * - OWNER_GATEWAY: malik ka message, par jawab
 *   bahari channel me jata hai — cron wali dheel nahi.
 * - MUSE: Muse Connection door; malik-gateway
 *   barabar, cron wali dheel nahi.
 * - ISOLATED_API: token wali dusri app (API/ACP);
 *   personal prompt/history/save kuch nahi, sirf web.
 */
enum class TurnOrigin {
    FOREGROUND, CRON, OWNER_GATEWAY, MUSE, ISOLATED_API;

    val background: Boolean get() = this != FOREGROUND
    val isolated: Boolean get() = this == ISOLATED_API
}

interface AgentEngine {

    /**
     * Ek turn chalao. Jawab ke tukde onDelta se aate rahenge;
     * aakhir me poora saaf text milega. Galti par exception phenk
     * sakta hai — bulane wala Throwable jaal me rakhega aur wajah
     * bulbule me dikhayega.
     */
    suspend fun reply(
        userText: String,
        onStatus: (String) -> Unit = {},
        imageBase64: String? = null,
        // Bheji gayi text file: content sirf is turn me model ko
        // jata hai, history/DB me sirf naam ka nishan rehta hai.
        attachmentName: String? = null,
        attachmentText: String? = null,
        // Turn ka raasta (TurnOrigin dekho). Peeche wale
        // raaste par anumati dabba kabhi nahi khulega,
        // yaad-review/session-naam nahi chalega, aur
        // saamne wala chat turn aate hi yeh ruk jayega —
        // chat 10 minute kataar me nahi atkegi.
        origin: TurnOrigin = TurnOrigin.FOREGROUND,
        // Peeche wale kaam ki chat-history pehchan: diya ho
        // toh DB me kachcha prompt user-bulbula bankar nahi
        // jayega, sirf yeh chhota note jayega. Model ko
        // poora userText waisa hi milta hai.
        storedLabel: String? = null,
        onDelta: (String) -> Unit
    ): String

    /** Chal raha turn roko (naya message aane par). */
    fun cancelCurrent()
}
