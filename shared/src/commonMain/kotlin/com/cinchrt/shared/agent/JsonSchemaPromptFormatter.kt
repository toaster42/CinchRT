package com.cinchrt.shared.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Formats JSON Schema parameter definitions into compact single-line summaries
 * suitable for small on-device coding model prompt budgets.
 */
object JsonSchemaPromptFormatter {
    const val DEFAULT_MAX_SCHEMA_CHARS: Int = 240

    private const val MAX_NESTING_DEPTH: Int = 2

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val whitespaceRegex = Regex("\\s+")

    /**
     * Normalizes [text] onto a single line and enforces a strict [maxChars] upper bound.
     */
    fun clampSingleLine(
        text: String,
        maxChars: Int = DEFAULT_MAX_SCHEMA_CHARS
    ): String {
        if (maxChars <= 0) return ""
        val normalized = collapseWhitespace(text)
        if (normalized.isEmpty()) return ""
        if (normalized.length <= maxChars) return normalized
        if (maxChars <= 3) return normalized.take(maxChars)
        return normalized.take(maxChars - 3) + "..."
    }

    /**
     * Summarizes a JSON Schema [schema] object into a compact single-line argument description,
     * falling back to `"{}"` when missing or empty and capping output at [maxChars].
     */
    fun summarizeJsonSchema(
        schema: JsonObject?,
        maxChars: Int = DEFAULT_MAX_SCHEMA_CHARS
    ): String {
        if (maxChars <= 0) return ""
        val properties = schema?.get("properties") as? JsonObject
        if (properties == null || properties.isEmpty()) {
            return clampSingleLine("{}", maxChars)
        }

        val requiredNames = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { prim -> prim.isString }?.content }
            ?.toSet()
            ?: emptySet()

        val entries = properties.entries.map { (rawName, rawProp) ->
            val cleanName = collapseWhitespace(rawName)
            val typeSummary = describePropertyType(rawProp as? JsonObject, depth = 0)
            val requirement = if (rawName in requiredNames) "required" else "optional"
            "\"$cleanName\": $typeSummary ($requirement)"
        }

        val singleLine = collapseWhitespace("{${entries.joinToString(", ")}}")
        if (singleLine.length <= maxChars) return singleLine
        if (maxChars <= 4) return singleLine.take(maxChars)
        return singleLine.take(maxChars - 4).trimEnd(',', ' ') + "...}"
    }

    /**
     * Safely parses [schemaJson] with a lenient JSON parser and delegates to [summarizeJsonSchema],
     * falling back to `"{}"` on blank or invalid JSON.
     */
    fun summarizeJsonSchemaString(
        schemaJson: String?,
        maxChars: Int = DEFAULT_MAX_SCHEMA_CHARS
    ): String {
        if (maxChars <= 0) return ""
        if (schemaJson.isNullOrBlank()) return clampSingleLine("{}", maxChars)
        val parsed = runCatching {
            lenientJson.parseToJsonElement(schemaJson) as? JsonObject
        }.getOrNull()
        return summarizeJsonSchema(parsed, maxChars)
    }

    private fun describePropertyType(prop: JsonObject?, depth: Int): String {
        if (prop == null) return "any"

        val enumValues = (prop["enum"] as? JsonArray)
            ?.mapNotNull { element ->
                val raw = (element as? JsonPrimitive)?.content ?: element.toString()
                collapseWhitespace(raw).takeIf { it.isNotEmpty() }
            }
            .orEmpty()
        if (enumValues.isNotEmpty()) {
            return "enum[${enumValues.joinToString("|")}]"
        }

        val typeElement = prop["type"]
        val resolvedType = when (typeElement) {
            is JsonPrimitive -> typeElement.takeIf { it.isString }?.content?.let(::collapseWhitespace)
            is JsonArray -> typeElement
                .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.let(::collapseWhitespace) }
                .filter { it.isNotEmpty() }
                .joinToString("|")
                .takeIf { it.isNotEmpty() }
            else -> null
        }

        if (resolvedType == "object") {
            return formatObjectType(prop, depth)
        }
        if (resolvedType == "array") {
            if (depth >= MAX_NESTING_DEPTH) return "array"
            val itemsObj = prop["items"] as? JsonObject ?: return "array"
            val itemType = describePropertyType(itemsObj, depth + 1)
            return if (itemType == "any") "array" else "array<$itemType>"
        }
        if (!resolvedType.isNullOrEmpty()) {
            return resolvedType
        }

        val nestedProps = prop["properties"] as? JsonObject
        if (nestedProps != null && nestedProps.isNotEmpty()) {
            return formatObjectType(prop, depth)
        }

        if (depth < MAX_NESTING_DEPTH) {
            val unionArray = (prop["anyOf"] as? JsonArray) ?: (prop["oneOf"] as? JsonArray)
            if (unionArray != null) {
                val unionTypes = unionArray
                    .mapNotNull { element ->
                        (element as? JsonObject)?.let { describePropertyType(it, depth + 1) }
                    }
                    .distinct()
                if (unionTypes.isNotEmpty()) {
                    return unionTypes.joinToString("|")
                }
            }
        }

        return "any"
    }

    private fun formatObjectType(prop: JsonObject, depth: Int): String {
        if (depth >= MAX_NESTING_DEPTH) return "object"
        val nestedProps = prop["properties"] as? JsonObject
        if (nestedProps == null || nestedProps.isEmpty()) return "object"
        val nestedKeys = nestedProps.keys
            .map(::collapseWhitespace)
            .filter { it.isNotEmpty() }
        return if (nestedKeys.isEmpty()) "object" else "object{${nestedKeys.joinToString(",")}}"
    }

    private fun collapseWhitespace(text: String): String =
        text.replace(whitespaceRegex, " ").trim()
}
