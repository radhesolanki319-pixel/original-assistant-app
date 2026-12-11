package com.radhe.assistant.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Home screen widget — ek tap me Chat, awaaz, ya nayi chat.
 * Koi bhaari kaam nahi; sirf ChatActivity khulta hai, agent
 * wahi lazy banta hai. Har raasta Throwable jaal me.
 */
class JennaWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        for (id in ids) {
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
                views.setOnClickPendingIntent(
                    resId("widget_new", "id"),
                    chatIntent(context, 3, ChatActivity.EXTRA_NEW_CHAT)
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
        val intent = Intent(context, ChatActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (extra != null) putExtra(extra, true)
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
