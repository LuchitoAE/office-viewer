package dev.aquino.officeviewer

import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.xlsx.CellInput
import dev.aquino.officeviewer.xlsx.CellFormat
import dev.aquino.officeviewer.xlsx.CellPos
import dev.aquino.officeviewer.xlsx.CellRange
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.FormatChange
import dev.aquino.officeviewer.xlsx.FormulaException
import dev.aquino.officeviewer.xlsx.InputReader
import dev.aquino.officeviewer.xlsx.NumberFormat
import dev.aquino.officeviewer.xlsx.Recalculator
import dev.aquino.officeviewer.xlsx.RowsBlocked
import dev.aquino.officeviewer.xlsx.SheetCell
import dev.aquino.officeviewer.xlsx.Workbook
import dev.aquino.officeviewer.xlsx.XlsxReader
import dev.aquino.officeviewer.xlsx.afterShift
import dev.aquino.officeviewer.xlsx.columnName
import dev.aquino.officeviewer.xlsx.storable
import dev.aquino.officeviewer.xlsx.verifiedShift
import dev.aquino.officeviewer.xlsx.verifiedXlsx
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Un libro abierto y su edición. `source` es una copia temporal del archivo tal como se abrió: cada
 * guardado parte de ella y le pone todos los cambios. Insertar o borrar filas hace otra copia, con las
 * filas ya movidas, de la que se parte desde entonces. Vive en el ViewModel, como las de Word y PDF.
 */
class ExcelSession(
    original: Workbook,
    source: File,
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    /** Resultados que faltaban en el archivo, ya calculados. */
    completed: Map<CellPos, SheetCell?> = emptyMap(),
    recovered: Boolean = false,
    typed: HalfTyped? = null,
) : CopySession {
    private sealed interface Step
    private class CellStep(val before: Map<CellPos, SheetCell?>, val after: Map<CellPos, SheetCell?>) : Step

    /** Filas movidas: se pasa de un archivo a otro. */
    private class RowStep(val before: Stage, val bookBefore: Workbook, val after: Stage, val bookAfter: Workbook) : Step

    /** Un archivo del que se parte, lo que contiene y los resultados que le faltaban. */
    private class Stage(val original: Workbook, val source: File, val completed: Map<CellPos, SheetCell?>)

    private var stage = Stage(original, source, completed)
    private val files = arrayListOf(source)

    var workbook by mutableStateOf(original.with(completed))
        private set
    var editing by mutableStateOf(false)
        private set
    var active by mutableStateOf<CellPos?>(null)
        private set

    /** La esquina opuesta a [active], si hay varias celdas elegidas. */
    private var corner by mutableStateOf<CellPos?>(null)

    /** Celdas elegidas, para darles formato o mover sus filas. */
    val selection: CellRange?
        get() = active?.let { from ->
            val to = corner ?: from
            CellRange(minOf(from.row, to.row), minOf(from.column, to.column), maxOf(from.row, to.row), maxOf(from.column, to.column))
        }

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
    private var savedAt by mutableStateOf<Step?>(if (recovered) CellStep(emptyMap(), emptyMap()) else null)
    val canUndo get() = (undoable.isNotEmpty() || typing) && !busy
    val canRedo get() = redoable.isNotEmpty() && !busy

    private val reader = InputReader(original.locale, original.date1904)
    private var recalculator: Recalculator? = null
    private var initialText by mutableStateOf("") // Estado, para que el borrador se entere de lo que cambie después.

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

    /** Empieza a elegir varias celdas por [at]. */
    fun startSelection(at: CellPos) = commit { select(at) }

    /** Amplía lo elegido desde la celda activa hasta [at]. */
    fun selectTo(at: CellPos) {
        val from = active
        if (busy || saving || from == null || from.sheet != at.sheet) return
        commit { corner = at.takeIf { it != from } }
    }

    fun selectRow(sheet: Int, row: Int) = commit {
        select(CellPos(sheet, row, 0))
        corner = CellPos(sheet, row, workbook.all[sheet].usedColumns - 1)
    }

    fun selectColumn(sheet: Int, column: Int) = commit {
        select(CellPos(sheet, 0, column))
        corner = CellPos(sheet, workbook.all[sheet].usedRows - 1, column)
    }

    /** Aspecto y formato numérico de la celda activa. */
    val format: CellFormat?
        get() = active?.let { at -> workbook.formats.getOrNull(workbook.all[at.sheet].formatAt(at.row, at.column)) }

    /** Da formato a las celdas elegidas. */
    fun format(change: FormatChange) = commit {
        val from = active ?: return@commit
        val area = selection ?: return@commit
        val sheet = workbook.all[from.sheet]
        problem = when {
            sheet.layout.protected -> R.string.cell_protected
            workbook.formats.isEmpty() -> R.string.rows_failed
            else -> null
        }
        if (problem != null) return@commit
        working {
            var book = workbook
            val cells = HashMap<CellPos, SheetCell?>()
            val general = NumberFormat("General", book.locale)
            for (row in area.top..area.bottom) for (column in area.left..area.right) {
                val merge = sheet.mergeAt(row, column)
                if (merge != null && (merge.top != row || merge.left != column)) continue
                val old = sheet.cell(row, column)
                val (next, index) = book.withFormat(sheet.formatAt(row, column), change)
                book = next
                val look = book.formats[index]
                val text = XlsxReader.shownText(old?.value, old?.formula, look.number.takeIf { old?.value is Double } ?: general)
                cells[CellPos(from.sheet, row, column)] = SheetCell(
                    text, look.style, old?.isNumber == true, old?.formula, old?.value, index, old?.inArray == true, old?.edited == true,
                )
            }
            val new = book.with(cells)
            val step = CellStep(cells.keys.associateWith(workbook::cell), cells);
            {
                workbook = new
                done(step)
            }
        }
    }

    /** Inserta tantas filas como haya elegidas, encima o debajo de ellas. */
    fun insertRows(below: Boolean) = moveRows { if (below) it.bottom + 1 to it.bottom - it.top + 1 else it.top to it.bottom - it.top + 1 }

    fun deleteRows() = moveRows { it.top to it.top - it.bottom - 1 }

    private fun moveRows(change: (CellRange) -> Pair<Int, Int>) = commit {
        val from = active ?: return@commit
        val (at, count) = selection?.let(change) ?: return@commit
        val sheet = workbook.all[from.sheet]
        if (sheet.layout.protected) {
            problem = R.string.cell_protected
            return@commit
        }
        // Por debajo de lo escrito no hay nada que mover.
        if (at >= sheet.usedRows && sheet.layout.isEmptyFrom(at)) return@commit
        val before = stage
        val bookBefore = workbook
        val write = draft()
        working {
            val current = File.createTempFile("book", null, before.source.parentFile)
            val moved = File.createTempFile("book", null, before.source.parentFile)
            try {
                write(current)
                val book = XlsxReader.read(current, bookBefore.locale)
                val new = verifiedShift(current, book, from.sheet, at, count, moved)
                val results = afterShift(book, new, from.sheet, at, count)
                val after = Stage(new, moved, results)
                val bookAfter = new.with(results).withSpare(true);
                {
                    files += moved
                    done(RowStep(before, bookBefore, after, bookAfter))
                    enter(after, bookAfter)
                }
            } catch (e: Throwable) {
                moved.delete()
                throw e
            } finally {
                current.delete()
            }
        }
    }

    private fun enter(new: Stage, book: Workbook) {
        stage = new
        workbook = book
        recalculator = null
        val at = active ?: return
        val sheet = book.all[at.sheet]
        select(at.copy(row = at.row.coerceAtMost(sheet.rowCount - 1), column = at.column.coerceAtMost(sheet.columnCount - 1)))
    }

    private fun done(step: Step) {
        undoable = undoable + step
        redoable = emptyList()
    }

    /** Hace [work] fuera del hilo principal, sin admitir cambios mientras, y luego lo que devuelva. */
    private fun working(work: () -> (() -> Unit)) {
        busy = true
        scope.launch {
            try {
                val finish = withContext(worker) { work() }
                busy = false
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RowsBlocked) {
                problem = when (e.reason) {
                    RowsBlocked.Reason.TABLE -> R.string.rows_table
                    RowsBlocked.Reason.ARRAY -> R.string.rows_array
                    RowsBlocked.Reason.PIVOT -> R.string.rows_pivot
                    RowsBlocked.Reason.FULL -> R.string.rows_full
                    RowsBlocked.Reason.FORMULA -> R.string.rows_failed
                }
            } catch (e: Exception) {
                Log.w("ExcelSession", "No se pudo hacer el cambio", e)
                problem = R.string.rows_failed
            } catch (e: VirtualMachineError) {
                Log.w("ExcelSession", "Sin memoria para el cambio", e)
                problem = R.string.rows_failed
            } finally {
                busy = false
            }
        }
    }

    private fun select(at: CellPos?) {
        corner = null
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
                    done(step)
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
        val (formatted, newFormat) = if (needsFormat) book.withFormat(format, FormatChange(code = entered.code, codeId = entered.codeId)) else book to format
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
        return changedBook.with(result.changes) to CellStep(result.changes.keys.associateWith(book::cell), result.changes)
    }

    fun undo() = travel(undoable.lastOrNull()?.takeIf { !typing }) { step ->
        undoable = undoable.dropLast(1)
        redoable = redoable + step
        when (step) {
            is CellStep -> put(step.before)
            is RowStep -> enter(step.before, step.bookBefore)
        }
    }

    fun redo() = travel(redoable.lastOrNull()) { step ->
        redoable = redoable.dropLast(1)
        undoable = undoable + step
        when (step) {
            is CellStep -> put(step.after)
            is RowStep -> enter(step.after, step.bookAfter)
        }
    }

    private fun travel(step: Step?, move: (Step) -> Unit) {
        if (busy || saving) return
        // Lo que está a medio escribir es lo primero que se deshace.
        if (step == null) return cancelTyping()
        move(step)
        select(active)
    }

    private fun put(cells: Map<CellPos, SheetCell?>) {
        workbook = workbook.with(cells)
        recalculator?.sync(workbook, cells.keys)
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
        val from = stage
        val steps = undoable.takeLastWhile { it is CellStep }
        return { target ->
            val touched = steps.flatMapTo(HashSet(from.completed.keys)) { (it as CellStep).after.keys }
            verifiedXlsx(from.source, book, touched.filterTo(HashSet()) { book.cell(it) !== from.original.cell(it) }, target)
        }
    }

    fun onSaved() {
        savedAt = writing
    }

    fun close() {
        files.forEach { it.delete() }
    }
}
