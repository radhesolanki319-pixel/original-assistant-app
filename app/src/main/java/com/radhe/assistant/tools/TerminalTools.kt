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
            "Prefer the file tools for reading/writing files."

    override val parametersJson =
        """{"type":"object","properties":{"command":{"type":"string","description":"The shell command to run"},"timeout_sec":{"type":"integer","description":"Seconds to wait, 5-120, default 30"}},"required":["command"]}"""

    override val needsApproval = true

    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val command = ToolArgs.string(ToolArgs.parse(argsJson), "command")
            .trim()
        return "Run this command in the workspace?\n\n" +
            command.take(MAX_COMMAND_CHARS)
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
        return withContext(Dispatchers.IO) {
            runCommand(command, timeoutSec)
        }
    }

    private suspend fun runCommand(
        command: String,
        timeoutSec: Long
    ): String {
        val workspace = Workspace(appContext).root
        val process = try {
            ProcessBuilder("/system/bin/sh", "-c", command)
                .directory(workspace)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = workspace.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin"
                    environment()["TERM"] = "dumb"
                }
                .start()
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

    private fun killQuietly(process: Process) {
        try {
            process.destroyForcibly()
        } catch (ignored: Throwable) {
            try {
                process.destroy()
            } catch (ignoredAgain: Throwable) {
            }
        }
    }

    private companion object {
        const val MAX_COMMAND_CHARS = 2000
        const val MAX_OUTPUT_CHARS = 12000
    }
}
