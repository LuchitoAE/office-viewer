package dev.aquino.officeviewer

import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.xlsx.CellInput
import dev.aquino.officeviewer.xlsx.CellPos
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.FormulaException
import dev.aquino.officeviewer.xlsx.InputReader
import dev.aquino.officeviewer.xlsx.NumberFormat
import dev.aquino.officeviewer.xlsx.Recalculator
import dev.aquino.officeviewer.xlsx.SheetCell
import dev.aquino.officeviewer.xlsx.Workbook
import dev.aquino.officeviewer.xlsx.XlsxReader
import dev.aquino.officeviewer.xlsx.columnName
import dev.aquino.officeviewer.xlsx.storable
import dev.aquino.officeviewer.xlsx.verifiedXlsx
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Un libro abierto y su edición. [source] es una copia temporal del archivo tal como se abrió: cada
 * guardado parte de ella y le pone todos los cambios. Vive en el ViewModel, como las de Word y PDF.
 */
class ExcelSession(
    private val original: Workbook,
    private val source: File,
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    /** Resultados que faltaban en el archivo, ya calculados. */
    private val completed: Map<CellPos, SheetCell?> = emptyMap(),
    recovered: Boolean = false,
    typed: HalfTyped? = null,
) : CopySession {
    private class Step(val before: Map<CellPos, SheetCell?>, val after: Map<CellPos, SheetCell?>)

    var workbook by mutableStateOf(original.with(completed))
        private set
    var editing by mutableStateOf(false)
        private set
    var active by mutableStateOf<CellPos?>(null)
        private set
    var input by mutableStateOf(TextFieldValue())
        private set

    /** Por qué no se puede escribir en la celda activa, o no se aceptó lo escrito. */
    @get:StringRes
    var problem by mutableStateOf<Int?>(null)
        private set

    /** La celda activa no se puede cambiar. */
    var blocked by mutableStateOf(false)
        private set

    /** Calculando: mientras tanto no se admiten más cambios. */
    var busy by mutableStateOf(false)
        private set
    override var saving by mutableStateOf(false)
    override var copy: Uri? = null

    private var undoable by mutableStateOf(emptyList<Step>())
    private var redoable by mutableStateOf(emptyList<Step>())
    private var savedAt by mutableStateOf(if (recovered) Step(emptyMap(), emptyMap()) else null)
    val canUndo get() = (undoable.isNotEmpty() || typing) && !busy
    val canRedo get() = redoable.isNotEmpty() && !busy

    private val reader = InputReader(original.locale, original.date1904)
    private var recalculator: Recalculator? = null
    private var initialText = ""

    /** Hay algo a medio escribir. */
    private val typing get() = editing && active != null && !blocked && input.text != initialText

    val halfTyped: HalfTyped? get() = if (typing) active?.let { HalfTyped(it, input.text) } else null

    override val revision: Any get() = halfTyped ?: undoable

    init {
        if (recovered) startEditing()
        if (typed != null && typed.at.sheet in original.all.indices) {
            select(typed.at)
            if (!blocked) input = TextFieldValue(typed.text, TextRange(typed.text.length))
        }
    }

    override val unsaved get() = undoable.lastOrNull() !== savedAt || typing

    fun startEditing() {
        editing = true
        workbook = workbook.withSpare(true)
    }

    fun stopEditing() = commit {
        editing = false
        select(null)
        workbook = workbook.withSpare(false)
    }

    /**
     * Toca una celda. Con una fórmula a medias, mete su nombre en ella; si no, da por bueno lo escrito
     * y pasa a editar la tocada.
     */
    fun tap(at: CellPos) {
        if (busy || saving) return
        val text = input.text
        val caret = input.selection.min
        if (active != null && !blocked && text.startsWith("=") && caret > 0 && text[caret - 1] in "=+-*/^&(,;:<>") {
            val home = active!!.sheet
            val name = workbook.all[at.sheet].name.replace("'", "''")
            val reference = (if (at.sheet == home) "" else "'$name'!") + columnName(at.column) + (at.row + 1)
            input = TextFieldValue(text.replaceRange(caret, input.selection.max, reference), TextRange(caret + reference.length))
            problem = null
        } else {
            commit { select(at) }
        }
    }

    fun onInputChange(new: TextFieldValue) {
        if (busy || saving || blocked) return
        input = new
        problem = null
    }

    /** Da por bueno lo escrito y baja a la celda siguiente. */
    fun next() = commit {
        active?.let { at ->
            val sheet = workbook.all[at.sheet]
            var row = (sheet.mergeAt(at.row, at.column)?.bottom ?: at.row) + 1
            while (row < sheet.rowCount && sheet.rowStarts[row + 1] == sheet.rowStarts[row]) row++
            if (row < sheet.rowCount) select(CellPos(at.sheet, row, at.column))
        }
    }

    fun cancelTyping() = select(active)

    private fun select(at: CellPos?) {
        val target = at?.let { pos -> workbook.all[pos.sheet].mergeAt(pos.row, pos.column)?.let { pos.copy(row = it.top, column = it.left) } ?: pos }
        active = target
        problem = target?.let(::obstacle)
        blocked = problem != null
        val cell = target?.let(workbook::cell)
        val format = target?.let { workbook.formats.getOrNull(workbook.all[it.sheet].formatAt(it.row, it.column))?.number }
        initialText = if (target == null) "" else reader.editText(cell, format)
        // Como en Excel, escribir sustituye lo que había; una fórmula se suele retocar.
        input = TextFieldValue(initialText, TextRange(if (initialText.startsWith("=")) initialText.length else 0, initialText.length))
    }

    @StringRes
    private fun obstacle(at: CellPos): Int? {
        val sheet = workbook.all[at.sheet]
        return when {
            workbook.cell(at)?.inArray == true -> R.string.cell_array
            sheet.layout.fixed.any { it.contains(at.row, at.column) } -> R.string.cell_fixed
            sheet.layout.protected && workbook.formats.getOrNull(sheet.formatAt(at.row, at.column))?.locked != false -> R.string.cell_protected
            else -> null
        }
    }

    /** Aplica lo escrito y luego hace [then]; si no se acepta, se queda en la celda y dice por qué. */
    fun commit(then: () -> Unit = {}) {
        if (busy || saving) return
        val at = active
        if (at == null || !typing) return then()
        val format = workbook.all[at.sheet].formatAt(at.row, at.column)
        val entered = try {
            reader.read(storable(input.text), workbook.formats.getOrNull(format)?.number)
        } catch (_: FormulaException) {
            problem = R.string.cell_bad_formula
            return
        }
        busy = true
        scope.launch {
            try {
                val book = workbook
                val result = withContext(worker) { apply(book, at, format, entered) }
                if (result == null) {
                    problem = R.string.cell_circular
                } else {
                    val (new, step) = result
                    workbook = new
                    undoable = undoable + step
                    redoable = emptyList()
                    initialText = input.text
                    busy = false
                    then()
                }
            } finally {
                busy = false
            }
        }
    }

    private fun apply(book: Workbook, at: CellPos, format: Int, entered: CellInput): Pair<Workbook, Step>? {
        val current = book.formats.getOrNull(format)?.number
        val needsFormat = entered.code != null && (current == null || current.isGeneral)
        val (formatted, newFormat) = if (needsFormat) book.withFormat(format, entered.code, entered.codeId) else book to format
        val look = formatted.formats.getOrNull(newFormat)
        val text = look?.number?.let { XlsxReader.shownText(entered.value, entered.formula, it) }
            ?: XlsxReader.shownText(entered.value, entered.formula, NumberFormat("General", book.locale))
        val value = entered.value.takeIf { it != "" }
        val cell = SheetCell(
            text, look?.style ?: CellStyle(), value is Double, entered.formula, value, newFormat, edited = true,
        )
        val before = book.cell(at)
        // Una celda que nunca existió no hace falta crearla vacía.
        val change = mapOf(at to cell.takeIf { value != null || entered.formula != null || before != null || newFormat != 0 })
        val changedBook = formatted.with(change)
        val engine = recalculator ?: Recalculator(book).also { recalculator = it }
        val result = engine.recalculate(changedBook, change)
        if (at in result.circular) {
            engine.sync(book, listOf(at))
            return null
        }
        return changedBook.with(result.changes) to Step(result.changes.keys.associateWith(book::cell), result.changes)
    }

    fun undo() = travel(undoable.lastOrNull()?.takeIf { !typing }) { step ->
        undoable = undoable.dropLast(1)
        redoable = redoable + step
        step.before
    }

    fun redo() = travel(redoable.lastOrNull()) { step ->
        redoable = redoable.dropLast(1)
        undoable = undoable + step
        step.after
    }

    private fun travel(step: Step?, move: (Step) -> Map<CellPos, SheetCell?>) {
        if (busy || saving) return
        // Lo que está a medio escribir es lo primero que se deshace.
        if (step == null) return cancelTyping()
        val cells = move(step)
        workbook = workbook.with(cells)
        recalculator?.sync(workbook, cells.keys)
        select(active)
    }

    private var writing: Step? = null

    /** Lento: fuera del hilo principal, y con [saving] activo para que nadie edite a la vez. */
    fun write(target: File) {
        writing = undoable.lastOrNull()
        draft()(target)
    }

    /** Prepara una copia de los cambios que se puede escribir mientras se sigue editando. */
    fun draft(): (File) -> Unit {
        val book = workbook
        val touched = undoable.flatMapTo(HashSet(completed.keys)) { it.after.keys }
        return { verifiedXlsx(source, book, touched.filterTo(HashSet()) { book.cell(it) !== original.cell(it) }, it) }
    }

    fun onSaved() {
        savedAt = writing
    }

    fun close() {
        source.delete()
    }
}
