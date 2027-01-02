package dev.aquino.officeviewer

import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aquino.officeviewer.pdf.Mark
import dev.aquino.officeviewer.pdf.NoteMark
import dev.aquino.officeviewer.pdf.Spot

private val HIGHLIGHT_COLORS = listOf(0xFFEB3B, 0xA5E887, 0x90D5FF, 0xFFB3C7, 0xFFC76B)
private val INK_COLORS = listOf(0xD32F2F, 0x1565C0, 0x000000, 0x2E7D32, 0xEF6C00)

enum class MarkTool(@param:StringRes val label: Int, @param:DrawableRes val icon: Int, val colors: List<Int>) {
    HIGHLIGHT(R.string.mark_highlight, R.drawable.ic_highlight, HIGHLIGHT_COLORS),
    UNDERLINE(R.string.mark_underline, R.drawable.ic_underline, INK_COLORS),
    PEN(R.string.mark_pen, R.drawable.ic_pen, INK_COLORS),
    NOTE(R.string.mark_note, R.drawable.ic_text, INK_COLORS),
    ERASER(R.string.mark_eraser, R.drawable.ic_eraser, emptyList()),
}

/** Nota que se está escribiendo. [original] es la que se corrige, o null si es nueva. */
data class NoteDraft(val page: Int, val at: Spot, val wrap: Float, val text: String, val size: Float, val original: NoteMark? = null)

val NOTE_SIZES = listOf(10f, 14f, 22f)

/** Marcas puestas sobre un PDF. No tocan el documento abierto: se dibujan encima y van a la copia. */
class PdfMarks(initial: List<Mark> = emptyList(), recovered: Boolean = false) : CopySession {
    var marks by mutableStateOf(initial)
        private set
    private var saved by mutableStateOf(initial.takeIf { !recovered })
    private var past by mutableStateOf(emptyList<List<Mark>>())
    private var future by mutableStateOf(emptyList<List<Mark>>())

    var editing by mutableStateOf(recovered)
    var tool by mutableStateOf(MarkTool.HIGHLIGHT)
    private var chosen by mutableStateOf(emptyMap<MarkTool, Int>())

    /** Mientras no es null, se muestra el cuadro para escribirla. Aquí sobrevive a girar el teléfono. */
    var note by mutableStateOf<NoteDraft?>(null)
    private var noteSize = NOTE_SIZES[1]

    override var saving by mutableStateOf(false)
    override var copy: Uri? by mutableStateOf(null)
    override val unsaved get() = marks != saved || !note?.text.isNullOrBlank()
    override val revision: Any get() = note ?: marks

    /** Las marcas, contando la nota a medio escribir. */
    val draft: List<Mark> get() = note?.let(::withNote) ?: marks

    val color: Int get() = chosen[tool] ?: tool.colors.firstOrNull() ?: 0
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()

    fun choose(color: Int) {
        chosen = chosen + (tool to color)
    }

    fun startNote(page: Int, at: Spot, wrap: Float) {
        note = NoteDraft(page, at, wrap, "", noteSize)
    }

    fun startNote(mark: NoteMark) {
        note = NoteDraft(mark.page, mark.at, mark.wrap, mark.text, mark.size, mark)
    }

    /** Sin texto, una nota nueva no se pone y una existente se borra. */
    fun finishNote() {
        val draft = note ?: return
        noteSize = draft.size
        change(withNote(draft))
        note = null
    }

    private fun withNote(draft: NoteDraft): List<Mark> {
        val text = draft.text.trimEnd()
        val old = draft.original
        return when {
            text.isBlank() -> if (old == null) marks else marks - old
            old == null -> marks + NoteMark(draft.page, color, text, draft.size, draft.at, draft.wrap)
            text != old.text || draft.size != old.size -> marks.map { if (it === old) old.with(text = text, size = draft.size) else it }
            else -> marks
        }
    }

    fun replace(old: Mark, new: Mark) = change(marks.map { if (it === old) new else it })

    fun add(mark: Mark) = change(marks + mark)

    fun erase(erased: Collection<Mark>) = change(marks - erased.toSet())

    fun undo() {
        val previous = past.lastOrNull() ?: return
        future = future + listOf(marks)
        past = past.dropLast(1)
        marks = previous
    }

    fun redo() {
        val next = future.lastOrNull() ?: return
        past = past + listOf(marks)
        future = future.dropLast(1)
        marks = next
    }

    fun onSaved(written: List<Mark>) {
        saved = written
    }

    private fun change(new: List<Mark>) {
        if (new == marks) return
        past = past + listOf(marks)
        future = emptyList()
        marks = new
    }
}
