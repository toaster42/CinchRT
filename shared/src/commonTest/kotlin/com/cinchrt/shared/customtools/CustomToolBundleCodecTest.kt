package com.cinchrt.shared.customtools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CustomToolBundleCodecTest {

    @Test
    fun exportJsonStripsSensitiveHeadersWhilePreservingBenignHeadersAndSchemaVersion() {
        val webhookTool = CustomToolDefinition(
            id = "wh-1",
            name = "Deploy Hook",
            description = "Trigger deploy",
            trustedReadOnly = true,
            parameters = listOf(
                CustomToolParameter(name = "env", type = CustomToolParamType.STRING, required = true)
            ),
            backend = CustomToolBackend.HttpsWebhook(
                urlTemplate = "https://api.example.com/deploy/{{env}}",
                method = CustomHttpMethod.POST,
                headers = mapOf(
                    "Authorization" to "Bearer super-secret-token",
                    "X-API-Key" to "secret-api-key",
                    "X-Subscription-Token" to "sub-secret",
                    "X-Custom-Auth" to "custom-secret",
                    "Accept" to "application/json",
                    "Content-Type" to "application/json"
                ),
                authHeaderName = "X-Custom-Auth",
                bodyTemplateJson = """{"environment": "{{env}}"}"""
            )
        )
        val termuxTool = CustomToolDefinition(
            id = "sh-1",
            name = "Run Tests",
            description = "Run unit tests",
            trustedReadOnly = true,
            parameters = emptyList(),
            backend = CustomToolBackend.TermuxShell(
                executable = "pytest",
                argsTemplate = listOf("-q"),
                workingDir = "tests"
            )
        )

        val exportedJson = CustomToolBundleCodec.exportJson(listOf(webhookTool, termuxTool))

        assertFalse(exportedJson.contains("super-secret-token"))
        assertFalse(exportedJson.contains("secret-api-key"))
        assertFalse(exportedJson.contains("sub-secret"))
        assertFalse(exportedJson.contains("custom-secret"))

        val root = Json.parseToJsonElement(exportedJson).jsonObject
        assertEquals(
            CustomToolExportBundle.CURRENT_SCHEMA_VERSION,
            root["schemaVersion"]!!.jsonPrimitive.int
        )
        val exportedHeaders = root["tools"]!!.jsonArray[0]
            .jsonObject["backend"]!!
            .jsonObject["headers"]!!
            .jsonObject
        assertEquals(setOf("Accept", "Content-Type"), exportedHeaders.keys)

        // Importing the exported JSON succeeds and forces trustedReadOnly = false
        val reimported = CustomToolBundleCodec.importJson(exportedJson).getOrThrow()
        assertEquals(2, reimported.size)
        assertFalse(reimported[0].trustedReadOnly)
        assertFalse(reimported[1].trustedReadOnly)
        assertEquals("wh-1", reimported[0].id)
        assertEquals("sh-1", reimported[1].id)
    }

    @Test
    fun importJsonGeneratesDeterministicIdsAndForcesTrustedReadOnlyFalse() {
        val rawJson = """
            {
              "schemaVersion": 1,
              "tools": [
                {
                  "name": "Fetch Release",
                  "description": "Lookup release",
                  "trustedReadOnly": true,
                  "parameters": [
                    {"name": "tag", "type": "STRING", "required": true}
                  ],
                  "backend": {
                    "type": "https_webhook",
                    "urlTemplate": "https://api.example.com/releases/{{tag}}",
                    "method": "GET"
                  }
                }
              ]
            }
        """.trimIndent()

        val firstImport = CustomToolBundleCodec.importJson(rawJson).getOrThrow()
        val secondImport = CustomToolBundleCodec.importJson(rawJson).getOrThrow()

        assertEquals(1, firstImport.size)
        val tool = firstImport[0]
        assertTrue(tool.id.isNotBlank())
        assertEquals(tool.id, secondImport[0].id)
        assertFalse(tool.trustedReadOnly)
    }

    @Test
    fun importJsonRejectsInvalidVersionEmptyToolsUnsafeBackendsAndBadSchemas() {
        // Unsupported schemaVersion
        assertTrue(
            CustomToolBundleCodec.importJson(
                """{"schemaVersion": 99, "tools": [{"id": "1", "name": "ok", "backend": {"type": "termux_shell", "executable": "echo"}}]}"""
            ).isFailure
        )

        // Empty tools list
        assertTrue(
            CustomToolBundleCodec.importJson(
                """{"schemaVersion": 1, "tools": []}"""
            ).isFailure
        )

        // Blank input
        assertTrue(CustomToolBundleCodec.importJson("   ").isFailure)

        // Unsafe HTTPS host placeholder
        assertTrue(
            CustomToolBundleCodec.importJson(
                """
                {
                  "schemaVersion": 1,
                  "tools": [
                    {
                      "id": "bad-url",
                      "name": "Unsafe Webhook",
                      "parameters": [{"name": "host", "type": "STRING"}],
                      "backend": {
                        "type": "https_webhook",
                        "urlTemplate": "https://{{host}}/api"
                      }
                    }
                  ]
                }
                """.trimIndent()
            ).isFailure
        )

        // Unsafe Termux executable / workingDir traversal
        assertTrue(
            CustomToolBundleCodec.importJson(
                """
                {
                  "schemaVersion": 1,
                  "tools": [
                    {
                      "id": "bad-shell",
                      "name": "Unsafe Shell",
                      "backend": {
                        "type": "termux_shell",
                        "executable": "sh;rm",
                        "workingDir": "."
                      }
                    }
                  ]
                }
                """.trimIndent()
            ).isFailure
        )
        assertTrue(
            CustomToolBundleCodec.importJson(
                """
                {
                  "schemaVersion": 1,
                  "tools": [
                    {
                      "id": "bad-dir",
                      "name": "Escaping Shell",
                      "backend": {
                        "type": "termux_shell",
                        "executable": "echo",
                        "workingDir": "../outside"
                      }
                    }
                  ]
                }
                """.trimIndent()
            ).isFailure
        )

        // Invalid parameter schema
        assertTrue(
            CustomToolBundleCodec.importJson(
                """
                {
                  "schemaVersion": 1,
                  "tools": [
                    {
                      "id": "bad-param",
                      "name": "Bad Param",
                      "parameters": [{"name": "1invalid", "type": "INTEGER"}],
                      "backend": {
                        "type": "termux_shell",
                        "executable": "echo"
                      }
                    }
                  ]
                }
                """.trimIndent()
            ).isFailure
        )
    }
}
