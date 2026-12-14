// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright AnkiDroid contributors and ClickControl contributors.
// Adapted from AnkiDroid's ReviewerFragment, reviewer2.xml, reviewer_topbar.xml,
// reviewer_answer_buttons.xml, and card_template.html wrapped in Material 3 Expressive chrome.
package com.ankiride.bridge.ui

import android.content.pm.PackageManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ankiride.bridge.anki.AnkiDroidApiRepository
import com.ankiride.bridge.anki.NativeAnkiSessionController
import com.ankiride.bridge.anki.StudyCard
import com.ankiride.bridge.core.AnkiAction

private val answerActions = mapOf(
    1 to AnkiAction.FLIP_OR_AGAIN,
    2 to AnkiAction.FLIP_OR_HARD,
    3 to AnkiAction.FLIP_OR_GOOD,
    4 to AnkiAction.FLIP_OR_EASY
)
private val gradeLabels = listOf("Again", "Hard", "Good", "Easy")
private val gradeColors = listOf(
    Color(0xFFDC2626), // Again (red, >= 4.5:1 with white)
    Color(0xFF475569), // Hard (slate, >= 7.5:1 with white)
    Color(0xFF15803D), // Good (green-700, >= 5.0:1 with white)
    Color(0xFF0369A1)  // Easy (sky-700, >= 5.9:1 with white)
)

// Official 3-color due counter tokens (WCAG AA for dark and light surfaces)
private val DueNewDarkColor = Color(0xFF38BDF8)
private val DueLearnDarkColor = Color(0xFFFB7185)
private val DueReviewDarkColor = Color(0xFF34D399)

private val DueNewLightColor = Color(0xFF0369A1)
private val DueLearnLightColor = Color(0xFFBE123C)
private val DueReviewLightColor = Color(0xFF15803D)

@Composable
internal fun NativeAnkiViewer(
    onClose: (() -> Unit)? = null,
    darkTheme: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val state by NativeAnkiSessionController.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val compact = LocalConfiguration.current.screenHeightDp < 500
    fun findAnkiDroid() = context.packageManager.getLaunchIntentForPackage(AnkiDroidApiRepository.PACKAGE)
    var launchAnki by remember(context) { mutableStateOf(findAnkiDroid()) }
    val permission = AnkiDroidApiRepository.PERMISSION
    var hasPermission by remember(context) {
        mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
    }
    val providerError by rememberUpdatedState(state.error)
    LaunchedEffect(context, hasPermission) {
        if (hasPermission) NativeAnkiSessionController.attach(context)
        NativeAnkiSessionController.setVisible(hasPermission && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycle, context) {
        var resumedOnce = false
        val observer = LifecycleEventObserver { _, event ->
            val previouslyAllowed = hasPermission
            if (event == Lifecycle.Event.ON_RESUME) {
                launchAnki = findAnkiDroid()
                hasPermission = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                if (resumedOnce && previouslyAllowed && hasPermission && providerError != null) {
                    NativeAnkiSessionController.refresh()
                }
                resumedOnce = true
            }
            NativeAnkiSessionController.setVisible(
                hasPermission && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            )
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            NativeAnkiSessionController.setVisible(false)
        }
    }

    var showDecks by remember { mutableStateOf(false) }
    val deck = state.decks.firstOrNull { it.deckId == state.deckId }
    val dueNewColor = if (darkTheme) DueNewDarkColor else DueNewLightColor
    val dueLearnColor = if (darkTheme) DueLearnDarkColor else DueLearnLightColor
    val dueReviewColor = if (darkTheme) DueReviewDarkColor else DueReviewLightColor

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                horizontal = if (compact) 10.dp else 16.dp,
                vertical = if (compact) 6.dp else 10.dp
            ),
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)
    ) {
        // Expressive Top Bar: Pill Deck Picker + Official 3-color due counter
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (onClose != null) {
                FilledTonalIconButton(
                    onClick = onClose,
                    modifier = Modifier.size(if (compact) 36.dp else 40.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            Box(modifier = Modifier.weight(1f)) {
                Surface(
                    onClick = { if (hasPermission && !state.busy && state.decks.isNotEmpty()) showDecks = true },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = if (compact) 6.dp else 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = deck?.deckName ?: "Choose a deck",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = "Select deck",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                DropdownMenu(expanded = showDecks, onDismissRequest = { showDecks = false }) {
                    state.decks.forEach { item ->
                        DropdownMenuItem(
                            text = { Text("${item.deckName} · ${item.totalDue} due") },
                            onClick = {
                                showDecks = false
                                NativeAnkiSessionController.load(item.deckId)
                            }
                        )
                    }
                }
            }

            if (hasPermission && deck != null) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${deck.newCount}",
                            color = dueNewColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.semantics {
                                contentDescription = "${deck.newCount} new cards"
                            }
                        )
                        Text(
                            text = "${deck.learnCount}",
                            color = dueLearnColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.semantics {
                                contentDescription = "${deck.learnCount} learning cards"
                            }
                        )
                        Text(
                            text = "${deck.reviewCount}",
                            color = dueReviewColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.semantics {
                                contentDescription = "${deck.reviewCount} review cards"
                            }
                        )
                    }
                }
            }
        }

        val card = state.card
        when {
            launchAnki == null -> {
                StudyStateCard(
                    title = "AnkiDroid Not Installed",
                    body = "Install AnkiDroid to use the built-in zero-accessibility study viewer."
                )
            }
            !hasPermission -> {
                StudyStateCard(
                    title = "AnkiDroid Database Access",
                    body = "Grant AnkiDroid database access to render cards and save review grades without Accessibility.",
                    primaryLabel = "Allow database access",
                    onPrimary = { permissionRequest.launch(permission) }
                )
            }
            state.busy -> {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(0.6f).clip(CircleShape))
                }
            }
            state.error != null -> {
                StudyStateCard(
                    title = "AnkiDroid Collection Unavailable",
                    body = state.error.orEmpty(),
                    primaryLabel = "Wake AnkiDroid",
                    onPrimary = { launchAnki?.let { runCatching { context.startActivity(it) } } },
                    secondaryLabel = "Retry",
                    onSecondary = NativeAnkiSessionController::refresh,
                    isError = true
                )
            }
            card == null -> {
                StudyStateCard(
                    title = if (deck != null) "All Caught Up" else "Ready to Study",
                    body = when {
                        deck != null -> "No cards due in ${deck.deckName}."
                        state.decks.isEmpty() -> "No AnkiDroid decks found."
                        else -> "Choose a deck above to start reviewing with your Zwift Click."
                    },
                    primaryLabel = if (state.decks.isNotEmpty()) "Pick Deck" else "Refresh",
                    onPrimary = { if (state.decks.isNotEmpty()) showDecks = true else NativeAnkiSessionController.refresh() }
                )
            }
            else -> {
                // 26.dp rounded surfaceContainerLow card container (auto-compacts in Split-Screen)
                Surface(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    shape = RoundedCornerShape(26.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(if (compact) 6.dp else 14.dp)
                            .clip(RoundedCornerShape(18.dp))
                    ) {
                        StudyCardWebView(
                            card = card,
                            answer = state.showingAnswer,
                            darkTheme = darkTheme,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                // Bottom Answer Bar: Pill "Show Answer" -> Expressive Connected ButtonGroup
                if (state.showingAnswer) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        val lastIdx = card.grades.lastIndex
                        card.grades.forEachIndexed { index, grade ->
                            val shape = when {
                                card.grades.size == 1 -> RoundedCornerShape(22.dp)
                                index == 0 -> RoundedCornerShape(
                                    topStart = 22.dp, bottomStart = 22.dp,
                                    topEnd = 8.dp, bottomEnd = 8.dp
                                )
                                index == lastIdx -> RoundedCornerShape(
                                    topStart = 8.dp, bottomStart = 8.dp,
                                    topEnd = 22.dp, bottomEnd = 22.dp
                                )
                                else -> RoundedCornerShape(8.dp)
                            }
                            Button(
                                onClick = { NativeAnkiSessionController.act(answerActions.getValue(grade)) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = if (compact) 46.dp else 56.dp),
                                shape = shape,
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = gradeColors[grade - 1],
                                    contentColor = Color.White
                                )
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = gradeLabels[grade - 1],
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1
                                    )
                                    card.intervals.getOrNull(index)?.takeIf { it.isNotBlank() }?.let { interval ->
                                        Text(
                                            text = interval,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = Color.White.copy(alpha = 0.88f),
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = { NativeAnkiSessionController.act(AnkiAction.FLIP_CARD) },
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = if (compact) 46.dp else 56.dp)
                    ) {
                        Text(
                            text = "Show Answer",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.StudyStateCard(
    title: String,
    body: String,
    primaryLabel: String? = null,
    onPrimary: (() -> Unit)? = null,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    isError: Boolean = false
) {
    Box(
        modifier = Modifier.fillMaxWidth().weight(1f),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (primaryLabel != null && onPrimary != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = onPrimary, shape = CircleShape) {
                            Text(primaryLabel)
                        }
                        if (secondaryLabel != null && onSecondary != null) {
                            FilledTonalButton(onClick = onSecondary, shape = CircleShape) {
                                Text(secondaryLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudyCardWebView(
    card: StudyCard,
    answer: Boolean,
    darkTheme: Boolean,
    modifier: Modifier
) {
    val context = LocalContext.current
    val surfaceBg = MaterialTheme.colorScheme.surfaceContainerLow
    val body = if (answer) card.answer else card.question
    val html = remember(card, body, darkTheme) {
        val template = context.assets.open("anki/card_template.html").bufferedReader().use { it.readText() }
        val css = context.assets.open("anki/flashcard.css").bufferedReader().use { it.readText() }
        val cardClass = "card card${card.ord + 1}" + if (darkTheme) " nightMode night_mode ankidroid_dark_mode" else ""
        val replacements = mapOf("base-style" to css, "style" to card.css, "class" to cardClass, "content" to body)
        Regex("::([a-z-]+)::").replace(template) { replacements[it.groupValues[1]].orEmpty() }
    }
    key(html) {
        AndroidView(
            modifier = modifier,
            factory = { webContext ->
                WebView(webContext).apply {
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                    }
                    setBackgroundColor(surfaceBg.toArgb())
                    loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            },
            onRelease = { it.destroy() }
        )
    }
}
