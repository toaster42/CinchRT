package com.cinchrt.shared.catalog

import com.cinchrt.shared.model.ModelTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CatalogLoaderTest {
    private val validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun defaultCatalogContainsPrimaryMobileModelsAndGemma26bExperimental() {
        val entries = CatalogLoader.loadDefault()

        val primaryMobile = entries.filter { it.tier == ModelTier.PRIMARY_MOBILE }
        assertTrue(primaryMobile.size >= 3, "Expected at least 3 PRIMARY_MOBILE coding entries")
        assertTrue(primaryMobile.any { it.parameterCountLabel.contains("2B") })
        assertTrue(primaryMobile.any { it.parameterCountLabel.contains("4B") })
        assertTrue(primaryMobile.any { it.parameterCountLabel.contains("9B") })

        val gemma26b = assertNotNull(
            entries.firstOrNull { it.parameterCountLabel == "26B-A4B" },
            "Expected Gemma 4 26B A4B entry in default catalog"
        )
        assertEquals(ModelTier.EXPERIMENTAL_HIGH_RAM, gemma26b.tier)
        assertTrue(gemma26b.estimatedRamMb >= 12_288)
        assertTrue(gemma26b.requiresHfToken)

        assertEquals(entries.size, entries.map { it.id }.toSet().size)
        entries.forEach { entry ->
            assertTrue(entry.downloadUrl.startsWith("https://"))
            assertEquals(64, entry.sha256.length)
            assertTrue(entry.fileSizeBytes > 0L)
            assertTrue(entry.estimatedRamMb > 0)
            assertTrue(entry.supportedBackends.isNotEmpty())
        }
    }

    @Test
    fun defaultCatalogContainsRealNonPlaceholderDigestsAndVerifiedLitertLmUrls() {
        val entries = CatalogLoader.loadDefault()
        val syntheticPatterns = listOf(
            "0123456789abcdef",
            "a1b2c3d4e5f6",
            "b2c3d4e5f6",
            "c3d4e5f6",
            "d4e5f6",
            "e5f60718293a",
        )

        entries.forEach { entry ->
            val shaLower = entry.sha256.lowercase()
            assertTrue(
                syntheticPatterns.none { pattern -> shaLower.contains(pattern) },
                "Catalog entry '${entry.id}' contains synthetic placeholder sha256: ${entry.sha256}",
            )
            assertTrue(
                shaLower.toSet().size >= 12,
                "Catalog entry '${entry.id}' sha256 lacks expected entropy: ${entry.sha256}",
            )
            assertTrue(
                entry.downloadUrl.startsWith("https://huggingface.co/") &&
                    entry.downloadUrl.contains("/resolve/main/") &&
                    entry.downloadUrl.endsWith(".litertlm"),
                "Catalog entry '${entry.id}' downloadUrl must point to a Hugging Face resolve/main .litertlm artifact: ${entry.downloadUrl}",
            )
        }
    }

    @Test
    fun parseJsonRejectsMalformedOrEmptyCatalog() {
        assertFailsWith<IllegalArgumentException> { CatalogLoader.parseJson("") }
        assertFailsWith<IllegalArgumentException> { CatalogLoader.parseJson("   ") }
        assertFailsWith<IllegalArgumentException> { CatalogLoader.parseJson("{not-json") }
        assertFailsWith<IllegalArgumentException> { CatalogLoader.parseJson("[]") }
    }

    @Test
    fun parseJsonRejectsBlankOrUnsafeOrDuplicateIds() {
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(id = ""))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(id = "../evil-model"))
        }
        assertFailsWith<IllegalArgumentException> {
            val duplicate = """
                [
                  ${entryObjectJson(id = "dup-id")},
                  ${entryObjectJson(id = "dup-id")}
                ]
            """.trimIndent()
            CatalogLoader.parseJson(duplicate)
        }
    }

    @Test
    fun parseJsonRejectsInsecureUrlInvalidShaAndNonPositiveSizes() {
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(downloadUrl = "http://huggingface.co/model.litertlm"))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(sha256 = "abc123"))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(sha256 = "z".repeat(64)))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(fileSizeBytes = 0L))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(estimatedRamMb = -512))
        }
        assertFailsWith<IllegalArgumentException> {
            CatalogLoader.parseJson(singleEntryJson(supportedBackends = "[]"))
        }
    }

    private fun singleEntryJson(
        id: String = "test-model",
        downloadUrl: String = "https://huggingface.co/org/repo/resolve/main/model.litertlm",
        sha256: String = validSha,
        fileSizeBytes: Long = 1_000_000L,
        estimatedRamMb: Int = 2048,
        supportedBackends: String = """["GPU","CPU"]"""
    ): String = "[${entryObjectJson(id, downloadUrl, sha256, fileSizeBytes, estimatedRamMb, supportedBackends)}]"

    private fun entryObjectJson(
        id: String = "test-model",
        downloadUrl: String = "https://huggingface.co/org/repo/resolve/main/model.litertlm",
        sha256: String = validSha,
        fileSizeBytes: Long = 1_000_000L,
        estimatedRamMb: Int = 2048,
        supportedBackends: String = """["GPU","CPU"]"""
    ): String = """
        {
          "id": "$id",
          "displayName": "Test Model",
          "parameterCountLabel": "3B",
          "quantization": "INT4",
          "fileSizeBytes": $fileSizeBytes,
          "estimatedRamMb": $estimatedRamMb,
          "sha256": "$sha256",
          "downloadUrl": "$downloadUrl",
          "requiresHfToken": false,
          "tier": "PRIMARY_MOBILE",
          "supportedBackends": $supportedBackends,
          "description": "Test model description"
        }
    """.trimIndent()
}
