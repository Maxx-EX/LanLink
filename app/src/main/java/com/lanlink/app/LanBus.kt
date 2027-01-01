package com.lanlink.app

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * 设备。remote=true 表示用户手动添加的跨网设备（不经 UDP 发现）。
 */
data class Peer(
    val uuid: String,
    val name: String,
    val ip: String,
    val port: Int,
    val remote: Boolean = false
)

/** 一次接收/发送任务 */
data class Task(
    val id: Long,
    val name: String,
    val total: Long,
    val incoming: Boolean,
    val done: Long = 0L,
    val speed: Long = 0L,
    val state: Int = RUNNING,
    val message: String? = null
) {
    companion object {
        const val RUNNING = 0
        const val DONE = 1
        const val FAILED = 2
    }

    val progress: Int
        get() = when {
            total <= 0L -> 0
            done >= total -> 100
            else -> ((done * 100) / total).toInt().coerceIn(0, 100)
        }
}

/** 已接收文件 */
data class ReceivedFile(val name: String, val path: String, val size: Long, val time: Long)

/** 接收服务状态 */
data class ServerInfo(
    val running: Boolean = false,
    val ip: String = "",
    val port: Int = 0,
    val message: String = ""
)

/**
 * 全局状态总线：原生线程、Service、Activity 三方共享。
 * 所有更新都在同步块内完成，保证列表一致性。
 */
object LanBus {

    private val lock = Any()
    private val uid = AtomicLong(1_000_000L)

    val peers = MutableStateFlow<List<Peer>>(emptyList())
    val tasks = MutableStateFlow<List<Task>>(emptyList())
    val received = MutableStateFlow<List<ReceivedFile>>(emptyList())
    val texts = MutableStateFlow<List<Pair<Long, String>>>(emptyList())
    val server = MutableStateFlow(ServerInfo())

    /** 是否有传输在进行：用于按需持有 Wi-Fi 高性能锁，避免空转耗电 */
    val busy = MutableStateFlow(false)

    private fun publish(list: List<Task>) {
        tasks.value = list
        busy.value = list.any { it.state == Task.RUNNING }
    }

    /** 给本地发起的任务分配 id（与原生层接收任务 id 不冲突） */
    fun nextTaskId(): Long = uid.incrementAndGet()

    /* ---------------- 设备列表：局域网发现 + 手动跨网 ---------------- */

    private val discovered = mutableListOf<Peer>()
    private val manuals = mutableListOf<Peer>()

    /** 合并后对外暴露：手动添加的排在前面，同 host:port 的自动去重 */
    private fun rebuildPeers() {
        val manualKeys = manuals.map { "${it.ip}:${it.port}" }.toSet()
        val list = ArrayList<Peer>(manuals.size + discovered.size)
        list.addAll(manuals)
        for (p in discovered) {
            if (manualKeys.contains("${p.ip}:${p.port}")) continue
            list.add(p)
        }
        peers.value = list
    }

    fun setManualPeers(list: List<Peer>) {
        synchronized(lock) {
            manuals.clear()
            manuals.addAll(list)
            rebuildPeers()
        }
    }

    fun manualPeers(): List<Peer> = synchronized(lock) { manuals.toList() }

    fun peerFound(peer: Peer) {
        synchronized(lock) {
            val idx = discovered.indexOfFirst { it.uuid == peer.uuid }
            if (idx >= 0) {
                if (discovered[idx] != peer) discovered[idx] = peer
            } else {
                discovered.add(peer)
            }
            discovered.sortBy { it.name }
            rebuildPeers()
        }
    }

    fun peerLost(uuid: String) {
        synchronized(lock) {
            discovered.removeAll { it.uuid == uuid }
            rebuildPeers()
        }
    }

    fun upsertTask(task: Task) {
        synchronized(lock) {
            val list = tasks.value.toMutableList()
            val idx = list.indexOfFirst { it.id == task.id }
            if (idx >= 0) list[idx] = task else list.add(0, task)
            publish(list.take(60))
        }
    }

    fun progress(id: Long, done: Long, total: Long, speed: Long) {
        synchronized(lock) {
            val list = tasks.value.toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return
            val cur = list[idx]
            val finished = total > 0 && done >= total
            // 速度做指数平滑，避免数字每秒乱跳
            val smooth = if (cur.speed <= 0) speed else (cur.speed * 2 + speed) / 3
            list[idx] = cur.copy(
                done = done,
                total = if (total > 0) total else cur.total,
                speed = smooth,
                message = null,
                state = if (finished) Task.DONE else Task.RUNNING
            )
            publish(list)
        }
    }

    fun taskFinished(id: Long) {
        synchronized(lock) {
            val list = tasks.value.toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = list[idx]
                list[idx] = cur.copy(
                    done = if (cur.total > 0) cur.total else cur.done,
                    state = Task.DONE,
                    speed = 0
                )
                publish(list)
            }
        }
    }

    /** 断线后自动续传中：保持进行中状态，只是把说明换成提示文案 */
    fun taskRetrying(id: Long, msg: String) {
        synchronized(lock) {
            val list = tasks.value.toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return
            list[idx] = list[idx].copy(state = Task.RUNNING, speed = 0, message = msg)
            publish(list)
        }
    }

    fun taskFailed(id: Long, msg: String) {
        synchronized(lock) {
            val list = tasks.value.toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx >= 0) {
                list[idx] = list[idx].copy(state = Task.FAILED, speed = 0, message = msg)
                publish(list)
            }
        }
    }

    fun addReceived(file: ReceivedFile) {
        synchronized(lock) {
            val list = received.value.filterNot { it.path == file.path }.toMutableList()
            list.add(0, file)
            received.value = list.take(200)
        }
    }

    fun setReceived(list: List<ReceivedFile>) {
        synchronized(lock) {
            received.value = list.sortedByDescending { it.time }.take(200)
        }
    }

    /** 只清列表，不动磁盘文件 */
    fun removeReceived(path: String) {
        received.value = received.value.filterNot { it.path == path }
    }

    fun clearReceived() {
        received.value = emptyList()
    }

    fun clearFinishedTasks() {
        synchronized(lock) {
            publish(tasks.value.filter { it.state == Task.RUNNING })
        }
    }
}