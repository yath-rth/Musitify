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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.engine.DownloadJob
import com.yatharth.musitify.engine.DownloadStatus
import com.yatharth.musitify.network.SyncStatus
import com.yatharth.musitify.ui.theme.accentColor1
import com.yatharth.musitify.ui.theme.accentColor2
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.text

/** One-line, upper-case description of the sync phase ("PUSHING 50/120", "APPLYING 3/12", …). */
fun syncStatusLabel(status: SyncStatus): String? = when (status) {
    SyncStatus.Idle -> null
    is SyncStatus.Pushing -> if (status.total > 0) "PUSHING ${status.done}/${status.total}" else "PUSHING…"
    is SyncStatus.Merging -> if (status.total > 0) "MERGING LIBRARY ${status.done}/${status.total}" else "MERGING LIBRARY…"
    SyncStatus.Pulling -> "PULLING…"
    is SyncStatus.Applying -> "APPLYING ${status.done}/${status.total}"
    is SyncStatus.Done -> buildString {
        append("DONE")
        if (status.pushedFirst) append(" · PUSHED ${status.pushed}")
        if (status.merged > 0) append(" · MERGED ${status.merged}")
        append(" · PULLED ${status.pulled}")
        if (status.queuedDownloads > 0) append(" · DOWNLOADING ${status.queuedDownloads}")
        status.snapshotError?.let { append(" · ${it.uppercase()}") }
    }
    is SyncStatus.Failed -> "FAILED: ${status.message}"
}

/** "12/40" (+ " · 2 FAILED") for a SYNC download job. */
fun syncJobProgressLabel(job: DownloadJob): String = buildString {
    append("${job.completed}/${job.total}")
    if (job.failed > 0) append(" · ${job.failed} FAILED")
    when (job.status) {
        DownloadStatus.QUEUED -> append(" · WAITING")
        DownloadStatus.COMPLETED -> append(" · DONE")
        DownloadStatus.FAILED -> append(" · FAILED")
        DownloadStatus.CANCELLED -> append(" · CANCELLED")
        DownloadStatus.RUNNING -> Unit
    }
}

/**
 * Settings: live sync status line + a [FillBar] for the current phase, and the library-sync
 * download job's progress when there is one.
 */
@Composable
fun SyncProgressSection(status: SyncStatus, syncJob: DownloadJob?, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        syncStatusLabel(status)?.let { label ->
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (status is SyncStatus.Failed) accentColor1 else accentColor2,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.2.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (status) {
            is SyncStatus.Pushing -> PhaseBar("PUSH", status.done, status.total)
            is SyncStatus.Merging -> PhaseBar("MERGE", status.done, status.total)
            is SyncStatus.Applying -> PhaseBar("APPLY", status.done, status.total)
            SyncStatus.Pulling -> PhaseBar("PULL", 0, 0)
            else -> Unit
        }
        if (syncJob != null) {
            FillBar(
                modifier = Modifier.fillMaxWidth(),
                label = "SONG DOWNLOADS",
                secondaryLabel = syncJobProgressLabel(syncJob),
                color = if (syncJob.failed > 0 && !syncJob.isActive) accentColor1 else accentColor2,
                value = syncJob.completed.toDouble(),
                max = syncJob.total.coerceAtLeast(1).toDouble(),
            )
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

/**
 * Home header chip: a rotating sync icon + "3/12", shown while a sync runs or its download job
 * is active. [onClick] reveals the downloads list.
 */
@Composable
fun SyncIndicator(status: SyncStatus, syncJob: DownloadJob?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val jobActive = syncJob?.isActive == true
    if (!status.isRunning && !jobActive) return

    val label = when {
        status is SyncStatus.Pushing && status.total > 0 -> "↑ ${status.done}/${status.total}"
        status is SyncStatus.Applying -> "${status.done}/${status.total}"
        status is SyncStatus.Merging && status.total > 0 -> "${status.done}/${status.total}"
        status.isRunning -> "SYNC"
        syncJob != null -> "${syncJob.completed}/${syncJob.total}"
        else -> "SYNC"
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
                imageVector = Icons.Outlined.Sync,
                contentDescription = "Library sync in progress",
                tint = cardBorder,
                modifier = Modifier.size(18.dp).rotate(angle),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = text,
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
