package dev.aquino.officeviewer

import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.pptx.BoxText
import dev.aquino.officeviewer.pptx.EditedSlide
import dev.aquino.officeviewer.pptx.PptxFile
import dev.aquino.officeviewer.pptx.Shape
import dev.aquino.officeviewer.pptx.Slide
import dev.aquino.officeviewer.pptx.TextBody
import dev.aquino.officeviewer.pptx.TextChange
import dev.aquino.officeviewer.pptx.TextRun
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Un texto de una diapositiva; [source] es como en [Shape.Figure.source]. */
data class BoxSpot(val slide: Int, val source: Int)

/** Una presentación abierta y los cambios en sus textos. Vive en el ViewModel, como las demás. */
class SlidesSession(
    val file: PptxFile,
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    recovered: Boolean = false,
) : CopySession {
    private class Step(val slide: Int, val before: ByteArray?, val slideBefore: Slide, val after: EditedSlide)

    var deck by mutableStateOf(file.deck)
        private set
    var editing by mutableStateOf(recovered)
        private set
    var active by mutableStateOf<BoxSpot?>(null)
        private set
    var input by mutableStateOf(TextFieldValue())
        private set

    /** Aplicando un cambio: mientras tanto no se admiten más. */
    var busy by mutableStateOf(false)
        private set

    @get:StringRes
    var problem by mutableStateOf<Int?>(null)
        private set
    override var saving by mutableStateOf(false)
    override var copy: Uri? = null

    private var edits = emptyMap<Int, ByteArray>()
    /** Es un estado para que el borrador se entere de que lo escrito ya está en la diapositiva. */
    private var initialText by mutableStateOf("")
    private var undoable by mutableStateOf(emptyList<Step>())
    private var redoable by mutableStateOf(emptyList<Step>())
    private var savedAt by mutableStateOf(if (recovered) Step(0, null, deck.slides[0], EditedSlide(ByteArray(0), deck.slides[0])) else null)

    /** Hay algo escrito que aún no está en la diapositiva. */
    private val typing get() = active != null && input.text != initialText
    val canUndo get() = (undoable.isNotEmpty() || typing) && !busy
    val canRedo get() = redoable.isNotEmpty() && !busy
    override val unsaved get() = undoable.lastOrNull() !== savedAt || typing
    override val revision: Any get() = if (typing) input.text else undoable

    fun startEditing() {
        editing = true
    }

    fun stopEditing() = commit {
        editing = false
        active = null
    }

    fun tap(at: BoxSpot?) = commit {
        active = at
        reload(keepSelection = false)
    }

    fun onInputChange(new: TextFieldValue) {
        if (busy || saving) return
        input = new
    }

    private fun reload(keepSelection: Boolean) {
        val at = active ?: return
        initialText = file.text(at.slide, edits[at.slide], at.source)
        val selection = if (keepSelection) input.selection else TextRange(initialText.length)
        input = TextFieldValue(initialText, TextRange(selection.start.coerceAtMost(initialText.length), selection.end.coerceAtMost(initialText.length)))
    }

    /** Formato del texto en el cursor. */
    val style: TextRun?
        get() {
            val at = active ?: return null
            val paras = deck.slides[at.slide].body(at.source)?.paras ?: return null
            var rest = if (input.selection.collapsed) input.selection.min - 1 else input.selection.min
            paras.forEach { para ->
                para.runs.forEach { run ->
                    if (rest < run.text.length) return run
                    rest -= run.text.length
                }
                if (rest <= 0) return para.runs.lastOrNull() ?: para.empty
                rest--
            }
            return paras.lastOrNull()?.runs?.lastOrNull()
        }

    /** Da formato a lo seleccionado o, si no hay nada seleccionado, a toda la caja. */
    fun format(change: TextChange) = commit {
        val at = active ?: return@commit
        val range = input.selection.takeIf { !it.collapsed } ?: TextRange(0, input.text.length)
        apply(at, { format(range.min, range.max, change) }) { reload(keepSelection = true) }
    }

    /** Pone lo escrito en la diapositiva y luego hace [then]. */
    fun commit(then: () -> Unit = {}) {
        if (busy || saving) return
        val at = active
        if (at == null || !typing) return then()
        val text = input.text
        apply(at, { replace(text) }) {
            initialText = text
            then()
        }
    }

    private fun apply(at: BoxSpot, change: BoxText.() -> Unit, then: () -> Unit) {
        busy = true
        problem = null
        val before = edits[at.slide]
        scope.launch {
            try {
                val new = withContext(worker) { file.edit(at.slide, before, at.source, change) }
                undoable = undoable + Step(at.slide, before, deck.slides[at.slide], new)
                redoable = emptyList()
                show(at.slide, new.xml, new.slide)
                busy = false
                then()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SlidesSession", "No se pudo cambiar el texto", e)
                problem = R.string.box_failed
            } finally {
                busy = false
            }
        }
    }

    private fun show(index: Int, xml: ByteArray?, slide: Slide) {
        edits = if (xml == null) edits - index else edits + (index to xml)
        deck = deck.with(index, slide)
    }

    fun undo() {
        if (busy || saving) return
        // Lo que está a medio escribir es lo primero que se deshace.
        if (typing) return reload(keepSelection = true)
        val step = undoable.lastOrNull() ?: return
        undoable = undoable.dropLast(1)
        redoable = redoable + step
        show(step.slide, step.before, step.slideBefore)
        reload(keepSelection = true)
    }

    fun redo() {
        if (busy || saving) return
        if (typing) return
        val step = redoable.lastOrNull() ?: return
        redoable = redoable.dropLast(1)
        undoable = undoable + step
        show(step.slide, step.after.xml, step.after.slide)
        reload(keepSelection = true)
    }

    private var writing: Step? = null

    fun write(target: File) {
        writing = undoable.lastOrNull()
        draft()(target)
    }

    /** Prepara una copia de los cambios que se puede escribir mientras se sigue editando. */
    fun draft(): (File) -> Unit {
        val deck = deck
        val edits = edits
        val half = active?.takeIf { typing }
        val text = input.text
        return { target ->
            val last = half?.let { file.edit(it.slide, edits[it.slide], it.source) { replace(text) } }
            if (half == null || last == null) file.write(edits, deck, target)
            else file.write(edits + (half.slide to last.xml), deck.with(half.slide, last.slide), target)
        }
    }

    fun onSaved() {
        savedAt = writing
    }
}

private fun Slide.body(source: Int): TextBody? = shapes.firstNotNullOfOrNull { shape ->
    when (shape) {
        is Shape.Figure -> shape.text.takeIf { shape.source == source }
        is Shape.Table -> shape.rows.firstNotNullOfOrNull { row -> row.cells.firstOrNull { it.source == source }?.text }
        is Shape.Missing -> null
    }
}
