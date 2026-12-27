package com.yatharth.musitify.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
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
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.yatharth.musitify.auth.DeviceInfo
import com.yatharth.musitify.data.viewmodel.AccountViewModel
import com.yatharth.musitify.network.SyncStatus
import com.yatharth.musitify.ui.elements.AuthButton
import com.yatharth.musitify.ui.elements.AuthField
import com.yatharth.musitify.ui.elements.CustomButton
import com.yatharth.musitify.ui.elements.MusitifyDialog
import com.yatharth.musitify.ui.elements.ShadowBox
import com.yatharth.musitify.ui.elements.SyncDownloadsCard
import com.yatharth.musitify.ui.theme.adaptiveTypography
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.dotGridBackground
import com.yatharth.musitify.ui.theme.primaryAction
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary

@Composable
fun AccountScreen(
    onBack: () -> Unit,
    viewModel: AccountViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val syncStatus by viewModel.syncStatus.collectAsState()
    val syncDownloads by viewModel.syncDownloads.collectAsState()
    var showPasswordDialog by remember { mutableStateOf(false) }
    var deviceToRevoke by remember { mutableStateOf<DeviceInfo?>(null) }
    var confirmLogout by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .dotGridBackground()
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CustomButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = cardBorder,
                        modifier = Modifier.padding(8.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                SectionTitle("ACCOUNT")
            }

            ShadowBox(alignment = Alignment.TopStart) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LabelValue("SIGNED IN AS", state.username)
                    LabelValue("SERVER", state.serverUrl)
                    LabelValue("SYNC", syncLabel(syncStatus))
                    AuthButton(
                        label = if (syncStatus is SyncStatus.Running) "SYNCING…" else "SYNC NOW",
                        onClick = viewModel::syncNow,
                        enabled = syncStatus !is SyncStatus.Running,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (!syncDownloads.isEmpty) {
                SyncDownloadsCard(downloads = syncDownloads, modifier = Modifier.fillMaxWidth())
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("DEVICES", Modifier.weight(1f))
                CustomButton(onClick = viewModel::refreshDevices) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = "Refresh devices",
                        tint = cardBorder,
                        modifier = Modifier.padding(6.dp)
                    )
                }
            }
            when {
                state.devicesError != null -> Text(state.devicesError!!, color = danger, style = adaptiveTypography().bodySmall)
                state.loadingDevices && state.devices.isEmpty() ->
                    Text("Loading…", color = textSecondary, style = adaptiveTypography().bodySmall)
            }
            state.devices.forEach { device ->
                DeviceRow(device = device, onSignOut = { deviceToRevoke = device })
            }

            SectionTitle("SECURITY")
            AuthButton(
                label = "CHANGE PASSWORD",
                onClick = { viewModel.resetPasswordForm(); showPasswordDialog = true },
                primary = false,
                modifier = Modifier.fillMaxWidth()
            )
            AuthButton(
                label = "LOG OUT",
                onClick = { confirmLogout = true },
                destructive = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Logging out keeps your downloaded songs on this device.",
                style = adaptiveTypography().labelSmall,
                color = textSecondary
            )
            Spacer(Modifier.padding(8.dp))
        }

        state.message?.let { message ->
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(3000)
                viewModel.messageShown()
            }
            Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                ShadowBox {
                    Text(
                        message,
                        style = adaptiveTypography().bodyMedium,
                        color = text,
                        modifier = Modifier.fillMaxWidth().padding(14.dp)
                    )
                }
            }
        }
    }

    if (showPasswordDialog) {
        ChangePasswordDialog(viewModel = viewModel, onDismiss = { showPasswordDialog = false })
    }

    deviceToRevoke?.let { device ->
        ConfirmDialog(
            title = if (device.current) "LOG OUT?" else "SIGN OUT DEVICE?",
            body = if (device.current) "This device will be signed out."
            else "${device.name.ifBlank { device.device_id }} will be signed out the next time it syncs.",
            confirmLabel = "SIGN OUT",
            onConfirm = { viewModel.revoke(device); deviceToRevoke = null },
            onDismiss = { deviceToRevoke = null }
        )
    }

    if (confirmLogout) {
        ConfirmDialog(
            title = "LOG OUT?",
            body = "Your downloaded songs stay on this device. Changes you make while logged out sync when you log back in to this account.",
            confirmLabel = "LOG OUT",
            onConfirm = { confirmLogout = false; viewModel.logOut() },
            onDismiss = { confirmLogout = false }
        )
    }
}

@Composable
private fun DeviceRow(device: DeviceInfo, onSignOut: () -> Unit) {
    ShadowBox(alignment = Alignment.TopStart) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = device.name.ifBlank { device.device_id },
                        style = adaptiveTypography().bodyMedium,
                        color = text,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (device.current) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "THIS DEVICE",
                            style = adaptiveTypography().labelSmall,
                            color = text,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier
                                .background(primaryAction.copy(alpha = 0.25f), RoundedCornerShape(3.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = if (device.current) "Active now" else "Active ${relativeTime(device.last_seen_at)}",
                    style = adaptiveTypography().labelSmall,
                    color = textSecondary
                )
            }
            CustomButton(onClick = onSignOut, bgColor = danger.copy(alpha = 0.12f)) {
                Text(
                    text = "SIGN OUT",
                    style = adaptiveTypography().labelSmall,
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
private fun ChangePasswordDialog(viewModel: AccountViewModel, onDismiss: () -> Unit) {
    val form by viewModel.password.collectAsState()
    LaunchedEffect(form.done) { if (form.done) onDismiss() }

    MusitifyDialog(
        onDismissRequest = { if (!form.busy) onDismiss() },
        title = { SectionTitle("CHANGE PASSWORD") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Your other devices will be signed out and need the new password.",
                    style = adaptiveTypography().bodySmall,
                    color = textSecondary
                )
                AuthField(
                    label = "CURRENT PASSWORD",
                    value = form.current,
                    onValueChange = viewModel::onCurrent,
                    error = form.currentError,
                    isPassword = true,
                    contentType = ContentType.Password,
                    enabled = !form.busy
                )
                AuthField(
                    label = "NEW PASSWORD",
                    value = form.new,
                    onValueChange = viewModel::onNew,
                    error = form.newError,
                    placeholder = "At least 8 characters",
                    isPassword = true,
                    contentType = ContentType.NewPassword,
                    enabled = !form.busy
                )
                AuthField(
                    label = "CONFIRM NEW PASSWORD",
                    value = form.confirm,
                    onValueChange = viewModel::onConfirm,
                    error = form.confirmError,
                    isPassword = true,
                    contentType = ContentType.NewPassword,
                    imeAction = ImeAction.Done,
                    onImeAction = viewModel::changePassword,
                    enabled = !form.busy
                )
                form.error?.let { Text(it, color = danger, style = adaptiveTypography().bodySmall) }
            }
        },
        confirmButton = {
            DialogButton(if (form.busy) "SAVING…" else "CHANGE", primary = true) {
                if (!form.busy) viewModel.changePassword()
            }
        },
        dismissButton = { DialogButton("CANCEL") { if (!form.busy) onDismiss() } }
    )
}

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    MusitifyDialog(
        onDismissRequest = onDismiss,
        title = { SectionTitle(title) },
        text = { Text(body, style = adaptiveTypography().bodyMedium, color = text) },
        confirmButton = { DialogButton(confirmLabel, destructive = true, onClick = onConfirm) },
        dismissButton = { DialogButton("CANCEL", onClick = onDismiss) }
    )
}

@Composable
private fun DialogButton(
    label: String,
    primary: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    CustomButton(
        onClick = onClick,
        bgColor = when {
            destructive -> danger.copy(alpha = 0.15f)
            primary -> primaryAction.copy(alpha = 0.2f)
            else -> com.yatharth.musitify.ui.theme.itemsBg
        }
    ) {
        Text(
            text = label,
            style = adaptiveTypography().labelMedium,
            color = if (destructive) danger else text,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.2.sp,
            modifier = Modifier.padding(10.dp)
        )
    }
}

@Composable
private fun SectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = adaptiveTypography().labelLarge,
        color = text,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 2.sp,
        modifier = modifier
    )
}

@Composable
private fun LabelValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = adaptiveTypography().labelSmall, color = textSecondary, fontWeight = FontWeight.ExtraLight, letterSpacing = 1.sp)
        Text(value, style = adaptiveTypography().bodyMedium, color = text, fontWeight = FontWeight.ExtraBold)
    }
}

internal fun syncLabel(status: SyncStatus): String = when (status) {
    SyncStatus.Idle -> "Not synced yet this session"
    is SyncStatus.Running -> status.step
    is SyncStatus.Done -> "Up to date · sent ${status.pushed}, received ${status.pulled}"
    is SyncStatus.Failed -> status.message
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
