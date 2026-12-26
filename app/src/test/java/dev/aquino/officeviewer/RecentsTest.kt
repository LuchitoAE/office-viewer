package dev.aquino.officeviewer

import org.junit.Assert.assertEquals
import org.junit.Test

class RecentsTest {
    private val position = ReadingPosition(page = 4, x = 297.5f, y = 120.25f)

    @Test
    fun reopeningMovesToTopAndKeepsPosition() {
        val recents = listOf(Recent("a", "A"), Recent("b", "B", position))
        assertEquals(
            listOf(Recent("b", "B2", position), Recent("a", "A")),
            recents.withOpened("b", "B2"),
        )
    }

    @Test
    fun oldestIsDroppedWhenFull() {
        val full = List(30) { Recent("$it", "doc $it") }
        val result = full.withOpened("nuevo", "nuevo")
        assertEquals(30, result.size)
        assertEquals("nuevo", result.first().uri)
        assertEquals("28", result.last().uri)
    }

    @Test
    fun positionOnlyChangesItsDocument() {
        val recents = listOf(Recent("a", "A"), Recent("b", "B"))
        assertEquals(
            listOf(Recent("a", "A"), Recent("b", "B", position)),
            recents.withPosition("b", position),
        )
    }

    @Test
    fun jsonRoundTrip() {
        val recents = listOf(Recent("content://x/1", "Año \"nuevo\".pdf", position), Recent("b", "B"))
        assertEquals(recents, recentsFromJson(recents.toJson()))
    }
}
