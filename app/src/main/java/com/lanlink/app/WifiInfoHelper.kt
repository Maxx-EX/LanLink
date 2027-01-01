package com.lanlink.app

import android.content.Context
import android.net.wifi.WifiManager

/**
 * 读取当前 Wi-Fi 的频段、协商速率与信号强度。
 *
 * Android 10 以后对 WifiInfo 做了字段脱敏（SSID/BSSID 需要定位权限），
 * 但 frequency / linkSpeed / rssi 在持有 ACCESS_WIFI_STATE 时仍可读取，
 * 这里全部做容错，读不到就返回空，不弹任何权限。
 */
object WifiInfoHelper {

    data class Info(
        val band: String,        // "2.4GHz" / "5GHz" / "6GHz" / ""
        val linkMbps: Int,       // 协商速率，0 表示未知
        val rssi: Int,           // 信号强度 dBm，0 表示未知
        val is24: Boolean
    ) {
        val signalText: String
            get() = when {
                rssi == 0 -> ""
                rssi >= -55 -> "信号极好"
                rssi >= -65 -> "信号良好"
                rssi >= -75 -> "信号一般"
                else -> "信号较弱"
            }

        /** 一句可直接展示的摘要 */
        fun summary(): String {
            val parts = ArrayList<String>(3)
            if (band.isNotEmpty()) parts.add(band)
            if (linkMbps > 0) parts.add("协商 ${linkMbps}Mbps")
            if (signalText.isNotEmpty()) parts.add(signalText)
            return parts.joinToString(" · ")
        }

        /** 2.4GHz 时给用户的实用提示 */
        fun hint(): String? = when {
            band.isEmpty() -> null
            is24 -> "当前是 2.4GHz，实测上限约 10MB/s。想要更快请连 5GHz 频段。"
            else -> null
        }
    }

    fun read(ctx: Context): Info {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return Info("", 0, 0, false)
            @Suppress("DEPRECATION")
            val w = wm.connectionInfo ?: return Info("", 0, 0, false)
            val freq = try {
                w.frequency
            } catch (_: Throwable) {
                0
            }
            val band = when {
                freq in 2400..2500 -> "2.4GHz"
                freq in 4900..5925 -> "5GHz"
                freq in 5926..7125 -> "6GHz"
                else -> ""
            }
            val speed = try {
                w.linkSpeed
            } catch (_: Throwable) {
                0
            }
            val rssi = try {
                w.rssi
            } catch (_: Throwable) {
                0
            }
            Info(band, if (speed > 0) speed else 0, rssi, band == "2.4GHz")
        } catch (_: Throwable) {
            Info("", 0, 0, false)
        }
    }
}