package com.example.nfcshare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.Parcelable
import androidx.core.content.ContextCompat

class WifiDirect(private val context: Context) {

    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private var pendingAddress: String? = null
    private var pendingError: ((String) -> Unit)? = null

    var myAddress: String? = null
        private set

    var onThisDeviceAddress: (() -> Unit)? = null
    var onGroupFormed: ((WifiP2pInfo) -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = intent.getParcelableExtraCompat<WifiP2pDevice>(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                    myAddress = device?.deviceAddress
                    onThisDeviceAddress?.invoke()
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    channel?.let { ch ->
                        manager.requestPeers(ch) { list -> tryConnect(list) }
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val network = intent.getParcelableExtraCompat<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    if (network?.isConnected == true) {
                        channel?.let { ch ->
                            manager.requestConnectionInfo(ch) { info ->
                                if (info.groupFormed) onGroupFormed?.invoke(info)
                            }
                        }
                    }
                }
            }
        }
    }

    fun start() {
        if (channel == null) {
            channel = manager.initialize(context, Looper.getMainLooper(), null)
        }
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        }
        discover()
    }

    /** Подключение к устройству по его Wi-Fi Direct адресу (из NFC). */
    fun connectTo(address: String, onError: (String) -> Unit) {
        pendingAddress = address
        pendingError = onError
        channel?.let { ch -> manager.requestPeers(ch) { list -> tryConnect(list) } }
        discover()
    }

    fun stop() {
        pendingAddress = null
        pendingError = null
        val ch = channel ?: return
        manager.stopPeerDiscovery(ch, null)
        manager.removeGroup(ch, null)
    }

    fun release() {
        if (registered) {
            context.unregisterReceiver(receiver)
            registered = false
        }
    }

    private fun discover() {
        val ch = channel ?: return
        manager.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {}
        })
    }

    private fun tryConnect(list: WifiP2pDeviceList) {
        val target = pendingAddress ?: return
        val ch = channel ?: return
        val device = list.deviceList.firstOrNull {
            it.deviceAddress.equals(target, ignoreCase = true)
        } ?: return

        pendingAddress = null
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0
        }

        manager.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {
                pendingError?.invoke("код ошибки $reason")
            }
        })
    }

    private inline fun <reified T : Parcelable> Intent.getParcelableExtraCompat(name: String): T? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(name, T::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra<T>(name)
        }
}
