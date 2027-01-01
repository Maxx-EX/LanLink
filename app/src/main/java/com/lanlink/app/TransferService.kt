package com.lanlink.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * 前台服务：持有原生接收内核与 UDP 发现线程，保证锁屏/切后台仍可接收。
 */
class TransferService : Service() {

    companion object {
        const val ACTION_START = "com.lanlink.app.action.START"
        const val ACTION_STOP = "com.lanlink.app.action.STOP"
        private const val CHANNEL_ID = "lanlink_transfer"
        private const val NOTIF_ID = 1001
        const val PORT = 8988
        const val PREFS = "lanlink"
        const val KEY_ENABLED = "service_enabled"
        const val KEY_NAME = "device_name"
        const val KEY_UUID = "device_uuid"

        fun start(ctx: Context) {
            val i = Intent(ctx, TransferService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TransferService::class.java))
        }

        fun saveDir(ctx: Context): File {
            val base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(ctx.filesDir, "downloads")
            return File(base, "LanLink").apply { if (!exists()) mkdirs() }
        }

        fun deviceName(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return p.getString(KEY_NAME, null) ?: defaultName()
        }

        fun defaultName(): String {
            val model = Build.MODEL ?: "Android"
            return model.trim().ifEmpty { "Android 设备" }.take(24)
        }

        fun uuid(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var id = p.getString(KEY_UUID, null)
            if (id.isNullOrEmpty()) {
                id = UUID.randomUUID().toString().replace("-", "")
                p.edit().putString(KEY_UUID, id).apply()
            }
            return id
        }
    }

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var running = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNotifAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("正在启动接收服务…"))
        acquireMulticastLock()
        scanExistingFilesAsync()

        // 接收服务开着就一直占着 Wi-Fi 高性能锁：否则对端连进来的瞬间可能撞上 Wi-Fi 休眠，
        // 表现为"对方显示连上了就是收不到数据"。真正传输时再额外加 CPU 锁。
        acquireWifiLockOnly()
        scope.launch {
            LanBus.busy.collect { on -> if (on) acquireCpuLock() else releaseCpuLock() }
        }

        // 通知栏显示实时进度（限流 1 秒一次，避免刷屏）
        scope.launch {
            LanBus.tasks.collect { list ->
                val now = System.currentTimeMillis()
                if (now - lastNotifAt < 1000) return@collect
                lastNotifAt = now
                val active = list.filter { it.state == Task.RUNNING }
                if (active.isEmpty()) {
                    // 传完之后恢复常驻文案，别停在最后一条进度上
                    if (running) {
                        val ip = LanBus.server.value.ip.ifEmpty { "本机" }
                        notify(buildNotification("接收服务已开启 · $ip:$PORT"))
                    }
                    return@collect
                }
                val speed = active.sumOf { it.speed }
                val text = if (active.size == 1) {
                    val t = active[0]
                    "${if (t.incoming) "接收" else "发送"} ${t.name} · ${t.progress}%" +
                        if (speed > 0) " · ${formatSpeed(speed)}" else ""
                } else {
                    "${active.size} 项传输中" + if (speed > 0) " · ${formatSpeed(speed)}" else ""
                }
                notify(buildNotification(text))
            }
        }

        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // 系统重建服务（进程被杀后）：用户已关掉接收就别偷偷开回来
            val enabled = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)
            if (!enabled) {
                stopSelf()
                return START_NOT_STICKY
            }
            startServer()
            return START_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                stopServer()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> startServer()
        }
        return START_STICKY
    }

    private fun startServer() {
        if (running) return
        if (!NativeBridge.available) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
            LanBus.server.value = ServerInfo(false, "", PORT, "原生库不可用")
            notify(buildNotification("设备架构不受支持，无法启动"))
            stopSelf()
            return
        }
        val name = deviceName(this)
        val dir = saveDir(this)
        dir.mkdirs()
        /* 口令要在 nativeStart 之前下发：进程可能由 Service 先起来，Activity 还没创建 */
        try {
            val pass = getSharedPreferences("lanlink_app", MODE_PRIVATE)
                .getString("crypt_pass", "") ?: ""
            NativeBridge.nativeSetKey(pass.ifEmpty { null })
        } catch (_: Throwable) {
        }
        val rc = try {
            NativeBridge.nativeStart(PORT, name, dir.absolutePath, uuid(this))
        } catch (t: Throwable) {
            -99
        }
        if (rc == 0) {
            running = true
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, true).apply()
            val ip = NativeBridge.nativeLocalIp().ifEmpty { "0.0.0.0" }
            notify(buildNotification("接收服务已开启 · $ip:$PORT"))
        } else {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
            LanBus.server.value = ServerInfo(false, "", PORT, "启动失败 rc=$rc")
            notify(buildNotification("接收服务启动失败（端口可能被占用），点按重试"))
            stopSelf()
        }
    }

    private fun stopServer() {
        if (running) {
            try {
                NativeBridge.nativeStop()
            } catch (_: Throwable) {
            }
            running = false
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("lanlink").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.release()
        } catch (_: Throwable) {
        }
        multicastLock = null
    }

    /** 网络切换（换 Wi-Fi / 开热点 / 移动数据）后立刻补播一轮发现包并刷新地址 */
    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!running) return
                    try {
                        NativeBridge.nativeKick()
                    } catch (_: Throwable) {
                    }
                    val ip = try {
                        NativeBridge.nativeLocalIp()
                    } catch (_: Throwable) {
                        ""
                    }
                    LanBus.server.value = ServerInfo(true, ip, PORT, "ok")
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (_: Throwable) {
            netCallback = null
        }
    }

    private fun scanExistingFilesAsync() {
        val dir = saveDir(this)
        Thread({
            // 清理 24 小时没动过的半截文件；正在续传的分片 mtime 会不断更新，不会被误删
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { f ->
                val stale = f.isFile &&
                    (f.name.startsWith(".llpart_") || f.name.endsWith(".part")) &&
                    now - f.lastModified() > 24 * 3600_000L
                if (stale) f.delete()
            }
            val files = dir.listFiles() ?: return@Thread
            val list = files
                .filter { it.isFile && !it.name.startsWith(".llpart_") && !it.name.endsWith(".part") }
                .map { ReceivedFile(it.name, it.absolutePath, it.length(), it.lastModified()) }
            LanBus.setReceived(list)
        }, "lanlink-scan").start()
    }

    private fun acquireWifiLock() {
        acquireCpuLock()
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "lanlink:transfer").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.release()
        } catch (_: Throwable) {
        }
        wifiLock = null
        releaseCpuLock()
    }

    /** 只占 Wi-Fi 锁，不动 CPU（服务常驻时用） */
    private fun acquireWifiLockOnly() {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "lanlink:service").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    /** 传输期间 CPU 不进深度休眠：部分机型休眠会挂起网络栈，表现为"过一会儿就断" */
    private fun acquireCpuLock() {
        if (cpuLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                ?: return
            cpuLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK, "lanlink:cpu"
            ).apply {
                setReferenceCounted(false)
                acquire(3 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseCpuLock() {
        try {
            cpuLock?.release()
        } catch (_: Throwable) {
        }
        cpuLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID, "局域网接收服务", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持后台接收文件与局域网广播"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TransferService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle("LanLink")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "停止接收", stop)
            .build()
    }

    private fun notify(n: Notification) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, n)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        netCallback?.let {
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        netCallback = null
        stopServer()
        releaseWifiLock()
        scope.cancel()
        super.onDestroy()
    }
}