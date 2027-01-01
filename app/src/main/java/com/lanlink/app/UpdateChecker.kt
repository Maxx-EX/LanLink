package com.lanlink.app

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Base64
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 远程更新：从一个 JSON 清单读取最新版本信息，用系统 DownloadManager 下载安装包，
 * 下载完成后自动拉起安装器。
 *
 * 清单格式（UTF-8 JSON）：
 * {
 *   "versionCode": 3,
 *   "versionName": "1.2.0",
 *   "url": "https://…/LanLink-1.2.0.apk",
 *   "notes": "更新说明，可省略",
 *   "size": 1965430
 * }
 */
object UpdateChecker {

    /**
     * 更新清单的固定地址：仓库里的文件路径永远不变，以后每次发版只改它的内容，
     * 所以这个链接一次写死、长期有效，不用再跟着版本换。
     * 三个源按顺序试，前两个是同一份文件的直连和 CDN 镜像。
     */
    val FIXED_MANIFESTS = listOf(
        "https://raw.githubusercontent.com/Maxx-EX/LanLink/main/update.json",
        "https://cdn.jsdelivr.net/gh/Maxx-EX/LanLink@main/update.json",
        "https://fastly.jsdelivr.net/gh/Maxx-EX/LanLink@main/update.json",
        "https://gcore.jsdelivr.net/gh/Maxx-EX/LanLink@main/update.json",
        "https://raw.gitmirror.com/Maxx-EX/LanLink/main/update.json",
        "https://ghproxy.net/https://raw.githubusercontent.com/Maxx-EX/LanLink/main/update.json",
        // 最后兜底：GitHub API 不经过 CDN 缓存，返回的是 JSON 包装（content 为 base64）
        "https://api.github.com/repos/Maxx-EX/LanLink/contents/update.json?ref=main"
    )

    /** 安装包固定下载地址：GitHub Release 里永远放同名资产，链接不随版本变 */
    const val FIXED_APK = "https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk"

    const val PREFS = "lanlink_update"
    private const val KEY_MANIFEST = "manifest_url"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_SKIP_VERSION = "skip_version"

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val notes: String,
        val size: Long,
        val alts: List<String> = emptyList()
    )

    /** 用户手工指定过就用它，否则按固定源列表依次试 */
    fun manifestUrls(ctx: Context): List<String> {
        val custom = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MANIFEST, null)
            ?.takeIf { it.startsWith("http") }
        return if (custom != null) listOf(custom) else FIXED_MANIFESTS
    }

    fun manifestUrl(ctx: Context): String = manifestUrls(ctx).first()

    fun setManifestUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MANIFEST, url.trim()).apply()
    }

    /** 清掉手工地址，回到固定的内置源列表 */
    fun clearManifestUrl(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_MANIFEST).apply()
    }

    fun lastCheck(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_CHECK, 0L)

    fun markChecked(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
    }

    fun skipVersion(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SKIP_VERSION, 0)

    fun setSkipVersion(ctx: Context, code: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_SKIP_VERSION, code).apply()
    }

    /** 拉清单并解析；网络/格式错误抛异常，由调用方提示 */
    suspend fun fetch(ctx: Context): Info? = withContext(Dispatchers.IO) {
        val sources = manifestUrls(ctx)
        var lastErr: Throwable? = null
        var sawBadBody = false
        var sawStale = false
        for (src in sources) {
            val body = try {
                httpGet(src).trim()
            } catch (t: Throwable) {
                lastErr = t
                continue
            }
            var info = parseManifest(body)
            if (info == null && body.contains("\"encoding\"")) {
                /* GitHub API 的 contents 接口：真清单在 content 字段里（base64） */
                try {
                    val b64 = JSONObject(body).optString("content", "")
                    if (b64.isNotEmpty()) {
                        val raw = String(
                            Base64.decode(b64.replace("\n", ""), Base64.DEFAULT),
                            Charsets.UTF_8
                        )
                        info = parseManifest(raw)
                    }
                } catch (_: Throwable) {
                    info = null
                }
            }
            if (info == null) {
                sawBadBody = true
                continue
            }
            /* 版本比本机还低 = 这个源给的是过期缓存（CDN 常见），不能拿它当"最新"，
             * 否则会提示用户"更新到更旧的版本"，或者干脆判断成已是最新。 */
            if (info.versionCode < BuildConfig.VERSION_CODE) {
                sawStale = true
                continue
            }
            return@withContext info
        }
        val msg = when {
            sawStale -> "更新源返回的是过期缓存，请稍后重试（或在菜单里换更新源）"
            sawBadBody -> "更新源返回的不是清单内容（可能被拦截或重定向），请检查网络后重试"
            else -> "所有更新源都连不上（" + (lastErr?.message ?: "网络不可用") + "），可稍后在 Wi-Fi 下重试"
        }
        throw IllegalStateException(msg)
    }

    /** 只认真正的清单对象：必须是合法 JSON 且带 versionCode / versionName */
    private fun parseManifest(body: String): Info? {
        if (!body.startsWith("{") || !body.endsWith("}")) return null
        val o = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return null
        }
        val vc = o.optInt("versionCode", 0)
        val vn = o.optString("versionName", "")
        if (vc <= 0 || vn.isBlank()) return null
        val url = o.optString("url", "")
        val alts = ArrayList<String>()
        o.optJSONArray("alt")?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "")
                if (u.startsWith("http")) alts.add(u)
            }
        }
        return Info(
            versionCode = vc,
            versionName = vn,
            url = if (url.startsWith("http")) url else FIXED_APK,
            notes = o.optString("notes", ""),
            size = o.optLong("size", 0L),
            alts = alts
        )
    }

    private fun httpGet(urlStr: String): String {
        // 加个时间戳绕开 CDN 缓存：否则刚发版时可能读到几分钟前的旧清单
        val busted = urlStr + (if (urlStr.contains("?")) "&" else "?") + "_=" + System.currentTimeMillis()
        val conn = (URL(busted).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "LanLink/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            // 清单最多几 KB，读的时候也设上限：万一某个源把 2MB 的 APK 当清单吐出来，
            // 不会把整个安装包读进内存再拿去解析。
            val sb = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(4096)
                while (sb.length < 200_000) {
                    val n = r.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
            }
            return sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    /** 已下载完成的安装包路径 */
    fun apkFile(ctx: Context, versionName: String): File =
        File(ctx.getExternalFilesDir("update"), "LanLink-$versionName.apk")

    /**
     * 3 秒探一下能不能下：国内直连 GitHub 经常不通。
     * 用 GET + Range 只取 1 字节 —— 有些 CDN 的 HEAD 会 302 后再 404，HEAD 判不准。
     */
    private fun reachable(urlStr: String): Boolean = try {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 4000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=0-0")
            setRequestProperty("User-Agent", "LanLink/${BuildConfig.VERSION_NAME}")
        }
        val code = conn.responseCode
        try {
            conn.inputStream.use { it.read() }
        } catch (_: Throwable) {
        }
        conn.disconnect()
        code in 200..399
    } catch (_: Throwable) {
        false
    }

    /** 主地址不通就逐个换备用地址，避免"点更新一直转圈下不动" */
    fun pickUrl(info: Info): String {
        if (reachable(info.url)) return info.url
        for (alt in info.alts) if (reachable(alt)) return alt
        return info.url
    }

    /** 用系统下载器下载，返回 downloadId */
    fun download(ctx: Context, info: Info, resolvedUrl: String = info.url): Long {
        val dir = ctx.getExternalFilesDir("update")
            ?: File(ctx.filesDir, "update")
        dir.mkdirs()
        // 清掉同名旧包，避免下载器改名成 (1).apk 后找不到
        apkFile(ctx, info.versionName).delete()

        val req = DownloadManager.Request(Uri.parse(resolvedUrl))
            .setTitle("LanLink ${info.versionName}")
            .setDescription("正在下载更新…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, "LanLink-${info.versionName}.apk")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return dm.enqueue(req)
    }

    /** 找到下载完成后的真实文件（下载器可能改名） */
    fun locateApk(ctx: Context, versionName: String): File? {
        val candidates = listOfNotNull(
            apkFile(ctx, versionName),
            File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null, "LanLink-$versionName.apk")
        )
        candidates.firstOrNull { it.isFile && it.length() > 0 }?.let { return it }
        return null
    }

    /** 调起系统安装器；未授权“安装未知应用”时先跳授权页 */
    fun install(activity: Activity, apk: File, requestCode: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            try {
                activity.startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
                    requestCode
                )
            } catch (_: Throwable) {
            }
            return false
        }
        return try {
            val uri: Uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", apk)
            val it = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(it)
            true
        } catch (t: Throwable) {
            false
        }
    }
}