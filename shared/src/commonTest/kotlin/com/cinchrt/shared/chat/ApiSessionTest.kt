package com.cinchrt.shared.chat

import com.cinchrt.shared.engine.FakeInferenceEngine
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class ApiSessionTest {
    private class Client : ChatCompletionClient {
        var saved: ApiConnection? = null
        val requests = mutableListOf<List<ApiMessage>>()
        override fun connection() = saved
        override fun save(root: String, model: String, key: String?) =
            ApiConnection(root, model, model, false).also { saved = it }
        override fun forget() { saved = null }
        override fun stream(connection: ApiConnection, messages: List<ApiMessage>) = flow {
            requests += messages
            emit(ApiEvent.Text("<think>private</think>visible"))
            when (messages.last().content) {
                "fail" -> emit(ApiEvent.Failed(ApiFailure.NETWORK))
                "stop" -> awaitCancellation()
                else -> emit(ApiEvent.Complete)
            }
        }
    }

    @Test fun switchingStopFailureClearAndReplacementIsolateHistory() = runTest {
        val api = Client()
        val chat = ChatSessionController(FakeInferenceEngine(), this, api = api)
        chat.setAgentMode(true)
        chat.updateDraft("local-only", null)
        assertNull(chat.sendMessage("local-only"))
        assertNull(chat.configure(null, "https://example.org/", "A"))
        val target = api.saved!!
        assertFalse(chat.uiState.value.apiActive)
        assertTrue(chat.selectRoute(target))
        chat.setAgentMode(false)
        assertNull(chat.sendMessage("stale", null))
        chat.sendMessage("first")!!.join()
        chat.sendMessage("fail")!!.join()
        chat.sendMessage("stop")
        yield()
        assertNull(chat.sendMessage("duplicate"))
        assertFalse(chat.selectRoute(null))
        assertNotNull(chat.configure(target, null))
        chat.stopGeneration()
        assertTrue(chat.uiState.value.messages.last().wasCancelled)
        assertEquals("visible", chat.uiState.value.messages.last().text)
        chat.updateDraft("remote", "A")
        assertTrue(chat.selectRoute(null))
        assertEquals("local-only", chat.uiState.value.draft)
        assertTrue(chat.uiState.value.agentModeEnabled)
        assertTrue(chat.uiState.value.messages.isEmpty())
        assertTrue(chat.selectRoute(target))
        assertEquals("remote", chat.uiState.value.draft)
        chat.sendMessage("next")!!.join()
        assertEquals(listOf("first", "visible", "next"), api.requests.last().map { it.content })
        assertNull(chat.uiState.value.messages.last().telemetry)
        chat.clearMessages()
        chat.sendMessage("new")!!.join()
        assertEquals("new", api.requests.last().single().content)
        chat.updateDraft("discard", "A")
        assertNull(chat.configure(target, "https://example.org/", "B"))
        assertFalse(chat.selectRoute(target))
        assertTrue(chat.selectRoute(api.saved))
        assertEquals("", chat.uiState.value.draft)
        assertTrue(chat.uiState.value.messages.isEmpty())
        assertFalse(ChatSessionController(FakeInferenceEngine(), this, api = api).uiState.value.apiActive)
    }
}
