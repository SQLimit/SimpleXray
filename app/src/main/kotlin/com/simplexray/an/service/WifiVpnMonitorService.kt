package com.simplexray.an.service

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.simplexray.an.R
import com.simplexray.an.activity.MainActivity
import com.simplexray.an.prefs.Preferences
import com.simplexray.an.prefs.TrustedWifiRule
import com.simplexray.an.prefs.WifiVpnSettings
import java.io.File
import java.lang.ref.WeakReference

class WifiVpnMonitorService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val connectivity by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val prefs by lazy { Preferences(this) }
    private val disabled get() = WifiVpnPolicy.vpnDisabled(NativeIpsec.isSelected(this), prefs.disableVpn)
    private val networks = mutableMapOf<Network, WifiIdentity?>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var receiverRegistered = false
    private var rules = emptyList<TrustedWifiRule>()
    private val policy = WifiVpnPolicy()
    private var hasEvaluated = false

    private val reconcile = Runnable { reconcileVpn() }

    private val locationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (canReadWifi(this@WifiVpnMonitorService)) {
                WifiMonitorLog.record(context, "Location restored")
                refreshWifiCallback()
            } else {
                // An already running monitor can still see Wi-Fi loss without reading the SSID.
                WifiMonitorLog.record(context, "Location unavailable")
                scheduleReconcile()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val source = intent?.getStringExtra(EXTRA_SOURCE) ?: "sticky"
        if (!WifiVpnSettings.isEnabled(this) || disabled) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val starting = networkCallback == null
        if (starting && !canReadWifi(this)) {
            WifiMonitorLog.record(this, "Start skipped ($source): location unavailable")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val savedRules = WifiVpnSettings.rules(this)
            if (savedRules != rules) {
                rules = savedRules
                policy.rulesChanged()
            }
            if (starting) {
                showForegroundNotification()
                registerWifiCallback()
                ContextCompat.registerReceiver(
                    this,
                    locationReceiver,
                    IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
                current = WeakReference(this)
                if (SystemClock.elapsedRealtime() < holdManualUntil) policy.manualChange(null)
                holdManualUntil = 0L
                startingUntil = 0L
                WifiMonitorLog.started(this, source)
            } else {
                policy.retryIfExhausted()
            }
        } catch (e: RuntimeException) {
            WifiMonitorLog.record(this, "Start failed ($source): ${e.javaClass.simpleName}")
            Log.w(TAG, "Could not start Wi-Fi monitoring", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        scheduleReconcile()
        return START_STICKY
    }

    override fun onDestroy() {
        if (current?.get() === this) {
            current = null
            WifiMonitorLog.stopped(this)
        }
        handler.removeCallbacksAndMessages(null)
        unregisterWifiCallback()
        if (receiverRegistered) unregisterReceiver(locationReceiver)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun showForegroundNotification() {
        val title = getString(R.string.wifi_vpn_monitor_title)
        val notifications = requireNotNull(getSystemService(NotificationManager::class.java))
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, NOTIFICATION_ID, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(title)
            .setContentText(getString(R.string.wifi_vpn_monitor_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    }

    private fun registerWifiCallback() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // A trusted AP may remain associated while Android uses cellular for internet.
            // Observe the best non-VPN transport, even when our VPN is the default network.
            val callback = bestNetworkCallback()
            request.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            connectivity.registerBestMatchingNetworkCallback(request.build(), callback, handler)
            networkCallback = callback
        } else {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = addNetwork(network)
                override fun onLost(network: Network) = removeNetwork(network)
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    updateNetwork(network, legacyWifiIdentity())
                }
            }
            request.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            connectivity.registerNetworkCallback(request.build(), callback, handler)
            networkCallback = callback
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun bestNetworkCallback() =
        object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            private var best: Network? = null

            override fun onAvailable(network: Network) {
                if (networkCallback !== this) return
                best = network
                networks.clear()
                addNetwork(network)
            }

            override fun onLost(network: Network) {
                if (networkCallback !== this || network != best) return
                best = null
                removeNetwork(network)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (networkCallback !== this || network != best) return
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                ) {
                    updateNetwork(network, (capabilities.transportInfo as? WifiInfo)?.identity())
                } else if (network in networks) {
                    removeNetwork(network)
                }
            }
        }

    private fun refreshWifiCallback() {
        try {
            unregisterWifiCallback()
            registerWifiCallback()
            scheduleReconcile()
        } catch (e: RuntimeException) {
            WifiMonitorLog.record(this, "Callback refresh failed (${e.javaClass.simpleName})")
            Log.w(TAG, "Could not refresh Wi-Fi monitoring", e)
            stopSelf()
        }
    }

    private fun unregisterWifiCallback() {
        networkCallback?.let {
            try {
                connectivity.unregisterNetworkCallback(it)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Callback already gone", e)
            }
        }
        networkCallback = null
        networks.clear()
    }

    private fun addNetwork(network: Network) {
        networks[network] = null
        policy.retryIfExhausted()
        scheduleReconcile()
    }

    private fun removeNetwork(network: Network) {
        networks.remove(network)
        policy.retryIfExhausted()
        scheduleReconcile()
    }

    private fun updateNetwork(network: Network, identity: WifiIdentity?) {
        val added = network !in networks
        if (networks.put(network, identity) != identity || added) scheduleReconcile()
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiIdentity(): WifiIdentity? =
        applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.identity()

    private fun WifiInfo.identity(): WifiIdentity? {
        val rawSsid = ssid?.takeUnless { it.isEmpty() || it == WifiManager.UNKNOWN_SSID } ?: return null
        val accessPoint = bssid?.takeUnless { it == "02:00:00:00:00:00" }
        return WifiIdentity(rawSsid.removeSurrounding("\""), accessPoint)
    }

    private fun scheduleReconcile(delay: Long = WIFI_SETTLE_MS) {
        handler.removeCallbacks(reconcile)
        handler.postDelayed(reconcile, delay)
    }

    private fun desiredVpnState(): Boolean? {
        if (rules.isEmpty() || disabled) return null
        if (networks.isEmpty()) return true
        if (!canReadWifi(this)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return shouldConnect(legacyWifiIdentity())

        return shouldConnect(networks.values.singleOrNull())
    }

    private fun shouldConnect(identity: WifiIdentity?): Boolean? {
        if (identity == null) return null
        if (rules.any { it.matches(identity.ssid, identity.bssid) }) return false
        if (identity.bssid == null && rules.any { it.ssid == identity.ssid && it.bssid != null }) return null
        return true
    }

    private fun reconcileVpn() {
        if (NativeIpsec.switching) return
        if (!WifiVpnSettings.isEnabled(this) || disabled || rules.isEmpty()) return
        val desired = desiredVpnState()
        if (desired == null) {
            if (canReadWifi(this) && networks.size == 1 && policy.refreshUnknown()) {
                refreshWifiCallback()
            } else {
                WifiMonitorLog.record(this, "Waiting for an unambiguous Wi-Fi identity")
            }
            return
        }
        hasEvaluated = true
        val ipsec = NativeIpsec.isSelected(this)
        val running = if (ipsec) {
            val state = NativeIpsec.state(this)
            if (state == NativeIpsec.State.UNAVAILABLE) {
                WifiMonitorLog.record(this, "IPsec state unavailable")
                return
            }
            state.active
        } else isVpnRunning()
        val step = policy.next(desired, running, SystemClock.elapsedRealtime())
        when (step) {
            WifiVpnPolicy.Step.IDLE -> return
            WifiVpnPolicy.Step.WAIT -> {
                scheduleReconcile(TRANSITION_CHECK_MS)
                return
            }
            WifiVpnPolicy.Step.EXHAUSTED -> {
                WifiMonitorLog.record(this, "VPN switch timed out after 3 attempts")
                return
            }
            else -> Unit
        }

        val connect = step == WifiVpnPolicy.Step.CONNECT
        if (ipsec) {
            try {
                NativeIpsec.setRunning(this, connect)
                WifiMonitorLog.record(this, "IPsec request: $step")
                scheduleReconcile(TRANSITION_CHECK_MS)
            } catch (_: RuntimeException) {
                policy.cancelRequest()
                WifiMonitorLog.record(this, "IPsec request failed. Check the profile and permission")
            }
            return
        }
        val action = if (connect) TProxyService.ACTION_CONNECT_FROM_WIFI else TProxyService.ACTION_DISCONNECT_FROM_WIFI
        val command = Intent(this, TProxyService::class.java).setAction(action)
        try {
            if (connect && (prefs.selectedConfigPath?.let { File(it).isFile } != true || VpnService.prepare(this) != null)) {
                policy.cancelRequest()
                WifiMonitorLog.record(this, "Cannot connect: check configuration and VPN permission")
                return
            }
            val dispatched = if (connect) startForegroundService(command) else startService(command)
            WifiMonitorLog.record(this, if (dispatched != null) "VPN request: $step" else "VPN service unavailable")
        } catch (e: RuntimeException) {
            WifiMonitorLog.record(this, "VPN $step failed: ${e.javaClass.simpleName}")
            Log.w(TAG, "Could not change VPN state", e)
        }
        // Dispatch is not acknowledgement. Re-read both the network and the service on each retry.
        scheduleReconcile(TRANSITION_CHECK_MS)
    }

    @Suppress("DEPRECATION")
    private fun isVpnRunning(): Boolean = getSystemService(ActivityManager::class.java)
        ?.getRunningServices(Int.MAX_VALUE)?.any {
            it.service.className == TProxyService::class.java.name && it.pid > 0 && it.foreground
        } == true

    private data class WifiIdentity(val ssid: String, val bssid: String?)

    companion object {
        private const val TAG = "WifiVpnMonitor"
        private const val CHANNEL_ID = "wifi_vpn_monitor"
        private const val NOTIFICATION_ID = 2
        private const val WIFI_SETTLE_MS = 2_000L
        private const val TRANSITION_CHECK_MS = 400L
        private const val EXTRA_SOURCE = "recovery_source"
        // Tile, activity, boot receiver and monitor run on the main looper in the same process.
        @Volatile private var current: WeakReference<WifiVpnMonitorService>? = null
        @Volatile private var startingUntil = 0L
        private var nextTileAttempt = 0L
        private var holdManualUntil = 0L

        private fun vpnDisabled(context: Context) =
            WifiVpnPolicy.vpnDisabled(NativeIpsec.isSelected(context), Preferences(context).disableVpn)

        internal fun shouldResume(context: Context, wasRunning: Boolean, monitorReady: Boolean) =
            WifiVpnPolicy.shouldResume(
                wasRunning, WifiVpnSettings.isEnabled(context), vpnDisabled(context), monitorReady
            )

        internal fun modeChanged(context: Context): Boolean {
            holdManualUntil = 0L
            current?.get()?.policy?.modeChanged()
            val ready = sync(context)
            if (!ready) recheck()
            return ready
        }

        internal fun recheck() {
            current?.get()?.scheduleReconcile()
        }

        internal fun manualChange() {
            val monitor = current?.get()
            if (monitor != null) {
                // Prefer the current network over the old target during the debounce interval.
                val known = monitor.hasEvaluated || monitor.networks.isNotEmpty()
                monitor.policy.manualChange(if (known) monitor.desiredVpnState() else null)
            } else if (SystemClock.elapsedRealtime() < startingUntil) {
                holdManualUntil = startingUntil
            }
        }

        internal fun recover(context: Context, source: String) {
            if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
            if (source == "tile-bound" || source == "tile-visible") {
                // SystemUI often binds and starts listening back to back. Do not flood denied starts.
                val now = SystemClock.elapsedRealtime()
                if (now < nextTileAttempt) return
                nextTileAttempt = now + 5_000L
            }
            val monitor = current?.get()
            val background = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            val action = WifiVpnPolicy.recovery(
                WifiVpnSettings.isEnabled(context), vpnDisabled(context),
                monitor != null, canReadWifi(context), background
            )
            when (action) {
                WifiVpnPolicy.Recovery.IGNORE -> return
                WifiVpnPolicy.Recovery.RECHECK -> {
                    // A native VPN may have gone away even if the monitor survived.
                    monitor?.policy?.retryIfExhausted()
                    monitor?.scheduleReconcile()
                }
                WifiVpnPolicy.Recovery.NEED_LOCATION ->
                    WifiMonitorLog.record(context, "Recovery skipped ($source): check precise and system location")
                WifiVpnPolicy.Recovery.NEED_BACKGROUND_LOCATION ->
                    WifiMonitorLog.record(context, "Recovery skipped ($source): allow background location")
                WifiVpnPolicy.Recovery.START -> requestStart(context, source, background = true)
            }
        }

        fun sync(context: Context): Boolean {
            if (!WifiVpnSettings.isEnabled(context) || vpnDisabled(context)) {
                startingUntil = 0L
                holdManualUntil = 0L
                context.stopService(Intent(context, WifiVpnMonitorService::class.java))
                return true
            }
            if (!canReadWifi(context)) {
                // Keep the receiver of an existing monitor alive for MODE_CHANGED_ACTION.
                WifiMonitorLog.record(context, "Location unavailable (app)")
                return false
            }
            return requestStart(context, "app", background = false)
        }

        private fun requestStart(context: Context, source: String, background: Boolean): Boolean {
            val service = Intent(context, WifiVpnMonitorService::class.java).putExtra(EXTRA_SOURCE, source)
            return try {
                val result = if (background) {
                    context.startForegroundService(service)
                } else {
                    context.startService(service)
                }
                if (result == null) {
                    WifiMonitorLog.record(context, "Service unavailable ($source)")
                } else if (current?.get() == null) {
                    startingUntil = SystemClock.elapsedRealtime() + 5_000L
                }
                result != null
            } catch (e: RuntimeException) {
                // Permission to use location does not imply permission to start a foreground service.
                WifiMonitorLog.record(context, "Start rejected ($source): ${e.javaClass.simpleName}")
                Log.w(TAG, "Could not request Wi-Fi monitor start", e)
                false
            }
        }

        private fun canReadWifi(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED &&
                context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }
}
