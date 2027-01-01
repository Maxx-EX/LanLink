package com.lanlink.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/** 一个下载任务 */
data class DlTask(
    val id: Long,
    val url: String,
    val name: String,
    val total: Long = -1,
    val done: Long = 0,
    val state: Int = RUNNING,
    val speed: Long = 0,
    val msg: String? = null,
    /** 1 / 4 / 8 / 16，0 表示按文件大小自动选 */
    val threads: Int = 0,
    val dest: String? = null
) {
    companion object {
        const val RUNNING = 0
        const val DONE = 1
        const val FAILED = 2
        const val PAUSED = 3
    }
}

object DlBus {
    val tasks = MutableStateFlow<List<DlTask>>(emptyList())
    private val nextId = AtomicLong(System.currentTimeMillis() % 100000)

    fun newId(): Long = nextId.incrementAndGet()

    fun add(t: DlTask) {
        tasks.value = (listOf(t) + tasks.value).take(50)
    }

    fun update(id: Long, block: (DlTask) -> DlTask) {
        tasks.value = tasks.value.map { if (it.id == id) block(it) else it }
    }

    fun remove(id: Long) {
        tasks.value = tasks.value.filterNot { it.id == id }
    }

    fun clearFinished() {
        tasks.value = tasks.value.filter { it.state == DlTask.RUNNING || it.state == DlTask.PAUSED }
    }
}

/**
 * 内置下载器：HTTP Range 多线程分段下载，支持断点续传与线程数选择。
 * 独立于局域网传输，用来把网上的文件直接拉到本机。
 */
class DownloaderService : Service() {

    private val jobs = ConcurrentHashMap<Long, AtomicBoolean>()   // id -> 取消标记
    private val paused = ConcurrentHashMap<Long, AtomicBoolean>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Logs.install(this)
        createChannel()
        startForeground(NOTIF_ID, buildNotification(0, 0, 0))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "内置下载器", NotificationManager.IMPORTANCE_LOW)
                )
            }
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val id = intent.getLongExtra(EXTRA_ID, -1)
                jobs[id]?.set(true)
                DlBus.update(id) { it.copy(state = DlTask.FAILED, msg = "已取消", speed = 0) }
            }
            ACTION_PAUSE -> {
                val id = intent.getLongExtra(EXTRA_ID, -1)
                paused[id]?.set(true)
                DlBus.update(id) { it.copy(state = DlTask.PAUSED, speed = 0, msg = "已暂停") }
            }
            ACTION_START -> startDownload(
                intent.getStringExtra(EXTRA_URL) ?: "",
                intent.getStringExtra(EXTRA_NAME),
                intent.getIntExtra(EXTRA_THREADS, 0)
            )
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        jobs.values.forEach { it.set(true) }
        super.onDestroy()
    }

    // ---------------- 下载主体 ----------------

    private fun startDownload(url: String, name: String?, threads: Int) {
        val id = DlBus.newId()
        val show = name?.takeIf { it.isNotBlank() } ?: nameFromUrl(url)
        DlBus.add(DlTask(id = id, url = url, name = show, msg = "准备中…", threads = threads))
        Logs.i("dl", "开始下载 $url threads=$threads")

        val cancel = AtomicBoolean(false)
        val pause = AtomicBoolean(false)
        jobs[id] = cancel
        paused[id] = pause

        thread(name = "dl-$id") {
            try {
                runTask(id, url, show, threads, cancel, pause)
            } catch (t: Throwable) {
                Logs.e("dl", "下载失败 $url", t)
                if (pause.get()) {
                    DlBus.update(id) { it.copy(state = DlTask.PAUSED, msg = "已暂停，可继续") }
                } else {
                    DlBus.update(id) {
                        it.copy(state = DlTask.FAILED, msg = t.message ?: "下载失败", speed = 0)
                    }
                }
            } finally {
                jobs.remove(id)
                paused.remove(id)
            }
        }
    }

    private data class Meta(
        val url: String,
        val size: Long,
        val rangeOk: Boolean,
        val name: String
    )

    private fun probe(url: String, hint: String): Meta {
        var cur = url
        repeat(6) {
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-0")
                setRequestProperty("User-Agent", "LanLink/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("重定向地址为空")
                cur = if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                return@repeat
            }
            val len = conn.getHeaderField("Content-Range")
                ?.substringAfterLast('/', "")
                ?.toLongOrNull()
                ?: conn.contentLengthLong
            val rangeOk = code == 206 && len > 0
            val disp = conn.getHeaderField("Content-Disposition")
            var nm = hint
            if (nm.isBlank() || nm == "download.bin") {
                nm = Regex("filename\\*?=(?:UTF-8''|\")?([^\";]+)", RegexOption.IGNORE_CASE)
                    .find(disp ?: "")?.groupValues?.get(1)?.let {
                        try {
                            java.net.URLDecoder.decode(it.trim(), "UTF-8")
                        } catch (_: Throwable) {
                            it.trim()
                        }
                    } ?: nameFromUrl(cur)
            }
            conn.disconnect()
            return Meta(cur, if (len > 0) len else -1, rangeOk, nm)
        }
        throw IllegalStateException("重定向次数过多")
    }

    private fun nameFromUrl(url: String): String {
        val seg = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        return if (seg.isBlank() || !seg.contains('.')) "download-${System.currentTimeMillis() % 10000}.bin" else seg
    }

    private fun runTask(
        id: Long,
        url: String,
        hintName: String,
        threadsWanted: Int,
        cancel: AtomicBoolean,
        pause: AtomicBoolean
    ) {
        val meta = probe(url, hintName)
        val dir = TransferService.saveDir(this)
        var name = meta.name
        var target = File(dir, name)
        var n = 1
        while (target.exists()) {
            if (pause.get() || cancel.get()) return
            target = File(dir, "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.', "bin")}")
            n++
        }
        val part = File(dir, target.name + ".dlpart")
        val metaFile = File(dir, target.name + ".dltask")

        val total = meta.size
        val useThreads = pickThreads(threadsWanted, total, meta.rangeOk)
        DlBus.update(id) {
            it.copy(name = target.name, total = total, threads = useThreads, msg = "${useThreads} 线程")
        }
        Logs.i("dl", "探测：size=$total range=${meta.rangeOk} 线程=$useThreads -> ${target.name}")

        val raf = RandomAccessFile(part, "rw")
        // 续传：sidecar 里记着每个分段已写到的位置
        val offsets = loadOffsets(metaFile, useThreads, total)
        val done = AtomicLong(offsets.sum())

        fun saveMeta() {
            try {
                metaFile.writeText(offsets.joinToString(","))
            } catch (_: Throwable) {
            }
        }

        try {
            if (total > 0) raf.setLength(total)

            if (useThreads <= 1 || total <= 0 || !meta.rangeOk) {
                // 单连接流式（不支持 Range 的服务器只能这样）
                downloadSingle(meta.url, raf, total, id, cancel, pause, done, offsets, 0) { saveMeta() }
            } else {
                val segLen = total / useThreads
                val ths = (0 until useThreads).map { i ->
                    val start = i * segLen
                    val end = if (i == useThreads - 1) total - 1 else start + segLen - 1
                    thread(name = "dl-$id-$i") {
                        downloadRange(meta.url, raf, start, end, id, cancel, pause, done, offsets, i) { saveMeta() }
                    }
                }
                ths.forEach {
                    while (it.isAlive) {
                        if (cancel.get() || pause.get()) break
                        it.join(500)
                    }
                }
                if (pause.get() || cancel.get()) {
                    saveMeta()
                    return
                }
                ths.forEach { it.join() }
            }
            if (cancel.get()) throw InterruptedException("已取消")
            if (pause.get()) return

            val realLen = part.length()
            if (total > 0 && realLen != total) throw IllegalStateException("大小不符：期望 $total，实际 $realLen")

            part.renameTo(target)
            metaFile.delete()
            DlBus.update(id) { it.copy(state = DlTask.DONE, done = realLen, total = realLen, speed = 0, msg = null, dest = target.absolutePath) }
            Logs.i("dl", "完成 ${target.name} ($realLen)")
            LanBus.setReceived(
                (LanBus.received.value + ReceivedFile(target.name, target.absolutePath, realLen, System.currentTimeMillis()))
                    .sortedByDescending { it.time }
            )
        } finally {
            try {
                raf.close()
            } catch (_: Throwable) {
            }
            if (DlBus.tasks.value.firstOrNull { it.id == id }?.state != DlTask.DONE) saveMeta()
        }
    }

    private fun pickThreads(wanted: Int, total: Long, rangeOk: Boolean): Int {
        if (!rangeOk || total <= 0) return 1
        if (wanted > 0) return wanted.coerceIn(1, 16)
        return when {
            total < 2L * 1024 * 1024 -> 1
            total < 16L * 1024 * 1024 -> 4
            total < 256L * 1024 * 1024 -> 8
            else -> 16
        }
    }

    private fun loadOffsets(f: File, threads: Int, total: Long): LongArray {
        val out = LongArray(threads)
        if (f.exists()) {
            try {
                val parts = f.readText().split(",")
                if (parts.size == threads) {
                    for (i in parts.indices) out[i] = max(0L, parts[i].toLongOrNull() ?: 0L)
                    return out
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun downloadSingle(
        url: String,
        raf: RandomAccessFile,
        total: Long,
        id: Long,
        cancel: AtomicBoolean,
        pause: AtomicBoolean,
        done: AtomicLong,
        offsets: LongArray,
        idx: Int,
        onTick: () -> Unit
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LanLink/${BuildConfig.VERSION_NAME}")
        }
        var lastTick = 0L
        var lastBytes = 0L
        try {
            val input = conn.inputStream
            val buf = ByteArray(128 * 1024)
            var pos = offsets[idx]
            raf.seek(pos)
            val start = System.currentTimeMillis()
            while (true) {
                if (cancel.get() || pause.get()) break
                val n = input.read(buf)
                if (n <= 0) break
                raf.seek(pos)
                raf.write(buf, 0, n)
                pos += n
                offsets[idx] = pos
                done.addAndGet(n.toLong())
                val now = System.currentTimeMillis()
                if (now - lastTick > 600) {
                    val speed = (done.get() - lastBytes) * 1000 / max(1, now - lastTick)
                    lastBytes = done.get()
                    lastTick = now
                    DlBus.update(id) { it.copy(done = done.get(), speed = speed) }
                    startForeground(NOTIF_ID, buildNotification(0, done.get(), total))
                    onTick()
                }
            }
            if (!cancel.get() && !pause.get() && total > 0 && done.get() < total) {
                throw IllegalStateException("连接提前结束（${done.get()}/$total）")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadRange(
        url: String,
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        id: Long,
        cancel: AtomicBoolean,
        pause: AtomicBoolean,
        done: AtomicLong,
        offsets: LongArray,
        idx: Int,
        onTick: () -> Unit
    ) {
        var from = start + offsets[idx]
        if (from > end) return
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LanLink/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Range", "bytes=$from-$end")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code != 206) throw IllegalStateException("服务器不回 Range（HTTP $code）")
            val input = conn.inputStream
            val buf = ByteArray(128 * 1024)
            var pos = from
            var lastReport = 0L
            while (true) {
                if (cancel.get() || pause.get()) break
                val n = input.read(buf)
                if (n <= 0) break
                if (pos + n > end + 1) break
                synchronized(raf) {
                    raf.seek(pos)
                    raf.write(buf, 0, n)
                }
                pos += n
                offsets[idx] = pos - start
                done.addAndGet(n.toLong())
                val now = System.currentTimeMillis()
                if (now - lastReport > 600) {
                    lastReport = now
                    val d = done.get()
                    DlBus.update(id) { it.copy(done = d, speed = 0) }
                    onTick()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun buildNotification(progress: Int, done: Long, total: Long): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val text = if (total > 0) "${fmt(done)} / ${fmt(total)}" else fmt(done)
        return builder
            .setContentTitle("LanLink 下载中")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(100, progress, total <= 0)
            .build()
    }

    private fun fmt(v: Long): String = when {
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> String.format("%.1f KB", v / 1024.0)
        v < 1024L * 1024 * 1024 -> String.format("%.1f MB", v / 1048576.0)
        else -> String.format("%.2f GB", v / 1073741824.0)
    }

    companion object {
        const val NOTIF_ID = 0x11A2
        const val CHANNEL = "lanlink_download"
        const val ACTION_START = "com.lanlink.app.DL_START"
        const val ACTION_CANCEL = "com.lanlink.app.DL_CANCEL"
        const val ACTION_PAUSE = "com.lanlink.app.DL_PAUSE"
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_ID = "id"

        fun start(ctx: Context, url: String, name: String?, threads: Int) {
            val i = Intent(ctx, DownloaderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_NAME, name ?: "")
                putExtra(EXTRA_THREADS, threads)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context, id: Long) = send(ctx, ACTION_CANCEL, id)
        fun pause(ctx: Context, id: Long) = send(ctx, ACTION_PAUSE, id)

        private fun send(ctx: Context, action: String, id: Long) {
            try {
                val i = Intent(ctx, DownloaderService::class.java).apply {
                    this.action = action
                    putExtra(EXTRA_ID, id)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                Logs.e("dl", "发送下载指令失败", t)
            }
        }
    }
}
