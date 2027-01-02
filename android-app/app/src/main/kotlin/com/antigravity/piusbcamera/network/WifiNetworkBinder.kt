package com.antigravity.piusbcamera.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Prevents "SocketException: Software caused connection abort" on Android phones (e.g. Moto G57 5G)
 * when connected to an offline Raspberry Pi 3B+ Wi-Fi Hotspot (10.42.0.1 / 192.168.4.1) while
 * 4G/5G Mobile Data is simultaneously turned ON.
 *
 * Without explicit Wi-Fi Network binding, Android's ConnectivityManager detects that the Pi Hotspot
 * has no internet access and switches default socket routing to Mobile Data, aborting active TCP
 * streams to 10.42.0.1.
 */
object WifiNetworkBinder {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeWifiNetwork: Network? = null

    @Volatile
    private var callbackRegistered = false

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (callbackRegistered) return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        // Scan currently connected networks immediately
        refreshActiveWifiNetwork(cm)

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // Explicitly allow Wi-Fi hotspots that have NO internet connection!
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeWifiNetwork = network
            }

            override fun onLost(network: Network) {
                if (activeWifiNetwork == network) {
                    activeWifiNetwork = null
                    refreshActiveWifiNetwork(cm)
                }
            }
        }

        // requestNetwork tells Android OS to keep the no-internet Pi Hotspot Wi-Fi link up
        runCatching {
            cm.requestNetwork(request, callback)
            callbackRegistered = true
        }.onFailure {
            runCatching {
                cm.registerNetworkCallback(request, callback)
                callbackRegistered = true
            }
        }
    }

    private fun refreshActiveWifiNetwork(cm: ConnectivityManager) {
        runCatching {
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    activeWifiNetwork = net
                    return
                }
            }
        }
    }

    fun getWifiNetwork(): Network? {
        activeWifiNetwork?.let { return it }
        val ctx = appContext ?: return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        refreshActiveWifiNetwork(cm)
        return activeWifiNetwork
    }

    fun isLocalOrPrivateHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.trim().lowercase()
        if (h == "localhost" || h.endsWith(".local") || h.startsWith("10.") || h.startsWith("192.168.")) {
            return true
        }
        if (h.startsWith("172.")) {
            val second = h.split(".").getOrNull(1)?.toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        return false
    }

    /**
     * Binds process sockets (including ExoPlayer RTSP) to Wi-Fi when streaming from a local Pi IP,
     * or clears process binding for public internet URLs.
     */
    fun bindProcessForUrl(url: String) {
        val ctx = appContext ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val host = runCatching {
            val norm = if (url.contains("://")) url.trim() else "http://${url.trim()}"
            URI(norm).host
        }.getOrNull()

        if (isLocalOrPrivateHost(host)) {
            val wifi = getWifiNetwork()
            if (wifi != null) {
                runCatching { cm.bindProcessToNetwork(wifi) }
            }
        } else {
            runCatching { cm.bindProcessToNetwork(null) }
        }
    }

    fun clearProcessBinding() {
        val ctx = appContext ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.bindProcessToNetwork(null) }
    }

    /**
     * Opens an [HttpURLConnection] explicitly bound to the Wi-Fi [Network] when targeting a local
     * Raspberry Pi IP (10.42.0.1, 192.168.x.x, raspberrypi.local), bypassing 5G Mobile Data routing.
     */
    fun openHttpConnection(url: URL): HttpURLConnection {
        if (isLocalOrPrivateHost(url.host)) {
            val wifi = getWifiNetwork()
            if (wifi != null) {
                runCatching {
                    return wifi.openConnection(url) as HttpURLConnection
                }
            }
        }
        return url.openConnection() as HttpURLConnection
    }

    fun bindDatagramSocketToWifi(socket: DatagramSocket) {
        val wifi = getWifiNetwork() ?: return
        runCatching { wifi.bindSocket(socket) }
    }
}
