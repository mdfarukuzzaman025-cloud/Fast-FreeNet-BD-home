package com.arbdnet.app.vpn

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Keeps evidence across app crashes (including native ones that Java cannot catch):
 * - every VPN log line is appended to session.log as it happens,
 * - uncaught Java exceptions are written to crash.txt,
 * - on the next start the previous exit reason (API 30+) and both files are shown in Logs.
 * Never stores passwords: only lines passed to logLine().
 */
object CrashReporter {
    @Volatile private var dir: File? = null
    @Volatile private var collected = false

    @Synchronized
    fun init(app: Context) {
        if (dir != null) return
        dir = app.filesDir
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                File(dir, "crash.txt").writeText(
                    "Java crash in thread ${t.name}:\n" + e.stackTraceToString().take(4000)
                )
            } catch (_: Throwable) { }
            prev?.uncaughtException(t, e)
        }
    }

    fun logLine(line: String) {
        try {
            dir?.let {
                val f = File(it, "session.log")
                // Keep the file small: when it passes 200 KB keep only the newest part.
                if (f.length() > 200_000) f.writeText(f.readText().takeLast(60_000))
                f.appendText(line + "\n")
            }
        } catch (_: Throwable) { }
    }

    /** Call once at app start. Returns text to show in Logs, or "" if nothing to report. */
    @Synchronized
    fun collectPrevious(app: Context): String {
        if (collected) return ""
        collected = true
        val d = dir ?: return ""
        val sb = StringBuilder()
        val crash = File(d, "crash.txt")
        if (crash.exists()) {
            sb.append(crash.readText()).append('\n')
            crash.delete()
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val info = am.getHistoricalProcessExitReasons(app.packageName, 0, 1).firstOrNull()
                if (info != null) {
                    sb.append("Previous process exit: ${reasonName(info.reason)} (status ${info.status}) ${info.description ?: ""}\n")
                    if (info.reason == 5) {
                        // Native crash: pull readable strings (abort message, library names) from the tombstone.
                        try {
                            val bytes = info.traceInputStream?.use { it.readBytes() }
                            if (bytes != null) {
                                val details = tombstoneStrings(bytes)
                                if (details.isNotBlank()) sb.append("Native crash details:\n").append(details).append('\n')
                            }
                        } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) { }
        }
        val session = File(d, "session.log")
        if (session.exists()) {
            val text = session.readText().takeLast(3000)
            if (text.isNotBlank()) sb.append("--- last session log ---\n").append(text)
            session.delete()
        }
        return sb.toString().trim()
    }

    private val KEYWORDS = listOf(
        "abort", "jni", "detected", "fatal", "hev", "tun2", "dnstt", "arbdnet", "/data/app",
        "onload", "findclass", "registernatives", "sigabrt", "sigsegv", "class", "method", "fdsan"
    )

    /** Extracts printable text runs from a tombstone and keeps the ones that look relevant. */
    private fun tombstoneStrings(bytes: ByteArray): String {
        val seen = LinkedHashSet<String>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.length >= 6) {
                val s = cur.toString()
                val low = s.lowercase()
                if (KEYWORDS.any { low.contains(it) }) seen.add(s.take(300))
            }
            cur.setLength(0)
        }
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) cur.append(c.toChar()) else flush()
        }
        flush()
        return seen.joinToString("\n").take(3000)
    }

    private fun reasonName(r: Int): String = when (r) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "JAVA_CRASH"
        5 -> "NATIVE_CRASH"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        else -> "REASON_$r"
    }
}
