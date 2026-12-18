# Jenna Relay

Muse ko bina Tailscale app ke Jenna tak pahunchane wala
beech ka server. Jenna khud is relay se judi rehti hai
(long-poll), Muse relay par maang bhejti hai, Jenna
jawab deti hai. Phone par koi alag app nahi lagta.

## Deploy (Render, muft)

1. Render dashboard → New → Web Service.
2. Repo `radhesolanki319-pixel/original-assistant-app`
   chuno, branch `master`.
3. Naam: `jenna-relay` (pata
   `https://jenna-relay.onrender.com` banega — Jenna ke
   andar yahi pata pehle se likha hai).
4. Root Directory: `relay`
5. Build Command: `true` (kuch banana nahi hai)
6. Start Command: `node server.js`
7. Plan: Free. Card nahi lagega.

Ya Blueprint se: New → Blueprint, repo chuno,
`relay/render.yaml` apne aap padh lega.

## Kaise chalega

- User: Jenna Settings → Muse Connection chalu karo,
  chaabi Muse ko do. Bas.
- Jenna relay se judi rahegi (chaabi ke saath poll).
- Muse: `GET https://jenna-relay.onrender.com/muse/status`
  chaabi (Bearer) ke saath — wahi raaste jo darwaze par
  the (`/muse/music`, `/muse/open-app`,
  `/muse/notifications`, `/muse/files`, `/muse/message`).
- Badlav wale kaam (`POST /muse/message`, `/muse/music`,
  `/muse/open-app`, `/muse/screen`) par caller
  `X-Idempotency-Key: <uuid>` bheje aur retry par wahi
  chaabi dohraaye: wahi chaabi = wahi maang id (relay
  restart ke baad bhi), Jenna disk-wali dedup se kaam
  dobara nahi karegi. Wahi chaabi chal rahi ho toh
  relay 409 `outcome_unknown` dega — haalat jaancho,
  nayi chaabi se blind retry mat karo. Ek chaabi ek hi
  kaam ke liye; alag kaam par wahi chaabi doge toh
  Jenna 409 degi, kaam nahi chalega.

## Seema, saaf sach

- Render muft plan so jata hai: pehli maang par jagane
  me lagbhag ek minute lag sakta hai. Jenna ka poll
  use jagaye rakhega jab Muse Connection chalu ho.
- Relay maang/jawab padh sakta hai (TLS ke peeche hai,
  par relay chalane wala dekh sakta hai) — isliye yeh
  user ke apne Render par hi chale, kisi aur ke nahi.
- Chaabi relay par log nahi hoti, sirf uska hash yaad
  me rehta hai. Galat chaabi wala apne khaali kamre me
  atakta hai, Jenna tak kuch nahi pahunchta.
- Muse ki maang ka intezaar relay par 280 second tak
  hai; usse lamba kaam (bada message) kat sakta hai.
