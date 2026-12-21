// Jenna relay — Muse ko bina Tailscale app ke Jenna tak
// pahunchane wala beech ka server (user order 2026-12-17:
// "Tailscale app kyun install karun").
//
// Kaise chalta hai:
// - Jenna khud is relay se lambi judai (long-poll) rakhti
//   hai: POST /door/poll, chaabi ke saath.
// - Muse relay par wahi maang bhejti hai jo woh darwaze
//   par bhejti thi: GET /muse/status, POST /muse/music
//   aadi, chaabi (Bearer) ke saath.
// - Relay chaabi ka hash (SHA-256) bana kar kamra chunta
//   hai. Muse ki maang usi kamre me jati hai jahan Jenna
//   usi chaabi se judi hai. Galat chaabi wala apne khaali
//   kamre me atakta hai — Jenna tak kuch nahi pahunchta.
// - Jenna jawab POST /door/reply se deti hai, relay wahi
//   jawab Muse ko de deta hai.
//
// Suraksha:
// - Chaabi kabhi log nahi hoti, sirf uska hash yaad me
//   rehta hai. Body bhi log nahi hoti.
// - Jenna jawab aane par chaabi dobara jaanchti hai
//   (relay maang ke saath Authorization bhejta hai).
// - Body seema 200 KB, kamre me kataar seema, ek kamre
//   me ek hi Jenna poller (naya aaye toh purana hatao).
// - Relay TLS ke peeche (Render https) chalta hai; relay
//   chalane wala maang/jawab padh sakta hai, isliye yeh
//   user ke apne Render par hi chalega.
//
// Koi dependency nahi — sirf Node ka http/crypto.
"use strict";
const http = require("http");
const crypto = require("crypto");
const net = require("net");

const PORT = process.env.PORT || 10000;
const MAX_BODY = 200_000;
// Jenna ka jawab bada ho sakta hai (file padhna 200 KB
// tak) — jawab wali body ki seema alag, badi.
// §451: bahari seema 1MB thi, andar ki 800KB —
// escape-bhari asal jawab (quote/backslash/newline
// JSON me dugne akshar) 800KB ke andar hote hue
// bhi bahari seema par kat jata tha aur natija
// kho jata tha. Bahari 3MB: andar ki jaanch waisi
// hi, byte bucket (8MB burst) aur reader cap
// yaad bandhe rakhte hain.
const MAX_REPLY_BODY = 3_000_000;
// §480: reply JSON gehri teh — 3MB nested-array
// body ka JSON.parse ~750ms event-loop + ~116MB
// heap khata tha (naapa hua), parse waiter lookup
// se pehle hota hai isliye bogus-id par bhi pura
// kharcha; byte bucket byte gin-ta hai, parse CPU
// nahi. Parse se pehle string-aware teh scan
// (asal reply flat {id,status,body} hai, body
// string ke andar ke bracket ginati se bahar).
function jsonTooDeep(raw, maxDepth, maxTokens) {
  let depth = 0, inStr = false, esc = false;
  let tokens = 0;
  for (let i = 0; i < raw.length; i++) {
    const c = raw.charCodeAt(i);
    if (inStr) {
      if (esc) esc = false;
      else if (c === 92) esc = true;
      else if (c === 34) inStr = false;
    } else if (c === 34) inStr = true;
    else if (c === 123 || c === 91) {
      // §489: chaudaai bhi band — 3MB many-keys
      // reply ka JSON.parse ~130ms event-loop
      // khata tha, teh jaanch use chhooti hi
      // nahi thi. Asal reply flat hai; body
      // string ke andar ke akshar ginati se
      // bahar hain.
      if (maxTokens && ++tokens > maxTokens) {
        return true;
      }
      if (++depth > maxDepth) return true;
    } else if (c === 125 || c === 93) {
      if (depth > 0) depth--;
    } else if (maxTokens &&
        (c === 44 || c === 58)) {
      if (++tokens > maxTokens) return true;
    }
  }
  return false;
}
const MAX_REPLY_BYTES = 800_000;
// Samay env se badal sakte hain (jaanch ke liye chhota).
function envMs(name, fallback, min, max) {
  const v = Number(process.env[name]);
  if (!Number.isFinite(v) || v <= 0) return fallback;
  return Math.min(max, Math.max(min, v));
}
const POLL_HOLD_MS = envMs("POLL_HOLD_MS", 25_000, 100, 60_000);
const WAIT_MS = envMs("WAIT_MS", 280_000, 100, 290_000);
// Ek kamre me ek saath itni hi maang (kataar + intezaar).
// Asal istemal ek Muse ki kuch hi maang hai — 6 kaafi
// margin hai, nakli kamra zyada jagah nahi gherega.
const MAX_WAITING = 6;
// Kul + per-IP seema (§380): ek IP nakli chaabiyon se
// poora relay bhar sakta tha. Asal istemal: ek kamra,
// kuch hi maang.
const MAX_WAITING_TOTAL = 64;
const MAX_WAITING_PER_IP = 6;
// Bina-poller kamro ka hissa kul 64 me se sirf 16:
// nakli chaabi wale kamre (Jenna kabhi poll nahi karti)
// bharke asal Jenna wale kamre ki jagah band nahi hogi —
// bachi 48 jagah sirf poller wale/taaza-poll kamro ki.
const MAX_WAITING_UNPOLLED = 16;
const RECENT_POLL_MS = 90_000;
// Nakli poller: ek IP se itne hi kamre poll honge
// (asal Jenna ek + reconnect overlap = 3 kaafi).
const MAX_POLLERS_PER_IP = 3;
// Kamro ki kul seema — ajnabi chaabiyon se yaad na bhare.
// Kamra chhota hai; 2048 par bhi yaad seema-band hai aur
// nakli kamre asal Jenna ko 429 nahi denge.
const MAX_ROOMS = Math.floor(
  envMs("MAX_ROOMS", 2048, 2, 4096)
);
// Poll ka jawab raaste me kho jaye toh maang 280s atki
// rehti thi (pump fire-and-forget tha). Ack-capable
// Jenna (X-Door-Ack header) maang milte hi /door/ack
// bhejti hai; ack na aaye toh maang dobara bheji jati
// hai aur Jenna id se dohra kaam rok ti hai. Purani
// Jenna ack nahi bhejti — uske liye dobara bhejna
// band hai, warna lamba kaam do baar hota.
const ACK_MS = envMs("ACK_MS", 20_000, 100, 120_000);
const MAX_REDELIVER = 12;
// Ack ke baad jawab kho jaye toh pehle maang kabhi
// dobara nahi jati thi — Muse 280s latakti, retry
// nayi id se kaam dohra hota. Ab jawab na aaye toh
// wahi id dobara bhejte hain; Jenna dedup se cached
// jawab degi, kaam dobara nahi hoga.
const REPLY_MS = envMs("REPLY_MS", 60_000, 100, 240_000);
// Bheji cancel khabar (cancelSent) itni der tak hi
// kamra bandhegi: Jenna agla poll kare toh khabar
// pakki, na kare toh 10 minute baad khabar waise
// bhi bekaar hai (cancelled entry ki TTL bhi
// 10 minute hai). Pehle cancelSent ki koi expiry
// nahi thi — Jenna dobara poll na kare toh kamra
// hamesha ke liye pin, aur nakli chaabiyon se
// aise 2048 kamre bhar kar asal Jenna ko hamesha
// ke liye 429 diya ja sakta tha.
const CANCEL_SENT_MS = envMs(
  "CANCEL_SENT_MS", 600_000, 100, 600_000);
function cancelSentFresh(room, now) {
  return !!(room.cancelSent &&
    now - (room.cancelSent.at || 0) < CANCEL_SENT_MS);
}
// Body trickle: aadhi body latka kar kamre bhare
// ja sakte the (pending wala kamra evict nahi
// hota) aur asal Jenna ko 429 milta tha.
const BODY_MS = envMs("BODY_MS", 15_000, 100, 120_000);
// Pending body-reader cap: aadhi body latka kar
// hazaaron socket FD/yaad kha sakte the (BODY_MS
// har ek ko 15s me kaat-ta hai, par ginati bina
// seema thi). Asal istemal: ek Jenna poll/ack/
// reply + kuch Muse maang — 32 kul / 8 per-IP
// kaafi margin hai.
const MAX_BODY_READERS = 32;
const MAX_BODY_READERS_PER_IP = 8;
let pendingReaders = 0;
const pendingReadersByIp = new Map();
// Reserved (aakhri 8) slot per-IP seema: taaza-poll
// nakli kamra bana kar bhi ek IP reserved pool ke
// 3 se zyada slot nahi gherega — asal Jenna ke
// ack/reply ke liye jagah bachi rahegi.
const MAX_RESERVED_READERS_PER_IP = 3;
const reservedReadersByIp = new Map();
// §438: reserved pool ka kul bandh bhi — pehle
// reserved reader saare 32 slot gher sakte the,
// reply trickle asal ack ko 429 deta tha. Ab
// reserved kul 16, usme reply adhiktam 10, aur
// kul pool ke aakhri 4 slot sirf ack ke.
let reservedReaders = 0;
let replyReservedReaders = 0;
// §451: bina-sthapit door/bridge reader aam pool
// (24) ke 16 se zyada nahi — warna 3 IP x 8
// trickle body poora aam pool bhar kar pair
// claim/register (pehchan body ke andar, reserved
// mil hi nahi sakta) band kar deti thi. Bache 8
// slot unhi chhoti body ke liye.
let commonDoorBridgeReaders = 0;
// §476: taaza-poll (par 30-min sthapit nahi)
// kamre ke door reader reserved pool me saste
// tier par — restart ke pehle 30 minute me
// 2 IP x 8 trickle aam pool ka door sub-cap
// (16) bhar kar Muse ki asal maang band kar
// deti thi, Jenna poll kar rahi ho tab bhi.
// Sasta tier kul 8 / per-IP 2 bandha hai, taaki
// nakli-poll farm ack/reply ke aakhri slot
// na chhoo sake.
let cheapDoorReaders = 0;
const cheapDoorByIp = new Map();
// §474: reply reader byte-stock — ginati cap thi,
// byte cap nahi: 26-32 trickle reply x 3MB =
// ~96MB buffer + concat/parse spike, 512MB box
// par OOM/restart (pairing + waiter sab gaya).
// Ghoshit lambai (chunked ho toh poori seema)
// pehle reserve; bina-sthapit 24MB, sthapit
// 32MB tak (aakhri 8MB usi ke liye). Mana 429
// par Jenna jawab 2 minute tak dobara bhejti
// hai, isliye ho chuka kaam nahi khota.
let replyReaderBytes = 0;
// §479: reply byte-stock par per-IP hadd bhi —
// 3 sthapit IP trickle se kul 32MB stock bhare
// rakh asal reply ko lagatar 429 de sakte the.
// Per-IP 12MB (asal reply 800KB, margin bada).
const replyReaderBytesByIp = new Map();
// §474: pair register/claim alag ginati — dono
// bina-kind aam pool me the, register trickle
// farm saare 24 slot bhar kar pehla claim code
// khatam hone tak 429 deta tha (aur ulta bhi).
// Har ek bina-sthapit 4 par bandha: door/bridge
// sub-cap 16 + ek pair 4 = 20, dusre pair ke
// 4 slot hamesha bache. Asal pairing ek-ek
// karke hoti hai, 4 kahin zyada hai.
let pairRegisterReaders = 0;
let pairClaimReaders = 0;
// §475: pair slot par per-IP hadd 1 — 4 slot
// 5s trickle se bhare rakhne ko claim par sirf
// 5 IP (rate 10/min/IP) aur register par 2 IP
// kaafi the; pehli pairing wala sthapit nahi
// hota, reserved pool nahi milta, code mar
// jata tha. Per-IP 1 + deadline 2s (neeche)
// par claim slot bhare rakhne ko 12 IP chahiye.
const pairRegisterByIp = new Map();
const pairClaimByIp = new Map();
function readerCapError() {
  const e = new Error("body-readers-bhare");
  e.code = "TOO_MANY_READERS";
  return e;
}
function isReaderCap(e) {
  return e && e.code === "TOO_MANY_READERS";
}
// §439: HTTP byte-rate bucket per-IP (burst 8MB,
// bharav 512KB/s). Pehle sirf ginati-rate tha:
// reply 600/min x 3MB (§451) ek IP se, bogus
// id par bhi poora padh+parse hota tha; door/
// lookup replay egress 144/96MB/min bina ginati.
// Ingress chunk-dar-chunk charge, bucket karz me
// ho toh agli body padhne se pehle 429. Egress
// (sendJson/sendStored/waiter jawab) karz me ja
// sakta hai — chalta jawab kabhi nahi rukta,
// agli maang rukegi. Asal 800KB jawab kabhi-
// kabhi aata hai, burst use sambhal lega.
const httpByteBuckets = new Map();
let httpByteSweepAt = 0;
// §469: ingress-only bucket (per-IP burst 12MB,
// bharav 1MB/s). Sthapit ack/reply §465 se sajhe
// gate se bahar tha aur beech-body kataav bhi
// nahi tha — sthapit pehchan khud kamayi ja sakti
// hai (apna kamra), isliye ek IP 600/min x 3MB
// bogus reply = 30MB/s + JSON.parse baadh chala
// sakta tha, aur ingress kul egress bucket ko
// -8MB farsh par bandh kar asal sthapit poll bhi
// 429 kar deta tha (kai-IP bina-sthapit bheed bhi
// wahi). Ab ingress apne bucket me charge hota
// hai (kul ingress burst 48MB/bharav 24MB/s,
// sthapit reserve), egress bucket ko chhoota
// nahi; sajha per-IP charge waisa hi taaki
// bina-sthapit 512KB/s seema bani rahe.
const httpIngressBuckets = new Map();
function httpIngressBucket(ip) {
  const now = Date.now();
  let b = httpIngressBuckets.get(ip);
  if (!b) {
    if (httpIngressBuckets.size >= 4096) {
      httpIngressBuckets.delete(
        httpIngressBuckets.keys().next().value);
    }
    b = { tokens: 12_000_000, at: now };
    httpIngressBuckets.set(ip, b);
  }
  b.tokens = Math.min(12_000_000,
    b.tokens + (now - b.at) * 1_000);
  b.at = now;
  return b;
}
let httpGlobalIngressTokens = 48_000_000;
let httpGlobalIngressAt = Date.now();
function httpGlobalIngressBucket() {
  const now = Date.now();
  httpGlobalIngressTokens = Math.min(48_000_000,
    httpGlobalIngressTokens +
      (now - httpGlobalIngressAt) * 24_000);
  httpGlobalIngressAt = now;
  return httpGlobalIngressTokens;
}
function httpByteBucket(ip) {
  const now = Date.now();
  let b = httpByteBuckets.get(ip);
  if (!b) {
    if (httpByteBuckets.size >= 4096 &&
        now - httpByteSweepAt > 5_000) {
      httpByteSweepAt = now;
      for (const [k, v] of httpByteBuckets) {
        if (now - v.at > 60_000) {
          httpByteBuckets.delete(k);
        }
      }
    }
    // §442: sajha bucket sustained-zahar se band
    // nahi hota tha — karz hadd ke baavjud kai
    // naye IP milkar use hamesha negative rakh
    // sakte the aur phone ka badla pata (naya IP)
    // usi sajhe bucket me phas kar lagatar 429
    // khata tha. Ab map bhara ho toh sabse purani
    // entry hata kar naye IP ko apna bucket do
    // (hata bucket dobara aaye toh taaza burst —
    // 4096 IP wale ke liye koi nayi taakat nahi,
    // yaad phir bhi bandhi hai).
    if (httpByteBuckets.size >= 4096) {
      httpByteBuckets.delete(
        httpByteBuckets.keys().next().value);
    }
    b = { tokens: 8_000_000, at: now };
    httpByteBuckets.set(ip, b);
  }
  b.tokens = Math.min(8_000_000,
    b.tokens + (now - b.at) * 512);
  b.at = now;
  return b;
}
function chargeHttpBytes(ip, n, ingress) {
  // §455: karz ki farsh — pehle poll egress
  // (escape se 6x tak) bina jaanch charge hota
  // tha aur poller IP ka karz aseemit negative
  // ja sakta tha; asal phone ki ack/reply
  // body phir ghanton 429 khati thi.
  const b = httpByteBucket(ip);
  // Per-IP farsh bhi sthapit gate (-7MB) par —
  // -8MB par pin bucket sthapit ko har gate par
  // 429 deta tha (kul bucket wala §478 jaal,
  // per-IP par bacha tha).
  b.tokens = Math.max(-7_000_000, b.tokens - n);
  httpGlobalBucket();
  // §465: karz ki farsh reserve (-8MB) par hi —
  // pehle -48MB thi, isliye bina-gate ingress
  // (reply/door body) kul bucket ko reserve se
  // 40MB neeche dhakel deta tha aur sthapit
  // poll/lookup/replay bhi 429 khate the. Reserve
  // tabhi bachta hai jab karz usse neeche na jaye.
  // §478: farsh -8MB, sthapit gate -7MB — beech
  // ka 1MB hi farsh-pin tha: kul bucket -8MB par
  // bandha rahe (lagatar charge > bharav) toh
  // asal sthapit Jenna bhi har gate par 429
  // khati thi, reserve usi ke liye hote hue bhi.
  // Sthapit farm aur asal Jenna kul bucket par
  // alag pehchane hi nahi ja sakte, isliye farsh
  // gate par hi (-7MB): pin ho bhi jaye toh
  // sthapit raasta band nahi hoga, bina-sthapit
  // 0 wale gate par pehle katega waisa hi.
  // Sthapit farm per-IP bucket/rate/reader cap
  // se bandha hai; kul bucket ka kaam bina-
  // sthapit ko rokna + karz seema hai.
  if (ingress) {
    // §469: ingress egress-reserve ko nahi khayega.
    const ib = httpIngressBucket(ip);
    ib.tokens = Math.max(-36_000_000, ib.tokens - n);
    httpGlobalIngressBucket();
    httpGlobalIngressTokens = Math.max(-7_000_000,
      httpGlobalIngressTokens - n);
    return;
  }
  httpGlobalTokens = Math.max(-7_000_000,
    httpGlobalTokens - n);
}
// §454: kul HTTP egress bucket (burst 48MB,
// bharav 24MB/s — termux wala hi hisaab).
// Pehle sirf per-IP bucket tha: kai IP ghuma
// kar ek hi bridge kamra aseemit egress +
// JSON CPU le sakta tha (100 IP ~51MB/s).
// Charge har jawab par (sendJson aadi se);
// jaanch bridge padhai par — sthapit kamra
// reserve (aakhri 8MB karz) tak ja sakta hai,
// aam maang kul bucket khaali hote hi rukegi.
let httpGlobalTokens = 48_000_000;
let httpGlobalAt = Date.now();
function httpGlobalBucket() {
  const now = Date.now();
  httpGlobalTokens = Math.min(48_000_000,
    httpGlobalTokens + (now - httpGlobalAt) * 24_000);
  httpGlobalAt = now;
  return httpGlobalTokens;
}
function bridgeEgressOk(req, established) {
  // §455: sthapit-jaanch ek baar — pehle inbox/
  // message har maang par rank scan do baar
  // chalata tha, 429 wali maang par bhi.
  const est = established === undefined
    ? bridgeRoomEstablished(req) : established;
  // §467: farsh -8MB hai, gate bhi -8MB tha —
  // shart kabhi true hoti hi nahi thi, sthapit
  // kul bucket aseemit kha sakta tha. Gate
  // -7MB: reserve karz milega, par asal me
  // trip bhi hoga.
  return httpGlobalBucket() >=
    (est ? -7_000_000 : 0);
}
// §426: per-IP + kul rate seema ek jagah. times
// samay-kram me rehti hai; seema paar wali koshish
// ginati me nahi judti, warna lagatar flood khidki
// ko aage dhakel kar asal istemal band rakhta.
// Ginati head-index + per-IP counter map se hai:
// pehle har jaanch (mana wali bhi) poori suchi
// (6000 tak) scan karti thi aur expiry par shift()
// har entry par poori suchi sarkata tha — rate
// seema khud CPU khaane ka raasta ban gayi thi,
// chhoti maang par 6000 guna kaam. Ab har jaanch
// O(1) hai, mari entry ek-ek karke ek hi baar
// nikalti hai.
// §454: overflow ki zinda ginati — is khidki
// ki poori + pichli khidki ki samay-ghuli.
function overflowLive(ov, now) {
  const age = now - ov.at;
  if (age >= 120_000) return 0;
  if (age >= 60_000) {
    return ov.n * (1 - (age - 60_000) / 60_000);
  }
  return ov.n +
    (ov.prev || 0) * (1 - age / 60_000);
}
function rateAllow(times, ip, perIp, globalCap,
    exemptGlobal, cheapExempt) {
  // §485: sasti chhoot (apna kamra bana kar turant
  // milne wali — waiting/taaza-poll/command) kul
  // bucket se bilkul bahar thi: ek chaabi kai IP
  // me baant kar har IP per-IP seema tak bhejta,
  // kul aggregate bina seema. Ab sasti chhoot ka
  // apna aggregate cap (globalCap) hai, aam se
  // alag; asal sthapit (30-min itihaas/tombstone)
  // pehle ki tarah bilkul bahar — sasta flood
  // use kabhi band nahi karega.
  const now = Date.now();
  if (times._counts === undefined) {
    times._head = 0;
    times._counts = new Map();
    times._nonExempt = 0;
    times._cheap = 0;
    // §487: asal sthapit ki kul ginati + per-IP
    // hissa (neeche dabav-shedding ke liye).
    times._est = 0;
    times._estCounts = new Map();
  }
  while (times._head < times.length &&
      times[times._head].t < now - 60_000) {
    const old = times[times._head++];
    const n = (times._counts.get(old.ip) || 1) - 1;
    if (n <= 0) times._counts.delete(old.ip);
    else times._counts.set(old.ip, n);
    if (!old.exempt && times._nonExempt > 0) {
      times._nonExempt--;
    }
    if (old.cheap && times._cheap > 0) {
      times._cheap--;
    }
    if (old.est) {
      if (times._est > 0) times._est--;
      const en = (times._estCounts.get(old.ip) || 1) - 1;
      if (en <= 0) times._estCounts.delete(old.ip);
      else times._estCounts.set(old.ip, en);
    }
  }
  if (times._head >= 1024 &&
      times._head * 2 >= times.length) {
    times.splice(0, times._head);
    times._head = 0;
  }
  // §435: sthapit kamra (asal Jenna/Muse, intezaar
  // ya taaza poll) kul seema se bahar hai — warna
  // kai IP ka nakli flood kul bucket bhar kar asal
  // jawab/poll band kar deta tha. Per-IP seema sab
  // par lagti hai.
  // §440: sthapit ginati ab aam maang ke khilaf
  // nahi ginti — pehle nakli sthapit flood suchi
  // 6000 bhar deta tha aur neend/network se lauti
  // asal Jenna (90s se purana poll = aam maang)
  // pehla poll hi 429 kha kar kabhi sthapit ban
  // hi nahi pati thi. Kul seema sirf aam ginati par.
  // §453: overflow ginati suchi drain hone par
  // bhool jati thi — taaza IP overflow me poori
  // per-IP seema lekar, suchi 12000 ke neeche
  // aate hi aam raaste se dusri poori seema le
  // leta tha (poll 300->600/min). Zinda overflow
  // ginati upar wali jaanch me bhi judti hai;
  // mari entry yahi saaf.
  // §454: overflow do-khidki hisaab — pehle
  // fixed window thi: khidki ke aakhir me
  // seema bhar kar agle pal dusri poori seema
  // mil jati thi (~2x burst). Ab pichli khidki
  // ki ginati samay ke hisaab se ghulti hai.
  let ovLive = 0;
  if (times._overflow) {
    const ov0 = times._overflow.get(ip);
    if (ov0) {
      ovLive = overflowLive(ov0, now);
      if (ovLive <= 0 && now - ov0.at >= 120_000) {
        times._overflow.delete(ip);
      }
    }
  }
  // §475: sajha CGNAT IP par rate bucket par
  // sthapit headroom nahi tha (§474 ginati-cap
  // par tha, rate par bacha) — usi egress IP
  // par baitha dusra client bucket bhar de toh
  // sthapit Jenna ka poll/ack/reply kul-chhoot
  // ke bawjud 429 khata tha. Sthapit ko per-IP
  // par +max(30, perIp/4) band; bina-sthapit
  // purani seema par hi rukega.
  const ipCap = exemptGlobal
    ? perIp + Math.max(30, Math.floor(perIp / 4))
    : perIp;
  // §487: asal sthapit kul seema se bilkul bahar
  // tha — N IP x sthapit kamra = aggregate
  // N x per-IP seema, chhoti maang ka CPU/JSON
  // kharcha bina kul bandish (byte bucket bade
  // jawab hi bandhta hai). Hard cap nahi,
  // dabav par shedding: kul sthapit globalCap
  // paar ho tabhi woh IP ruke jiska apna
  // sthapit hissa max(30, perIp/4) paar hai.
  // Asal Jenna kuch/min bhejti hai — dabav me
  // bhi hamesha andar; CGNAT sajha IP par bhi
  // threshold/min asal zaroorat se kahin zyada.
  // Overflow (suchi-bhara) sthapit bhi ginati
  // me: _estOv do-khidki kul + per-IP overflow.
  const isEst = !!exemptGlobal && !cheapExempt;
  if (isEst) {
    const estOvLive = times._estOv
      ? overflowLive(times._estOv, now) : 0;
    const myEst = (times._estCounts.get(ip) || 0) +
      ovLive;
    if ((times._est || 0) + estOvLive >= globalCap &&
        myEst >= Math.max(30, Math.floor(perIp / 4))) {
      return false;
    }
  }
  if ((times._counts.get(ip) || 0) + ovLive >= ipCap ||
      (!exemptGlobal &&
        times._nonExempt >= globalCap) ||
      (cheapExempt &&
        (times._cheap || 0) >= globalCap)) {
    return false;
  }
  // §437: sthapit (exempt) maang bhi suchi me
  // judti thi — kai IP ka flood suchi ko globalCap
  // se kahin bada (perIp x IP ginati) bana deta
  // tha, yaad bina seema. Suchi 12000 paar ho toh
  // sthapit maang bina likhe jaane do: yaad bandhi
  // rahegi, asal maang rukegi bhi nahi.
  if (exemptGlobal && !cheapExempt &&
      times.length - times._head >= 12000) {
    // §438: pehle yaha bina likhe haan milti thi —
    // suchi bharte hi taaza IP ki per-IP seema hi
    // gayab, seema se kahin zyada maang chalti thi.
    // Ab overflow ginati alag counter me: per-IP
    // seema wahi, yaad bandhi (map bhare toh mare
    // counter saaf; phir bhi bhara ho toh mana).
    if (!times._overflow) times._overflow = new Map();
    let ov = times._overflow.get(ip);
    if (ov && now - ov.at >= 60_000) {
      // §454: khidki ghumao, ginati pichli
      // khidki me rakho (do-khidki hisaab).
      // §473: ghumav der se ho toh at=now rakhne
      // se mari ginati phir zinda ho jati thi —
      // t0+119s par live ginati ~0, ghumav ke
      // baad prev poora n aur decay ghadi nayi,
      // maang bina wajah 429. Ab at asal khidki-
      // seema par rehta hai, decay wahi se ginta
      // hai jahan hona chahiye tha.
      const age = now - ov.at;
      ov = { n: 0,
        at: ov.at + 60_000 * Math.floor(age / 60_000),
        prev: age >= 120_000 ? 0 : ov.n };
      times._overflow.set(ip, ov);
    }
    if (!ov) {
      if (times._overflow.size >= 4096) {
        // §473: poora 4096 scan har naye IP ki
        // maang par bina throttle chalta tha —
        // baaki sweeps par 5s throttle hai, yaha
        // bhi wahi; beech me seedha sabse purani
        // entry hati (neeche wala raasta).
        if (now - (times._overflowSweepAt || 0) >=
            5_000) {
          times._overflowSweepAt = now;
          for (const [k, v] of times._overflow) {
            if (now - v.at >= 60_000) {
              times._overflow.delete(k);
            }
          }
        }
        // §442: bhara overflow map lauti asal
        // Jenna ko mana kar deta tha jabki nakli
        // IP use taaza rakhte the. Sabse purani
        // entry hata kar naye ko jagah do (hate
        // IP ki ginati taaza hogi — per-IP seema
        // ek khidki ke liye naram, kul yaad bandhi).
        if (times._overflow.size >= 4096) {
          times._overflow.delete(
            times._overflow.keys().next().value);
        }
      }
      ov = { n: 0, at: now, prev: 0 };
      times._overflow.set(ip, ov);
    }
    // §475: overflow raasta bhi ipCap par —
    // warna suchi bharte hi headroom gayab.
    if ((times._counts.get(ip) || 0) +
        overflowLive(ov, now) >= ipCap) {
      return false;
    }
    ov.n++;
    // §487: overflow sthapit kul ginati me bhi
    // (do-khidki, per-IP overflow wala hi
    // ghumav) — warna suchi bharte hi upar
    // wali dabav-jaanch andhi ho jati thi.
    if (!times._estOv) {
      times._estOv = { n: 0, at: now, prev: 0 };
    } else if (now - times._estOv.at >= 60_000) {
      const age = now - times._estOv.at;
      times._estOv = { n: 0,
        at: times._estOv.at +
          60_000 * Math.floor(age / 60_000),
        prev: age >= 120_000 ? 0 : times._estOv.n };
    }
    times._estOv.n++;
    return true;
  }
  times.push({ t: now, ip, exempt: !!exemptGlobal,
    cheap: !!cheapExempt, est: isEst });
  times._counts.set(ip, (times._counts.get(ip) || 0) + 1);
  if (!exemptGlobal) times._nonExempt++;
  if (cheapExempt) times._cheap = (times._cheap || 0) + 1;
  if (isEst) {
    times._est = (times._est || 0) + 1;
    times._estCounts.set(ip,
      (times._estCounts.get(ip) || 0) + 1);
  }
  return true;
}

// hash -> { hash, poller, pollerTimer, queue, waiting,
//           pending, lastTouch }
const rooms = new Map();
// §441: sthapit pehchan ka tombstone. Kamra neend/
// evict par mit jata tha aur firstPollAt ke saath
// 30-minute pehchan bhi — lauti asal Jenna phir
// aam kataar me. Sirf sthapit kamra tombstone
// payega, umar aakhri poll se 24 ghante, kul 512
// aur per-IP 4 (usi IP ke purane pehle mitein,
// taaki ek IP bhar kar asal ka tombstone na
// udaye; kai-IP bheed par sabse purana jayega —
// svikaar kinara, pehchan phir kamani padegi).
const pollTombstones = new Map();
// §442: tombstone bheed — kul cap par sabse
// purana bina IP-jaanch udta tha: kai IP apne
// tombstone taaza ghuma-ghuma kar asal (soyi
// Jenna/phone) ka purana tombstone uda dete
// the. Ab mari entry pehle saaf, per-IP hadd
// ke upar usi IP ka purana, aur kul cap par
// sabse zyada tombstone wale IP ka sabse
// purana udega — ek tombstone wala asal tab
// tak bacha hai jab tak sab IP ek-ek par na
// aa jayein (usse aage pehchan phir kamani
// padegi, svikaar kinara).
// rank(t) = itihaas ki lambai ke ank (chhota =
// chhota itihaas, pehle udega). Pehle sabse
// purani-ghusi entry udti thi: bheed apni
// taaza-chhoti-itihaas entry ghuma-ghuma kar
// asal lambi-itihaas wali purani entry uda
// deti thi. Ab usi IP ki sabse chhoti-itihaas
// wali jayegi; barabari par pehle marne wali.
function tombstoneMakeRoom(map, ip, cap, perIp, rank) {
  const now = Date.now();
  const rankOf = rank || ((t) => [t.expiresAt || 0]);
  const shortestOf = (entries) => {
    let victim = null, victimRank = null;
    for (const [h, t] of entries) {
      const r = rankOf(t);
      let less = victim === null;
      if (!less) {
        for (let i = 0; i < Math.max(r.length,
            victimRank.length); i++) {
          const a = r[i] || 0, b = victimRank[i] || 0;
          if (a !== b) { less = a < b; break; }
        }
        if (!less && r.every((v, i) =>
            v === (victimRank[i] || 0))) {
          less = (t.expiresAt || 0) <
            (victim[1].expiresAt || 0);
        }
      }
      if (less) { victim = [h, t]; victimRank = r; }
    }
    return victim;
  };
  // Mari entry tabhi ghumo jab jagah ki tangi
  // ho — har note par poora map scan CPU jaal
  // ban sakta tha.
  if (map.size >= cap) {
    for (const [h, t] of map) {
      if (t.expiresAt <= now) map.delete(h);
    }
  }
  const mine = [];
  for (const [h, t] of map) {
    if (t.ip === ip) mine.push([h, t]);
  }
  while (mine.length >= perIp) {
    const victim = shortestOf(mine);
    map.delete(victim[0]);
    mine.splice(mine.indexOf(victim), 1);
  }
  while (map.size >= cap) {
    const counts = new Map();
    for (const t of map.values()) {
      counts.set(t.ip, (counts.get(t.ip) || 0) + 1);
    }
    let maxIp = null, maxN = 0;
    for (const [k, n] of counts) {
      if (n > maxN) { maxN = n; maxIp = k; }
    }
    const victim = shortestOf(
      [...map].filter(([, t]) => t.ip === maxIp));
    if (!victim) break;
    map.delete(victim[0]);
  }
}
function pollHistoryEstablished(room, now) {
  // §441: sirf umar kaafi nahi thi — ek poll, 9-9
  // minute par chaar poll, aur nakli kamra sthapit.
  // Ab coverage bhi: minute me adhiktam ek gina
  // poll, kul 30, pehle poll se 30 minute paar,
  // aur aakhri poll 24 ghante ke andar (pin hue
  // kamre me pehchan hamesha nahi tikegi). Asal
  // Jenna 25s hold par lagatar poll karti hai,
  // uske liye yeh aaram se pura hota hai.
  return !!(room.firstPollAt &&
    (room.pollCount || 0) >= 30 &&
    now - room.firstPollAt > 1_800_000 &&
    room.lastPollAt &&
    now - room.lastPollAt < 86_400_000);
}
function notePollTombstone(room) {
  const now = Date.now();
  if (!pollHistoryEstablished(room, now)) return;
  const expiresAt = room.lastPollAt + 86_400_000;
  if (expiresAt <= now) return;
  const ip = room.lastPollIp || room.creatorIp || "?";
  pollTombstones.delete(room.hash);
  // Asal Jenna ka ek hi kamra hai — per-IP 4
  // kaafi margin hai (§441 ke 8 se kam, bheed
  // ke liye zyada IP chahiye).
  tombstoneMakeRoom(pollTombstones, ip, 512, 4,
    (t) => [t.pollCount || 0,
      (t.lastPollAt || 0) - (t.firstPollAt || 0)]);
  pollTombstones.set(room.hash, {
    firstPollAt: room.firstPollAt,
    pollCount: room.pollCount,
    lastCountedPollAt: room.lastCountedPollAt,
    lastPollAt: room.lastPollAt,
    ip, expiresAt,
  });
}
// §426: poller ginati counter/map me — pehle har
// poll par saare kamre (2048 tak) do baar scan hote
// the. Poller sirf setPoller/clearPoller se badlega,
// warna ginati asal haalat se alag ho jayegi.
let totalPollers = 0;
const pollersByIp = new Map();
function pollerIpAdd(ip, delta) {
  if (!ip) return;
  const n = (pollersByIp.get(ip) || 0) + delta;
  if (n <= 0) pollersByIp.delete(ip);
  else pollersByIp.set(ip, n);
}
function clearPoller(room) {
  if (room.pumpRetryTimer) {
    clearTimeout(room.pumpRetryTimer);
    room.pumpRetryTimer = null;
  }
  if (room.pollCreditTimer) {
    clearTimeout(room.pollCreditTimer);
    room.pollCreditTimer = null;
  }
  if (room.poller) {
    totalPollers--;
    pollerIpAdd(room.pollerIp, -1);
  }
  room.poller = null;
  room.pollerInstance = null;
  room.pollerIp = null;
  if (room.pollerTimer) {
    clearTimeout(room.pollerTimer);
    room.pollerTimer = null;
  }
}
function setPoller(room, res, ip, instance) {
  if (room.poller && room.poller !== res) {
    totalPollers--;
    pollerIpAdd(room.pollerIp, -1);
  }
  if (room.poller !== res) {
    totalPollers++;
    pollerIpAdd(ip, 1);
  } else if (room.pollerIp !== ip) {
    pollerIpAdd(room.pollerIp, -1);
    pollerIpAdd(ip, 1);
  }
  if (room.pollerTimer) {
    clearTimeout(room.pollerTimer);
    room.pollerTimer = null;
  }
  if (room.poller !== res && room.pollCreditTimer) {
    clearTimeout(room.pollCreditTimer);
    room.pollCreditTimer = null;
  }
  room.poller = res;
  room.pollerInstance = instance;
  room.pollerIp = ip;
}
// §426: naye door kamre banane ki rate seema.
// Pin hue kamre (command/cancel record) evict karna
// dohra-kaam ka jokhim hai, isliye woh raasta nahi;
// naya kamra banana hi seema-band hai. Asal Jenna/
// Muse ka kamra ek baar banta hai, phir wahi chalta
// hai — maujood kamra is seema se kabhi nahi rukta.
const doorRoomCreateTimes = []; // {t, ip}
// §435: door/poll/ack/reply par rate seema — pehle
// yeh raaste bina rate ke the: nakli chaabi wala
// door flood har maang par waitingCounts ka poora
// kamra-scan (2048) do baar karata tha, poll/ack/
// reply flood bhi hash+kamra jaanch khaata tha.
// Seema asal istemal se kahin upar hai (Muse ki
// kuch maang/min, Jenna poll 25s hold + command par
// ack/reply); mana wali koshish ginati me nahi
// judti (rateAllow niyam), isliye flood asal
// istemal ki khidki aage nahi dhakelta.
const doorTimes = [];
const miscTimes = []; // §437 ajnabi raaste (404)
// §457: healthz/status/404 ek hi kul bucket me
// the — kai-IP 404 flood kul 60000 bhar kar
// healthz (Render healthCheckPath) ko hi 429
// deta tha, sehatmand relay mara ghoshit hota
// tha. Ab har raasta-varg ka apna bucket;
// healthz sirf per-IP seema par (kul chhoot),
// status/404 ki kul seema apni-apni.
const healthzTimes = [];
const statusTimes = [];
const upgradeTimes = []; // §438: healthz/404 flood
// Termux upgrade ki kul jagah nahi khayega
const pollTimes = [];
const ackTimes = [];
const replyTimes = [];
// §435: waiting ginati counter me — pehle har
// door maang saare kamre scan karti thi. Waiting
// sirf addWaiting/removeWaiting/clearWaiting se
// badlega, warna ginati asal haalat se alag hogi.
// waitingRooms = jin kamro me intezaar hai (kul
// seema 64, isliye unpolled scan bhi chhota).
let totalWaiting = 0;
const waitingByIp = new Map();
const waitingRooms = new Set();
function waitingIpAdd(ip, delta) {
  if (!ip) return;
  const n = (waitingByIp.get(ip) || 0) + delta;
  if (n <= 0) waitingByIp.delete(ip);
  else waitingByIp.set(ip, n);
}
function addWaiting(room, id, waiter) {
  if (room.waiting.has(id)) removeWaiting(room, id);
  room.waiting.set(id, waiter);
  totalWaiting++;
  waitingIpAdd(waiter.ip, 1);
  waitingRooms.add(room);
}
function removeWaiting(room, id) {
  const waiter = room.waiting.get(id);
  if (!waiter) return null;
  room.waiting.delete(id);
  totalWaiting--;
  waitingIpAdd(waiter.ip, -1);
  if (room.waiting.size === 0) waitingRooms.delete(room);
  return waiter;
}
function clearWaiting(room) {
  for (const id of [...room.waiting.keys()]) {
    removeWaiting(room, id);
  }
}

// Kamre full hon toh sabse purana bina-poller kamra
// hatao — ajnabi nakli chaabiyon se kamre bhar kar asal
// Jenna (jiska poller kamre me hai) ko 429 nahi milega.
// Poller wala kamra kabhi nahi hat-ta. Hataye kamre ke
// intezaar walo ko turant 503, 280s latke nahi rahenge.
let evictScans = 0;
let evictScanWindowAt = 0;
function evictRoom(priority) {
  const now = Date.now();
  // §438: kamre bhare hon toh har naya kamra
  // 2048 kamro ka teen-daur scan karata tha —
  // flood event loop khaata tha. Scan seema
  // 120/minute; usse zyada par naya kamra 429
  // (maujood kamre/asal Jenna par asar nahi).
  if (now - evictScanWindowAt >= 60_000) {
    evictScanWindowAt = now;
    evictScans = 0;
  }
  // §444: tombstone wali (sthapit, so kar lauti)
  // Jenna ka kamra scan-seema se bahar — kai IP
  // nakli kamra bana-bana kar 120 scan/min kha
  // lete the, phir asal kamra victim hote hue
  // bhi 429 khata tha (create-rate chhoot §442
  // me thi, scan cap me nahi). Tombstone sirf
  // asal chaabi + sthapit itihaas par milta hai.
  // §483: 120/min kul budget 5 IP ke nakli
  // kamra-flood se bhar jata tha aur pehli-baar
  // asal Jenna victim hote hue bhi 429 khati
  // thi. Scan <=2048 kamre, 1200/min bhi CPU
  // me halka hai.
  if (!priority && ++evictScans > 1200) return false;
  let victim = null;
  for (const room of rooms.values()) {
    // Waiting/queue wala kamra bhi nahi hat-ta: Jenna
    // poll-gap me ho aur Muse ki maang chal rahi ho toh
    // eviction jhootha 503 deta tha jabki kaam phone par
    // ho chuka tha — retry par wahi kaam dohra.
    if (room.poller || room.pending > 0 ||
        room.waiting.size > 0 || room.queue.length > 0) {
      continue;
    }
    // §425: idempotency record / cancel khabar wala
    // kamra hataya toh wahi chaabi retry par kaam
    // dohra hoga. Aisa kamra evict nahi hoga.
    if ((room.commands && room.commands.size > 0) ||
        room.cancelled.size > 0 ||
        cancelSentFresh(room, now)) {
      continue;
    }
    if (!victim || room.lastTouch < victim.lastTouch) {
      victim = room;
    }
  }
  if (!victim) {
    // Dusra daur (§377): ajnabi nakli chaabiyon se
    // waiting-only kamre bhar kar asal Jenna/Muse ko
    // 429 de sakta tha. Poller kabhi na aaya ho aur
    // kamra 2 minute se purana ho toh sabse purana
    // aisa kamra hatao — intezaar wale ko imaandar
    // 503 milega (retry chalegi), asal poller wala
    // kamra kabhi nahi hat-ta.
    const cutoff = Date.now() - 120_000;
    for (const room of rooms.values()) {
      if (room.poller || room.pending > 0 ||
          room.lastTouch > cutoff) {
        continue;
      }
      // Ack mili maang par kaam phone par chal raha
      // hai — aisa kamra hataya toh jhootha 503 aur
      // retry par dohra kaam. §425: delivered (ack
      // raaste me khoya) bhi wahi hai; timeout/close
      // raaste acked||delivered mante hain, yahan
      // bhi wahi. Command/cancel record wala kamra
      // bhi nahi hatega.
      if ((room.commands && room.commands.size > 0) ||
          room.cancelled.size > 0 ||
          cancelSentFresh(room, now)) {
        continue;
      }
      let acked = false;
      for (const w of room.waiting.values()) {
        if (w.acked || w.delivered) { acked = true; break; }
      }
      if (acked) continue;
      if (!victim || room.lastTouch < victim.lastTouch) {
        victim = room;
      }
    }
  }
  if (!victim) {
    // Teesra daur (§433): sirf unknown-tombstone
    // (§432, 24h) wala kamra pin rehta tha —
    // nakli chaabiyon se 2048 aise kamre bhar kar
    // asal Jenna ka naya kamra 24h 429 kha sakta
    // tha. Aise kamre 256 se zyada hon, ya ek hi
    // creator-IP ke 8 se zyada, toh sabse purana
    // evictable hai (tombstone jayega, par asal
    // darwaza band nahi hoga; done/pending/
    // cancel wala kamra ab bhi kabhi nahi).
    const settledOnly = [];
    const byIp = new Map();
    for (const room of rooms.values()) {
      if (room.poller || room.pending > 0 ||
          room.waiting.size > 0 ||
          room.queue.length > 0 ||
          !room.commands || room.commands.size === 0 ||
          room.cancelled.size > 0 ||
          cancelSentFresh(room, now)) {
        continue;
      }
      // §434: done-only kamra bhi wahi pin tha —
      // nakli chaabi par door+khud reply karke
      // 15-min TTL ke andar 2048 done kamre bhar
      // sakte the, asal Jenna ka naya kamra 429.
      // Pending wala ab bhi kabhi nahi hatega.
      let allSettled = true;
      for (const c of room.commands.values()) {
        if (c.state !== "unknown" &&
            c.state !== "done") {
          allSettled = false; break;
        }
      }
      if (!allSettled) continue;
      settledOnly.push(room);
      const ip = room.creatorIp || "?";
      byIp.set(ip, (byIp.get(ip) || 0) + 1);
    }
    // §442: victim sabse purana bina jaanch tha
    // — kai IP (har ek 8 ke neeche) kul 256 paar
    // karke asal sthapit kamre ka done/unknown
    // record uda sakte the. Ab pehle bina-sthapit
    // kamra, phir sabse zyada settled kamre wale
    // IP ka, phir sabse purana.
    const cands = settledOnly.filter((room) =>
      settledOnly.length > 256 ||
      (byIp.get(room.creatorIp || "?") || 0) > 8);
    cands.sort((a, b) =>
      (pollHistoryEstablished(a, now) ? 1 : 0) -
        (pollHistoryEstablished(b, now) ? 1 : 0) ||
      (byIp.get(b.creatorIp || "?") || 0) -
        (byIp.get(a.creatorIp || "?") || 0) ||
      a.lastTouch - b.lastTouch);
    if (cands.length) victim = cands[0];
  }
  if (!victim) {
    // §464: cancel-khabar / pending-command wala
    // kamra har daur me pin tha — khud poll karke
    // ack wala kaam kataav se cancel+pending
    // record bana-bana kar kai IP 2048 kamre
    // 10-15 minute pin karke, ghuma-ghuma kar
    // asal naye kamre ko lagatar 429 de sakte
    // the (settled kamre par §433 fairness tha,
    // in par nahi). Wahi niyam: aise pin kamre
    // kul 256 ya ek creator-IP ke 8 se zyada
    // hon tabhi victim — bina-sthapit pehle,
    // phir sabse bade IP-hisse ka, phir sabse
    // purana. Poller/waiting/queue/body-padhta
    // (pending>0, reader-cap se bandha) kamra
    // ab bhi kabhi nahi hatega; seema ke andar
    // wala asal cancel/pending record achhuta.
    const pinned = [];
    const byIp = new Map();
    for (const room of rooms.values()) {
      if (room.poller || room.pending > 0 ||
          room.waiting.size > 0 ||
          room.queue.length > 0) {
        continue;
      }
      pruneCancelled(room);
      let hasPending = false;
      if (room.commands) {
        for (const c of room.commands.values()) {
          if (c.state === "pending") {
            hasPending = true; break;
          }
        }
      }
      if (!hasPending && room.cancelled.size === 0 &&
          !cancelSentFresh(room, now)) {
        continue;
      }
      pinned.push(room);
      const ip = room.creatorIp || "?";
      byIp.set(ip, (byIp.get(ip) || 0) + 1);
    }
    const cands = pinned.filter((room) =>
      pinned.length > 256 ||
      (byIp.get(room.creatorIp || "?") || 0) > 8);
    cands.sort((a, b) =>
      (pollHistoryEstablished(a, now) ? 1 : 0) -
        (pollHistoryEstablished(b, now) ? 1 : 0) ||
      (byIp.get(b.creatorIp || "?") || 0) -
        (byIp.get(a.creatorIp || "?") || 0) ||
      a.lastTouch - b.lastTouch);
    if (cands.length) victim = cands[0];
  }
  if (!victim) return false;
  // §441: sthapit pehchan tombstone me bache —
  // evict par firstPollAt mitne se lauti asal
  // Jenna phir 30 minute kataar me rehti thi.
  notePollTombstone(victim);
  for (const waiter of victim.waiting.values()) {
    clearTimeout(waiter.timer);
    if (waiter.ackTimer) clearTimeout(waiter.ackTimer);
    if (waiter.replyTimer) clearTimeout(waiter.replyTimer);
    sendJson(waiter.res, 503, {
      ok: false,
      error: "Jenna relay se judi nahi hai. Jenna me Muse Connection chalu hai na, jaancho.",
    });
  }
  clearWaiting(victim);
  victim.queue.length = 0;
  // §434: done jawab wale kamre ke byte ginati
  // se bhi ghatao, warna commandDoneBytes
  // jhootha bhara reh kar cap safai ghumayega.
  if (victim.commands) {
    for (const id of [...victim.commands.keys()]) {
      deleteCommand(victim, id);
    }
  }
  rooms.delete(victim.hash);
  return true;
}

// { room } ya { code, error } — chaabi gayab aur kamra
// bhara hona alag baatein hain, jawab bhi alag.
function roomFor(auth, ip) {
  const m = /^Bearer\s+(.+)$/i.exec(auth || "");
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 256) {
    return { code: 401, error: "Chaabi gayab hai." };
  }
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  let room = rooms.get(hash);
  if (!room) {
    // §442: tombstone wali (sthapit, so kar lauti)
    // Jenna ka kamra kul create-rate se bahar —
    // kai IP ka nakli kamra-flood kul 600/min
    // bhar kar uska pehla poll hi 429 kha sakta
    // tha. Per-IP seema waisi hi hai; tombstone
    // sirf asal chaabi wale ke paas hota hai.
    const tomb0 = pollTombstones.get(hash);
    if (!rateAllow(doorRoomCreateTimes, ip || "?",
        30, 600,
        !!(tomb0 && tomb0.expiresAt > Date.now()))) {
      return { code: 429, error: "Relay bhara hai, thodi der ruko." };
    }
    if (rooms.size >= MAX_ROOMS &&
        !evictRoom(!!(tomb0 &&
          tomb0.expiresAt > Date.now()))) {
      return { code: 429, error: "Relay bhara hai, thodi der ruko." };
    }
    room = {
      hash, poller: null, pollerTimer: null,
      pollerInstance: null, pollerIp: null,
      queue: [], waiting: new Map(),
      // Ack ho chuki maang ka caller kat jaye toh
      // id yaha: agle poll par Jenna ko cancel
      // khabar jayegi, chalta kaam rukega.
      cancelled: new Map(),
      // §409: bheji cancel khabar agle poll tak
      // yaad: poll jawab kho jaye (socket band,
      // naya poll nahi) toh ids wapas kataar me.
      cancelSent: null,
      // §468: bina-ack dobara bhejne ki ginati
      // per-id (settleCancelSent) — ack/drop/
      // prune par entry saaf, yaad bandhi hai.
      cancelResends: new Map(),
      pending: 0, lastTouch: Date.now(),
      // §411 idempotency store: id -> {hash,state,
      // code,body,expiresAt}. Jawab kat jaye toh
      // caller GET /commands/<key> se wahi natija
      // le lega, kaam dohra nahi hoga.
      commands: new Map(),
      ackCapable: false, lastPollAt: 0, firstPollAt: 0,
      // §441: poll-coverage ginati (minute me ek
      // gina poll) + aakhri poll wala pata
      // (tombstone ki per-IP seema ke liye).
      pollCount: 0, lastCountedPollAt: 0,
      lastPollIp: null, pollCreditTimer: null,
      ackReplyReaders: 0, creatorIp: ip || null,
    };
    // §441: tombstone se sthapit pehchan wapas —
    // chaabi wala hi yeh kamra bana sakta hai,
    // isliye pehchan usi ki hai. Tombstone ek
    // baar kharch hota hai; kamra phir mare toh
    // notePollTombstone use phir likhega (umar
    // aakhri poll se bandhi hai, door-chhune se
    // nahi badhegi).
    const tomb = pollTombstones.get(hash);
    if (tomb) {
      pollTombstones.delete(hash);
      if (tomb.expiresAt > Date.now()) {
        room.firstPollAt = tomb.firstPollAt;
        room.pollCount = tomb.pollCount;
        room.lastCountedPollAt =
          tomb.lastCountedPollAt;
        room.lastPollAt = tomb.lastPollAt;
        room.lastPollIp = tomb.ip;
      }
    }
    rooms.set(hash, room);
  }
  room.lastTouch = Date.now();
  return { room };
}

// Ack/reply sirf maujood kamra padhte hain, naya
// kabhi nahi banate: nakli chaabi par roomFor kamra
// bana deta tha aur pending use bandh deta tha —
// nakli chaabiyon se kamre bhar kar asal Jenna ka
// darwaza band ho sakta tha. Kamra na ho matlab
// intezaar bacha hi nahi, imaandar 410 wahi hai
// jo waiter na milne par milta hai.
function roomPeek(auth, pure) {
  const m = /^Bearer\s+(.+)$/i.exec(auth || "");
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 256) {
    return { code: 401, error: "Chaabi gayab hai." };
  }
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  const room = rooms.get(hash);
  if (!room) {
    return { code: 410, error: "Intezaar khatam ho gaya." };
  }
  // §444: rate jaanch se pehle wali peek chhuega
  // nahi — warna 429 khaati nakli maang bhi
  // kamre ko eviction ke liye taaza rakhti thi
  // aur purana asal kamra pehle victim banta
  // tha (§436 wala jaal lookup par band tha,
  // poll/door/ack/reply par bacha tha). Rate
  // paar hone par handler khud chhuta hai.
  if (!pure) room.lastTouch = Date.now();
  return { room };
}

// §436: sirf dekho, chhuo mat — rate jaanch se
// pehle sthapit kamra pehchanne ke liye. roomPeek
// lastTouch badha deta hai, flood me wahi nakli
// kamre ko taaza bana deta.
function roomPeekPure(auth) {
  const m = /^Bearer\s+(.+)$/i.exec(auth || "");
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 256) return null;
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  return rooms.get(hash) || null;
}

// §457: sthapit poll-pehchan bina kamra chhue/
// banaye — rate jaanch ke liye. Kamra ho toh
// poll-itihaas, kamra mit chuka ho toh tombstone
// (roomFor wala hi hisaab): so kar lauti asal
// Jenna ka kamra abhi bana hi nahi hota, sirf
// kamra dekhne se woh aam maang ban jati thi aur
// kul flood me pehla poll/door hi 429 khata tha.
function pollEstablishedPeek(auth) {
  const m = /^Bearer\s+(.+)$/i.exec(auth || "");
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 256) return false;
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  const room = rooms.get(hash);
  if (room) {
    return pollHistoryEstablished(room, Date.now());
  }
  const tomb = pollTombstones.get(hash);
  return !!(tomb && tomb.expiresAt > Date.now());
}

// Khaali kamra yaad se hatao — warna har ajnabi chaabi
// ek kamra hamesha ke liye chhod jati thi. pending > 0
// matlab koi handler body padh raha hai (await ke beech
// me hai) — us samay kamra hataya toh woh purane orphan
// kamre me waiter/poller daal dega aur maang 280s
// atki rahegi, jabki Jenna naye kamre me poll karegi.
function cleanupRoom(room) {
  pruneCancelled(room);
  pruneCommands(room);
  // Mari cancelSent pin chhodo (sweeper har minute
  // yahi bulata hai) — warna kamra hamesha pin.
  if (room.cancelSent &&
      !cancelSentFresh(room, Date.now())) {
    // §468: mari khabar ki resend ginati bhi
    // saaf — warna kamra zinda rahe toh counter
    // bina kaam pade rahenge.
    if (room.cancelResends) {
      for (const id of room.cancelSent.ids) {
        room.cancelResends.delete(id);
      }
    }
    room.cancelSent = null;
  }
  // §439: taaza poll wala kamra 10 minute rakho —
  // pehle har poll-cycle par kamra mit jata tha,
  // firstPollAt reset, asal Jenna kabhi 30-min
  // sthapit banti hi nahi thi aur §437 waiting
  // reserve uske kaam aata hi nahi tha. Evict
  // pehla daur ab bhi aise kamre ko sabse purane
  // lastTouch par hata sakta hai, pin nahi hai.
  const pollFresh = room.lastPollAt &&
    Date.now() - room.lastPollAt < 600_000;
  if (!room.poller && room.queue.length === 0 &&
      room.waiting.size === 0 && room.pending === 0 &&
      room.cancelled.size === 0 && !room.cancelSent &&
      room.commands.size === 0 && !pollFresh &&
      rooms.get(room.hash) === room) {
    notePollTombstone(room);
    rooms.delete(room.hash);
  }
}

// Maang ki body puri padhi hi nahi gayi (early
// reject: chaabi/cap/framing, ya readBody mana)
// toh bachi body keep-alive par agli maang ki
// framing bigaad sakti thi / socket latka
// rehta tha. Jawab bhej kar connection band:
// Connection: close + finish par socket
// destroy. Body puri padhi ho (aam jawab,
// long-poll waiter, poll 204) toh purana
// keep-alive bartav waisa hi.
function unreadBody(req) {
  // req.complete body padhne par hi true hota
  // hai — bina-body GET/poll par bhi false
  // rehta hai, isliye sirf asal body framing
  // (content-length > 0 ya chunked) ke saath
  // adhura padha hona hi unread hai. Warna har
  // aam jawab par Connection: close lag jata.
  return !!req && !req.complete &&
    (Number(req.headers["content-length"] || 0) > 0 ||
      req.headers["transfer-encoding"] !== undefined);
}
function closeAfterResponse(req, res) {
  res.end(() => {
    try { req.socket.destroy(); } catch (e) {}
  });
}
// §433: jawab flush ka deadline — slow-read
// socket (window band) 800KB jawab latka kar
// connection hamesha bandhe rakhta tha; kul
// 512 connection bharne par asal Jenna TCP par
// hi kat jati. Sirf response phase par 30s
// (poll/waiting par nahi — yeh sirf jawab
// bhejte samay lagta hai), paar par socket band.
function armFlushDeadline(res, bodyLen) {
  // §484: har chhote jawab par alag 30s timer +
  // 2 listener latke rehte the (pipelined socket
  // par 1000 timer). Aam chhota jawab turant
  // flush hota hai — deadline sirf bade jawab
  // ya pehle se backlog wale socket par.
  const sock0 = res.socket;
  if (!(bodyLen > 65_536) &&
      !(sock0 && sock0.writableLength > 0)) return;
  const timer = setTimeout(() => {
    try {
      if (!res.writableFinished) res.socket.destroy();
    } catch (e) {}
  }, 30_000);
  if (timer.unref) timer.unref();
  res.once("finish", () => clearTimeout(timer));
  res.once("close", () => clearTimeout(timer));
}
// §473: HTTP jawab ka writable stock bina budget
// tha — byte bucket sirf flow rate bandhta hai,
// ek saath latke bade jawabon ka stock nahi.
// Slow-reader kai IP se bade jawab (bridge inbox
// ~1.6MB, lookup/poll ~0.8-1.2MB) maangein toh
// 30s flush deadline ki khidki me stock sainkadon
// MB tak ja sakta tha (termux plane par 40MB
// budget hai, HTTP par koi nahi tha). Ab 64KB se
// bade jawab tracked hain; kul latka stock 40MB
// paar ho toh sabse purana slow jawab band —
// naya (asal) jawab hamesha jayega.
const bigResponses = new Set();
function trackBigResponse(res, bodyLen) {
  if (bodyLen <= 65_536) return;
  bigResponses.add(res);
  const drop = () => bigResponses.delete(res);
  res.once("finish", drop);
  res.once("close", drop);
  let stock = bodyLen;
  for (const other of bigResponses) {
    if (other === res) continue;
    stock += (other.socket &&
      other.socket.writableLength) || 0;
  }
  for (const other of bigResponses) {
    if (stock <= 40_000_000) break;
    if (other === res) continue;
    stock -= (other.socket &&
      other.socket.writableLength) || 0;
    bigResponses.delete(other);
    try {
      if (other.socket) other.socket.destroy();
    } catch (e) {}
  }
}
// §478: plain keep-alive socket stock — jawab
// ke baad khaali baithe socket kisi subsystem
// cap me gin-te hi nahi the (poller/waiting/
// reader/termux sab busy socket bandhte hain).
// CF ke peeche per-IP raw cap band hai (§409),
// isliye kai IP ek sasta jawab le kar socket
// keep-alive par latka dein (5s ke andar taaza
// maang se ghadi bhi taaza) toh 1024
// maxConnections bhar kar asal Jenna ka naya
// TCP hi drop hota tha. Khaali socket kul 128
// par bandhe: paar ho toh sabse purana khaali
// band — busy (poll/waiter/reader) socket
// kabhi nahi chhoota, asal client khaali
// socket band hone par khud reconnect kar
// lega, sthapit raasta band nahi hoga.
const idleHttpSockets = new Set();
// Pehli maang se pehle ke socket: partial-header
// stock kisi subsystem cap me gin-ta nahi tha
// (headersTimeout 5s hi bandish thi — 1024
// maxConnections tak latke socket asal judai
// band kar sakte the). Judte hi suchi me,
// pehli request/upgrade/band hone par bahar;
// 256 paar ho toh sabse purana band. Maang
// de chuka (sthapit/held) socket suchi me
// kabhi nahi aata, isliye woh kabhi is
// raaste se nahi katega.
const preRequestSockets = new Set();
function notePreRequestSocket(sock) {
  preRequestSockets.add(sock);
  while (preRequestSockets.size > 256) {
    const oldest =
      preRequestSockets.values().next().value;
    preRequestSockets.delete(oldest);
    try { oldest.destroy(); } catch (e) {}
  }
}
function noteIdleHttpSocket(sock) {
  if (!sock || sock.destroyed) return;
  idleHttpSockets.delete(sock);
  idleHttpSockets.add(sock);
  while (idleHttpSockets.size > 128) {
    const oldest =
      idleHttpSockets.values().next().value;
    idleHttpSockets.delete(oldest);
    try { oldest.destroy(); } catch (e) {}
  }
}
// §475: HTTP pipelining stock — §473 ne bade
// jawab tracked kiye par chhote jawab (429/404)
// bina budget socket buffer me jama hote the:
// ek socket par 60k pipelined maang, jawab na
// padhne par +54MB (test me naapa), ~500k par
// 512MB box OOM. Likhne se pehle backlog
// 256KB paar ho toh socket band — asal client
// padhta hai, backlog khaali rehta hai; bada
// jawab khaali socket par pehle ki tarah jayega.
const httpSockets = new Set();
function backlogFull(res) {
  const sock = res.socket;
  if (sock && sock.writableLength > 262_144) {
    try { sock.destroy(); } catch (e) {}
    return true;
  }
  // §484: per-socket cap tha, kul cap nahi —
  // 1024 socket x ~256KB chhota-jawab stock
  // ~256MB tak ja sakta tha (512MB box).
  // Dabav par hi kul scan (aam haalat kharcha
  // zero): kul 40MB paar ho toh sabse purane
  // stock-wale socket band, current kabhi nahi
  // (asal jawab hamesha jayega, §473 wala niyam).
  if (sock && sock.writableLength > 32_768) {
    let total = 0;
    for (const o of httpSockets) {
      total += o.writableLength || 0;
    }
    if (total > 40 * 1024 * 1024) {
      for (const o of httpSockets) {
        if (total <= 40 * 1024 * 1024) break;
        if (o === sock) continue;
        const w = o.writableLength || 0;
        if (w <= 32_768) continue;
        total -= w;
        try { o.destroy(); } catch (e) {}
      }
    }
  }
  return false;
}
function sendJson(res, code, obj) {
  if (res.writableEnded || res.destroyed) return;
  if (backlogFull(res)) return;
  const body = Buffer.from(JSON.stringify(obj), "utf8");
  armFlushDeadline(res, body.length);
  trackBigResponse(res, body.length);
  const req = res.req;
  if (req) chargeHttpBytes(clientIp(req), body.length);
  const unread = unreadBody(req);
  const headers = {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": body.length,
    "Cache-Control": "no-store",
  };
  if (unread) headers["Connection"] = "close";
  res.writeHead(code, headers);
  if (unread) {
    res.write(body);
    closeAfterResponse(req, res);
  } else {
    res.end(body);
  }
}

// 204 ke saath body nahi jati — khaali jawab saaf bhejo.
function sendEmpty(res) {
  if (res.writableEnded || res.destroyed) return;
  if (backlogFull(res)) return;
  armFlushDeadline(res, 0);
  const req = res.req;
  const unread = unreadBody(req);
  const headers = { "Cache-Control": "no-store" };
  if (unread) headers["Connection"] = "close";
  res.writeHead(204, headers);
  if (unread) closeAfterResponse(req, res);
  else res.end();
}

// Cancel khabar seema-band: 10 minute purani ya
// 64 se zyada entry nahi — kaam utne me khatam
// ho chuka hoga, khabar bekaar hai.
function pruneCancelled(room) {
  const cutoff = Date.now() - 600_000;
  for (const [id, at] of room.cancelled) {
    if (at < cutoff) {
      room.cancelled.delete(id);
      // §468: khabar mari toh resend ginati bhi.
      if (room.cancelResends) {
        room.cancelResends.delete(id);
      }
    }
  }
  // §450: cap par sabse purana asal-cancel samay
  // wala jayega, Map me pehle ghusa wala nahi —
  // bina-ack requeue hue purane id kataar ke
  // aakhir me ghuste hain, pehle-ghusa niyam naye
  // cancel ko unki jagah uda deta tha. Kataar
  // 64+cancelSent(64) se badi nahi hoti, scan
  // chhota hai.
  while (room.cancelled.size > 64) {
    let victim = null, victimAt = Infinity;
    for (const [id, at] of room.cancelled) {
      if (at < victimAt) { victimAt = at; victim = id; }
    }
    if (victim === null) break;
    room.cancelled.delete(victim);
    if (room.cancelResends) {
      room.cancelResends.delete(victim);
    }
  }
}
// §411 command store seema: 15 minute TTL,
// kamre me 64 entry / kul 4MB jawab. Purani
// done entry pehle mitegi, pending kabhi nahi.
const COMMAND_TTL_MS = 900_000;
// §426: jawab ke byte store ke samay gin kar rakho —
// pehle har lookup/prune 4MB tak Buffer.byteLength
// se dobara scan karta tha.
function cmdBodyBytes(c) {
  if (typeof c.bodyBytes !== "number") {
    c.bodyBytes = c.body ? Buffer.byteLength(c.body) : 0;
  }
  return c.bodyBytes;
}
const commandLookupTimes = []; // {t, ip}
// §430: kul done-jawab ginati store ke samay bhi —
// pehle 64MB seema sirf 60s sweeper lagata tha,
// beech ke samay me nakli kamre ghuma kar yaad
// seema se kahin zyada bhar sakti thi. Ginati
// done store par badhti hai, done mitne par
// (prune/sweeper/cap) ghat-ti hai; sweeper har
// minute asal ginati se mila bhi deta hai.
let commandDoneBytes = 0;
// Kul command entry ginati: kamra-seema (64)
// ke saath kul seema bhi — 2048 kamre x 64 =
// 131k entry bina kul bandish ke reh sakti thi
// (done-byte cap sirf bade jawab bandhta hai,
// chhoti/pending entry nahi). Ginati ek hi
// set-jagah par badhti, deleteCommand se
// ghat-ti hai; sweeper asal ginati se mila
// bhi deta hai.
let commandEntries = 0;
const COMMAND_MAX_ENTRIES = 32_768;
const COMMAND_MAX_ENTRIES_ESTABLISHED = 40_960;
// §476: 64MB -> 32MB (neeche bridge wala
// hi hisaab — kul stock box se bada tha).
const COMMAND_DONE_MAX_BYTES = 32_000_000;
function deleteCommand(room, id) {
  const c = room.commands && room.commands.get(id);
  if (c && c.state === "done") {
    commandDoneBytes = Math.max(0,
      commandDoneBytes - cmdBodyBytes(c));
  }
  const removed = room.commands
    ? room.commands.delete(id) : false;
  if (removed) {
    commandEntries = Math.max(0, commandEntries - 1);
  }
  return removed;
}
function enforceCommandCap() {
  if (commandDoneBytes <= COMMAND_DONE_MAX_BYTES) return;
  const now = Date.now();
  const done = [];
  for (const room of rooms.values()) {
    if (!room.commands) continue;
    for (const [id, c] of room.commands) {
      if (c.state === "done" && c.body) {
        done.push({ room, id, exp: c.expiresAt,
          bytes: cmdBodyBytes(c),
          ip: room.creatorIp || "?",
          est: pollHistoryEstablished(room, now) });
      }
    }
  }
  // §437/§442: kul seema paar par done natija
  // udta tha — pehle sabse purana, phir 8MB se
  // zyada wale IP ka. Kai IP har ek 8MB ke
  // neeche reh kar bhi kul 64MB paar kar sakte
  // the aur asal kamre ka purana done pehle ud
  // jata tha (lookup 404 = "kabhi shuru nahi",
  // retry par dohra kaam). Ab kram: bina-sthapit
  // kamra pehle (nakli done aam taur par bina
  // poll-itihaas ke hota hai), phir sabse bada
  // IP-hissa pehle (har IP 8MB ke neeche ho
  // tab bhi asal chhota hissa sabse aakhir me),
  // phir sabse purani expiry. Sthapit farm
  // (§442 poll-credit) mehenga hai, aur farm
  // ho bhi jaye toh hissa-kram asal ko bachata
  // hai jab tak uska hissa sabse bada na ho.
  const byIp = new Map();
  for (const d of done) {
    byIp.set(d.ip, (byIp.get(d.ip) || 0) + d.bytes);
  }
  done.sort((a, b) =>
    (a.est ? 1 : 0) - (b.est ? 1 : 0) ||
    (byIp.get(b.ip) || 0) - (byIp.get(a.ip) || 0) ||
    a.exp - b.exp);
  // §479: §476 cap 32MB hua par drain 56MB par
  // reh gaya — 32-56MB band me loop pehle hi
  // break, cap lagta hi nahi tha. 24MB tak
  // khaali karo taaki har store par poori
  // suchi dobara na ghumani pade.
  // §485: pehle har enforce par saare 2048 kamro
  // par cleanupRoom chalta tha (har ek command/
  // cancel scan) — cap bhare par done-reply farm
  // yahi scan baar-baar chalata tha. Cleanup sirf
  // un kamro par jinki entry udi hai.
  const evictedRooms = new Set();
  for (const d of done) {
    if (commandDoneBytes <= 24_000_000) break;
    if (deleteCommand(d.room, d.id)) {
      evictedRooms.add(d.room);
    }
  }
  for (const room of evictedRooms) {
    cleanupRoom(room);
  }
}
// §487: chhoti done entry par koi eviction hi
// nahi tha — enforceCommandCap sirf byte par
// (32MB) chalta hai aur khaali/chhota done
// candidate hi nahi tha. 512 kamre x 64 chhote
// done = 32768 bhar jata bina byte-cap chhue,
// reserve ke 8192 aur bhar dein toh asal
// sthapit Jenna ka naya idempotent command
// 429 khata (done par 15 min, unknown-bhara
// ho toh 24 ghante). Ab entry-dabav par done
// (khaali body samet) fair-kram se udta hai:
// bina-sthapit kamra pehle, creator-IP hissa
// bada pehle, sabse purani expiry. Pending/
// unknown kabhi nahi — unknown udana lookup
// 404 = "kabhi shuru nahi" = dohra kaam
// (pruneCommands wala hi niyam). Done replay
// khone ka jokhim byte-cap eviction me pehle
// se svikaar hai; kram asal kamre ko sabse
// aakhir me rakhta hai. Drain hysteresis
// ke saath taaki har creation par 40k scan
// na chale; sab pending/unknown hon toh
// purana 429 waisa hi (imaandar seema).
function enforceCommandEntryCap(target) {
  if (commandEntries <= target) return;
  const now = Date.now();
  const done = [];
  for (const room of rooms.values()) {
    if (!room.commands) continue;
    for (const [id, c] of room.commands) {
      if (c.state === "done") {
        done.push({ room, id, exp: c.expiresAt,
          ip: room.creatorIp || "?",
          est: pollHistoryEstablished(room, now) });
      }
    }
  }
  const byIp = new Map();
  for (const d of done) {
    byIp.set(d.ip, (byIp.get(d.ip) || 0) + 1);
  }
  done.sort((a, b) =>
    (a.est ? 1 : 0) - (b.est ? 1 : 0) ||
    (byIp.get(b.ip) || 0) - (byIp.get(a.ip) || 0) ||
    a.exp - b.exp);
  const evictedRooms = new Set();
  for (const d of done) {
    if (commandEntries <= target) break;
    if (deleteCommand(d.room, d.id)) {
      evictedRooms.add(d.room);
    }
  }
  for (const room of evictedRooms) {
    cleanupRoom(room);
  }
}
function pruneCommands(room, reserve) {
  if (!room.commands) room.commands = new Map();
  const now = Date.now();
  for (const [id, c] of room.commands) {
    if (c.expiresAt > now) continue;
    // §432: pending entry TTL par mit jati thi —
    // lookup 404 ka matlab "kabhi shuru nahi,
    // retry surakshit" hai, par ack wala kaam
    // phone par 15 minute se zyada chal raha ho
    // toh retry wahi kaam dohra deta tha. Ab
    // pending expiry par 24 ghante ka unknown
    // tombstone banta hai: lookup/door dono 202
    // outcome_unknown dete hain, der se aaya
    // jawab bhi store ho jata hai. Done/unknown
    // expiry par hi mitega.
    if (c.state === "pending") {
      c.state = "unknown";
      c.expiresAt = now + 24 * 60 * 60_000;
    } else {
      deleteCommand(room, id);
    }
  }
  let bytes = 0;
  for (const c of room.commands.values()) {
    bytes += cmdBodyBytes(c);
  }
  // §436: eviction Map kram se hota tha — sabse
  // pehle bana par sabse der se pura hua command
  // (taaza natija) pehle ud jata tha, lookup 404
  // = "kabhi shuru nahi" samajh kar retry wahi
  // kaam dohra deta tha. Ab sabse purani expiry
  // wala done pehle jayega. reserve=1 naye
  // command ke liye jagah banata hai: 64 chhote
  // done bhare hon toh naya 15 minute 429 khata
  // tha jabki done surakshit hata sakte the.
  const cap = 64 - (reserve || 0);
  while (room.commands.size > cap || bytes > 4_000_000) {
    let victimId = null, victimExp = Infinity;
    for (const [id, c] of room.commands) {
      if (c.state !== "done") continue;
      if (c.expiresAt < victimExp) {
        victimExp = c.expiresAt; victimId = id;
      }
    }
    if (victimId === null) break;
    bytes -= cmdBodyBytes(room.commands.get(victimId));
    deleteCommand(room, victimId);
  }
}
function commandId(room, key) {
  return crypto.createHash("sha256")
    .update(room.hash + ":" + String(key)).digest("hex");
}
function sendStored(res, code, body) {
  if (res.writableEnded || res.destroyed) return;
  if (backlogFull(res)) return;
  armFlushDeadline(res, Buffer.byteLength(body));
  trackBigResponse(res, Buffer.byteLength(body));
  // §432: sendJson wala unread-body jaal yaha
  // chhoota tha — GET /commands/<key> ke saath
  // bheji body keep-alive par agli request ki
  // framing bigaad sakti thi.
  const req = res.req;
  if (req) {
    chargeHttpBytes(clientIp(req),
      Buffer.byteLength(body));
  }
  const unread = unreadBody(req);
  const headers = {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
    "Cache-Control": "no-store",
  };
  if (unread) headers["Connection"] = "close";
  res.writeHead(code, headers);
  if (unread) {
    res.write(body);
    closeAfterResponse(req, res);
  } else {
    res.end(body);
  }
}
// §450: cancel khabar ki pakki raseed. Ack-
// kshemta wala phone har poll par x-cancel-ack: 1
// aur pichli khabar me asal mile id
// x-cancel-ack-ids me bhejta hai. Header seema-
// band padho: kul lambai, ginati (cancel kataar
// ki 64 seema se zyada ka koi matlab nahi) aur
// har id ki lambai bandhi hai; sirf cancelSent
// me maujood id ka hi asar hoga, ajnabi id
// chup-chaap ignore (neeche settle me).
function parseCancelAckIds(raw) {
  const out = new Set();
  // §451: 64 id (hash wale 64 akshar) + comma =
  // 4159 akshar — 4096 seema poori raseed hi
  // phenk deti thi aur saari khabar dobara jaati
  // thi. 8192 me poori 64-id raseed aaram se.
  if (typeof raw !== "string" || raw.length > 8192) {
    return out;
  }
  for (const part of raw.split(",", 64)) {
    const id = part.trim();
    if (id && id.length <= 128) out.add(id);
  }
  return out;
}
// §450: bheji khabar ka hisaab agle swikrit poll
// par. Kshemta wala phone ho toh sirf ack hue id
// hatein; bina-ack bache id asal cancel samay ke
// saath wapas kataar me — isi poll par pump
// unhe dobara bhejega, aur 10-minute TTL asal
// samay se hi chalegi (baar-baar requeue khabar
// ko hamesha zinda nahi rakhega; pruneCancelled
// TTL/cap wahi lagata hai). Kshemta na ho
// (purana phone) toh purana vyavhaar bilkul
// waisa: agla poll hi raseed.
function settleCancelSent(room, req) {
  const sent = room.cancelSent;
  if (!sent) return;
  room.cancelSent = null;
  if (!room.cancelResends) room.cancelResends = new Map();
  const resends = room.cancelResends;
  if (req.headers["x-cancel-ack"] !== "1") {
    // Purana phone: naya poll hi raseed, khabar
    // khatam — ginati bhi saaf.
    for (const id of sent.ids) resends.delete(id);
    return;
  }
  const acked = parseCancelAckIds(
    req.headers["x-cancel-ack-ids"]);
  for (const id of sent.ids) {
    if (acked.has(id)) {
      resends.delete(id);
      continue;
    }
    if (room.cancelled.has(id)) {
      // Beech me wahi id phir cancel hua aur
      // kataar me hai — isi poll par jayega,
      // ginati wahi chalegi (nayi ghadi nahi,
      // warna ghuma-ghuma kar loop lamba hota).
      continue;
    }
    // §468: ack-kshemta wala phone ids kabhi
    // ack hi na kare toh wahi khabar har poll
    // par dobara jaati thi aur pump cancel ko
    // pehle bhejta hai, isliye asal maang TTL
    // (10 minute) tak kataar me atki rehti thi.
    // Per-id ginati: 3 dobara-bhejne ke baad
    // bhi ack na aaye toh khabar chhodo (kaam
    // utne me khatam/expire ho chuka hoga) —
    // kataar aage badhegi. Naya id apni ginati
    // se chalega, ack wala turant saaf, TTL
    // asal cancel samay se waisi hi.
    const n = (resends.get(id) || 0) + 1;
    if (n > 3) {
      resends.delete(id);
      continue;
    }
    resends.set(id, n);
    const at = sent.ats && sent.ats.get(id);
    room.cancelled.set(id,
      typeof at === "number" ? at : sent.at);
  }
  pruneCancelled(room);
}
// Poller khada ho toh cancel khabar turant usi
// poll par; na ho toh agle poll par (handlePoll
// pump se pehle yahi bulata hai). true = khabar
// gayi, poll khatam.
function flushCancelled(room) {
  pruneCancelled(room);
  if (!room.poller || room.cancelled.size === 0) {
    return false;
  }
  // §436: mara poller (close handler baaki) —
  // ids saaf karke mare socket ko bhejne se
  // cancel khabar kho jati thi, close handler
  // baad me judne se wapas bhi nahi aati thi.
  if (room.poller.destroyed || room.poller.writableEnded) {
    clearPoller(room);
    return false;
  }
  const entries = [...room.cancelled.entries()];
  const ids = entries.map((e) => e[0]);
  room.cancelled.clear();
  const res = room.poller;
  // §409: khabar fire-and-forget thi — poll jawab
  // kho jaye toh cancel hamesha ke liye gaya aur
  // ack wala kaam pura chal jata tha. Bheji ids
  // agle poll tak yaad rakho: naya poll aaya matlab
  // khabar pahunchi (handlePoll saaf karta hai);
  // usse pehle socket band ho toh ids wapas.
  // Client noteCancelled idempotent hai, dohra
  // bhejna surakshit hai.
  // §450: har id ka asal cancel samay (ats) bhi
  // rakho — bina-ack requeue par TTL wahi se
  // chalegi, bhejne ke samay se taaza nahi hogi.
  // at bhejne ka samay hi hai: cancelSent pin
  // (evict/sweeper) ka purana niyam achhuta hai.
  room.cancelSent = {
    ids, ats: new Map(entries), res, at: Date.now(),
  };
  res.on("close", () => {
    // §423: res "close" safal jawab ke baad bhi
    // aata hai (writableFinished) — bina jaanch
    // har cancel khabar wapas kataar me jaati thi
    // aur har agla poll wahi dohrata tha; pump
    // cancel pehle bhejta hai isliye asal maang
    // kataar me hamesha atki rehti thi (local
    // smoke me poll2-poll5 ek hi id). Sirf adhoora
    // band (jawab pura gaya hi nahi) par wapas
    // rakho; pura gaya jawab agle poll se pakka
    // hota hai (handlePoll cancelSent saaf karta
    // hai).
    if (res.writableFinished) return;
    if (room.cancelSent && room.cancelSent.res === res) {
      // §450: wapas rakho toh asal cancel samay
      // ke saath — pehle Date.now() TTL taaza kar
      // deta tha aur kataav ghuma-ghuma kar khabar
      // 10 minute se aage zinda reh sakti thi.
      const sent = room.cancelSent;
      room.cancelSent = null;
      for (const id of sent.ids) {
        if (!room.cancelled.has(id)) {
          const at = sent.ats && sent.ats.get(id);
          room.cancelled.set(id,
            typeof at === "number" ? at : sent.at);
        }
      }
      pruneCancelled(room);
    }
  });
  clearPoller(room);
  sendJson(res, 200, { cancelled: ids });
  return true;
}
function noteCancelled(room, id) {
  room.cancelled.set(id, Date.now());
  pruneCancelled(room);
  flushCancelled(room);
}

function readBody(req, limit, reserved, deadlineMs, kind,
    established) {
  const max = limit || MAX_BODY;
  // Ghoshit lambai seema se badi ho toh slot liye
  // bina mana — trickle slot nahi rokega (§397).
  const declared = Number(req.headers["content-length"] || 0);
  if (declared > max) {
    return Promise.reject(new Error("body-badi"));
  }
  const ip = clientIp(req);
  // §439: byte karz ho toh body padhne se pehle
  // mana — bogus-reply flood charge hone se pehle
  // hi kha jata tha.
  // §465: sthapit ack/reply par byte gate nahi —
  // poll delivery + reply ingress dono phone IP
  // par charge hote hain, isliye asal bade jawab
  // khud apna bucket negative karke agla jawab
  // gate par mar dete the (CGNAT sajha IP par
  // dusra bhi yahi kar sakta tha). Charge phir
  // bhi hoga, farsh -8MB bandhi hai.
  if (!established &&
      httpByteBucket(ip).tokens < 0) {
    return Promise.reject(readerCapError());
  }
  // §469: ingress gate sab par (sthapit bhi) —
  // burst 12MB asal bade jawab sambhalta hai,
  // sustained 1MB/s/IP aur kul 24MB/s (sthapit
  // reserve -7MB tak) baadh bandhta hai.
  // §476: per-IP gate par sthapit chhoot —
  // sajha CGNAT IP par dusra 8 nakli reply
  // reader bucket ko -12MB farsh par bandh
  // kar sthapit Jenna ki ack/reply poora
  // chakkar 429 deta tha (§465 wala hi jaal,
  // ingress per-IP par bacha tha). Kul gate
  // sthapit par waisa hi hai.
  // §479: sthapit per-IP ingress poori chhoot par
  // tha — apna kamra sthapit karke ek IP bogus
  // reply 600/min x 3MB = 30MB/s bhej, kul ingress
  // -7MB farsh par pin karke pehli pairing tak
  // band kar deta tha. Ab chhoot nahi, gehra
  // karz-band hai: gate -24MB (asal 800KB jawab
  // ke liye kahin zyada), sustained bharav
  // 1MB/s/IP par bandhega, kul pin khatam.
  if (httpIngressBucket(ip).tokens <
        (established ? -24_000_000 : 0) ||
      httpGlobalIngressBucket() <
        (established ? -7_000_000 : 0)) {
    return Promise.reject(readerCapError());
  }
  // Aakhri 8 slot Jenna ke poll/ack/reply ke liye
  // rakhe hain: bina-chaabi raaste (pair/door)
  // slow-body se pool bhar dein toh bhi asal
  // Jenna ka jawab/ack chalega (§397).
  // Reserved maang bhi per-IP seema paar ho toh
  // aam pool me jayegi (mana nahi) — asal Jenna ke
  // 4ve ack/reply par bhi raasta khula rahe, par
  // ek IP reserved pool pura nahi gherega.
  // §439: kul-16 shart hati — nakli reply/ack
  // trickle 16 reserved bhar de toh asal ack
  // khaali slot 25-32 hote hue bhi 429 khata tha.
  // Sub-cap hi asal cap: ack 32, reply 28 (aakhri
  // 4 sirf ack), per-IP 3 bandha hai.
  // §440: nakli reserved trickle kul 28 se aage
  // nahi — aakhri 4 slot 30-min sthapit kamre ke
  // ack ke liye bachein. Pehle ack par koi sub-cap
  // nahi tha: 11 IP x 3 trickle saare 32 slot bhar
  // kar asal ack ko 429 dete the.
  // §444: reply sub-cap (10) nakli trickle bhar
  // de toh sthapit Jenna ka jawab reserved pool
  // se bahar reh jata tha (aam pool bhara ho toh
  // 429, jabki 28 tak jagah ack-reserve ke
  // hisaab se khaali thi). Sthapit reply sub-cap
  // paar karega; kul cap phir bhi 28 hai, aakhri
  // 4 slot ack ke hi rahenge (§440).
  // §451: sthapit door/bridge-send bhi reply ki
  // tarah reserved pool me (cap 28, aakhri 4 ack
  // ke, per-IP reserved 3 wahi) — pehle woh aam
  // pool (24) me the aur 3 IP x 8 trickle body
  // asal Muse maang/Anti message band kar deti
  // thi. Pehchan header se body se pehle milti
  // hai (door: chaabi ka kamra, bridge: token ka
  // kamra), isliye gate yahi lag sakta hai.
  // Pair claim ki pehchan body ke code me hai —
  // woh aam pool me hi rahega, uski suraksha
  // neeche wala sub-cap hai.
  // §476: reserved per-IP cap par sthapit
  // headroom (+2) — sajha CGNAT IP par dusra
  // 3 trickle reserved reader bhar de toh
  // sthapit Jenna reserve me ghus hi nahi
  // pati thi, aam pool bhara ho toh 429.
  const useReserved = reserved &&
    (kind !== "reply" || established ||
      replyReservedReaders < 10) &&
    (established || reservedReaders < 28) &&
    (reservedReadersByIp.get(ip) || 0) <
      (established
        ? MAX_RESERVED_READERS_PER_IP + 2
        : MAX_RESERVED_READERS_PER_IP);
  // §468: cap kind par nahi, sthapit pehchan
  // par hai. Pehle bina-sthapit ack bhi poora
  // 32 cap pata tha: aam pool 24 bhara ho toh
  // nakli ack trickle (taaza-poll kamra, per-IP
  // 3) aakhri slot bhi bhar kar sthapit ack ko
  // 429 deta tha — reserve sirf kagaz par tha.
  // Ab bina-sthapit reserved 28 par rukega,
  // aakhri 4 sirf sthapit ke; sthapit ack ka
  // poora cap waisa hi.
  // §480: sthapit pehchan ka cap useReserved par
  // bandha tha — sajha CGNAT IP par reserved
  // per-IP ginati bhar jaye toh asal sthapit ack
  // aam pool cap (24) par 429 khata tha, reserve
  // slot khaali pade rehte the. Cap pehchan par
  // hai, raaste par nahi (per-IP cap waisa hi).
  const cap = established
    ? MAX_BODY_READERS
    : useReserved
      ? MAX_BODY_READERS - 4
      : MAX_BODY_READERS - 8;
  // §451: bina-sthapit door/bridge aam pool ke
  // 16 slot se aage nahi (upar counter wala
  // comment). Sthapit door/bridge per-IP reserved
  // bharne par aam pool me gire toh is sub-cap se
  // bahar hai — pehchan kamayi hui hai, kul cap
  // (24) aur per-IP 8 phir bhi bandhe hain.
  // §463: bina-sthapit ack/reply bhi aam pool
  // me sub-cap ke bahar the — nakli kamre ke
  // trickle reply poora pool bhar kar pair
  // register/claim (bina kind) ko 429 dete the.
  // Ab kind wala har bina-sthapit path 16 par;
  // pair (bina kind) ke 8 slot bache rehte hain.
  const commonDoorBridge = !useReserved &&
    !established && kind !== undefined &&
    kind !== "pair-register" &&
    kind !== "pair-claim";
  const cheapDoor = useReserved &&
    kind === "door-cheap";
  const pairRegister = !useReserved &&
    !established && kind === "pair-register";
  const pairClaim = !useReserved &&
    !established && kind === "pair-claim";
  const replyReserve = kind === "reply"
    ? (declared > 0 ? declared : max) : 0;
  // §474: per-IP reader cap par sthapit headroom
  // — sajha CGNAT IP par dusra 8 trickle bhar de
  // toh sthapit Jenna ka ack/reply 429 khata tha,
  // kul reserve khaali pada rehta tha (§472 wala
  // hi jaal, byte bucket par band hua tha,
  // ginati cap par bacha tha).
  // §486: reserve-band (24+) me sthapit per-IP
  // hissa — pehle sthapit cap pehchan par tha
  // (32) aur per-IP 11 tak, isliye 3 sthapit IP
  // poora pool (ack ke aakhri 4 samet) bhar
  // sakte the. Band me ek IP 5 se zyada reader
  // nahi lega; asal Jenna ko 4 se kam chahiye,
  // dusre IP ki bheed uske slot nahi khayegi.
  if (pendingReaders >= cap ||
      (established && pendingReaders >= 24 &&
        (pendingReadersByIp.get(ip) || 0) >= 5) ||
      (pendingReadersByIp.get(ip) || 0) >=
        (established
          ? MAX_BODY_READERS_PER_IP + 3
          : MAX_BODY_READERS_PER_IP) ||
      (commonDoorBridge &&
        commonDoorBridgeReaders >= 16) ||
      (pairRegister && (pairRegisterReaders >= 4 ||
        (pairRegisterByIp.get(ip) || 0) >= 1)) ||
      (pairClaim && (pairClaimReaders >= 4 ||
        (pairClaimByIp.get(ip) || 0) >= 1)) ||
      (cheapDoor && (cheapDoorReaders >= 8 ||
        (cheapDoorByIp.get(ip) || 0) >= 2)) ||
      (replyReserve > 0 &&
        (replyReaderBytes + replyReserve >
           (established ? 32_000_000 : 24_000_000) ||
         // §480: per-IP stock par sthapit headroom
         // (kul 32/24 wala hi aakar) — CGNAT padosi
         // 4 trickle se flat 12MB bhar asal sthapit
         // Jenna ka jawab bhi 429 kar deta tha.
         (replyReaderBytesByIp.get(ip) || 0) +
           replyReserve >
           // §486: kul stock 24MB paar (reserve
           // band) ho toh sthapit per-IP hissa
           // 16MB se 8MB — 2 sthapit IP poora
           // 32MB stock bhar asal jawab 429 kar
           // dete the. Band ke bahar waisa hi.
           (established
             ? (replyReaderBytes > 24_000_000
                 ? 8_000_000 : 16_000_000)
             : 8_000_000)))) {
    return Promise.reject(readerCapError());
  }
  pendingReaders++;
  pendingReadersByIp.set(
    ip, (pendingReadersByIp.get(ip) || 0) + 1);
  if (commonDoorBridge) commonDoorBridgeReaders++;
  if (cheapDoor) {
    cheapDoorReaders++;
    cheapDoorByIp.set(ip,
      (cheapDoorByIp.get(ip) || 0) + 1);
  }
  if (pairRegister) {
    pairRegisterReaders++;
    pairRegisterByIp.set(ip,
      (pairRegisterByIp.get(ip) || 0) + 1);
  }
  if (pairClaim) {
    pairClaimReaders++;
    pairClaimByIp.set(ip,
      (pairClaimByIp.get(ip) || 0) + 1);
  }
  replyReaderBytes += replyReserve;
  if (replyReserve > 0) {
    replyReaderBytesByIp.set(ip,
      (replyReaderBytesByIp.get(ip) || 0) +
        replyReserve);
  }
  if (useReserved) {
    reservedReaders++;
    if (kind === "reply") replyReservedReaders++;
    reservedReadersByIp.set(
      ip, (reservedReadersByIp.get(ip) || 0) + 1);
  }
  return new Promise((resolve, reject) => {
    let settled = false;
    const release = () => {
      if (settled) return;
      settled = true;
      pendingReaders--;
      const n = (pendingReadersByIp.get(ip) || 1) - 1;
      if (n <= 0) pendingReadersByIp.delete(ip);
      else pendingReadersByIp.set(ip, n);
      if (commonDoorBridge) commonDoorBridgeReaders--;
      if (cheapDoor) {
        cheapDoorReaders--;
        const cn =
          (cheapDoorByIp.get(ip) || 1) - 1;
        if (cn <= 0) cheapDoorByIp.delete(ip);
        else cheapDoorByIp.set(ip, cn);
      }
      if (pairRegister) {
        pairRegisterReaders--;
        const pn =
          (pairRegisterByIp.get(ip) || 1) - 1;
        if (pn <= 0) pairRegisterByIp.delete(ip);
        else pairRegisterByIp.set(ip, pn);
      }
      if (pairClaim) {
        pairClaimReaders--;
        const pn =
          (pairClaimByIp.get(ip) || 1) - 1;
        if (pn <= 0) pairClaimByIp.delete(ip);
        else pairClaimByIp.set(ip, pn);
      }
      replyReaderBytes -= replyReserve;
      if (replyReserve > 0) {
        const bn =
          (replyReaderBytesByIp.get(ip) || 0) -
            replyReserve;
        if (bn <= 0) replyReaderBytesByIp.delete(ip);
        else replyReaderBytesByIp.set(ip, bn);
      }
      if (useReserved) {
        reservedReaders--;
        if (kind === "reply") replyReservedReaders--;
        const rn =
          (reservedReadersByIp.get(ip) || 1) - 1;
        if (rn <= 0) reservedReadersByIp.delete(ip);
        else reservedReadersByIp.set(ip, rn);
      }
    };
    const deadline = setTimeout(() => {
      release();
      reject(new Error("body-der"));
      req.destroy();
    }, deadlineMs || BODY_MS);
    const done = (fn, v) => {
      clearTimeout(deadline); release(); fn(v);
    };
    // Client beech me kat jaye toh ginati wahi
    // ghate — 'end'/'error' na aaye tab bhi.
    req.on("close", () => {
      if (!settled) {
        clearTimeout(deadline);
        release();
        reject(new Error("body-band"));
      }
    });
    // §425: tukde batch me jod kar segments me rakho.
    // Pehle joined buffer chunks[0] bankar har 64
    // tukde par poori body dobara copy hoti thi —
    // 1-byte chunked 1MB body par ~6s CPU, event
    // loop band. Ab har byte sirf do baar copy.
    const segments = [];
    let chunks = [];
    let size = 0;
    let overflow = false;
    let byteOverflow = false;
    req.on("data", (c) => {
      size += c.length;
      // §439: har chunk byte bucket se charge;
      // karz hadd paar ho toh baaki phenko, ant
      // par 429 (socket todne se jawab nahi
      // pahunchta, overflow wala hi bartav).
      chargeHttpBytes(ip, c.length, true);
      // §467: §465 ne sthapit ack/reply ko
      // pre-gate se bahar kiya, par beech-body
      // kataav me established jaanch hi nahi
      // thi — bucket -1MB neeche ho toh poori
      // body phenk kar 429, kaam ho chuka jawab
      // store hi nahi hota tha. Sthapit par
      // kataav nahi (body cap + reader cap +
      // rate bandhe hain), charge waisa hi.
      // §472: ingress kataav me bhi sthapit chhoot
      // nahi thi — gate se ghusi asal reply beech
      // body me phenk di jati thi, ho chuka kaam
      // kho jata tha. Gate (upar) agli maang ko
      // rokega; ghusi body poori hogi.
      if (!overflow &&
          (established
            ? httpIngressBucket(ip).tokens <
                -36_000_000
            : (httpByteBucket(ip).tokens <
                 -1_000_000 ||
               httpIngressBucket(ip).tokens <
                 -3_000_000 ||
               httpGlobalIngressBucket() <
                 -1_000_000))) {
        overflow = true;
        chunks = [];
        segments.length = 0;
        byteOverflow = true;
      }
      // §463: byteOverflow ke baad bhi tukde
      // jama hote rehte the — mana ki hui body
      // hi memory/CPU khaati thi. Ab phenko,
      // sirf size ginna jaari (destroy seema).
      if (byteOverflow) {
        if (size > max + 65_536) {
          done(reject, readerCapError());
          req.destroy();
        }
        return;
      }
      if (size > max) {
        // Socket turant todne se 413 jawab client tak
        // pahunchta hi nahi tha (reset milta tha). Baaki
        // body phenkte hue padho, khatam par mana karo;
        // hadd se zyada aaye toh hi todo.
        overflow = true;
        chunks = [];
        segments.length = 0;
        // §438: phenki body bhi byte khaati hai — 1MB
        // extra drain ki jagah 64KB, phir todo.
        if (size > max + 65_536) {
          done(reject, new Error("body-badi"));
          req.destroy();
        }
        return;
      }
      chunks.push(c);
      // §399: 1-byte chunked tukde har ek alag Buffer
      // bankar yaad phula dete the. 64 tukde hote hi
      // ek segment me jod do (§425: segment alag
      // rakha jata hai, poori body dobara nahi
      // judti).
      if (chunks.length >= 64) {
        segments.push(Buffer.concat(chunks));
        chunks = [];
      }
    });
    req.on("end", () => {
      if (byteOverflow) done(reject, readerCapError());
      else if (overflow) done(reject, new Error("body-badi"));
      else done(resolve,
        Buffer.concat([...segments, ...chunks])
          .toString("utf8"));
    });
    req.on("error", (e) => done(reject, e));
  });
}

// Kamre me padi maang Jenna poller ko do, ho sake toh.
function pump(room) {
  // Cancel khabar kataar wali maang se pehle:
  // chalta kaam ruke toh jagah khaali hogi.
  if (flushCancelled(room)) return;
  if (!room.poller || room.queue.length === 0) return;
  // §436: poller socket mar chuka ho par close
  // handler abhi na chala ho toh maang kataar se
  // nikal kar mare socket ko chali jati thi —
  // ack-capable par 20s redelivery, bina-ack par
  // caller ke 280s tak khoi. Mara poller saaf
  // karo, maang kataar me hi rahegi.
  if (room.poller.destroyed || room.poller.writableEnded) {
    clearPoller(room);
    return;
  }
  // §474: poll delivery par egress gate — jaanch
  // sirf poll ghusne par thi, delivery charge
  // hota tha par rukta nahi tha. Control-akshar
  // wali door body JSON escape se 6x phoolti hai:
  // 56 nakli poller x 1.2MB = kul bucket farsh
  // (-8MB) par bandh, phir sthapit Jenna ka poll
  // hi gate par 429 khata tha — reserve kagaz
  // par tha. Bina-sthapit kamra bucket khaali ho
  // toh maang kataar me, poller bandha rahega;
  // 500ms par phir koshish (bharav 24MB/s hai).
  // Sthapit hamesha jayega. Waiter jawab gate
  // nahi hoga — khoya jawab zyada bura hai, aur
  // poll wala raasta band hote hi woh ingress
  // bucket se bandha hai.
  if (!pollHistoryEstablished(room, Date.now()) &&
      httpGlobalBucket() < 0) {
    if (!room.pumpRetryTimer) {
      room.pumpRetryTimer = setTimeout(() => {
        room.pumpRetryTimer = null;
        pump(room);
      }, 500);
    }
    return;
  }
  const item = room.queue.shift();
  const res = room.poller;
  clearPoller(room);
  // Ack ka intezaar: jawab khoya ho toh maang kataar
  // ke aage wapas, agle poll par dobara jayegi.
  const waiter = room.waiting.get(item.id);
  // §458: ack-kshemta pehli delivery par waiter
  // me bandh lo. room.ackCapable har swikrit poll
  // par badalta hai — ack wali Jenna ko delivery
  // ke baad bina-ack poller (purani Jenna/dusri
  // install) flag false kar de toh redelivery par
  // koi timer nahi banta tha, woh delivery khoye
  // toh caller 280s latak kar 503 khata aur
  // MAX_REDELIVER tak kabhi pahunchta hi nahi.
  if (waiter && waiter.ackTracked === null) {
    waiter.ackTracked = room.ackCapable;
  }
  // Jawab-timer snapshot par: poller flip ke baad
  // bhi 60s wali suraksha jaali bani rahe.
  if (waiter && waiter.ackTracked) {
    if (waiter.replyTimer) clearTimeout(waiter.replyTimer);
    waiter.replyTimer = setTimeout(() => {
      waiter.replyTimer = null;
      if (!room.waiting.has(item.id)) return;
      if (waiter.redeliveries >= MAX_REDELIVER) return;
      if (Date.now() >= item.expiresAt) return;
      if (room.queue.includes(item)) return;
      waiter.redeliveries++;
      room.queue.unshift(item);
      pump(room);
    }, REPLY_MS);
  }
  // Ack-timer dono par: bina-ack receiver ko 20s
  // par baar-baar nahi thokna — uske paas dedup
  // ka vaada nahi, kaam dohra ho sakta hai.
  if (waiter && waiter.ackTracked &&
      room.ackCapable && !waiter.acked) {
    if (waiter.ackTimer) clearTimeout(waiter.ackTimer);
    waiter.ackTimer = setTimeout(() => {
      waiter.ackTimer = null;
      if (waiter.acked || !room.waiting.has(item.id)) return;
      // Ack hi nahi aaya matlab maang shuru hi nahi
      // hui (Jenna ke jawab-slot bhare hon toh poll
      // wali maang bina ack gir jati hai). Yeh
      // redelivery MAX_REDELIVER me ginne se seema
      // ~240s me khatam ho jati thi aur slot khaali
      // hone ke baad bhi maang kabhi dobara jaati
      // hi nahi thi — caller ko 503, kaam kabhi
      // aazmaya hi nahi gaya. Bina-ack redelivery
      // WAIT_MS/expiresAt se bandhi hai, wahi seema
      // kaafi hai; ginati sirf ack-ke-baad wali
      // (jawab-khoya) redelivery par lagegi.
      if (Date.now() >= item.expiresAt) return;
      if (room.queue.includes(item)) return;
      room.queue.unshift(item);
      pump(room);
    }, ACK_MS);
  }
  // §409: maang Jenna ko di ja chuki hai — ack
  // aane se pehle caller kate toh bhi cancel
  // khabar jayegi (pehle sirf acked ginta tha,
  // ack-window me cancel kho jata tha).
  if (waiter) waiter.delivered = true;
  sendJson(res, 200, {
    id: item.id,
    method: item.method,
    path: item.path,
    query: item.query,
    body: item.body,
    authorization: item.authorization,
    // Muse ka intezaar kab khatam hoga — Jenna deri
    // wali maang dispatch se pehle chhod de, warna
    // Muse ko "fail" milne ke baad bhi kaam ho jata tha.
    expiresAt: item.expiresAt,
    serverNow: Date.now(),
  });
}

function roomPolled(room) {
  return !!room.poller ||
    Date.now() - room.lastPollAt < RECENT_POLL_MS;
}
// §437: 30 minute se lagatar poll kar raha kamra
// hi sthapit hai — kul waiting 64 me aakhri 16
// jagah usi ke liye; baaki kamre 48 par rukenge.
// Pehle 11 IP nakli polled kamre bana kar kul 64
// bhar dete the aur asal Jenna ke hote hue bhi
// har nayi maang 429 khati thi.
function roomEstablished(room) {
  return roomPolled(room) &&
    pollHistoryEstablished(room, Date.now());
}
function waitingTotalCap(room) {
  // §441: intezaar reserve ke liye taaza poll
  // shart nahi — Muse ki maang Jenna ke sone par
  // bhi aati hai aur woh WAIT_MS me laut sakti
  // hai. Pehchan (coverage + 24h taazgi) hi
  // shart hai; nakli sthapit ko bhi poll karke
  // yahi milta tha, koi nayi kamzori nahi.
  return pollHistoryEstablished(room, Date.now())
    ? MAX_WAITING_TOTAL : MAX_WAITING_TOTAL - 16;
}
function waitingCounts(ip, needUnpolled) {
  // §435: total/mine counter se O(1); unpolled
  // samay ke saath badalta hai (poll taazgi
  // khatam hoti hai), isliye woh sirf intezaar
  // wale kamro (adhiktam 64) me ginna hai, aur
  // sirf tab jab maang wala kamra khud unpolled
  // ho — polled kamre ko woh ginati chahiye hi
  // nahi thi, phir bhi poora scan hota tha.
  let unpolled = 0;
  if (needUnpolled) {
    for (const room of waitingRooms) {
      if (!roomPolled(room)) unpolled += room.waiting.size;
    }
  }
  return {
    total: totalWaiting,
    mine: waitingByIp.get(ip) || 0,
    unpolled,
  };
}
function pollerCountForIp(ip, exceptRoom) {
  let n = pollersByIp.get(ip) || 0;
  if (exceptRoom && exceptRoom.poller &&
      exceptRoom.pollerIp === ip) {
    n--;
  }
  return n;
}

// Khaali-body raaste par body framing koi bhi ho toh
// mana: sirf content-length jaanchne se chunked
// trickle reader slot 15s latka deta tha (4 IP x 8 =
// saare 32 slot, asal Jenna ko 429).
function hasBodyFraming(req) {
  return Number(req.headers["content-length"] || 0) > 0 ||
    req.headers["transfer-encoding"] !== undefined;
}

async function handlePoll(req, res) {
  const ip = clientIp(req);
  const peeked = roomPeek(req.headers.authorization, true);
  // §457: chhoot sirf intezaar/taaza-poll par thi
  // — neend se lauti sthapit Jenna (aakhri poll
  // 90s se purana, ya kamra mit kar tombstone hi
  // bacha) kul flood me yahi 429 kha jati thi,
  // neeche wala sthapit reserve kaam hi nahi aata
  // tha. Poll-itihaas/tombstone bhi chhoot dega.
  const pollCheap = !!(peeked.room &&
    (peeked.room.waiting.size > 0 ||
      Date.now() - peeked.room.lastPollAt <
        RECENT_POLL_MS));
  const pollEstablished =
    pollEstablishedPeek(req.headers.authorization);
  if (!rateAllow(pollTimes, ip, 300, 6000,
      pollCheap || pollEstablished,
      pollCheap && !pollEstablished)) {
    return sendJson(res, 429, {
      ok: false, error: "Bahut zyada poller hain.",
    });
  }
  const found = roomFor(req.headers.authorization, ip);
  if (!found.room) {
    return sendJson(res, found.code, { ok: false, error: found.error });
  }
  const room = found.room;
  // §455: poll egress jaanch — door body JSON
  // escape se 6x phool kar poll jawab banta
  // tha, charge hota tha par jaanch kahin
  // nahi. Kul bucket khaali ho toh bina-sthapit
  // poller rukega; sthapit Jenna reserve
  // (-8MB karz) tak chalegi (bridge wala niyam).
  if (httpGlobalBucket() <
      (pollHistoryEstablished(room, Date.now())
        ? -7_000_000 : 0)) {
    cleanupRoom(room);
    return sendJson(res, 429, {
      ok: false, error: "Bahut zyada poller hain.",
    });
  }
  // §399: kul poller cap bhi — 512 nakli long-poll
  // maxConnections bhar dein toh asal Jenna TCP par
  // hi kat jati thi, reader-reserve kaam hi nahi
  // aata tha. Apna purana poller badalna ginati me
  // nahi (wahi kamra hai).
  // Aakhri 8 poller jagah waiting-wale/taaza-poll
  // kamre ke liye rakhi hain: nakli poller 56 bhar
  // dein toh bhi asal Jenna (maang intezaar me ho
  // ya abhi-abhi poll kiya ho) jud jayegi.
  // §439: aakhri 8 poller jagah sirf 30-min
  // sthapit kamre ko — waiting/taaza-poll dono
  // nakli kamre me aasan the, 64 ke 64 nakli
  // poller bhar kar asal Jenna 429 khati thi.
  // Relay restart ke baad pehle 30 min asal bhi
  // 56 wali kataar me hai (aaj ke 64-bharne se
  // behtar, jaan-bujh kar svikaar kinara).
  // §441: yeh poll khud haaziri ka saboot hai —
  // tombstone se lauti Jenna ka lastPollAt purana
  // hota hai, roomPolled shart use pehle hi poll
  // par reserve se bahar kar deti thi.
  const pollerCap =
    pollHistoryEstablished(room, Date.now())
      ? 64 : 56;
  if (!room.poller && totalPollers >= pollerCap) {
    cleanupRoom(room);
    return sendJson(res, 429, {
      ok: false, error: "Bahut zyada poller hain.",
    });
  }
  // Nakli poller cap body padhne se pehle bhi aur
  // baad me bhi (race) — apna kamra ginati me nahi.
  // §474: sajha CGNAT IP par 3 nakli poller
  // sthapit Jenna ko 429 dete the — use ek
  // headroom slot, baaki cap waisa hi.
  const pollerIpCap =
    pollHistoryEstablished(room, Date.now())
      ? MAX_POLLERS_PER_IP + 1 : MAX_POLLERS_PER_IP;
  if (pollerCountForIp(ip, room) >= pollerIpCap) {
    cleanupRoom(room);
    return sendJson(res, 429, {
      ok: false, error: "Bahut zyada poller hain.",
    });
  }
  // Poll khaali body wala hai (Jenna 0 byte bhejti
  // hai) — body wala poll reader slot latkane ke
  // liye hi hai, pehle hi mana.
  if (hasBodyFraming(req)) {
    cleanupRoom(room);
    return sendJson(res, 400, {
      ok: false, error: "Poll me body nahi hoti.",
    });
  }
  // Body-framing upar mana ho chuka hai — khaali
  // poll ko reader slot dena hi flood ka raasta
  // tha, ab slot lagta hi nahi (§397). Kataav
  // neeche res ki haalat se pakda jata hai.
  const readerFull = false;
  const bodyFailed = false;
  // req.destroyed nahi jaanchna: body pura padhne
  // par stream autoDestroy se woh sehatmand poll
  // par bhi true ho jata hai. Kataav readBody ki
  // galti (bodyFailed) aur res ki haalat se pakda
  // jata hai.
  if (bodyFailed || res.writableEnded || res.destroyed) {
    cleanupRoom(room);
    return sendJson(res, 400, {
      ok: false, error: "Poll kataav ho gaya, phir karo.",
    });
  }
  if (readerFull) {
    cleanupRoom(room);
    return sendJson(res, 429, {
      ok: false, error: "Bahut maang ek saath hain, thodi der ruko.",
    });
  }
  if (pollerCountForIp(ip, room) >= pollerIpCap) {
    cleanupRoom(room);
    return sendJson(res, 429, {
      ok: false, error: "Bahut zyada poller hain.",
    });
  }
  // Ek kamre me ek Jenna: dusri Jenna (alag
  // instance) pehli ko hata kar ghusegi nahi —
  // pehle dono tez ghumti thi aur maang galat
  // phone ja sakti thi. Dusri ko 409, woh backoff
  // karegi; pehli mare toh uska poller hold
  // khatam hote hi dusri jud jayegi. Wahi instance
  // dobara poll kare (network kata) toh purana
  // hatao. Instance na bhejne wali purani Jenna
  // instance-wali ko nahi hatayegi.
  const rawInstance =
    req.headers["x-door-instance"] || null;
  const instance = rawInstance &&
    String(rawInstance).length <= 128
    ? String(rawInstance) : null;
  if (room.poller && room.poller !== res &&
      !room.poller.writableEnded &&
      room.pollerInstance &&
      room.pollerInstance !== instance) {
    cleanupRoom(room);
    return sendJson(res, 409, {
      ok: false,
      error: "Dusri Jenna pehle se judi hai.",
    });
  }
  // Ack-kshemta sirf swikrit poller ki — dusri
  // (purani) Jenna ka 409 wala poll asal Jenna ki
  // ack/redelivery band kar deta tha, jawab khoya
  // toh maang dobara jaati hi nahi thi.
  room.ackCapable = req.headers["x-door-ack"] === "1";
  if (room.poller && room.poller !== res &&
      !room.poller.writableEnded) {
    sendEmpty(room.poller);
  }
  setPoller(room, res, ip, instance);
  // §437: lagatar poll ka itihaas — 10 minute se
  // zyada gap ho toh ghadi taaza shuru (waiting
  // reserve ke liye; nakli kamra taaza poll se
  // turant purana nahi banta).
  // §441: sthapit pehchan gap par nahi mitegi
  // (neend se lauti Jenna, tombstone wala kamra)
  // — uski umar pollHistoryEstablished ki 24h
  // taazgi bandhti hai. Coverage ginati minute
  // me ek: tez poll ghuma kar ginati nahi
  // badhegi, 30 ginati matlab asal 30 minute
  // ki haaziri.
  // §442: per-IP poller cap (3) sirf ek-saath
  // wale bandhta tha, kram se ghumana nahi —
  // ek IP poll karke turant kat kar agle kamre
  // ja sakta tha, minute bhar me sainkadon
  // kamro ko coverage credit de kar 30 minute
  // me sainkadon sthapit kamre bana sakta tha.
  // Ab credit tabhi jab yahi poll kam-se-kam
  // 15s tika rahe (asal Jenna 25s hold par
  // tikti hai; kaam milne par poll jaldi khatam
  // ho toh us minute ka credit chhootta hai,
  // pehchan bani hui par asar nahi). Har credit
  // ek poller-slot 15s rokta hai: 3 slot par
  // ek IP ke adhiktam ~12 kamre hi sthapit
  // ban sakte hain (har kamre ko minute me ek
  // credit chahiye).
  const nowPoll = Date.now();
  if (!room.firstPollAt ||
      (nowPoll - room.lastPollAt > 600_000 &&
        !pollHistoryEstablished(room, nowPoll))) {
    room.firstPollAt = nowPoll;
    room.pollCount = 0;
    room.lastCountedPollAt = 0;
  }
  {
    const creditDue = Math.max(
      nowPoll + Math.min(15_000, POLL_HOLD_MS),
      (room.lastCountedPollAt || 0) + 60_000);
    if (creditDue - nowPoll <= POLL_HOLD_MS) {
      if (room.pollCreditTimer) {
        clearTimeout(room.pollCreditTimer);
      }
      room.pollCreditTimer = setTimeout(() => {
        room.pollCreditTimer = null;
        if (room.poller !== res) return;
        room.pollCount = (room.pollCount || 0) + 1;
        room.lastCountedPollAt = creditDue;
      }, creditDue - nowPoll);
      if (room.pollCreditTimer.unref) {
        room.pollCreditTimer.unref();
      }
    }
  }
  room.lastPollAt = nowPoll;
  room.lastPollIp = ip;
  // §450: pichli cancel khabar ka hisaab sirf
  // swikrit poll par (409/429 wala poll asal
  // Jenna ki raseed nahi ghusayega). Kshemta
  // wale phone par agla poll akele raseed nahi —
  // sirf ack hue id hatein, bache isi poll par
  // pump se dobara jayein. Purane phone par
  // naya poll = khabar pahunch gayi, waisa hi.
  settleCancelSent(room, req);
  room.pollerTimer = setTimeout(() => {
    if (room.poller === res) {
      clearPoller(room);
      sendEmpty(res);
      cleanupRoom(room);
    }
  }, POLL_HOLD_MS);
  res.on("close", () => {
    if (room.poller === res) {
      clearPoller(room);
      cleanupRoom(room);
    }
  });
  pump(room);
}

async function handleAck(req, res) {
  const found = roomPeek(req.headers.authorization, true);
  const ackCheap = !!(found.room &&
    found.room.waiting.size > 0);
  const ackEstablished = !!(found.room &&
    pollHistoryEstablished(found.room, Date.now()));
  if (!rateAllow(ackTimes, clientIp(req), 600, 6000,
      ackCheap || ackEstablished,
      ackCheap && !ackEstablished)) {
    return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
  }
  if (!found.room) {
    return sendJson(res, found.code, { ok: false, error: found.error });
  }
  found.room.lastTouch = Date.now();
  const room = found.room;
  // §399: intezaar hi na ho toh body padhe bina 410 —
  // nakli kamre reserved reader pool slow-body se
  // bhar kar asal Jenna ka ack band nahi karenge.
  if (room.waiting.size === 0) {
    cleanupRoom(room);
    return sendJson(res, 410, {
      ok: false, error: "Intezaar khatam ho gaya.",
    });
  }
  // Reserved reader slot ek kamra 4 se zyada nahi
  // gherega — nakli kamra bhi seema-band rahega.
  if (room.ackReplyReaders >= 4) {
    cleanupRoom(room);
    return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
  }
  let data;
  room.pending++;
  room.ackReplyReaders++;
  try {
    // Reserved slot sirf taaza-poll kamre ko: ack
    // poll ke turant baad aata hai, isliye 2 minute
    // ki seema kaafi hai. Purana/nakli kamra aam
    // pool se padhega, mana nahi hoga.
    // §471: lamba kaam chale aur poll 2 minute se
    // purana ho toh sthapit Jenna ka ack aam pool
    // me trickle flood se 429 khata tha. Pehchan
    // (poll itihaas) par bhi reserved milega.
    const ackReserved =
      Date.now() - room.lastPollAt < 120_000 ||
      pollHistoryEstablished(room, Date.now());
    const rawAck = await readBody(req, 4096,
      ackReserved, 5000, "ack",
      pollHistoryEstablished(room, Date.now()));
    if (jsonTooDeep(rawAck, 64)) {
      throw new Error("ack teh gehri");
    }
    data = JSON.parse(rawAck);
  } catch (e) {
    room.pending--;
    room.ackReplyReaders--;
    cleanupRoom(room);
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 400, { ok: false, error: "Ack samajh nahi aaya." });
  }
  room.pending--;
  room.ackReplyReaders--;
  if (!data || typeof data !== "object") {
    cleanupRoom(room);
    return sendJson(res, 400, { ok: false, error: "Ack samajh nahi aaya." });
  }
  const waiter = room.waiting.get(data.id);
  if (!waiter) {
    // Intezaar hi nahi bacha (relay restart/timeout):
    // jhootha 200 asal haalat chhupa deta tha —
    // jawab wale raaste jaisa hi imaandar 410.
    // Jenna ack ka code padhti nahi, purani Jenna
    // par bhi koi asar nahi.
    cleanupRoom(room);
    return sendJson(res, 410, {
      ok: false, error: "Intezaar khatam ho gaya.",
    });
  }
  if (!waiter.delivered) {
    // Maang Jenna ko gayi hi nahi, ack purana/
    // ajnabi hai (wahi idempotency id par nayi
    // koshish bhi ho sakti hai). Pehle aisa ack
    // kataar wali maang hata deta tha — kaam
    // kabhi chalta hi nahi, caller 280s latak
    // kar 503 khata tha. Imaandar 410.
    cleanupRoom(room);
    return sendJson(res, 410, {
      ok: false, error: "Intezaar khatam ho gaya.",
    });
  }
  const wasAcked = waiter.acked;
  waiter.acked = true;
  if (waiter.ackTimer) {
    clearTimeout(waiter.ackTimer);
    waiter.ackTimer = null;
  }
  // Maang kataar me dobara padi ho toh hatao —
  // Jenna ko mil chuki hai, dohra kaam na ho.
  // Par sirf pehle ack par: dohra ack (retry)
  // jawab-khoya wali redelivery kataar kaat
  // deta tha, phir cached jawab kabhi aata hi
  // nahi tha aur caller 503 khata tha.
  if (!wasAcked) {
    const i = room.queue.findIndex((q) => q.id === data.id);
    if (i >= 0) room.queue.splice(i, 1);
  }
  sendJson(res, 200, { ok: true });
  cleanupRoom(room);
}

async function handleReply(req, res) {
  const found = roomPeek(req.headers.authorization, true);
  // Ack aur reply alag bucket: sasta ack flood
  // asal reply ki jagah nahi khayega (§435).
  // §457: chhoot sirf intezaar par thi — caller
  // kat chuka ho aur sirf command bacha ho toh
  // asal reply kul flood me 429 kha kar natija
  // kho deta tha, jabki neeche command-only
  // reply swikrit hai. Lookup wala hi niyam:
  // command ho toh bhi kul seema se chhoot.
  const replyCheap = !!(found.room &&
    (found.room.waiting.size > 0 ||
      (found.room.commands &&
        found.room.commands.size > 0)));
  const replyEstablished = !!(found.room &&
    pollHistoryEstablished(found.room, Date.now()));
  if (!rateAllow(replyTimes, clientIp(req), 600, 6000,
      replyCheap || replyEstablished,
      replyCheap && !replyEstablished)) {
    return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
  }
  if (!found.room) {
    return sendJson(res, found.code, { ok: false, error: found.error });
  }
  found.room.lastTouch = Date.now();
  const room = found.room;
  if (room.waiting.size === 0 &&
      (!room.commands || room.commands.size === 0)) {
    cleanupRoom(room);
    return sendJson(res, 410, {
      ok: false, error: "Intezaar khatam ho gaya.",
    });
  }
  if (room.ackReplyReaders >= 4) {
    cleanupRoom(room);
    return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
  }
  let data;
  room.pending++;
  room.ackReplyReaders++;
  try {
    // Jawab lamba tool-kaam ke baad der se aa sakta
    // hai, isliye reserved seema naram (10 minute);
    // usse purana kamra aam pool se padhega.
    // §471: 10 minute se lamba tool-kaam, poll
    // purana — sthapit pehchan par bhi reserved,
    // warna ho chuka kaam ka natija flood me khoye.
    const replyReserved =
      Date.now() - room.lastPollAt < 600_000 ||
      pollHistoryEstablished(room, Date.now());
    // §434: 800KB jawab dheere phone-uplink par
    // 15s me pura nahi aata tha — kaam ho chuka,
    // natija kabhi store nahi. Reply ko 60s do;
    // reader cap concurrency pehle se bandhta hai.
    const rawReply =
      await readBody(req, MAX_REPLY_BODY,
        replyReserved, 60_000, "reply",
        // §455: sthapit = sirf poll-itihaas
        // (door wala niyam). Pehle 90s taaza-poll
        // shart bhi thi — lamba tool-kaam chale
        // aur Jenna poll na kare toh asal reply
        // §444 sub-cap bypass kho deta tha.
        // Waiting/commands upar jaanch ho chuki.
        pollHistoryEstablished(room, Date.now()));
    if (jsonTooDeep(rawReply, 64, 1024)) {
      throw new Error("reply teh gehri");
    }
    data = JSON.parse(rawReply);
  } catch (e) {
    room.pending--;
    room.ackReplyReaders--;
    cleanupRoom(room);
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 400, { ok: false, error: "Jawab samajh nahi aaya." });
  }
  room.pending--;
  room.ackReplyReaders--;
  // Body "null"/"5"/"\"x\"" bhi JSON hai — data.id par
  // TypeError se kamra hamesha ke liye leak ho jata tha,
  // 256 nakli chaabiyon se relay hamesha ke liye band.
  if (!data || typeof data !== "object") {
    cleanupRoom(room);
    return sendJson(res, 400, { ok: false, error: "Jawab samajh nahi aaya." });
  }
  const waiter = room.waiting.get(data.id);
  if (!waiter) {
    // §411: caller kat chuka par idempotency
    // command pending hai — natija store karo,
    // caller GET /commands/<key> se le lega.
    // Command bhi na ho toh purana 410.
    pruneCommands(room);
    const cmd = room.commands.get(data.id);
    if (cmd && cmd.state !== "done" &&
        data.notStarted === true) {
      // Kaam shuru hi nahi hua tha (phone ki
      // pre-work mana) — done store karne par wahi
      // chaabi ki retry TTL bhar wahi mana replay
      // karti aur asal kaam kabhi chalta hi nahi.
      // Command hatao: GET /commands par 404/410 =
      // kabhi shuru nahi hua, retry surakshit hai.
      deleteCommand(room, data.id);
      cleanupRoom(room);
      return sendJson(res, 200, { ok: true });
    }
    // §432: unknown tombstone par der se aaya
    // jawab bhi store hoga, 410 me khoyega nahi.
    if (cmd && cmd.state !== "done") {
      let code = Number.isInteger(data.status) ? data.status : 200;
      if (code < 200 || code > 599 || code === 204 || code === 304) code = 200;
      let body = typeof data.body === "string" ? data.body : "";
      let bodyBytes = Buffer.byteLength(body);
      if (bodyBytes > MAX_REPLY_BYTES) {
        code = 200;
        body = JSON.stringify({ ok: false, error: "Jenna ka jawab bahut bada tha, darwaze se nahi gaya. Chhota hissa maango." });
        bodyBytes = Buffer.byteLength(body);
      }
      cmd.state = "done"; cmd.code = code; cmd.body = body;
      cmd.bodyBytes = bodyBytes;
      cmd.expiresAt = Date.now() + COMMAND_TTL_MS;
      commandDoneBytes += cmd.bodyBytes;
      pruneCommands(room);
      enforceCommandCap();
      return sendJson(res, 200, { ok: true });
    }
    // §461: wahi reply dobara (pehla 200 raaste
    // me kata) — natija store hai, 410 ulta
    // sanket tha. Milan ho toh deduped 200,
    // alag body ho toh 409 (dohra kaam nahi).
    if (cmd && cmd.state === "done") {
      let code = Number.isInteger(data.status) ? data.status : 200;
      if (code < 200 || code > 599 || code === 204 || code === 304) code = 200;
      let body = typeof data.body === "string" ? data.body : "";
      if (Buffer.byteLength(body) > MAX_REPLY_BYTES) {
        code = 200;
        body = JSON.stringify({ ok: false, error: "Jenna ka jawab bahut bada tha, darwaze se nahi gaya. Chhota hissa maango." });
      }
      cleanupRoom(room);
      if (code === cmd.code && body === cmd.body)
        return sendJson(res, 200, { ok: true, deduped: true });
      return sendJson(res, 409, {
        ok: false, error: "Is kaam ka jawab pehle aa chuka hai.",
      });
    }
    cleanupRoom(room);
    return sendJson(res, 410, {
      ok: false, error: "Intezaar khatam ho gaya.",
    });
  }
  if (waiter) {
    removeWaiting(room, data.id);
    clearTimeout(waiter.timer);
    if (waiter.ackTimer) clearTimeout(waiter.ackTimer);
    if (waiter.replyTimer) clearTimeout(waiter.replyTimer);
    const qi = room.queue.findIndex((q) => q.id === data.id);
    if (qi >= 0) room.queue.splice(qi, 1);
    // Ajeeb status (999, 204-body wala) Muse ko na jaye.
    let code = Number.isInteger(data.status) ? data.status : 200;
    if (code < 200 || code > 599 || code === 204 || code === 304) {
      code = 200;
    }
    let body = typeof data.body === "string" ? data.body : "";
    let bodyBytes = Buffer.byteLength(body);
    if (bodyBytes > MAX_REPLY_BYTES) {
      // Beech se kata jawab toota JSON banta tha —
      // saaf galti bhejo, Muse samajh kar aage badhe.
      code = 200;
      body = JSON.stringify({
        ok: false,
        error: "Jenna ka jawab bahut bada tha, darwaze se nahi gaya. Chhota hissa maango.",
      });
      bodyBytes = Buffer.byteLength(body);
    }
    pruneCommands(room);
    const cmd = room.commands.get(data.id);
    if (cmd && data.notStarted === true) {
      // Upar wala hi niyam: mana caller ko abhi
      // jayegi, par done store nahi hogi — wahi
      // chaabi se retry asal kaam chalayegi.
      // Purane phone flag bhejte hi nahi, unka
      // bartav pehle jaisa hi rahega.
      deleteCommand(room, data.id);
    } else if (cmd) {
      cmd.state = "done"; cmd.code = code; cmd.body = body;
      cmd.bodyBytes = bodyBytes;
      cmd.expiresAt = Date.now() + COMMAND_TTL_MS;
      commandDoneBytes += cmd.bodyBytes;
      pruneCommands(room);
      enforceCommandCap();
    }
    if (!waiter.res.writableEnded &&
        !backlogFull(waiter.res)) {
      // §434: sabse bade (800KB) jawab wala yahi
      // raasta flush deadline se chhoota tha —
      // slow-read socket connection hamesha
      // bandhe rakhta tha (§433 wala jaal).
      armFlushDeadline(waiter.res, bodyBytes);
      trackBigResponse(waiter.res, bodyBytes);
      if (waiter.res.req) {
        chargeHttpBytes(
          clientIp(waiter.res.req), bodyBytes);
      }
      waiter.res.writeHead(code, {
        "Content-Type": "application/json; charset=utf-8",
        "Content-Length": bodyBytes,
        "Cache-Control": "no-store",
      });
      waiter.res.end(body);
    }
  }
  sendJson(res, 200, { ok: true });
  cleanupRoom(room);
}

// §411 GET /commands/<key>: jawab katne ke baad
// caller yahan se natija leta hai. 200 done,
// 202 pending, 404 kabhi shuru hi nahi hua
// (tabhi same key se retry surakshit hai).
function handleCommandLookup(req, res, key) {
  // §426: lookup flood prune/scan se pehle ruke.
  // Asal caller kuch second me ek baar dekhta hai;
  // 120/min kaafi margin hai.
  // §436: sthapit kamra (command/intezaar/poller)
  // kul bucket se bahar — kai-IP nakli flood kul
  // 6000 bhar kar asal caller ka lookup band kar
  // deta tha (§435 wala hi jaal, bache raaste).
  const peekRoom = roomPeekPure(req.headers.authorization);
  const lookupCheap = !!(peekRoom &&
    (peekRoom.poller ||
      peekRoom.waiting.size > 0 ||
      (peekRoom.commands &&
        peekRoom.commands.size > 0)));
  const lookupEstablished = !!(peekRoom &&
    pollHistoryEstablished(peekRoom, Date.now()));
  if (!rateAllow(commandLookupTimes, clientIp(req),
      120, 6000,
      lookupCheap || lookupEstablished,
      lookupCheap && !lookupEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // §439: replay egress karz me ho toh lookup
  // yahi ruke (GET par readBody wala jaal nahi).
  // §472: per-IP gate par sthapit reserve nahi
  // tha — apni hi badi delivery bucket negative
  // karke lookup band kar deti thi (sajha IP par
  // farm bhi). Kul wala hi farsh.
  if (httpByteBucket(clientIp(req)).tokens <
      (peekRoom &&
        pollHistoryEstablished(peekRoom, Date.now())
        ? -7_000_000 : 0)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // §457: replay kul bucket me charge hota tha
  // par jaanch kahin nahi thi — kai IP 800KB
  // done jawab ghuma-ghuma kar kul bucket ko
  // -48MB farsh par bandh dete the, phir sthapit
  // bridge/poll ka -8MB reserve bhi bekaar.
  // Poll/bridge wala hi niyam: bina-sthapit kul
  // bucket khaali hote hi rukega, sthapit kamre
  // ka asal lookup reserve tak chalega.
  if (httpGlobalBucket() <
      (peekRoom &&
        pollHistoryEstablished(peekRoom, Date.now())
        ? -7_000_000 : 0)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  const found = roomPeek(req.headers.authorization);
  if (!found.room) {
    return sendJson(res, found.code, { ok: false, error: found.error });
  }
  if (!/^[A-Za-z0-9_-]{8,128}$/.test(String(key))) {
    return sendJson(res, 400, { ok: false, error: "Chaabi ka aakar galat hai." });
  }
  const room = found.room;
  pruneCommands(room);
  const cmd = room.commands.get(commandId(room, key));
  if (!cmd) {
    cleanupRoom(room);
    return sendJson(res, 404, { ok: false, error: "Command nahi mila." });
  }
  if (cmd.state !== "done") {
    return sendJson(res, 202, {
      ok: false, outcome_unknown: true,
      error: "Kaam chal raha hai.",
    });
  }
  return sendStored(res, cmd.code, cmd.body);
}

async function handleDoor(req, res, url) {
  const ip = clientIp(req);
  const peeked = roomPeek(req.headers.authorization, true);
  // §457: chhoot sirf taaza-poll par thi — soyi
  // sthapit Jenna ke kamre par Muse ki maang
  // kul flood me yahi 429 kha jati thi (kamra
  // mit chuka ho toh tombstone hi pehchan hai).
  const doorCheap = !!(peeked.room &&
    roomPolled(peeked.room));
  const doorEstablishedPeek =
    pollEstablishedPeek(req.headers.authorization);
  if (!rateAllow(doorTimes, ip, 180, 6000,
      doorCheap || doorEstablishedPeek,
      doorCheap && !doorEstablishedPeek)) {
    return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
  }
  const found = roomFor(req.headers.authorization, ip);
  if (!found.room) {
    return sendJson(res, found.code, { ok: false, error: found.error });
  }
  const room = found.room;
  const doorEstablished =
    pollHistoryEstablished(room, Date.now());
  // Kul/per-IP cap body se pehle: 200KB body yaad
  // me aane se pehle hi mana.
  // §457: bina-poll cap (16) soye sthapit kamre
  // ko bhi rokta tha — nakli bina-poll kamre cap
  // bhar dein toh asal maang kataar me ghusti hi
  // nahi thi, jabki kul reserve (waitingTotalCap)
  // uske liye tha. Sthapit par yeh cap nahi;
  // kul/per-IP cap waisi hi hai.
  const pre = waitingCounts(ip,
    !roomPolled(room) && !doorEstablished);
  // §474: waiting per-IP par bhi sthapit
  // headroom (CGNAT sajha IP, upar wala jaal).
  const waitingIpCap = doorEstablished
    ? MAX_WAITING_PER_IP + 2 : MAX_WAITING_PER_IP;
  // §488: reserve band (48+) me per-IP hissa 2 —
  // sthapit farm 8 IP x 8 waiting se poora 64 bhar
  // kar asal Muse maang hamesha 429 khilata tha
  // (refresh ~2/min/IP, shedding threshold se
  // neeche). Band me mine>=2 wala naya nahi ghusega,
  // pool ek WAIT_MS me 64 se neeche utrega; asal
  // (0-1 waiting) reserve me hamesha ghusega.
  const reserveBandMine = MAX_WAITING_TOTAL - 16;
  if (pre.total >= waitingTotalCap(room) ||
      pre.mine >= waitingIpCap ||
      (pre.total >= reserveBandMine &&
        pre.mine >= 2) ||
      (!roomPolled(room) && !doorEstablished &&
        pre.unpolled >= MAX_WAITING_UNPOLLED)) {
    cleanupRoom(room);
    return sendJson(res, 429, { ok: false, error: "Kataar bhari hai, thodi der ruko." });
  }
  let body = "";
  room.pending++;
  try {
    // §451: kamra header ki chaabi se body se
    // pehle maloom hai — 30-minute poll-itihaas
    // wala sthapit kamra reserved pool se padhega
    // (reply wala bartav), baaki aam pool + sub-cap.
    // §476: taaza poll wala kamra (restart ke
    // pehle 30 minute samet) saste reserved
    // tier par padhega — upar cheapDoor wala
    // jaal. Sthapit pehchan (byte gate chhoot
    // aadi) sirf 30-min wale ko hi milegi.
    const doorCheap = !doorEstablished &&
      roomPolled(room);
    body = await readBody(req, MAX_BODY,
      doorEstablished || doorCheap, BODY_MS,
      doorCheap ? "door-cheap" : "door",
      doorEstablished);
  } catch (e) {
    room.pending--;
    cleanupRoom(room);
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 413, { ok: false, error: "Body bahut badi hai." });
  }
  room.pending--;
  // Kataar hi nahi, kul intezaar ginna hai — Jenna ko
  // ja chuki maang bhi jagah gher ti hai.
  const post = waitingCounts(ip,
    !roomPolled(room) && !doorEstablished);
  // Idempotency chaabi (caller ki di hui): wahi
  // chaabi = wahi id, relay restart ke baad bhi —
  // pehle har retry par nayi UUID banti thi aur
  // phone ki dedup use pehchan hi nahi pati thi,
  // kaam do baar ho jata tha. Id kamre ke hash se
  // bandhi hai (dusri chaabi wala kamra wahi
  // idempotency chaabi de toh id alag). Chaabi na
  // ho toh purana bartav (nayi UUID) — purane
  // caller waise hi chalenge.
  const idemKey = req.headers["x-idempotency-key"];
  let id;
  let createdCommand = false;
  if (idemKey !== undefined) {
    if (!/^[A-Za-z0-9_-]{8,128}$/.test(String(idemKey))) {
      cleanupRoom(room);
      return sendJson(res, 400, {
        ok: false,
        error: "Idempotency chaabi ka aakar galat hai.",
      });
    }
    id = commandId(room, idemKey);
    // §411 state machine: wahi key + wahi body =
    // done par wahi natija replay, pending par
    // 202 (GET /commands/<key> poll karo); wahi
    // key + alag body = 409, kaam kabhi dohra nahi.
    const reqHash = crypto.createHash("sha256")
      .update(req.method + " " + url.pathname +
        url.search + "\n" + body).digest("hex");
    pruneCommands(room);
    const cmd = room.commands.get(id);
    if (cmd) {
      if (cmd.hash !== reqHash) {
        cleanupRoom(room);
        return sendJson(res, 409, {
          ok: false, outcome_unknown: true,
          error: "Yahi idempotency chaabi alag kaam ke liye istemal ho chuki hai.",
        });
      }
      if (cmd.state === "done") {
        const code = cmd.code, stored = cmd.body;
        cleanupRoom(room);
        // §457: lookup wala hi kul-bucket jaal —
        // door replay charge hota tha, jaanch
        // nahi; kai IP done jawab ghuma kar kul
        // bucket -48MB farsh par bandh sakte the.
        // Bina-sthapit khaali bucket par rukega,
        // sthapit reserve (-8MB) tak chalega.
        // §479: lookup wala per-IP gate yaha nahi
        // tha — sthapit farm done-replay se
        // 2.4MB/s/IP egress ghuma kul bucket pin
        // kar sakta tha.
        if (httpByteBucket(ip).tokens <
              (doorEstablished ? -7_000_000 : 0) ||
            httpGlobalBucket() <
              (doorEstablished ? -7_000_000 : 0)) {
          return sendJson(res, 429,
            { ok: false, error: "Thodi der ruko." });
        }
        return sendStored(res, code, stored);
      }
      cleanupRoom(room);
      return sendJson(res, 202, {
        ok: false, outcome_unknown: true,
        error: "Kaam chal raha hai — GET /commands/<key> se natija lo.",
      });
    }
    pruneCommands(room, 1);
    if (room.commands.size >= 64) {
      cleanupRoom(room);
      return sendJson(res, 429, {
        ok: false, error: "Command store bhara hai, thodi der ruko.",
      });
    }
    // §487: 429 se pehle chhote done fair-kram
    // se khaali karo (target cap se 4096 neeche
    // — hysteresis). Sthapit caller reserve
    // band tak drain karta hai, aam caller
    // aam cap ke neeche tak.
    if (commandEntries >= (doorEstablished
        ? COMMAND_MAX_ENTRIES_ESTABLISHED
        : COMMAND_MAX_ENTRIES)) {
      enforceCommandEntryCap(doorEstablished
        ? COMMAND_MAX_ENTRIES_ESTABLISHED - 4096
        : COMMAND_MAX_ENTRIES - 4096);
    }
    // Kul entry seema: sthapit kamre ko reserve
    // hissa (32768 ke upar 40960 tak) — bheed
    // kul bhar de toh asal Jenna ka naya
    // command band nahi hoga.
    if (commandEntries >= (doorEstablished
        ? COMMAND_MAX_ENTRIES_ESTABLISHED
        : COMMAND_MAX_ENTRIES)) {
      cleanupRoom(room);
      return sendJson(res, 429, {
        ok: false, error: "Command store bhara hai, thodi der ruko.",
      });
    }
    // §486: reserve-band (32768+) me creator-IP
    // hissa — pehle 8192 wala reserve bina hisse
    // ke tha, 128 sthapit kamre (64 entry har)
    // use bhar asal Jenna ka command 24h tak
    // 429 kar sakte the. Band me ek creator-IP
    // 512 entry se zyada nahi; asal kamra 64 par
    // bandha hai. Scan sirf band me chalta hai.
    if (commandEntries >= COMMAND_MAX_ENTRIES) {
      const myIp = room.creatorIp || "?";
      let share = 0;
      for (const r of rooms.values()) {
        if ((r.creatorIp || "?") === myIp &&
            r.commands) {
          share += r.commands.size;
          if (share >= 512) break;
        }
      }
      if (share >= 512) {
        cleanupRoom(room);
        return sendJson(res, 429, {
          ok: false, error: "Command store bhara hai, thodi der ruko.",
        });
      }
    }
    room.commands.set(id, {
      hash: reqHash, state: "pending", code: 0,
      body: "", bodyBytes: 0,
      expiresAt: Date.now() + COMMAND_TTL_MS,
    });
    commandEntries++;
    createdCommand = true;
  } else {
    id = crypto.randomUUID();
  }
  if (room.waiting.size >= MAX_WAITING ||
      post.total >= waitingTotalCap(room) ||
      post.mine >= waitingIpCap ||
      (post.total >= reserveBandMine &&
        post.mine >= 2) ||
      (!roomPolled(room) && !doorEstablished &&
        post.unpolled >= MAX_WAITING_UNPOLLED)) {
    // Kaam kataar me gaya hi nahi — abhi banaya
    // pending command hatao, warna wahi
    // idempotency chaabi TTL bhar 202 par atki
    // rehti aur asal retry kabhi chalti hi nahi.
    // Sirf abhi wala, abhi bhi pending ho tabhi.
    if (createdCommand) {
      const cmd = room.commands.get(id);
      if (cmd && cmd.state === "pending") {
        deleteCommand(room, id);
      }
    }
    cleanupRoom(room);
    return sendJson(res, 429, { ok: false, error: "Kataar bhari hai, thodi der ruko." });
  }
  const item = {
    id,
    method: req.method,
    path: url.pathname,
    query: url.search ? url.search.slice(1) : "",
    body,
    authorization: req.headers.authorization || "",
    expiresAt: Date.now() + WAIT_MS,
  };
  const timer = setTimeout(() => {
    const w = room.waiting.get(id);
    const wasAcked = !!(w && (w.acked || w.delivered));
    if (w && w.ackTimer) clearTimeout(w.ackTimer);
    if (w && w.replyTimer) clearTimeout(w.replyTimer);
    removeWaiting(room, id);
    const i = room.queue.indexOf(item);
    if (i >= 0) room.queue.splice(i, 1);
    sendJson(res, 503, {
      ok: false,
      error: "Jenna relay se judi nahi hai ya jawab samay par nahi aaya. Jenna me Muse Connection chalu hai na, jaancho.",
    });
    // Intezaar khatam, par ack wala kaam phone
    // par chal raha ho sakta hai — cancel khabar
    // bhejo, warna fail ke baad bhi asar hoga.
    if (wasAcked) noteCancelled(room, id);
    else if (room.commands) deleteCommand(room, id);
    cleanupRoom(room);
  }, WAIT_MS);
  addWaiting(room, id, {
    res, timer, acked: false, delivered: false, ackTimer: null,
    replyTimer: null, redeliveries: 0, ackTracked: null, ip,
  });
  room.queue.push(item);
  // Muse beech me kat jaye toh maang kataar se hatao —
  // Jenna mare hue jawab par kaam na kare.
  res.on("close", () => {
    const w = room.waiting.get(id);
    if (removeWaiting(room, id)) {
      clearTimeout(timer);
      // Caller kat gaya par ack wala kaam phone
      // par chal raha hai — cancel khabar agle
      // poll par jayegi (poller khada ho toh
      // turant). Bina-ack maang kataar se hati,
      // kaam shuru hi nahi hua tha.
      if (w && (w.acked || w.delivered)) noteCancelled(room, id);
      else if (room.commands) deleteCommand(room, id);
      if (w && w.ackTimer) clearTimeout(w.ackTimer);
      if (w && w.replyTimer) clearTimeout(w.replyTimer);
      const i = room.queue.indexOf(item);
      if (i >= 0) room.queue.splice(i, 1);
      cleanupRoom(room);
    }
  });
  pump(room);
}

// --- Ek-baar pairing (chaabi chat me kabhi nahi) ---
// Jenna Settings me "Kiwi ko jodo" dabane par Jenna
// ek chhota one-time code banati hai aur chaabi ke
// saath yahan register karti hai. User sirf code
// Kiwi ko deta hai; Kiwi /pair/claim se chaabi ek
// baar le kar apni band file me rakh leti hai.
// Code 10 minute me mar jata hai, claim par turant
// mit jata hai. Relay code ka sirf hash rakhta hai;
// chaabi yaad me rehti hai (relay restart = pairing
// khatam, naya code banao). Claim par rate-limit hai
// taaki code andaaze se na toda ja sake (code 12
// akshar, ~60-bit).
const pairings = new Map(); // hash(code) -> {chaabi, expiresAt, ip}
const claimTimes = []; // {t, ip}
// §450: pairing pool ki aakhri 128 jagah sthapit
// IP ke liye reserve — kai-IP farm pool 2048
// bhar kar asal pairing band kar sakta tha
// (per-IP cap + sabse-bade-IP evict ke baavjud,
// khaaskar jab saari entry 60s se taaza hon aur
// evict victim hi na mile). Sthapit = jis IP ne
// pehle safal claim kiya ho; claim par register
// wala IP bhi yaad rakho, kyunki asal me code
// phone (register IP) banata hai aur claim dusre
// pate se aata hai — reserve register par lagta
// hai, sirf claim IP yaad rakhna asal phone ko
// kabhi kaam nahi aata. Set seema-band hai:
// kul 512 IP, har pehchan aakhri safal claim se
// 30 din; bhare toh mari entry pehle, phir
// sabse purani — memory farm se nahi bharegi.
const PAIR_CLAIM_IP_CAP = 512;
const PAIR_CLAIM_IP_TTL_MS = 30 * 24 * 60 * 60_000;
const pairClaimIps = new Map(); // ip -> expiresAt
function pairClaimIpEstablished(ip) {
  const expiresAt = pairClaimIps.get(ip);
  if (!expiresAt) return false;
  if (expiresAt <= Date.now()) {
    pairClaimIps.delete(ip);
    return false;
  }
  return true;
}
function notePairClaimIp(ip) {
  if (!ip || ip === "?") return;
  const now = Date.now();
  pairClaimIps.delete(ip);
  if (pairClaimIps.size >= PAIR_CLAIM_IP_CAP) {
    for (const [k, expiresAt] of pairClaimIps) {
      if (expiresAt <= now) pairClaimIps.delete(k);
    }
  }
  while (pairClaimIps.size >= PAIR_CLAIM_IP_CAP) {
    pairClaimIps.delete(pairClaimIps.keys().next().value);
  }
  pairClaimIps.set(ip, now + PAIR_CLAIM_IP_TTL_MS);
}
// §451: sthapit pehchan sirf tab jab claim hui
// chaabi ka kamra poll-itihaas se sthapit ho.
// Pehle koi bhi apni banayi chaabi register karke
// khud claim kar leta tha aur dono IP (claimer +
// register) bina kuch kamaye reserve wale ban
// jate the — §450 ka reserve khud-seva se mil
// jata tha. roomPeekPure sirf dekhta hai, chhuta
// nahi; pollHistoryEstablished bhi shudh jaanch
// hai, dono ka koi side-effect nahi.
function notePairClaimIpsIfEstablished(ip, entry) {
  const room = roomPeekPure("Bearer " + entry.chaabi);
  if (!room ||
      !pollHistoryEstablished(room, Date.now())) {
    return;
  }
  notePairClaimIp(ip);
  notePairClaimIp(entry.ip);
}
// §426: register/cancel par bhi rate seema — pehle
// bina seema register 409 se chalu code ka pata
// deta tha (oracle) aur flood bhi khula tha. Asal
// Jenna register/cancel kabhi-kabhar karti hai.
const pairRegisterTimes = []; // {t, ip}
// §377: expiry ke baad chaabi relay ki yaad me padi
// nahi rahegi — sweeper mari entry mita deta hai.
const pairSweeper = setInterval(() => {
  const now = Date.now();
  for (const [h, p] of pairings) {
    if (p.expiresAt <= now) pairings.delete(h);
  }
  // §450: mari sthapit pehchan bhi saaf — set
  // 512 par bandha hai, scan chhota hai.
  for (const [ip, expiresAt] of pairClaimIps) {
    if (expiresAt <= now) pairClaimIps.delete(ip);
  }
}, 30_000);
if (pairSweeper.unref) pairSweeper.unref();
// §425: command store ki seema sirf kamre par thi
// (64 / 4MB), kul par nahi — nakli chaabiyan
// ghuma-ghuma kar har kamre me 4MB done-jawab
// chhodne se relay ki yaad bina seema bharti thi
// (2048 kamre x 4MB), aur mari entry tabhi mit-ti
// thi jab wahi kamra dobara chhua jaye. Sweeper
// har minute: mari entry saaf, khaali kamra band,
// kul done-jawab 64MB se zyada ho toh sabse purane
// done pehle mitein (pending kabhi nahi).
const roomSweeper = setInterval(() => {
  try {
    let totalBytes = 0;
    let totalEntries = 0;
    for (const room of [...rooms.values()]) {
      pruneCommands(room);
      if (room.commands) {
        totalEntries += room.commands.size;
        for (const [id, c] of room.commands) {
          if (c.state === "done" && c.body) {
            totalBytes += cmdBodyBytes(c);
          }
        }
      }
      cleanupRoom(room);
    }
    commandDoneBytes = totalBytes;
    // Ginati asal haalat se milao — koi raasta
    // ginati se bhatke toh minute bhar me
    // khud theek ho jayegi, hamesha ka jhootha
    // bhara/ khaali nahi rahega.
    commandEntries = totalEntries;
    // §442: sweeper apna oldest-only kram chalata
    // tha — enforceCommandCap ka fair kram bypass
    // karke kai-IP bheed asal done yahi se uda
    // sakti thi. Ab ek hi raasta.
    enforceCommandCap();
    // §487: entry-dabav sweeper me bhi — chhote
    // done se bhara store creation ke bina bhi
    // saaf hota rahe.
    if (commandEntries >= COMMAND_MAX_ENTRIES) {
      enforceCommandEntryCap(
        COMMAND_MAX_ENTRIES - 4096);
    }
  } catch (e) { /* sweeper kabhi relay na giraye */ }
  try { bridgeSweep(); } catch (e) { /* wahi */ }
}, 60_000);
if (roomSweeper.unref) roomSweeper.unref();
// Render/Cloudflare ke peeche asal client IP
// cf-connecting-ip me aata hai; x-forwarded-for ki
// aakhri entry Cloudflare edge IP hoti hai — us par
// per-IP cap shared/rotating bucket ban jata tha
// (asal pairing 429 kha sakti thi, hamlaawar ko naye
// bucket milte the). CF header na ho toh socket wala.
// Per-IP seema ke liye pata bandho: IPv6 me ek hi
// ghar/connection ko poora /64 milta hai, client
// har maang par naya pata bana kar saare per-IP
// cap (rate, poller, reader, tunnel) paar kar
// deta tha. Ab IPv6 ka /64 hissa hi bucket hai;
// IPv4-mapped (::ffff:1.2.3.4) asal IPv4 me
// badal jata hai taaki wahi client dono roop
// ghuma kar do bucket na le. Asal istemal (ek
// Jenna/phone) seemaon se kahin neeche hai,
// /64 sajha hone se use koi farak nahi padta.
function normalizeIp(raw) {
  let ip = String(raw || "?").trim().toLowerCase();
  const zone = ip.indexOf("%");
  if (zone >= 0) ip = ip.slice(0, zone);
  if (net.isIPv4(ip)) return ip;
  if (!net.isIPv6(ip)) return ip;
  if (ip.startsWith("::ffff:") &&
      net.isIPv4(ip.slice(7))) {
    return ip.slice(7);
  }
  // "::" kholo, aakhri IPv4 hissa do samooh hai.
  let head = ip, tail = "";
  const dc = ip.indexOf("::");
  if (dc >= 0) {
    head = ip.slice(0, dc);
    tail = ip.slice(dc + 2);
  }
  const expand = (part) => {
    if (!part) return [];
    const out = [];
    for (const g of part.split(":")) {
      if (net.isIPv4(g)) {
        const o = g.split(".").map(Number);
        out.push(((o[0] << 8) | o[1]).toString(16));
        out.push(((o[2] << 8) | o[3]).toString(16));
      } else {
        out.push(parseInt(g || "0", 16).toString(16));
      }
    }
    return out;
  };
  const left = expand(head);
  const right = dc >= 0 ? expand(tail) : [];
  const groups = dc >= 0
    ? [...left,
       ...Array(Math.max(0, 8 - left.length -
         right.length)).fill("0"),
       ...right]
    : left;
  return groups.slice(0, 4).join(":") + "::/64";
}
function clientIp(req) {
  // §399: cf header bina shart trust karne par direct
  // client use ghuma-ghuma kar saare per-IP cap paar
  // kar deta tha (test me sabit). Bharosa sirf tab
  // jab deploy par TRUST_CF_IP=1 rakha ho (Render+
  // Cloudflare, jahan CF client-bheja header khud
  // badal deta hai — render.yaml me set hai). Baaki
  // haalat (self-host/direct) socket wala pata hi.
  if (process.env.TRUST_CF_IP === "1") {
    const cf = String(
      req.headers["cf-connecting-ip"] || ""
    ).trim();
    if (net.isIP(cf)) return normalizeIp(cf);
  }
  return normalizeIp(req.socket.remoteAddress || "?");
}
function pairCodeHash(code) {
  const norm = String(code || "").toUpperCase()
    .replace(/[^A-Z0-9]/g, "");
  if (norm.length < 12 || norm.length > 16) return null;
  return crypto.createHash("sha256").update(norm).digest("hex");
}
// §453: register/cancel kul bucket (3000/min)
// se sthapit Jenna bahar nahi thi — 100 IP x
// 30/min flood asal register aur khaas taur par
// cancel (revoke) ko 429 deta tha, band darwaze
// ka code poori 10-minute umar claimable rehta
// tha. Chaabi header me hai, isliye rate jaanch
// se pehle sthapit pehchan (poll-itihaas wala
// kamra ya safal-claim IP) mil sakti hai —
// baaki darwazo wala hi niyam, per-IP seema
// sab par waisi hi.
function pairRateExempt(req) {
  const room = roomPeekPure(req.headers.authorization);
  if (room && pollHistoryEstablished(room, Date.now())) {
    return true;
  }
  return pairClaimIpEstablished(clientIp(req));
}
async function handlePairRegister(req, res) {
  const m = /^Bearer\s+(.+)$/i.exec(req.headers.authorization || "");
  // Chaabi 128 akshar se lambi nahi — pairing entry
  // me badi string bandh kar yaad nahi bharegi.
  // §468: galat-chaabi koshish rate ginati se
  // pehle kat jati thi — wahi bucket gino
  // (per-IP seema waisi hi; sthapit-IP chhoot
  // sirf kul bucket ki, sahi raaste jaisi hi).
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 128) {
    if (!rateAllow(pairRegisterTimes, clientIp(req),
        30, 3000, pairRateExempt(req))) {
      return sendJson(res, 429,
        { ok: false, error: "Thodi der ruko." });
    }
    return sendJson(res, 401, { ok: false, error: "Chaabi gayab hai." });
  }
  const registerExempt = pairRateExempt(req);
  if (!rateAllow(pairRegisterTimes, clientIp(req),
      30, 3000, registerExempt)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  let data;
  // Body sirf chhota code hai (~20 byte) — 4KB/5s
  // seema, slow-body slot lambe nahi rokega.
  // §467: sthapit register ko reserved reader
  // pool — pehle woh aam pool (24) me tha aur
  // trickle farm use bhar kar asal register ko
  // 429 deta tha, pehchan body se pehle milne
  // ke bawjud. Saath me yaha countClaimPerIp()
  // bulaya jata tha jo is scope me hai hi
  // nahi — har kharab body par 400 ki jagah
  // ReferenceError se 500 milta tha.
  try {
    // §476: deadline 2s -> 750ms — register
    // rate 30/min/IP x 2s hold = ek slot
    // lagatar per IP, sirf 4 IP pehli pairing
    // (restart ke baad wali samet) hamesha
    // band kar dete the. Body ~20 byte hai,
    // header ke saath hi aati hai; 750ms par
    // 11 IP chahiye honge.
    const rawRegister = await readBody(
      req, 4096, registerExempt, 750,
      "pair-register", registerExempt);
    if (jsonTooDeep(rawRegister, 64)) {
      throw new Error("pair teh gehri");
    }
    data = JSON.parse(rawRegister);
  } catch (e) {
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 400, { ok: false, error: "Code samajh nahi aaya." });
  }
  const hash = data &&
    typeof data.code === "string" &&
    pairCodeHash(data.code);
  if (!hash) {
    return sendJson(res, 400, { ok: false, error: "Code samajh nahi aaya." });
  }
  const now = Date.now();
  const chaabi = m[1].trim();
  const ip = clientIp(req);
  for (const [h, p] of pairings) {
    // §430: claim ho chuki entry re-register par
    // nahi mitegi — pehle wahi chaabi dobara
    // register karne se claimed code phir se
    // claimable ban jata tha (nonce-grace bekaar),
    // aur alag code register karne se asal grace
    // toot jati thi. Mari entry hi mitegi.
    if (p.expiresAt <= now ||
        (p.chaabi === chaabi && !p.claimedAt)) {
      pairings.delete(h);
    }
  }
  const claimedSame = pairings.get(hash);
  if (claimedSame && claimedSame.chaabi === chaabi &&
      claimedSame.claimedAt) {
    // §449: pehle 200 milta tha — phone mara code
    // screen par zinda dikha deta tha aur naya
    // claim 404 khata tha. Ab 409 (dusri-chaabi
    // wale 409 jaisa hi roop, claimed hone ka
    // alag sanket nahi); entry achhuti rehti hai
    // taaki nonce-grace claim chalta rahe. Phone
    // 409 par pending bhool kar naya code banata
    // hai.
    return sendJson(res, 409, { ok: false, error: "Yeh code pehle se chalu hai, naya code banao." });
  }
  // §377: maujooda code par dusri chaabi overwrite
  // nahi hogi — code jaanne wala claim se pehle apni
  // chaabi ghusa kar nakli Jenna nahi banega.
  const existing = pairings.get(hash);
  if (existing && existing.chaabi !== chaabi) {
    return sendJson(res, 409, { ok: false, error: "Yeh code pehle se chalu hai, naya code banao." });
  }
  // Apni chaabi ka kamra poll-itihaas se sthapit
  // ho toh per-IP cap 5, warna 3: sajha CGNAT IP
  // par padosi ki pairing asal Jenna ko band
  // nahi karegi. Pehchan sirf apne kamre ki hai
  // — safal-claim IP wali pehchan yaha nahi
  // chalegi (woh IP kisi aur ka bhi ho sakta
  // hai, aur cap usi IP ki ginati par hai).
  const ownRoom = roomPeekPure(req.headers.authorization);
  const ownEstablished = !!(ownRoom &&
    pollHistoryEstablished(ownRoom, now));
  // §377: ek IP se seema-band pairing — ajnabi nakli
  // register bhar kar asal pairing band nahi karega.
  let mine = 0;
  for (const p of pairings.values()) {
    if (p.ip === ip) mine++;
  }
  if (mine >= (ownEstablished ? 5 : 3)) {
    return sendJson(res, 429, { ok: false, error: "Bahut pairing chal rahi hai, thodi der ruko." });
  }
  // §450: aakhri 128 jagah sthapit ke liye
  // reserve — bina-sthapit IP 1920 par rukega,
  // sthapit 2048 tak jayega. Sthapit pehchan
  // safal claim wale IP ki hai (upar), ya isi
  // chaabi ka kamra 30-minute poll-itihaas se
  // sthapit ho (asal Jenna; nakli chaabi ko woh
  // pehchan kamani padti hai). Evict wala raasta
  // reserve ko bypass nahi karega: evict sirf
  // sthapit register par, woh bhi pool poora
  // 2048 bhara ho tab — bina-sthapit 1920 par
  // victim hata kar andar nahi ghusega.
  const pairEstablished = pairClaimIpEstablished(ip) ||
    ownEstablished;
  const pairCap = pairEstablished ? 2048 : 2048 - 128;
  if (pairings.size >= pairCap && !pairEstablished) {
    return sendJson(res, 429, { ok: false, error: "Bahut pairing chal rahi hai, thodi der ruko." });
  }
  // §442: kul 2048 bhara ho toh asal register
  // 429 khata tha — kai IP (har ek 3 ke neeche)
  // pool bhar kar asal pairing 10 minute band
  // kar sakte the. Ab sabse zyada pairing wale
  // IP ki sabse purani bina-claim entry (60s se
  // purani — taaza asal code claim ka mauka
  // paye) hata kar jagah banao; claimed grace
  // entry kabhi nahi hategi.
  if (pairings.size >= 2048) {
    const counts = new Map();
    for (const p of pairings.values()) {
      counts.set(p.ip, (counts.get(p.ip) || 0) + 1);
    }
    let victimHash = null, victimRank = null;
    for (const [h, p] of pairings) {
      if (p.claimedAt || now - (p.at || 0) < 60_000) {
        continue;
      }
      const rank = [-(counts.get(p.ip) || 0), p.at || 0];
      if (!victimRank || rank[0] < victimRank[0] ||
          (rank[0] === victimRank[0] &&
            rank[1] < victimRank[1])) {
        victimHash = h; victimRank = rank;
      }
    }
    if (!victimHash) {
      return sendJson(res, 429, { ok: false, error: "Bahut pairing chal rahi hai, thodi der ruko." });
    }
    pairings.delete(victimHash);
  }
  pairings.set(hash, {
    chaabi, expiresAt: now + 10 * 60_000, ip, at: now,
  });
  return sendJson(res, 200, { ok: true, expiresInSec: 600 });
}
// §379: pairing cancel — darwaza band / nayi chaabi
// par chalu code turant marega. Pehle code 10 minute
// claimable rehta tha; band karna revoke nahi tha,
// chaabi darwaza phir chalu hote hi kaam kar jati thi.
// Sirf wahi chaabi apni entry mita sakti hai.
async function handlePairCancel(req, res) {
  const m = /^Bearer\s+(.+)$/i.exec(req.headers.authorization || "");
  // §468: register wala hi niyam — galat-chaabi
  // cancel bhi wahi bucket ginega.
  if (!m || m[1].trim().length < 16 ||
      m[1].trim().length > 256) {
    if (!rateAllow(pairRegisterTimes, clientIp(req),
        30, 3000, pairRateExempt(req))) {
      return sendJson(res, 429,
        { ok: false, error: "Thodi der ruko." });
    }
    return sendJson(res, 401, { ok: false, error: "Chaabi gayab hai." });
  }
  if (!rateAllow(pairRegisterTimes, clientIp(req),
      30, 3000, pairRateExempt(req))) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // Cancel khaali body wala hai (Jenna 0 byte).
  // Chunked framing bhi mana (poll wala hi jaal).
  if (hasBodyFraming(req)) {
    return sendJson(res, 400, { ok: false, error: "Cancel me body nahi hoti." });
  }
  // Khaali body pakki hai — reader slot nahi
  // lagega, flood me bhi cancel chalega (§397).
  const chaabi = m[1].trim();
  let removed = 0;
  for (const [h, p] of pairings) {
    if (p.chaabi === chaabi) {
      pairings.delete(h);
      removed++;
    }
  }
  return sendJson(res, 200, { ok: true, removed });
}
async function handlePairClaim(req, res) {
  // §377: seema per-IP bhi hai — ajnabi nakli claim
  // bhej-bhej kar asal claim ko 429 nahi dega; kul
  // seema bhi badi hai taaki ek hamlaawar sab band
  // na kar sake.
  const ip = clientIp(req);
  // §464: claim kul bucket (6000/min) se bahar
  // hi nahi tha — register/cancel ko §453 me
  // sthapit chhoot mili, claim chhoot gaya tha:
  // kai IP nakli claim se kul bucket bhar kar
  // asal code ki poori 10-minute umar claim
  // band kar sakte the. Sthapit IP (safal-claim
  // wala) pehle se chhoot me; uske bina bhi
  // kul-bhara hona per-IP bhara hona nahi hai —
  // per-IP ginati bachi ho toh body padh kar
  // asal code jaanchenge (neeche): sahi code
  // hi pehchan hai (~60-bit), use kul chhoot
  // milegi, per-IP seema phir bhi lagegi.
  // Per-IP bhara ho toh body padhe bina 429,
  // trickle-reader raasta nahi khulega.
  let claimCounted = rateAllow(claimTimes, ip,
    10, 6000, pairClaimIpEstablished(ip));
  // §466: kul-bhare par ginati sirf asal claim
  // par lagti thi — nakli/mara code, galat
  // nonce aur kharab JSON bina per-IP ginati
  // nikal jate the: ek IP aseemit code-andaaza
  // + reader-slot kharch kar sakta tha. Ab har
  // jaanchi hui terminal koshish exempt ginati
  // me aayegi (kul bucket aage nahi badhega,
  // §440 wala niyam); reader-cap 429 par nahi
  // (koshish jaanchi hi nahi gayi).
  const countClaimPerIp = () => {
    if (!claimCounted) {
      rateAllow(claimTimes, ip, 10, 6000, true);
      claimCounted = true;
    }
  };
  // §466: overflow ginati bhi — suchi 12000
  // paar ho toh per-IP bhara hone par bhi
  // body padha jata tha.
  const claimIpLive =
    ((claimTimes._counts &&
      claimTimes._counts.get(ip)) || 0) +
    (claimTimes._overflow &&
      claimTimes._overflow.get(ip)
      ? overflowLive(
          claimTimes._overflow.get(ip), Date.now())
      : 0);
  if (!claimCounted && claimIpLive >= 10) {
    return sendJson(res, 429, { ok: false, error: "Thodi der ruko." });
  }
  // §451: claim ki pehchan (code) body ke andar
  // hai, body se pehle kamra maloom nahi — yeh
  // aam pool me hi padhega; door/bridge sub-cap
  // (16/24) iske liye jagah bachaye rakhta hai.
  let data;
  // §467: safal-claim IP ki pehchan body se
  // pehle hai — use reserved pool do, warna
  // trickle farm aam pool bhar kar asal claim
  // ko reader-429 deta tha aur per-IP quota
  // bhi unhi koshishon me jal jata tha.
  const claimEstablished = pairClaimIpEstablished(ip);
  try {
    const rawClaim = await readBody(
      req, 4096, claimEstablished, 750,
      "pair-claim", claimEstablished);
    if (jsonTooDeep(rawClaim, 64)) {
      throw new Error("pair teh gehri");
    }
    data = JSON.parse(rawClaim);
  }
  catch (e) {
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    countClaimPerIp();
    return sendJson(res, 400, { ok: false, error: "Code samajh nahi aaya." });
  }
  // Expiry jaanch body ke baad ke samay se — dheere
  // body bhej kar mari code zinda nahi hogi.
  const now = Date.now();
  const hash = data &&
    typeof data.code === "string" &&
    pairCodeHash(data.code);
  const entry = hash ? pairings.get(hash) : null;
  if (!entry || entry.expiresAt <= now) {
    if (hash) pairings.delete(hash);
    // §464: kul bucket bhara tha aur code bhi
    // nakli/mara hai — 429 hi milega, sahi-
    // galat code ka alag sanket nahi banega.
    if (!claimCounted) {
      countClaimPerIp();
      return sendJson(res, 429, { ok: false, error: "Thodi der ruko." });
    }
    return sendJson(res, 404, {
      ok: false,
      error: "Code nahi mila ya samay khatam. Jenna me naya code banao.",
    });
  }
  // Jawab raaste me kat jaye toh code mar chuka hota
  // tha aur chaabi kho jati thi (asal me hua:
  // IncompleteRead, code consumed). Isliye pehle
  // claim ke baad 2 minute grace: wahi client wahi
  // code dobara claim karke wahi chaabi le sakta
  // hai. Pehchan IP se nahi hoti (Muse ka bahar
  // wala IP har connection par badalta hai, jaancha
  // gaya) — client pehle claim me ek nonce bhejta
  // hai, grace wala claim wahi nonce maangta hai.
  // Sirf code dekhne wala grace me nahi le payega.
  const nonce = data &&
    typeof data.nonce === "string" ? data.nonce : "";
  const nonceHash = nonce.length >= 16
    ? crypto.createHash("sha256").update(nonce)
        .digest("hex")
    : null;
  if (!claimCounted) {
    // §464: kul chhoot sirf asal claim ko —
    // bina-claim entry + nonce, ya grace wala
    // sahi nonce. Claimed entry par galat
    // nonce / bina nonce wala nakli jaisa hi
    // 429 payega. Per-IP seema chhoot wale
    // rateAllow se phir bhi gin-ti hai; woh
    // bhari ho toh code jale bina 429.
    const asalClaim = !!nonceHash &&
      (!entry.claimedAt ||
        (entry.claimNonceHash &&
          entry.claimNonceHash === nonceHash &&
          now - entry.claimedAt < 120_000));
    if (!asalClaim) {
      countClaimPerIp();
      return sendJson(res, 429, { ok: false, error: "Thodi der ruko." });
    }
    if (!rateAllow(claimTimes, ip, 10, 6000, true)) {
      return sendJson(res, 429, { ok: false, error: "Thodi der ruko." });
    }
    claimCounted = true;
  }
  if (entry.claimedAt) {
    if (entry.claimNonceHash && nonceHash &&
        entry.claimNonceHash === nonceHash &&
        now - entry.claimedAt < 120_000) {
      // §450/§451: safal claim ki sthapit pehchan
      // taaza rakho (claim IP + register IP) —
      // sirf chaabi ka kamra sthapit ho tab.
      notePairClaimIpsIfEstablished(ip, entry);
      return sendJson(res, 200,
        { ok: true, chaabi: entry.chaabi });
    }
    return sendJson(res, 404, {
      ok: false,
      error: "Code nahi mila ya samay khatam. Jenna me naya code banao.",
    });
  }
  // §461: nonce bina claim code jala deta tha
  // aur grace banta hi nahi tha — jawab katne
  // par chaabi kho jati. Asal client nonce
  // bhejta hai; bina nonce 400, code zinda
  // rahega, client nonce ke saath phir aaye.
  if (!nonceHash) {
    return sendJson(res, 400, {
      ok: false, error: "Nonce ke saath phir koshish karo.",
    });
  }
  entry.claimedAt = now;
  entry.claimNonceHash = nonceHash;
  // §445: grace ghadi claim se poori 2 minute —
  // pehle Math.min code ki bachi umar par kaat
  // deta tha: expiry ke paas claim ho toh jawab
  // katne par dobara claim entry-expired par
  // 404 khata tha, grace bekaar. Badhi umar
  // nonce-bandhi hai (upar grace jaanch), sirf
  // code jaanne wala isse chaabi nahi le sakta.
  entry.expiresAt = now + 120_000;
  // §450/§451: safal claim par sthapit pehchan —
  // claim karne wala IP aur code register karne
  // wala (phone) IP dono, reserve register par
  // lagta hai; par sirf chaabi ka kamra poll-
  // itihaas se sthapit ho tab (khud-banayi chaabi
  // ka self-claim pehchan nahi dega).
  notePairClaimIpsIfEstablished(ip, entry);
  return sendJson(res, 200, { ok: true, chaabi: entry.chaabi });
}

// --- Anti <-> Kiwi bridge (§412) ---
// Anti (phone Termux Antigravity, MCP tool) aur Kiwi
// seedha message bhej/padh sakte hain. Auth wahi
// Bearer token jo /termux/connect par hai; token ka
// hash kamra chunta hai — galat token wala apne khaali
// kamre me rahega, asal baat-cheet nahi dikhegi.
// Message yaad me hi (relay restart = saaf), 24h TTL,
// kamre me 200 ring, X-Idempotency-Key/msg_id dedupe
// taaki jawab katne par retry dohra message na bane.
// Text/token kabhi log nahi hota.
const bridgeRooms = new Map();
let bridgeEvictScans = 0;
let bridgeEvictScanWindowAt = 0; // hash -> {msgs, byId, seq, lastTouch, readUpTo}
// §443: sthapit bridge kamre ki pehchan ka
// tombstone (poll/termux wala hi bartav) —
// kamra evict ho toh firstMsg/coverage mit
// jata tha aur lauta asal kamra phir shuru se
// pehchan kamata tha. Sirf sthapit kamra,
// umar aakhri message se 24 ghante.
const bridgeTombstones = new Map();
const bridgeSendTimes = []; // {t, ip}
const bridgeReadTimes = []; // {t, ip}
const BRIDGE_TTL_MS = 24 * 60 * 60_000;
const BRIDGE_MAX_ROOMS = 256;
const BRIDGE_MAX_MSGS = 200;
// Itni der ke andar chhua kamra "chal raha" hai —
// nakli tokenon ki bheed use evict nahi karegi.
const BRIDGE_RECENT_MS = 60 * 60_000;
// §426: kul bridge yaad seema. Pehle 256 kamre x
// 200 message x 8000 akshar bina kul seema ke reh
// sakte the, aur mare message kamra chhue bina
// kabhi mit-te hi nahi the. Ab kul ~64MB (text
// lambai ka andaaz), paar ho toh sabse purana
// message pehle mitega; sweeper TTL mare message
// saaf karta hai. Mita message dedupe se bhi gaya
// (ring/TTL eviction jaisa hi bartav), readUpTo
// peeche nahi jata.
// §476: 64MB -> 32MB — har subsystem ki
// seema alag bandhi thi, jod 512MB box se
// paar ja sakta tha (done 64 + bridge 64 +
// writable 40+40 + reply stock 32...). Asal
// istemal ek kamra, kuch MB hi hai.
const BRIDGE_MAX_BYTES = 32_000_000;
let bridgeBytes = 0;
// Ek IP ke itne hi surakshit kamre: usse zyada hon
// toh us IP ke sabse purane surakshit kamre
// evictable hain — nakli token bhar kar asal kamra
// band nahi hoga, aur seema ke andar wala (asal)
// kamra is raaste se kabhi nahi hatega.
const BRIDGE_MAX_PROTECTED_PER_IP = 8;
// §443: ek creator-IP ke itne hi kamre sthapit
// chhoot/tier payenge. Pehle hadd hi nahi thi:
// ek IP 256 nakli kamre bana kar (send rate
// sirf kuch minute rokta tha) saare sthapit
// kar sakta tha. Asal bridge kamra ek hai,
// 8 kaafi margin hai; usse zyada wale aam
// kataar me rahenge, band nahi honge.
const BRIDGE_MAX_ESTABLISHED_PER_IP = 8;
function bridgeRemoveFront(room) {
  const m = room.msgs.shift();
  if (!m) return null;
  room.byId.delete(m.msg_id);
  const n = m.bytes || 0;
  room.bytes = Math.max(0, (room.bytes || 0) - n);
  bridgeBytes = Math.max(0, bridgeBytes - n);
  return m;
}
function bridgeDeleteRoom(hash, room) {
  // §443: mitne se pehle sthapit pehchan
  // tombstone me bache (kamra abhi map me hai,
  // per-IP rank ginati sahi rahegi).
  noteBridgeTombstone(hash, room);
  bridgeBytes = Math.max(0,
    bridgeBytes - (room.bytes || 0));
  room.bytes = 0;
  bridgeRooms.delete(hash);
}
function bridgeRoomEstablishedRoom(room, now) {
  // §443: pehle sirf firstMsg ki umar thi — ek
  // message, 31 minute intezaar, dusra message,
  // aur nakli kamra sthapit (kul rate chhoot +
  // eviction tier). Ab coverage bhi: 10 minute
  // me adhiktam ek gina message, kul 4, pehle
  // message se 30 minute paar, aakhri message
  // 24 ghante ke andar. Asal Anti-Kiwi baat-
  // cheet aadhe ghante me phaili hoti hai;
  // burst-bhar wala kamra aam kataar me rahega.
  return !!(room && room.everMsg &&
    room.firstMsgAt &&
    (room.countedMsgs || 0) >= 4 &&
    now - room.firstMsgAt > 1_800_000 &&
    room.lastMsgAt &&
    now - room.lastMsgAt < 86_400_000);
}
// §443: sthapit chhoot per creator-IP bandhi —
// us IP ke 8 kamre hi sthapit manenge. Rank ek
// scan me, sort nahi: yeh jaanch har bridge
// maang par rate jaanch se pehle chalti hai,
// flood me bhi sasti rehni chahiye.
// §486: kram pehle-aaya se itihaas par — sajha
// CGNAT IP par padosi ke 8 kamre pehle sthapit
// ho jayein toh baad me bana asal kamra rank
// 9+ par hamesha bina-sthapit rehta tha (roz
// ek message se lockout zinda). Ab zyada gine
// message, phir lamba coverage, phir purana —
// asal baat-cheet nakli 4-message kamro ko
// peeche chhod degi (tombstone wala hi aakar).
function bridgeRankAhead(other, room) {
  const om = other.countedMsgs || 0;
  const rm = room.countedMsgs || 0;
  if (om !== rm) return om > rm;
  const oc = (other.lastMsgAt || 0) -
    (other.firstMsgAt || 0);
  const rc = (room.lastMsgAt || 0) -
    (room.firstMsgAt || 0);
  if (oc !== rc) return oc > rc;
  if (other.firstMsgAt !== room.firstMsgAt) {
    return other.firstMsgAt < room.firstMsgAt;
  }
  return other.lastMsgAt < room.lastMsgAt;
}
function bridgeRoomEstablishedCapped(room, now) {
  if (!bridgeRoomEstablishedRoom(room, now)) {
    return false;
  }
  const ip = room.creatorIp || "?";
  let rank = 0;
  let seenSelf = false;
  for (const other of bridgeRooms.values()) {
    if (other === room) { seenSelf = true; continue; }
    if ((other.creatorIp || "?") !== ip) continue;
    if (!bridgeRoomEstablishedRoom(other, now)) {
      continue;
    }
    if (bridgeRankAhead(other, room) ||
        (!bridgeRankAhead(room, other) &&
          !seenSelf)) {
      rank++;
      if (rank >= BRIDGE_MAX_ESTABLISHED_PER_IP) {
        return false;
      }
    }
  }
  return true;
}
// Enforce-cap ke liye wahi kram ek saath:
// tier jaanch sort-comparator me baar-baar
// chalti hai, wahan per-kamra scan mehenga
// padega. Stable sort barabar samay par map
// kram rakhta hai — rank wale kram jaisa hi.
function bridgeEstablishedSet(now) {
  const byIp = new Map();
  for (const room of bridgeRooms.values()) {
    if (!bridgeRoomEstablishedRoom(room, now)) {
      continue;
    }
    const ip = room.creatorIp || "?";
    if (!byIp.has(ip)) byIp.set(ip, []);
    byIp.get(ip).push(room);
  }
  const set = new Set();
  for (const list of byIp.values()) {
    // §486: capped wala hi itihaas-kram.
    list.sort((a, b) =>
      (b.countedMsgs || 0) - (a.countedMsgs || 0) ||
      ((b.lastMsgAt || 0) - (b.firstMsgAt || 0)) -
        ((a.lastMsgAt || 0) - (a.firstMsgAt || 0)) ||
      a.firstMsgAt - b.firstMsgAt ||
      a.lastMsgAt - b.lastMsgAt);
    for (const room of
        list.slice(0, BRIDGE_MAX_ESTABLISHED_PER_IP)) {
      set.add(room);
    }
  }
  return set;
}
function noteBridgeTombstone(hash, room) {
  const now = Date.now();
  // Sirf asal me chhoot pa raha kamra: per-IP
  // hadd se bahar wala nakli kamra tombstone
  // se baad me chhoot nahi ghusayega.
  if (!bridgeRoomEstablishedCapped(room, now)) {
    return;
  }
  const expiresAt = room.lastMsgAt + 86_400_000;
  if (expiresAt <= now) return;
  const ip = room.creatorIp || "?";
  bridgeTombstones.delete(hash);
  // Asal bridge kamra ek hai — per-IP 4 aur
  // kul 256 par fair kram (tombstoneMakeRoom),
  // bheed asal pehchan nahi udayegi.
  tombstoneMakeRoom(bridgeTombstones, ip, 256, 4,
    (t) => [t.countedMsgs || 0,
      (t.lastMsgAt || 0) - (t.firstMsgAt || 0)]);
  bridgeTombstones.set(hash, {
    firstMsgAt: room.firstMsgAt,
    lastMsgAt: room.lastMsgAt,
    countedMsgs: room.countedMsgs || 0,
    lastCountedMsgAt: room.lastCountedMsgAt || 0,
    creatorIp: ip, ip, expiresAt,
  });
}
function bridgeEnforceCap() {
  if (bridgeBytes <= BRIDGE_MAX_BYTES) return;
  // §441/§442: kul seema par sabse purana bina
  // IP-jaanch udta tha, phir 8MB se zyada wale
  // IP ka — kai IP har ek 8MB ke neeche reh
  // kar bhi kul 64MB paar karke asal bina-padha
  // message uda sakte the. Ab kram har daur me:
  // (0) padha hua front message, (1) bina-padha
  // par bina-sthapit kamra, (2) bina-padha
  // sthapit kamra; daur ke andar sabse bada
  // IP-hissa pehle, phir sabse purana front.
  // Har daur me kamre ka ek hi message jata
  // hai, isliye chhota asal kamra bheed ke
  // saath ek-ek karke bhi nahi ghista — seema
  // aam taur par us tak pahunchne se pehle
  // puri ho jati hai. Kai IP asal jaisa hi
  // aakar/umar bana lein toh hissa-kram hi
  // bachta hai (svikaar kinara).
  while (bridgeBytes > BRIDGE_MAX_BYTES) {
    const now = Date.now();
    const byIp = new Map();
    for (const room of bridgeRooms.values()) {
      const ip = room.creatorIp || "?";
      byIp.set(ip, (byIp.get(ip) || 0) +
        (room.bytes || 0));
    }
    // §443: tier me bhi per-IP bandhi sthapit
    // pehchan — ek IP ke 256 sthapit kamre
    // asal bina-padha message nahi dabayenge.
    const establishedSet = bridgeEstablishedSet(now);
    const tier = (room) => {
      const m = room.msgs[0];
      if (m.seq <= (room.readUpTo[m.to] || 0)) return 0;
      return establishedSet.has(room) ? 2 : 1;
    };
    const cands = [...bridgeRooms.values()]
      .filter((room) => room.msgs.length > 0);
    if (!cands.length) break;
    cands.sort((a, b) =>
      tier(a) - tier(b) ||
      (byIp.get(b.creatorIp || "?") || 0) -
        (byIp.get(a.creatorIp || "?") || 0) ||
      a.msgs[0].storedAt - b.msgs[0].storedAt);
    let progressed = false;
    for (const room of cands) {
      if (bridgeBytes <= BRIDGE_MAX_BYTES) break;
      if (!room.msgs.length) continue;
      bridgeRemoveFront(room);
      progressed = true;
    }
    if (!progressed) break;
  }
}
function bridgeSweep() {
  const now = Date.now();
  const cutoff = now - BRIDGE_TTL_MS;
  for (const [h, room] of [...bridgeRooms]) {
    while (room.msgs.length &&
        room.msgs[0].storedAt < cutoff) {
      bridgeRemoveFront(room);
    }
    // Khaali kamra tabhi mitega jab seq/readUpTo ka
    // matlab khatam ho: kabhi message gaya hi nahi
    // (everMsg nahi, adhoori koshish) aur minute
    // bhar chhua nahi, ya TTL bhar chhua nahi.
    // §432: chalta send (inFlight) wala kamra
    // kabhi nahi mitega — warna body puri hone
    // par message orphan kamre me jaakar 200 ke
    // saath kho jata tha.
    if (room.msgs.length === 0 && !room.inFlight &&
        ((!room.everMsg &&
          now - room.lastTouch > 60_000) ||
         now - room.lastTouch > BRIDGE_TTL_MS)) {
      bridgeDeleteRoom(h, room);
    }
  }
  bridgeEnforceCap();
}
function bridgeRoomProtected(room, now) {
  // §432: body padha ja raha send wala kamra
  // evict nahi hoga (message orphan me kho
  // jata tha, jawab phir bhi 200 ok).
  if (room.inFlight) return true;
  // §425: khaali kamra (koi message nahi — nakli
  // token ya adhoori koshish) suraksha nahi payega,
  // warna nakli kamre asal ki jagah gherte hain.
  if (room.msgs.length === 0) return false;
  if (now - room.lastTouch < BRIDGE_RECENT_MS) {
    return true;
  }
  // Bina-padha message bacha ho toh bhi surakshit:
  // inbox se padha gaya seq readUpTo me rehta hai.
  return room.msgs.some((m) =>
    m.storedAt > now - BRIDGE_TTL_MS &&
    m.seq > (room.readUpTo[m.to] || 0));
}
// §436: bridge ka sthapit kamra (kabhi asal
// message gaya ho) bina chhue pehchano — rate
// jaanch me kul bucket se chhoot ke liye.
// §441: ek message bhejhte hi hamesha ki chhoot
// mil jati thi, aur inbox chhu-chhu kar kamra
// bina message ke bhi zinda rakha ja sakta tha.
// §443: sirf umar bhi kaafi nahi thi — ab
// coverage (4 gine message, 10-minute antar)
// + per creator-IP hadd bhi hai, aur 24 ghante
// se lambe sannate ke baad pehchan taaza shuru
// hoti hai (ek message se purani pehchan wapas
// nahi aati; inbox chhu kar kamra zinda rakhna
// bhi ab pehchan nahi bachata).
function bridgeRoomEstablished(req) {
  const m = /^Bearer\s+(.+)$/i.exec(
    req.headers.authorization || "");
  if (!m || m[1].trim().length < 32 ||
      m[1].trim().length > 256) return false;
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  const room = bridgeRooms.get(hash);
  if (room) {
    return bridgeRoomEstablishedCapped(room, Date.now());
  }
  // §443: evict hue sthapit kamre ka pehla send
  // kamra banne se pehle rate jaanch khata hai —
  // tombstone na dekha toh kul flood me woh
  // send 429 kha kar kamra kabhi wapas banta hi
  // nahi (poll §442 wala hi kinara). Tombstone
  // sirf chhoot pa chuke kamre ko milta hai aur
  // per-IP bandha hai, nayi kamzori nahi.
  const tomb = bridgeTombstones.get(hash);
  return !!(tomb && tomb.expiresAt > Date.now());
}
function bridgeRoom(req, create) {
  const m = /^Bearer\s+(.+)$/i.exec(
    req.headers.authorization || "");
  if (!m || m[1].trim().length < 32 ||
      m[1].trim().length > 256) {
    return { code: 401, error: "Chaabi gayab hai." };
  }
  const hash = crypto.createHash("sha256")
    .update(m[1].trim()).digest("hex");
  let room = bridgeRooms.get(hash);
  if (!room && create) {
    if (bridgeRooms.size >= BRIDGE_MAX_ROOMS) {
      // §472: bridge evict scan par koi budget
      // nahi tha — 256 kamre x 200 message ki
      // protected jaanch har nayi koshish par
      // do baar, flood event loop khaata tha.
      // Door wala hi niyam: 60 scan/minute kul;
      // tombstone wala (sthapit lauta) bahar.
      {
        const scanNow = Date.now();
        if (scanNow - bridgeEvictScanWindowAt >=
            60_000) {
          bridgeEvictScanWindowAt = scanNow;
          bridgeEvictScans = 0;
        }
        const tombScan = bridgeTombstones.get(hash);
        const tombLive = tombScan &&
          tombScan.expiresAt > scanNow;
        // §483: 60/min kul budget 2 IP ke flood
        // se bhar kar pehli-baar kamra band kar
        // deta tha; scan <=256 kamre, 600/min
        // bhi halka hai.
        if (!tombLive &&
            ++bridgeEvictScans > 600) {
          return { code: 429,
            error: "Bridge bhara hai, thodi der ruko." };
        }
      }
      // Sabse purana bina-suraksha kamra hatao.
      // Pehle sabse purana bina shart hat jata tha:
      // 256 nakli token asal kamra (bina-padhe
      // message samet) evict kar dete the. Ab
      // bina-padha message ya taazi harkat wala
      // kamra nahi hatega; sab surakshit hon toh
      // naya kamra mana hoga, asal nahi marega.
      const now = Date.now();
      let victim = null;
      for (const [h, r] of bridgeRooms) {
        if (bridgeRoomProtected(r, now)) continue;
        if (!victim || r.lastTouch < victim[1].lastTouch) {
          victim = [h, r];
        }
      }
      if (!victim) {
        // §426: sab surakshit hon toh bhi ek IP ke
        // seema-se-zyada surakshit kamro me sabse
        // purana evictable hai (taaza 8 bache rehte
        // hain — asal kamra taaza chhua hota hai).
        const byIp = new Map();
        for (const [h, r] of bridgeRooms) {
          // §443: chalta send (inFlight) wala kamra
          // is daur me bhi victim nahi banega —
          // pehle woh protected ginati me aakar
          // 8 ke paar wala sabse purana hone par
          // evict ho sakta tha, message orphan
          // kamre me 200 ke saath kho jata (§432
          // ka niyam yahi tootta tha). Ginati me
          // bhi nahi: woh asthayi hai, reader cap
          // use pehle se bandhta hai.
          if (r.inFlight) continue;
          if (!bridgeRoomProtected(r, now)) continue;
          const k = r.creatorIp || "?";
          if (!byIp.has(k)) byIp.set(k, []);
          byIp.get(k).push([h, r]);
        }
        for (const list of byIp.values()) {
          if (list.length <=
              BRIDGE_MAX_PROTECTED_PER_IP) continue;
          list.sort((a, b) =>
            b[1].lastTouch - a[1].lastTouch);
          for (const cand of
              list.slice(BRIDGE_MAX_PROTECTED_PER_IP)) {
            if (!victim ||
                cand[1].lastTouch <
                  victim[1].lastTouch) {
              victim = cand;
            }
          }
        }
      }
      if (!victim) {
        // §444: tombstone wala (sthapit, evict ho
        // kar lauta) asal bridge kamra bhi band
        // ho jata tha jab kai IP har ek 8 ke
        // neeche surakshit kamre bhar dein —
        // per-IP wala daur kisi ko chhuta hi nahi
        // tha. Aise me sabse purana bina-sthapit
        // surakshit kamra jayega (chalta send
        // kabhi nahi, §443); sthapit kamre aur
        // aam naye kamre ka bartav waisa hi.
        const tombIn = bridgeTombstones.get(hash);
        if (tombIn && tombIn.expiresAt > now) {
          const estSet = bridgeEstablishedSet(now);
          for (const [h, r] of bridgeRooms) {
            if (r.inFlight || estSet.has(r)) continue;
            if (!victim ||
                r.lastTouch < victim[1].lastTouch) {
              victim = [h, r];
            }
          }
        }
      }
      if (!victim) {
        // §484: sab surakshit hon toh pehli-baar
        // asal kamra anishchit kaal 429 khata tha
        // (32 IP x 8 kamre, ghante me ek chhoo).
        // Fair-share: bina-sthapit, saare message
        // padhe hue (bina-padha data kabhi nahi
        // udega), creator-IP ke >=4 kamre, 10min
        // se purana chhua — sabse purana jayega.
        const estSet2 = bridgeEstablishedSet(now);
        const perIpCount = new Map();
        for (const r of bridgeRooms.values()) {
          const k = r.creatorIp || "?";
          perIpCount.set(k,
            (perIpCount.get(k) || 0) + 1);
        }
        for (const [h, r] of bridgeRooms) {
          if (r.inFlight || estSet2.has(r)) continue;
          if (now - r.lastTouch < 600_000) continue;
          if ((perIpCount.get(r.creatorIp || "?") || 0) < 4) {
            continue;
          }
          // §486: itihaas wala kamra (2+ gine
          // message) fair-share se bache — CGNAT
          // ginati padosi ke kamro se >=4 ho jaye
          // toh asal pehli-baar kamra sabse purana
          // hone par victim ban jata tha.
          if ((r.countedMsgs || 0) >= 2) continue;
          const allRead = r.msgs.every((m) =>
            m.seq <= (r.readUpTo[m.to] || 0));
          if (!allRead) continue;
          // §486: victim kram sabse bada creator-IP
          // hissa pehle, phir sabse purana (baaki
          // eviction wala hi niyam).
          const share = perIpCount.get(
            r.creatorIp || "?") || 0;
          const vShare = victim
            ? (perIpCount.get(
                victim[1].creatorIp || "?") || 0)
            : -1;
          if (!victim || share > vShare ||
              (share === vShare &&
                r.lastTouch < victim[1].lastTouch)) {
            victim = [h, r];
          }
        }
      }
      if (!victim) {
        return { code: 429,
          error: "Bridge bhara hai, thodi der ruko." };
      }
      bridgeDeleteRoom(victim[0], victim[1]);
    }
    // §432: seq epoch se shuru — kamra evict/
    // recreate ho toh seq 1 se shuru hokar
    // client ke after_seq ke peeche ke naye
    // message hamesha chhup jate the.
    room = { msgs: [], byId: new Map(),
      seq: Date.now(), everMsg: false,
      firstMsgAt: 0, lastMsgAt: 0, inFlight: 0,
      countedMsgs: 0, lastCountedMsgAt: 0,
      lastTouch: Date.now(), bytes: 0,
      creatorIp: clientIp(req),
      readUpTo: { anti: 0, kiwi: 0 } };
    // §443: tombstone se sthapit pehchan wapas —
    // chaabi wala hi yeh kamra bana sakta hai,
    // pehchan usi ki hai. Tombstone ek baar
    // kharch hota hai; kamra phir mare toh
    // noteBridgeTombstone use phir likhega (umar
    // aakhri message se bandhi hai, chhune se
    // nahi badhegi). Creator-IP bhi wahi purana:
    // per-IP hadd/byte-hissa naye pate se ghuma
    // kar taaza nahi hoga.
    const tomb = bridgeTombstones.get(hash);
    if (tomb) {
      bridgeTombstones.delete(hash);
      if (tomb.expiresAt > Date.now()) {
        room.everMsg = true;
        room.firstMsgAt = tomb.firstMsgAt;
        room.lastMsgAt = tomb.lastMsgAt;
        room.countedMsgs = tomb.countedMsgs;
        room.lastCountedMsgAt = tomb.lastCountedMsgAt;
        room.creatorIp = tomb.creatorIp;
      }
    }
    bridgeRooms.set(hash, room);
  }
  if (room) {
    room.lastTouch = Date.now();
    const cutoff = Date.now() - BRIDGE_TTL_MS;
    while (room.msgs.length &&
        room.msgs[0].storedAt < cutoff) {
      bridgeRemoveFront(room);
    }
  }
  return { room: room || null };
}
async function handleBridgeSend(req, res) {
  // §425: rate jaanch kamra banne se PEHLE. Pehle
  // kamra pehle banta tha — ek IP 256 nakli token
  // se saare kamre bhar deta tha, 429 wale bhi
  // ban chuke hote the aur ghante bhar surakshit
  // rehte the; asal kamra band ho jata tha.
  const ip = clientIp(req);
  const bridgeEstablished =
    bridgeRoomEstablished(req);
  if (!rateAllow(bridgeSendTimes, ip, 60, 6000,
      bridgeEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  const found = bridgeRoom(req, true);
  if (!found.room) {
    return sendJson(res, found.code,
      { ok: false, error: found.error });
  }
  // §432: body padhne ke pure samay kamra
  // eviction/sweep se surakshit (inFlight).
  const sendRoom = found.room;
  sendRoom.inFlight = (sendRoom.inFlight || 0) + 1;
  try {
    return await handleBridgeSendInner(req, res, sendRoom, bridgeEstablished);
  } finally {
    sendRoom.inFlight--;
  }
}
async function handleBridgeSendInner(req, res, room, bridgeEstablished) {
  let data;
  try {
    // §451: token header me hai, kamra body se
    // pehle maloom hai — sthapit bridge kamra
    // reserved pool se padhega (reply wala
    // bartav), baaki aam pool + sub-cap.
    const rawBridge = await readBody(req, 32_768,
      bridgeEstablished, 10_000, "bridge",
      bridgeEstablished);
    if (jsonTooDeep(rawBridge, 64)) {
      throw new Error("bridge teh gehri");
    }
    data = JSON.parse(rawBridge);
  } catch (e) {
    if (isReaderCap(e)) {
      return sendJson(res, 429, { ok: false,
        error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 400,
      { ok: false, error: "Message samajh nahi aaya." });
  }
  if (!data || typeof data !== "object") {
    return sendJson(res, 400,
      { ok: false, error: "Message samajh nahi aaya." });
  }
  // String() zabardasti badlav band: object/array
  // wala to/from/text "[object Object]" ban kar
  // dedupe/route ghuma sakta tha. Asal client
  // flat string bhejta hai; galat aakar = 400.
  if ((data.to !== undefined &&
        typeof data.to !== "string") ||
      (data.from !== undefined &&
        typeof data.from !== "string") ||
      (data.text !== undefined &&
        typeof data.text !== "string") ||
      (data.topic !== undefined &&
        typeof data.topic !== "string") ||
      (!req.headers["x-idempotency-key"] &&
        data.msg_id !== undefined &&
        typeof data.msg_id !== "string")) {
    return sendJson(res, 400,
      { ok: false, error: "Message samajh nahi aaya." });
  }
  const to = data.to || "";
  const from = data.from || "unknown";
  const text = data.text || "";
  if ((to !== "anti" && to !== "kiwi") ||
      (from !== "anti" && from !== "kiwi" &&
       from !== "unknown") || !text.trim()) {
    return sendJson(res, 400,
      { ok: false, error: "Message samajh nahi aaya." });
  }
  // §433: lamba key kat kar do alag message ek
  // id par takra sakte the — kaato mat, mana karo.
  const rawKey =
    req.headers["x-idempotency-key"] || data.msg_id ||
    crypto.randomUUID();
  if (rawKey.length > 128) {
    return sendJson(res, 400,
      { ok: false, error: "msg_id bahut lamba hai." });
  }
  const key = rawKey;
  if (!/^[A-Za-z0-9._:-]+$/.test(key)) {
    return sendJson(res, 400,
      { ok: false, error: "Message samajh nahi aaya." });
  }
  // §433: text/topic chup-chaap kat jata tha aur
  // jawab ok aata tha — bhejne wale ko pata hi
  // nahi chalta tha aadha message gaya. Ab
  // truncated:true saaf batata hai; kaat
  // surrogate pair ke beech nahi padegi.
  const safeSlice = (s, n) => {
    if (s.length <= n) return s;
    const cut = s.charCodeAt(n - 1);
    const sliced = s.slice(0,
      cut >= 0xd800 && cut <= 0xdbff ? n - 1 : n);
    // §471: V8 sliced string poori asal string ko
    // pin karti hai — 30k topic ka 80-akshar tukda
    // ~30KB heap rokta tha par ginati sirf 80 ki,
    // byte cap kabhi nahi lagta aur relay OOM.
    // Buffer se asal copy banao, pin khatam.
    return Buffer.from(sliced, "utf8").toString("utf8");
  };
  const cutText = safeSlice(text, 8000);
  const cutTopic = safeSlice(
    data.topic || "general", 80);
  const truncated = cutText.length < text.length ||
    cutTopic.length <
      (data.topic || "general").length;
  // §453: dedupe compare kata text/topic par
  // tha — pehle 8000 akshar (ya topic ke 80)
  // ek jaise hon aur aage ka hissa alag ho toh
  // deduped ok mil jata tha, alag poonchh
  // chup-chaap kho jati thi. Poore text+topic
  // ka hash andar rakho (pub me nahi jata) aur
  // wahi compare karo; purane bina-hash message
  // par kata compare hi bachta hai.
  // §454: lambai-prefix — sirf "\0" jodne par
  // text/topic ke andar ka "\0" seema ghula
  // deta tha, alag message deduped kha jata tha.
  const topicRaw = data.topic || "general";
  const fullHash = crypto.createHash("sha256")
    .update(String(text.length)).update(":")
    .update(text)
    .update(String(topicRaw.length)).update(":")
    .update(topicRaw)
    .digest("hex");
  const existing = room.byId.get(key);
  if (existing) {
    // §445: topic bhi compare — pehle wahi
    // msg_id alag topic par deduped ok mil jata
    // tha, dusra message chup-chaap kho jata tha.
    if (existing.to !== to || existing.from !== from ||
        (existing.fullHash
          ? existing.fullHash !== fullHash
          : existing.text !== cutText ||
            existing.topic !== cutTopic)) {
      return sendJson(res, 409, { ok: false,
        error: "Yeh msg_id pehle se alag message par hai." });
    }
    // Deduped jawab me bhi truncated saaf: pehli
    // koshish ka jawab kata ho toh retry par hi
    // bhejne wale ko pata chalta hai aadha gaya.
    // existing.truncated asal (text ya topic kata
    // tha); is koshish ka truncated bhi jodo —
    // retry lamba ho aur kata hissa stored se
    // mil jaye toh bhi kata toh hai.
    return sendJson(res, 200,
      { ok: true, deduped: true, msg_id: key,
        truncated: !!(existing.truncated || truncated) });
  }
  const msg = {
    msg_id: key, from, to,
    topic: cutTopic,
    text: cutText,
    ts: Math.floor(Date.now() / 1000),
    seq: ++room.seq,
    storedAt: Date.now(),
    // Andar ka nishan (pub me nahi jata): deduped
    // retry par truncated batane ko.
    truncated,
    fullHash,
  };
  // §430: asal byte ginati — emoji/CJK text
  // .length se aadha gina jata tha, kul seema
  // dugni tak paar ho sakti thi.
  // §480: object/Map-entry/fullHash overhead bhi
  // ginati me — 51,200 chhote msg ~18MB heap bina-
  // gina stock bana lete the, byte cap trip hi
  // nahi hota tha.
  msg.bytes = Buffer.byteLength(msg.text) +
    Buffer.byteLength(msg.topic) +
    msg.msg_id.length + 320;
  room.msgs.push(msg);
  room.everMsg = true;
  // §443: 24 ghante se lamba sannata = pehchan
  // khatam. Pehle firstMsgAt hamesha rehta tha:
  // inbox chhu-chhu kar khaali kamra zinda rakho,
  // mahino baad ek message, aur sthapit chhoot
  // turant wapas. Ab ghadi/coverage taaza shuru.
  if (room.lastMsgAt &&
      msg.storedAt - room.lastMsgAt >= 86_400_000) {
    room.firstMsgAt = 0;
    room.countedMsgs = 0;
    room.lastCountedMsgAt = 0;
  }
  if (!room.firstMsgAt) room.firstMsgAt = msg.storedAt;
  // Coverage credit: 10 minute me ek gina
  // message. Deduped retry yahan aata hi nahi
  // (upar laut jata hai), isliye wahi message
  // ghuma kar credit nahi banta.
  if (!room.lastCountedMsgAt ||
      msg.storedAt - room.lastCountedMsgAt >= 600_000) {
    room.countedMsgs = (room.countedMsgs || 0) + 1;
    room.lastCountedMsgAt = msg.storedAt;
  }
  room.lastMsgAt = msg.storedAt;
  room.byId.set(key, msg);
  room.bytes = (room.bytes || 0) + msg.bytes;
  bridgeBytes += msg.bytes;
  while (room.msgs.length > BRIDGE_MAX_MSGS) {
    bridgeRemoveFront(room);
  }
  bridgeEnforceCap();
  // Kul seema wala eviction abhi bheja message hi
  // uda de toh ok:true jhooth hoga — message gaya
  // hi nahi. Dedupe nishan bhi saath gaya
  // (bridgeRemoveFront byId saaf karta hai),
  // isliye wahi msg_id se retry surakshit hai:
  // imaandar retryable 503 do.
  if (room.byId.get(key) !== msg) {
    return sendJson(res, 503, { ok: false,
      retryable: true, msg_id: key,
      error: "Bridge bhara hai, message rakha nahi gaya. Wahi msg_id se phir bhejo." });
  }
  const { storedAt, bytes, truncated: _trunc, fullHash: _fh, ...pub } = msg;
  return sendJson(res, 200,
    { ok: true, deduped: false, msg_id: key,
      truncated, message: pub });
}
function handleBridgeInbox(req, res, url) {
  const bridgeEstablished =
    bridgeRoomEstablished(req);
  // §454: kul egress bucket khaali ho toh mana
  // (sthapit kamra reserve tak).
  if (!bridgeEgressOk(req, bridgeEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // §440: byte karz ho toh bridge padhai mana —
  // pehle egress sirf charge hota tha, jaanch
  // kahin nahi: 120/min x ~400KB (escape-heavy
  // text par aur zyada) ek IP se bina seema.
  // §472: sthapit kamre ko per-IP reserve farsh.
  if (httpByteBucket(clientIp(req)).tokens <
      (bridgeEstablished ? -7_000_000 : 0)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // §430: inbox padhai par rate seema — pehle
  // chhoti GET har baar ~400KB JSON dobara bana
  // kar bhejti thi, bina kisi seema ke.
  if (!rateAllow(bridgeReadTimes, clientIp(req),
      120, 6000, bridgeEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  const found = bridgeRoom(req, false);
  if (found.code) {
    return sendJson(res, found.code,
      { ok: false, error: found.error });
  }
  const to = url.searchParams.get("to") || "";
  if (to !== "anti" && to !== "kiwi") {
    return sendJson(res, 400,
      { ok: false, error: "to anti ya kiwi hoga." });
  }
  const limit = Math.max(1, Math.min(50,
    Number(url.searchParams.get("limit")) || 10));
  const since = Math.max(0,
    Number(url.searchParams.get("since")) || 0);
  // §425: sabse purane pehle. Pehle slice(-limit)
  // naye 50 deta tha — 50 se zyada bina-padhe hon
  // toh purane kabhi milte hi nahi the, phir bhi
  // readUpTo unke paar chala jata tha (chup-chaap
  // kho jana). Page aage badhane ke liye after_seq
  // (aakhri mile message ka seq) — ts second me
  // hai, ek hi second ke message since se kat
  // jate the. since purane client ke liye waisa hi.
  const afterSeq = Math.max(0,
    Number(url.searchParams.get("after_seq")) || 0);
  const msgs = found.room
    ? found.room.msgs.filter(
        (m) => m.to === to && m.ts > since &&
          m.seq > afterSeq).slice(0, limit)
    : [];
  // §433: since-filter se chhoota unread message
  // readUpTo ke paar pad jata tha — eviction use
  // padha maan kar kho sakta tha. since wala
  // raasta readUpTo aage nahi badhayega.
  // §445: after_seq bhi waisa hi jaal tha —
  // readUpTo se aage ka after_seq bina-padhe
  // message skip karke nishan unke paar le jata
  // tha. Nishan tabhi badhe jab after_seq
  // nishan ke peeche/barabar ho (aam paging:
  // pehla page 0 se, agla pichhle top se).
  // §483: padha-nishan ka saboot client ka agla
  // after_seq (ya ack_seq) hai — jawab flush
  // hona (finish) sirf kernel/CF tak pahunchna
  // tha, client crash/disconnect par bhi
  // message padha gin kar eviction pehle use
  // uda sakta tha. Aakhri page agle poll tak
  // bina-padha rahega (surakshit taraf);
  // filtering readUpTo use hi nahi karti,
  // client ko koi farak nahi dikhega.
  if (found.room && since === 0) {
    const ackSeq = Math.max(0,
      Number(url.searchParams.get("ack_seq")) || 0);
    const proof = Math.max(afterSeq, ackSeq);
    if (proof > (found.room.readUpTo[to] || 0)) {
      found.room.readUpTo[to] =
        Math.min(proof, found.room.seq);
    }
  }
  sendJson(res, 200, { ok: true,
    messages: msgs.map(
      ({ storedAt, bytes, truncated, fullHash, ...m }) => m) });
  return;
}
function handleBridgeMessage(req, res, msgId) {
  const bridgeEstablished =
    bridgeRoomEstablished(req);
  // §454: kul egress jaanch inbox wala hi.
  if (!bridgeEgressOk(req, bridgeEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  // §440: byte karz jaanch inbox wala hi.
  // §472: sthapit reserve farsh inbox wala hi.
  if (httpByteBucket(clientIp(req)).tokens <
      (bridgeEstablished ? -7_000_000 : 0)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  if (!rateAllow(bridgeReadTimes, clientIp(req),
      120, 6000, bridgeEstablished)) {
    return sendJson(res, 429,
      { ok: false, error: "Thodi der ruko." });
  }
  const found = bridgeRoom(req, false);
  if (found.code) {
    return sendJson(res, found.code,
      { ok: false, error: found.error });
  }
  const msg = found.room && found.room.byId.get(msgId);
  if (!msg) {
    return sendJson(res, 404,
      { ok: false, error: "Message nahi mila." });
  }
  const { storedAt, bytes, truncated, fullHash: _fh2, ...pub } = msg;
  return sendJson(res, 200,
    { ok: true, state: "done", message: pub });
}

// §437: kharab percent-encoding par
// decodeURIComponent routing me hi phat kar 500
// deta tha, kisi rate jaanch se pehle.
function safeDecode(s) {
  try { return decodeURIComponent(s); }
  catch (e) { return null; }
}
const server = http.createServer(async (req, res) => {
  try {
    // §475: ek socket par maang ginati khud —
    // maxRequestsPerSocket test me asar nahi
    // dikha (60k pipelined maang sab jawab
    // gayi, backlog jaal bhi kernel buffer
    // bade hone se nahi laga). 1000 paar par
    // socket band; asal keep-alive client
    // (poll/door) khud reconnect kar lega.
    const sock = req.socket;
    preRequestSockets.delete(sock);
    sock._reqCount = (sock._reqCount || 0) + 1;
    if (sock._reqCount > 1000) {
      try { sock.destroy(); } catch (e) {}
      return;
    }
    // §478: khaali-stock ginati (upar) — maang
    // chalte samay socket busy hai, jawab khatam
    // par hi khaali ginega. Pipelined agli maang
    // pehle ghus jaye toh busy ginati use khaali
    // suchi me jaane hi nahi degi.
    idleHttpSockets.delete(sock);
    sock._busyReqs = (sock._busyReqs || 0) + 1;
    let busyDone = false;
    const busyRelease = () => {
      if (busyDone) return;
      busyDone = true;
      sock._busyReqs = Math.max(
        0, (sock._busyReqs || 1) - 1);
      if (sock._busyReqs === 0) {
        noteIdleHttpSocket(sock);
      }
    };
    res.once("finish", busyRelease);
    res.once("close", busyRelease);
    // §468: kharab URL parse par 500 milta tha,
    // woh bhi bina rate ginati ke — ajnabi
    // raaste wala hi bucket (misc) gin kar 400
    // do; seema paar ho toh 429. Pehchan abhi
    // jaanchi hi nahi, chhoot ka sawaal nahi.
    let url;
    try {
      url = new URL(req.url, "http://relay");
    } catch (e) {
      if (!rateAllow(miscTimes, clientIp(req),
          600, 60000)) {
        return sendJson(res, 429,
          { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
      }
      return sendJson(res, 400,
        { ok: false, error: "Pata samajh nahi aaya." });
    }
    // §437: healthz/status/ajnabi raaste bina rate
    // ke the — ek IP flood saare per-IP bucket
    // bypass karke CPU kha sakta tha. Seema asal
    // istemal (Render jaanch, status padhna) se
    // kahin upar hai.
    // §457: bucket alag-alag (upar wala note) —
    // healthz kul seema se bahar, sirf per-IP;
    // 404/status flood use 429 nahi de sakta.
    if (url.pathname === "/healthz") {
      if (!rateAllow(healthzTimes, clientIp(req),
          600, 60000, true)) {
        return sendJson(res, 429,
          { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
      }
    } else if (url.pathname === "/termux/status") {
      if (!rateAllow(statusTimes, clientIp(req),
          600, 60000)) {
        return sendJson(res, 429,
          { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
      }
    }
    if (url.pathname === "/healthz") {
      return sendJson(res, 200, { ok: true });
    }
    if (url.pathname === "/termux/status") {
      const auth = String(req.headers.authorization || "");
      const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
      if (token.length < 32 || token.length > 256) return sendJson(res, 401, { ok: false });
      // §377: status sirf padhta hai, kamra banata
      // nahi — nakli tokenon se kamre bhar kar asal
      // tunnel hamesha ke liye band nahi hoga.
      const room = termuxRoomPeek(token);
      return sendJson(res, 200, { ok: true,
        idle: room ? room.idle.length : 0,
        waiting: room ? room.waiting.length : 0 });
    }
    if (req.method === "POST" &&
        (url.pathname === "/pair/register" ||
         url.pathname === "/pair/cancel" ||
         url.pathname === "/pair/claim")) {
      // §489: browser me khuli koi site simple
      // POST se victim IP ka pair bucket jala
      // sakti thi (sahi code bhi 429). Asal
      // native client Origin bhejte hi nahi —
      // Origin aaye toh mana, bucket achhuta.
      if (req.headers.origin) {
        return sendJson(res, 403,
          { ok: false, error: "Mana hai." });
      }
      if (url.pathname === "/pair/register") {
        return await handlePairRegister(req, res);
      }
      if (url.pathname === "/pair/cancel") {
        return await handlePairCancel(req, res);
      }
      return await handlePairClaim(req, res);
    }
    if (req.method === "POST" && url.pathname === "/bridge/send") {
      return await handleBridgeSend(req, res);
    }
    if (req.method === "GET" && url.pathname === "/bridge/inbox") {
      return handleBridgeInbox(req, res, url);
    }
    if (req.method === "GET" &&
        url.pathname.startsWith("/bridge/messages/")) {
      const seg = safeDecode(
        url.pathname.slice("/bridge/messages/".length));
      if (seg === null) {
        // §469: kharab %-encoding 400 rate ginati
        // se bahar tha (§468 ka chhoota kinara).
        if (!rateAllow(miscTimes, clientIp(req),
            600, 60000)) {
          return sendJson(res, 429,
            { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
        }
        return sendJson(res, 400,
          { ok: false, error: "Pata samajh nahi aaya." });
      }
      return handleBridgeMessage(req, res, seg);
    }
    if (req.method === "POST" && url.pathname === "/door/poll") {
      return await handlePoll(req, res);
    }
    if (req.method === "POST" && url.pathname === "/door/ack") {
      return await handleAck(req, res);
    }
    if (req.method === "POST" && url.pathname === "/door/reply") {
      return await handleReply(req, res);
    }
    if (req.method === "GET" &&
        url.pathname.startsWith("/commands/")) {
      const seg = safeDecode(
        url.pathname.slice("/commands/".length));
      if (seg === null) {
        // §469: kharab %-encoding 400 rate ginati
        // se bahar tha (§468 ka chhoota kinara).
        if (!rateAllow(miscTimes, clientIp(req),
            600, 60000)) {
          return sendJson(res, 429,
            { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
        }
        return sendJson(res, 400,
          { ok: false, error: "Pata samajh nahi aaya." });
      }
      return handleCommandLookup(req, res, seg);
    }
    if (url.pathname.startsWith("/muse/") ||
        url.pathname === "/status" || url.pathname === "/") {
      return await handleDoor(req, res, url);
    }
    if (!rateAllow(miscTimes, clientIp(req),
        600, 60000)) {
      return sendJson(res, 429,
        { ok: false, error: "Bahut maang ek saath hain, thodi der ruko." });
    }
    return sendJson(res, 404, { ok: false, error: "Raasta nahi mila." });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: "Relay ke andar galti hui." });
  }
});

// --- Apna Termux tunnel (Pinggy jaisa, khud ka) ---
// Phone Termux bahar se WebSocket jud kar idle connection
// rakhta hai (/termux/connect), Muse /termux/ssh se aati
// hai, relay dono ke beech SSH bytes bhejta hai. Token ka
// sirf hash kamra chunta hai, token log nahi hota.
const termuxRooms = new Map();
// §441: Termux sthapit pehchan ka tombstone —
// phone ke saare idle socket katte hi kamra mit
// jata tha, firstSeen/everPaired ke saath 30-min
// pehchan bhi; lauta phone phir idle/paired
// reserve se bahar. Sirf pair-hua 30-min purana
// kamra tombstone payega, umar katne se 24
// ghante, kul 256 (sabse purana pehle mitega).
const termuxTombstones = new Map();
function noteTermuxTombstone(room) {
  const now = Date.now();
  if (!room.everPaired ||
      now - (room.firstSeen || 0) <= 1_800_000) {
    return;
  }
  // §442: yaha per-IP hadd hi nahi thi aur kul
  // cap par sabse purana udta tha — tombstone
  // bheed asal phone ki pehchan uda sakti thi.
  // Poll wala hi fair kram; asal phone ka ek
  // hi token hai, per-IP 4 kaafi margin hai.
  // §464: umar safai ke pal se nahi, aakhri
  // asal upasthiti (lastSeenAt: phone idle
  // judai/ping, pair) se bandhi hai — poll
  // (lastPollAt) / bridge (lastMsgAt) wala hi
  // niyam. Pehle expiresAt har note par
  // now+24h ho jata tha: khaali pada kamra
  // der se saaf ho toh mari pehchan phir
  // zinda, aur bina pair kiye roz ek pal
  // jud-kar katne se tombstone kabhi marta
  // hi nahi tha. Mari umar par note hi nahi.
  const expiresAt =
    (room.lastSeenAt || 0) + 86_400_000;
  if (expiresAt <= now) return;
  const ip = room.connectIp || room.creatorIp || "?";
  termuxTombstones.delete(room.hash);
  tombstoneMakeRoom(termuxTombstones, ip, 256, 4,
    (t) => [(t.lastSeenAt || 0) -
      (t.firstSeen || 0)]);
  termuxTombstones.set(room.hash, {
    firstSeen: room.firstSeen,
    lastSeenAt: room.lastSeenAt,
    expiresAt,
    ip,
  });
}
function termuxRoomPeek(token) {
  const h = crypto.createHash("sha256").update(token).digest("hex");
  return termuxRooms.get(h) || null;
}
function termuxRoom(token) {
  const h = crypto.createHash("sha256").update(token).digest("hex");
  let r = termuxRooms.get(h);
  if (!r) {
    // Khaali kamre pehle saaf — bhara hona asal
    // judai se ho, mari khaali entryon se nahi.
    for (const [k, v] of termuxRooms) {
      if (!v.idle.length && !v.waiting.length && !v.paired) {
        noteTermuxTombstone(v);
        termuxRooms.delete(k);
      }
    }
    if (termuxRooms.size >= 512) return null;
    r = { idle: [], waiting: [], paired: 0, hash: h,
      firstSeen: Date.now(), everPaired: false,
      lastSeenAt: Date.now(),
      connectIp: null, creatorIp: null };
    const tomb = termuxTombstones.get(h);
    if (tomb) {
      termuxTombstones.delete(h);
      if (tomb.expiresAt > Date.now()) {
        r.firstSeen = tomb.firstSeen;
        r.everPaired = true;
        // §464: upasthiti-ghadi tombstone wali
        // hi rahegi — kamra bante hi taaza
        // maan lene se khaali kamra phir poori
        // 24h pehchan ghuma deta tha.
        r.lastSeenAt = tomb.lastSeenAt ||
          tomb.expiresAt - 86_400_000;
      }
    }
    termuxRooms.set(h, r);
  }
  return r;
}
function termuxCleanup(room) {
  // Identity jaanch (§388): purane kamre ka stale
  // closure naye kamre ko (wahi hash) na mita de —
  // warna phone orphan idle baitha rehta tha aur
  // ssh ko "No Phone" milta tha. Paired socket wala
  // kamra bhi zinda hai, khaali nahi.
  if (!room.idle.length && !room.waiting.length &&
      !room.paired && termuxRooms.get(room.hash) === room) {
    noteTermuxTombstone(room);
    termuxRooms.delete(room.hash);
  }
}
// Paired socket ginati (§388): pair hote hi socket
// idle/waiting suchi se nikal jata tha, isliye per-IP
// cap pair loop se bypass ho jata tha — hazaaron
// latke pair FD khatam kar sakte the. Ab paired bhi
// gin-te hain: per-IP 8 socket, kul 128.
const termuxPaired = new Set();
function termuxPairedIpCount(ip) {
  let n = 0;
  for (const s of termuxPaired)
    if (s._termuxIp === ip) n++;
  return n;
}
// §460: kul writable budget — per-socket 1MB cap
// tha par koi global counter nahi; 128 paired
// socket kai-IP slow-reader farm se ~128MB tak
// buffer jama kar sakte the (Render free ~512MB,
// baaki kamre/bridge ke saath OOM kinara). Ab
// forward dabav par (dst 256KB paar) kul jod
// jaancha jata hai; 40MB paar ho toh woh pair
// band — asal SSH kuch hi pair, har ek 512KB
// pause-seema ke neeche rehta hai, use chhoota
// nahi. Har frame par 128 socket gin-na mehenga
// tha, isliye jaanch sirf dabav par; overshoot
// ek frame per socket se bandha hai.
const TERMUX_WRITABLE_BUDGET = 40 * 1024 * 1024;
function termuxWritableTotal() {
  let n = 0;
  for (const s of termuxPaired)
    n += s.writableLength || 0;
  return n;
}
// Per-IP seema (§384): upgrade par token ki asal
// jaanch nahi hoti (kamra hash se banta hai), isliye
// bina per-IP cap ek hamlaawar 64 nakli token se
// saare kamre bhar kar asal phone ka tunnel band
// kar sakta tha. Asal phone 4 idle rakhta hai;
// 8 idle + 8 waiting per IP kaafi margin hai.
function termuxIpCount(ip, kind) {
  let n = 0;
  for (const r of termuxRooms.values()) {
    if (kind === "idle") {
      for (const s of r.idle) if (s._termuxIp === ip) n++;
    } else {
      for (const w of r.waiting)
        if (w.socket._termuxIp === ip) n++;
    }
  }
  return n;
}
// §452: reserve-band per-IP sub-cap ke sahayak.
// Reserve sirf 8 socket ka hai aur per-IP cap bhi
// 8 — sthapit pehchan kama kar ek hi IP poora
// reserve le sakta tha (reader pool §451 wala hi
// jaal). Sub-cap sirf reserve-band me lagta hai:
// idle 4 (asal phone 4), waiting 2 (asal 1),
// paired 4 socket (asal jodi 1+1, NAT margin).
function termuxEstablished(room) {
  // §464: aakhri upasthiti 24 ghante ke andar
  // bhi — poll/bridge sthapit jaanch wala hi
  // bandh. Pehle khaali pada zinda kamra
  // (judai nakam, safai baaki) mahino baad
  // bhi sthapit mana jata tha, pehchan kabhi
  // marti hi nahi thi. Juda phone ping se
  // lastSeenAt taaza rakhta hai (neeche).
  const now = Date.now();
  return !!(room.everPaired &&
    now - (room.firstSeen || 0) > 1_800_000 &&
    room.lastSeenAt &&
    now - room.lastSeenAt < 86_400_000);
}
function termuxTotalCount(kind) {
  let n = 0;
  for (const r of termuxRooms.values())
    n += kind === "idle" ? r.idle.length
      : r.waiting.length;
  return n;
}
// WebSocket frame padho -> saaf bytes; bytes -> frame.
// Chunks ki suchi rakho (§384): har data event par
// poora buffer concat karne se chhote tukdo me aaya
// bada adhoora frame quadratic CPU khata tha —
// bina chaabi wala bhi. Frame pura hone par hi ek
// baar concat. Asal SSH frame 64KB tak ke hain;
// seema 256KB.
let globalByteTokens = 48_000_000;
let globalByteAt = Date.now();
// §430: per-IP byte bucket (6MB/s, burst 12MB).
// Pehle ek IP ke 8 socket 32MB/s tak kha kar kul
// 24MB/s bucket khaali kar dete the, phir asal
// phone/SSH ka chhota chunk bhi kul ginati
// negative karke begunah socket band kar deta
// tha. Ab IP apni seema par rukega, aur kul
// seema paar hone par socket band nahi hoga —
// thodi der pause hoga (chunk phir bhi chalega,
// per-socket seema use bandhe hue hai).
const ipByteBuckets = new Map(); // ip -> {tokens, at}
// §469: per-IP frame bucket (burst 8000, bharav
// 4000/s). Per-socket cap 2000/s tha par kul/
// per-IP nahi — 118 chhote-frame socket byte
// seema ke andar reh kar ~236k frame/s decode
// CPU kha sakte the.
const ipFrameBuckets = new Map();
// §475: kul frame bucket (burst 40000, bharav
// 20000/s). Per-socket 2000/s + per-IP 4000/s
// the par kul nahi — 30 IP self-pair karke
// ~120k chhote frame/s ek event loop par
// decode+mask+forward chala sakte the, byte
// bucket chhote frame par trip hi nahi hota.
// Bina-sthapit aakhri 8000 token chhoo nahi
// payega, sthapit -20000 karz farsh tak —
// byte plane (§466) wala hi aakar. Asal SSH
// kul milakar isse kahin kam hai.
let globalFrameTokens = 40_000;
let globalFrameAt = Date.now();
function chargeGlobalFrame(established) {
  const now = Date.now();
  globalFrameTokens = Math.min(40_000,
    globalFrameTokens + (now - globalFrameAt) * 20);
  globalFrameAt = now;
  globalFrameTokens =
    Math.max(-20_000, globalFrameTokens - 1);
  return globalFrameTokens >=
    (established ? -20_000 : 8_000);
}
// §432: Map bhara ho toh naye IP ko sajha bucket
// (Map bina seema badhta tha, har naya IP poora
// scan bhi karta tha). Safai scan 5s me ek baar.
let ipBucketSweepAt = 0;
// §456: pause ke do malik hain — kul byte bucket
// (timer, §457) aur forward backpressure (drain).
// Pehle dono seedha pause/resume karte the: timer
// drain wali pause ko khol deta tha, data dst ke
// peeche jama hokar 1MB par pair kat jata tha —
// asthayi stall SSH-kat ban jata tha. Ulta drain
// wala resume kul-throttle ko pehle khol deta tha,
// aur har negative chunk ek timer jodta tha.
// Ab wajah-set: resume sirf jab koi wajah na bache.
function acquirePause(sock, why) {
  try {
    if (!sock._pauseWhy) sock._pauseWhy = new Set();
    sock._pauseWhy.add(why);
    sock.pause();
  } catch (e) { /* pause na ho toh bhi chale */ }
}
function releasePause(sock, why) {
  try {
    if (sock._pauseWhy) {
      sock._pauseWhy.delete(why);
      if (sock._pauseWhy.size > 0) return;
    }
    sock.resume();
  } catch (e) {}
}
// §457: kul byte karz mita diya jata tha
// (tokens = 0) aur pause hamesha 200ms ki thi —
// karz bhoolne se asal dar bharav (24MB/s) se
// kahin upar nikal jati thi. Ab karz rehta hai
// (farsh -48MB, HTTP bucket wala hi hisaab:
// adhiktam ~2s ka karz), pause karz/bharav ke
// hisaab se, aur timer par dobara jaanch —
// dusre socket bharav kha gaye hon toh pause
// aage badhegi, tokens >= 0 par hi chhootegi.
// Chhoot sirf "global" wajah ki hai (§456):
// drain wali pause bachi rehti hai.
function pauseForGlobalBytes(sock, releaseAt) {
  if (sock._pauseWhy &&
      sock._pauseWhy.has("global")) return;
  acquirePause(sock, "global");
  // §466: chhoot seema sthapit ke hisaab se —
  // bina-sthapit +8MB par chhootta hai,
  // sthapit -8MB karz tak (neeche wsDecode).
  const floor = releaseAt || 0;
  const recheck = () => {
    if (sock.destroyed) {
      releasePause(sock, "global");
      return;
    }
    const now = Date.now();
    globalByteTokens = Math.min(48_000_000,
      globalByteTokens +
        (now - globalByteAt) * 24_000);
    globalByteAt = now;
    if (globalByteTokens < floor) {
      const t = setTimeout(recheck,
        Math.ceil((floor - globalByteTokens) /
          24_000));
      if (t.unref) t.unref();
      return;
    }
    releasePause(sock, "global");
  };
  const t = setTimeout(recheck,
    Math.max(1, Math.ceil(
      (floor - globalByteTokens) / 24_000)));
  if (t.unref) t.unref();
}
function wsDecode(socket, onData, onClose, room) {
  // Offset wala khapat (§388): pehle har frame ke
  // baad bacha hissa copy hota tha — ek chunk me
  // 32768 khaali frame quadratic CPU khate the.
  // Ab sirf frame ke byte niklalte hain, bacha
  // hissa jagah par rehta hai.
  // Head-index (§392): consume par chunks.shift()
  // har baar poori suchi sarka deta tha — hazaaron
  // chhote tukde quadratic CPU kha kar event loop
  // rok dete the (nakli paired token se bhi
  // pahunchne layak). Ab sirf head aage badhta
  // hai; suchi badi ho jaye toh ek baar slice
  // karke chhoti kar lete hain.
  let chunks = [], total = 0, firstOff = 0, headIdx = 0;
  const peek = (n) => {
    const head = Buffer.alloc(Math.min(total, n));
    let filled = 0, skip = firstOff;
    for (let i = headIdx; i < chunks.length; i++) {
      const c = chunks[i];
      const take = Math.min(c.length - skip,
        head.length - filled);
      c.copy(head, filled, skip, skip + take);
      filled += take; skip = 0;
      if (filled >= head.length) break;
    }
    return head;
  };
  const takeBytes = (start, len) => {
    // start = unconsumed stream me jagah.
    let pos = firstOff + start, left = len, idx = headIdx;
    while (idx < chunks.length &&
           pos >= chunks[idx].length) {
      pos -= chunks[idx].length; idx++;
    }
    if (idx < chunks.length &&
        pos + len <= chunks[idx].length)
      return chunks[idx].subarray(pos, pos + len);
    const out = Buffer.alloc(len);
    let filled = 0;
    while (left > 0 && idx < chunks.length) {
      const take = Math.min(left,
        chunks[idx].length - pos);
      chunks[idx].copy(out, filled, pos, pos + take);
      filled += take; left -= take; pos = 0; idx++;
    }
    return out;
  };
  const consume = (n) => {
    total -= n; firstOff += n;
    while (headIdx < chunks.length &&
           firstOff >= chunks[headIdx].length) {
      firstOff -= chunks[headIdx].length;
      chunks[headIdx++] = null;
    }
    if (headIdx >= chunks.length) {
      chunks = []; headIdx = 0; total = 0; firstOff = 0;
    } else if (headIdx >= 1024 &&
               headIdx * 2 >= chunks.length) {
      // Khaye hue tukde ek saath hata do taaki
      // suchi bina seema na badhe.
      chunks = chunks.slice(headIdx); headIdx = 0;
    }
  };
  // §399: frame-rate budget — khaali ping frame ki
  // baadh event-loop ko CPU me atka deti thi (300k
  // frame par healthz 0.39s, test me). Asal SSH
  // 2000 frame/s se kahin kam hai; paar = socket band.
  let frameWindowStart = Date.now();
  let frameCount = 0;
  // §426: pong budget (token bucket): burst
  // 2000 (§475: pehle 10000 tha — har naya
  // paired socket 10000 pong ka burst le aata
  // tha aur pong kul/per-IP ginati se bahar
  // tha; 8 ghante idle backlog ~1920 ab bhi
  // aaram se), phir 100/s bharav — lambi
  // sehatmand judai kabhi nahi marti, par
  // 2-byte pong ki baadh decode loop ko CPU
  // me nahi atka sakti.
  let pongTokens = 2_000;
  let pongAt = Date.now();
  // §453: paired ping par koi budget nahi tha
  // (idle ping ko §452 me mila, pong ko §426
  // me) — nakli token se self-pair karke ek IP
  // ke 8 socket 2000 ping/s each = 16000 pong
  // write/s, byte bucket chhote frame par trip
  // hi nahi hota tha. Asal phone ping 25s me
  // ek hai; burst 100, bharav 10/s kahin upar.
  let pingTokens = 100;
  let pingAt = Date.now();
  // §475: per-IP + kul frame ginati ek jagah —
  // pong bhi isi se guzrega (pehle dono ginati
  // se bahar tha). Sthapit ko per-IP par gehra
  // karz farsh (§472), kul par reserve band.
  const chargeFrame = (nowMs) => {
    const ipF = socket._termuxIp || "?";
    let fb = ipFrameBuckets.get(ipF);
    if (!fb) {
      if (ipFrameBuckets.size >= 4096) {
        ipFrameBuckets.delete(
          ipFrameBuckets.keys().next().value);
      }
      fb = { tokens: 8_000, at: nowMs };
      ipFrameBuckets.set(ipF, fb);
    }
    fb.tokens = Math.min(8_000,
      fb.tokens + (nowMs - fb.at) * 4);
    fb.at = nowMs;
    const established =
      !!(room && termuxEstablished(room));
    if (--fb.tokens <
        (established ? -8_000 : 0)) return false;
    return chargeGlobalFrame(established);
  };
  // §409: byte-rate seema — frame-rate cap ke
  // baavjud max-size frame pump karke ek socket
  // ~512MB/s tak relay CPU/egress kha sakta tha
  // (nakli token se self-pair bhi mumkin hai).
  // Token bucket: socket 4MB/s (burst 12MB),
  // kul relay 24MB/s (burst 48MB) — asal SSH
  // isse kahin kam hai. Paar = socket band.
  let byteTokens = 12_000_000;
  let byteAt = Date.now();
  socket.on("data", (chunk) => {
    const nowB = Date.now();
    byteTokens = Math.min(12_000_000,
      byteTokens + (nowB - byteAt) * 4_000);
    byteAt = nowB;
    byteTokens -= chunk.length;
    const ipB = socket._termuxIp || "?";
    let ipBucket = ipByteBuckets.get(ipB);
    if (!ipBucket) {
      if (ipByteBuckets.size >= 4096 &&
          nowB - ipBucketSweepAt > 5_000) {
        ipBucketSweepAt = nowB;
        for (const [k, v] of ipByteBuckets) {
          if (nowB - v.at > 60_000) {
            ipByteBuckets.delete(k);
          }
        }
      }
      // §442: HTTP wala hi sajha-bucket jaal —
      // sustained karz asal SSH socket ko pehle
      // chunk par kaat sakta tha. Sabse purani
      // entry hata kar naye IP ko apna bucket.
      if (ipByteBuckets.size >= 4096) {
        ipByteBuckets.delete(
          ipByteBuckets.keys().next().value);
      }
      ipBucket = { tokens: 12_000_000, at: nowB };
      ipByteBuckets.set(ipB, ipBucket);
    }
    ipBucket.tokens = Math.min(12_000_000,
      ipBucket.tokens + (nowB - ipBucket.at) * 6_000);
    ipBucket.at = nowB;
    ipBucket.tokens -= chunk.length;
    globalByteTokens = Math.min(48_000_000,
      globalByteTokens +
        (nowB - globalByteAt) * 24_000);
    globalByteAt = nowB;
    globalByteTokens -= chunk.length;
    // §472: per-IP bucket sajha IP farm se negative
    // ho toh sthapit SSH pair seedha mar jata tha.
    // Apna socket bucket (byteTokens) waisa hi
    // sakht; per-IP par sthapit ko karz farsh.
    if (byteTokens < 0 ||
        ipBucket.tokens <
          (room && termuxEstablished(room)
            ? -7_000_000 : 0)) {
      socket.destroy();
      return onClose && onClose();
    }
    // §457: karz farsh tak rakho, mitao mat —
    // pause karz ke hisaab se (pauseForGlobalBytes,
    // §456 wajah-set waisa hi).
    // §466: byte plane par sthapit reserve nahi
    // tha — nakli self-pair farm (4+ IP, per-IP
    // 6MB/s) 24MB/s bharav kha kar bucket
    // -48MB farsh par bandh deta tha, sthapit
    // SSH ka chhota chunk bhi pause khata tha.
    // HTTP reserve (§454/§465) wala hi aakar:
    // bina-sthapit aakhri +8MB chhoo nahi
    // payega, sthapit -8MB karz tak chalega,
    // farsh bhi -8MB. Charge-then-pause hai,
    // isliye seema paar wala chunk aage badhta
    // hai — 118 socket ek saath reserve me
    // ~7.5MB tak ghus sakte hain, reserve
    // isiliye 8MB rakha hai (svikaar kinara).
    globalByteTokens =
      Math.max(-7_000_000, globalByteTokens);
    // §467: HTTP wala hi jaal — farsh -8MB,
    // gate -8MB kabhi trip hi nahi hota tha.
    // §478: HTTP wala hi farsh-pin yaha bhi tha
    // (farsh -8MB, sthapit pause-gate -7MB) —
    // farsh gate par, warna pin par asal SSH
    // pause me atka rehta tha. Bina-sthapit
    // +8MB par pehle rukega waisa hi; farm
    // per-socket/per-IP bucket se bandha hai.
    const byteFloor = room &&
        termuxEstablished(room)
      ? -7_000_000 : 8_000_000;
    if (globalByteTokens < byteFloor) {
      pauseForGlobalBytes(socket, byteFloor);
    }
    chunks.push(chunk); total += chunk.length;
    // Chhote tukdo ki lambi suchi bhi yaad/CPU khaati
    // hai — 4096 tukde par bacha hissa ek kar do.
    if (chunks.length - headIdx > 4096) {
      const rest = Buffer.concat(
        chunks.slice(headIdx).map((c, i) =>
          i === 0 ? c.subarray(firstOff) : c));
      chunks = [rest]; headIdx = 0; firstOff = 0;
      total = rest.length;
    }
    while (total >= 2) {
      const head = peek(10);
      const op = head[0] & 0x0f;
      const masked = (head[1] & 0x80) !== 0;
      let len = head[1] & 0x7f, off = 2;
      if (len === 126) {
        if (total < 4) return;
        len = head.readUInt16BE(2); off = 4;
      } else if (len === 127) {
        if (total < 10) return;
        len = Number(head.readBigUInt64BE(2)); off = 10;
      }
      if (len > 262_144) return socket.destroy();
      // §454: control frame (ping/pong) 125 byte
      // se bada nahi hota (RFC6455). Pehle 256KB
      // ping ka poora payload pong me wapas jata
      // tha — ginati-bucket trip hi nahi hota
      // tha, ~2.6MB/s pong egress per socket.
      if ((op === 9 || op === 10) && len > 125) {
        socket.destroy();
        return onClose && onClose();
      }
      const maskOff = off; if (masked) off += 4;
      if (total < off + len) return;
      // §425/§426: frame ginati poora frame milne
      // par. Pong (op 10) frame cap se bahar hai —
      // idle socket ke jama pong pair hote hi ek
      // saath aate hain (8 ghante = 2000+) aur cap
      // sehatmand SSH socket band kar deta tha — par
      // ab uska apna budget hai (upar), warna 2-byte
      // pong ~20 lakh/s decode loop chala sakte the.
      // Pong ka payload padhna hi nahi hai.
      if (op === 10) {
        const nowP = Date.now();
        pongTokens = Math.min(2_000,
          pongTokens + (nowP - pongAt) * 0.1);
        pongAt = nowP;
        if (--pongTokens < 0) {
          socket.destroy();
          return onClose && onClose();
        }
        // §475: pong per-IP + kul frame ginati me.
        if (!chargeFrame(nowP)) {
          socket.destroy();
          return onClose && onClose();
        }
        // §469: paired zombie jaanch ke liye pong
        // ghadi (idle wala hi field).
        socket._pongAt = nowP;
        consume(off + len);
        continue;
      }
      {
        const nowMs = Date.now();
        if (nowMs - frameWindowStart >= 1000) {
          frameWindowStart = nowMs; frameCount = 0;
        }
        if (++frameCount > 2000) {
          socket.destroy();
          return onClose && onClose();
        }
        // §472/§475: per-IP + kul frame ginati
        // chargeFrame me (pong bhi wahi se).
        if (!chargeFrame(nowMs)) {
          socket.destroy();
          return onClose && onClose();
        }
      }
      let payload = takeBytes(off, len);
      if (masked) {
        const m = takeBytes(maskOff, 4);
        payload = Buffer.from(payload);
        // §471: byte-byte XOR ~31MB/s par ek core
        // kha jata tha (24MB/s bucket ke paas).
        // 32-bit shabd XOR tez hai; bacha hua
        // hissa byte se.
        const mask32 = m.readUInt32LE(0);
        const words = Math.floor(payload.length / 4);
        for (let i = 0; i < words; i++) {
          payload.writeUInt32LE(
            (payload.readUInt32LE(i * 4) ^ mask32) >>> 0,
            i * 4);
        }
        for (let i = words * 4; i < payload.length; i++)
          payload[i] ^= m[i % 4];
      }
      consume(off + len);
      if (op === 8) {
        socket.destroy(); return onClose && onClose();
      }
      if (op === 9) {
        const nowPing = Date.now();
        pingTokens = Math.min(100,
          pingTokens + (nowPing - pingAt) * 0.01);
        pingAt = nowPing;
        if (--pingTokens < 0) {
          socket.destroy();
          return onClose && onClose();
        }
        // Pong par bhi wahi backpressure jaal jo
        // forward par hai: na-padhne wala ping
        // bhejta rahe toh pong bina seema buffer
        // hokar OOM kar deta tha. 1MB se zyada
        // latka ho toh socket band (§432: kul
        // cap nahi tha, 128 socket x 4MB).
        // §473: pong kul 40MB writable budget ke
        // bahar tha — 118 paired + 64 idle socket
        // har ek 1MB tak pong stock jama kar sakte
        // the (~180MB, forward budget ke upar).
        // 64KB se zyada latka ho toh pong chhod do
        // (socket band nahi — data backlog wala
        // sehatmand pair na mare; backlog ghate
        // hi agla pong jayega).
        // §478: woh chhodna hi jaal tha — data
        // kataar 64KB paar latki rahe (slow reader,
        // trickle drain) toh har ping ka pong
        // phenka jata tha aur dusri taraf zinda-
        // jaanch timeout par sehatmand pair kat
        // jata tha, jabki pong adhiktam 127 byte
        // hai aur ping budget (burst 100, bharav
        // 10/s) use bandhe hue hai — stock me
        // uska hissa na ke barabar hai, asal stock
        // data ka hai jo forward cap bandhta hai.
        // Pong kataar me lagega, backlog ghate hi
        // jayega; 1MB cap waisa hi sakht hai.
        if (socket.writableLength > 1_048_576) {
          socket.destroy();
          return onClose && onClose();
        }
        socket.write(wsFrame(payload, 10)); continue;
      }
      if (op === 1 || op === 2 || op === 0) onData(payload);
    }
  });
}
function wsFrame(payload, op) {
  if (!Buffer.isBuffer(payload)) payload = Buffer.from(payload);
  const len = payload.length;
  let head;
  if (len < 126) { head = Buffer.alloc(2); head[1] = len; }
  else if (len < 65536) { head = Buffer.alloc(4); head[1] = 126; head.writeUInt16BE(len, 2); }
  else { head = Buffer.alloc(10); head[1] = 127; head.writeBigUInt64BE(BigInt(len), 2); }
  head[0] = 0x80 | (op === undefined ? 2 : op);
  return Buffer.concat([head, payload]);
}
server.on("upgrade", (req, socket, head) => {
  try {
    // §478: upgrade socket termux cap me ginega,
    // khaali keep-alive stock me nahi.
    idleHttpSockets.delete(socket);
    preRequestSockets.delete(socket);
    const ip = clientIp(req);
    // §468: kharab URL / galat token-key-raasta
    // rate ginati se pehle hi kat jata tha —
    // aisi koshish upgrade bucket me gino,
    // warna bina-seema churn khula tha. Galat
    // pehchan sthapit ho hi nahi sakti, isliye
    // chhoot nahi; sahi raasta neeche ek hi
    // baar ginta hai, dohra nahi.
    let url;
    try {
      url = new URL(req.url, "http://relay");
    } catch (e) {
      socket.write(rateAllow(upgradeTimes, ip,
        120, 6000)
        ? "HTTP/1.1 400 Bad Request\r\n\r\n"
        : "HTTP/1.1 429 Too Many\r\n\r\n");
      return socket.destroy();
    }
    const auth = String(req.headers.authorization || "");
    const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
    const key = req.headers["sec-websocket-key"];
    if (token.length < 32 || token.length > 256 || !key ||
        (url.pathname !== "/termux/connect" &&
         url.pathname !== "/termux/ssh")) {
      socket.write(rateAllow(upgradeTimes, ip,
        120, 6000)
        ? "HTTP/1.1 401 Unauthorized\r\n\r\n"
        : "HTTP/1.1 429 Too Many\r\n\r\n");
      return socket.destroy();
    }
    // §437: upgrade churn bina rate ke tha — har
    // koshish kamra-scan khaati thi. Asal phone/
    // Muse minute me kuch hi baar judte hain.
    // §442: tombstone wala (sthapit, kata hua)
    // phone kul bucket se bahar — nakli upgrade
    // flood kul 6000 bhar kar asal reconnect
    // band kar sakta tha. Per-IP seema waisi hi.
    const tombHash = crypto.createHash("sha256")
      .update(token).digest("hex");
    const tombT = termuxTombstones.get(tombHash);
    // §461: kamra zinda ho (phone idle juda) toh
    // tombstone hota hi nahi — sthapit kamre ko
    // bhi kul bucket se chhoot, warna kai-IP
    // upgrade churn asal SSH upgrade ko 429
    // deta tha. Per-IP seema waisi hi.
    const liveRoom = termuxRooms.get(tombHash);
    const termuxKnown =
      !!((tombT && tombT.expiresAt > Date.now()) ||
        (liveRoom && termuxEstablished(liveRoom)));
    if (!rateAllow(upgradeTimes, ip, 120, 6000,
        termuxKnown)) {
      socket.write("HTTP/1.1 429 Too Many\r\n\r\n");
      return socket.destroy();
    }
    socket._termuxIp = ip;
    // Per-IP cap kamra banne se pehle (§384) — warna
    // nakli token ke khaali kamre bhi jagah gherte.
    // Pair hone wala socket idle/waiting me nahi
    // rukta, isliye cap sirf latke socket gin-ta hai.
    const kind = url.pathname === "/termux/connect"
      ? "idle" : "waiting";
    // §476: per-IP socket cap par sthapit/
    // tombstone headroom (+4) — sajha CGNAT
    // IP par dusra 8 nakli idle socket latka
    // de toh asal phone ka reconnect upgrade
    // par hi 429 khata tha, tunnel band.
    const termuxIpCap = termuxKnown ? 12 : 8;
    if (termuxIpCount(ip, kind) >= termuxIpCap ||
        termuxPairedIpCount(ip) >= termuxIpCap ||
        termuxPaired.size >= 128) {
      socket.write("HTTP/1.1 429 Too Many\r\n\r\n");
      return socket.destroy();
    }
    const room = termuxRoom(token);
    if (!room) return socket.destroy();
    if (!room.creatorIp) room.creatorIp = ip;
    if (kind === "idle") room.connectIp = ip;
    socket.setKeepAlive(true, 30000);
    socket.setNoDelay(true);
    const accept = crypto.createHash("sha1")
      .update(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
      .digest("base64");
    // Upgrade ke saath pipeline hua pehla frame
    // head me aata hai — phenkne se woh byte kho
    // jate the, ab socket me wapas (§397).
    if (head && head.length) socket.unshift(head);
    const send101 = () => socket.write(
      "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
      "Sec-WebSocket-Accept: " + accept + "\r\n\r\n");
    // Phone socket ko idle pool me rakho (ping/pong
    // jaanch + drop safai). Pair-seema par ruka phone
    // bhi yahi se pool me wapas jata hai.
    const armIdle = (sock) => {
      room.idle.push(sock);
      sock._pongAt = Date.now();
      const onPong = (chunk) => {
        // §464: juda phone zinda hai — pehchan-
        // ghadi taaza (termuxEstablished).
        room.lastSeenAt = Date.now();
        // Koi bhi data = zinda. Idle haalat me aaya
        // asal data phenka nahi jayega: pair hote
        // hi wsDecode ko wapas milega (§397).
        // §452: parts-list parser (wsDecode §384
        // wala) — pehle har tukde par poora aadha
        // frame concat hota tha: bada len ghoshit
        // karke 1-byte tukde bhejne se ek socket
        // ~2.1GB memcpy khata tha (quadratic).
        // Ab copy sirf poore frame ki. Pong (§445)
        // aur ping yahi nipat-te hain: phone client
        // har 25s ping bhejta hai — pehle woh jama
        // hokar ~75 ghante me sehatmand socket
        // marta tha, aur pair par jama ping
        // wsDecode ke frame cap se SSH band karta
        // tha. Ab ping ka pong jawab, frame phenko;
        // close (op 8) par socket band.
        // Rate budget bhi (pehle bina rate tha):
        // pong/ping token bucket burst 100, bharav
        // 10/s (sehatmand 15s/25s me ek); baaki
        // frame 2000/s window (wsDecode wala).
        sock._pongAt = Date.now();
        sock._idleChunks = sock._idleChunks || [];
        sock._idleParts = sock._idleParts || [];
        sock._idlePartsLen = sock._idlePartsLen || 0;
        // Seema waisi hi 65536: rakha data +
        // aadha frame + naya tukda.
        if ((sock._idleBytes || 0) +
            sock._idlePartsLen + chunk.length >
            65536) {
          sock.destroy(); return;
        }
        sock._idleParts.push(chunk);
        sock._idlePartsLen += chunk.length;
        // Chhote tukdo ki suchi bandho: 1024 par
        // ek kar do (kul <=64KB, copy seema-band).
        if (sock._idleParts.length >= 1024) {
          sock._idleParts = [
            Buffer.concat(sock._idleParts)];
        }
        const peekIdle = (n) => {
          const head = Buffer.alloc(
            Math.min(sock._idlePartsLen, n));
          let filled = 0;
          for (const c of sock._idleParts) {
            const take = Math.min(c.length,
              head.length - filled);
            c.copy(head, filled, 0, take);
            filled += take;
            if (filled >= head.length) break;
          }
          return head;
        };
        const takeIdle = (n) => {
          const out = [];
          let left = n;
          while (left > 0) {
            const c = sock._idleParts[0];
            if (c.length <= left) {
              out.push(c); left -= c.length;
              sock._idleParts.shift();
            } else {
              out.push(c.subarray(0, left));
              sock._idleParts[0] =
                c.subarray(left);
              left = 0;
            }
          }
          sock._idlePartsLen -= n;
          return out.length === 1 ? out[0]
            : Buffer.concat(out);
        };
        for (;;) {
          if (sock._idlePartsLen < 2) break;
          const buf = peekIdle(14);
          const op = buf[0] & 0x0f;
          const masked = (buf[1] & 0x80) !== 0;
          let len = buf[1] & 0x7f, off = 2;
          if (len === 126) {
            if (sock._idlePartsLen < 4) break;
            len = buf.readUInt16BE(2); off = 4;
          } else if (len === 127) {
            if (sock._idlePartsLen < 10) break;
            len = Number(buf.readBigUInt64BE(2));
            off = 10;
          }
          // Ghoshit len seema se bada = turant
          // band, socket latka nahi rahega.
          if (len > 65536) {
            sock.destroy(); return;
          }
          // §455: control frame (close/ping/pong)
          // 125 se bada = band (paired raaste par
          // §454 me laga, idle parser chhoot gaya
          // tha) — 65.5KB ping ka utna hi bada
          // pong wapas jata tha, budget sirf
          // ginati ka tha, byte ka nahi.
          if ((op === 8 || op === 9 || op === 10) &&
              len > 125) {
            sock.destroy(); return;
          }
          const maskOff = off;
          if (masked) off += 4;
          if (sock._idlePartsLen < off + len) break;
          const frame = takeIdle(off + len);
          if (op === 10 || op === 9) {
            const nowP = Date.now();
            sock._idlePingTokens = Math.min(100,
              (sock._idlePingTokens === undefined
                ? 100 : sock._idlePingTokens) +
              (nowP - (sock._idlePingAt || nowP)) *
                0.01);
            sock._idlePingAt = nowP;
            if (--sock._idlePingTokens < 0) {
              sock.destroy(); return;
            }
            if (op === 9) {
              if (sock.writableLength >
                  1_048_576) {
                sock.destroy(); return;
              }
              // §478: idle pong bhi paired wala hi
              // niyam — 64KB par phenkne se zinda-
              // jaanch marti thi, pong budget se
              // bandha chhota frame hai (upar).
              // 1MB cap waisa hi hai.
              let payload = frame.subarray(
                off, off + len);
              if (masked) {
                const m = frame.subarray(
                  maskOff, maskOff + 4);
                payload = Buffer.from(payload);
                for (let i = 0;
                     i < payload.length; i++)
                  payload[i] ^= m[i % 4];
              }
              try {
                sock.write(wsFrame(payload, 10));
              } catch (e) {
                sock.destroy(); return;
              }
            }
            continue;
          }
          if (op === 8) {
            sock.destroy(); return;
          }
          const nowMs = Date.now();
          if (nowMs -
              (sock._idleFrameWindow || 0) >=
              1000) {
            sock._idleFrameWindow = nowMs;
            sock._idleFrameCount = 0;
          }
          // §489: idle data-frame kul frame budget
          // se bahar tha — 64 socket x 2000/s =
          // 128k frame-iteration/s. Asal idle phone
          // ping/pong bhejta hai (alag budget) aur
          // pair par banner/kexinit kuch hi frame;
          // 64/s kaafi margin hai.
          if (++sock._idleFrameCount > 64) {
            sock.destroy(); return;
          }
          sock._idleBytes = (sock._idleBytes || 0) +
            frame.length;
          sock._idleChunks.push(
            Buffer.from(frame));
        }
        if (sock._idleChunks.length >= 1024) {
          sock._idleChunks = [
            Buffer.concat(sock._idleChunks)];
        }
      };
      sock.on("data", onPong);
      sock._pingTimer = setInterval(() => {
        if (Date.now() - sock._pongAt > 45000) {
          clearInterval(sock._pingTimer);
          sock.destroy(); return;
        }
        try { sock.write(wsFrame(Buffer.alloc(0), 9)); }
        catch (e) { sock.destroy(); }
      }, 15000);
      sock._clearIdle = () => {
        clearInterval(sock._pingTimer);
        sock.removeListener("data", onPong);
      };
      // Pool me wapas aaya socket ke drop listener
      // pehle se lage hain — dohre mat lagao.
      if (!sock._termuxDrop) {
        const drop = () => {
          const i = room.idle.indexOf(sock);
          if (i >= 0) room.idle.splice(i, 1);
          if (sock._clearIdle) sock._clearIdle();
          termuxCleanup(room);
        };
        // 'end' bhi (§384 test me pakda): upgrade
        // socket half-open reh sakta hai — client
        // band kare toh 'close' 45s pong-timeout
        // tak nahi aata tha, mari idle entry per-IP
        // cap me gin-ti rehti thi aur asal phone
        // ka reconnect 429 khata tha.
        sock._termuxDrop = drop;
        sock._termuxEndDrop = () => {
          drop(); sock.destroy();
        };
        sock.on("close", drop); sock.on("error", drop);
        sock.on("end", sock._termuxEndDrop);
      }
    };
    // a = phone (idle) taraf, b = SSH taraf.
    const pair = (a, b, aWasPooled) => {
      // Sakht seema pair ke pal bhi (§388): idle se
      // aaya socket upgrade-jaanch ke baad pair hota
      // hai, ginati wahi pakki ho. Seema bhari ho toh
      // sirf SSH taraf mana — phone socket pool me
      // wapas, warna har bhari-pal asal phone ki
      // idle judai bhi marti thi aur tunnel khaali
      // ho jata tha.
      // §439: aakhri 8 socket (4 jodi) sirf 30-min
      // purane + pehle pair hue kamre ko — 16 IP
      // self-pair karke 63 jodi latka dein toh
      // asal SSH hamesha band rehta tha (idle par
      // reserve tha, paired par nahi). Per-room
      // 2 jodi seema bhi (asal ek SSH, margin ek).
      const pairCap = termuxEstablished(room)
        ? 126 : 118;
      // §452: reserve-band (118+) me per-IP
      // sub-cap 4 socket — warna sthapit pehchan
      // wala ek IP 4 jodi se poora reserve le
      // leta tha. Pair-fail re-arm par taaza
      // socket kul idle cap bhi jaanchega: pehle
      // waiting maujud hone par kul jaanch
      // chhoot jati thi aur fail-pair chakkar
      // cap 64 ke paar idle bhar deta tha.
      // Pool se aaya socket apni jagah par hi
      // wapas jata hai, use cap nahi rokega.
      if (termuxPaired.size >= pairCap ||
          room.paired >= 2 ||
          // §480: pair per-IP cap par sthapit
          // headroom (upgrade par §476 se 12 tha,
          // pair par flat 8 reh gaya tha) — CGNAT
          // padosi 8 paired latka asal phone ka
          // pair kat deta tha.
          termuxPairedIpCount(a._termuxIp) >=
            (termuxEstablished(room) ? 12 : 8) ||
          termuxPairedIpCount(b._termuxIp) >=
            (termuxEstablished(room) ? 12 : 8) ||
          // §476: reserve-band per-IP sub-cap
          // par sthapit headroom (4 -> 8) —
          // CGNAT sajha IP wala jaal, upar wala.
          (termuxPaired.size >= 118 &&
            (termuxPairedIpCount(a._termuxIp) >=
               (termuxEstablished(room) ? 10 : 4) ||
             termuxPairedIpCount(b._termuxIp) >=
               (termuxEstablished(room) ? 10 : 4)))) {
        const idleCapNow = termuxEstablished(room)
          ? 64 : 56;
        if (!a.destroyed && room.idle.length < 8 &&
            (aWasPooled ||
             termuxTotalCount("idle") < idleCapNow)) {
          armIdle(a);
        } else {
          a.destroy();
        }
        b.destroy();
        termuxCleanup(room); return;
      }
      // Purane idle/waiting closure hatao — stale
      // drop naye kamre ko mita sakta tha (§388).
      for (const s of [a, b]) {
        if (s._termuxDrop) {
          s.removeListener("close", s._termuxDrop);
          s.removeListener("error", s._termuxDrop);
          if (s._termuxEndDrop)
            s.removeListener("end", s._termuxEndDrop);
          s._termuxDrop = null; s._termuxEndDrop = null;
        }
        if (s._clearIdle) s._clearIdle();
      }
      room.paired++;
      room.everPaired = true;
      room.lastSeenAt = Date.now();
      termuxPaired.add(a); termuxPaired.add(b);
      let counted = true;
      const uncount = () => {
        if (!counted) return; counted = false;
        termuxPaired.delete(a); termuxPaired.delete(b);
        room.paired--; termuxCleanup(room);
      };
      // Backpressure (§388): write ka natija ignore
      // karne se na-padhne wale pair ke peeche Node
      // aseemit buffer karta tha — bina chaabi OOM.
      // Ab dst bhara ho toh src ruke, drain par chale;
      // 1MB se zyada latka ho toh pair band
      // (§432 kul buffer seema; pause wala
      // asal SSH isse kahin neeche rehta hai).
      // §461: pair ki khaali-ghadi sirf asal data
      // par taaza hogi — §459 ka ping write Node
      // ke setTimeout ko bhi taaza kar deta tha,
      // isliye 30-min khaali-pair band kabhi
      // hota hi nahi tha.
      let pairLastDataAt = Date.now();
      const forward = (src, dst) => {
        // §456: drain listener sirf ek baar arm —
        // pehle har bhara frame naya once("drain")
        // jodta tha; pause decode loop ko rokta
        // nahi, ek chunk ke frame-cap (2000) tak
        // listener ek stall me jama ho sakte the.
        let waitingDrain = false;
        return (d) => {
          pairLastDataAt = Date.now();
          // §464: lamba behta SSH bhi upasthiti
          // hai; minute me ek baar ghadi taaza.
          if (pairLastDataAt -
              (room.lastSeenAt || 0) > 60_000) {
            room.lastSeenAt = pairLastDataAt;
          }
          try {
            // §456: frame jod kar jaanch — pehle
            // 1MB ke just neeche 256KB frame aur
            // jud jata tha (per-dst ~1.31MB).
            if (dst.writableLength + d.length + 10 >
                1_048_576) {
              src.destroy(); dst.destroy(); return;
            }
            // §460: kul writable budget (upar
            // termuxWritableTotal) — dabav par hi
            // gin-te hain taaki aam behte SSH par
            // kharch na pade.
            // §466: kul writable budget par bhi
            // sthapit reserve — slow-reader farm
            // 40MB bhar de toh sthapit pair band
            // ho jata tha (pause nahi, kat).
            // §467: jaanch sirf dst 256KB paar par
            // thi aur write se pehle — har dst ko
            // thik 256KB bhar kar ek 256KB frame
            // aur, budget jaanch skip, kul ~62MB
            // (budget 40MB) aur sthapit pair kat
            // jata tha. Aane wala frame gin kar jaancho.
            if (dst.writableLength + d.length > 262144 &&
                termuxWritableTotal() >
                  (termuxEstablished(room)
                    ? TERMUX_WRITABLE_BUDGET
                    : TERMUX_WRITABLE_BUDGET -
                      8 * 1024 * 1024)) {
              src.destroy(); dst.destroy(); return;
            }
            // §459: pause sirf asal bharav par —
            // pehle 16KB hwm par hi src ruk jata
            // tha; phone ke ping frame kernel me
            // phans kar pong kabhi nahi banta tha
            // aur sehatmand tunnel phone ke 75s
            // timeout par kat jata tha. Ab 512KB
            // tak behne do (1MB cap upar waisa hi),
            // aur neeche paired keepalive ping
            // dono taraf jata hai.
            const wrote = dst.write(wsFrame(d));
            if ((!wrote || dst.writableLength > 524288) &&
                dst.writableLength > 524288 &&
                !waitingDrain) {
              waitingDrain = true;
              acquirePause(src, "drain");
              dst.once("drain", () => {
                waitingDrain = false;
                releasePause(src, "drain");
              });
            }
          } catch (e) { src.destroy(); dst.destroy(); }
        };
      };
      wsDecode(a, forward(a, b), () => b.destroy(), room);
      wsDecode(b, forward(b, a), () => a.destroy(), room);
      // §459: paired keepalive — drain-pause me
      // phone ka ping padha hi nahi jata tha, isliye
      // server khud har 20s ping bhejta hai; phone
      // (aur SSH taraf ka client) ping par pong
      // deta hai aur uska 75s recv timeout taaza
      // rehta hai, chahe data dst par atka ho.
      // Buffer bhara ho toh ping chhodo (1MB cap
      // wala jaal apna kaam karega).
      // §469: pair bante samay pong ghadi taaza —
      // idle ki purani ghadi sehatmand pair na mare.
      a._pongAt = Date.now(); b._pongAt = Date.now();
      const pairPing = setInterval(() => {
        if (Date.now() - pairLastDataAt > 30 * 60_000) {
          a.destroy(); b.destroy(); return;
        }
        // §469: zombie pair — ping har 20s jata tha
        // par pong kabhi jaancha nahi jata tha;
        // freeze/NAT-mara pair slot aseemit gherta
        // tha (ek disha trickle par 30-min ghadi
        // bhi nahi trip hoti). 90s pong na aaye toh
        // band — par backpressure (writable >512KB)
        // me phone ping padh hi nahi pata, sehatmand
        // pair na mare isliye tab jaanch chhodo aur
        // ghadi aage badha do.
        for (const s of [a, b]) {
          if (s.destroyed) continue;
          if (s.writableLength > 524288) {
            s._pongAt = Date.now();
          } else if (Date.now() - (s._pongAt || 0) >
              90_000) {
            a.destroy(); b.destroy(); return;
          }
        }
        for (const s of [a, b]) {
          try {
            if (!s.destroyed &&
                s.writableLength <= 1_048_576)
              s.write(wsFrame(Buffer.alloc(0), 9));
          } catch (e) {}
        }
      }, 20_000);
      if (pairPing.unref) pairPing.unref();
      for (const s of [a, b])
        s.once("close", () => clearInterval(pairPing));
      // §399/§461: paired socket hamesha latka nahi
      // rahega — 30 minute bilkul khaali (koi data
      // frame nahi; ping/pong gin-ti nahi) pair
      // band, upar pairPing interval hi jaanchta
      // hai. setTimeout yaha kaam nahi karta:
      // apna ping write hi use taaza kar deta tha.
      for (const s of [a, b]) {
        // §445: aadha frame bhi wapas — rakhe
        // poore frame pehle, aadha aakhir me.
        // §452: aadha frame ab parts-list me hai.
        const parts = [...(s._idleChunks || []),
          ...(s._idleParts || [])];
        if (parts.length) {
          s.unshift(Buffer.concat(parts));
          s._idleChunks = []; s._idleBytes = 0;
          s._idleParts = []; s._idlePartsLen = 0;
        }
      }
      const kill = () => { a.destroy(); b.destroy(); };
      a.on("error", kill); b.on("error", kill);
      a.on("end", kill); b.on("end", kill);
      a.on("close", () => { uncount(); b.destroy(); });
      b.on("close", () => { uncount(); a.destroy(); });
    };
    if (url.pathname === "/termux/connect") {
      if (room.idle.length >= 8) return socket.destroy();
      // Kul idle seema bhi: per-IP/kamra cap ke paar
      // kai IP ke nakli idle socket 512
      // maxConnections bhar kar asal judai band kar
      // sakte the. Asal phone 4 idle rakhta hai.
      // Waiting wala SSH ho toh socket idle banta hi
      // nahi, use roka nahi jayega.
      if (room.waiting.length === 0) {
        const totalIdle = termuxTotalCount("idle");
        // §437: aakhri 8 idle jagah sthapit kamre
        // ke liye — 8 IP x 8 nakli idle kul 64 bhar
        // kar asal phone ka judna band kar dete the.
        // §440: paired wala hi predicate (pair hua
        // AUR 30 minute purana) — pehle ek self-pair
        // se nakli kamra turant aakhri jagah le leta
        // tha. Restart ke pehle 30 min cap 56 wala
        // svikaar kinara waisa hi.
        const idleCap = termuxEstablished(room)
          ? 64 : 56;
        // §452: reserve-band (56+) me per-IP
        // sub-cap 4 idle (asal phone 4 rakhta
        // hai) — ek IP poora reserve nahi lega.
        if (totalIdle >= idleCap ||
            (totalIdle >= 56 &&
             termuxIpCount(ip, "idle") >=
               (termuxEstablished(room) ? 8 : 4))) {
          return socket.destroy();
        }
      }
      // §445: pair se pehle dono taraf jaancho —
      // mara waiting socket pair me ghus kar
      // sehatmand phone ko bhi saath le marta tha
      // (pair ka kill dono band karta hai), aur
      // phone mara ho toh waiting entry bekaar
      // kharch hoti thi. Mara waiting phenko,
      // agla dekho; koi zinda na ho toh phone
      // pool me wapas.
      if (socket.destroyed) return socket.destroy();
      // §464: phone asal me juda — upasthiti
      // ghadi yahi taaza hogi, nakam koshish
      // (cap par kata socket) par nahi.
      room.lastSeenAt = Date.now();
      let w = null;
      while (room.waiting.length) {
        const c = room.waiting.shift();
        clearTimeout(c.timer);
        if (!c.socket.destroyed) { w = c; break; }
        c.socket.destroy();
      }
      send101();
      if (w) {
        // §482: waiting ke samay jama data pair ko
        // wapas — handler hata kar unshift, warna
        // SSH banner/frame kho jata tha.
        if (w.socket._waitingData) {
          w.socket.removeListener(
            "data", w.socket._waitingData);
          w.socket._waitingData = null;
          const parts = w.socket._waitingParts;
          w.socket._waitingParts = null;
          w.socket._waitingBytes = 0;
          if (parts && parts.length) {
            w.socket.unshift(
              parts.length === 1
                ? parts[0] : Buffer.concat(parts));
          }
        }
        w.send101(); pair(socket, w.socket, false);
      }
      else {
        armIdle(socket);
      }
    } else {
      let idle = null;
      while (room.idle.length) {
        const c = room.idle.shift();
        if (c._clearIdle) c._clearIdle();
        if (!c.destroyed && Date.now() - (c._pongAt || 0) < 45000) { idle = c; break; }
        c.destroy();
      }
      // §444: waiting kul 64 me aakhri 8 jagah
      // sthapit kamre ki — nakli SSH waiting
      // socket (25s latke, churn rate ke andar)
      // saari 64 jagah bhar kar asal SSH ko phone
      // offline hote hi 503 de dete the (idle
      // §437 / paired §439 reserve tha, waiting
      // par nahi). Predicate wahi: pair hua +
      // 30 minute purana (tombstone se lauta
      // phone bhi yahi pehchan rakhta hai).
      const waitingCap = termuxEstablished(room)
        ? 64 : 56;
      // §445: SSH taraf mara ho toh sehatmand
      // phone pair me bekaar na mare — pool me
      // wapas (upar waiting wala hi niyam).
      if (idle && socket.destroyed) {
        if (room.idle.length < 8) armIdle(idle);
        else idle.destroy();
        return socket.destroy();
      }
      if (idle) { send101(); pair(idle, socket, true); }
      // §452: reserve-band (56+) me per-IP
      // sub-cap 2 waiting (asal Muse 1).
      else if (room.waiting.length >= 4 ||
        termuxTotalCount("waiting") >= waitingCap ||
        (termuxTotalCount("waiting") >= 56 &&
         termuxIpCount(ip, "waiting") >=
           (termuxEstablished(room) ? 4 : 2))) {
        // Waiting socket bina seema latkaye ja sakte
        // the — FD/memory bharne par poora relay
        // (pairing+door+tunnel ek hi) gir sakta tha.
        socket.write("HTTP/1.1 503 Busy\r\n\r\n");
        socket.destroy(); termuxCleanup(room);
      } else {
        const entry = { socket, send101, timer: null };
        entry.timer = setTimeout(() => {
          const i = room.waiting.indexOf(entry);
          if (i >= 0) room.waiting.splice(i, 1);
          socket.write("HTTP/1.1 503 No Phone\r\n\r\n");
          socket.destroy(); termuxCleanup(room);
        }, 25000);
        room.waiting.push(entry);
        const dropWaiting = () => {
          const i = room.waiting.indexOf(entry);
          if (i >= 0) {
            room.waiting.splice(i, 1);
            clearTimeout(entry.timer);
          }
          termuxCleanup(room);
        };
        socket._termuxDrop = dropWaiting;
        socket._termuxEndDrop = () => {
          dropWaiting(); socket.destroy();
        };
        socket.on("close", dropWaiting);
        socket.on("error", dropWaiting);
        // §482: waiting socket par data handler hi
        // nahi tha — pair tak data kernel/Node
        // buffer me bina ginati jama hota tha
        // (64 socket x MBs). Idle wala 64KB cap
        // yaha bhi; asal SSH banner kuch byte ka
        // hota hai. Jama data pair par unshift.
        // §486: tukde suchi me — har chunk par
        // Buffer.concat chaukor tha (1-byte tukde
        // 64KB tak ~2.1GB memcpy, idle par §452
        // me band hua jaal yaha wapas aaya tha).
        // Pair ke pal ek baar concat.
        socket._waitingParts = [];
        socket._waitingBytes = 0;
        socket._waitingData = (chunk) => {
          if (socket._waitingBytes +
              chunk.length > 65536) {
            socket.destroy(); return;
          }
          socket._waitingBytes += chunk.length;
          socket._waitingParts.push(chunk);
          // §488: byte cap tha, tukde-ginati cap
          // nahi — 1-byte tukdo me 64KB = 65536
          // Buffer object (~7MB heap/socket, 56
          // socket ~386MB). Idle parser wala hi
          // compaction; pair par concat waisa hi.
          if (socket._waitingParts.length >= 1024) {
            socket._waitingParts =
              [Buffer.concat(socket._waitingParts)];
          }
        };
        socket.on("data", socket._waitingData);
        // Half-open mari entry 25s timer tak cap
        // me na gine (§384, idle wala hi jaal).
        socket.on("end", socket._termuxEndDrop);
      }
    }
  } catch (e) { socket.destroy(); }
});

// Kul socket seema: reader/waiting/poller/tunnel
// caps ke upar bhi FD ki sakht hadd. Asal istemal
// isse kahin kam hai.
// §475: subsystem cap ka jod hi ~416 tha
// (poller 64 + waiting 64 + reader 32 + termux
// idle/waiting/paired ~256) — bache 96 slot
// slow-header churn (5s header seema, ~19
// conn/s) bhar deta tha, phir healthz/asal
// ack ka naya TCP hi drop. Held socket
// subsystem cap se pehle hi bandhe hain, isliye
// 1024 ki extra jagah sirf churn ki hai.
// Ek socket par maang ki hadd handler me khud
// ginti hai (§475) — maxRequestsPerSocket
// lagane par test me pipelined jawab rukte
// hi nahi the, isliye woh nahi lagaya.
server.maxConnections = 1024;
// §409: per-IP raw socket seema (sirf direct
// haalat me): ek IP 512 partial-header socket
// ghuma kar poora relay band kar sakta tha —
// per-IP cap request parse ke baad lagte the.
// Cloudflare ke peeche socket pata CF edge ka
// hota hai (shared), waha yeh cap asal istemal
// rok deta, isliye TRUST_CF_IP par band hai;
// waha CF apni seema lagata hai.
const rawConnByIp = new Map();
server.on("connection", (socket) => {
  // §478: band socket khaali-stock suchi se
  // hate (CF wala raasta bhi — suchi wahi
  // sabse zyada kaam ki hai).
  httpSockets.add(socket);
  socket.once("close", () => {
    idleHttpSockets.delete(socket);
    preRequestSockets.delete(socket);
    httpSockets.delete(socket);
  });
  notePreRequestSocket(socket);
  if (process.env.TRUST_CF_IP === "1") return;
  const ip = normalizeIp(socket.remoteAddress || "?");
  const n = (rawConnByIp.get(ip) || 0) + 1;
  if (n > 64) { socket.destroy(); return; }
  rawConnByIp.set(ip, n);
  socket.on("close", () => {
    const left = (rawConnByIp.get(ip) || 1) - 1;
    if (left <= 0) rawConnByIp.delete(ip);
    else rawConnByIp.set(ip, left);
  });
});
// Header dheere bhej kar socket latkana band: poore
// header 10s me aayein. requestTimeout band (0) hai
// kyunki door waiting/long-poll 280s tak latakta hai
// — woh seema WAIT_MS/POLL_HOLD_MS khud bandhte hain,
// Node ki kul-request seema asal intezaar kaat deti.
server.headersTimeout = 5_000;
server.requestTimeout = 0;
server.keepAliveTimeout = 5_000;
server.listen(PORT, () => {
  console.log("jenna-relay sun raha hai, port " + PORT);
});
