package com.cinchrt.shared.agent

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsonSchemaPromptFormatterTest {

    @Test
    fun formatsRequiredOptionalEnumArrayAndNestedPropertiesOnSingleLine() {
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("query", buildJsonObject { put("type", "string") })
                    put(
                        "mode",
                        buildJsonObject {
                            put("type", "string")
                            put(
                                "enum",
                                buildJsonArray {
                                    add(kotlinx.serialization.json.JsonPrimitive("fast"))
                                    add(kotlinx.serialization.json.JsonPrimitive("full"))
                                }
                            )
                        }
                    )
                    put(
                        "tags",
                        buildJsonObject {
                            put("type", "array")
                            put("items", buildJsonObject { put("type", "string") })
                        }
                    )
                    put(
                        "filter",
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("author", buildJsonObject { put("type", "string") })
                                    put("limit", buildJsonObject { put("type", "integer") })
                                }
                            )
                        }
                    )
                }
            )
            put(
                "required",
                buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("query"))
                }
            )
        }

        val summary = JsonSchemaPromptFormatter.summarizeJsonSchema(schema)
        assertFalse(summary.contains('\n'))
        assertFalse(summary.contains('\r'))
        assertEquals(
            """{"query": string (required), "mode": enum[fast|full] (optional), "tags": array<string> (optional), "filter": object{author,limit} (optional)}""",
            summary
        )
    }

    @Test
    fun returnsEmptyBracesForNullEmptyBlankOrInvalidSchemas() {
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchema(null))
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchema(buildJsonObject { }))
        assertEquals(
            "{}",
            JsonSchemaPromptFormatter.summarizeJsonSchema(
                buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject { })
                }
            )
        )
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchemaString(null))
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchemaString("  \n\t "))
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchemaString("{not-valid-json"))
        assertEquals("{}", JsonSchemaPromptFormatter.summarizeJsonSchemaString("[1, 2, 3]"))
    }

    @Test
    fun enforcesStrictMaxCharCapAndFlattensMultilineInput() {
        val largeSchema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    for (i in 1..20) {
                        put(
                            "parameter_number_$i",
                            buildJsonObject { put("type", "string") }
                        )
                    }
                }
            )
        }

        val defaultCapped = JsonSchemaPromptFormatter.summarizeJsonSchema(largeSchema)
        assertTrue(
            defaultCapped.length <= JsonSchemaPromptFormatter.DEFAULT_MAX_SCHEMA_CHARS,
            "Expected <= 240 chars, got ${defaultCapped.length}: $defaultCapped"
        )
        assertTrue(defaultCapped.endsWith("...}"))
        assertFalse(defaultCapped.contains('\n'))

        val customCapped = JsonSchemaPromptFormatter.summarizeJsonSchema(largeSchema, maxChars = 60)
        assertTrue(customCapped.length <= 60, "Expected <= 60 chars, got ${customCapped.length}")
        assertTrue(customCapped.endsWith("...}"))

        val multilineJson = """
            {
              "type": "object",
              "properties": {
                "repo\nname": { "type": "string" }
              },
              "required": ["repo\nname"]
            }
        """.trimIndent()
        val parsedSummary = JsonSchemaPromptFormatter.summarizeJsonSchemaString(multilineJson)
        assertFalse(parsedSummary.contains('\n'))
        assertFalse(parsedSummary.contains('\r'))
        assertTrue(parsedSummary.contains("\"repo name\": string (required)"))

        val clamped = JsonSchemaPromptFormatter.clampSingleLine("hello\n  world   ${"x".repeat(300)}", 50)
        assertTrue(clamped.length <= 50)
        assertFalse(clamped.contains('\n'))
        assertTrue(clamped.endsWith("..."))
        assertEquals("", JsonSchemaPromptFormatter.clampSingleLine("abc", maxChars = 0))
    }
}
