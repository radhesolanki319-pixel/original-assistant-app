package com.radhe.assistant.service

import android.content.Context
import android.content.pm.PackageManager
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

    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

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
                onResult(true)
                return true
            }
            lateinit var listener: Shizuku.OnRequestPermissionResultListener
            listener = Shizuku.OnRequestPermissionResultListener { code, result ->
                if (code == REQUEST_CODE) {
                    try {
                        Shizuku.removeRequestPermissionResultListener(listener)
                    } catch (ignored: Throwable) {
                    }
                    onResult(result == PackageManager.PERMISSION_GRANTED)
                }
            }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQUEST_CODE)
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
                    append(" SELinux: $selinux.")
                }
            }
        } catch (error: Throwable) {
            "Shizuku se haalat nahi mili: " +
                (error.message ?: error.javaClass.simpleName)
        }
    }
}
