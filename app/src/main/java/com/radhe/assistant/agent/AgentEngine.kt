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
        onDelta: (String) -> Unit
    ): String

    /** Chal raha turn roko (naya message aane par). */
    fun cancelCurrent()
}
