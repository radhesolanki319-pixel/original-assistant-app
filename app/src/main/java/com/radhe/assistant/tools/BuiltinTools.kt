package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.memory.SkillStore
import com.radhe.assistant.kanban.KanbanAddTool
import com.radhe.assistant.kanban.KanbanDeleteTool
import com.radhe.assistant.kanban.KanbanListTool
import com.radhe.assistant.kanban.KanbanMoveTool
import com.radhe.assistant.mcp.McpAddTool
import com.radhe.assistant.mcp.McpListTool
import com.radhe.assistant.mcp.McpRefreshTool
import com.radhe.assistant.mcp.McpRemoveTool
import com.radhe.assistant.agent.AskModelsTool
import com.radhe.assistant.agent.DelegateTaskTool
import com.radhe.assistant.agent.MakePlanTool
import com.radhe.assistant.core.SelfTestTool
import com.radhe.assistant.core.UsageReportTool
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.ListModelsTool
import com.radhe.assistant.goals.GoalAddTool
import com.radhe.assistant.goals.GoalCompleteTool
import com.radhe.assistant.goals.GoalDeleteTool
import com.radhe.assistant.goals.GoalListTool
import com.radhe.assistant.goals.GoalProgressTool
import com.radhe.assistant.memory.LearningAddTool
import com.radhe.assistant.memory.LearningDeleteTool
import com.radhe.assistant.memory.LearningListTool
import com.radhe.assistant.memory.LearningSearchTool
import com.radhe.assistant.mcp.mcpRemoteTools
import com.radhe.assistant.plugins.PluginInstallTool
import com.radhe.assistant.plugins.PluginListTool
import com.radhe.assistant.plugins.PluginRemoveTool
import com.radhe.assistant.plugins.pluginTools

/**
 * App ke apne auzaar — Phase 2 ki pehli fauj.
 * Registry pehle message par banti hai (agent lazy hai),
 * app khulte hi kuch nahi banta.
 */
class BuiltinToolRegistry(
    context: Context,
    private val sessions: SessionStore? = null,
    private val memory: MemoryFiles? = null,
    private val settings: SettingsStore? = null
) : ToolRegistry {

    private val appContext = context.applicationContext

    private val tools: List<Tool> by lazy {
        val workspace = Workspace(appContext)
        val web = WebTools()
        val jenna = JennaTools(appContext)
        listOf(
            ListFilesTool(workspace),
            ReadFileTool(workspace),
            WriteFileTool(workspace),
            DeleteFileTool(workspace),
            web.SearchTool(),
            web.FetchTool(),
            DeviceInfoTool(appContext),
            OpenUrlTool(appContext),
            OpenAppTool(appContext),
            ClipboardTool(appContext),
            CronCreateTool(appContext),
            CronListTool(appContext),
            CronDeleteTool(appContext),
            BrowserOpenTool(appContext),
            BrowserReadTool(),
            BrowserClickTool(),
            BrowserTypeTool(),
            BrowserScrollTool(),
            BrowserBackTool(),
            BrowserCloseTool(appContext),
            KanbanAddTool(appContext),
            KanbanListTool(appContext),
            KanbanMoveTool(appContext),
            KanbanDeleteTool(appContext),
            McpAddTool(appContext),
            McpListTool(appContext),
            McpRemoveTool(appContext),
            McpRefreshTool(appContext),
            SpeakTool(appContext),
            StopSpeakingTool(),
            GoalAddTool(appContext),
            GoalListTool(appContext),
            GoalProgressTool(appContext),
            GoalCompleteTool(appContext),
            GoalDeleteTool(appContext),
            LearningAddTool(appContext),
            LearningSearchTool(appContext),
            LearningListTool(appContext),
            LearningDeleteTool(appContext),
            PluginListTool(appContext),
            PluginInstallTool(appContext),
            PluginRemoveTool(appContext),
            ScreenReadTool(),
            ScreenTapTool(),
            ScreenTypeTool(),
            ScreenScrollTool(),
            ScreenGlobalTool(),
            SelfTestTool(appContext),
            UsageReportTool(appContext),
            AskUserTool(),
            SetAlarmTool(appContext),
            SetTimerTool(appContext),
            CalendarEventTool(appContext),
            ShareTextTool(appContext),
            DialNumberTool(appContext),
            SmsComposeTool(appContext),
            ShizukuStatusTool(appContext),
            MusicControlTool(appContext),
            ShowImageTool(appContext),
            PlayVideoTool(appContext),
            ToolSearchTool { all() },
            BackupCreateTool(appContext),
            BackupListTool(appContext),
            BackupRestoreTool(appContext),
            jenna.BridgeSendTool(),
            jenna.BridgeCheckTool(),
            jenna.CloudRunTool(),
            // Hermes-taakat (2026-12-11): todo, patch, search, checkpoint.
            TodoAddTool(appContext),
            TodoListTool(appContext),
            TodoDoneTool(appContext),
            TodoDeleteTool(appContext),
            PatchFileTool(appContext, workspace),
            SearchFilesTool(workspace),
            CheckpointListTool(appContext),
            CheckpointRollbackTool(appContext, workspace),
            TerminalRunTool(appContext),
            JavascriptRunTool(appContext),
            RecordAudioTool(appContext),
            DownloadFileTool(appContext),
            ProcessListTool(),
            ProcessOutputTool(),
            ProcessKillTool()
        ) + memoryTools() + agentTools()
    }

    /**
     * Phase 10: subagent + plan. Settings mile tabhi — bina
     * provider ke yeh auzaar model ko dikhte hi nahi.
     * Subagent ko auzaar isi registry se milte hain (band
     * suchi Subagent.kt me hai).
     */
    private fun agentTools(): List<Tool> {
        val store = settings ?: return emptyList()
        return listOf(
            ListModelsTool(store),
            ImageGenerateTool(appContext, store),
            TranscribeFileTool(appContext, store),
            VideoGenerateTool(appContext, store),
            DelegateTaskTool(store) { all() },
            MakePlanTool(appContext, store),
            AskModelsTool(store)
        )
    }

    /** Phase 3: yaad + skills. Sessions/memory na mile toh khaali. */
    private fun memoryTools(): List<Tool> {
        val mem = memory ?: MemoryFiles(appContext)
        val skills = SkillStore(appContext)
        skills.seedInBackground()
        val list = mutableListOf<Tool>(
            MemorySaveTool(mem),
            SkillListTool(skills),
            SkillReadTool(skills),
            SkillSaveTool(skills),
            SkillDeleteTool(skills),
            SkillInstallTool(skills)
        )
        sessions?.let {
            list.add(MemorySearchTool(it, mem))
            val workspace = Workspace(appContext)
            list.add(SessionExportTool(it, workspace))
            list.add(SessionImportTool(it, workspace))
        }
        return list
    }

    // Phase 8: MCP bahari tools cache file se har baar taaza —
    // naya server judte hi agle message se uske tools milte hain,
    // bina app band kiye. Network yaha kabhi nahi lagta.
    /**
     * Powers screen ke switch: band power ke tools suchi se
     * hat jate hain, agent unhe dekh hi nahi pata. Baaki tools
     * (phone, goals, kanban, MCP, backup...) hamesha chalu.
     */
    private fun powerOf(toolName: String): String? = when {
        toolName in setOf(
            "list_files", "read_file", "write_file", "delete_file",
            "patch_file", "search_files", "checkpoint_list",
            "checkpoint_rollback", "todo_add", "todo_list",
            "todo_done", "todo_delete", "session_export",
            "session_import"
        ) -> "file"
        toolName == "web_search" || toolName == "web_fetch" ||
            toolName == "download_file" ||
            toolName == "open_url" || toolName.startsWith("browser_") -> "web"
        toolName.startsWith("memory_") ||
            toolName.startsWith("learning_") -> "memory"
        toolName.startsWith("cron_") -> "cron"
        toolName == "show_image" || toolName == "image_generate" ||
            toolName == "video_generate" || toolName == "play_video" -> "photo"
        toolName == "speak" || toolName == "stop_speaking" ||
            toolName == "transcribe_file" ||
            toolName == "record_audio" -> "voice"
        toolName.startsWith("skill_") -> "skills"
        toolName == "terminal_run" || toolName.startsWith("process_") ||
            toolName == "javascript_run" -> "terminal"
        else -> null
    }

    override fun all(): List<Tool> {
        // Har hissa alag jaal me: ek hissa gire (bahari
        // suchi, ek power jaanch) toh baaki auzaar bache
        // rahein — pehle ek galti par poori suchi khaali
        // ho jati thi aur agent bina auzaar ke reh jata tha.
        val base = try {
            tools
        } catch (ignored: Throwable) {
            emptyList()
        }
        val external = try {
            mcpRemoteTools(appContext)
        } catch (ignored: Throwable) {
            emptyList()
        } + try {
            pluginTools(appContext)
        } catch (ignored: Throwable) {
            emptyList()
        }
        // Dohra tool naam (plugin ke andar do baar, ya
        // saaf-naam takraav) teeno provider par poori
        // maang 400 kar deta tha — pehla wala rakho.
        return (base + external).distinctBy { it.name }
            .filter { tool -> powerEnabled(tool) }
    }

    private fun powerEnabled(tool: Tool): Boolean {
        val store = settings
        val power = powerOf(tool.name)
        return if (power == null || store == null) {
            // Bina-shreni wala auzaar hamesha chalu;
            // settings hi na ho toh purana vyavhaar.
            true
        } else {
            try {
                store.isPowerEnabled(power)
            } catch (ignored: Throwable) {
                // Settings padhai gire toh shreni wala
                // auzaar band maano: pehle galti par
                // sab khul jata tha — user ne band
                // ki power (terminal/file/web) galti
                // ke pal chup-chaap chalu ho jati thi.
                false
            }
        }
    }

    override fun find(name: String): Tool? = try {
        // Pehle apne (lazy) auzaar: har find par
        // MCP/plugin suchi dobara padhna (file IO +
        // parse) bekaar tha jab naam apna hi ho.
        // Apna auzaar mile par power band ho toh
        // jawab null hi hai (all() me distinctBy
        // pehle apna rakhta, phir filter use
        // hatata — bahari wahi-naam wala bhi nahi
        // aata tha), isliye bahari scan tab bhi
        // nahi hoga.
        val base = try {
            tools
        } catch (ignored: Throwable) {
            emptyList()
        }
        val own = base.firstOrNull { it.name == name }
        if (own != null) {
            if (powerEnabled(own)) own else null
        } else {
            val external = try {
                mcpRemoteTools(appContext)
            } catch (ignored: Throwable) {
                emptyList()
            } + try {
                pluginTools(appContext)
            } catch (ignored: Throwable) {
                emptyList()
            }
            external.firstOrNull { it.name == name }
                ?.takeIf { powerEnabled(it) }
        }
    } catch (ignored: Throwable) {
        null
    }
}
