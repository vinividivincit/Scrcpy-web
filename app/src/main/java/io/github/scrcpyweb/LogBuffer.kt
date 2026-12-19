package io.github.scrcpyweb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object LogBuffer {
    private const val MAX_LINES = 200
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _logs = MutableStateFlow("")
    val logs: StateFlow<String> = _logs.asStateFlow()

    fun log(message: String) {
        runCatching { android.util.Log.i("ScrcpyWeb", message) }
        val stamp = synchronized(lock) {
            val formatted = "${timeFormat.format(Date())}  $message"
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(formatted)
            lines.joinToString("\n")
        }
        _logs.value = stamp
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
        }
        _logs.value = ""
    }
}
