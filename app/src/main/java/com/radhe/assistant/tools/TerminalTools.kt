package com.radhe.assistant.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Terminal power (Hermes ka terminal tool, phone roop).
 *
 * Phone ka apna shell (/system/bin/sh) app ke workspace folder
 * me chalta hai — koi Termux/Linux nahi, isliye sirf phone ke
 * buniyadi auzaar (ls, cat, cp, mkdir, ping aadi) milenge.
 * Yeh seema tool ke varnan me saaf likhi hai taaki model
 * jhootha daawa na kare.
 *
 * Suraksha jaal:
 * - Har command par anumati dabba, pura command dikhakar.
 *   "Ek baar haan" wali yaad is par kabhi nahi lagti
 *   (rememberApproval = false) — har command alag hota hai.
 * - Peeche (cron/Telegram) handler nahi, isliye waha mana.
 * - Subagent aur MCP server ke liye band (un suchiyon me hai).
 * - Samay seema (default 30s, adhiktam 120s), natija seema-band,
 *   stdin band (command input ke intezaar me nahi atkega),
 *   turn ruke toh process bhi marta hai.
 */
class TerminalRunTool(context: Context) : Tool {

    private val appContext = context.applicationContext

    override val name = "terminal_run"

    override val description =
        "Run a shell command in the app workspace folder using the " +
            "phone's own shell (/system/bin/sh). Only basic phone " +
            "commands exist (ls, cat, cp, mv, mkdir, rm, echo, ping, " +
            "getprop) — there is NO Python, Node, git or package " +
            "manager. The user approves every command and sees it " +
            "first. Output is capped; long commands time out. " +
            "Prefer the file tools for reading/writing files. " +
            "For a long job set background=true and poll " +
            "process_output; stop it with process_kill."

    override val parametersJson =
        """{"type":"object","properties":{"command":{"type":"string","description":"The shell command to run"},"timeout_sec":{"type":"integer","description":"Seconds to wait, 5-120, default 30"},"background":{"type":"boolean","description":"true = start and return a process id immediately; check with process_output, stop with process_kill"}},"required":["command"]}"""

    override val needsApproval = true

    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val command = ToolArgs.string(ToolArgs.parse(argsJson), "command")
            .trim()
        if (command.length > MAX_COMMAND_CHARS) {
            return "Command hadd se lamba hai (${command.length} akshar, " +
                "seema $MAX_COMMAND_CHARS) — yeh chalega hi nahi."
        }
        return "Run this command in the workspace?\n\n" + command
    }

    override suspend fun run(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val command = ToolArgs.string(args, "command").trim()
        if (command.isEmpty()) return "Command khaali hai, kuch nahi chala."
        if (command.length > MAX_COMMAND_CHARS) {
            return "Command bahut lamba hai (${command.length} akshar), " +
                "seema $MAX_COMMAND_CHARS hai."
        }
        val timeoutSec = ToolArgs.long(args, "timeout_sec", 30L)
            .coerceIn(5L, 120L)
        val background = ToolArgs.bool(args, "background")
        return withContext(Dispatchers.IO) {
            if (background) {
                ProcessRegistry.start(appContext, command)
            } else {
                runCommand(command, timeoutSec)
            }
        }
    }

    private suspend fun runCommand(
        command: String,
        timeoutSec: Long
    ): String {
        val workspace = Workspace(appContext).root
        val process = try {
            ProcessTreeKill.startShell(
                ProcessBuilder("/system/bin/sh", "-c", command)
                .directory(workspace)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = workspace.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin"
                    environment()["TERM"] = "dumb"
                }
            )
        } catch (error: Throwable) {
            return "Shell shuru nahi hua: " +
                (error.message ?: error.javaClass.simpleName)
        }

        // Input band — command kuch puche toh atke nahi, EOF mile.
        try {
            process.outputStream.close()
        } catch (ignored: Throwable) {
        }

        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { stream ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        synchronized(output) {
                            if (output.length < MAX_OUTPUT_CHARS) {
                                output.append(buffer, 0, read)
                            }
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()

        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        var timedOut = false
        try {
            while (process.isAlive) {
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() > deadline) {
                    timedOut = true
                    break
                }
                Thread.sleep(100L)
            }
        } catch (cancelled: CancellationException) {
            killQuietly(process)
            throw cancelled
        }
        if (timedOut) killQuietly(process)
        try {
            reader.join(2000L)
        } catch (ignored: Throwable) {
        }

        val text = synchronized(output) { output.toString() }.trim()
        val shown = if (text.length > MAX_OUTPUT_CHARS) {
            text.take(MAX_OUTPUT_CHARS) + "\n... [output lamba tha, kata gaya]"
        } else {
            text
        }
        return when {
            timedOut ->
                "Command $timeoutSec second me pura nahi hua, rok diya " +
                    "gaya.\n" + shown.ifBlank { "(koi output nahi aaya)" }
            else -> {
                val code = try {
                    process.exitValue()
                } catch (ignored: Throwable) {
                    -1
                }
                "Exit code: $code\n" +
                    shown.ifBlank { "(koi output nahi aaya)" }
            }
        }
    }

    private fun killQuietly(process: Process) =
        ProcessTreeKill.kill(process)

    private companion object {
        const val MAX_COMMAND_CHARS = 2000
        const val MAX_OUTPUT_CHARS = 12000
    }
}

/**
 * Shell ke saath uske bachche bhi maro.
 *
 * `process.destroy()` sirf shell ko maarta hai — command ke
 * khade kiye bachche (`sleep 100 &`, pipeline ke hisse,
 * peeche chhoda kaam) zinda reh jate the: user ko "rok diya"
 * milta, par kaam peeche chalta rehta, file badalta rehta.
 * Shell marne ke baad bachche naye malik (init) ke ho jate
 * hain aur unka rishta kho jata hai, isliye pehle /proc se
 * poora ped ginna padta hai, phir sabse gehre bachche pehle.
 * Sirf shell ke vanshaj mare jate hain — apni app ya koi
 * aur process kabhi nahi. Har kadam Throwable jaal me;
 * /proc na padhe toh purana shell-only raasta.
 */
internal object ProcessTreeKill {

    // Android ke Process par pid() nahi hai, isliye shell
    // ka pid shuru karte pal /proc se pakda jata hai:
    // apni app ke bachcho ki pehle-baad suchi ka antar hi
    // naya shell hai. Taala isliye ki do shell ek saath
    // shuru hon toh antar ulajh na jaye (shell shuru karne
    // wali jagah sirf yahi do hain).
    private val startLock = Any()
    private val pidByProcess =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Process, Int>()
        )

    fun startShell(builder: ProcessBuilder): Process {
        synchronized(startLock) {
            val ownPid = android.os.Process.myPid()
            val before = childrenOf(ownPid).toSet()
            val process = builder.start()
            val fresh = childrenOf(ownPid)
                .filter { it !in before }
            val shellPid = fresh.firstOrNull { pid ->
                commandLineOf(pid).startsWith("/system/bin/sh")
            } ?: fresh.singleOrNull()
            if (shellPid != null) {
                pidByProcess[process] = shellPid
            }
            return process
        }
    }

    private fun childrenOf(parentPid: Int): List<Int> {
        val entries = try {
            java.io.File("/proc").listFiles()
        } catch (ignored: Throwable) {
            null
        } ?: return emptyList()
        return entries.mapNotNull { entry ->
            val pid = entry.name.toIntOrNull()
                ?: return@mapNotNull null
            if (parentPidOf(pid) == parentPid) pid else null
        }
    }

    private fun commandLineOf(pid: Int): String = try {
        java.io.File("/proc/$pid/cmdline")
            .readBytes().toString(Charsets.UTF_8)
            .substringBefore('\u0000')
    } catch (ignored: Throwable) {
        ""
    }

    fun kill(process: Process) {
        val rootPid = pidByProcess[process] ?: -1
        val ownPid = android.os.Process.myPid()
        if (rootPid > 1 && rootPid != ownPid) {
            // Do chakkar: pehle chakkar me mare bachcho ke
            // beech me khade hue naye bachche dusre me pakde
            // jate hain (shell abhi zinda hai, rishta bana hai).
            repeat(2) {
                val descendants = descendantsOf(rootPid)
                    .filter { it != ownPid && it != rootPid }
                if (descendants.isEmpty()) return@repeat
                // Gehre pehle: list ped ke kram me hai,
                // ulta chalao taaki malik pehle na mare.
                for (pid in descendants.asReversed()) {
                    try {
                        android.os.Process.killProcess(pid)
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }
        try {
            process.destroyForcibly()
        } catch (ignored: Throwable) {
            try {
                process.destroy()
            } catch (ignoredAgain: Throwable) {
            }
        }
    }

    /** rootPid ke saare vanshaj, malik-se-bachche kram me. */
    internal fun descendantsOf(rootPid: Int): List<Int> {
        val childrenByParent = HashMap<Int, MutableList<Int>>()
        val procDir = java.io.File("/proc")
        val entries = try {
            procDir.listFiles()
        } catch (ignored: Throwable) {
            null
        } ?: return emptyList()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            val ppid = parentPidOf(pid) ?: continue
            childrenByParent.getOrPut(ppid) { mutableListOf() }
                .add(pid)
        }
        val out = mutableListOf<Int>()
        val seen = HashSet<Int>()
        fun walk(parent: Int) {
            for (child in childrenByParent[parent].orEmpty()) {
                if (seen.add(child)) {
                    out.add(child)
                    walk(child)
                }
            }
        }
        walk(rootPid)
        return out
    }

    /**
     * /proc/<pid>/stat se malik pid. Naam koshthak me hota
     * hai aur usme jagah/koshthak aa sakte hain, isliye
     * aakhri ')' ke baad ke hisse padhte hain:
     * state ppid ...
     */
    private fun parentPidOf(pid: Int): Int? = try {
        val stat = java.io.File("/proc/$pid/stat")
            .readText(Charsets.UTF_8)
        val rest = stat.substringAfterLast(')').trim()
        rest.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
    } catch (ignored: Throwable) {
        null
    }
}

/**
 * Background process registry (Hermes process_registry ka phone
 * roop). terminal_run background=true se shuru kaam yaha rehta
 * hai — process_output se natija, process_kill se rokna.
 *
 * Jaan-bujh kar seemayein:
 * - Adhiktam 5 chalte kaam ek saath; purane pure hue hat jate
 *   hain (aakhri 10 yaad). App band ho toh kaam bhi band —
 *   koi chhupa daemon nahi.
 * - Output aakhri 12k akshar hi rehta hai (lamba kaam memory
 *   nahi khayega). Command hamesha anumati dabbe se shuru
 *   hota hai (terminal_run ka hi niyam); peeche se shuru
 *   kabhi nahi.
 */
object ProcessRegistry {

    class Entry(
        val id: Int,
        val command: String,
        val process: Process,
        val startedAt: Long
    ) {
        val output = StringBuilder()
        @Volatile var exitCode: Int? = null
    }

    private val entries = LinkedHashMap<Int, Entry>()
    private var nextId = 1
    private const val MAX_RUNNING = 5
    private const val MAX_KEPT = 10
    private const val MAX_OUTPUT_CHARS = 12_000

    @Synchronized
    fun start(context: Context, command: String): String {
        prune()
        val running = entries.values.count { it.process.isAlive }
        if (running >= MAX_RUNNING) {
            return "Pehle se $running kaam chal rahe hain (seema " +
                "$MAX_RUNNING). process_list dekho, koi rok kar phir " +
                "shuru karo."
        }
        val workspace = Workspace(context).root
        val process = try {
            ProcessTreeKill.startShell(
                ProcessBuilder("/system/bin/sh", "-c", command)
                .directory(workspace)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = workspace.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin"
                    environment()["TERM"] = "dumb"
                }
            )
        } catch (error: Throwable) {
            return "Shell shuru nahi hua: " +
                (error.message ?: error.javaClass.simpleName)
        }
        try {
            process.outputStream.close()
        } catch (ignored: Throwable) {
        }
        val entry = Entry(nextId++, command, process,
            System.currentTimeMillis())
        entries[entry.id] = entry
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { stream ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        synchronized(entry.output) {
                            entry.output.append(buffer, 0, read)
                            if (entry.output.length > MAX_OUTPUT_CHARS) {
                                entry.output.delete(
                                    0,
                                    entry.output.length - MAX_OUTPUT_CHARS
                                )
                            }
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
            entry.exitCode = try {
                process.waitFor()
            } catch (ignored: Throwable) {
                -1
            }
        }
        reader.isDaemon = true
        reader.start()
        return "Kaam peeche shuru ho gaya, id ${entry.id}. " +
            "Natija process_output(id=${entry.id}) se, rokna ho " +
            "toh process_kill(id=${entry.id})."
    }

    @Synchronized
    fun list(): String {
        prune()
        if (entries.isEmpty()) return "Koi peeche wala kaam nahi hai."
        val now = System.currentTimeMillis()
        return entries.values.joinToString("\n") { entry ->
            val state = if (entry.process.isAlive) {
                "chal raha hai, ${(now - entry.startedAt) / 1000}s se"
            } else {
                "pura, exit code ${entry.exitCode ?: "?"}"
            }
            "#${entry.id} [$state] ${entry.command.take(80)}"
        }
    }

    @Synchronized
    fun output(id: Int): String {
        val entry = entries[id]
            ?: return "Id $id wala kaam nahi mila. process_list dekho."
        val text = synchronized(entry.output) {
            entry.output.toString()
        }.trim()
        val state = if (entry.process.isAlive) {
            "abhi chal raha hai"
        } else {
            "pura ho gaya, exit code ${entry.exitCode ?: "?"}"
        }
        return "Kaam #${entry.id} ($state):\n" +
            text.ifBlank { "(abhi koi output nahi aaya)" }
    }

    /** Anumati dabbe ke liye asal command + haal, sirf id nahi. */
    @Synchronized
    fun describe(id: Int): String {
        val entry = entries[id]
            ?: return "Id $id wala kaam nahi mila — rokne ko kuch nahi hai."
        val state = if (entry.process.isAlive) {
            "abhi chal raha hai"
        } else {
            "pehle se pura hai (exit code ${entry.exitCode ?: "?"})"
        }
        return "Background kaam #${entry.id} ($state) roku?\n\n" +
            entry.command
    }

    @Synchronized
    fun kill(id: Int): String {
        val entry = entries[id]
            ?: return "Id $id wala kaam nahi mila. process_list dekho."
        if (!entry.process.isAlive) {
            return "Kaam #${entry.id} pehle se pura hai " +
                "(exit code ${entry.exitCode ?: "?"})."
        }
        ProcessTreeKill.kill(entry.process)
        return "Kaam #${entry.id} rok diya gaya."
    }

    /** Pure hue purane kaam hatao — suchi phoolti nahi. */
    private fun prune() {
        val done = entries.values.filter { !it.process.isAlive }
        val excess = entries.size - MAX_KEPT
        if (excess > 0) {
            done.take(excess).forEach { entries.remove(it.id) }
        }
    }
}

class ProcessListTool : Tool {
    override val name = "process_list"
    override val description =
        "List background terminal jobs started with " +
            "terminal_run background=true, with their ids and state."
    override suspend fun run(argsJson: String): String =
        ProcessRegistry.list()
}

class ProcessOutputTool : Tool {
    override val name = "process_output"
    override val description =
        "Read the latest output of a background terminal job by id."
    override val parametersJson =
        """{"type":"object","properties":{"id":{"type":"integer","description":"Process id from terminal_run"}},"required":["id"]}"""
    override suspend fun run(argsJson: String): String {
        val id = ToolArgs.long(ToolArgs.parse(argsJson), "id", -1L)
            .toInt()
        return ProcessRegistry.output(id)
    }
}

class ProcessKillTool : Tool {
    override val name = "process_kill"
    override val description =
        "Stop a background terminal job by id. The user approves first."
    override val parametersJson =
        """{"type":"object","properties":{"id":{"type":"integer","description":"Process id from terminal_run"}},"required":["id"]}"""
    override val needsApproval = true
    override val rememberApproval = false
    override fun approvalSummary(argsJson: String): String {
        val id = ToolArgs.long(ToolArgs.parse(argsJson), "id", -1L)
        return ProcessRegistry.describe(id.toInt())
    }
    override suspend fun run(argsJson: String): String {
        val id = ToolArgs.long(ToolArgs.parse(argsJson), "id", -1L)
            .toInt()
        return ProcessRegistry.kill(id)
    }
}
