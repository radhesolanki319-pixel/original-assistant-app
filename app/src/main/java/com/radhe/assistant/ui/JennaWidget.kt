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
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        // Sabse pehle sasti jaanch: id ki ginati aur
        // rate-seema IPC/filter se pehle — nakli spam
        // main thread par getAppWidgetIds IPC aur
        // hazaaron id ka filter bhi na karwaye.
        if (ids.size > 64) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        synchronized(JennaWidget::class.java) {
            if (nowMs - lastUpdateAt < 3_000L) return
            lastUpdateAt = nowMs
        }
        // Receiver exported hai: koi bhi app nakli
        // APPWIDGET_UPDATE me nakli id bhej sakti thi.
        // Sirf asal lage widget id chalenge, woh bhi
        // seema-band.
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
