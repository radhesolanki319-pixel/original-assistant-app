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
            "Jobs started with & inside the command are waited " +
            "for and stopped with it — nothing keeps running " +
            "hidden. Prefer the file tools for reading/writing " +
            "files. For a long job set background=true and poll " +
            "process_output; stop it with process_kill."

    override val parametersJson =
        """{"type":"object","properties":{"command":{"type":"string","description":"The shell command to run"},"timeout_sec":{"type":"integer","description":"Seconds to wait, 5-120, default 30"},"background":{"type":"boolean","description":"true = start and return a process id immediately; check with process_output, stop with process_kill"}},"required":["command"]}"""

    override val needsApproval = true

    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val command = ToolArgs.string(args, "command").trim()
        if (command.length > MAX_COMMAND_CHARS) {
            return "Command hadd se lamba hai (${command.length} akshar, " +
                "seema $MAX_COMMAND_CHARS) — yeh chalega hi nahi."
        }
        // Peeche wala roop dabbe me saaf dikhe — pehle user ko
        // aam command lagta tha, par kaam bina samay-seema
        // peeche chalta rehta tha.
        val mode = if (ToolArgs.bool(args, "background")) {
            "PEECHE chalega (background), adhiktam " +
                "${ProcessRegistry.MAX_BACKGROUND_MINUTES} minute, " +
                "phir khud ruk jayega. process_kill se pehle bhi " +
                "rok sakte ho."
        } else {
            val timeoutSec = ToolArgs.long(args, "timeout_sec", 30L)
                .coerceIn(5L, 120L)
            "Saamne chalega, samay-seema $timeoutSec second."
        }
        return "Run this command in the workspace?\n$mode\n\n" + command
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
                ProcessBuilder(
                    "/system/bin/sh", "-c",
                    ProcessTreeKill.wrapCommand(command)
                )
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

        // Chalte samay bachcho ki pehchan (pid + shuru-samay)
        // yaad rakho: shell `exit` karke nikal jaye toh
        // bachche naye malik ke ho jate hain aur ped se
        // kho jate hain — yaad wale phir bhi roke ja sakte
        // hain (shuru-samay milan se pid-dohra wala begunah
        // nahi marta).
        val remembered = HashMap<Int, Long>()
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        var timedOut = false
        try {
            while (process.isAlive) {
                remembered.putAll(
                    ProcessTreeKill.snapshotDescendants(process)
                )
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() > deadline) {
                    timedOut = true
                    break
                }
                Thread.sleep(100L)
            }
        } catch (cancelled: CancellationException) {
            killQuietly(process)
            ProcessTreeKill.killRemembered(remembered)
            throw cancelled
        }
        if (timedOut) killQuietly(process)
        ProcessTreeKill.killRemembered(remembered)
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

    /**
     * Command ko lapeto taaki `&` wala bachcha shell ke
     * peeche chhup kar zinda na rahe:
     * - Ant me `wait`: aam haal me shell tab tak zinda
     *   rehta hai jab tak peeche wala kaam pura na ho —
     *   foreground me samay-seema use rokegi, background
     *   me registry sach dikhayegi aur process_kill
     *   ped samet marega. Pehle `sleep 100 &` par shell
     *   turant nikal jata tha, "pura" dikhta tha, aur
     *   bachcha bina kisi rok ke chalta rehta tha.
     * - EXIT trap: command khud `exit` kare toh bhi
     *   peeche wale kaam ped samet marte hain (jis shell
     *   me trap par jobs suchi bachi rehti hai; na bache
     *   toh Kotlin wala yaad-jaal hai).
     * - Asal exit code waisa hi lautta hai.
     * Anumati dabbe me user ko asal command hi dikhta hai;
     * lapet sirf andar ki hai.
     */
    fun wrapCommand(command: String): String =
        "__jenna_kill_one() {\n" +
            "  local __target=\$1 __d __pid __comm __state __ppid __rest\n" +
            "  for __d in /proc/[0-9]*; do\n" +
            "    __ppid=\"\"\n" +
            "    read __pid __comm __state __ppid __rest " +
            "< \"\$__d/stat\" 2>/dev/null\n" +
            "    if [ \"\$__ppid\" = \"\$__target\" ]; then " +
            "__jenna_kill_one \"\$__pid\"; fi\n" +
            "  done\n" +
            "  kill \"\$__target\" 2>/dev/null\n" +
            "}\n" +
            "__jenna_cleanup() {\n" +
            "  local __j\n" +
            "  for __j in \$(jobs -p); do " +
            "__jenna_kill_one \"\$__j\"; done\n" +
            "}\n" +
            "trap __jenna_cleanup EXIT\n" +
            command + "\n" +
            "__jenna_rc=\$?\n" +
            "wait\n" +
            "exit \$__jenna_rc"

    /**
     * Shell ke abhi ke vanshaj: pid -> shuru-samay
     * (/proc stat ka starttime). Shell marne ke baad
     * bhi pehchan pakki rehti hai.
     */
    fun snapshotDescendants(process: Process): Map<Int, Long> {
        val rootPid = pidByProcess[process] ?: return emptyMap()
        if (rootPid <= 1) return emptyMap()
        val out = HashMap<Int, Long>()
        for (pid in descendantsOf(rootPid)) {
            val started = startTimeOf(pid)
            if (started != null) out[pid] = started
        }
        return out
    }

    /**
     * Yaad rakhe bachcho me jo abhi zinda hain (pid +
     * shuru-samay dono milein) unhe roko. Aam pura hue
     * kaam ke bachche pehle se mare hote hain — un par
     * kuch nahi hota, aur wahi pid kisi naye process ko
     * mila ho toh shuru-samay na milne se woh bachta hai.
     */
    fun killRemembered(remembered: Map<Int, Long>) {
        val ownPid = android.os.Process.myPid()
        for ((pid, started) in remembered) {
            if (pid <= 1 || pid == ownPid) continue
            if (startTimeOf(pid) != started) continue
            try {
                android.os.Process.killProcess(pid)
            } catch (ignored: Throwable) {
            }
        }
    }

    /** /proc/<pid>/stat ka starttime (field 22). */
    private fun startTimeOf(pid: Int): Long? = try {
        val stat = java.io.File("/proc/$pid/stat")
            .readText(Charsets.UTF_8)
        // Naam ke baad: state(3) ppid(4) ... starttime(22)
        // — isliye tukdo me 19va.
        stat.substringAfterLast(')').trim()
            .split(Regex("\\s+")).getOrNull(19)?.toLongOrNull()
    } catch (ignored: Throwable) {
        null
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
        @Volatile var timedOut: Boolean = false
    }

    private val entries = LinkedHashMap<Int, Entry>()
    private var nextId = 1
    const val MAX_BACKGROUND_MINUTES = 30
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
                ProcessBuilder(
                    "/system/bin/sh", "-c",
                    ProcessTreeKill.wrapCommand(command)
                )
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
        // Nigrani: chalte samay bachcho ki pehchan yaad
        // rakho; shell nikal jaye (exit wala raasta) toh
        // bache hue bachche roko — warna registry "pura"
        // dikhati aur kaam chhup kar chalta rehta.
        val watcher = Thread {
            val remembered = HashMap<Int, Long>()
            // Pakki deadline: peeche wala kaam hamesha ke liye
            // nahi chalega (battery + 5 jagah band). Samay pura
            // ho toh ped samet rukta hai.
            val deadline = entry.startedAt +
                MAX_BACKGROUND_MINUTES * 60_000L
            try {
                while (process.isAlive) {
                    remembered.putAll(
                        ProcessTreeKill.snapshotDescendants(process)
                    )
                    if (System.currentTimeMillis() > deadline) {
                        entry.timedOut = true
                        ProcessTreeKill.kill(process)
                        break
                    }
                    Thread.sleep(300L)
                }
            } catch (ignored: Throwable) {
            }
            try {
                ProcessTreeKill.killRemembered(remembered)
            } catch (ignored: Throwable) {
            }
        }
        watcher.isDaemon = true
        watcher.start()
        return "Kaam peeche shuru ho gaya, id ${entry.id} " +
            "(adhiktam $MAX_BACKGROUND_MINUTES minute). " +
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
            } else if (entry.timedOut) {
                "samay-seema par roka gaya " +
                    "($MAX_BACKGROUND_MINUTES minute)"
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
