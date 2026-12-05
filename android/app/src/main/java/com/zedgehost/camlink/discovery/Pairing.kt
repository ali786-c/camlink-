package com.zedgehost.camlink.discovery

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/** Pairing identity for one phone. Token is generated once per app install run. */
object Pairing {
    const val PORT = 19377
    const val CONTROL_PORT = 19377 // Same port: video and control are multiplexed (see StreamServer).
    const val SERVICE_TYPE = "_camlink._tcp"
    const val SERVICE_NAME = "CamLink Camera"

    val token: String = generateToken()

    private fun generateToken(): String {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        return (1..8).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    /** camlink://IP:19377?token=xxxxxxxx - this exact string is what the QR code encodes. */
    fun pairingString(ip: String): String = "camlink://$ip:$PORT?token=$token"

    /** Best local IPv4 address: Wi-Fi first, then any non-loopback interface. */
    fun localIpAddress(context: Context): String? {
        try {
            @Suppress("DEPRECATION")
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wifi.connectionInfo.ipAddress
            if (ipInt != 0) {
                return "%d.%d.%d.%d".format(
                    ipInt and 0xff, ipInt shr 8 and 0xff, ipInt shr 16 and 0xff, ipInt shr 24 and 0xff
                )
            }
        } catch (_: Exception) {
            // Fall through to interface scan.
        }
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        } catch (_: Exception) {
            null
        }
    }
}
