package com.s3fs.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import com.s3fs.android.data.model.NetworkProfile
import com.s3fs.android.data.model.NetworkStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class NetworkMonitor(context: Context) {

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    @Volatile
    private var overrideNetworkType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE

    private val _status = MutableStateFlow(evaluateCurrentNetwork())
    val status: StateFlow<NetworkStatus> = _status.asStateFlow()

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh()
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refresh()
        }

        override fun onUnavailable() {
            refresh()
        }
    }

    fun start() {
        if (registered) return
        registered = true
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && tm != null) {
            runCatching {
                tm?.registerTelephonyCallback(
                    cm.javaClass.classLoader?.let { java.util.concurrent.Executors.newSingleThreadExecutor() }
                        ?: java.util.concurrent.Executors.newSingleThreadExecutor(),
                    object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
                        override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                            overrideNetworkType = telephonyDisplayInfo.overrideNetworkType
                            refresh()
                        }
                    }
                )
            }
        }
        refresh()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    fun refresh() {
        _status.value = evaluateCurrentNetwork()
    }

    private fun evaluateCurrentNetwork(): NetworkStatus {
        val active = cm.activeNetwork ?: return NetworkStatus(
            isConnected = false,
            isValidated = false,
            profile = NetworkProfile.OFFLINE,
            transportSummary = "Offline"
        )
        val caps = cm.getNetworkCapabilities(active) ?: return NetworkStatus(
            isConnected = false,
            isValidated = false,
            profile = NetworkProfile.OFFLINE,
            transportSummary = "No Network Capabilities"
        )

        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (!hasInternet) {
            return NetworkStatus(
                isConnected = false,
                isValidated = false,
                profile = NetworkProfile.OFFLINE,
                transportSummary = "No Internet"
            )
        }

        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val downKbps = caps.linkDownstreamBandwidthKbps
        val upKbps = caps.linkUpstreamBandwidthKbps

        val profile: NetworkProfile
        val summary: String

        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> {
                profile = NetworkProfile.ETHERNET_LAN
                summary = "Ethernet LAN"
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                if (downKbps in 1..1500 && upKbps in 1..1000) {
                    profile = NetworkProfile.CELLULAR_SLOW
                    summary = "Wi-Fi (Slow)"
                } else {
                    profile = NetworkProfile.WIFI_HIGH
                    summary = "Wi-Fi"
                }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val is5G = isFiveGDisplay() || downKbps >= 80_000 || upKbps >= 25_000
                when {
                    is5G -> {
                        profile = NetworkProfile.CELLULAR_5G
                        summary = "5G Cellular"
                    }
                    downKbps in 1..2000 -> {
                        profile = NetworkProfile.CELLULAR_SLOW
                        summary = "2G/3G Slow Cellular"
                    }
                    else -> {
                        profile = NetworkProfile.CELLULAR_4G
                        summary = "4G LTE"
                    }
                }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> {
                profile = if (downKbps >= 50_000) NetworkProfile.WIFI_HIGH else NetworkProfile.CELLULAR_4G
                summary = "VPN Tunnel"
            }
            else -> {
                profile = NetworkProfile.CELLULAR_4G
                summary = "Connected"
            }
        }

        return NetworkStatus(
            isConnected = true,
            isValidated = validated,
            isMetered = metered,
            profile = profile,
            downstreamKbps = downKbps,
            upstreamKbps = upKbps,
            transportSummary = summary
        )
    }

    private fun isFiveGDisplay(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
                overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        }
        return false
    }
}
