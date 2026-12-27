package com.yatharth.musitify.ui.elements

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.engine.DownloadJob
import com.yatharth.musitify.engine.DownloadStatus
import com.yatharth.musitify.engine.SyncItemProgress
import com.yatharth.musitify.network.SyncStatus
import com.yatharth.musitify.ui.theme.accentColor1
import com.yatharth.musitify.ui.theme.accentColor2
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary
import kotlinx.coroutines.delay

/** Current time, refreshed every [periodMs] so "Synced 2 min ago" stays true. */
@Composable
fun rememberNow(periodMs: Long = 15_000): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) {
        while (true) {
            now = System.currentTimeMillis()
            delay(periodMs)
        }
    }
    return now
}

/** "just now", "3 min ago", "2 h ago". */
fun relativeTime(at: Long, now: Long): String {
    val s = ((now - at) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "just now"
        s < 3_600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3_600} h ago"
        else -> "${s / 86_400} d ago"
    }
}

private fun changes(n: Int) = if (n == 1) "1 change" else "$n changes"

/**
 * Plain-language sync state: "Syncing…", "Synced just now", "Offline – 3 changes pending",
 * "Sync error, retrying in 20 s". Null while signed out / before the first run.
 */
fun syncSummary(status: SyncStatus, pending: Int, now: Long): String? = when (status) {
    SyncStatus.Idle -> null
    is SyncStatus.Pushing ->
        if (status.total > 0) "Uploading changes ${status.done}/${status.total}" else "Uploading changes…"
    is SyncStatus.Merging -> "Checking your library…"
    SyncStatus.Pulling -> "Checking for changes…"
    is SyncStatus.Applying -> "Applying changes ${status.done}/${status.total}"
    is SyncStatus.Done -> buildString {
        append("Synced ${relativeTime(status.at, now)}")
        if (pending > 0) append(" · ${changes(pending)} pending")
        status.snapshotError?.let { append(" (library check failed: $it)") }
    }
    is SyncStatus.Failed -> buildString {
        if (status.offline) {
            append("Offline")
            if (pending > 0) append(" – ${changes(pending)} pending")
        } else {
            append("Sync error, retrying")
        }
        val retryIn = status.retryAt?.let { ((it - now) / 1000).coerceAtLeast(0) }
        if (retryIn != null && retryIn > 0) append(if (status.offline) " · retrying in ${retryIn}s" else " in ${retryIn}s")
    }
}

/** "Downloading from your library · 3 of 12" (+ " · 1 failed"). */
fun syncDownloadsHeadline(job: DownloadJob): String = buildString {
    val total = job.total.coerceAtLeast(job.items.size)
    append(
        when (job.status) {
            DownloadStatus.QUEUED -> "Waiting to download from your library · $total songs"
            DownloadStatus.RUNNING -> "Downloading from your library · ${job.completed} of $total"
            DownloadStatus.COMPLETED -> "Downloaded from your library · ${total - job.failed} of $total"
            DownloadStatus.FAILED -> "Couldn't download from your library"
            DownloadStatus.CANCELLED -> "Library downloads cancelled · ${job.completed} of $total"
        }
    )
    if (job.failed > 0 && job.status != DownloadStatus.FAILED) append(" · ${job.failed} failed")
}

private val SyncItemProgress.label: String
    get() = title?.takeIf { it.isNotBlank() } ?: url

/**
 * Home header chip: passive sync state. Spins while syncing or downloading (with "↓ 3/12" for
 * the library downloads), shows the offline / error state in coral and otherwise "Synced 2 min
 * ago". Hidden while signed out. [onClick] reveals the downloads list.
 */
@Composable
fun SyncStatusChip(
    status: SyncStatus,
    pending: Int,
    syncJob: DownloadJob?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (status == SyncStatus.Idle) return
    val now = rememberNow()
    val downloading = syncJob?.isActive == true
    val spinning = status.isRunning || downloading
    val failed = status is SyncStatus.Failed

    val label = when {
        downloading -> "↓ ${syncJob!!.completed}/${syncJob.total}"
        status.isRunning -> "Syncing…"
        status is SyncStatus.Failed && status.offline ->
            if (pending > 0) "Offline · $pending pending" else "Offline"
        status is SyncStatus.Failed -> "Sync error · retrying"
        status is SyncStatus.Done && pending > 0 -> "$pending pending"
        status is SyncStatus.Done -> "Synced ${relativeTime(status.at, now)}"
        else -> "Synced"
    }
    val icon: ImageVector = when {
        spinning -> Icons.Outlined.Sync
        status is SyncStatus.Failed && status.offline -> Icons.Outlined.CloudOff
        failed -> Icons.Outlined.ErrorOutline
        pending > 0 -> Icons.Outlined.Schedule
        else -> Icons.Outlined.CloudDone
    }
    val transition = rememberInfiniteTransition(label = "sync")
    val angle by transition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1_200, easing = LinearEasing), RepeatMode.Restart),
        label = "syncAngle",
    )
    CustomButton(onClick = onClick, modifier = modifier) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = syncSummary(status, pending, now) ?: "Library sync",
                tint = if (failed) accentColor1 else cardBorder,
                modifier = Modifier.size(18.dp).let { if (spinning) it.rotate(angle) else it },
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (failed) accentColor1 else text,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp,
                maxLines = 1,
            )
            if (syncJob != null && syncJob.failed > 0) {
                Text(
                    text = "!${syncJob.failed}",
                    style = MaterialTheme.typography.labelMedium,
                    color = accentColor1,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The library-sync download in the downloads card: headline with "3 of 12", the song being
 * downloaded now with its own progress, the overall bar, then every song with its state
 * (collapsed to the first few).
 */
@Composable
fun SyncDownloadsBlock(
    job: DownloadJob,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    collapsedRows: Int = 4,
) {
    var expanded by remember { mutableStateOf(false) }
    val canRetry = job.status == DownloadStatus.FAILED || job.status == DownloadStatus.CANCELLED ||
        (job.status == DownloadStatus.COMPLETED && job.failed > 0)
    val current = job.items.filter { it.status == DownloadStatus.RUNNING }

    // Running first, then waiting, then failed, then done: what matters stays on top.
    val ordered = remember(job.items) {
        job.items.sortedBy {
            when (it.status) {
                DownloadStatus.RUNNING -> 0
                DownloadStatus.QUEUED -> 1
                DownloadStatus.FAILED -> 2
                DownloadStatus.CANCELLED -> 3
                DownloadStatus.COMPLETED -> 4
            }
        }
    }
    val visible = if (expanded) ordered else ordered.take(collapsedRows)
    val hidden = ordered.size - visible.size

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = syncDownloadsHeadline(job),
                    color = if (job.status == DownloadStatus.FAILED) accentColor1 else text,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (current.isNotEmpty()) {
                    Text(
                        text = "Now: " + current.joinToString(", ") { it.label },
                        color = textSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (job.status == DownloadStatus.FAILED) {
                    job.error?.let {
                        Text(it, color = textSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            when {
                job.isActive -> IconButton(onClick = onCancel, modifier = Modifier.handCursor()) {
                    Icon(Icons.Outlined.Close, contentDescription = "Cancel library downloads", tint = cardBorder)
                }
                canRetry -> IconButton(onClick = onRetry, modifier = Modifier.handCursor()) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Retry failed songs", tint = cardBorder)
                }
            }
        }
        if (job.isActive) {
            Spacer(Modifier.height(6.dp))
            val total = job.total.coerceAtLeast(1)
            LinearProgressIndicator(
                progress = { (job.completed.toFloat() / total).coerceIn(0f, 1f) },
                color = cardBorder,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(50)),
            )
        }
        Spacer(Modifier.height(4.dp))
        visible.forEach { SyncSongRow(it) }
        if (hidden > 0 || expanded && ordered.size > collapsedRows) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.align(Alignment.CenterHorizontally).handCursor(),
            ) {
                Text(
                    text = if (expanded) "Show less" else "Show $hidden more songs",
                    color = cardBorder,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun SyncSongRow(item: SyncItemProgress) {
    val (icon, tint) = when (item.status) {
        DownloadStatus.RUNNING -> Icons.Outlined.Download to cardBorder
        DownloadStatus.QUEUED -> Icons.Outlined.Schedule to textSecondary
        DownloadStatus.COMPLETED -> Icons.Outlined.Check to accentColor2
        DownloadStatus.FAILED -> Icons.Outlined.ErrorOutline to accentColor1
        DownloadStatus.CANCELLED -> Icons.Outlined.Close to textSecondary
    }
    val state = when (item.status) {
        DownloadStatus.RUNNING -> item.progress?.let { "${(it * 100).toInt()}%" } ?: "Downloading…"
        DownloadStatus.QUEUED -> "Queued"
        DownloadStatus.COMPLETED -> "Done"
        DownloadStatus.FAILED -> item.error?.let { "Failed · $it" } ?: "Failed"
        DownloadStatus.CANCELLED -> "Cancelled"
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = buildString {
                    append(item.label)
                    item.artist?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                },
                color = text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = state,
                color = if (item.status == DownloadStatus.FAILED) accentColor1 else textSecondary,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Failure messages can be long: keep the song title readable.
                modifier = Modifier.widthIn(max = 200.dp),
            )
        }
        if (item.status == DownloadStatus.RUNNING) {
            Spacer(Modifier.height(3.dp))
            val p = item.progress
            val barModifier = Modifier.fillMaxWidth().padding(start = 24.dp).height(3.dp).clip(RoundedCornerShape(50))
            if (p != null) {
                LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, color = cardBorder, modifier = barModifier)
            } else {
                LinearProgressIndicator(color = cardBorder, modifier = barModifier)
            }
        }
    }
}

/**
 * Settings: the sync state in words (errors in coral, never hidden), a bar for the phase in
 * progress, and the library downloads' progress when there are any.
 */
@Composable
fun SyncProgressSection(status: SyncStatus, pending: Int, syncJob: DownloadJob?, modifier: Modifier = Modifier) {
    val now = rememberNow(5_000)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = syncSummary(status, pending, now)
                ?: "Sync starts automatically once you're signed in.",
            style = MaterialTheme.typography.bodySmall,
            color = if (status is SyncStatus.Failed) accentColor1 else text,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (status is SyncStatus.Failed && !status.offline) {
            Text(
                text = status.message,
                style = MaterialTheme.typography.labelSmall,
                color = accentColor1,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (status) {
            is SyncStatus.Pushing -> PhaseBar("UPLOAD", status.done, status.total)
            is SyncStatus.Merging -> PhaseBar("LIBRARY", status.done, status.total)
            is SyncStatus.Applying -> PhaseBar("APPLY", status.done, status.total)
            SyncStatus.Pulling -> PhaseBar("CHECK", 0, 0)
            else -> Unit
        }
        if (syncJob != null) {
            FillBar(
                modifier = Modifier.fillMaxWidth(),
                label = "SONG DOWNLOADS",
                secondaryLabel = syncDownloadsHeadline(syncJob).substringAfter(" · ", ""),
                color = if (syncJob.failed > 0 && !syncJob.isActive) accentColor1 else accentColor2,
                value = syncJob.completed.toDouble(),
                max = syncJob.total.coerceAtLeast(1).toDouble(),
            )
            syncJob.items.firstOrNull { it.status == DownloadStatus.RUNNING }?.let {
                Text(
                    text = "Now downloading: ${it.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** `total <= 0` (unknown, e.g. while pulling) renders a full bar, as FillBar does. */
@Composable
private fun PhaseBar(label: String, done: Int, total: Int) {
    FillBar(
        modifier = Modifier.fillMaxWidth(),
        label = label,
        secondaryLabel = if (total > 0) "$done/$total" else "…",
        color = accentColor2,
        value = done.toDouble(),
        max = total.toDouble(),
    )
}
