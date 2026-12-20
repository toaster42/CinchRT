package com.cinchrt.app.storage

import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class InstalledModelsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
    }

    @Test
    fun `persists upserts and removals atomically across repository reloads`() = runTest {
        val repo1 = InstalledModelsRepository(filesDir)
        val first = InstalledModelRecord(
            id = "model-a",
            displayName = "Model A",
            filePath = "/data/user/0/com.cinchrt.app/files/models/model-a.litertlm",
            fileSizeBytes = 1024L,
            sha256 = "a".repeat(64),
            source = ModelSource.CATALOG_DOWNLOAD,
            installedAtEpochMs = 1000L,
        )
        val second = InstalledModelRecord(
            id = "model-b",
            displayName = "Model B",
            filePath = "/data/user/0/com.cinchrt.app/files/models/model-b.litertlm",
            fileSizeBytes = 2048L,
            sha256 = "b".repeat(64),
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 2000L,
        )

        repo1.upsert(first)
        repo1.upsert(second)
        assertTrue(File(filesDir, InstalledModelsRepository.FILE_NAME).exists())

        val repo2 = InstalledModelsRepository(filesDir)
        assertEquals(2, repo2.models.value.size)
        assertEquals("model-b", repo2.models.value[0].id)
        assertNotNull(repo2.getById("model-a"))

        val removed = repo2.remove("model-a")
        assertNotNull(removed)
        assertNull(repo2.getById("model-a"))

        val repo3 = InstalledModelsRepository(filesDir)
        assertEquals(1, repo3.models.value.size)
        assertEquals("model-b", repo3.models.value.single().id)
    }

    @Test
    fun `persists per-model thinking token budget without disturbing other fields`() = runTest {
        val repo1 = InstalledModelsRepository(filesDir)
        val modelA = InstalledModelRecord(
            id = "model-a",
            displayName = "Model A",
            filePath = "/models/model-a.litertlm",
            fileSizeBytes = 1024L,
            sha256 = "a".repeat(64),
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 1000L,
        )
        val modelB = InstalledModelRecord(
            id = "model-b",
            displayName = "Model B",
            filePath = "/models/model-b.litertlm",
            fileSizeBytes = 2048L,
            sha256 = "b".repeat(64),
            source = ModelSource.CATALOG_DOWNLOAD,
            installedAtEpochMs = 2000L,
        )

        repo1.upsert(modelA)
        repo1.upsert(modelB)
        repo1.updateThinkingTokenBudget("model-a", 8192)
        repo1.updateThinkingTokenBudget("missing-model", 1024)

        val repo2 = InstalledModelsRepository(filesDir)
        val reloadedA = repo2.getById("model-a")
        val reloadedB = repo2.getById("model-b")
        assertNotNull(reloadedA)
        assertNotNull(reloadedB)
        assertEquals(8192, reloadedA?.preferredThinkingTokenBudget)
        assertEquals("Model A", reloadedA?.displayName)
        assertNull(reloadedB?.preferredThinkingTokenBudget)
    }
}
