package com.cinchrt.app.mcp

import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolAnnotations
import com.cinchrt.shared.mcp.McpToolPolicy
import com.cinchrt.shared.mcp.McpTransportType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpServersRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `atomic persistence round-trips servers tool policies and sync state without secrets`() =
        runTest {
            val filesDir = tempFolder.newFolder("files")
            val repo = McpServersRepository(filesDir)
            assertTrue(repo.servers.value.isEmpty())

            val server = McpServerConfig(
                id = "srv-gh",
                name = "GitHub MCP",
                slug = "GitHub MCP!",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "https://mcp.github.example.com/mcp",
                authHeaderName = "Authorization",
                authHeaderPrefix = "Bearer ",
            )

            val saved = repo.upsert(server)
            assertEquals("github_mcp", saved.slug)
            assertEquals(1, repo.servers.value.size)

            val tools = listOf(
                McpDiscoveredTool(
                    remoteName = "list_issues",
                    description = "List repository issues",
                    inputSchemaJson = """{"type":"object","properties":{"repo":{"type":"string"}}}""",
                    annotations = McpToolAnnotations(readOnlyHint = true),
                ),
            )
            repo.updateSyncResult("srv-gh", tools, syncEpochMs = 1_700_000_000_000L)
            repo.setToolPolicy(
                serverId = "srv-gh",
                remoteToolName = "list_issues",
                policy = McpToolPolicy(enabled = true, trustedReadOnly = true),
            )
            repo.setServerEnabled("srv-gh", enabled = false)
            repo.updateSyncError("srv-gh", "Transient timeout")

            val current = repo.getById("srv-gh")
            assertNotNull(current)
            assertFalse(current!!.enabled)
            assertEquals(1, current.cachedTools.size)
            assertEquals(1_700_000_000_000L, current.lastSyncEpochMs)
            assertEquals("Transient timeout", current.lastError)
            assertEquals(
                McpToolPolicy(enabled = true, trustedReadOnly = true),
                current.toolPolicies["list_issues"],
            )

            // Reloading from disk restores full non-secret state.
            val reloadedRepo = McpServersRepository(filesDir)
            assertEquals(repo.servers.value, reloadedRepo.servers.value)

            val jsonFile = File(filesDir, McpServersRepository.FILE_NAME)
            assertTrue(jsonFile.exists())
            val rawJson = jsonFile.readText(Charsets.UTF_8)
            assertTrue(rawJson.contains("list_issues"))
            assertFalse(rawJson.contains("secretValue", ignoreCase = true))

            // Successful sync clears lastError while keeping tool policies.
            reloadedRepo.updateSyncResult("srv-gh", tools, syncEpochMs = 1_700_000_005_000L)
            val afterOkSync = reloadedRepo.getById("srv-gh")!!
            assertNull(afterOkSync.lastError)
            assertEquals(1_700_000_005_000L, afterOkSync.lastSyncEpochMs)
            assertEquals(true, afterOkSync.toolPolicies["list_issues"]?.trustedReadOnly)

            // Remove and clear work atomically.
            val removed = reloadedRepo.remove("srv-gh")
            assertNotNull(removed)
            assertTrue(reloadedRepo.servers.value.isEmpty())

            reloadedRepo.upsert(server.copy(id = "srv-2", name = "Local", slug = "local"))
            assertEquals(1, reloadedRepo.servers.value.size)
            reloadedRepo.clear()
            assertTrue(reloadedRepo.servers.value.isEmpty())
            reloadedRepo.reload()
            assertTrue(reloadedRepo.servers.value.isEmpty())
        }
}
