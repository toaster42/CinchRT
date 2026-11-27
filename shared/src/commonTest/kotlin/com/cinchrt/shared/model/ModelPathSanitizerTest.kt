package com.cinchrt.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ModelPathSanitizerTest {
    @Test
    fun sanitizeImportedFilenameRejectsTraversalWrongExtensionAndEmptyNames() {
        val invalidPayloads = listOf(
            "../evil.litertlm",
            "a/b.litertlm",
            "a\\b.litertlm",
            ".litertlm",
            "   .litertlm",
            "model.bin",
            "model.gguf",
            "model",
            "",
            "   ",
            "my..model.litertlm",
            "...litertlm",
            "evil\u0000.litertlm",
            "evil\nname.litertlm",
            "!!!.litertlm"
        )

        invalidPayloads.forEach { payload ->
            val result = ModelPathSanitizer.sanitizeImportedFilename(payload)
            assertTrue(result.isFailure, "Expected failure for payload: '$payload', got $result")
        }
    }

    @Test
    fun sanitizeImportedFilenameAcceptsAndNormalizesValidLitertlmNames() {
        assertEquals(
            "qwen-2.5-coder-3b.litertlm",
            ModelPathSanitizer.sanitizeImportedFilename("qwen-2.5-coder-3b.litertlm").getOrThrow()
        )
        assertEquals(
            "Gemma4.litertlm",
            ModelPathSanitizer.sanitizeImportedFilename("Gemma4.LITERTLM").getOrThrow()
        )
        assertEquals(
            "My_Model_v2.litertlm",
            ModelPathSanitizer.sanitizeImportedFilename("  My Model (v2)!.LiteRtLm  ").getOrThrow()
        )
    }

    @Test
    fun sanitizeIdentifierAcceptsSafeIdsAndRejectsTraversalOrControlChars() {
        assertEquals("qwen-2.5-coder-3b-int4", ModelPathSanitizer.sanitizeIdentifier("qwen-2.5-coder-3b-int4"))
        assertEquals("Gemma_4_2B", ModelPathSanitizer.sanitizeIdentifier("Gemma 4 (2B)"))

        val invalidIdentifiers = listOf(
            "",
            "   ",
            ".",
            "..",
            "../evil",
            "a/b",
            "a\\b",
            "id..segment",
            "bad\u0000id",
            "bad\rid",
            "!!!"
        )

        invalidIdentifiers.forEach { payload ->
            assertFailsWith<IllegalArgumentException>("Expected failure for identifier: '$payload'") {
                ModelPathSanitizer.sanitizeIdentifier(payload)
            }
        }
    }
}
