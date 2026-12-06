package com.ankiride.bridge.anki

import android.content.Context
import android.net.Uri
import android.util.Log

data class AnkiDeckReviewInfo(
    val deckId: Long = 0L,
    val deckName: String = "",
    val newCount: Int = 0,
    val learnCount: Int = 0,
    val reviewCount: Int = 0,
    val totalDue: Int = 0
)

object AnkiContentProviderHelper {
    private const val TAG = "AnkiContentProvider"
    const val REVIEW_INFO_URI_STRING = "content://com.ichi2.anki.flashcards/schedule"
    val REVIEW_INFO_CONTENT_URI: Uri by lazy { Uri.parse(REVIEW_INFO_URI_STRING) }

    const val COLUMN_DECK_ID = "deck_id"
    const val COLUMN_DECK_NAME = "deck_name"
    const val COLUMN_NEW_COUNT = "new_count"
    const val COLUMN_LRN_COUNT = "lrn_count"
    const val COLUMN_REV_COUNT = "rev_count"

    fun queryReviewInfo(context: Context, targetDeckName: String? = null): List<AnkiDeckReviewInfo> =
        try {
            AnkiDroidApiRepository(context.contentResolver).decks()
                .filter { targetDeckName == null || it.deckName == targetDeckName }
        } catch (e: Exception) {
            Log.w(TAG, "Error querying AnkiDroid deck counts", e)
            emptyList()
        }
}
