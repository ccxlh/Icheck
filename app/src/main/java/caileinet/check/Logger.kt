package caileinet.check

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 监控器自身运行日志（区别于被监控应用的采集数据）：
 * files/logs/session-*.log，同步追加写，进程被杀也不丢；
 * 单文件 1MB 滚动，最多保留 10 份；界面「复制运行日志」合并复制到剪贴板。
 * 与 PhoneAudioLink 的 Logger 同源。
 */
object Logger {

    private const val TAG = "Icheck"
    private const val DIR = "logs"
    private const val MAX_FILE_BYTES = 1L * 1024 * 1024
    private const val MAX_FILES = 10
    private val lock = Any()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private var file: File? = null

    private fun logDir(ctx: Context): File = File(ctx.filesDir, DIR).apply {
        if (!exists()) mkdirs()
    }

    private var appCtx: Context? = null

    fun init(ctx: Context) {
        synchronized(lock) {
            appCtx = ctx.applicationContext
            if (file != null) return
            newFileLocked(ctx)
        }
    }

    private fun newFileLocked(ctx: Context) {
        val dir = logDir(ctx)
        val base = "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        var f = File(dir, "$base.log")
        var index = 2
        while (f.exists()) {
            f = File(dir, "$base-$index.log")
            index++
        }
        file = f
        try {
            f.writeText("")
        } catch (e: Exception) {
            Log.w(TAG, "日志文件创建失败", e)
        }
        pruneLocked(dir)
    }

    private fun pruneLocked(dir: File) {
        try {
            val cur = file
            val files = dir.listFiles { x -> x.isFile && x.name.startsWith("session-") && x.name.endsWith(".log") }
                ?.sortedBy { it.name } ?: return
            var excess = files.size - MAX_FILES
            for (f in files) {
                if (excess <= 0) break
                if (cur != null && f.absolutePath == cur.absolutePath) continue
                if (f.delete()) excess--
            }
        } catch (_: Exception) {
        }
    }

    fun i(tag: String, message: String) {
        Log.i(TAG, "[$tag] $message")
        append("I", tag, message)
    }

    fun w(tag: String, message: String) {
        Log.w(TAG, "[$tag] $message")
        append("W", tag, message)
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        Log.e(TAG, "[$tag] $message", tr)
        append("E", tag, message + (tr?.let { " | " + it.javaClass.simpleName + ": " + it.message } ?: ""))
    }

    private fun append(level: String, tag: String, message: String) {
        synchronized(lock) {
            val f = file ?: return
            try {
                f.appendText("${stamp.format(Date())} $level [$tag] $message\n")
                if (f.length() >= MAX_FILE_BYTES) {
                    val ctx = appCtx ?: return
                    newFileLocked(ctx)
                }
            } catch (_: Exception) {
            }
        }
    }

    /** 返回 文件数、字符数、合并文本（按文件名排序，带文件名分隔） */
    fun readAllSessions(ctx: Context): Triple<Int, Int, String> {
        synchronized(lock) {
            val files = logDir(ctx)
                .listFiles { f -> f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log") }
                ?.sortedBy { it.name } ?: emptyList()
            val sb = StringBuilder()
            var used = 0
            for (f in files) {
                val text = try {
                    f.readText()
                } catch (_: Exception) {
                    ""
                }
                if (text.isBlank()) continue
                used++
                sb.append("=== ").append(f.name).append(" ===\n").append(text).append('\n')
            }
            return Triple(used, sb.length, sb.toString())
        }
    }

    fun path(): String = file?.absolutePath ?: ""
}