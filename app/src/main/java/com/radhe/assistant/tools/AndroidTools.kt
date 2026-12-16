package com.radhe.assistant.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.UrlGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phone ke auzaar — jaankari padhna bina anumati, phone par
 * dikhne wala kaam (app/link kholna, clipboard badalna)
 * anumati ke saath. Koi chhupa kaam nahi: jo hoga user ko
 * dikhega ya uski haan se hoga.
 */
class DeviceInfoTool(private val context: Context) : Tool {
    override val name = "device_info"
    override val description =
        "Phone ki jaankari: model, Android version, battery, samay. " +
            "Samay/tareekh puchha jaye toh yahi chalao, andaza mat lagao."

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.IO) {
        try {
            val battery = try {
                val intent = context.registerReceiver(
                    null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                )
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                if (level >= 0 && scale > 0) {
                    "${level * 100 / scale}%" + if (charging) " (charge ho raha hai)" else ""
                } else {
                    "pata nahi"
                }
            } catch (ignored: Throwable) {
                "pata nahi"
            }
            val now = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale("hi", "IN"))
                .format(Date())
            buildString {
                append("Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
                append("Android: ").append(Build.VERSION.RELEASE)
                append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
                append("Battery: ").append(battery).append('\n')
                append("Samay: ").append(now)
            }
        } catch (error: Throwable) {
            "Phone jaankari nahi mili: ${PromptFence.strip(error.message ?: error.javaClass.simpleName)}"
        }
    }
}

class OpenUrlTool(private val context: Context) : Tool {
    override val name = "open_url"
    override val description =
        "Phone ke browser me ek link kholo. Sirf http/https."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"," +
            "\"description\":\"Kholne wala link\"}},\"required\":[\"url\"]}"
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val url = ToolArgs.string(ToolArgs.parse(argsJson), "url").trim()
        val parsed = UrlGuard.parseHttp(url)
        return if (url.length > 2048 || parsed == null ||
            UrlGuard.isObfuscatedNumericHost(parsed.host.orEmpty())
        ) {
            // Uljha ank-pata (0x7f000001) browser_open me
            // band tha par yaha khul jata tha — dabbe me
            // ek manzil, asal me local pata.
            "Browser me link kholna hai (sahi http/https pata nahi lagta):\n\n" +
                url.take(2048)
        } else {
            "Browser me link kholna hai:\n\n" + url +
                if (UrlGuard.isLiteralPrivateHost(
                        parsed.host.orEmpty()
                    )
                ) {
                    "\n\nYeh LOCAL / ghar ke network ka pata hai."
                } else {
                    ""
                }
        }
    }

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.Main) {
        val url = ToolArgs.string(ToolArgs.parse(argsJson), "url").trim()
        // Host lazmi, userinfo wala jaal mana, seema-band —
        // dabbe me jo dikha wahi khulega.
        val parsed = UrlGuard.parseHttp(url)
        if (url.length > 2048 || parsed == null ||
            UrlGuard.isObfuscatedNumericHost(parsed.host.orEmpty())
        ) {
            return@withContext "Sirf sahi http/https link khulega " +
                "(host ke saath, 2048 akshar seema)."
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "Link khol diya: ${PromptFence.strip(url)}"
        } catch (error: Throwable) {
            "Link nahi khula: ${PromptFence.strip(error.message ?: error.javaClass.simpleName)}"
        }
    }
}

class OpenAppTool(private val context: Context) : Tool {
    override val name = "open_app"
    override val description =
        "Phone par laga koi app naam se kholo, jaise WhatsApp, YouTube, Camera."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"," +
            "\"description\":\"App ka naam\"}},\"required\":[\"name\"]}"
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    // Dabbe me jo app dikha, wahi khulega: summary asal
    // mila hua app (naam + package) pin kar deta hai, run
    // usi ko kholta hai. Pehle dabbe me sirf maanga gaya
    // naam dikhta tha aur peeche pehla milta-julta app
    // khul jata tha — "Pay" ki haan par koi bhi app.
    @Volatile private var approvedFor: String? = null
    @Volatile private var approvedPackage: String? = null
    @Volatile private var approvedLabel: String? = null

    private fun resolveApp(wanted: String): Pair<String, String>? {
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = manager.queryIntentActivities(launcher, 0)
        val match = apps.firstOrNull {
            it.loadLabel(manager).toString().equals(wanted, ignoreCase = true)
        } ?: apps.firstOrNull {
            it.loadLabel(manager).toString().contains(wanted, ignoreCase = true)
        } ?: return null
        return match.loadLabel(manager).toString() to match.activityInfo.packageName
    }

    override fun approvalSummary(argsJson: String): String {
        val wanted = ToolArgs.string(ToolArgs.parse(argsJson), "name").trim()
        val shown = if (wanted.length > 200) wanted.take(200) + "…" else wanted
        val resolved = try {
            if (wanted.isBlank()) null else resolveApp(wanted)
        } catch (ignored: Throwable) {
            null
        }
        approvedFor = wanted
        approvedPackage = resolved?.second
        approvedLabel = resolved?.first
        return if (resolved == null) {
            "App kholna hai: $shown\n(Is naam ka app phone par nahi mila — kuch nahi khulega)"
        } else {
            "App kholna hai: ${resolved.first}\nPackage: ${resolved.second}" +
                if (resolved.first.equals(wanted, ignoreCase = true)) ""
                else "\n(\"$shown\" se yahi app mila hai)"
        }
    }

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.Main) {
        val wanted = ToolArgs.string(ToolArgs.parse(argsJson), "name").trim()
        if (wanted.isBlank()) return@withContext "name khaali hai — kaunsa app kholu?"
        try {
            // Dabba dikha tha toh pin wala hi khulega; dabba
            // bina chale (user ka auto mode) tabhi taaza khoj.
            val resolved = if (approvedFor == wanted) {
                val pkg = approvedPackage
                val lbl = approvedLabel
                approvedFor = null; approvedPackage = null; approvedLabel = null
                if (pkg == null || lbl == null) null else lbl to pkg
            } else {
                resolveApp(wanted)
            } ?: return@withContext "Is naam ka app phone par " +
                "nahi mila: ${PromptFence.strip(wanted)}"
            val (label, packageName) = resolved
            val launch = context.packageManager.getLaunchIntentForPackage(packageName)
                ?: return@withContext "App mila par khulne ka " +
                    "raasta nahi: ${PromptFence.strip(label)}"
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            // Label laga-hua app deta hai — nishan saaf.
            "App khol diya: ${PromptFence.strip(label)}"
        } catch (error: Throwable) {
            "App nahi khula: ${PromptFence.strip(error.message ?: error.javaClass.simpleName)}"
        }
    }
}

class ClipboardTool(private val context: Context) : Tool {
    override val name = "clipboard"
    override val description =
        "Phone ka clipboard padho ya uspar text rakho. " +
            "action: read ya write; write ke saath text do."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"action\":{\"type\":\"string\",\"enum\":[\"read\",\"write\"]}," +
            "\"text\":{\"type\":\"string\",\"description\":\"Write ke liye text\"}}," +
            "\"required\":[\"action\"]}"
    // Padhna bhi anumati se: clipboard me password jaisi cheez ho sakti hai.
    override val needsApproval = true

    // Padhna/likhna har baar alag — yaad wali haan nahi;
    // likhne wala poora text dabbe me dikhega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val action = ToolArgs.string(args, "action")
            .trim().lowercase()
        return if (action == "write") {
            val text = ToolArgs.string(args, "text")
            // Seema se bada text run() mana karta hai — dabbe
            // me lakhon akshar bhar kar screen nahi atkayenge.
            if (text.length > MAX_CLIP_CHARS) {
                "Clipboard text seema ($MAX_CLIP_CHARS akshar) " +
                    "se bada hai — haan dabane par bhi nahi " +
                    "rakha jayega. Shuruaat:\n\n" +
                    text.take(2_000)
            } else {
                "Clipboard par yeh text rakhna hai:\n\n" + text
            }
        } else {
            "Clipboard padhna hai (usme jo copy hai woh dikhega)"
        }
    }

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.Main) {
        val args = ToolArgs.parse(argsJson)
        val action = ToolArgs.string(args, "action").trim().lowercase()
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? ClipboardManager
                ?: return@withContext "Clipboard nahi mila"
            when (action) {
                "read" -> {
                    val text = clipboard.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (text.isNullOrEmpty()) {
                        "Clipboard khaali hai"
                    } else if (text.length > MAX_CLIP_CHARS) {
                        // Kata ho toh imaandar note — model
                        // aadhe text ko poora na samjhe.
                        "Clipboard (pehle $MAX_CLIP_CHARS akshar, " +
                            "kul ${text.length}): " +
                            text.take(MAX_CLIP_CHARS)
                    } else {
                        "Clipboard: " + text
                    }
                }
                "write" -> {
                    val text = ToolArgs.string(args, "text")
                    if (text.isEmpty()) return@withContext "text khaali hai — kya rakhu?"
                    if (text.length > MAX_CLIP_CHARS) {
                        return@withContext "Text hadd se lamba " +
                            "hai (seema $MAX_CLIP_CHARS akshar) — " +
                            "clipboard par nahi rakha."
                    }
                    clipboard.setPrimaryClip(ClipData.newPlainText("assistant", text))
                    "Clipboard par rakh diya (${text.length} akshar)"
                }
                else -> "action sirf read ya write hoga, mila: " +
                    PromptFence.strip(action)
            }
        } catch (error: Throwable) {
            "Clipboard kaam fail: ${PromptFence.strip(error.message ?: error.javaClass.simpleName)}"
        }
    }

    companion object {
        private const val MAX_CLIP_CHARS = 4_000
    }
}
