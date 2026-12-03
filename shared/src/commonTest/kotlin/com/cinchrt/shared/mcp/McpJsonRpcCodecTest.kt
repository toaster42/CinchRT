package com.cinchrt.shared.mcp

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpJsonRpcCodecTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun buildRequestsProduceValidJsonRpc20Payloads() {
        val initObj = json.parseToJsonElement(McpJsonRpcCodec.buildInitializeRequest(1L)).jsonObject
        assertEquals("2.0", initObj["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals(1, initObj["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("initialize", initObj["method"]?.jsonPrimitive?.content)
        val initParams = initObj["params"]!!.jsonObject
        assertEquals(McpJsonRpcCodec.PROTOCOL_VERSION, initParams["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals("CinchRT", initParams["clientInfo"]!!.jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("0.1.0", initParams["clientInfo"]!!.jsonObject["version"]?.jsonPrimitive?.content)
        assertTrue(initParams["capabilities"] is JsonObject)

        val notifObj = json.parseToJsonElement(McpJsonRpcCodec.buildInitializedNotification()).jsonObject
        assertEquals("2.0", notifObj["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals("notifications/initialized", notifObj["method"]?.jsonPrimitive?.content)
        assertFalse(notifObj.containsKey("id"))

        val listNoCursor = json.parseToJsonElement(McpJsonRpcCodec.buildToolsListRequest(2L)).jsonObject
        assertEquals("tools/list", listNoCursor["method"]?.jsonPrimitive?.content)
        assertEquals(2, listNoCursor["id"]?.jsonPrimitive?.intOrNull)
        assertFalse(listNoCursor["params"]!!.jsonObject.containsKey("cursor"))

        val listWithCursor = json.parseToJsonElement(
            McpJsonRpcCodec.buildToolsListRequest(3L, cursor = "page-2")
        ).jsonObject
        assertEquals("page-2", listWithCursor["params"]!!.jsonObject["cursor"]?.jsonPrimitive?.content)

        val args = buildJsonObject {
            put("repo", "CinchRT")
            put("limit", 5)
        }
        val callObj = json.parseToJsonElement(
            McpJsonRpcCodec.buildToolsCallRequest(4L, "list_issues", args)
        ).jsonObject
        assertEquals("tools/call", callObj["method"]?.jsonPrimitive?.content)
        assertEquals(4, callObj["id"]?.jsonPrimitive?.intOrNull)
        val callParams = callObj["params"]!!.jsonObject
        assertEquals("list_issues", callParams["name"]?.jsonPrimitive?.content)
        assertEquals("CinchRT", callParams["arguments"]!!.jsonObject["repo"]?.jsonPrimitive?.content)
        assertEquals(5, callParams["arguments"]!!.jsonObject["limit"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun parseInitializeResponseValidatesIdAndExtractsMetadata() {
        val payload = """
            {
              "jsonrpc": "2.0",
              "id": 10,
              "result": {
                "protocolVersion": "2025-03-26",
                "serverInfo": {
                  "name": "demo-mcp",
                  "version": "1.2.3"
                }
              }
            }
        """.trimIndent()

        assertEquals(10L, McpJsonRpcCodec.extractResponseId(payload))
        val parsed = McpJsonRpcCodec.parseInitializeResponse(payload, expectedId = 10L).getOrThrow()
        assertEquals("2025-03-26", parsed.protocolVersion)
        assertEquals("demo-mcp", parsed.serverName)
        assertEquals("1.2.3", parsed.serverVersion)

        val mismatched = McpJsonRpcCodec.parseInitializeResponse(payload, expectedId = 99L)
        assertTrue(mismatched.isFailure)
    }

    @Test
    fun parseToolsListResponseExtractsAnnotationsSchemaAndNextCursor() {
        val payload = """
            {
              "jsonrpc": "2.0",
              "id": 2,
              "result": {
                "tools": [
                  {
                    "name": "search_issues",
                    "description": "Search GitHub issues",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "query": { "type": "string" }
                      },
                      "required": ["query"]
                    },
                    "annotations": {
                      "readOnlyHint": true,
                      "destructiveHint": false,
                      "idempotentHint": true,
                      "openWorldHint": true
                    }
                  },
                  {
                    "name": "delete_branch"
                  }
                ],
                "nextCursor": "cursor-2"
              }
            }
        """.trimIndent()

        val page = McpJsonRpcCodec.parseToolsListResponse(payload, expectedId = 2L).getOrThrow()
        assertEquals("cursor-2", page.nextCursor)
        assertEquals(2, page.tools.size)

        val first = page.tools[0]
        assertEquals("search_issues", first.remoteName)
        assertEquals("Search GitHub issues", first.description)
        assertTrue(first.inputSchemaJson.contains("\"query\""))
        assertTrue(first.annotations.readOnlyHint)
        assertFalse(first.annotations.destructiveHint)
        assertTrue(first.annotations.idempotentHint)
        assertTrue(first.annotations.openWorldHint)

        val second = page.tools[1]
        assertEquals("delete_branch", second.remoteName)
        assertEquals("", second.description)
        assertEquals("{}", second.inputSchemaJson)
        assertFalse(second.annotations.readOnlyHint)
    }

    @Test
    fun collectPaginatedToolsEnforcesPageAndToolBounds() = runTest {
        var calls = 0
        val result = McpJsonRpcCodec.collectPaginatedTools(maxPages = 10, maxTools = 200) { cursor ->
            calls++
            when (cursor) {
                null -> Result.success(
                    McpToolsListPage(
                        tools = listOf(McpDiscoveredTool("t1"), McpDiscoveredTool("t2")),
                        nextCursor = "c2"
                    )
                )

                "c2" -> Result.success(
                    McpToolsListPage(
                        tools = listOf(McpDiscoveredTool("t3")),
                        nextCursor = null
                    )
                )

                else -> error("Unexpected cursor: $cursor")
            }
        }.getOrThrow()

        assertEquals(2, calls)
        assertEquals(listOf("t1", "t2", "t3"), result.map { it.remoteName })

        // Test maxPages and maxTools caps against infinite pagination
        var cappedCalls = 0
        val cappedByTools = McpJsonRpcCodec.collectPaginatedTools(maxPages = 10, maxTools = 5) { cursor ->
            cappedCalls++
            val base = ((cursor?.toIntOrNull() ?: 0) * 3)
            Result.success(
                McpToolsListPage(
                    tools = (1..3).map { McpDiscoveredTool("tool_${base + it}") },
                    nextCursor = "${(cursor?.toIntOrNull() ?: 0) + 1}"
                )
            )
        }.getOrThrow()
        assertEquals(2, cappedCalls)
        assertEquals(5, cappedByTools.size)

        var maxPageCalls = 0
        val cappedByPages = McpJsonRpcCodec.collectPaginatedTools(maxPages = 3, maxTools = 200) { cursor ->
            maxPageCalls++
            Result.success(
                McpToolsListPage(
                    tools = listOf(McpDiscoveredTool("p_$maxPageCalls")),
                    nextCursor = "next_$maxPageCalls"
                )
            )
        }.getOrThrow()
        assertEquals(3, maxPageCalls)
        assertEquals(3, cappedByPages.size)
    }

    @Test
    fun parseToolsCallResponseNormalizesTextResourceImageOtherAndIsError() {
        val payload = """
            {
              "jsonrpc": "2.0",
              "id": 5,
              "result": {
                "isError": false,
                "content": [
                  { "type": "text", "text": "Line 1" },
                  {
                    "type": "resource",
                    "resource": {
                      "uri": "file:///README.md",
                      "mimeType": "text/markdown",
                      "text": "# Hello"
                    }
                  },
                  {
                    "type": "image",
                    "mimeType": "image/png",
                    "data": "AQIDBA=="
                  },
                  {
                    "type": "audio",
                    "text": "clip summary"
                  }
                ]
              }
            }
        """.trimIndent()

        val output = McpJsonRpcCodec.parseToolsCallResponse(payload, expectedId = 5L).getOrThrow()
        assertFalse(output.isError)
        assertEquals(4, output.contentBlocks.size)
        assertEquals(McpContentBlock.Text("Line 1"), output.contentBlocks[0])
        assertEquals(
            McpContentBlock.Resource(
                uri = "file:///README.md",
                mimeType = "text/markdown",
                text = "# Hello"
            ),
            output.contentBlocks[1]
        )
        assertEquals(
            McpContentBlock.Image(mimeType = "image/png", byteCount = 4),
            output.contentBlocks[2]
        )
        assertEquals(
            McpContentBlock.Other(type = "audio", summary = "clip summary"),
            output.contentBlocks[3]
        )

        assertTrue(output.text.contains("Line 1"))
        assertTrue(output.text.contains("[resource: file:///README.md (text/markdown)]"))
        assertTrue(output.text.contains("# Hello"))
        assertTrue(output.text.contains("[image: image/png, 4 bytes]"))
        assertTrue(output.text.contains("[audio: clip summary]"))

        // Verify polymorphic McpContentBlock serialization does not collide with Other.type
        val encoded = json.encodeToString(McpToolCallOutput.serializer(), output)
        val decoded = json.decodeFromString(McpToolCallOutput.serializer(), encoded)
        assertEquals(output, decoded)

        val errorCallPayload = """
            {
              "jsonrpc": "2.0",
              "id": 6,
              "result": {
                "isError": true,
                "content": [
                  { "type": "text", "text": "Rate limit exceeded" }
                ]
              }
            }
        """.trimIndent()
        val errOutput = McpJsonRpcCodec.parseToolsCallResponse(errorCallPayload, expectedId = 6L).getOrThrow()
        assertTrue(errOutput.isError)
        assertEquals("Rate limit exceeded", errOutput.text)
    }

    @Test
    fun parseResponsesFailCleanlyOnJsonRpcErrorsAndInvalidPayloads() {
        val rpcError = """
            {
              "jsonrpc": "2.0",
              "id": 7,
              "error": {
                "code": -32601,
                "message": "Method not found"
              }
            }
        """.trimIndent()
        val failure = McpJsonRpcCodec.parseToolsCallResponse(rpcError, expectedId = 7L)
        assertTrue(failure.isFailure)
        val exception = failure.exceptionOrNull() as McpTransportException
        assertEquals(McpErrorCodes.MCP_PROTOCOL_ERROR, exception.errorCode)
        assertTrue(exception.message.contains("-32601"))
        assertTrue(exception.message.contains("Method not found"))

        assertTrue(McpJsonRpcCodec.parseToolsListResponse("not-json", expectedId = 1L).isFailure)
        assertNull(McpJsonRpcCodec.extractResponseId("not-json"))
        assertTrue(
            McpJsonRpcCodec.parseToolsListResponse(
                """{"jsonrpc":"2.0","id":1,"result":{}}""",
                expectedId = 1L
            ).isFailure
        )
    }
}
