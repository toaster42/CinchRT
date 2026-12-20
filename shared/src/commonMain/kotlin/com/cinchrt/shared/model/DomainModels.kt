package com.cinchrt.shared.model

import kotlinx.serialization.Serializable

@Serializable
enum class HardwareBackend {
    NPU,
    GPU,
    CPU
}

@Serializable
sealed interface BackendPolicy {
    /** Chat default: try GPU -> NPU -> CPU, recording fallback diagnostics. */
    @Serializable
    data class Auto(
        val order: List<HardwareBackend> = listOf(
            HardwareBackend.GPU,
            HardwareBackend.NPU,
            HardwareBackend.CPU
        )
    ) : BackendPolicy

    /** Benchmark default: fail cleanly if the pinned backend cannot initialize. */
    @Serializable
    data class Strict(val backend: HardwareBackend) : BackendPolicy
}

@Serializable
enum class RamCompatibility {
    RECOMMENDED,
    TIGHT_FIT,
    EXPERIMENTAL_HIGH_RAM
}

@Serializable
enum class ModelSource {
    CATALOG_DOWNLOAD,
    LOCAL_IMPORT
}

@Serializable
enum class ModelTier {
    PRIMARY_MOBILE,
    EXPERIMENTAL_HIGH_RAM
}

@Serializable
data class ModelCatalogEntry(
    val id: String,
    val displayName: String,
    val parameterCountLabel: String,
    val quantization: String,
    val fileSizeBytes: Long,
    val estimatedRamMb: Int,
    val sha256: String,
    val downloadUrl: String,
    val requiresHfToken: Boolean,
    val tier: ModelTier,
    val supportedBackends: List<HardwareBackend>,
    val description: String
)

@Serializable
data class InstalledModelRecord(
    val id: String,
    val displayName: String,
    val filePath: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val source: ModelSource,
    val installedAtEpochMs: Long,
    val catalogEntryId: String? = null,
    val parameterCountLabel: String? = null,
    val quantization: String? = null,
    val estimatedRamMb: Int? = null,
    val tier: ModelTier = ModelTier.PRIMARY_MOBILE,
    val supportedBackends: List<HardwareBackend> = listOf(
        HardwareBackend.NPU,
        HardwareBackend.GPU,
        HardwareBackend.CPU
    ),
    val preferredThinkingTokenBudget: Int? = null,
)

@Serializable
enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    READY,
    FAILED
}

@Serializable
data class DownloadProgress(
    val modelId: String,
    val status: DownloadStatus,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) {
            (bytesDownloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
}

@Serializable
data class FallbackAttempt(
    val backend: HardwareBackend,
    val errorCode: String,
    val message: String
)

@Serializable
data class GenerationTelemetry(
    val activeBackend: HardwareBackend,
    val fallbackHistory: List<FallbackAttempt> = emptyList(),
    val ttftMs: Long,
    val prefillTokens: Int,
    val prefillTokensPerSec: Double,
    val decodeTokens: Int,
    val decodeTokensPerSec: Double,
    val totalLatencyMs: Long,
    val peakMemoryMb: Long
)
