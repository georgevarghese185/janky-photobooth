package app.grapheneos.camera.photobooth

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkInfo {

    // Lower rank = preferred. Mobile-data and VPN interfaces are excluded: the tablet can't reach them.
    private fun rank(name: String): Int? = when {
        name.startsWith("wlan") -> 0
        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 1 // phone is the hotspot
        name.startsWith("eth") -> 2
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") ||
            name.startsWith("dummy") || name.startsWith("v4-") -> null
        else -> 3
    }

    /** The phone's LAN IPv4 address, or null if it has none. Call it fresh each time; the IP can change. */
    fun lanIpv4(): String? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
        } catch (e: Exception) {
            return null
        }
        return interfaces
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .mapNotNull { iface ->
                val r = rank(iface.name) ?: return@mapNotNull null
                val addr = iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?: return@mapNotNull null
                r to addr.hostAddress
            }
            .minByOrNull { it.first }
            ?.second
    }

    /** "https://<ip>:<port>/", or null when there is no LAN IP. */
    fun serverUrl(port: Int): String? = lanIpv4()?.let { "https://$it:$port/" }
}
