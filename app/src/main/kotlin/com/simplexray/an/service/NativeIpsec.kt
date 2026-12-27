package com.simplexray.an.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Ikev2VpnProfile
import android.net.VpnManager
import android.net.VpnProfileState
import android.net.ipsec.ike.ChildSaProposal
import android.net.ipsec.ike.IkeFqdnIdentification
import android.net.ipsec.ike.IkeRfc822AddrIdentification
import android.net.ipsec.ike.IkeSaProposal
import android.net.ipsec.ike.IkeSessionParams
import android.net.ipsec.ike.IkeTunnelConnectionParams
import android.net.ipsec.ike.SaProposal
import android.net.ipsec.ike.TunnelModeChildSessionParams
import android.os.Build
import android.system.OsConstants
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
        val identity: String = "",
        // null means Android has no profile with an explicit reconnect choice yet.
        val singleDevice: Boolean? = null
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
            Settings(
                data.getBoolean("selected"), data.getString("server"), data.getString("identity"),
                if (data.has("singleDevice")) data.getBoolean("singleDevice") else null
            )
        } catch (_: Exception) {
            // Avoid starting Xray with an unrelated configuration on corrupt metadata.
            Settings(selected = true)
        }
    }

    internal fun save(context: Context, settings: Settings) {
        val data = JSONObject().put("selected", settings.selected)
            .put("server", settings.server).put("identity", settings.identity)
        settings.singleDevice?.let { data.put("singleDevice", it) }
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

    // Keep the same ID types as the platform's default profile. Other formats
    // (numeric addresses, @-prefixed IDs, key IDs) still use the standard builder.
    internal fun supportsSingleDevice(server: String, identity: String): Boolean {
        fun domain(value: String): Boolean {
            if (value.length !in 3..253 || '.' !in value ||
                value.substringAfterLast('.').all { it in '0'..'9' }) return false
            val label = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
            return value.split('.').all { it.matches(label) }
        }
        return domain(server) && identity.length <= 254 &&
            identity.substringBefore('@').matches(Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")) &&
            domain(identity.substringAfter('@', ""))
    }

    internal fun provision(context: Context, settings: Settings, psk: String): Intent? {
        check(Build.VERSION.SDK_INT >= 33 && supported(context))
        require(settings.configured && psk.isNotBlank())
        require(settings.singleDevice != true || supportsSingleDevice(settings.server, settings.identity))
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

        // INITIAL_CONTACT belongs in the authenticated exchange. Only assert it
        // when this device is the sole user of the ID. Do not pin the profile to
        // the network on which it was provisioned (often the trusted Wi-Fi).
        private fun singleDeviceParams(settings: Settings, key: ByteArray): IkeTunnelConnectionParams {
            val proposal = IkeSaProposal.Builder()
                .addEncryptionAlgorithm(SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16, SaProposal.KEY_LEN_AES_128)
                .addEncryptionAlgorithm(SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16, SaProposal.KEY_LEN_AES_256)
                .addPseudorandomFunction(SaProposal.PSEUDORANDOM_FUNCTION_SHA2_256)
                .addPseudorandomFunction(SaProposal.PSEUDORANDOM_FUNCTION_SHA2_384)
                .addPseudorandomFunction(SaProposal.PSEUDORANDOM_FUNCTION_SHA2_512)
                .addDhGroup(SaProposal.DH_GROUP_CURVE_25519)
                .addDhGroup(SaProposal.DH_GROUP_3072_BIT_MODP)
                .addDhGroup(SaProposal.DH_GROUP_2048_BIT_MODP)
                .build()
            val ike = IkeSessionParams.Builder()
                .setServerHostname(settings.server)
                .setRemoteIdentification(IkeFqdnIdentification(settings.server))
                .setLocalIdentification(IkeRfc822AddrIdentification(settings.identity))
                .setAuthPsk(key)
                .addIkeSaProposal(proposal)
                .addIkeOption(IkeSessionParams.IKE_OPTION_MOBIKE)
                .addIkeOption(IkeSessionParams.IKE_OPTION_INITIAL_CONTACT)
                .build()
            val esp = ChildSaProposal.Builder()
                .addEncryptionAlgorithm(SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16, SaProposal.KEY_LEN_AES_128)
                .addEncryptionAlgorithm(SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16, SaProposal.KEY_LEN_AES_256)
                .build()
            // Mirror Android's address and DNS requests. A v4-only pool is fine
            // even if the gateway hostname resolves only to an IPv6 address.
            val child = TunnelModeChildSessionParams.Builder()
                .addChildSaProposal(esp)
                .addInternalAddressRequest(OsConstants.AF_INET)
                .addInternalAddressRequest(OsConstants.AF_INET6)
                .addInternalDnsServerRequest(OsConstants.AF_INET)
                .addInternalDnsServerRequest(OsConstants.AF_INET6)
                .build()
            return IkeTunnelConnectionParams(ike, child)
        }

        fun provision(context: Context, settings: Settings, key: ByteArray): Intent? {
            val builder = if (settings.singleDevice == true) {
                Ikev2VpnProfile.Builder(singleDeviceParams(settings, key))
            } else {
                Ikev2VpnProfile.Builder(settings.server, settings.identity).setAuthPsk(key)
            }
            builder.setBypassable(false)
            if (Build.VERSION.SDK_INT >= 34) {
                builder.setAutomaticNattKeepaliveTimerEnabled(true)
            }
            return manager(context).provisionVpnProfile(builder.build())
        }
    }
}
