package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.AgentInstallPhase
import com.galiais.agent.engine.AgentInstallProgress
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentRuntimeStatus
import com.galiais.agent.engine.CliUpdateState
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolTextRole
import java.util.Locale

// The hub mirrors CLI installation state for the status badge. Only the CLI has byte progress.
internal fun AgentRuntimeStatus.showInstallationProgress(manifest: AgentManifest): Boolean =
    !manifest.managedCli && manifest.id == id &&
        (installation?.phase?.let { it != AgentInstallPhase.COMPLETED } ?: installing)

@Composable
internal fun AgentInstallProgressView(manifest: AgentManifest, status: AgentRuntimeStatus) {
    if (!status.showInstallationProgress(manifest)) return
    val installation = status.installation
    val phase = installation?.phase
    if (phase != null && !phase.active) {
        if (phase != AgentInstallPhase.FAILED || (status.installError ?: status.error).isNullOrBlank()) {
            Text(phase.label, style = SolTheme.typography.bodySmall,
                color = if (phase == AgentInstallPhase.FAILED) G.danger else G.inkMuted)
        }
        return
    }
    InstallProgress(
        id = status.id,
        title = phase?.label ?: "正在安装",
        counter = installation?.let { "步骤 ${it.step}/${AgentInstallProgress.STEP_COUNT}" },
    )
}

internal fun CliUpdateState.downloadFraction(): Float? {
    val total = totalBytes?.takeIf { it > 0L && phase == "downloading" } ?: return null
    return (downloadedBytes.coerceIn(0L, total).toDouble() / total).toFloat()
}

private fun Long.megabytes() = String.format(Locale.ROOT, "%.1f", coerceAtLeast(0L) / 1048576.0)

internal fun CliUpdateState.transferSummary(): String? {
    if (phase != "downloading" || downloadedBytes <= 0L) return null
    return buildString {
        append(downloadedBytes.megabytes())
        totalBytes?.takeIf { it > 0L }?.let { append(" / ").append(it.megabytes()) }
        append(" MB")
        when {
            speedBytesPerSec >= 1048576L -> append(" · ").append(speedBytesPerSec.megabytes()).append(" MB/s")
            speedBytesPerSec >= 1024L -> append(" · ").append(speedBytesPerSec / 1024L).append(" KB/s")
        }
    }
}

@Composable
internal fun CliInstallProgress(state: CliUpdateState) {
    val fraction = state.downloadFraction()
    val version = state.latestVersion?.takeIf { state.installing && state.phase != "cancelling" && it.isNotBlank() }
    InstallProgress(
        id = state.id,
        title = if (version == null) state.label else "${state.label} $version",
        fraction = fraction,
        counter = fraction?.let { "${(it * 100).toInt()}%" },
        transfer = state.transferSummary(),
        detail = state.detail?.takeIf { it.isNotBlank() && it != state.label },
    )
}

@Composable
private fun InstallProgress(
    id: String,
    title: String,
    fraction: Float? = null,
    counter: String? = null,
    transfer: String? = null,
    detail: String? = null,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(6.dp))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, modifier = Modifier.weight(1f), style = SolTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium, color = G.ink)
            if (counter != null) Text(counter, style = SolTextRole.Metadata.style(), color = G.accent)
        }
        SolLinearProgress(
            modifier = Modifier.testTag("install-progress-$id"),
            progress = fraction,
            height = 3.dp,
            trackColor = G.border.copy(alpha = 0.6f),
        )
        if (transfer != null || detail != null) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (transfer != null) Text(transfer, style = SolTextRole.Metadata.style(), color = G.inkMuted)
                if (detail != null) Text(detail, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }
        }
    }
}
