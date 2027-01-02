package dev.aquino.officeviewer.xlsx

import dev.aquino.officeviewer.docx.Xml
import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import org.w3c.dom.Element
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
private const val STRICT_REL = "http://purl.oclc.org/ooxml/officeDocument/relationships"

/**
 * Lee un .xlsx para verlo. Muestra los valores que Excel dejó calculados en el archivo, sin
 * recalcular las fórmulas: así nunca difieren de lo que vio quien lo guardó.
 */
class XlsxReader(private val zip: ZipFile, private val locale: Locale) {
    private var formats = emptyList<CellFormat>()
    private var strings = emptyList<String>()

    fun mainPart(): String = relationships("").values.firstOrNull { it.type == "officeDocument" }?.target ?: "xl/workbook.xml"

    fun stylesPart(): String? = relationships(mainPart()).values.firstOrNull { it.type == "styles" }?.target

    /** Las partes de las que depende [owner], con su tipo. */
    fun related(owner: String): Map<String, String> = relationships(owner).values.associate { it.target to it.type }

    fun read(): Workbook {
        val main = mainPart()
        val book = xml(main) ?: error("No es un libro de Excel")
        val related = relationships(main)
        fun part(type: String) = related.values.firstOrNull { it.type == type }?.target
        val date1904 = book.kid("workbookPr")?.getAttribute("date1904").isOn()
        val theme = part("theme")?.let(::xml)?.let(::themeColors).orEmpty()
        formats = part("styles")?.let(::xml)?.let { readFormats(it, theme, date1904) }.orEmpty()
        strings = part("sharedStrings")?.let(::readStrings).orEmpty()
        // La posición en el archivo de cada hoja leída: los gráficos sueltos no tienen celdas.
        val positions = ArrayList<Int>()
        val sheets = book.kid("sheets")?.kids("sheet").orEmpty().mapIndexedNotNull { index, sheet ->
            val id = sheet.getAttributeNS(REL, "id").ifEmpty { sheet.getAttributeNS(STRICT_REL, "id") }
            val hidden = sheet.getAttribute("state").let { it.isNotEmpty() && it != "visible" }
            related[id]?.takeIf { it.type == "worksheet" }?.let {
                positions += index
                readSheet(it.target, sheet.getAttribute("name"), hidden)
            }
        }
        check(sheets.any { !it.hidden }) { "El libro no tiene hojas con celdas" }
        val names = HashMap<String, String>()
        book.kid("definedNames")?.kids("definedName").orEmpty().forEach {
            val sheet = it.getAttribute("localSheetId").toIntOrNull()?.let { local -> "${positions.indexOf(local)}!" }.orEmpty()
            names[sheet + it.getAttribute("name").uppercase()] = it.textContent
        }
        return Workbook(sheets, formats, names = names, locale = locale, date1904 = date1904)
    }

    private fun readStrings(path: String): List<String> {
        val out = ArrayList<String>()
        sax(path, object : TextHandler() {
            private val item = StringBuilder()
            private var phonetic = false
            override fun start(name: String, attributes: Attributes) {
                when (name) {
                    "si" -> item.setLength(0)
                    "rPh" -> phonetic = true
                }
            }

            override fun end(name: String, text: String) {
                when (name) {
                    "t" -> if (!phonetic) item.append(text)
                    "rPh" -> phonetic = false
                    "si" -> out += item.toString()
                }
            }
        })
        return out
    }

    private fun readSheet(path: String, name: String, hidden: Boolean): Sheet {
        val rows = HashMap<Int, HashMap<Int, SheetCell>>()
        val widths = HashMap<Int, Float>()
        val heights = HashMap<Int, Float>()
        val merges = ArrayList<CellRange>()
        var defaultWidth = 64f
        var defaultHeight = 20f
        var frozenRows = 0
        var frozenColumns = 0
        var protected = false
        val columnFormats = HashMap<Int, Int>()
        val rowFormats = HashMap<Int, Int>()
        var blanks = LongArray(64)
        var blankCount = 0
        val arrays = ArrayList<Pair<CellRange, String>>()
        val shared = HashMap<String, Triple<Int, Int, String>>()
        sax(path, object : TextHandler() {
            private var row = -1
            private var column = -1
            private var type = ""
            private var style = 0
            private var value: String? = null
            private var formula: String? = null
            private var formulaType = ""
            private var formulaRange: String? = null
            private var sharedIndex: String? = null
            private val inline = StringBuilder()

            override fun start(name: String, attributes: Attributes) {
                fun attribute(key: String): String? = attributes.getValue(key)
                fun number(key: String) = attribute(key)?.toFloatOrNull()
                when (name) {
                    "sheetFormatPr" -> {
                        (number("defaultColWidth") ?: number("baseColWidth")?.plus(0.71f))?.let { defaultWidth = columnPixels(it) }
                        number("defaultRowHeight")?.let { defaultHeight = it * 4 / 3 }
                    }
                    "pane" -> if (attribute("state")?.startsWith("frozen") == true) {
                        frozenRows = number("ySplit")?.toInt() ?: 0
                        frozenColumns = number("xSplit")?.toInt() ?: 0
                    }
                    "col" -> {
                        val first = attribute("min")?.toIntOrNull() ?: return
                        // Un rango hasta la última columna (XFD) solo da formato a lo vacío.
                        val last = minOf(attribute("max")?.toIntOrNull() ?: return, first + 1000)
                        number("style")?.toInt()?.takeIf { it != 0 }?.let { for (i in first - 1 until last) columnFormats[i] = it }
                        val width = if (attribute("hidden").isOn()) 0f else columnPixels(number("width") ?: return)
                        for (i in first - 1 until last) widths[i] = width
                    }
                    "row" -> {
                        row = attribute("r")?.toIntOrNull()?.minus(1) ?: (row + 1)
                        column = -1
                        if (attribute("hidden").isOn()) heights[row] = 0f
                        if (attribute("customFormat").isOn()) number("s")?.let { rowFormats[row] = it.toInt() }
                        if (!attribute("hidden").isOn()) number("ht")?.let { heights[row] = it * 4 / 3 }
                    }
                    "c" -> {
                        val reference = attribute("r")?.let(::parseReference)
                        if (reference != null) { row = reference.first; column = reference.second } else column++
                        type = attribute("t").orEmpty()
                        style = attribute("s")?.toIntOrNull() ?: 0
                        value = null
                        formula = null
                        inline.setLength(0)
                    }
                    "f" -> {
                        formulaType = attribute("t").orEmpty()
                        formulaRange = attribute("ref")
                        sharedIndex = attribute("si")
                    }
                    "sheetProtection" -> protected = attribute("sheet").isOn()
                    "mergeCell" -> attribute("ref")?.takeIf { ':' in it }?.let(::parseRange)?.let { merges += it }
                }
            }

            override fun end(name: String, text: String) {
                when (name) {
                    "v" -> value = text
                    "f" -> formula = readFormula(text)
                    "t" -> inline.append(text)
                    "c" -> cell()?.let { rows.getOrPut(row) { HashMap() }[column] = it }
                }
            }

            /** Una fórmula repetida se escribe una vez; el resto de celdas solo dicen cuál es. */
            private fun readFormula(text: String): String? {
                val index = sharedIndex
                if (formulaType == "array") formulaRange?.let(::parseRange)?.let { arrays += it to text }
                if (formulaType != "shared" || index == null) return text.ifEmpty { null }
                if (text.isNotEmpty()) { shared[index] = Triple(row, column, text); return text }
                val (fromRow, fromColumn, master) = shared[index] ?: return null
                return runCatching { shiftFormula(master, row - fromRow, column - fromColumn) }.getOrNull()
            }

            private fun cell(): SheetCell? {
                val format = formats.getOrNull(style)
                val look = format?.style ?: CellStyle()
                // Un resultado en blanco solo es tal si es texto; si no, es que falta.
                val raw = value?.takeIf { it.isNotEmpty() || type == "str" || type == "s" }
                val number = if (type.isEmpty() || type == "n") raw?.toDoubleOrNull() else null
                val content: Any? = when {
                    raw == null && type != "inlineStr" -> null
                    number != null -> number
                    type == "s" -> raw?.toIntOrNull()?.let(strings::getOrNull).orEmpty()
                    type == "inlineStr" -> inline.toString()
                    type == "b" -> raw == "1"
                    type == "e" -> CellError(raw.orEmpty())
                    else -> raw.orEmpty()
                }
                // Algunos programas guardan la fórmula sin su resultado.
                val text = shownText(content, formula, format?.number ?: general)
                if (content == null && formula == null && look.fill == null && !look.bordered) {
                    if (style != 0) {
                        if (blankCount == blanks.size) blanks = blanks.copyOf(blankCount * 2)
                        blanks[blankCount++] = BlankFormats.key(row, column, style)
                    }
                    return null
                }
                return SheetCell(text, look, number != null, formula, content, style)
            }
        })
        arrays.forEach { (range, formula) ->
            // Si falta el resultado, las demás celdas de la matriz ni siquiera aparecen con contenido.
            if ((range.bottom - range.top + 1L) * (range.right - range.left + 1) > 100_000) return@forEach
            for (row in range.top..range.bottom) for (column in range.left..range.right) {
                val cells = rows.getOrPut(row) { HashMap() }
                val cell = cells[column]
                val text = if (cell?.value == null) shownText(null, formula, general) else cell.text
                cells[column] = SheetCell(
                    text, cell?.style ?: CellStyle(), cell?.isNumber == true, formula, cell?.value, cell?.format ?: 0, inArray = true,
                )
            }
        }
        val related = relationships(path).values
        val tables = related.filter { it.type == "table" }.mapNotNull { xml(it.target) }.mapNotNull { table ->
            Table(
                table.getAttribute("displayName").ifEmpty { table.getAttribute("name") },
                parseRange(table.getAttribute("ref")) ?: return@mapNotNull null,
                table.getAttribute("headerRowCount").toIntOrNull() ?: 1,
                table.getAttribute("totalsRowCount").toIntOrNull() ?: 0,
                table.kid("tableColumns")?.kids("tableColumn").orEmpty().map { it.getAttribute("name") },
            )
        }
        val pivots = related.filter { it.type == "pivotTable" }
            .mapNotNull { pivot -> xml(pivot.target)?.kid("location")?.getAttribute("ref")?.let(::parseRange) }
        val headers = tables.filter { it.headerRows > 0 }.map { it.range.copy(bottom = it.range.top + it.headerRows - 1) }
        val sorted = blanks.copyOf(blankCount).apply { sort() }
        return Sheet(
            name, rows,
            SheetLayout(
                widths, heights, defaultWidth, defaultHeight, merges, frozenRows, frozenColumns,
                BlankFormats(sorted, rowFormats, columnFormats), tables, headers + pivots, protected,
                pivots, arrays.map { it.first },
            ),
            hidden, path,
        )
    }

    private val general = NumberFormat("General", locale)

    private fun readFormats(styles: Element, theme: List<Int>, date1904: Boolean): List<CellFormat> {
        val codes = styles.kid("numFmts")?.kids("numFmt").orEmpty()
            .associate { it.getAttribute("numFmtId").toIntOrNull() to it.getAttribute("formatCode") }
        val fonts = styles.kid("fonts")?.kids("font").orEmpty()
        val fills = styles.kid("fills")?.kids("fill").orEmpty()
        val borders = styles.kid("borders")?.kids("border").orEmpty()
        val numbers = HashMap<Int, NumberFormat>()
        fun <T> List<T>.at(xf: Element, key: String) = getOrNull(xf.getAttribute(key).toIntOrNull() ?: 0)
        return styles.kid("cellXfs")?.kids("xf").orEmpty().map { xf ->
            val font = fonts.at(xf, "fontId")
            fun has(tag: String) = font?.kid(tag)?.let { it.getAttribute("val") !in listOf("0", "false", "none") } == true
            val pattern = fills.at(xf, "fillId")?.kid("patternFill")?.takeIf { it.getAttribute("patternType") == "solid" }
            val alignment = xf.kid("alignment")
            val formatId = xf.getAttribute("numFmtId").toIntOrNull() ?: 0
            CellFormat(
                CellStyle(
                    bold = has("b"), italic = has("i"), underline = has("u"), strike = has("strike"),
                    color = font?.kid("color")?.let { color(it, theme) },
                    fill = pattern?.kid("fgColor")?.let { color(it, theme) },
                    align = when (alignment?.getAttribute("horizontal")) {
                        "left", "justify", "fill" -> CellStyle.Align.START
                        "center", "centerContinuous", "distributed" -> CellStyle.Align.CENTER
                        "right" -> CellStyle.Align.END
                        else -> null
                    },
                    vertical = when (alignment?.getAttribute("vertical")) {
                        "top" -> CellStyle.Align.START
                        "center", "justify", "distributed" -> CellStyle.Align.CENTER
                        else -> CellStyle.Align.END
                    },
                    wrap = alignment?.getAttribute("wrapText").isOn(),
                    size = font?.kid("sz")?.getAttribute("val")?.toFloatOrNull() ?: 11f,
                    bordered = borders.at(xf, "borderId")?.kids().orEmpty()
                        .any { it.getAttribute("style").let { style -> style.isNotEmpty() && style != "none" } },
                ),
                numbers.getOrPut(formatId) {
                    val code = codes[formatId] ?: NumberFormat.builtin(formatId, locale) ?: "General"
                    NumberFormat(code, locale, date1904)
                },
                locked = xf.kid("protection")?.getAttribute("locked") !in listOf("0", "false"),
            )
        }
    }

    /** Colores del tema en el orden con que los numeran las celdas (claro y oscuro van cruzados). */
    private fun themeColors(theme: Element): List<Int> {
        val colors = theme.kid("themeElements")?.kid("clrScheme")?.kids().orEmpty().map { slot ->
            val color = slot.kids().firstOrNull()
            (color?.getAttribute("lastClr")?.ifEmpty { null } ?: color?.getAttribute("val"))?.toIntOrNull(16) ?: 0
        }
        if (colors.size < 4) return colors
        return listOf(colors[1], colors[0], colors[3], colors[2]) + colors.drop(4)
    }

    private fun color(element: Element, theme: List<Int>): Int? {
        val base = element.getAttribute("rgb").takeLast(6).toIntOrNull(16)
            ?: element.getAttribute("theme").toIntOrNull()?.let(theme::getOrNull)
            ?: element.getAttribute("indexed").toIntOrNull()?.let(INDEXED::getOrNull)
            ?: return null
        val tint = element.getAttribute("tint").toFloatOrNull() ?: return base
        fun channel(shift: Int): Int {
            val c = base shr shift and 0xFF
            val tinted = if (tint < 0) c * (1 + tint) else c + (255 - c) * tint
            return tinted.toInt().coerceIn(0, 255) shl shift
        }
        return channel(16) or channel(8) or channel(0)
    }

    private class Relationship(val type: String, val target: String)

    private fun relationships(owner: String): Map<String, Relationship> {
        val folder = owner.substringBeforeLast('/', "")
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val root = xml("${prefix}_rels/${owner.substringAfterLast('/')}.rels") ?: return emptyMap()
        return root.kids("Relationship").filter { it.getAttribute("TargetMode") != "External" }.associate {
            it.getAttribute("Id") to
                Relationship(it.getAttribute("Type").substringAfterLast('/'), resolve(prefix, it.getAttribute("Target")))
        }
    }

    private fun resolve(prefix: String, target: String): String {
        val out = ArrayList<String>()
        (if (target.startsWith("/")) target else prefix + target).split('/').forEach {
            when (it) {
                "", "." -> Unit
                ".." -> out.removeLastOrNull()
                else -> out += it
            }
        }
        return out.joinToString("/")
    }

    private fun <T> entry(path: String, block: (InputStream) -> T): T? =
        zip.getEntry(path)?.let { entry -> zip.getInputStream(entry).use(block) }

    private fun xml(path: String): Element? = entry(path) { Xml.parse(it.readBytes()).documentElement }

    /** Las hojas pueden ser enormes: se leen al vuelo, sin construir el árbol en memoria. */
    private fun sax(path: String, handler: DefaultHandler) {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        entry(path) { factory.newSAXParser().parse(it, handler) }
    }

    private abstract class TextHandler : DefaultHandler() {
        private val text = StringBuilder()
        abstract fun start(name: String, attributes: Attributes)
        abstract fun end(name: String, text: String)

        final override fun startElement(uri: String?, name: String, qualified: String?, attributes: Attributes) {
            text.setLength(0)
            start(name, attributes)
        }

        final override fun endElement(uri: String?, name: String, qualified: String?) {
            end(name, text.toString())
            text.setLength(0)
        }

        final override fun characters(chars: CharArray, start: Int, length: Int) {
            text.appendRange(chars, start, start + length)
        }
    }

    companion object {
        fun read(file: File, locale: Locale = Locale.getDefault()): Workbook =
            ZipFile(file).use { XlsxReader(it, locale).read() }

        fun hasStyles(file: File): Boolean = ZipFile(file).use { zip ->
            XlsxReader(zip, Locale.ROOT).stylesPart()?.let(zip::getEntry) != null
        }

        /** "B12" → (11, 1). */
        fun parseReference(reference: String): Pair<Int, Int>? {
            var column = 0
            var i = 0
            while (i < reference.length && reference[i] in 'A'..'Z') column = column * 26 + (reference[i++] - 'A' + 1)
            val row = reference.substring(i).toIntOrNull() ?: return null
            return if (column == 0 || column > 16_384 || row !in 1..1_048_576) null else row - 1 to column - 1
        }

        fun parseRange(range: String): CellRange? {
            val ends = range.split(':').map { parseReference(it.replace("$", "")) ?: return null }
            return CellRange(ends.first().first, ends.first().second, ends.last().first, ends.last().second)
        }

        /** Lo que se ve de [value]; sin él, la fórmula pendiente de calcular. */
        fun shownText(value: Any?, formula: String?, format: NumberFormat): String = when (value) {
            null -> formula?.let { "=${readableFormula(it)}" }.orEmpty()
            is Double -> format.format(value)
            is Boolean -> if (value) "VERDADERO" else "FALSO"
            is CellError -> value.code
            else -> value.toString()
        }

        /** Excel mide el ancho en caracteres de 7 píxeles, más 5 de margen. */
        private fun columnPixels(characters: Float) = characters * 7 + 5

        private fun String?.isOn() = this == "1" || this == "true"

        /** Paleta fija de Excel 97; los 8 primeros se repiten. */
        private val INDEXED = (
            "000000 FFFFFF FF0000 00FF00 0000FF FFFF00 FF00FF 00FFFF 000000 FFFFFF FF0000 00FF00 0000FF FFFF00 FF00FF 00FFFF " +
                "800000 008000 000080 808000 800080 008080 C0C0C0 808080 9999FF 993366 FFFFCC CCFFFF 660066 FF8080 0066CC CCCCFF " +
                "000080 FF00FF FFFF00 00FFFF 800080 800000 008080 0000FF 00CCFF CCFFFF CCFFCC FFFF99 99CCFF FF99CC CC99FF FFCC99 " +
                "3366FF 33CCCC 99CC00 FFCC00 FF9900 FF6600 666699 969696 003366 339966 003300 333300 993300 993366 333399 333333"
            ).split(' ').map { it.toInt(16) }
    }
}
