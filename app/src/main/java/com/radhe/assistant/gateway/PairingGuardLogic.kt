package com.radhe.assistant.gateway

/**
 * Pairing rok ka shudh tark (Android se alag, JVM par
 * jaanch-layak) — "pairing lockout griefing" band karna.
 *
 * Purani haalat: rok global thi (SettingsStore.tryPair) —
 * koi bhi ajnabi 5 baar galat "/pair CODE" bhej de toh
 * 15 minute ke liye poora darwaza band, asal malik ka
 * sahi code bhi ruk jata tha. Ajnabi baar-baar aisa karke
 * malik ko pairing se roke rakh sakta tha.
 *
 * Nayi haalat: saza bhejne wale par lagti hai.
 * - Har sender (chat/user id) ki apni ginati: 5 galat
 *   koshish (15 minute ki khidki me) par sirf wahi sender
 *   15 minute band — uska sahi code bhi tab nahi chalega,
 *   warna rok ka matlab hi nahi (andaza lagane wala sahi
 *   andaze par toh hamesha andar aayega; rok koshishon ki
 *   ginati par hai). Dusra sender (malik) achhuta hai.
 * - Sybil (bahut saare nakli account) ke liye ek unchi
 *   global seema bhi hai: 15 minute ki khidki me kul 50
 *   galat koshish par poora darwaza 15 minute band. Ek
 *   ajnabi akele waha pahunch hi nahi sakta (uski apni
 *   seema 5 hai, khidki khatam hone par global ginati bhi
 *   saaf ho jati hai — dheere-dheere jama karke bhi nahi).
 *   Global rok tak pahunchne ke liye kam se kam 10 alag
 *   account ek hi khidki me chahiye; tab bhi rok sirf
 *   15 minute ki hai aur Settings se pairing todne (code
 *   badalne) par saaf ho jati hai. Yeh bacha hua jokhim
 *   imaandari se yahi hai: 10+ account wala hamlaawar
 *   malik ko 15 minute rok sakta hai, ek ajnabi nahi.
 *   Sahi code par global rok ko khula chhodna vikalp nahi
 *   tha — phir andaza lagane wala bina seema koshish
 *   karta rehta aur sahi andaza kabhi bhi andar aa jata,
 *   global seema bekaar ho jati.
 * - Rok ka samay-jaal §299 wala hi hai: wall deadline +
 *   monotonic (elapsedRealtime) deadline + boot ginati +
 *   bacha-samay anchor. Usi boot me sirf monotonic chalta
 *   hai (ghadi aage/peeche se rok nahi hilti), reboot par
 *   bacha samay naye boot par phir bandhta hai (reboot se
 *   rok nahi khulti). Sirf ginati (rok lagi nahi) reboot
 *   par saaf ho sakti hai — reboot malik ke haath me hai,
 *   hamlaawar ke nahi, isliye yeh chhoot surakshit hai.
 * - Kharab/zehreela stored data (negative ginati, bhavishya
 *   ka samay, hadd se badi sender-suchi) sanitize me seema-
 *   band hota hai: koi record rok ko 15 minute se lamba ya
 *   hamesha ke liye band nahi kar sakta (ReplyOutbox wala
 *   niyam). Sender-suchi adhiktam 64; bhari ho toh band
 *   (locked) sender pehle bachte hain taaki hamlaawar
 *   naye idon ki baadh se apni rok na dhulwa sake, aur
 *   naya sender (malik) suchi bhari hone par bhi sahi
 *   code se andar aa sakta hai.
 */
object PairingGuardLogic {

    const val SENDER_MAX_FAILS = 5
    const val GLOBAL_MAX_FAILS = 50
    const val LOCK_MS = 15 * 60_000L
    const val WINDOW_MS = 15 * 60_000L
    const val MAX_SENDERS = 64
    const val MAX_SENDER_ID_CHARS = 128

    /**
     * Ek ginati+rok bucket (ek sender, ya global).
     * lockRemain > 0 matlab rok lagi hai; baaki lock
     * nishan usi ke anchor hain (§299).
     */
    data class Bucket(
        val fails: Int = 0,
        val windowElapsed: Long = 0L,
        val windowBoot: Long = -1L,
        val windowWall: Long = 0L,
        val lockElapsed: Long = 0L,
        val lockBoot: Long = -1L,
        val lockRemain: Long = 0L,
        val lockWall: Long = 0L
    )

    data class ChannelState(
        val global: Bucket = Bucket(),
        val senders: Map<String, Bucket> = emptyMap()
    )

    data class Outcome(
        val accepted: Boolean,
        val state: ChannelState
    )

    fun cleared(): ChannelState = ChannelState()

    /**
     * Stored data seema-band karo. Samay ke nishan abhi ke
     * samay + seema se aage nahi ja sakte (bhavishya ka
     * zehreela record rok ko hamesha band nahi karega),
     * ginati seema ke andar, sender-suchi adhiktam
     * [MAX_SENDERS] (band sender pehle, phir zyada ginati
     * wale, phir taaza khidki wale).
     */
    fun sanitize(
        state: ChannelState,
        nowWall: Long,
        nowElapsed: Long,
        boot: Long = -1L
    ): ChannelState {
        val senders = state.senders.entries
            .mapNotNull { (id, bucket) ->
                val cleanId = id.trim().take(MAX_SENDER_ID_CHARS)
                if (cleanId.isBlank()) {
                    null
                } else {
                    cleanId to sanitizeBucket(
                        bucket, SENDER_MAX_FAILS, nowWall, nowElapsed
                    )
                }
            }
            // §420: khidki khatam ho chuki bina-rok wali
            // entry suchi me hamesha rehti thi — 64 purani
            // entry bhar jayein toh naye hamlaawar ki apni
            // ginati rakhi hi nahi jati, woh akele global
            // rok tak pahunch kar malik ko band kar sakta
            // tha. Dono ghadiyon se khidki purani ho (ya
            // ginati hi na ho) toh entry gira do; bhavishya
            // wala nishan surakshit taraf rakho.
            .filter { (_, bucket) ->
                // §471: reboot ke baad purani ginati-entry
                // kabhi purani hoti hi nahi thi —
                // sanitizeBucket windowElapsed ko
                // bhavishya par bandh deta tha, isliye
                // 64 purani entry suchi bhare rakhti
                // aur naya hamlaawar akele global rok
                // tak pahunch jata tha. Ginati reboot
                // par saaf honi hi thi (upar ka tark);
                // rok wali entry achhuti rehti hai.
                bucket.lockRemain > 0L ||
                    (bucket.fails > 0 &&
                        !(bucket.windowBoot >= 0L &&
                            boot >= 0L &&
                            bucket.windowBoot != boot) &&
                        !(bucket.windowWall > 0L &&
                            bucket.windowWall <
                            nowWall - WINDOW_MS &&
                            bucket.windowElapsed > 0L &&
                            bucket.windowElapsed <
                            nowElapsed - WINDOW_MS))
            }
            .distinctBy { it.first }
            .sortedWith(
                compareByDescending<Pair<String, Bucket>> {
                    it.second.lockRemain > 0L
                }.thenByDescending { it.second.fails }
                    .thenByDescending { it.second.windowElapsed }
            )
            .take(MAX_SENDERS)
            .toMap()
        return ChannelState(
            global = sanitizeBucket(
                state.global, GLOBAL_MAX_FAILS, nowWall, nowElapsed
            ),
            senders = senders
        )
    }

    private fun sanitizeBucket(
        bucket: Bucket,
        maxFails: Int,
        nowWall: Long,
        nowElapsed: Long
    ): Bucket {
        val remain = bucket.lockRemain.coerceIn(0L, LOCK_MS)
        return Bucket(
            // Rok lagi ho toh ginati ka kaam khatam; bina rok
            // ke seema par atki ginati asal pravah me banti
            // hi nahi (seema par rok lagti hai), isliye woh
            // kharab record hai — seema se ek neeche bandho
            // taaki ek aur galti sab par rok na la de.
            fails = if (remain > 0L) {
                0
            } else {
                bucket.fails.coerceIn(0, maxFails - 1)
            },
            windowElapsed = bucket.windowElapsed
                .coerceIn(0L, nowElapsed + WINDOW_MS),
            windowBoot = bucket.windowBoot.coerceAtLeast(-1L),
            windowWall = bucket.windowWall
                .coerceIn(0L, nowWall + WINDOW_MS),
            lockElapsed = bucket.lockElapsed
                .coerceIn(0L, nowElapsed + LOCK_MS),
            lockBoot = bucket.lockBoot.coerceAtLeast(-1L),
            lockRemain = remain,
            lockWall = bucket.lockWall
                .coerceIn(0L, nowWall + LOCK_MS)
        )
    }

    /**
     * Ek pairing koshish ka faisla. [correct] bulane wala
     * asal code se sthir-samay tulna karke deta hai; yeh
     * tark sirf ginati/rok sambhalta hai. Natije ki state
     * bulane wala pakki (commit) rakhega.
     */
    fun attempt(
        rawState: ChannelState,
        senderId: String,
        correct: Boolean,
        nowWall: Long,
        nowElapsed: Long,
        boot: Long
    ): Outcome {
        val state = sanitize(
            rawState, nowWall, nowElapsed, boot
        )
        val sender = senderId.trim().take(MAX_SENDER_ID_CHARS)
        if (sender.isBlank()) return Outcome(false, state)

        // Global rok: unchi seema wali, upar wala tark dekho.
        val (globalAfterLock, globalLocked) = lockCheck(
            state.global, nowWall, nowElapsed, boot
        )
        if (globalLocked) {
            return Outcome(
                false, state.copy(global = globalAfterLock)
            )
        }
        val senderBucket = state.senders[sender] ?: Bucket()
        val (senderAfterLock, senderLocked) = lockCheck(
            senderBucket, nowWall, nowElapsed, boot
        )
        if (senderLocked) {
            return Outcome(
                false,
                state.copy(
                    global = globalAfterLock,
                    senders = state.senders + (sender to senderAfterLock)
                )
            )
        }

        if (correct) {
            // Sahi code: saari ginati/rok saaf (purana niyam).
            return Outcome(true, cleared())
        }

        // Galat koshish: saza isi sender par, global ginati
        // sirf sybil-seema ke liye.
        val newSender = recordFail(
            senderAfterLock, SENDER_MAX_FAILS,
            nowWall, nowElapsed, boot
        )
        val newGlobal = recordFail(
            globalAfterLock, GLOBAL_MAX_FAILS,
            nowWall, nowElapsed, boot
        )
        val senders = LinkedHashMap(state.senders)
        if (senders.containsKey(sender) ||
            senders.size < MAX_SENDERS
        ) {
            senders[sender] = newSender
        }
        // Suchi bhari aur yeh naya sender hai: uski ginati
        // rakhi nahi jayegi (band senderon ko dhakel kar
        // jagah nahi banegi — wahi dhulai wala hamla hota),
        // par global ginati phir bhi badhti hai, isliye
        // baadh se andaze bina-seema nahi hote.
        return Outcome(
            false,
            ChannelState(global = newGlobal, senders = senders)
        )
    }

    /**
     * Rok lagi hai ya nahi, §299 wala jaal: wahi boot =
     * sirf monotonic; boot badla = bacha samay naye boot
     * par phir bandho; boot ginati na mile = elapsed+wall
     * ka surakshit sangam. Rok ke dauraan koshish rok ko
     * aage nahi badhati.
     */
    private fun lockCheck(
        bucket: Bucket,
        nowWall: Long,
        nowElapsed: Long,
        boot: Long
    ): Pair<Bucket, Boolean> {
        if (bucket.lockRemain <= 0L) return bucket to false
        val remain = bucket.lockRemain.coerceAtMost(LOCK_MS)
        if (bucket.lockElapsed <= 0L && bucket.lockWall <= 0L) {
            // Rok hai par anchor nishan gayab (kharab record):
            // bacha samay abhi se bandho — rok khulegi bhi
            // seema ke andar, hamesha band bhi nahi rahegi.
            return anchor(bucket, remain, nowWall, nowElapsed, boot) to true
        }
        return when {
            bucket.lockBoot >= 0L && boot >= 0L &&
                bucket.lockBoot == boot -> {
                val remaining = bucket.lockElapsed - nowElapsed
                when {
                    remaining > LOCK_MS ->
                        // Kharab record: poori seema par bandho.
                        anchor(bucket, LOCK_MS, nowWall, nowElapsed, boot) to true
                    remaining > 0L -> {
                        // Bacha samay minute-seema par taaza
                        // rakho taaki reboot par utna hi bacha
                        // bandhe, poora 15 minute dobara na lage.
                        val updated = if (remaining < remain - 60_000L) {
                            bucket.copy(lockRemain = remaining)
                        } else {
                            bucket
                        }
                        updated to true
                    }
                    // Monotonic samay asal me pura — rok khatam.
                    else -> Bucket() to false
                }
            }
            bucket.lockBoot >= 0L && boot >= 0L ->
                // Boot badla = reboot; wall par bharosa nahi,
                // bacha samay naye boot par phir bandhta hai.
                anchor(bucket, remain, nowWall, nowElapsed, boot) to true
            else -> {
                val remainingElapsed = bucket.lockElapsed - nowElapsed
                when {
                    remainingElapsed > LOCK_MS ->
                        anchor(bucket, remain, nowWall, nowElapsed, boot) to true
                    remainingElapsed > 0L -> bucket to true
                    bucket.lockWall > nowWall ->
                        anchor(
                            bucket, bucket.lockWall - nowWall,
                            nowWall, nowElapsed, boot
                        ) to true
                    else -> Bucket() to false
                }
            }
        }
    }

    private fun anchor(
        bucket: Bucket,
        remainingMs: Long,
        nowWall: Long,
        nowElapsed: Long,
        boot: Long
    ): Bucket {
        val remaining = remainingMs.coerceIn(1L, LOCK_MS)
        return bucket.copy(
            fails = 0,
            lockElapsed = nowElapsed + remaining,
            lockBoot = boot,
            lockRemain = remaining,
            lockWall = nowWall + remaining
        )
    }

    /**
     * Galat koshish ginati me jodo. Khidki (15 minute)
     * purani ho toh ginati nayi khidki se shuru — dheere
     * jama hui galtiyaan hamesha ke liye sar par nahi
     * latakti, aur global seema tak dheere-dheere bhi
     * nahi pahuncha ja sakta. Seema par rok lagti hai.
     */
    private fun recordFail(
        bucket: Bucket,
        maxFails: Int,
        nowWall: Long,
        nowElapsed: Long,
        boot: Long
    ): Bucket {
        val inWindow = bucket.fails > 0 && when {
            bucket.windowBoot >= 0L && boot >= 0L &&
                bucket.windowBoot == boot ->
                // Khidki ka nishan bhavishya me ho (kharab
                // record) toh khidki abhi se maano: ginati
                // bachegi par hamesha nahi latkegi.
                nowElapsed - bucket.windowElapsed in 0..WINDOW_MS ||
                    bucket.windowElapsed > nowElapsed
            bucket.windowBoot >= 0L && boot >= 0L ->
                // Reboot: ginati saaf (upar wala tark).
                false
            else ->
                nowWall - bucket.windowWall in 0..WINDOW_MS ||
                    bucket.windowWall > nowWall
        }
        val fails = (if (inWindow) bucket.fails else 0) + 1
        if (fails >= maxFails) {
            return anchor(bucket, LOCK_MS, nowWall, nowElapsed, boot)
        }
        return bucket.copy(
            fails = fails,
            windowElapsed = if (inWindow) {
                minOf(bucket.windowElapsed, nowElapsed)
            } else {
                nowElapsed
            },
            windowBoot = boot,
            windowWall = if (inWindow) {
                minOf(bucket.windowWall, nowWall)
            } else {
                nowWall
            },
            lockElapsed = 0L,
            lockBoot = -1L,
            lockRemain = 0L,
            lockWall = 0L
        )
    }
}
