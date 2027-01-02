package dev.aquino.officeviewer.xlsx

import java.io.File
import java.math.BigDecimal
import java.util.TreeMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Copia el libro [source] cambiando solo las celdas de [changed], que toma de [book]. Todo lo demás
 * (gráficos, comentarios, formatos…) pasa tal cual, letra por letra.
 */
fun writeXlsx(source: File, book: Workbook, changed: Set<CellPos>, target: File) = ZipFile(source).use { zip ->
    val main = XlsxReader(zip, book.locale).mainPart()
    val folder = main.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    val relations = "${folder}_rels/${main.substringAfterLast('/')}.rels"
    val styles = XlsxReader(zip, book.locale).stylesPart()
    val sheets = changed.groupBy { it.sheet }.entries.associate { (index, cells) -> book.all[index].path to (index to cells) }
    // El orden de cálculo que guarda Excel dejaría de cuadrar; lo rehace al abrir.
    val chains = zip.entries().asSequence().map { it.name }.filter { it.endsWith("calcChain.xml") }.toSet()

    ZipOutputStream(target.outputStream().buffered()).use { out ->
        zip.entries().asSequence().filter { !it.isDirectory && it.name !in chains }.forEach { entry ->
            out.putNextEntry(ZipEntry(entry.name))
            zip.getInputStream(entry).use { input ->
                fun edit(change: (String) -> String) = out.write(change(decode(input.readBytes())).toByteArray())
                when (entry.name) {
                    in sheets -> sheets.getValue(entry.name).let { (index, cells) -> edit { SheetEditor(it, book, index, cells).edit() } }
                    main -> edit(::recalculateOnOpen)
                    styles -> if (book.added.isEmpty()) input.copyTo(out) else edit { addFormats(it, book.added) }
                    relations -> edit { if (chains.isEmpty()) it else dropTags(it, "Relationship") { tag -> tag.contains("calcChain") } }
                    "[Content_Types].xml" -> edit { if (chains.isEmpty()) it else dropTags(it, "Override") { tag -> tag.contains("calcChain") } }
                    else -> input.copyTo(out)
                }
            }
            out.closeEntry()
        }
    }
}

/** Escribe la copia y la vuelve a leer: si no dice lo mismo, falla antes de entregar un archivo dañado. */
fun verifiedXlsx(source: File, book: Workbook, changed: Set<CellPos>, target: File) {
    check(book.added.isEmpty() || XlsxReader.hasStyles(source)) { "El libro no tiene dónde guardar formatos" }
    writeXlsx(source, book, changed, target)
    val copy = XlsxReader.read(target, book.locale)
    check(copy.all.size == book.all.size) { "Faltan hojas" }
    book.all.zip(copy.all).forEach { (expected, found) ->
        fun content(sheet: Sheet) = sheet.rows.entries.sumOf { (_, cells) -> cells.values.count { it.value != null || it.formula != null } }
        check(content(expected) == content(found)) { "La hoja ${expected.name} no tiene las mismas celdas" }
        expected.rows.forEach { (row, cells) ->
            cells.forEach { (column, cell) ->
                val other = found.cell(row, column)
                check(cell.value == other?.value && cell.formula == other?.formula && cell.text == other?.text.orEmpty()) {
                    "No coincide ${columnName(column)}${row + 1} de ${expected.name}"
                }
                if (cell.format >= book.formats.size - book.added.size) {
                    check(cell.style == copy.formats.getOrNull(found.formatAt(row, column))?.style) { "No tiene su formato ${columnName(column)}${row + 1} de ${expected.name}" }
                }
            }
        }
    }
}

/** Pide a Excel que recalcule todo al abrir, por lo que aquí no se haya podido calcular. */
private fun recalculateOnOpen(xml: String): String {
    find(xml, "calcPr")?.let { return xml.replaceRange(it.start, it.end, withAttribute(it.text, "fullCalcOnLoad", "1")) }
    // El orden de los elementos está fijado: va justo detrás de estos.
    val before = listOf("definedNames", "externalReferences", "functionGroups", "sheets").firstNotNullOfOrNull { find(xml, it) } ?: return xml
    val at = elementEnd(xml, before)
    return xml.substring(0, at) + "<${before.prefix}calcPr calcId=\"0\" fullCalcOnLoad=\"1\"/>" + xml.substring(at)
}

/** Texto que se puede guardar tal cual, para que lo que se ve sea lo que se guarda. */
fun storable(text: String): String = escape(text).replace("&#13;", "").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

private class SheetEditor(private val xml: String, private val book: Workbook, private val index: Int, cells: List<CellPos>) {
    private val sheet = book.all[index]
    private val changes = TreeMap<Int, TreeMap<Int, SheetCell?>>().apply {
        cells.forEach { getOrPut(it.row) { TreeMap() }[it.column] = sheet.cell(it.row, it.column) }
    }
    private val out = StringBuilder(xml.length + 1024)
    private var prefix = ""

    /** Fórmulas repetidas cuya primera celda, la única que la dice, deja de tenerla. */
    private val orphans = HashSet<String>()

    fun edit(): String {
        val data = find(xml, "sheetData") ?: error("Hoja sin celdas")
        prefix = data.prefix
        findOrphans(data)
        val head = xml.substring(0, data.start)
        out.append(dimension(head))
        if (data.empty) {
            out.append(data.text.removeSuffix("/>")).append('>')
            newRows(Int.MAX_VALUE)
            out.append("</${data.name}>").append(xml, data.end, xml.length)
            return out.toString()
        }
        out.append(data.text)
        var at = data.end
        var row = -1
        while (true) {
            val tag = nextTag(xml, at) ?: error("XML cortado")
            if (tag.closing) {
                newRows(Int.MAX_VALUE)
                return out.append(xml, at, xml.length).toString()
            }
            val end = elementEnd(xml, tag)
            if (tag.local == "row") {
                row = tag.attribute("r")?.toIntOrNull()?.minus(1) ?: (row + 1)
                newRows(row)
                row(tag, end, row)
            } else out.append(xml, tag.start, end)
            at = end
        }
    }

    private fun findOrphans(data: Tag) {
        if (data.empty) return
        cells(data) { tag, row, column ->
            if (changes[row]?.let { column in it && it[column]?.formulaKept != true } == true) {
                val formula = nextTag(xml, tag.end)
                if (!tag.empty && formula?.local == "f" && formula.attribute("t") == "shared" && !formula.empty) {
                    formula.attribute("si")?.let(orphans::add)
                }
            }
        }
    }

    private inline fun cells(data: Tag, block: (Tag, Int, Int) -> Unit) {
        var at = data.end
        var row = -1
        var column = -1
        while (true) {
            val tag = nextTag(xml, at) ?: return
            at = tag.end
            if (tag.closing) { if (tag.local == "sheetData") return else continue }
            when (tag.local) {
                "row" -> { row = tag.attribute("r")?.toIntOrNull()?.minus(1) ?: (row + 1); column = -1 }
                "c" -> { column = columnOf(tag, column); block(tag, row, column) }
            }
        }
    }

    private fun columnOf(tag: Tag, previous: Int) = tag.attribute("r")?.let(XlsxReader::parseReference)?.second ?: (previous + 1)

    /** La celda solo ha cambiado de resultado. */
    private val SheetCell.formulaKept get() = formula != null && !edited

    private fun newRows(before: Int) {
        while (changes.isNotEmpty() && changes.firstKey() < before) {
            val (row, cells) = changes.pollFirstEntry()!!
            val written = cells.entries.joinToString("") { (column, cell) -> cell?.let { write(row, column, it) }.orEmpty() }
            if (written.isNotEmpty()) out.append("<${prefix}row r=\"${row + 1}\">").append(written).append("</${prefix}row>")
        }
    }

    private fun row(tag: Tag, end: Int, row: Int) {
        val cells = changes.remove(row)
        if (cells == null && orphans.isEmpty()) {
            // Con una fila nueva delante, una sin número cambiaría de sitio.
            if (tag.attribute("r") != null) out.append(xml, tag.start, end)
            else out.append(withAttribute(tag.text, "r", "${row + 1}")).append(xml, tag.end, end)
            return
        }
        val pending = cells ?: TreeMap()
        val open = withoutAttribute(withAttribute(tag.text, "r", "${row + 1}"), "spans")
        out.append(if (tag.empty) open.removeSuffix("/>") + ">" else open)
        fun insert(before: Int) {
            while (pending.isNotEmpty() && pending.firstKey() < before) {
                val (column, cell) = pending.pollFirstEntry()!!
                cell?.let { out.append(write(row, column, it)) }
            }
        }
        var at = tag.end
        var column = -1
        while (!tag.empty) {
            val cell = nextTag(xml, at) ?: error("XML cortado")
            if (cell.closing) break
            val stop = elementEnd(xml, cell)
            if (cell.local == "c") {
                column = columnOf(cell, column)
                insert(column)
                val changed = column in pending
                val new = pending.remove(column)
                val formula = if (cell.empty) null else nextTag(xml, cell.end)?.takeIf { it.local == "f" }
                val old = formula?.let { xml.substring(it.start, elementEnd(xml, it)) }
                val lost = formula?.attribute("t") == "shared" && formula.attribute("si") in orphans
                when {
                    // Solo ha cambiado su formato: el contenido puede llevar letras de varios estilos.
                    new != null && !new.edited && new.formula == null ->
                        out.append(withAttribute(withAttribute(cell.text, "r", reference(row, column)), "s", "${new.format}")).append(xml, cell.end, stop)
                    changed && new?.formulaKept == true -> out.append(write(row, column, new, cell, if (lost) null else old.orEmpty()))
                    changed -> new?.let { out.append(write(row, column, it)) }
                    lost -> sheet.cell(row, column)?.let { out.append(write(row, column, it, cell)) }
                    cell.attribute("r") == null ->
                        out.append(withAttribute(cell.text, "r", reference(row, column))).append(xml, cell.end, stop)
                    else -> out.append(xml, cell.start, stop)
                }
            } else {
                insert(Int.MAX_VALUE)
                out.append(xml, cell.start, stop)
            }
            at = stop
        }
        insert(Int.MAX_VALUE)
        out.append("</${tag.name}>")
    }

    private fun reference(row: Int, column: Int) = "${columnName(column)}${row + 1}"

    /** [formula] es la etiqueta original, si se conserva; vacía si la celda no la tenía escrita. */
    private fun write(row: Int, column: Int, cell: SheetCell, old: Tag? = null, formula: String? = null): String {
        val value = cell.value
        val inline = value is String && cell.formula == null
        if (value == null && cell.formula == null && cell.format == 0) return ""
        val type = when {
            inline -> "inlineStr"
            value is String -> "str"
            value is Boolean -> "b"
            value is CellError -> "e"
            else -> null
        }
        var open = old?.text?.removeSuffix("/>")?.removeSuffix(">")?.plus(">") ?: "<${prefix}c>"
        open = withoutAttribute(open, "t")
        if (type != null) open = withAttribute(open, "t", type)
        open = if (cell.format != 0) withAttribute(open, "s", cell.format.toString()) else withoutAttribute(open, "s")
        open = withAttribute(open, "r", reference(row, column))
        val content = when {
            inline -> "<${prefix}is><${prefix}t xml:space=\"preserve\">${escape(value)}</${prefix}t></${prefix}is>"
            else -> {
                val written = formula ?: cell.formula?.let { "<${prefix}f>${escape(it)}</${prefix}f>" }.orEmpty()
                val result = when (value) {
                    null -> null
                    is Double -> plain(value)
                    is Boolean -> if (value) "1" else "0"
                    is CellError -> value.code
                    else -> escape(value.toString())
                }
                written + result?.let { "<${prefix}v>$it</${prefix}v>" }.orEmpty()
            }
        }
        return if (content.isEmpty()) open.removeSuffix(">") + "/>" else "$open$content</${prefix}c>"
    }

    private fun plain(value: Double): String =
        if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) BigDecimal(value).toPlainString() else value.toString()

    /** Amplía la zona usada que declara la hoja, si lo escrito queda fuera. */
    private fun dimension(head: String): String {
        val tag = find(head, "dimension") ?: return head
        val range = tag.attribute("ref")?.let(XlsxReader::parseRange) ?: return head
        val filled = changes.flatMap { (row, cells) -> cells.filterValues { it != null }.keys.map { row to it } }
        if (filled.all { (row, column) -> range.contains(row, column) }) return head
        val top = minOf(range.top, filled.minOf { it.first })
        val left = minOf(range.left, filled.minOf { it.second })
        val bottom = maxOf(range.bottom, filled.maxOf { it.first })
        val right = maxOf(range.right, filled.maxOf { it.second })
        val new = withAttribute(tag.text, "ref", "${reference(top, left)}:${reference(bottom, right)}")
        return head.substring(0, tag.start) + new + head.substring(tag.end)
    }
}
