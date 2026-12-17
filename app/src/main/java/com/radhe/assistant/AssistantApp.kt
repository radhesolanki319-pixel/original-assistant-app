package com.radhe.assistant

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import com.radhe.assistant.agent.AgentEngine
import com.radhe.assistant.agent.AssistantAgent
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.core.UsageRecorder
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.tools.BuiltinToolRegistry
import com.radhe.assistant.ui.JennaActivity
import com.radhe.assistant.ui.Theme

/**
 * App ki neev. onCreate halka hai: sirf crash recorder. Agent,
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

    // Saamne wali screenon ki ginati: zero = app peeche
    // gaya (app-lock ki ghadi yahi se chalti hai). Screen
    // ke andar idhar-udhar jaane par ginati zero nahi hoti.
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        try {
            registerActivityLifecycleCallbacks(
                object : ActivityLifecycleCallbacks {
                    override fun onActivityStarted(
                        activity: Activity
                    ) {
                        // Ginati pehle pakki, tala-jaanch
                        // apne jaal me: jaanch phenke toh
                        // ginati atki rehti thi aur peeche
                        // jaane ki ghadi (tala) galat
                        // chalti thi.
                        val first = startedActivities == 0
                        startedActivities++
                        if (first) {
                            try {
                                AppLock.onAppForeground(activity)
                            } catch (ignored: Throwable) {
                            }
                        }
                    }

                    override fun onActivityStopped(
                        activity: Activity
                    ) {
                        startedActivities =
                            maxOf(0, startedActivities - 1)
                        if (startedActivities == 0) {
                            try {
                                AppLock.onAppBackground()
                            } catch (ignored: Throwable) {
                            }
                        }
                    }

                    override fun onActivityResumed(
                        activity: Activity
                    ) {
                        try {
                            // Recents tasveer me chat/settings
                            // nahi dikhega (screenshot band
                            // nahi hota, sirf recents wala).
                            if (android.os.Build.VERSION.SDK_INT >=
                                33
                            ) {
                                activity.setRecentsScreenshotEnabled(
                                    false
                                )
                            }
                            // Tala laga ho toh Jenna ke alawa
                            // koi screen saamne nahi aayegi —
                            // widget/recents/process-restore
                            // sab yahi rukte hain, PIN wali
                            // screen khulti hai.
                            if (activity !is JennaActivity &&
                                AppLock.isLocked(activity)
                            ) {
                                activity.startActivity(
                                    Intent(
                                        activity,
                                        JennaActivity::class.java
                                    ).addFlags(
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    )
                                )
                                activity.finish()
                            }
                        } catch (ignored: Throwable) {
                        }
                    }

                    override fun onActivityCreated(
                        activity: Activity,
                        state: Bundle?
                    ) {
                    }

                    override fun onActivityPaused(
                        activity: Activity
                    ) {
                    }

                    override fun onActivitySaveInstanceState(
                        activity: Activity,
                        state: Bundle
                    ) {
                    }

                    override fun onActivityDestroyed(
                        activity: Activity
                    ) {
                    }
                }
            )
        } catch (ignored: Throwable) {
        }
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
