package com.ankiride.bridge.anki

import android.content.Context
import android.os.SystemClock
import com.ankiride.bridge.core.AnkiAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class NativeAnkiState(
    val decks: List<AnkiDeckReviewInfo> = emptyList(),
    val deckId: Long? = null,
    val card: StudyCard? = null,
    val showingAnswer: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null
)

internal object NativeAnkiSessionController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(NativeAnkiState())
    val state = mutableState.asStateFlow()
    private var repository: AnkiDroidApiRepository? = null
    @Volatile private var visible = false
    private var cardStartedAt = 0L
    private var flippedAt = 0L

    fun attach(context: Context) {
        repository = AnkiDroidApiRepository(context.applicationContext.contentResolver)
        refresh()
    }

    fun setVisible(value: Boolean) {
        visible = value
    }

    fun refresh() = load(state.value.deckId)

    fun load(deckId: Long?) {
        val repo = repository ?: return
        val current = state.value
        if (current.busy) return
        mutableState.value = current.copy(deckId = deckId, card = null, showingAnswer = false, busy = true, error = null)
        scope.launch { readDeck(repo, deckId) }
    }

    fun dispatch(action: AnkiAction): Boolean {
        if (!visible || action == AnkiAction.UNDO || state.value.card == null || state.value.busy) return false
        scope.launch {
            if (visible) act(action, fromController = true)
        }
        return true
    }

    fun act(action: AnkiAction, fromController: Boolean = false) {
        val repo = repository ?: return
        val current = state.value
        val card = current.card ?: return
        if (current.busy || action == AnkiAction.UNDO) return
        if (action != AnkiAction.BURY && !current.showingAnswer) {
            flippedAt = SystemClock.elapsedRealtime()
            mutableState.value = current.copy(showingAnswer = true)
            return
        }
        val ease = when (action) {
            AnkiAction.FLIP_OR_AGAIN -> 1
            AnkiAction.FLIP_OR_HARD -> 2
            AnkiAction.FLIP_OR_GOOD -> 3
            AnkiAction.FLIP_OR_EASY -> 4
            else -> null
        }
        if (action != AnkiAction.BURY && (ease !in card.grades ||
                (fromController && SystemClock.elapsedRealtime() - flippedAt < 350))) return
        // Remove the card before issuing an update. A failed provider call can have committed remotely.
        mutableState.value = current.copy(card = null, showingAnswer = false, busy = true)
        scope.launch {
            try {
                val elapsed = SystemClock.elapsedRealtime() - cardStartedAt
                withContext(Dispatchers.IO) {
                    if (ease != null) repo.grade(card, ease, elapsed) else repo.bury(card)
                }
                readDeck(repo, current.deckId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finishWithError("AnkiDroid couldn’t confirm the review. Reload the deck to check its current card.")
            }
        }
    }

    private suspend fun readDeck(repo: AnkiDroidApiRepository, deckId: Long?) {
        try {
            val (decks, card) = withContext(Dispatchers.IO) {
                repo.decks() to deckId?.let(repo::nextCard)
            }
            cardStartedAt = SystemClock.elapsedRealtime()
            mutableState.value = NativeAnkiState(decks = decks, deckId = deckId, card = card)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            finishWithError("Allow ClickControl to access the AnkiDroid database.")
        } catch (_: Exception) {
            finishWithError("AnkiDroid’s collection couldn’t be opened. Wake AnkiDroid, then retry.")
        }
    }

    private fun finishWithError(message: String) {
        mutableState.value = state.value.copy(busy = false, error = message)
    }
}
