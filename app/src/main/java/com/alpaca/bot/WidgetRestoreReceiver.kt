package com.alpaca.bot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class WidgetRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!WidgetPrefs.isPinned(context)) return
        if (!FloatingControlOverlay.canDraw(context)) return
        try {
            val svc = Intent(context, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_KEEP_WIDGET_ALIVE
            }
            ContextCompat.startForegroundService(context, svc)
        } catch (_: Exception) {}
    }
}
