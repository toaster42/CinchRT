package com.cinchrt.app.ui.benchmark

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.ui.models.HighRamConfirmationDialog
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun BenchmarkScreen(
    viewModel: BenchmarkViewModel,
    isExpanded: Boolean,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val platformUiActions = LocalPlatformUiActions.current
    val coroutineScope = rememberCoroutineScope()
    // Persist runId across configuration changes (e.g. Pixel Fold fold/unfold while SAF picker is open).
    var pendingSafExportRunId by rememberSaveable { mutableStateOf<String?>(null) }
    var controlsOpen by rememberSaveable { mutableStateOf(false) }

    uiState.pendingHighRamModel?.let { model ->
        val estimatedMb = model.estimatedRamMb
            ?: (model.fileSizeBytes / (1024L * 1024L)).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        HighRamConfirmationDialog(
            modelName = model.displayName,
            estimatedRamMb = estimatedMb,
            deviceTotalRamMb = uiState.deviceTotalRamMb,
            actionLabel = "Run Benchmark Anyway",
            onConfirm = viewModel::confirmHighRamBenchmark,
            onDismiss = viewModel::dismissHighRamConfirmation,
        )
    }

    val launchCreateReport = platformUiActions.rememberCreateFilePicker(
        mimeType = "application/json",
    ) { destinationRef ->
        val runId = pendingSafExportRunId
        pendingSafExportRunId = null
        if (destinationRef != null && runId != null) {
            val currentState = viewModel.uiState.value
            val report = currentState.historyReports.firstOrNull { it.runId == runId }
                ?: currentState.latestReport?.takeIf { it.runId == runId }
            if (report != null) {
                viewModel.saveExportToDestination(
                    destinationRef = destinationRef,
                    report = report,
                    savedMessage = platformUiActions.benchmarkSavedMessage(report.runId),
                )
            } else {
                viewModel.reportExportFailure(
                    "Benchmark report $runId is no longer available for export.",
                )
            }
        }
    }

    val onShareReport: (BenchmarkReport) -> Unit = { report ->
        coroutineScope.launch {
            viewModel.writeShareExportFile(report).fold(
                onSuccess = { exportFile ->
                    viewModel.reportSharePrepared(exportFile.name)
                    if (platformUiActions.supportsBenchmarkShare) {
                        val displayName = resolveModelDisplayName(
                            modelId = report.modelId,
                            installedModels = viewModel.uiState.value.installedModels,
                        )
                        platformUiActions.shareFile(
                            filePath = exportFile.absolutePath,
                            mimeType = "application/json",
                            subject = "CinchRT Benchmark $displayName (${report.requestedBackend.name})",
                            chooserTitle = "Share Benchmark JSON",
                        ).onFailure { err ->
                            viewModel.reportExportFailure(
                                err.message ?: "Unable to share benchmark report.",
                            )
                        }
                    } else {
                        platformUiActions.copyToClipboard(
                            label = "Benchmark JSON",
                            text = viewModel.buildExportJson(report),
                        )
                    }
                },
                onFailure = { err ->
                    viewModel.reportExportFailure(
                        err.message ?: "Failed to prepare JSON export.",
                    )
                },
            )
        }
    }

    val onSaveReportSaf: (BenchmarkReport) -> Unit = { report ->
        pendingSafExportRunId = report.runId
        val safeRunId = ModelPathSanitizer.sanitizeIdentifier(report.runId)
        launchCreateReport("cinchrt-benchmark-$safeRunId.json")
    }

    if (isExpanded) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .testTag("benchmark_expanded_layout"),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                BenchmarkSlimToolbar(
                    uiState = uiState,
                    controlsOpen = controlsOpen,
                    onToggleControls = { controlsOpen = !controlsOpen },
                )
                if (!uiState.statusMessage.isNullOrBlank() || !uiState.errorMessage.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        BenchmarkStatusBanners(
                            statusMessage = uiState.statusMessage,
                            errorMessage = uiState.errorMessage,
                            modifier = Modifier.widthIn(max = 960.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    BenchmarkResultsList(
                        uiState = uiState,
                        onInspectReport = viewModel::selectLatestReport,
                        onSelectLeft = viewModel::selectLeftCompareRun,
                        onSelectRight = viewModel::selectRightCompareRun,
                        onShareReport = onShareReport,
                        onSaveReportSaf = onSaveReportSaf,
                        onDeleteRun = viewModel::deleteRun,
                        modifier = Modifier
                            .widthIn(max = 960.dp)
                            .fillMaxWidth()
                            .fillMaxHeight(),
                    )
                }
            }

            if (controlsOpen) {
                BenchmarkControlsDrawer(
                    uiState = uiState,
                    onSelectModel = viewModel::selectModel,
                    onSelectBackend = viewModel::selectStrictBackend,
                    onToggleToolProbes = viewModel::setIncludeToolCallProbes,
                    onRunBenchmark = viewModel::runBenchmark,
                    onClose = { controlsOpen = false },
                )
            }
        }
    } else {
        Column(modifier = modifier.fillMaxSize()) {
            BenchmarkSlimToolbar(
                uiState = uiState,
                controlsOpen = controlsOpen,
                onToggleControls = { controlsOpen = !controlsOpen },
            )
            if (!uiState.statusMessage.isNullOrBlank() || !uiState.errorMessage.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                ) {
                    BenchmarkStatusBanners(
                        statusMessage = uiState.statusMessage,
                        errorMessage = uiState.errorMessage,
                    )
                }
            }
            BenchmarkResultsList(
                uiState = uiState,
                onInspectReport = viewModel::selectLatestReport,
                onSelectLeft = viewModel::selectLeftCompareRun,
                onSelectRight = viewModel::selectRightCompareRun,
                onShareReport = onShareReport,
                onSaveReportSaf = onSaveReportSaf,
                onDeleteRun = viewModel::deleteRun,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("benchmark_compact_layout"),
            )
        }

        if (controlsOpen) {
            BenchmarkControlsModalSheet(
                uiState = uiState,
                onSelectModel = viewModel::selectModel,
                onSelectBackend = viewModel::selectStrictBackend,
                onToggleToolProbes = viewModel::setIncludeToolCallProbes,
                onRunBenchmark = viewModel::runBenchmark,
                onDismiss = { controlsOpen = false },
            )
        }
    }
}

@Composable
private fun BenchmarkResultsList(
    uiState: BenchmarkUiState,
    onInspectReport: (BenchmarkReport) -> Unit,
    onSelectLeft: (String) -> Unit,
    onSelectRight: (String) -> Unit,
    onShareReport: (BenchmarkReport) -> Unit,
    onSaveReportSaf: (BenchmarkReport) -> Unit,
    onDeleteRun: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        uiState.latestReport?.let { report ->
            item(key = "latest_report_${report.runId}") {
                LatestReportCard(
                    report = report,
                    installedModels = uiState.installedModels,
                    onShareJson = { onShareReport(report) },
                    onSaveJsonSaf = { onSaveReportSaf(report) },
                )
            }
        }
        item(key = "comparison_card") {
            SideBySideComparisonCard(
                leftReport = uiState.compareLeftReport,
                rightReport = uiState.compareRightReport,
                historyReports = uiState.historyReports,
                installedModels = uiState.installedModels,
                onSelectLeft = onSelectLeft,
                onSelectRight = onSelectRight,
            )
        }
        item(key = "historical_runs_header") {
            Text(
                text = "Historical Runs (${uiState.historyReports.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }
        if (uiState.historyReports.isEmpty()) {
            item(key = "empty_history") { EmptyHistoryCard() }
        } else {
            items(uiState.historyReports, key = { it.runId }) { report ->
                HistoricalRunCard(
                    report = report,
                    installedModels = uiState.installedModels,
                    isLeftSelected = report.runId == uiState.compareLeftRunId,
                    isRightSelected = report.runId == uiState.compareRightRunId,
                    onInspect = { onInspectReport(report) },
                    onSelectLeft = { onSelectLeft(report.runId) },
                    onSelectRight = { onSelectRight(report.runId) },
                    onShareJson = { onShareReport(report) },
                    onSaveJsonSaf = { onSaveReportSaf(report) },
                    onDelete = { onDeleteRun(report.runId) },
                )
            }
        }
    }
}

private data class BenchmarkKpiItem(
    val label: String,
    val value: String,
)

@Composable
private fun LatestReportCard(
    report: BenchmarkReport,
    installedModels: List<InstalledModelRecord>,
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
) {
    val displayName = resolveModelDisplayName(report.modelId, installedModels)
    if (report.status != BenchmarkStatus.PASSED) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("benchmark_diagnostic_card"),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${report.status.name}: ${report.requestedBackend.name} (Strict)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                Text(
                    text = "$displayName · Run ${report.runId}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = "Strict backend pinning prevented silent fallback to another delegate.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = report.failureDiagnostic ?: "Requested backend ${report.requestedBackend.name} failed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                ExportButtonsRow(onShareJson = onShareJson, onSaveJsonSaf = onSaveJsonSaf)
            }
        }
        return
    }

    val summary = report.summary
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("benchmark_latest_report_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Latest Result • $displayName",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Run ${report.runId} • Backend ${report.requestedBackend.name}",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                AssistChip(
                    onClick = {},
                    label = { Text(report.status.name) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                )
            }

            if (summary != null) {
                val kpiItems = buildList {
                    add(BenchmarkKpiItem("Avg TTFT", "${"%.1f".format(Locale.US, summary.avgTtftMs)} ms"))
                    add(BenchmarkKpiItem("Prefill", "${"%.1f".format(Locale.US, summary.avgPrefillTokensPerSec)} tok/s"))
                    add(BenchmarkKpiItem("Decode", "${"%.1f".format(Locale.US, summary.avgDecodeTokensPerSec)} tok/s"))
                    add(BenchmarkKpiItem("Peak RAM", "${summary.peakMemoryMb} MB"))
                    add(BenchmarkKpiItem("Total", "${summary.totalDurationMs} ms"))
                    if (summary.toolProbeTotalCount > 0) {
                        add(
                            BenchmarkKpiItem(
                                "Tool Probes",
                                "${summary.toolProbePassedCount}/${summary.toolProbeTotalCount} passed",
                            ),
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("benchmark_kpi_grid"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    kpiItems.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEach { kpi ->
                                BenchmarkKpiCell(
                                    label = kpi.label,
                                    value = kpi.value,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (rowItems.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            if (report.toolCallProbes.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = "Dry-Run Tool-Call Probes",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                report.toolCallProbes.forEach { probe ->
                    val status = if (probe.passed) "PASS" else "FAIL"
                    Text(
                        text = "• ${probe.caseId}: $status" +
                            (probe.failureReason?.let { " ($it)" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (probe.passed) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }

            ExportButtonsRow(onShareJson = onShareJson, onSaveJsonSaf = onSaveJsonSaf)
        }
    }
}

@Composable
private fun BenchmarkKpiCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ExportButtonsRow(
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
) {
    val supportsBenchmarkShare = LocalPlatformUiActions.current.supportsBenchmarkShare
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            onClick = onShareJson,
            modifier = Modifier.testTag("export_share_json_button"),
        ) {
            Icon(Icons.Outlined.Share, contentDescription = null)
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (supportsBenchmarkShare) "Share JSON" else "Copy JSON")
        }
        OutlinedButton(
            onClick = onSaveJsonSaf,
            modifier = Modifier.testTag("export_save_saf_button"),
        ) {
            Icon(Icons.Outlined.SaveAlt, contentDescription = null)
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (supportsBenchmarkShare) "Save JSON (SAF)" else "Save JSON")
        }
    }
}

@Composable
private fun SideBySideComparisonCard(
    leftReport: BenchmarkReport?,
    rightReport: BenchmarkReport?,
    historyReports: List<BenchmarkReport>,
    installedModels: List<InstalledModelRecord>,
    onSelectLeft: (String) -> Unit,
    onSelectRight: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("benchmark_comparison_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Side-by-Side Comparison",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            if (historyReports.size < 2 || leftReport == null || rightReport == null) {
                Text(
                    text = "Run at least two benchmarks (or different backends/models) to compare metrics side-by-side.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ComparisonColumn(
                    slotLabel = "Run A",
                    report = leftReport,
                    displayName = resolveModelDisplayName(leftReport.modelId, installedModels),
                    modifier = Modifier.weight(1f),
                )
                ComparisonColumn(
                    slotLabel = "Run B",
                    report = rightReport,
                    displayName = resolveModelDisplayName(rightReport.modelId, installedModels),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ComparisonColumn(
    slotLabel: String,
    report: BenchmarkReport,
    displayName: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "$slotLabel • ${report.requestedBackend.name}",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Status: ${report.status.name}",
                style = MaterialTheme.typography.labelMedium,
            )
            val summary = report.summary
            if (summary != null) {
                val monoStyle = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "TTFT: ${"%.1f".format(Locale.US, summary.avgTtftMs)} ms",
                    style = monoStyle,
                )
                Text(
                    text = "Prefill: ${"%.1f".format(Locale.US, summary.avgPrefillTokensPerSec)} tok/s",
                    style = monoStyle,
                )
                Text(
                    text = "Decode: ${"%.1f".format(Locale.US, summary.avgDecodeTokensPerSec)} tok/s",
                    style = monoStyle,
                )
                Text(
                    text = "Peak RAM: ${summary.peakMemoryMb} MB",
                    style = monoStyle,
                )
                if (summary.toolProbeTotalCount > 0) {
                    Text(
                        text = "Tool Probes: ${summary.toolProbePassedCount}/${summary.toolProbeTotalCount}",
                        style = monoStyle,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyHistoryCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = "No saved benchmark runs yet.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(14.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoricalRunCard(
    report: BenchmarkReport,
    installedModels: List<InstalledModelRecord>,
    isLeftSelected: Boolean,
    isRightSelected: Boolean,
    onInspect: () -> Unit,
    onSelectLeft: () -> Unit,
    onSelectRight: () -> Unit,
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
    onDelete: () -> Unit,
) {
    val displayName = resolveModelDisplayName(report.modelId, installedModels)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$displayName • ${report.requestedBackend.name} (${report.status.name})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val metricsLine = report.summary?.let { s ->
                        "TTFT ${"%.1f".format(Locale.US, s.avgTtftMs)} ms • Decode ${"%.1f".format(Locale.US, s.avgDecodeTokensPerSec)} tok/s • Peak ${s.peakMemoryMb} MB"
                    } ?: (report.failureDiagnostic ?: report.timestampUtc)
                    Text(
                        text = metricsLine,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Delete benchmark run")
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = isLeftSelected,
                    onClick = onSelectLeft,
                    label = { Text("Compare A") },
                )
                FilterChip(
                    selected = isRightSelected,
                    onClick = onSelectRight,
                    label = { Text("Compare B") },
                )
                OutlinedButton(onClick = onInspect) {
                    Text("Inspect")
                }
                OutlinedButton(onClick = onShareJson) {
                    Text(if (LocalPlatformUiActions.current.supportsBenchmarkShare) "Share" else "Copy")
                }
                OutlinedButton(onClick = onSaveJsonSaf) {
                    Text("Save")
                }
            }
        }
    }
}
