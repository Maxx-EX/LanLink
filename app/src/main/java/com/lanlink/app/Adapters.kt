package com.lanlink.app

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.lanlink.app.databinding.ItemFileBinding
import com.lanlink.app.databinding.ItemPeerBinding
import com.lanlink.app.databinding.ItemTaskBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

fun formatSize(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.CHINA, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.CHINA, "%.1f MB", mb)
    return String.format(Locale.CHINA, "%.2f GB", mb / 1024.0)
}

fun formatSpeed(bps: Long): String = if (bps <= 0) "" else "${formatSize(bps)}/s"

fun formatTime(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ms))

/** 剩余时间，输入毫秒 */
fun formatEta(ms: Long): String {
    if (ms <= 0) return ""
    val sec = ms / 1000
    return when {
        sec < 60 -> "剩 ${sec.coerceAtLeast(1)} 秒"
        sec < 3600 -> "剩 ${sec / 60} 分 ${sec % 60} 秒"
        else -> "剩 ${sec / 3600} 时 ${(sec % 3600) / 60} 分"
    }
}

class PeerAdapter(
    private val onClick: (Peer) -> Unit,
    private val onLongClick: (Peer) -> Unit = {}
) :
    RecyclerView.Adapter<PeerAdapter.VH>() {

    private val items = mutableListOf<Peer>()

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<Peer>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(val b: ItemPeerBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemPeerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val p = items[position]
        holder.b.tvAvatar.text = p.name.trim().take(1).ifEmpty { "?" }
        holder.b.tvName.text = p.name
        holder.b.tvIp.text = if (p.remote) "跨网 · ${p.ip}:${p.port}" else "${p.ip}:${p.port}"
        holder.b.root.setOnClickListener { onClick(p) }
        holder.b.root.setOnLongClickListener {
            onLongClick(p)
            true
        }
    }
}

class TaskAdapter(
    private val onCancel: (Task) -> Unit,
    private val onRetry: (Task) -> Unit
) :
    RecyclerView.Adapter<TaskAdapter.VH>() {

    private val items = mutableListOf<Task>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].id

    /**
     * 只刷新真正变化的行：多任务同时传输时不再整表重建，
     * 避免进度条和文字每秒闪好几次。
     */
    fun submit(list: List<Task>) {
        if (items.size == list.size && items.indices.all { items[it].id == list[it].id }) {
            for (i in list.indices) {
                if (items[i] != list[i]) {
                    items[i] = list[i]
                    notifyItemChanged(i, PAYLOAD_PROGRESS)
                }
            }
            return
        }
        // 只在头部新增（新建任务）时做局部插入，避免整表闪一下
        if (list.size > items.size && items.isNotEmpty() &&
            list.subList(list.size - items.size, list.size).map { it.id } == items.map { it.id }
        ) {
            val added = list.subList(0, list.size - items.size).toList()
            items.addAll(0, added)
            notifyItemRangeInserted(0, added.size)
            return
        }
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(val b: ItemTaskBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        bindAll(holder, items[position])
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            bindAll(holder, items[position])
        } else {
            bindDynamic(holder, items[position])
        }
    }

    private fun bindAll(holder: VH, t: Task) {
        holder.b.tvName.text = t.name
        bindDynamic(holder, t)
    }

    private fun bindDynamic(holder: VH, t: Task) {
        val b = holder.b
        b.progress.setProgressCompat(max(1, t.progress), false)

        val dir = if (t.incoming) "接收" else "发送"
        b.tvStatus.text = when (t.state) {
            Task.DONE -> "${dir}完成 · ${formatSize(t.total)}"
            Task.FAILED -> "${dir}失败 · ${t.message ?: "未知错误"}"
            else -> if (!t.message.isNullOrEmpty()) {
                t.message!!
            } else {
                val speed = formatSpeed(t.speed)
                buildString {
                    append("${dir}中 ${t.progress}%")
                    if (t.total > 0) {
                        append(" · ${formatSize(t.done)} / ")
                        append(formatSize(t.total))
                    }
                    if (speed.isNotEmpty()) append(" · $speed")
                    if (t.speed > 0 && t.total > t.done) {
                        val eta = formatEta((t.total - t.done) * 1000 / t.speed)
                        if (eta.isNotEmpty()) append(" · $eta")
                    }
                }
            }
        }
        b.tvStatus.setTextColor(
            if (t.state == Task.FAILED)
                b.root.context.getColor(R.color.state_error)
            else b.root.context.getColor(R.color.state_normal)
        )
        when (t.state) {
            Task.RUNNING -> {
                b.btnCancel.visibility = android.view.View.VISIBLE
                b.btnCancel.text = "取消"
                b.btnCancel.setOnClickListener { onCancel(t) }
            }
            Task.FAILED -> {
                b.btnCancel.visibility = android.view.View.VISIBLE
                b.btnCancel.text = "继续"
                b.btnCancel.setOnClickListener { onRetry(t) }
            }
            else -> b.btnCancel.visibility = android.view.View.GONE
        }
    }

    companion object {
        private const val PAYLOAD_PROGRESS = "progress"
    }
}

class FileAdapter(
    private val onClick: (ReceivedFile) -> Unit,
    private val onLongClick: (ReceivedFile) -> Unit = {}
) :
    RecyclerView.Adapter<FileAdapter.VH>() {

    private val items = mutableListOf<ReceivedFile>()

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<ReceivedFile>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(val b: ItemFileBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemFileBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val f = items[position]
        holder.b.tvName.text = f.name
        holder.b.tvMeta.text = "${formatSize(f.size)} · ${formatTime(f.time)}"
        holder.b.root.setOnClickListener { onClick(f) }
        holder.b.root.setOnLongClickListener {
            onLongClick(f)
            true
        }
    }
}