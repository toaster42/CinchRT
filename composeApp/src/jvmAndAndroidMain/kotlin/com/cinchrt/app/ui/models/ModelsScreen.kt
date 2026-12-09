package com.cinchrt.app.ui.models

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.models.ModelExportProgress
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.ui.components.GpuAcceleratorSetupBanner
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.RamCompatibility

@Composable
fun ModelsScreen(
    viewModel: ModelsViewModel,
    isExpanded: Boolean,
    onOpenModelInChat: (InstalledModelRecord) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val platformUiActions = LocalPlatformUiActions.current
    var showHfTokenDialog by rememberSaveable { mutableStateOf(false) }
    var pendingExportModelId by rememberSaveable { mutableStateOf<String?>(null) }

    val launchModelImport = platformUiActions.rememberOpenFilePicker { sourceRef, displayName ->
        if (sourceRef != null) {
            viewModel.importLocalModel(sourceRef, displayName)
        }
    }

    val launchModelExportPicker = platformUiActions.rememberCreateFilePicker(
        mimeType = "application/octet-stream",
    ) { destinationRef ->
        val targetModelId = pendingExportModelId
        pendingExportModelId = null
        if (destinationRef != null && targetModelId != null) {
            viewModel.exportInstalledModel(targetModelId, destinationRef)
        }
    }

    if (showHfTokenDialog) {
        HfTokenModalDialog(
            hasToken = uiState.hasHfToken,
            maskedToken = uiState.maskedHfToken,
            supportsTermuxSetup = platformUiActions.supportsTermuxSetup,
            onSaveToken = { token ->
                viewModel.saveHfToken(
                    token = token,
                    savedMessage = platformUiActions.secretSavedMessage("Hugging Face PAT"),
                    storageErrorMessage = platformUiActions.secretStorageErrorMessage("Hugging Face PAT"),
                )
                showHfTokenDialog = false
            },
            onClearToken = {
                viewModel.clearHfToken()
                showHfTokenDialog = false
            },
            onDismiss = { showHfTokenDialog = false },
        )
    }

    uiState.pendingHighRamEntry?.let { entry ->
        HighRamConfirmationDialog(
            modelName = entry.displayName,
            estimatedRamMb = entry.estimatedRamMb,
            deviceTotalRamMb = uiState.deviceTotalRamMb,
            actionLabel = "Download Anyway",
            onConfirm = viewModel::confirmHighRamDownload,
            onDismiss = viewModel::dismissHighRamDialog,
        )
    }

    val launchSafImport: () -> Unit = launchModelImport

    val launchSafExport: (InstalledModelRecord) -> Unit = { record ->
        pendingExportModelId = record.id
        val safeId = runCatching { ModelPathSanitizer.sanitizeIdentifier(record.id) }
            .getOrElse { "model" }
        val suggestedFilename = "$safeId${ModelPathSanitizer.MODEL_FILE_EXTENSION}"
        launchModelExportPicker(suggestedFilename)
    }

    if (isExpanded) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .testTag("models_expanded_layout")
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
                    DeviceAndStorageHeaderCard(
                        uiState = uiState,
                        onCleanPartials = viewModel::cleanPartialDownloads,
                        onOpenHfTokenModal = { showHfTokenDialog = true },
                        onImportSafModel = launchSafImport,
                    )
                }
                if (uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable) {
                    item(key = "gpu_dxc_setup_banner") {
                        GpuAcceleratorSetupBanner(
                            state = uiState.gpuSetupState,
                            onStartDownload = viewModel::startGpuSetupDownload,
                            onCancelDownload = viewModel::cancelGpuSetupDownload,
                        )
                    }
                }
                item {
                    StatusAndErrorBanners(
                        statusMessage = uiState.statusMessage,
                        errorMessage = uiState.errorMessage,
                        onDismiss = viewModel::clearMessages,
                    )
                }
                item {
                    Text(
                        text = "Installed Models (${uiState.installedModels.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (uiState.installedModels.isEmpty()) {
                    item {
                        EmptyInstalledModelsCard()
                    }
                } else {
                    items(uiState.installedModels, key = { it.record.id }) { item ->
                        InstalledModelCard(
                            item = item,
                            supportsTermuxSetup = platformUiActions.supportsTermuxSetup,
                            exportingModelId = uiState.exportingModelId,
                            exportProgress = uiState.exportProgress,
                            onUseInChat = { onOpenModelInChat(item.record) },
                            onExport = { launchSafExport(item.record) },
                            onDelete = { viewModel.deleteInstalledModel(item.record.id) },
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
                    Text(
                        text = "Curated Coding Catalog",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Mobile-viable 2B–9B models plus experimental 26B MoE with RAM compatibility checks.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(uiState.catalogItems, key = { it.entry.id }) { item ->
                    CatalogModelCard(
                        item = item,
                        onDownload = { viewModel.requestDownload(item.entry) },
                        onPause = { viewModel.pauseDownload(item.entry.id) },
                        onResume = { viewModel.resumeDownload(item.entry) },
                        onCancel = { viewModel.cancelDownload(item.entry.id) },
                        onDelete = {
                            val idToDelete = item.installedRecord?.id ?: item.entry.id
                            viewModel.deleteInstalledModel(idToDelete)
                        },
                        onUseInChat = {
                            item.installedRecord?.let(onOpenModelInChat)
                        },
                    )
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag("models_compact_layout"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                DeviceAndStorageHeaderCard(
                    uiState = uiState,
                    onCleanPartials = viewModel::cleanPartialDownloads,
                    onOpenHfTokenModal = { showHfTokenDialog = true },
                    onImportSafModel = launchSafImport,
                )
            }
            if (uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable) {
                item(key = "gpu_dxc_setup_banner") {
                    GpuAcceleratorSetupBanner(
                        state = uiState.gpuSetupState,
                        onStartDownload = viewModel::startGpuSetupDownload,
                        onCancelDownload = viewModel::cancelGpuSetupDownload,
                    )
                }
            }
            item {
                StatusAndErrorBanners(
                    statusMessage = uiState.statusMessage,
                    errorMessage = uiState.errorMessage,
                    onDismiss = viewModel::clearMessages,
                )
            }
            if (uiState.installedModels.isNotEmpty()) {
                item {
                    Text(
                        text = "Installed Models (${uiState.installedModels.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(uiState.installedModels, key = { "inst_${it.record.id}" }) { item ->
                    InstalledModelCard(
                        item = item,
                        supportsTermuxSetup = platformUiActions.supportsTermuxSetup,
                        exportingModelId = uiState.exportingModelId,
                        exportProgress = uiState.exportProgress,
                        onUseInChat = { onOpenModelInChat(item.record) },
                        onExport = { launchSafExport(item.record) },
                        onDelete = { viewModel.deleteInstalledModel(item.record.id) },
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
            }
            item {
                Text(
                    text = "Curated Coding Catalog",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
            items(uiState.catalogItems, key = { it.entry.id }) { item ->
                CatalogModelCard(
                    item = item,
                    onDownload = { viewModel.requestDownload(item.entry) },
                    onPause = { viewModel.pauseDownload(item.entry.id) },
                    onResume = { viewModel.resumeDownload(item.entry) },
                    onCancel = { viewModel.cancelDownload(item.entry.id) },
                    onDelete = {
                        val idToDelete = item.installedRecord?.id ?: item.entry.id
                        viewModel.deleteInstalledModel(idToDelete)
                    },
                    onUseInChat = {
                        item.installedRecord?.let(onOpenModelInChat)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceAndStorageHeaderCard(
    uiState: ModelsUiState,
    onCleanPartials: () -> Unit,
    onOpenHfTokenModal: () -> Unit,
    onImportSafModel: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Device & Model Storage",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Column {
                        Text(
                            text = "Total RAM: ${uiState.deviceTotalRamMb} MB",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Available: ${uiState.deviceAvailableRamMb} MB",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Storage,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "Models: ${formatBytes(uiState.storageUsage.installedBytes)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Partials: ${formatBytes(uiState.storageUsage.partialBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onImportSafModel,
                    enabled = !uiState.isImporting,
                    modifier = Modifier.testTag("saf_import_button"),
                ) {
                    Icon(Icons.Outlined.FileOpen, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (uiState.isImporting) "Importing…" else "Import .litertlm")
                }

                OutlinedButton(
                    onClick = onOpenHfTokenModal,
                    modifier = Modifier.testTag("hf_token_button"),
                ) {
                    Icon(Icons.Outlined.Key, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (uiState.hasHfToken) "HF Token (Saved)" else "HF Token")
                }

                OutlinedButton(
                    onClick = onCleanPartials,
                    modifier = Modifier.testTag("clean_partials_button"),
                ) {
                    Icon(Icons.Outlined.CleaningServices, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Clean Partial Downloads")
                }
            }
        }
    }
}

@Composable
private fun StatusAndErrorBanners(
    statusMessage: String?,
    errorMessage: String?,
    onDismiss: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!statusMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("Dismiss") }
                }
            }
        }
        if (!errorMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("Dismiss") }
                }
            }
        }
    }
}

@Composable
private fun EmptyInstalledModelsCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Text(
            text = "No models installed yet. Download a curated coding model or import a local .litertlm file.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(14.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstalledModelCard(
    item: InstalledModelUiItem,
    supportsTermuxSetup: Boolean,
    exportingModelId: String?,
    exportProgress: ModelExportProgress?,
    onUseInChat: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val record = item.record
    val isExportingThisModel = exportingModelId == record.id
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
                        text = record.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val sourceLabel = if (record.source == ModelSource.LOCAL_IMPORT) {
                        if (supportsTermuxSetup) "Local SAF Import" else "Local File Import"
                    } else {
                        "Catalog Download"
                    }
                    Text(
                        text = "$sourceLabel • ${formatBytes(record.fileSizeBytes)} • SHA ${record.sha256.take(10)}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RamBadgeChip(item.ramCompatibility)
            }
            if (isExportingThisModel) {
                val activeProgress = exportProgress?.takeIf { it.modelId == record.id }
                val fraction = activeProgress?.fraction ?: 0f
                val bytesWritten = activeProgress?.bytesWritten ?: 0L
                val totalBytes = activeProgress?.totalBytes ?: record.fileSizeBytes
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("models_export_progress_${record.id}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (totalBytes > 0L) {
                            "Exporting… ${formatBytes(bytesWritten)} / ${formatBytes(totalBytes)}"
                        } else {
                            "Exporting…"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = onUseInChat) {
                    Text("Open in Chat")
                }
                OutlinedButton(
                    onClick = onExport,
                    enabled = exportingModelId == null,
                    modifier = Modifier.testTag("models_export_button_${record.id}"),
                ) {
                    Icon(Icons.Outlined.SaveAlt, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isExportingThisModel) "Exporting…" else "Export")
                }
                OutlinedButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Delete")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CatalogModelCard(
    item: CatalogModelUiItem,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onUseInChat: () -> Unit,
) {
    val entry = item.entry
    val progress = item.downloadProgress
    val isInstalled = item.installedRecord != null

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("catalog_card_${entry.id}"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${entry.parameterCountLabel} • ${entry.quantization} • ${formatBytes(entry.fileSizeBytes)} • ~${entry.estimatedRamMb} MB RAM",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RamBadgeChip(item.ramCompatibility)
            }

            Text(
                text = entry.description,
                style = MaterialTheme.typography.bodyMedium,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entry.supportedBackends.forEach { backend ->
                    AssistChip(
                        onClick = {},
                        label = { Text(backend.name) },
                    )
                }
                if (entry.requiresHfToken) {
                    AssistChip(
                        onClick = {},
                        leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null) },
                        label = { Text("HF PAT Gated") },
                    )
                }
            }

            if (progress != null && !isInstalled) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val statusLabel = buildString {
                        append(progress.status.name)
                        if (progress.totalBytes > 0L) {
                            append(" • ${formatBytes(progress.bytesDownloaded)} / ${formatBytes(progress.totalBytes)}")
                        }
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (progress.status == DownloadStatus.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    if (progress.status == DownloadStatus.VERIFYING || progress.status == DownloadStatus.QUEUED) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (progress.status == DownloadStatus.DOWNLOADING || progress.status == DownloadStatus.PAUSED) {
                        LinearProgressIndicator(
                            progress = { progress.progressFraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (!progress.errorMessage.isNullOrBlank()) {
                        Text(
                            text = progress.errorMessage!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    isInstalled -> {
                        Button(onClick = onUseInChat) {
                            Text("Ready • Open Chat")
                        }
                        OutlinedButton(onClick = onDelete) {
                            Icon(Icons.Outlined.Delete, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Delete")
                        }
                    }

                    progress?.status == DownloadStatus.QUEUED ||
                        progress?.status == DownloadStatus.DOWNLOADING -> {
                        FilledTonalButton(onClick = onPause) {
                            Icon(Icons.Outlined.Pause, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Pause")
                        }
                        OutlinedButton(onClick = onCancel) {
                            Text("Cancel")
                        }
                    }

                    progress?.status == DownloadStatus.PAUSED ||
                        progress?.status == DownloadStatus.FAILED -> {
                        Button(onClick = onResume) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Resume")
                        }
                        OutlinedButton(onClick = onCancel) {
                            Text("Cancel")
                        }
                    }

                    progress?.status == DownloadStatus.VERIFYING -> {
                        OutlinedButton(onClick = {}, enabled = false) {
                            Text("Verifying SHA-256…")
                        }
                    }

                    else -> {
                        Button(onClick = onDownload) {
                            Icon(Icons.Outlined.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Download")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RamBadgeChip(compatibility: RamCompatibility) {
    val (label, containerColor, contentColor) = when (compatibility) {
        RamCompatibility.RECOMMENDED -> Triple(
            "Recommended",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        RamCompatibility.TIGHT_FIT -> Triple(
            "Tight Fit",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )
        RamCompatibility.EXPERIMENTAL_HIGH_RAM -> Triple(
            "Experimental / High-RAM",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
    }

    AssistChip(
        onClick = {},
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = containerColor,
            labelColor = contentColor,
        ),
    )
}

@Composable
private fun HfTokenModalDialog(
    hasToken: Boolean,
    maskedToken: String?,
    supportsTermuxSetup: Boolean,
    onSaveToken: (String) -> Unit,
    onClearToken: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tokenInput by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hugging Face Personal Access Token") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (supportsTermuxSetup) {
                        "Optional token for gated models. Encrypted with Android Keystore (AES-GCM) and sent only as a Bearer header to allowlisted Hugging Face hosts (huggingface.co, *.huggingface.co, hf.co). Redirects strip Authorization."
                    } else {
                        "Optional token for gated models. Encrypted at rest (AES-256-GCM) and sent only as a Bearer header to allowlisted Hugging Face hosts (huggingface.co, *.huggingface.co, hf.co). Redirects strip Authorization."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (hasToken && maskedToken != null) {
                    Text(
                        text = "Current token: $maskedToken",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text(if (hasToken) "Replace HF Token" else "HF PAT (hf_...)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hf_token_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSaveToken(tokenInput) },
                enabled = tokenInput.isNotBlank(),
                modifier = Modifier.testTag("hf_token_save_button"),
            ) {
                Text("Save Token")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasToken) {
                    TextButton(
                        onClick = onClearToken,
                        modifier = Modifier.testTag("hf_token_clear_button"),
                    ) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        },
    )
}

@Composable
fun HighRamConfirmationDialog(
    modelName: String,
    estimatedRamMb: Int,
    deviceTotalRamMb: Long,
    actionLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("High-RAM Warning") },
        text = {
            Text(
                text = "'$modelName' requires approximately $estimatedRamMb MB RAM, which exceeds 75% of this device's $deviceTotalRamMb MB total RAM (or is tagged Experimental / High-RAM). Proceeding may cause out-of-memory termination.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("high_ram_confirm_button"),
            ) {
                Text(actionLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
