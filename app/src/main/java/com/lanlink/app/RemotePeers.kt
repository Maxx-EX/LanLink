package com.lanlink.app

import android.content.Context
import android.util.Base64

/**
 * 手动添加的跨网设备（IP / 域名 + 端口），持久化在 SharedPreferences。
 * 存盘格式每行：host|port|b64(名称)
 */
object RemotePeers {

    private const val KEY = "manual_peers_v1"

    fun load(ctx: Context): List<Peer> {
        val raw = ctx.getSharedPreferences(TransferService.PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "") ?: ""
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<Peer>()
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val parts = line.split('|')
            if (parts.size < 3) continue
            val host = parts[0].trim()
            val port = parts[1].trim().toIntOrNull() ?: continue
            if (host.isEmpty() || port !in 1..65535) continue
            val name = try {
                String(Base64.decode(parts[2], Base64.NO_WRAP), Charsets.UTF_8)
            } catch (_: Throwable) {
                host
            }
            out.add(Peer(uuidOf(host, port), name.ifBlank { host }, host, port, remote = true))
        }
        return out
    }

    fun save(ctx: Context, list: List<Peer>) {
        val sb = StringBuilder()
        for (p in list) {
            if (sb.isNotEmpty()) sb.append('\n')
            val b64 = Base64.encodeToString(p.name.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            sb.append(p.ip).append('|').append(p.port).append('|').append(b64)
        }
        ctx.getSharedPreferences(TransferService.PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, sb.toString()).apply()
    }

    fun uuidOf(host: String, port: Int): String = "manual|$host|$port"
}