package dev.silver.burble.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.silver.burble.AiPrompt
import dev.silver.burble.AiPrompts
import dev.silver.burble.BuildConfig
import dev.silver.burble.GeminiClient
import dev.silver.burble.Settings
import java.util.UUID

@Composable
fun AiSettings(
    settings: Settings,
    update: ((Settings) -> Settings) -> Unit,
    onBack: () -> Unit,
) {
    val prompts = remember(settings.promptsJson) { AiPrompts.parse(settings.promptsJson) }
    var editing by remember { mutableStateOf<AiPrompt?>(null) }
    var adding by remember { mutableStateOf(false) }

    val savePrompts = { next: List<AiPrompt> ->
        update { it.copy(promptsJson = AiPrompts.format(next)) }
    }

    SubScreen("AI & Result Card", onBack) {
        item { SectionHeader("Result Card") }
        item {
            Group(listOf(
                switchRow(
                    Icons.Outlined.AutoAwesome,
                    "Show floating result card",
                    "Shows dictated text with AI rework chips, undo, copy & insert",
                    settings.resultCardEnabled,
                ) { on -> update { it.copy(resultCardEnabled = on) } },
                switchRow(
                    Icons.Outlined.AutoAwesome,
                    "Compact AI dot",
                    "Show a small ✨ dot with dropdown actions instead of the full panel",
                    settings.compactResultDot,
                ) { on -> update { it.copy(compactResultDot = on) } },
            ))
        }

        item { SectionHeader("Gemini API") }
        item {
            Group(listOf(
                contentRow(null, "API Key") {
                    var keyDraft by remember(settings.geminiApiKey) { mutableStateOf(settings.geminiApiKey) }
                    val hasBuildKey = BuildConfig.GEMINI_API_KEY.isNotBlank()
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { v ->
                            keyDraft = v
                            update { it.copy(geminiApiKey = v) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        placeholder = {
                            Text(if (hasBuildKey) "Using local.properties key" else "Paste Gemini API key")
                        },
                    )
                },
                contentRow(null, "Model") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        GeminiClient.MODELS.forEach { model ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.RadioButton(
                                    selected = settings.geminiModel == model,
                                    onClick = { update { it.copy(geminiModel = model) } },
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(model, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                },
            ))
        }

        item { SectionHeader("Auto-apply Prompt") }
        item {
            Group(
                listOf(
                    radioRow("None (manual via card)", "Keep Rambler text as-is", settings.autoPromptId == null) {
                        update { it.copy(autoPromptId = null) }
                    },
                ) + prompts.map { p ->
                    radioRow(p.name, p.instruction, settings.autoPromptId == p.id) {
                        update { it.copy(autoPromptId = p.id) }
                    }
                },
            )
        }

        item { SectionHeader("Prompts") }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                prompts.forEach { p ->
                    androidx.compose.material3.Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.titleSmall)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    p.instruction,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                            IconButton(onClick = {
                                savePrompts(prompts.map { if (it.id == p.id) it.copy(pinned = !it.pinned) else it })
                            }) {
                                Icon(
                                    if (p.pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                                    contentDescription = "Pin",
                                    tint = if (p.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { editing = p }) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit")
                            }
                            IconButton(onClick = {
                                savePrompts(prompts.filterNot { it.id == p.id })
                            }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Delete")
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { adding = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Add prompt")
                    }
                    TextButton(onClick = { savePrompts(AiPrompts.defaults()) }) {
                        Text("Reset defaults")
                    }
                }
            }
        }
    }

    val dialogPrompt = editing ?: if (adding) AiPrompt(UUID.randomUUID().toString(), "", "", true) else null
    if (dialogPrompt != null) {
        var name by remember(dialogPrompt) { mutableStateOf(dialogPrompt.name) }
        var instruction by remember(dialogPrompt) { mutableStateOf(dialogPrompt.instruction) }
        AlertDialog(
            onDismissRequest = { editing = null; adding = false },
            title = { Text(if (adding) "New Prompt" else "Edit Prompt") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Label (e.g. ✨ Polish)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = instruction,
                        onValueChange = { instruction = it },
                        label = { Text("Instruction") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank() && instruction.isNotBlank(),
                    onClick = {
                        val updated = dialogPrompt.copy(name = name.trim(), instruction = instruction.trim())
                        if (adding) {
                            savePrompts(prompts + updated)
                        } else {
                            savePrompts(prompts.map { if (it.id == updated.id) updated else it })
                        }
                        editing = null
                        adding = false
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editing = null; adding = false }) { Text("Cancel") }
            },
        )
    }
}
