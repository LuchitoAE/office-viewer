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
            }
        }
    }
}

private fun decode(bytes: ByteArray): String = when {
    bytes.size > 1 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    bytes.size > 1 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    else -> {
        val start = if (bytes.size > 2 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte()) 3 else 0
        val declared = Regex("^<\\?xml[^>]*encoding=[\"']([^\"']+)").find(String(bytes, start, minOf(200, bytes.size - start), Charsets.ISO_8859_1))
        String(bytes, start, bytes.size - start, declared?.let { charset(it.groupValues[1]) } ?: Charsets.UTF_8)
    }
}.let { text ->
    // Se escribe siempre en UTF-8.
    ENCODING.find(text)?.let { text.replaceRange(it.groups[1]!!.range, "UTF-8") } ?: text
}

private val ENCODING = Regex("^<\\?xml[^>]*encoding=[\"']([^\"']+)")

private class Tag(val start: Int, val end: Int, val name: String, val closing: Boolean, val empty: Boolean, private val xml: String) {
    val local get() = name.substringAfterLast(':')
    val prefix get() = name.substringBeforeLast(':', "").let { if (it.isEmpty()) "" else "$it:" }
    val text get() = xml.substring(start, end)
    fun attribute(key: String) = Regex("\\s$key\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')").find(text)?.let { it.groupValues[1] + it.groupValues[2] }
}

/** La etiqueta siguiente a [from], saltando comentarios, instrucciones y CDATA. */
private fun nextTag(xml: String, from: Int): Tag? {
    var i = from
    while (true) {
        i = xml.indexOf('<', i)
        if (i < 0) return null
        fun skip(end: String) = xml.indexOf(end, i).let { if (it < 0) xml.length else it + end.length }
        when {
            xml.startsWith("<!--", i) -> { i = skip("-->"); continue }
            xml.startsWith("<![CDATA[", i) -> { i = skip("]]>"); continue }
            xml.startsWith("<?", i) || xml.startsWith("<!", i) -> { i = skip(">"); continue }
        }
        var end = i + 1
        var quote = ' '
        while (end < xml.length) {
            val c = xml[end]
            if (quote != ' ') { if (c == quote) quote = ' ' } else if (c == '"' || c == '\'') quote = c else if (c == '>') break
            end++
        }
        check(end < xml.length) { "XML cortado" }
        val closing = xml[i + 1] == '/'
        val nameStart = if (closing) i + 2 else i + 1
        var nameEnd = nameStart
        while (xml[nameEnd] != '>' && xml[nameEnd] != '/' && !xml[nameEnd].isWhitespace()) nameEnd++
        return Tag(i, end + 1, xml.substring(nameStart, nameEnd), closing, xml[end - 1] == '/', xml)
    }
}

/** Dónde acaba el elemento que abre [open]. */
private fun elementEnd(xml: String, open: Tag): Int {
    if (open.empty) return open.end
    var depth = 1
    var at = open.end
    while (true) {
        val tag = nextTag(xml, at) ?: error("XML cortado")
        at = tag.end
        if (tag.name == open.name) { if (tag.closing) depth-- else if (!tag.empty) depth++ }
        if (depth == 0) return at
    }
}

private fun find(xml: String, local: String, from: Int = 0): Tag? =
    generateSequence(nextTag(xml, from)) { nextTag(xml, it.end) }.find { !it.closing && it.local == local }

private fun dropTags(xml: String, local: String, drop: (String) -> Boolean): String {
    val out = StringBuilder()
    var copied = 0
    var at = 0
    while (true) {
        val tag = nextTag(xml, at) ?: break
        at = tag.end
        if (!tag.closing && tag.local == local && drop(tag.text)) {
            out.append(xml, copied, tag.start)
            copied = elementEnd(xml, tag)
            at = copied
        }
    }
    return out.append(xml, copied, xml.length).toString()
}

private fun withAttribute(tag: String, key: String, value: String): String {
    val clean = tag.replace(Regex("\\s$key\\s*=\\s*(\"[^\"]*\"|'[^']*')"), "")
    val name = Regex("^<[^\\s/>]+").find(clean)!!.range.last + 1
    return clean.substring(0, name) + " $key=\"$value\"" + clean.substring(name)
}

private fun withoutAttribute(tag: String, key: String) = tag.replace(Regex("\\s$key\\s*=\\s*(\"[^\"]*\"|'[^']*')"), "")

/** Pide a Excel que recalcule todo al abrir, por lo que aquí no se haya podido calcular. */
private fun recalculateOnOpen(xml: String): String {
    find(xml, "calcPr")?.let { return xml.replaceRange(it.start, it.end, withAttribute(it.text, "fullCalcOnLoad", "1")) }
    // El orden de los elementos está fijado: va justo detrás de estos.
    val before = listOf("definedNames", "externalReferences", "functionGroups", "sheets").firstNotNullOfOrNull { find(xml, it) } ?: return xml
    val at = elementEnd(xml, before)
    return xml.substring(0, at) + "<${before.prefix}calcPr calcId=\"0\" fullCalcOnLoad=\"1\"/>" + xml.substring(at)
}

private fun addFormats(xml: String, added: List<AddedFormat>): String {
    var out = xml
    // Los números propios empiezan en 164.
    val used = Regex("numFmtId\\s*=\\s*[\"'](\\d+)").findAll(xml).maxOfOrNull { it.groupValues[1].toInt() } ?: 0
    val custom = added.filter { it.id == null }.map { it.code }.distinct().withIndex().associate { (i, code) -> code to maxOf(used + 1, 164) + i }

    val list = find(out, "cellXfs") ?: error("Sin formatos")
    val end = elementEnd(out, list)
    val originals = ArrayList<String>()
    var at = list.end
    while (at < end) {
        val tag = nextTag(out, at) ?: break
        if (tag.closing) break
        at = elementEnd(out, tag)
        originals += out.substring(tag.start, at)
    }
    val new = added.joinToString("") { format ->
        val original = originals.getOrNull(format.base) ?: "<${list.prefix}xf/>"
        val open = nextTag(original, 0)!!
        val changed = withAttribute(withAttribute(open.text, "numFmtId", (format.id ?: custom[format.code]).toString()), "applyNumberFormat", "1")
        changed + original.substring(open.end)
    }
    val head = withAttribute(list.text.removeSuffix("/>").removeSuffix(">") + ">", "count", (originals.size + added.size).toString())
    out = out.substring(0, list.start) + head + originals.joinToString("") + new + "</${list.name}>" + out.substring(end)

    if (custom.isNotEmpty()) {
        val prefix = list.prefix
        val items = custom.entries.joinToString("") { (code, id) -> "<${prefix}numFmt numFmtId=\"$id\" formatCode=\"${escape(code, true)}\"/>" }
        val formats = find(out, "numFmts")
        out = if (formats == null) {
            val root = find(out, "styleSheet") ?: error("Sin formatos")
            out.substring(0, root.end) + "<${prefix}numFmts count=\"${custom.size}\">$items</${prefix}numFmts>" + out.substring(root.end)
        } else {
            val stop = elementEnd(out, formats)
            val inside = if (formats.empty) "" else out.substring(formats.end, out.lastIndexOf('<', stop - 1))
            val count = Regex("<[^/!?][^>]*numFmtId").findAll(inside).count() + custom.size
            val open = withAttribute(formats.text.removeSuffix("/>").removeSuffix(">") + ">", "count", count.toString())
            out.substring(0, formats.start) + open + inside + items + "</${formats.name}>" + out.substring(stop)
        }
    }
    return out
}

private fun escape(text: String, attribute: Boolean = false): String = buildString {
    text.forEachIndexed { i, c ->
        when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' && attribute -> append("&quot;")
            c == '\r' -> append("&#13;")
            // XML no admite otros caracteres de control ni medios caracteres sueltos.
            c < ' ' && c != '\n' && c != '\t' || c == '\uFFFE' || c == '\uFFFF' -> Unit
            c.isHighSurrogate() && text.getOrNull(i + 1)?.isLowSurrogate() != true -> Unit
            c.isLowSurrogate() && text.getOrNull(i - 1)?.isHighSurrogate() != true -> Unit
            else -> append(c)
        }
    }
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
        if (cell.format != 0) open = withAttribute(open, "s", cell.format.toString())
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
