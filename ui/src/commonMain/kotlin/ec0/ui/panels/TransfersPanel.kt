/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.widgets.EmptyState
import ec0.ui.widgets.SectionHeader
import ec0.ui.widgets.TransferRow
import ec0.ui.widgets.formatByteSize

private enum class TransferFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    DONE("Done"),
    FAILED("Failed"),
}

@Composable
fun TransfersPanel(bridge: UiBridge) {
    val transfers by bridge.transfers.collectAsState()
    var filter by remember { mutableStateOf(TransferFilter.ALL) }

    val incoming = transfers.count { it.direction == TransferDirection.INCOMING }
    val active = transfers.count { it.state == TransferState.RUNNING || it.state == TransferState.PENDING }
    val completedBytes = transfers.filter { it.state == TransferState.DONE }.sumOf { it.sizeBytes }
    val hasFinished = transfers.any {
        it.state == TransferState.DONE || it.state == TransferState.FAILED || it.state == TransferState.CANCELLED
    }
    val visible = remember(transfers, filter) {
        val rev = transfers.asReversed()
        when (filter) {
            TransferFilter.ALL -> rev
            TransferFilter.ACTIVE -> rev.filter { it.state == TransferState.RUNNING || it.state == TransferState.PENDING }
            TransferFilter.DONE -> rev.filter { it.state == TransferState.DONE }
            TransferFilter.FAILED -> rev.filter { it.state == TransferState.FAILED || it.state == TransferState.CANCELLED }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                SectionHeader("Transfers", badge = transfers.size.toString())
                Text(
                    buildString {
                        append("$active active · $incoming received")
                        if (transfers.size > incoming) append(" · ${transfers.size - incoming} sent")
                        if (completedBytes > 0L) append(" · ${formatByteSize(completedBytes)}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hasFinished) {
                FilledTonalButton(
                    onClick = bridge::clearFinishedTransfers,
                    shape = Ec0Shapes.pill,
                ) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Clear finished", maxLines = 1, softWrap = false)
                }
            }
        }
        if (transfers.isNotEmpty()) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                TransferFilter.entries.forEachIndexed { idx, f ->
                    SegmentedButton(
                        selected = filter == f,
                        onClick = { filter = f },
                        shape = SegmentedButtonDefaults.itemShape(idx, TransferFilter.entries.size),
                    ) {
                        Text(f.label, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
        if (visible.isEmpty()) {
            EmptyState(
                icon = Icons.Filled.SwapHoriz,
                title = if (transfers.isEmpty()) "No transfers yet" else "No ${filter.label.lowercase()} transfers",
                hint = "Files you send or receive appear here with live throughput and ETA",
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(visible, key = { it.id }) { item ->
                    TransferRow(
                        item = item,
                        compact = false,
                        onCancel = { bridge.cancelTransfer(item.id) },
                        onOpenFile = { path -> bridge.openCompletedTransfer(path, revealInFolder = false) },
                        onRevealFolder = { path -> bridge.openCompletedTransfer(path, revealInFolder = true) },
                    )
                }
            }
        }
    }
}
