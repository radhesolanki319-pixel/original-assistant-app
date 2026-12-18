package com.radhe.assistant.mcp

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * - Model-kharcha wale tool (delegate/plan/ask_models), server/
 *   plugin jodna-hatana, bolna, aur bahari mcp__/plugin__ tool
 *   yaha nahi diye jate (ghumav/kharcha rokne ke liye).
 * - Natija seema-band; galti isError ke saath, app kabhi nahi girti.
 */
object McpServerEndpoint {

    private val hidden = setOf(
        "delegate_task", "make_plan", "ask_models",
        "mcp_add", "mcp_remove", "mcp_refresh",
        "plugin_install", "plugin_remove", "skill_install",
        "speak", "stop_speaking", "self_test",
        "set_alarm", "set_timer", "calendar_event", "share_text",
        "dial_number", "sms_compose", "image_generate", "show_image",
        "backup_create", "backup_restore", "ask_user", "terminal_run",
    "process_list", "process_output", "process_kill", "transcribe_file",
        "video_generate", "play_video", "javascript_run",
    "record_audio", "download_file",
        // Baad me bane bina-anumati wale hisse: bahar bhejna
        // (bridge/cloud), yaad me pakki baat ghusana, aur
        // khule browser ko hilana/band karna — bahar wale
        // ke liye nahi.
        "bridge_send", "bridge_check", "cloud_run",
        "memory_save", "browser_scroll", "browser_back",
        "browser_close",
        // memory_save ki tarah seekh/goal/board/todo bhi
        // pakki, prompt me jaane wali likhai hai — bahar
        // wale ke liye band, warna token wala chup-chaap
        // yaad me zeher bhar sakta tha.
        "learning_add", "goal_add", "goal_progress",
        "goal_complete", "kanban_add", "kanban_move",
        "todo_add", "todo_done",
        // Personal suchi padhna bhi bahar wale ke liye
        // nahi — bina anumati dabbe ke goals/board
        // token wale ko mil jate the.
        "goal_list", "kanban_list"
    )

    private fun exposed(context: Context): List<Tool> = try {
        AssistantApp.from(context).tools.all().filter { tool ->
            tool.name !in hidden &&
                !tool.name.startsWith("mcp__") &&
                !tool.name.startsWith("plugin__")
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
            JSONObject(body)
        } catch (ignored: Throwable) {
            return error(null, -32700, "JSON samajh nahi aaya.")
        }
        val id = if (request.has("id")) request.opt("id") else null
        val method = request.optString("method")
        if (id == null) return "" // notification — jawab nahi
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
                        stillValid, onCallJob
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
        onCallJob: ((Job?) -> Unit)? = null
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
                try {
                    onCallJob?.invoke(currentCoroutineContext()[Job])
                } catch (ignored: Throwable) {
                }
                try {
                    // Peeche-band tool bahari MCP bulave
                    // par bhi bina dabbe nahi chalega
                    // (§345) — wahi anumati raasta.
                    // §382 cron-read dheel yaha leak nahi
                    // hoti: woh auzaar backgroundAllowed=
                    // false hi hain, isliye dabba lazmi.
                    if (tool.needsApproval ||
                        !tool.backgroundAllowed
                    ) {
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
                        val allowed = ApprovalGate.request(
                            "Bahar se anumati chahiye",
                            prep.dialogDetail,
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
        return callResult(
            BoundedRead.takeSafe(text, MAX_RESULT_CHARS),
            isError = isError
        )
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
