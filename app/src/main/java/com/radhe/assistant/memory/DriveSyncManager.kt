package com.radhe.assistant.memory

import com.radhe.assistant.providers.jsonTooDeep

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.lang.ref.WeakReference
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.tools.ShellBackupGate
import org.json.JSONObject

/**
 * Google Drive backup sync — Antigravity v165-v174
 * wala kaam local source me port (2026-12-17).
 *
 * Raasta: Android ke AccountManager se Google
 * account chuno, drive.file scope ki anumati do,
 * token phone ke system se milta hai (OAuth client
 * package + signing mohar se bandha hai — Google
 * Cloud me 'Jenna Drive Sync' Android client bana
 * hai, scope sirf drive.file, app In production).
 * Token kabhi disk/backup/chat me nahi rakha jata;
 * sirf account email, Drive file id aur aakhri
 * sync ki haalat prefs (jenna_drive_sync) me hai.
 *
 * Ek hi file 'jenna-drive-backup.zip' Drive par
 * rehti hai — pehli baar banti hai, baad me wahi
 * update hoti hai (PATCH media), doosri copy nahi
 * banti. Backup zip SmartMemoryBackup banata hai:
 * chat, yaad, safe settings — API key, login
 * token, password kabhi nahi.
 *
 * needs_restore_check: naya connect hone par Drive
 * par purana backup mile toh pehle user Restore ya
 * Backup Now chune — tab tak auto-sync nahi chalta,
 * taaki khaali/nayi chat purane backup ko kuchal
 * na de.
 */
object DriveSyncManager {

    private const val BACKUP_FILENAME =
        "jenna-drive-backup.zip"
    private const val DRIVE_SCOPE =
        "oauth2:https://www.googleapis.com/auth/drive.file"
    private const val PREFS_NAME = "jenna_drive_sync"
    private const val KEY_ACCOUNT_EMAIL =
        "drive_account_email"
    private const val KEY_FILE_ID = "drive_file_id"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    // Cloud file ka woh modifiedTime jo hamne aakhri
    // baar dekha/rakha tha (server ghadi). Isse naya
    // modifiedTime = kisi aur ne (dusra phone) wahi
    // file badli hai — upload se pehle rokna hai.
    private const val KEY_CLOUD_MODIFIED_AT =
        "cloud_modified_at"
    private const val KEY_LAST_STATUS = "last_sync_status"
    private const val KEY_NEEDS_RESTORE_CHECK =
        "needs_restore_check"
    private const val REQ_PICK_ACCOUNT = 9150
    private const val REQ_CONSENT = 9151
    // Download ki kul seema — Drive par usi naam ki
    // bahut badi file ho toh cache/disk nahi bharega.
    private const val MAX_DOWNLOAD_BYTES =
        512L * 1024L * 1024L

    private val sSyncBusy = AtomicBoolean(false)

    // Kul deadline (watchdog): per-call timeout akela
    // kaafi nahi tha — slow-drip download (59s par ek
    // byte), atka upload write, 20 page suchi, hazaaron
    // trash PATCH, auth-retry dobara upload — har call
    // seema me, kul kaam bina seema ke. Busy+shell-gate
    // hamesha atke rehte the, disconnect bhi nahi
    // kholta tha. Ab har sync kaam ki kul ghadi hai:
    // har network kadam/loop use jaanchta hai, aur
    // watchdog samay par chalta connection kaat deta
    // hai (atka write/read wahi rukega). Busy/gate
    // sirf kaam ke finally me chhut-te hain — beech
    // me zabardasti kholna do kaam ek hi Drive file
    // par chala deta.
    private const val SYNC_DEADLINE_MS =
        20L * 60L * 1000L
    private val sSyncOp = AtomicLong(0L)
    private val sSyncDeadlineAt = AtomicLong(0L)

    @Volatile
    private var sActiveConnection: HttpURLConnection? =
        null

    // Haan/mana wale dabbe (adhura backup /
    // restore detail) peeche wale thread ko
    // latch par 5 minute rok te hain. Pehle
    // dabba kahin track nahi hota tha: screen
    // peeche/band ho ya tala lag jaye toh dabba
    // zinda rehta aur thread 5 minute atka
    // rehta (sync busy bhi). Ab har pending
    // confirm yaha darj hai; activity ke
    // pause/destroy/tala raaste
    // dismissPendingConfirm bulate hain —
    // dabba band, latch mana (false) ke saath
    // turant khulta hai.
    private class PendingConfirm {
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)

        @Volatile
        var dialogRef: WeakReference<AlertDialog>? = null

        @Volatile
        var cancelled = false

        fun finish(ok: Boolean) {
            if (ok && !cancelled) approved.set(true)
            latch.countDown()
        }
    }

    private val pendingConfirms =
        java.util.Collections.synchronizedSet(
            mutableSetOf<PendingConfirm>()
        )

    /** Khula/pending haan-dabba band karo, mana
     *  maan kar latch kholo. Haan pehle hi dab
     *  chuki ho (latch khul chuka) toh natija
     *  nahi badlega. */
    fun dismissPendingConfirm() {
        val pending = synchronized(pendingConfirms) {
            val copy = pendingConfirms.toList()
            pendingConfirms.clear()
            copy
        }
        for (confirm in pending) {
            if (confirm.latch.count > 0L) {
                confirm.cancelled = true
                confirm.approved.set(false)
                confirm.latch.countDown()
            }
            try {
                confirm.dialogRef?.get()?.dismiss()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Dabba UI thread par dikhao, peeche wala
     *  thread latch par ruke. Darj show se
     *  PEHLE hota hai, taaki UI runnable chalne
     *  se pehle pause/destroy aaye toh bhi
     *  dabba khulega hi nahi aur latch mana
     *  ke saath khul jayega. */
    private fun awaitConfirm(
        activity: Activity,
        build: (PendingConfirm) -> AlertDialog
    ): Boolean {
        val confirm = PendingConfirm()
        pendingConfirms.add(confirm)
        try {
            try {
                activity.runOnUiThread {
                    try {
                        if (confirm.cancelled ||
                            activity.isFinishing ||
                            activity.isDestroyed ||
                            driveLocked(activity)
                        ) {
                            confirm.finish(false)
                            return@runOnUiThread
                        }
                        val dialog = build(confirm)
                        confirm.dialogRef =
                            WeakReference(dialog)
                        dialog.setOnDismissListener {
                            // Dabba kisi bhi raaste
                            // band ho, latch atka na
                            // rahe; haan pehle set ho
                            // chuki ho toh wahi rahegi.
                            confirm.latch.countDown()
                        }
                        if (confirm.cancelled) {
                            confirm.approved.set(false)
                            confirm.latch.countDown()
                            try {
                                dialog.dismiss()
                            } catch (ignored: Throwable) {
                            }
                        }
                    } catch (ignored: Throwable) {
                        confirm.finish(false)
                    }
                }
            } catch (ignored: Throwable) {
                return false
            }
            return try {
                confirm.latch.await(5, TimeUnit.MINUTES) &&
                    confirm.approved.get() &&
                    !confirm.cancelled
            } catch (ignored: Throwable) {
                false
            }
        } finally {
            pendingConfirms.remove(confirm)
        }
    }

    private class DeadlineExceededException :
        Exception(
            "Drive kaam samay seema paar kar gaya, " +
                "roka gaya — phir try karo"
        )

    /** Natija: kaam number, 0 = pehle se chal raha. */
    private fun beginSync(): Long {
        if (!sSyncBusy.compareAndSet(false, true)) {
            return 0L
        }
        val op = sSyncOp.incrementAndGet()
        sSyncDeadlineAt.set(
            System.currentTimeMillis() + SYNC_DEADLINE_MS
        )
        try {
            Handler(Looper.getMainLooper()).postDelayed({
                if (sSyncOp.get() == op &&
                    sSyncBusy.get()
                ) {
                    try {
                        sActiveConnection?.disconnect()
                    } catch (ignored: Throwable) {
                    }
                }
            }, SYNC_DEADLINE_MS)
        } catch (ignored: Throwable) {
        }
        return op
    }

    private fun endSync(op: Long) {
        if (op != 0L && sSyncOp.get() == op) {
            sSyncDeadlineAt.set(0L)
            sActiveConnection = null
            sSyncBusy.set(false)
        }
    }

    private fun checkDeadline() {
        val deadline = sSyncDeadlineAt.get()
        if (deadline > 0L &&
            System.currentTimeMillis() > deadline
        ) {
            throw DeadlineExceededException()
        }
    }

    // Account badlav/disconnect peedhi badha deta hai.
    // Chalta sync purani peedhi pakde rehta hai; uske
    // prefs-likhai/trash kadam naye account par kabhi
    // nahi lagenge (purani file-id naye naam par ja
    // kar restore-check band kar deti thi).
    private val sAccountGeneration = AtomicLong(0L)

    private class AccountChangedException :
        Exception("Drive account badal gaya")

    // Download ke baad andar ka haal dekh kar user ne
    // haan nahi di (mana / dabba band / samay paar).
    private class RestoreDeclinedException :
        Exception("Restore par haan nahi mili")

    private fun accountCurrent(
        context: Context, email: String, generation: Long
    ): Boolean =
        generation == sAccountGeneration.get() &&
            prefString(prefs(context), KEY_ACCOUNT_EMAIL) ==
                email

    private fun requireAccountCurrent(
        context: Context, email: String, generation: Long
    ) {
        if (!accountCurrent(context, email, generation)) {
            throw AccountChangedException()
        }
    }

    @Volatile
    private var sStatusRef: java.lang.ref.WeakReference<TextView>? =
        null

    @Volatile
    private var sConnectBtnRef:
        java.lang.ref.WeakReference<Button>? = null

    private class DriveFileMeta(
        val id: String,
        val sizeBytes: Long,
        val modifiedAtMs: Long = 0L
    )

    private class HttpAuthException(
        message: String
    ) : Exception(message)

    // Token revoke/consent wapas chahiye — system ka
    // consent dabba (KEY_INTENT) saath rakho, taaki
    // Backup Now/Restore wahi se anumati maang sake.
    // Pehle yeh intent phenk diya jata tha aur sirf
    // "Drive token nahi mila" par baat atak jati thi.
    private class ConsentNeededException(
        val consentIntent: Intent?
    ) : Exception("Drive permission phir chahiye")

    // Consent ke baad kaun sa kaam aage badhe
    // ("backup"/"restore"; null = sirf connect-check).
    @Volatile
    private var sPendingConsentAction: String? = null

    // Consent ke baad wale backup ke saath user ki
    // "cloud backup kuchal do" wali pakki haan
    // (forceOverwriteNewer) bhi bachi rahe — pehle
    // consent retry use bhool jata tha aur backup
    // phir "nayi cloud copy" par ruk jata tha,
    // haan ke bawjud. Sirf pending "backup" ke
    // saath jeeta hai; kaam uthte hi saaf.
    @Volatile
    private var sPendingConsentForceOverwrite = false

    // Haan ke samay ki cloud pehchan (§411): kis
    // file id / kis modifiedTime ko kuchalne ki
    // haan mili thi. Upload par pehchan badli mile
    // toh haan purani pad gayi — ruk kar dobara
    // haan, dusre phone ki taaza backup bina
    // poochhe nahi kuchlegi. Consent round-trip
    // me bhi yahi pin bachta hai.
    @Volatile
    private var sPendingConsentForcePinId: String? = null
    @Volatile
    private var sPendingConsentForcePinMs = 0L

    // Ek user-tap par consent dabba sirf ek baar.
    // Consent OK ke baad bhi auth fail ho (anumati
    // turant wapas li gayi / file permission na
    // sudhra) toh pehle dabba baar-baar khulta tha,
    // bina ruke. Naya tap ginati phir se shuru karta
    // hai; consent ke baad wala apne-aap ka retry
    // nahi karta.
    private val sConsentAttempts = AtomicInteger(0)

    // §472: consent intent na mile toh launchConsent
    // authorize par lautta tha, token milte hi pending
    // kaam phir chalta, phir wahi auth galti — ginati
    // kabhi badhti hi nahi thi, aseemit loop (zip
    // dobara/dobara upload). Bina-dabbe wala raasta
    // ek user-tap par sirf ek baar.
    private val sNullConsentAttempts = AtomicInteger(0)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE
        )

    // Kharab-type prefs (purana restore / haath se
    // badli file) par getString/getLong/getBoolean
    // ClassCastException dete the — kuch raaste UI
    // thread par bina jaal ke crash, kuch chup-chaap
    // "Off"/purana Synced dikhate the. Safe getter
    // prefs.all se type jaanch kar padhta hai aur
    // kharab key wahi repair kar deta hai.
    private fun prefString(
        store: SharedPreferences, key: String
    ): String {
        val value = try {
            store.all[key]
        } catch (ignored: Throwable) {
            null
        }
        if (value is String) return value
        if (value != null) {
            try {
                store.edit().remove(key).commit()
            } catch (ignored: Throwable) {
            }
        }
        return ""
    }

    private fun prefLong(
        store: SharedPreferences, key: String
    ): Long {
        val value = try {
            store.all[key]
        } catch (ignored: Throwable) {
            null
        }
        if (value is Number) return value.toLong()
        if (value != null) {
            try {
                store.edit().remove(key).commit()
            } catch (ignored: Throwable) {
            }
        }
        return 0L
    }

    /** needs_restore_check ke liye: kharab type =
     *  true maano, warna auto-sync purana cloud
     *  backup kuchal sakta hai. */
    private fun prefRestoreCheck(
        store: SharedPreferences
    ): Boolean {
        val value = try {
            store.all[KEY_NEEDS_RESTORE_CHECK]
        } catch (ignored: Throwable) {
            null
        }
        if (value is Boolean) return value
        if (value != null) {
            try {
                store.edit()
                    .putBoolean(KEY_NEEDS_RESTORE_CHECK, true)
                    .commit()
            } catch (ignored: Throwable) {
            }
            return true
        }
        return false
    }

    // Is process me setStatus se gaya aakhri text.
    // Process marne ke baad purana "chal raha hai"
    // status hamesha ke liye khada rehta tha —
    // refreshUi use pehchan kar badal deta hai,
    // par is process ka zinda status nahi chhuta.
    @Volatile
    private var sLiveStatus: String? = null

    /** Jenna page ke Settings dabbe ke liye chhoti haalat. */
    fun shortStatus(context: Context): String = try {
        val email = prefString(prefs(context), KEY_ACCOUNT_EMAIL)
        when {
            email.isBlank() -> "Off"
            prefLong(prefs(context), KEY_LAST_SYNC_AT) > 0L ->
                "Connected"
            else -> "Setup"
        }
    } catch (ignored: Throwable) {
        "Off"
    }

    // --------------------------------------------------
    // Settings card + dialog
    // --------------------------------------------------

    fun attachSettingsCard(
        activity: Activity,
        parent: LinearLayout
    ) {
        try {
            parent.addView(buildDrivePanel(activity, false))
        } catch (ignored: Throwable) {
        }
    }

    fun openDriveDialog(activity: Activity) {
        try {
            val panel = buildDrivePanel(activity, true)
            val scroll = ScrollView(activity)
            scroll.addView(panel)
            AlertDialog.Builder(activity)
                .setTitle("Google Drive Backup Sync")
                .setView(scroll)
                .setNegativeButton("Band Karo", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun buildDrivePanel(
        activity: Activity,
        inDialog: Boolean
    ): LinearLayout {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density).toInt()
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12f) }
        }
        if (!inDialog) {
            panel.addView(TextView(activity).apply {
                text = "Google Drive Backup Sync"
                textSize = 16f
                setTextColor(Color.parseColor("#EDEDED"))
            })
        }
        panel.addView(TextView(activity).apply {
            text = "Scope: sirf drive.file (ek hi file " +
                "'jenna-drive-backup.zip'). Chat, yaad, " +
                "workspace, samay-kaam, MCP/plugin, " +
                "skills aur safe settings backup hoti " +
                "hain; API keys, tokens aur passwords " +
                "kabhi nahi jate."
            textSize = 13f
            setTextColor(Color.parseColor("#9B9B9B"))
            setPadding(0, dp(6f), 0, dp(6f))
        })
        val status = TextView(activity).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#EDEDED"))
            setPadding(0, dp(4f), 0, dp(4f))
        }
        sStatusRef = java.lang.ref.WeakReference(status)
        panel.addView(status)
        val connectBtn = makeButton(activity, density, true)
        sConnectBtnRef =
            java.lang.ref.WeakReference(connectBtn)
        connectBtn.setOnClickListener {
            val email = prefString(prefs(activity), KEY_ACCOUNT_EMAIL)
            if (email.isBlank()) {
                launchAccountPicker(activity)
            } else {
                showDisconnectOrSwitchDialog(activity, email)
            }
        }
        panel.addView(connectBtn)
        val backupBtn = makeButton(activity, density, false)
        backupBtn.text = "Backup Now"
        backupBtn.setOnClickListener {
            manualBackupNow(activity)
        }
        panel.addView(backupBtn)
        val restoreBtn = makeButton(activity, density, false)
        restoreBtn.text = "Restore Backup"
        restoreBtn.setOnClickListener {
            confirmAndRestore(activity)
        }
        panel.addView(restoreBtn)
        refreshUi(activity)
        return panel
    }

    private fun makeButton(
        context: Context,
        density: Float,
        primary: Boolean
    ): Button {
        fun dp(value: Float): Int = (value * density).toInt()
        return Button(context).apply {
            isAllCaps = false
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(
                Color.parseColor(
                    if (primary) "#171717" else "#EDEDED"
                )
            )
            setBackgroundColor(
                Color.parseColor(
                    if (primary) "#B7D8A8" else "#262626"
                )
            )
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
    }

    private fun refreshUi(activity: Activity) {
        try {
            val store = prefs(activity)
            val email =
                prefString(store, KEY_ACCOUNT_EMAIL)
            val lastSync = prefLong(store, KEY_LAST_SYNC_AT)
            var lastStatus =
                prefString(store, KEY_LAST_STATUS)
            // Purana atka "chal raha hai" status:
            // process beech me mara ho toh busy saaf
            // hai par text hamesha khada rehta tha.
            // Is process ka zinda status (sLiveStatus)
            // kabhi nahi chhuta.
            if (!sSyncBusy.get() &&
                lastStatus != sLiveStatus &&
                (lastStatus.endsWith("...") ||
                    "rahi hu" in lastStatus ||
                    "chal raha" in lastStatus ||
                    "ho rahi hai" in lastStatus ||
                    "ho raha hai" in lastStatus)
            ) {
                lastStatus = "Pichhla Drive kaam pura " +
                    "nahi hua — Backup Now ya Restore " +
                    "phir dabao."
                try {
                    store.edit()
                        .putString(KEY_LAST_STATUS, lastStatus)
                        .commit()
                } catch (ignored: Throwable) {
                }
            }
            val statusText = when {
                email.isBlank() -> "Abhi Drive connect nahi hai"
                lastSync > 0L -> {
                    val whenText = SimpleDateFormat(
                        "dd MMM HH:mm", Locale.getDefault()
                    ).format(Date(lastSync))
                    "Drive Connected ($email)\n" +
                        "Last Sync: $whenText" +
                        if (lastStatus.isNotBlank()) {
                            "\n$lastStatus"
                        } else {
                            ""
                        }
                }
                else -> "Account: $email\n" +
                    lastStatus.ifBlank {
                        "Setup chal raha hai..."
                    }
            }
            sStatusRef?.get()?.text = statusText
            sConnectBtnRef?.get()?.text = if (email.isBlank()) {
                "Connect Google Drive"
            } else {
                "Drive Connected ($email)"
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun setStatus(activity: Activity, text: String) {
        sLiveStatus = text
        try {
            prefs(activity).edit()
                .putString(KEY_LAST_STATUS, text)
                .commit()
        } catch (ignored: Throwable) {
        }
        activity.runOnUiThread {
            try {
                sStatusRef?.get()?.text = text
                refreshUi(activity)
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun toast(activity: Activity, text: String) {
        activity.runOnUiThread {
            try {
                Toast.makeText(
                    activity, text, Toast.LENGTH_LONG
                ).show()
            } catch (ignored: Throwable) {
            }
        }
    }

    // --------------------------------------------------
    // Account chunna + anumati
    // --------------------------------------------------

    private fun launchAccountPicker(activity: Activity) {
        try {
            val intent = AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"),
                null, null, null, null
            )
            activity.startActivityForResult(
                intent, REQ_PICK_ACCOUNT
            )
        } catch (error: Throwable) {
            toast(
                activity,
                "Account picker error: " + errText(error)
            )
        }
    }

    fun onActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        try {
            when (requestCode) {
                REQ_PICK_ACCOUNT -> {
                    if (resultCode != Activity.RESULT_OK ||
                        data == null
                    ) {
                        return
                    }
                    // Picker khule rehte sync shuru ho
                    // gaya ho toh account abhi nahi
                    // badlega: chalta kaam purane account
                    // par hai, beech me badlav uske
                    // prefs/trash naye par le jata tha.
                    // Mana karo, user khatam hone par
                    // phir chune.
                    if (sSyncBusy.get()) {
                        toast(
                            activity,
                            "Backup/restore chal raha hai — " +
                                "khatam hone ke baad " +
                                "account badlo"
                        )
                        setStatus(
                            activity,
                            "Account nahi badla: backup/" +
                                "restore chal raha hai. " +
                                "Khatam hone par phir " +
                                "account chuno."
                        )
                        return
                    }
                    val accountType = data.getStringExtra(
                        AccountManager.KEY_ACCOUNT_TYPE
                    )
                    if (!accountType.isNullOrBlank() &&
                        accountType != "com.google"
                    ) {
                        return
                    }
                    val email = data.getStringExtra(
                        AccountManager.KEY_ACCOUNT_NAME
                    ) ?: data.getStringExtra("authAccount")
                        ?: return
                    sAccountGeneration.incrementAndGet()
                    sPendingConsentAction = null
                    sPendingConsentForceOverwrite = false
                    val pendingPinId =
                        sPendingConsentForcePinId
                    val pendingPinMs =
                        sPendingConsentForcePinMs
                    sPendingConsentForcePinId = null
                    sPendingConsentForcePinMs = 0L
                    sConsentAttempts.set(0)
                    sNullConsentAttempts.set(0)
                    // Naya account = purane account ki
                    // file id aur sync samay bekaar hai.
                    // File id reh jaye toh upload purani
                    // file ko naye account se PATCH
                    // karta tha (403 par har baar fail).
                    prefs(activity).edit()
                        .putString(KEY_ACCOUNT_EMAIL, email)
                        .remove(KEY_FILE_ID)
                        .remove(KEY_LAST_SYNC_AT)
                        .remove(KEY_CLOUD_MODIFIED_AT)
                        .putBoolean(
                            KEY_NEEDS_RESTORE_CHECK, true
                        )
                        .putString(
                            KEY_LAST_STATUS,
                            "Permission maang rahi hu..."
                        )
                        .commit()
                    sLiveStatus = "Permission maang rahi hu..."
                    refreshUi(activity)
                    authorizeAccountAndCheckDrive(activity, email)
                }
                REQ_CONSENT -> {
                    val email = prefString(prefs(activity), KEY_ACCOUNT_EMAIL)
                    val pending = sPendingConsentAction
                    val pendingForce =
                        sPendingConsentForceOverwrite
                    val pendingPinId =
                        sPendingConsentForcePinId
                    val pendingPinMs =
                        sPendingConsentForcePinMs
                    sPendingConsentAction = null
                    sPendingConsentForceOverwrite = false
                    sPendingConsentForcePinId = null
                    sPendingConsentForcePinMs = 0L
                    if (resultCode == Activity.RESULT_OK &&
                        email.isNotBlank()
                    ) {
                        // Consent jis kaam ke beech me aaya
                        // tha wahi aage badhe — user ko
                        // phir se dabana nahi padega.
                        when (pending) {
                            "backup" -> manualBackupNow(
                                activity,
                                userInitiated = false,
                                forceOverwriteNewer =
                                    pendingForce,
                                forcePinId = pendingPinId,
                                forcePinMs = pendingPinMs
                            )
                            "restore" -> startRestore(
                                activity, email,
                                userInitiated = false
                            )
                            else ->
                                authorizeAccountAndCheckDrive(
                                    activity, email
                                )
                        }
                    } else {
                        setStatus(
                            activity,
                            "Drive permission cancel hui."
                        )
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun authorizeAccountAndCheckDrive(
        activity: Activity,
        email: String
    ) {
        val generation = sAccountGeneration.get()
        try {
            val account = Account(email, "com.google")
            AccountManager.get(activity).getAuthToken(
                account, DRIVE_SCOPE, null, activity,
                { future ->
                    try {
                        if (!accountCurrent(
                                activity, email, generation
                            )
                        ) {
                            return@getAuthToken
                        }
                        val bundle = future.result
                        val consent = bundle
                            .getParcelable<Intent>(
                                AccountManager.KEY_INTENT
                            )
                        if (consent != null) {
                            // Yeh dabba bhi ginati me —
                            // seedha kholne se ek-koshish
                            // seema bypass ho jati thi.
                            launchConsent(
                                activity, email, consent,
                                sPendingConsentAction
                            )
                            return@getAuthToken
                        }
                        val token = bundle.getString(
                            AccountManager.KEY_AUTHTOKEN
                        )
                        if (token.isNullOrBlank()) {
                            setStatus(
                                activity,
                                "Drive token nahi mila."
                            )
                            return@getAuthToken
                        }
                        // Consent ke liye ruka kaam token
                        // milte hi aage badhe, connect-
                        // check use na roke.
                        val pending = sPendingConsentAction
                        if (pending != null) {
                            val pendingForce =
                                sPendingConsentForceOverwrite
                            sPendingConsentAction = null
                            sPendingConsentForceOverwrite =
                                false
                            val pendingPinId =
                                sPendingConsentForcePinId
                            val pendingPinMs =
                                sPendingConsentForcePinMs
                            sPendingConsentForcePinId = null
                            sPendingConsentForcePinMs = 0L
                            when (pending) {
                                "backup" -> manualBackupNow(
                                    activity,
                                    userInitiated = false,
                                    forceOverwriteNewer =
                                        pendingForce,
                                    forcePinId = pendingPinId,
                                    forcePinMs = pendingPinMs
                                )
                                "restore" -> startRestore(
                                    activity, email,
                                    userInitiated = false
                                )
                            }
                            return@getAuthToken
                        }
                        runInThread {
                            // Connect-check bhi wahi taala
                            // lega jo Backup Now/auto-sync
                            // lete hain — warna dono ek
                            // saath pehli file bana kar
                            // Drive par dohri copy chhod
                            // dete the.
                            val syncOp = beginSync()
                            if (syncOp == 0L) {
                                setStatus(
                                    activity,
                                    "Sync pehle se chal " +
                                        "raha hai..."
                                )
                                return@runInThread
                            }
                            try {
                                // Mara cached token: upload/
                                // restore wala hi raasta —
                                // invalidate, taaza token,
                                // ek retry. Consent chahiye
                                // ho toh blocking wala
                                // ConsentNeeded phenkega aur
                                // neeche wala catch consent
                                // dabba kholega.
                                val existing = try {
                                    findExistingDriveFile(token)
                                } catch (
                                    auth: HttpAuthException
                                ) {
                                    try {
                                        AccountManager
                                            .get(activity)
                                            .invalidateAuthToken(
                                                "com.google", token
                                            )
                                    } catch (
                                        ignored: Throwable
                                    ) {
                                    }
                                    val fresh =
                                        blockingGetAuthToken(
                                            activity, email
                                        ) ?: throw IllegalStateException(
                                            "Fresh Drive " +
                                                "token nahi mila"
                                        )
                                    findExistingDriveFile(fresh)
                                }
                                if (existing != null) {
                                    requireAccountCurrent(
                                        activity, email,
                                        generation
                                    )
                                    // §425: cloud samay bhi
                                    // rakho — warna Backup
                                    // Now ki haan-pin sirf
                                    // file id par bandhti
                                    // thi, samay par nahi;
                                    // dusra phone beech me
                                    // PATCH kar de toh
                                    // taaza backup purani
                                    // haan se kuchal jata.
                                    val edit =
                                        prefs(activity).edit()
                                            .putString(
                                                KEY_FILE_ID,
                                                existing.id
                                            )
                                    if (existing
                                            .modifiedAtMs > 0L
                                    ) {
                                        edit.putLong(
                                            KEY_CLOUD_MODIFIED_AT,
                                            existing
                                                .modifiedAtMs
                                        )
                                    }
                                    edit.commit()
                                    setStatus(
                                        activity,
                                        "Connected! Cloud " +
                                            "backup mila (" +
                                            (existing.sizeBytes /
                                                1024) +
                                            " KB). Restore ya " +
                                            "Backup Now dabao."
                                    )
                                } else {
                                    // Cloud khaali sabit hai —
                                    // kuchalne ko kuch nahi,
                                    // restore-check yahi khatam.
                                    // Warna zip/upload fail par
                                    // auto-sync hamesha ruka
                                    // rehta tha.
                                    requireAccountCurrent(
                                        activity, email,
                                        generation
                                    )
                                    prefs(activity).edit()
                                        .putBoolean(
                                            KEY_NEEDS_RESTORE_CHECK,
                                            false
                                        )
                                        .commit()
                                    setStatus(
                                        activity,
                                        "Connected! Pehli " +
                                            "backup bana " +
                                            "rahi hu..."
                                    )
                                    // Shell chal raha ho toh
                                    // zip aadhi file se ban
                                    // sakti thi — darwaza
                                    // build se upload tak.
                                    val gateRefusal =
                                        ShellBackupGate
                                            .tryBeginBackupOrRestore()
                                    if (gateRefusal != null) {
                                        setStatus(
                                            activity,
                                            "Connected! Pehli " +
                                                "backup abhi nahi " +
                                                "bani: " +
                                                gateRefusal
                                        )
                                    } else try {
                                        // Mirror upload ke baad,
                                        // sirf poore backup par:
                                        // pehle build ke andar
                                        // mirror ho jata tha,
                                        // upload fail/adhura ho
                                        // tab bhi achhi Downloads
                                        // copy kuchal jati thi.
                                        val zip =
                                            SmartMemoryBackup
                                                .buildDriveBackupZip(
                                                    activity,
                                                    mirror = false
                                                )
                                        val buildWarning =
                                            SmartMemoryBackup
                                                .lastDriveBuildWarning
                                        if (zip == null) {
                                            setStatus(
                                                activity,
                                                SmartMemoryBackup
                                                    .lastDriveBuildProblem
                                                    ?: "Local backup " +
                                                    "zip nahi ban " +
                                                    "payi."
                                            )
                                        } else if (
                                            !buildWarning
                                                .isNullOrBlank() &&
                                            !confirmIncompleteBackup(
                                                activity,
                                                buildWarning
                                            )
                                        ) {
                                            setStatus(
                                                activity,
                                                "Adhura backup " +
                                                    "nahi chadhaya — " +
                                                    buildWarning
                                            )
                                        } else {
                                            uploadOrUpdateSingleFile(
                                                activity, email,
                                                zip, generation
                                            )
                                            requireAccountCurrent(
                                                activity, email,
                                                generation
                                            )
                                            prefs(activity).edit()
                                                .putBoolean(
                                                    KEY_NEEDS_RESTORE_CHECK,
                                                    false
                                                )
                                                .commit()
                                            if (buildWarning
                                                    .isNullOrBlank()
                                            ) {
                                                SmartMemoryBackup
                                                    .mirrorLatestBackup(
                                                        activity, zip
                                                    )
                                            }
                                        }
                                    } finally {
                                        ShellBackupGate
                                            .endBackupOrRestore()
                                    }
                                }
                                activity.runOnUiThread {
                                    refreshUi(activity)
                                }
                            } catch (
                                changed: AccountChangedException
                            ) {
                                // Naya account apni jaanch
                                // khud karega; purana chup.
                            } catch (
                                consent: ConsentNeededException
                            ) {
                                if (accountCurrent(
                                        activity, email,
                                        generation
                                    )
                                ) {
                                    launchConsent(
                                        activity, email,
                                        consent.consentIntent,
                                        null
                                    )
                                }
                            } catch (
                                auth: HttpAuthException
                            ) {
                                // Taaza token par bhi anumati
                                // nahi — backup/restore wala
                                // hi raasta, consent dabba.
                                if (accountCurrent(
                                        activity, email,
                                        generation
                                    )
                                ) {
                                    launchConsent(
                                        activity, email,
                                        null, null
                                    )
                                }
                            } catch (error: Throwable) {
                                // Account badal chuka ho
                                // toh purani galti naye
                                // account ka status nahi
                                // kuchlegi.
                                if (accountCurrent(
                                        activity, email,
                                        generation
                                    )
                                ) {
                                    setStatus(
                                        activity,
                                        "Drive check fail: " +
                                            errText(error)
                                    )
                                }
                            } finally {
                                endSync(syncOp)
                            }
                        }
                    } catch (error: Throwable) {
                        setStatus(
                            activity,
                            "Drive auth error: " +
                                errText(error)
                        )
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (error: Throwable) {
            setStatus(
                activity, "Drive auth error: " + errText(error)
            )
        }
    }

    /**
     * Consent dabba kholo; intent na ho toh activity
     * wala getAuthToken raasta wahi dabba layega.
     * [pendingAction] consent ke baad aage badhega.
     */
    private fun launchConsent(
        activity: Activity,
        email: String,
        consentIntent: Intent?,
        pendingAction: String?,
        // null = pehle se rakhi haan waise hi rahe
        // (authorize wala raasta pending kaam ko
        // dobara yahi laata hai); asal backup se
        // aayi haan yahi bandhti hai.
        forceOverwriteNewer: Boolean? = null,
        forcePinId: String? = null,
        forcePinMs: Long = 0L
    ) {
        if (sConsentAttempts.get() >= 1) {
            // Ek baar dabba dikh chuka, phir bhi auth
            // nahi sudhra — dobara kholna loop hai.
            // User khud Backup Now/Restore dabaye toh
            // ginati nayi hogi.
            sPendingConsentAction = null
            sPendingConsentForceOverwrite = false
            sPendingConsentForcePinId = null
            sPendingConsentForcePinMs = 0L
            setStatus(
                activity,
                "Drive permission ek baar maang li, " +
                    "phir bhi nahi mili. Thodi der baad " +
                    "Backup Now ya Restore dabakar " +
                    "phir try karo."
            )
            return
        }
        sPendingConsentAction = pendingAction
        if (pendingAction != "backup") {
            sPendingConsentForceOverwrite = false
            sPendingConsentForcePinId = null
            sPendingConsentForcePinMs = 0L
        } else if (forceOverwriteNewer != null) {
            sPendingConsentForceOverwrite =
                forceOverwriteNewer
            sPendingConsentForcePinId = forcePinId
            sPendingConsentForcePinMs = forcePinMs
        }
        setStatus(
            activity, "Drive permission phir chahiye..."
        )
        if (consentIntent == null) {
            // §472: bina-dabbe authorize sirf ek baar;
            // dusri baar wahi auth galti matlab anumati
            // asal me nahi sudhri — loop ki jagah
            // imaandar rukna.
            if (sNullConsentAttempts.incrementAndGet() > 1) {
                sPendingConsentAction = null
                sPendingConsentForceOverwrite = false
                sPendingConsentForcePinId = null
                sPendingConsentForcePinMs = 0L
                setStatus(
                    activity,
                    "Drive permission phir bhi nahi " +
                        "mili. Thodi der baad Backup " +
                        "Now ya Restore dabakar phir " +
                        "try karo."
                )
                return
            }
            // Dabba abhi khula hi nahi — ginati yaha
            // badhayi toh authorize wala raasta asal
            // intent laakar bhi "ek baar maang li"
            // par ruk jata tha, dabba kabhi khulta
            // hi nahi tha. Ginati sirf asal launch par.
            authorizeAccountAndCheckDrive(activity, email)
            return
        }
        sConsentAttempts.incrementAndGet()
        activity.runOnUiThread {
            try {
                activity.startActivityForResult(
                    consentIntent, REQ_CONSENT
                )
            } catch (ignored: Throwable) {
                // Launch gira = dabba dikha hi nahi:
                // ginati wapas, pending kaam bacha
                // rakho — authorize wala raasta asal
                // intent laaye toh wahi kaam aage
                // badhega, ginati wahi badhegi.
                sConsentAttempts.updateAndGet {
                    maxOf(0, it - 1)
                }
                authorizeAccountAndCheckDrive(
                    activity, email
                )
            }
        }
    }

    // §409: Drive ke dabbe alag window hain — Jenna
    // page ka tala-gate unhe nahi rokta tha. Relock
    // ke baad bhi purana dabba upar rehta aur bina
    // PIN backup/restore/disconnect ho sakta tha.
    // Har dabba khulte aur dabte samay tala jaancho.
    private fun driveLocked(activity: Activity): Boolean =
        try {
            AppLock.isLocked(activity)
        } catch (ignored: Throwable) {
            true
        }

    private fun showDisconnectOrSwitchDialog(
        activity: Activity,
        email: String
    ) {
        // §375: backup/restore chalte beech account
        // badalna/disconnect purane account ka data
        // laga kar chup ho jata tha — busy ho toh roko.
        if (driveLocked(activity)) return
        if (sSyncBusy.get()) {
            toast(
                activity,
                "Backup/restore chal raha hai — " +
                    "khatam hone ke baad account badlo"
            )
            return
        }
        try {
            AlertDialog.Builder(activity)
                .setTitle("Google Drive Connected")
                .setMessage(
                    "Abhi $email juda hai. Kya karna hai?"
                )
                .setPositiveButton("Account Badlo") { _, _ ->
                    if (driveLocked(activity)) {
                        // Relock ke baad purana dabba.
                    } else if (sSyncBusy.get()) {
                        toast(
                            activity,
                            "Backup/restore chal raha hai — " +
                                "khatam hone ke baad " +
                                "account badlo"
                        )
                    } else {
                        launchAccountPicker(activity)
                    }
                }
                .setNegativeButton("Disconnect") { _, _ ->
                    if (!driveLocked(activity)) {
                        disconnect(activity)
                    }
                }
                .setNeutralButton("Raho", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun disconnect(activity: Activity) {
        if (sSyncBusy.get()) {
            toast(
                activity,
                "Backup/restore chal raha hai — " +
                    "khatam hone ke baad disconnect karo"
            )
            return
        }
        sAccountGeneration.incrementAndGet()
        sPendingConsentAction = null
        sPendingConsentForceOverwrite = false
        sConsentAttempts.set(0)
        sNullConsentAttempts.set(0)
        try {
            prefs(activity).edit()
                .remove(KEY_ACCOUNT_EMAIL)
                .remove(KEY_FILE_ID)
                .remove(KEY_CLOUD_MODIFIED_AT)
                .remove(KEY_NEEDS_RESTORE_CHECK)
                .putString(KEY_LAST_STATUS, "Disconnected")
                .commit()
            refreshUi(activity)
            toast(activity, "Drive disconnect ho gaya")
        } catch (ignored: Throwable) {
        }
    }

    // --------------------------------------------------
    // Backup / Restore (haath se)
    // --------------------------------------------------

    private fun manualBackupNow(
        activity: Activity,
        userInitiated: Boolean = true,
        forceOverwriteNewer: Boolean = false,
        forcePinId: String? = null,
        forcePinMs: Long = 0L
    ) {
        if (userInitiated) {
            sConsentAttempts.set(0)
            sNullConsentAttempts.set(0)
        }
        val email = prefString(prefs(activity), KEY_ACCOUNT_EMAIL)
        if (email.isBlank()) {
            launchAccountPicker(activity)
            return
        }
        // Restore-check khada hai matlab cloud par
        // backup hai jo is phone ne abhi tak dekhi/
        // li nahi (naya phone, dusre phone ki nayi
        // backup). Bina pakki haan ke Backup Now use
        // kuchal deta tha — khaali nayi chat wala
        // phone asal backup uda sakta tha.
        if (userInitiated && !forceOverwriteNewer &&
            prefRestoreCheck(prefs(activity))
        ) {
            if (driveLocked(activity)) return
            try {
                AlertDialog.Builder(activity)
                    .setTitle("Cloud backup kuchal jayegi?")
                    .setMessage(
                        "Drive par pehle se backup hai " +
                            "jo is phone par Restore nahi " +
                            "hui. Backup Now karne se woh " +
                            "is phone ki poori backup " +
                            "(chat, yaad, workspace, " +
                            "samay-kaam, MCP/plugin, " +
                            "skills, settings) se badal " +
                            "jayegi. Pehle Restore karna " +
                            "hai toh Raho dabao."
                    )
                    .setPositiveButton(
                        "Haan, backup karo"
                    ) { _, _ ->
                        if (!driveLocked(activity)) {
                            manualBackupNow(
                                activity,
                                userInitiated = true,
                                forceOverwriteNewer = true
                            )
                        }
                    }
                    .setNegativeButton("Raho", null)
                    .show()
            } catch (ignored: Throwable) {
                setStatus(
                    activity,
                    "Drive backup roka — pehle Restore " +
                        "dabao, ya Backup Now phir dabao."
                )
            }
            return
        }
        // Haan wali pehchan yahi bandho (§411):
        // consent se aaya pin waisa hi, warna
        // haan ke pal ki prefs pehchan.
        val effectivePinId = if (forceOverwriteNewer) {
            forcePinId ?: prefString(
                prefs(activity), KEY_FILE_ID
            ).ifBlank { null }
        } else {
            null
        }
        val effectivePinMs = if (forceOverwriteNewer) {
            if (forcePinMs > 0L) {
                forcePinMs
            } else {
                prefLong(
                    prefs(activity), KEY_CLOUD_MODIFIED_AT
                )
            }
        } else {
            0L
        }
        val syncOp = beginSync()
        if (syncOp == 0L) {
            toast(activity, "Sync pehle se chal raha hai...")
            return
        }
        val generation = sAccountGeneration.get()
        // Shell ke saath zip bane toh aadhi file cloud
        // par ja sakti thi; local backup/restore ke
        // saath bhi takraav tha. Darwaza build se
        // upload tak band; consent par finally use
        // chhod dega, retry phir le lega.
        val gateRefusal =
            ShellBackupGate.tryBeginBackupOrRestore()
        if (gateRefusal != null) {
            endSync(syncOp)
            setStatus(
                activity, "Drive backup abhi nahi: " +
                    gateRefusal
            )
            return
        }
        setStatus(
            activity,
            "Poori backup (chat, yaad, workspace, " +
                "settings aadi) Drive par upload ho " +
                "rahi hai..."
        )
        val started = runInThread {
            try {
                // Mirror build ke andar nahi: upload
                // safal + poora backup pakka hone par
                // hi Downloads copy badlegi. Adhura
                // backup user ki haan se Drive chadh
                // sakta hai, par achhi mirror copy
                // use nahi kuchlegi.
                val zip = SmartMemoryBackup
                    .buildDriveBackupZip(
                        activity, mirror = false
                    )
                    ?: throw IllegalStateException(
                        SmartMemoryBackup
                            .lastDriveBuildProblem
                            ?: "Local backup zip nahi " +
                            "ban payi."
                    )
                val warning = SmartMemoryBackup
                    .lastDriveBuildWarning
                checkDeadline()
                if (!warning.isNullOrBlank() &&
                    !confirmIncompleteBackup(
                        activity, warning
                    )
                ) {
                    setStatus(
                        activity,
                        "Adhura backup nahi chadhaya — " +
                            warning
                    )
                    return@runInThread
                }
                uploadOrUpdateSingleFile(
                    activity, email, zip, generation,
                    forceOverwriteNewer,
                    forcePinId = effectivePinId,
                    forcePinMs = effectivePinMs
                )
                requireAccountCurrent(
                    activity, email, generation
                )
                prefs(activity).edit()
                    .putBoolean(KEY_NEEDS_RESTORE_CHECK, false)
                    .commit()
                if (warning.isNullOrBlank()) {
                    SmartMemoryBackup.mirrorLatestBackup(
                        activity, zip
                    )
                }
                toast(
                    activity,
                    if (warning.isNullOrBlank()) {
                        "Drive backup ho gaya 😊"
                    } else {
                        "Drive backup ho gaya, par " +
                            "adhura: " + warning
                    }
                )
            } catch (changed: AccountChangedException) {
            } catch (consent: ConsentNeededException) {
                launchConsent(
                    activity, email,
                    consent.consentIntent, "backup",
                    forceOverwriteNewer,
                    effectivePinId, effectivePinMs
                )
            } catch (auth: HttpAuthException) {
                // Taaza token par bhi anumati nahi —
                // consent dabba hi raasta hai.
                launchConsent(
                    activity, email, null, "backup",
                    forceOverwriteNewer,
                    effectivePinId, effectivePinMs
                )
            } catch (error: Throwable) {
                setStatus(
                    activity, "Upload fail: " + errText(error)
                )
            } finally {
                ShellBackupGate.endBackupOrRestore()
                endSync(syncOp)
                activity.runOnUiThread { refreshUi(activity) }
            }
        }
        if (!started) {
            // Thread hi na utha toh busy/gate hamesha
            // atke rehte — yahi chhodo.
            ShellBackupGate.endBackupOrRestore()
            endSync(syncOp)
            setStatus(
                activity,
                "Drive backup shuru nahi ho paya, " +
                    "phir try karo."
            )
        }
    }

    /**
     * Download hui zip ka asal haal dikha kar haan
     * lo (peeche wale thread se bulaya jata hai).
     * Mana, dabba band, screen band, ya 5 minute
     * me jawab na mile — sab par false, restore
     * nahi hoga. Lambi suchi scroll hogi.
     */
    // §409: adhura backup chadhane se pehle pakki
    // haan — pehle chetaavni upload ke BAAD toast me
    // aati thi, achhi cloud copy kuchal chuki hoti
    // thi, jabki status bolta tha "Backup Now
    // dabakar haan karo toh chadh jayega" par haan
    // wala dabba tha hi nahi. Mana/tala/5-minute
    // chuppi = upload nahi.
    private fun confirmIncompleteBackup(
        activity: Activity,
        warning: String
    ): Boolean = awaitConfirm(activity) { confirm ->
        AlertDialog.Builder(activity)
            .setTitle("Backup adhura hai")
            .setMessage(
                warning +
                    "\n\nAdhura backup Drive " +
                    "par chadhane se purani " +
                    "poori cloud copy badal " +
                    "jayegi. Phir bhi chadhau?"
            )
            .setPositiveButton(
                "Haan, chadhao"
            ) { _, _ ->
                confirm.finish(!driveLocked(activity))
            }
            .setNegativeButton("Raho") { _, _ ->
                confirm.finish(false)
            }
            .setOnCancelListener {
                confirm.finish(false)
            }
            .show()
    }

    private fun confirmRestoreDetail(
        activity: Activity,
        detail: String
    ): Boolean = awaitConfirm(activity) { confirm ->
        val density =
            activity.resources.displayMetrics
                .density
        val text = TextView(activity).apply {
            this.text = detail +
                "\n\nAPI keys/tokens change " +
                "nahi hongi. Restore karun?"
            textSize = 14f
            val pad = (16 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(activity)
        scroll.addView(text)
        AlertDialog.Builder(activity)
            .setTitle("Drive backup ke andar yeh hai")
            .setView(scroll)
            .setPositiveButton(
                "Haan, Restore Karo"
            ) { _, _ ->
                confirm.finish(!driveLocked(activity))
            }
            .setNegativeButton("Nahi") { _, _ ->
                confirm.finish(false)
            }
            .setOnCancelListener {
                confirm.finish(false)
            }
            .show()
    }

    private fun confirmAndRestore(activity: Activity) {
        val email = prefString(prefs(activity), KEY_ACCOUNT_EMAIL)
        if (email.isBlank()) {
            launchAccountPicker(activity)
            return
        }
        if (driveLocked(activity)) return
        try {
            AlertDialog.Builder(activity)
                .setTitle("Google Drive se Restore")
                .setMessage(
                    "Drive par rakhi " +
                        "'jenna-drive-backup.zip' download " +
                        "karke wapas layein? Usme chat, " +
                        "yaad, workspace, goals/board, " +
                        "samay-kaam, MCP/plugin, skills " +
                        "aur safe settings ho sakti hain. " +
                        "Download ke baad andar ka asal " +
                        "haal dikha kar ek baar phir " +
                        "poochha jayega — bina us haan ke " +
                        "kuch nahi badlega. API " +
                        "keys/tokens change nahi hongi."
                )
                .setPositiveButton("Restore Karo") { _, _ ->
                    if (!driveLocked(activity)) {
                        startRestore(activity, email)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun startRestore(
        activity: Activity,
        email: String,
        userInitiated: Boolean = true
    ) {
        if (userInitiated) {
            sConsentAttempts.set(0)
            sNullConsentAttempts.set(0)
        }
        val generation = sAccountGeneration.get()
        val syncOp = beginSync()
        if (syncOp == 0L) {
            toast(activity, "Sync busy hai, thoda ruko...")
            return
        }
        // Shell restore ke beech file kuchal sakta tha
        // aur restore phir bhi "poora" bolta tha.
        // Darwaza download se restore lagne tak band.
        val gateRefusal =
            ShellBackupGate.tryBeginBackupOrRestore()
        if (gateRefusal != null) {
            endSync(syncOp)
            setStatus(
                activity, "Drive restore abhi nahi: " +
                    gateRefusal
            )
            return
        }
        setStatus(
            activity, "Drive se backup download ho raha hai..."
        )
        val started = runInThread {
            val tmp = File(
                activity.cacheDir, "drive-restore-tmp.zip"
            )
            try {
                var token = blockingGetAuthToken(activity, email)
                    ?: throw IllegalStateException(
                        "Drive token nahi mila."
                    )
                // Mara token (§384): upload raaste par
                // 401 par invalidate + taaza token +
                // ek retry tha, restore par nahi —
                // consent dabba wahi cached mara token
                // wapas laata tha aur restore har baar
                // 401 par atak jata tha. Ab yahan bhi
                // wahi pattern, phir hi consent.
                fun fetchBackup(tok: String): DriveFileMeta {
                    val found = findExistingDriveFile(tok)
                        ?: throw IllegalStateException(
                            "Drive par " +
                                "'jenna-drive-backup.zip' " +
                                "abhi nahi mili."
                        )
                    if (found.sizeBytes >
                        MAX_DOWNLOAD_BYTES
                    ) {
                        throw IllegalStateException(
                            "Drive backup file bahut " +
                                "badi hai."
                        )
                    }
                    downloadDriveFile(tok, found.id, tmp)
                    return found
                }
                val existing = try {
                    fetchBackup(token)
                } catch (auth: HttpAuthException) {
                    try {
                        AccountManager.get(activity)
                            .invalidateAuthToken(
                                "com.google", token
                            )
                    } catch (ignored: Throwable) {
                    }
                    token = blockingGetAuthToken(
                        activity, email
                    ) ?: throw IllegalStateException(
                        "Fresh Drive token nahi mila"
                    )
                    fetchBackup(token)
                }
                // Account beech me badal/disconnect ho
                // gaya toh purane backup se phone ki
                // chat/yaad mat badlo.
                requireAccountCurrent(
                    activity, email, generation
                )
                // Dusri, asal anumati: download hui zip
                // ke andar ka haal (samay-kaam ke asal
                // prompt, MCP/plugin/skill, provider/
                // persona jaisi settings) dikha kar
                // haan lo. Pehla dabba download se pehle
                // tha — woh andhi anumati thi, kyunki
                // zip me kya hai woh tab pata hi nahi
                // tha. Mana/timeout par kuch nahi
                // badlega, restore-check bhi waisa hi
                // rahega (cloud backup kuchli nahi
                // jayegi). Dabbe wali zip hi lagegi:
                // tmp file cache me hai, darwaza band
                // hai, beech me koi aur use badal nahi
                // sakta.
                val detail = SmartMemoryBackup
                    .describeRestoreZip(tmp)
                if (detail.isBlank()) {
                    // Khaali matlab ya andar padha
                    // nahi gaya, ya chalne-wala hissa
                    // (samay-kaam/MCP/plugin) itna
                    // bada hai ki dabbe me poora
                    // dikh hi nahi sakta — kata
                    // dikha kar haan lene se achha
                    // restore yahi ruke.
                    throw IllegalStateException(
                        "backup ke andar kya hai, woh " +
                            "poora padh/dikha nahi " +
                            "paya (samay-kaam/MCP/" +
                            "plugin bahut zyada ho " +
                            "sakte hain) — restore " +
                            "roka gaya, phone ka data " +
                            "achhuta hai"
                    )
                }
                if (!confirmRestoreDetail(activity, detail)) {
                    throw RestoreDeclinedException()
                }
                requireAccountCurrent(
                    activity, email, generation
                )
                // Restore fail ho toh yeh throw karega —
                // neeche wala "sync ho gaya / restore-
                // check khatam" tab nahi chalega, warna
                // auto-sync achhe cloud backup ko
                // kuchal sakta tha.
                val restoreResult = SmartMemoryBackup
                    .restoreFromZip(activity, tmp) {
                        // Apply ke beech account badle
                        // (picker raasta busy-jaal se
                        // bahar hai) ya deadline paar
                        // ho toh restore beech me ruk
                        // kar rollback karega (§376) —
                        // pehle purane account ka data
                        // lag jata tha, baad wali jaanch
                        // sirf prefs-likhai rokti thi.
                        accountCurrent(
                            activity, email, generation
                        ) && try {
                            checkDeadline(); true
                        } catch (ignored: Throwable) {
                            false
                        }
                    }
                requireAccountCurrent(
                    activity, email, generation
                )
                var result = restoreResult.message
                // Rahasya-aakar par filein chhuti hon
                // toh restore adhura hai: dohri copy
                // trash nahi hogi aur restore-check
                // band nahi hoga — warna baad wala
                // auto-sync cloud copy ko kuchal deta
                // jisme woh filein ab bhi hain.
                if (restoreResult.secretSkipped == 0 &&
                    restoreResult.chatSkipped == 0
                ) {
                    // Restore sabit ho gaya — dohri copy
                    // trash me jayengi (permanent delete
                    // kabhi auto nahi, 30-din grace).
                    val trashFailed = deleteDuplicateCopies(
                        activity, email, generation,
                        token, existing.id
                    )
                    if (trashFailed > 0) {
                        result += " Dohri copy trash nahi " +
                            "hui (" + trashFailed + ")."
                    }
                }
                requireAccountCurrent(
                    activity, email, generation
                )
                prefs(activity).edit().apply {
                    putString(KEY_FILE_ID, existing.id)
                    putBoolean(
                        KEY_NEEDS_RESTORE_CHECK,
                        restoreResult.secretSkipped > 0 ||
                            restoreResult.chatSkipped > 0
                    )
                    putLong(
                        KEY_LAST_SYNC_AT,
                        System.currentTimeMillis()
                    )
                    // Restore ki gayi copy hi ab jaani-
                    // pehchani cloud haalat hai — iske
                    // baad koi aur badle toh upload
                    // rukega.
                    if (existing.modifiedAtMs > 0L) {
                        putLong(
                            KEY_CLOUD_MODIFIED_AT,
                            existing.modifiedAtMs
                        )
                    }
                    // Samay na mile toh purana nishan
                    // waisa hi rahega (parse-fail par
                    // pin nahi hatta) — agli auto
                    // upload fail-closed rukegi.
                }.commit()
                setStatus(activity, result)
                toast(activity, result)
            } catch (changed: AccountChangedException) {
            } catch (declined: RestoreDeclinedException) {
                setStatus(
                    activity,
                    "Restore nahi hua — andar ka haal " +
                        "dekh kar haan nahi mili. Phone " +
                        "ka data aur cloud backup dono " +
                        "waise hi hain."
                )
            } catch (consent: ConsentNeededException) {
                launchConsent(
                    activity, email,
                    consent.consentIntent, "restore"
                )
            } catch (auth: HttpAuthException) {
                launchConsent(
                    activity, email, null, "restore"
                )
            } catch (error: Throwable) {
                setStatus(
                    activity,
                    "Restore fail: " + errText(error)
                )
            } finally {
                // Fail par bhi chat wali tmp copy cache
                // me padi nahi rahegi.
                try {
                    tmp.delete()
                } catch (ignored: Throwable) {
                }
                ShellBackupGate.endBackupOrRestore()
                endSync(syncOp)
                activity.runOnUiThread { refreshUi(activity) }
            }
        }
        if (!started) {
            ShellBackupGate.endBackupOrRestore()
            endSync(syncOp)
            setStatus(
                activity,
                "Drive restore shuru nahi ho paya, " +
                    "phir try karo."
            )
        }
    }

    // --------------------------------------------------
    // Auto-sync (snapshot ke baad)
    // --------------------------------------------------

    /**
     * Auto-sync ka asal natija (§376). Pehle Boolean
     * tha aur skip par bhi true aata tha — enrich
     * khabar me Drive ka zikr hi nahi hota tha, user
     * ko lagta tha sab chadh gaya, aur auto-snapshot
     * nishan busy/restore-check skip par bhi aage
     * badh kar retry 30 minute taal deta tha.
     * UPLOADED = asal chadha. SKIPPED_IDLE = sync ka
     * kaam hi nahi tha (connect nahi / chat khaali).
     * SKIPPED_BLOCKED = Drive juda hai par is baar
     * roka gaya (restore-check / adhura build / dusra
     * sync) — khabar me wajah, nishan aage nahi.
     * FAILED = asal nakami, nishan aage nahi.
     */
    enum class SyncOutcome {
        UPLOADED, SKIPPED_IDLE, SKIPPED_BLOCKED, FAILED
    }
    /** Auto raasta asal me upload karega ya nahi —
     *  Downloads mirror isi par band hai (§373):
     *  restore-check / connect-na-ho haalat me
     *  khaali local haalat achhi mirror copy ko
     *  kuchal deti thi, jabki Drive sahi rukta tha. */
    fun autoSyncWillUpload(
        context: Context,
        messageCount: Int
    ): Boolean {
        return try {
            val store = prefs(context)
            prefString(store, KEY_ACCOUNT_EMAIL)
                .isNotBlank() &&
                messageCount > 0 &&
                !prefRestoreCheck(store) &&
                SmartMemoryBackup
                    .lastDriveBuildWarning
                    .isNullOrBlank()
        } catch (ignored: Throwable) {
            false
        }
    }

    fun syncBackupIfReady(
        context: Context,
        zipFile: File,
        messageCount: Int,
        // Bulane wala khud bole ki yeh zip adhuri
        // hai (enrich kataav/chat-ghayab) — wajah
        // ke saath auto upload rukega. Pehle
        // enrich yeh khabar deta hi nahi tha aur
        // adhuri zip poori cloud copy kuchal deti
        // thi; sirf aadhe-aakar wala jaal tha.
        incompleteReason: String? = null,
        // §425: enrich apni zip ki haalat khud deta
        // hai; purani manual build ki warning us par
        // lagne se poori zip bhi ruk jati thi (aur
        // mirror bhi). Sirf auto-snapshot (jo abhi
        // buildDriveBackupZip se aaya hai) warning
        // dekhega.
        useBuildWarning: Boolean = true
    ): SyncOutcome {
        try {
            val store = prefs(context)
            val email =
                prefString(store, KEY_ACCOUNT_EMAIL)
            if (email.isBlank()) {
                return SyncOutcome.SKIPPED_IDLE
            }
            if (messageCount <= 0) {
                return SyncOutcome.SKIPPED_IDLE
            }
            if (prefRestoreCheck(store)) {
                // Purana backup Drive par ho sakta hai —
                // user ke Restore/Backup Now chune bina
                // auto-sync use kuchal nahi dega.
                return SyncOutcome.SKIPPED_BLOCKED
            }
            // Adhura build (chat kata / file chhuti)
            // auto nahi chadhega (§373) — poori cloud
            // copy adhuri se kuchal jati thi aur auto
            // raaste par chetaavni dikhti bhi nahi thi.
            // Manual Backup Now haan ke saath chadhega.
            // Enrich apni adhuri haalat
            // incompleteReason se deta hai (build
            // warning waha jaan-bujh kar nahi lagti).
            if (!incompleteReason.isNullOrBlank()) {
                try {
                    store.edit().putString(
                        KEY_LAST_STATUS,
                        "Auto Drive backup roka: " +
                            "local backup adhura hai (" +
                            incompleteReason + "). " +
                            "Backup Now dabakar haan " +
                            "karo toh chadh jayega."
                    ).commit()
                } catch (ignored: Throwable) {
                }
                return SyncOutcome.SKIPPED_BLOCKED
            }
            val buildWarning = if (useBuildWarning) {
                SmartMemoryBackup.lastDriveBuildWarning
            } else {
                null
            }
            if (!buildWarning.isNullOrBlank()) {
                try {
                    store.edit().putString(
                        KEY_LAST_STATUS,
                        "Auto Drive backup roka: " +
                            "local backup adhura bana (" +
                            buildWarning + "). Backup " +
                            "Now dabakar haan karo toh " +
                            "chadh jayega."
                    ).commit()
                } catch (ignored: Throwable) {
                }
                return SyncOutcome.SKIPPED_BLOCKED
            }
            val generation = sAccountGeneration.get()
            val syncOp = beginSync()
            if (syncOp == 0L) {
                return SyncOutcome.SKIPPED_BLOCKED
            }
            // Local backup ke andar se aaya ho toh wahi
            // thread darwaza gehraai se le lega; shell
            // chal raha ho toh auto-sync is baar rukega
            // (zip shell ke haath badal sakti thi).
            if (ShellBackupGate
                    .tryBeginBackupOrRestore() != null
            ) {
                endSync(syncOp)
                return SyncOutcome.FAILED
            }
            try {
                uploadOrUpdateSingleFile(
                    context, email, zipFile, generation,
                    shrinkageGuard = true,
                    // §425: status me "adhura" sirf
                    // isi zip ki warning par lagega,
                    // purani manual build ki nahi.
                    buildWarning = buildWarning
                )
                return SyncOutcome.UPLOADED
            } catch (consent: ConsentNeededException) {
                // Peeche se consent dabba nahi khul
                // sakta — wajah status me dikhe, user
                // Settings se Connect/Backup dabaye.
                try {
                    store.edit().putString(
                        KEY_LAST_STATUS,
                        "Drive permission phir chahiye — " +
                            "Settings me Backup Now dabao."
                    ).commit()
                } catch (ignored: Throwable) {
                }
                return SyncOutcome.FAILED
            } catch (error: Throwable) {
                // Nakami status me sach bole — purana
                // "Synced" khada rehna jhooth tha.
                try {
                    store.edit().putString(
                        KEY_LAST_STATUS,
                        "Auto Drive backup fail: " +
                            errText(error)
                    ).commit()
                } catch (ignored: Throwable) {
                }
                return SyncOutcome.FAILED
            } finally {
                ShellBackupGate.endBackupOrRestore()
                endSync(syncOp)
            }
        } catch (ignored: Throwable) {
            return SyncOutcome.FAILED
        }
    }

    // --------------------------------------------------
    // Drive API (ek hi file)
    // --------------------------------------------------

    private fun uploadOrUpdateSingleFile(
        context: Context,
        email: String,
        zipFile: File,
        generation: Long,
        forceOverwriteNewer: Boolean = false,
        forcePinId: String? = null,
        forcePinMs: Long = 0L,
        // Sirf auto-sync par true: chhoti local
        // haalat bade cloud backup ko bina user
        // ki haan ke nahi kuchlegi (§373).
        shrinkageGuard: Boolean = false,
        // §425: is zip ki apni build warning.
        // Manual raasta default (taaza build ki
        // warning) lega; enrich/auto apni dega.
        buildWarning: String? =
            SmartMemoryBackup.lastDriveBuildWarning
    ) {
        checkDeadline()
        requireAccountCurrent(context, email, generation)
        // Khaali/kati zip achhe cloud backup ko kabhi
        // nahi kuchlegi — har raasta yahi se guzarta hai.
        if (!zipFile.isFile || zipFile.length() <= 30L) {
            throw IllegalStateException(
                "Local backup zip nahi ban payi."
            )
        }
        val store = prefs(context)
        var token = blockingGetAuthToken(context, email)
            ?: throw IllegalStateException(
                "Drive token nahi mila."
            )
        var trashFailed = 0
        try {
            trashFailed = uploadWithToken(
                context, email, generation, token,
                zipFile, forceOverwriteNewer,
                shrinkageGuard, forcePinId, forcePinMs
            )
        } catch (auth: HttpAuthException) {
            // Token purana pad gaya — system ko bhoolne
            // bolo, taaza token lo, ek baar phir.
            try {
                AccountManager.get(context)
                    .invalidateAuthToken("com.google", token)
            } catch (ignored: Throwable) {
            }
            token = blockingGetAuthToken(context, email)
                ?: throw IllegalStateException(
                    "Fresh Drive token nahi mila"
                )
            checkDeadline()
            trashFailed = uploadWithToken(
                context, email, generation, token,
                zipFile, forceOverwriteNewer,
                shrinkageGuard, forcePinId, forcePinMs
            )
        }
        requireAccountCurrent(context, email, generation)
        markSyncSuccess(
            store, zipFile.length(), trashFailed,
            buildWarning
        )
    }

    private fun uploadWithToken(
        context: Context,
        email: String,
        generation: Long,
        token: String,
        zipFile: File,
        forceOverwriteNewer: Boolean = false,
        shrinkageGuard: Boolean = false,
        forcePinId: String? = null,
        forcePinMs: Long = 0L
    ): Int {
        val store = prefs(context)
        // Har upload se pehle usi naam ki saari
        // (trashed=false) copy ki suchi — stored id
        // us suchi me ho tabhi wahi PATCH hogi.
        // Stored file trash me chali gayi ho toh
        // pehle wahi trashed file PATCH hoti thi:
        // sync "ho gaya" dikhta, backup kachre me
        // rehta aur restore use kabhi na paata.
        val all = findAllDriveFiles(token)
        // Suchi aate account badla ho toh aage ke
        // prefs-likhai (restore-check aadi) naye
        // account par nahi lagenge.
        requireAccountCurrent(context, email, generation)
        val storedId =
            prefString(store, KEY_FILE_ID)
        val chosen = all.firstOrNull { it.id == storedId }
            ?: all.firstOrNull()
        // Dusre phone ki nayi backup: pehle jaal sirf
        // tab lagta tha jab nayi copy ki id stored se
        // alag ho — par ek-file design me dusra phone
        // WAHI id PATCH karta hai, isliye taaza backup
        // purani local chat se chup-chaap kuchal jati
        // thi. Ab tulna jaani-pehchani cloud haalat
        // se hai: hamare aakhri dekhe/rakhe
        // modifiedTime (server ghadi) se nayi file =
        // kisi aur ne badli.
        // Fail-closed: phone ki ghadi (last sync)
        // server samay se kabhi nahi toli jayegi,
        // +2s ki chhoot bhi nahi, aur nishan/samaya
        // na mile (purana install, parse fail) toh
        // auto upload rukega + restore-check lagega.
        // User ki pakki haan (forceOverwriteNewer,
        // Backup Now wale dabbe se) hi isse paar hai,
        // isliye haath wala Backup Now phir bhi
        // chalega (restore-check par haan karke).
        val newest = all.firstOrNull()
        val knownCloudMs =
            prefLong(store, KEY_CLOUD_MODIFIED_AT)
        // Haan-pin jaanch (§411): haan jis file/
        // samay ke liye mili thi, upload par wahi
        // mile tabhi kuchlega. Beech me dusre
        // phone ki taaza backup aa gayi ho ya
        // chuni file badal gayi ho toh ruk kar
        // dobara haan — purani haan nayi backup
        // par nahi lagegi. Pin khaali ho (naya
        // phone, pehchan hi nahi thi) toh purana
        // bartav, imaandar seema.
        if (forceOverwriteNewer && chosen != null &&
            ((forcePinId != null &&
                chosen.id != forcePinId) ||
                (forcePinMs > 0L && newest != null &&
                    newest.modifiedAtMs > 0L &&
                    newest.modifiedAtMs != forcePinMs))
        ) {
            // Dekhi hui nayi haal hi pin ka naya
            // aadhar banao, warna loop tha: agli
            // haan phir purani prefs pehchan
            // (purana samay) par bandhti, cloud
            // usse nayi rehti, aur har koshish
            // wahi mismatch par fail hoti —
            // prefs kabhi aage badhte hi nahi
            // the. Ab agli haan isi dekhi haal
            // par bandhegi aur wohi kuchlegi jo
            // user ko bataya gaya; iske baad
            // aur badlav aaye toh phir rukega
            // aur aadhar phir aage badhega —
            // har badlav par ek nayi haan,
            // loop nahi. newest ki id isliye
            // (purani chosen ki nahi): agli
            // baar chosen bhi stored id se wahi
            // sabse nayi file hogi, toh pin ki
            // id aur samay ek hi file ke honge
            // aur PATCH bhi usi par hoga jise
            // kuchalne ki haan mili. Restore-
            // check khada rehta hai, isliye
            // auto-sync bina haan ke phir bhi
            // nahi kuchlega. Samay na mile
            // (<=0) toh purana pin waisa hi —
            // use mitaane se jaanch kamzor
            // hoti, aur samay-jaanch waise bhi
            // sirf pakke samay par lagti hai.
            store.edit().apply {
                putBoolean(KEY_NEEDS_RESTORE_CHECK, true)
                if (newest != null &&
                    newest.id.isNotBlank()
                ) {
                    putString(KEY_FILE_ID, newest.id)
                }
                if (newest != null &&
                    newest.modifiedAtMs > 0L
                ) {
                    putLong(
                        KEY_CLOUD_MODIFIED_AT,
                        newest.modifiedAtMs
                    )
                }
            }.commit()
            throw IllegalStateException(
                "Haan ke baad Drive wali backup " +
                    "badal gayi hai (dusra phone?) — " +
                    "use kuchalne se rok diya. " +
                    "Backup Now phir dabakar nayi " +
                    "haal par haan karo, ya pehle " +
                    "Restore dabao."
            )
        }
        if (!forceOverwriteNewer &&
            chosen != null && newest != null &&
            (knownCloudMs <= 0L ||
                newest.modifiedAtMs <= 0L ||
                chosen.modifiedAtMs <= 0L ||
                (newest.modifiedAtMs > knownCloudMs &&
                    (newest.id == chosen.id ||
                        newest.modifiedAtMs >
                            chosen.modifiedAtMs)))
        ) {
            store.edit()
                .putBoolean(KEY_NEEDS_RESTORE_CHECK, true)
                .commit()
            throw IllegalStateException(
                "Drive par is phone se nayi backup " +
                    "mili hai, ya uska samay pakka " +
                    "nahi hai (dusra phone?). Use " +
                    "kuchalne se rok diya — pehle " +
                    "Restore dabao; sach me is phone " +
                    "ki backup rakhni hai toh Backup " +
                    "Now phir dabakar haan karo."
            )
        }
        // Shrinkage jaal (§373): chat saaf / purana
        // restore / adhura build — auto-sync ki
        // chhoti zip bade cloud backup ko chup-chaap
        // kuchal deti thi (nayi-cloud jaal apni hi
        // upload par nahi lagta). Aadhe se bhi chhoti
        // zip auto nahi chadhegi; restore-check lag
        // jayega taaki user Restore ya Backup Now
        // par haan karke faisla kare. Asal badi
        // safai Backup Now ki haan se chalegi.
        if (shrinkageGuard && chosen != null &&
            chosen.sizeBytes > 256L * 1024 &&
            zipFile.length() * 2 < chosen.sizeBytes
        ) {
            store.edit()
                .putBoolean(KEY_NEEDS_RESTORE_CHECK, true)
                .commit()
            throw IllegalStateException(
                "Local backup cloud wale se bahut " +
                    "chhota hai — auto-sync rok diya, " +
                    "taaki purani backup na mite. " +
                    "Restore dabao, ya sach me yahi " +
                    "chhoti haalat rakhni hai toh " +
                    "Backup Now par haan karo."
            )
        }
        requireAccountCurrent(context, email, generation)
        if (chosen != null) {
            // PATCH se turant pehle taaza suchi
            // (§411): pehli suchi aur PATCH ke
            // beech dusra phone wahi file badal
            // de ya nayi copy la de toh bina
            // shart PATCH use kuchal deta tha.
            // Badlav dikhe toh ruk kar restore-
            // check; file gayab ho toh purana
            // 404 -> nayi file wala raasta.
            val relist = findAllDriveFiles(token)
            requireAccountCurrent(
                context, email, generation
            )
            val changedDuringUpload = relist.any { fresh ->
                val orig = all.firstOrNull {
                    it.id == fresh.id
                }
                orig == null ||
                    (orig.modifiedAtMs > 0L &&
                        fresh.modifiedAtMs > 0L &&
                        orig.modifiedAtMs !=
                            fresh.modifiedAtMs)
            }
            if (changedDuringUpload) {
                store.edit()
                    .putBoolean(
                        KEY_NEEDS_RESTORE_CHECK, true
                    )
                    .commit()
                throw IllegalStateException(
                    "Upload ke beech Drive wali " +
                        "backup badal gayi (dusra " +
                        "phone?) — kuchalne se rok " +
                        "diya. Pehle Restore dabao, " +
                        "ya Backup Now par haan karo."
                )
            }
            val (code, body) =
                patchMedia(token, chosen.id, zipFile)
            if (code in 200..299) {
                requireAccountCurrent(
                    context, email, generation
                )
                store.edit().apply {
                    putString(KEY_FILE_ID, chosen.id)
                    val cloudMs = parseModifiedMs(body)
                    if (cloudMs > 0L) {
                        putLong(
                            KEY_CLOUD_MODIFIED_AT, cloudMs
                        )
                    }
                    // Parse-fail par purana pin waisa
                    // hi: use hatane se agli auto
                    // upload bina nishan ke cloud
                    // kuchal sakti thi. Ab woh
                    // restore-check par rukegi, haath
                    // wala Backup Now haan se chalega.
                }.commit()
                // Nayi copy sabit — dohri copy trash
                // me (permanent delete kabhi nahi).
                return deleteDuplicates(
                    context, email, generation,
                    token, all, chosen.id
                )
            }
            if (code != 404) {
                throwHttpError(code, body, "update")
            }
            // File suchi ke baad gayab — nayi banao,
            // baaki purani copy bhi saaf karo.
            requireAccountCurrent(context, email, generation)
            store.edit().remove(KEY_FILE_ID).commit()
            val (newId, cloudMs) =
                createMultipartFile(token, zipFile)
            requireAccountCurrent(context, email, generation)
            store.edit().apply {
                putString(KEY_FILE_ID, newId)
                if (cloudMs > 0L) {
                    putLong(KEY_CLOUD_MODIFIED_AT, cloudMs)
                }
                // Parse-fail: purana pin bacha rahega.
            }.commit()
            return deleteDuplicates(
                context, email, generation,
                token, all, newId
            )
        }
        val (newId, cloudMs) =
            createMultipartFile(token, zipFile)
        requireAccountCurrent(context, email, generation)
        store.edit().apply {
            putString(KEY_FILE_ID, newId)
            if (cloudMs > 0L) {
                putLong(KEY_CLOUD_MODIFIED_AT, cloudMs)
            }
            // Parse-fail: purana pin bacha rahega.
        }.commit()
        return 0
    }

    /**
     * [keepId] chhod kar baaki copy TRASH me dalo.
     * Permanent delete kabhi auto nahi — galat copy
     * chuni gayi ho (dusre phone ki taaza backup)
     * toh 30 din me wapas aa sakti hai. Natija:
     * kitni copy trash nahi hui (status sach bole).
     */
    private fun deleteDuplicates(
        context: Context,
        email: String,
        generation: Long,
        token: String,
        all: List<DriveFileMeta>,
        keepId: String
    ): Int {
        var failed = 0
        // §375: trash se thik pehle taazi suchi — upload
        // ke dauraan dusre phone ki bani/badli taaza
        // copy purani suchi par trash ho jati thi.
        // Jo copy suchi ke baad aayi ya badli, woh
        // chhodo aur ginati me batao.
        val fresh = try {
            findAllDriveFiles(token)
        } catch (ignored: Throwable) {
            null
        }
        val targets = if (fresh == null) {
            // Taazi suchi na mile toh andhe trash nahi.
            return all.count { it.id != keepId }
        } else {
            val known = all.associateBy { it.id }
            val keepMs = fresh.firstOrNull {
                it.id == keepId
            }?.modifiedAtMs ?: 0L
            fresh.filter { meta ->
                if (meta.id == keepId) {
                    false
                } else {
                    val before = known[meta.id]
                    val stale = before != null &&
                        meta.modifiedAtMs > 0L &&
                        meta.modifiedAtMs <=
                            before.modifiedAtMs &&
                        (keepMs <= 0L ||
                            meta.modifiedAtMs <= keepMs)
                    if (!stale) failed++
                    stale
                }
            }
        }
        for ((index, meta) in targets.withIndex()) {
            // Kul ghadi paar ho toh bachi copy ginati
            // me fail dikhao — upload safal ho chuka
            // hai, use nakami mat banao, par hazaaron
            // trash PATCH par atke bhi mat raho.
            val deadline = sSyncDeadlineAt.get()
            if (deadline > 0L &&
                System.currentTimeMillis() > deadline
            ) {
                failed += targets.size - index
                break
            }
            // Har trash se pehle account jaancho:
            // beech me account badla ho toh purane
            // account ki copy trash nahi hogi.
            requireAccountCurrent(context, email, generation)
            if (!trashDriveFileBestEffort(token, meta.id)) {
                failed++
            }
        }
        return failed
    }

    /**
     * Restore ke baad dohri copy saaf karo. Yeh
     * best-effort hai — safai fail ho toh restore
     * ka natija nahi bigdega, agli backup phir
     * koshish karegi.
     */
    private fun deleteDuplicateCopies(
        context: Context,
        email: String,
        generation: Long,
        token: String,
        keepId: String
    ): Int = try {
        deleteDuplicates(
            context, email, generation,
            token, findAllDriveFiles(token), keepId
        )
    } catch (changed: AccountChangedException) {
        throw changed
    } catch (ignored: Throwable) {
        1
    }

    private fun trashDriveFileBestEffort(
        token: String,
        fileId: String
    ): Boolean {
        return try {
            val url = "https://www.googleapis.com/" +
                "drive/v3/files/$fileId?fields=id,trashed"
            val connection =
                openConnection(url, token, "PATCH")
            connection.doOutput = true
            connection.setRequestProperty(
                "Content-Type", "application/json"
            )
            val body = "{\"trashed\":true}"
                .toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            try {
                readStream(
                    if (code in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                )
            } catch (ignored: Throwable) {
            }
            code in 200..299
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun markSyncSuccess(
        store: SharedPreferences,
        sizeBytes: Long,
        trashFailed: Int = 0,
        buildWarning: String? = null
    ) {
        try {
            store.edit()
                .putLong(
                    KEY_LAST_SYNC_AT,
                    System.currentTimeMillis()
                )
                .putString(
                    KEY_LAST_STATUS,
                    "Synced (" + (sizeBytes / 1024) +
                        " KB) • single file updated" +
                        (buildWarning
                            ?.takeIf { it.isNotBlank() }
                            ?.let { " • adhura: " + it }
                            ?: "") +
                        if (trashFailed > 0) {
                            " • dohri copy trash nahi " +
                                "hui (" + trashFailed + ")"
                        } else {
                            ""
                        }
                )
                .commit()
        } catch (ignored: Throwable) {
        }
    }

    private fun blockingGetAuthToken(
        context: Context,
        email: String
    ): String? {
        checkDeadline()
        val bundle = try {
            val account = Account(email, "com.google")
            AccountManager.get(context)
                .getAuthToken(
                    account, DRIVE_SCOPE, null,
                    false, null, null
                )
                // Bina seema ke atka token busy flag ko
                // hamesha ke liye band kar deta tha.
                .getResult(30L, TimeUnit.SECONDS)
        } catch (ignored: Throwable) {
            null
        }
        // Anumati wapas li gayi ho toh bundle me token
        // ki jagah consent dabba aata hai — use phenko
        // mat, bulane wala use kholega.
        val consent = try {
            bundle?.getParcelable<Intent>(
                AccountManager.KEY_INTENT
            )
        } catch (ignored: Throwable) {
            null
        }
        if (consent != null) {
            throw ConsentNeededException(consent)
        }
        return bundle?.getString(
            AccountManager.KEY_AUTHTOKEN
        )
    }

    private fun findExistingDriveFile(
        token: String
    ): DriveFileMeta? = findAllDriveFiles(token)
        .firstOrNull()

    /**
     * Usi naam ki saari zinda (trashed=false) copy,
     * nayi pehle. drive.file scope me sirf app ki
     * banayi/kholi file dikhti hain, isliye suchi
     * ki har copy isi backup ki dohri copy hai.
     */
    private fun findAllDriveFiles(
        token: String
    ): List<DriveFileMeta> {
        val out = ArrayList<DriveFileMeta>()
        var pageToken: String? = null
        var pages = 0
        while (pages < 20) {
            checkDeadline()
            pages++
            var url = "https://www.googleapis.com/" +
                "drive/v3/files" +
                "?q=name%3D%27jenna-drive-backup.zip%27" +
                "%20and%20trashed%3Dfalse" +
                "&orderBy=modifiedTime%20desc" +
                "&pageSize=100" +
                "&fields=nextPageToken%2C" +
                "files(id%2Cname%2Csize%2CmodifiedTime)"
            if (!pageToken.isNullOrBlank()) {
                url += "&pageToken=" +
                    java.net.URLEncoder.encode(
                        pageToken, "UTF-8"
                    )
            }
            val connection =
                openConnection(url, token, "GET")
            val code = connection.responseCode
            if (code !in 200..299) {
                throwHttpError(
                    code,
                    readStream(connection.errorStream),
                    "list"
                )
            }
            val listBody =
                readStream(connection.inputStream)
            if (jsonTooDeep(listBody)) {
                throw IllegalStateException(
                    "Drive suchi jawab samajh nahi aaya"
                )
            }
            val root = JSONObject(listBody)
            val files = root.optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) {
                    val item =
                        files.optJSONObject(i) ?: continue
                    val id = item.optString("id", "")
                    if (id.isBlank()) continue
                    val size = item.optString("size", "0")
                        .toLongOrNull() ?: 0L
                    val modifiedAtMs = try {
                        java.time.Instant.parse(
                            item.optString("modifiedTime", "")
                        ).toEpochMilli()
                    } catch (ignored: Throwable) {
                        0L
                    }
                    out.add(
                        DriveFileMeta(id, size, modifiedAtMs)
                    )
                }
            }
            val next = root.optString(
                "nextPageToken", ""
            )
            if (next.isBlank() || next == pageToken) {
                break
            }
            pageToken = next
        }
        return out
    }

    /**
     * HTTP galti ko wajah ke hisab se baanto. 403
     * hamesha token-galat nahi hota: jagah full
     * (storageQuotaExceeded) ya rate-limit par
     * token bhool kar dobara upload karna bekaar
     * tha aur wajah bhi galat dikhti thi.
     */
    private fun throwHttpError(
        code: Int,
        body: String,
        action: String
    ): Nothing {
        val reason = try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            JSONObject(body)
                .optJSONObject("error")
                ?.optJSONArray("errors")
                ?.optJSONObject(0)
                ?.optString("reason", "") ?: ""
        } catch (ignored: Throwable) {
            ""
        }
        when {
            code == 401 -> throw HttpAuthException(
                "Drive $action HTTP $code"
            )
            code == 403 && reason ==
                "storageQuotaExceeded" ->
                throw IllegalStateException(
                    "Drive me jagah full hai — " +
                        "kuch hata kar phir try karo."
                )
            code == 403 && (reason ==
                "rateLimitExceeded" || reason ==
                "userRateLimitExceeded") ->
                throw IllegalStateException(
                    "Drive abhi busy hai, thoda ruk " +
                        "kar phir try karo."
                )
            code == 403 && (reason ==
                "insufficientPermissions" || reason ==
                "insufficientFilePermissions" ||
                reason == "authError") ->
                throw HttpAuthException(
                    "Drive $action HTTP $code"
                )
            else -> throw IllegalStateException(
                "Drive $action HTTP $code: " +
                    trimMsg(body)
            )
        }
    }

    /** Drive jawab se modifiedTime (server ghadi), na mile toh 0. */
    private fun parseModifiedMs(body: String): Long =
        try {
            if (jsonTooDeep(body)) {
                throw IllegalArgumentException()
            }
            java.time.Instant.parse(
                JSONObject(body)
                    .optString("modifiedTime", "")
            ).toEpochMilli()
        } catch (ignored: Throwable) {
            0L
        }

    /** Natija: [file id, cloud modifiedTime]. */
    private fun createMultipartFile(
        token: String,
        zipFile: File
    ): Pair<String, Long> {
        val boundary = "----JennaDriveBoundary"
        val url = "https://www.googleapis.com/upload/" +
            "drive/v3/files?uploadType=multipart" +
            "&fields=id,modifiedTime"
        val connection = openConnection(url, token, "POST")
        connection.doOutput = true
        connection.setRequestProperty(
            "Content-Type",
            "multipart/related; boundary=$boundary"
        )
        val head = "--$boundary\r\n" +
            "Content-Type: application/json; " +
            "charset=UTF-8\r\n\r\n" +
            "{\"name\":\"$BACKUP_FILENAME\"," +
            "\"mimeType\":\"application/zip\"}\r\n" +
            "--$boundary\r\n" +
            "Content-Type: application/zip\r\n\r\n"
        val tail = "\r\n--$boundary--\r\n"
        val headBytes = head.toByteArray(Charsets.UTF_8)
        val tailBytes = tail.toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(
            headBytes.size + zipFile.length() + tailBytes.size
        )
        connection.outputStream.use { out ->
            out.write(headBytes)
            zipFile.inputStream().buffered().use { input ->
                copyWithDeadline(input, out)
            }
            out.write(tailBytes)
        }
        val code = connection.responseCode
        if (code !in 200..299) {
            throwHttpError(
                code,
                readStream(connection.errorStream),
                "create"
            )
        }
        val body = readStream(connection.inputStream)
        if (jsonTooDeep(body)) {
            throw IllegalStateException(
                "Drive jawab samajh nahi aaya"
            )
        }
        val id = JSONObject(body).optString("id", "")
        if (id.isBlank()) {
            throw IllegalStateException(
                "Drive file id khaali mila"
            )
        }
        return Pair(id, parseModifiedMs(body))
    }

    /** Natija: [HTTP code, jawab ki body]. */
    private fun patchMedia(
        token: String,
        fileId: String,
        zipFile: File
    ): Pair<Int, String> {
        val url = "https://www.googleapis.com/upload/" +
            "drive/v3/files/$fileId?uploadType=media" +
            "&fields=id,modifiedTime"
        val connection = openConnection(url, token, "PATCH")
        connection.doOutput = true
        connection.setRequestProperty(
            "Content-Type", "application/zip"
        )
        connection.setFixedLengthStreamingMode(zipFile.length())
        connection.outputStream.use { out ->
            zipFile.inputStream().buffered().use { input ->
                copyWithDeadline(input, out)
            }
        }
        val code = connection.responseCode
        // Body wajah (quota/rate-limit/permission)
        // batati hai — phenko mat.
        val body = readStream(
            if (code in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
        )
        return Pair(code, body)
    }

    private fun downloadDriveFile(
        token: String,
        fileId: String,
        target: File
    ) {
        val url = "https://www.googleapis.com/drive/v3/" +
            "files/$fileId?alt=media"
        val connection = openConnection(url, token, "GET")
        val code = connection.responseCode
        if (code !in 200..299) {
            throwHttpError(
                code,
                readStream(connection.errorStream),
                "download"
            )
        }
        target.parentFile?.mkdirs()
        // Size pehle se pata ho ya na ho, likhte samay
        // seema pakki — paar ho toh aadhi file mita do.
        var total = 0L
        val buffer = ByteArray(16 * 1024)
        connection.inputStream.buffered().use { input ->
            target.outputStream().buffered().use { out ->
                while (true) {
                    checkDeadline()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw IllegalStateException(
                            "Drive backup file bahut " +
                                "badi hai."
                        )
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
    }

    private fun openConnection(
        url: String,
        token: String,
        method: String
    ): HttpURLConnection {
        checkDeadline()
        val connection =
            URL(url).openConnection() as HttpURLConnection
        sActiveConnection = connection
        connection.requestMethod = method
        // v174 wale timeout: suchi chhoti call hai,
        // upload/download ko zyada samay.
        if (method == "GET" && "/files?" in url) {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
        } else {
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
        }
        // Per-call timeout kul ghadi se bada na ho.
        val deadline = sSyncDeadlineAt.get()
        if (deadline > 0L) {
            val remaining = (deadline -
                System.currentTimeMillis())
                .coerceAtLeast(1_000L)
            connection.connectTimeout =
                minOf(
                    connection.connectTimeout.toLong(),
                    remaining
                ).toInt()
            connection.readTimeout =
                minOf(
                    connection.readTimeout.toLong(),
                    remaining
                ).toInt()
        }
        connection.setRequestProperty(
            "Authorization", "Bearer $token"
        )
        return connection
    }

    /** Upload copy tukdo me, har tukde par kul ghadi.
     *  Atka write watchdog ke disconnect se rukega. */
    private fun copyWithDeadline(
        input: InputStream,
        out: java.io.OutputStream
    ) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            checkDeadline()
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
    }

    // Jawab seema-band padho: suchi/id/gali ki body
    // chhoti hoti hai — hadd-badi body poori memory
    // me lena (readText) sync thread ko gira sakta
    // tha. Seema ke aage ka hissa padha hi nahi jata.
    private fun readStream(stream: InputStream?): String =
        try {
            stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(8_192)
                while (out.length < 262_144) {
                    checkDeadline()
                    val read = reader.read(
                        buffer, 0,
                        minOf(buffer.size, 262_144 - out.length)
                    )
                    if (read < 0) break
                    out.append(buffer, 0, read)
                }
                out.toString()
            } ?: ""
        } catch (deadline: DeadlineExceededException) {
            throw deadline
        } catch (ignored: Throwable) {
            ""
        }

    private fun trimMsg(text: String): String =
        text.replace(Regex("\\s+"), " ").trim().take(200)

    private fun errText(error: Throwable): String =
        trimMsg(error.message ?: "unknown")
            .ifBlank { error.javaClass.simpleName }

    /** False = thread utha hi nahi; bulane wala
     *  busy/gate khud chhodega, warna hamesha atke. */
    private fun runInThread(block: () -> Unit): Boolean =
        try {
            Thread({
                try {
                    block()
                } catch (ignored: Throwable) {
                }
            }, "jenna-drive-sync").apply {
                isDaemon = true
                start()
            }
            true
        } catch (ignored: Throwable) {
            false
        }
}
