package com.alpaca.bot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MatchProgress(
    val stageBadge: String = "READY",
    val headline: String = "Ready to Launch",
    val detail: String = "Tap Launch or open the Floating Widget over WePlay",
    val clearedBlocks: Int = 0,
    val totalBlocks: Int = 0,
    val percent: Int = 0,
    val isCompleted: Boolean = false,
    val sessionWins: Int = 0,
    val planStatus: String = "",     // "FULL", "PARTIAL", or ""
    val plannedBlocks: Int = 0,
    val planProfile: String = ""
)

object BotLogBus {
    private const val MAX_LINES = 100
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_LINES + 5)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _status = MutableStateFlow("Ready")
    val status: StateFlow<String> = _status

    private val _progress = MutableStateFlow(MatchProgress())
    val progress: StateFlow<MatchProgress> = _progress

    private val _logs = MutableStateFlow("Ready. Tap Launch or open the Floating Widget over WePlay.")
    val logs: StateFlow<String> = _logs

    fun setRunning(value: Boolean) {
        _running.value = value
    }

    fun setStatus(text: String) {
        _status.value = text
    }

    fun updateProgress(
        stageBadge: String,
        headline: String,
        detail: String,
        clearedBlocks: Int = 0,
        totalBlocks: Int = 0,
        percent: Int? = null,
        isCompleted: Boolean = false,
        sessionWins: Int? = null,
        planStatus: String? = null,
        plannedBlocks: Int? = null,
        planProfile: String? = null
    ) {
        val cur = _progress.value
        val pct = percent ?: if (totalBlocks > 0) {
            ((clearedBlocks * 100) / totalBlocks).coerceIn(0, 100)
        } else {
            0
        }
        val keepPlan = stageBadge == "STAGE 2" || stageBadge == "FINISHING" || stageBadge == "COMPLETE"
        val effPlanStatus = planStatus ?: if (keepPlan) cur.planStatus else ""
        val effPlannedBlocks = plannedBlocks ?: if (keepPlan) cur.plannedBlocks else 0
        val effPlanProfile = planProfile ?: if (keepPlan) cur.planProfile else ""

        _progress.value = MatchProgress(
            stageBadge = stageBadge,
            headline = headline,
            detail = detail,
            clearedBlocks = clearedBlocks,
            totalBlocks = totalBlocks,
            percent = pct,
            isCompleted = isCompleted,
            sessionWins = sessionWins ?: cur.sessionWins,
            planStatus = effPlanStatus,
            plannedBlocks = effPlannedBlocks,
            planProfile = effPlanProfile
        )
    }

    fun incrementSessionWins(): Int {
        val next = _progress.value.sessionWins + 1
        _progress.value = _progress.value.copy(sessionWins = next)
        return next
    }

    fun log(msg: String) {
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val line = "$ts  •  $msg"
        synchronized(lock) {
            if (ring.size >= MAX_LINES) ring.removeFirst()
            ring.addLast(line)
            _logs.value = ring.joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _logs.value = "Telemetry cleared. Ready for next match."
        }
    }
}
