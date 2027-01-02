package dev.aquino.officeviewer.xlsx

import java.util.Locale

data class CellStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    /** RGB sin alfa; null es el color normal. */
    val color: Int? = null,
    val fill: Int? = null,
    val align: Align? = null,
    val vertical: Align = Align.END,
    val wrap: Boolean = false,
    /** Puntos. */
    val size: Float = 11f,
    val bordered: Boolean = false,
) {
    enum class Align { START, CENTER, END }
}

/**
 * [text] es lo que muestra Excel; [formula] la fórmula de la que sale, si la hay. [value] es un número,
 * texto, booleano o [CellError]; null con fórmula significa que falta calcularla.
 */
class SheetCell(
    val text: String,
    val style: CellStyle,
    val isNumber: Boolean = false,
    val formula: String? = null,
    val value: Any? = null,
    /** Posición en `Workbook.formats`. */
    val format: Int = 0,
    /** Forma parte de una fórmula matricial, que solo se puede cambiar entera. */
    val inArray: Boolean = false,
    /** Escrita aquí, no solo recalculada. */
    val edited: Boolean = false,
)

data class CellRange(val top: Int, val left: Int, val bottom: Int, val right: Int) {
    fun contains(row: Int, column: Int) = row in top..bottom && column in left..right
}

/** Aspecto y formato numérico de una celda. */
class CellFormat(val style: CellStyle, val number: NumberFormat, val locked: Boolean = true)

class Table(val name: String, val range: CellRange, val headerRows: Int, val totalRows: Int, val columns: List<String>)

/** Formatos de las celdas vacías, que no se guardan como celdas para no ocupar memoria. */
class BlankFormats(
    /** fila (20 bits), columna (14) y formato (20), en orden. */
    private val cells: LongArray = LongArray(0),
    private val rows: Map<Int, Int> = emptyMap(),
    private val columns: Map<Int, Int> = emptyMap(),
) {
    fun at(row: Int, column: Int): Int {
        val key = key(row, column, 0)
        val found = cells.binarySearch(key).let { if (it >= 0) it else -it - 1 }
        cells.getOrNull(found)?.takeIf { it shr 20 == key shr 20 }?.let { return (it and 0xFFFFF).toInt() }
        return rows[row] ?: columns[column] ?: 0
    }

    companion object {
        fun key(row: Int, column: Int, format: Int) = (row.toLong() shl 34) or (column.toLong() shl 20) or format.toLong()
    }
}

/** Lo que no cambia al editar celdas. Medidas en píxeles de Excel (96 ppp); 0 es oculta. */
class SheetLayout(
    val columnWidths: Map<Int, Float> = emptyMap(),
    val rowHeights: Map<Int, Float> = emptyMap(),
    val defaultWidth: Float = 64f,
    val defaultHeight: Float = 20f,
    val merges: List<CellRange> = emptyList(),
    val frozenRows: Int = 0,
    val frozenColumns: Int = 0,
    val blanks: BlankFormats = BlankFormats(),
    val tables: List<Table> = emptyList(),
    /** Cabeceras de tabla y tablas dinámicas: cambiarlas por separado daña el archivo. */
    val fixed: List<CellRange> = emptyList(),
    val protected: Boolean = false,
    val pivots: List<CellRange> = emptyList(),
    /** Zonas que ocupan las fórmulas matriciales. */
    val arrays: List<CellRange> = emptyList(),
) {
    fun isEmptyFrom(row: Int) = rowHeights.keys.none { it >= row } && (tables.map { it.range } + pivots).none { it.bottom >= row }
}

class Sheet(
    val name: String,
    /** Fila → columna → celda, ambas desde 0. */
    val rows: Map<Int, Map<Int, SheetCell>>,
    val layout: SheetLayout,
    val hidden: Boolean = false,
    /** Dónde está dentro del archivo. */
    val path: String = "",
    /** Filas y columnas vacías que se ofrecen para escribir al final. */
    private val spare: Boolean = false,
    previous: Sheet? = null,
) {
    val merges get() = layout.merges
    val frozenRows get() = layout.frozenRows
    val frozenColumns get() = layout.frozenColumns

    /** Filas y columnas hasta la última con algo. */
    val usedRows = maxOf((rows.keys.maxOrNull() ?: 0) + 1, merges.maxOfOrNull { it.bottom + 1 } ?: 0, frozenRows + 1)
    val usedColumns = maxOf(
        (rows.values.maxOfOrNull { row -> row.keys.maxOrNull() ?: 0 } ?: 0) + 1,
        merges.maxOfOrNull { it.right + 1 } ?: 0,
        frozenColumns + 1,
    )
    val rowCount = (usedRows + if (spare) 30 else 0).coerceAtMost(MAX_ROW + 1)
    val columnCount = (usedColumns + if (spare) 10 else 0).coerceAtMost(MAX_COLUMN + 1)

    /** Dónde empieza cada fila o columna; el último valor es el tamaño total. */
    val rowStarts: DoubleArray = previous?.rowStarts?.takeIf { it.size == rowCount + 1 }
        ?: starts(rowCount) { layout.rowHeights[it] ?: layout.defaultHeight }
    val columnStarts: DoubleArray = previous?.columnStarts?.takeIf { it.size == columnCount + 1 }
        ?: starts(columnCount) { layout.columnWidths[it] ?: layout.defaultWidth }

    fun cell(row: Int, column: Int): SheetCell? = rows[row]?.get(column)

    fun formatAt(row: Int, column: Int): Int = cell(row, column)?.format ?: layout.blanks.at(row, column)

    /** Celdas tapadas por una combinada, que no se dibujan. */
    fun mergeAt(row: Int, column: Int): CellRange? = merges.find { it.contains(row, column) }

    fun withSpare(spare: Boolean) = if (spare == this.spare) this else Sheet(name, rows, layout, hidden, path, spare)

    /** Null quita la celda. */
    fun with(changes: Map<CellPos, SheetCell?>): Sheet {
        val all = HashMap(rows)
        changes.entries.groupBy { it.key.row }.forEach { (row, cells) ->
            val copy = HashMap(all[row].orEmpty())
            cells.forEach { (at, cell) -> if (cell == null) copy.remove(at.column) else copy[at.column] = cell }
            if (copy.isEmpty()) all.remove(row) else all[row] = copy
        }
        return Sheet(name, all, layout, hidden, path, spare, previous = this)
    }

    private fun starts(count: Int, size: (Int) -> Float): DoubleArray {
        val out = DoubleArray(count + 1)
        for (i in 0 until count) out[i + 1] = out[i] + size(i)
        return out
    }
}

data class CellMatch(val sheet: Int, val row: Int, val column: Int)

class Workbook(
    /** También las hojas ocultas, que pueden alimentar fórmulas. */
    val all: List<Sheet>,
    val formats: List<CellFormat> = emptyList(),
    val added: List<AddedFormat> = emptyList(),
    /** Nombre en mayúsculas → fórmula. Los propios de una hoja llevan delante su posición y `!`. */
    val names: Map<String, String> = emptyMap(),
    val locale: Locale = Locale.getDefault(),
    val date1904: Boolean = false,
) {
    val sheets = all.filter { !it.hidden }

    /** Alguna fórmula viene sin resultado. */
    val hasPending get() = all.any { sheet -> sheet.rows.values.any { row -> row.values.any { it.formula != null && it.value == null } } }

    fun cell(at: CellPos) = all[at.sheet].cell(at.row, at.column)

    fun with(changes: Map<CellPos, SheetCell?>): Workbook {
        val bySheet = changes.entries.groupBy { it.key.sheet }
        return copy(all.mapIndexed { i, sheet -> bySheet[i]?.let { cells -> sheet.with(cells.associate { it.key to it.value }) } ?: sheet })
    }

    fun withSpare(spare: Boolean) = copy(all.map { it.withSpare(spare) })

    /** El formato [base] con [change], y el libro que lo contiene. */
    fun withFormat(base: Int, change: FormatChange): Pair<Workbook, Int> {
        val original = formats.size - added.size
        val previous = added.getOrNull(base - original)
        val wanted = if (previous == null) AddedFormat(base, change) else AddedFormat(previous.base, previous.change then change)
        added.indexOf(wanted).takeIf { it >= 0 }?.let { return this to original + it }
        val from = formats.getOrNull(base) ?: CellFormat(CellStyle(), NumberFormat("General", locale))
        val new = CellFormat(change.on(from.style), change.code?.let { NumberFormat(it, locale, date1904) } ?: from.number, from.locked)
        return Workbook(all, formats + new, added + wanted, names, locale, date1904) to formats.size
    }

    private fun copy(all: List<Sheet>) = Workbook(all, formats, added, names, locale, date1904)

    fun find(query: String): List<CellMatch> {
        val wanted = query.trim()
        if (wanted.isEmpty()) return emptyList()
        return sheets.flatMapIndexed { index, sheet ->
            sheet.rows.entries.sortedBy { it.key }.flatMap { (row, cells) ->
                cells.entries.sortedBy { it.key }
                    .filter { it.value.text.contains(wanted, ignoreCase = true) }
                    .map { CellMatch(index, row, it.key) }
            }
        }
    }
}

/** 0 → A, 26 → AA. */
fun columnName(index: Int): String {
    var n = index + 1
    val out = StringBuilder()
    while (n > 0) {
        out.append('A' + (n - 1) % 26)
        n = (n - 1) / 26
    }
    return out.reverse().toString()
}
