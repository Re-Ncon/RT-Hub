package com.rtwp.hub.engine

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Level { DEBUG, INFO, WARN, ERROR }

data class LogLine(val time: Long, val level: Level, val text: String) {
    fun format(): String {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(time))
        val p = when (level) { Level.DEBUG -> "D"; Level.INFO -> "I"; Level.WARN -> "W"; Level.ERROR -> "E" }
        return "$t $p $text"
    }
}

/** Кольцевой лог в памяти, его показывает экран приложения. */
object AppLog {
    private const val MAX = 400
    private val buf = ArrayDeque<LogLine>()
    private val _lines = MutableStateFlow<List<LogLine>>(emptyList())
    val lines: StateFlow<List<LogLine>> = _lines

    @Volatile var verbose = false
    /** Писать в logcat каждый DNS-запрос (для отладки). */
    @Volatile var traceDns = false

    fun d(msg: String) { if (verbose) add(Level.DEBUG, msg) else Log.d("RTWP", msg) }
    fun i(msg: String) = add(Level.INFO, msg)
    fun w(msg: String) = add(Level.WARN, msg)
    fun e(msg: String) = add(Level.ERROR, msg)

    fun clear() = synchronized(buf) { buf.clear(); _lines.value = emptyList() }

    private fun add(level: Level, msg: String) {
        Log.println(
            when (level) { Level.DEBUG -> Log.DEBUG; Level.INFO -> Log.INFO; Level.WARN -> Log.WARN; Level.ERROR -> Log.ERROR },
            "RTWP", msg
        )
        synchronized(buf) {
            buf.addLast(LogLine(System.currentTimeMillis(), level, msg))
            while (buf.size > MAX) buf.removeFirst()
            _lines.value = buf.toList()
        }
    }
}
