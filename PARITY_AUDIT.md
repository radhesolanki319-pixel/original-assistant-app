# PARITY AUDIT — Original Assistant App vs 205-hisso ka naksha

*2026-12-11, 05:33 run. Naksha: `~/workspace/own-app-lab/PARITY_LIST.md`
(16 section, 205 hisse). Yeh app original hai — Hermes ka line-by-line
port NAHI. Isliye jaanch section-dar-section hai: kya bana hai, kya
aadha hai, kya nahi hai. **Phone saboot abhi kisi hisse ka nahi hai** —
sab "bana hai" ka matlab hai: code hai + kotlinc compile pass + CI
green. Phone par chalna sabit hona baaki hai.*

| § | Section (hisse) | Is app me haal | Saboot file |
|---|---|---|---|
| 1 | Agent Loop (29) | **Bada hissa bana**: loop, streaming, interrupt, compression Tier 1+2, auxiliary model, background review, learning graph, subagent, MoA, goals, plan mode. **Nahi/aadha**: prompt caching, native/micro compaction, Codex Responses/app-server, Bedrock/Vertex wire, fast mode, bareek retry/guardrail jaal | `agent/AssistantAgent.kt`, `Subagent.kt`, `Moa.kt`, `goals/Goals.kt` |
| 2 | Session aur State (13) | **Bana**: Room session DB, history, auto-naam, khoj (FTS5 optional + LIKE), export/import (anumati-gate, naye session). **Aadha**: bareek state jaal nahi | `memory/SessionDb.kt`, `SessionStore.kt` |
| 3 | Memory (11) | **Bana**: MEMORY/USER files, memory_save/search, learning graph. **Aadha**: bahari memory provider plugins nahi | `memory/MemoryFiles.kt`, `LearningGraph.kt` |
| 4 | Persona aur Config (7) | **Jad bana**: apni pehchan prompt me, Settings. **Bana**: persona hidayat Settings se badal sakte ho (seema-band, suraksha niyam pakke) | `core/SettingsStore.kt` |
| 5 | Providers (9) | **Bada hissa bana**: OpenAI-compatible, Anthropic native, Gemini native, taiyaar profile, backup key pool, auxiliary/MoA model. **Nahi**: Bedrock/Vertex/Codex native wire, credential pool ki bareeki | `providers/` (5 files) |
| 6 | Tools (57) | **Apni fauj bani** (~58 tool): file, web, Android, browser (7), screen control (5), cron, memory, skills, kanban, goals, MCP/plugin tools, phone ke roz ke kaam (alarm/timer/calendar/share/dial/SMS-screen), tasveer banana+dikhana, poora backup/restore. **Nahi**: Hermes ke saare 57 samooh — khaaskar terminal/code chalana (jaan-bujh kar nahi: is app me Linux mahaul nahi hai), video banana | `tools/` (11 files) |
| 7 | Skills (12) | **Bana**: SKILL.md padhna, 4 buniyadi seed, background seeding, skill_save/delete (anumati-gate). **Aadha**: badi library import nahi | `memory/SkillStore.kt` |
| 8 | Gateway/API (14) | **Jad bana**: 127.0.0.1:8643, /health, token-wala chat completions, ACP /acp. **Bana**: SSE streaming (`stream:true`); routing bareeki nahi | `gateway/GatewayServer.kt`, `AcpBridge.kt` |
| 9 | Messaging (8) | **4 darwaze bane**: Telegram, Discord, Slack, WhatsApp (webhook; tunnel lagega). **Nahi**: baaki adapters | `gateway/TelegramGateway.kt`, `ChatGateways.kt`, `WhatsAppGateway.kt` |
| 10 | Cron (8) | **Bana**: ek-baar/dohrane wala, WorkManager, Jobs screen, notification+history natija | `cron/CronJobs.kt`, `ui/JobsActivity.kt` |
| 11 | UI aur Awaaz (12) | **Bana**: dark chat, 5 skins, TTS, mic, wake word, BOARD, browser screen. **Nahi**: CLI/TUI/web dashboard (phone app me matlab nahi) | `ui/`, `voice/` |
| 12 | Plugins (13) | **Jad bana**: plugin.json ghoshna, https tool, anumati gate. **Nahi**: image/video/browser provider plugins | `plugins/Plugins.kt` |
| 13 | MCP (3) | **Bana**: client (jodo/khojo/call, anumati gate) + server darwaza POST /mcp (token, anumati gate, kharcha/ghumav wale tool band) | `mcp/Mcp.kt`, `mcp/McpServerEndpoint.kt` |
| 14 | ACP (1) | **Bana** (HTTP roop; beech ke update nahi ja sakte — imaandar seema) | `gateway/AcpBridge.kt` |
| 15 | Dev/Eval (6) | **Jad bana**: self-test jaanch (tool + Jobs button), model suchi jaanch. **Nahi**: poora eval dhaancha | `core/Diagnostics.kt`, `providers/ModelCatalog.kt` |
| 16 | Machine pehchan (2) | **Aadha**: device_info tool hai; poori platform pehchan nahi | `tools/AndroidTools.kt` |

## Seedha hisaab

- Koi bada phase baaki nahi. Har section me kuch-na-kuch asal bana hai,
  3 section (§10 cron, §14 ACP, §3 memory) takreeban pure hain.
- **205/205 ka daawa is app ke liye NAHI kiya jata.** Woh ginati Hermes
  rebuild ki hai. Is app ka nishana "pura Hermes ya jitna possible ho"
  tha — upar ki table hi imaandar tasveer hai.
- Sabse badi kami jo jaan-bujh kar hai: terminal/code chalana (woh
  environment-app track ka kaam hai, is app ka nahi).
- **Agla asal kadam code nahi, phone saboot hai:** taaza APK (v21) install,
  pehla chat jawab, phir ek-ek karke tool/yaad/cron/awaaz ki parakh.
  Jo phone par girega, wahi pehle theek hoga.
