/*
 * Saten / Gaten — compact, strictly square native Compose word popup.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gaten.app.anki.AddResult
import com.gaten.app.anki.AnkiCard
import com.gaten.app.anki.AnkiCardStyle
import com.gaten.app.anki.AnkiExporter
import com.gaten.app.anki.AnkiImageMode
import com.gaten.app.anki.AnkiPreferences
import com.gaten.app.anki.AnkiSettings
import com.gaten.app.anki.AnkiStatus
import com.gaten.app.anki.SentenceScreenshot
import com.gaten.app.dict.DictEntry
import com.gaten.app.dict.ScannedWord
import com.gaten.app.dict.headwordFor
import com.gaten.app.ui.FeedbackHaptic
import com.gaten.app.ui.rememberFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_PREVIEW_SENSES = 4

private sealed interface ExportUiState {
    data object Checking : ExportUiState
    data object Idle : ExportUiState
    data object Adding : ExportUiState
    data object Added : ExportUiState
    data object Duplicate : ExportUiState
    data class Failed(val message: String) : ExportUiState
}

/**
 * Compact, strictly square native Compose dictionary popup for a single tapped word.
 *
 * Replaces the full-screen React Native sheet inside the overlay so:
 * - Only the tapped word's info is shown (no search bar, no word-selector tab bar).
 * - Tapping outside, pressing `×`, or pressing Back dismisses ONLY this popup and keeps the
 *   Saten scan frame open for tapping other words.
 * - Opening/closing across multiple words in one session is instant (1 frame) and never hits
 *   React Native Bridgeless Fabric surface remount races.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompactWordPopup(
    visible: Boolean,
    result: LookupResult?,
    screenshot: Bitmap?,
    onDismissPopup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = rememberFeedback()
    val config = LocalConfiguration.current
    val landscape = config.screenWidthDp > config.screenHeightDp
    val maxCardHeight = (config.screenHeightDp * if (landscape) 0.55f else 0.48f).dp
    val maxCardWidth = if (landscape) 420.dp else 440.dp

    val word: ScannedWord? = remember(result) {
        val list = result?.words.orEmpty()
        val idx = (result?.touchedIndex ?: 0).coerceIn(0, (list.size - 1).coerceAtLeast(0))
        list.getOrNull(idx)
    }
    val entry: DictEntry? = word?.entries?.firstOrNull()

    val surfaceBg = Color(0xF514161A)
    val borderColor = Color(0xFF2E333E)
    val dividerColor = Color(0xFF252932)
    val onSurface = Color(0xFFF2F4F8)
    val onSurfaceMuted = Color(0xFF9BA3B4)
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary
    val errorColor = MaterialTheme.colorScheme.error

    AnimatedVisibility(
        visible = visible && result != null,
        enter = fadeIn(tween(120)) + slideInVertically(tween(140)) { it / 5 },
        exit = fadeOut(tween(100)) + slideOutVertically(tween(120)) { it / 5 },
        modifier = modifier.fillMaxSize()
    ) {
        // Full-screen transparent backdrop: tapping outside the compact card closes ONLY this popup.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissPopup
                )
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = maxCardWidth)
                    .fillMaxWidth()
                    .heightIn(max = maxCardHeight)
                    .background(surfaceBg, RectangleShape)
                    .border(1.dp, borderColor, RectangleShape)
                    // Absorb taps inside the card so they don't dismiss the popup.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                if (word == null || entry == null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (result?.ocrText.isNullOrBlank()) {
                                "No Japanese text found."
                            } else {
                                "No dictionary match for \"${result?.ocrText}\"."
                            },
                            color = onSurfaceMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        CloseButton(onDismissPopup, onSurfaceMuted)
                    }
                } else {
                    CompactWordContent(
                        word = word,
                        entry = entry,
                        screenshot = screenshot,
                        dividerColor = dividerColor,
                        onSurface = onSurface,
                        onSurfaceMuted = onSurfaceMuted,
                        accent = accent,
                        onAccent = onAccent,
                        errorColor = errorColor,
                        onDismissPopup = onDismissPopup,
                        onFeedback = { feedback.haptic(it) },
                        context = context,
                        scope = scope
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactWordContent(
    word: ScannedWord,
    entry: DictEntry,
    screenshot: Bitmap?,
    dividerColor: Color,
    onSurface: Color,
    onSurfaceMuted: Color,
    accent: Color,
    onAccent: Color,
    errorColor: Color,
    onDismissPopup: () -> Unit,
    onFeedback: (FeedbackHaptic) -> Unit,
    context: android.content.Context,
    scope: kotlinx.coroutines.CoroutineScope
) {
    val headword = remember(word, entry) { headwordFor(word, entry) }
    val readings = remember(entry, headword) { entry.kana.filter { it != headword } }
    val posSummary = remember(entry) {
        entry.pos.firstOrNull()
            ?.substringBefore("(")
            ?.trim()
            ?.let { if (it.equals("expressions", ignoreCase = true) || it.equals("expression", ignoreCase = true)) "Expression" else it }
            ?.takeIf { it.isNotEmpty() }
    }
    val alternatives = remember(entry, headword) {
        entry.kanji.filter { it != headword }.distinct()
    }

    var sensesExpanded by remember(entry.id) { mutableStateOf(false) }
    var spellingsExpanded by remember(entry.id) { mutableStateOf(false) }

    // Anki state
    val ankiStatus = remember { AnkiExporter.status(context) }
    var ankiSettings by remember { mutableStateOf(AnkiPreferences.load(context)) }
    var exportState by remember(entry.id, ankiSettings.deckName) {
        mutableStateOf<ExportUiState>(
            if (ankiStatus == AnkiStatus.Ready) ExportUiState.Checking else ExportUiState.Idle
        )
    }
    var deckListOpen by remember(entry.id) { mutableStateOf(false) }
    var decks by remember { mutableStateOf<List<String>?>(null) }

    val card = remember(word, entry, ankiSettings.cardStyle) {
        val base = AnkiCard.from(entry)
        val sentenceHtml = formatSentenceHtml(word)
        base.copy(
            sentence = sentenceHtml,
            sentenceFront = ankiSettings.cardStyle == AnkiCardStyle.SENTENCE
        )
    }

    LaunchedEffect(entry.id, ankiSettings.deckName) {
        if (ankiStatus != AnkiStatus.Ready) return@LaunchedEffect
        exportState = ExportUiState.Checking
        val dup = AnkiExporter.isDuplicate(context, card, ankiSettings)
        exportState = if (dup) ExportUiState.Duplicate else ExportUiState.Idle
    }

    val scrollState = rememberScrollState()
    LaunchedEffect(entry.id) { scrollState.scrollTo(0) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        // 1. Pinned Compact Header: headword + reading + inline close button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top
        ) {
            Column(modifier = Modifier.weight(1f)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Text(
                        text = headword,
                        color = onSurface,
                        fontSize = 22.sp,
                        lineHeight = 27.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (readings.isNotEmpty()) {
                        Text(
                            text = readings.joinToString("・"),
                            color = onSurfaceMuted,
                            fontSize = 13.sp,
                            lineHeight = 22.sp
                        )
                    }
                }
                if (entry.common || posSummary != null) {
                    Text(
                        text = buildAnnotatedString {
                            if (entry.common) {
                                withStyle(SpanStyle(color = onSurfaceMuted)) { append("Common") }
                            }
                            if (entry.common && posSummary != null) {
                                withStyle(SpanStyle(color = onSurfaceMuted)) { append(" · ") }
                            }
                            if (posSummary != null) {
                                withStyle(SpanStyle(color = accent)) { append(posSummary) }
                            }
                        },
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            CloseButton(onDismissPopup, onSurfaceMuted)
        }

        Spacer(Modifier.height(6.dp))
        HorizontalDivider(thickness = 1.dp, color = dividerColor)

        // 2. Scrollable Compact Meanings (+ optional collapsed Other Spellings)
        val glosses = entry.glosses
        val hasHidden = glosses.size > MAX_PREVIEW_SENSES
        val visibleGlosses = if (sensesExpanded || !hasHidden) glosses else glosses.take(MAX_PREVIEW_SENSES)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(scrollState)
                .padding(vertical = 4.dp)
        ) {
            if (glosses.isEmpty()) {
                Text(
                    text = "No gloss for this entry.",
                    color = onSurfaceMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            } else {
                visibleGlosses.forEachIndexed { idx, rawSense ->
                    if (idx > 0) {
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                    }
                    val parts = splitTopLevelCommas(rawSense)
                    val lead = parts.firstOrNull()?.replaceFirstChar { it.uppercase() }.orEmpty()
                    val rest = parts.drop(1).joinToString("; ")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.5.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        if (glosses.size > 1) {
                            Text(
                                text = "${idx + 1}",
                                color = onSurfaceMuted,
                                fontSize = 11.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.width(18.dp)
                            )
                        }
                        Text(
                            text = buildAnnotatedString {
                                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) {
                                    append(lead)
                                }
                                if (rest.isNotEmpty()) {
                                    withStyle(SpanStyle(color = onSurfaceMuted, fontWeight = FontWeight.Normal)) {
                                        append(" — ")
                                        append(rest)
                                    }
                                }
                            },
                            fontSize = 13.5.sp,
                            lineHeight = 18.5.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            if (hasHidden) {
                Text(
                    text = if (sensesExpanded) {
                        "Show fewer meanings"
                    } else {
                        "+ ${glosses.size - MAX_PREVIEW_SENSES} more meanings"
                    },
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable { sensesExpanded = !sensesExpanded }
                        .padding(vertical = 4.dp)
                )
            }
            if (alternatives.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { spellingsExpanded = !spellingsExpanded }
                        .padding(top = 5.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Other spellings (${alternatives.size})",
                        color = onSurfaceMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (spellingsExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = onSurfaceMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }
                if (spellingsExpanded) {
                    Text(
                        text = alternatives.joinToString("、"),
                        color = onSurface,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }

        // 3. Pinned Compact 1-tap Anki bar (always visible, never clipped)
        if (ankiStatus == AnkiStatus.Ready) {
            HorizontalDivider(thickness = 1.dp, color = dividerColor)
            Spacer(Modifier.height(6.dp))

            // Deck selector row (full deck name, never truncated to "Ga...")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        val next = !deckListOpen
                        deckListOpen = next
                        if (next && decks == null) {
                            scope.launch {
                                decks = AnkiExporter.collection(context).getOrNull()?.decks
                            }
                        }
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Deck",
                    color = onSurfaceMuted,
                    fontSize = 12.sp
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = ankiSettings.deckName,
                    color = onSurface,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = if (deckListOpen) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Choose deck",
                    tint = onSurfaceMuted,
                    modifier = Modifier.size(16.dp)
                )
            }

            if (deckListOpen) {
                val deckItems = decks
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1B1E24), RectangleShape)
                        .border(1.dp, dividerColor, RectangleShape)
                        .padding(vertical = 2.dp)
                ) {
                    if (deckItems == null) {
                        Text(
                            text = "Loading decks...",
                            color = onSurfaceMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    } else {
                        deckItems.take(8).forEach { deckName ->
                            val selected = deckName == ankiSettings.deckName
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        deckListOpen = false
                                        if (!selected) {
                                            val updated = ankiSettings.copy(deckName = deckName)
                                            AnkiPreferences.save(context, updated)
                                            ankiSettings = updated
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = deckName,
                                    color = if (selected) accent else onSurface,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = accent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            val canAdd = exportState is ExportUiState.Idle || exportState is ExportUiState.Failed
            val isDone = exportState is ExportUiState.Added || exportState is ExportUiState.Duplicate
            val isBusy = exportState is ExportUiState.Checking || exportState is ExportUiState.Adding
            val btnBg = when {
                isDone -> Color(0xFF232832)
                canAdd -> accent
                else -> Color(0xFF232832)
            }
            val btnFg = when {
                isDone -> onSurfaceMuted
                canAdd -> onAccent
                else -> onSurfaceMuted
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .background(btnBg, RectangleShape)
                    .border(
                        width = if (canAdd) 0.dp else 1.dp,
                        color = if (canAdd) Color.Transparent else dividerColor,
                        shape = RectangleShape
                    )
                    .clickable(enabled = canAdd) {
                        exportState = ExportUiState.Adding
                        onFeedback(FeedbackHaptic.Tick)
                        scope.launch {
                            val imageUpload: (suspend () -> String?)? =
                                if (screenshot != null && ankiSettings.imageMode != AnkiImageMode.NONE) {
                                    {
                                        withContext(Dispatchers.Default) {
                                            val rendered = SentenceScreenshot.render(
                                                screenshot = screenshot,
                                                sentenceBoxes = word.sentenceBoxes,
                                                spotlight = ankiSettings.imageMode == AnkiImageMode.SPOTLIGHT,
                                                cropToSentence = true
                                            )
                                            val bytes = try {
                                                SentenceScreenshot.compressJpeg(rendered)
                                            } finally {
                                                if (rendered !== screenshot) rendered.recycle()
                                            }
                                            AnkiExporter.uploadImageBytes(context, bytes, "saten")
                                        }
                                    }
                                } else {
                                    null
                                }
                            exportState = when (val res = AnkiExporter.add(context, card, ankiSettings, imageUpload)) {
                                AddResult.Added -> ExportUiState.Added
                                AddResult.Duplicate -> ExportUiState.Duplicate
                                is AddResult.Failed -> ExportUiState.Failed(res.message)
                            }
                        }
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        color = btnFg,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (exportState is ExportUiState.Adding) "Adding..." else "Checking...",
                        color = btnFg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                } else {
                    Icon(
                        imageVector = if (isDone) Icons.Rounded.Check else Icons.Rounded.Add,
                        contentDescription = null,
                        tint = btnFg,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when (exportState) {
                            ExportUiState.Added -> "Added to Anki"
                            ExportUiState.Duplicate -> "Already in Anki"
                            else -> "Add to Anki"
                        },
                        color = btnFg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (exportState is ExportUiState.Failed) {
                Text(
                    text = (exportState as ExportUiState.Failed).message,
                    color = errorColor,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

/** Splits comma-separated synonyms only at top-level (outside parentheses). */
private fun splitTopLevelCommas(raw: String): List<String> {
    val parts = ArrayList<String>()
    var depth = 0
    var start = 0
    for (i in raw.indices) {
        when (raw[i]) {
            '(', '（' -> depth++
            ')', '）' -> if (depth > 0) depth--
            ',' -> if (depth == 0) {
                val seg = raw.substring(start, i).trim()
                if (seg.isNotEmpty()) parts.add(seg)
                start = i + 1
            }
        }
    }
    val tail = raw.substring(start).trim()
    if (tail.isNotEmpty()) parts.add(tail)
    return parts
}

@Composable
private fun CloseButton(onClick: () -> Unit, tint: Color) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = "Close word popup",
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
    }
}

private fun formatSentenceHtml(word: ScannedWord): String {
    val ctx = word.context.trim()
    if (ctx.isEmpty()) return ""
    val s = word.start.coerceIn(0, ctx.length)
    val e = word.end.coerceIn(s, ctx.length)
    if (s >= e) return escapeHtml(ctx)
    return escapeHtml(ctx.substring(0, s)) +
        "<b>" + escapeHtml(ctx.substring(s, e)) + "</b>" +
        escapeHtml(ctx.substring(e))
}

private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
