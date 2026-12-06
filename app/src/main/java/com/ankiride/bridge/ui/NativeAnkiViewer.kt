// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright AnkiDroid contributors and ClickControl contributors.
// The review counts and answer bars adapt AnkiDroid's ReviewerFragment and include_reviewer_* layouts.
package com.ankiride.bridge.ui

import android.content.pm.PackageManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ankiride.bridge.anki.AnkiDroidApiRepository
import com.ankiride.bridge.anki.NativeAnkiSessionController
import com.ankiride.bridge.anki.StudyCard
import com.ankiride.bridge.core.AnkiAction

private val answerActions = mapOf(
    1 to AnkiAction.FLIP_OR_AGAIN, 2 to AnkiAction.FLIP_OR_HARD,
    3 to AnkiAction.FLIP_OR_GOOD, 4 to AnkiAction.FLIP_OR_EASY
)
private val gradeLabels = listOf("Again", "Hard", "Good", "Easy")
private val gradeColors = listOf(Color(0xFFAF2733), Color(0xFF475569), Color(0xFF247142), Color(0xFF2159A1))

@Composable
internal fun NativeAnkiViewer(onClose: () -> Unit) {
    val context = LocalContext.current
    val state by NativeAnkiSessionController.state.collectAsState()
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
    Column(Modifier.fillMaxSize().padding(horizontal = if (compact) 8.dp else 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onClose) { Text("Control") }
            Box(Modifier.weight(1f)) {
                TextButton(
                    onClick = { showDecks = true },
                    enabled = hasPermission && !state.busy && state.decks.isNotEmpty()
                ) { Text(deck?.deckName ?: "Choose a deck", maxLines = 1, overflow = TextOverflow.Ellipsis) }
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
        }
        if (hasPermission && deck != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                Text("New ${deck.newCount}", color = MaterialTheme.colorScheme.primary)
                Text("Learn ${deck.learnCount}", color = MaterialTheme.colorScheme.error)
                Text("Review ${deck.reviewCount}", color = MaterialTheme.colorScheme.tertiary)
            }
        }

        val card = state.card
        when {
            launchAnki == null -> Text("Install AnkiDroid to use the built-in study viewer.")
            !hasPermission -> {
                Text("Grant AnkiDroid database access to read cards and save grades.")
                Button(onClick = { permissionRequest.launch(permission) }) { Text("Allow database access") }
            }
            state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error != null -> {
                Text(state.error.orEmpty(), color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { launchAnki?.let { runCatching { context.startActivity(it) } } }) {
                        Text("Wake AnkiDroid")
                    }
                    TextButton(onClick = NativeAnkiSessionController::refresh) { Text("Retry") }
                }
            }
            card == null -> Text(
                when {
                    deck != null -> "No cards due in this deck."
                    state.decks.isEmpty() -> "No decks found."
                    else -> "Choose a deck to start reviewing."
                },
                modifier = Modifier.padding(12.dp)
            )
            else -> {
                StudyCardWebView(card, state.showingAnswer, Modifier.fillMaxWidth().weight(1f))
                if (state.showingAnswer) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = if (compact) 2.dp else 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        card.grades.forEachIndexed { index, grade ->
                            FilledTonalButton(
                                onClick = { NativeAnkiSessionController.act(answerActions.getValue(grade)) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = gradeColors[grade - 1], contentColor = Color.White
                                )
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(gradeLabels[grade - 1], style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                    card.intervals.getOrNull(index)?.takeIf { it.isNotBlank() }?.let {
                                        Text(it, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = { NativeAnkiSessionController.act(AnkiAction.FLIP_CARD) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Show answer") }
                }
            }
        }
    }
}

@Composable
private fun StudyCardWebView(card: StudyCard, answer: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val body = if (answer) card.answer else card.question
    val html = remember(card, body, dark) {
        val template = context.assets.open("anki/card_template.html").bufferedReader().use { it.readText() }
        val css = context.assets.open("anki/flashcard.css").bufferedReader().use { it.readText() }
        val cardClass = "card card${card.ord + 1}" + if (dark) " nightMode night_mode ankidroid_dark_mode" else ""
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
                    setBackgroundColor((if (dark) Color(0xFF303030) else Color.White).toArgb())
                    loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            },
            onRelease = { it.destroy() }
        )
    }
}
