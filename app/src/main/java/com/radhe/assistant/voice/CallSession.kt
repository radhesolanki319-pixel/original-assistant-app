package com.radhe.assistant.voice

/**
 * Call wali baat-cheet ki haalat (§498 pehla kadam).
 *
 * Yeh shudh logic hai — Android, mic, TTS, network kuch
 * nahi chhuta. Bulane wala (call page / service) ghatna
 * deta hai, yeh batata hai agla kadam kya ho. Isi liye
 * bina phone ke jaanch ho sakti hai aur chalti chat ko
 * koi khatra nahi.
 *
 * Raasta: user call dabaye ya Kiwi khud call kare
 * (relay hukum) -> ghanti (sirf aane wali call par) ->
 * uthaya -> mic khula, sunna -> bola hua dimag ko ->
 * jawab awaaz me -> phir sunna. Bolte waqt user tok
 * de (barge-in) toh Kiwi chup, phir sunna. Khatm
 * dabate hi sab band.
 */
enum class CallState {
    IDLE, RINGING, LISTENING, THINKING, SPEAKING, ENDED
}

enum class CallAction {
    RING, STOP_RING, START_MIC, STOP_MIC,
    STOP_SPEAKING, END_CALL
}

class CallSession(
    // Ghanti kitni der baje, jawab na mile toh band.
    private val ringTimeoutMs: Long = 45_000L,
    // Sunte waqt itni chuppi ho toh halki yaad dilao,
    // call band mat karo — user soch raha ho sakta hai.
    private val silenceNudgeMs: Long = 20_000L
) {
    var state: CallState = CallState.IDLE
        private set
    var muted: Boolean = false
        private set
    var incoming: Boolean = false
        private set

    private var ringStartedAtMs: Long = 0L
    private var lastHeardAtMs: Long = 0L
    private var nudgedForSilence: Boolean = false

    val active: Boolean
        get() = state != CallState.IDLE &&
            state != CallState.ENDED

    /** User ne khud call dabayi. */
    fun startOutgoing(nowMs: Long): List<CallAction> {
        if (active) return emptyList()
        incoming = false
        muted = false
        state = CallState.LISTENING
        lastHeardAtMs = nowMs
        nudgedForSilence = false
        return listOf(CallAction.START_MIC)
    }

    /** Kiwi khud aage se call kare (relay hukum). */
    fun startIncoming(nowMs: Long): List<CallAction> {
        if (active) return emptyList()
        incoming = true
        muted = false
        state = CallState.RINGING
        ringStartedAtMs = nowMs
        return listOf(CallAction.RING)
    }

    /** Aane wali call uthayi gayi. */
    fun accept(nowMs: Long): List<CallAction> {
        if (state != CallState.RINGING) return emptyList()
        state = CallState.LISTENING
        lastHeardAtMs = nowMs
        nudgedForSilence = false
        return listOf(CallAction.STOP_RING, CallAction.START_MIC)
    }

    /** Aane wali call kaati gayi. */
    fun decline(): List<CallAction> {
        if (state != CallState.RINGING) return emptyList()
        state = CallState.ENDED
        return listOf(CallAction.STOP_RING, CallAction.END_CALL)
    }

    /**
     * User ki boli hui baat pakki mili. Dimag ko bhejna
     * bulane wale ka kaam hai; yaha sirf haalat badalti
     * hai. Khaali baat par kuch nahi.
     */
    fun heardFinal(text: String, nowMs: Long): Boolean {
        if (state != CallState.LISTENING) return false
        if (text.isBlank()) return false
        lastHeardAtMs = nowMs
        nudgedForSilence = false
        state = CallState.THINKING
        return true
    }

    /** Dimag ka jawab aaya, ab awaaz me bolna hai. */
    fun replyReady(nowMs: Long): List<CallAction> {
        if (state != CallState.THINKING) return emptyList()
        state = CallState.SPEAKING
        lastHeardAtMs = nowMs
        return listOf(CallAction.STOP_MIC)
    }

    /** Jawab bolna pura hua, phir sunna. */
    fun speakingDone(nowMs: Long): List<CallAction> {
        if (state != CallState.SPEAKING) return emptyList()
        state = CallState.LISTENING
        lastHeardAtMs = nowMs
        nudgedForSilence = false
        return if (muted) emptyList()
        else listOf(CallAction.START_MIC)
    }

    /**
     * Beech me tokna (barge-in): Kiwi bol rahi ho aur
     * user bol pade toh Kiwi turant chup, mic khula.
     * Sochte waqt tokna bhi chalega — purana jawab
     * bulane wala chhod dega.
     */
    fun bargeIn(nowMs: Long): List<CallAction> {
        if (state != CallState.SPEAKING &&
            state != CallState.THINKING
        ) return emptyList()
        val wasSpeaking = state == CallState.SPEAKING
        state = CallState.LISTENING
        lastHeardAtMs = nowMs
        nudgedForSilence = false
        val actions = mutableListOf<CallAction>()
        if (wasSpeaking) actions += CallAction.STOP_SPEAKING
        if (!muted) actions += CallAction.START_MIC
        return actions
    }

    /** Mic band/chalu. Call chalti rehti hai. */
    fun setMuted(value: Boolean): List<CallAction> {
        if (!active || muted == value) return emptyList()
        muted = value
        return when {
            value && state == CallState.LISTENING ->
                listOf(CallAction.STOP_MIC)
            !value && state == CallState.LISTENING ->
                listOf(CallAction.START_MIC)
            else -> emptyList()
        }
    }

    /** Khatm dabaya — har haalat se band. */
    fun end(): List<CallAction> {
        if (!active) return emptyList()
        val wasRinging = state == CallState.RINGING
        val wasSpeaking = state == CallState.SPEAKING
        state = CallState.ENDED
        val actions = mutableListOf<CallAction>()
        if (wasRinging) actions += CallAction.STOP_RING
        if (wasSpeaking) actions += CallAction.STOP_SPEAKING
        actions += CallAction.STOP_MIC
        actions += CallAction.END_CALL
        return actions
    }

    /**
     * Samay jaanch: ghanti ka samay pura toh call band;
     * sunte waqt lambi chuppi par ek baar yaad dilana
     * hai ya nahi, yeh jawab me milta hai.
     */
    fun tick(nowMs: Long): TickResult {
        if (state == CallState.RINGING &&
            nowMs - ringStartedAtMs >= ringTimeoutMs
        ) {
            state = CallState.ENDED
            return TickResult(
                actions = listOf(
                    CallAction.STOP_RING, CallAction.END_CALL
                ),
                silenceNudge = false
            )
        }
        if (state == CallState.LISTENING && !muted &&
            !nudgedForSilence &&
            nowMs - lastHeardAtMs >= silenceNudgeMs
        ) {
            nudgedForSilence = true
            return TickResult(emptyList(), silenceNudge = true)
        }
        return TickResult(emptyList(), silenceNudge = false)
    }

    data class TickResult(
        val actions: List<CallAction>,
        val silenceNudge: Boolean
    )
}
