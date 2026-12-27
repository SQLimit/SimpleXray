package com.simplexray.an.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Ikev2VpnProfile
import android.net.VpnManager
import android.net.VpnProfileState
import android.os.Build
import android.util.AtomicFile
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** Android owns the tunnel and the credential. The app only remembers editable metadata. */
object NativeIpsec {
    enum class State(val active: Boolean) {
        IDLE(false), CONNECTING(true), CONNECTED(true), FAILED(false), UNAVAILABLE(false)
    }

    internal data class Settings(
        val selected: Boolean = false,
        val server: String = "",
        val identity: String = ""
    ) {
        val configured get() = server.isNotBlank() && identity.isNotBlank()
    }

    // UI, tile and Wi-Fi monitor all dispatch on the app process main looper.
    private val changing = MutableStateFlow(false)
    internal val changes = changing.asStateFlow()
    val switching get() = changing.value
    internal fun beginChange() = changing.compareAndSet(false, true)
    internal fun endChange() { changing.value = false }

    private fun file(context: Context) = File(context.noBackupFilesDir, "connection-mode")

    // Read the committed file directly. The :native process must also see mode switches.
    internal fun settings(context: Context): Settings {
        val base = file(context)
        if (!base.exists()) return Settings()
        return try {
            val data = JSONObject(base.readText())
            Settings(data.getBoolean("selected"), data.getString("server"), data.getString("identity"))
        } catch (_: Exception) {
            // Avoid starting Xray with an unrelated configuration on corrupt metadata.
            Settings(selected = true)
        }
    }

    internal fun save(context: Context, settings: Settings) {
        val data = JSONObject().put("selected", settings.selected)
            .put("server", settings.server).put("identity", settings.identity)
        val target = AtomicFile(file(context))
        val stream = target.startWrite()
        try {
            stream.write(data.toString().toByteArray())
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        check(NativeIpsec.settings(context) == settings)
    }

    fun isSelected(context: Context) = settings(context).selected

    fun supported(context: Context) = Build.VERSION.SDK_INT >= 33 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_IPSEC_TUNNELS) &&
        context.getSystemService(VpnManager::class.java) != null

    internal fun provision(context: Context, settings: Settings, psk: String): Intent? {
        check(Build.VERSION.SDK_INT >= 33 && supported(context))
        require(settings.configured && psk.isNotBlank())
        require(settings.server.none { it.isWhitespace() || it in "/?#@[]" })
        require(':' !in settings.server || android.net.InetAddresses.isNumericAddress(settings.server))
        val key = psk.toByteArray(Charsets.UTF_8)
        try {
            return Platform.provision(context, settings, key)
        } finally {
            key.fill(0)
        }
    }

    internal fun forget(context: Context) {
        check(Build.VERSION.SDK_INT >= 33)
        Platform.manager(context).deleteProvisionedVpnProfile()
    }

    fun state(context: Context): State {
        if (Build.VERSION.SDK_INT < 33 || !supported(context)) return State.UNAVAILABLE
        return try {
            Platform.state(context)
        } catch (_: RuntimeException) {
            State.UNAVAILABLE
        }
    }

    fun setRunning(context: Context, connect: Boolean) {
        check(Build.VERSION.SDK_INT >= 33)
        val saved = settings(context)
        check(saved.selected)
        val current = state(context)
        check(current != State.UNAVAILABLE)
        if (connect) {
            check(saved.configured)
            if (!current.active) Platform.manager(context).startProvisionedVpnProfileSession()
        } else if (current != State.IDLE) {
            Platform.manager(context).stopProvisionedVpnProfile()
        }
    }

    @RequiresApi(33)
    private object Platform {
        fun manager(context: Context) = checkNotNull(context.getSystemService(VpnManager::class.java))

        fun state(context: Context): State = when (manager(context).provisionedVpnProfileState?.state) {
            VpnProfileState.STATE_CONNECTING -> State.CONNECTING
            VpnProfileState.STATE_CONNECTED -> State.CONNECTED
            VpnProfileState.STATE_FAILED -> State.FAILED
            null, VpnProfileState.STATE_DISCONNECTED -> State.IDLE
            else -> State.UNAVAILABLE
        }

        fun provision(context: Context, settings: Settings, key: ByteArray): Intent? {
            val builder = Ikev2VpnProfile.Builder(settings.server, settings.identity)
                .setAuthPsk(key)
                .setBypassable(false)
            if (Build.VERSION.SDK_INT >= 34) {
                builder.setAutomaticNattKeepaliveTimerEnabled(true)
            }
            return manager(context).provisionVpnProfile(builder.build())
        }
    }
}
