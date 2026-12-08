package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.LiteRtLmBackendEngineFactory
import com.cinchrt.app.runtime.LiteRtLmBackendSpec
import com.cinchrt.app.runtime.LiteRtLmBenchmarkSnapshot
import com.cinchrt.app.runtime.LiteRtLmConversationHandle
import com.cinchrt.app.runtime.LiteRtLmEngineHandle
import com.cinchrt.app.runtime.LiteRtLmEngineSpec
import com.cinchrt.app.runtime.LiteRtLmInferenceEngine
import com.cinchrt.app.runtime.LiteRtLmSdkException
import com.cinchrt.app.runtime.LiteRtLmStreamChunk
import com.cinchrt.app.runtime.LiteRtLmToolCallDto
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.LiteRtLmJniException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopLiteRtLmClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class StubMemoryMonitor : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = 16_384L
        override fun deviceAvailableRamMb(): Long = 8_192L
        override fun currentProcessMemoryMb(): Long = 256L
    }

    @Test
    fun `preloads DXC libraries before GPU engine init and skips preload for CPU`() {
        val configDir = tempFolder.newFolder("config")
        val nativeDir = File(configDir, "native/windows-x64").apply { mkdirs() }
        File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
        File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")

        val events = mutableListOf<String>()
        val preloader = WindowsDxcPreloader(
            appConfigDir = configDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "amd64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = { path -> events += "load:${File(path).name}" },
        )

        val fakeEngine = object : LiteRtLmEngineHandle {
            override fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle =
                error("not used")
            override fun close() {}
        }

        val client = DesktopLiteRtLmClient(
            windowsDxcPreloader = preloader,
            engineOpener = { spec ->
                events += "open:${spec.backend::class.simpleName}"
                fakeEngine
            },
        )

        client.openSession(LiteRtLmEngineSpec(modelPath = "model.litertlm", backend = LiteRtLmBackendSpec.Cpu(4)))
        assertEquals(listOf("open:Cpu"), events)

        events.clear()
        client.openSession(LiteRtLmEngineSpec(modelPath = "model.litertlm", backend = LiteRtLmBackendSpec.Gpu))
        assertEquals(listOf("load:dxil.dll", "load:dxcompiler.dll", "open:Gpu"), events)
    }

    @Test
    fun `maps LiteRtLmJniException and UnsatisfiedLinkError to LiteRtLmSdkException and falls back GPU to CPU`() =
        runTest {
            val configDir = tempFolder.newFolder("config")
            val preloader = WindowsDxcPreloader(
                appConfigDir = configDir,
                osNameProvider = { "Linux" },
                osArchProvider = { "amd64" },
            )

            val fakeConversation = object : LiteRtLmConversationHandle {
                override fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk> = flow {
                    emit(LiteRtLmStreamChunk.Thought("analyzing"))
                    emit(LiteRtLmStreamChunk.Text("Hello "))
                    emit(LiteRtLmStreamChunk.Text("Desktop"))
                    emit(
                        LiteRtLmStreamChunk.ToolCall(
                            LiteRtLmToolCallDto(
                                name = "read_file",
                                arguments = buildJsonObject { put("path", JsonPrimitive("README.md")) },
                            ),
                        ),
                    )
                }

                override fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot =
                    LiteRtLmBenchmarkSnapshot(
                        timeToFirstTokenMs = 45L,
                        prefillTokens = 12,
                        prefillTokensPerSec = 240.0,
                        decodeTokens = 2,
                        decodeTokensPerSec = 60.0,
                    )

                override fun cancelProcess() {}
                override fun close() {}
            }

            val cpuEngineHandle = object : LiteRtLmEngineHandle {
                override fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle =
                    fakeConversation
                override fun close() {}
            }

            val client = DesktopLiteRtLmClient(
                windowsDxcPreloader = preloader,
                engineOpener = { spec ->
                    when (spec.backend) {
                        is LiteRtLmBackendSpec.Gpu ->
                            throw LiteRtLmJniException("Dawn D3D12 EnsureDXCLibraries failed (87)")
                        is LiteRtLmBackendSpec.Npu ->
                            throw UnsatisfiedLinkError("NPU delegate missing")
                        is LiteRtLmBackendSpec.Cpu -> cpuEngineHandle
                    }
                },
            )

            // Direct JNI exception mapping check
            val directError = runCatching {
                client.openSession(
                    LiteRtLmEngineSpec(modelPath = "m.litertlm", backend = LiteRtLmBackendSpec.Gpu),
                )
            }.exceptionOrNull()
            assertTrue(directError is LiteRtLmSdkException)
            assertTrue(directError!!.message!!.contains("EnsureDXCLibraries"))

            val npuError = runCatching {
                client.openSession(
                    LiteRtLmEngineSpec(modelPath = "m.litertlm", backend = LiteRtLmBackendSpec.Npu("")),
                )
            }.exceptionOrNull()
            assertTrue(npuError is LiteRtLmSdkException)

            // Full BackendResolver GPU -> CPU fallback integration
            val factory = LiteRtLmBackendEngineFactory(client, StubMemoryMonitor())
            val inferenceEngine = LiteRtLmInferenceEngine(factory)
            val loadResult = inferenceEngine.load(
                EngineLoadRequest(
                    modelId = "gemma-4",
                    modelPath = "/models/gemma-4.litertlm",
                    cacheDir = configDir.absolutePath,
                    backendPolicy = BackendPolicy.Auto(listOf(HardwareBackend.GPU, HardwareBackend.CPU)),
                    maxTokens = 4096,
                    cpuThreads = 4,
                ),
            )

            assertTrue(loadResult.isSuccess)
            assertEquals(HardwareBackend.CPU, loadResult.getOrNull())
            assertEquals(HardwareBackend.CPU, inferenceEngine.activeBackend)
            assertEquals(1, inferenceEngine.fallbackHistory.size)
            assertEquals(HardwareBackend.GPU, inferenceEngine.fallbackHistory.first().backend)
            assertEquals("GPU_UNAVAILABLE", inferenceEngine.fallbackHistory.first().errorCode)

            val events = inferenceEngine.generateStream("hi", GenerationConfig()).toList()
            assertTrue(events.any { it is TokenStreamEvent.ThinkingToken && it.text == "analyzing" })
            assertTrue(events.any { it is TokenStreamEvent.ToolCallEvent && it.toolName == "read_file" })
            val completed = events.last() as TokenStreamEvent.Completed
            assertEquals("Hello Desktop", completed.fullText)
            assertEquals(HardwareBackend.CPU, completed.telemetry.activeBackend)
            assertEquals(1, completed.telemetry.fallbackHistory.size)
            assertEquals(45L, completed.telemetry.ttftMs)

            inferenceEngine.unload()
        }

    @Test
    fun `toSdkEngineConfig maps backend variants and clamps CPU threads`() {
        val gpuConfig = LiteRtLmEngineSpec(
            modelPath = "a.litertlm",
            backend = LiteRtLmBackendSpec.Gpu,
            maxNumTokens = 8192,
            cacheDir = "/tmp/cache",
        ).toSdkEngineConfig()
        assertEquals("a.litertlm", gpuConfig.modelPath)
        assertTrue(gpuConfig.backend is Backend.GPU)
        assertEquals(8192, gpuConfig.maxNumTokens)
        assertEquals("/tmp/cache", gpuConfig.cacheDir)

        val cpuConfig = LiteRtLmEngineSpec(
            modelPath = "b.litertlm",
            backend = LiteRtLmBackendSpec.Cpu(threadCount = 0),
        ).toSdkEngineConfig()
        assertTrue(cpuConfig.backend is Backend.CPU)
        assertFalse(cpuConfig.backend is Backend.GPU)
    }
}
