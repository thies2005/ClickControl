package com.ankiride.bridge.anki

import android.database.Cursor
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnkiDroidApiRepositoryTest {
    @Test
    fun readsDeckScheduleAndRenderedCardThenWritesContractGrade() {
        val provider = FakeProvider()
        val repository = AnkiDroidApiRepository(provider)

        assertEquals(listOf(AnkiDeckReviewInfo(5L, "Study", 4, 1, 2, 7)), repository.decks())
        val card = checkNotNull(repository.nextCard(5L))
        assertEquals(StudyCard(42L, 1, "<b>Question</b>", "<em>Answer</em>", ".card {color: navy}",
            4, listOf("1m", "6m", "10m", "2d"), listOf("study.png")), card)
        assertEquals(listOf("decks", "schedule", "notes/42", "models/9", "notes/42/cards/1"), provider.queries)

        repository.grade(card, ease = 3, elapsedMs = 1_500)
        assertEquals("schedule", provider.updatedPath)
        assertEquals(mapOf<String, Number>("note_id" to 42L, "ord" to 1, "answer_ease" to 3, "time_taken" to 1_500L),
            provider.updatedValues)
        repository.bury(card)
        assertEquals(mapOf<String, Number>("note_id" to 42L, "ord" to 1, "buried" to 1), provider.updatedValues)
    }

    @Test
    fun emptyQueueSkipsModelAndCardQueries() {
        val provider = FakeProvider(withCard = false)
        assertNull(AnkiDroidApiRepository(provider).nextCard(5L))
        assertEquals(listOf("schedule"), provider.queries)
    }

    private class FakeProvider(private val withCard: Boolean = true) : AnkiDroidProvider {
        val queries = mutableListOf<String>()
        var updatedPath: String? = null
        var updatedValues: Map<String, Number>? = null

        override fun query(path: String, columns: Array<String>, selection: String?, args: Array<String>?): Cursor {
            queries += path
            val fields = when (path) {
                "decks" -> mapOf("deck_id" to 5L, "deck_name" to "Study", "deck_count" to "[4,1,2]")
                "schedule" -> {
                    assertEquals("limit=1,deckID=?", selection)
                    assertEquals(listOf("5"), args?.toList())
                    if (withCard) mapOf("note_id" to 42L, "ord" to 1, "button_count" to 4,
                        "next_review_times" to """["1m","6m","10m","2d"]""", "media_files" to """["study.png"]""") else emptyMap()
                }
                "notes/42" -> mapOf("mid" to 9L)
                "models/9" -> mapOf("css" to ".card {color: navy}")
                "notes/42/cards/1" -> mapOf("question" to "<b>Question</b>", "answer" to "<em>Answer</em>")
                else -> error("Unexpected provider URI $path")
            }
            var visited = false
            return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, params ->
                when (method.name) {
                    "moveToNext", "moveToFirst" -> (fields.isNotEmpty() && !visited).also { visited = true }
                    "getString", "getLong", "getInt" -> fields.getValue(columns[params[0] as Int])
                    "close" -> null
                    else -> error("Unexpected Cursor call ${method.name}")
                }
            } as Cursor
        }

        override fun update(path: String, values: Map<String, Number>): Int {
            updatedPath = path
            updatedValues = values
            return 1
        }
    }
}
