package com.radhe.assistant.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Home screen widget — ek tap me Chat, awaaz, ya Settings.
 * Koi bhaari kaam nahi; sirf ChatActivity khulta hai, agent
 * wahi lazy banta hai. Har raasta Throwable jaal me.
 */
class JennaWidget : AppWidgetProvider() {

    companion object {
        // §401: exported receiver par nakli update
        // spam ki rate-seema — asal widget update
        // itni tez nahi aata.
        @Volatile
        private var lastUpdateAt = 0L

        // Jin asal id ka update is process me ho chuka.
        // Nayi (unseen) asal id rate-seema se bahar hai:
        // abhi laga widget pehla update turant payega,
        // chahe usse pehle spam ne seema kharch ki ho.
        private val seenIds = mutableSetOf<Int>()
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        // Sabse pehle sasti jaanch: id ki ginati —
        // hazaaron id ka filter spam na karwaye.
        if (ids.size > 64) return
        // Receiver exported hai: koi bhi app nakli
        // APPWIDGET_UPDATE me nakli id bhej sakti thi.
        // Asal-id filter rate-seema se PEHLE: pehle
        // seema kharch ho jati thi aur nakli spam ke
        // baad aaya asal pehla update 3 second ki
        // seema me kha jata tha. Nakli id ab seema
        // kharch hi nahi karti.
        val realIds = try {
            manager.getAppWidgetIds(
                ComponentName(context, JennaWidget::class.java)
            ).toSet()
        } catch (ignored: Throwable) {
            return
        }
        val safeIds = ids.filter { it in realIds }
            .distinct().take(32)
        if (safeIds.isEmpty()) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        synchronized(JennaWidget::class.java) {
            val unseen = safeIds.any { it !in seenIds }
            if (!unseen && nowMs - lastUpdateAt < 3_000L) {
                return
            }
            lastUpdateAt = nowMs
            // Hata diye gaye widget ke id yaad se saaf,
            // taaki wahi id dobara mile toh unseen rahe.
            seenIds.retainAll(realIds)
            seenIds.addAll(safeIds)
        }
        for (id in safeIds) {
            try {
                fun resId(name: String, type: String) =
                    context.resources.getIdentifier(
                        name, type, context.packageName
                    )
                val views = RemoteViews(
                    context.packageName,
                    resId("widget_jenna", "layout")
                )
                views.setOnClickPendingIntent(
                    resId("widget_chat", "id"),
                    chatIntent(context, 1, null)
                )
                views.setOnClickPendingIntent(
                    resId("widget_voice", "id"),
                    chatIntent(context, 2, ChatActivity.EXTRA_WAKE_LISTEN)
                )
                // Ek hi chat hai — teesra button Settings kholta
                // hai, mara hua "New chat" nahi.
                val settingsIntent = Intent(
                    context, SettingsActivity::class.java
                ).apply {
                    // SINGLE_TOP bina, standard Settings par
                    // CLEAR_TOP purani copy (unsaved badlav
                    // samet) mita kar nayi bana deta tha.
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                views.setOnClickPendingIntent(
                    resId("widget_new", "id"),
                    PendingIntent.getActivity(
                        context, 3, settingsIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or
                            PendingIntent.FLAG_IMMUTABLE
                    )
                )
                manager.updateAppWidget(id, views)
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun chatIntent(
        context: Context,
        requestCode: Int,
        extra: String?
    ): PendingIntent {
        val intent = Intent(context, JennaActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (extra != null) {
                putExtra(extra, true)
                // Widget PendingIntent process marne ke baad bhi
                // launcher ke paas rehta hai — token isliye
                // app-private prefs me pakka hai (har-process
                // wala hota toh awaaz button chup-chaap mar
                // jata). Nakli ACTION_VIEW + wake_listen koi
                // bhi app bhej sakti hai, token nahi jaanti.
                action = Intent.ACTION_VIEW
                ChatActivity.markInternal(context, this)
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }
}
