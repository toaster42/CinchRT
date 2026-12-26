package com.cinchrt.shared.agent.context

import com.cinchrt.shared.benchmark.BudgetDimension
import com.cinchrt.shared.benchmark.TokenProvenance
import com.cinchrt.shared.benchmark.TurnLimits
import com.cinchrt.shared.benchmark.TurnUsage
import com.cinchrt.shared.model.GenerationTelemetry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

internal class Exhausted(val dimension: BudgetDimension) : Exception()

/** Serial, turn-local accounting. Legacy records usage but has no extra enforcement. */
internal class TurnBudget(private val limits: TurnLimits?, clock: (() -> Long)?) {
    private val start = TimeSource.Monotonic.markNow()
    private val now = clock ?: { start.elapsedNow().inWholeMilliseconds }
    private val started = now()
    private var excluded = 0L
    private var debit = 0L
    private var totals = TurnUsage()
    private var inFlight = false
    private val elapsed get() = (now() - started - excluded).coerceAtLeast(0)

    fun snapshot(): TurnUsage {
        val usage = if (!inFlight) totals else totals.copy(
            prefillTokens = null, prefillProvenance = TokenProvenance.UNAVAILABLE,
            decodeTokens = null, decodeProvenance = TokenProvenance.UNAVAILABLE
        )
        return usage.copy(activeMs = elapsed)
    }

    fun checkTime() {
        if (limits != null && elapsed >= limits.maxActiveMs) throw Exhausted(BudgetDimension.ACTIVE_TIME)
    }

    suspend fun <T : Any> active(block: suspend () -> T): T {
        val limit = limits ?: return block()
        checkTime()
        val remaining = limit.maxActiveMs - elapsed
        val value = withTimeoutOrNull(remaining) { block() }
        currentCoroutineContext().ensureActive()
        return value ?: throw Exhausted(BudgetDimension.ACTIVE_TIME)
    }

    suspend fun approval(wait: suspend () -> Boolean): Boolean {
        checkTime()
        val before = now()
        val approved = try {
            wait()
        } finally {
            excluded += (now() - before).coerceAtLeast(0)
        }
        totals = if (approved) totals.copy(approvals = totals.approvals + 1)
        else totals.copy(rejections = totals.rejections + 1)
        checkTime()
        return approved
    }

    fun dispatch(plan: ContextPlan.Ready?) {
        if (limits != null) {
            checkNotNull(plan)
            if (totals.generations >= limits.maxGenerations) throw Exhausted(BudgetDimension.GENERATIONS)
            val reservation = plan.inputTokens.toLong() + plan.generationReserve
            if (reservation > limits.maxCumulativeTokens - debit) throw Exhausted(BudgetDimension.CUMULATIVE_TOKENS)
            debit += reservation
        }
        inFlight = true
        totals = totals.copy(generations = totals.generations + 1)
    }

    fun complete(plan: ContextPlan.Ready?, reported: GenerationTelemetry?) {
        val prefill = reported?.prefillTokens?.takeIf { it >= 0 }?.toLong()
        val decode = reported?.decodeTokens?.takeIf { it >= 0 }?.toLong()
        if (plan != null && prefill != null && decode != null) {
            debit += prefill + decode - plan.inputTokens - plan.generationReserve
        }
        val first = totals.generations == 1
        fun sum(previous: Long?, count: Long?): Long? = if (first) count
            else if (previous == null || count == null) null else previous + count
        fun provenance(total: Long?, previous: TokenProvenance): TokenProvenance = when {
            total == null -> TokenProvenance.UNAVAILABLE
            previous == TokenProvenance.ESTIMATED || plan?.provenance != TokenProvenance.MEASURED ->
                TokenProvenance.ESTIMATED
            else -> TokenProvenance.MEASURED
        }
        val input = sum(totals.prefillTokens, prefill)
        val output = sum(totals.decodeTokens, decode)
        totals = totals.copy(
            prefillTokens = input, prefillProvenance = provenance(input, totals.prefillProvenance),
            decodeTokens = output, decodeProvenance = provenance(output, totals.decodeProvenance)
        )
        inFlight = false
        if (limits != null && debit > limits.maxCumulativeTokens) throw Exhausted(BudgetDimension.CUMULATIVE_TOKENS)
    }

    fun beginRound() {
        if (limits != null) {
            if (totals.rounds >= limits.maxRounds) throw Exhausted(BudgetDimension.ROUNDS)
            // A call from the last generation would have no follow-up to report its result.
            if (totals.generations >= limits.maxGenerations) throw Exhausted(BudgetDimension.GENERATIONS)
            if (debit >= limits.maxCumulativeTokens) throw Exhausted(BudgetDimension.CUMULATIVE_TOKENS)
        }
        totals = totals.copy(rounds = totals.rounds + 1)
    }

    fun admit(retrieval: Boolean) {
        checkTime()
        if (retrieval) {
            if (limits != null && totals.retrievals >= limits.maxRetrievals) throw Exhausted(BudgetDimension.RETRIEVALS)
            totals = totals.copy(retrievals = totals.retrievals + 1)
        } else {
            if (limits != null && totals.externalActions >= limits.maxExternalActions) {
                throw Exhausted(BudgetDimension.EXTERNAL_ACTIONS)
            }
            totals = totals.copy(externalActions = totals.externalActions + 1)
        }
    }

    fun duplicatePage() {
        totals = totals.copy(duplicatePages = totals.duplicatePages + 1)
    }
}
