package dev.aquino.officeviewer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.WordSession.Companion.MARK
import dev.aquino.officeviewer.docx.Block
import dev.aquino.officeviewer.docx.DocBody
import dev.aquino.officeviewer.docx.Docx
import dev.aquino.officeviewer.docx.Para
import dev.aquino.officeviewer.docx.Run
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.docx.WordItem
import dev.aquino.officeviewer.docx.newId
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WordSessionTest {
    private fun session(vararg texts: String): WordSession {
        val body = DocBody(texts.map { Block.P(Para(newId(), listOf(Run(it)))) })
        val file = File.createTempFile("word", ".docx")
        file.outputStream().use { Docx.write(Docx.blank(), body, it) }
        return WordSession(WordContent(Docx.read(file))).also { file.delete(); it.startEditing() }
    }

    private val WordSession.paras get() = content.items.map { (it as WordItem.Paragraph).para }
    private val WordSession.texts get() = paras.map { it.text }

    private fun WordSession.type(text: String, caret: Int = text.length) =
        onInputChange(inputKey, TextFieldValue(MARK + text, TextRange(caret + 1)))

    @Test
    fun typesSplitsAndUndoes() {
        val session = session("Hola", "Adiós")
        session.activate(session.paras[0].id, 4)
        session.type("Hola mundo")
        assertEquals(listOf("Hola mundo", "Adiós"), session.texts)
        session.type("Hola\n mundo", 5)
        assertEquals(listOf("Hola", " mundo", "Adiós"), session.texts)
        assertEquals(session.paras[1].id, session.activeId)
        assertEquals(TextRange(1), session.input.selection)
        session.undo()
        assertEquals(listOf("Hola mundo", "Adiós"), session.texts)
        assertNull(session.activeId)
        session.undo()
        assertEquals(listOf("Hola", "Adiós"), session.texts)
        assertFalse(session.canUndo)
    }

    @Test
    fun deletingTheMarkJoinsWithThePreviousParagraph() {
        val session = session("Uno", "Dos")
        session.activate(session.paras[1].id, 0)
        session.onInputChange(session.inputKey, TextFieldValue("Dos", TextRange(0)))
        assertEquals(listOf("UnoDos"), session.texts)
        assertEquals(TextFieldValue(MARK + "UnoDos", TextRange(4)), session.input)
        session.activate(session.paras[0].id, 0)
        session.onInputChange(session.inputKey, TextFieldValue("UnoDos", TextRange(0)))
        assertEquals(TextFieldValue(MARK + "UnoDos", TextRange(1)), session.input)
    }

    @Test
    fun replacingEverythingKeepsTheMark() {
        val session = session("Uno")
        session.activate(session.paras[0].id, 0)
        session.onInputChange(session.inputKey, session.input.copy(selection = TextRange(0, 4)))
        session.onInputChange(session.inputKey, TextFieldValue("X", TextRange(1)))
        assertEquals(listOf("X"), session.texts)
        assertEquals(TextFieldValue(MARK + "X", TextRange(2)), session.input)
    }

    @Test
    fun formatsTheSelectionOrWhatIsTypedNext() {
        val session = session("Hola")
        session.activate(session.paras[0].id, 0)
        session.onInputChange(session.inputKey, session.input.copy(selection = TextRange(1, 3)))
        session.format { it.copy(bold = true) }
        assertEquals(listOf("Ho" to true, "la" to null), session.paras[0].runs.map { it.text to it.style.bold })
        assertTrue(session.style.bold == true)
        session.onInputChange(session.inputKey, session.input.copy(selection = TextRange(5)))
        session.format { it.copy(italic = true) }
        session.type("Hola!")
        assertEquals("!" to true, session.paras[0].runs.last().let { it.text to it.style.italic })
    }

    @Test
    fun savedCopyKeepsTheChanges() {
        val session = session("Uno", "Dos")
        session.activate(session.paras[0].id, 3)
        session.type("Uno & <medio>")
        session.toggleBullets()
        assertTrue(session.unsaved)
        val (bytes, body) = session.write()
        session.onSaved(body)
        assertFalse(session.unsaved)
        val file = File.createTempFile("word", ".docx").apply { writeBytes(bytes) }
        val read = Docx.read(file).also { file.delete() }
        assertEquals(listOf("Uno & <medio>", "Dos"), read.body.paragraphs.map { it.text })
        assertTrue(read.numbering.isBullet(read.body.paragraphs[0].props.numId))
        session.type("Uno")
        assertEquals("Uno", session.write().second.paragraphs[0].text)
    }

    @Test
    fun ignoresLateChangesFromThePreviousField() {
        val session = session("Uno", "Dos")
        session.activate(session.paras[0].id, 3)
        val stale = session.inputKey
        val change = TextFieldValue(MARK + "Uno\n", TextRange(5))
        session.onInputChange(stale, change)
        session.onInputChange(stale, change)
        assertEquals(listOf("Uno", "", "Dos"), session.texts)
        val empty = session.inputKey
        session.onInputChange(empty, TextFieldValue("", TextRange(0)))
        session.onInputChange(empty, TextFieldValue("", TextRange(0)))
        assertEquals(listOf("Uno", "Dos"), session.texts)
    }

    @Test
    fun formatFollowsTheCaretWhenTheNextLetterIsTheSame() {
        val session = session("es")
        session.activate(session.paras[0].id, 0)
        session.format { it.copy(bold = true) }
        session.type("nes", 1)
        session.type("nees", 2)
        assertEquals(listOf("ne" to true, "es" to null), session.paras[0].runs.map { it.text to it.style.bold })
    }
}
