package io.github.scrcpyweb

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Returns active non-loopback IPv4 addresses sorted with Wi-Fi / Ethernet first.
     */
    fun getLanIpv4Addresses(): List<String> {
        val ranked = ArrayList<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val priority = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("eth") -> 1
                    name.startsWith("ap") || name.startsWith("softap") -> 2
                    name.startsWith("tailscale") || name.startsWith("tun") -> 3
                    else -> 4
                }
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        ranked.add(priority to ip)
                    }
                }
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        return ranked.sortedBy { it.first }.map { it.second }.distinct()
    }
}
