package com.cinchrt.shared.engine

import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.Volatile

/**
 * Structured engine exception carrying a machine-readable [errorCode] for diagnostics and
 * fallback telemetry.
 */
open class EngineException(
    val errorCode: String,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * [InferenceEngine] implementation that resolves hardware backends according to [BackendPolicy]
 * and delegates single-engine lifecycle management to [ActiveEngineManager].
 */
class BackendResolver(
    private val factory: BackendEngineFactory,
    private val engineManager: ActiveEngineManager = ActiveEngineManager()
) : InferenceEngine {

    @Volatile
    private var _fallbackHistory: List<FallbackAttempt> = emptyList()

    override val contextCapabilities: ContextCapabilities?
        get() = engineManager.activeEngine?.contextCapabilities

    override val activeBackend: HardwareBackend?
        get() = engineManager.activeBackend

    override val fallbackHistory: List<FallbackAttempt>
        get() = _fallbackHistory

    override suspend fun load(request: EngineLoadRequest): Result<HardwareBackend> {
        return engineManager.swapEngine {
            _fallbackHistory = emptyList()
            when (val policy = request.backendPolicy) {
                is BackendPolicy.Auto -> loadAuto(request, policy.order)
                is BackendPolicy.Strict -> loadStrict(request, policy.backend)
            }
        }
    }

    override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> {
        return engineManager.streamFromActive(
            prompt = prompt,
            config = config,
            transformCompleted = { engine, completed ->
                completed.copy(
                    telemetry = completed.telemetry.copy(
                        activeBackend = engine.backend,
                        fallbackHistory = _fallbackHistory
                    )
                )
            }
        )
    }

    override suspend fun unload() {
        engineManager.swapEngine {
            _fallbackHistory = emptyList()
            null to Unit
        }
    }

    private suspend fun loadAuto(
        request: EngineLoadRequest,
        order: List<HardwareBackend>
    ): Pair<LoadedBackendEngine?, Result<HardwareBackend>> {
        val attempts = mutableListOf<FallbackAttempt>()
        for (backend in order) {
            try {
                val engine = factory.open(request, backend)
                _fallbackHistory = attempts.toList()
                return engine to Result.success(backend)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                attempts += toFallbackAttempt(backend, error)
            }
        }
        val recordedAttempts = attempts.toList()
        _fallbackHistory = recordedAttempts
        val summary = if (recordedAttempts.isEmpty()) {
            "No candidate backends provided in Auto policy."
        } else {
            recordedAttempts.joinToString("; ") { "${it.backend} (${it.errorCode}): ${it.message}" }
        }
        return null to Result.failure(
            BackendUnavailableException(
                requestedBackend = null,
                attempts = recordedAttempts,
                message = "All backends failed to initialize: $summary"
            )
        )
    }

    private suspend fun loadStrict(
        request: EngineLoadRequest,
        backend: HardwareBackend
    ): Pair<LoadedBackendEngine?, Result<HardwareBackend>> {
        return try {
            val engine = factory.open(request, backend)
            _fallbackHistory = emptyList()
            engine to Result.success(backend)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val recordedAttempts = listOf(toFallbackAttempt(backend, error))
            _fallbackHistory = recordedAttempts
            null to Result.failure(
                BackendUnavailableException(
                    requestedBackend = backend,
                    attempts = recordedAttempts,
                    message = "Strict backend $backend failed to initialize: ${recordedAttempts.first().message}"
                )
            )
        }
    }

    private fun toFallbackAttempt(backend: HardwareBackend, error: Throwable): FallbackAttempt {
        val errorCode = when (error) {
            is EngineException -> error.errorCode
            is BackendUnavailableException ->
                error.attempts.lastOrNull()?.errorCode ?: "BACKEND_UNAVAILABLE"
            is UnsupportedOperationException -> "BACKEND_UNSUPPORTED"
            is IllegalStateException -> "INIT_FAILED"
            is IllegalArgumentException -> "INVALID_CONFIG"
            else -> error::class.simpleName ?: "INIT_FAILED"
        }
        val message = error.message?.takeIf { it.isNotBlank() }
            ?: "Failed to initialize $backend backend"
        return FallbackAttempt(
            backend = backend,
            errorCode = errorCode,
            message = message
        )
    }
}
