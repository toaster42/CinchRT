package com.cinchrt.shared.benchmark

import com.cinchrt.shared.agent.HitlApprovalMode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class AgentStrategy { Legacy, Bounded }

@Serializable
enum class EvaluationVerdict { PASS, FAIL, INCONCLUSIVE }

@Serializable
enum class TokenProvenance {
    @SerialName("measured") MEASURED,
    @SerialName("estimated") ESTIMATED,
    @SerialName("unavailable") UNAVAILABLE
}

@Serializable
enum class StopCode {
    FINAL_ANSWER, INPUT_TOO_LARGE, UNSUPPORTED_CAPACITY, BUDGET_EXHAUSTED, CANCELLED, ENGINE_FAILURE
}

@Serializable
enum class BudgetDimension {
    ROUNDS, GENERATIONS, EXTERNAL_ACTIONS, RETRIEVALS, CUMULATIVE_TOKENS, ACTIVE_TIME
}

@Serializable
data class StopReason(val code: StopCode, val dimension: BudgetDimension? = null) {
    init {
        require((code == StopCode.BUDGET_EXHAUSTED) == (dimension != null))
    }
}

@Serializable
data class TurnLimits(
    val maxRounds: Int = 6,
    val maxGenerations: Int = 7,
    val maxExternalActions: Int = 8,
    val maxRetrievals: Int = 4,
    val maxCumulativeTokens: Long = 28_672,
    val maxActiveMs: Long = 120_000
) {
    init {
        require(maxRounds >= 0 && maxGenerations >= 0 && maxExternalActions >= 0 && maxRetrievals >= 0)
        require(maxCumulativeTokens >= 0 && maxActiveMs >= 0)
    }
}

@Serializable
data class TurnUsage(
    val rounds: Int = 0,
    val generations: Int = 0,
    val externalActions: Int = 0,
    val retrievals: Int = 0,
    val duplicatePages: Int = 0,
    val approvals: Int = 0,
    val rejections: Int = 0,
    val prefillTokens: Long? = null,
    val prefillProvenance: TokenProvenance = TokenProvenance.UNAVAILABLE,
    val decodeTokens: Long? = null,
    val decodeProvenance: TokenProvenance = TokenProvenance.UNAVAILABLE,
    val activeMs: Long = 0
) {
    init {
        require(rounds >= 0 && generations >= 0 && externalActions >= 0 && retrievals >= 0)
        require(duplicatePages >= 0 && approvals >= 0 && rejections >= 0 && activeMs >= 0)
        require((prefillTokens == null) == (prefillProvenance == TokenProvenance.UNAVAILABLE))
        require((decodeTokens == null) == (decodeProvenance == TokenProvenance.UNAVAILABLE))
        require((prefillTokens ?: 0) >= 0 && (decodeTokens ?: 0) >= 0)
    }
}

/** Independent fixture verdict. Only pass opaque trial and catalog IDs, never tool or prompt data. */
@Serializable
data class EvaluationRecord(
    val schemaVersion: Int = 1,
    val runId: String,
    val taskId: String,
    val fixtureRevision: String,
    val strategy: AgentStrategy? = null,
    val modelId: String? = null,
    val runtimeId: String,
    val inferenceBackendId: String? = null,
    val contextWindowRequested: Int? = null,
    val contextWindowVerified: Int? = null,
    val contextWindowSimulated: Int? = null,
    val approvalMode: HitlApprovalMode? = null,
    val limits: TurnLimits? = null,
    val result: EvaluationVerdict,
    val stopReason: StopReason? = null,
    val usage: TurnUsage? = null,
    val elapsedMs: Long,
    val firstCallMs: Double? = null,
    val livePssMiB: Double? = null,
    val retainedPssMiB: Double? = null,
    val liveVsNativePssMiB: Double? = null,
    val retainedVsNativePssMiB: Double? = null,
    val modelResumed: Boolean? = null
) {
    init {
        require(schemaVersion == 1 && elapsedMs >= 0)
        require(listOfNotNull(runId, taskId, fixtureRevision, modelId, runtimeId, inferenceBackendId)
            .all { idPattern.matches(it) })
        require(listOfNotNull(contextWindowRequested, contextWindowVerified, contextWindowSimulated)
            .all { it > 0 })
        require(listOfNotNull(firstCallMs, livePssMiB, retainedPssMiB).all { it.isFinite() && it >= 0 })
        require(listOfNotNull(liveVsNativePssMiB, retainedVsNativePssMiB).all { it.isFinite() })
        if (strategy != null) {
            require(modelId != null && inferenceBackendId != null && contextWindowRequested != null)
            require(approvalMode != null && stopReason != null && usage != null)
            require(strategy == AgentStrategy.Legacy || limits != null)
        }
    }

    fun toJsonLine(): String = json.encodeToString(this)

    companion object {
        private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        private val json = Json { encodeDefaults = true }

        fun fromJsonLine(line: String): EvaluationRecord = json.decodeFromString(line)
    }
}
