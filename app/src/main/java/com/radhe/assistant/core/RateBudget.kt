package com.radhe.assistant.core

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bahari darwazon (ACP/MCP) ke liye rate budget (§411).
 *
 * Pehle per-call jaal sab the (token, anumati, seema)
 * par samay ke saath koi seema nahi thi: token wala
 * local client ACP prompt ya MCP tools/call loop me
 * chala kar din bhar ka model kharcha / web quota /
 * anumati-dabba spam kar sakta tha. Yeh jaal do
 * seemayein rakhta hai: minute me adhiktam call
 * (memory me, sliding window) aur din me adhiktam
 * call (prefs me commit() se, process marne par bhi
 * ginati peeche nahi jati).
 *
 * Likhai fail ho toh call chalegi — budget suraksha
 * jaal hai, kaam rokne ki wajah nahi banega.
 */
object RateBudget {

    private val lock = Any()
    private val minuteHits = mutableMapOf<String, ArrayDeque<Long>>()

    fun tryConsume(
        context: Context,
        key: String,
        perMinute: Int,
        perDay: Int
    ): Boolean {
        val now = System.currentTimeMillis()
        return try {
            synchronized(lock) {
                val hits = minuteHits.getOrPut(key) {
                    ArrayDeque()
                }
                while (hits.isNotEmpty() &&
                    now - hits.first() >= 60_000L
                ) {
                    hits.removeFirst()
                }
                if (hits.size >= perMinute) {
                    return@synchronized false
                }
                val prefs = context.applicationContext
                    .getSharedPreferences(
                        "rate_budget", Context.MODE_PRIVATE
                    )
                val day = SimpleDateFormat(
                    "yyyy-MM-dd", Locale.US
                ).format(Date(now))
                val dayKey = key + "_day"
                val countKey = key + "_count"
                val sameDay =
                    prefs.getString(dayKey, "") == day
                val count = if (sameDay) {
                    prefs.getInt(countKey, 0)
                } else {
                    0
                }
                if (count >= perDay) {
                    return@synchronized false
                }
                prefs.edit()
                    .putString(dayKey, day)
                    .putInt(countKey, count + 1)
                    .commit()
                hits.addLast(now)
                true
            }
        } catch (ignored: Throwable) {
            true
        }
    }
}
