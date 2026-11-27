package com.cinchrt.app.ui.benchmark

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.ui.models.HighRamConfirmationDialog
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.ModelPathSanitizer
import kotlinx.coroutines.launch

@Composable
fun BenchmarkScreen(
    viewModel: BenchmarkViewModel,
    isExpanded: Boolean,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    // Persist runId across configuration changes (e.g. Pixel Fold fold/unfold while SAF picker is open).
    var pendingSafExportRunId by rememberSaveable { mutableStateOf<String?>(null) }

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

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        val runId = pendingSafExportRunId
        pendingSafExportRunId = null
        if (uri != null && runId != null) {
            val currentState = viewModel.uiState.value
            val report = currentState.historyReports.firstOrNull { it.runId == runId }
                ?: currentState.latestReport?.takeIf { it.runId == runId }
            if (report != null) {
                viewModel.saveExportToDocumentUri(context.contentResolver, uri, report)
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
                    runCatching {
                        val authority = "${context.packageName}.fileprovider"
                        val contentUri = FileProvider.getUriForFile(context, authority, exportFile)
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, contentUri)
                            putExtra(
                                Intent.EXTRA_SUBJECT,
                                "CinchRT Benchmark ${report.modelId} (${report.requestedBackend.name})",
                            )
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(
                            Intent.createChooser(shareIntent, "Share Benchmark JSON"),
                        )
                    }.onFailure { err ->
                        viewModel.reportExportFailure(
                            err.message ?: "Unable to open Android Share sheet.",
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
        createDocumentLauncher.launch("cinchrt-benchmark-$safeRunId.json")
    }

    if (isExpanded) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .testTag("benchmark_expanded_layout")
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LazyColumn(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                item {
                    BenchmarkRunnerControlsCard(
                        uiState = uiState,
                        onSelectModel = viewModel::selectModel,
                        onSelectBackend = viewModel::selectStrictBackend,
                        onToggleToolProbes = viewModel::setIncludeToolCallProbes,
                        onRunBenchmark = viewModel::runBenchmark,
                    )
                }
                item {
                    BenchmarkStatusBanners(
                        statusMessage = uiState.statusMessage,
                        errorMessage = uiState.errorMessage,
                    )
                }
                uiState.latestReport?.let { report ->
                    item {
                        LatestReportCard(
                            report = report,
                            onShareJson = { onShareReport(report) },
                            onSaveJsonSaf = { onSaveReportSaf(report) },
                        )
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(0.58f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                item {
                    SideBySideComparisonCard(
                        leftReport = uiState.compareLeftReport,
                        rightReport = uiState.compareRightReport,
                        historyReports = uiState.historyReports,
                        onSelectLeft = viewModel::selectLeftCompareRun,
                        onSelectRight = viewModel::selectRightCompareRun,
                    )
                }
                item {
                    Text(
                        text = "Historical Runs (${uiState.historyReports.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (uiState.historyReports.isEmpty()) {
                    item { EmptyHistoryCard() }
                } else {
                    items(uiState.historyReports, key = { it.runId }) { report ->
                        HistoricalRunCard(
                            report = report,
                            isLeftSelected = report.runId == uiState.compareLeftRunId,
                            isRightSelected = report.runId == uiState.compareRightRunId,
                            onInspect = { viewModel.selectLatestReport(report) },
                            onSelectLeft = { viewModel.selectLeftCompareRun(report.runId) },
                            onSelectRight = { viewModel.selectRightCompareRun(report.runId) },
                            onShareJson = { onShareReport(report) },
                            onSaveJsonSaf = { onSaveReportSaf(report) },
                            onDelete = { viewModel.deleteRun(report.runId) },
                        )
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag("benchmark_compact_layout"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                BenchmarkRunnerControlsCard(
                    uiState = uiState,
                    onSelectModel = viewModel::selectModel,
                    onSelectBackend = viewModel::selectStrictBackend,
                    onToggleToolProbes = viewModel::setIncludeToolCallProbes,
                    onRunBenchmark = viewModel::runBenchmark,
                )
            }
            item {
                BenchmarkStatusBanners(
                    statusMessage = uiState.statusMessage,
                    errorMessage = uiState.errorMessage,
                )
            }
            uiState.latestReport?.let { report ->
                item {
                    LatestReportCard(
                        report = report,
                        onShareJson = { onShareReport(report) },
                        onSaveJsonSaf = { onSaveReportSaf(report) },
                    )
                }
            }
            item {
                SideBySideComparisonCard(
                    leftReport = uiState.compareLeftReport,
                    rightReport = uiState.compareRightReport,
                    historyReports = uiState.historyReports,
                    onSelectLeft = viewModel::selectLeftCompareRun,
                    onSelectRight = viewModel::selectRightCompareRun,
                )
            }
            item {
                Text(
                    text = "Historical Runs (${uiState.historyReports.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (uiState.historyReports.isEmpty()) {
                item { EmptyHistoryCard() }
            } else {
                items(uiState.historyReports, key = { it.runId }) { report ->
                    HistoricalRunCard(
                        report = report,
                        isLeftSelected = report.runId == uiState.compareLeftRunId,
                        isRightSelected = report.runId == uiState.compareRightRunId,
                        onInspect = { viewModel.selectLatestReport(report) },
                        onSelectLeft = { viewModel.selectLeftCompareRun(report.runId) },
                        onSelectRight = { viewModel.selectRightCompareRun(report.runId) },
                        onShareJson = { onShareReport(report) },
                        onSaveJsonSaf = { onSaveReportSaf(report) },
                        onDelete = { viewModel.deleteRun(report.runId) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BenchmarkRunnerControlsCard(
    uiState: BenchmarkUiState,
    onSelectModel: (String) -> Unit,
    onSelectBackend: (HardwareBackend) -> Unit,
    onToggleToolProbes: (Boolean) -> Unit,
    onRunBenchmark: () -> Unit,
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Hardware Benchmark Runner",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )

            ExposedDropdownMenuBox(
                expanded = modelMenuExpanded,
                onExpandedChange = { modelMenuExpanded = !modelMenuExpanded },
            ) {
                OutlinedTextField(
                    value = uiState.selectedModel?.displayName ?: "No installed models",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Target Model") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelMenuExpanded) },
                    modifier = Modifier
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = modelMenuExpanded,
                    onDismissRequest = { modelMenuExpanded = false },
                ) {
                    uiState.installedModels.forEach { model ->
                        DropdownMenuItem(
                            text = { Text(model.displayName) },
                            onClick = {
                                onSelectModel(model.id)
                                modelMenuExpanded = false
                            },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Strict Backend Pinning (no silent downgrade)",
                    style = MaterialTheme.typography.labelLarge,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HardwareBackend.entries.forEach { backend ->
                        FilterChip(
                            selected = uiState.selectedBackend == backend,
                            onClick = { onSelectBackend(backend) },
                            label = { Text(backend.name) },
                            modifier = Modifier.testTag("benchmark_backend_${backend.name}"),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Include Dry-Run Tool-Call Probe",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Scores read_file, apply_patch, run_command JSON conformance without execution.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = uiState.includeToolCallProbes,
                    onCheckedChange = onToggleToolProbes,
                    modifier = Modifier.testTag("benchmark_probe_switch"),
                )
            }

            Button(
                onClick = onRunBenchmark,
                enabled = uiState.selectedModel != null && !uiState.isRunning,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("run_benchmark_button"),
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    if (uiState.isRunning) {
                        "Running Strict ${uiState.selectedBackend.name} Benchmark…"
                    } else {
                        "Run Performance Benchmark"
                    },
                )
            }

            if (uiState.isRunning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun BenchmarkStatusBanners(
    statusMessage: String?,
    errorMessage: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!statusMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = statusMessage,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        if (!errorMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = errorMessage,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LatestReportCard(
    report: BenchmarkReport,
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
) {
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
                        text = "Latest Result • ${report.modelId}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Run ${report.runId} • Backend ${report.requestedBackend.name}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MetricBadge("Avg TTFT", "${"%.1f".format(summary.avgTtftMs)} ms")
                    MetricBadge("Prefill", "${"%.1f".format(summary.avgPrefillTokensPerSec)} tok/s")
                    MetricBadge("Decode", "${"%.1f".format(summary.avgDecodeTokensPerSec)} tok/s")
                    MetricBadge("Peak RAM", "${summary.peakMemoryMb} MB")
                    MetricBadge("Total", "${summary.totalDurationMs} ms")
                    if (summary.toolProbeTotalCount > 0) {
                        MetricBadge(
                            "Tool Probes",
                            "${summary.toolProbePassedCount}/${summary.toolProbeTotalCount} passed",
                        )
                    }
                }
            }

            if (report.toolCallProbes.isNotEmpty()) {
                HorizontalDivider()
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
private fun ExportButtonsRow(
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            onClick = onShareJson,
            modifier = Modifier.testTag("export_share_json_button"),
        ) {
            Icon(Icons.Outlined.Share, contentDescription = null)
            Spacer(modifier = Modifier.width(6.dp))
            Text("Share JSON")
        }
        OutlinedButton(
            onClick = onSaveJsonSaf,
            modifier = Modifier.testTag("export_save_saf_button"),
        ) {
            Icon(Icons.Outlined.SaveAlt, contentDescription = null)
            Spacer(modifier = Modifier.width(6.dp))
            Text("Save JSON (SAF)")
        }
    }
}

@Composable
private fun MetricBadge(label: String, value: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun SideBySideComparisonCard(
    leftReport: BenchmarkReport?,
    rightReport: BenchmarkReport?,
    historyReports: List<BenchmarkReport>,
    onSelectLeft: (String) -> Unit,
    onSelectRight: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("benchmark_comparison_card"),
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
                    modifier = Modifier.weight(1f),
                )
                ComparisonColumn(
                    slotLabel = "Run B",
                    report = rightReport,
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
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.medium,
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
                text = report.modelId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Status: ${report.status.name}",
                style = MaterialTheme.typography.labelMedium,
            )
            val summary = report.summary
            if (summary != null) {
                Text(
                    text = "TTFT: ${"%.1f".format(summary.avgTtftMs)} ms",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Prefill: ${"%.1f".format(summary.avgPrefillTokensPerSec)} tok/s",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Decode: ${"%.1f".format(summary.avgDecodeTokensPerSec)} tok/s",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Peak RAM: ${summary.peakMemoryMb} MB",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (summary.toolProbeTotalCount > 0) {
                    Text(
                        text = "Tool Probes: ${summary.toolProbePassedCount}/${summary.toolProbeTotalCount}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyHistoryCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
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
    isLeftSelected: Boolean,
    isRightSelected: Boolean,
    onInspect: () -> Unit,
    onSelectLeft: () -> Unit,
    onSelectRight: () -> Unit,
    onShareJson: () -> Unit,
    onSaveJsonSaf: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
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
                        text = "${report.modelId} • ${report.requestedBackend.name} (${report.status.name})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val metricsLine = report.summary?.let { s ->
                        "TTFT ${"%.1f".format(s.avgTtftMs)} ms • Decode ${"%.1f".format(s.avgDecodeTokensPerSec)} tok/s • Peak ${s.peakMemoryMb} MB"
                    } ?: (report.failureDiagnostic ?: report.timestampUtc)
                    Text(
                        text = metricsLine,
                        style = MaterialTheme.typography.bodySmall,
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
                    Text("Share")
                }
                OutlinedButton(onClick = onSaveJsonSaf) {
                    Text("Save")
                }
            }
        }
    }
}
