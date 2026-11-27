package com.cinchrt.shared.benchmark

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Versioned JSON serializer/deserializer for [BenchmarkReport] exports.
 *
 * Enforces `schemaVersion == 1` and intentionally excludes all credentials or auth tokens from
 * serialized benchmark artifacts.
 */
object BenchmarkReportJson {
    const val CURRENT_SCHEMA_VERSION = 1

    val json: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * Serializes [report] into pretty-printed JSON after verifying `schemaVersion == 1`.
     *
     * @throws IllegalArgumentException if [report.schemaVersion] is not [CURRENT_SCHEMA_VERSION].
     */
    fun encode(report: BenchmarkReport): String {
        require(report.schemaVersion == CURRENT_SCHEMA_VERSION) {
            "Unsupported BenchmarkReport schemaVersion=${report.schemaVersion}; expected $CURRENT_SCHEMA_VERSION"
        }
        return json.encodeToString(BenchmarkReport.serializer(), report)
    }

    /**
     * Deserializes [rawJson] into a [BenchmarkReport] and enforces `schemaVersion == 1`.
     *
     * @throws IllegalArgumentException if [rawJson] is blank, malformed, or uses an unsupported schema version.
     */
    fun decode(rawJson: String): BenchmarkReport {
        require(rawJson.isNotBlank()) { "BenchmarkReport JSON must not be blank" }
        val report = try {
            json.decodeFromString(BenchmarkReport.serializer(), rawJson)
        } catch (error: SerializationException) {
            throw IllegalArgumentException("Failed to decode BenchmarkReport JSON: ${error.message}", error)
        }
        require(report.schemaVersion == CURRENT_SCHEMA_VERSION) {
            "Unsupported BenchmarkReport schemaVersion=${report.schemaVersion}; expected $CURRENT_SCHEMA_VERSION"
        }
        return report
    }
}
