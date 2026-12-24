package com.radhe.assistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebView
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebViewClient
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.agent.JennaPersona
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.feed.FeedEngine
import com.radhe.assistant.core.LibraryFiles
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.service.ProactiveMessages
import com.radhe.assistant.service.ReelDownloader
import com.radhe.assistant.service.ScreenVision
import com.radhe.assistant.service.ScreenVisionService
import com.radhe.assistant.service.ShizukuControl
import com.radhe.assistant.stickers.StickerContentProvider
import com.radhe.assistant.voice.CallEngine
import com.radhe.assistant.voice.CallRing
import com.radhe.assistant.voice.CallState
import com.radhe.assistant.voice.VoiceEngine
import com.radhe.assistant.voice.WakeWordEngine
import android.content.Intent
import android.speech.RecognizerIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Jenna ka naya chehra (2026-12-13 user order: "Ab yeh pura app
 * me daalo"). Design wahi HTML hai jo user ne step-by-step guide
 * karke banwaya tha — assets/jenna/index.html, ek phone puri
 * screen, 4 theme, saare page (Chat, Feed, Ideas, Goals, Library,
 * Powers, Voice, Memory, Settings, Connectors, Skills, Email).
 *
 * Chat asal dimag se juda hai: aam message JennaBridge se
 * AssistantApp.agent ko jata hai, jawab streaming me wapas aata
 * hai. Card wale kaam (torch, reminder, gaana aadi) HTML ke andar
 * hi chalte hain jaise design me the.
 *
 * Dimag/tools/key peeche waisa hi hai — kuch nahi toda gaya.
 * Provider/model/key stored wala kabhi override nahi hota.
 */
class JennaActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var turnJob: Job? = null
    // Clear chat chalte waqt naya send seedha nahi chalega:
    // woh held rahega aur clear khatm hote hi jayega, warna
    // uske message bhi mitne wali kataar me aa jate.
    @Volatile private var clearChatInFlight = false
    // Har naye message ki pehchan: purana (roka gaya) turn naye
    // turn ki kataar/jawab ko kabhi nahi chhuega.
    private val turnGeneration = AtomicLong(0)
    private var web: WebView? = null
    // Shuruaat wala parda: page bante tak Jenna ka chehra
    // dikhe, khaali kaali screen nahi (dheeme phone/
    // emulator par page banne me samay lagta hai).
    private var splashView: android.view.View? = null
    private val approvalUi = ApprovalUi(this)
    // Muse Connection ke khule dabbe: tala lagte hi
    // band honge — pehle dabba tala ke peeche zinda
    // rehta tha aur chaabi/pairing/darwaza badla ja
    // sakta tha bina PIN ke.
    private val museDialogs =
        mutableSetOf<android.app.AlertDialog>()

    private fun trackMuseDialog(
        dialog: android.app.AlertDialog
    ): android.app.AlertDialog {
        // Tapjacking jaal: overlay ke peeche se
        // chaabi/pairing dabba nahi dabega.
        dialog.window?.decorView
            .guardTouchesWhenObscured()
        museDialogs.add(dialog)
        dialog.setOnDismissListener {
            museDialogs.remove(dialog)
        }
        return dialog
    }

    private fun dismissMuseDialogs() {
        val open = museDialogs.toList()
        museDialogs.clear()
        for (dialog in open) {
            try { dialog.dismiss() } catch (ignored: Throwable) {}
        }
    }

    // Drive sync dabba bhi track hoga: pehle woh
    // museDialogs se bahar banta tha, tala lagne/
    // peeche jaane par bhi zinda rehta tha aur
    // Backup/Restore/Connect bina PIN dab sakta
    // tha. Dabba yahi banta hai (panel wahi asal
    // DriveSyncManager wala), taaki band karna
    // aur tala-jaanch dono yaha pakke hon.
    private var driveDialog: android.app.AlertDialog? = null

    private fun dismissDriveDialog() {
        val dialog = driveDialog
        driveDialog = null
        try { dialog?.dismiss() } catch (ignored: Throwable) {}
        // Haan/mana wala confirm dabba bhi yahi
        // band hoga (pause/destroy/tala — saare
        // raaste yahi aate hain): peeche wala
        // thread latch par 5 minute atka rehta
        // tha, ab mana ke saath turant khulega.
        try {
            com.radhe.assistant.memory.DriveSyncManager
                .dismissPendingConfirm()
        } catch (ignored: Throwable) {}
    }

    private fun showDriveSyncDialog() {
        if (!museActionAllowed()) return
        dismissDriveDialog()
        try {
            // Panel ke har dabav (Backup/Restore/
            // Connect) se pehle tala dobara jaancho:
            // dabba khula rehte tala lag jaye toh
            // dabav panel tak pahunchega hi nahi,
            // dabba band ho jayega.
            val gate = object : android.widget.LinearLayout(
                this@JennaActivity
            ) {
                override fun dispatchTouchEvent(
                    event: android.view.MotionEvent
                ): Boolean {
                    if (AppLock.isLocked(this@JennaActivity)) {
                        this@JennaActivity.dismissDriveDialog()
                        return true
                    }
                    return super.dispatchTouchEvent(event)
                }

                override fun dispatchKeyEvent(
                    event: android.view.KeyEvent
                ): Boolean {
                    if (AppLock.isLocked(this@JennaActivity)) {
                        this@JennaActivity.dismissDriveDialog()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }
            gate.orientation =
                android.widget.LinearLayout.VERTICAL
            com.radhe.assistant.memory.DriveSyncManager
                .attachSettingsCard(this@JennaActivity, gate)
            val scroll =
                android.widget.ScrollView(this@JennaActivity)
            scroll.addView(gate)
            if (!museActionAllowed()) return
            val dialog = android.app.AlertDialog.Builder(
                this@JennaActivity
            )
                .setView(scroll)
                .setNegativeButton("Band Karo", null)
                .show()
            driveDialog = dialog
            dialog.window?.decorView
                .guardTouchesWhenObscured()
            dialog.setOnDismissListener {
                if (driveDialog === dialog) {
                    driveDialog = null
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Muse Connection ka koi bhi kaam sirf tala
     *  khula + screen saamne + zinda ho tabhi. */
    private fun museActionAllowed(): Boolean = try {
        resumed && !isFinishing && !isDestroyed &&
            !AppLock.isLocked(this)
    } catch (ignored: Throwable) {
        false
    }
    // Screen saamne hai ya nahi: jawab peeche pura ho toh
    // awaaz achanak peeche se nahi bolegi.
    @Volatile private var resumed = false
    // Renderer marne ke baad naya page khule toh imaandar
    // note ek baar dikhega — chup-chaap taaza page nahi.
    @Volatile private var rendererGoneNote = false
    // Note usi pehchan (generation) ke saath jayega jo renderer
    // marne par bani thi. Beech me user naya message bhej de
    // toh pehchan badal jayegi aur purana note naye turn ki
    // "Soch rahi hu" kataar ko nahi katega.
    @Volatile private var rendererGoneGeneration = -1L
    // Renderer marne ke baad taaza page par history
    // chalte turn ke beech bhi paint hogi: taaza DOM me
    // apna bulbula hai hi nahi, isliye dohra nahi banta
    // aur user ka bheja message turant wapas dikhta
    // hai. Aam page (tala khulna aadi) par purani rok
    // waisi hi — waha apna bulbula pehle se hota hai.
    @Volatile private var freshPageAfterRendererGone = false
    // Kis turn (generation) ke chalte renderer mara.
    // Us turn ka aakhri jawab DB kataar se paint hoga
    // (history/sync), __jennaDone se nahi — warna
    // history wala bulbula + done wala bulbula dohra
    // banta, aur done page bante-bante kho bhi sakta
    // tha. DB kataar na ho (galti wali line, khaali
    // jawab) toh wahi text pending bankar ack ke saath
    // paint hoga.
    @Volatile private var rendererDiedTurnGeneration = -1L
    private var pendingTurnFinalGeneration = -1L
    private var pendingTurnFinalText: String? = null
    // Pending jawab tabhi paint hoga jab turn ka
    // finally DB jaanch kar tay kar le ki jawab ki
    // kataar DB me hai hi nahi. Warna history paint
    // aur pending paint ki daud me dohra bulbula
    // ban sakta tha.
    private var pendingTurnFinalDecidedGeneration = -1L
    private var pendingTurnFinalInFlightPage = -1L
    private var rendererNoteInFlightPage = -1L
    // Chalte turn ka aadha streaming jawab native taraf
    // bhi rakha hai: renderer mare toh taaza page par
    // wahi bulbula wapas paint hoga (note "kaam jaari
    // hai" ke saath), warna jawab pura hone tak screen
    // par sirf note dikhta tha. Snapshot har delta
    // par taaza hota hai (paint 90ms throttle par hi
    // rehta hai) — renderer paint se pehle mare toh
    // bhi aakhri tukda snapshot me hai, purana aadha
    // bulbula wapas nahi aata. Pura jawab aane par
    // JS restored bulbula hata kar final paint karta
    // hai (DB kataar/sync ya pending ack — §318 wala
    // ek-hi-raasta jaal waisa hi), dohra nahi banta.
    @Volatile private var streamSnapshotGeneration = -1L
    // StringBuilder: har delta par tukda judta hai,
    // poora text dobara copy nahi hota. Saare
    // padhna/likhna synchronized(this) ke andar.
    private val streamSnapshotText = StringBuilder()
    private var streamRestoredPage = -1L
    private var streamRestoreInFlightPage = -1L
    // Composer me likha draft (bheja nahi gaya) bhi
    // native snapshot me hai: renderer mare/page
    // reload ho toh likha text + cursor wapas aayega.
    // Page har badlav bridge se batata hai; bheja/
    // mita draft snapshot se saaf ho jata hai, wapas
    // nahi aata. Tala par snapshot native me hi rehta
    // hai (share draft/crash note ki tarah), DOM me
    // nahi — PIN khulne par hi wapas paint hoga.
    @Volatile private var composerDraftText: String? = null
    @Volatile private var composerDraftSelStart = 0
    @Volatile private var composerDraftSelEnd = 0
    @Volatile private var composerDraftFocused = false
    private var composerDraftRestoredPage = -1L
    private var composerDraftInFlightPage = -1L
    // Wake word se suna kaam: page taiyaar hote hi chat me
    // jayega. Page pehle se khula ho toh turant.
    @Volatile private var pendingWakeCommand: String? = null
    // §492 muh: wake se bola kaam ka jawab awaaz me
    // bhi aayega, chahe aam voiceReply setting band
    // ho — user ne awaaz se bola hai, jawab awaaz me
    // sunna hi Jarvis hai. Nishan sirf usi ek turn
    // ke liye: deliver ke baad 15 second ke andar
    // shuru hua turn wake wala mana jayega.
    @Volatile private var wakeSpeakArmedUntilMs = 0L
    @Volatile private var wakeSpeakGeneration = -1L
    // Share/prefill/ajnabi command: draft bankar Message dabbe
    // me jayega, apne aap kabhi nahi bheja jayega.
    @Volatile private var pendingDraft: String? = null
    // §503 copy/share reel link: dabba dikha kar
    // download, wahi link baar-baar nahi poochhna.
    @Volatile private var pendingReelLink: String? = null
    private var reelDialogShowing = false
    // Widget/shortcut/wake se awaaz: asal phone mic khulega.
    @Volatile private var pendingListen = false
    // Pending mic maang kab aayi (elapsedRealtime):
    // purani maang par mic apne aap nahi khulega —
    // screen minute baad saamne aaye toh achanak mic
    // khulna galat hai. Taaza widget/wake tap waisa hi.
    @Volatile private var pendingListenAtMs = 0L
    // Mic dialog asal me khula hai — dohra tap dusra
    // recognizer nahi kholega.
    @Volatile private var micInFlight = false
    // Call (§500): asal call kab shuru hui
    // (elapsedRealtime) — page ka timer isi se
    // bandha hai, nakli ginti nahi. Mic anumati
    // dabba khula ho toh call maang yahi atki
    // rehti hai; anumati mile tabhi call lagegi,
    // tala lag jaye toh maang chhod di jati hai.
    @Volatile private var callStartedAtMs = 0L
    @Volatile private var pendingCallStart = false
    // §501 aane wali call: ghanti peeche baj rahi hai,
    // page/tala taiyaar hote hi callscreen par jayegi.
    // Uthao shade se aaya ho toh accept bhi pending.
    @Volatile private var pendingIncomingCall = false
    @Volatile private var pendingIncomingAccept = false
    @Volatile private var pendingCallAccept = false
    // Khuli chat me peeche se aaye naye bulbule: is
    // pehchan ke baad wale message hi paint honge.
    @Volatile private var lastPaintedMessageId = 0L
    // Clear-chat peedhi: history/sync paint padhi hui
    // kataarein tabhi paint karega jab beech me clear
    // shuru na hua ho — warna mite row screen par
    // wapas aa jate the (DB khaali, screen bhari).
    private val clearGeneration = AtomicLong(0)
    @Volatile private var chatSyncInFlight = false
    @Volatile private var pageReady = false
    // Purani baatcheet + crash note is page par ek hi baar.
    // Renderer marne par naya page = taaza DOM, phir se paint.
    @Volatile private var historyDelivered = false
    // History paint ka kaam pura hua ya nahi. Wake/draft iske
    // pehle page par nahi jayenge — warna wake ka naya bulbula
    // purani baatcheet ke upar ulta kram me judta aur history
    // paint chhod diya jata (onNewIntent wala raasta history
    // ka intezaar hi nahi karta tha).
    @Volatile private var historySettled = false
    // History paint chalte turn ki wajah se atki hai:
    // tab tak sync peeche ke bulbule nahi paint karega,
    // warna purani baatcheet naye jawab ke neeche ulta
    // kram me jud jati thi.
    @Volatile private var historyPaintPending = false
    // Crash wajah padh lene ke baad bhi tab tak yahi rakhi
    // rehti hai jab tak page "mil gaya" na keh de — beech me
    // renderer mar jaye toh wajah kharch hokar kho jati thi,
    // kyunki record pehle hi saaf ho chuka hota tha.
    @Volatile private var pendingCrashNote: String? = null
    // Crash note is page par paint ho chuki hai ya nahi.
    // Note ack ke baad bhi yahi rehti hai: tala lagne par
    // DOM scrub hota hai, PIN khulne par note phir paint
    // hogi — ack par note mita dene se woh hamesha ke liye
    // kho jati thi. Tala lagte hi yeh false ho jata hai.
    @Volatile private var crashNoteDelivered = false
    // Tala laga hote hue suna wake/mic kaam chhod diya
    // gaya — PIN khulne par imaandar note ek baar jayega,
    // purana kaam apne aap kabhi nahi chalega.
    @Volatile private var wakeDroppedWhileLocked = false
    // Wake/draft/note page ko bheje gaye par "mil gaya" jawab
    // abhi nahi aaya — kis page par bheje, yeh pehchan hai.
    // Pehle bhejte hi pending saaf ho jata tha: renderer
    // beech me mare ya JS function na mile toh command/draft
    // chup-chaap kho jata tha. Ab jawab mile tabhi saaf hota
    // hai; naya page aaye toh dobara bheja jata hai.
    private var wakeInFlightPage = -1L
    private var draftInFlightPage = -1L
    private var noteInFlightPage = -1L
    // Page ki pehchan: renderer marne/page fail hone par
    // badal jati hai. Purane page ke liye chala history kaam
    // naye page me paint nahi karega aur crash note
    // (takeCrashNote) kharch nahi karega — warna note us
    // page me jaati jo mar chuka hai aur kabhi dikhti nahi.
    private val pageGeneration = AtomicLong(0)
    // Screen vision: consent ke intezaar me rakha sawaal.
    // Haan mile toh frame ke saath jayega, na mile toh
    // imaandar mana chat me.
    @Volatile private var pendingScreenText: String? = null
    // Consent maang ka samay: dabba ghanto khula reh
    // jaye (user dusre kaam me chala gaya) toh haan
    // milne par purana sawaal taaza screen ke saath
    // nahi jayega — sawaal us pal ka tha.
    @Volatile private var screenConsentAtMs: Long = 0L
    // Attach picker ke intezaar me rakha sawaal (composer me
    // likha hua). Photo/file chunte hi wahi sawaal saath
    // jayega; picker band kar de toh sawaal composer me hi
    // rehta hai, kuch bheja nahi jata.
    @Volatile private var pendingAttachQuestion: String? = null
    // Camera se photo: likhne wali file ka naam. Camera app
    // saamne hote hue Jenna band ho jaye toh naam + sawaal
    // prefs me bhi rakhe hain — wapas aane par photo
    // gayab nahi hogi.
    @Volatile private var pendingCameraName: String? = null
    // Tala laga ho tab aaya picker/camera/screen/mic natija:
    // yahi atka rahega, PIN khulte hi chalega — tala ke
    // peeche photo/file/screen sawaal dimag ko kabhi nahi.
    private class HeldActivityResult(
        val requestCode: Int,
        val resultCode: Int,
        val data: Intent?
    )
    private val pendingActivityResults =
        mutableListOf<HeldActivityResult>()
    // Bhejna tala ke peeche atka ho (attach taiyaar hote-
    // hote tala lag gaya) toh poora send yahi rukega.
    private class HeldSend(
        val text: String,
        val imageBase64: String?,
        val attachmentName: String?,
        val attachmentText: String?
    )
    // Ek slot nahi, kataar: tala/clear ke beech dusra
    // send pehle wale ko mita deta tha — uska bulbula
    // screen par rehta, jawab kabhi aata hi nahi tha
    // aur message DB me bhi nahi jata tha.
    private val pendingHeldSends = mutableListOf<HeldSend>()
    // Held kataar ek-ek karke chalegi: jis turn ke
    // khatm hone par agli held bhejni hai, uski pehchan.
    // -1 = kataar chal nahi rahi.
    @Volatile private var heldChainGeneration = -1L
    // Attach bulbula/note paint tala laga ho ya page
    // taiyaar na ho toh yahi atka rahega. Pehle encode
    // khatm hote hi paint seedha DOM me jata tha: tala
    // ke peeche photo+ sawaal scrub ke baad paint ho
    // jata, aur process-death se wapas aane par page
    // taiyaar na ho toh bulbula chup-chaap kho jata.
    // Yeh bhi kataar hai: ek slot par dusra attach
    // bulbula/note pehle wale ko mita deta tha.
    private val pendingAttachPaints =
        mutableListOf<Pair<String, String>>()
    // Picker/camera ek hi baar khulega: dohra tap do
    // picker khol deta tha, pehla natija sawaal kha
    // jata aur dusra bina sawaal dusra turn chalata.
    @Volatile private var attachInFlight = false
    // Screen-vision maang ek hi baar: dohra "screen
    // dekho" do consent/frame-intezaar khade kar deta
    // tha, dusra intezaar bina sawaal wala nakli turn
    // chalakar asal turn kaat deta tha.
    @Volatile private var screenInFlight = false
    // Library awaaz ek hi baar padhi jayegi: baar-
    // baar bulane par kai thread 12 MB file padhkar
    // base64 banate the. Activity par hai, Bridge
    // par nahi — renderer mare toh naya Bridge bhi
    // wahi slot dekhega. Slot me [generation,
    // shuruaat elapsedRealtime] hai: storage atak
    // jaye toh purana slot hamesha ke liye awaaz
    // band nahi karega — 35s se purana slot nayi
    // maang nayi generation se chura sakti hai
    // (page wala guard 30s par chhod deta hai).
    private val libraryAudioSlot =
        java.util.concurrent.atomic.AtomicReference<LongArray?>(null)
    private val libraryAudioGeneration = AtomicLong(0)
    // Apne turn ke DB bulbule jo screen par pehle se paint
    // hain. Nishan (lastPaintedMessageId) akela inhe
    // peeche wale bulbulo se alag nahi kar sakta — beech
    // me aaya peeche wala bulbula nishan aage badhane se
    // chhoot jata tha. Yeh pehchan sync ko batati hai ki
    // kaunsi kataar dohra paint nahi karni.
    private val ownPaintedRowIds = mutableSetOf<Long>()

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun createWebView(): WebView = WebView(this).apply {
        // Tapjacking jaal: overlay ke peeche se
        // page par tap nahi lagega.
        guardTouchesWhenObscured()
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true
        // Page localStorage istemal hi nahi karta —
        // band rakho, bridge ke saath dusri parat.
        settings.domStorageEnabled = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.safeBrowsingEnabled = true
        // Jenna page ko mic/camera/location/khidki ki koi
        // zaroorat nahi — sab saaf band, andaze par nahi.
        settings.setGeolocationEnabled(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        // Naya APK = naya HTML pakka. Cache se purana design
        // chipka reh jaye toh user ko lagega update laga hi nahi.
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        webChromeClient = object : WebChromeClient() {
            // Page mic/camera maange toh hamesha na — asal
            // awaaz wala raasta app ke apne button se hai.
            override fun onPermissionRequest(request: PermissionRequest?) {
                try { request?.deny() } catch (ignored: Throwable) {}
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: android.webkit.GeolocationPermissions.Callback?
            ) {
                try { callback?.invoke(origin, false, false) }
                catch (ignored: Throwable) {}
            }
        }
        webViewClient = object : WebViewClient() {
            // Bahari link app ke andar nahi khulega — warna
            // bahari page ko JennaBridge (asal dimag) mil
            // jata. Dono roop band: purana aur naya.
            override fun shouldOverrideUrlLoading(
                view: WebView?, url: String?
            ): Boolean = url != null &&
                !url.startsWith("file:///android_asset/")

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/")
            }

            // WebView ka renderer mar jaye (memory dabav) toh
            // default me poori app band ho jati hai. Yaha naya
            // WebView bankar wahi page phir khul jata hai —
            // app zinda, dimag/data waisa hi.
            override fun onPageFinished(view: WebView?, url: String?) {
                // Error wali saadi page (loadData) bhi
                // onPageFinished bulati hai. Use asal Jenna
                // samajh liya toh purani baatcheet, crash wajah
                // aur wake/draft usi khaali page me kharch ho
                // jate — asal page khulne par kuch bachta hi
                // nahi. Sirf asal asset page hi taiyaar hai.
                if (url == null ||
                    !url.startsWith("file:///android_asset/")
                ) {
                    pageReady = false
                    return
                }
                pageReady = true
                hideSplash()
                // Tala laga ho toh purani baatcheet/crash
                // wajah DOM me paint bilkul nahi hogi —
                // parda ke peeche bhi nahi. History pending
                // rahegi, PIN khulte hi onAppUnlocked use
                // bhejega. Wake/mic tala par chhod diya
                // jata hai (deliverWakeCommand wahi karta
                // hai), draft pending rehta hai.
                if (AppLock.isLocked(this@JennaActivity)) {
                    deliverWakeCommand()
                    return
                }
                if (!historyDelivered) {
                    historyDelivered = true
                    // Pehle purani baatcheet + crash wajah, phir
                    // wake/draft — warna wake ka naya bulbula
                    // purani chat ke upar ulta kram me judta.
                    deliverHistoryThenPending()
                } else {
                    deliverPendingTurnFinal()
                    deliverWakeCommand()
                    deliverComposerDraftThenDraft()
                    // Crash wajah ka "mil gaya" jawab pehle na
                    // aaya ho toh yaha phir koshish — pehle woh
                    // sirf history wale raaste se jati thi, ek
                    // baar atki toh hamesha pending reh jati.
                    deliverCrashNote()
                }
                deliverStreamRestore()
                deliverRendererGoneNote()
                deliverIncomingCall()
            }

            // Asal page hi na khule (asset toota) toh kaali
            // screen par chup nahi rahenge — wajah dikhegi.
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                try {
                    if (request?.isForMainFrame != true) return
                    pageReady = false
                    historySettled = false
                    pageGeneration.incrementAndGet()
                    CrashRecorder.record(
                        this@JennaActivity,
                        "JennaActivity.pageLoad",
                        RuntimeException(
                            "page load fail: " +
                                (error?.description?.toString() ?: "unknown")
                        )
                    )
                    hideSplash()
                    view?.loadDataWithBaseURL(
                        null,
                        "<html><body style='background:#000;color:#fff;" +
                            "font-family:sans-serif;padding:24px'>" +
                            "<h3>Jenna khul nahi payi</h3>" +
                            "<p>App band karke phir kholo. Phir bhi " +
                            "na khule toh naya APK lagana hoga.</p>" +
                            "</body></html>",
                        "text/html",
                        "UTF-8",
                        null
                    )
                } catch (ignored: Throwable) {}
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                return try {
                    pageReady = false
                    historySettled = false
                    pageGeneration.incrementAndGet()
                    historyDelivered = false
                    // Chalta turn renderer ke saath NAHI
                    // marega. Pehle yaha pehchan badal kar
                    // turnJob cancel ho jata tha: javascript_run
                    // ka atka renderer terminate ho toh wahi
                    // turn jo tool chala raha tha beech me
                    // ruk jata, anumati dabbe ka faisla kho
                    // jata aur aadha jawab hi bachta tha.
                    // Turn native/agent taraf rehta hai,
                    // screen sirf uska chehra hai — pehchan
                    // wahi rahegi, streaming naye page par
                    // jaari rahegi, aur bheja message + jawab
                    // DB kataar se taaza page par dobara
                    // paint honge (deliverHistoryThenPending
                    // + turn ka finally). Anumati dabba
                    // native hai, WebView se juda nahi —
                    // use chhua hi nahi jata, faisla chalte
                    // turn ko waisa hi milta hai; bina dekhe
                    // haan yaha se kabhi nahi banti.
                    rendererGoneGeneration = turnGeneration.get()
                    rendererGoneNote = true
                    freshPageAfterRendererGone = true
                    if (turnJob?.isActive == true) {
                        rendererDiedTurnGeneration =
                            turnGeneration.get()
                    }
                    val dead = web
                    web = null
                    try { dead?.removeJavascriptInterface("JennaBridge") }
                    catch (ignored: Throwable) {}
                    try { dead?.destroy() } catch (ignored: Throwable) {}
                    if (!isFinishing && !isDestroyed) {
                        val fresh = createWebView()
                        web = fresh
                        setContentViewWithSplash(fresh)
                        fresh.loadUrl("file:///android_asset/jenna/index.html")
                    }
                    true
                } catch (ignored: Throwable) {
                    // Naya chehra bhi na bane toh imaandar band —
                    // aadhi tooti screen par atke rehna aur bura.
                    false
                }
            }
        }
        addJavascriptInterface(Bridge(), "JennaBridge")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            handleWakeIntent(intent)
            val view = createWebView()
            web = view
            setContentViewWithSplash(view)
            view.loadUrl("file:///android_asset/jenna/index.html")
            // Peeche ka kaam (cron, gateway, heartbeat) zinda rahe.
            try {
                AssistantService.start(this)
            } catch (error: Throwable) {
                CrashRecorder.record(this, "AssistantService.start", error)
            }
            askNotificationPermissionOnce()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "JennaActivity.onCreate", error)
            // Screen bante hi fail ho toh kaali chuppi nahi —
            // wajah saamne, taaki user atka na rahe.
            try {
                val fallback = android.widget.TextView(this).apply {
                    text = "Jenna khul nahi payi.\n\n" +
                        "App band karke phir kholo. Phir bhi na " +
                        "khule toh naya APK lagana hoga."
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.BLACK)
                    textSize = 17f
                    setPadding(64, 64, 64, 64)
                }
                setContentView(fallback)
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
        // Tala laga ho toh wake/draft/mic pending rahenge,
        // PIN khulte hi jayenge — tala ke peeche nahi.
        if (!AppLock.isLocked(this)) {
            deliverIncomingCall()
            deliverWakeCommand()
            deliverComposerDraftThenDraft()
            maybeStartListening()
            maybeOfferReelDownload()
            syncChatFromDb()
        }
    }

    /**
     * Wake word ka suna kaam. Yeh screen launcher se khuli hai,
     * isliye bahar ki app bhi extra bhej sakti hai — sirf apne
     * andar ke raaste (token wala) ka command apne aap chalega,
     * ajnabi ka command chup-chaap chhod diya jayega.
     */
    private fun handleWakeIntent(intent: Intent?) {
        try {
            if (intent == null) return
            // Recents se purani screen wapas khuli hai toh
            // system wahi purana intent dobara deta hai
            // (extra saaf karna sirf us process ki yaad me
            // tha). Purana wake kaam/mic/share draft dobara
            // nahi chalega — sirf screen khulegi.
            if (intent.flags and
                Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            ) {
                return
            }
            // Dusri app se Share (text): draft, apne aap nahi.
            if (intent.action == Intent.ACTION_SEND &&
                intent.type?.startsWith("text/") == true
            ) {
                val caption = listOfNotNull(
                    intent.getStringExtra(Intent.EXTRA_SUBJECT)
                        ?.trim()?.takeIf { it.isNotEmpty() },
                    // Kuch app EXTRA_TEXT CharSequence
                    // (Spanned) bhejte hain — getStringExtra
                    // waha null deta tha, share draft khaali
                    // reh jata tha.
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                        ?.toString()?.trim()
                        ?.takeIf { it.isNotEmpty() }
                ).joinToString("\n").take(8_000)
                intent.action = null
                intent.removeExtra(Intent.EXTRA_TEXT)
                intent.removeExtra(Intent.EXTRA_SUBJECT)
                if (caption.isNotEmpty()) {
                    // §503 share me reel link hai toh
                    // download wala dabba pehle; mana
                    // kare toh draft waisa hi jayega.
                    val reel = ReelDownloader.extractLink(caption)
                    if (reel != null) {
                        pendingReelLink = reel
                        pendingDraft = caption
                    } else {
                        pendingDraft = caption
                    }
                }
                return
            }
            val command =
                intent.getStringExtra(ChatActivity.EXTRA_WAKE_COMMAND)
            val listen = intent.getBooleanExtra(
                ChatActivity.EXTRA_WAKE_LISTEN, false
            ) || intent.getStringExtra(
                ChatActivity.EXTRA_WAKE_LISTEN
            ) == "true"
            val prefill =
                intent.getStringExtra(ChatActivity.EXTRA_PREFILL)
            val openUrl =
                intent.getStringExtra(ChatActivity.EXTRA_OPEN_URL)
            val trusted = ChatActivity.isInternal(this, intent)
            // §501 Kiwi ki call: sirf apne token wala
            // raasta (full-screen khabar). Ajnabi app
            // nakli incoming extra se call screen nahi
            // khol sakti. Tala laga ho toh pending
            // rahegi — ghanti bajti rahegi, wajah/boli
            // baat tala ke peeche nahi jayegi.
            if (trusted && intent.getBooleanExtra(
                    CallRing.EXTRA_INCOMING, false
                )
            ) {
                pendingIncomingCall = true
                if (intent.getBooleanExtra(
                        CallRing.EXTRA_ACCEPT, false
                    )
                ) {
                    pendingIncomingAccept = true
                }
            }
            intent.removeExtra(CallRing.EXTRA_INCOMING)
            intent.removeExtra(CallRing.EXTRA_ACCEPT)
            intent.removeExtra(ChatActivity.EXTRA_WAKE_COMMAND)
            intent.removeExtra(ChatActivity.EXTRA_WAKE_LISTEN)
            intent.removeExtra(ChatActivity.EXTRA_PREFILL)
            intent.removeExtra(ChatActivity.EXTRA_OPEN_URL)
            intent.removeExtra(ChatActivity.EXTRA_INTERNAL_TOKEN)
            when {
                // Tala laga hote hue suna wake kaam/mic
                // pending nahi rahega: PIN khulne ke baad
                // purana kaam apne aap chal jana hi woh
                // khaami thi. Kaam chhod do, khulne par
                // imaandar note jayega.
                trusted && AppLock.isLocked(this) &&
                    (!command.isNullOrBlank() || listen) ->
                    wakeDroppedWhileLocked = true
                !command.isNullOrBlank() && trusted ->
                    pendingWakeCommand = command.trim().take(8_000)
                // Ajnabi app ka wake_command/prefill poora
                // chhod diya jayega — draft me bhi nahi.
                // Draft me pada ajnabi text user ke ek
                // send-tap se usi ka likha lagta tha
                // (prompt-injection ka seedha raasta).
                // Asal share sirf ACTION_SEND se aata hai,
                // woh upar wala raasta waisa hi hai.
                // Prefill draft sirf apne token wale
                // andar ke raaste se.
                !prefill.isNullOrBlank() && trusted ->
                    pendingDraft = prefill.trim().take(8_000)
                // Mic sirf apne token wale raaste (widget/
                // wake word) se khulega. ACTION_VIEW wala
                // launcher shortcut koi bhi app nakli bana
                // sakti hai (action+extra dono jaane hue) —
                // usse mic apne aap nahi khulega, shortcut
                // sirf app kholega, mic user ke tap se.
                listen && trusted -> {
                    pendingListen = true
                    pendingListenAtMs =
                        android.os.SystemClock
                            .elapsedRealtime()
                }
            }
            // Notification (shade) tap ka link: sirf
            // apne token wala raasta, tala khula ho
            // tabhi, aur asal DNS jaanch tap ke samay
            // (peeche thread par) — pehle jaancha pata
            // PendingIntent me pakka bandha rehta tha,
            // naam baad me local pate par badal jaye
            // (rebinding) toh tap wahi khol deta tha.
            // Tala laga ho toh link chhod do; bell me
            // khabar hai hi, PIN ke baad wahi se khulega.
            if (trusted && !openUrl.isNullOrBlank() &&
                !AppLock.isLocked(this)
            ) {
                openPublicUrlAsync(openUrl)
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Public link kholo: dikhai dene wala local pata
     * turant mana, asal DNS jaanch peeche thread par
     * (JS bridge / tap latka nahi rahega), khulna
     * main thread par. Natija: jaanch shuru hui ya
     * pata pehle hi mana hai.
     */
    private fun openPublicUrlAsync(raw: String): Boolean {
        // Seema se lamba pata kaat kar nahi khulega:
        // kata pata dusri jagah (aadha path/query)
        // le ja sakta tha — jo pata jaancha gaya,
        // khulta usse alag hi. Lamba hai toh mana.
        val clean = raw.trim()
        if (clean.length > 600) return false
        val uri = com.radhe.assistant.core.UrlGuard
            .parseHttp(clean) ?: return false
        if (com.radhe.assistant.core.UrlGuard
                .isLiteralPrivateHost(uri.host.orEmpty())
        ) {
            return false
        }
        Thread {
            try {
                if (com.radhe.assistant.core.UrlGuard
                        .isPublicHttpUrl(clean)
                ) {
                    runOnUiThread {
                        try {
                            // DNS jaanch ke beech screen
                            // peeche chali gayi ho / tala
                            // lag gaya ho toh link peeche
                            // se nahi khulega.
                            if (museActionAllowed()) {
                                startActivity(
                                    Intent(
                                        Intent.ACTION_VIEW,
                                        android.net.Uri.parse(clean)
                                    ).addCategory(
                                        // Sirf browser khole:
                                        // bina iske koi bhi
                                        // VIEW handler (deep-
                                        // link wala app) pata
                                        // utha sakta tha.
                                        Intent.CATEGORY_BROWSABLE
                                    )
                                )
                            }
                        } catch (ignored: Throwable) {
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
        }.apply {
            isDaemon = true
            try {
                start()
            } catch (ignored: Throwable) {
                return false
            }
        }
        return true
    }

    /**
     * Page khulte hi purani baatcheet wapas dikhao aur pichhli
     * crash ki wajah (ho toh) bulbule me — pehle dono sirf
     * purani band chat screen par the, Jenna par chat khaali
     * khulti thi aur crash wajah kabhi dikhti hi nahi thi.
     * Beech me user naya message bhej de toh history paint
     * chhod do (dohra/ulta kram na bane); wake/draft har haal
     * me iske baad jayenge, DB atke toh 5 second par aage.
     */
    private fun deliverHistoryThenPending(
        skipOwnPainted: Boolean = false
    ) {
        // Tala laga ho toh history DB se padhi bhi nahi
        // jayegi aur crash record kharch nahi hoga —
        // dono PIN khulne ke baad hi aayenge.
        if (AppLock.isLocked(this)) {
            historyDelivered = false
            historySettled = false
            return
        }
        val pageAtStart = pageGeneration.get()
        val clearGenAtStart = clearGeneration.get()
        val clearInFlightAtStart = clearChatInFlight
        // Taaza page (renderer mara tha) aur pehchan wahi
        // jo marne par thi: DOM me apna bulbula hai hi
        // nahi, isliye history chalte turn ke beech bhi
        // paint hogi aur apni kataarein chhodi nahi
        // jayengi — bheja message wapas dikhega. Beech me
        // user naya message bhej de toh pehchan badal
        // jayegi aur purani rok (turn khatm hone tak
        // intezaar) wapas lag jayegi, warna naya bulbula
        // history se dohra banta.
        val freshPaint = freshPageAfterRendererGone &&
            turnGeneration.get() == rendererGoneGeneration
        scope.launch {
            try {
                val rows = withTimeoutOrNull(5_000L) {
                    withContext(Dispatchers.IO) {
                        val app = AssistantApp.from(this@JennaActivity)
                        val sessionId = app.sessions.currentSessionId()
                        app.sessions.recentMessages(sessionId, 30)
                    }
                }.orEmpty()
                // Turn chal raha ho toh history paint uske
                // khatm hone tak atki rahegi: bheja hua
                // bulbula page par pehle se hai par uske
                // paas DB pehchan nahi hai, isliye history
                // me aayi wahi kataar dohra bulbula bana
                // deti thi (jawab ke saath bhi). Turn
                // khatm hone par dobara padh kar paint
                // hogi aur apne turn ki kataarein
                // (ownPaintedRowIds) chhod di jayengi —
                // purani baatcheet bheje hue bulbule ke
                // upar sahi kram me judti hai. Tala lagne
                // par DOM scrub ho chuka hota hai, tab
                // apni kataarein chhodni nahi hain:
                // historyDelivered peeche ho chuka hoga,
                // wahi iska sanket hai.
                // Padhte-padhte tala lag gaya ho toh paint
                // nahi hoga — kataar sirf yahi (native)
                // rehti hai, DOM me kabhi nahi gayi.
                val activeTurn = turnJob?.takeIf { it.isActive }
                if (activeTurn != null && !freshPaint &&
                    pageAtStart == pageGeneration.get() && pageReady &&
                    !AppLock.isLocked(this@JennaActivity)
                ) {
                    historyPaintPending = true
                    activeTurn.invokeOnCompletion {
                        scope.launch {
                            if (pageAtStart ==
                                pageGeneration.get()
                            ) {
                                val skipOwn = historyDelivered
                                historyDelivered = true
                                deliverHistoryThenPending(
                                    skipOwnPainted = skipOwn
                                )
                            } else {
                                historyPaintPending = false
                            }
                        }
                    }
                } else {
                historyPaintPending = false
                // Taaza-page nishan isi page ki history ke
                // saath kharch hoga. Page beech me phir mar
                // gaya ho toh nishan naye page ke liye
                // waisa hi rahega (marne par woh phir set
                // bhi hota hai).
                if (pageAtStart == pageGeneration.get()) {
                    freshPageAfterRendererGone = false
                }
                if (rows.isNotEmpty() &&
                    pageAtStart == pageGeneration.get() && pageReady &&
                    !AppLock.isLocked(this@JennaActivity)
                ) {
                    val ownIds = if (skipOwnPainted && !freshPaint) {
                        synchronized(this@JennaActivity) {
                            ownPaintedRowIds.toSet()
                        }
                    } else {
                        emptySet()
                    }
                    // Safai (cleanForChat ke darjanon regex)
                    // peeche thread par: pehle 30 kataar ki
                    // safai Main par hoti thi — lambi kataar
                    // (200k seema) page khulte hi screen
                    // atka sakti thi. Paint/ack jaanch waisi
                    // hi baad me hoti hai, natija ek akshar
                    // nahi badla.
                    val array = withContext(Dispatchers.IO) {
                    val array = JSONArray()
                    for (row in rows) {
                        // Apne turn ka bulbula screen par
                        // pehle se hai — dohra paint nahi.
                        if (row.id in ownIds) continue
                        if (row.role != "user" &&
                            row.role != "assistant" &&
                            row.role != "note"
                        ) continue
                        // Purana jawab waisa hi kachcha wapas
                        // nahi dikhega: beech-ruke turn ke
                        // bracket note (andar tool ke code-naam
                        // hote hain, woh model ke liye hain) aur
                        // purane mood-tag/code-naam saaf karke
                        // hi bulbula banta hai.
                        // Purane peeche wale turn kachche
                        // prompt ke saath user role me pade
                        // hain — woh ab note bankar dikhenge,
                        // kachchi hidayat bulbule me nahi.
                        val oldNote = if (row.role == "user") {
                            Regex(
                                "^\\[(Samay wala kaam|Telegram" +
                                    "|Discord|Slack)(?: se)?" +
                                    ":?\\s*([^\\]]*)\\]"
                            ).find(row.content.trim())
                        } else {
                            null
                        }
                        val text = if (oldNote != null) {
                            val kind = oldNote.groupValues[1]
                            val rest = oldNote.groupValues[2]
                                .trim()
                            if (kind == "Samay wala kaam") {
                                "⏰ Samay wala kaam" +
                                    if (rest.isBlank()) ""
                                    else ": " + rest
                            } else {
                                "📩 " + kind + " se aaya kaam"
                            }
                        } else if (row.role == "assistant") {
                            JennaPersona.cleanForChat(
                                row.content
                                    .replace(
                                        Regex(
                                            """\[(?:Jawab|Pichla turn) beech me ruk[^\]]*\]"""
                                        ),
                                        ""
                                    )
                            ).trim()
                        } else {
                            row.content.trim()
                        }
                        if (text.isEmpty()) continue
                        array.put(
                            JSONObject()
                                .put(
                                    "role",
                                    if (oldNote != null) {
                                        "note"
                                    } else {
                                        row.role
                                    }
                                )
                                .put("id", row.id)
                                .put("text", text.take(6_000))
                        )
                    }
                    array
                    }
                    val maxRowId = rows.maxOf { it.id }
                    // Beech me clear shuru hua ho (ya shuru
                    // me hi chal raha tha) toh padhi kataar
                    // mite chat ki ho sakti hai — paint
                    // bhi nahi, nishan bhi nahi badhega.
                    // Sync baad me asal haalat layega.
                    val clearStale = clearInFlightAtStart ||
                        clearGenAtStart != clearGeneration.get() ||
                        clearChatInFlight
                    if (clearStale) {
                        // kuch paint nahi hoga
                    } else if (array.length() == 0) {
                        // Paint karne layak kataar hi nahi
                        // thi — nishan aage badh sakta hai.
                        lastPaintedMessageId = maxOf(
                            lastPaintedMessageId, maxRowId
                        )
                    } else {
                        val quoted = JSONObject.quote(array.toString())
                        runOnUiThread {
                            try {
                                // Kataar me intezaar karte-karte
                                // tala lag gaya ho toh paint
                                // bilkul nahi; page wala jaal
                                // (__jennaHistory) bhi yahi
                                // jaanchta hai. Page beech me
                                // mar gaya ho toh paint naye
                                // page me nahi jayega — naye
                                // page ki history khud aayegi.
                                if (pageAtStart ==
                                    pageGeneration.get() &&
                                    clearGenAtStart ==
                                    clearGeneration.get() &&
                                    !clearChatInFlight &&
                                    !AppLock.isLocked(
                                        this@JennaActivity
                                    )
                                ) {
                                    // Nishan sirf "mil gaya"
                                    // jawab par aage badhega:
                                    // pehle paint se pehle hi
                                    // badh jata tha, paint kho
                                    // jaye (renderer phir mara,
                                    // JS na mila) toh sync woh
                                    // kataarein kabhi paint hi
                                    // nahi karta tha. Ack na
                                    // mile toh sync wahi kataar
                                    // paint karega; JS taraf
                                    // pehchan (id) dohra paint
                                    // rokta hai.
                                    web?.evaluateJavascript(
                                        "(window.__jennaHistory && " +
                                            "window.__jennaHistory(" +
                                            quoted + ")) ? '1' : '0'"
                                    ) { result ->
                                        if (result == "\"1\"" &&
                                            pageAtStart ==
                                            pageGeneration.get() &&
                                            clearGenAtStart ==
                                            clearGeneration.get() &&
                                            !clearChatInFlight
                                        ) {
                                            lastPaintedMessageId =
                                                maxOf(
                                                    lastPaintedMessageId,
                                                    maxRowId
                                                )
                                        }
                                    }
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                }
                }
                // Crash wajah ek hi baar padhi jati hai, par
                // page ka "mil gaya" jawab aane tak pending
                // rehti hai. Renderer beech me mare toh naya
                // page wahi note phir laata hai — record saaf
                // ho chuka hota hai, isliye note yahi bacha
                // rehna lazmi hai.
                if (pendingCrashNote == null &&
                    pageAtStart == pageGeneration.get() && pageReady &&
                    !AppLock.isLocked(this@JennaActivity)
                ) {
                    // Raw crash report chat me kabhi nahi —
                    // sirf Jenna ki boli me ek chhoti line.
                    // Poori detail andar ki file me rehti hai.
                    val hadCrash = try {
                        CrashRecorder.takeCrashNote(
                            this@JennaActivity
                        )
                    } catch (ignored: Throwable) {
                        false
                    }
                    if (hadCrash) {
                        pendingCrashNote =
                            "Arre, pichli baar main beech me band " +
                                "ho gayi thi 🥺 Ab theek hu, " +
                                "batao kya karna hai?"
                        crashNoteDelivered = false
                    }
                }
                deliverCrashNote()
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                // History/crash note na mile toh khaali chat —
                // app kabhi nahi rukegi.
            } finally {
                // Sirf wahi page "settled" hoga jis ke liye
                // history chala tha. Beech me renderer mar gaya
                // ho toh naye page ki history abhi baaki hai —
                // purana kaam use settled keh kar wake/draft
                // aage nahi bhejega.
                if (AppLock.isLocked(this@JennaActivity)) {
                    // Beech me tala laga: history paint nahi
                    // hui (ya DOM scrub hoga), PIN khulne
                    // par phir aayegi. Settled kehna jhooth
                    // hota.
                    historyDelivered = false
                    historySettled = false
                } else if (pageAtStart == pageGeneration.get()) {
                    historySettled = true
                }
                deliverPendingAttachPaint()
                // Renderer marne par atka aakhri jawab
                // wake se pehle: wake naya turn chalaye toh
                // pehchan badal kar purana jawab dab jata.
                deliverPendingTurnFinal()
                deliverWakeCommand()
                deliverComposerDraftThenDraft()
                deliverWakeDroppedNote()
                deliverStreamRestore()
                deliverRendererGoneNote()
            }
        }
    }

    /**
     * Pending cheez page ko bhejo aur "mil gaya" (JS ka 1)
     * jawab ka intezaar karo. Jawab na aaye (renderer mar
     * gaya, function nahi mila) toh pending waisi hi rehti
     * hai aur agle page par dobara jati hai — pehle bhejte
     * hi saaf ho jane se wake command/draft chup-chaap kho
     * sakta tha.
     */
    private fun deliverPending(
        fn: String,
        value: String,
        page: Long,
        onAck: (Boolean) -> Unit
    ) {
        val quoted = JSONObject.quote(value)
        runOnUiThread {
            try {
                val view = web
                if (view == null || !pageReady ||
                    page != pageGeneration.get()
                ) {
                    onAck(false)
                    return@runOnUiThread
                }
                view.evaluateJavascript(
                    "(window.$fn && window.$fn($quoted)) ? '1' : '0'"
                ) { result -> onAck(result == "\"1\"") }
            } catch (ignored: Throwable) {
                onAck(false)
            }
        }
    }

    private fun deliverDraft() {
        if (AppLock.isLocked(this)) return
        synchronized(this) {
            val draft = pendingDraft ?: return
            if (!pageReady || !historySettled) return
            val page = pageGeneration.get()
            if (draftInFlightPage == page) return
            draftInFlightPage = page
            deliverPending("__jennaDraft", draft, page) { ok ->
                var again: Boolean
                synchronized(this@JennaActivity) {
                    if (draftInFlightPage == page) {
                        draftInFlightPage = -1L
                    }
                    // Ack aate-aate tala lag gaya ho toh
                    // draft DOM scrub me mit chuka hoga —
                    // pending saaf karne se woh hamesha ke
                    // liye kho jata. Purane page ka ack naye
                    // page ki paint ka saboot bhi nahi hai.
                    if (ok && pendingDraft == draft &&
                        page == pageGeneration.get() &&
                        !AppLock.isLocked(this@JennaActivity)
                    ) {
                        pendingDraft = null
                    }
                    // Beech me naya draft aa gaya ho toh woh
                    // bhi abhi jayega; fail par dobara koshish
                    // agle page/trigger par hogi, loop nahi.
                    again = ok && pendingDraft != null
                }
                if (again) deliverDraft()
            }
        }
    }

    /**
     * Composer draft taaza page par wapas, phir share
     * draft uske aage judega — ulta kram hota toh
     * restore share wale text ko dekh kar ruk jata aur
     * user ka likha kho jata. Is page par restore ho
     * chuka ho (ya draft hai hi nahi) toh share turant.
     * Ack fail (renderer phir mara/tala) toh share agle
     * trigger tak rukega, wahi kram phir chalega.
     */
    private fun deliverComposerDraftThenDraft() {
        try {
            if (AppLock.isLocked(this)) return
            val text: String?
            val page: Long
            synchronized(this) {
                text = composerDraftText
                page = pageGeneration.get()
                if (text.isNullOrEmpty() ||
                    composerDraftRestoredPage == page
                ) {
                    // Kuch restore karna hi nahi.
                    deliverDraft()
                    return
                }
                if (!pageReady || !historySettled) return
                if (composerDraftInFlightPage == page) return
                composerDraftInFlightPage = page
            }
            val payload = JSONObject()
                .put("text", text)
                .put("start", composerDraftSelStart)
                .put("end", composerDraftSelEnd)
                .put("focused", composerDraftFocused)
                .toString()
            deliverPending(
                "__jennaComposerRestore", payload, page
            ) { ok ->
                var go = false
                synchronized(this@JennaActivity) {
                    if (composerDraftInFlightPage == page) {
                        composerDraftInFlightPage = -1L
                    }
                    // Purane page/tala ke baad ka ack is
                    // page ki paint ka saboot nahi —
                    // restore agle trigger par phir hoga.
                    if (ok && page == pageGeneration.get() &&
                        !AppLock.isLocked(this@JennaActivity)
                    ) {
                        composerDraftRestoredPage = page
                        go = true
                    }
                }
                if (go) deliverDraft()
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Aadha streaming bulbula taaza page par wapas.
     * Sirf chalte turn ka, final jawab tay hone se
     * pehle, ek page par ek baar. Final aane par JS
     * restored bulbula hata deta hai (paintDbRows/
     * __jennaDone), isliye dohra jawab nahi banta.
     * Snapshot khaali ho (jawab abhi shuru hi nahi
     * hua) toh typing wala bulbula banta hai taaki
     * aage ke tukde wahi paint hon.
     */
    private fun deliverStreamRestore() {
        try {
            if (AppLock.isLocked(this) || !pageReady ||
                !historySettled
            ) {
                return
            }
            val generation = turnGeneration.get()
            if (turnJob?.isActive != true) return
            val text: String
            val page: Long
            synchronized(this) {
                // Final jawab tay ho chuka hai toh aadha
                // bulbula wapas nahi — pura jawab apne
                // ek raaste (DB/pending ack) se aayega.
                if (streamSnapshotGeneration != generation ||
                    pendingTurnFinalGeneration == generation
                ) {
                    return
                }
                page = pageGeneration.get()
                if (streamRestoredPage == page ||
                    streamRestoreInFlightPage == page
                ) {
                    return
                }
                streamRestoreInFlightPage = page
                // Sirf khaali jagah aayi ho toh khaali hi
                // bhejo — taaza page par typing wale
                // bindu banein, khaali bulbula nahi.
                val raw = streamSnapshotText.toString()
                text = if (raw.isBlank()) "" else raw
            }
            deliverPending(
                "__jennaStreamRestore", text, page
            ) { ok ->
                synchronized(this@JennaActivity) {
                    if (streamRestoreInFlightPage == page) {
                        streamRestoreInFlightPage = -1L
                    }
                    if (ok && page == pageGeneration.get() &&
                        !AppLock.isLocked(this@JennaActivity)
                    ) {
                        streamRestoredPage = page
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun deliverCrashNote() {
        // Tala laga ho toh crash wajah DOM me nahi
        // jayegi; note native pending rahegi, PIN
        // khulte hi paint hogi.
        if (AppLock.isLocked(this)) return
        synchronized(this) {
            if (crashNoteDelivered) return
            val note = pendingCrashNote ?: return
            if (!pageReady) return
            val page = pageGeneration.get()
            if (noteInFlightPage == page) return
            noteInFlightPage = page
            deliverPending("__jennaNote", note, page) { ok ->
                synchronized(this@JennaActivity) {
                    if (noteInFlightPage == page) {
                        noteInFlightPage = -1L
                    }
                    // Ack par note mit ti nahi: tala lagne
                    // par DOM scrub hota hai aur note PIN
                    // khulne par phir paint hoti hai. Ack
                    // tala lagne ke baad aaye toh delivered
                    // kehna jhooth hoga — scrub use mita
                    // chuka hai. Purane page ka ack bhi
                    // naye page ka saboot nahi.
                    if (ok && pendingCrashNote == note &&
                        page == pageGeneration.get() &&
                        !AppLock.isLocked(this@JennaActivity)
                    ) {
                        crashNoteDelivered = true
                    }
                }
            }
        }
    }

    /**
     * Tala ke peeche chhoda wake/mic kaam: PIN khulne par
     * imaandar note ek baar, purana kaam kabhi apne aap
     * nahi. History paint ke baad hi jayega (kram sahi
     * rahe); page taiyaar na ho toh note pending rahega.
     */
    private fun deliverWakeDroppedNote() {
        if (!wakeDroppedWhileLocked) return
        if (AppLock.isLocked(this) || !pageReady ||
            !historySettled
        ) {
            return
        }
        wakeDroppedWhileLocked = false
        jsCallRaw(
            "__jennaNote",
            "Tala laga tha, isliye woh boli hui baat maine " +
                "nahi chalayi \uD83D\uDE48 Ab khul gaya hai, " +
                "phir bolo na."
        )
    }

    /** Renderer marne wala note: tala/history ke baad hi. */
    private fun deliverRendererGoneNote() {
        if (!rendererGoneNote) return
        if (AppLock.isLocked(this) || !pageReady ||
            !historySettled
        ) {
            return
        }
        // Beech me naya message aa gaya ho toh purana
        // note naye turn ke beech nahi ghusega.
        if (rendererGoneGeneration != turnGeneration.get()) {
            rendererGoneNote = false
            return
        }
        val page = pageGeneration.get()
        synchronized(this) {
            if (rendererNoteInFlightPage == page) return
            rendererNoteInFlightPage = page
        }
        // Turn ab renderer ke saath nahi rukta, isliye
        // note bhi wahi kahega jo asal me hua: kaam
        // jaari hai, ya baatcheet taaza karke wapas
        // la di hai. "Jawab ruk gaya, dobara bolo"
        // ab jhooth hota. Note __jennaNote se jayega —
        // __jennaDone chalte turn ki kataar hata deta.
        val text = if (turnJob?.isActive == true) {
            "Ek pal ke liye screen band ho gayi thi, " +
                "par kaam ruka nahi hai — wahi se jaari " +
                "hai, jawab yahi aayega."
        } else {
            "Ek pal ke liye screen band ho gayi thi, " +
                "baatcheet taaza karke wapas la di hai. " +
                "Main yahi hu."
        }
        deliverPending("__jennaNote", text, page) { ok ->
            synchronized(this@JennaActivity) {
                if (rendererNoteInFlightPage == page) {
                    rendererNoteInFlightPage = -1L
                }
                // Ack tala lagne ke baad aaye toh note
                // DOM scrub me mit chuka hoga — pending
                // waisa hi rahega, PIN khulne par phir
                // jayega. Purane page ka ack naye page
                // ka saboot nahi hai.
                if (ok && page == pageGeneration.get() &&
                    !AppLock.isLocked(this@JennaActivity)
                ) {
                    rendererGoneNote = false
                }
            }
        }
    }

    /**
     * Turn ka aakhri jawab paint karo — aur yaad bhi
     * rakho. Renderer jawab paint hone ke baad par turn
     * ke finally se pehle mar jaye toh bulbula naye
     * page par nahi hota; finally tay karega ki jawab
     * DB kataar se dobara paint hoga ya yahi text
     * pending bankar jayega. Renderer turn ke chalte
     * pehle hi mar chuka ho toh yaha paint bilkul nahi:
     * DB kataar history/sync se aayegi, done se bhi
     * paint karne par dohra bulbula banta.
     */
    private fun deliverTurnDone(text: String, generation: Long) {
        try {
            if (generation != turnGeneration.get()) return
            synchronized(this) {
                pendingTurnFinalGeneration = generation
                pendingTurnFinalText = text
                pendingTurnFinalDecidedGeneration = -1L
            }
            if (rendererDiedTurnGeneration == generation) {
                return
            }
            jsCall("__jennaDone", text, generation)
        } catch (ignored: Throwable) {
        }
    }

    private fun clearPendingTurnFinal(generation: Long) {
        synchronized(this) {
            if (pendingTurnFinalGeneration == generation) {
                pendingTurnFinalGeneration = -1L
                pendingTurnFinalText = null
            }
        }
    }

    /**
     * Renderer marne wale turn ka aakhri jawab jiski DB
     * kataar hai hi nahi (galti wali line, khaali jawab,
     * save fail) — pending text ack ke saath paint
     * hoga. Page taiyaar na ho, tala laga ho ya history
     * baaki ho toh pending waisa hi rahega; agla trigger
     * (history khatm, screen wapas, PIN khulna) phir
     * koshish karega. Dohra nahi banta: ack mile tabhi
     * pending saaf hota hai, aur DB kataar wale jawab
     * par finally pending pehle hi saaf kar deta hai.
     */
    private fun deliverPendingTurnFinal() {
        try {
            val generation: Long
            val text: String
            synchronized(this) {
                generation = pendingTurnFinalGeneration
                text = pendingTurnFinalText ?: return
                // Finally ka DB faisla baaki hai toh abhi
                // paint nahi — history wahi jawab paint
                // kar chuki ho sakti hai.
                if (pendingTurnFinalDecidedGeneration !=
                    generation
                ) {
                    return
                }
            }
            if (generation != turnGeneration.get()) {
                clearPendingTurnFinal(generation)
                return
            }
            // Aam turn ka done pehle hi paint ho chuka
            // hai — pending sirf renderer-death jaal hai.
            if (rendererDiedTurnGeneration != generation) return
            if (AppLock.isLocked(this) || !pageReady ||
                !historySettled
            ) {
                return
            }
            val page = pageGeneration.get()
            synchronized(this) {
                if (pendingTurnFinalInFlightPage == page) return
                pendingTurnFinalInFlightPage = page
            }
            val safe = if (text.length > MAX_PAINT_CHARS) {
                text.take(MAX_PAINT_CHARS) +
                    "\n\n(Jawab bahut lamba tha, yaha kata " +
                    "hua dikh raha hai.)"
            } else {
                text
            }
            val quoted = JSONObject.quote(safe)
            runOnUiThread {
                try {
                    if (page != pageGeneration.get() ||
                        generation != turnGeneration.get() ||
                        AppLock.isLocked(this@JennaActivity)
                    ) {
                        synchronized(this@JennaActivity) {
                            if (pendingTurnFinalInFlightPage ==
                                page
                            ) {
                                pendingTurnFinalInFlightPage = -1L
                            }
                        }
                        return@runOnUiThread
                    }
                    web?.evaluateJavascript(
                        "(window.__jennaDone ? " +
                            "(window.__jennaDone($quoted), '1') " +
                            ": '0')"
                    ) { result ->
                        synchronized(this@JennaActivity) {
                            if (pendingTurnFinalInFlightPage ==
                                page
                            ) {
                                pendingTurnFinalInFlightPage = -1L
                            }
                            // Ack tala lagne ke baad aaye
                            // toh bulbula scrub me mit
                            // chuka hoga; purane page ka
                            // ack naye page ka saboot nahi.
                            // Dono haal me pending rahega
                            // aur dobara paint hoga.
                            if (result == "\"1\"" &&
                                page == pageGeneration.get() &&
                                !AppLock.isLocked(
                                    this@JennaActivity
                                ) &&
                                pendingTurnFinalGeneration ==
                                generation
                            ) {
                                pendingTurnFinalGeneration = -1L
                                pendingTurnFinalText = null
                            }
                        }
                    }
                } catch (ignored: Throwable) {
                    synchronized(this@JennaActivity) {
                        if (pendingTurnFinalInFlightPage == page) {
                            pendingTurnFinalInFlightPage = -1L
                        }
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Pending mic maang 5 second se purani hai kya. */
    private fun pendingListenExpired(): Boolean =
        pendingListenAtMs <= 0L ||
            android.os.SystemClock.elapsedRealtime() -
                pendingListenAtMs > 5_000L

    /** Widget/shortcut/wake awaaz: phone ka asal mic. */
    private fun maybeStartListening() {
        if (AppLock.isLocked(this)) {
            // Tala ke peeche atka mic PIN khulne par
            // apne aap nahi khulega — purani maang
            // chhod do, note khulne par jayega.
            if (pendingListen) {
                pendingListen = false
                wakeDroppedWhileLocked = true
            }
            return
        }
        // Purani pending maang chhod do: screen der
        // baad saamne aane par mic achanak nahi
        // khulega. Taaza maang (widget/wake tap,
        // mic button) 5 second ke andar waisi hi.
        if (pendingListen && pendingListenExpired()) {
            pendingListen = false
            return
        }
        if (!pendingListen || !resumed) return
        try {
            window.decorView.postDelayed({
                try {
                    if (isFinishing || isDestroyed) {
                        pendingListen = false
                        return@postDelayed
                    }
                    // Der ke beech screen peeche chali gayi toh
                    // pending waisa hi rahega, wapas aane par
                    // onResume phir koshish karega — par sirf
                    // 5 second ki seema ke andar; usse der
                    // baad wapas aane par purani maang
                    // maybeStartListening me chhoot jayegi.
                    if (!resumed) return@postDelayed
                    // Der ke beech tala lag gaya ho toh mic
                    // maang chhod do — PIN khulne par purana
                    // mic apne aap nahi khulega.
                    if (AppLock.isLocked(this@JennaActivity)) {
                        if (pendingListen) {
                            pendingListen = false
                            wakeDroppedWhileLocked = true
                        }
                        return@postDelayed
                    }
                    // Dohra tap: pehla runnable pending kha
                    // chuka, dusra dusra mic nahi kholega.
                    if (!pendingListen || micInFlight) {
                        return@postDelayed
                    }
                    // 600ms ki der me maang 5 second se
                    // purani ho gayi ho toh mic nahi.
                    if (pendingListenExpired()) {
                        pendingListen = false
                        return@postDelayed
                    }
                    pendingListen = false
                    micInFlight = true
                    WakeWordEngine.pauseMic(this, 300_000L)
                    VoiceEngine.stop()
                    val intent = Intent(
                        RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                    ).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE, "hi-IN"
                        )
                        putExtra(
                            RecognizerIntent.EXTRA_PROMPT,
                            "Bolo, sun rahi hu\u2026"
                        )
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQUEST_SPEECH)
                } catch (ignored: Throwable) {
                    micInFlight = false
                    // Mic na khule toh chat waisi hi saamne
                    // hai, aur wake 30 second behra nahi.
                    WakeWordEngine.resumeMic(this, 300L)
                    try {
                        web?.evaluateJavascript(
                            "window.__jennaMicDone && " +
                                "window.__jennaMicDone(true)",
                            null
                        )
                    } catch (ignored2: Throwable) {
                    }
                }
            }, 600L)
        } catch (ignored: Throwable) {
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        // Mic natija tala lagne ke baad aaya ho toh suna
        // kaam chhod do — PIN khulne par purana bola kaam
        // apne aap nahi chalega. Note khulne par jayega.
        if (AppLock.isLocked(this) &&
            requestCode == REQUEST_SPEECH
        ) {
            micInFlight = false
            // User ne khud mic band kiya ho toh note bhi
            // nahi — kuch suna hi nahi gaya tha.
            if (resultCode == RESULT_OK) {
                wakeDroppedWhileLocked = true
            }
            WakeWordEngine.resumeMic(this, 700L)
            return
        }
        // Picker/camera/screen me der lagi aur tala lag
        // gaya ho toh natija yahi atka rahega — PIN khulte
        // hi chalega. Tala ke peeche kuch bheja/paint nahi
        // hoga, screen-vision service bhi nahi chalegi.
        if (AppLock.isLocked(this) &&
            requestCode in intArrayOf(
                REQUEST_SCREEN, REQUEST_ATTACH_CAMERA,
                REQUEST_ATTACH_PHOTO, REQUEST_ATTACH_FILE
            )
        ) {
            synchronized(this) {
                pendingActivityResults.add(
                    HeldActivityResult(requestCode, resultCode, data)
                )
            }
            return
        }
        handleActivityResult(requestCode, resultCode, data)
    }

    /** PIN khulne par atke picker/camera/screen/mic natije. */
    private fun deliverPendingActivityResults() {
        if (AppLock.isLocked(this)) return
        val held = synchronized(this) {
            val copy = pendingActivityResults.toList()
            pendingActivityResults.clear()
            copy
        }
        for (result in held) {
            // Beech me tala phir lag jaye toh baaki phir atke.
            if (AppLock.isLocked(this)) {
                synchronized(this) {
                    pendingActivityResults.add(result)
                }
                continue
            }
            handleActivityResult(
                result.requestCode, result.resultCode, result.data
            )
        }
    }

    /**
     * Tala ke peeche atke send PIN khulte hi jayenge —
     * ek-ek karke. Pehle saare ek saath bhej diye jate
     * the: pehla send sirf turn kataar me rakhta tha,
     * dusra use shuru hone se pehle hi cancel kar deta
     * tha — pehla message DB me bhi nahi jata tha,
     * jawab kabhi aata hi nahi tha. Ab ek turn khatm
     * hone par hi agli held jati hai (turn ke finally
     * se). Beech me tala/clear phir aa jaye toh
     * sendLockedInternal use kataar me wapas rakh dega
     * aur kataar wahi ruk jayegi.
     */
    private fun deliverHeldSend() {
        if (AppLock.isLocked(this)) return
        while (true) {
            // Kataar pehle hi apne naam karo (nishan -2),
            // turn baad me chalao: pehle pehchan send ke
            // lautne ke baad lagti thi — tez turn ka
            // finally usse pehle -1 dekh kar agli held
            // chhod deta, phir purani pehchan kataar ko
            // hamesha ke liye band kar deti thi.
            val send = synchronized(this) {
                if (heldChainGeneration != -1L) return
                if (pendingHeldSends.isEmpty()) return
                heldChainGeneration = -2L
                pendingHeldSends.removeAt(0)
            }
            val generation = try {
                synchronized(this) {
                    sendLockedInternal(
                        send.text, send.imageBase64,
                        send.attachmentName, send.attachmentText
                    )
                }
            } catch (error: Throwable) {
                synchronized(this) {
                    if (heldChainGeneration == -2L) {
                        heldChainGeneration = -1L
                    }
                }
                throw error
            }
            // Nishan ab bhi apna hai tabhi asal pehchan
            // lagao: turn pehle hi khatm hokar finally
            // agli held chala chuka ho toh uski pehchan
            // upar purani nahi likhni.
            val claimed = synchronized(this) {
                if (heldChainGeneration == -2L) {
                    heldChainGeneration =
                        if (generation > 0L) generation else -1L
                    true
                } else {
                    false
                }
            }
            when {
                // Turn chal pada (ya finally agli chala
                // chuka): khatm hone par agli.
                generation > 0L -> return
                // Finally kataar aage badha chuka hai.
                !claimed -> return
                // Phir held ho gaya (tala/clear): ruk jao,
                // khulne par phir bulaya jayega.
                generation == -1L -> return
                // Khaali/lamba/destroyed: agli par badho.
                else -> continue
            }
        }
    }

    private fun handleActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        try {
            // Drive account chunna / anumati ka natija
            // (v174 port). Tala laga ho toh band.
            if (requestCode == 9150 || requestCode == 9151) {
                if (!AppLock.isLocked(this)) {
                    com.radhe.assistant.memory.DriveSyncManager
                        .onActivityResult(
                            this, requestCode, resultCode, data
                        )
                }
                return
            }
            if (requestCode == REQUEST_SCREEN) {
                handleScreenConsent(resultCode, data)
                return
            }
            if (requestCode == REQUEST_ATTACH_CAMERA) {
                handleCameraResult(resultCode)
                return
            }
            if (requestCode == REQUEST_ATTACH_PHOTO ||
                requestCode == REQUEST_ATTACH_FILE
            ) {
                handleAttachResult(
                    requestCode == REQUEST_ATTACH_PHOTO,
                    resultCode, data
                )
                return
            }
            if (requestCode != REQUEST_SPEECH) return
            micInFlight = false
            // Mic band ho gaya (jawab/cancel/khaali, sab) —
            // wake abhi sunega, 30 second baad nahi.
            WakeWordEngine.resumeMic(this, 700L)
            try {
                web?.evaluateJavascript(
                    "window.__jennaMicDone && " +
                        "window.__jennaMicDone()",
                    null
                )
            } catch (ignored: Throwable) {
            }
            // User ne khud band kiya toh nag nahi; par mic
            // khula aur kuch suna hi nahi toh Jenna apni
            // boli me dobara poochhegi — chup-chaap gayab
            // hona robotic lagta tha.
            if (resultCode != RESULT_OK) return
            val heard = data
                ?.getStringArrayListExtra(
                    RecognizerIntent.EXTRA_RESULTS
                )
                ?.firstOrNull()?.trim().orEmpty()
            if (heard.isNotEmpty()) {
                pendingWakeCommand = heard.take(8_000)
                deliverWakeCommand()
            } else {
                jsCall(
                    "__jennaNote",
                    "arre, suna nahi maine \uD83D\uDE48 " +
                        "ek baar phir bolo na",
                    turnGeneration.get()
                )
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Screen vision ka consent dabba (Android ka apna).
     * User haan dabaye tabhi service chalegi — bypass kabhi
     * nahi. Sawaal pending rakha hai; frame aate hi wahi
     * sawaal photo ke saath dimag ko jayega.
     */
    private fun requestScreenVision(text: String?) {
        try {
            // Consent dabba sirf saamne wali, tala-
            // khuli screen se khulega — peeche/tala
            // par maang pending bhi nahi rakhegi.
            if (!museActionAllowed()) return
            if (!text.isNullOrBlank()) {
                pendingScreenText = text.trim().take(8_000)
            }
            // Ek maang pehle se consent/frame ke intezaar
            // me hai toh dusri wahi sawaal taaza karke
            // ruk jayegi — dusra consent dabba ya dusra
            // frame-intezaar nahi khada hoga.
            synchronized(this) {
                if (screenInFlight) return
                screenInFlight = true
            }
            if (ScreenVision.running) {
                sendWithScreenFrame(
                    System.currentTimeMillis() + 3_000L
                )
                return
            }
            val manager = getSystemService(
                android.content.Context.MEDIA_PROJECTION_SERVICE
            ) as android.media.projection.MediaProjectionManager
            val consentStamp =
                android.os.SystemClock.elapsedRealtime()
            screenConsentAtMs = consentStamp
            @Suppress("DEPRECATION")
            startActivityForResult(
                manager.createScreenCaptureIntent(), REQUEST_SCREEN
            )
            // Consent ki der-seema (2 minute): dabba
            // khula chhod kar user chala jaye toh maang
            // atki rehti thi — baad ki har "screen
            // dekho" chup-chaap gir jati thi, jawab
            // kabhi nahi. Seema par maang saaf + imaandar
            // khabar; der se aaya haan bhi nahi chalega
            // (handleScreenConsent wahi stamp jaanchta
            // hai), warna purana sawaal taaza screen
            // par bina bole chala jata tha.
            window.decorView.postDelayed({
                try {
                    if (screenInFlight &&
                        screenConsentAtMs == consentStamp
                    ) {
                        screenInFlight = false
                        pendingScreenText = null
                        jsCall(
                            "__jennaDone",
                            "Screen dekhne ki permission " +
                                "ka intezaar khatam kar " +
                                "diya. Jab dekhna ho toh " +
                                "phir bolo na.",
                            turnGeneration.get()
                        )
                    }
                } catch (ignored: Throwable) {}
            }, 120_000L)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.request", error)
            screenInFlight = false
            pendingScreenText = null
            jsCall(
                "__jennaDone",
                "Screen dekhne ki permission wala dabba khul " +
                    "nahi paya. Dobara bolo, phir try karti hu.",
                turnGeneration.get()
            )
        }
    }

    private fun handleScreenConsent(resultCode: Int, data: Intent?) {
        try {
            if (resultCode != RESULT_OK || data == null) {
                screenInFlight = false
                pendingScreenText = null
                screenConsentAtMs = 0L
                jsCall(
                    "__jennaDone",
                    "Theek hai, screen nahi dekhungi. Jab mann " +
                        "ho toh \"screen dekho\" bolna, permission " +
                        "de dena.",
                    turnGeneration.get()
                )
                return
            }
            // Der-seema paar haan: vision shuru hi nahi
            // hogi aur purana sawaal bhi nahi jayega —
            // user ne woh haan us pal ke liye di thi.
            // Stamp 0 ho (activity dobara bani) toh bhi
            // wahi: bina maang ke screen nahi khulegi.
            val consentAge =
                android.os.SystemClock.elapsedRealtime() -
                    screenConsentAtMs
            screenConsentAtMs = 0L
            if (consentAge < 0L || consentAge > 120_000L) {
                screenInFlight = false
                pendingScreenText = null
                jsCall(
                    "__jennaDone",
                    "Permission me der ho gayi, isliye " +
                        "screen nahi kholi. Phir bolo, " +
                        "turant dekh lungi.",
                    turnGeneration.get()
                )
                return
            }
            ScreenVisionService.start(this, resultCode, data)
            // Pehla frame aane me ek pal lagta hai — pakki
            // 1.2 second ki ghadi par nahi, frame aate hi
            // bhejo (5 second tak intezaar). Pehle dheemi
            // shuruaat par sawaal bina photo chala jata tha.
            sendWithScreenFrame(
                System.currentTimeMillis() + 5_000L
            )
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.consent", error)
            screenInFlight = false
            pendingScreenText = null
            jsCall(
                "__jennaDone",
                "Screen dekhna shuru nahi ho paya. Dobara " +
                    "bolo, phir try karti hu.",
                turnGeneration.get()
            )
        }
    }

    /**
     * Pending sawaal taaza frame ke saath dimag ko. Frame
     * abhi na aaya ho toh deadline tak ruk-ruk kar dekho;
     * photo na jaye toh model ko bhi saaf batao — pehle
     * photo na hone par bhi "photo hai" likha jata tha,
     * model andaze se screen bata sakta tha.
     */
    private fun sendWithScreenFrame(deadlineMs: Long = 0L) {
        // Screen mar chuki ho toh atka intezaar wahi
        // rukega — mari screen se send/awaaz-band jaisi
        // side-effect nayi screen par nahi lagegi.
        if (isFinishing || isDestroyed) {
            screenInFlight = false
            pendingScreenText = null
            return
        }
        val frame = ScreenVision.latestFrame()
        if (frame == null &&
            System.currentTimeMillis() < deadlineMs
        ) {
            window.decorView.postDelayed({
                try { sendWithScreenFrame(deadlineMs) }
                catch (ignored: Throwable) {}
            }, 400L)
            return
        }
        val text = pendingScreenText
            ?: "Meri screen dekho, kya dikh raha hai?"
        pendingScreenText = null
        screenInFlight = false
        // Reel/BGMI par boli saath-baithe wali ho, report
        // wali nahi — model ko saaf ishara yahi se jata hai.
        val lower = text.lowercase()
        val saathHint = when {
            listOf("reel", "video", "insta").any {
                lower.contains(it)
            } -> " Reel saath dekh rahe hain: pehle " +
                "pratikriya do, hasna/pasand-napasand " +
                "natural boli me, screen ka bayan mat karo."
            listOf("bgmi", "game", "sensi", "khel").any {
                lower.contains(it)
            } -> " BGMI khel chal raha hai: screen dekh " +
                "kar seedhi madad do, sensi ki baat saaf " +
                "aur chhoti, cheat/mod kabhi nahi."
            else -> ""
        }
        synchronized(this) {
            sendLockedInternal(
                if (frame != null) {
                    text + "\n\n(Saath me meri abhi ki screen ki " +
                        "photo hai — wahi dekh kar jawab do." +
                        saathHint + ")"
                } else {
                    text + "\n\n(Screen ki photo is baar nahi " +
                        "aa payi — screen dekhe bina andaza mat " +
                        "lagao, saaf batao ki photo nahi aayi.)"
                },
                frame
            )
        }
        if (frame == null) {
            // Frame abhi nahi aaya — sawaal gaya hai, par
            // imaandari se keh do photo nahi gayi.
            // Shuruaat fail hui ho toh asal wajah bolo,
            // sirf "frame nahi aaya" gumrah karta tha.
            val startError = ScreenVision.recentStartError()
            jsCall(
                "__jennaNote",
                if (startError.isNotBlank()) startError
                else "Screen ka frame abhi nahi aaya, " +
                    "isliye is baar photo nahi gayi. Ek " +
                    "pal ruk kar phir \"screen dekho\" bolo.",
                turnGeneration.get()
            )
        }
    }

    private fun deliverWakeCommand() {
        if (AppLock.isLocked(this)) {
            // Tala ke peeche atka wake kaam pending nahi
            // rahega — PIN khulne par purana kaam apne
            // aap chal jana hi khaami thi. Chhod do,
            // note khulne par jayega.
            synchronized(this) {
                if (pendingWakeCommand != null) {
                    pendingWakeCommand = null
                    wakeDroppedWhileLocked = true
                }
                wakeInFlightPage = -1L
            }
            return
        }
        synchronized(this) {
            val command = pendingWakeCommand ?: return
            // History paint se pehle wake nahi jayega, warna
            // naya bulbula purani baatcheet ke upar judta aur
            // history chhod di jati. History ka finally hi
            // ise bhejega.
            if (!pageReady || !historySettled) return
            val page = pageGeneration.get()
            if (wakeInFlightPage == page) return
            wakeInFlightPage = page
            deliverPending("__jennaWake", command, page) { ok ->
                var again: Boolean
                synchronized(this@JennaActivity) {
                    if (wakeInFlightPage == page) {
                        wakeInFlightPage = -1L
                    }
                    // Purane page ka ack naye page par
                    // dobara bheje gaye command ko saaf
                    // nahi karega — nayi paint fail ho
                    // toh command kho jata.
                    // Ack aate-aate tala lag gaya ho toh
                    // page ka send tala par ruk chuka
                    // hoga aur DOM scrub ho chuka hoga:
                    // command chala hi nahi, isliye woh
                    // "tala par chhoda" bankar khulne par
                    // imaandar note dega — pehle woh
                    // chup-chaap kho jata tha (draft/crash
                    // ack par yeh jaal pehle se tha, wake
                    // par bacha tha).
                    if (ok && pendingWakeCommand == command &&
                        page == pageGeneration.get()
                    ) {
                        pendingWakeCommand = null
                        // §492: is turn ka jawab awaaz me.
                        wakeSpeakArmedUntilMs =
                            android.os.SystemClock
                                .elapsedRealtime() + 15_000L
                        if (AppLock.isLocked(
                                this@JennaActivity
                            )
                        ) {
                            wakeDroppedWhileLocked = true
                        }
                    }
                    again = ok && pendingWakeCommand != null
                }
                if (again) deliverWakeCommand()
            }
        }
    }


    /**
     * Peeche se aaye naye bulbule (pehle-message, subah
     * haal, samay wala kaam, Telegram) khuli chat me bhi
     * dikhen — pehle woh DB me save hokar bhi is page par
     * kabhi paint nahi hote the, sirf app dobara kholne
     * par dikhte the. Pehchan (message id) se dohra
     * rukta hai; apna chalta turn ho toh ruk jao, uske
     * khatm hone par nishan aage badhega (apne bulbule
     * pehle se paint hain, dohre nahi aayenge).
     */
    private fun syncChatFromDb() {
        if (!resumed || !pageReady || !historySettled) return
        // History paint atki hai toh sync usi kataar ko
        // neeche ulta kram me nahi paint karega; history
        // paint ke baad poll/finally sync phir chalega.
        if (historyPaintPending) return
        if (AppLock.isLocked(this)) return
        if (turnJob?.isActive == true) return
        synchronized(this) {
            if (chatSyncInFlight) return
            chatSyncInFlight = true
        }
        val pageAtStart = pageGeneration.get()
        val clearGenAtStart = clearGeneration.get()
        val clearInFlightAtStart = clearChatInFlight
        scope.launch {
            var retryAfterTurn = false
            try {
                val rows = withTimeoutOrNull(5_000L) {
                    withContext(Dispatchers.IO) {
                        val app = AssistantApp.from(
                            this@JennaActivity
                        )
                        app.sessions.messagesAfter(
                            app.sessions.currentSessionId(),
                            lastPaintedMessageId, 50
                        )
                    }
                }.orEmpty()
                if (rows.isEmpty() ||
                    pageAtStart != pageGeneration.get() ||
                    clearInFlightAtStart ||
                    clearGenAtStart != clearGeneration.get() ||
                    clearChatInFlight ||
                    !pageReady || AppLock.isLocked(
                        this@JennaActivity
                    )
                ) {
                    return@launch
                }
                // Kataar padhte-padhte apna turn shuru ho gaya
                // ho toh ab paint nahi — nishan bhi aage nahi
                // badhega. Turn khatm hone par uska finally
                // phir sync chalata hai; woh is sync ke
                // inFlight se ruk gaya ho toh neeche finally
                // dobara koshish karega.
                if (turnJob?.isActive == true) {
                    retryAfterTurn = true
                    return@launch
                }
                val ownIds = synchronized(this@JennaActivity) {
                    ownPaintedRowIds.toSet()
                }
                // History wala hi jaal: 50 kataar ki safai
                // Main par nahi, peeche thread par.
                val array = withContext(Dispatchers.IO) {
                val array = JSONArray()
                for (row in rows) {
                    // Apne turn ka bulbula screen par pehle se
                    // hai — dohra paint nahi, par nishan uske
                    // aage badh sakta hai kyunki woh paint hai.
                    if (row.id in ownIds) continue
                    if (row.role != "user" &&
                        row.role != "assistant" &&
                        row.role != "note"
                    ) continue
                    val text = if (row.role == "assistant") {
                        JennaPersona.cleanForChat(
                            row.content.replace(
                                Regex(
                                    """\[(?:Jawab|Pichla turn) beech me ruk[^\]]*\]"""
                                ),
                                ""
                            )
                        ).trim()
                    } else {
                        row.content.trim()
                    }
                    if (text.isEmpty()) continue
                    array.put(
                        JSONObject()
                            .put("role", row.role)
                            .put("id", row.id)
                            .put("text", text.take(6_000))
                    )
                }
                array
                }
                // Safai ke dauraan apna turn shuru ho gaya
                // ho toh paint nahi — nishan bhi nahi
                // badhega, turn ke finally wala sync
                // wahi kataar laayega.
                if (turnJob?.isActive == true) {
                    retryAfterTurn = true
                    return@launch
                }
                // Nishan sirf un kataaron ke aage jo paint
                // ho gayin (ya apne turn ki pehle se paint
                // hain / paint ho hi nahi sakti). Paint ka
                // "mil gaya" jawab aaye tabhi nishan badhega.
                val maxId = rows.maxOf { it.id }
                if (array.length() == 0) {
                    lastPaintedMessageId = maxOf(
                        lastPaintedMessageId, maxId
                    )
                    synchronized(this@JennaActivity) {
                        ownPaintedRowIds.removeAll { it <= maxId }
                    }
                    return@launch
                }
                val quoted = JSONObject.quote(array.toString())
                runOnUiThread {
                    try {
                        // Kataar padhte-padhte renderer mar
                        // gaya ho toh paint taaza page me
                        // nahi jayega — waha history khud
                        // wahi kataarein layegi, aur nishan
                        // ack bina aage nahi badhega.
                        if (pageAtStart != pageGeneration.get() ||
                            clearGenAtStart !=
                            clearGeneration.get() ||
                            clearChatInFlight ||
                            !pageReady ||
                            AppLock.isLocked(
                                this@JennaActivity
                            )
                        ) {
                            return@runOnUiThread
                        }
                        web?.evaluateJavascript(
                            "(window.__jennaNewMessages && " +
                                "window.__jennaNewMessages(" +
                                quoted + ")) ? '1' : '0'"
                        ) { result ->
                            // Ack purane page ka ho ya tala
                            // lag chuka ho toh nishan aage
                            // nahi badhega — kataar naye
                            // page/PIN khulne par phir paint
                            // hogi (JS pehchan dohra rokegi).
                            if (result == "\"1\"" &&
                                pageAtStart ==
                                pageGeneration.get() &&
                                clearGenAtStart ==
                                clearGeneration.get() &&
                                !clearChatInFlight &&
                                !AppLock.isLocked(
                                    this@JennaActivity
                                )
                            ) {
                                lastPaintedMessageId = maxOf(
                                    lastPaintedMessageId, maxId
                                )
                                synchronized(this@JennaActivity) {
                                    ownPaintedRowIds.removeAll {
                                        it <= maxId
                                    }
                                }
                            }
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
            } finally {
                synchronized(this@JennaActivity) {
                    chatSyncInFlight = false
                }
                if (retryAfterTurn &&
                    turnJob?.isActive != true
                ) {
                    syncChatFromDb()
                }
            }
        }
    }

    // Khuli chat har 15 second me peeche ke naye bulbule
    // dekhti hai — sirf saamne + tala khula ho tab.
    private val chatSyncPoll = object : Runnable {
        override fun run() {
            try {
                syncChatFromDb()
                if (resumed) {
                    window.decorView.postDelayed(this, 15_000L)
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /** PIN khul gaya: atki cheezein ab jayengi. */
    private fun onAppUnlocked() {
        runOnUiThread {
            try {
                if (resumed) {
                    try { approvalUi.attach() }
                    catch (ignored: Throwable) {}
                    askNotificationPermissionOnce()
                    // Attach bulbula pehle, phir atka send —
                    // warna jawab bina sawaal-bulbule aata.
                    deliverPendingAttachPaint()
                    deliverHeldSend()
                    deliverPendingActivityResults()
                    // Tala ke peeche history paint nahi hui
                    // thi (ya DOM scrub hua tha): pehle
                    // wahi aayegi, uska finally wake/draft/
                    // note sahi kram me bhejega. Crash note
                    // bhi usi raaste se history ke baad.
                    if (pageReady && !historyDelivered) {
                        historyDelivered = true
                        deliverHistoryThenPending()
                    } else {
                        deliverPendingTurnFinal()
                        deliverWakeCommand()
                        deliverComposerDraftThenDraft()
                        deliverCrashNote()
                        deliverWakeDroppedNote()
                        deliverStreamRestore()
                        deliverRendererGoneNote()
                    }
                    deliverIncomingCall()
                    maybeStartListening()
                    syncChatFromDb()
                    // PIN khulne par poll kataar phir
                    // shuru: pehle onAppUnlocked poll
                    // lagata hi nahi tha — tala ke
                    // peeche onPause/onResume wali
                    // kataar ruk chuki hoti thi, isliye
                    // khuli chat peeche ke naye bulbule
                    // tab tak nahi dekhti thi jab tak
                    // app peeche-saamne na ho. Dohri
                    // kataar na bane, pehle hatao.
                    try {
                        window.decorView
                            .removeCallbacks(chatSyncPoll)
                        window.decorView.postDelayed(
                            chatSyncPoll, 15_000L
                        )
                    } catch (ignored: Throwable) {
                    }
                    web?.evaluateJavascript(
                        "window.__jennaSyncNews && " +
                            "window.__jennaSyncNews()",
                        null
                    )
                    // Tala ke peeche Shizuku haalat bridge
                    // nahi deta tha — khulne par asal
                    // haalat taaza paint ho.
                    web?.evaluateJavascript(
                        "window.__jennaSyncShizuku && " +
                            "window.__jennaSyncShizuku()",
                        null
                    )
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /** WebView ke upar Kiwi-chehre wala shuruaat parda. */
    private fun setContentViewWithSplash(view: WebView) {
        try {
            val frame = android.widget.FrameLayout(this)
            frame.setBackgroundColor(Color.BLACK)
            frame.addView(
                view,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            val splash = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setBackgroundColor(
                    Color.parseColor("#0a1628")
                )
            }
            val face = android.widget.ImageView(this).apply {
                try {
                    val faceId = resources.getIdentifier(
                        "jenna_face", "drawable", packageName
                    )
                    if (faceId != 0) setImageResource(faceId)
                } catch (ignored: Throwable) {
                }
                scaleType =
                    android.widget.ImageView.ScaleType.CENTER_CROP
            }
            val size = (120 * resources.displayMetrics.density)
                .toInt()
            splash.addView(
                face,
                android.widget.LinearLayout.LayoutParams(size, size)
            )
            splash.addView(
                android.widget.TextView(this).apply {
                    text = "Kiwi"
                    setTextColor(Color.WHITE)
                    textSize = 22f
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, 36, 0, 0)
                }
            )
            frame.addView(
                splash,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            splashView = splash
            setContentView(frame)
            // Page kabhi taiyaar na ho toh parda hamesha
            // atka na rahe — 20 second me khud hate,
            // peeche jo hai woh dikhega.
            splash.postDelayed({ hideSplash() }, 20_000L)
        } catch (ignored: Throwable) {
            splashView = null
            setContentView(view)
        }
    }

    private fun hideSplash() {
        try {
            val splash = splashView ?: return
            splashView = null
            (splash.parent as? android.view.ViewGroup)
                ?.removeView(splash)
        } catch (ignored: Throwable) {
        }
    }


    /**
     * §503 Reel download dabba: share se aaya link, ya
     * copy kiya hua link (app saamne aane par clipboard
     * padha jata hai — Android peeche se padhne nahi
     * deta). Wahi link ek baar poochha jayega, yaad
     * rakha jata hai. Tala laga ho toh dabba nahi.
     */
    private fun maybeOfferReelDownload() {
        try {
            if (reelDialogShowing || isFinishing || isDestroyed) return
            if (AppLock.isLocked(this)) return
            var link = pendingReelLink
            if (link == null) {
                val cm = getSystemService(
                    android.content.Context.CLIPBOARD_SERVICE
                ) as? android.content.ClipboardManager
                val clip = cm?.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0)?.coerceToText(this)?.toString()
                } else null
                link = ReelDownloader.extractLink(text)
            }
            if (link == null) return
            val prefs = getSharedPreferences(
                "kiwi_reel", android.content.Context.MODE_PRIVATE
            )
            if (pendingReelLink == null &&
                prefs.getString("last_asked", null) == link
            ) return
            prefs.edit().putString("last_asked", link).apply()
            pendingReelLink = null
            reelDialogShowing = true
            val dialog = android.app.AlertDialog.Builder(this)
                .setTitle("Reel download karun? 🎬")
                .setMessage(
                    "Link mil gaya. Full quality me " +
                        "download karke Download/Kiwi me " +
                        "rakh dungi."
                )
                .setPositiveButton("Download karo") { _, _ ->
                    reelDialogShowing = false
                    pendingDraft = null
                    android.widget.Toast.makeText(
                        this,
                        "Download shuru kar diya ⏳ khabar me dikhega",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    ReelDownloader.download(this, link) { _, _ -> }
                }
                .setNegativeButton("Nahi") { _, _ ->
                    reelDialogShowing = false
                    deliverComposerDraftThenDraft()
                }
                .setOnCancelListener {
                    reelDialogShowing = false
                    deliverComposerDraftThenDraft()
                }
                .create()
            dialog.window?.decorView
                .guardTouchesWhenObscured()
            dialog.show()
        } catch (ignored: Throwable) {
            reelDialogShowing = false
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // Peeche wali service na uthi ho toh screen saamne
        // aate hi phir koshish (pehle sirf onCreate par
        // hoti thi — boot par roki gayi service app
        // khulne par bhi kabhi-kabhi mari rehti thi).
        // Chal rahi ho toh start() kuch nahi bigaadta.
        try {
            if (!AssistantService.isRunning) {
                AssistantService.start(this)
            }
        } catch (ignored: Throwable) {
        }
        try { web?.onResume() } catch (ignored: Throwable) {}
        // Page load fail hokar galti wali saadi page par
        // atka ho toh wapas aane par asal page phir
        // kholo — pehle woh page hamesha ke liye atki
        // rehti thi, app band karke kholna hi ilaaj tha.
        // Asset page load ho raha ho (url wahi hai) toh
        // haath nahi lagana. Nishan renderer-marne wale
        // raaste jaise peeche, taaki history taaza page
        // par phir paint ho.
        try {
            val view = web
            val url = view?.url
            if (!pageReady && view != null &&
                !isFinishing && !isDestroyed &&
                (url == null ||
                    !url.startsWith("file:///android_asset/"))
            ) {
                pageGeneration.incrementAndGet()
                historyDelivered = false
                historySettled = false
                view.loadUrl(
                    "file:///android_asset/jenna/index.html"
                )
            }
        } catch (ignored: Throwable) {
        }
        if (AppLock.isLocked(this)) {
            // Tala pehle: wake/draft/mic/anumati kuch nahi
            // chalega jab tak PIN na khule. Pehle yeh sab
            // relock se pehle chal jata tha.
            try { approvalUi.detach() } catch (ignored: Throwable) {}
            dismissMuseDialogs()
            dismissDriveDialog()
            try { VoiceEngine.stop() } catch (ignored: Throwable) {}
            // Chalti call tala ke peeche nahi chalegi:
            // mic/awaaz band, haalat page ko nahi
            // jayegi (pushCallState tala par rukta hai).
            pendingCallStart = false
            pendingCallAccept = false
            // Ghanti bajti aane wali call tala par band
            // nahi hogi (§501): PIN khulte hi uthayi ja
            // sakegi, wajah tala ke peeche nahi jati.
            // Chalti (uthi hui) call band hi hogi.
            if (CallEngine.state != CallState.RINGING) {
                pendingIncomingCall = false
                pendingIncomingAccept = false
                try { CallEngine.end(null) }
                catch (ignored: Throwable) {}
            }
            // Atka wake/mic kaam chhod do — PIN khulne par
            // purana kaam apne aap nahi chalega.
            synchronized(this) {
                if (pendingWakeCommand != null ||
                    pendingListen
                ) {
                    wakeDroppedWhileLocked = true
                }
                pendingWakeCommand = null
                pendingListen = false
                wakeInFlightPage = -1L
                noteInFlightPage = -1L
                // Draft ka inFlight bhi peeche karo —
                // ack kabhi na aaye toh PIN khulne par
                // deliverDraft isi page par atka rehta
                // aur draft kabhi composer me nahi aata.
                draftInFlightPage = -1L
                // Scrub composer draft + aadha bulbula
                // DOM se mita deta hai; snapshot native
                // me rehte hain, PIN khulne par dono
                // isi page par phir paint honge.
                composerDraftRestoredPage = -1L
                composerDraftInFlightPage = -1L
                streamRestoredPage = -1L
                streamRestoreInFlightPage = -1L
            }
            // __jennaRelock chat DOM scrub karta hai;
            // history/crash note PIN khulne par phir
            // paint honge, isliye nishan peeche karo.
            historyDelivered = false
            historySettled = false
            crashNoteDelivered = false
            try {
                web?.evaluateJavascript(
                    "window.__jennaRelock && window.__jennaRelock()",
                    null
                )
            } catch (ignored: Throwable) {
            }
            return
        }
        try { approvalUi.attach() } catch (ignored: Throwable) {}
        // Atki hui pending cheezein (wake/draft/crash wajah)
        // screen wapas aane par phir koshish — ack na mila ho
        // toh woh chup-chaap pending hi reh jati thi.
        // History abhi paint na hui ho toh pehle wahi;
        // uska finally baaki sahi kram me bhejega.
        askNotificationPermissionOnce()
        deliverPendingAttachPaint()
        deliverHeldSend()
        deliverPendingActivityResults()
        if (pageReady && !historyDelivered) {
            historyDelivered = true
            deliverHistoryThenPending()
        } else {
            deliverPendingTurnFinal()
            deliverWakeCommand()
            deliverComposerDraftThenDraft()
            deliverCrashNote()
            deliverWakeDroppedNote()
            deliverStreamRestore()
            deliverRendererGoneNote()
        }
        maybeStartListening()
        maybeOfferReelDownload()
        // Peeche aaye naye bulbule + ghanti taaza.
        syncChatFromDb()
        try {
            window.decorView.removeCallbacks(chatSyncPoll)
            window.decorView.postDelayed(chatSyncPoll, 15_000L)
        } catch (ignored: Throwable) {
        }
        // System settings se notification on/off karke wapas
        // aaye toh switch asal haalat dikhaye (page reload
        // nahi hota, isliye yahi taaza karna padta hai).
        try {
            web?.evaluateJavascript(
                "window.__jennaSyncNotif && " +
                    "window.__jennaSyncNotif()",
                null
            )
        } catch (ignored: Throwable) {
        }
        try {
            web?.evaluateJavascript(
                "window.__jennaSyncNews && " +
                    "window.__jennaSyncNews()",
                null
            )
        } catch (ignored: Throwable) {
        }
        // Shizuku app se Start karke wapas aaye toh haalat
        // taaza — pehle purani "Not running" atki rehti thi.
        try {
            web?.evaluateJavascript(
                "window.__jennaSyncShizuku && " +
                    "window.__jennaSyncShizuku()",
                null
            )
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        resumed = false
        // Drive dabba peeche jaate hi band: wapas
        // aane par tala laga ho toh woh bina PIN
        // Backup/Restore ka raasta na bane.
        dismissDriveDialog()
        try {
            window.decorView.removeCallbacks(chatSyncPoll)
        } catch (ignored: Throwable) {
        }
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        try { web?.onPause() } catch (ignored: Throwable) {}
        super.onPause()
    }

    override fun onDestroy() {
        resumed = false
        // Poll runnable mari screen ko 15 second tak
        // pakde na rahe.
        try {
            window.decorView.removeCallbacks(chatSyncPoll)
        } catch (ignored: Throwable) {
        }
        if (micInFlight) {
            micInFlight = false
            WakeWordEngine.resumeMic(this, 300L)
        }
        // App band toh awaaz bhi band — peeche bolti nahi rahegi.
        try { VoiceEngine.stop() } catch (ignored: Throwable) {}
        pendingCallStart = false
        try { CallEngine.end(null) } catch (ignored: Throwable) {}
        dismissMuseDialogs()
        dismissDriveDialog()
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        turnGeneration.incrementAndGet()
        turnJob?.cancel()
        scope.cancel()
        try { web?.stopLoading() } catch (ignored: Throwable) {}
        try { web?.removeJavascriptInterface("JennaBridge") } catch (ignored: Throwable) {}
        try { web?.destroy() } catch (ignored: Throwable) {}
        web = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Peeche dabane par pehle khula menu, phir khula page
        // band hoga; kuch khula na ho toh app peeche jayegi
        // (band nahi — dimag/service chalta rahega). Pehle
        // sirf Escape jata tha, jo menu ke alawa kuch band
        // nahi karta tha aur app se bahar bhi nahi nikalta
        // tha — user phansa rehta tha. App-lock khula ho toh
        // peeche dabana use kabhi nahi kholega.
        val view = web
        if (view == null) {
            try { moveTaskToBack(true) } catch (ignored: Throwable) {}
            return
        }
        try {
            view.evaluateJavascript(BACK_JS) { result ->
                if (result != "\"1\"") {
                    try { moveTaskToBack(true) }
                    catch (ignored: Throwable) {}
                }
            }
        } catch (ignored: Throwable) {
            try { moveTaskToBack(true) } catch (ignored2: Throwable) {}
        }
    }

    private fun askNotificationPermissionOnce() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 33) return
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val prefs = getSharedPreferences("ui_flags", MODE_PRIVATE)
            if (prefs.getBoolean("notif_asked", false)) return
            window.decorView.postDelayed({
                try {
                    // "Poochh liya" nishan asal maang ke
                    // saath hi lagega. Pehle nishan pehle
                    // lag jata tha: 1.2 second me app
                    // peeche chala jaye/process mare toh
                    // dabba kabhi dikhta hi nahi tha, par
                    // nishan ki wajah se phir kabhi
                    // poochha bhi nahi jata tha. Peeche/
                    // tala laga ho toh abhi nahi — wapas
                    // aane par onResume phir koshish karega.
                    if (!isFinishing && !isDestroyed && resumed &&
                        !AppLock.isLocked(this@JennaActivity) &&
                        !prefs.getBoolean("notif_asked", false) &&
                        checkSelfPermission(
                            android.Manifest.permission
                                .POST_NOTIFICATIONS
                        ) != android.content.pm.PackageManager
                            .PERMISSION_GRANTED
                    ) {
                        prefs.edit()
                            .putBoolean("notif_asked", true)
                            .apply()
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            41
                        )
                    }
                } catch (ignored: Throwable) {
                }
            }, 1200)
        } catch (ignored: Throwable) {
        }
    }

    private fun jsCall(fn: String, text: String, generation: Long) {
        if (generation != turnGeneration.get()) return
        // Hadd-bada jawab ek hi evaluateJavascript me jaye toh
        // woh chup-chaap fail ho sakta hai aur "Soch rahi hu"
        // hamesha atka rahega. Seema par kaat kar saaf keh do.
        val safe = if (text.length > MAX_PAINT_CHARS) {
            text.take(MAX_PAINT_CHARS) +
                "\n\n(Jawab bahut lamba tha, yaha kata hua dikh raha hai.)"
        } else {
            text
        }
        val quoted = JSONObject.quote(safe)
        runOnUiThread {
            // Kataar me intezaar karte-karte naya message aa gaya
            // ho toh purana paint bilkul nahi hoga.
            if (generation != turnGeneration.get()) return@runOnUiThread
            try {
                web?.evaluateJavascript("window.$fn && window.$fn($quoted)", null)
            } catch (ignored: Throwable) {
            }
        }
    }

    inner class Bridge {

        /**
         * Tala laga ho toh badlav/niji-data wale bridge
         * raaste band. Pehle sirf send/clearChat/mic par
         * jaanch thi — key badalna, power/memory/goal
         * badalna aur niji suchi padhna tala ke peeche bhi
         * khula tha (page parda tap rokta tha, bridge nahi).
         * Theme/awaaz jaisi dikhawa-setting khuli rehti hai
         * taaki tala wala page sahi dikhe.
         */
        /**
         * Peeche chale kaam ka natija page ko token se
         * wapas: bridge bulava page ko tab tak roke rakhta
         * hai jab tak woh laut na aaye, isliye lamba kaam
         * (chat saaf karna, badi awaaz file padhna) seedha
         * bridge me karne se poori screen jam jati thi.
         * Ab kaam peeche thread par, natija
         * __jennaAsyncResolve(token, payload) se. Token
         * page ka banaya hua hai — aakar jaanch kar hi
         * script me jata hai, payload hamesha quote hokar.
         */
        private fun deliverAsync(
            token: String,
            payload: String,
            stopIfLocked: Boolean = false
        ) {
            if (!ASYNC_TOKEN.matches(token)) return
            // Bada payload (12 MB awaaz = ~16 MB base64) ek
            // hi evaluateJavascript me jane se UI jhatka
            // khata tha aur chup-chaap fail bhi ho sakta
            // tha. Ab 256k tukdo me jata hai, page jodta
            // hai. Beech me tala lag jaye toh (awaaz
            // wala raasta) bache tukde rukte hain aur
            // page ko chhodne ka ishara jata hai — aadha
            // data page ke paas nahi bachta.
            if (payload.length <= ASYNC_CHUNK_CHARS) {
                val script = "window.__jennaAsyncResolve && " +
                    "window.__jennaAsyncResolve(" +
                    JSONObject.quote(token) + "," +
                    JSONObject.quote(payload) + ")"
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    // Chhota payload bhi tala jaanch se
                    // guzre — tukdo wala raasta pehle se
                    // jaanchta tha, yeh nahi. Page wala
                    // scrub entry gira deta hai, yeh dusri
                    // parat hai.
                    if (stopIfLocked && locked()) {
                        return@runOnUiThread
                    }
                    try {
                        web?.evaluateJavascript(script, null)
                    } catch (ignored: Throwable) {
                    }
                }
                return
            }
            val total =
                (payload.length + ASYNC_CHUNK_CHARS - 1) /
                    ASYNC_CHUNK_CHARS
            for (index in 0 until total) {
                val from = index * ASYNC_CHUNK_CHARS
                val chunk = payload.substring(
                    from,
                    minOf(payload.length, from + ASYNC_CHUNK_CHARS)
                )
                val script = "window.__jennaAsyncChunk && " +
                    "window.__jennaAsyncChunk(" +
                    JSONObject.quote(token) + "," + index +
                    "," + total + "," +
                    JSONObject.quote(chunk) + ")"
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    if (stopIfLocked && locked()) {
                        // Sirf pehla ruka tukda ishara bheje;
                        // baaki kataar wale chup rahein.
                        if (index == 0 || !asyncAbortSent(token)) {
                            markAsyncAbortSent(token)
                            try {
                                web?.evaluateJavascript(
                                    "window.__jennaAsyncChunk && " +
                                        "window.__jennaAsyncChunk(" +
                                        JSONObject.quote(token) +
                                        ",-1,0,\"\")",
                                    null
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                        return@runOnUiThread
                    }
                    try {
                        web?.evaluateJavascript(script, null)
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }

        // Tala par ruke tukdo ka ishara ek hi baar jaye.
        private val asyncAborted =
            java.util.Collections.synchronizedSet(
                mutableSetOf<String>()
            )

        private fun asyncAbortSent(token: String): Boolean =
            asyncAborted.contains(token)

        private fun markAsyncAbortSent(token: String) {
            asyncAborted.add(token)
            if (asyncAborted.size > 64) asyncAborted.clear()
        }

        private fun locked(): Boolean = try {
            AppLock.isLocked(this@JennaActivity)
        } catch (ignored: Throwable) {
            // Haalat hi na mile toh band maano — khula
            // maan lene se niji bridge raaste khul jate.
            true
        }
        /**
         * Meme sticker pack WhatsApp me jodo — WhatsApp
         * apni screen kholega, Add user khud dabayega.
         * Natija: "ok" ya "no_whatsapp".
         */
        @JavascriptInterface
        fun addWhatsAppStickers(): String {
            if (locked()) return "locked"
            for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
                try {
                    packageManager.getPackageInfo(pkg, 0)
                } catch (ignored: Throwable) {
                    continue
                }
                val started = try {
                    val intent = Intent(
                        "com.whatsapp.intent.action.ENABLE_STICKER_PACK"
                    ).apply {
                        putExtra(
                            "sticker_pack_id",
                            StickerContentProvider.PACK_ID
                        )
                        putExtra(
                            "sticker_pack_authority",
                            StickerContentProvider.AUTHORITY
                        )
                        putExtra(
                            "sticker_pack_name",
                            StickerContentProvider.PACK_NAME
                        )
                        setPackage(pkg)
                    }
                    // "ok" tabhi jab WhatsApp asal me khula
                    // ho: pehle khulna fail ho jaye tab bhi
                    // "khul raha hai" bol diya jata tha aur
                    // dusra package aazmaya hi nahi jata tha.
                    val latch =
                        java.util.concurrent.CountDownLatch(1)
                    val ok = java.util.concurrent.atomic
                        .AtomicBoolean(false)
                    runOnUiThread {
                        try {
                            startActivity(intent)
                            ok.set(true)
                        } catch (ignored: Throwable) {
                        } finally {
                            latch.countDown()
                        }
                    }
                    latch.await(
                        3, java.util.concurrent.TimeUnit.SECONDS
                    )
                    ok.get()
                } catch (ignored: Throwable) {
                    false
                }
                if (started) return "ok"
            }
            return "no_whatsapp"
        }

        /** Shizuku app phone me hai ya nahi — asal haalat. */
        @JavascriptInterface
        fun shizukuInstalled(): Boolean =
            // Tala laga ho toh Shizuku ki koi haalat
            // page ko nahi milegi, baaki niji bridge
            // raasto ki tarah.
            if (locked()) false else try {
                ShizukuControl.installed(this@JennaActivity)
            } catch (ignored: Throwable) {
                false
            }

        /**
         * Asal haalat ka chhota naam: not_installed,
         * not_running, no_permission ya ready. HTML isi se
         * status line rangta hai — jhoothi "Connected" nahi.
         */
        @JavascriptInterface
        fun shizukuState(): String =
            // Tala par asal haalat nahi; PIN khulne par
            // onAppUnlocked __jennaSyncShizuku se taaza
            // haalat paint karta hai.
            if (locked()) "not_running" else try {
                ShizukuControl.stateName(this@JennaActivity)
            } catch (ignored: Throwable) {
                "not_running"
            }

        /** Shizuku binder se phone haalat (sirf padhna). */
        @JavascriptInterface
        fun shizukuInfo(): String =
            if (locked()) "" else try {
                ShizukuControl.info(this@JennaActivity)
            } catch (ignored: Throwable) {
                ""
            }

        /**
         * Anumati maango — Shizuku ka apna dabba khulega,
         * haan/na user ke haath me. Natija HTML ko
         * __jennaShizukuState se wapas jata hai.
         */
        @JavascriptInterface
        fun requestShizukuPermission(): Boolean {
            // Tala ke peeche anumati dabba kabhi nahi
            // khulega.
            if (locked()) return false
            val started = ShizukuControl.requestPermission {
                runOnUiThread {
                    try {
                        // Dabbe ke beech tala lag gaya ho
                        // toh asal haalat DOM me nahi
                        // jayegi; khulne par sync hoga.
                        if (locked()) return@runOnUiThread
                        web?.evaluateJavascript(
                            "window.__jennaShizukuState && " +
                                "window.__jennaShizukuState(" +
                                JSONObject.quote(
                                    ShizukuControl.stateName(
                                        this@JennaActivity
                                    )
                                ) + ")",
                            null
                        )
                    } catch (ignored: Throwable) {
                    }
                }
            }
            return started
        }

        /** Shizuku app kholo (chalu karne ke liye). */
        @JavascriptInterface
        fun openShizuku(): Boolean {
            if (locked()) return false
            return try {
            val intent = packageManager.getLaunchIntentForPackage(
                ShizukuControl.PACKAGE
            ) ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * HTML se aam chat message — asal dimag ko.
         * Natija page ko wapas: -3 (lamba) / -4 (held
         * kataar bhari) par page composer ka text wapas
         * rakhta hai, likha khoye nahi.
         */
        @JavascriptInterface
        fun send(text: String?): Long {
            if (AppLock.isLocked(this@JennaActivity)) return -1L
            // Bridge binder thread par chalta hai: do message
            // ek saath aayein toh pehchan/cancel/launch ek hi
            // taale me — warna purana turn naye ko kaat sakta
            // tha ya do turn ek saath khade ho sakte the.
            return synchronized(this@JennaActivity) {
                sendLockedInternal(text, null)
            }
        }

        /**
         * Composer draft ka snapshot: page har badlav
         * (likhna, cursor, focus) yaha batata hai taaki
         * renderer mare toh likha text wapas aaye.
         * Khaali text = draft mita, snapshot saaf.
         * Tala laga ho toh kuch nahi rakha jayega —
         * scrub ke baad ka khaali dabba asal draft ko
         * nahi mitayega, woh PIN khulne par aayega.
         */
        @JavascriptInterface
        fun composerDraft(
            text: String?,
            selStart: Int,
            selEnd: Int,
            focused: Boolean
        ) {
            try {
                if (locked()) return
                val clean = text?.take(MAX_MESSAGE_CHARS)
                synchronized(this@JennaActivity) {
                    if (clean.isNullOrEmpty()) {
                        composerDraftText = null
                        composerDraftSelStart = 0
                        composerDraftSelEnd = 0
                        composerDraftFocused = false
                    } else {
                        composerDraftText = clean
                        composerDraftSelStart =
                            selStart.coerceIn(0, clean.length)
                        composerDraftSelEnd =
                            selEnd.coerceIn(0, clean.length)
                        composerDraftFocused = focused
                    }
                }
            } catch (ignored: Throwable) {
            }
        }

        /**
         * "Screen dekho" wala sawaal: vision chalu ho toh
         * taaza frame photo ki tarah saath jayega; band ho
         * toh pehle Android ka consent dabba khulega.
         */
        @JavascriptInterface
        fun sendScreen(text: String?) {
            if (locked()) return
            runOnUiThread {
                try {
                    // UI kataar tak screen peeche/tala
                    // ho gayi ho toh consent nahi khulega.
                    if (museActionAllowed()) {
                        requestScreenVision(text)
                    }
                } catch (ignored: Throwable) {}
            }
        }

        /**
         * Settings wala Clear chat: sirf screen saaf karna
         * jhooth tha — history database se wapas paint ho
         * jati thi. Ab chalta turn rukta hai aur chalu
         * baatcheet ke message asal me mitte hain; page
         * tabhi screen saaf karta hai jab yeh true bole.
         * Page se seedha bulane par yeh kaam (turn join +
         * DB delete, 5 second tak) poori screen jam kar
         * deta tha — ab page clearChatAsync bulata hai,
         * kaam peeche thread par chalta hai aur natija
         * token callback se wapas aata hai. Held-send aur
         * delete ki saari suraksha waisi hi hai.
         */
        @JavascriptInterface
        fun clearChatAsync(token: String?): Boolean {
            val safeToken = token ?: return false
            if (!ASYNC_TOKEN.matches(safeToken) || locked()) {
                return false
            }
            return try {
                Thread {
                    val ok = try {
                        // Delete shuru hokar seema se aage
                        // gaya toh ok null aayega aur asal
                        // natija der se isi token par
                        // onLateResult se jayega — screen
                        // aur DB alag nahi padenge.
                        clearChatWork { lateOk ->
                            deliverAsync(
                                safeToken,
                                if (lateOk) "1" else "0"
                            )
                        }
                    } catch (ignored: Throwable) {
                        false
                    }
                    if (ok != null) {
                        deliverAsync(
                            safeToken, if (ok) "1" else "0"
                        )
                    }
                }.also {
                    it.isDaemon = true
                    it.start()
                }
                true
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Natija: true/false = tay ho gaya; null =
         * delete shuru ho chuka hai par 5-second seema
         * me pura nahi hua — asal natija pura hone par
         * [onLateResult] se jayega. Join par hi seema
         * lage (delete shuru hi nahi) toh imaandar
         * false waisa hi, der wala natija nahi aayega.
         */
        private fun clearChatWork(
            onLateResult: (Boolean) -> Unit
        ): Boolean? {
            // Mitaane se pehle ka snapshot: clear aakhir
            // me fail/chhoda jaye toh pending jawab,
            // aadha bulbula aur composer draft wapas
            // rakhe jayenge — chat miti hi nahi, toh
            // unka mitna bhi jhooth hota.
            var snapRendererDiedGeneration = -1L
            var snapPendingFinalGeneration = -1L
            var snapPendingFinalText: String? = null
            var snapPendingFinalDecided = -1L
            var snapRendererGoneNote = false
            var snapStreamGeneration = -1L
            var snapStreamText = ""
            var snapDraftText: String? = null
            var snapDraftSelStart = 0
            var snapDraftSelEnd = 0
            var snapDraftFocused = false
            // Clear se pehle ki turn-pehchan + clear wali
            // pehchan: clear fail ho toh pehchan wapas
            // rakhni hai, warna chalte/roken gaye turn ka
            // stream/__jennaDone pehchan-jaal me dab jata
            // aur typing kataar hamesha atki rehti thi.
            var snapTurnGeneration = -1L
            var clearTurnGeneration = -1L
            fun restoreWipedState(): Boolean {
                synchronized(this@JennaActivity) {
                    // Beech me naya send/clear/destroy
                    // pehchan badal chuka ho toh purana
                    // snapshot nayi haalat par nahi
                    // likhna.
                    if (turnGeneration.get() !=
                        clearTurnGeneration
                    ) {
                        return false
                    }
                    turnGeneration.set(snapTurnGeneration)
                    rendererDiedTurnGeneration =
                        snapRendererDiedGeneration
                    pendingTurnFinalGeneration =
                        snapPendingFinalGeneration
                    pendingTurnFinalText =
                        snapPendingFinalText
                    pendingTurnFinalDecidedGeneration =
                        snapPendingFinalDecided
                    rendererGoneNote = snapRendererGoneNote
                    streamSnapshotGeneration =
                        snapStreamGeneration
                    streamSnapshotText.setLength(0)
                    streamSnapshotText.append(snapStreamText)
                    composerDraftText = snapDraftText
                    composerDraftSelStart = snapDraftSelStart
                    composerDraftSelEnd = snapDraftSelEnd
                    composerDraftFocused = snapDraftFocused
                }
                return true
            }
            // Clear fail: chat miti nahi, toh atki typing
            // kataar saaf karke aakhri haalat paint karo.
            // Turn ab bhi chal raha ho (join seema par
            // chhoda) toh pehchan wapas milne se uska
            // stream/done khud paint hoga. Turn khatm ho
            // chuka ho toh pending aakhri jawab, warna
            // wahi "(roka gaya)" jo aam cancel par
            // paint hota hai — aadha jawab DB me hai,
            // history par wahi dikhega.
            fun redriveAfterFailedClear(
                restored: Boolean, job: Job?
            ) {
                if (!restored) return
                try {
                    if (job?.isActive == true) {
                        deliverStreamRestore()
                        deliverPendingTurnFinal()
                    } else if (job != null) {
                        val finalText =
                            if (snapPendingFinalGeneration ==
                                snapTurnGeneration
                            ) {
                                snapPendingFinalText
                            } else {
                                null
                            }
                        jsCall(
                            "__jennaDone",
                            finalText ?: "(roka gaya)",
                            snapTurnGeneration
                        )
                        syncChatFromDb()
                    } else {
                        deliverPendingTurnFinal()
                        syncChatFromDb()
                    }
                } catch (ignored: Throwable) {
                }
            }
            // Taala sirf pehchan/job pakadne tak: join taale
            // ke andar hota toh turn ka finally wahi taala
            // maangta aur join kabhi pura nahi hota. Beech
            // me aaya send clearChatInFlight dekh kar held
            // rahega, clear ke baad jayega.
            val job: Job? = synchronized(this@JennaActivity) {
                if (AppLock.isLocked(this@JennaActivity) ||
                    clearChatInFlight
                ) {
                    return false
                }
                clearChatInFlight = true
                clearGeneration.incrementAndGet()
                snapTurnGeneration = turnGeneration.get()
                clearTurnGeneration =
                    turnGeneration.incrementAndGet()
                snapRendererDiedGeneration =
                    rendererDiedTurnGeneration
                snapPendingFinalGeneration =
                    pendingTurnFinalGeneration
                snapPendingFinalText = pendingTurnFinalText
                snapPendingFinalDecided =
                    pendingTurnFinalDecidedGeneration
                snapRendererGoneNote = rendererGoneNote
                snapStreamGeneration =
                    streamSnapshotGeneration
                snapStreamText = streamSnapshotText.toString()
                snapDraftText = composerDraftText
                snapDraftSelStart = composerDraftSelStart
                snapDraftSelEnd = composerDraftSelEnd
                snapDraftFocused = composerDraftFocused
                // Mita chat ka atka jawab/note clear ke
                // baad wapas paint nahi hoga.
                rendererDiedTurnGeneration = -1L
                pendingTurnFinalGeneration = -1L
                pendingTurnFinalText = null
                pendingTurnFinalDecidedGeneration = -1L
                rendererGoneNote = false
                // Aadha bulbula + composer draft bhi
                // saaf — mita chat/draft reload par
                // wapas nahi aayega.
                streamSnapshotGeneration = -1L
                streamSnapshotText.setLength(0)
                composerDraftText = null
                composerDraftSelStart = 0
                composerDraftSelEnd = 0
                composerDraftFocused = false
                turnJob
            }
            var cleared: Boolean? = false
            // Kaam alag scope me: 5-second seema sirf
            // jawab ka intezaar rokti hai, peeche chalta
            // blocking delete nahi. Pehle seema par flag
            // saaf hokar held send chala jata tha aur
            // delete uske baad pura hokar naye message
            // ki kataar bhi mita sakta tha.
            val deleteStarted =
                java.util.concurrent.atomic.AtomicBoolean(false)
            val abandoned =
                java.util.concurrent.atomic.AtomicBoolean(false)
            val workOk =
                java.util.concurrent.atomic.AtomicBoolean(false)
            var work: kotlinx.coroutines.Deferred<Boolean>? =
                null
            try {
                try { VoiceEngine.stop() } catch (ignored: Throwable) {}
                val app = AssistantApp.from(this@JennaActivity)
                // Turn rukne tak ruko — cancel par agent
                // aadha jawab NonCancellable me save karta
                // hai; delete pehle ho jaye toh wahi kata
                // jawab mite chat me wapas jud jata tha.
                // Join+delete ek hi 5-second seema me: join
                // pura na ho toh delete hoga hi nahi aur
                // imaandar false jayega.
                val started = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO
                ).async {
                    job?.cancelAndJoin()
                    val go = synchronized(this@JennaActivity) {
                        if (abandoned.get()) {
                            false
                        } else {
                            deleteStarted.set(true)
                            true
                        }
                    }
                    if (!go) {
                        false
                    } else {
                        val ok = app.sessions.clearCurrentChat()
                        workOk.set(ok)
                        ok
                    }
                }
                work = started
                // Seema par null: tay nahi hua. Delete
                // shuru ho chuka ho toh finally use late
                // natije me badlega; shuru hi na hua ho
                // toh wahi imaandar false banega.
                cleared = runBlocking {
                    withTimeoutOrNull(5_000) { started.await() }
                }
            } catch (ignored: Throwable) {
                cleared = false
            } finally {
                val pending = work
                var deliverNow = false
                var restoredNow = false
                synchronized(this@JennaActivity) {
                    if (pending == null || pending.isCompleted ||
                        !deleteStarted.get()
                    ) {
                        // Delete shuru hi nahi hua (join par
                        // seema) toh use chhod do — baad me
                        // pura hokar naya message nahi
                        // mitayega.
                        abandoned.set(true)
                        clearChatInFlight = false
                        if (cleared == null) {
                            // Seema ke turant baad delete
                            // pura ho gaya ho toh asal
                            // natija workOk me hai; delete
                            // shuru hi na hua ho toh false.
                            cleared = if (
                                pending != null &&
                                pending.isCompleted &&
                                deleteStarted.get()
                            ) {
                                workOk.get()
                            } else {
                                false
                            }
                        }
                        // Join pura hua ho tabhi purana job
                        // chhodo: seema par atka job agli
                        // clear koshish me phir join hoga,
                        // warna uska aadha jawab delete ke
                        // baad jud sakta tha.
                        if (cleared == true && turnJob === job) {
                            turnJob = null
                        }
                        if (cleared != true) {
                            // Chat miti nahi — mitaya hua
                            // pending/draft snapshot wapas.
                            restoredNow = restoreWipedState()
                        }
                        deliverNow = true
                    }
                }
                if (deliverNow) {
                    redriveAfterFailedClear(restoredNow, job)
                    // Clear ke beech held hua send ab
                    // jayega; tala laga ho toh
                    // deliverHeldSend use waisa hi held
                    // rakhega.
                    try { deliverHeldSend() }
                    catch (ignored: Throwable) {}
                } else if (pending != null) {
                    // Delete shuru ho chuka, seema nikal
                    // gayi: abhi koi natija nahi (null),
                    // asal natija pura hone par isi
                    // token par der se jayega. Flag aur
                    // held send bhi tabhi chhutenge.
                    cleared = null
                    pending.invokeOnCompletion { cause ->
                        val ok = cause == null && workOk.get()
                        var restoredLate = false
                        synchronized(this@JennaActivity) {
                            clearChatInFlight = false
                            if (ok && turnJob === job) {
                                turnJob = null
                            }
                            if (!ok) {
                                restoredLate =
                                    restoreWipedState()
                            }
                        }
                        if (!ok) {
                            redriveAfterFailedClear(
                                restoredLate, job
                            )
                        }
                        try { deliverHeldSend() }
                        catch (ignored: Throwable) {}
                        try { onLateResult(ok) }
                        catch (ignored: Throwable) {}
                    }
                }
            }
            return cleared
        }

        @JavascriptInterface
        fun screenWatchRunning(): Boolean =
            if (locked()) false else ScreenVision.running

        // Band karna jaan-bujh kar tala ke peeche bhi khula
        // hai: screen dekhna rokna suraksha wala kaam hai,
        // tala use kabhi nahi rokega.
        @JavascriptInterface
        fun stopScreenWatch() {
            try { ScreenVision.stop() } catch (ignored: Throwable) {}
        }

        /**
         * Chat/voice page ka mic button: phone ka asal mic
         * khulega, suna hua __jennaWake se aam chat raaste
         * dimag ko jayega. Pehle button namuna shabd chalata
         * tha aur nakli jawab aata tha.
         */
        @JavascriptInterface
        fun startListening(): Boolean {
            if (AppLock.isLocked(this@JennaActivity)) {
                return false
            }
            if (micInFlight) return true
            return try {
                pendingListen = true
                pendingListenAtMs =
                    android.os.SystemClock.elapsedRealtime()
                runOnUiThread {
                    try { maybeStartListening() }
                    catch (ignored: Throwable) {}
                }
                true
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Call page (§500): call button asal CallEngine
         * chalata hai — mic loop, dimag jawab awaaz me.
         * Haalat __kiwiCallState se page ko jati hai.
         * Tala laga ho toh call shuru hi nahi hogi.
         * Mic anumati na ho toh dabba khulega aur
         * anumati milte hi call lagegi; na mile toh
         * imaandar line page par jayegi.
         */
        @JavascriptInterface
        fun startCall(): Boolean {
            if (locked()) return false
            if (CallEngine.active) {
                // Page taaza khula ho toh asal haalat
                // phir bhej do, Connecting par atka na rahe.
                pushCallState(
                    callStateName(CallEngine.state),
                    CallEngine.muted, null
                )
                return true
            }
            if (micInFlight) {
                pushCallState(
                    "ended", false,
                    "Ek pal ruko na, mic khula hai."
                )
                return false
            }
            return try {
                // Ghadi call dabane se hi: anumati dabbe
                // ka samay bhi asal call samay hai, page
                // ka timer peeche nahi kudenga.
                if (callStartedAtMs == 0L) {
                    callStartedAtMs =
                        android.os.SystemClock.elapsedRealtime()
                }
                if (checkSelfPermission(
                        android.Manifest.permission.RECORD_AUDIO
                    ) != android.content.pm.PackageManager
                        .PERMISSION_GRANTED
                ) {
                    pendingCallStart = true
                    runOnUiThread {
                        try {
                            if (!locked() && pendingCallStart) {
                                requestPermissions(
                                    arrayOf(
                                        android.Manifest.permission
                                            .RECORD_AUDIO
                                    ),
                                    REQUEST_CALL_MIC
                                )
                            }
                        } catch (ignored: Throwable) {
                            pendingCallStart = false
                            pushCallState(
                                "ended", false,
                                "Mic ki anumati do na, " +
                                    "phir baat karte hain."
                            )
                            callStartedAtMs = 0L
                        }
                    }
                    return false
                }
                startCallNow()
            } catch (ignored: Throwable) {
                pushCallState(
                    "ended", false,
                    "Call nahi lagi, ek baar phir try karo na."
                )
                callStartedAtMs = 0L
                false
            }
        }

        /**
         * Call kaato — tala ke peeche bhi khula hai,
         * mic/awaaz rokna suraksha wala kaam hai
         * (stopScreenWatch jaisa). Haalat page ko
         * tala par nahi jayegi.
         */
        @JavascriptInterface
        fun endCall() {
            pendingCallStart = false
            pendingCallAccept = false
            pendingIncomingCall = false
            pendingIncomingAccept = false
            try { CallRing.takeReason() } catch (ignored: Throwable) {}
            try { CallEngine.end(null) } catch (ignored: Throwable) {}
            try { CallRing.dismiss(this@JennaActivity) }
            catch (ignored: Throwable) {}
        }

        /**
         * Aane wali call uthao (§501). Mic anumati na
         * ho toh dabba khulega, milte hi uth jayegi;
         * tala par kuch nahi.
         */
        @JavascriptInterface
        fun acceptCall(): Boolean {
            if (locked()) return false
            if (CallEngine.state != CallState.RINGING) {
                return false
            }
            return try {
                if (checkSelfPermission(
                        android.Manifest.permission.RECORD_AUDIO
                    ) != android.content.pm.PackageManager
                        .PERMISSION_GRANTED
                ) {
                    pendingCallAccept = true
                    runOnUiThread {
                        try {
                            if (!locked() && pendingCallAccept) {
                                requestPermissions(
                                    arrayOf(
                                        android.Manifest.permission
                                            .RECORD_AUDIO
                                    ),
                                    REQUEST_CALL_MIC
                                )
                            }
                        } catch (ignored: Throwable) {
                            pendingCallAccept = false
                        }
                    }
                    return false
                }
                acceptCallNow()
            } catch (ignored: Throwable) {
                false
            }
        }

        /** Mute asal mic band karta hai; asal haalat lautti hai. */
        @JavascriptInterface
        fun setCallMuted(muted: Boolean): Boolean {
            if (locked()) return CallEngine.muted
            return try {
                CallEngine.setMuted(muted)
                CallEngine.muted
            } catch (ignored: Throwable) {
                CallEngine.muted
            }
        }

        /** Bolte/sochte waqt page tap: Kiwi chup, mic khula. */
        @JavascriptInterface
        fun bargeInCall(): Boolean {
            if (locked()) return false
            return try {
                if (CallEngine.state == CallState.SPEAKING ||
                    CallEngine.state == CallState.THINKING
                ) {
                    CallEngine.bargeIn()
                    true
                } else {
                    false
                }
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * App lock asal haalat: PIN set hai ya nahi.
         * Haalat native AppLock ke paas hai — page sirf
         * parda hai, tala asal me wahi lagta/khulta hai.
         */
        @JavascriptInterface
        fun appLockOn(): Boolean = try {
            AppLock.isEnabled(this@JennaActivity)
        } catch (ignored: Throwable) {
            false
        }

        /** Tala abhi laga hai ya nahi (page khulte hi). */
        @JavascriptInterface
        fun appLockLocked(): Boolean = try {
            AppLock.isLocked(this@JennaActivity)
        } catch (ignored: Throwable) {
            // Haalat hi na mile toh tala laga maano —
            // khula maan lena niji data khol deta.
            true
        }

        /** Naya PIN set karo (sirf jab lock band ho). */
        @JavascriptInterface
        fun setAppLockPin(pin: String?): Boolean = try {
            val ok = AppLock.setPin(this@JennaActivity, pin)
            if (ok) onAppUnlocked()
            ok
        } catch (ignored: Throwable) {
            false
        }

        /** PIN sahi hai ya nahi — sahi par tala khulta hai. */
        @JavascriptInterface
        fun verifyAppLockPin(pin: String?): Boolean = try {
            val ok = AppLock.verify(this@JennaActivity, pin)
            if (ok) onAppUnlocked()
            ok
        } catch (ignored: Throwable) {
            false
        }

        /** Sahi PIN par hi lock band hoga. */
        @JavascriptInterface
        fun disableAppLock(pin: String?): Boolean = try {
            val ok = AppLock.disable(this@JennaActivity, pin)
            if (ok) onAppUnlocked()
            ok
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Jenna khud pehle message kare ya nahi — Settings
         * wala dabana. Band karte hi pehle-message band,
         * chalu karte hi ghante wali jaanch pakki.
         */
        @JavascriptInterface
        fun proactiveEnabled(): Boolean = try {
            AssistantApp.from(this@JennaActivity)
                .settings.proactiveMessagesEnabled
        } catch (ignored: Throwable) {
            true
        }

        @JavascriptInterface
        fun setProactiveEnabled(enabled: Boolean) {
            if (locked()) return
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.proactiveMessagesEnabled = enabled
                // Dono taraf turant: chalu par ghante wali
                // jaanch lage, band par purana kaam usi pal
                // hate. Pehle band par schedule() bulta hi
                // nahi tha — cancel agle boot/service tak
                // atka rehta tha aur band haalat me bhi
                // ghante-ghante jaanch uthti rehti thi.
                // schedule() stored chunav padh kar khud
                // faisla karta hai; chunav yahan sirf user
                // ke dabane se badla hai.
                ProactiveMessages.schedule(this@JennaActivity)
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Powers wala "Voice" dabana: on ho toh Jenna ka
         * jawab awaaz me bhi sunta hai (asal voiceReply
         * setting). Pehle switch sirf rang badalta tha.
         */
        /** Settings About me asal version — namuna nahi. */
        @JavascriptInterface
        fun appVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0)
                .versionName.orEmpty()
        } catch (ignored: Throwable) {
            ""
        }

        @JavascriptInterface
        fun voiceReply(): Boolean = try {
            AssistantApp.from(this@JennaActivity)
                .settings.voiceReply
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun setVoiceReply(enabled: Boolean) {
            if (locked()) return
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.voiceReply = enabled
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Voice page ka andaaz/raftaar asal setting se.
         * Pehle tick/slider sirf screen par badalte the —
         * na save, na awaaz par asar.
         */
        @JavascriptInterface
        fun voiceStyle(): String = try {
            AssistantApp.from(this@JennaActivity)
                .settings.voiceStyle
        } catch (ignored: Throwable) {
            "warm"
        }

        /** Sach = likh gaya; page tick wahi dikhayega. */
        @JavascriptInterface
        fun setVoiceStyle(style: String?): Boolean =
            if (locked()) false else try {
            val settings =
                AssistantApp.from(this@JennaActivity).settings
            settings.voiceStyle = style.orEmpty()
            settings.voiceStyle ==
                style?.trim()?.lowercase()
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun avatarLook(): String = try {
            AssistantApp.from(this@JennaActivity)
                .settings.avatarLook
        } catch (ignored: Throwable) {
            "classic"
        }

        @JavascriptInterface
        fun setAvatarLook(look: String?): Boolean =
            if (locked()) false else try {
            AssistantApp.from(this@JennaActivity)
                .settings.setAvatarLook(look.orEmpty())
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun voiceSpeed(): Double = try {
            AssistantApp.from(this@JennaActivity)
                .settings.voiceSpeed.toDouble()
        } catch (ignored: Throwable) {
            1.0
        }

        @JavascriptInterface
        fun setVoiceSpeed(speed: Double): Boolean =
            if (locked()) false else try {
            val settings =
                AssistantApp.from(this@JennaActivity).settings
            settings.voiceSpeed = speed.toFloat()
            kotlin.math.abs(
                settings.voiceSpeed - speed.toFloat()
                    .coerceIn(0.5f, 1.5f)
            ) < 0.001f
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Powers ke switch asal gate se jude hain: peeche
         * SettingsStore ka wahi power hai jisse agent ke
         * tools rukte/chalte hain. Pehle Memory switch
         * "always on" bolta tha jabki purani screen se
         * band ki hui yaad asal me band thi — jhootha ON.
         * Sirf jaane-pehchane power naam hi chalenge.
         */
        @JavascriptInterface
        fun powerState(id: String?): Boolean = try {
            val clean = id?.trim().orEmpty()
            if (clean !in KNOWN_POWERS) {
                false
            } else {
                AssistantApp.from(this@JennaActivity)
                    .settings.isPowerEnabled(clean)
            }
        } catch (ignored: Throwable) {
            false
        }

        /** Sach = likh gaya; page switch waisa hi rangega. */
        @JavascriptInterface
        fun setPower(id: String?, enabled: Boolean): Boolean =
            if (locked()) false else try {
                val clean = id?.trim().orEmpty()
                if (clean !in KNOWN_POWERS) {
                    false
                } else {
                    val settings =
                        AssistantApp.from(this@JennaActivity).settings
                    settings.setPowerEnabled(clean, enabled) &&
                        settings.isPowerEnabled(clean) == enabled
                }
            } catch (ignored: Throwable) {
                false
            }

        /**
         * "+" menu se asal photo/file chuno. Phone ki apni
         * picker screen khulegi; chunte hi photo/file
         * composer wale sawaal ke saath dimag ko jayegi.
         * Pehle yaha sirf "abhi judaa nahi hai" line aati
         * thi aur saath me namuna photo ka nakli jawab bhi.
         * User khud chun raha hai, isliye photo-power gate
         * yaha nahi — woh agent ke apne photo tools ke
         * liye hai, user ke haath ke liye nahi.
         */
        @JavascriptInterface
        fun pickAttach(kind: String?, question: String?) {
            if (locked()) return
            // Dohra tap dusra picker nahi kholega.
            synchronized(this@JennaActivity) {
                if (attachInFlight) return
                attachInFlight = true
            }
            pendingAttachQuestion =
                question?.trim()?.take(8_000)
            // Picker khule hote hue process mar jaye toh
            // composer wala sawaal bhi bache — pehle sirf
            // camera raaste par prefs tha, photo/file par
            // sawaal kho kar nakli default sawaal jata tha.
            // §445: launch se pehle pakki likhai —
            // apply() process marne par disk tak na
            // pahunche toh sawaal kho jata tha, aur
            // khaali sawaal par purana sawaal prefs me
            // bacha reh kar nayi photo se jud sakta
            // tha. Commit fail = picker nahi khulega,
            // imaandar note jayega.
            val questionSaved = try {
                getSharedPreferences("attach", MODE_PRIVATE)
                    .edit()
                    .putString(
                        "attachQuestion",
                        pendingAttachQuestion ?: ""
                    )
                    .commit()
            } catch (ignored: Throwable) {
                false
            }
            if (!questionSaved) {
                attachInFlight = false
                pendingAttachQuestion = null
                paintAttach(
                    "__jennaNote",
                    "arre, sawaal pakka rakh nahi payi " +
                        "\uD83D\uDE48 ek baar phir try karo na"
                )
                return
            }
            runOnUiThread {
                try {
                    // UI kataar tak screen peeche chali
                    // gayi ho / tala lag gaya ho toh
                    // picker/camera nahi khulega, aur
                    // attach haalat saaf — warna agla
                    // tap hamesha atka rehta.
                    if (!museActionAllowed()) {
                        attachInFlight = false
                        pendingAttachQuestion = null
                        try {
                            getSharedPreferences(
                                "attach", MODE_PRIVATE
                            ).edit().remove("attachQuestion")
                                .commit()
                        } catch (ignored: Throwable) {
                        }
                        return@runOnUiThread
                    }
                    if (kind?.trim() == "camera") {
                        startCameraAttach()
                        return@runOnUiThread
                    }
                    val photo = kind?.trim() == "photo"
                    val intent = if (photo) {
                        Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "image/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                    } else {
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(
                        intent,
                        if (photo) {
                            REQUEST_ATTACH_PHOTO
                        } else {
                            REQUEST_ATTACH_FILE
                        }
                    )
                } catch (ignored: Throwable) {
                    attachInFlight = false
                    pendingAttachQuestion = null
                    try {
                        getSharedPreferences(
                            "attach", MODE_PRIVATE
                        ).edit().remove("attachQuestion")
                            .commit()
                    } catch (ignored2: Throwable) {
                    }
                    paintAttach(
                        "__jennaNote",
                        "arre, photo/file chunne wali screen " +
                            "khuli nahi \uD83D\uDE48 ek baar " +
                            "phir try karo na"
                    )
                }
            }
        }

        /**
         * Settings wala "Google Gemini" row: asal haalat
         * (provider ka naam + key hai ya nahi). Key ki
         * value page ko kabhi wapas nahi jati.
         */
        @JavascriptInterface
        fun geminiState(): String = if (locked()) {
            "{\"provider\":\"\",\"isGemini\":false," +
                "\"keySet\":false,\"model\":\"\"," +
                "\"chatGptLoggedIn\":false," +
                "\"chatGptEmail\":\"\",\"isChatGpt\":false}"
        } else try {
            val settings = AssistantApp.from(this@JennaActivity).settings
            val kind = settings.providerKind()
            JSONObject()
                .put("provider", kind.label)
                .put(
                    "isGemini",
                    kind == com.radhe.assistant.providers
                        .ProviderKind.GEMINI
                )
                .put("keySet", settings.apiKey.isNotBlank())
                .put(
                    "isGoogleLogin",
                    kind == com.radhe.assistant.providers
                        .ProviderKind.GOOGLE_LOGIN
                )
                .put(
                    "googleLoggedIn",
                    settings.isGoogleLoggedIn()
                )
                .put("googleEmail", settings.googleLoginEmail())
                .put(
                    "chatGptLoggedIn",
                    settings.isChatGptLoggedIn()
                )
                .put("chatGptEmail", settings.chatGptEmail())
                .put(
                    "isChatGpt",
                    kind == com.radhe.assistant.providers
                        .ProviderKind.CHATGPT_LOGIN
                )
                .put("model", settings.model)
                .toString()
        } catch (ignored: Throwable) {
            "{\"provider\":\"\",\"isGemini\":false," +
                "\"keySet\":false,\"model\":\"\"," +
                "\"chatGptLoggedIn\":false," +
                "\"chatGptEmail\":\"\",\"isChatGpt\":false}"
        }

        /**
         * User khud Settings me apni Gemini key paste karke
         * Save dabaye tabhi yeh chalta hai — wahi uska
         * provider chunav hai. Khaali key par kuch nahi
         * badalta (purani stored setting surakshit).
         * Key seedha Keystore tijori me jati hai; yahan
         * kahin likhi/log nahi hoti.
         */
        @JavascriptInterface
        fun saveGeminiKey(key: String?): Boolean {
            if (locked()) return false
            // Hadd-badi chipkai hui cheez key nahi:
            // saaf roop 512 akshar se bada ho toh
            // kuch save nahi hoga (purani setting
            // waisi ki waisi).
            if (key.orEmpty().length > 4096) return false
            return try {
                val clean = com.radhe.assistant.core
                    .SecretClean.clean(key.orEmpty())
                if (clean.isBlank() || clean.length > 512) {
                    return false
                }
                val settings =
                    AssistantApp.from(this@JennaActivity).settings
                val profile = com.radhe.assistant.providers
                    .ProviderProfiles.all.firstOrNull {
                        it.kind == com.radhe.assistant.providers
                            .ProviderKind.GEMINI
                    } ?: return false
                // Dusre provider ka gemini-naam wala model
                // (jaise "...:free" pichla hissa) Google par
                // nahi chalta — saaf naam hi rakho, warna
                // taiyaar model. User ka saaf chuna Gemini
                // model waisa hi rehta hai (null = haath
                // mat lagao).
                val currentModel = settings.model.trim()
                    .removePrefix("models/")
                val cleanModel = currentModel
                    .substringBefore(':').trim()
                val modelToSave = when {
                    !cleanModel.startsWith(
                        "gemini", ignoreCase = true
                    ) || cleanModel.any { it.isWhitespace() } ->
                        profile.exampleModel
                    cleanModel != settings.model -> cleanModel
                    else -> null
                }
                // Key/pata/model/prakar ek hi taale me ek
                // saath. Pehle key pehle tijori me jaati
                // thi aur pata baad me badalta tha — beech
                // me peeche chalta turn nayi Gemini key
                // purane host par bhej sakta tha, aur key
                // save fail ho toh bhi provider badal
                // sakta tha ("key daali, fark nahi pada").
                settings.saveProviderProfile(
                    url = profile.baseUrl,
                    modelName = modelToSave,
                    kindId = profile.kind.id,
                    key = clean
                )
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Settings se key mitana — sirf user ke Remove
         * dabane par. Provider/model waisi ki waisi;
         * khaali Save se key kabhi nahi mit ti thi, isliye
         * alag saaf raasta. Tala laga ho toh band.
         */
        @JavascriptInterface
        fun removeGeminiKey(): Boolean {
            if (locked()) return false
            return try {
                AssistantApp.from(this@JennaActivity)
                    .settings.clearApiKey()
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Google login shuru karo (Antigravity jaisa
         * raasta): browser me Google login, code phone
         * ke andar wapas, refresh token tijori me.
         * Natija page ko __jennaGoogleLogin se; token
         * page ko kabhi nahi jata. Tala laga ho toh band.
         */
        @JavascriptInterface
        fun startGoogleLogin(): Boolean {
            if (locked()) return false
            return try {
                val settings =
                    AssistantApp.from(this@JennaActivity).settings
                return com.radhe.assistant.providers.GoogleLogin
                    .startLogin(
                        this@JennaActivity, settings
                    ) { ok, message ->
                        // Login natija peeche wale thread se
                        // aa sakta hai — WebView sirf UI
                        // thread se chhuna hai, warna natija
                        // chup-chaap gir jata tha aur page
                        // "login ho raha hai" par atka rehta
                        // tha. Tala lag gaya ho toh natija
                        // DOM me nahi jayega; haalat stored
                        // hai, khulne par page wahi padhega.
                        runOnUiThread {
                            try {
                                if (locked()) {
                                    return@runOnUiThread
                                }
                                val quotedOk =
                                    if (ok) "true" else "false"
                                val quotedMsg =
                                    JSONObject.quote(message)
                                web?.evaluateJavascript(
                                    "window.__jennaGoogleLogin && " +
                                        "window.__jennaGoogleLogin(" +
                                        "$quotedOk,$quotedMsg)",
                                    null
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Google logout — sirf user ke dabane par.
         * Token mitao, cache saaf; provider/model/key
         * waisi ki waisi rehti hai.
         */
        @JavascriptInterface
        fun googleLogout(): Boolean {
            if (locked()) return false
            return try {
                // Chal raha login pehle roko, warna woh
                // logout ke baad khud save hokar login
                // wapas laga dega.
                com.radhe.assistant.providers.GoogleLogin
                    .cancelLogin()
                val settings =
                    AssistantApp.from(this@JennaActivity)
                        .settings
                // Server revoke ke liye token mitane se
                // pehle pakdo; local mitna safal ho
                // tabhi peeche se revoke (ChatGPT wala
                // hi niyam).
                val revokeToken = settings.googleRefreshToken()
                // Peedhi tijori mitne se PEHLE badhao
                // (SettingsActivity wala hi jaal).
                com.radhe.assistant.providers.GoogleLogin
                    .clearCaches()
                val ok = settings.clearGoogleLogin()
                if (ok) {
                    com.radhe.assistant.providers.GoogleLogin
                        .revokeAsync(revokeToken, settings)
                }
                ok
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Google Drive sync ki chhoti haalat (Off /
         * Setup / Connected) — Settings dabbe ke
         * saamne wahi dikhta hai jo v174 me tha.
         * Token page ko kabhi nahi jata.
         */
        @JavascriptInterface
        fun driveSyncStatus(): String {
            if (locked()) return "Locked"
            return try {
                com.radhe.assistant.memory.DriveSyncManager
                    .shortStatus(this@JennaActivity)
            } catch (ignored: Throwable) {
                "Off"
            }
        }

        /**
         * Drive sync dabba kholo: account chuno,
         * Backup Now, Restore — sab native dabbe me.
         * Tala laga ho toh band.
         */
        /**
         * Muse Connection ki chhoti haalat (Off/On) —
         * Settings dabbe ke saamne. Chaabi page ko kabhi
         * nahi jati, woh sirf native dabbe me dikhti hai.
         */
        @JavascriptInterface
        fun museConnectionStatus(): String {
            if (locked()) return "Locked"
            return try {
                if (AssistantApp.from(this@JennaActivity)
                        .settings.museDoorEnabled
                ) {
                    "On"
                } else {
                    "Off"
                }
            } catch (ignored: Throwable) {
                "Off"
            }
        }

        /**
         * Muse Connection dabba: darwaza chalu/band,
         * pata (Tailscale IP + port) aur chaabi — chaabi
         * copy karke Muse ko deni hai. Tala laga ho toh
         * band, chaabi kahin log nahi hoti.
         */
        @JavascriptInterface
        fun openMuseConnection() {
            if (locked()) return
            runOnUiThread {
                try {
                    if (!locked()) showMuseConnectionDialog()
                } catch (ignored: Throwable) {
                }
            }
        }

        private fun showMuseConnectionDialog() {
            if (!museActionAllowed()) return
            val settings =
                AssistantApp.from(this@JennaActivity).settings
            val enabled = settings.museDoorEnabled
            // Dabba khulte hi darwaza taaza karo — service
            // mari ho toh yahi se phir uth jaye.
            try {
                com.radhe.assistant.gateway.MuseDoorServer
                    .refresh(this@JennaActivity)
                com.radhe.assistant.gateway.MuseRelayClient
                    .refresh(this@JennaActivity)
            } catch (ignored: Throwable) {
            }
            val door =
                com.radhe.assistant.gateway.MuseDoorServer
            val addresses = door.labeledAddresses(
                this@JennaActivity
            )
            // Relay asal raasta hai (bina Tailscale app
            // ke): Jenna khud relay se judti hai, Muse
            // wahan maang bhejti hai. Seedha pata
            // (Tailscale/Wi-Fi) dusra raasta hai.
            val relay =
                com.radhe.assistant.gateway.MuseRelayClient
            val relayError = relay.lastErrorWord().takeIf {
                it.isNotBlank() && !relay.connected
            }?.let { " — wajah: $it" } ?: ""
            val relayText = "Relay: " + settings.museRelayUrl +
                " (" + relay.statusWord() + ")" + relayError
            val addressText = relayText + if (addresses.isEmpty()) {
                ""
            } else {
                "\n" + addresses.joinToString("\n") {
                    it.first + ": http://" + it.second + ":" +
                        door.PORT
                }
            }
            val token = settings.museToken()
            // Imaandar haalat: switch chalu hona aur
            // darwaza asal me sunna do alag baatein hain.
            val stateText = when {
                !enabled -> "Darwaza band hai. Chalu karne " +
                    "par Jenna khud relay se jud jayegi " +
                    "aur Muse chaabi ke saath andar aa " +
                    "sakegi — koi alag app nahi lagega:\n\n"
                door.running -> "Darwaza chalu hai. Muse " +
                    "relay se (ya seedhe pate par) chaabi " +
                    "ke saath andar aa sakti hai:\n\n"
                else -> "Darwaza chalu kiya hai par abhi " +
                    "khula nahi (" + door.statusWord() +
                    (door.lastErrorWord().takeIf {
                        it.isNotBlank()
                    }?.let { ", wajah: $it" } ?: "") +
                    "). Thodi der me phir kholo, na khule " +
                    "toh Jenna band karke kholo.\n\n"
            }
            // Chaabi screen par kabhi nahi dikhti —
            // screenshot se leak ho jati thi. Kiwi ko
            // jodne ke liye ek-baar pairing code hai
            // (Chaabi dabba -> Kiwi ko jodo).
            // §470: file anumati ki imaandar haalat.
            val filesText = try {
                if (android.os.Build.VERSION.SDK_INT >= 30 &&
                    android.os.Environment
                        .isExternalStorageManager()
                ) {
                    "\n\nFile anumati: chalu hai — Kiwi " +
                        "phone ki file dekh/padh/likh/" +
                        "mita sakti hai."
                } else {
                    "\n\nFile anumati: band hai — Kiwi " +
                        "sab folder nahi dekh payegi. " +
                        "\"Anumati\" dabakar File anumati " +
                        "chalu karo."
                }
            } catch (ignored: Throwable) {
                ""
            }
            // §508: battery bandish se chhoot ki imaandar
            // haalat. Chhoot na ho toh phone peeche ki
            // service sula deta hai — relay ghanto chup,
            // ghanti der se. Ek tap me chhoot yahi se.
            val batteryText = try {
                val power = getSystemService(
                    android.content.Context.POWER_SERVICE
                ) as? android.os.PowerManager
                if (power?.isIgnoringBatteryOptimizations(
                        packageName
                    ) == true
                ) {
                    "\n\nBattery: unrestricted hai — Kiwi " +
                        "peeche zinda rahegi."
                } else {
                    "\n\nBattery: bandish lagi hai — phone " +
                        "Kiwi ko peeche sula sakta hai. " +
                        "\"Anumati\" dabakar Battery wala " +
                        "chuno, ek tap me chhoot milegi."
                }
            } catch (ignored: Throwable) {
                ""
            }
            val message = stateText + addressText + filesText +
                batteryText +
                "\n\nKiwi ko jodna ho toh Chaabi dabao, " +
                "fir \"Kiwi ko jodo\" — ek chhota code " +
                "milega, wahi Kiwi ko do. Chaabi kabhi " +
                "chat me mat bhejo."
            val builder = android.app.AlertDialog.Builder(
                this@JennaActivity
            )
                .setTitle("Muse Connection")
                .setMessage(message)
                .setPositiveButton(
                    if (enabled) "Darwaza band karo"
                    else "Darwaza chalu karo"
                ) { _, _ ->
                    try {
                        if (!museActionAllowed()) {
                            return@setPositiveButton
                        }
                        // §385: band karte samay revoke
                        // setting badalne se PEHLE —
                        // chalta kaam band darwaze ke
                        // baad pura na ho.
                        if (enabled) {
                            com.radhe.assistant.gateway
                                .MuseDoorServer
                                .revokeInFlight()
                        }
                        val doorSaved = settings
                            .setMuseDoorEnabled(!enabled)
                        com.radhe.assistant.gateway.MuseDoorServer
                            .refresh(this@JennaActivity)
                        com.radhe.assistant.gateway.MuseRelayClient
                            .refresh(this@JennaActivity)
                        if (!doorSaved) {
                            // Likhai fail: darwaza purani
                            // haalat par hi hai, user ko
                            // saaf pata chale.
                            android.widget.Toast.makeText(
                                this@JennaActivity,
                                "Darwaza haalat nahi badli — " +
                                    "phir try karo",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                        if (enabled && doorSaved) {
                            // §379: darwaza band = chalu
                            // pairing code bhi turant mare,
                            // 10 minute claimable na rahe.
                            com.radhe.assistant.gateway
                                .MuseRelayClient
                                .cancelPairing(
                                    this@JennaActivity
                                )
                        }
                    } catch (ignored: Throwable) {
                    }
                }
                // Chaabi wala chhota dabba: copy karo ya
                // nayi banao. Nayi banne par purani
                // turant bekaar — chat me gayi chaabi ke
                // liye yahi ilaaj hai.
                // §508: ek hi "Anumati" dabba — File
                // anumati (§470, waisa hi) aur Battery
                // chhoot, dono user ke tap se.
                .setNegativeButton("Anumati") { _, _ ->
                    try {
                        if (!museActionAllowed()) {
                            return@setNegativeButton
                        }
                        android.app.AlertDialog.Builder(
                            this@JennaActivity
                        )
                            .setTitle("Anumati")
                            .setItems(
                                arrayOf(
                                    "File anumati",
                                    "Battery — Kiwi peeche " +
                                        "zinda rahe"
                                )
                            ) { _, which ->
                                try {
                                    if (!museActionAllowed()) {
                                        return@setItems
                                    }
                                    val intent = if (which == 0) {
                                        if (
                                            android.os.Build
                                                .VERSION.SDK_INT >= 30
                                        ) {
                                            android.content.Intent(
                                                android.provider
                                                    .Settings
                                                    .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                android.net.Uri
                                                    .parse(
                                                        "package:" +
                                                            packageName
                                                    )
                                            )
                                        } else {
                                            android.content.Intent(
                                                android.provider
                                                    .Settings
                                                    .ACTION_APPLICATION_DETAILS_SETTINGS,
                                                android.net.Uri
                                                    .parse(
                                                        "package:" +
                                                            packageName
                                                    )
                                            )
                                        }
                                    } else {
                                        // Ek tap wala system
                                        // dabba; kuch phone
                                        // par na khule toh
                                        // neeche wala jaal
                                        // battery suchi kholega.
                                        android.content.Intent(
                                            android.provider
                                                .Settings
                                                .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            android.net.Uri.parse(
                                                "package:" +
                                                    packageName
                                            )
                                        )
                                    }
                                    try {
                                        startActivity(intent)
                                    } catch (ignored: Throwable) {
                                        if (which == 1) {
                                            try {
                                                startActivity(
                                                    android.content
                                                        .Intent(
                                                            android
                                                                .provider
                                                                .Settings
                                                                .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                                        )
                                                )
                                            } catch (
                                                ignored2: Throwable
                                            ) {
                                            }
                                        }
                                    }
                                } catch (ignored: Throwable) {
                                }
                            }
                            .setNegativeButton("Band karo", null)
                            .show()
                            .also { trackMuseDialog(it) }
                    } catch (ignored: Throwable) {
                    }
                }
                .setNeutralButton("Chaabi") { _, _ ->
                    try {
                        if (!museActionAllowed()) {
                            return@setNeutralButton
                        }
                        android.app.AlertDialog.Builder(
                            this@JennaActivity
                        )
                            .setTitle("Chaabi")
                            .setItems(
                                arrayOf(
                                    "Kiwi ko jodo (ek baar code)",
                                    "Nayi chaabi banao"
                                )
                            ) { _, which ->
                                try {
                                    if (!museActionAllowed()) {
                                        return@setItems
                                    }
                                    if (which == 0) {
                                        com.radhe.assistant
                                            .gateway
                                            .MuseRelayClient
                                            .requestPairingCode(
                                                this@JennaActivity
                                            ) { code ->
                                                runOnUiThread {
                                                    try {
                                                        // Tala lag
                                                        // gaya ho
                                                        // toh code
                                                        // dikhega
                                                        // hi nahi.
                                                        if (!museActionAllowed()) {
                                                            return@runOnUiThread
                                                        }
                                                        android.app
                                                            .AlertDialog
                                                            .Builder(
                                                                this@JennaActivity
                                                            )
                                                            .setTitle(
                                                                "Kiwi ko jodo"
                                                            )
                                                            .setMessage(
                                                                if (code == null) {
                                                                    "Code nahi bana. Darwaza chalu hai na jaancho, fir try karo."
                                                                } else {
                                                                    "Yeh code Kiwi ko chat me do:\n\n" +
                                                                        code +
                                                                        "\n\nCode 10 minute chalega, ek baar hi. Uske baad Kiwi apne aap jud jayegi — baar-baar nahi karna padega."
                                                                }
                                                            )
                                                            .setPositiveButton(
                                                                "Band karo",
                                                                null
                                                            )
                                                            .show()
                                                                .also {
                                                                    trackMuseDialog(it)
                                                                }
                                                    } catch (
                                                        ignored: Throwable
                                                    ) {
                                                    }
                                                }
                                            }
                                    } else {
                                        // §379: purani chaabi ki
                                        // pairing entry relay par
                                        // bhi maro.
                                        val oldToken =
                                            settings.museToken()
                                        // §385: purani chaabi ka
                                        // chalta kaam rotate se
                                        // PEHLE ruke.
                                        com.radhe.assistant
                                            .gateway
                                            .MuseDoorServer
                                            .revokeInFlight()
                                        val fresh = settings
                                            .rotateMuseToken()
                                        com.radhe.assistant
                                            .gateway
                                            .MuseRelayClient
                                            .cancelPairing(
                                                this@JennaActivity,
                                                oldToken
                                            )
                                        com.radhe.assistant
                                            .gateway
                                            .MuseRelayClient
                                            .stop()
                                        com.radhe.assistant
                                            .gateway
                                            .MuseRelayClient
                                            .refresh(
                                                this@JennaActivity
                                            )
                                        android.app.AlertDialog
                                            .Builder(
                                                this@JennaActivity
                                            )
                                            .setTitle("Nayi chaabi")
                                            .setMessage(
                                                if (fresh.isBlank()) {
                                                    "Nayi chaabi " +
                                                        "nahi bani, " +
                                                        "phir try karo."
                                                } else {
                                                    "Purani chaabi " +
                                                        "bekaar ho " +
                                                        "gayi. Kiwi ko " +
                                                        "phir jodne ke " +
                                                        "liye \"Kiwi ko " +
                                                        "jodo\" se naya " +
                                                        "code banao."
                                                }
                                            )
                                            .setPositiveButton(
                                                "Band karo", null
                                            )
                                            .show()
                                                .also {
                                                    trackMuseDialog(it)
                                                }
                                    }
                                } catch (ignored: Throwable) {
                                }
                            }
                            .setNegativeButton("Band karo", null)
                            .show()
                            .also { trackMuseDialog(it) }
                    } catch (ignored: Throwable) {
                    }
                }
                .setNegativeButton("Band karo", null)
            trackMuseDialog(builder.show())
        }

        @JavascriptInterface
        fun openDriveSync() {
            if (locked()) return
            runOnUiThread {
                // Dabba khulte fail ho toh app band nahi
                // hogi — jaal runnable ke andar hai,
                // bahar wala try use pakad hi nahi sakta.
                try {
                    if (!locked()) {
                        showDriveSyncDialog()
                    }
                } catch (ignored: Throwable) {
                }
            }
        }

        /**
         * ChatGPT login shuru karo (teen dimag wala
         * teesra raasta): browser me ChatGPT login,
         * natija page ko __jennaChatGptLogin se; token
         * page ko kabhi nahi jata. Login pura hone par
         * stored provider/model/key apne aap nahi
         * badalta — pehla dimag banana alag button se
         * hai. Tala laga ho toh band.
         */
        @JavascriptInterface
        fun startChatGptLogin(): Boolean {
            if (locked()) return false
            return try {
                val settings =
                    AssistantApp.from(this@JennaActivity).settings
                return com.radhe.assistant.providers.ChatGptLogin
                    .startLogin(
                        this@JennaActivity, settings
                    ) { ok, message ->
                        // Google login wala hi jaal: natija
                        // UI thread par, tala laga ho toh
                        // DOM me nahi.
                        runOnUiThread {
                            try {
                                if (locked()) {
                                    return@runOnUiThread
                                }
                                val quotedOk =
                                    if (ok) "true" else "false"
                                val quotedMsg =
                                    JSONObject.quote(message)
                                web?.evaluateJavascript(
                                    "window.__jennaChatGptLogin && " +
                                        "window.__jennaChatGptLogin(" +
                                        "$quotedOk,$quotedMsg)",
                                    null
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * ChatGPT logout — sirf user ke dabane par.
         * Chal raha login pehle roko, warna woh logout
         * ke baad khud save hokar login wapas laga
         * dega. Token mitao, cache saaf.
         */
        @JavascriptInterface
        fun chatGptLogout(): Boolean {
            if (locked()) return false
            return try {
                com.radhe.assistant.providers.ChatGptLogin
                    .cancelLogin()
                val settings = AssistantApp
                    .from(this@JennaActivity).settings
                // Server par band karne ke liye token
                // mitane se pehle pakdo; local mitna
                // safal ho tabhi peeche se revoke.
                val revokeClient = settings.chatGptClientId()
                // Ghuma token ka aakhri naam
                // clearCaches se pehle pakdo.
                val revokeToken =
                    com.radhe.assistant.providers.ChatGptLogin
                        .latestRefreshToken(
                            settings.chatGptRefreshToken(),
                            revokeClient
                        )
                // Peedhi tijori mitne se PEHLE badhao.
                com.radhe.assistant.providers.ChatGptLogin
                    .clearCaches()
                val ok = settings.clearChatGptLogin()
                if (ok) {
                    com.radhe.assistant.providers.ChatGptLogin
                        .revokeAsync(
                            revokeToken, revokeClient, settings
                        )
                }
                ok
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * ChatGPT ko pehla dimag banao — sirf user ke
         * dabane par, login ho tabhi safal hota hai.
         * Tala laga ho toh band.
         */
        @JavascriptInterface
        fun useChatGptFirst(): Boolean {
            if (locked()) return false
            return try {
                AssistantApp.from(this@JennaActivity)
                    .settings.useChatGptFirst()
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Feed/Ideas ka asal data (cache se turant).
         * Khabar AI/Android/BGMI/Hermes ki asal khabar hai,
         * ideas goal/khabar/roz ke sujhav se bante hain.
         */
        @JavascriptInterface
        fun feedData(): String =
            if (locked()) {
                "{\"items\":[],\"ideas\":[],\"brief\":{}}"
            } else try {
                FeedEngine.cachedJson(this@JennaActivity)
            } catch (ignored: Throwable) {
                "{\"items\":[],\"ideas\":[],\"brief\":{}}"
            }

        /**
         * Feed taaza karo: purana (6 ghante se zyada) ho
         * toh peeche nayi khabar laakar page ko bhej do.
         * Saath me 6 ghante wala peeche ka kaam bhi pakka.
         */
        @JavascriptInterface
        fun refreshFeed() {
            if (locked()) return
            try {
                FeedEngine.schedule(this@JennaActivity)
                if (!FeedEngine.isStale(this@JennaActivity)) {
                    return
                }
                scope.launch {
                    try {
                        val json = FeedEngine.refresh(
                            this@JennaActivity
                        )
                        val quoted = JSONObject.quote(json)
                        runOnUiThread {
                            try {
                                // Taaza khabar aate-aate tala
                                // lag gaya ho toh DOM me paint
                                // nahi — cache me hai, khulne
                                // par page wahi padhega.
                                if (!AppLock.isLocked(
                                        this@JennaActivity
                                    )
                                ) {
                                    web?.evaluateJavascript(
                                        "window.__jennaFeed && " +
                                            "window.__jennaFeed($quoted)",
                                        null
                                    )
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                    } catch (ignored: Throwable) {
                        // Khabar na aaye toh cache wali asal
                        // khabar page par pehle se hai.
                    }
                }
            } catch (ignored: Throwable) {
            }
        }

        /** Feed me user ke apne vishay (comma se alag). */
        @JavascriptInterface
        fun feedTopics(): String =
            if (locked()) "" else try {
            AssistantApp.from(this@JennaActivity)
                .settings.feedTopics
        } catch (ignored: Throwable) {
            ""
        }

        /**
         * Feed vishay save karo aur khabar turant taaza
         * lao. Rahasya jaisi baat vishay nahi banegi.
         */
        @JavascriptInterface
        fun setFeedTopics(text: String?): Boolean =
            if (locked()) false else try {
            val clean = text.orEmpty().trim()
            // §441: 160 paar kata vishay, 2 se zyada
            // ya 2..60 se bahar wala vishay engine
            // chup-chaap gira deta tha par save
            // safal bolta tha — seema paar saaf mana,
            // purane vishay waise hi.
            val topicList = clean.split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (clean.length > 160 ||
                topicList.distinctBy { it.lowercase() }
                    .size > 2 ||
                topicList.any { it.length !in 2..60 } ||
                com.radhe.assistant.core.SecretGuard
                    .looksSecret(clean)
            ) {
                false
            } else {
                val settings = AssistantApp
                    .from(this@JennaActivity).settings
                settings.feedTopics = clean
                settings.feedAskDismissed = false
                settings.feedAskDismissedAt = 0L
                scope.launch {
                    try {
                        val json = FeedEngine.refresh(
                            this@JennaActivity, force = true
                        )
                        val quoted = JSONObject.quote(json)
                        runOnUiThread {
                            try {
                                // Taaza khabar aate-aate tala
                                // lag gaya ho toh DOM me paint
                                // nahi — cache me hai, khulne
                                // par page wahi padhega.
                                if (!AppLock.isLocked(
                                        this@JennaActivity
                                    )
                                ) {
                                    web?.evaluateJavascript(
                                        "window.__jennaFeed && " +
                                            "window.__jennaFeed($quoted)",
                                        null
                                    )
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                    } catch (ignored: Throwable) {
                    }
                }
                settings.feedTopics == clean
            }
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Feed sawal-dabba abhi chhupa rahe ya nahi. × ke
         * 7 din baad dabba ek baar phir dikhta hai taaki
         * vishay badla/hataya ja sake — pehle × ke baad
         * vishay hamesha ke liye atak jate the. Purana
         * record (samay nahi) ek baar wapas aayega.
         */
        @JavascriptInterface
        fun feedAskDismissed(): Boolean = try {
            val at = AssistantApp.from(this@JennaActivity)
                .settings.feedAskDismissedAt
            at > 0L && System.currentTimeMillis() - at <
                7L * 24 * 60 * 60_000L
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun dismissFeedAsk(): Boolean =
            if (locked()) false else try {
            val settings = AssistantApp
                .from(this@JennaActivity).settings
            settings.feedAskDismissed = true
            settings.feedAskDismissedAt =
                System.currentTimeMillis()
            settings.feedAskDismissedAt > 0L
        } catch (ignored: Throwable) {
            false
        }

        /** Feed dil (like) ki asal suchi JSON me. */
        @JavascriptInterface
        fun feedLikes(): String =
            if (locked()) "[]" else try {
            val arr = org.json.JSONArray()
            AssistantApp.from(this@JennaActivity)
                .settings.feedLikes()
                .forEach { arr.put(it) }
            arr.toString()
        } catch (ignored: Throwable) {
            "[]"
        }

        /**
         * Dil badlo — likhna pakka ho tabhi taaza suchi,
         * warna khaali (page purani haalat par rahega).
         */
        @JavascriptInterface
        fun toggleFeedLike(key: String?): String =
            if (locked() ||
                key.orEmpty().trim().length > 600
            ) {
                ""
            } else try {
            val kept = AssistantApp.from(this@JennaActivity)
                .settings.toggleFeedLike(key.orEmpty())
            if (kept == null) {
                ""
            } else {
                val arr = org.json.JSONArray()
                kept.forEach { arr.put(it) }
                arr.toString()
            }
        } catch (ignored: Throwable) {
            ""
        }

        /** Surprise lifafa khula tha ya nahi (0 = kabhi nahi). */
        @JavascriptInterface
        fun surpriseOpenedAt(): String = try {
            AssistantApp.from(this@JennaActivity)
                .settings.surpriseOpenedAt.toString()
        } catch (ignored: Throwable) {
            "0"
        }

        @JavascriptInterface
        fun markSurpriseOpened(): Boolean =
            if (locked()) false else try {
            val settings = AssistantApp
                .from(this@JennaActivity).settings
            if (settings.surpriseOpenedAt <= 0L) {
                settings.surpriseOpenedAt =
                    System.currentTimeMillis()
            }
            settings.surpriseOpenedAt > 0L
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Library ki asal suchi (JSON): sirf Jenna ki
         * banayi/save ki hui workspace file — naam,
         * tarah, size, tareekh, document preview.
         * Phone ki saari file kabhi nahi.
         */
        /**
         * Library Spaces asal suchi (JSON naam+rang).
         * Pehle Space sirf page me banta tha, restart par
         * gayab aur namuna Space asal app me dikhte the.
         */
        @JavascriptInterface
        fun librarySpaces(): String =
            if (locked()) "[]" else try {
                val arr = JSONArray()
                for ((name, colour) in AssistantApp
                    .from(this@JennaActivity).settings
                    .librarySpaces()) {
                    arr.put(
                        JSONObject().put("name", name)
                            .put("colour", colour)
                    )
                }
                arr.toString()
            } catch (ignored: Throwable) {
                "[]"
            }

        /** Naya Space pakka save; fail par false, card nahi. */
        @JavascriptInterface
        fun createLibrarySpace(
            name: String?, colour: String?
        ): Boolean =
            if (locked() ||
                name.orEmpty().trim().length > 40 ||
                colour.orEmpty().trim().length > 32
            ) {
                false
            } else try {
                AssistantApp.from(this@JennaActivity).settings
                    .addLibrarySpace(
                        name.orEmpty(), colour.orEmpty()
                    )
            } catch (ignored: Throwable) {
                false
            }

        @JavascriptInterface
        fun libraryFiles(): String =
            if (locked()) {
                "{\"items\":[],\"total\":0," +
                    "\"truncated\":false," +
                    "\"scanCapped\":false}"
            } else try {
            LibraryFiles.listJson(this@JennaActivity)
        } catch (ignored: Throwable) {
            "{\"items\":[],\"total\":0," +
                "\"truncated\":false," +
                "\"scanCapped\":false}"
        }

        /** Video ki asal jhalak + lambai (JSON). Tala
         *  laga ho toh khaali — frame bhi niji hai. */
        @JavascriptInterface
        fun libraryVideoThumb(
            path: String?, maxDim: Int
        ): String =
            if (locked()) "" else try {
            LibraryFiles.videoThumbJson(
                this@JennaActivity, path, maxDim
            )
        } catch (ignored: Throwable) {
            ""
        }

        /**
         * System files ki asal suchi (yaad/goals/board/
         * seekh/skills) — pehle 4 namuna row nakli tareekh
         * ke saath dikhte the. Tala laga ho toh khaali.
         */
        @JavascriptInterface
        fun librarySystemFiles(): String =
            if (locked()) "[]" else try {
            LibraryFiles.systemListJson(this@JennaActivity)
        } catch (ignored: Throwable) {
            "[]"
        }

        /** System file ka asal text; allowlist ke bahar khaali. */
        @JavascriptInterface
        fun librarySystemFileText(path: String?): String =
            if (locked()) "" else try {
            LibraryFiles.systemText(this@JennaActivity, path)
        } catch (ignored: Throwable) {
            ""
        }

        /** Document ka asal text; text na ho toh khaali. */
        @JavascriptInterface
        fun libraryFileText(path: String?): String =
            if (locked()) "" else try {
            LibraryFiles.text(this@JennaActivity, path)
        } catch (ignored: Throwable) {
            ""
        }

        /** Photo chhoti karke data URI me (tile/viewer). */
        @JavascriptInterface
        fun libraryImage(path: String?, maxDim: Int): String =
            if (locked()) "" else try {
            LibraryFiles.imageDataUri(this@JennaActivity, path, maxDim)
        } catch (ignored: Throwable) {
            ""
        }

        /**
         * Awaaz file data URI me, page ke andar bajne ke
         * liye. 12 MB tak ki file padhna + base64 seedha
         * bridge me karne se screen jam jati thi — ab
         * peeche thread par, natija token callback se.
         * Beech me tala lag jaye toh data page ko nahi
         * jata (khaali natija = baj nahi sakti wala note).
         */
        @JavascriptInterface
        fun libraryAudioAsync(
            path: String?,
            token: String?
        ): Boolean {
            val safeToken = token ?: return false
            if (!ASYNC_TOKEN.matches(safeToken) || locked()) {
                return false
            }
            // Ek slot: pehli awaaz padhi ja rahi ho
            // toh dusri maang turant mana — thread
            // ka dher nahi banega. Sirf 35s se purana
            // (atka hua) slot nayi generation se
            // churaya jayega; CAS haare toh phir
            // jaancho — jeetne wala taaza hai toh mana.
            val myGeneration =
                libraryAudioGeneration.incrementAndGet()
            val mine = longArrayOf(
                myGeneration,
                android.os.SystemClock.elapsedRealtime()
            )
            while (true) {
                val current = libraryAudioSlot.get()
                if (current != null &&
                    android.os.SystemClock.elapsedRealtime() -
                    current[1] <= 35_000L
                ) {
                    return false
                }
                if (libraryAudioSlot
                        .compareAndSet(current, mine)
                ) {
                    break
                }
            }
            return try {
                Thread {
                    try {
                        val data = try {
                            LibraryFiles.audioDataUri(
                                this@JennaActivity, path
                            )
                        } catch (ignored: Throwable) {
                            ""
                        }
                        // Slot chura liya gaya ho toh purana
                        // bada data nayi maang ke upar mat
                        // bhejo — generation ab bhi apni ho
                        // tabhi deliver karo.
                        if (libraryAudioSlot.get()
                                ?.get(0) == myGeneration
                        ) {
                            deliverAsync(
                                safeToken,
                                if (locked()) "" else data,
                                stopIfLocked = true
                            )
                        }
                    } finally {
                        // Sirf apna slot saaf karo: chura
                        // liya gaya ho toh naye wale ka
                        // slot yeh purana thread nahi
                        // khaali karega.
                        libraryAudioSlot
                            .compareAndSet(mine, null)
                    }
                }.also {
                    it.isDaemon = true
                    it.start()
                }
                true
            } catch (ignored: Throwable) {
                libraryAudioSlot.compareAndSet(mine, null)
                false
            }
        }

        /**
         * Video asal player me kholo. Sirf workspace ke
         * andar ki file; VideoActivity apni jaanch
         * khud bhi karta hai.
         */
        @JavascriptInterface
        fun openLibraryVideo(path: String?): Boolean {
            if (locked()) return false
            return try {
                val file = LibraryFiles.resolve(this@JennaActivity, path)
                    ?: return false
                // Pura workspace-relative raasta bhejo: pehle
                // sirf naam jata tha, isliye videos/ ke bahar
                // wali video khulti hi nahi thi aur nested
                // video par usi naam ki dusri file chal
                // sakti thi. Resolve workspace ke andar
                // band hai, isliye raasta surakshit hai.
                val rel = try {
                    file.relativeTo(
                        java.io.File(filesDir, "workspace")
                            .canonicalFile
                    ).path
                } catch (ignored: Throwable) {
                    file.name
                }
                val intent = Intent(
                    this@JennaActivity, VideoActivity::class.java
                ).putExtra(VideoActivity.EXTRA_FILE_NAME, rel)
                // Seedha yahi kholo: pehle UI kataar me
                // daalkar true bol diya jata tha, khulna
                // fail ho toh bhi page ko "khul gaya"
                // milta tha.
                startActivity(intent)
                true
            } catch (ignored: Throwable) {
                false
            }
        }

        // ---- Goals / Memory / Phone status: asal data ----
        // Pehle yeh page namuna data dikhate the (nakli %,
        // nakli yaadein, battery hamesha 78%). Ab bridge ho
        // toh asal store; bina bridge wala design namuna
        // waisa ka waisa rehta hai.

        private fun goalsJson(): String {
            // Kharab suchi khaali suchi nahi hai — pehle
            // load() khaali dekar Goals screen "No goals
            // yet" dikhati thi aur purane goal bina khabar
            // chhupe rehte the (Jobs/BOARD screen wala hi
            // niyam, §272 me yeh screen bachi thi). Bell
            // page wala corrupt flag: page wahi khaali
            // card par imaandar line dikhayega. Sirf
            // screen kholne se quarantine/bell nahi —
            // naya goal lagne par kharab file kinare
            // jayegi aur bell khabar degi (GoalStore
            // ka badlav wala raasta pehle se aisa hai).
            val goals = com.radhe.assistant.goals.GoalStore
                .loadOrNull(this@JennaActivity)
                ?: return "{\"items\":[],\"corrupt\":true}"
            val arr = JSONArray()
            for (goal in goals) {
                arr.put(JSONObject()
                    .put("id", goal.id.toString())
                    .put("title", goal.title)
                    .put("detail", goal.detail)
                    .put("done", goal.done)
                    .put("progress",
                        if (goal.done) 100 else goal.progress)
                    .put("lastNote", goal.notes.lastOrNull() ?: ""))
            }
            return arr.toString()
        }

        /** Bell page ki asal khabar suchi (nayi pehle). */
        @JavascriptInterface
        fun newsData(): String =
            if (locked()) "[]" else try {
            com.radhe.assistant.core.NewsStore
                .listJson(this@JennaActivity)
        } catch (ignored: Throwable) {
            "[]"
        }

        /** Ek khabar padhi; natija taaza suchi ya khaali. */
        @JavascriptInterface
        fun markNewsRead(id: String?): String =
            if (locked()) "" else try {
            val newsId = id?.trim()?.toLongOrNull()
            if (newsId == null) {
                ""
            } else {
                com.radhe.assistant.core.NewsStore
                    .markRead(this@JennaActivity, newsId)
            }
        } catch (ignored: Throwable) {
            ""
        }

        /** Saari khabar padhi; natija taaza suchi ya khaali. */
        @JavascriptInterface
        fun markAllNewsRead(): String =
            if (locked()) "" else try {
            com.radhe.assistant.core.NewsStore
                .markAllRead(this@JennaActivity)
        } catch (ignored: Throwable) {
            ""
        }

        /** Bell khabar ka asal link (naya build) kholo —
         *  sirf jaancha hua public pata, andar ka kabhi nahi. */
        @JavascriptInterface
        fun openNewsUrl(url: String?): Boolean =
            if (locked()) false else try {
            // DNS jaanch peeche thread par: pehle woh
            // JS bridge par hi hoti thi, latka resolver
            // poora page JS atka deta tha.
            this@JennaActivity.openPublicUrlAsync(
                url?.trim().orEmpty()
            )
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun goalsData(): String =
            if (locked()) "[]" else try {
            goalsJson()
        } catch (ignored: Throwable) {
            // Padhai hi fail ho toh bhi "koi goal nahi"
            // ka jhooth nahi — wahi corrupt haal.
            "{\"items\":[],\"corrupt\":true}"
        }

        @JavascriptInterface
        fun addGoal(title: String?, detail: String?): String {
            if (locked()) return ""
            return try {
                val cleanTitle = title.orEmpty().trim()
                val cleanDetail = detail.orEmpty().trim()
                if (cleanTitle.isBlank() ||
                    cleanTitle.length > 90 ||
                    cleanDetail.length > 90 ||
                    com.radhe.assistant.core.SecretGuard
                        .looksSecret(cleanTitle + " " + cleanDetail)
                ) {
                    ""
                } else if (com.radhe.assistant.goals.GoalStore.add(
                        this@JennaActivity, cleanTitle, cleanDetail
                    ) == null
                ) {
                    ""
                } else {
                    goalsJson()
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun setGoalProgress(id: String?, pct: Int): String {
            if (locked()) return ""
            return try {
                val goalId = id?.trim()?.toLongOrNull() ?: return ""
                if (com.radhe.assistant.goals.GoalStore.setProgress(
                        this@JennaActivity, goalId, pct
                    ) == null
                ) {
                    ""
                } else {
                    goalsJson()
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        private fun memoryJson(): String {
            val memory = AssistantApp.from(this@JennaActivity).memory
            val arr = JSONArray()
            // Nayi yaad sabse upar: pehle nayi baat suchi ke
            // sabse neeche dab jati thi (page se jodi baat
            // poori suchi ki aakhri hoti thi). Har kism ke
            // andar taaza pehle; jis file me haal me likha
            // gaya, uska hissa pehle aata hai.
            val kinds = listOf(
                com.radhe.assistant.memory.MemoryFiles.KIND_USER,
                com.radhe.assistant.memory.MemoryFiles.KIND_MEMORY
            ).sortedByDescending { memory.modifiedAt(it) }
            // Ek bhi yaad-file kharab/na-padh-sakne wali
            // ho toh woh khaali suchi nahi hai — pehle
            // notes() khaali dekar screen "Nothing saved
            // yet" bolti thi aur purani yaad bina khabar
            // chhupe rehti thi (Goals screen wala hi
            // niyam, §273 me yeh screen bachi thi). Bell
            // page wala corrupt flag: page wahi card par
            // imaandar line dikhayega, dusri file ki asal
            // yaad saath me dikhegi. Sirf screen kholne
            // se quarantine/bell nahi — nayi yaad lagne
            // par kharab file kinare jayegi aur bell
            // khabar degi (MemoryFiles ka badlav wala
            // raasta aisa hi hai).
            var corrupt = false
            for (kind in kinds) {
                val notes = memory.notesOrNull(kind)
                if (notes == null) {
                    corrupt = true
                } else {
                    for (note in notes.asReversed()) {
                        arr.put(JSONObject()
                            .put("kind", kind).put("text", note))
                    }
                }
            }
            return if (corrupt) {
                JSONObject().put("items", arr)
                    .put("corrupt", true).toString()
            } else {
                arr.toString()
            }
        }

        @JavascriptInterface
        fun memoryData(): String =
            if (locked()) "[]" else try {
            memoryJson()
        } catch (ignored: Throwable) {
            // Padhai hi fail ho toh bhi "koi yaad nahi"
            // ka jhooth nahi — wahi corrupt haal.
            "{\"items\":[],\"corrupt\":true}"
        }

        @JavascriptInterface
        fun addMemory(text: String?): String {
            if (locked()) return ""
            if (text.orEmpty().trim().length > 200) {
                return ""
            }
            return try {
                val result = AssistantApp.from(this@JennaActivity)
                    .memory.appendNote(
                        com.radhe.assistant.memory.MemoryFiles
                            .KIND_MEMORY,
                        text.orEmpty()
                    )
                if (result == "Yaad me rakh liya." ||
                    result == "Yeh baat pehle se yaad me hai."
                ) {
                    memoryJson()
                } else {
                    ""
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun deleteMemory(kind: String?, text: String?): String {
            if (locked()) return ""
            return try {
                val cleanKind = if (kind ==
                    com.radhe.assistant.memory.MemoryFiles.KIND_USER
                ) {
                    com.radhe.assistant.memory.MemoryFiles.KIND_USER
                } else {
                    com.radhe.assistant.memory.MemoryFiles.KIND_MEMORY
                }
                if (AssistantApp.from(this@JennaActivity).memory
                        .removeNote(cleanKind, text.orEmpty())
                ) {
                    memoryJson()
                } else {
                    ""
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        /**
         * Asal phone haalat JSON me: battery %, charge,
         * storage, RAM, network tarah, system saver.
         * Operator/signal ke liye telephony anumati chahiye,
         * woh andaza nahi lagaya jata.
         */
        @JavascriptInterface
        fun phoneStatus(): String = if (locked()) {
            "{}"
        } else try {
            val ctx = this@JennaActivity
            val intent = ctx.registerReceiver(
                null,
                android.content.IntentFilter(
                    android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            val level = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val battery = if (level >= 0 && scale > 0) {
                level * 100 / scale
            } else {
                -1
            }
            val charging = status ==
                android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            val stat = android.os.StatFs(ctx.filesDir.absolutePath)
            val storageTotal = stat.totalBytes
            val storageUsed = storageTotal - stat.availableBytes
            val am = ctx.getSystemService(
                android.content.Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val cm = ctx.getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            val caps = try {
                cm?.getNetworkCapabilities(cm.activeNetwork)
            } catch (ignored: Throwable) {
                null
            }
            val network = when {
                caps == null -> "Offline"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_WIFI) ->
                    "Wi-Fi"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    "Mobile data"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
                    "Ethernet"
                else -> "Connected"
            }
            val pm = ctx.getSystemService(
                android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager
            JSONObject()
                .put("battery", battery)
                .put("charging", charging)
                .put("storageUsed", storageUsed)
                .put("storageTotal", storageTotal)
                .put("ramUsed", memInfo.totalMem - memInfo.availMem)
                .put("ramTotal", memInfo.totalMem)
                .put("network", network)
                .put("systemSaver", pm?.isPowerSaveMode ?: false)
                .toString()
        } catch (ignored: Throwable) {
            "{}"
        }

        @JavascriptInterface
        fun batterySaverOn(): Boolean = try {
            AssistantApp.from(this@JennaActivity).settings.batterySaver
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun setBatterySaverOn(on: Boolean): Boolean =
            if (locked()) false else try {
            // Sach = likh gaya (baaki switch wala hi
            // niyam) — pehle bina jaanche true jata tha,
            // page switch rang deta tha chahe save fail ho.
            val settings =
                AssistantApp.from(this@JennaActivity).settings
            settings.batterySaver = on
            settings.batterySaver == on
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Jenna theme stored chunav ("theme|base"). Sirf
         * jaane-pehchane naam hi chalenge — ajnabi mulya par
         * khaali, page apna asal (Gehra Neela) rakhega.
         */
        @JavascriptInterface
        fun uiTheme(): String = try {
            val raw = AssistantApp.from(this@JennaActivity)
                .settings.jennaTheme
            if (validUiTheme(raw)) raw else ""
        } catch (ignored: Throwable) {
            ""
        }

        /** Sach = likh gaya; page tabhi theme badlega. */
        @JavascriptInterface
        fun setUiTheme(value: String?): Boolean =
            if (locked()) false else try {
            val clean = value?.trim().orEmpty()
            if (!validUiTheme(clean)) {
                false
            } else {
                val settings =
                    AssistantApp.from(this@JennaActivity).settings
                settings.jennaTheme = clean
                settings.jennaTheme == clean
            }
        } catch (ignored: Throwable) {
            false
        }

        private fun validUiTheme(value: String): Boolean {
            val parts = value.split("|")
            if (parts.size != 2) return false
            val theme = parts[0]
            val baseTheme = parts[1]
            if (theme !in setOf("d3", "d5", "saada", "crazy")) {
                return false
            }
            if (baseTheme !in setOf("d3", "d5")) return false
            // d3/d5 theme me base wahi hota hai.
            return theme !in setOf("d3", "d5") || baseTheme == theme
        }

        /**
         * Notification asal me chalu hai ya nahi — phone ki
         * apni haalat (anumati mana + system toggle dono isme
         * dikhte hain). Pehle switch hamesha ON dikhta tha,
         * anumati mana ho tab bhi.
         */
        @JavascriptInterface
        fun notificationsEnabled(): Boolean = try {
            val manager = getSystemService(
                android.content.Context.NOTIFICATION_SERVICE
            ) as? android.app.NotificationManager
            manager?.areNotificationsEnabled() ?: false
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Notification on/off app khud nahi kar sakti — phone
         * ki apni setting screen khulegi, wahi asal jagah hai.
         */
        @JavascriptInterface
        fun openNotificationSettings(): Boolean =
            if (locked()) false else try {
            val intent = android.content.Intent(
                android.provider.Settings
                    .ACTION_APP_NOTIFICATION_SETTINGS
            ).putExtra(
                android.provider.Settings.EXTRA_APP_PACKAGE,
                packageName
            )
            startActivity(intent)
            true
        } catch (ignored: Throwable) {
            try {
                startActivity(
                    android.content.Intent(
                        android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
                true
            } catch (ignored2: Throwable) {
                false
            }
        }
    }

    /**
     * CallEngine ki ghatna page tak (§500). Tala laga
     * ho toh kuch nahi jayega — call haalat/boli hui
     * baat parda ke peeche nahi dikhegi, aur chalti
     * call tala lagte hi band ho jayegi.
     */
    private val callListener = object : CallEngine.Listener {
        override fun onState(state: CallState, muted: Boolean) {
            try {
                if (AppLock.isLocked(this@JennaActivity)) {
                    // Ghanti bajti call tala par band nahi
                    // (§501); uthi call band hogi.
                    if (state != CallState.RINGING) {
                        try { CallEngine.end(null) }
                        catch (ignored: Throwable) {}
                    }
                    return
                }
                if (state != CallState.RINGING) {
                    try { CallRing.dismiss(this@JennaActivity) }
                    catch (ignored: Throwable) {}
                }
                pushCallState(callStateName(state), muted, null)
            } catch (ignored: Throwable) {
            }
        }

        override fun onHeard(text: String, final: Boolean) {
            try {
                if (!final) return
                if (AppLock.isLocked(this@JennaActivity)) return
                pushCallState(
                    callStateName(CallEngine.state),
                    CallEngine.muted, null, heard = text
                )
            } catch (ignored: Throwable) {
            }
        }

        override fun onReply(text: String) {
            try {
                if (AppLock.isLocked(this@JennaActivity)) return
                pushCallState(
                    callStateName(CallEngine.state),
                    CallEngine.muted, null, reply = text
                )
            } catch (ignored: Throwable) {
            }
        }

        override fun onRing(start: Boolean) {
            // Ghanti ki awaaz/khabar CallRing ki hai
            // (§501); page ko asal haalat jayegi.
            try {
                if (!start) {
                    try { CallRing.dismiss(this@JennaActivity) }
                    catch (ignored: Throwable) {}
                    return
                }
                if (AppLock.isLocked(this@JennaActivity)) return
                pushCallState("ringing", CallEngine.muted, null)
            } catch (ignored: Throwable) {
            }
        }

        override fun onEnded(line: String?) {
            try {
                val elapsed = callElapsedSec()
                callStartedAtMs = 0L
                pendingCallStart = false
                pendingCallAccept = false
                pendingIncomingCall = false
                pendingIncomingAccept = false
                try { CallRing.dismiss(this@JennaActivity) }
                catch (ignored: Throwable) {}
                if (AppLock.isLocked(this@JennaActivity)) return
                pushCallState(
                    "ended", false, line,
                    elapsedSec = elapsed
                )
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun callStateName(state: CallState): String =
        when (state) {
            CallState.RINGING -> "ringing"
            CallState.LISTENING -> "listening"
            CallState.THINKING -> "thinking"
            CallState.SPEAKING -> "speaking"
            CallState.ENDED -> "ended"
            CallState.IDLE -> "idle"
        }

    private fun callElapsedSec(): Long {
        val started = callStartedAtMs
        if (started <= 0L) return 0L
        val diff = android.os.SystemClock.elapsedRealtime() - started
        return if (diff < 0L) 0L else diff / 1000L
    }

    /**
     * Page ko call haalat: __kiwiCallState(JSON-string)
     * {state, muted, elapsedSec, line?, heard?, reply?}.
     * Tala laga ho ya screen mar chuki ho toh kuch
     * nahi jayega.
     */
    private fun pushCallState(
        state: String,
        muted: Boolean,
        line: String?,
        heard: String? = null,
        reply: String? = null,
        elapsedSec: Long = callElapsedSec()
    ) {
        try {
            if (isFinishing || isDestroyed) return
            if (AppLock.isLocked(this)) return
            val payload = JSONObject()
                .put("state", state)
                .put("muted", muted)
                .put("elapsedSec", elapsedSec)
            if (!line.isNullOrBlank()) payload.put("line", line)
            if (!heard.isNullOrBlank()) payload.put("heard", heard)
            if (!reply.isNullOrBlank()) payload.put("reply", reply)
            jsCallRaw("__kiwiCallState", payload.toString())
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Aane wali call page par (§501): ghanti peeche
     * baj rahi hai, tala khula + page taiyaar ho tab
     * callscreen ringing haalat me khulegi. Shade se
     * Uthao aaya ho toh seedha uth jayegi.
     */
    private fun deliverIncomingCall() {
        try {
            if (!pendingIncomingCall) return
            if (AppLock.isLocked(this) || !pageReady) return
            if (CallEngine.state != CallState.RINGING) {
                pendingIncomingCall = false
                pendingIncomingAccept = false
                return
            }
            pendingIncomingCall = false
            val accept = pendingIncomingAccept
            pendingIncomingAccept = false
            CallEngine.attachListener(callListener)
            if (callStartedAtMs == 0L) {
                callStartedAtMs =
                    android.os.SystemClock.elapsedRealtime()
            }
            pushCallState("ringing", CallEngine.muted, null)
            if (accept) {
                // Shade wala Uthao: mic anumati wala
                // raasta bridge jaisa hi.
                if (checkSelfPermission(
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager
                        .PERMISSION_GRANTED
                ) {
                    acceptCallNow()
                } else {
                    pendingCallAccept = true
                    try {
                        requestPermissions(
                            arrayOf(
                                android.Manifest.permission
                                    .RECORD_AUDIO
                            ),
                            REQUEST_CALL_MIC
                        )
                    } catch (ignored: Throwable) {
                        pendingCallAccept = false
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Uthao pakka: ghanti band, mic khula, wajah boli. */
    private fun acceptCallNow(): Boolean {
        return try {
            if (AppLock.isLocked(this)) return false
            if (CallEngine.state != CallState.RINGING) {
                return false
            }
            CallEngine.attachListener(callListener)
            if (callStartedAtMs == 0L) {
                callStartedAtMs =
                    android.os.SystemClock.elapsedRealtime()
            }
            CallEngine.accept()
            try { CallRing.dismiss(this) }
            catch (ignored: Throwable) {}
            // Wajah uthane ke baad hi, awaaz me (§501).
            val reason = try {
                CallRing.takeReason()
            } catch (ignored: Throwable) {
                ""
            }
            // §511: wajah khaali ho toh bhi pehli line
            // pakki — uthane par chuppi matlab user ko
            // call mari hui lagti hai. Call ki awaaz
            // voiceReply setting par nahi rukti.
            if (CallEngine.state == CallState.LISTENING) {
                CallEngine.speakLine(
                    reason.ifBlank {
                        "Haan baby, sun rahi hu, bolo na."
                    }
                )
            }
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Anumati pakki ho tab asal call shuru. */
    private fun startCallNow(): Boolean {
        return try {
            if (AppLock.isLocked(this)) return false
            if (CallEngine.active) return true
            if (callStartedAtMs == 0L) {
                callStartedAtMs =
                    android.os.SystemClock.elapsedRealtime()
            }
            val ok = CallEngine.startOutgoing(this, callListener)
            // §511: khud dabayi call par bhi Kiwi pehle
            // bole — pehle woh chup sunti rehti thi aur
            // user ko awaaz aayi hi nahi lagta tha.
            if (ok &&
                CallEngine.state == CallState.LISTENING
            ) {
                CallEngine.speakLine(
                    "Haan baby, sun rahi hu, bolo na."
                )
            }
            if (!ok && callStartedAtMs != 0L &&
                !CallEngine.active
            ) {
                // onEnded pehle hi haalat bhej chuka
                // hoga; ghadi wahi saaf kar chuka hai.
                callStartedAtMs = 0L
            }
            ok
        } catch (ignored: Throwable) {
            callStartedAtMs = 0L
            pushCallState(
                "ended", false,
                "Call nahi lagi, ek baar phir try karo na."
            )
            false
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        try {
            super.onRequestPermissionsResult(
                requestCode, permissions, grantResults
            )
        } catch (ignored: Throwable) {
        }
        if (requestCode != REQUEST_CALL_MIC) return
        try {
            val wanted = pendingCallStart
            val wantedAccept = pendingCallAccept
            pendingCallStart = false
            pendingCallAccept = false
            if (!wanted && !wantedAccept) return
            if (AppLock.isLocked(this)) return
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted && wantedAccept &&
                CallEngine.state == CallState.RINGING
            ) {
                acceptCallNow()
            } else if (granted) {
                startCallNow()
            } else {
                pushCallState(
                    "ended", false,
                    "Mic ki anumati do na, phir baat karte hain."
                )
                callStartedAtMs = 0L
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Page ko bina turn-pehchan jaanch ke bulana: attach
     * wala bulbula turn shuru hone se pehle paint hota
     * hai, pehchan jaanch use rok deti. Sirf apne bandhe
     * hue function naam yaha aate hain, page ka text nahi.
     */
    private fun jsCallRaw(fn: String, text: String) {
        val quoted = JSONObject.quote(text)
        runOnUiThread {
            try {
                web?.evaluateJavascript(
                    "window.$fn && window.$fn($quoted)", null
                )
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Attach bulbula/note: tala laga ho ya page/history
     * taiyaar na ho toh paint atka rahega, PIN khulne/
     * history ke baad jayega — scrub ke baad tala ke
     * peeche paint nahi, aur taiyaar-na page me khoya
     * bhi nahi.
     */
    private fun paintAttach(fn: String, text: String) {
        if (AppLock.isLocked(this) || !pageReady ||
            !historySettled
        ) {
            synchronized(this) {
                // Seema-band kataar: tala/page ke peeche
                // bina-seema bulbule memory phula sakte
                // the. Bhari ho toh naya paint chhodo —
                // asal message DB/held raaste par hai.
                var approx = text.length
                for (paint in pendingAttachPaints) {
                    approx += paint.second.length
                }
                if (pendingAttachPaints.size <
                    MAX_HELD_SENDS &&
                    approx <= MAX_HELD_CHARS
                ) {
                    pendingAttachPaints.add(fn to text)
                }
            }
            return
        }
        jsCallRaw(fn, text)
    }

    private fun deliverPendingAttachPaint() {
        if (AppLock.isLocked(this) || !pageReady ||
            !historySettled
        ) {
            return
        }
        val paints = synchronized(this) {
            val copy = pendingAttachPaints.toList()
            pendingAttachPaints.clear()
            copy
        }
        for (paint in paints) {
            jsCallRaw(paint.first, paint.second)
        }
    }

    /**
     * Camera attach: phone ki camera app khulti hai, photo
     * cache/attach me likhti hai (CaptureProvider grant),
     * wapas aate hi wahi photo-raasta jo Photos picker ka
     * hai. CAMERA permission nahi lagti — photo camera
     * app leti hai. Camera app na mile toh imaandar line.
     */
    private fun startCameraAttach() {
        try {
            val dir = java.io.File(cacheDir, "attach")
            dir.mkdirs()
            val name = "camera-" + System.currentTimeMillis() + ".jpg"
            val file = java.io.File(dir, name)
            val uri = android.net.Uri.Builder()
                .scheme("content")
                .authority(packageName + ".capture")
                .appendPath(name)
                .build()
            val intent = Intent(
                android.provider.MediaStore.ACTION_IMAGE_CAPTURE
            ).apply {
                putExtra(
                    android.provider.MediaStore.EXTRA_OUTPUT, uri
                )
                // Camera ko sirf likhna hai: padhne ki
                // anumati mile toh woh purani photo
                // bhi padh sakti thi.
                addFlags(
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                clipData = android.content.ClipData.newRawUri(
                    "photo", uri
                )
            }
            if (intent.resolveActivity(packageManager) == null) {
                attachInFlight = false
                pendingAttachQuestion = null
                try {
                    getSharedPreferences("attach", MODE_PRIVATE)
                        .edit().remove("attachQuestion").commit()
                } catch (ignored: Throwable) {
                }
                paintAttach(
                    "__jennaNote",
                    "arre, camera app mili nahi \uD83D\uDE48 " +
                        "Photos se photo chuno na"
                )
                return
            }
            pendingCameraName = name
            // Jenna beech me band ho jaye toh bhi photo aur
            // sawaal bache rahein.
            // §445: launch se pehle pakki likhai —
            // apply() kho jaye toh band hone par photo
            // ka naam/sawaal dono kho jate the. Commit
            // fail par camera nahi khulega; neeche wala
            // catch safai + imaandar note dega.
            val cameraSaved =
                getSharedPreferences("attach", MODE_PRIVATE)
                    .edit()
                    .putString("cameraName", name)
                    .putString(
                        "cameraQuestion",
                        pendingAttachQuestion ?: ""
                    )
                    .commit()
            if (!cameraSaved) {
                throw IllegalStateException(
                    "camera haalat pakki nahi likhi gayi"
                )
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_ATTACH_CAMERA)
        } catch (ignored: Throwable) {
            attachInFlight = false
            pendingAttachQuestion = null
            pendingCameraName = null
            // Launch fail ho toh prefs wala purana naam/
            // sawaal bhi saaf — warna agla natija purani
            // file utha sakta tha.
            try {
                getSharedPreferences("attach", MODE_PRIVATE)
                    .edit().remove("cameraName")
                    .remove("cameraQuestion")
                    .remove("attachQuestion").commit()
            } catch (ignored2: Throwable) {
            }
            paintAttach(
                "__jennaNote",
                "arre, camera khula nahi \uD83D\uDE48 " +
                    "Photos se photo chuno na"
            )
        }
    }

    /**
     * Camera se wapas: photo file taiyaar karke sawaal ke
     * saath dimag ko (Photos wala hi raasta), file phir
     * mit jati hai — gallery me copy nahi banti. Band
     * kar de toh chup, sawaal composer me rehta hai.
     */
    private fun handleCameraResult(resultCode: Int) {
        attachInFlight = false
        val prefs = getSharedPreferences("attach", MODE_PRIVATE)
        val name = pendingCameraName
            ?: prefs.getString("cameraName", null)
        val question = pendingAttachQuestion
            ?: prefs.getString("cameraQuestion", null)
                ?.takeIf { it.isNotBlank() }
        pendingCameraName = null
        pendingAttachQuestion = null
        // §445: safai bhi pakki — apply() kho jaye
        // toh purana naam/sawaal process marne par
        // wapas aa sakta tha.
        try {
            prefs.edit().remove("cameraName")
                .remove("cameraQuestion")
                .remove("attachQuestion").commit()
        } catch (ignored: Throwable) {
        }
        if (name.isNullOrBlank()) return
        // Camera ki URI anumati wapas lo: natija
        // aa gaya, ab use is file par koi haq nahi.
        try {
            revokeUriPermission(
                android.net.Uri.Builder()
                    .scheme("content")
                    .authority(packageName + ".capture")
                    .appendPath(name)
                    .build(),
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (ignored: Throwable) {
        }
        val file = java.io.File(
            java.io.File(cacheDir, "attach"), name
        )
        if (resultCode != RESULT_OK) {
            try {
                file.delete()
            } catch (ignored: Throwable) {
            }
            return
        }
        if (!file.isFile || file.length() == 0L) {
            try {
                file.delete()
            } catch (ignored: Throwable) {
            }
            paintAttach(
                "__jennaNote",
                "arre, photo bani nahi \uD83D\uDE48 " +
                    "ek baar phir try karo na"
            )
            return
        }
        val uri = android.net.Uri.fromFile(file)
        scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) {
                    encodeAttachPhoto(uri)
                }
                try {
                    file.delete()
                } catch (ignored: Throwable) {
                }
                if (encoded == null) {
                    paintAttach(
                        "__jennaNote",
                        "yeh photo padh nahi payi \uD83D\uDE48 " +
                            "ek baar phir try karo na"
                    )
                    return@launch
                }
                val ask = question?.takeIf { it.isNotBlank() }
                    ?: "Is photo me kya hai?"
                paintAttach(
                    "__jennaAttach",
                    JSONObject()
                        .put("kind", "photo")
                        .put("text", ask)
                        .put("thumb", encoded.second)
                        .toString()
                )
                synchronized(this@JennaActivity) {
                    sendLockedInternal(ask, encoded.first)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                CrashRecorder.record(
                    this@JennaActivity, "JennaCamera", error
                )
                paintAttach(
                    "__jennaNote",
                    "arre, bhejte-bhejte atak gaya " +
                        "\uD83D\uDE48 ek baar phir try karo na"
                )
            } finally {
                // Encode fail ho ya screen band hone par
                // kaam cancel ho — camera wali photo file
                // cache me padi nahi rahegi. Prefs wala
                // naam pehle hi saaf ho chuka hai, isliye
                // bachi file kabhi saaf bhi nahi hoti thi.
                try {
                    file.delete()
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    /**
     * Picker se wapas: chuni photo/file taiyaar karke
     * pending sawaal ke saath dimag ko. Band kar de toh
     * chup — sawaal composer me hi rehta hai. Taiyaar na
     * ho paye toh imaandar line, nakli jawab kabhi nahi.
     */
    private fun handleAttachResult(
        photo: Boolean, resultCode: Int, data: Intent?
    ) {
        attachInFlight = false
        // Process mar gaya ho toh sawaal prefs se wapas.
        val prefs = getSharedPreferences("attach", MODE_PRIVATE)
        val question = pendingAttachQuestion
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString("attachQuestion", null)
                ?.takeIf { it.isNotBlank() }
        pendingAttachQuestion = null
        // §445: safai bhi pakki (camera wala niyam).
        try {
            prefs.edit().remove("attachQuestion").commit()
        } catch (ignored: Throwable) {
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri == null) {
            paintAttach(
                "__jennaNote",
                "arre, kuch chuna hi nahi gaya \uD83D\uDE48 " +
                    "ek baar phir try karo na"
            )
            return
        }
        scope.launch {
            try {
                if (photo) {
                    val encoded = withContext(Dispatchers.IO) {
                        encodeAttachPhoto(uri)
                    }
                    if (encoded == null) {
                        paintAttach(
                            "__jennaNote",
                            "yeh photo padh nahi payi \uD83D\uDE48 " +
                                "dusri photo bhej kar dekho na"
                        )
                        return@launch
                    }
                    val ask = question?.takeIf { it.isNotBlank() }
                        ?: "Is photo me kya hai?"
                    paintAttach(
                        "__jennaAttach",
                        JSONObject()
                            .put("kind", "photo")
                            .put("text", ask)
                            .put("thumb", encoded.second)
                            .toString()
                    )
                    synchronized(this@JennaActivity) {
                        sendLockedInternal(ask, encoded.first)
                    }
                } else {
                    val prepared = withContext(Dispatchers.IO) {
                        readAttachTextFile(uri)
                    }
                    if (prepared == null) {
                        paintAttach(
                            "__jennaNote",
                            "yeh file padh nahi payi \uD83D\uDE48 " +
                                "PDF/photo wali file ka text yaha " +
                                "nahi nikalta — text file (txt, " +
                                "md, json, csv, log, code) bhejo, " +
                                "ya photo wala raasta lo"
                        )
                        return@launch
                    }
                    val ask = question?.takeIf { it.isNotBlank() }
                        ?: "Is file me kya hai, samjhao"
                    paintAttach(
                        "__jennaAttach",
                        JSONObject()
                            .put("kind", "file")
                            .put("text", ask)
                            .put("name", prepared.first)
                            .toString()
                    )
                    synchronized(this@JennaActivity) {
                        sendLockedInternal(
                            ask, null,
                            prepared.first, prepared.second
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                CrashRecorder.record(
                    this@JennaActivity, "JennaAttach", error
                )
                paintAttach(
                    "__jennaNote",
                    "arre, bhejte-bhejte atak gaya " +
                        "\uD83D\uDE48 ek baar phir try karo na"
                )
            }
        }
    }

    /**
     * Chuni tasveer chhoti karke (adhiktam 1280 kinara,
     * JPEG, EXIF ghumav seedha) base64 + chat bulbule ke
     * liye chhota thumbnail. Purani ChatActivity wala hi
     * parakha raasta. Badi photo poori memory me nahi aati.
     */
    private fun encodeAttachPhoto(
        uri: android.net.Uri
    ): Pair<String, String>? {
        var decodedOrNull: android.graphics.Bitmap? = null
        var rotation = 0f
        fun exifRotation(stream: java.io.InputStream): Float {
            val exif = android.media.ExifInterface(stream)
            return when (
                exif.getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL
                )
            ) {
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }
        fun rotationFromFreshStream(): Float = try {
            contentResolver.openInputStream(uri)
                ?.use { stream -> exifRotation(stream) } ?: 0f
        } catch (ignored: Throwable) {
            0f
        }
        fun sampleFor(
            bounds: android.graphics.BitmapFactory.Options
        ): Int {
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1280 ||
                bounds.outHeight / (sample * 2) >= 1280
            ) {
                sample *= 2
            }
            return sample
        }
        // Ek hi file descriptor: bounds/decode/EXIF
        // teeno padhai channel rewind karke — pehle
        // har padhai par naya openInputStream khulta
        // tha (provider round-trip x3). Seek na ho
        // (pipe wala provider) toh neeche purana
        // teen-open wala raasta waisa hi chalega.
        // Stream/channel alag se band nahi karte:
        // pfd.use() hi asal fd band karega.
        try {
            contentResolver.openFileDescriptor(uri, "r")
                ?.use { pfd ->
                    val channel = java.io.FileInputStream(
                        pfd.fileDescriptor
                    ).channel
                    val stream = java.nio.channels.Channels
                        .newInputStream(channel)
                    val bounds =
                        android.graphics.BitmapFactory
                            .Options().apply {
                                inJustDecodeBounds = true
                            }
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, bounds)
                    if (bounds.outWidth <= 0 ||
                        bounds.outHeight <= 0
                    ) {
                        return null
                    }
                    val options =
                        android.graphics.BitmapFactory
                            .Options().apply {
                                inSampleSize = sampleFor(bounds)
                            }
                    channel.position(0)
                    decodedOrNull = android.graphics
                        .BitmapFactory.decodeStream(
                            stream, null, options
                        )
                    if (decodedOrNull == null) return null
                    rotation = try {
                        channel.position(0)
                        exifRotation(stream)
                    } catch (ignored: Throwable) {
                        rotationFromFreshStream()
                    }
                }
        } catch (ignored: Exception) {
            // Open/seek fail — decodedOrNull khaali
            // rahe toh purana raasta chalega.
        }
        if (decodedOrNull == null) {
            val bounds = android.graphics.BitmapFactory
                .Options().apply {
                    inJustDecodeBounds = true
                }
            contentResolver.openInputStream(uri)
                ?.use { stream ->
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, bounds)
                } ?: return null
            if (bounds.outWidth <= 0 ||
                bounds.outHeight <= 0
            ) {
                return null
            }
            val options = android.graphics.BitmapFactory
                .Options().apply {
                    inSampleSize = sampleFor(bounds)
                }
            decodedOrNull = contentResolver
                .openInputStream(uri)?.use { stream ->
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, options)
                } ?: return null
            rotation = rotationFromFreshStream()
        }
        var bitmap = decodedOrNull ?: return null
        try {
            try {
                if (rotation != 0f) {
                    val matrix = android.graphics.Matrix()
                        .apply { postRotate(rotation) }
                    val rotated = android.graphics.Bitmap
                        .createBitmap(
                            bitmap, 0, 0, bitmap.width,
                            bitmap.height, matrix, true
                        )
                    if (rotated !== bitmap) {
                        bitmap.recycle()
                        bitmap = rotated
                    }
                }
            } catch (ignored: Throwable) {
            }
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest > 1280) {
                val scale = 1280f / longest
                val scaled = android.graphics.Bitmap
                    .createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt()
                            .coerceAtLeast(1),
                        (bitmap.height * scale).toInt()
                            .coerceAtLeast(1),
                        true
                    )
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }
            var quality = 82
            var bytes: ByteArray
            do {
                val out = java.io.ByteArrayOutputStream()
                bitmap.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG,
                    quality, out
                )
                bytes = out.toByteArray()
                quality -= 18
            } while (bytes.size > 1_500_000 && quality >= 40)
            if (bytes.isEmpty()) return null
            // Bulbule wala thumbnail: chhota, taaki page ko
            // bada base64 na bhejna pade.
            val thumbLongest = maxOf(bitmap.width, bitmap.height)
            val thumbScale = if (thumbLongest > 320) {
                320f / thumbLongest
            } else {
                1f
            }
            val thumbBitmap = if (thumbScale < 1f) {
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * thumbScale).toInt()
                        .coerceAtLeast(1),
                    (bitmap.height * thumbScale).toInt()
                        .coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            val thumbOut = java.io.ByteArrayOutputStream()
            thumbBitmap.compress(
                android.graphics.Bitmap.CompressFormat.JPEG,
                60, thumbOut
            )
            if (thumbBitmap !== bitmap) thumbBitmap.recycle()
            return android.util.Base64.encodeToString(
                bytes, android.util.Base64.NO_WRAP
            ) to android.util.Base64.encodeToString(
                thumbOut.toByteArray(),
                android.util.Base64.NO_WRAP
            )
        } finally {
            try {
                bitmap.recycle()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Chuni file padho — sirf text wali. Binary/PDF par
     * null (imaandar mana upar banta hai). Seema: 512 KB
     * padhna, 30,000 akshar bhejna, kata hua saaf likha.
     */
    private fun readAttachTextFile(
        uri: android.net.Uri
    ): Pair<String, String>? {
        var name = "file"
        try {
            contentResolver.query(
                uri,
                arrayOf(
                    android.provider.OpenableColumns.DISPLAY_NAME
                ),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                        ?.let { name = it.take(80) }
                }
            }
        } catch (ignored: Throwable) {
        }
        val bytes = contentResolver.openInputStream(uri)?.use {
            stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            var total = 0
            while (total <= 512_000) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                total += read
            }
            out.toByteArray()
        } ?: return null
        if (bytes.isEmpty()) return null
        val probe = bytes.copyOf(minOf(bytes.size, 8192))
        var control = 0
        for (byte in probe) {
            val value = byte.toInt() and 0xFF
            if (value == 0) return null
            if (value < 9 || (value in 14..31)) control++
        }
        if (control > probe.size / 20) return null
        val decoded = String(bytes, Charsets.UTF_8)
        val text = if (decoded.length > 30_000) {
            decoded.take(30_000) +
                "\n\n[File lambi thi — aage ka hissa kata gaya hai.]"
        } else {
            decoded
        }
        if (text.isBlank()) return null
        return name to text
    }

    /**
     * Natija: turn ki pehchan (>0) jab turn chal pada,
     * -1 jab send held ho gaya, -2 jab send gaya hi
     * nahi (khaali/destroyed screen), -3 jab message
     * hadd se lamba hai, -4 jab held kataar bhari hai.
     * -3/-4 par page composer ka text wapas rakhta hai.
     */
    private fun sendLockedInternal(
        text: String?,
        imageBase64: String?,
        attachmentName: String? = null,
        attachmentText: String? = null
    ): Long {
        run {
            // Mari screen ka atka bridge/async send nayi
            // screen ki awaaz band ya haalat kharab nahi
            // karega.
            if (isDestroyed) return -2L
            val clean = text?.trim().orEmpty()
            if (clean.isEmpty()) return -2L
            // Lambai jaanch sabse pehle: pehle woh held
            // kataar, pehchan-badlav aur chalte turn ke
            // cancel ke baad hoti thi — lamba message
            // chalta jawab kaat deta, held kataar me
            // phans sakta tha, aur composer khaali ho
            // jane se likha text kho jata tha.
            if (clean.length > MAX_MESSAGE_CHARS) {
                paintAttach(
                    "__jennaNote",
                    "Message bahut lamba hai — chhota karke bhejo, " +
                        "phir pura jawab dungi."
                )
                return -3L
            }
            // Bheja gaya text hi composer draft tha toh
            // snapshot saaf — bheja draft reload par
            // wapas nahi aayega. Wake/chip wala send
            // composer ke alag likhe draft ko nahi
            // mitayega (text alag hai).
            synchronized(this@JennaActivity) {
                if (composerDraftText?.trim() == clean) {
                    composerDraftText = null
                    composerDraftSelStart = 0
                    composerDraftSelEnd = 0
                    composerDraftFocused = false
                }
            }
            // Aakhri jaal: tala laga ho toh send yahi atka
            // rahega, PIN khulte hi jayega. Attach taiyaar
            // hote-hote ya screen frame aate-aate tala lag
            // jaye toh bhi tala ke peeche kuch nahi jayega.
            // Clear chat chalte waqt bhi send held rahega —
            // clear khatm hote hi deliverHeldSend bhejega,
            // warna naya message mitne wali kataar me jata.
            if (AppLock.isLocked(this@JennaActivity) ||
                clearChatInFlight
            ) {
                // Kataar seema-band: tala/clear ke peeche
                // bina-seema send (photo samet) memory
                // phula sakte the. Bhari kataar par
                // imaandar note, message gaya nahi.
                val queued = synchronized(this@JennaActivity) {
                    var approx = clean.length +
                        (imageBase64?.length ?: 0) +
                        (attachmentText?.length ?: 0)
                    for (held in pendingHeldSends) {
                        approx += held.text.length +
                            (held.imageBase64?.length ?: 0) +
                            (held.attachmentText?.length ?: 0)
                    }
                    if (pendingHeldSends.size >=
                        MAX_HELD_SENDS ||
                        approx > MAX_HELD_CHARS
                    ) {
                        false
                    } else {
                        pendingHeldSends.add(
                            HeldSend(
                                clean, imageBase64,
                                attachmentName, attachmentText
                            )
                        )
                        true
                    }
                }
                if (!queued) {
                    paintAttach(
                        "__jennaNote",
                        "arre, bahut saare message atke hue " +
                            "hain \uD83D\uDE48 yeh wala abhi " +
                            "nahi gaya — thodi der baad phir " +
                            "bhejna na"
                    )
                    return -4L
                }
                return -1L
            }
            // User ne abhi baat ki — Jenna ka pehle-message
            // iske turant baad nahi jayega.
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.lastUserChatAt =
                    System.currentTimeMillis()
            } catch (ignored: Throwable) {
            }
            val generation = turnGeneration.incrementAndGet()
            // §492: wake se aaya turn pehchano — uska
            // jawab awaaz me jayega. Nishan ek baar ka
            // hai, agla aam chat turn use nahi lega.
            if (android.os.SystemClock.elapsedRealtime() <=
                wakeSpeakArmedUntilMs
            ) {
                wakeSpeakGeneration = generation
                wakeSpeakArmedUntilMs = 0L
            }
            // Naya turn: purane turn ki renderer-death
            // haalat aur atka aakhri jawab saaf — woh
            // naye turn ke jawab ko nahi rokega aur
            // purana jawab naye ke neeche nahi ghusega.
            synchronized(this@JennaActivity) {
                rendererDiedTurnGeneration = -1L
                pendingTurnFinalGeneration = -1L
                pendingTurnFinalText = null
                pendingTurnFinalDecidedGeneration = -1L
                // Naya turn: purana aadha bulbula saaf,
                // is turn ka snapshot khaali se shuru.
                streamSnapshotGeneration = generation
                streamSnapshotText.setLength(0)
            }
            turnJob?.cancel()
            // Naya message = purani awaaz band, baat kat-ti nahi.
            try { VoiceEngine.stop() } catch (ignored: Throwable) {}
            turnJob = scope.launch {
                var ownReply: String? = null
                try {
                    val app = AssistantApp.from(this@JennaActivity)
                    val streamed = StringBuilder()
                    var lastPaintAt = 0L
                    var lastPaintedLen = -1
                    // Baaki sab darwazon (cron/Telegram/gateway)
                    // par turn ki samay-seema hai, chat par nahi
                    // thi — atka server "Soch rahi hu" hamesha
                    // latka sakta tha. 20 minute par imaandar ruk.
                    val reply = withTimeoutOrNull(TURN_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            app.agent.reply(
                                clean,
                                imageBase64 = imageBase64,
                                attachmentName = attachmentName,
                                attachmentText = attachmentText,
                                onStatus = { status ->
                                    jsCall("__jennaStatus", status, generation)
                                }
                            ) { piece ->
                                synchronized(streamed) { streamed.append(piece) }
                                // Native snapshot har delta par
                                // taaza (paint throttle se alag):
                                // renderer agle paint se pehle
                                // mare toh bhi aakhri tukda
                                // snapshot me hai. Pehchan na
                                // mile (naya send/clear-chat/
                                // turn-khatam snapshot saaf kar
                                // chuka) toh purana tukda naye
                                // snapshot me nahi ghusega —
                                // mita chat wapas nahi aayega.
                                synchronized(this@JennaActivity) {
                                    if (streamSnapshotGeneration ==
                                        generation
                                    ) {
                                        val room = MAX_PAINT_CHARS -
                                            streamSnapshotText.length
                                        if (room > 0) {
                                            if (piece.length <= room) {
                                                streamSnapshotText
                                                    .append(piece)
                                            } else {
                                                streamSnapshotText.append(
                                                    piece, 0, room
                                                )
                                            }
                                        }
                                    }
                                }
                                // Paint ka kharcha lambai ke
                                // saath: pehle har 90ms poora
                                // jawab copy + quote + DOM
                                // paint hota tha (lamba jawab =
                                // chaukor kharcha, 8M seema par
                                // MB copy sirf 100k dikhane ko).
                                // Ab copy seema-band, lambai na
                                // badli ho toh paint hi nahi,
                                // aur antar lambai ke saath
                                // badhta hai (90-600ms). Dikhne
                                // wala text ek akshar nahi
                                // badla — seema se ek zyada
                                // akshar isliye taaki jsCall ka
                                // kata-note waisa hi lage.
                                val totalLen = synchronized(streamed) {
                                    streamed.length
                                }
                                val now = System.currentTimeMillis()
                                val paintGap = maxOf(
                                    90L,
                                    minOf(600L, totalLen / 200L)
                                )
                                if (totalLen != lastPaintedLen &&
                                    now - lastPaintAt >= paintGap
                                ) {
                                    lastPaintAt = now
                                    lastPaintedLen = totalLen
                                    val snapshot = synchronized(streamed) {
                                        streamed.substring(
                                            0,
                                            minOf(
                                                streamed.length,
                                                MAX_PAINT_CHARS + 1
                                            )
                                        )
                                    }
                                    if (snapshot.isNotBlank()) {
                                        jsCall("__jennaDelta", snapshot, generation)
                                        // Renderer is turn me
                                        // mara tha aur taaza
                                        // page par bulbula abhi
                                        // restore nahi hua toh
                                        // yahi se koshish —
                                        // delta akela taaza
                                        // page par bulbula
                                        // nahi bana sakta.
                                        if (rendererDiedTurnGeneration ==
                                            generation
                                        ) {
                                            deliverStreamRestore()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    ownReply = reply
                    if (reply == null) {
                        // Aadha jawab bhi wahi aakhri jaal se
                        // guzre — lecture/mood-tag timeout par
                        // bubble me pakka na reh jaye.
                        val partial = JennaPersona.tidyReply(
                            synchronized(streamed) {
                                streamed.toString()
                            }.trim(),
                            JennaPersona.isCasualAsk(clean),
                            clean
                        )
                        deliverTurnDone(
                            if (partial.isBlank()) {
                                "Jawab me bahut der ho gayi, isliye " +
                                    "ruk gayi. Dobara bolo, phir " +
                                    "try karti hu."
                            } else {
                                partial + "\n\n(Jawab me bahut der " +
                                    "ho gayi, isliye yahi ruk gayi. " +
                                    "\u2018Aage badho\u2019 bolo toh " +
                                    "wahi se jaari karungi.)"
                            },
                            generation
                        )
                        return@launch
                    }
                    deliverTurnDone(reply, generation)
                    try {
                        if (generation == turnGeneration.get() &&
                            resumed &&
                            !AppLock.isLocked(
                                this@JennaActivity
                            ) && (app.settings.voiceReply ||
                                generation ==
                                wakeSpeakGeneration)
                        ) {
                            VoiceEngine.speak(this@JennaActivity, reply)
                            // Avatar ke honth awaaz jitni der
                            // hilein — mismatch nahi.
                            jsCall(
                                "__jennaSpeaking",
                                VoiceEngine.estimateSpeakMs(reply)
                                    .toString(),
                                generation
                            )
                            jsCall(
                                "__jennaMood",
                                app.settings.jennaMood,
                                generation
                            )
                        }
                    } catch (ignored: Throwable) {
                    }
                } catch (error: CancellationException) {
                    // Naya message aane par purana turn chup rahega —
                    // "(roka gaya)" naye turn ki kataar hata deta tha.
                    deliverTurnDone("(roka gaya)", generation)
                } catch (error: Throwable) {
                    // Asal wajah record me rehti hai (agle
                    // khulne par crash note), par chat me
                    // galti bhi Jenna ki boli me — HTTP code
                    // ya angrezi network line kabhi nahi.
                    CrashRecorder.record(this@JennaActivity, "JennaBridge.send", error)
                    // Wajah ke hisaab se alag saaf line
                    // (JennaPersona.errorLine) — galat key,
                    // model na milna, server gadbad, net,
                    // bheed sab alag; wahi ek line dohraai
                    // nahi jayegi (screenshot 2026-12-15).
                    val line = JennaPersona.errorLine(error.message)
                    deliverTurnDone(line, generation)
                } finally {
                    // Apne turn ke DB bulbule pehle se paint
                    // hain — unki pehchan rakho taaki sync
                    // unhe dohra na paint kare. Nishan yaha
                    // aage NAHI badhega: turn ke beech aaya
                    // peeche wala bulbula (cron/pehle-message)
                    // bhi in kataaron me hota hai aur nishan
                    // badhane se woh hamesha ke liye chhoot
                    // jata tha. Nishan sync hi badhayega, paint
                    // ke jawab ke baad.
                    // Renderer is turn ke chalte mara tha aur
                    // pehchan ab bhi wahi hai: apni kataarein
                    // "paint ho chuki" darj NAHI hongi —
                    // taaza page par woh history/sync se
                    // paint hongi. Naya message aa chuka ho
                    // toh purani darj wali raah hi chalegi,
                    // warna roka jawab naye ke neeche ghusta.
                    val rendererDiedThisTurn =
                        rendererDiedTurnGeneration == generation &&
                            generation == turnGeneration.get()
                    var ownAssistantRowFound = false
                    try {
                        // Pehchan badal chuki ho (naya message
                        // aa gaya) tab bhi is turn ke bulbule
                        // darj honge: pehle yeh jaanch roke
                        // gaye turn ko chhod deti thi aur sync
                        // uska user bulbula + aadha jawab naye
                        // jawab ke neeche dohra paint kar deta
                        // tha. Roka gaya turn cancel haalat me
                        // hota hai, isliye DB padhai
                        // NonCancellable me — warna withContext
                        // turant CancellationException deta aur
                        // pehchan kabhi darj hi nahi hoti.
                        val app = AssistantApp.from(
                            this@JennaActivity
                        )
                        val rows = withContext(
                            NonCancellable + Dispatchers.IO
                        ) {
                            app.sessions.messagesAfter(
                                app.sessions
                                    .currentSessionId(),
                                lastPaintedMessageId, 200
                            )
                        }
                        val storedUser =
                            SecretGuard.scrub(clean)
                        val alreadyMarked =
                            synchronized(this@JennaActivity) {
                                ownPaintedRowIds.toSet()
                            }
                        // Ek jaisi kataar do turn ki ho sakti
                        // hai (wahi message dobara bheja) —
                        // jo kataar pehle se darj nahi hai,
                        // unme aakhri wali is turn ki hai.
                        // Dono turn aise hi ek-ek kataar darj
                        // karte hain, koi dohra nahi bachta.
                        var ownUserId = -1L
                        var ownAssistantId = -1L
                        for (row in rows) {
                            if (row.id in alreadyMarked) {
                                continue
                            }
                            if (row.role == "user" &&
                                (row.content == storedUser ||
                                    row.content.startsWith(
                                        storedUser +
                                            "\n[Tasveer"
                                    ) ||
                                    row.content.startsWith(
                                        storedUser +
                                            "\n[File"
                                    ))
                            ) {
                                ownUserId = row.id
                            }
                        }
                        for (row in rows) {
                            if (row.id in alreadyMarked) {
                                continue
                            }
                            // Jawab wali kataar apne user
                            // bulbule ke baad ki hi hogi —
                            // pehle ki ek-jaisi kataar kisi
                            // aur turn ki hai, use darj
                            // karke uska bulbula nahi rokna.
                            if (ownUserId > 0L &&
                                row.id <= ownUserId
                            ) {
                                continue
                            }
                            if (row.role == "assistant" &&
                                ((ownReply != null &&
                                    row.content == ownReply) ||
                                    "[Jawab beech me ruk" in
                                        row.content ||
                                    "[Pichla turn beech me ruk" in
                                        row.content)
                            ) {
                                ownAssistantId = row.id
                            }
                        }
                        ownAssistantRowFound = ownAssistantId > 0L
                        if (rendererDiedThisTurn &&
                            !ownAssistantRowFound
                        ) {
                            // History paint jawab wali kataar
                            // pehle hi paint karke nishan uske
                            // aage badha chuki ho sakti hai —
                            // tab upar wali kataar-suchi me
                            // woh milegi hi nahi. Taaza
                            // kataaron me apne user bulbule
                            // ke baad jawab dhundho; mil jaye
                            // toh pending text paint nahi
                            // hoga, warna dohra bulbula banta.
                            val recent = withContext(
                                NonCancellable + Dispatchers.IO
                            ) {
                                app.sessions.recentMessages(
                                    app.sessions
                                        .currentSessionId(),
                                    50
                                )
                            }
                            var lastOwnUserId = -1L
                            for (row in recent) {
                                if (row.role == "user" &&
                                    (row.content == storedUser ||
                                        row.content.startsWith(
                                            storedUser +
                                                "\n[Tasveer"
                                        ) ||
                                        row.content.startsWith(
                                            storedUser +
                                                "\n[File"
                                        ))
                                ) {
                                    lastOwnUserId = row.id
                                }
                            }
                            for (row in recent) {
                                if (row.id <= lastOwnUserId) {
                                    continue
                                }
                                if (row.role == "assistant" &&
                                    ((ownReply != null &&
                                        row.content == ownReply) ||
                                        "[Jawab beech me ruk" in
                                        row.content ||
                                        "[Pichla turn beech me ruk" in
                                        row.content)
                                ) {
                                    ownAssistantRowFound = true
                                }
                            }
                        }
                        if (!rendererDiedThisTurn) {
                            synchronized(this@JennaActivity) {
                                if (ownUserId > 0L) {
                                    ownPaintedRowIds.add(ownUserId)
                                }
                                if (ownAssistantId > 0L) {
                                    ownPaintedRowIds.add(
                                        ownAssistantId
                                    )
                                }
                            }
                        }
                    } catch (ignored: Throwable) {
                    }
                    // Pending aakhri jawab ka faisla: DB
                    // kataar hai toh wahi paint hogi
                    // (history/sync), pending saaf. Kataar
                    // nahi hai toh pending text ack ke saath
                    // paint hoga — faisla nishan lagne ke
                    // baad hi, history se daud nahi hogi.
                    if (rendererDiedThisTurn &&
                        !ownAssistantRowFound
                    ) {
                        synchronized(this@JennaActivity) {
                            if (pendingTurnFinalGeneration ==
                                generation
                            ) {
                                pendingTurnFinalDecidedGeneration =
                                    generation
                            }
                        }
                    } else {
                        clearPendingTurnFinal(generation)
                    }
                    // Turn khatm: aadha bulbula snapshot
                    // saaf, pura jawab apne raaste paint
                    // hoga. Naya turn shuru ho chuka ho toh
                    // uska snapshot haath nahi lagega.
                    synchronized(this@JennaActivity) {
                        if (streamSnapshotGeneration ==
                            generation
                        ) {
                            streamSnapshotGeneration = -1L
                            streamSnapshotText.setLength(0)
                        }
                    }
                    // Apna job pehle saaf, phir sync — warna
                    // sync "turn chal raha hai" dekh kar ruk
                    // jata tha aur peeche wale bulbule agle
                    // poll tak atke rehte the. Naya turn aa
                    // chuka ho (pehchan badal gayi) toh uska
                    // job haath nahi lagega.
                    synchronized(this@JennaActivity) {
                        if (generation == turnGeneration.get()) {
                            turnJob = null
                        }
                    }
                    syncChatFromDb()
                    deliverPendingTurnFinal()
                    // Held kataar: yahi turn kataar wala tha,
                    // ya kataar chal rahi thi aur yeh sabse
                    // taaza turn khatm hua (beech me user ka
                    // naya message kataar wale ko kaat gaya
                    // tha) — ab agli held bhejo, warna woh
                    // hamesha atki reh jati.
                    try {
                        // -2 = held turn abhi chal raha hai,
                        // uski asal pehchan lagni baaki hai;
                        // yahi sabse taaza turn hai toh
                        // kataar yahi se aage badhegi.
                        val chainNext = synchronized(
                            this@JennaActivity
                        ) {
                            val chain = heldChainGeneration
                            if (chain != -1L &&
                                (chain == generation ||
                                    generation ==
                                    turnGeneration.get())
                            ) {
                                heldChainGeneration = -1L
                                true
                            } else {
                                false
                            }
                        }
                        if (chainNext) deliverHeldSend()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            return generation
        }
    }

    companion object {
        // Ek message ki seema: isse lamba paste model kharcha aur
        // yaad dono phula deta hai; imaandar wajah ke saath mana.
        private const val MAX_MESSAGE_CHARS = 20_000
        // Held kataar ki seema: 10 send, kul ~8 MB.
        private const val MAX_HELD_SENDS = 10
        private const val MAX_HELD_CHARS = 8 * 1024 * 1024
        private const val MAX_PAINT_CHARS = 100_000
        private const val ASYNC_CHUNK_CHARS = 262144
        // Page ke async-callback token ka aakar.
        private val ASYNC_TOKEN =
            Regex("[A-Za-z0-9_-]{1,64}")
        // Chat turn ki seema: baaki darwaze 10 minute par
        // rukte hain; saamne baithe user ke liye 20 minute.
        private const val TURN_TIMEOUT_MS = 20 * 60_000L
        private const val REQUEST_SPEECH = 93
        private const val REQUEST_CALL_MIC = 94
        private const val REQUEST_SCREEN = 94
        private const val REQUEST_ATTACH_PHOTO = 95
        private const val REQUEST_ATTACH_FILE = 96
        private const val REQUEST_ATTACH_CAMERA = 97
        // Powers page se badle ja sakne wale asal power naam
        // (PowersActivity wali hi suchi). Page iske bahar ka
        // naam bheje toh kuch nahi badlega.
        private val KNOWN_POWERS = setOf(
            "file", "web", "memory", "cron",
            "photo", "voice", "terminal", "skills"
        )

        // Peeche wala kadam: "1" = kuch band hua ya lock khula
        // hai (app saamne rahe), "0" = kuch khula nahi tha.
        private const val BACK_JS =
            "(function(){try{" +
                "if((window.__jennaLockBack&&window.__jennaLockBack())||document.querySelector('.lockoverlay.open'))return '1';" +
                "var menus=document.querySelectorAll(" +
                "'.menu.open,.attachmenu.open,.photopick.open');" +
                "if(menus.length){menus.forEach(function(m){" +
                "m.classList.remove('open');" +
                "m.setAttribute('aria-hidden','true');});return '1';}" +
                "var els=document.querySelectorAll(" +
                "'.searchpage.open,.libviewer.open,.spaceoverlay.open," +
                ".spacepage.open,.settings.open,.powers.open," +
                ".voicepage.open,.memorypage.open,.connectorspage.open," +
                ".skillspage.open,.accountpage.open,.feedpage.open," +
                ".emailpage.open,.notifpage.open," +
                ".blankpage.open');" +
                "if(!els.length)return '0';" +
                "var el=els[els.length-1];" +
                "el.classList.remove('open');" +
                "el.setAttribute('aria-hidden','true');" +
                "if(el.classList.contains('feedpage')||" +
                "el.classList.contains('blankpage')){" +
                "document.querySelectorAll('.bottomtab').forEach(" +
                "function(t){t.classList.toggle('selected'," +
                "t.getAttribute('data-tab')==='main');});}" +
                "return '1';}catch(e){return '0';}})()"
    }
}
