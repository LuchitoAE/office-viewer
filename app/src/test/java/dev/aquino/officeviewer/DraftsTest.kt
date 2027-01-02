package dev.aquino.officeviewer

import dev.aquino.officeviewer.xlsx.CellPos
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DraftsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun keepsOnlyTheLatestDraftAndSurvivesAFailedOne() {
        val dir = File(folder.root, "draft")
        val store = DraftStore(dir)
        assertNull(store.load())
        store.save("content://a", "a.docx", DocumentType.WORD, null) { it.writeText("uno") }
        val typed = HalfTyped(CellPos(1, 2, 3), "=A1+")
        store.save("content://b", "b.xlsx", DocumentType.EXCEL, typed) { it.writeText("dos") }
        assertThrows(IOException::class.java) {
            store.save("content://c", "c.pdf", DocumentType.PDF, null) { it.writeText("a medias"); throw IOException() }
        }
        val draft = DraftStore(dir).load()!!
        assertEquals("dos", draft.file.readText())
        assertEquals(Draft("content://b", "b.xlsx", DocumentType.EXCEL, draft.file, typed), draft)
        assertEquals(2, dir.list()!!.size)
        store.delete()
        assertNull(store.load())
    }
}
