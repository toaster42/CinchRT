package com.cinchrt.shared.model

/**
 * Deterministic classifier evaluating whether a model fits comfortably within
 * a device's total and optional available RAM budget.
 */
object RamCompatibilityClassifier {
    private const val EXPERIMENTAL_TOTAL_RAM_RATIO = 0.75
    private const val TIGHT_FIT_TOTAL_RAM_RATIO = 0.55
    private const val TIGHT_FIT_AVAILABLE_RAM_RATIO = 0.85

    /**
     * Classifies [entry] against [deviceTotalRamMb] and optional [deviceAvailableRamMb].
     *
     * Rules:
     * 1. [ModelTier.EXPERIMENTAL_HIGH_RAM] or `estimatedRamMb > deviceTotalRamMb * 0.75` -> [RamCompatibility.EXPERIMENTAL_HIGH_RAM]
     * 2. `estimatedRamMb >= deviceTotalRamMb * 0.55` or (`deviceAvailableRamMb != null` and `estimatedRamMb > deviceAvailableRamMb * 0.85`) -> [RamCompatibility.TIGHT_FIT]
     * 3. Otherwise -> [RamCompatibility.RECOMMENDED]
     */
    fun classify(
        entry: ModelCatalogEntry,
        deviceTotalRamMb: Long,
        deviceAvailableRamMb: Long? = null
    ): RamCompatibility = classify(
        estimatedRamMb = entry.estimatedRamMb,
        tier = entry.tier,
        deviceTotalRamMb = deviceTotalRamMb,
        deviceAvailableRamMb = deviceAvailableRamMb
    )

    /**
     * Classifies a model by [estimatedRamMb] and [tier] against [deviceTotalRamMb]
     * and optional [deviceAvailableRamMb].
     */
    fun classify(
        estimatedRamMb: Int,
        tier: ModelTier,
        deviceTotalRamMb: Long,
        deviceAvailableRamMb: Long? = null
    ): RamCompatibility {
        if (tier == ModelTier.EXPERIMENTAL_HIGH_RAM || deviceTotalRamMb <= 0L) {
            return RamCompatibility.EXPERIMENTAL_HIGH_RAM
        }

        val modelRamMb = estimatedRamMb.toDouble()
        val totalRamMb = deviceTotalRamMb.toDouble()

        if (modelRamMb > totalRamMb * EXPERIMENTAL_TOTAL_RAM_RATIO) {
            return RamCompatibility.EXPERIMENTAL_HIGH_RAM
        }

        val tightByTotal = modelRamMb >= totalRamMb * TIGHT_FIT_TOTAL_RAM_RATIO
        val tightByAvailable = deviceAvailableRamMb != null &&
            (deviceAvailableRamMb <= 0L || modelRamMb > deviceAvailableRamMb.toDouble() * TIGHT_FIT_AVAILABLE_RAM_RATIO)

        return if (tightByTotal || tightByAvailable) {
            RamCompatibility.TIGHT_FIT
        } else {
            RamCompatibility.RECOMMENDED
        }
    }

    /**
     * Returns `true` when loading [entry] requires an explicit high-RAM confirmation warning
     * (model requires >75% of [deviceTotalRamMb] or is tagged [ModelTier.EXPERIMENTAL_HIGH_RAM]).
     */
    fun requiresHighRamWarning(
        entry: ModelCatalogEntry,
        deviceTotalRamMb: Long
    ): Boolean = requiresHighRamWarning(
        estimatedRamMb = entry.estimatedRamMb,
        tier = entry.tier,
        deviceTotalRamMb = deviceTotalRamMb
    )

    /**
     * Returns `true` when loading a model with [estimatedRamMb] and [tier] requires an explicit
     * high-RAM confirmation warning (>75% of [deviceTotalRamMb] or [ModelTier.EXPERIMENTAL_HIGH_RAM]).
     */
    fun requiresHighRamWarning(
        estimatedRamMb: Int,
        tier: ModelTier,
        deviceTotalRamMb: Long
    ): Boolean = classify(
        estimatedRamMb = estimatedRamMb,
        tier = tier,
        deviceTotalRamMb = deviceTotalRamMb
    ) == RamCompatibility.EXPERIMENTAL_HIGH_RAM
}
