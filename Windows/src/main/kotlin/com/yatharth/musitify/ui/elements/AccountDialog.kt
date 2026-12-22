package com.yatharth.musitify.ui.elements

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.auth.DeviceInfo
import com.yatharth.musitify.data.viewmodel.AccountViewModel
import com.yatharth.musitify.network.SyncManager
import com.yatharth.musitify.network.SyncStatus
import com.yatharth.musitify.ui.theme.accentColor3
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.itemsBg
import com.yatharth.musitify.ui.theme.primaryAction
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary
import org.koin.compose.viewmodel.koinViewModel

private sealed interface AccountPage {
    data object Main : AccountPage
    data object ChangePassword : AccountPage
    data object ConfirmLogout : AccountPage
    data class ConfirmRevoke(val device: DeviceInfo) : AccountPage
}

/**
 * The signed-in account (Android `AccountScreen`, as one dialog with pages so dialogs never
 * stack): who is signed in and where, sync, the account's devices (sign any of them out),
 * change password and log out. [onMessage] shows a toast after the dialog's actions.
 */
@Composable
fun AccountDialog(
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit = {},
    viewModel: AccountViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val syncStatus by viewModel.syncStatus.collectAsState()
    var page by remember { mutableStateOf<AccountPage>(AccountPage.Main) }

    LaunchedEffect(state.message) {
        state.message?.let {
            onMessage(it)
            viewModel.messageShown()
        }
    }

    when (val p = page) {
        AccountPage.Main -> MusitifyDialog(
            onDismissRequest = onDismiss,
            title = "ACCOUNT",
            confirmButton = { DialogCancelButton(onClick = onDismiss, label = "CLOSE", pill = true) },
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 340.dp, max = 480.dp)
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LabelValue("SIGNED IN AS", state.username.ifBlank { "—" })
                LabelValue("SERVER", state.serverUrl)

                AccountSection("SYNC")
                Text(syncLabel(syncStatus), style = MaterialTheme.typography.bodySmall, color = textSecondary)
                AuthButton(
                    label = if (syncStatus.isRunning) "SYNCING…" else "SYNC NOW",
                    onClick = viewModel::syncNow,
                    enabled = !syncStatus.isRunning,
                    modifier = Modifier.fillMaxWidth()
                )

                AccountSection("DEVICES")
                when {
                    state.loadingDevices && state.devices.isEmpty() ->
                        Text("Loading…", style = MaterialTheme.typography.bodySmall, color = textSecondary)
                    state.devicesError != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.devicesError!!, style = MaterialTheme.typography.bodySmall, color = danger, modifier = Modifier.weight(1f))
                        DialogCancelButton(onClick = viewModel::refreshDevices, label = "RETRY")
                    }
                    else -> state.devices.forEach { device ->
                        DeviceRow(device, onSignOut = { page = AccountPage.ConfirmRevoke(device) })
                    }
                }

                AccountSection("SECURITY")
                AuthButton(
                    label = "CHANGE PASSWORD",
                    primary = false,
                    onClick = {
                        viewModel.resetPasswordForm()
                        page = AccountPage.ChangePassword
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                AuthButton(
                    label = "LOG OUT",
                    destructive = true,
                    onClick = { page = AccountPage.ConfirmLogout },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        AccountPage.ChangePassword -> ChangePasswordPage(viewModel, onBack = { page = AccountPage.Main })

        AccountPage.ConfirmLogout -> MusitifyDialog(
            onDismissRequest = { page = AccountPage.Main },
            title = "LOG OUT?",
            confirmButton = {
                DialogDangerButton(label = "LOG OUT", pill = true, onClick = {
                    viewModel.logOut()
                    onDismiss()
                })
            },
            dismissButton = { DialogCancelButton(onClick = { page = AccountPage.Main }, pill = true) },
        ) {
            BodyText(
                "Your library stays on this computer. Changes you make while logged out are kept " +
                    "and sent the next time you log in to this account."
            )
        }

        is AccountPage.ConfirmRevoke -> MusitifyDialog(
            onDismissRequest = { page = AccountPage.Main },
            title = "SIGN OUT DEVICE?",
            confirmButton = {
                DialogDangerButton(label = "SIGN OUT", pill = true, onClick = {
                    viewModel.revoke(p.device)
                    if (p.device.current) onDismiss() else page = AccountPage.Main
                })
            },
            dismissButton = { DialogCancelButton(onClick = { page = AccountPage.Main }, pill = true) },
        ) {
            BodyText(
                if (p.device.current) "This is this computer. You'll be logged out here."
                else "${p.device.name.ifBlank { "That device" }} will have to log in again to sync."
            )
        }
    }
}

@Composable
private fun ChangePasswordPage(viewModel: AccountViewModel, onBack: () -> Unit) {
    val form by viewModel.password.collectAsState()
    LaunchedEffect(form.done) { if (form.done) onBack() }

    MusitifyDialog(
        onDismissRequest = { if (!form.busy) onBack() },
        title = "CHANGE PASSWORD",
        confirmButton = {
            DialogConfirmButton(
                label = if (form.busy) "SAVING…" else "CHANGE",
                onClick = viewModel::changePassword,
                pill = true,
            )
        },
        dismissButton = { DialogCancelButton(onClick = { if (!form.busy) onBack() }, pill = true) },
    ) {
        Column(
            modifier = Modifier.widthIn(min = 340.dp, max = 440.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AuthField(
                label = "CURRENT PASSWORD", value = form.current, onValueChange = viewModel::onCurrent,
                error = form.currentError, isPassword = true, onSubmit = viewModel::changePassword, enabled = !form.busy,
            )
            AuthField(
                label = "NEW PASSWORD", value = form.new, onValueChange = viewModel::onNew,
                error = form.newError, placeholder = "At least 8 characters", isPassword = true,
                onSubmit = viewModel::changePassword, enabled = !form.busy,
            )
            AuthField(
                label = "CONFIRM NEW PASSWORD", value = form.confirm, onValueChange = viewModel::onConfirm,
                error = form.confirmError, isPassword = true, onSubmit = viewModel::changePassword, enabled = !form.busy,
            )
            ShadowBox(bgColor = accentColor3.copy(alpha = 0.25f).compositeOver(itemsBg), alignment = Alignment.TopStart) {
                Text(
                    "Your other devices will be signed out and need the new password.",
                    style = MaterialTheme.typography.bodySmall,
                    color = text,
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                )
            }
            form.error?.let { Text(it, color = danger, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun DeviceRow(device: DeviceInfo, onSignOut: () -> Unit) {
    ShadowBox(alignment = Alignment.TopStart) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = device.name.ifBlank { "Unnamed device" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = text,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (device.current) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "THIS COMPUTER",
                            style = MaterialTheme.typography.labelSmall,
                            color = primaryAction,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.sp
                        )
                    }
                }
                Text(
                    text = if (device.current) "Active now" else "Active ${relativeTime(device.last_seen_at)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = textSecondary
                )
            }
            CustomButton(onClick = onSignOut, bgColor = danger.copy(alpha = 0.12f)) {
                Text(
                    text = "SIGN OUT",
                    style = MaterialTheme.typography.labelSmall,
                    color = danger,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun LabelValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = textSecondary, fontWeight = FontWeight.ExtraLight, letterSpacing = 1.sp)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = text, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun AccountSection(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = text,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 1.5.sp,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun BodyText(value: String) {
    Text(value, style = MaterialTheme.typography.bodyMedium, color = text, modifier = Modifier.widthIn(max = 420.dp))
}

private fun syncLabel(status: SyncStatus): String = when (status) {
    SyncStatus.Idle -> "Not synced yet this session"
    is SyncStatus.Done, is SyncStatus.Failed -> SyncManager.messageFor(status) ?: ""
    is SyncStatus.Pushing -> "Uploading changes ${status.done}/${status.total}"
    is SyncStatus.Merging -> "Fetching your library"
    SyncStatus.Pulling -> "Fetching changes"
    is SyncStatus.Applying -> "Applying changes ${status.done}/${status.total}"
}

/** last_seen_at only updates about hourly, so keep this coarse. */
private fun relativeTime(epochMs: Long): String {
    if (epochMs <= 0) return "a while ago"
    val minutes = (System.currentTimeMillis() - epochMs) / 60_000
    return when {
        minutes < 60 -> "within the hour"
        minutes < 24 * 60 -> "~${minutes / 60}h ago"
        minutes < 60 * 24 * 30 -> "~${minutes / (60 * 24)}d ago"
        else -> "~${minutes / (60 * 24 * 30)}mo ago"
    }
}
