package com.radhe.assistant.mcp

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.RateBudget
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP server darwaza — dusri apps (ya computer ke tools, tunnel
 * se) is app ke auzaar MCP tareeke se chala sakti hain.
 * Gateway par POST /mcp, JSON-RPC 2.0, alag MCP token
 * (§382, pehle se band — Jobs se chalu hota hai), sirf
 * 127.0.0.1 (GatewayServer bandhta hai).
 *
 * Suraksha:
 * - Khatarnak tool par wahi anumati gate: chat screen khuli ho
 *   toh dabba, warna seedha mana — bina dekhe khatarnak kaam
 *   bahar se kabhi nahi.
 * - §383 allowlist: sirf read-only auzaar (web bina dabbe,
 *   baaki har call par dabba). Likhaai/screen/phone/model-
 *   kharcha/bahari mcp__/plugin__ tool yaha kabhi nahi.
 * - Natija seema-band; galti isError ke saath, app kabhi nahi girti.
 */
object McpServerEndpoint {

    // §383 ALLOWLIST (pehle denylist thi): naya tool bante
    // hi bahar khul jata tha — likhne/screen/phone/session/
    // cron-banane wale 27 mutating tool sirf ek anumati
    // dabbe ke peeche the, aur goal_list jaisi personal
    // suchi baad me haath se band karni padi thi. Ab sirf
    // neeche wale read-only auzaar bahar milte hain; naya/
    // naam-badla tool apne aap band (galti surakshit taraf).
    // Likhaai, mitana, screen, browser, clipboard, session
    // export/import, cron banana, model-kharcha, server/
    // plugin jodna, tool_search (band suchi ginata tha),
    // mcp_list/plugin_list/list_models (topology/provider
    // leak) — sab chat ke andar hi rahenge. Bahari
    // mcp__/plugin__ tool bhi kabhi nahi (ghumav rok).
    private val allowed = setOf(
        // Bina dabbe: sirf public web, personal data nahi.
        "web_search", "web_fetch",
        // Dabbe ke saath read-only: personal padhai par
        // har baar user ki haan, args dabbe me dikhte hain.
        "device_info", "shizuku_status",
        "list_files", "read_file", "search_files",
        "memory_search", "learning_search", "learning_list",
        "todo_list", "cron_list", "backup_list",
        "checkpoint_list", "usage_report",
        "skill_list", "skill_read"
    )
    private val ungated = setOf("web_search", "web_fetch")

    // §453: chalti tools/call ka job request-id se
    // bandha hai taaki notifications/cancelled sirf
    // wahi call roke. Pehle bina-id wala har message
    // nigal jata tha — cancel notification bhi —
    // aur call disconnect-watch ya 2-minute timeout
    // tak chalti rehti thi, anumati dabba samet.
    // initialize register hi nahi hota, isliye spec
    // ka "initialize cancel mat karo" apne aap
    // surakshit hai. Auth gateway par pehle ho chuka
    // hota hai, nayi satah nahi banti.
    private val inFlight =
        ConcurrentHashMap<String, Job>()

    private fun idKey(raw: Any?): String? = when (raw) {
        is String -> raw.takeIf {
            it.isNotEmpty() && it.length <= 128
        }
        is Number -> {
            val d = raw.toDouble()
            if (d.isFinite() &&
                d == kotlin.math.floor(d) &&
                kotlin.math.abs(d) < 9.0e15
            ) {
                d.toLong().toString()
            } else {
                raw.toString()
            }
        }
        else -> null
    }

    private fun exposed(context: Context): List<Tool> = try {
        AssistantApp.from(context).tools.all().filter { tool ->
            tool.name in allowed
        }
    } catch (ignored: Throwable) {
        emptyList()
    }

    /**
     * JSON-RPC jawab text; notification par khaali text.
     * onCallJob: tools/call ka kaam shuru hote hi uska job
     * milta hai, khatm hote hi null — gateway ka kataav
     * rakhwala client katne par sirf usi call ko rokta hai
     * (anumati intezaar samet), saamne wala chat/cron ya
     * dusra turn kabhi nahi. Chhote tareeke (ping/initialize/
     * tools/list) par job bandhta hi nahi, koi asar nahi.
     */
    fun handle(
        context: Context,
        body: String,
        stillValid: (() -> Boolean)? = null,
        onCallJob: ((Job?) -> Unit)? = null
    ): String {
        val request = try {
            if (jsonTooDeep(body)) throw IllegalArgumentException()
            JSONObject(body)
        } catch (ignored: Throwable) {
            return error(null, -32700, "JSON samajh nahi aaya.")
        }
        val id = if (request.has("id")) request.opt("id") else null
        val method = request.optString("method")
        if (id == null) {
            // §453: cancel notification asal me lagegi
            // — sirf wahi id wali call rukegi, ajnabi/
            // puri id chup-chaap ignore (spec).
            if (method == "notifications/cancelled") {
                val key = idKey(
                    request.optJSONObject("params")
                        ?.opt("requestId")
                )
                if (key != null) {
                    try {
                        inFlight[key]?.cancel()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            return "" // notification — jawab nahi
        }
        return try {
            when (method) {
                "initialize" -> result(
                    id, JSONObject()
                        .put("protocolVersion", "2025-03-26")
                        .put(
                            "capabilities", JSONObject().put(
                                "tools", JSONObject()
                                    .put("listChanged", false)
                            )
                        )
                        .put(
                            "serverInfo", JSONObject()
                                .put("name", "original-assistant")
                                .put("version", appVersion(context))
                        )
                )
                "ping" -> result(id, JSONObject())
                "tools/list" -> result(id, toolsList(context))
                "tools/call" -> result(
                    id, toolsCall(
                        context, request.optJSONObject("params"),
                        stillValid, onCallJob, idKey(id)
                    )
                )
                else -> error(
                    id, -32601,
                    // Client ka diya tareeka-naam kachcha
                    // echo tha — bahari client use kisi
                    // model ko de toh nakli bandhi hidayat
                    // ban sakti thi (§275 andaaz).
                    "Tareeka nahi mila: ${PromptFence.strip(method)}"
                )
            }
        } catch (error: CancellationException) {
            // Client kat gaya — jawab bhejna hi nahi hai,
            // aur kataav crash bhi nahi hai.
            throw error
        } catch (error: Throwable) {
            CrashRecorder.record(context, "McpServerEndpoint.handle", error)
            error(
                id, -32603,
                // Pehle error.message bilkul kachcha jata
                // tha — rahasya bhi, bandhi-nishan bhi.
                // Ab cleanMessage ke upar strip (§275).
                "Andar galti: " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(error.message)
                    ).ifBlank { error.javaClass.simpleName }
            )
        }
    }

    private fun appVersion(context: Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0).versionName
            ?: "?"
    } catch (ignored: Throwable) {
        "?"
    }

    private fun toolsList(context: Context): JSONObject {
        val tools = JSONArray()
        for (tool in exposed(context)) {
            val schema = try {
                JSONObject(tool.parametersJson)
            } catch (ignored: Throwable) {
                JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject())
            }
            tools.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", schema)
            )
        }
        return JSONObject().put("tools", tools)
    }

    private fun toolsCall(
        context: Context,
        params: JSONObject?,
        stillValid: (() -> Boolean)? = null,
        onCallJob: ((Job?) -> Unit)? = null,
        requestKey: String? = null
    ): JSONObject {
        val name = params?.optString("name").orEmpty()
        val tool = exposed(context).firstOrNull { it.name == name }
            ?: return callResult(
                // Client ka diya tool-naam kachcha echo tha.
                "Tool nahi mila: ${PromptFence.strip(name)}",
                isError = true
            )
        // Arguments diye gaye hon par object na hon (text/
        // suchi) toh khaali args se tool chalana galat hai —
        // anumati dabba bhi khaali baat par khulta. Saaf mana.
        if (params != null && params.has("arguments") &&
            !params.isNull("arguments") &&
            params.optJSONObject("arguments") == null
        ) {
            return callResult(
                "Arguments object hone chahiye.", isError = true
            )
        }
        // Rate budget (§411): bina-dabba web call
        // loop me bandwidth/search quota kha sakti
        // thi, dabbe wali call loop me anumati
        // dabba spam. Dono ki alag seemayein,
        // maujooda isError aakar me mana.
        val gated = tool.name !in ungated
        val withinBudget = if (gated) {
            RateBudget.tryConsume(
                context, "mcp_gated",
                perMinute = 6, perDay = 200
            )
        } else {
            RateBudget.tryConsume(
                context, "mcp_ungated",
                perMinute = 20, perDay = 500
            )
        }
        if (!withinBudget) {
            return callResult(
                "Rate seema poori ho gayi — thodi " +
                    "der baad koshish karo.",
                isError = true
            )
        }
        val argsJson =
            (params?.optJSONObject("arguments") ?: JSONObject()).toString()
        // Jawab ke saath isError bhi tay hota hai: anumati
        // mana, taiyaari abort, timeout aur tool fail —
        // yeh sab MCP me isError:true hain. Pehle sirf
        // timeout par true jata tha, mana/fail safal jawab
        // bankar jate the aur bahar wala client unhe
        // kaam ho gaya samajhta tha.
        val (text, isError) = try {
            runBlocking {
                // Anumati ka apna 3-minute samay hai; woh tool
                // ke 2-minute samay ko kha jaye toh dabba beech
                // me kat jata tha. Pehle anumati, phir tool
                // apni seema me.
                var prepared:
                    com.radhe.assistant.tools.PreparedApproval? = null
                // Taiyaari ki safai (browser pin/screen pin)
                // har na-pure raaste par: mana, abort,
                // timeout, fail, kataav. Pehle sirf mana par
                // hoti thi — timeout par pin atka rehta tha.
                suspend fun discardQuietly() {
                    val prep = prepared ?: return
                    try {
                        tool.discardPrepared(prep)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (ignored: Throwable) {
                    }
                }
                // Apna job gateway rakhwale ko do: client
                // beech me kat jaye toh sirf yahi call rukegi
                // — anumati dabba/kataar aur tool dono. Pehle
                // kata client ka kaam poora chalta tha (anumati
                // 3 min + tool 2 min), dabba gayab client ke
                // liye khula rehta aur connection jagah atki
                // rehti thi. Client pehle hi gaya ho toh
                // bandhte hi cancel lag jata hai, tool shuru
                // hi nahi hota.
                val callJob = currentCoroutineContext()[Job]
                // §453: cancel notification ke liye
                // register (seema-band; dohra id ho toh
                // taaza call bandhti hai, purani ka
                // finally compare-remove se nayi ka
                // registration nahi udayega).
                if (requestKey != null && callJob != null &&
                    (inFlight.size < 128 ||
                        inFlight.containsKey(requestKey))
                ) {
                    inFlight[requestKey] = callJob
                }
                try {
                    onCallJob?.invoke(callJob)
                } catch (ignored: Throwable) {
                }
                try {
                    // Peeche-band tool bahari MCP bulave
                    // par bhi bina dabbe nahi chalega
                    // (§345) — wahi anumati raasta.
                    // §382 cron-read dheel yaha leak nahi
                    // hoti: woh auzaar backgroundAllowed=
                    // false hi hain, isliye dabba lazmi.
                    // §383: allowlist me hona bina-dabba
                    // nahi hai — web ke alawa har bahari
                    // call par dabba (device_info pehle
                    // bina dabbe fingerprint deta tha).
                    if (tool.name !in ungated) {
                        if (!ApprovalGate.canRequest()) {
                            return@runBlocking "User ne anumati " +
                                "nahi di, kaam nahi hua." to true
                        }
                        val prep = try {
                            tool.prepareApproval(argsJson)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (ignored: Throwable) {
                            // Taiyaari giri toh sirf naam wala
                            // dabba kabhi nahi — bina asal baat
                            // dekhe haan nahi hogi. Kaam rukta
                            // hai, imaandar wajah jati hai.
                            return@runBlocking ("Kaam ki asal baat " +
                                "anumati dabbe ke liye taiyaar " +
                                "nahi ho payi, isliye kaam nahi " +
                                "kiya. Dobara koshish karo.") to true
                        }
                        prepared = prep
                        prep.abortResult?.let {
                            discardQuietly()
                            return@runBlocking it to true
                        }
                        // toolKey hamesha null: "ek baar haan"
                        // wali yaad chat ke liye hai. Wahi
                        // yaad yaha lagti thi — chat me ek
                        // baar haan mila tool bahar wala bina
                        // dabba, alag args par, chala sakta
                        // tha, aur yaha ki haan chat ke liye
                        // yaad bhi ho jati thi. Bahar ke har
                        // khatarnak kaam par dabba lazmi hai.
                        // Kuch read tool ka summary sirf
                        // naam hai — dabbe me asal args
                        // (raasta/query) bina haan jhoothi
                        // anumati hai. Naam-only ho toh
                        // seema-band args jodo.
                        // §399: kata args dikha kar haan
                        // lena jhoothi anumati thi — pehle
                        // 300 akshar benign, asal raasta
                        // peeche chhupa, chalta poora args
                        // tha. Naam-only summary par 300 se
                        // bade args seedha mana (remote
                        // MCP/plugin 8000 wala hi niyam).
                        // §409: tool ka apna summary kata
                        // ho (… kul N akshar) toh bhi wahi
                        // jhoothi anumati hai — dikha
                        // raasta asal raaste se alag ho
                        // sakta hai. Kata summary par
                        // bahar wala kaam mana.
                        if ((prep.dialogDetail == tool.name &&
                                PromptFence.strip(argsJson)
                                    .length > 300) ||
                            "… (kul " in prep.dialogDetail
                        ) {
                            discardQuietly()
                            return@runBlocking (
                                "Args hadd se bade hain — " +
                                    "poore dabbe me nahi " +
                                    "dikh sakte, isliye " +
                                    "bahar wala kaam nahi kiya."
                                ) to true
                        }
                        val detail =
                            if (prep.dialogDetail == tool.name) {
                                tool.name + " " +
                                    PromptFence.strip(argsJson)
                            } else prep.dialogDetail
                        val allowed = ApprovalGate.request(
                            "Bahar se anumati chahiye",
                            detail,
                            toolKey = null
                        )
                        if (!allowed) {
                            discardQuietly()
                            return@runBlocking prep.denialDetail to true
                        }
                    }
                    // Anumati intezaar ke beech token rotate
                    // hua ho toh tool chalega hi nahi —
                    // revoke sirf jawab par nahi, kaam par bhi.
                    if (stillValid != null &&
                        !try { stillValid() } catch (
                            ignored: Throwable
                        ) { false }
                    ) {
                        discardQuietly()
                        return@runBlocking ("Token badal gaya " +
                            "hai, kaam nahi hua.") to true
                    }
                    val out = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                        if (prepared != null) {
                            tool.runPrepared(argsJson, prepared)
                        } else {
                            tool.run(argsJson)
                        }
                    }
                    if (out == null) {
                        // Timeout par taiyaari saaf karo —
                        // pin atka rehta toh purani taiyaari
                        // baad me galat jagah lag sakti thi.
                        discardQuietly()
                        "Tool samay par pura nahi hua." to true
                    } else {
                        // Safal run ke baad bhi bachi
                        // taiyaari saaf (agent loop wala hi
                        // niyam): run beech me ruka ho
                        // (browser band, seema) toh pin page
                        // me atka reh jata tha aur har aisi
                        // call par ek aur pin jama hota tha.
                        discardQuietly()
                        out to false
                    }
                } catch (error: CancellationException) {
                    // Kataav me bhi safai — NonCancellable
                    // bina discard khud kat jata.
                    withContext(NonCancellable) { discardQuietly() }
                    throw error
                } catch (error: Throwable) {
                    // Kataav ke baad tool dusri galti phenke
                    // toh bhi safai poori ho — NonCancellable
                    // bina discard khud kat sakta tha.
                    withContext(NonCancellable) { discardQuietly() }
                    ("Tool fail hua: " +
                        PromptFence.strip(
                            CrashRecorder.cleanMessage(error.message)
                        ).ifBlank { error.javaClass.simpleName }) to true
                } finally {
                    // §453: apna registration hi hatao.
                    if (requestKey != null && callJob != null) {
                        inFlight.remove(requestKey, callJob)
                    }
                    // Kaam khatm — rakhwala ab is job ko na
                    // roke (jawab likhte waqt kataav bekaar hai).
                    try {
                        onCallJob?.invoke(null)
                    } catch (ignored: Throwable) {
                    }
                }
            }
        } catch (error: CancellationException) {
            // Kataav sirf client katne par aata hai
            // (timeout withTimeoutOrNull sambhalta hai) —
            // use "samay par pura nahi hua" jawab bana kar
            // nigalna galat tha; jawab jaana hi nahi hai.
            throw error
        } catch (error: Throwable) {
            ("Tool fail hua: " +
                PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { error.javaClass.simpleName }) to true
        }
        // §455: kataav chup-chaap nahi — bahari
        // client 12k prefix ko poora natija maan
        // sakta tha (read_file 40k tak deta hai).
        // Note seema ke andar hi rahega.
        val shown = if (text.length > MAX_RESULT_CHARS) {
            val note = "\n... [natija lamba tha " +
                "(${text.length} akshar), yahi kata " +
                "gaya — poora nahi hai]"
            BoundedRead.takeSafe(
                text, MAX_RESULT_CHARS - note.length
            ) + note
        } else {
            text
        }
        return callResult(shown, isError = isError)
    }

    private fun callResult(text: String, isError: Boolean): JSONObject =
        JSONObject()
            .put(
                "content", JSONArray().put(
                    JSONObject().put("type", "text").put("text", text)
                )
            )
            .put("isError", isError)

    private fun result(id: Any, payload: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", payload)
            .toString()

    private fun error(id: Any?, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put(
                "error", JSONObject()
                    .put("code", code)
                    .put("message", message)
            )
            .toString()

    private const val CALL_TIMEOUT_MS = 2 * 60_000L
    private const val MAX_RESULT_CHARS = 12_000
}
