package com.cinchrt.shared.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Parsed result from an MCP `initialize` JSON-RPC response.
 */
data class McpInitializeResult(
    val protocolVersion: String? = null,
    val serverName: String? = null,
    val serverVersion: String? = null
)

/**
 * Parsed page returned by an MCP `tools/list` JSON-RPC response.
 */
data class McpToolsListPage(
    val tools: List<McpDiscoveredTool>,
    val nextCursor: String? = null
)

/**
 * Pure-Kotlin JSON-RPC 2.0 request builder and response parser for MCP tool discovery & execution.
 */
object McpJsonRpcCodec {
    const val JSON_RPC_VERSION: String = "2.0"
    const val PROTOCOL_VERSION: String = "2025-03-26"
    const val MAX_LIST_PAGES: Int = 10
    const val MAX_TOOLS: Int = 200

    private const val CLIENT_NAME = "CinchRT"
    private const val CLIENT_VERSION = "0.1.0"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun buildInitializeRequest(id: Long): String = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("id", id)
        put("method", "initialize")
        putJsonObject("params") {
            put("protocolVersion", PROTOCOL_VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", CLIENT_NAME)
                put("version", CLIENT_VERSION)
            }
        }
    }.toString()

    fun buildInitializedNotification(): String = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("method", "notifications/initialized")
    }.toString()

    fun buildToolsListRequest(id: Long, cursor: String? = null): String = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("id", id)
        put("method", "tools/list")
        putJsonObject("params") {
            if (!cursor.isNullOrEmpty()) {
                put("cursor", cursor)
            }
        }
    }.toString()

    fun buildToolsCallRequest(
        id: Long,
        remoteToolName: String,
        arguments: JsonObject
    ): String = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("id", id)
        put("method", "tools/call")
        putJsonObject("params") {
            put("name", remoteToolName)
            put("arguments", arguments)
        }
    }.toString()

    /**
     * Extracts the numeric JSON-RPC `id` from [payloadJson] if it represents a JSON object with an `id`.
     */
    fun extractResponseId(payloadJson: String): Long? {
        val obj = runCatching { json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()
            ?: return null
        return (obj["id"] as? JsonPrimitive)?.longOrNull
    }

    fun parseInitializeResponse(
        payloadJson: String,
        expectedId: Long? = null
    ): Result<McpInitializeResult> = parseResultObject(payloadJson, expectedId).map { result ->
        val serverInfo = result["serverInfo"] as? JsonObject
        McpInitializeResult(
            protocolVersion = result.stringOrNull("protocolVersion"),
            serverName = serverInfo?.stringOrNull("name"),
            serverVersion = serverInfo?.stringOrNull("version")
        )
    }

    fun parseToolsListResponse(
        payloadJson: String,
        expectedId: Long? = null
    ): Result<McpToolsListPage> = parseResultObject(payloadJson, expectedId).mapCatching { result ->
        val toolsArray = result["tools"] as? JsonArray
            ?: throw protocolError("MCP tools/list response is missing 'tools' array")

        val tools = ArrayList<McpDiscoveredTool>(toolsArray.size)
        for (element in toolsArray) {
            val toolObj = element as? JsonObject
                ?: throw protocolError("MCP tool entry must be a JSON object")
            val remoteName = toolObj.stringOrNull("name")?.takeIf { it.isNotBlank() }
                ?: throw protocolError("MCP tool entry is missing a non-blank 'name'")
            val description = toolObj.stringOrNull("description") ?: ""
            val inputSchemaJson = (toolObj["inputSchema"] as? JsonObject)?.toString() ?: "{}"
            val annotationsObj = toolObj["annotations"] as? JsonObject
            val annotations = McpToolAnnotations(
                readOnlyHint = annotationsObj?.booleanOrFalse("readOnlyHint") ?: false,
                destructiveHint = annotationsObj?.booleanOrFalse("destructiveHint") ?: false,
                idempotentHint = annotationsObj?.booleanOrFalse("idempotentHint") ?: false,
                openWorldHint = annotationsObj?.booleanOrFalse("openWorldHint") ?: false
            )
            tools.add(
                McpDiscoveredTool(
                    remoteName = remoteName,
                    description = description,
                    inputSchemaJson = inputSchemaJson,
                    annotations = annotations
                )
            )
        }

        val nextCursor = result.stringOrNull("nextCursor")?.takeIf { it.isNotEmpty() }
        McpToolsListPage(tools = tools, nextCursor = nextCursor)
    }

    /**
     * Collects paginated `tools/list` pages up to [maxPages] and [maxTools] bounds.
     */
    suspend fun collectPaginatedTools(
        maxPages: Int = MAX_LIST_PAGES,
        maxTools: Int = MAX_TOOLS,
        fetchPage: suspend (cursor: String?) -> Result<McpToolsListPage>
    ): Result<List<McpDiscoveredTool>> {
        if (maxPages <= 0 || maxTools <= 0) return Result.success(emptyList())
        val collected = ArrayList<McpDiscoveredTool>()
        val seenCursors = HashSet<String>()
        var cursor: String? = null

        for (pageIndex in 0 until maxPages) {
            val page = fetchPage(cursor).getOrElse { return Result.failure(it) }
            val remaining = maxTools - collected.size
            if (remaining <= 0) break
            if (page.tools.size <= remaining) {
                collected.addAll(page.tools)
            } else {
                collected.addAll(page.tools.take(remaining))
                break
            }

            val next = page.nextCursor
            if (next.isNullOrEmpty() || !seenCursors.add(next) || collected.size >= maxTools) {
                break
            }
            cursor = next
        }
        return Result.success(collected)
    }

    fun parseToolsCallResponse(
        payloadJson: String,
        expectedId: Long? = null
    ): Result<McpToolCallOutput> = parseResultObject(payloadJson, expectedId).map { result ->
        val isError = result.booleanOrFalse("isError")
        val contentArray = result["content"] as? JsonArray ?: JsonArray(emptyList())
        val blocks = ArrayList<McpContentBlock>(contentArray.size)
        val renderedParts = ArrayList<String>(contentArray.size)

        for (element in contentArray) {
            val blockObj = element as? JsonObject ?: continue
            val block = parseContentBlock(blockObj)
            blocks.add(block)
            renderContentBlock(block)?.let { renderedParts.add(it) }
        }

        val combinedText = renderedParts.joinToString("\n")
        McpToolCallOutput(
            text = combinedText,
            isError = isError,
            contentBlocks = blocks
        )
    }

    private fun parseContentBlock(blockObj: JsonObject): McpContentBlock {
        return when (val type = blockObj.stringOrNull("type") ?: "unknown") {
            "text" -> McpContentBlock.Text(text = blockObj.stringOrNull("text") ?: "")
            "resource" -> {
                val resObj = (blockObj["resource"] as? JsonObject) ?: blockObj
                McpContentBlock.Resource(
                    uri = resObj.stringOrNull("uri") ?: "",
                    mimeType = resObj.stringOrNull("mimeType"),
                    text = resObj.stringOrNull("text")
                )
            }

            "image" -> {
                val mimeType = blockObj.stringOrNull("mimeType") ?: "application/octet-stream"
                val explicitCount = (blockObj["byteCount"] as? JsonPrimitive)?.intOrNull
                val dataStr = blockObj.stringOrNull("data")
                val byteCount = explicitCount ?: dataStr?.let(::estimateBase64ByteCount)
                McpContentBlock.Image(mimeType = mimeType, byteCount = byteCount)
            }

            else -> {
                val summary = blockObj.stringOrNull("text")
                    ?: blockObj.stringOrNull("uri")
                    ?: blockObj.toString().take(200)
                McpContentBlock.Other(type = type, summary = summary)
            }
        }
    }

    private fun renderContentBlock(block: McpContentBlock): String? = when (block) {
        is McpContentBlock.Text -> block.text
        is McpContentBlock.Resource -> {
            val header = buildString {
                append("[resource: ")
                append(block.uri.ifBlank { "unknown" })
                if (!block.mimeType.isNullOrBlank()) {
                    append(" (")
                    append(block.mimeType)
                    append(')')
                }
                append(']')
            }
            if (!block.text.isNullOrBlank()) "$header\n${block.text}" else header
        }

        is McpContentBlock.Image -> buildString {
            append("[image: ")
            append(block.mimeType)
            if (block.byteCount != null) {
                append(", ")
                append(block.byteCount)
                append(" bytes")
            }
            append(']')
        }

        is McpContentBlock.Other -> {
            if (block.summary.isNotBlank()) "[${block.type}: ${block.summary}]" else "[${block.type}]"
        }
    }

    private fun parseResultObject(
        payloadJson: String,
        expectedId: Long?
    ): Result<JsonObject> = runCatching {
        val root = json.parseToJsonElement(payloadJson) as? JsonObject
            ?: throw protocolError("JSON-RPC payload must be a JSON object")

        val idElement = root["id"]
        if (expectedId != null) {
            if (idElement != null && idElement !is JsonNull) {
                val actualId = (idElement as? JsonPrimitive)?.longOrNull
                if (actualId != expectedId) {
                    throw protocolError("Mismatched JSON-RPC response id (expected $expectedId, got $idElement)")
                }
            }
        }

        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull
            val message = errorObj.stringOrNull("message") ?: "Unknown JSON-RPC error"
            val formatted = if (code != null) {
                "JSON-RPC error ($code): $message"
            } else {
                "JSON-RPC error: $message"
            }
            throw protocolError(formatted)
        }

        if (expectedId != null && (idElement == null || idElement is JsonNull)) {
            throw protocolError("Missing JSON-RPC response id (expected $expectedId)")
        }

        root["result"] as? JsonObject
            ?: throw protocolError("JSON-RPC response is missing 'result' object")
    }

    private fun estimateBase64ByteCount(base64: String): Int {
        var nonWhitespaceChars = 0
        var paddingChars = 0
        for (ch in base64) {
            if (!ch.isWhitespace()) {
                nonWhitespaceChars++
                if (ch == '=') paddingChars++
            }
        }
        if (nonWhitespaceChars == 0) return 0
        return ((nonWhitespaceChars * 3) / 4 - paddingChars).coerceAtLeast(0)
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.booleanOrFalse(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull == true

    private fun protocolError(message: String): McpTransportException =
        McpTransportException(McpErrorCodes.MCP_PROTOCOL_ERROR, message)
}
