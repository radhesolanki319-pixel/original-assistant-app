package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.memory.SkillStore

/**
 * App ke apne auzaar — Phase 2 ki pehli fauj.
 * Registry pehle message par banti hai (agent lazy hai),
 * app khulte hi kuch nahi banta.
 */
class BuiltinToolRegistry(
    context: Context,
    private val sessions: SessionStore? = null,
    private val memory: MemoryFiles? = null
) : ToolRegistry {

    private val appContext = context.applicationContext

    private val tools: List<Tool> by lazy {
        val workspace = Workspace(appContext)
        val web = WebTools()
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
            BrowserCloseTool(appContext)
        ) + memoryTools()
    }

    /** Phase 3: yaad + skills. Sessions/memory na mile toh khaali. */
    private fun memoryTools(): List<Tool> {
        val mem = memory ?: MemoryFiles(appContext)
        val skills = SkillStore(appContext)
        skills.seedInBackground()
        val list = mutableListOf<Tool>(
            MemorySaveTool(mem),
            SkillListTool(skills),
            SkillReadTool(skills)
        )
        sessions?.let { list.add(MemorySearchTool(it, mem)) }
        return list
    }

    override fun all(): List<Tool> = try {
        tools
    } catch (ignored: Throwable) {
        emptyList()
    }

    override fun find(name: String): Tool? = try {
        tools.firstOrNull { it.name == name }
    } catch (ignored: Throwable) {
        null
    }
}
