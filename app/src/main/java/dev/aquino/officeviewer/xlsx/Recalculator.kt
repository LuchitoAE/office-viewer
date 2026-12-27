package dev.aquino.officeviewer.xlsx

/** Lo que ha cambiado en el libro y si la celda escrita acaba dependiendo de sí misma. */
class Recalculated(val changes: Map<CellPos, SheetCell?>, val circular: Set<CellPos>)

/**
 * Recalcula las fórmulas que dependen de lo que se cambia, y solo esas: el resto conserva el valor
 * que dejó Excel. Las que no sabemos calcular quedan pendientes (sin valor).
 */
class Recalculator(book: Workbook) {
    private class Node(val at: CellPos, val formula: String, val expr: Expr?, val reads: List<Area>, val known: Boolean)

    private var resolver = Resolver(book)
    private val nodes = HashMap<CellPos, Node>()
    private val byCell = HashMap<CellPos, MutableSet<Node>>()
    private val byArea = HashMap<Area, MutableSet<Node>>()

    /** Sin resultado, o con funciones como HOY o INDIRECTO: se calculan con cualquier cambio. */
    private val always = LinkedHashSet<Node>()

    init {
        book.all.forEachIndexed { index, sheet ->
            sheet.rows.forEach { (row, cells) ->
                cells.forEach { (column, cell) -> cell.formula?.let { add(CellPos(index, row, column), it, cell.value == null) } }
            }
        }
    }

    private fun add(at: CellPos, formula: String, pending: Boolean) {
        val expr = runCatching { parseFormula(formula) }.getOrNull()
        val reads = ArrayList<Area>()
        val known = expr != null && resolver.precedents(expr, at, reads)
        val node = Node(at, formula, expr, reads.distinct(), known)
        nodes[at] = node
        node.reads.forEach { area ->
            if (area.rows == 1 && area.columns == 1) byCell.getOrPut(CellPos(area.sheet, area.range.top, area.range.left)) { LinkedHashSet() } += node
            else byArea.getOrPut(area) { LinkedHashSet() } += node
        }
        if (!known || pending) always += node
    }

    private fun remove(at: CellPos) {
        val node = nodes.remove(at) ?: return
        node.reads.forEach { area ->
            if (area.rows == 1 && area.columns == 1) byCell[CellPos(area.sheet, area.range.top, area.range.left)]?.remove(node)
            else byArea[area]?.let { it.remove(node); if (it.isEmpty()) byArea.remove(area) }
        }
        always -= node
    }

    /** Pone al día las dependencias tras cambiar [cells] sin calcular nada, para deshacer. */
    fun sync(book: Workbook, cells: Collection<CellPos>) {
        cells.forEach { at ->
            val cell = book.cell(at)
            if (nodes[at]?.formula != cell?.formula) { remove(at); cell?.formula?.let { add(at, it, false) } }
            nodes[at]?.let { if (cell?.value == null) always += it else if (it.known) always -= it }
        }
    }

    /** Calcula las fórmulas que venían sin resultado. */
    fun complete(book: Workbook): Map<CellPos, SheetCell?> =
        recalculate(book, emptyMap()).changes

    private fun dependents(at: CellPos): Sequence<Node> = sequence {
        byCell[at]?.let { yieldAll(it) }
        byArea.forEach { (area, nodes) -> if (area.sheet == at.sheet && area.range.contains(at.row, at.column)) yieldAll(nodes) }
    }

    /** [book] ya lleva puestos los [changes]. */
    fun recalculate(book: Workbook, changes: Map<CellPos, SheetCell?>): Recalculated {
        sync(book, changes.keys)
        // Cuántas lecturas pendientes tiene cada fórmula afectada.
        val waiting = LinkedHashMap<CellPos, Int>()
        val queue = ArrayDeque<CellPos>()
        changes.keys.forEach { at -> if (at in nodes) waiting[at] = 0 else queue += at }
        always.forEach { waiting.getOrPut(it.at) { 0 } }
        val plain = queue.toHashSet()
        queue += waiting.keys
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            dependents(at).forEach { node ->
                if (node.at !in waiting) { waiting[node.at] = 0; queue += node.at }
                if (at !in plain) waiting[node.at] = waiting.getValue(node.at) + 1
            }
        }
        val values = HashMap<CellPos, Any?>()
        val evaluator = Evaluator(book, resolver) { at ->
            if (at in waiting) values[at] ?: throw NotCalculable("Depende de otra pendiente")
            else book.cell(at)?.let { it.value ?: if (it.formula != null) throw NotCalculable("Sin resultado") else null }
        }
        val out = HashMap(changes)
        val ready = ArrayDeque(waiting.filterValues { it == 0 }.keys)
        val done = HashSet<CellPos>()
        fun finish(at: CellPos, value: Any?) {
            values[at] = value
            val old = book.cell(at) ?: return
            if (value != old.value) out[at] = old.recalculated(value, book)
        }
        while (ready.isNotEmpty()) {
            val at = ready.removeFirst()
            done += at
            val node = nodes.getValue(at)
            val value = try {
                if (node.expr == null || book.cell(at)?.inArray == true) null else evaluator.evaluate(node.expr, at)
            } catch (_: NotCalculable) {
                null
            }
            finish(at, value)
            dependents(at).forEach { dependent ->
                val left = waiting.getValue(dependent.at) - 1
                waiting[dependent.at] = left
                if (left == 0) ready += dependent.at
            }
        }
        val circular = waiting.keys - done
        circular.forEach { finish(it, null) }
        out.forEach { (at, cell) -> nodes[at]?.let { if (cell?.value == null) always += it else if (it.known) always -= it } }
        return Recalculated(out, circular)
    }

    private fun SheetCell.recalculated(value: Any?, book: Workbook): SheetCell {
        val number = book.formats.getOrNull(format)?.number ?: NumberFormat("General", book.locale)
        return SheetCell(XlsxReader.shownText(value, formula, number), style, value is Double, formula, value, format, inArray, edited)
    }
}
