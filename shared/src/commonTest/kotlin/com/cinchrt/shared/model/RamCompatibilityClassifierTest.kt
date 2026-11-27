package com.cinchrt.shared.model

import com.cinchrt.shared.catalog.CatalogLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RamCompatibilityClassifierTest {
    private val catalog = CatalogLoader.loadDefault()
    private val model2b = catalog.first { it.parameterCountLabel == "2B" }
    private val model4b = catalog.first { it.parameterCountLabel == "4B" }
    private val model9b = catalog.first { it.parameterCountLabel == "9B" }
    private val model26b = catalog.first { it.parameterCountLabel == "26B-A4B" }

    @Test
    fun classifiesCatalogModelsAcrossDeviceRamProfiles() {
        val devices = listOf(6144L, 8192L, 12288L, 16384L, 24576L)

        // 2B (2200 MB): RECOMMENDED across all 6 GB - 24 GB profiles
        devices.forEach { ramMb ->
            assertEquals(RamCompatibility.RECOMMENDED, RamCompatibilityClassifier.classify(model2b, ramMb))
            assertFalse(RamCompatibilityClassifier.requiresHighRamWarning(model2b, ramMb))
        }

        // 4B (4200 MB): TIGHT_FIT on 6 GB, RECOMMENDED on 8 GB+
        assertEquals(RamCompatibility.TIGHT_FIT, RamCompatibilityClassifier.classify(model4b, 6144L))
        assertFalse(RamCompatibilityClassifier.requiresHighRamWarning(model4b, 6144L))
        listOf(8192L, 12288L, 16384L, 24576L).forEach { ramMb ->
            assertEquals(RamCompatibility.RECOMMENDED, RamCompatibilityClassifier.classify(model4b, ramMb))
        }

        // 9B (7200 MB): EXPERIMENTAL_HIGH_RAM on 6 GB & 8 GB, TIGHT_FIT on 12 GB, RECOMMENDED on 16 GB & 24 GB
        assertEquals(RamCompatibility.EXPERIMENTAL_HIGH_RAM, RamCompatibilityClassifier.classify(model9b, 6144L))
        assertEquals(RamCompatibility.EXPERIMENTAL_HIGH_RAM, RamCompatibilityClassifier.classify(model9b, 8192L))
        assertTrue(RamCompatibilityClassifier.requiresHighRamWarning(model9b, 6144L))
        assertTrue(RamCompatibilityClassifier.requiresHighRamWarning(model9b, 8192L))

        assertEquals(RamCompatibility.TIGHT_FIT, RamCompatibilityClassifier.classify(model9b, 12288L))
        assertFalse(RamCompatibilityClassifier.requiresHighRamWarning(model9b, 12288L))

        assertEquals(RamCompatibility.RECOMMENDED, RamCompatibilityClassifier.classify(model9b, 16384L))
        assertEquals(RamCompatibility.RECOMMENDED, RamCompatibilityClassifier.classify(model9b, 24576L))

        // 26B-A4B (ModelTier.EXPERIMENTAL_HIGH_RAM): always EXPERIMENTAL_HIGH_RAM even on 24 GB
        devices.forEach { ramMb ->
            assertEquals(RamCompatibility.EXPERIMENTAL_HIGH_RAM, RamCompatibilityClassifier.classify(model26b, ramMb))
            assertTrue(RamCompatibilityClassifier.requiresHighRamWarning(model26b, ramMb))
        }
    }

    @Test
    fun enforcesExactRatioBoundariesAndAvailableRamPressure() {
        // 8192 * 0.75 = 6144.0
        val at75Percent = model2b.copy(estimatedRamMb = 6144)
        assertEquals(RamCompatibility.TIGHT_FIT, RamCompatibilityClassifier.classify(at75Percent, 8192L))
        assertFalse(RamCompatibilityClassifier.requiresHighRamWarning(at75Percent, 8192L))

        val over75Percent = model2b.copy(estimatedRamMb = 6145)
        assertEquals(RamCompatibility.EXPERIMENTAL_HIGH_RAM, RamCompatibilityClassifier.classify(over75Percent, 8192L))
        assertTrue(RamCompatibilityClassifier.requiresHighRamWarning(over75Percent, 8192L))

        // 10000 * 0.55 = 5500.0
        val at55Percent = model2b.copy(estimatedRamMb = 5500)
        assertEquals(RamCompatibility.TIGHT_FIT, RamCompatibilityClassifier.classify(at55Percent, 10_000L))

        val below55Percent = model2b.copy(estimatedRamMb = 5499)
        assertEquals(RamCompatibility.RECOMMENDED, RamCompatibilityClassifier.classify(below55Percent, 10_000L))

        // Available RAM > 85% triggers TIGHT_FIT even if total RAM is generous
        assertEquals(
            RamCompatibility.TIGHT_FIT,
            RamCompatibilityClassifier.classify(model2b, deviceTotalRamMb = 12288L, deviceAvailableRamMb = 2400L)
        )
        assertEquals(
            RamCompatibility.RECOMMENDED,
            RamCompatibilityClassifier.classify(model2b, deviceTotalRamMb = 12288L, deviceAvailableRamMb = 3000L)
        )

        // Zero/invalid total RAM fails safely to EXPERIMENTAL_HIGH_RAM
        assertEquals(RamCompatibility.EXPERIMENTAL_HIGH_RAM, RamCompatibilityClassifier.classify(model2b, 0L))
        assertTrue(RamCompatibilityClassifier.requiresHighRamWarning(model2b, 0L))
    }
}
