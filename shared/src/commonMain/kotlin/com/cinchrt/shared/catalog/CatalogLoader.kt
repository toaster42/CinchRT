package com.cinchrt.shared.catalog

import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelPathSanitizer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Loads and structurally validates curated [ModelCatalogEntry] catalogs.
 */
object CatalogLoader {
    private val jsonParser = Json {
        ignoreUnknownKeys = true
    }

    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Parses and validates [BundledModelCatalog.DefaultCatalogJson].
     */
    fun loadDefault(): List<ModelCatalogEntry> {
        return parseJson(BundledModelCatalog.DefaultCatalogJson)
    }

    /**
     * Parses [json] as a list of [ModelCatalogEntry] items and validates every entry.
     *
     * @throws IllegalArgumentException if [json] is malformed, empty, or fails structural validation.
     */
    fun parseJson(json: String): List<ModelCatalogEntry> {
        require(json.isNotBlank()) { "Catalog JSON must not be blank" }

        val entries = try {
            jsonParser.decodeFromString<List<ModelCatalogEntry>>(json)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("Failed to parse catalog JSON: ${e.message}", e)
        }

        return validate(entries)
    }

    /**
     * Validates structural invariants on a parsed list of [ModelCatalogEntry] records.
     *
     * @throws IllegalArgumentException if the catalog is empty or contains invalid/duplicate entries.
     */
    fun validate(entries: List<ModelCatalogEntry>): List<ModelCatalogEntry> {
        require(entries.isNotEmpty()) { "Catalog must contain at least one model entry" }

        val seenIds = HashSet<String>(entries.size)
        for (entry in entries) {
            validateEntry(entry, seenIds)
        }
        return entries
    }

    private fun validateEntry(entry: ModelCatalogEntry, seenIds: MutableSet<String>) {
        require(entry.id.isNotBlank()) { "Catalog entry id must not be blank" }
        require(ModelPathSanitizer.isValidIdentifier(entry.id)) {
            "Catalog entry id '${entry.id}' contains unsafe path characters"
        }
        require(seenIds.add(entry.id)) { "Duplicate catalog entry id: '${entry.id}'" }

        require(entry.displayName.isNotBlank()) {
            "Catalog entry '${entry.id}' displayName must not be blank"
        }
        require(entry.parameterCountLabel.isNotBlank()) {
            "Catalog entry '${entry.id}' parameterCountLabel must not be blank"
        }
        require(entry.quantization.isNotBlank()) {
            "Catalog entry '${entry.id}' quantization must not be blank"
        }
        require(entry.fileSizeBytes > 0L) {
            "Catalog entry '${entry.id}' fileSizeBytes must be positive, was ${entry.fileSizeBytes}"
        }
        require(entry.estimatedRamMb > 0) {
            "Catalog entry '${entry.id}' estimatedRamMb must be positive, was ${entry.estimatedRamMb}"
        }
        require(sha256HexRegex.matches(entry.sha256)) {
            "Catalog entry '${entry.id}' sha256 must be a 64-character hexadecimal string"
        }
        require(isValidHttpsUrl(entry.downloadUrl)) {
            "Catalog entry '${entry.id}' downloadUrl must be a valid https:// URL"
        }
        require(entry.supportedBackends.isNotEmpty()) {
            "Catalog entry '${entry.id}' supportedBackends must not be empty"
        }
        require(entry.description.isNotBlank()) {
            "Catalog entry '${entry.id}' description must not be blank"
        }
    }

    private fun isValidHttpsUrl(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        if (url.any { it.isWhitespace() }) return false
        val afterScheme = url.removePrefix("https://")
        val hostEnd = afterScheme.indexOf('/').let { if (it == -1) afterScheme.length else it }
        val host = afterScheme.substring(0, hostEnd)
        return host.isNotBlank() && !host.startsWith('.') && !host.endsWith('.')
    }
}
