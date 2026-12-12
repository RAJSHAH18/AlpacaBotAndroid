package com.alpaca.bot

import android.content.Context
import java.io.PrintWriter
import java.io.StringWriter

object CrashGuard {
    private const val PREF = "alpaca_crash_guard"
    private const val KEY_TRACE = "last_crash_trace"
    private const val KEY_TIME = "last_crash_time"

    @Volatile private var installed = false

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val summary = "${throwable.javaClass.simpleName}: ${throwable.message}\n" +
                    sw.toString().lineSequence().take(12).joinToString("\n")
                appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_TRACE, summary)
                    .putLong(KEY_TIME, System.currentTimeMillis())
                    .commit()
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }

    fun consumeLastCrash(ctx: Context): String? {
        return try {
            val p = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val trace = p.getString(KEY_TRACE, null)
            if (!trace.isNullOrBlank()) {
                p.edit().remove(KEY_TRACE).remove(KEY_TIME).apply()
                trace
            } else null
        } catch (_: Exception) {
            null
        }
    }
}
