package com.cinchrt.app.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

/**
 * Dialog prompting for a workspace-relative path when creating a new file in the editor.
 */
@Composable
fun NewFileDialog(
    initialDirectory: String,
    onCreateFile: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialPrefix = remember(initialDirectory) {
        val cleaned = initialDirectory.trim().trim('/', '\\')
        if (cleaned.isEmpty() || cleaned == ".") "" else "$cleaned/"
    }
    var pathValue by remember(initialPrefix) {
        mutableStateOf(
            TextFieldValue(
                text = initialPrefix,
                selection = TextRange(initialPrefix.length),
            ),
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("editor_new_file_dialog"),
        title = { Text("New File") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Enter a workspace-relative file path.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = pathValue,
                    onValueChange = { pathValue = it },
                    singleLine = true,
                    label = { Text("Relative file path") },
                    placeholder = { Text("src/Main.kt") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (pathValue.text.isNotBlank()) {
                                onCreateFile(pathValue.text.trim())
                            }
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("editor_new_file_path_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onCreateFile(pathValue.text.trim()) },
                enabled = pathValue.text.isNotBlank(),
                modifier = Modifier.testTag("editor_new_file_confirm_button"),
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

/**
 * Dialog prompting for a 1-based line number within `1..maxLine` to jump the editor cursor to.
 */
@Composable
fun GoToLineDialog(
    maxLine: Int,
    currentLine: Int,
    onConfirmLine: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val safeMaxLine = maxLine.coerceAtLeast(1)
    val safeCurrentLine = currentLine.coerceIn(1, safeMaxLine)
    var lineInput by remember(safeCurrentLine, safeMaxLine) {
        mutableStateOf(safeCurrentLine.toString())
    }
    val parsedLine = lineInput.trim().toIntOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("editor_goto_line_dialog"),
        title = { Text("Go to Line") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Jump to line between 1 and $safeMaxLine.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = lineInput,
                    onValueChange = { lineInput = it },
                    singleLine = true,
                    label = { Text("Line number") },
                    isError = lineInput.isNotBlank() && parsedLine == null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            parsedLine?.let { onConfirmLine(it.coerceIn(1, safeMaxLine)) }
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("editor_goto_line_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    parsedLine?.let { onConfirmLine(it.coerceIn(1, safeMaxLine)) }
                },
                enabled = parsedLine != null,
                modifier = Modifier.testTag("editor_goto_line_confirm_button"),
            ) {
                Text("Go")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

/**
 * Confirmation dialog shown before closing a tab that has unsaved modifications.
 */
@Composable
fun DiscardUnsavedChangesDialog(
    filePath: String,
    onDiscard: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.testTag("editor_discard_dialog"),
        title = { Text("Discard unsaved changes?") },
        text = {
            Text(
                text = "\"$filePath\" has unsaved edits. Closing this tab will discard them.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onDiscard,
                modifier = Modifier.testTag("editor_discard_confirm_button"),
            ) {
                Text("Discard")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag("editor_discard_cancel_button"),
            ) {
                Text("Cancel")
            }
        },
    )
}
