package com.radhe.assistant.agent

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.ProviderSnapshot
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.ChatMessage
import com.radhe.assistant.providers.ModelCallException
import com.radhe.assistant.providers.ModelClient
import com.radhe.assistant.providers.modelClientFor
import com.radhe.assistant.providers.ToolSpec
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.Tool
import com.radhe.assistant.tools.ToolArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 10 — subagent aur plan mode.
 *
 * delegate_task: bada kaam ek alag chhote agent ko do. Uski apni
 * saaf baatcheet hoti hai (asal chat ka bojh nahi), auzaar wahi
 * milte hain par kuch band hain: khud ko dobara bulana (gehraai
 * 1 hi), cron lagana, server jodna/hatana, goal mitana, bolna.
 * Khatarnak auzaar par anumati wahi ApprovalGate se — peeche
 * handler na ho toh mana, jaise asal agent me.
 *
 * make_plan: bade kaam se pehle kadam-dar-kadam yojana banao aur
 * workspace/plans me rakho, taaki user dekhkar haan bole phir
 * kaam shuru ho. Yojana banana koi badlav nahi karta.
 */

private val subagentDepth = AtomicInteger(0)

private val SUBAGENT_BANNED = setOf(
    "delegate_task", "make_plan",
    "cron_create", "cron_delete",
    "mcp_add", "mcp_remove",
    "goal_delete", "speak", "stop_speaking", "ask_models",
    "learning_delete", "plugin_install", "plugin_remove",
    "screen_read", "screen_tap", "screen_type",
    "screen_scroll", "screen_global",
    "skill_save", "skill_delete", "skill_install",
    "session_export", "session_import",
    "set_alarm", "set_timer", "calendar_event", "share_text",
    "dial_number", "sms_compose", "image_generate", "show_image",
    "backup_create", "backup_restore", "ask_user", "terminal_run",
    "process_list", "process_output", "process_kill", "transcribe_file",
    "video_generate", "play_video", "javascript_run",
    "record_audio", "download_file",
    // Baad me bane bahari/destructive auzaar subagent ke liye band:
    // bridge/cloud bahar command, rollback file badlav,
    // mcp_refresh token ke saath server call.
    "bridge_send", "cloud_run", "checkpoint_rollback",
    "mcp_refresh",
    // Pakki likhai subagent ke haath nahi: web/file se aaya
    // ajnabi text use ghuma kar yaad/seekh/goal me zeher
    // bhar sakta tha, bina koi dabba dikhe. Yeh kaam asal
    // agent ka hai, user ke saamne.
    "memory_save", "learning_add",
    "goal_add", "goal_progress", "goal_complete",
    "kanban_add", "kanban_move", "todo_add", "todo_done",
    "browser_scroll", "browser_back", "browser_close"
)

private fun clientFor(snap: ProviderSnapshot): ModelClient =
    modelClientFor(snap)

class DelegateTaskTool(
    private val settings: SettingsStore,
    private val toolsProvider: () -> List<Tool>
) : Tool {

    // Peeche se meta-tool nahi: quota + bina-dekhe kaam (§375).
    override val backgroundAllowed = false
    override val name = "delegate_task"
    override val description =
        "Ek bada, alag-thalag kaam chhote agent (subagent) ko do — jaise " +
            "lambi khoj, kai page padhna, fileon ka saar. Woh apni alag " +
            "baatcheet me kaam karke sirf natija lautayega. Chhote kaam " +
            "khud karo; yeh sirf bade kaam ke liye hai."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"task\":{\"type\":\"string\",\"description\":\"Subagent ko pura kaam saaf shabdon me\"}," +
            "\"context\":{\"type\":\"string\",\"description\":\"Zaroori peeche ki baat (optional)\"}" +
            "},\"required\":[\"task\"]}"

    override suspend fun run(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val task = ToolArgs.string(args, "task").trim()
        if (task.isBlank()) return "Kaam khaali tha — subagent nahi chala."
        // Seema: lakhon akshar ka kaam/context model kharcha
        // + memory phulayega; kata nahi, saaf mana.
        if (task.length > MAX_TASK_CHARS ||
            ToolArgs.string(args, "context").length > MAX_TASK_CHARS
        ) {
            return "Kaam/context bahut lamba hai (adhiktam " +
                "$MAX_TASK_CHARS akshar) — chhota karke do."
        }
        // Ek hi tasveer poore subagent ke liye: beech me
        // Settings badle toh key naye host par nahi jayegi.
        val snap = settings.providerSnapshot()
        if (snap.url.isBlank() || snap.model.isBlank() ||
            snap.apiKey.isBlank()
        ) {
            return "Provider taiyaar nahi hai — subagent nahi chal sakta."
        }
        if (!subagentDepth.compareAndSet(0, 1)) {
            return "Ek subagent pehle se chal raha hai; doosra ek saath nahi chalega."
        }
        // Timeout/fail par bhi kaun se kaam shuru hue
        // the, yeh main model ko mile — warna woh
        // ho chuka kaam (file/message) dohra dega.
        // Suchi timeout ke bahar rehti hai.
        val attemptedTools =
            java.util.Collections.synchronizedList(
                mutableListOf<String>()
            )
        fun attemptedNote(): String {
            val names = synchronized(attemptedTools) {
                attemptedTools.distinct()
            }
            return if (names.isEmpty()) {
                ""
            } else {
                " Yeh kaam shuru hue the (ho chuke ho " +
                    "sakte hain, dohra mat chalana): " +
                    names.joinToString(", ") {
                        PromptFence.strip(it).take(80)
                    } + "."
            }
        }
        try {
            val deadlineNs = System.nanoTime() +
                TIMEOUT_MS * 1_000_000L
            val result = withTimeoutOrNull(TIMEOUT_MS) {
                runSubagent(
                    task, args, snap, attemptedTools,
                    deadlineNs
                )
            }
            return result
                ?: "Subagent samay seema (5 minute) me pura nahi hua. " +
                    "Kaam chhota karke phir do, ya khud karo." +
                    attemptedNote()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return "Subagent fail hua: " +
                BoundedRead.takeSafe(
                    SecretGuard.scrub(
                        PromptFence.strip(
                            CrashRecorder.cleanMessage(error.message)
                        )
                    ), 2_000
                ).ifBlank { error.javaClass.simpleName } +
                    attemptedNote()
        } finally {
            subagentDepth.set(0)
        }
    }

    private suspend fun runSubagent(
        task: String,
        args: kotlinx.serialization.json.JsonObject,
        snap: ProviderSnapshot,
        attemptedTools: MutableList<String>,
        deadlineNs: Long
    ): String {
        val context = ToolArgs.string(args, "context").trim()
        // 128-seema yahi lagegi: jo offer nahi hua woh
        // chalega bhi nahi (main loop wala hi jaal —
        // pehle specs kate hue the, execution poori
        // suchi me dhoondhta tha).
        val tools = try {
            toolsProvider()
                .filter { it.name !in SUBAGENT_BANNED }
                .take(128)
        } catch (ignored: Throwable) {
            emptyList()
        }
        val toolSpecs = tools.map {
            ToolSpec(it.name, it.description, it.parametersJson)
        }
        val messages = mutableListOf(
            ChatMessage(
                role = "system",
                content = "Tum ek subagent ho. Tumhe ek hi kaam diya gaya " +
                    "hai; use pura karke sirf saaf natija do. Andaza mat " +
                    "lagao — auzaar se jaancho. Anumati na mile toh woh " +
                    "hissa chhodkar saaf bata do. Aakhir me natija " +
                    "sankshep me, bina kachche auzaar-output ke."
            ),
            ChatMessage(
                role = "user",
                // Kaam/context me chipki key provider ko
                // kabhi nahi (asal chat wala hi jaal).
                content = SecretGuard.scrub(task) +
                    (if (context.isBlank()) ""
                    else "\n\nPeeche ki baat:\n" +
                        SecretGuard.scrub(context))
            )
        )
        val client = clientFor(snap)
        var round = 0
        while (true) {
            round++
            // Kul context budget (main loop wala hi
            // jaal): purane tool shareer katkar taaza
            // round bachega, warna context_length 400
            // par subagent saare tool chal chukne ke
            // baad marta tha.
            trimToolBodiesToBudget(
                messages, MAX_CONTEXT_CHARS
            )
            val text = StringBuilder()
            // Per-attempt deadline (aux/MoA/plan wala
            // jaal, subagent me bacha tha): pehli atki
            // chaabi/raasta poore 5 minute kha jata tha,
            // backup/dusra dimag aazmaya hi nahi jata
            // tha. Har model call ko bache budget ka
            // hissa milega; kataar ke andar har koshish
            // ki pehle-tukde/khaamoshi seema hai.
            val remainingMs =
                (deadlineNs - System.nanoTime()) /
                    1_000_000L
            if (remainingMs <= 0L) {
                throw ModelCallException(
                    "Server jawab nahi de raha — samay " +
                        "seema khatm"
                )
            }
            val callTimeoutMs = if (round >= MAX_ROUNDS) {
                remainingMs
            } else {
                minOf(
                    remainingMs,
                    maxOf(60_000L, remainingMs / 2)
                )
            }
            val result = streamWithRouteDeadlines(
                snap, snap.model, messages, toolSpecs,
                totalTimeoutMs = callTimeoutMs,
                clientForRoute = { client }
            ) { piece ->
                // Antim natija 8k akshar hai — lamba
                // jawab poora memory me mat rakho.
                if (text.length < MAX_RAW_CHARS) {
                    text.append(
                        BoundedRead.takeSafe(
                            piece, MAX_RAW_CHARS - text.length
                        )
                    )
                }
            }
            if (result.toolCalls.isEmpty() || round >= MAX_ROUNDS) {
                // Raw text (mood tag/soch/code-naam) main
                // model ko nahi — woh usi boli ki nakal
                // karta hai (main loop wala hi jaal).
                val answer = JennaPersona.cleanForChat(
                    JennaPersona.stripAllMoodTags(
                        text.toString().ifBlank { result.text }
                    )
                ).trim()
                // Round seema par tool maang bachi ho toh
                // kaam adhura hai — pura jaisa mat batao,
                // warna main model user ko "ho gaya" bol
                // dega.
                val adhura = result.toolCalls.isNotEmpty()
                // Round-seema par adhura ruke toh bhi
                // attempted-note jayega, warna main
                // model ho chuka kaam dohra chala
                // sakta hai (§397).
                val note = if (!adhura) "" else {
                    val names = synchronized(attemptedTools) {
                        attemptedTools.distinct()
                    }
                    if (names.isEmpty()) "" else
                        " Yeh kaam shuru hue the (ho chuke " +
                            "ho sakte hain, dohra mat " +
                            "chalana): " +
                            names.joinToString(", ") {
                                PromptFence.strip(it).take(80)
                            } + "."
                }
                return when {
                    answer.isBlank() && adhura ->
                        "Subagent ka kaam adhura raha (round " +
                            "seema aa gayi, aakhri kadam pura " +
                            "nahi hua)." + note
                    answer.isBlank() ->
                        "Subagent ne khaali natija diya."
                    adhura ->
                        "Subagent ka adhura natija (round " +
                            "seema par ruka, aakhri kadam pura " +
                            "nahi hua):\n" +
                            answer.take(
                                BoundedRead.chunkEnd(
                                    answer, 0, MAX_RESULT_CHARS
                                )
                            ) + note
                    else ->
                        "Subagent ka natija:\n" +
                            answer.take(
                                BoundedRead.chunkEnd(
                                    answer, 0, MAX_RESULT_CHARS
                                )
                            )
                }
            }
            messages.add(
                ChatMessage(
                    role = "assistant",
                    // Tool ke saath aaya lamba text seema
                    // me — warna har agle round ke
                    // context me phir jata tha (main loop
                    // wala hi jaal).
                    content = BoundedRead.takeSafe(
                        // Main loop ki tarah scrub bhi:
                        // yaha woh gayab tha, model ka
                        // dohraaya rahasya agle round me
                        // kachcha jata tha.
                        SecretGuard.scrub(
                            JennaPersona.cleanForChat(
                                JennaPersona.stripAllMoodTags(
                                    result.text
                                )
                            )
                        ),
                        MAX_RESULT_CHARS
                    ),
                    // Bahut bade arguments history me
                    // hu-ba-hu nahi (main loop wala hi
                    // jaal): chalana neeche asal maang
                    // se hota hai, kata roop sirf rakhi
                    // history ke liye, sahi JSON me.
                    // Kul budget bhi (main loop wala
                    // jaal, historyToolCalls dekho).
                    toolCalls = historyToolCalls(
                        result.toolCalls,
                        budgetChars = MAX_TOOL_ROUND_CHARS
                    )
                )
            )
            // Poore round ka kul budget (main loop wala hi
            // jaal): sirf har natije ki alag seema (8k) se
            // 32 maangein ek round me 256k akshar bhar deti
            // thi. Budget maangon me barabar bant-ta hai —
            // ek se chaar maang par purani 8k seema hi
            // rehti hai, usse zyada par har natija nishan
            // ke saath chhota kata jayega.
            val perResultCap = minOf(
                MAX_TOOL_RESULT_CHARS,
                MAX_TOOL_ROUND_CHARS /
                    result.toolCalls.size.coerceAtLeast(1)
            )
            for (call in result.toolCalls) {
                messages.add(
                    ChatMessage(
                        role = "tool",
                        // Tool natije me rahasya ho sakta hai
                        // (file/web se) — agle round me saaf
                        // hokar hi jayega, asal loop ki tarah.
                        content = SecretGuard.scrub(
                            if (!call.argumentsValid) {
                            // Yeh chhoti wajah bhi budget ke
                            // andar — lamba tool naam use
                            // phula sakta tha.
                            // Scrub kataav se pehle: bahar
                            // wala scrub kataav ke baad hai,
                            // seema par kata aadha rahasya
                            // usse bachta tha.
                            val invalid = SecretGuard.scrub(
                                call.invalidArgsResult()
                            )
                            if (invalid.length > perResultCap) {
                                invalid.take(
                                    BoundedRead.chunkEnd(
                                        invalid, 0, perResultCap
                                    )
                                ) + "\n... [natija lamba tha, " +
                                    "kata gaya — $perResultCap " +
                                    "akshar rakhe]"
                            } else {
                                invalid
                            }
                        } else {
                            // Naam asal run par (anumati ke
                            // baad, runTool ke andar) — mana/
                            // abort/taiyaari-fail wala kaam
                            // "shuru hua" nahi ginna jayega.
                            runTool(
                                tools, call.name,
                                call.argumentsJson, perResultCap,
                                onStarted = {
                                    attemptedTools.add(call.name)
                                }
                            )
                            }
                        ),
                        toolCallId = call.id
                    )
                )
            }
        }
    }

    private suspend fun runTool(
        tools: List<Tool>,
        name: String,
        argsJson: String,
        // Is round ke budget se mila hissa; akele round
        // me purani poori seema hi aati hai.
        resultCap: Int = MAX_TOOL_RESULT_CHARS,
        // Asal run shuru hone par (anumati ke baad)
        // ek baar — main loop wala hi niyam.
        onStarted: () -> Unit = {}
    ): String {
        val tool = tools.firstOrNull { it.name == name }
            ?: return "Tool '${BoundedRead.takeSafe(PromptFence.strip(name), 80)}' subagent ke liye uplabdh nahi hai."
        var prepared: com.radhe.assistant.tools.PreparedApproval? =
            null
        // Taiyaari ki safai har raaste par (main loop
        // wala hi jaal): abort, na, kataav, fail, run
        // ke baad bhi — pin atka nahi rehta.
        suspend fun discardQuietly() {
            val prep = prepared ?: return
            try {
                tool.discardPrepared(prep)
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
            }
        }
        return try {
            // Peeche wale turn (cron/gateway) se delegate
            // hua subagent bhi background-band tool nahi
            // chalayega — main loop wala hi jaal, warna
            // search_files/checkpoint_list jaise band
            // tool peeche se khul jate the.
            if (!tool.backgroundAllowed &&
                ApprovalGate.backgroundTurns.get() > 0
            ) {
                return "Yeh kaam peeche wale turn me nahi " +
                    "chalta — saamne chat me bolo toh kar " +
                    "dungi."
            }
            if (tool.needsApproval) {
                if (!ApprovalGate.canRequest()) {
                    return "User ne anumati nahi di, isliye " +
                        "yeh kaam nahi hua."
                }
                val prep = try {
                    tool.prepareApproval(argsJson)
                } catch (error: CancellationException) {
                    throw error
                } catch (ignored: Throwable) {
                    // Taiyaari giri — asal baat dabbe me
                    // dikhi hi nahi, sirf tool-naam par
                    // haan jhoothi anumati hai (purana
                    // atka pin us par chal bhi sakta
                    // tha). Dabba nahi khulega, aadhi
                    // taiyaari saaf, imaandar wajah wapas.
                    try {
                        tool.discardPrepared(
                            com.radhe.assistant.tools
                                .PreparedApproval(
                                    dialogDetail = name
                                )
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (ignored2: Throwable) {
                    }
                    return "Kaam ki asal baat anumati dabbe " +
                        "ke liye taiyaar nahi ho payi, isliye " +
                        "yeh kaam nahi hua. Dobara koshish karo."
                }
                prepared = prep
                prep.abortResult?.let {
                    discardQuietly()
                    return BoundedRead.takeSafe(
                        SecretGuard.scrub(it), 2_000
                    )
                }
                if (!ApprovalGate.request(
                        "Anumati chahiye (subagent)",
                        prep.dialogDetail,
                        toolKey = if (tool.rememberApproval) name else null
                    )
                ) {
                    discardQuietly()
                    return BoundedRead.takeSafe(
                        SecretGuard.scrub(prep.denialDetail), 2_000
                    )
                }
            }
            onStarted()
            val out = if (prepared != null) {
                tool.runPrepared(argsJson, prepared)
            } else {
                tool.run(argsJson)
            }
            discardQuietly()
            // Khaali natija khaali content nahi banega;
            // kata natija nishan ke saath (main loop wala
            // hi jaal — aadha natija pura na lage).
            // Scrub kataav se pehle: bulane wale ka
            // scrub kataav ke baad hota hai, seema par
            // kata aadha rahasya usse bachta tha.
            val cleanOut = SecretGuard.scrub(out)
            if (cleanOut.isBlank()) {
                "(khaali natija)"
            } else if (cleanOut.length > resultCap) {
                cleanOut.take(
                    BoundedRead.chunkEnd(
                        cleanOut, 0, resultCap
                    )
                ) + "\n... [natija lamba tha, kata gaya — " +
                    "$resultCap akshar rakhe]"
            } else {
                cleanOut
            }
        } catch (error: CancellationException) {
            // Kataav me bhi safai (NonCancellable bina
            // discard khud kat jata) — pin atka nahi.
            withContext(NonCancellable) { discardQuietly() }
            throw error
        } catch (error: Throwable) {
            discardQuietly()
            "Tool '${BoundedRead.takeSafe(PromptFence.strip(name), 80)}' fail hua: " +
                BoundedRead.takeSafe(
                    SecretGuard.scrub(
                        PromptFence.strip(
                            CrashRecorder.cleanMessage(error.message)
                        )
                    ), 2_000
                ).ifBlank { error.javaClass.simpleName }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5 * 60_000L
        const val MAX_ROUNDS = 6
        const val MAX_RESULT_CHARS = 8_000
        const val MAX_TOOL_RESULT_CHARS = 8_000
        /** Ek round ke saare tool natijon ka kul budget
         *  (akshar) — maangon me barabar bant-ta hai. */
        const val MAX_TOOL_ROUND_CHARS = 32_000
        /** Saare round milakar kul context budget
         *  (akshar) — main loop ke 160k ka chhota
         *  roop, subagent ke round bhi chhote hain. */
        const val MAX_CONTEXT_CHARS = 96_000
        const val MAX_TASK_CHARS = 8_000
        const val MAX_RAW_CHARS = 64_000
    }
}

class MakePlanTool(
    private val context: Context,
    private val settings: SettingsStore
) : Tool {

    override val backgroundAllowed = false
    override val name = "make_plan"
    override val description =
        "Bade kaam se pehle kadam-dar-kadam yojana banao aur rakho. " +
            "Yojana user ko dikhao; uski haan ke baad hi kaam shuru karo. " +
            "Yojana banana khud koi badlav nahi karta."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"goal\":{\"type\":\"string\",\"description\":\"Kya karna hai, saaf shabdon me\"}" +
            "},\"required\":[\"goal\"]}"

    override suspend fun run(argsJson: String): String {
        val goal = ToolArgs.string(ToolArgs.parse(argsJson), "goal").trim()
        if (goal.isBlank()) return "Yojana kis kaam ki hai, woh khaali tha."
        // Goal model ko bhi jata hai, plan file me bhi likha
        // jata tha — lakhon akshar dono phulayega.
        if (goal.length > MAX_GOAL_CHARS) {
            return "Kaam bahut lamba hai (adhiktam $MAX_GOAL_CHARS " +
                "akshar) — chhota karke do."
        }
        val snap = settings.providerSnapshot()
        if (snap.url.isBlank() || snap.model.isBlank() ||
            snap.apiKey.isBlank()
        ) {
            return "Provider taiyaar nahi hai — yojana nahi ban sakti."
        }
        val plan = try {
            val text = StringBuilder()
            // Chhota model naam galat ho toh yojana
            // asal model se bane, chup-chaap mare nahi.
            // Per-attempt seema bhi: atki pehli
            // chaabi poore 60s kha kar backup/dusre
            // dimag ko mauka nahi deti thi
            // (streamWithRouteDeadlines dekho).
            streamWithRouteDeadlines(
                snap, snap.auxModel,
                listOf(
                    ChatMessage(
                        role = "user",
                        content = "Is kaam ki kadam-dar-kadam yojana " +
                            "banao (adhiktam 10 kadam). Har kadam ek " +
                            "line: kya hoga, kaunsa auzaar lagega " +
                            "(file/web/browser/cron/kanban), aur " +
                            "kahan user ki anumati lagegi. Aakhir me " +
                            "ek line me khatra/seema. Usi bhasha me " +
                            "likho jis me kaam likha hai.\n\nKaam: " +
                            SecretGuard.scrub(goal)
                    )
                ),
                emptyList(),
                fallbackModel = snap.model,
                totalTimeoutMs = TIMEOUT_MS,
                clientForRoute = { clientFor(it) }
            ) { piece ->
                // Yojana antim me 6k akshar par
                // kat-ti hai — lamba jawab poora
                // memory me mat rakho.
                if (text.length < MAX_RAW_CHARS) {
                    text.append(
                        BoundedRead.takeSafe(
                            piece,
                            MAX_RAW_CHARS - text.length
                        )
                    )
                }
            }
            // Yojana me mood tag/soch/code-naam nahi
            // jayega (MoA/subagent wala hi jaal) —
            // pehle woh plan file aur tool natije
            // dono me kachcha chala jata tha.
            JennaPersona.cleanForChat(
                JennaPersona.stripAllMoodTags(
                    text.toString()
                )
            ).trim()
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            null
        }
        if (plan.isNullOrBlank()) {
            return "Yojana nahi bani (model jawab nahi aaya). " +
                "Seedha kaam shuru karne se pehle user se puch lo."
        }
        val saved = savePlan(goal, plan)
        return "Yojana taiyaar hai" +
            (if (saved == null) "" else " (rakhi gayi: $saved)") +
            ". User ko dikhao, haan mile tabhi aage badho:\n\n" +
            BoundedRead.takeSafe(plan, MAX_PLAN_CHARS)
    }

    private fun savePlan(goal: String, plan: String): String? = try {
        // Symlink jaal (§246-§249 wala hi): workspace ya
        // plans folder link ho toh yojana filesDir ke
        // bahar likhi jati thi. Link ho toh save mana,
        // yojana jawab me waisi hi milti hai.
        val workspace = File(context.filesDir, "workspace")
        val dir = File(workspace, "plans")
        if (com.radhe.assistant.core.StoreGuard
                .isSymlink(workspace) ||
            com.radhe.assistant.core.StoreGuard.isSymlink(dir)
        ) {
            null
        } else {
        dir.mkdirs()
        // mkdirs ke baad dobara jaanch: beech me link
        // ban gaya ho toh bahar nahi likhenge.
        if (com.radhe.assistant.core.StoreGuard
                .isSymlink(workspace) ||
            com.radhe.assistant.core.StoreGuard.isSymlink(dir)
        ) {
            null
        } else {
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd-HHmmss", java.util.Locale.US
        ).format(java.util.Date())
        // Ek hi second me dusri yojana pehli ko nahi mitayegi.
        var file = File(dir, "plan-$stamp.md")
        var suffix = 2
        while (!file.createNewFile()) {
            if (suffix > 99) throw IllegalStateException("plan naam nahi mila")
            file = File(dir, "plan-$stamp-${suffix++}.md")
        }
        // Likhai atomic: beech me app mare toh aadhi
        // yojana poori bankar file me nahi bachegi.
        // Upar createNewFile se naam pakka hai, isliye
        // dusri yojana wahi naam nahi legi; likhai
        // fail ho toh khaali pakki file bhi saaf.
        val written = com.radhe.assistant.core.AtomicWrite
            .text(
                file,
                "# Yojana\n\nKaam: " +
                    SecretGuard.scrub(goal) +
                    "\n\n" + SecretGuard.scrub(plan) + "\n"
            )
        if (!written) {
            try { file.delete() } catch (ignored: Throwable) { }
            throw IllegalStateException("plan likhai fail")
        }
        "plans/" + file.name
        }
        }
    } catch (ignored: Throwable) {
        null
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val MAX_PLAN_CHARS = 6_000
        const val MAX_GOAL_CHARS = 4_000
        const val MAX_RAW_CHARS = 64_000
    }
}
