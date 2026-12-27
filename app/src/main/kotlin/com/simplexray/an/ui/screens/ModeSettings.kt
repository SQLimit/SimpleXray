package com.simplexray.an.ui.screens

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.simplexray.an.R
import com.simplexray.an.service.NativeIpsec
import com.simplexray.an.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModeSettings(
    mainViewModel: MainViewModel,
    ipsecMode: Boolean,
    switchingMode: Boolean
) {
    val configured by mainViewModel.ipsecConfigured.collectAsStateWithLifecycle()
    val running by mainViewModel.isServiceEnabled.collectAsStateWithLifecycle()
    val supported = mainViewModel.ipsecSupported
    val inUse = ipsecMode && running
    val needsProfile = ipsecMode && !configured
    val canDelete = supported && configured && !ipsecMode && !running && !switchingMode
    var editing by remember { mutableStateOf(false) }
    // Drop the pending confirmation if the service starts or the mode changes.
    var confirmDelete by remember(canDelete) { mutableStateOf(false) }

    // Keep this launcher registered when the editor closes and Android asks for consent.
    val consent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        mainViewModel.completeIpsecConsent(result.resultCode == Activity.RESULT_OK)
    }

    PreferenceCategoryTitle(stringResource(R.string.mode_title))
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = !ipsecMode,
                enabled = !switchingMode,
                onClick = { if (ipsecMode) mainViewModel.switchMode(false) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
            ) { Text(stringResource(R.string.mode_xray)) }
            SegmentedButton(
                selected = ipsecMode,
                enabled = supported && !switchingMode,
                onClick = {
                    if (!configured) editing = true
                    else if (!ipsecMode) mainViewModel.switchMode(true)
                },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
            ) { Text(stringResource(R.string.mode_ikev2)) }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (switchingMode) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            Text(
                text = stringResource(when {
                    switchingMode -> R.string.mode_switching
                    !supported -> R.string.mode_unsupported
                    needsProfile -> R.string.mode_missing
                    inUse -> R.string.mode_ipsec_connected
                    ipsecMode -> R.string.mode_ipsec_summary
                    else -> R.string.mode_xray_summary
                }),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (needsProfile && supported && !switchingMode) {
                TextButton(onClick = { editing = true }) {
                    Text(stringResource(R.string.mode_set_up))
                }
            }
        }

        if (supported && (ipsecMode || configured)) {
            Text(
                text = stringResource(R.string.mode_automation_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (supported && configured && !switchingMode) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.mode_profile),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(
                            when {
                                mainViewModel.ipsecNeedsResave -> R.string.ipsec_resave
                                mainViewModel.ipsecSingleDevice -> R.string.ipsec_single_device_saved
                                else -> R.string.mode_saved
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                TextButton(enabled = !inUse, onClick = { editing = true }) {
                    Text(stringResource(R.string.mode_edit))
                }
                TextButton(
                    enabled = canDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { confirmDelete = true }
                ) {
                    Text(stringResource(R.string.mode_delete))
                }
            }
            if (!canDelete) {
                Text(
                    text = stringResource(
                        if (ipsecMode) R.string.mode_delete_switch else R.string.mode_delete_stop
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    if (confirmDelete && canDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.mode_delete_title)) },
            text = { Text(stringResource(R.string.mode_delete_message)) },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        mainViewModel.forgetIpsec()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.mode_delete))
                }
            }
        )
    }

    if (editing && supported) {
        IpsecEditor(
            initialServer = mainViewModel.ipsecServer,
            initialIdentity = mainViewModel.ipsecIdentity,
            initialSingleDevice = mainViewModel.ipsecSingleDevice,
            replacing = configured,
            canSave = !switchingMode && !inUse,
            onDismiss = { editing = false },
            onSave = { server, identity, psk, singleDevice ->
                editing = false
                mainViewModel.requestIpsec(server, identity, psk, singleDevice) { intent ->
                    try {
                        consent.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        mainViewModel.completeIpsecConsent(false)
                    } catch (_: IllegalStateException) {
                        // The settings screen may have closed while the old tunnel was stopping.
                        mainViewModel.completeIpsecConsent(false)
                    }
                }
            }
        )
    }
}

@Composable
private fun IpsecEditor(
    initialServer: String,
    initialIdentity: String,
    initialSingleDevice: Boolean,
    replacing: Boolean,
    canSave: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String, String, Boolean) -> Unit
) {
    var server by remember { mutableStateOf(initialServer) }
    var identity by remember { mutableStateOf(initialIdentity) }
    var singleDevice by remember { mutableStateOf(initialSingleDevice) }
    val validForMode = remember(singleDevice, server, identity) {
        !singleDevice || NativeIpsec.supportsSingleDevice(server.trim(), identity.trim())
    }
    // Never restore a pre-shared key from saved state or an existing profile.
    var psk by remember { mutableStateOf("") }

    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mode_profile)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(stringResource(
                    if (replacing) R.string.mode_replace_profile else R.string.mode_create_profile
                ))
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mode_server)) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )
                OutlinedTextField(
                    value = identity,
                    onValueChange = { identity = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mode_identity)) },
                    supportingText = { Text(stringResource(R.string.mode_identity_help)) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )
                Row(
                    modifier = Modifier.fillMaxWidth().toggleable(singleDevice, role = Role.Switch) {
                        singleDevice = it
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(R.string.ipsec_single_device), Modifier.weight(1f))
                    Switch(checked = singleDevice, onCheckedChange = null)
                }
                Text(
                    text = stringResource(R.string.ipsec_single_device_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!validForMode) {
                    Text(
                        text = stringResource(R.string.ipsec_single_device_invalid),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                OutlinedTextField(
                    value = psk,
                    onValueChange = { psk = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mode_psk)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done
                    ),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave && validForMode && server.isNotBlank() &&
                    identity.isNotBlank() && psk.isNotBlank(),
                onClick = {
                    onSave(server.trim(), identity.trim(), psk, singleDevice)
                    psk = ""
                }
            ) {
                Text(stringResource(R.string.mode_save_select))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
