# Jenna Merge — saari Jenna repos mila kar ek Jenna

User order (2026-12-11): "Isme meri Jenna daalo. GitHub par Jenna
wali bohot repo hai, un sab repo ko mila kar ek Jenna banao aur
isme daal lo." Ye file usi ka hisaab hai — kis repo se kya liya,
kya chhoda aur kyun. App ab **Jenna** hai (package wahi
`com.radhe.assistant`, taaki purana install/data bacha rahe).

## Kis repo se kya liya

| Repo | Kya liya |
|---|---|
| **Rin** (`ChatAgents.kt`) | Jenna ki rooh: ghar-wali saathi, chhote jawab (1-3 vaakya), "tum" (aap nahi), ladki grammar lock + misaalein, mood tag `[mood:khush]` (khush/gussa/sharma/udaas/pyaar/normal), diary-yaad, naam kabhi-kabhi, overacting band |
| **jenna-ai-assistant-v2** (`ChatViewModel.kt`) | Warm companion persona (ek pakka andaaz, mode-switch nahi), mood state jo baatcheet se badle, anti-robotic boli ("Certainly/As an AI" band), language continuity, memory priority (abhi ki baat > haal ki baatcheet > purani yaad) |
| **Jenna_android-web** (`promptBuilder.ts`) | Hinglish mastery (technical shabd English me), bhasha badalne ka elaan nahi, kaam ke hisaab se andaaz (casual/technical/emotional), jhoothi yaad kabhi nahi |
| **Jenna.anti** (`personality.py`, `antigravity_agent.py`) | Ladki grammar invariant, seedhi sachhi baat, awaaz ki pasand **hi-IN-SwaraNeural** (phone par usi rang ki Hindi female TTS voice) |
| **Jenna-ai-final** (`promptBuilder.ts`) | Yaad par grounding, taaza baat auzaar se jaanchna, crisp Hinglish |
| **jenna-bridge** (README protocol) | Mailbox protocol pura: inbox/outbox, HMAC-SHA256 dastakhat, allowlist kind (koi shell nahi) → naye tools `bridge_send` / `bridge_check` |
| **jenna-cloud-worker** (`app.py`) | Cloud compute ka raasta: `POST /api/terminal` → naya tool `cloud_run` (anumati-gate). Pata Settings se |
| **AntiGem** | Jenna app ka asal base (Termux mahol) — is app me woh mahol nahi aaya (ye native app hai); pehchan/andaaz upar walo se aaya |
| **jenna.Super-ai / jenna-ai-assistant / jenna-ai-assistant-latest** | Ek hi vansh (v2 ke purane roop); personality modes (Companion/Girl/Woman/GF/Wife/Friend) dekhe — v2 ne khud mode-switch hataya tha, isliye ek pakka companion andaaz rakha |
| **Rin-Companion** | AndroidHarness base — code nahi liya (is app ka apna native code hai) |
| **jenna_asssten.v3** | Sirf README, koi code nahi — kuch nahi liya |
| **JENNA_PLAN.md** (VM docs) | Aadatein: diary-memory, subah briefing, kharcha diary → 3 nayi seeded skills (`jenna-diary`, `subah-briefing`, `kharcha-diary`) |

## Kya chhoda aur kyun

- **JARVIS/Boss/Sir wala andaaz** (Jenna-ai-final Trinity, Jenna.anti
  "Boss") — user ka saaf order: is app me Jenna hi pehchan hai,
  JARVIS/Boss nahi chalega.
- **Unhinged/unfiltered hissa** (Rin prompt) — suraksha niyam
  pehchan se upar rehte hain.
- **Pet names zabardasti** — Jenna.anti mana karta hai,
  android-web kabhi-kabhi kehta hai; beech ka raasta: apnapan
  hai, har line me naam/pet-name nahi, technical kaam me bilkul nahi.
- **Cloud worker ka hardcoded number** (`app.py` me tha) — nahi
  liya, koi number code me nahi hai.
- **State videos / 3D model** — user ne pehle reject kiye the;
  chehra sirf uski asal reference photo se hai.
- **Rin ki 3,784 skill-library** — is app ki apni skill vyavastha
  hai; kachra nahi bhara. Kaam ki Jenna aadatein upar wali
  3 skills me aa gayi.

## App me kya laga (v22)

1. **Naam**: app label "Jenna", chat header "Jenna", notification
   "Jenna yahi hai", wake word default "hey jenna" (purana stored
   shabd bhi chalta rahega).
2. **Chehra**: user ki asal reference photo
   (`~/workspace/user/files/186001_3_v7ak.png`) se kata chehra —
   chat header me gol avatar + launcher icon (adaptive + legacy).
   Naya chehra nahi banaya.
3. **Pehchan**: `agent/JennaPersona.kt` — upar wali saari baaton
   ka sangam; purana placeholder system prompt hata.
4. **Mood**: har jawab ke shuru ka `[mood:...]` tag kaat kar
   Settings me bachta hai, user ko dikhta nahi, agle turn me
   mood wahi se jaari rehta hai.
5. **Awaaz**: Hindi female voice (Swara rang), rate 0.98, pitch
   1.05; mood tag awaaz me nahi padha jata; awaaz wale jawab me
   naam na lene ki hidayat prompt me pakki.
6. **Ladki grammar** app ke apne status/hint shabdon me bhi
   ("dekh rahi hu", "jawab dungi").
7. **Naye tools**: `bridge_send` (anumati-gate), `bridge_check`,
   `cloud_run` (anumati-gate). Bridge token/secret tijori
   (Keystore) me, Settings se; bina unke imaandar mana.
8. **Skills**: `jenna-diary`, `subah-briefing`, `kharcha-diary`
   seed (purane install par bhi, user ki badli skill nahi mitegi).

## Pakke niyam waisi ke waise

Startup halka, agent lazy, catch(Throwable), FTS5 optional,
pakki chaabi, dark mode, saaf chat, stored provider/model/key
kabhi reset nahi, koi plaintext key nahi, seed sirf fresh
install. Hermes repo aur agent-env-app ko haath nahi laga.

## Imaandar seema

Phone parakh baaki hai: Jenna ka pehla jawab, mood badalna,
chehra/icon, awaaz, bridge (token/secret dalne ke baad) aur
cloud worker (pata dalne ke baad) — ye sab phone par hi sabit
hoga. Bridge ke liye user ko jenna-bridge repo ka fine-grained
PAT (Contents RW) aur HMAC secret Settings me dalna hoga.
