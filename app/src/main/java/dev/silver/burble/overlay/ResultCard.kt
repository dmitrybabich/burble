package dev.silver.burble.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Input
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.silver.burble.AiPrompts
import dev.silver.burble.Dictation
import dev.silver.burble.Prefs
import kotlinx.coroutines.delay

private const val CARD_AUTO_DISMISS_MS = 20_000L

@Composable
internal fun LiveResultCard(ui: OverlayUi) {
    val context = LocalContext.current
    val card by Dictation.resultCard.collectAsState()
    val settings by Prefs.settings.collectAsState()
    val prompts = AiPrompts.parse(settings.promptsJson).filter { it.pinned }

    val active = card
    var menuOpen by remember(active?.originalText) { mutableStateOf(false) }
    var fullCard by remember(active?.originalText, settings.compactResultDot) {
        mutableStateOf(!settings.compactResultDot)
    }

    if (active != null && !active.reworking && !active.listeningInstruction) {
        LaunchedEffect(active.atMs, active.reworking, active.listeningInstruction, menuOpen) {
            delay(CARD_AUTO_DISMISS_MS)
            menuOpen = false
            Dictation.dismissResult()
        }
    }

    AnimatedVisibility(
        visible = active != null && !ui.locked.value && !ui.closing.value,
        enter = fadeIn() + slideInVertically { -it / 4 },
        exit = fadeOut() + slideOutVertically { -it / 4 },
    ) {
        val c = active ?: return@AnimatedVisibility
        if (!fullCard) {
            CompactAiDot(
                card = c,
                prompts = prompts,
                menuOpen = menuOpen,
                onToggleMenu = { menuOpen = !menuOpen },
                onVoiceEdit = {
                    menuOpen = false
                    Dictation.toggleVoiceInstruction(context)
                },
                onPrompt = { prompt ->
                    menuOpen = false
                    Dictation.rework(context, prompt)
                },
                onUndo = {
                    menuOpen = false
                    Dictation.undoRework()
                },
                onCopy = {
                    menuOpen = false
                    Dictation.copy(context, c.currentText)
                },
                onInsert = {
                    menuOpen = false
                    Dictation.insertResult(context)
                },
                onExpand = {
                    menuOpen = false
                    fullCard = true
                },
                onDismiss = {
                    menuOpen = false
                    Dictation.dismissResult()
                },
            )
        } else {
            FullResultCard(
                card = c,
                prompts = prompts,
                canCollapse = settings.compactResultDot,
                onCollapse = { fullCard = false },
            )
        }
    }
}

@Composable
private fun CompactAiDot(
    card: Dictation.ResultState,
    prompts: List<dev.silver.burble.AiPrompt>,
    menuOpen: Boolean,
    onToggleMenu: () -> Unit,
    onVoiceEdit: () -> Unit,
    onPrompt: (dev.silver.burble.AiPrompt) -> Unit,
    onUndo: () -> Unit,
    onCopy: () -> Unit,
    onInsert: () -> Unit,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            modifier = Modifier
                .shadow(10.dp, CircleShape, clip = false)
                .clickable(
                    onClick = if (card.listeningInstruction) onVoiceEdit else onToggleMenu,
                ),
            shape = CircleShape,
            color = when {
                card.listeningInstruction -> colors.errorContainer.copy(alpha = 0.96f)
                card.reworkError != null -> colors.errorContainer.copy(alpha = 0.96f)
                card.appliedPromptName != null -> colors.primaryContainer.copy(alpha = 0.96f)
                else -> colors.surfaceContainerHigh.copy(alpha = 0.95f)
            },
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    card.reworking -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    card.listeningInstruction -> Icon(
                        Icons.Rounded.Stop,
                        contentDescription = "Stop voice instruction",
                        modifier = Modifier.size(18.dp),
                        tint = colors.onErrorContainer,
                    )
                    else -> Icon(
                        Icons.Rounded.AutoAwesome,
                        contentDescription = "AI actions",
                        modifier = Modifier.size(18.dp),
                        tint = if (card.appliedPromptName != null) colors.onPrimaryContainer else colors.primary,
                    )
                }

                if (card.listeningInstruction) {
                    Text(
                        "Listening… tap to apply",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onErrorContainer,
                    )
                } else if (card.reworking) {
                    Text(
                        "Reworking…",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurface,
                    )
                } else if (card.reworkError != null) {
                    Text(
                        card.reworkError,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onErrorContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (card.appliedPromptName != null) {
                    Text(
                        card.appliedPromptName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimaryContainer,
                    )
                } else if (!card.inserted) {
                    Text(
                        "Ready",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurface,
                    )
                }

                if (!card.listeningInstruction && !card.reworking) {
                    Icon(
                        Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = menuOpen && !card.listeningInstruction,
            enter = fadeIn() + slideInVertically { -it / 6 },
            exit = fadeOut() + slideOutVertically { -it / 6 },
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(min = 240.dp, max = 320.dp)
                    .shadow(14.dp, RoundedCornerShape(22.dp), clip = false),
                shape = RoundedCornerShape(22.dp),
                color = colors.surfaceContainerHigh.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
                ) {
                    DropdownActionRow(
                        icon = Icons.Rounded.Mic,
                        label = "Voice edit",
                        tint = colors.primary,
                        onClick = onVoiceEdit,
                    )
                    if (!card.inserted) {
                        DropdownActionRow(
                            icon = Icons.AutoMirrored.Rounded.Input,
                            label = "Insert into field",
                            onClick = onInsert,
                        )
                    }
                    if (card.history.isNotEmpty()) {
                        DropdownActionRow(
                            icon = Icons.AutoMirrored.Rounded.Undo,
                            label = "Undo",
                            onClick = onUndo,
                        )
                    }
                    if (prompts.isNotEmpty()) {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant.copy(alpha = 0.4f))
                        prompts.forEach { prompt ->
                            DropdownActionRow(
                                icon = null,
                                label = prompt.name,
                                onClick = { onPrompt(prompt) },
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant.copy(alpha = 0.4f))
                    DropdownActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        label = "Copy text",
                        onClick = onCopy,
                    )
                    DropdownActionRow(
                        icon = Icons.Rounded.Visibility,
                        label = "Show full text",
                        onClick = onExpand,
                    )
                    DropdownActionRow(
                        icon = Icons.Rounded.Close,
                        label = "Dismiss",
                        tint = colors.onSurfaceVariant,
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun DropdownActionRow(
    icon: ImageVector?,
    label: String,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FullResultCard(
    card: Dictation.ResultState,
    prompts: List<dev.silver.burble.AiPrompt>,
    canCollapse: Boolean,
    onCollapse: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .shadow(12.dp, RoundedCornerShape(24.dp), clip = false),
        shape = RoundedCornerShape(24.dp),
        color = colors.surfaceContainerHigh.copy(alpha = 0.95f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .let { if (canCollapse) it.clickable(onClick = onCollapse) else it },
                    shape = RoundedCornerShape(12.dp),
                    color = when {
                        card.listeningInstruction -> colors.errorContainer
                        card.appliedPromptName != null -> colors.primaryContainer
                        else -> colors.secondaryContainer
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (card.listeningInstruction) Icons.Rounded.Mic else Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = when {
                                card.listeningInstruction -> colors.onErrorContainer
                                card.appliedPromptName != null -> colors.onPrimaryContainer
                                else -> colors.onSecondaryContainer
                            },
                        )
                        Text(
                            text = when {
                                card.listeningInstruction -> "Listening for instruction…"
                                card.reworking -> "Reworking…"
                                card.appliedPromptName != null -> card.appliedPromptName
                                card.inserted -> "Rambler · Inserted"
                                else -> "Rambler · Ready"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                card.listeningInstruction -> colors.onErrorContainer
                                card.appliedPromptName != null -> colors.onPrimaryContainer
                                else -> colors.onSecondaryContainer
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                if (card.listeningInstruction) {
                    FilledIconButton(
                        onClick = { Dictation.toggleVoiceInstruction(context) },
                        modifier = Modifier.size(32.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.error,
                            contentColor = colors.onError,
                        ),
                    ) {
                        Icon(
                            Icons.Rounded.Stop,
                            contentDescription = "Apply voice instruction",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    IconButton(
                        onClick = { Dictation.toggleVoiceInstruction(context) },
                        enabled = !card.reworking,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.Rounded.Mic,
                            contentDescription = "Voice instruction",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (card.history.isNotEmpty()) {
                    IconButton(
                        onClick = { Dictation.undoRework() },
                        enabled = !card.reworking && !card.listeningInstruction,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Undo,
                            contentDescription = "Undo",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                IconButton(
                    onClick = { Dictation.copy(context, card.currentText) },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = "Copy",
                        modifier = Modifier.size(18.dp),
                    )
                }

                IconButton(
                    onClick = { Dictation.dismissResult() },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Dismiss",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (card.reworking || card.listeningInstruction) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = if (card.listeningInstruction) colors.error else colors.primary,
                    trackColor = colors.surfaceVariant,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 120.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = card.currentText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                )
            }

            if (card.reworkError != null) {
                Text(
                    text = card.reworkError,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error,
                )
            }

            if (prompts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    prompts.forEach { prompt ->
                        AssistChip(
                            onClick = { Dictation.rework(context, prompt) },
                            enabled = !card.reworking && !card.listeningInstruction,
                            label = {
                                Text(
                                    prompt.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = colors.surfaceContainerHighest.copy(alpha = 0.85f),
                            ),
                        )
                    }
                }
            }

            if (!card.inserted) {
                FilledTonalButton(
                    onClick = { Dictation.insertResult(context) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.Input,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Insert into field")
                }
            }
        }
    }
}
