package com.radhe.assistant.tools

import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.memory.SkillStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Yaad aur skills ke auzaar — Phase 3.
 * memory_save: pakki baat lambe samay ki yaad me.
 * memory_search: purani baatcheet (FTS5 ho toh usse, warna
 * LIKE) + yaad files, dono me khoj.
 * skill_list / skill_read: likhe hue kaam ke tareeke.
 * skill_save / skill_delete: tareeka banana/sudharna/mitana —
 * dono anumati se, kyunki skill aage ke vyavhaar ko badalti hai.
 * Sab app ke apne folder ke andar; koi anumati nahi lagti
 * (padhna aur apni yaad likhna khatarnak nahi).
 */
class MemorySaveTool(private val memory: MemoryFiles) : Tool {
    override val name = "memory_save"
    override val description =
        "Pakki, lambe samay ki baat yaad me rakho — user ki pasand, " +
            "faisla, ya kaam ki zaroori baat. Asthaayi baat mat rakho. " +
            "kind=user user ke baare me, kind=memory kaam ki baat."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"kind\":{\"type\":\"string\",\"enum\":[\"user\",\"memory\"]}," +
            "\"note\":{\"type\":\"string\",\"description\":" +
            "\"Ek chhoti saaf line me pakki baat\"}}," +
            "\"required\":[\"note\"]}"

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val kind = ToolArgs.string(args, "kind")
                .ifBlank { MemoryFiles.KIND_MEMORY }
            memory.appendNote(kind, ToolArgs.string(args, "note"))
        }
}

class MemorySearchTool(
    private val sessions: SessionStore,
    private val memory: MemoryFiles
) : Tool {
    override val name = "memory_search"
    override val description =
        "Purani baatcheet aur lambe samay ki yaad me khojo. " +
            "User purani baat puche toh jawab se pehle yeh chalao."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"query\":" +
            "{\"type\":\"string\",\"description\":\"Khojne wale shabd\"}}," +
            "\"required\":[\"query\"]}"

    override suspend fun run(argsJson: String): String {
        val query = ToolArgs.string(ToolArgs.parse(argsJson), "query")
        if (query.isBlank()) return "Khojne ke shabd khaali hain."
        val out = StringBuilder()
        val fileHits = withContext(Dispatchers.IO) { memory.search(query) }
        if (fileHits.isNotEmpty()) {
            out.append("Yaad files se:\n")
            fileHits.forEach { out.append("- ").append(it).append("\n") }
        }
        val rows = sessions.search(query, limit = 10)
        if (rows.isNotEmpty()) {
            out.append("Purani baatcheet se:\n")
            rows.forEach { row ->
                val who = if (row.role == "user") "User" else "Assistant"
                val text = row.content.replace(Regex("\\s+"), " ")
                    .trim().take(300)
                out.append("- ").append(who).append(": ").append(text)
                    .append("\n")
            }
        }
        return if (out.isEmpty()) {
            "\"$query\" par yaad me kuch nahi mila."
        } else {
            out.toString().trim()
        }
    }
}

class SkillListTool(private val skills: SkillStore) : Tool {
    override val name = "skill_list"
    override val description =
        "Kaam ke likhe hue tareekon (skills) ki suchi dekho. " +
            "Naya tarah ka kaam shuru karne se pehle suchi dekho."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{}}"

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val items = skills.list()
            if (items.isEmpty()) {
                "Abhi koi skill nahi hai."
            } else {
                items.joinToString("\n") { (name, about) ->
                    if (about.isBlank()) "- $name" else "- $name: $about"
                }
            }
        }
}

class SkillReadTool(private val skills: SkillStore) : Tool {
    override val name = "skill_read"
    override val description =
        "Ek skill ka poora tareeka padho, phir usi hisaab se kaam karo."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"name\":" +
            "{\"type\":\"string\",\"description\":\"Skill ka naam\"}}," +
            "\"required\":[\"name\"]}"

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val name = ToolArgs.string(ToolArgs.parse(argsJson), "name")
            skills.read(name)
                ?: "Skill nahi mili: $name. skill_list se suchi dekho."
        }
}

class SkillSaveTool(private val skills: SkillStore) : Tool {
    override val name = "skill_save"
    override val description =
        "Naya kaam ka tareeka (skill) banao ya purana sudharo. " +
            "Sirf tab jab user bole, ya koi pakka tareeka baar-baar " +
            "kaam aane wala ho. body me kadam-dar-kadam saaf hidayat; " +
            "rahasya (key/password) kabhi mat likho."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"name\":{\"type\":\"string\",\"description\":" +
            "\"Chhota naam, jaise web-khoj\"}," +
            "\"body\":{\"type\":\"string\",\"description\":" +
            "\"Poora tareeka, pehli line varnan\"}}," +
            "\"required\":[\"name\",\"body\"]}"
    override val needsApproval = true

    override fun approvalSummary(argsJson: String): String =
        "Skill banana/sudharna hai: " +
            ToolArgs.string(ToolArgs.parse(argsJson), "name")

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            skills.save(
                ToolArgs.string(args, "name"),
                ToolArgs.string(args, "body")
            )
        }
}

class SkillDeleteTool(private val skills: SkillStore) : Tool {
    override val name = "skill_delete"
    override val description =
        "Ek skill mitao. Sirf user ke kehne par."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"name\":" +
            "{\"type\":\"string\",\"description\":\"Skill ka naam\"}}," +
            "\"required\":[\"name\"]}"
    override val needsApproval = true

    override fun approvalSummary(argsJson: String): String =
        "Skill mitana hai (wapas nahi aayegi): " +
            ToolArgs.string(ToolArgs.parse(argsJson), "name")

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            skills.delete(
                ToolArgs.string(ToolArgs.parse(argsJson), "name")
            )
        }
}
