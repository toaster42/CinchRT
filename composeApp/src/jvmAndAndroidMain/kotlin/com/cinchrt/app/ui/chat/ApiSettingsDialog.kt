package com.cinchrt.app.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cinchrt.shared.chat.ApiConnection
import com.cinchrt.shared.chat.ChatSessionController

private const val plaintext = "HTTP is unencrypted. Anyone on the network path can read or change messages and see your bearer key."

@Composable
internal fun ApiSettingsButton(chat: ChatSessionController) {
    val session by chat.uiState.collectAsState()
    var editing by remember { mutableStateOf(false) }
    TextButton(enabled = !session.busy, onClick = { editing = true }, modifier = Modifier.testTag("api_settings")) {
        Text("API settings")
    }
    if (editing) ConnectionEditor(chat, session.connection) { editing = false }
}

@Composable
internal fun DestinationBar(chat: ChatSessionController, state: ChatScreenUiState, closeConfig: () -> Unit) {
    var confirming by remember { mutableStateOf<ApiConnection?>(null) }
    val saved = state.connection
    val enabled = !state.isGenerating && !state.isLoadingModel && state.pendingApprovalCallId == null
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = enabled && state.apiActive, onClick = { chat.selectRoute(null) }) {
                Text(if (state.apiActive) "Local" else "Local selected")
            }
            if (saved == null) ApiSettingsButton(chat)
            else TextButton(enabled = enabled && !state.apiActive, onClick = { confirming = saved }) {
                Text(if (state.apiActive) "API selected" else "API")
            }
            if (state.apiActive) TextButton(enabled = enabled, onClick = chat::clearMessages) { Text("Clear Chat") }
        }
        if (state.apiActive && saved != null) {
            Text("${saved.baseUrl} · ${saved.model}", style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.heightIn(max = 76.dp).verticalScroll(rememberScrollState()).testTag("api_destination"))
        }
    }
    confirming?.let { target ->
        ApiDialog({ confirming = null }) {
            Text("Use API for Chat?", style = MaterialTheme.typography.titleLarge)
            Text("${target.baseUrl}\n${target.model}")
            Text("Messages and replies in this API conversation go to this server and may incur charges. Agent and local runtime controls are unavailable.")
            if (target.baseUrl.startsWith("http:")) Text(plaintext, color = MaterialTheme.colorScheme.error)
            Row {
                TextButton(onClick = { confirming = null }) { Text("Cancel") }
                Button(enabled = enabled && saved == target, onClick = {
                    closeConfig()
                    chat.selectRoute(target)
                    confirming = null
                }) { Text("Use API") }
            }
        }
    }
}

@Composable
private fun ApiDialog(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 480.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }
}

@Composable
private fun ConnectionEditor(chat: ChatSessionController, initial: ApiConnection?, close: () -> Unit) {
    val original = remember { initial }
    var root by remember { mutableStateOf(original?.baseUrl.orEmpty()) }
    var model by remember { mutableStateOf(original?.model.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var clear by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<String?>(null) }
    fun applyChange(forget: Boolean) {
        error = chat.configure(original, root.takeUnless { forget }, model,
            if (clear) "" else key.takeUnless { it.isEmpty() && original != null })
        action = null
        if (error == null) close()
    }
    ApiDialog(close) {
        Text("API settings", style = MaterialTheme.typography.titleLarge)
        if (action != null) {
            Text("$action connection? This discards the API conversation and draft. Changing the base URL also removes the old key.")
            Row {
                TextButton(onClick = { action = null }) { Text("Cancel") }
                Button(onClick = { applyChange(action == "Forget") }) { Text("Confirm") }
            }
        } else {
            OutlinedTextField(root, { root = it }, singleLine = true, label = { Text("Base URL including /v1") },
                modifier = Modifier.fillMaxWidth().testTag("api_root"))
            OutlinedTextField(model, { model = it }, singleLine = true, label = { Text("Model ID") },
                modifier = Modifier.fillMaxWidth().testTag("api_model"))
            if (root.startsWith("http:", true)) Text(plaintext, color = MaterialTheme.colorScheme.error)
            OutlinedTextField(key, { key = it }, enabled = !clear, singleLine = true,
                label = { Text("Optional bearer key") }, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("api_key"))
            if (original?.hasKey == true) {
                Text("Leave blank to keep the key at the same base URL.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(clear, { clear = it })
                    Text("Clear saved key")
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (original != null) TextButton(onClick = { action = "Forget" }) { Text("Forget connection") }
            Row {
                TextButton(onClick = close) { Text("Cancel") }
                Button(onClick = { if (original == null) applyChange(false) else action = "Replace" }) { Text("Save") }
            }
        }
    }
}
