package com.cinchrt.desktop

import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

@OptIn(ExperimentalCoroutinesApi::class)
class MainWindowCloseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        // Ensure Dispatchers.Main.immediate resolves to the real Swing EDT dispatcher.
        Dispatchers.resetMain()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `requestClose on Swing EDT during active stream does not deadlock and exits once on EDT`() = runBlocking {
        val configDir = tempFolder.newFolder("close-config")
        val cacheDir = tempFolder.newFolder("close-cache")
        val fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("First", "Second"),
                ttftMs = 0L,
                perTokenDelayMs = 60_000L,
            ),
        )
        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            mainDispatcher = Dispatchers.Main.immediate,
        )

        try {
            val loadResult = container.chatSessionController.loadModel(
                EngineLoadRequest(
                    modelId = "test-model",
                    modelPath = File(configDir, "dummy.litertlm").absolutePath,
                    cacheDir = cacheDir.absolutePath,
                    backendPolicy = BackendPolicy.Strict(HardwareBackend.CPU),
                ),
            )
            assertTrue(loadResult.isSuccess)
            assertEquals(HardwareBackend.CPU, fakeEngine.activeBackend)

            container.chatSessionController.sendMessage("Trigger active stream")
            val streamStartedDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < streamStartedDeadline) {
                val hasFirstToken = container.chatSessionController.uiState.value.messages
                    .any { it.text.contains("First") }
                if (hasFirstToken) break
                Thread.sleep(20L)
            }
            assertTrue(
                "Expected active stream to emit first token before closing",
                container.chatSessionController.uiState.value.messages.any { it.text.contains("First") },
            )
            assertTrue(container.chatSessionController.uiState.value.isGenerating)

            val hideCount = AtomicInteger(0)
            val beforeShutdownCount = AtomicInteger(0)
            val exitCount = AtomicInteger(0)
            val exitCalledOnEdt = AtomicBoolean(false)
            val exitedLatch = CountDownLatch(1)

            val closeController = DesktopWindowCloseController(
                onHideWindow = { hideCount.incrementAndGet() },
                onBeforeShutdown = { beforeShutdownCount.incrementAndGet() },
                shutdownAction = { container.shutdown() },
                onExitApplication = {
                    exitCount.incrementAndGet()
                    exitCalledOnEdt.set(SwingUtilities.isEventDispatchThread())
                    exitedLatch.countDown()
                },
            )

            val firstResult = AtomicBoolean(false)
            val secondResult = AtomicBoolean(true)
            SwingUtilities.invokeAndWait {
                firstResult.set(closeController.requestClose())
                // Re-entrant close click while shutdown is in progress must be ignored.
                secondResult.set(closeController.requestClose())
            }

            assertTrue(firstResult.get())
            assertFalse(secondResult.get())
            assertTrue(closeController.isClosing)
            assertEquals(1, hideCount.get())
            assertEquals(1, beforeShutdownCount.get())

            assertTrue(
                "Expected off-EDT shutdown + EDT exitApplication to complete without deadlocking",
                exitedLatch.await(5L, TimeUnit.SECONDS),
            )
            assertEquals(1, exitCount.get())
            assertTrue(exitCalledOnEdt.get())
            assertNull(fakeEngine.activeBackend)
            assertFalse(container.appScope.isActive)
            assertFalse(container.chatSessionController.uiState.value.isGenerating)
        } finally {
            container.shutdown()
        }
    }

    @Test
    fun `requestClose still invokes exitApplication on EDT if shutdown throws`() {
        val hideCount = AtomicInteger(0)
        val exitCount = AtomicInteger(0)
        val exitCalledOnEdt = AtomicBoolean(false)
        val exitedLatch = CountDownLatch(1)

        val closeController = DesktopWindowCloseController(
            onHideWindow = { hideCount.incrementAndGet() },
            shutdownAction = { error("simulated shutdown failure") },
            onExitApplication = {
                exitCount.incrementAndGet()
                exitCalledOnEdt.set(SwingUtilities.isEventDispatchThread())
                exitedLatch.countDown()
            },
        )

        SwingUtilities.invokeAndWait {
            assertTrue(closeController.requestClose())
        }

        assertTrue(exitedLatch.await(5L, TimeUnit.SECONDS))
        assertEquals(1, hideCount.get())
        assertEquals(1, exitCount.get())
        assertTrue(exitCalledOnEdt.get())
    }
}
