package com.callingapp.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

object NetInfo {

    fun localIpv4(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${it.hostAddress} (${ni.name})" } }
    } catch (_: Exception) { emptyList() }

    /** Plain IPv4 addresses of all up, non-loopback interfaces (Wi-Fi first). */
    fun localIpv4Addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress } }
    } catch (_: Exception) { emptyList() }

    @Suppress("DEPRECATION")
    fun wifi(ctx: Context): String {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return "Wi-Fi: unavailable"
        val i = wm.connectionInfo ?: return "Wi-Fi: not connected"
        if (i.networkId == -1 && i.linkSpeed <= 0) return "Wi-Fi: not connected"
        val band = when {
            i.frequency <= 0 -> "?"
            i.frequency < 3000 -> "2.4 GHz"
            i.frequency < 5925 -> "5 GHz"
            else -> "6 GHz"
        }
        val std = if (Build.VERSION.SDK_INT >= 30) when (i.wifiStandard) {
            4 -> " Wi-Fi 4"; 5 -> " Wi-Fi 5"; 6 -> " Wi-Fi 6"; 8 -> " Wi-Fi 7"; else -> ""
        } else ""
        val txrx = if (Build.VERSION.SDK_INT >= 29) " (tx ${i.txLinkSpeedMbps}/rx ${i.rxLinkSpeedMbps})" else ""
        val warn = if (band == "2.4 GHz") "  ⚠ 2.4 GHz: switch to 5 GHz for best quality" else ""
        return "${std.trim().ifEmpty { "Wi-Fi" }} $band  link ${i.linkSpeed} Mbps$txrx  RSSI ${i.rssi} dBm$warn"
    }

    /** Disables Wi-Fi power save while the call runs (Android 10+ low-latency mode). */
    fun acquireWifiLock(ctx: Context): WifiManager.WifiLock? {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        return wm.createWifiLock(mode, "callingapp:call").apply { setReferenceCounted(false); acquire() }
    }
}
