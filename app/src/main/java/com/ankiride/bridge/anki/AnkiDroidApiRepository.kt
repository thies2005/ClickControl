package com.ankiride.bridge.anki

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import org.json.JSONArray

internal data class StudyCard(
    val noteId: Long,
    val ord: Int,
    val question: String,
    val answer: String,
    val css: String,
    val buttonCount: Int,
    val intervals: List<String>,
    val media: List<String>
) {
    val grades: List<Int>
        get() = when (buttonCount) {
            2 -> listOf(1, 3)
            3 -> listOf(1, 3, 4)
            else -> listOf(1, 2, 3, 4)
        }
}

internal class AnkiDroidApiRepository(private val provider: AnkiDroidProvider) {
    constructor(context: Context) : this(object : AnkiDroidProvider {
        private val appContext = context.applicationContext ?: context
        private val resolver: ContentResolver = appContext.contentResolver

        private fun verifyProviderPackage() {
            val providerPkg = appContext.packageManager
                ?.resolveContentProvider(PROVIDER_AUTHORITY, 0)
                ?.packageName
            if (!AnkiAccessibilityBridge.isAnkiPackage(providerPkg)) {
                throw SecurityException("Untrusted AnkiDroid content provider package: ${providerPkg ?: "none"}")
            }
        }

        override fun query(path: String, columns: Array<String>, selection: String?, args: Array<String>?): Cursor? {
            verifyProviderPackage()
            return resolver.query(uri(path), columns, selection, args, null)
        }

        override fun update(path: String, values: Map<String, Number>): Int {
            verifyProviderPackage()
            return resolver.update(uri(path), ContentValues().apply {
                values.forEach { (key, value) ->
                    if (value is Int) put(key, value) else put(key, value.toLong())
                }
            }, null, null)
        }
    })

    fun decks(): List<AnkiDeckReviewInfo> =
        query("decks", "deck_id", "deck_name", "deck_count").use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val counts = JSONArray(rows.getString(2))
                    val new = counts.optInt(0)
                    val learn = counts.optInt(1)
                    val review = counts.optInt(2)
                    add(AnkiDeckReviewInfo(rows.getLong(0), rows.getString(1), new, learn, review, new + learn + review))
                }
            }
        }

    fun nextCard(deckId: Long): StudyCard? {
        val schedule = provider.query(
            "schedule", arrayOf("note_id", "ord", "button_count", "next_review_times", "media_files"),
            "limit=1,deckID=?", arrayOf(deckId.toString())
        ) ?: error("AnkiDroid scheduling is unavailable")
        return schedule.use { row ->
            if (!row.moveToFirst()) return@use null
            val noteId = row.getLong(0)
            val ord = row.getInt(1)
            val note = "notes/$noteId"
            val model = query(note, "mid").use { check(it.moveToFirst()); it.getLong(0) }
            val css = query("models/$model", "css").use { check(it.moveToFirst()); it.getString(0).orEmpty() }
            query("$note/cards/$ord", "question", "answer").use {
                check(it.moveToFirst()) { "The scheduled card is no longer available" }
                StudyCard(noteId, ord, it.getString(0).orEmpty(), it.getString(1).orEmpty(), css,
                    row.getInt(2), strings(row.getString(3)), strings(row.getString(4)))
            }
        }
    }

    fun grade(card: StudyCard, ease: Int, elapsedMs: Long) {
        require(ease in card.grades)
        update(card, mapOf("answer_ease" to ease, "time_taken" to elapsedMs.coerceAtLeast(0)))
    }

    fun bury(card: StudyCard) = update(card, mapOf("buried" to 1))

    private fun update(card: StudyCard, values: Map<String, Number>) {
        val identity = mapOf("note_id" to card.noteId, "ord" to card.ord)
        check(provider.update("schedule", identity + values) == 1) { "AnkiDroid did not confirm the review" }
    }

    private fun query(path: String, vararg columns: String): Cursor =
        provider.query(path, arrayOf(*columns)) ?: error("AnkiDroid collection is unavailable")

    private fun strings(json: String?): List<String> {
        val array = JSONArray(json ?: "[]")
        return List(array.length()) { array.optString(it) }
    }

    companion object {
        const val PACKAGE = "com.ichi2.anki"
        const val PROVIDER_AUTHORITY = "$PACKAGE.flashcards"
        const val PERMISSION = "$PACKAGE.permission.READ_WRITE_DATABASE"
        private fun uri(path: String): Uri = Uri.parse("content://$PROVIDER_AUTHORITY/$path")
    }
}

internal interface AnkiDroidProvider {
    fun query(path: String, columns: Array<String>, selection: String? = null, args: Array<String>? = null): Cursor?
    fun update(path: String, values: Map<String, Number>): Int
}
