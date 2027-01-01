package com.lanlink.app

import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量日志：内存环形缓冲 + 落盘文件，崩溃时把堆栈也记下来。
 * 用户反馈问题时可以直接在「诊断日志」里看，或者分享出来。
 */
object Logs {

    private const val MAX_MEM = 400
    private const val MAX_FILE = 1024 * 1024L

    private val mem = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile
    private var file: File? = null
    @Volatile
    private var installed = false
    @Volatile
    var lastCrash: String? = null

    fun install(ctx: Context) {
        val f = File(ctx.filesDir, "logs").apply { if (!exists()) mkdirs() }
        file = File(f, "lanlink.log")
        if (installed) return
        installed = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                add("crash", "E", "未捕获异常 in ${t.name}: ${e.javaClass.simpleName}: ${e.message}", e)
                lastCrash = mem.lastOrNull()
            } catch (_: Throwable) {
            }
            try {
                prev?.uncaughtException(t, e)
            } catch (_: Throwable) {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    @Synchronized
    fun add(tag: String, level: String, msg: String, t: Throwable? = null) {
        val line = StringBuilder()
            .append(fmt.format(Date()))
            .append(' ').append(level)
            .append(' ').append(tag)
            .append(": ").append(msg)
        if (t != null) {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            line.append('\n').append(sw.toString())
        }
        val text = line.toString()
        mem.addLast(text)
        while (mem.size > MAX_MEM) mem.removeFirst()
        write(text)
    }

    fun i(tag: String, msg: String) = add(tag, "I", msg)
    fun w(tag: String, msg: String, t: Throwable? = null) = add(tag, "W", msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = add(tag, "E", msg, t)

    private fun write(text: String) {
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_FILE) {
                val old = File(f.parentFile, "lanlink.1.log")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            f.appendText(text + "\n")
        } catch (_: Throwable) {
        }
    }

    fun dump(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("LanLink ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}\n")
        sb.append("---- 本机日志 ----\n")
        lastCrash?.let { sb.append("上次崩溃：\n").append(it).append("\n") }
        val f = file
        if (f != null && f.exists()) {
            val tail = try {
                readTail(f, 120_000)
            } catch (_: Throwable) {
                ""
            }
            sb.append(tail)
        } else {
            sb.append("（还没有日志文件）")
        }
        return sb.toString()
    }

    private fun readTail(f: File, max: Int): String {
        val len = f.length()
        val start = if (len > max) len - max else 0L
        val raf = java.io.RandomAccessFile(f, "r")
        try {
            raf.seek(start)
            val bytes = ByteArray((len - start).toInt())
            raf.readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        } finally {
            try {
                raf.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** 把日志文件分享出去 */
    fun share(ctx: Context, text: String) {
        try {
            val f = File(ctx.cacheDir, "lanlink-log.txt")
            f.writeText(text)
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(
                Intent.createChooser(send, "分享日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {
        }
    }
}
