package org.aevora.agent.device

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import java.net.Inet4Address
import java.net.NetworkInterface
import org.aevora.agent.link.DeviceStatusSource

class AndroidDeviceStatus(private val context: Context) : DeviceStatusSource {
    private val battery get() = context.getSystemService(BatteryManager::class.java)
    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)

    override fun battery(): Int? = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }

    override fun charging(): Boolean = battery.isCharging

    override fun wifi(): Boolean =
        connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }

    /** An interface that is up holds a Tailscale address (100.64.0.0/10). */
    override fun tailnetReachable(): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { nif ->
            nif.isUp && nif.inetAddresses.toList().any { addr ->
                addr is Inet4Address && addr.address[0] == 100.toByte() && (addr.address[1].toInt() and 0xC0) == 64
            }
        }
    } catch (e: java.net.SocketException) {
        false
    }
}
