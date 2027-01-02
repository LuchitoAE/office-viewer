package dev.aquino.officeviewer.xlsx

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** No se pueden mover las filas sin estropear algo del libro. */
class RowsBlocked(val reason: Reason) : Exception(reason.name) {
    enum class Reason { TABLE, ARRAY, PIVOT, FULL, FORMULA }
}

/** Inserta [count] filas delante de la fila [at] de una hoja o, si es negativo, borra las que empiezan en ella. */
class RowShift(val sheet: String, val at: Int, val count: Int) {
    private val after = at - minOf(count, 0)

    /** Dónde queda la fila [row]; null si se borra. */
    fun move(row: Int): Int? = when {
        row < at -> row
        row >= after -> minOf(row + count, MAX_ROW)
        else -> null
    }

    /** Como [move], pero lo que se borra pasa a la fila que ocupa su sitio. */
    fun near(row: Int): Int = move(row) ?: at

    fun move(range: CellRange): CellRange? {
        // Una columna entera lo sigue siendo.
        if (range.top == 0 && range.bottom == MAX_ROW) return range
        val top = move(range.top) ?: at
        val bottom = if (range.bottom == MAX_ROW) MAX_ROW else move(range.bottom) ?: (at - 1)
        return if (bottom < top) null else range.copy(top = top, bottom = bottom)
    }

    private fun isTarget(name: String?, own: String?) = (name ?: own).equals(sheet, ignoreCase = true)

    /** La fórmula, que está en la hoja [own], con sus referencias al día. */
    fun formula(text: String, own: String?): String = mapReferences(text) { prefix, name, rows ->
        if (!isTarget(name, own)) return@mapReferences null
        val range = move(CellRange(rows.first, 0, rows.last, 0)) ?: return@mapReferences prefix + "#REF!"
        range.top..range.bottom
    }

    fun touches(text: String, own: String?): Boolean {
        var found = false
        mapReferences(text) { _, name, _ -> if (isTarget(name, own)) found = true; null }
        return found
    }
}

/** "B2", "A1:C3", "3:5" o "A:C", con las filas movidas; null si no queda nada. */
private fun RowShift.reference(text: String): String? {
    val clean = text.replace("$", "")
    val range = XlsxReader.parseRange(clean) ?: return text
    val moved = move(range) ?: return null
    fun cell(row: Int, column: Int) = columnName(column) + (row + 1)
    return if (':' in clean) "${cell(moved.top, moved.left)}:${cell(moved.bottom, moved.right)}" else cell(moved.top, moved.left)
}

/** Varias zonas separadas por espacios. */
private fun RowShift.areas(text: String): String? =
    text.split(' ').filter { it.isNotEmpty() }.mapNotNull { reference(it) }.joinToString(" ").ifEmpty { null }

/** Lo que bajan las fórmulas de una regla, relativas a su primera celda, si esa celda se borra. */
private fun RowShift.lead(areas: String): Int {
    val tops = areas.split(' ').mapNotNull { XlsxReader.parseRange(it.replace("$", "")) }
    val first = tops.firstOrNull() ?: return 0
    if (move(first.top) != null || count > 0) return 0
    return tops.mapNotNull { area -> (area.top..area.bottom).firstOrNull { move(it) != null } }.minOrNull()?.let { it - first.top } ?: 0
}

/**
 * Copia el libro [source] con las filas movidas. Como los cambios de celda, trabaja sobre el texto de
 * cada parte; además de las celdas pone al día todo lo que apunta a ellas.
 */
fun shiftRows(source: File, book: Workbook, sheet: Int, at: Int, count: Int, target: File) {
    val shift = RowShift(book.all[sheet].name, at, count)
    checkAllowed(book.all[sheet], at, count)
    try {
        ZipFile(source).use { zip -> RowShifter(zip, book, sheet, shift).write(target) }
    } catch (_: FormulaException) {
        throw RowsBlocked(RowsBlocked.Reason.FORMULA)
    }
}

private fun checkAllowed(sheet: Sheet, at: Int, count: Int) {
    fun stop(reason: RowsBlocked.Reason): Nothing = throw RowsBlocked(reason)
    val rows = at until at - minOf(count, 0)
    sheet.layout.tables.forEach { table ->
        val first = table.range.top + table.headerRows
        val last = table.range.bottom - table.totalRows
        if (count > 0) {
            if (at in table.range.top + 1 until first) stop(RowsBlocked.Reason.TABLE)
        } else if (rows.first > table.range.top || rows.last < table.range.bottom) {
            // Una tabla no puede quedarse sin cabecera, sin totales ni sin ninguna fila.
            val inside = rows.first <= table.range.bottom && rows.last >= table.range.top
            if (inside && (rows.first < first || rows.last > last || rows.first == first && rows.last == last)) stop(RowsBlocked.Reason.TABLE)
        } else stop(RowsBlocked.Reason.TABLE)
    }
    sheet.layout.pivots.forEach {
        if (if (count > 0) at in it.top + 1..it.bottom else rows.first <= it.bottom && rows.last >= it.top) stop(RowsBlocked.Reason.PIVOT)
    }
    sheet.layout.arrays.forEach {
        val cut = if (count > 0) at in it.top + 1..it.bottom
        else rows.first <= it.bottom && rows.last >= it.top && !(rows.first <= it.top && rows.last >= it.bottom)
        if (cut) stop(RowsBlocked.Reason.ARRAY)
    }
    val last = maxOf(sheet.rows.keys.maxOrNull() ?: 0, sheet.merges.maxOfOrNull { it.bottom } ?: 0)
    if (last + count > MAX_ROW) stop(RowsBlocked.Reason.FULL)
}

private class RowShifter(private val zip: ZipFile, private val book: Workbook, sheet: Int, private val shift: RowShift) {
    private val reader = XlsxReader(zip, book.locale)
    private val path = book.all[sheet].path
    private val sheets = book.all.associate { it.path to it.name }

    /** Dibujos, comentarios, tablas… de la hoja que cambia, con su tipo. */
    private val own = reader.related(path)

    /** La hoja de cada tabla del libro. */
    private val owners = book.all.flatMap { one -> reader.related(one.path).keys.map { it to one.name } }.toMap()

    fun write(target: File) {
        val main = reader.mainPart()
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            zip.entries().asSequence().filter { !it.isDirectory }.forEach { entry ->
                out.putNextEntry(ZipEntry(entry.name))
                zip.getInputStream(entry).use { input ->
                    val name = entry.name
                    val edit: ((String) -> String)? = when {
                        name in sheets -> { xml -> SheetShifter(xml, shift, sheets.getValue(name), name == path).edit() }
                        name == main -> { xml -> formulas(xml, setOf("definedName"), null) }
                        name.endsWith(".xml") && "/charts/" in name -> { xml -> formulas(xml, setOf("f"), null) }
                        "/pivotCache/" in name && "Definition" in name && name.endsWith(".xml") -> ::pivotSource
                        "/tables/" in name && name.endsWith(".xml") -> { xml -> table(xml, owners[name], name in own) }
                        else -> when (own[name]) {
                            "drawing" -> ::drawing
                            "vmlDrawing" -> ::legacyDrawing
                            "comments", "threadedComment" -> ::comments
                            "pivotTable" -> { xml -> attributes(xml, mapOf("location" to "ref")) }
                            "ctrlProp" -> { xml -> controls(xml) }
                            else -> null
                        }
                    }
                    if (edit == null) input.copyTo(out) else out.write(edit(decode(input.readBytes())).toByteArray())
                }
                out.closeEntry()
            }
        }
    }

    private fun formulas(xml: String, names: Set<String>, sheet: String?) =
        rewrite(xml) { tag -> if (tag.local in names) formulaElement(xml, tag, shift, sheet) else null }

    private fun attributes(xml: String, wanted: Map<String, String>) = rewrite(xml) { tag ->
        wanted[tag.local]?.let { key -> tag.attribute(key)?.let { old -> shift.reference(old)?.let { Edit(withAttribute(tag.text, key, it), tag.end) } } }
    }

    private fun pivotSource(xml: String) = rewrite(xml) { tag ->
        if (tag.local != "worksheetSource" || !unescape(tag.attribute("sheet").orEmpty()).equals(shift.sheet, ignoreCase = true)) null
        else tag.attribute("ref")?.let { old -> shift.reference(old)?.let { Edit(withAttribute(tag.text, "ref", it), tag.end) } }
    }

    private fun controls(xml: String) = rewrite(xml) { tag ->
        var text = tag.text
        listOf("fmlaLink", "fmlaRange").forEach { key ->
            tag.attribute(key)?.let { text = withAttribute(text, key, escape(shift.formula(unescape(it), shift.sheet), true)) }
        }
        Edit(text, tag.end).takeIf { text != tag.text }
    }

    private fun table(xml: String, owner: String?, mine: Boolean) = rewrite(xml) { tag ->
        when (tag.local) {
            "calculatedColumnFormula", "totalsRowFormula" -> formulaElement(xml, tag, shift, owner)
            "table", "autoFilter", "sortState", "sortCondition" ->
                if (!mine) null else tag.attribute("ref")?.let { old ->
                    shift.reference(old)?.let { Edit(withAttribute(tag.text, "ref", it), tag.end) } ?: Edit("", elementEnd(xml, tag))
                }
            else -> null
        }
    }

    private fun comments(xml: String) = rewrite(xml) { tag ->
        if (tag.local != "comment" && tag.local != "threadedComment") return@rewrite null
        val old = tag.attribute("ref") ?: return@rewrite null
        shift.reference(old)?.let { Edit(withAttribute(tag.text, "ref", it), tag.end) } ?: Edit("", elementEnd(xml, tag))
    }

    private fun drawing(xml: String): String = shiftAnchors(xml, shift)

    /** Las cajas de los comentarios y los botones antiguos, en VML. */
    private fun legacyDrawing(xml: String) = rewrite(xml) { tag ->
        if (tag.local != "shape") return@rewrite null
        val end = elementEnd(xml, tag)
        val shape = xml.substring(tag.start, end)
        val row = find(shape, "Row")?.let { shape.substring(it.end, shape.indexOf('<', it.end)).trim().toIntOrNull() }
        if (row != null && shift.move(row) == null) return@rewrite Edit("", end)
        Edit(
            rewrite(shape) { part ->
                fun content(change: (String) -> String): Edit {
                    val stop = shape.indexOf('<', part.end)
                    return Edit(part.text + change(shape.substring(part.end, stop)), stop)
                }
                when {
                    part.empty -> null
                    part.local == "Row" && row != null -> content { shift.near(row).toString() }
                    part.local == "Anchor" -> content { text ->
                        val numbers = text.split(',').map { it.trim().toIntOrNull() ?: return@content text }.toMutableList()
                        if (numbers.size != 8) return@content text
                        val moved = shift.near(numbers[2]) - numbers[2]
                        numbers[2] += moved
                        numbers[6] += moved
                        numbers.joinToString(", ")
                    }
                    part.local == "FmlaLink" || part.local == "FmlaRange" -> content { escape(shift.formula(unescape(it), shift.sheet)) }
                    else -> null
                }
            },
            end,
        )
    }
}

/** [text] sustituye a lo que va desde la etiqueta hasta [end]. */
internal class Edit(val text: String, val end: Int)

/** Recorre las etiquetas de apertura de [xml] y cambia las que diga [change]. */
internal inline fun rewrite(xml: String, change: (Tag) -> Edit?): String {
    val out = StringBuilder(xml.length + 1024)
    var copied = 0
    var at = 0
    while (true) {
        val tag = nextTag(xml, at) ?: break
        at = tag.end
        if (tag.closing) continue
        val edit = change(tag) ?: continue
        out.append(xml, copied, tag.start).append(edit.text)
        copied = edit.end
        at = edit.end
    }
    return out.append(xml, copied, xml.length).toString()
}

private fun formulaElement(xml: String, tag: Tag, shift: RowShift, sheet: String?, lead: Int = 0): Edit? {
    if (tag.empty) return null
    val end = xml.indexOf("</", tag.end)
    val old = unescape(xml.substring(tag.end, end))
    if (old.isBlank()) return null
    val new = shift.formula(if (lead == 0) old else shiftFormula(old, lead, 0), sheet)
    return if (new == old) null else Edit(tag.text + escape(new), end)
}

private fun shiftAnchors(xml: String, shift: RowShift): String = rewrite(xml) { tag ->
    if (tag.local != "twoCellAnchor" && tag.local != "oneCellAnchor" && tag.local != "anchor") return@rewrite null
    val mode = tag.attribute("editAs") ?: when {
        tag.attribute("moveWithCells") == null -> "twoCell"
        tag.attribute("sizeWithCells") in listOf("1", "true") -> "twoCell"
        else -> "oneCell"
    }
    if (mode == "absolute") return@rewrite null
    var moved = 0
    var ending = false
    val end = elementEnd(xml, tag)
    val anchor = xml.substring(tag.start, end)
    var done = 0
    Edit(
        rewrite(anchor) { part ->
            if (part.local == "to") ending = true
            // Solo los dos extremos: dentro puede haber dibujos con sus propias filas.
            if (part.local != "row" || part.empty || done == 2) return@rewrite null
            done++
            val stop = anchor.indexOf('<', part.end)
            val row = anchor.substring(part.end, stop).trim().toIntOrNull() ?: return@rewrite null
            val new = if (ending && mode == "oneCell") row + moved else shift.near(row)
            if (!ending) moved = new - row
            Edit(part.text + new, stop)
        },
        end,
    )
}

private class SheetShifter(private val xml: String, private val shift: RowShift, private val sheet: String, private val mine: Boolean) {
    /** Primera celda y fórmula de cada grupo de fórmulas repetidas; se escriben todas enteras. */
    private val shared = HashMap<String, Triple<Int, Int, String>>()

    fun edit(): String {
        val data = find(xml, "sheetData") ?: return xml
        val end = elementEnd(xml, data)
        val head = xml.substring(0, data.start)
        val tail = xml.substring(end)
        return (if (mine) around(head) else head) + cells(data) + around(tail)
    }

    private fun cells(data: Tag): String {
        if (data.empty) return data.text
        val out = StringBuilder(xml.length + 1024).append(data.text)
        var at = data.end
        var row = -1
        var inserted = !mine || shift.count < 0
        /** Aspecto de la fila de encima, para las nuevas. */
        var above = ""
        fun insert() {
            if (inserted) return
            inserted = true
            if (above.isNotEmpty()) repeat(shift.count) { out.append(above.replace(ROW_MARK, "${shift.at + it + 1}")) }
        }
        while (true) {
            val tag = nextTag(xml, at) ?: error("XML cortado")
            if (tag.closing) break
            val end = elementEnd(xml, tag)
            at = end
            if (tag.local != "row") { out.append(xml, tag.start, end); continue }
            row = tag.attribute("r")?.toIntOrNull()?.minus(1) ?: (row + 1)
            if (row >= shift.at) insert()
            val to = if (mine) shift.move(row) else row
            val from = out.length
            row(tag, row, to, if (to == null) StringBuilder() else out)
            if (!inserted && row == shift.at - 1) above = blankRow(out.substring(from))
        }
        insert()
        return out.append("</${data.name}>").toString()
    }

    private fun row(tag: Tag, row: Int, to: Int?, out: StringBuilder) {
        out.append(withAttribute(tag.text, "r", "${(to ?: 0) + 1}"))
        if (tag.empty) return
        var at = tag.end
        var column = -1
        while (true) {
            val cell = nextTag(xml, at) ?: error("XML cortado")
            if (cell.closing) break
            val end = elementEnd(xml, cell)
            at = end
            if (cell.local != "c") { out.append(xml, cell.start, end); continue }
            column = cell.attribute("r")?.let(XlsxReader::parseReference)?.second ?: (column + 1)
            out.append(withAttribute(cell.text, "r", columnName(column) + ((to ?: 0) + 1)))
            if (cell.empty) continue
            val formula = nextTag(xml, cell.end)?.takeIf { it.local == "f" && !it.closing }
            if (formula == null) out.append(xml, cell.end, end)
            else {
                val stop = elementEnd(xml, formula)
                out.append(formula(formula, row, column)).append(xml, stop, end)
            }
        }
        out.append("</${tag.name}>")
    }

    private fun formula(tag: Tag, row: Int, column: Int): String {
        val text = if (tag.empty) "" else unescape(xml.substring(tag.end, xml.indexOf("</", tag.end)))
        val index = tag.attribute("si")
        if (tag.attribute("t") == "shared" && index != null) {
            if (text.isNotEmpty()) shared[index] = Triple(row, column, text)
            val (fromRow, fromColumn, master) = shared[index] ?: throw FormulaException("Falta la fórmula repetida")
            val own = if (text.isNotEmpty()) text else shiftFormula(master, row - fromRow, column - fromColumn)
            return "<${tag.name}>${escape(shift.formula(own, sheet))}</${tag.name}>"
        }
        var open = tag.text
        if (mine) tag.attribute("ref")?.let { old -> open = withAttribute(open, "ref", shift.reference(old) ?: old) }
        // Tablas de datos: sus celdas de entrada.
        if (mine) listOf("r1", "r2").forEach { key -> tag.attribute(key)?.let { old -> open = withAttribute(open, key, shift.reference(old) ?: "A1") } }
        if (text.isEmpty()) return open + if (tag.empty) "" else "</${tag.name}>"
        return open + escape(shift.formula(text, sheet)) + "</${tag.name}>"
    }

    /** La fila [row] sin contenido, con [ROW_MARK] donde va su número; vacía si no tiene nada especial. */
    private fun blankRow(row: String): String {
        val tag = nextTag(row, 0)!!
        val out = StringBuilder(withoutAttribute(withAttribute(tag.text, "r", ROW_MARK), "hidden").removeSuffix("/>").removeSuffix(">")).append('>')
        var styled = false
        children(row, tag).forEach { part ->
            val cell = nextTag(part, 0)!!
            val style = cell.attribute("s")?.takeIf { cell.local == "c" && it != "0" } ?: return@forEach
            val column = XlsxReader.parseReference(cell.attribute("r")!!)!!.second
            styled = true
            out.append("<${cell.name} r=\"${columnName(column)}$ROW_MARK\" s=\"$style\"/>")
        }
        if (!styled && listOf("ht", "s").all { tag.attribute(it) == null }) return ""
        return out.append("</${tag.name}>").toString()
    }

    /** Lo que va delante o detrás de las celdas. */
    private fun around(part: String): String {
        val edited = rewrite(part) { tag ->
            fun drop() = Edit("", elementEnd(part, tag))
            fun keep(key: String, value: String?) = if (value == null) drop() else Edit(withAttribute(tag.text, key, value), tag.end)
            when (tag.local) {
                "dimension" -> tag.attribute("ref")?.let { keep("ref", shift.reference(it) ?: "A1") }
                "mergeCell" -> if (!mine) null else tag.attribute("ref")?.let { old ->
                    keep("ref", shift.reference(old)?.takeIf { new -> new.substringBefore(':') != new.substringAfter(':') })
                }
                "autoFilter", "sortState", "sortCondition", "hyperlink" -> {
                    var text = tag.text
                    if (mine) tag.attribute("ref")?.let { old -> text = withAttribute(text, "ref", shift.reference(old) ?: return@rewrite drop()) }
                    tag.attribute("location")?.let { old ->
                        // Puede ser un nombre o una dirección que no entendemos: se queda igual.
                        runCatching { shift.formula(unescape(old), sheet) }.getOrNull()?.let { text = withAttribute(text, "location", escape(it, true)) }
                    }
                    Edit(text, tag.end).takeIf { text != tag.text }
                }
                "sheetView" -> if (!mine) null else tag.attribute("topLeftCell")?.let { keep("topLeftCell", nearCell(it)) }
                "pane" -> if (!mine) null else {
                    var text = tag.text
                    tag.attribute("topLeftCell")?.let { text = withAttribute(text, "topLeftCell", nearCell(it)) }
                    val frozen = tag.attribute("ySplit")?.toDoubleOrNull()?.toInt() ?: 0
                    if (tag.attribute("state")?.startsWith("frozen") == true && shift.at < frozen) {
                        text = withAttribute(text, "ySplit", "${maxOf(1, if (shift.count > 0) frozen + shift.count else shift.near(frozen))}")
                    }
                    Edit(text, tag.end)
                }
                "selection" -> if (!mine) null else Edit(withoutAttribute(withoutAttribute(tag.text, "activeCell"), "sqref"), tag.end)
                "brk" -> if (!mine || !inRowBreaks(part, tag)) null else tag.attribute("id")?.toIntOrNull()?.let { keep("id", shift.move(it)?.toString()) }
                "protectedRange", "ignoredError" -> if (!mine) null else tag.attribute("sqref")?.let { keep("sqref", shift.areas(it)) }
                "conditionalFormatting", "dataValidation" -> rule(part, tag)
                "twoCellAnchor", "oneCellAnchor", "anchor" -> if (!mine) null else {
                    val end = elementEnd(part, tag)
                    Edit(shiftAnchors(part.substring(tag.start, end), shift), end)
                }
                // Minigráficos: sus datos y la celda donde están.
                "sparkline" -> {
                    val end = elementEnd(part, tag)
                    Edit(rewrite(part.substring(tag.start, end)) { extra(part.substring(tag.start, end), it, 0) }, end)
                }
                else -> null
            }
        }
        return if (mine) tidy(edited) else edited
    }

    /** Formato condicional o validación: la zona a la que se aplica y sus fórmulas, relativas a su primera celda. */
    private fun rule(part: String, tag: Tag): Edit {
        val end = elementEnd(part, tag)
        val text = part.substring(tag.start, end)
        val inside = find(text, "sqref")
        val areas = tag.attribute("sqref") ?: inside?.let { text.substring(it.end, text.indexOf('<', it.end)) }.orEmpty()
        val lead = if (mine) shift.lead(areas) else 0
        if (mine && shift.areas(areas) == null && inside == null) return Edit("", end)
        return Edit(
            rewrite(text) { piece ->
                when {
                    piece.start == 0 -> tag.attribute("sqref")?.takeIf { mine }?.let { Edit(withAttribute(piece.text, "sqref", shift.areas(it)!!), piece.end) }
                    piece.local == "formula" || piece.local == "formula1" || piece.local == "formula2" ->
                        // En los formatos nuevos la fórmula va dentro, en otra etiqueta.
                        if (nextTag(text, piece.end)?.closing == false) null else formulaElement(text, piece, shift, sheet, lead)
                    else -> extra(text, piece, lead)
                }
            },
            end,
        )
    }

    private fun extra(text: String, piece: Tag, lead: Int): Edit? = when {
        piece.empty -> null
        piece.local == "f" -> formulaElement(text, piece, shift, sheet, lead)
        piece.local == "sqref" && mine -> {
            val stop = text.indexOf('<', piece.end)
            val old = text.substring(piece.end, stop)
            // Sin sitio propio, se queda en la celda que ocupa el suyo: quitarlo exigiría rehacer la lista.
            Edit(piece.text + (shift.areas(old) ?: nearCell(old.substringBefore(' ').substringBefore(':'))), stop)
        }
        else -> null
    }

    private fun nearCell(cell: String): String =
        XlsxReader.parseReference(cell.replace("$", ""))?.let { (row, column) -> columnName(column) + (shift.near(row) + 1) } ?: cell

    private fun inRowBreaks(part: String, tag: Tag) = part.lastIndexOf("rowBreaks", tag.start) > part.lastIndexOf("colBreaks", tag.start)

    /** Las listas que se han quedado vacías no son válidas, y las demás dicen cuántos elementos tienen. */
    private fun tidy(part: String): String = rewrite(part) { tag ->
        if (tag.local !in COUNTED) return@rewrite null
        val items = children(part, tag)
        when {
            items.isEmpty() -> Edit("", elementEnd(part, tag))
            tag.attribute("count") == null -> null
            else -> Edit(withAttribute(tag.text, "count", "${items.size}").let { if (tag.attribute("manualBreakCount") == null) it else withoutAttribute(it, "manualBreakCount") }, tag.end)
        }
    }

    private companion object {
        const val ROW_MARK = "\u0001"
        val COUNTED = setOf("mergeCells", "hyperlinks", "dataValidations", "rowBreaks", "protectedRanges", "ignoredErrors")
    }
}

/** Lee el libro con las filas movidas y comprueba que cada celda está donde debe, con su contenido y su fórmula. */
fun verifiedShift(source: File, book: Workbook, sheet: Int, at: Int, count: Int, target: File): Workbook {
    shiftRows(source, book, sheet, at, count, target)
    val shift = RowShift(book.all[sheet].name, at, count)
    val new = XlsxReader.read(target, book.locale)
    check(new.all.size == book.all.size) { "Faltan hojas" }
    book.all.zip(new.all).forEachIndexed { index, (before, after) ->
        var kept = 0
        before.rows.forEach { (row, cells) ->
            val to = (if (index == sheet) shift.move(row) else row) ?: return@forEach
            cells.forEach { (column, cell) ->
                kept++
                val other = after.cell(to, column)
                check(other != null && cell.value == other.value && cell.style == other.style && cell.formula?.let { shift.formula(it, before.name) } == other.formula) {
                    "No coincide ${columnName(column)}${row + 1} de ${before.name}"
                }
            }
        }
        val fresh = if (index == sheet && count > 0) (at until at + count).sumOf { after.rows[it].orEmpty().size } else 0
        check(after.rows.values.sumOf { it.size } == kept + fresh) { "Sobran celdas en ${before.name}" }
    }
    return new
}

/** Funciones cuyo resultado depende de cuántas filas hay, aunque las nuevas estén vacías. */
private val POSITIONAL = Regex("(?i)(?<![\\p{L}\\p{N}_.])(ROWS?|MATCH|INDEX|CELL|OFFSET|INDIRECT|COUNTBLANK|COUNTIFS?|X?LOOKUP|CHOOSE)\\s*\\(")

/** Los resultados que cambian al mover las filas. [new] es el libro ya movido. */
fun afterShift(old: Workbook, new: Workbook, sheet: Int, at: Int, count: Int): Map<CellPos, SheetCell?> {
    val shift = RowShift(old.all[sheet].name, at, count)
    val affected = HashMap<CellPos, SheetCell?>()
    val resolver = Resolver(old)
    val gone = CellRange(at, 0, at - count - 1, MAX_COLUMN)

    /** Lee algo de lo borrado, aunque sea a través de un nombre o una tabla. */
    fun loses(formula: String, pos: CellPos): Boolean {
        val reads = ArrayList<Area>()
        val expr = runCatching { parseFormula(formula) }.getOrNull()
            ?: return shift.formula(formula, old.all[pos.sheet].name) != formula
        resolver.precedents(expr, pos, reads)
        return reads.any { it.sheet == sheet && it.range.top <= gone.bottom && it.range.bottom >= gone.top }
    }
    old.all.forEachIndexed { index, one ->
        one.rows.forEach { (row, cells) ->
            val to = (if (index == sheet) shift.move(row) else row) ?: return@forEach
            cells.forEach cell@{ (column, cell) ->
                val formula = cell.formula ?: return@cell
                if (cell.inArray) return@cell
                val moved = POSITIONAL.containsMatchIn(formula) && (to != row || shift.formula(formula, one.name) != formula)
                if (moved || count < 0 && loses(formula, CellPos(index, row, column))) {
                    val pos = CellPos(index, to, column)
                    affected[pos] = new.cell(pos)
                }
            }
        }
    }
    if (affected.isEmpty()) return emptyMap()
    val results = Recalculator(new).recalculate(new, affected).changes.filter { (pos, cell) -> !same(cell?.value, new.cell(pos)?.value) }
    // Al insertar, si nada de lo que sabemos calcular ha cambiado, lo que no sabemos tampoco.
    return if (count > 0 && results.values.all { it?.value == null }) emptyMap() else results
}

private fun same(a: Any?, b: Any?) = a == b || a is Double && b is Double && kotlin.math.abs(a - b) <= 1e-12 * maxOf(kotlin.math.abs(a), kotlin.math.abs(b))
