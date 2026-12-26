package dev.aquino.officeviewer.xlsx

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

/** [text] es lo que muestra Excel; [formula] la fórmula de la que sale, si la hay. */
class SheetCell(val text: String, val style: CellStyle, val isNumber: Boolean = false, val formula: String? = null)

data class CellRange(val top: Int, val left: Int, val bottom: Int, val right: Int)

class Sheet(
    val name: String,
    /** Fila → columna → celda, ambas desde 0. */
    val rows: Map<Int, Map<Int, SheetCell>>,
    /** Medidas en píxeles de Excel (96 ppp); 0 es oculta. */
    private val columnWidths: Map<Int, Float>,
    private val rowHeights: Map<Int, Float>,
    private val defaultWidth: Float,
    private val defaultHeight: Float,
    val merges: List<CellRange>,
    val frozenRows: Int,
    val frozenColumns: Int,
) {
    val rowCount = maxOf((rows.keys.maxOrNull() ?: 0) + 1, merges.maxOfOrNull { it.bottom + 1 } ?: 0, frozenRows + 1)
    val columnCount = maxOf(
        (rows.values.maxOfOrNull { row -> row.keys.maxOrNull() ?: 0 } ?: 0) + 1,
        merges.maxOfOrNull { it.right + 1 } ?: 0,
        frozenColumns + 1,
    )

    /** Dónde empieza cada fila o columna; el último valor es el tamaño total. */
    val rowStarts: DoubleArray = starts(rowCount) { rowHeights[it] ?: defaultHeight }
    val columnStarts: DoubleArray = starts(columnCount) { columnWidths[it] ?: defaultWidth }

    /** Celdas tapadas por una combinada, que no se dibujan. */
    fun mergeAt(row: Int, column: Int): CellRange? =
        merges.find { row in it.top..it.bottom && column in it.left..it.right }

    private fun starts(count: Int, size: (Int) -> Float): DoubleArray {
        val out = DoubleArray(count + 1)
        for (i in 0 until count) out[i + 1] = out[i] + size(i)
        return out
    }
}

data class CellMatch(val sheet: Int, val row: Int, val column: Int)

class Workbook(val sheets: List<Sheet>) {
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
