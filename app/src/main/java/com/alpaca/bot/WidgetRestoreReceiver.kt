package com.alpaca.bot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class WidgetRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val hasActiveMatch = MatchCheckpointPrefs.loadFresh(context) != null
        val wasRunning = MatchCheckpointPrefs.wasEngineRunning(context)
        val widgetPinned = WidgetPrefs.isPinned(context) && FloatingControlOverlay.canDraw(context)
        if (!hasActiveMatch && !wasRunning && !widgetPinned) return
        try {
            val actionName = if (hasActiveMatch || wasRunning) {
                BotForegroundService.ACTION_RESUME_OR_KEEP_ALIVE
            } else {
                BotForegroundService.ACTION_KEEP_WIDGET_ALIVE
            }
            val svc = Intent(context, BotForegroundService::class.java).apply {
                action = actionName
            }
            ContextCompat.startForegroundService(context, svc)
        } catch (_: Exception) {}
    }
}
