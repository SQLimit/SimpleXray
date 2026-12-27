package com.simplexray.an.service

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.simplexray.an.R
import com.simplexray.an.prefs.Preferences
import java.io.File

class QuickTileService : TileService() {
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { refreshTile() }
    private var listening = false

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The old Xray process may broadcast STOP after Android has started IKEv2.
            if (!listening) return
            if (NativeIpsec.switching || NativeIpsec.isSelected(context)) {
                refreshTile()
                return
            }
            when (intent.action) {
                TProxyService.ACTION_START -> showXray(true)
                TProxyService.ACTION_STOP -> showXray(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        WifiVpnMonitorService.recover(this, "tile-bound")
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!listening) {
            val filter = IntentFilter().apply {
                addAction(TProxyService.ACTION_START)
                addAction(TProxyService.ACTION_STOP)
            }
            ContextCompat.registerReceiver(this, broadcastReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
        }
        WifiVpnMonitorService.recover(this, "tile-visible")
        refreshTile()
    }

    override fun onStopListening() {
        stopUpdates()
        super.onStopListening()
    }

    override fun onDestroy() {
        stopUpdates()
        super.onDestroy()
    }

    private fun stopUpdates() {
        if (!listening) return
        listening = false
        handler.removeCallbacks(refresh)
        unregisterReceiver(broadcastReceiver)
    }

    override fun onClick() {
        super.onClick()
        if (!listening || NativeIpsec.switching) return
        WifiVpnMonitorService.recover(this, "tile-click")
        try {
            if (NativeIpsec.isSelected(this)) {
                val current = NativeIpsec.state(this)
                if (current == NativeIpsec.State.UNAVAILABLE) {
                    showError()
                    return
                }
                NativeIpsec.setRunning(this, !current.active)
            } else {
                val connect = !isXrayRunning()
                if (connect) {
                    val prefs = Preferences(this)
                    if (prefs.selectedConfigPath?.let { File(it).isFile } != true ||
                        (!prefs.disableVpn && VpnService.prepare(this) != null)
                    ) {
                        showError()
                        return
                    }
                }
                val command = Intent(this, TProxyService::class.java).apply {
                    action = if (connect) TProxyService.ACTION_START else TProxyService.ACTION_DISCONNECT
                }
                if (startService(command) == null) {
                    showError()
                    return
                }
            }
            WifiVpnMonitorService.manualChange()
        } catch (_: RuntimeException) {
            // Permission and profile failures are resolved in the app. Never log VPN details.
            showError()
        } finally {
            refreshTile()
        }
    }

    private fun showError() {
        Toast.makeText(this, R.string.tile_switch_failed, Toast.LENGTH_SHORT).show()
    }

    private fun refreshTile() {
        if (!listening) return
        handler.removeCallbacks(refresh)
        if (NativeIpsec.switching) {
            render(Tile.STATE_UNAVAILABLE, R.string.mode_switching)
            handler.postDelayed(refresh, 500L)
            return
        }
        if (!NativeIpsec.isSelected(this)) {
            showXray(isXrayRunning())
            return
        }

        // Android can reconnect or fail independently of our process. Only watch while visible.
        val current = try {
            NativeIpsec.state(this)
        } catch (_: RuntimeException) {
            NativeIpsec.State.UNAVAILABLE
        }
        val subtitle = when (current) {
            NativeIpsec.State.IDLE -> R.string.tile_ipsec_idle
            NativeIpsec.State.CONNECTING -> R.string.tile_ipsec_connecting
            NativeIpsec.State.CONNECTED -> R.string.tile_ipsec_connected
            NativeIpsec.State.FAILED -> R.string.tile_ipsec_failed
            NativeIpsec.State.UNAVAILABLE -> R.string.tile_ipsec_unavailable
        }
        val status = when {
            current == NativeIpsec.State.UNAVAILABLE -> Tile.STATE_UNAVAILABLE
            current.active -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        render(status, subtitle)
        handler.postDelayed(refresh, if (current == NativeIpsec.State.CONNECTING) 750L else 2_000L)
    }

    private fun showXray(active: Boolean) {
        render(if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE, R.string.mode_xray)
    }

    private fun render(status: Int, subtitleId: Int) {
        if (!listening) return
        val tile = qsTile ?: return
        val text = getString(subtitleId)
        if (tile.state == status && tile.subtitle?.toString() == text) return
        tile.state = status
        tile.subtitle = text
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun isXrayRunning(): Boolean = getSystemService(ActivityManager::class.java)
        ?.getRunningServices(Int.MAX_VALUE)?.any {
            it.service.className == TProxyService::class.java.name && it.pid > 0
        } == true
}
