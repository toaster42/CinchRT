package com.cinchrt.app.ui.chat

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.chat.ChatRole
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp")
class ChatMarkdownAndCopyUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")

        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("ok"),
                ttftMs = 20L,
                perTokenDelayMs = 10L,
                peakMemoryMb = 1536L,
            ),
        )

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
        )
        AppContainerHolder.setForTesting(container)
        seedInstalledModel()
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun assistantRendersRichMarkdownAndCodeFenceWhileUserPreservesRawMarkers() {
        val rawPrompt = "**raw** `prompt`"
        val markdownResponse = """
            # Architecture Summary
            Use **bold**, *italic*, ~~old~~, `val x = 1`, and [Docs](https://example.com).
            - Bullet one
            1. First step
            ```kotlin
            fun hello() = 42
            ```
        """.trimIndent()

        fakeEngine.scriptResponse(
            prompt = rawPrompt,
            tokens = markdownResponse.chunked(24),
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            openChatAndLoadModel()

            composeRule.onNodeWithTag("chat_composer_input").performTextInput(rawPrompt)
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock {
                composeRule.onAllNodesWithTag("markdown_code_fence").fetchSemanticsNodes().isNotEmpty() &&
                    !container.chatSessionController.uiState.value.isGenerating
            }
            advanceComposeFramesOnly(totalMs = 64L)

            // User bubble preserves literal Markdown markers verbatim.
            composeRule.onNodeWithText(rawPrompt).assertIsDisplayed()

            // Assistant bubble renders parsed Markdown blocks, inline text, and code fence.
            composeRule.onNodeWithText("Architecture Summary").assertIsDisplayed()
            composeRule.onNodeWithText("Use bold, italic, old, val x = 1, and Docs.").assertIsDisplayed()
            composeRule.onNodeWithText("Bullet one").assertIsDisplayed()
            composeRule.onNodeWithText("First step").assertIsDisplayed()
            composeRule.onNodeWithTag("markdown_code_fence").assertIsDisplayed()
            composeRule.onNodeWithTag("markdown_code_fence_language")
                .assertIsDisplayed()
                .assertTextEquals("kotlin")
            composeRule.onNodeWithText("fun hello() = 42").assertIsDisplayed()
        }
    }

    @Test
    fun preTtftTypingIndicatorAppearsBeforeFirstTokenAndDisappearsOnTokenOrStop() {
        fakeEngine.config = fakeEngine.config.copy(
            defaultTokens = listOf("First ", "token!"),
            ttftMs = 600L,
            perTokenDelayMs = 20L,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            openChatAndLoadModel()

            // 1. Pre-TTFT shows TypingIndicator, then disappears as soon as Token 1 arrives.
            composeRule.onNodeWithTag("chat_composer_input").performTextInput("First question")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock {
                composeRule.onAllNodesWithTag("chat_typing_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("chat_typing_indicator")
                .assertIsDisplayed()
                .assertContentDescriptionEquals("Thinking")

            waitUntilWithClock {
                composeRule.onAllNodesWithText("First token!").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_typing_indicator").fetchSemanticsNodes().size,
            )

            // 2. Stopping generation pre-TTFT also removes TypingIndicator cleanly.
            fakeEngine.config = fakeEngine.config.copy(ttftMs = 2_000L)
            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Cancel pre-TTFT")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock {
                composeRule.onAllNodesWithTag("chat_typing_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("chat_typing_indicator").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_stop_button").performClick()
            waitUntilWithClock {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("Stopped").fetchSemanticsNodes().isNotEmpty()
            }

            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_typing_indicator").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithText("Stopped").assertIsDisplayed()
        }
    }

    @Test
    fun offScreenStreamingBelowIndicatorAppearsWhenOutputOverflowsAndScrollsToBottomOnClick() {
        val longTokens = (1..36).map { index ->
            "Paragraph $index: detailed explanation line A.\n\nParagraph $index: detailed explanation line B.\n\n"
        }
        fakeEngine.config = fakeEngine.config.copy(
            defaultTokens = longTokens,
            ttftMs = 20L,
            perTokenDelayMs = 250L,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            openChatAndLoadModel()

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Stream long response")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                composeRule.onAllNodesWithTag("chat_streaming_below_indicator")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.onNodeWithTag("chat_streaming_below_indicator")
                .assertIsDisplayed()
                .assertContentDescriptionEquals("Streaming below, tap to scroll to bottom")
            composeRule.onNodeWithText("Streaming below").assertIsDisplayed()

            // Click indicator and advance Compose animation frames without advancing Looper delay
            // so the scroll settles at the bottom of the live content before the next token arrives.
            composeRule.onNodeWithTag("chat_streaming_below_indicator").performClick()
            advanceComposeFramesOnly(totalMs = 800L)

            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_streaming_below_indicator").fetchSemanticsNodes().size,
            )

            // Stop remaining stream and verify indicator remains hidden once generation stops.
            composeRule.onNodeWithTag("chat_stop_button").performClick()
            waitUntilWithClock {
                !container.chatSessionController.uiState.value.isGenerating
            }
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_streaming_below_indicator").fetchSemanticsNodes().size,
            )
        }
    }

    @Test
    fun copyButtonCopiesRawAssistantMarkdownAndExcludesUserAndEmptyTurns() {
        val rawMarkdown = """
            ## Summary

            Use **Kotlin** and `StateFlow` for updates.

            ```kotlin
            val count = 42
            ```
        """.trimIndent()

        fakeEngine.config = fakeEngine.config.copy(
            defaultTokens = rawMarkdown.chunked(24),
            ttftMs = 500L,
            perTokenDelayMs = 10L,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            openChatAndLoadModel()

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Explain StateFlow")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            // Pre-TTFT: neither user turn nor empty assistant turn should expose a Copy button.
            waitUntilWithClock {
                composeRule.onAllNodesWithTag("chat_typing_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            val preTtftMessages = container.chatSessionController.uiState.value.messages
            val userTurnId = preTtftMessages.first { it.role == ChatRole.USER }.id
            val assistantTurnId = preTtftMessages.last { it.role == ChatRole.ASSISTANT }.id

            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_copy_message_$userTurnId").fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_copy_message_$assistantTurnId").fetchSemanticsNodes().size,
            )

            // Wait for generation completion.
            waitUntilWithClock {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithTag("chat_copy_message_$assistantTurnId")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }

            // User bubble still has no Copy button; assistant bubble exposes Copy.
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_copy_message_$userTurnId").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("chat_copy_message_$assistantTurnId")
                .assertIsDisplayed()
                .assertContentDescriptionEquals("Copy message")
                .performClick()

            advanceComposeFramesOnly(totalMs = 64L)

            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertNotNull(clipboard)
            val copiedText = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals(rawMarkdown, copiedText)

            composeRule.onNodeWithTag("chat_copied_indicator_$assistantTurnId").assertIsDisplayed()
            composeRule.onNodeWithText("Copied").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_copy_message_$assistantTurnId")
                .assertContentDescriptionEquals("Copied")

            // After the 2-second feedback timeout, indicator resets to Copy message.
            advanceBothClocks(totalMs = 2_100L)
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_copied_indicator_$assistantTurnId")
                    .fetchSemanticsNodes()
                    .size,
            )
            composeRule.onNodeWithTag("chat_copy_message_$assistantTurnId")
                .assertContentDescriptionEquals("Copy message")
        }
    }

    private fun openChatAndLoadModel() {
        advanceComposeFramesOnly(totalMs = 64L)
        composeRule.onNodeWithTag("nav_chat").performClick()
        advanceComposeFramesOnly(totalMs = 64L)
        composeRule.onNodeWithTag("chat_load_model_button").performClick()
        waitUntilWithClock {
            composeRule.onAllNodesWithText("Backend: GPU").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitUntilWithClock(
        timeoutMs: Long = 5_000L,
        stepMs: Long = 20L,
        condition: () -> Boolean,
    ) {
        var elapsed = 0L
        while (!condition()) {
            if (elapsed >= timeoutMs) {
                throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            composeRule.mainClock.advanceTimeBy(stepMs)
            elapsed += stepMs
        }
        assertTrue(condition())
    }

    private fun advanceComposeFramesOnly(totalMs: Long, stepMs: Long = 16L) {
        var remaining = totalMs
        while (remaining > 0L) {
            val step = minOf(stepMs, remaining)
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(step)
            remaining -= step
        }
    }

    private fun advanceBothClocks(totalMs: Long, stepMs: Long = 50L) {
        var remaining = totalMs
        while (remaining > 0L) {
            val step = minOf(stepMs, remaining)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            composeRule.mainClock.advanceTimeBy(step)
            remaining -= step
        }
    }

    private fun seedInstalledModel() {
        val modelFile = File(container.modelsDir, "qwen-2.5-coder-3b-int4.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm-model-data")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "qwen-2.5-coder-3b-int4",
                    displayName = "Qwen 2.5 Coder 3B (INT4)",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = 3200,
                ),
            )
        }
    }

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }
}
