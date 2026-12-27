package com.yatharth.musitify.ui.elements

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SyncProblem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yatharth.musitify.network.SyncIndicator
import com.yatharth.musitify.ui.theme.adaptiveTypography
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.text

/**
 * Passive sync status for the top bar. Sync runs by itself; tapping opens the account
 * screen, where the full status (and any error) is spelled out.
 */
@Composable
fun SyncStatusChip(
    indicator: SyncIndicator,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (indicator is SyncIndicator.SignedOut) return
    val (icon, short) = shortStatus(indicator)
    CustomButton(onClick = onClick, modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .padding(horizontal = 8.dp, vertical = 8.dp)
                .semantics { contentDescription = "Sync: ${syncDetail(indicator)}" }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (indicator is SyncIndicator.Retrying) danger else cardBorder,
                modifier = Modifier.size(20.dp)
            )
            // Nothing to say when all is well; the icon is enough.
            if (short != null) {
                Text(
                    text = short,
                    color = text,
                    style = adaptiveTypography().labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
        }
    }
}

private fun shortStatus(indicator: SyncIndicator): Pair<ImageVector, String?> = when (indicator) {
    SyncIndicator.SignedOut, SyncIndicator.Synced -> Icons.Outlined.CloudDone to null
    is SyncIndicator.Syncing -> Icons.Outlined.Sync to "Syncing"
    is SyncIndicator.Offline ->
        Icons.Outlined.CloudOff to if (indicator.pending > 0) "Offline · ${indicator.pending}" else "Offline"
    is SyncIndicator.Retrying -> Icons.Outlined.SyncProblem to "Retrying"
}

/** The full sentence, for the account screen and accessibility. */
fun syncDetail(indicator: SyncIndicator): String = when (indicator) {
    SyncIndicator.SignedOut -> "Signed out"
    SyncIndicator.Synced -> "Synced · changes are sent as you make them"
    is SyncIndicator.Syncing -> "Syncing… ${indicator.step}"
    is SyncIndicator.Offline ->
        if (indicator.pending > 0) "Offline · ${changes(indicator.pending)} pending, sent when you're back online"
        else "Offline · will sync when you're back online"
    is SyncIndicator.Retrying ->
        "Sync error, retrying · ${indicator.message}" +
            if (indicator.pending > 0) " (${changes(indicator.pending)} pending)" else ""
}

private fun changes(n: Int) = if (n == 1) "1 change" else "$n changes"
