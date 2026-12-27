package com.simplexray.an.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.simplexray.an.R
import com.simplexray.an.prefs.WifiVpnSettings
import com.simplexray.an.service.WifiMonitorLog
import com.simplexray.an.service.WifiVpnMonitorService

private enum class WifiLocationAccess { NO_PRECISE, FOREGROUND, BACKGROUND }

@Composable
internal fun TrustedWifiSettings(
    vpnDisabled: Boolean,
    ipsecMode: Boolean,
    switchingMode: Boolean
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(WifiVpnSettings.isEnabled(context)) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var draftEnabled by rememberSaveable { mutableStateOf(false) }
    var draftRules by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }

    fun hasPreciseLocation(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    fun locationAccess() = when {
        !hasPreciseLocation() -> WifiLocationAccess.NO_PRECISE
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED -> WifiLocationAccess.BACKGROUND
        else -> WifiLocationAccess.FOREGROUND
    }

    var access by remember(context) { mutableStateOf(locationAccess()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        access = locationAccess()
        if (error == R.string.wifi_vpn_location_permission && hasPreciseLocation()) error = null
        if (error == R.string.wifi_vpn_location_disabled && isLocationEnabled()) error = null
    }

    fun openAppSettings() {
        val appUri = Uri.fromParts("package", context.packageName, null)
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri))
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    fun commit() {
        val newlyEnabled = draftEnabled && !enabled
        val savedRules = WifiVpnSettings.rulesText(context)
        WifiVpnSettings.save(context, draftEnabled, draftRules)
        if (!WifiVpnMonitorService.sync(context) && draftEnabled) {
            WifiVpnSettings.save(context, enabled, savedRules)
            error = R.string.wifi_vpn_monitor_failed
            return
        }
        enabled = draftEnabled
        editing = false
        if (newlyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (ipsecMode || VpnService.prepare(context) == null) {
            commit()
        } else {
            error = R.string.wifi_vpn_vpn_permission
        }
    }

    fun saveWithVpnPermission() {
        // A platform profile gets consent during provisioning, not from VpnService.
        val request = if (ipsecMode) null else VpnService.prepare(context)
        if (request == null) commit() else vpnPermission.launch(request)
    }

    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        access = locationAccess()
        when {
            !hasPreciseLocation() -> error = R.string.wifi_vpn_location_permission
            !isLocationEnabled() -> error = R.string.wifi_vpn_location_disabled
            else -> saveWithVpnPermission()
        }
    }

    fun save() {
        val rules = try {
            WifiVpnSettings.parseRules(draftRules)
        } catch (_: IllegalArgumentException) {
            error = R.string.wifi_vpn_rules_invalid
            return
        }

        when {
            !draftEnabled -> commit()
            vpnDisabled -> error = R.string.wifi_vpn_core_only
            rules.isEmpty() -> error = R.string.wifi_vpn_rules_empty
            !hasPreciseLocation() -> locationPermission.launch(arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            ))
            !isLocationEnabled() -> error = R.string.wifi_vpn_location_disabled
            else -> saveWithVpnPermission()
        }
    }

    ListItem(
        modifier = Modifier.clickable(enabled = !switchingMode) {
            draftEnabled = enabled
            draftRules = WifiVpnSettings.rulesText(context)
            error = null
            editing = true
        },
        headlineContent = { Text(stringResource(R.string.wifi_vpn_title)) },
        supportingContent = {
            Text(stringResource(when {
                enabled && vpnDisabled -> R.string.wifi_vpn_core_only
                enabled && access == WifiLocationAccess.NO_PRECISE -> R.string.wifi_vpn_location_permission
                enabled && !isLocationEnabled() -> R.string.wifi_vpn_location_disabled
                enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    access == WifiLocationAccess.FOREGROUND -> R.string.wifi_vpn_recovery_summary
                enabled -> R.string.wifi_vpn_summary_enabled
                else -> R.string.wifi_vpn_summary_disabled
            }))
        },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }
    )

    if (!editing) return

    var recentEvents by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text(stringResource(R.string.wifi_vpn_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(draftEnabled, role = Role.Switch) {
                            draftEnabled = it
                            error = null
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(R.string.wifi_vpn_toggle), Modifier.weight(1f))
                    Switch(checked = draftEnabled, onCheckedChange = null)
                }
                OutlinedTextField(
                    value = draftRules,
                    onValueChange = {
                        draftRules = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.wifi_vpn_rules_label)) },
                    supportingText = { Text(stringResource(R.string.wifi_vpn_rules_format)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 7,
                    isError = error == R.string.wifi_vpn_rules_invalid ||
                        error == R.string.wifi_vpn_rules_empty
                )
                Text(stringResource(R.string.wifi_vpn_requirements))
                if (draftEnabled && !vpnDisabled) {
                    // Android 11+ requires background location to recover from a background start.
                    // Granting it is optional and separate from saving the Wi-Fi rules.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        when (access) {
                            WifiLocationAccess.NO_PRECISE -> Text(stringResource(R.string.wifi_vpn_recovery_first))
                            WifiLocationAccess.BACKGROUND -> Text(stringResource(R.string.wifi_vpn_recovery_granted))
                            WifiLocationAccess.FOREGROUND -> {
                                Text(stringResource(R.string.wifi_vpn_recovery_explanation))
                                TextButton(onClick = ::openAppSettings) {
                                    Text(stringResource(R.string.wifi_vpn_open_app_permissions))
                                }
                            }
                        }
                    }
                    if (enabled) {
                        TextButton(onClick = {
                            recentEvents = if (recentEvents == null) {
                                WifiMonitorLog.recent(context)
                            } else null
                        }) {
                            Text(stringResource(
                                if (recentEvents == null) R.string.wifi_vpn_recent_events
                                else R.string.wifi_vpn_hide_events
                            ))
                        }
                        recentEvents?.let { lines ->
                            SelectionContainer {
                                Text(
                                    if (lines.isBlank()) stringResource(R.string.wifi_vpn_no_events) else lines,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
                error?.let { message ->
                    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                }
                if (error == R.string.wifi_vpn_location_disabled) {
                    TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }) { Text(stringResource(R.string.wifi_vpn_open_location_settings)) }
                } else if (error == R.string.wifi_vpn_location_permission) {
                    TextButton(onClick = ::openAppSettings) { Text(stringResource(R.string.wifi_vpn_open_app_permissions)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::save, enabled = !switchingMode) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = { editing = false }) { Text(stringResource(R.string.cancel)) }
        }
    )
}
