package dev.aquino.officeviewer

import com.google.common.truth.Truth.assertThat
import dev.aquino.officeviewer.pdf.InkMark
import dev.aquino.officeviewer.pdf.NoteMark
import dev.aquino.officeviewer.pdf.Spot
import org.junit.Test

class PdfMarksTest {
    private fun ink() = InkMark(0, 0, 2f, listOf(Spot(1f, 1f)))

    @Test
    fun undoesAndRedoesAddingAndErasing() {
        val marks = PdfMarks()
        val (a, b) = ink() to ink()
        marks.add(a)
        marks.add(b)
        marks.erase(listOf(a))
        assertThat(marks.marks).containsExactly(b)
        marks.undo()
        assertThat(marks.marks).containsExactly(a, b).inOrder()
        marks.undo()
        marks.redo()
        assertThat(marks.marks).containsExactly(a, b).inOrder()
        marks.undo()
        marks.add(b)
        assertThat(marks.canRedo).isFalse()
    }

    @Test
    fun unsavedComparesWithWhatWasWritten() {
        val marks = PdfMarks()
        assertThat(marks.unsaved).isFalse()
        marks.add(ink())
        val written = marks.marks
        marks.add(ink()) // añadida mientras se guardaba
        marks.onSaved(written)
        assertThat(marks.unsaved).isTrue()
        marks.undo()
        assertThat(marks.unsaved).isFalse()
    }

    @Test
    fun remembersTheColorOfEachTool() {
        val marks = PdfMarks()
        marks.choose(0x90D5FF)
        marks.tool = MarkTool.PEN
        assertThat(marks.color).isEqualTo(MarkTool.PEN.colors.first())
        marks.tool = MarkTool.HIGHLIGHT
        assertThat(marks.color).isEqualTo(0x90D5FF)
    }

    @Test
    fun writesCorrectsAndRemovesNotes() {
        val marks = PdfMarks()
        marks.tool = MarkTool.NOTE
        marks.startNote(0, Spot(1f, 1f), 100f)
        marks.finishNote()
        assertThat(marks.unsaved).isFalse()
        marks.startNote(0, Spot(1f, 1f), 100f)
        marks.note = marks.note!!.copy(text = "Hola ", size = 22f)
        marks.finishNote()
        val note = marks.marks.single() as NoteMark
        assertThat(note.text to note.size).isEqualTo("Hola" to 22f)
        marks.startNote(note)
        marks.note = marks.note!!.copy(text = "")
        marks.finishNote()
        assertThat(marks.marks).isEmpty()
        marks.undo()
        assertThat(marks.marks).containsExactly(note)
    }

    @Test
    fun proposesACopyName() {
        assertThat(copyName("Informe.PDF", "(editado)", ".pdf")).isEqualTo("Informe (editado).pdf")
        assertThat(copyName("Informe (editado).pdf", "(editado)", ".pdf")).isEqualTo("Informe (editado).pdf")
    }

    @Test
    fun aDraftIncludesTheNoteBeingWritten() {
        val marks = PdfMarks(listOf(ink()), recovered = true)
        assertThat(marks.unsaved).isTrue()
        marks.onSaved(marks.marks)
        assertThat(marks.unsaved).isFalse()
        marks.startNote(0, Spot(1f, 1f), 100f)
        assertThat(marks.unsaved).isFalse()
        marks.note = marks.note!!.copy(text = "Hola")
        assertThat(marks.unsaved).isTrue()
        assertThat((marks.draft.last() as NoteMark).text).isEqualTo("Hola")
        assertThat(marks.marks).hasSize(1)
    }
}
