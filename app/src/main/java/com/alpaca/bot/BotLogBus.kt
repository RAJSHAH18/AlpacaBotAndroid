package com.alpaca.bot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BotLogBus {
    private const val MAX_LINES = 260
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_LINES + 10)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _status = MutableStateFlow("IDLE (No overlay — WePlay UI untouched)")
    val status: StateFlow<String> = _status

    private val _logs = MutableStateFlow("Ready. Enter UID & Secret, tap START ENGINE, then open WePlay.")
    val logs: StateFlow<String> = _logs

    fun setRunning(value: Boolean) {
        _running.value = value
    }

    fun setStatus(text: String) {
        _status.value = text
    }

    fun log(msg: String) {
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val line = "[$ts] $msg"
        synchronized(lock) {
            if (ring.size >= MAX_LINES) ring.removeFirst()
            ring.addLast(line)
            _logs.value = ring.joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _logs.value = ""
        }
    }
}
