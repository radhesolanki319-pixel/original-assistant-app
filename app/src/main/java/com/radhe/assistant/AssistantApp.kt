package com.radhe.assistant

import android.app.Application
import com.radhe.assistant.agent.AgentEngine
import com.radhe.assistant.agent.AssistantAgent
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.core.UsageRecorder
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.providers.OwnerSeed
import com.radhe.assistant.tools.BuiltinToolRegistry
import com.radhe.assistant.ui.Theme

/**
 * App ki neev. onCreate halka hai: crash recorder + fresh install
 * par owner seed (sirf prefs aur ek Keystore encrypt). Agent,
 * database, model client — sab lazy, pehle message par bante hain.
 * App khulte hi kuch bhaari nahi banta, warna wahi purana
 * startup crash.
 */
class AssistantApp : Application() {

    val settings: SettingsStore by lazy { SettingsStore(this) }

    val sessions: SessionStore by lazy { SessionStore(this) }

    val memory: MemoryFiles by lazy { MemoryFiles(this) }

    /** Auzaar suchi — lazy, agent aur MCP server dono yahi use karte hain. */
    val tools: BuiltinToolRegistry by lazy {
        BuiltinToolRegistry(this, sessions, memory, settings)
    }

    /** Agent ka darwaza — pehli baar chhune par banta hai. */
    val agent: AgentEngine by lazy {
        AssistantAgent(
            settings, sessions,
            tools = tools,
            memory = memory,
            goalsBlock = { com.radhe.assistant.goals.GoalStore.promptBlock(this) },
            learningsBlock = {
                com.radhe.assistant.memory.LearningStore.promptBlock(this)
            },
            learningSink = { topic, lesson ->
                com.radhe.assistant.memory.LearningStore.add(this, topic, lesson)
            },
            pluginsBlock = {
                com.radhe.assistant.plugins.PluginStore.promptBlock(this)
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        // Har kadam alag jaal me: ek atke (class load ki galti
        // samet) toh bhi app khulegi aur baaki kadam chalenge.
        // Pehle yeh do bulave jaal ke bahar the — startup par
        // galti seedha app gira sakti thi.
        try {
            CrashRecorder.install(this)
        } catch (ignored: Throwable) {
        }
        try {
            UsageRecorder.init(this)
        } catch (ignored: Throwable) {
        }
        try {
            com.radhe.assistant.tools.ApprovalGate.oncePerSession =
                settings.approvalOncePerSession
        } catch (ignored: Throwable) {
        }
        try {
            Theme.apply(settings.skinId)
        } catch (ignored: Throwable) {
        }
        try {
            OwnerSeed.seedIfFresh(settings)
        } catch (ignored: Throwable) {
            // Seed atke toh bhi app chalegi.
        }
        try {
            // Full automation: sambhal, naya build jaanch aur
            // subah ka haal khud lag jate hain. Sirf WorkManager
            // me kaam dalna hai, startup halka rehta hai.
            com.radhe.assistant.automation.AutomationEngine
                .schedule(this)
        } catch (ignored: Throwable) {
        }
    }

    companion object {
        fun from(context: android.content.Context): AssistantApp =
            context.applicationContext as AssistantApp
    }
}
