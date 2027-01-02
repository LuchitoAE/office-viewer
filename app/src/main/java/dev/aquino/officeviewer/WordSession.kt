package dev.aquino.officeviewer

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.docx.DocBody
import dev.aquino.officeviewer.docx.DocEditor
import dev.aquino.officeviewer.docx.Para
import dev.aquino.officeviewer.docx.RunStyle
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.docx.descendants
import dev.aquino.officeviewer.docx.detached
import dev.aquino.officeviewer.docx.verifiedCopy
import java.io.File

/**
 * Un documento de Word abierto y su edición. Se edita un párrafo cada vez; vive en el ViewModel
 * para que girar el teléfono no pierda los cambios.
 */
class WordSession(initial: WordContent, private var recovered: Boolean = false) : CopySession {
    private val doc = initial.doc
    private val editor = DocEditor(doc.body)

    var content by mutableStateOf(initial)
        private set
    var editing by mutableStateOf(recovered)
        private set
    var activeId by mutableStateOf<Long?>(null)
        private set

    /** Texto del párrafo activo precedido de [MARK]. */
    var input by mutableStateOf(TextFieldValue())
        private set

    /** Se cuenta cada vez que hay que recrear el campo porque el teclado y [input] ya no coinciden. */
    private var resets by mutableIntStateOf(0)

    /** Identifica el campo en pantalla; cada campo debe pasarlo en [onInputChange]. */
    val inputKey: Any get() = activeId to resets
    override var saving by mutableStateOf(false)
    override var copy: Uri? = null

    /** Formato elegido sin texto seleccionado, para lo próximo que se escriba. */
    private var typing by mutableStateOf<RunStyle?>(null)

    override var unsaved by mutableStateOf(recovered)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    fun startEditing() {
        editing = true
    }

    fun stopEditing() {
        editing = false
        activeId = null
        typing = null
    }

    /**
     * Las imágenes, campos y similares se perderían al borrar texto a su alrededor, y los símbolos
     * de fuentes especiales se convertirían en letras.
     */
    fun canEdit(para: Para) =
        para.runs.none { it.isObject } && para.el?.descendants("sym").isNullOrEmpty()

    fun activate(id: Long, offset: Int) {
        if (saving) return
        val para = editor.body.find(id)?.takeIf(::canEdit) ?: return
        activeId = id
        typing = null
        input = fieldOf(para, TextRange(offset))
    }

    fun onInputChange(key: Any, new: TextFieldValue) {
        val id = activeId ?: return
        // El teclado aún puede avisar desde el campo anterior: sería texto de otro párrafo.
        if (saving || key != inputKey) return
        val marked = new.text.startsWith(MARK)
        val text = if (marked) new.text.drop(1) else new.text
        val old = input.text.drop(1)
        // Borrar la marca es la única señal fiable de "retroceso al principio" en todos los teclados.
        if (!marked && text == old && input.selection.collapsed) {
            joinWithPrevious(id)
            return
        }
        if (text == old) {
            if (new.selection != input.selection) typing = null
            input = new.copy(selection = afterMark(new.selection))
            if (!marked) resets++
            return
        }
        val caret = editor.change(id, text, typing, if (marked) (new.selection.end - 1).coerceAtLeast(0) else new.selection.end)
        if (caret != null) {
            typing = null
            refresh()
            activate(caret.first, caret.second)
        } else {
            refresh()
            if (marked) {
                input = new.copy(selection = afterMark(new.selection))
            } else {
                input = TextFieldValue(MARK + text, TextRange(new.selection.start + 1, new.selection.end + 1))
                resets++
            }
        }
    }

    private fun joinWithPrevious(id: Long) {
        // Unir con un párrafo que tiene una imagen dejaría el resultado sin poder editarse.
        val previous = editor.body.previous(id)
        val isList = editor.body.find(id)?.props?.numId.let { it != null && it != "0" }
        val caret = if (isList || previous == null || canEdit(previous)) editor.backspaceAtStart(id) else null
        refresh()
        activate(caret?.first ?: id, caret?.second ?: 0)
        resets++
    }

    /** Formato en el cursor o la selección, contando el estilo del párrafo. */
    val style: RunStyle
        get() {
            val para = activeId?.let { content.find(it) } ?: return RunStyle.NONE
            val direct = typing ?: para.styleAt(if (input.selection.collapsed) input.selection.min - 1 else input.selection.min)
            return doc.styles.paraRun(para.props.styleId) under direct
        }

    fun format(change: (RunStyle) -> RunStyle) {
        val id = activeId ?: return
        if (saving) return
        val from = input.selection.min - 1
        val to = input.selection.max - 1
        if (from == to) {
            typing = change(typing ?: editor.body.find(id)?.styleAt(from) ?: RunStyle.NONE)
        } else {
            editor.format(id, from, to, change)
            refresh()
        }
    }

    private val active: Para? get() = activeId?.let { content.find(it) }

    /** Tipo de lista del párrafo activo: viñetas, números o, si no está en una, null. */
    val bullets: Boolean?
        get() = active?.props?.numId?.takeIf { it != "0" }?.let(doc.numbering::isBullet)

    fun toggleList(bullet: Boolean) = onParagraph { editor.toggleList(it, bullet, doc.numbering) }

    fun indent(delta: Int) = onParagraph { editor.indent(it, delta) }

    /** "left", "center", "right" o "both". */
    val align: String
        get() = when (val align = active?.let(doc.styles::align)) {
            null, "start" -> "left"
            "end" -> "right"
            else -> align
        }

    fun align(align: String) = onParagraph { id -> editor.setParagraph(id) { it.copy(align = align) } }

    /** Los estilos de párrafo del documento o, si no los tiene, los normales de Word; null es texto normal. */
    val paragraphStyles: List<String?> = doc.styles.choices().map { it.first }

    /** Posición en [paragraphStyles] del estilo del párrafo activo. */
    val paragraphStyle: Int
        get() = paragraphStyles.indexOf(active?.props?.styleId).coerceAtLeast(0)

    fun paragraphStyle(index: Int) = onParagraph { id -> editor.setParagraph(id) { it.copy(styleId = paragraphStyles[index]) } }

    private fun onParagraph(change: (Long) -> Unit) {
        val id = activeId ?: return
        if (saving) return
        change(id)
        refresh()
    }

    val inTable: Boolean
        get() = activeId?.let(editor::tableOf) != null

    fun insertTable(rows: Int, columns: Int) = moving { editor.insertTable(it, rows, columns) }

    fun addRow(below: Boolean) = moving { editor.addRow(it, below) }

    fun deleteRow() = moving { editor.deleteRow(it); null }

    fun deleteTable() = moving { editor.deleteTable(it); null }

    /** [change] devuelve el párrafo al que pasa el cursor. */
    private fun moving(change: (Long) -> Long?) {
        val id = activeId ?: return
        if (saving) return
        val next = change(id)
        refresh()
        if (next != null) activate(next, 0) else if (editor.body.find(id) == null) activeId = null
        resets++
    }

    /** Cuántas veces se ha cambiado [find]. No toca los párrafos que no se pueden editar. */
    fun replaceAll(find: String, with: String): Int {
        if (saving) return 0
        val count = editor.replaceAll(find, with.replace('\n', ' '), allowed = ::canEdit)
        if (count > 0) {
            refresh()
            activeId?.let { activate(it, input.selection.min - 1) }
            resets++
        }
        return count
    }

    fun undo() = travel(editor::undo)

    fun redo() = travel(editor::redo)

    private fun travel(step: () -> Unit) {
        if (saving) return
        step()
        refresh()
        val para = activeId?.let(editor.body::find)
        if (para == null) activeId = null else input = fieldOf(para, TextRange(input.selection.min - 1))
        typing = null
    }

    /** Lento: fuera del hilo principal, y con [saving] activo para que nadie edite a la vez. */
    fun write(): Pair<ByteArray, DocBody> = verifiedCopy(doc, editor.body)

    /** Prepara una copia de los cambios que se puede escribir mientras se sigue editando. */
    fun draft(): (File) -> Unit {
        val body = editor.body
        return { file ->
            val (copy, same) = detached(doc, body)
            file.writeBytes(verifiedCopy(copy, same).first)
        }
    }

    override val revision: Any get() = content

    fun onSaved(body: DocBody) {
        editor.saved(body)
        recovered = false
        refresh()
    }

    private fun refresh() {
        content = WordContent(doc, editor.body)
        unsaved = editor.unsaved > 0 || recovered
        canUndo = editor.canUndo
        canRedo = editor.canRedo
    }

    private fun fieldOf(para: Para, selection: TextRange) = TextFieldValue(
        MARK + para.text,
        TextRange(selection.start.coerceIn(0, para.length) + 1, selection.end.coerceIn(0, para.length) + 1),
    )

    private fun afterMark(range: TextRange) = TextRange(range.start.coerceAtLeast(1), range.end.coerceAtLeast(1))

    companion object {
        /** Espacio de ancho cero. */
        const val MARK = "\u200B"
    }
}
