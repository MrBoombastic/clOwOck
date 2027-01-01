package com.mrboombastic.buwudzik.utils

import android.util.Log
import com.mrboombastic.buwudzik.BuildConfig

object AppLogger {
    // ---- In-app log: every line is kept (all levels, also in release builds) ----
    private const val MAX_LINES = 3000
    private const val MAX_FILE = 400_000L
    private val lines = java.util.concurrent.ConcurrentLinkedDeque<String>()
    @Volatile private var file: java.io.File? = null
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val stamp = java.text.SimpleDateFormat("dd.MM HH:mm:ss.SSS", java.util.Locale.US)

    /** Call once at start: loads the saved log so it survives app restarts. */
    fun init(context: android.content.Context) {
        if (file != null) return
        val f = java.io.File(context.filesDir, "app-log.txt")
        file = f
        io.execute {
            try {
                if (f.exists()) f.readLines().takeLast(MAX_LINES).forEach { lines.add(it) }
            } catch (_: Exception) {}
            record("I", "App", "--- app started, version ${BuildConfig.VERSION_NAME} ---")
        }
    }

    private fun record(level: String, tag: String, msg: String, tr: Throwable? = null) {
        val line = synchronized(stamp) { stamp.format(java.util.Date()) } + " $level $tag: $msg" +
            (tr?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: "")
        lines.add(line)
        while (lines.size > MAX_LINES) lines.pollFirst()
        val f = file ?: return
        io.execute {
            try {
                if (f.length() > MAX_FILE) f.writeText(lines.joinToString("\n", postfix = "\n"))
                else f.appendText(line + "\n")
            } catch (_: Exception) {}
        }
    }

    /** The last [count] lines, oldest first. */
    fun tail(count: Int = MAX_LINES): List<String> = lines.toList().takeLast(count)

    fun clear() {
        lines.clear()
        val f = file ?: return
        io.execute { try { f.writeText("") } catch (_: Exception) {} }
    }

    fun d(tag: String, msg: String) {
        record("D", tag, msg)
        if (BuildConfig.DEBUG) {
            Log.d(tag, "${getCallerInfo()}$msg")
        }
    }

    fun d(tag: String, msg: String, tr: Throwable) {
        record("D", tag, msg, tr)
        if (BuildConfig.DEBUG) {
            Log.d(tag, "${getCallerInfo()}$msg", tr)
        }
    }

    fun v(tag: String, msg: String) {
        record("V", tag, msg)
        if (BuildConfig.DEBUG) {
            Log.v(tag, "${getCallerInfo()}$msg")
        }
    }

    fun v(tag: String, msg: String, tr: Throwable) {
        record("V", tag, msg, tr)
        if (BuildConfig.DEBUG) {
            Log.v(tag, "${getCallerInfo()}$msg", tr)
        }
    }

    fun i(tag: String, msg: String) {
        record("I", tag, msg)
        Log.i(tag, msg)
    }

    fun i(tag: String, msg: String, tr: Throwable) {
        record("I", tag, msg, tr)
        Log.i(tag, msg, tr)
    }

    fun w(tag: String, msg: String) {
        record("W", tag, msg)
        Log.w(tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable) {
        record("W", tag, msg, tr)
        Log.w(tag, msg, tr)
    }

    fun e(tag: String, msg: String) {
        record("E", tag, msg)
        Log.e(tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable) {
        record("E", tag, msg, tr)
        Log.e(tag, msg, tr)
    }

    private fun getCallerInfo(): String {
        // Optimize: throwable stack trace is usually faster than thread stack trace on Android
        val stackTrace = Throwable().stackTrace
        // Find the first frame that is neither an AppLogger call nor an internal VM call
        val caller = stackTrace.firstOrNull { element ->
            val className = element.className
            className != AppLogger::class.java.name &&
                    className != "java.lang.Thread" &&
                    className != "dalvik.system.VMStack"
        }
        return if (caller != null) "* (${caller.fileName}:${caller.lineNumber}) " else ""
    }
}
