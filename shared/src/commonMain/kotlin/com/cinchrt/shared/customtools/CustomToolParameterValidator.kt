package com.cinchrt.shared.customtools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Validates Custom Tool parameter schemas and invocation argument payloads with strict JSON typing
 * (zero string-to-number or string-to-boolean coercion).
 */
object CustomToolParameterValidator {
    private val paramNameRegex = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
    private val strictIntegerRegex = Regex("^-?(0|[1-9][0-9]*)$")
    private val strictNumberRegex = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")

    fun isValidParameterName(name: String): Boolean = paramNameRegex.matches(name)

    /**
     * Validates [parameters] schema definitions: valid identifier names, no duplicates,
     * valid enum entries, and well-typed `defaultValue` matching type and `enumValues`.
     */
    fun validateSchema(parameters: List<CustomToolParameter>): Result<Unit> = runCatching {
        val seenNames = HashSet<String>(parameters.size)
        for (param in parameters) {
            require(isValidParameterName(param.name)) {
                "Invalid parameter name '${param.name}': must match ^[A-Za-z_][A-Za-z0-9_]{0,63}$"
            }
            require(seenNames.add(param.name)) {
                "Duplicate parameter name '${param.name}'"
            }

            if (param.enumValues.isNotEmpty()) {
                for (enumItem in param.enumValues) {
                    require('\u0000' !in enumItem) {
                        "Parameter '${param.name}' enum value must not contain NUL bytes"
                    }
                    parseTypedStringValue(
                        paramName = param.name,
                        type = param.type,
                        rawValue = enumItem,
                        contextLabel = "enum value"
                    )
                }
            }

            val defaultValue = param.defaultValue
            if (defaultValue != null) {
                val parsedDefault = parseTypedStringValue(
                    paramName = param.name,
                    type = param.type,
                    rawValue = defaultValue,
                    contextLabel = "defaultValue"
                )
                enforceEnumMembership(param, parsedDefault, contextLabel = "defaultValue")
            }
        }
    }

    /**
     * Strictly validates [arguments] against [parameters], rejecting unknown keys, missing required
     * arguments without a default, NUL bytes, coerced types, and out-of-enum values.
     */
    fun validateInvocation(
        parameters: List<CustomToolParameter>,
        arguments: JsonObject
    ): Result<Map<String, JsonPrimitive>> = runCatching {
        validateSchema(parameters).getOrThrow()

        val paramByName = parameters.associateBy { it.name }
        for (key in arguments.keys) {
            require(key in paramByName) {
                "Unknown argument '$key'"
            }
        }

        val validated = LinkedHashMap<String, JsonPrimitive>(parameters.size)
        for (param in parameters) {
            val rawElement = arguments[param.name]
            if (rawElement == null) {
                val defaultValue = param.defaultValue
                if (defaultValue != null) {
                    val parsedDefault = parseTypedStringValue(
                        paramName = param.name,
                        type = param.type,
                        rawValue = defaultValue,
                        contextLabel = "defaultValue"
                    )
                    enforceEnumMembership(param, parsedDefault, contextLabel = "defaultValue")
                    validated[param.name] = parsedDefault
                } else if (param.required) {
                    throw IllegalArgumentException("Missing required argument '${param.name}'")
                }
                continue
            }

            val primitive = (rawElement as? JsonPrimitive)?.takeIf { it !is JsonNull }
                ?: throw IllegalArgumentException(
                    "Argument '${param.name}' must be a non-null JSON ${param.type.name.lowercase()}"
                )

            val typedPrimitive = validateRuntimePrimitive(param, primitive)
            enforceEnumMembership(param, typedPrimitive, contextLabel = "argument")
            validated[param.name] = typedPrimitive
        }

        validated
    }

    private fun validateRuntimePrimitive(
        param: CustomToolParameter,
        primitive: JsonPrimitive
    ): JsonPrimitive {
        return when (param.type) {
            CustomToolParamType.STRING -> {
                require(primitive.isString) {
                    "Argument '${param.name}' must be a JSON string"
                }
                require('\u0000' !in primitive.content) {
                    "Argument '${param.name}' must not contain NUL bytes"
                }
                primitive
            }

            CustomToolParamType.INTEGER -> {
                require(!primitive.isString) {
                    "Argument '${param.name}' must be a JSON integer (string coercion is not allowed)"
                }
                val longVal = primitive.longOrNull
                require(longVal != null) {
                    "Argument '${param.name}' must be a valid JSON integer"
                }
                primitive
            }

            CustomToolParamType.NUMBER -> {
                require(!primitive.isString) {
                    "Argument '${param.name}' must be a JSON number (string coercion is not allowed)"
                }
                val doubleVal = primitive.doubleOrNull
                require(doubleVal != null && doubleVal.isFinite()) {
                    "Argument '${param.name}' must be a finite JSON number"
                }
                primitive
            }

            CustomToolParamType.BOOLEAN -> {
                require(!primitive.isString) {
                    "Argument '${param.name}' must be a JSON boolean (string coercion is not allowed)"
                }
                val boolVal = primitive.booleanOrNull
                require(boolVal != null) {
                    "Argument '${param.name}' must be a JSON boolean"
                }
                primitive
            }
        }
    }

    private fun parseTypedStringValue(
        paramName: String,
        type: CustomToolParamType,
        rawValue: String,
        contextLabel: String
    ): JsonPrimitive {
        require('\u0000' !in rawValue) {
            "Parameter '$paramName' $contextLabel must not contain NUL bytes"
        }

        return when (type) {
            CustomToolParamType.STRING -> JsonPrimitive(rawValue)

            CustomToolParamType.INTEGER -> {
                require(strictIntegerRegex.matches(rawValue)) {
                    "Parameter '$paramName' $contextLabel '$rawValue' is not a valid integer"
                }
                val parsed = rawValue.toLongOrNull()
                    ?: throw IllegalArgumentException(
                        "Parameter '$paramName' $contextLabel '$rawValue' is out of 64-bit integer range"
                    )
                JsonPrimitive(parsed)
            }

            CustomToolParamType.NUMBER -> {
                require(strictNumberRegex.matches(rawValue)) {
                    "Parameter '$paramName' $contextLabel '$rawValue' is not a valid JSON number"
                }
                val parsed = rawValue.toDoubleOrNull()
                require(parsed != null && parsed.isFinite()) {
                    "Parameter '$paramName' $contextLabel '$rawValue' is not a finite number"
                }
                JsonPrimitive(parsed)
            }

            CustomToolParamType.BOOLEAN -> {
                when (rawValue) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    else -> throw IllegalArgumentException(
                        "Parameter '$paramName' $contextLabel '$rawValue' must be 'true' or 'false'"
                    )
                }
            }
        }
    }

    private fun enforceEnumMembership(
        param: CustomToolParameter,
        primitive: JsonPrimitive,
        contextLabel: String
    ) {
        if (param.enumValues.isEmpty()) return
        val matches = when (param.type) {
            CustomToolParamType.STRING -> primitive.content in param.enumValues
            CustomToolParamType.INTEGER -> {
                val target = primitive.longOrNull
                param.enumValues.any { it == primitive.content || it.toLongOrNull() == target }
            }
            CustomToolParamType.NUMBER -> {
                val target = primitive.doubleOrNull
                param.enumValues.any { it == primitive.content || (target != null && it.toDoubleOrNull() == target) }
            }
            CustomToolParamType.BOOLEAN -> primitive.content in param.enumValues
        }
        require(matches) {
            "Parameter '${param.name}' $contextLabel '${primitive.content}' must be one of ${param.enumValues}"
        }
    }
}
