package com.lanlink.app

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import android.animation.ValueAnimator
import android.graphics.drawable.GradientDrawable
import android.view.animation.LinearInterpolator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lanlink.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val peerAdapter = PeerAdapter({ p -> onPeerClicked(p) }, { p -> onPeerLongClicked(p) })
    private val taskAdapter = TaskAdapter({ t -> cancelTask(t) }, { t -> retryTask(t) })
    private val fileAdapter = FileAdapter({ f -> openFile(f) }, { f -> fileMenu(f) })

    /** 串行发送：多个大文件并发会把 WiFi 空口挤爆，反而更容易掉线 */
    private val sendPool = Executors.newSingleThreadExecutor()
    /** 文本单独一条线，别被正在传的大文件堵在后面 */
    private val textPool = Executors.newSingleThreadExecutor()
    /** 已排队但还没开始传的文件数，用来区分"在传"和"排队" */
    private val sendQueueDepth = java.util.concurrent.atomic.AtomicInteger(0)
    /** 排队中被取消的任务：还没进原生层，只能在这里拦住 */
    private val cancelledIds = java.util.Collections.synchronizedSet(HashSet<Long>())
    private var pendingPeer: Peer? = null
    private var downloadingInfo: UpdateChecker.Info? = null

    /** 失败任务的重试动作（任务 id -> 重新发送） */
    private val retryActions = HashMap<Long, () -> Unit>()
    private var ignoreSwitch = false
    private var seenTextTs = System.currentTimeMillis()

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) {
                pendingPeer = null
                return@registerForActivityResult
            }
            val target = pendingPeer
            pendingPeer = null
            if (target != null) {
                sendFiles(target, uris)
            } else {
                choosePeer { peer -> sendFiles(peer, uris) }
            }
        }

    private val askNotify =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        setSupportActionBar(b.toolbar)

        if (!NativeBridge.available) {
            toast("当前设备架构不受支持，无法启动传输引擎")
            b.btnSendFile.isEnabled = false
            b.btnSendText.isEnabled = false
            b.switchReceive.isEnabled = false
            b.tvServerStatus.text = "原生库不可用"
            return
        }

        applyCryptKey()
        LanBus.setManualPeers(RemotePeers.load(this))

        b.rvPeers.layoutManager = LinearLayoutManager(this)
        b.rvPeers.adapter = peerAdapter
        b.rvTasks.layoutManager = LinearLayoutManager(this)
        b.rvTasks.adapter = taskAdapter
        b.rvFiles.layoutManager = LinearLayoutManager(this)
        b.rvFiles.adapter = fileAdapter

        b.btnSendFile.setOnClickListener {
            pendingPeer = null
            pickFiles.launch(arrayOf("*/*"))
        }
        b.btnSendText.setOnClickListener {
            pendingPeer = null
            showTextDialog()
        }
        b.btnClearTasks.setOnClickListener { LanBus.clearFinishedTasks() }
        b.btnRename.setOnClickListener { showRenameDialog() }
        b.btnFolder.setOnClickListener { showSavePath() }

        b.switchReceive.setOnCheckedChangeListener { _, checked ->
            if (ignoreSwitch) return@setOnCheckedChangeListener
            if (checked) TransferService.start(this) else TransferService.stop(this)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        Logs.install(this)
        Logs.i("ui", "启动 v${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT}")

        // 自动启动可以关掉：关掉后每次都要在首页手动打开接收开关
        val app = getSharedPreferences("lanlink_app", MODE_PRIVATE)
        val autoStart = app.getBoolean("auto_start", true)
        val prefs = getSharedPreferences(TransferService.PREFS, MODE_PRIVATE)
        if (autoStart && prefs.getBoolean(TransferService.KEY_ENABLED, true)) {
            TransferService.start(this)
        }

        observeState()
        setupGlass()
        setupTabs()

        // 每天最多静默检查一次更新
        if (System.currentTimeMillis() - UpdateChecker.lastCheck(this) > 24 * 3600_000L) {
            b.root.postDelayed({ checkUpdate(manual = false) }, 1500)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHeader()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LanBus.peers.collect {
                        peerAdapter.submit(it)
                        b.tvPeersHint.isVisible = true
                        b.tvPeersHint.text = if (it.isEmpty())
                            "正在搜索周边设备…若长时间搜不到，点右上角菜单「添加跨网设备」手动填对方 IP（同一 Wi-Fi 也能用）"
                        else "已发现 ${it.size} 台设备，点按即可发送"
                    }
                }
                launch {
                    LanBus.tasks.collect { list ->
                        taskAdapter.submit(list)
                        b.tvTasksEmpty.isVisible = list.isEmpty()
                        // 传输期间不让屏幕熄灭：熄屏后部分机型会掐 Wi-Fi 性能
                        val transferring = list.any { it.state == Task.RUNNING }
                        if (transferring) {
                            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
                }
                launch {
                    LanBus.received.collect {
                        fileAdapter.submit(it)
                        b.tvFilesEmpty.isVisible = it.isEmpty()
                    }
                }
                launch {
                    LanBus.server.collect {
                        refreshHeader()
                        ignoreSwitch = true
                        b.switchReceive.isChecked = it.running
                        ignoreSwitch = false
                    }
                }
                launch {
                    DlBus.tasks.collect {
                        if (b.pageDownload.isVisible) renderDownloads()
                    }
                }
                launch {
                    LanBus.texts.collect { list ->
                        val latest = list.firstOrNull() ?: return@collect
                        if (latest.first > seenTextTs) {
                            seenTextTs = latest.first
                            showReceivedText(latest.second)
                        }
                    }
                }
            }
        }
    }

    private fun refreshHeader() {
        val name = TransferService.deviceName(this)
        b.tvDeviceName.text = name
        val info = LanBus.server.value
        val liveIp = if (info.running && NativeBridge.available) {
            NativeBridge.nativeLocalIp().ifEmpty { info.ip }
        } else info.ip
        b.tvServerStatus.text = if (info.running) {
            "接收服务已开启 · $liveIp:${info.port}"
        } else {
            "接收服务已关闭，无法被其他设备发现"
        }
        b.tvServerStatus.setTextColor(
            ContextCompat.getColor(this, if (info.running) R.color.state_normal else R.color.state_error)
        )

        val net = WifiInfoHelper.read(this)
        val netText = net.summary()
        b.tvNetInfo.isVisible = netText.isNotEmpty()
        b.tvNetInfo.text = netText
        b.tvNetInfo.setTextColor(
            ContextCompat.getColor(
                this,
                if (net.is24) R.color.state_warn else R.color.text_hint
            )
        )

        b.tvNetDetail.text = buildString {
            append(if (netText.isEmpty()) "Wi-Fi：未连接到局域网" else "Wi-Fi：$netText")
            append("\n接收目录：").append(TransferService.saveDir(this@MainActivity).absolutePath)
            if (net.is24) append("\n2.4GHz 频段上限约 10MB/s，大文件建议切到 5GHz")
        }
    }

    // ---------------- 界面：液态玻璃 + 双页 ----------------

    private var curTab = 0
    private var prevTab = 0
    private var dlThreads = 0
    private var liquidAnim: ValueAnimator? = null

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun setupGlass() {
        val night = isNight()
        b.liquidBg.night = night
        b.glassDevice.night = night
        b.glassNet.night = night
        b.glassNav.night = night

        val d = resources.displayMetrics.density
        b.glassDevice.radiusPx = 26f * d
        b.glassNet.radiusPx = 26f * d
        b.glassNav.radiusPx = 30f * d

        // 色斑缓慢绕圈，玻璃里透出来的颜色跟着流动，这就是"液态"的部分
        liquidAnim = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 14000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            var frame = 0
            addUpdateListener {
                b.liquidBg.setPhase(it.animatedValue as Float)
                // 背景每帧流动；玻璃面板三帧刷一次，省电又不影响观感
                if (frame++ % 3 == 0) {
                    b.glassDevice.invalidate()
                    b.glassNet.invalidate()
                    b.glassNav.invalidate()
                }
            }
            start()
        }

        b.tvVersion.text = "LanLink ${BuildConfig.VERSION_NAME} · 纯局域网直连，不经服务器"
    }

    private fun setupTabs() {
        b.tabTransfer.setOnClickListener { selectTab(0) }
        b.tabDownload.setOnClickListener { selectTab(1) }
        b.tabFiles.setOnClickListener { selectTab(2) }

        b.btnPaste.setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val txt = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
            if (txt.startsWith("http")) {
                b.etUrl.setText(txt)
                toast("已粘贴链接")
            } else {
                toast("剪贴板里没有链接")
            }
        }
        b.btnStartDownload.setOnClickListener {
            val url = b.etUrl.text.toString().trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                toast("请粘贴 http/https 直链")
                return@setOnClickListener
            }
            DownloaderService.start(this, url, null, selectedThreads())
            b.etUrl.setText("")
            toast("已加入下载队列")
            selectTab(1)
        }
        b.btnClearDl.setOnClickListener {
            DlBus.clearFinished()
            renderDownloads()
        }
        b.btnCheckUpdate.setOnClickListener { checkUpdate(manual = true) }
        b.btnFolder2.setOnClickListener { showSavePath() }
        b.btnClearFiles.setOnClickListener {
            LanBus.clearReceived()
            toast("已清空列表，磁盘上的文件还在")
        }
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        curTab = index
        val pages = listOf(b.pageTransfer, b.pageDownload, b.pageFiles)
        val from = pages.getOrNull(prevTab)
        val to = pages.getOrNull(index)
        prevTab = index
        if (to != null) {
            if (from != null && from !== to && from.isVisible) {
                from.animate().alpha(0f).setDuration(90).withEndAction { from.isVisible = false }
                to.isVisible = true
                to.alpha = 0f
                to.animate().alpha(1f).setDuration(160).start()
            } else {
                pages.forEachIndexed { i, v -> v.isVisible = i == index }
            }
        }

        val active = ContextCompat.getColor(this, R.color.primary)
        val idle = ContextCompat.getColor(this, R.color.text_secondary)
        val d = resources.displayMetrics.density

        fun decorate(tv: android.widget.TextView, icon: android.widget.ImageView, on: Boolean) {
            tv.setTextColor(if (on) active else idle)
            icon.setColorFilter(if (on) active else idle)
            val parent = tv.parent as? View ?: return
            parent.background = if (on) GradientDrawable().apply {
                cornerRadius = 22f * d
                setColor((0x1F shl 24) or (active and 0xFFFFFF))
            } else null
        }
        decorate(b.tvTabTransfer, b.icTabTransfer, index == 0)
        decorate(b.tvTabDownload, b.icTabDownload, index == 1)
        decorate(b.tvTabFiles, b.icTabFiles, index == 2)
        if (index == 1) renderDownloads()
    }

    private fun selectedThreads(): Int = dlThreads

    private fun renderDownloads() {
        val list = DlBus.tasks.value
        b.tvDlEmpty.isVisible = list.isEmpty()
        b.dlList.removeAllViews()
        for (t in list) {
            b.dlList.addView(downloadRow(t))
        }
    }

    private fun downloadRow(t: DlTask): View {
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.glass_card))
            radius = 20f * resources.displayMetrics.density
            strokeWidth = 1
            strokeColor = ContextCompat.getColor(this@MainActivity, R.color.glass_stroke)
            cardElevation = 0f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        card.addView(box)

        val title = android.widget.TextView(this).apply {
            text = t.name
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        box.addView(title)

        val pct = if (t.total > 0) (t.done * 100 / t.total).toInt() else 0
        val status = android.widget.TextView(this).apply {
            text = when (t.state) {
                DlTask.DONE -> "已完成 · ${formatSize(t.total)}"
                DlTask.FAILED -> "失败：${t.msg ?: "未知错误"}"
                DlTask.PAUSED -> "已暂停 ${pct}%"
                else -> buildString {
                    append(pct).append("%  ")
                    if (t.total > 0) append("${formatSize(t.done)} / ${formatSize(t.total)}  ")
                    if (t.speed > 0) append(formatSize(t.speed)).append("/s  ")
                    append("${t.threads} 线程")
                }
            }
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        box.addView(status)

        if (t.state == DlTask.RUNNING || t.state == DlTask.PAUSED) {
            val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
                max = 100
                progress = pct
                isIndeterminate = t.total <= 0
                trackThickness = dp(5)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(bar)
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        fun action(text: String, on: () -> Unit) {
            actions.addView(com.google.android.material.button.MaterialButton(
                this@MainActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                this.text = text
                textSize = 13f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(14), dp(2), dp(14), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener { on() }
            })
        }
        when (t.state) {
            DlTask.RUNNING -> {
                action("暂停") { DownloaderService.pause(this, t.id); renderDownloads() }
                action("取消") { DownloaderService.cancel(this, t.id); renderDownloads() }
            }
            DlTask.PAUSED -> {
                action("继续") {
                    toast("重新加入下载，会从已下载的部分接着传")
                    DownloaderService.start(this, t.url,
                        t.dest?.let { File(it).name } ?: t.name, t.threads)
                    DlBus.remove(t.id)
                    renderDownloads()
                }
                action("取消") { DownloaderService.cancel(this, t.id); DlBus.remove(t.id); renderDownloads() }
            }
            DlTask.DONE -> {
                action("打开") {
                    val p = t.dest ?: return@action
                    fileMenu(ReceivedFile(File(p).name, p, t.total, System.currentTimeMillis()))
                }
                action("移除") { DlBus.remove(t.id); renderDownloads() }
            }
            else -> action("移除") { DlBus.remove(t.id); renderDownloads() }
        }
        if (actions.childCount > 0) box.addView(actions)
        return card
    }

    /** 把口令交给原生层（空串 = 关闭加密）。每次启动都重新下发，进程重启不会丢。 */
    private fun applyCryptKey() {
        if (!NativeBridge.available) return
        val pass = getSharedPreferences("lanlink_app", MODE_PRIVATE)
            .getString("crypt_pass", "") ?: ""
        try {
            NativeBridge.nativeSetKey(pass.ifEmpty { null })
        } catch (_: Throwable) {
        }
    }

    /** 设置/清除传输口令：两端口令必须一致，否则对方会直接拒绝握手 */
    private fun showCryptDialog() {
        val prefs = getSharedPreferences("lanlink_app", MODE_PRIVATE)
        val cur = prefs.getString("crypt_pass", "") ?: ""
        val edit = EditText(this).apply {
            hint = "留空 = 不加密；填写 = 双方必须一致"
            setSingleLine()
            setText(cur)
            setSelection(cur.length)
        }
        val tip = android.widget.TextView(this).apply {
            text = "开启后，文件数据在链路上用 AES-256-CTR 加密，" +
                "每次连接的密钥由双方随机数派生，口令本身不传输。\n" +
                "文件名、进度、文本消息仍是明文；两端口令不一致会直接握手失败，不会静默降级。"
            textSize = 13f
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(tip)
            addView(edit)
            setPadding(dp(4), dp(8), dp(4), 0)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("传输加密")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val pass = edit.text.toString()
                prefs.edit().putString("crypt_pass", pass).apply()
                applyCryptKey()
                toast(if (pass.isEmpty()) "已关闭加密（对方也需关闭）" else "已开启加密，请让对方设置同一口令")
            }
            .setNeutralButton("关闭加密") { _, _ ->
                prefs.edit().putString("crypt_pass", "").apply()
                applyCryptKey()
                toast("已关闭加密")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showLogs() {
        val text = Logs.dump(this)
        val view = android.widget.ScrollView(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(android.widget.TextView(this@MainActivity).apply {
                this.text = text
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
            })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("诊断日志")
            .setView(view)
            .setPositiveButton("关闭", null)
            .setNeutralButton("分享") { _, _ -> Logs.share(this, text) }
            .show()
    }

    private fun onPeerClicked(peer: Peer) {
        MaterialAlertDialogBuilder(this)
            .setTitle(peer.name)
            .setItems(arrayOf("发送文件", "发送文本", "浏览对方文件（下载）")) { _, which ->
                when (which) {
                    0 -> {
                        pendingPeer = peer
                        pickFiles.launch(arrayOf("*/*"))
                    }
                    1 -> {
                        pendingPeer = peer
                        showTextDialog()
                    }
                    else -> browsePeer(peer)
                }
            }
            .show()
    }

    /** 读取对方接收目录的文件清单，选一个就从对方拉到本机 */
    private fun browsePeer(peer: Peer) {
        if (!NativeBridge.available) {
            toast("原生内核未加载，无法浏览对方文件")
            return
        }
        toast("正在读取对方文件…")
        Thread {
            val raw = try {
                NativeBridge.nativeListDir(peer.ip, peer.port)
            } catch (t: Throwable) {
                "#ERR\t${t.message ?: "读取失败"}"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (raw == null || raw.startsWith("#ERR")) {
                    val msg = raw?.removePrefix("#ERR\t") ?: "无法读取对方文件列表"
                    MaterialAlertDialogBuilder(this)
                        .setTitle("读取失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                    return@runOnUiThread
                }
                val rows = raw.split('\n')
                    .filter { it.isNotBlank() }
                    .mapNotNull { line ->
                        val p = line.split('\t')
                        val n = p.getOrNull(0) ?: return@mapNotNull null
                        if (n.isBlank()) return@mapNotNull null
                        Triple(n, p.getOrNull(1)?.toLongOrNull() ?: 0L, p.getOrNull(2)?.toLongOrNull() ?: 0L)
                    }
                if (rows.isEmpty()) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(peer.name)
                        .setMessage("对方接收目录里还没有文件。让对方先接收一次，或让对方从别处下载过，就能在这里看到。")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@runOnUiThread
                }
                val labels = rows.map { "${it.first}\n${formatSize(it.second)}" }.toTypedArray()
                MaterialAlertDialogBuilder(this)
                    .setTitle("${peer.name} 的文件（${rows.size}）")
                    .setItems(labels) { _, which ->
                        val (name, size) = rows[which]
                        startFetch(peer, name, size)
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }.start()
    }

    /** 从对方拉文件：先登记任务再交给原生线程，断线重试会接着写同一个 part */
    private fun startFetch(peer: Peer, name: String, size: Long) {
        val id = LanBus.nextTaskId()
        LanBus.upsertTask(Task(id = id, name = name, total = size, incoming = true))
        selectTab(0)
        val rc = try {
            NativeBridge.nativeFetchFile(peer.ip, peer.port, name, id)
        } catch (t: Throwable) {
            -99
        }
        if (rc != 0) {
            LanBus.taskFailed(id, if (rc == -2) "线程创建失败" else "无法连接对方设备")
            toast("下载启动失败")
        } else {
            toast("开始从 ${peer.name} 下载「$name」")
        }
    }

    private fun choosePeer(onPick: (Peer) -> Unit) {
        val peers = LanBus.peers.value
        if (peers.isEmpty()) {
            toast("没有发现设备：同网请让对方打开本应用；跨网请先在菜单里添加设备")
            return
        }
        val labels = peers.map {
            if (it.remote) "${it.name}\n跨网 · ${it.ip}:${it.port}" else "${it.name}\n${it.ip}:${it.port}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("选择接收设备")
            .setItems(labels) { _, which -> onPick(peers[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private var warned24g = false

    private fun sendFiles(peer: Peer, uris: List<Uri>) {
        if (uris.isEmpty()) return
        // 2.4GHz 上限就在 10MB/s 附近，提前说明避免被当成卡住
        if (!warned24g) {
            val net = WifiInfoHelper.read(this)
            net.hint()?.let {
                warned24g = true
                toast(it)
            }
        }
        var queued = 0
        for (uri in uris) {
            val meta = queryMeta(uri)
            if (meta == null) {
                toast("无法读取所选文件")
                continue
            }
            sendOneFile(peer, uri, meta.first, meta.second)
            queued++
        }
        if (queued > 0) toast("开始发送到 ${peer.name}")
    }

    /** 单个文件发送；失败后保留重试动作 */
    private fun sendOneFile(peer: Peer, uri: Uri, name: String, size: Long) {
        val id = LanBus.nextTaskId()
        val ahead = sendQueueDepth.getAndIncrement()
        LanBus.upsertTask(
            Task(
                id = id, name = name, total = if (size > 0) size else 0, incoming = false,
                message = if (ahead > 0) "排队中（前面还有 $ahead 个）" else null
            )
        )
        synchronized(retryActions) {
            if (retryActions.size > 60) retryActions.clear()
            retryActions[id] = { sendOneFile(peer, uri, name, size) }
        }
        sendPool.execute {
            var temp: File? = null
            try {
                if (cancelledIds.remove(id)) return@execute
                val src = prepareSource(uri)
                val pfd = src.pfd
                val realSize = src.size
                temp = src.temp
                // 开始真的传了，清掉"排队中"的提示
                LanBus.progress(id, 0, realSize, 0)
                val fd = pfd.detachFd()
                NativeBridge.nativeSendFile(peer.ip, peer.port, fd, name, realSize, id, peer.uuid)
                val failed = LanBus.tasks.value.firstOrNull { it.id == id }?.state == Task.FAILED
                if (!failed) synchronized(retryActions) { retryActions.remove(id) }
            } catch (t: Throwable) {
                LanBus.taskFailed(id, t.message ?: "发送失败")
            } finally {
                sendQueueDepth.decrementAndGet()
                cancelledIds.remove(id)
                temp?.delete()
            }
        }
    }

    /** 发送源：pfd 由调用方 detach 后交给原生层，temp 在发送结束后删除 */
    private data class SendSrc(
        val pfd: ParcelFileDescriptor,
        val size: Long,
        val temp: File?
    )

    /**
     * 准备发送源，按能力逐层降级，尽量别把"能发的文件"判成打不开：
     *  1) 普通文件：openFileDescriptor 拿到可 seek 的 fd，size 从 statSize 或 seek 到末尾得到
     *  2) 管道型（云盘/网盘/部分 provider）：先把 fd 读进私有缓存，再按普通文件发
     *  3) 连 fd 都不给的老 provider：退回 openInputStream 复制
     */
    private fun prepareSource(uri: Uri): SendSrc {
        var lastErr = "未知原因"

        // ---- 1) 拿 fd ----
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = contentResolver.openFileDescriptor(uri, "r")
        } catch (t: Throwable) {
            lastErr = t.message ?: t.javaClass.simpleName
        }
        if (pfd != null) {
            val fdObj = pfd.fileDescriptor
            // 能不能 seek + 真实大小；statSize 有时是 -1（下载/云盘 provider 常见）
            val end = runCatching {
                val e = Os.lseek(fdObj, 0, OsConstants.SEEK_END)
                Os.lseek(fdObj, 0, OsConstants.SEEK_SET)
                e
            }.getOrNull()

            var size = pfd.statSize
            if (size < 0 && end != null && end >= 0) size = end

            android.util.Log.i("LanLink", "prepareSource $uri seek=$end size=$size")
            if (end != null && size >= 0) {
                return SendSrc(pfd, size, null)          // 普通文件，直接发
            }

            // ---- 2) 管道型：从 fd 本身复制（不依赖 provider 是否支持流）----
            val temp = File(cacheDir, "llsend_" + System.nanoTime() + ".tmp")
            try {
                FileInputStream(fdObj).use { input ->
                    FileOutputStream(temp).use { output -> input.copyTo(output, 64 * 1024) }
                }
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
                temp.delete()
                try {
                    pfd.close()
                } catch (_: Throwable) {
                }
                pfd = null
            }
            if (pfd != null) {
                try {
                    pfd.close()
                } catch (_: Throwable) {
                }
                val np = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                if (np != null) return SendSrc(np, temp.length(), temp)
                temp.delete()
                lastErr = "无法重建临时文件"
            }
        }

        // ---- 3) 最后手段：走输入流 ----
        val temp2 = File(cacheDir, "llsend_" + System.nanoTime() + ".tmp")
        try {
            val ins = contentResolver.openInputStream(uri)
                ?: throw IOException("该来源不支持读取")
            ins.use { input ->
                FileOutputStream(temp2).use { output -> input.copyTo(output, 64 * 1024) }
            }
        } catch (t: Throwable) {
            lastErr = t.message ?: t.javaClass.simpleName
            temp2.delete()
            throw IOException("无法读取该文件（$lastErr），可尝试用文件管理器从本地目录选择")
        }
        val np = ParcelFileDescriptor.open(temp2, ParcelFileDescriptor.MODE_READ_ONLY)
            ?: run {
                temp2.delete()
                throw IOException("无法打开临时文件")
            }
        return SendSrc(np, temp2.length(), temp2)
    }

    /** 取消：排队中的直接丢掉，传输中的让原生层中断 */
    private fun cancelTask(t: Task) {
        if (t.state != Task.RUNNING) return
        if (t.incoming) {
            toast("接收任务由对方控制，不能在这里取消")
            return
        }
        cancelledIds.add(t.id)
        NativeBridge.nativeCancel(t.id)   // 排队中的任务原生层查不到，静默忽略
        LanBus.taskFailed(t.id, "已取消")
        synchronized(retryActions) { retryActions.remove(t.id) }
    }

    private fun retryTask(task: Task) {
        val action = synchronized(retryActions) { retryActions[task.id] }
        if (action == null) {
            toast("这个任务无法自动重试，请重新选择文件发送")
            return
        }
        toast("正在从断点继续…")
        action()
    }

    private fun queryMeta(uri: Uri): Pair<String, Long>? {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Throwable) {
        }
        if (name.isNullOrBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        if (size < 0) {
            try {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val s = pfd.statSize
                    if (s >= 0) size = s
                }
            } catch (_: Throwable) {
            }
        }
        // size 允许为 -1：具体大小交给 prepareSource 用 seek 或复制后算出
        return name!! to size
    }

    private fun showTextDialog() {
        val edit = EditText(this).apply {
            hint = "输入要发送的文字"
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_TEXT_CHARS))
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(
                edit,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("发送文本")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("发送", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = edit.text.toString()
                if (text.isBlank()) {
                    edit.error = "内容不能为空"
                    return@setOnClickListener
                }
                if (text.length > MAX_TEXT_CHARS) {
                    edit.error = "内容过长，最多 $MAX_TEXT_CHARS 字"
                    return@setOnClickListener
                }
                dialog.dismiss()
                val target = pendingPeer
                pendingPeer = null
                if (target != null) sendText(target, text) else choosePeer { sendText(it, text) }
            }
        }
        dialog.show()
    }

    private fun sendText(peer: Peer, text: String) {
        val id = LanBus.nextTaskId()
        LanBus.upsertTask(Task(id, "文本消息 · ${text.take(12)}", 1, incoming = false))
        synchronized(retryActions) {
            retryActions[id] = { sendText(peer, text) }
        }
        textPool.execute {
            try {
                NativeBridge.nativeSendText(peer.ip, peer.port, text, id)
            } catch (t: Throwable) {
                LanBus.taskFailed(id, t.message ?: "发送失败")
            }
        }
    }

    // ---------------- 接收与本地文件 ----------------

    private fun showReceivedText(text: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("收到一条文本")
            .setMessage(text)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LanLink", text))
                toast("已复制")
            }
            .show()
    }

    private fun mimeOf(file: File): String {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        // MimeTypeMap 在一些机型的表里缺项，补常用的，避免"没有应用可打开"
        return when (ext) {
            "mkv" -> "video/x-matroska"
            "flv" -> "video/x-flv"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "ape" -> "audio/x-ape"
            "opus" -> "audio/opus"
            "epub" -> "application/epub+zip"
            "mobi" -> "application/x-mobipocket-ebook"
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            "7z" -> "application/x-7z-compressed"
            "apk" -> "application/vnd.android.package-archive"
            "torrent" -> "application/x-bittorrent"
            "md", "txt", "log", "json", "xml", "csv" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun openFile(f: ReceivedFile) {
        val file = File(f.path)
        if (!file.exists()) {
            toast("文件已不存在")
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val mime = mimeOf(file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            // 系统里没有注册该类型的应用时，退回"发送给其他应用"，多数会落到文件管理器
            try {
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = mime
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, "用其他应用打开"
                    )
                )
            } catch (_: Throwable) {
                toast("没有可打开 .${file.name.substringAfterLast('.', "?")} 的应用，试试长按导出到系统下载目录")
            }
        }
    }

    private fun fileMenu(f: ReceivedFile) {
        val file = File(f.path)
        if (!file.exists()) {
            toast("文件已不存在")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(f.name)
            .setItems(arrayOf("打开", "分享", "导出到系统下载目录（其他应用可见）", "删除")) { _, which ->
                when (which) {
                    0 -> openFile(f)
                    1 -> shareFile(file)
                    2 -> exportToDownloads(file)
                    3 -> confirmDelete(file)
                }
            }
            .show()
    }

    private fun shareFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = mimeOf(file)
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "分享文件"
                )
            )
        } catch (_: Throwable) {
            toast("分享失败")
        }
    }

    /**
     * 收到文件默认存在应用专属目录，Android 11 起文件管理器看不到。
     * 这里复制一份到公共「下载/LanLink」，其他应用（相册、WPS、播放器）就能直接打开。
     */
    private fun exportToDownloads(file: File) {
        Thread {
            var ok = false
            var msg = "导出失败"
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                        put(
                            android.provider.MediaStore.MediaColumns.MIME_TYPE,
                            mimeOf(file)
                        )
                        put(
                            android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/LanLink"
                        )
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IOException("系统拒绝创建文件")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out, 128 * 1024) }
                        } ?: throw IOException("无法写入")
                        values.clear()
                        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        ok = true
                    } catch (t: Throwable) {
                        try {
                            resolver.delete(uri, null, null)
                        } catch (_: Throwable) {
                        }
                        throw t
                    }
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "LanLink"
                    ).apply { mkdirs() }
                    val dst = File(dir, file.name)
                    file.inputStream().use { input ->
                        FileOutputStream(dst).use { out -> input.copyTo(out, 128 * 1024) }
                    }
                    ok = true
                }
            } catch (t: Throwable) {
                msg = t.message ?: "导出失败"
            }
            runOnUiThread {
                if (ok) toast("已导出到 下载/LanLink/${file.name}") else toast(msg)
            }
        }.start()
    }

    private fun confirmDelete(file: File) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除文件")
            .setMessage("确定删除 ${file.name}？")
            .setPositiveButton("删除") { _, _ ->
                if (file.delete()) {
                    LanBus.removeReceived(file.absolutePath)
                    toast("已删除")
                } else {
                    toast("删除失败")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSavePath() {
        val dir = TransferService.saveDir(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("文件保存位置")
            .setMessage(dir.absolutePath)
            .setPositiveButton("知道了", null)
            .setNeutralButton("分享此文件") { _, _ ->
                val f = dir.listFiles()?.maxByOrNull { it.lastModified() }
                if (f == null) {
                    toast("还没有收到文件")
                    return@setNeutralButton
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "application/octet-stream"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, "分享文件"
                    )
                )
            }
            .show()
    }

    private fun showRenameDialog() {
        val edit = EditText(this).apply {
            setText(TransferService.deviceName(this@MainActivity))
            setSelection(text.length)
            hint = "设备名称"
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(edit)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("修改设备名称")
            .setMessage("其他设备在列表里看到的名字")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val name = edit.text.toString().trim().take(24)
                if (name.isEmpty()) return@setPositiveButton
                getSharedPreferences(TransferService.PREFS, MODE_PRIVATE)
                    .edit().putString(TransferService.KEY_NAME, name).apply()
                refreshHeader()
                // 重启服务让新名字立即广播出去
                TransferService.stop(this)
                b.root.postDelayed({ TransferService.start(this) }, 400)
            }
            .show()
    }

    // ---------------- 跨网设备 ----------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    /** 菜单里直接显示加密是开还是关，省得点进去才知道 */
    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val on = (getSharedPreferences("lanlink_app", MODE_PRIVATE)
            .getString("crypt_pass", "") ?: "").isNotEmpty()
        menu.findItem(R.id.action_crypt)?.title =
            if (on) "传输加密：已开启" else "传输加密：未开启"
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_add_device -> {
                showAddDevice()
                true
            }
            R.id.action_my_address -> {
                showMyAddress()
                true
            }
            R.id.action_check_update -> {
                checkUpdate(manual = true)
                true
            }
            R.id.action_crypt -> {
                showCryptDialog()
                true
            }
            R.id.action_logs -> {
                showLogs()
                true
            }
            R.id.action_auto_start -> {
                val app = getSharedPreferences("lanlink_app", MODE_PRIVATE)
                val on = app.getBoolean("auto_start", true)
                app.edit().putBoolean("auto_start", !on).apply()
                toast(if (!on) "已开启：下次启动自动开接收" else "已关闭：启动后需要手动打开接收开关")
                true
            }
            R.id.action_update_source -> {
                showUpdateSource()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** 手动添加跨网设备：填对方 IP/域名 + 端口 */
    private fun showAddDevice() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val editName = EditText(this).apply {
            hint = "名称（可留空）"
            setSingleLine()
        }
        val editHost = EditText(this).apply {
            hint = "对方 IP 或域名，如 240e:3b0::1 或 1.2.3.4"
            setSingleLine()
        }
        val editPort = EditText(this).apply {
            hint = "端口（默认 ${TransferService.PORT}）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        box.addView(editName)
        box.addView(editHost)
        box.addView(editPort)

        MaterialAlertDialogBuilder(this)
            .setTitle("添加跨网设备")
            .setMessage("跨网时对方需开启接收服务，并保证该地址与端口可以从外网访问（IPv6 直连，或在路由器上做端口映射）。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("添加") { _, _ ->
                val host = editHost.text.toString().trim()
                val port = editPort.text.toString().trim().toIntOrNull() ?: TransferService.PORT
                if (host.isEmpty()) {
                    toast("请填写对方地址")
                    return@setPositiveButton
                }
                if (port !in 1..65535) {
                    toast("端口不合法")
                    return@setPositiveButton
                }
                val name = editName.text.toString().trim().ifEmpty { host }
                val list = RemotePeers.load(this).toMutableList()
                if (list.any { it.ip == host && it.port == port }) {
                    toast("该设备已在列表中")
                    return@setPositiveButton
                }
                list.add(Peer(RemotePeers.uuidOf(host, port), name, host, port, remote = true))
                RemotePeers.save(this, list)
                LanBus.setManualPeers(list)
                toast("已添加，点按该设备即可发送")
            }
            .show()
    }

    private fun onPeerLongClicked(peer: Peer) {
        if (!peer.remote) return
        MaterialAlertDialogBuilder(this)
            .setTitle(peer.name)
            .setItems(arrayOf("删除这个跨网设备")) { _, _ ->
                val list = RemotePeers.load(this).filterNot { it.ip == peer.ip && it.port == peer.port }
                RemotePeers.save(this, list)
                LanBus.setManualPeers(list)
            }
            .show()
    }

    /** 展示本机可用于跨网连接的地址 */
    private fun showMyAddress() {
        val port = TransferService.PORT
        val raw = if (NativeBridge.available) NativeBridge.nativeLocalIps() else ""
        val v4 = ArrayList<String>()
        val v6 = ArrayList<String>()
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val cut = line.indexOf('|')
            if (cut <= 0) continue
            val addr = line.substring(cut + 1).trim()
            if (addr.isEmpty()) continue
            if (line.startsWith("4|")) v4.add(addr) else v6.add(addr)
        }
        val sb = StringBuilder()
        sb.append("接收端口：").append(port).append('\n')
        sb.append("同一 Wi-Fi：对方打开本应用即可自动发现，无需填地址。\n\n")
        if (v4.isNotEmpty()) {
            sb.append("局域网 / 公网 IPv4：\n")
            v4.forEach { sb.append("  ").append(it).append(':').append(port).append('\n') }
        }
        if (v6.isNotEmpty()) {
            sb.append("IPv6（跨网直连首选）：\n")
            v6.forEach { sb.append("  [").append(it).append("]:").append(port).append('\n') }
        } else {
            sb.append("未检测到公网 IPv6：跨网请改用端口映射，或两台设备都连同一个 VPN（如 Tailscale）。\n")
        }
        sb.append("\n跨网用法：把这行地址发给对方，对方在「添加跨网设备」里填入。")

        val msg = sb.toString()
        MaterialAlertDialogBuilder(this)
            .setTitle("我的连接地址")
            .setMessage(msg)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val first = v6.firstOrNull() ?: v4.firstOrNull()
                val text = if (first != null) {
                    if (v6.contains(first)) "[$first]:$port" else "$first:$port"
                } else msg
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LanLink", text))
                toast("已复制地址")
            }
            .show()
    }

    // ---------------- 远程更新 ----------------

    private fun checkUpdate(manual: Boolean) {
        if (manual) toast("正在检查更新…")
        lifecycleScope.launch {
            val info = try {
                UpdateChecker.fetch(this@MainActivity)
            } catch (t: Throwable) {
                if (manual) toast("检查更新失败：${t.message ?: "网络不可用"}")
                return@launch
            }
            UpdateChecker.markChecked(this@MainActivity)
            if (info == null) {
                if (manual) toast("更新源格式不正确")
                return@launch
            }
            if (info.versionCode <= BuildConfig.VERSION_CODE) {
                if (manual) toast("已是最新版本 ${BuildConfig.VERSION_NAME}")
                return@launch
            }
            if (!manual && info.versionCode <= UpdateChecker.skipVersion(this@MainActivity)) return@launch
            showUpdateDialog(info)
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.Info) {
        val sizeText = if (info.size > 0) " · ${formatSize(info.size)}" else ""
        val msg = buildString {
            append("当前版本：").append(BuildConfig.VERSION_NAME).append('\n')
            append("最新版本：").append(info.versionName).append(sizeText).append('\n')
            if (info.notes.isNotBlank()) append('\n').append(info.notes)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("发现新版本 ${info.versionName}")
            .setMessage(msg)
            .setPositiveButton("立即更新") { _, _ -> startDownload(info) }
            .setNeutralButton("跳过此版本") { _, _ ->
                UpdateChecker.setSkipVersion(this, info.versionCode)
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun startDownload(info: UpdateChecker.Info) {
        if (info.url.isBlank()) {
            toast("更新源未提供下载地址")
            return
        }
        // 已经有下好的包，直接装
        val cached = UpdateChecker.locateApk(this, info.versionName)
        if (cached != null) {
            askInstall(cached)
            return
        }
        downloadingInfo = info
        toast("正在准备下载 ${info.versionName}…")
        lifecycleScope.launch {
            // 主地址（GitHub）在国内不一定通，探测放到 IO 线程，别卡界面
            val url = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    UpdateChecker.pickUrl(info)
                }
            } catch (_: Throwable) {
                info.url
            }
            try {
                UpdateChecker.download(this@MainActivity, info, url)
                toast("开始下载 ${info.versionName}，完成后会自动提示安装")
            } catch (t: Throwable) {
                toast("下载失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val info = downloadingInfo ?: return
            val apk = UpdateChecker.locateApk(this@MainActivity, info.versionName)
            if (apk == null) {
                toast("更新包下载失败，请检查网络或更新源")
                return
            }
            if (info.size > 0 && apk.length() != info.size) {
                val got = apk.length()
                apk.delete()
                toast("更新包不完整（${formatSize(got)} / ${formatSize(info.size)}），请重试")
                return
            }
            askInstall(apk)
        }
    }

    private var apkPendingInstall: File? = null

    private fun askInstall(apk: File) {
        apkPendingInstall = apk
        if (!UpdateChecker.install(this, apk, REQ_INSTALL_PERMISSION)) {
            toast("请允许安装未知来源应用后返回，会自动继续")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_INSTALL_PERMISSION) {
            val apk = apkPendingInstall ?: return
            UpdateChecker.install(this, apk, REQ_INSTALL_PERMISSION)
        }
    }

    private fun showUpdateSource() {
        val edit = EditText(this).apply {
            setText(UpdateChecker.manifestUrl(this@MainActivity))
            setSelection(text.length)
            hint = "JSON 清单地址"
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(edit)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("更新源设置")
            .setMessage("填写返回版本信息的 JSON 地址。留空恢复默认。")
            .setView(box)
            .setNeutralButton("恢复默认") { _, _ ->
                UpdateChecker.clearManifestUrl(this)
                toast("已恢复默认更新源")
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                UpdateChecker.setManifestUrl(this, edit.text.toString())
                toast("已保存")
            }
            .show()
    }

    // ---------------- 工具 ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }
    }

    override fun onStop() {
        try {
            unregisterReceiver(downloadReceiver)
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    companion object {
        private const val MAX_TEXT_CHARS = 4000
        private const val REQ_INSTALL_PERMISSION = 1001
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        liquidAnim?.cancel()
        liquidAnim = null
        super.onDestroy()
        sendPool.shutdown()
        textPool.shutdown()
    }
}