package com.cinchrt.desktop.storage

import com.cinchrt.app.tools.ToolSecretIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class DesktopEncryptedSecretStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `encrypts tokens with AES-256-GCM without plaintext on disk and uses fresh IV per write`() {
        val configDir = tempFolder.newFolder("cfg")
        val vault = DesktopEncryptedSecretVault(configDir)
        val hfStore = DesktopHfTokenStore(vault)
        val gitStore = DesktopGitTokenStore(vault)
        val searchStore = DesktopWebSearchTokenStore(vault)
        val toolStore = DesktopToolSecretStore(vault)

        val hfSecret = "hf_secret_desktop_value_12345"
        val gitSecret = "ghp_desktop_git_secret_67890"
        val searchSecret = "BSA_brave_search_key_abcdef"
        val mcpSecret = "mcp_token_xyz_999"

        hfStore.saveToken(hfSecret)
        gitStore.saveToken(gitSecret)
        searchStore.saveToken(searchSecret)
        toolStore.saveSecret(ToolSecretIds.mcpServer("srv1"), mcpSecret)

        assertTrue(vault.masterKeyFile.exists())
        val hfEncFile = vault.namespaceFile(DesktopHfTokenStore.NAMESPACE)
        val gitEncFile = vault.namespaceFile(DesktopGitTokenStore.NAMESPACE)
        assertTrue(hfEncFile.exists())
        assertTrue(gitEncFile.exists())

        val firstRawDisk = hfEncFile.readText()
        assertFalse("Encrypted file must not contain plaintext HF secret", firstRawDisk.contains(hfSecret))
        assertFalse(gitEncFile.readText().contains(gitSecret))
        assertFalse(vault.namespaceFile(DesktopWebSearchTokenStore.NAMESPACE).readText().contains(searchSecret))
        assertFalse(vault.namespaceFile(DesktopToolSecretStore.NAMESPACE).readText().contains(mcpSecret))

        // Re-read from a fresh vault instance pointing at same directory
        val reloadedVault = DesktopEncryptedSecretVault(configDir)
        assertEquals(hfSecret, DesktopHfTokenStore(reloadedVault).getToken())
        assertEquals(gitSecret, DesktopGitTokenStore(reloadedVault).getToken())
        assertEquals(searchSecret, DesktopWebSearchTokenStore(reloadedVault).getToken())
        assertEquals(mcpSecret, DesktopToolSecretStore(reloadedVault).getSecret(ToolSecretIds.mcpServer("srv1")))
        assertEquals("mcp••••••_999", DesktopToolSecretStore(reloadedVault).maskedSecret(ToolSecretIds.mcpServer("srv1")))

        // Saving again uses a fresh random 12-byte IV
        hfStore.saveToken(hfSecret)
        val secondRawDisk = hfEncFile.readText()
        assertNotEquals(firstRawDisk, secondRawDisk)

        // Clear operations
        hfStore.clearToken()
        assertFalse(hfStore.hasToken())
        assertNull(hfStore.getToken())
        toolStore.clearSecret(ToolSecretIds.mcpServer("srv1"))
        assertFalse(toolStore.hasSecret(ToolSecretIds.mcpServer("srv1")))
    }

    @Test
    fun `validates printable non-whitespace ASCII without echoing invalid secrets`() {
        val vault = DesktopEncryptedSecretVault(tempFolder.newFolder("cfg"))
        val hfStore = DesktopHfTokenStore(vault)
        val toolStore = DesktopToolSecretStore(vault)

        val invalidTokens = listOf(
            "secret with space",
            "secret\nline",
            "secret\u0000nul",
            "secret_non_ascii_é",
        )

        for (bad in invalidTokens) {
            val hfErr = runCatching { hfStore.saveToken(bad) }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for $bad", hfErr is IllegalArgumentException)
            assertFalse("Exception must never echo rejected secret", hfErr!!.message!!.contains(bad))

            val toolErr = runCatching { toolStore.saveSecret("k1", bad) }.exceptionOrNull()
            assertTrue(toolErr is IllegalArgumentException)
            assertFalse(toolErr!!.message!!.contains(bad))
        }

        // Trims surrounding whitespace and clears on blank
        hfStore.saveToken("  hf_valid_trimmed_12345  ")
        assertEquals("hf_valid_trimmed_12345", hfStore.getToken())
        hfStore.saveToken("   ")
        assertNull(hfStore.getToken())
    }

    @Test
    fun `redacts active secrets headers URLs known tokens and git basic auth base64`() {
        val vault = DesktopEncryptedSecretVault(tempFolder.newFolder("cfg"))
        val gitStore = DesktopGitTokenStore(vault)
        val toolStore = DesktopToolSecretStore(vault)

        val customGitPat = "custom-git-token-secret-42"
        gitStore.saveToken(customGitPat)
        val encodedGitCreds = Base64.getEncoder()
            .encodeToString("x-access-token:$customGitPat".toByteArray(Charsets.UTF_8))

        val mcpSecret = "opaque_tool_api_key_abc"
        toolStore.saveSecret(ToolSecretIds.mcpServer("srv1"), mcpSecret)

        val gitLog = "Cloning https://user:pw@github.com/org/repo with AUTHORIZATION: basic $encodedGitCreds " +
            "and token $customGitPat and ghp_AbCdEf123456 and Basic dXNlcjpwYXNz"
        val redactedGit = gitStore.redactSecrets(gitLog)
        assertFalse(redactedGit.contains(customGitPat))
        assertFalse(redactedGit.contains(encodedGitCreds))
        assertFalse(redactedGit.contains("user:pw"))
        assertFalse(redactedGit.contains("ghp_AbCdEf123456"))
        assertFalse(redactedGit.contains("dXNlcjpwYXNz"))

        val toolLog = "Bearer tok_123 Authorization: Bearer abc X-API-Key: secret1 X-Subscription-Token: secret2 " +
            "hf_AbCdEf12345678 $mcpSecret"
        val redactedTool = toolStore.redactSecrets(toolLog)
        assertFalse(redactedTool.contains("tok_123"))
        assertFalse(redactedTool.contains("secret1"))
        assertFalse(redactedTool.contains("secret2"))
        assertFalse(redactedTool.contains("hf_AbCdEf12345678"))
        assertFalse(redactedTool.contains(mcpSecret))
    }

    @Test
    fun `recovers gracefully from missing or corrupt store and master key files`() {
        val configDir = tempFolder.newFolder("cfg")
        val vault = DesktopEncryptedSecretVault(configDir)
        val hfStore = DesktopHfTokenStore(vault)

        // Missing files
        assertNull(hfStore.getToken())
        assertFalse(hfStore.hasToken())

        // Save valid token then corrupt .enc file
        hfStore.saveToken("hf_original_12345678")
        val encFile = vault.namespaceFile(DesktopHfTokenStore.NAMESPACE)
        encFile.writeText("{not-valid-json")
        assertNull(hfStore.getToken())

        // Corrupt ciphertext in valid JSON envelope (GCM auth tag mismatch)
        encFile.writeText("""{"version":1,"ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"BBBBBBBBBBBBBBBBBBBB"}""")
        assertNull(hfStore.getToken())

        // Corrupt master key file
        vault.masterKeyFile.writeText("corrupt-key")
        assertNull(hfStore.getToken())

        // Saving again regenerates key and recovers cleanly
        hfStore.saveToken("hf_recovered_12345678")
        assertEquals("hf_recovered_12345678", hfStore.getToken())
    }
}
