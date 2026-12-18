package com.radhe.assistant.agent

/**
 * Agent ka darwaza. UI sirf isse baat karti hai; andar ka dimag
 * (loop, tools, providers) iske peeche badalta rahega.
 *
 * Sabak: engine LAZY banta hai — pehle message par. App khulte hi
 * kuch bhaari nahi banta, warna wahi purana startup crash.
 */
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
        // Peeche wala turn (cron/Telegram/gateway): anumati
        // dabba kabhi nahi khulega, yaad-review/session-naam
        // nahi chalega, aur saamne wala chat turn aate hi
        // yeh ruk jayega — chat 10 minute kataar me nahi
        // atkegi.
        background: Boolean = false,
        // Peeche wale kaam ki chat-history pehchan: diya ho
        // toh DB me kachcha prompt user-bulbula bankar nahi
        // jayega, sirf yeh chhota note jayega. Model ko
        // poora userText waisa hi milta hai.
        storedLabel: String? = null,
        // Alag-thalag turn (local API/ACP): personal yaad,
        // goals, seekh, persona hidayat aur asal chat
        // history prompt me nahi jayegi, aur sawal/jawab
        // asal chat me save bhi nahi hoga. Token wali
        // dusri app ko sirf is sawal ka jawab milega.
        isolated: Boolean = false,
        onDelta: (String) -> Unit
    ): String

    /** Chal raha turn roko (naya message aane par). */
    fun cancelCurrent()
}
