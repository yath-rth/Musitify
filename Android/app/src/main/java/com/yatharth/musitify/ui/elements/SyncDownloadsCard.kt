package com.yatharth.musitify.ui.elements

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.service.SyncDownload
import com.yatharth.musitify.service.SyncDownloadState
import com.yatharth.musitify.service.SyncDownloads
import com.yatharth.musitify.ui.theme.adaptiveTypography
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary

/**
 * What sync is downloading from the account: "3 of 12", the song(s) in progress and a bar.
 * Tap "Show all" to list every song in the batch. Callers hide it when [downloads] is empty.
 */
@Composable
fun SyncDownloadsCard(
    downloads: SyncDownloads,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val total = downloads.total
    val finished = downloads.finished
    val current = downloads.active.firstOrNull()

    ShadowBox(modifier = modifier, alignment = Alignment.TopStart) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = if (downloads.isActive) "FROM YOUR LIBRARY · $finished OF $total"
                else "FROM YOUR LIBRARY · DONE",
                color = text,
                style = adaptiveTypography().labelLarge,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )

            val subtitle = when {
                current != null -> "Downloading ${current.label()}" +
                    if (downloads.active.size > 1) " +${downloads.active.size - 1} more" else ""
                downloads.isActive -> "Waiting to download…"
                downloads.failed > 0 -> "${total - downloads.failed} added · ${downloads.failed} failed"
                else -> "Added $total song${if (total == 1) "" else "s"}"
            }
            Text(
                text = subtitle,
                color = textSecondary,
                style = adaptiveTypography().labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { if (total == 0) 0f else finished.toFloat() / total },
                color = cardBorder,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    .clip(RoundedCornerShape(50))
            )

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                // Downloading first, then waiting, then finished.
                downloads.items
                    .sortedBy {
                        when (it.state) {
                            SyncDownloadState.DOWNLOADING -> 0
                            SyncDownloadState.QUEUED -> 1
                            else -> 2
                        }
                    }
                    .forEach { SyncDownloadRow(it) }
            }
            if (total > 1) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = if (expanded) "Show less" else "Show all $total",
                        color = cardBorder,
                        style = adaptiveTypography().labelMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncDownloadRow(item: SyncDownload) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp)
    ) {
        val (icon, description) = when (item.state) {
            SyncDownloadState.QUEUED -> Icons.Outlined.Schedule to "Waiting"
            SyncDownloadState.DOWNLOADING -> Icons.Outlined.CloudDownload to "Downloading"
            SyncDownloadState.DONE -> Icons.Outlined.CheckCircle to "Done"
            SyncDownloadState.FAILED -> Icons.Outlined.ErrorOutline to "Failed"
        }
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (item.state == SyncDownloadState.FAILED) danger else cardBorder,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                color = if (item.state.isFinished) textSecondary else text,
                style = adaptiveTypography().bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            item.artist?.let {
                Text(
                    text = it,
                    color = textSecondary,
                    style = adaptiveTypography().labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun SyncDownload.label() = if (artist != null) "$title · $artist" else title
