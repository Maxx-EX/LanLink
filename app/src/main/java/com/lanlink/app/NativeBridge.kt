package com.lanlink.app

import android.os.SystemClock
import android.util.Log

/**
 * 原生传输内核的 JNI 桥。
 *
 * 注意：onXxx 系列方法会被 C 层通过 JNI 直接调用（按方法名匹配），
 * 不要改名、不要加 @JvmStatic、不要混淆（见 proguard-rules.pro）。
 */
object NativeBridge {

    /** 原生库是否可用（不支持的 ABI 或库损坏时为 false，UI 会降级提示） */
    @Volatile
    var available: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("lanlink")
            // 在主线程完成回调注册，避免后续原生线程 FindClass 失败
            nativeInit()
            available = true
        } catch (t: Throwable) {
            available = false
        }
    }

    private external fun nativeInit()

    /** 启动接收服务 + 局域网发现，返回 0 表示成功，负值为错误码 */
    external fun nativeStart(port: Int, name: String, saveDir: String, uuid: String): Int

    /** 停止接收服务 */
    external fun nativeStop()

    /** 当前局域网 IPv4 地址，未联网返回空串 */
    external fun nativeLocalIp(): String

    /** 本机可用于跨网连接的地址列表，每行 "4|ip" 或 "6|ip" */
    external fun nativeLocalIps(): String

    /** 立即重播一轮发现广播（网络切换后调用，不必等 2 秒周期） */
    external fun nativeKick()

    /**
     * 发送文件。fileFd 由调用方通过 ParcelFileDescriptor.detachFd() 交出所有权，
     * 原生层负责关闭。返回 taskId。
     */
    external fun nativeSendFile(
        ip: String, port: Int, fileFd: Int, name: String, size: Long, taskId: Long,
        uuid: String
    ): Long

    /** 发送一段文本 */
    external fun nativeSendText(ip: String, port: Int, text: String, taskId: Long): Long

    /** 取消任务 */
    external fun nativeCancel(taskId: Long)

    /**
     * 列对方设备接收目录里的文件。
     * 返回每行 "文件名<TAB>大小<TAB>修改时间"；失败返回 "#ERR<TAB>原因"。
     */
    external fun nativeListDir(ip: String, port: Int): String?

    /**
     * 设置传输口令（空串/null = 关闭加密）。
     * 口令只在本机派生成密钥，不上网传输；两条连接密钥由双方 nonce 派生。
     * 返回 1 表示加密已开启，0 表示关闭。
     */
    external fun nativeSetKey(pass: String?): Int

    /**
     * 从对方设备拉一个文件到本机接收目录。
     * name 传**明文文件名**：base64 与（开启加密时的）加密都在 C 层做，
     * 这样文件名在链路上也是密文，本机和对方都不会因为编码问题对不上。
     * 返回 0 表示已在后台线程开始；进度/完成走 onProgress / onReceived。
     */
    external fun nativeFetchFile(ip: String, port: Int, name: String, taskId: Long): Int

    /** 就地模糊 ARGB_8888 像素，纯 C 实现，低版本系统也能用 */
    external fun nativeBlur(pixels: IntArray, w: Int, h: Int, radius: Int)

    // ---------------- native -> Kotlin ----------------

    fun onPeer(uuid: String, name: String, ip: String, port: Int) {
        LanBus.peerFound(Peer(uuid, name, ip, port))
    }

    fun onPeerLost(uuid: String) {
        LanBus.peerLost(uuid)
    }

    fun onServerState(running: Boolean, ip: String, port: Int, msg: String) {
        LanBus.server.value = ServerInfo(running, ip, port, msg)
    }

    fun onIncoming(id: Long, name: String, size: Long) {
        LanBus.upsertTask(
            Task(id = id, name = name, total = size, incoming = true, state = Task.RUNNING)
        )
    }

    fun onProgress(id: Long, done: Long, total: Long, speed: Long) {
        // 这个回调每秒会来好几次，一旦它变慢，接收端的收包节奏也会被拖住
        val t0 = SystemClock.elapsedRealtime()
        LanBus.progress(id, done, total, speed)
        val dt = SystemClock.elapsedRealtime() - t0
        if (dt > 50) Log.w("LanLink", "onProgress 耗时 ${dt}ms")
    }

    fun onReceived(id: Long, name: String, path: String, size: Long) {
        LanBus.taskFinished(id)
        LanBus.addReceived(ReceivedFile(name, path, size, System.currentTimeMillis()))
    }

    /** 原生层正在重连：告诉界面"在等网络"，别让它看起来像卡死 */
    fun onRetry(id: Long, attempt: Int, waitMs: Long) {
        val secs = (waitMs / 1000).coerceAtLeast(1)
        LanBus.taskRetrying(id, "网络中断，${secs}s 后重连（第 $attempt 次）…")
    }

    fun onError(id: Long, code: Int, msg: String) {
        // 断线不算失败：原生层会自动重连连上并从断点续传
        if (code == 1 && msg.contains("续传")) {
            LanBus.taskRetrying(id, "连接中断，正在自动续传…")
        } else {
            LanBus.taskFailed(id, msg)
        }
    }

    fun onText(id: Long, text: String) {
        LanBus.texts.value = (listOf(System.currentTimeMillis() to text) + LanBus.texts.value).take(50)
    }
}