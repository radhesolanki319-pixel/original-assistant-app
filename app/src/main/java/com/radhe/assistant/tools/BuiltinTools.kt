package com.radhe.assistant.tools

import android.content.Context

/**
 * App ke apne auzaar — Phase 2 ki pehli fauj.
 * Registry pehle message par banti hai (agent lazy hai),
 * app khulte hi kuch nahi banta.
 */
class BuiltinToolRegistry(context: Context) : ToolRegistry {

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
            ClipboardTool(appContext)
        )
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
