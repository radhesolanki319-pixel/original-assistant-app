package com.radhe.assistant.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import rikka.shizuku.Shizuku

/**
 * Shizuku asal control ki neev.
 *
 * Haalat hamesha asal hai, jhoothi "Connected" kabhi nahi:
 * app na ho toh NOT_INSTALLED, app ho par service band ho
 * toh NOT_RUNNING, service chalu par anumati na mili ho
 * toh NO_PERMISSION, sab mile toh READY.
 *
 * Har kadam Throwable me band hai — Shizuku na ho, purana
 * ho, ya binder mar jaye, app kabhi band nahi hoga, sirf
 * saaf haalat dikhegi. Anumati user khud Shizuku ke dabbe
 * me deta hai; bypass kabhi nahi.
 */
object ShizukuControl {

    const val PACKAGE = "moe.shizuku.privileged.api"
    private const val REQUEST_CODE = 7311
    // Latki maang par judne wale callback ki seema:
    // 60s timeout suchi saaf kar deta hai, par us beech
    // baar-baar maang aaye toh suchi bina seema badhti
    // thi (har callback screen ko pakde rehta tha).
    private const val MAX_PENDING_CALLBACKS = 16

    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    // Ek samay par ek hi anumati listener: pehle har
    // maang par naya listener judta tha — jawab na aaye
    // (dabba band, binder mara) toh woh hamesha latka
    // rehta aur baad me purana callback chal sakta tha.
    private val pendingLock = Any()
    private var pendingListener:
        Shizuku.OnRequestPermissionResultListener? = null
    // Ek se zyada maang ek saath aaye toh sabke callback
    // rakho: pehle naya callback purane ko mita deta tha
    // aur pehle bulane wale ko jawab kabhi milta hi nahi
    // tha (uska UI latka rehta tha).
    private val pendingCallbacks =
        mutableListOf<(Boolean) -> Unit>()
    private var pendingBinderDead:
        Shizuku.OnBinderDeadListener? = null
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private var pendingTimeout: Runnable? = null
    // Har latki maang ki pehchan: maang saaf hote hi
    // pehchan badal jati hai, isliye purani maang ka
    // der se jaaga kadam (dabba kholna, timeout) nayi
    // maang par nahi chal sakta.
    private var pendingGeneration = 0L

    /**
     * Latka listener saaf karo; callback mile toh wahi do.
     * [expected] diya ho toh sirf wahi maang saaf hogi:
     * purani maang ka timeout/binder-dead der se jaage
     * toh woh nayi latki maang ko saaf karke uske
     * callback ko jhootha "na" de deta tha.
     */
    private fun clearPending(
        expected: Shizuku.OnRequestPermissionResultListener? = null
    ): List<(Boolean) -> Unit> {
        val listener: Shizuku
            .OnRequestPermissionResultListener?
        val binderDead: Shizuku.OnBinderDeadListener?
        val timeout: Runnable?
        val callbacks: List<(Boolean) -> Unit>
        synchronized(pendingLock) {
            if (expected != null &&
                pendingListener !== expected
            ) {
                return emptyList()
            }
            listener = pendingListener
            binderDead = pendingBinderDead
            timeout = pendingTimeout
            callbacks = pendingCallbacks.toList()
            pendingListener = null
            pendingBinderDead = null
            pendingTimeout = null
            pendingCallbacks.clear()
            pendingGeneration++
        }
        if (timeout != null) {
            timeoutHandler.removeCallbacks(timeout)
        }
        if (listener != null) {
            try {
                Shizuku.removeRequestPermissionResultListener(
                    listener
                )
            } catch (ignored: Throwable) {
            }
        }
        if (binderDead != null) {
            try {
                Shizuku.removeBinderDeadListener(binderDead)
            } catch (ignored: Throwable) {
            }
        }
        return callbacks
    }

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (ignored: Throwable) {
        false
    }

    fun state(context: Context): State {
        if (!installed(context)) return State.NOT_INSTALLED
        return try {
            if (!Shizuku.pingBinder()) {
                State.NOT_RUNNING
            } else if (Shizuku.checkSelfPermission() !=
                PackageManager.PERMISSION_GRANTED
            ) {
                State.NO_PERMISSION
            } else {
                State.READY
            }
        } catch (ignored: Throwable) {
            State.NOT_RUNNING
        }
    }

    /** HTML/agent ke liye chhota naam. */
    fun stateName(context: Context): String = when (state(context)) {
        State.NOT_INSTALLED -> "not_installed"
        State.NOT_RUNNING -> "not_running"
        State.NO_PERMISSION -> "no_permission"
        State.READY -> "ready"
    }

    /**
     * Anumati maango. Service chalu na ho toh kuch nahi hoga
     * (false) — pehle Shizuku app khol kar Start karwana hai.
     * Natija [onResult] se aayega; listener ek baar chal
     * kar khud hat jata hai.
     */
    fun requestPermission(onResult: (Boolean) -> Unit): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED
            ) {
                // Turant jawab wala raasta bhi jaal me:
                // callback phate toh maang nakam nahi
                // mani jayegi aur app band nahi hoga
                // (baaki callback pehle se jaal me the).
                try { onResult(true) } catch (ignored: Throwable) {}
                return true
            }
            var pendingFull = false
            synchronized(pendingLock) {
                if (pendingListener != null) {
                    // Maang pehle se latki hai: naya listener
                    // nahi judega, callback suchi me jud jayega.
                    if (pendingCallbacks.size >=
                        MAX_PENDING_CALLBACKS
                    ) {
                        pendingFull = true
                    } else {
                        pendingCallbacks.add(onResult)
                        return true
                    }
                }
            }
            if (pendingFull) {
                // Suchi bhari hai: jawab latkane ke bajaye
                // saaf "na" do, suchi aur nahi badhegi.
                try { onResult(false) } catch (ignored: Throwable) {}
                return true
            }
            // Turant jawab aa jaye toh return wahi bole
            // jo callback ko gaya — ulta nahi.
            var delivered: Boolean? = null
            lateinit var listener:
                Shizuku.OnRequestPermissionResultListener
            listener =
                Shizuku.OnRequestPermissionResultListener {
                        code, result ->
                    if (code == REQUEST_CODE) {
                        delivered = result ==
                            PackageManager.PERMISSION_GRANTED
                        clearPending(listener).forEach { callback ->
                            try {
                                callback(
                                    result ==
                                        PackageManager
                                            .PERMISSION_GRANTED
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                }
            val binderDead =
                Shizuku.OnBinderDeadListener {
                    // Binder mar gaya: latka listener hatao,
                    // maang nakam maano.
                    clearPending(listener).forEach { cb -> try { cb(false) } catch (ignored: Throwable) {} }
                }
            val timeout = Runnable {
                // Dabba jawab diye bina band ho gaya ho toh
                // listener hamesha latka na rahe. Par
                // jhootha "na" bhi nahi: anumati mil chuki
                // ho aur result callback hi kho gaya ho
                // toh asal haalat dobara jaanch kar wahi
                // callback ko do.
                val granted = try {
                    Shizuku.pingBinder() &&
                        Shizuku.checkSelfPermission() ==
                        PackageManager.PERMISSION_GRANTED
                } catch (ignored: Throwable) {
                    false
                }
                clearPending(listener).forEach { cb -> try { cb(granted) } catch (ignored: Throwable) {} }
            }
            var joinedExisting = false
            var myGeneration = -1L
            synchronized(pendingLock) {
                if (pendingListener != null) {
                    // Beech me dusri maang latak gayi:
                    // usi me jud jao, naya listener nahi.
                    joinedExisting = true
                    if (pendingCallbacks.size >=
                        MAX_PENDING_CALLBACKS
                    ) {
                        pendingFull = true
                    } else {
                        pendingCallbacks.add(onResult)
                    }
                    return@synchronized
                }
                pendingListener = listener
                pendingBinderDead = binderDead
                pendingTimeout = timeout
                pendingCallbacks.add(onResult)
                myGeneration = pendingGeneration
            }
            if (joinedExisting) {
                if (pendingFull) {
                    try { onResult(false) } catch (ignored: Throwable) {}
                }
                return true
            }
            try {
                Shizuku.addRequestPermissionResultListener(
                    listener
                )
                Shizuku.addBinderDeadListener(binderDead)
                // Binder turant mara ho toh callback upar
                // ja chuka hai — phir bhi dabba maangna
                // aur timeout latkana galat tha (woh
                // timeout nayi maang saaf kar sakta tha).
                // Timeout lagana aur haal jaanchna ek hi
                // taale me: beech me maang saaf ho jaye
                // toh timeout latka nahi rahega.
                val stillPending = synchronized(pendingLock) {
                    if (pendingListener === listener &&
                        pendingGeneration == myGeneration
                    ) {
                        timeoutHandler.postDelayed(
                            timeout, 60_000L
                        )
                        true
                    } else {
                        false
                    }
                }
                if (!stillPending) return delivered == true
                // Dabba kholne se thik pehle phir jaancho:
                // beech me binder mar gaya ho (nakami ka
                // callback ja chuka ho) ya anumati mil
                // gayi ho, toh dabba ab nahi khulega —
                // pehle nakami ke baad dabba khul jata
                // tha aur uska jawab sunne wala koi nahi
                // bachta tha.
                val launch = synchronized(pendingLock) {
                    pendingListener === listener &&
                        pendingGeneration == myGeneration
                }
                if (!launch) {
                    timeoutHandler.removeCallbacks(timeout)
                    return delivered == true
                }
                if (!Shizuku.pingBinder()) {
                    clearPending(listener).forEach { cb ->
                        try { cb(false) } catch (ignored: Throwable) {}
                    }
                    return false
                }
                if (Shizuku.checkSelfPermission() ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    clearPending(listener).forEach { cb ->
                        try { cb(true) } catch (ignored: Throwable) {}
                    }
                    return true
                }
                // Aakhri jaanch dabbe se thik pehle: upar
                // ki jaanchon ke beech maang saaf hui ho
                // toh dabba nahi khulega, timeout bhi
                // latka nahi rahega.
                val launchNow = synchronized(pendingLock) {
                    pendingListener === listener &&
                        pendingGeneration == myGeneration
                }
                if (!launchNow) {
                    timeoutHandler.removeCallbacks(timeout)
                    return delivered == true
                }
                Shizuku.requestPermission(REQUEST_CODE)
            } catch (error: Throwable) {
                // Callback ko nakami batao — pehle woh
                // bina jawab latka reh jata tha.
                clearPending(listener).forEach { cb ->
                    try { cb(false) } catch (ignored: Throwable) {}
                }
                throw error
            }
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Pehla asal kaam: Shizuku binder se phone ki haalat.
     * READY ho tabhi asal number aate hain — uid 0 matlab
     * root, 2000 matlab shell (wireless debugging wala).
     * Yeh sirf padhna hai, phone me kuch badalta nahi.
     */
    fun info(context: Context): String {
        val current = state(context)
        if (current != State.READY) {
            return "Shizuku taiyaar nahi hai: " + when (current) {
                State.NOT_INSTALLED ->
                    "Shizuku app phone me nahi hai."
                State.NOT_RUNNING ->
                    "Shizuku app hai par service band hai — " +
                        "app khol kar Start dabana hoga."
                State.NO_PERMISSION ->
                    "Shizuku service chalu hai, par Jenna ko " +
                        "anumati nahi mili hai."
                State.READY -> ""
            }
        }
        return try {
            val uid = Shizuku.getUid()
            val who = when (uid) {
                0 -> "root"
                2000 -> "shell"
                else -> "uid $uid"
            }
            val version = Shizuku.getVersion()
            val selinux = try {
                Shizuku.getSELinuxContext().orEmpty()
            } catch (ignored: Throwable) {
                ""
            }
            buildString {
                append("Shizuku taiyaar hai. ")
                append("Chalne wala: $who. ")
                append("Service version: $version.")
                if (selinux.isNotBlank()) {
                    // Seema-band: binder se aaya text
                    // bina seema tool-natije me nahi
                    // jayega.
                    append(
                        " SELinux: " +
                            PromptFence.strip(
                                selinux.take(120)
                            ) + "."
                    )
                }
            }
        } catch (error: Throwable) {
            "Shizuku se haalat nahi mili: " +
                PromptFence.strip(
                    CrashRecorder.cleanMessage(
                        error.message
                            ?: error.javaClass.simpleName
                    )
                )
        }
    }
}
