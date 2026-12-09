package com.cinchrt.app.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AtomicJsonStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Serializable
    private data class CounterState(
        val count: Int = 0,
        val items: List<String> = emptyList(),
    )

    @Test
    fun `returns default value for missing blank or corrupt files without crashing`() = runTest {
        val dir = tempFolder.newFolder("atomic-fallback")
        val missingFile = File(dir, "missing.json")
        val missingStore = AtomicJsonStore(
            targetFile = missingFile,
            serializer = CounterState.serializer(),
            json = AtomicJsonStore.DefaultJson,
            defaultValue = { CounterState(count = 42) },
        )
        assertEquals(CounterState(count = 42), missingStore.readSnapshot())

        val blankFile = File(dir, "blank.json").apply { writeText("   \n  ") }
        val blankStore = AtomicJsonStore(
            targetFile = blankFile,
            serializer = CounterState.serializer(),
            json = AtomicJsonStore.DefaultJson,
            defaultValue = { CounterState(count = 7) },
        )
        assertEquals(CounterState(count = 7), blankStore.readSnapshot())

        val corruptFile = File(dir, "corrupt.json").apply { writeText("{not-json") }
        val corruptStore = AtomicJsonStore(
            targetFile = corruptFile,
            serializer = CounterState.serializer(),
            json = AtomicJsonStore.DefaultJson,
            defaultValue = { CounterState(count = 99) },
        )
        assertEquals(CounterState(count = 99), corruptStore.readSnapshot())
    }

    @Test
    fun `atomic write creates parent directories leaves no temp files and serializes concurrent updates`() = runTest {
        val rootDir = tempFolder.newFolder("atomic-concurrent")
        val targetFile = File(rootDir, "nested/sub/state.json")
        val store = AtomicJsonStore(
            targetFile = targetFile,
            serializer = CounterState.serializer(),
            json = AtomicJsonStore.DefaultJson,
            defaultValue = { CounterState() },
        )

        val jobs = (1..20).map { idx ->
            async(Dispatchers.Default) {
                store.update { current ->
                    current.copy(
                        count = current.count + 1,
                        items = current.items + "item-$idx",
                    )
                }
            }
        }
        jobs.awaitAll()

        val finalState = store.readSnapshot()
        assertEquals(20, finalState.count)
        assertEquals(20, finalState.items.size)
        assertTrue(targetFile.exists())

        val leftovers = targetFile.parentFile!!.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected no leftover .tmp files, found $leftovers", leftovers.isEmpty())

        store.write(CounterState(count = 0, items = listOf("reset")))
        assertEquals(CounterState(count = 0, items = listOf("reset")), store.readSnapshot())
    }
}
