package com.hrhabib.androidai.util

import java.net.Inet4Address
import java.net.NetworkInterface

/** Finds this phone's LAN IPv4 address using only java.net (no permissions). */
object NetworkInfo {

    fun localIpv4(): String {
        val candidates = ArrayList<Pair<String, String>>() // (interface name, ip)
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        candidates.add(iface.name.lowercase() to address.hostAddress)
                    }
                }
            }
        } catch (_: Exception) {
        }
        // Prefer Wi-Fi / hotspot interfaces, then anything else.
        val preferredPrefixes = listOf("wlan", "ap", "swlan", "eth")
        for (prefix in preferredPrefixes) {
            candidates.firstOrNull { it.first.startsWith(prefix) }?.let { return it.second }
        }
        candidates.firstOrNull()?.let { return it.second }
        return "127.0.0.1"
    }

    fun endpoint(port: Int): String = "http://" + localIpv4() + ":" + port

    fun chatEndpoint(port: Int): String = endpoint(port) + "/v1/chat/completions"
}
