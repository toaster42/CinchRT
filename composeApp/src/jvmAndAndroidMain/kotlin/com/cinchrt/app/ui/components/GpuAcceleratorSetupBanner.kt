package com.cinchrt.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.ui.models.formatBytes

@Composable
fun GpuAcceleratorSetupBanner(
    state: GpuAcceleratorSetupState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state is GpuAcceleratorSetupState.NotApplicable) return

    val cardColors = when (state) {
        is GpuAcceleratorSetupState.Error -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
        is GpuAcceleratorSetupState.Ready -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        else -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        )
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("gpu_dxc_setup_banner"),
        colors = cardColors,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (state) {
                GpuAcceleratorSetupState.NotApplicable -> Unit

                is GpuAcceleratorSetupState.Missing -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.Memory,
                        title = "Windows GPU Acceleration",
                    )
                    Text(
                        text = "Dawn D3D12 GPU acceleration uses Microsoft DirectX Shader Compiler (dxil.dll & dxcompiler.dll), downloaded from Microsoft under LICENSE-MS.txt / LICENSE-LLVM.txt.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onStartDownload,
                        modifier = Modifier.testTag("gpu_dxc_download_button"),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Enable Windows GPU (Download DXC ~${state.estimatedDownloadMb} MB)")
                    }
                }

                is GpuAcceleratorSetupState.Downloading -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.Download,
                        title = "Downloading Windows GPU Runtime",
                    )
                    val totalBytes = state.totalBytes
                    val progressText = if (totalBytes != null && totalBytes > 0L) {
                        "${formatBytes(state.bytesDownloaded)} / ${formatBytes(totalBytes)}"
                    } else {
                        formatBytes(state.bytesDownloaded)
                    }
                    Text(
                        text = progressText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (totalBytes != null && totalBytes > 0L) {
                        val fraction = (state.bytesDownloaded.toFloat() / totalBytes.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.testTag("gpu_dxc_cancel_button"),
                    ) {
                        Text("Cancel")
                    }
                }

                GpuAcceleratorSetupState.Verifying -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.Memory,
                        title = "Windows GPU Acceleration",
                    )
                    Text(
                        text = "Verifying DXC SHA-256 checksum…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    OutlinedButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.testTag("gpu_dxc_cancel_button"),
                    ) {
                        Text("Cancel")
                    }
                }

                GpuAcceleratorSetupState.Extracting -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.Memory,
                        title = "Windows GPU Acceleration",
                    )
                    Text(
                        text = "Extracting DXC runtime & licenses…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                is GpuAcceleratorSetupState.Ready -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.CheckCircle,
                        title = "Windows GPU Ready",
                    )
                    Text(
                        text = "Microsoft DXC runtime installed at ${state.directoryPath} (LICENSE-MS.txt / LICENSE-LLVM.txt).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }

                is GpuAcceleratorSetupState.Error -> {
                    BannerTitleRow(
                        icon = Icons.Outlined.ErrorOutline,
                        title = "Windows GPU Setup Failed",
                    )
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Button(
                        onClick = onStartDownload,
                        modifier = Modifier.testTag("gpu_dxc_download_button"),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Retry Download")
                    }
                }
            }
        }
    }
}

@Composable
private fun BannerTitleRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null)
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
