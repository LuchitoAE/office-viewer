package dev.aquino.officeviewer.legacy

import java.io.File
import java.util.Locale
import org.apache.poi.common.usermodel.HyperlinkType
import org.apache.poi.hssf.usermodel.HSSFCell
import org.apache.poi.hssf.usermodel.HSSFCellStyle
import org.apache.poi.hssf.usermodel.HSSFFont
import org.apache.poi.hssf.usermodel.HSSFRow
import org.apache.poi.hssf.usermodel.HSSFSheet
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.BuiltinFormats
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.FormulaError
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.util.CellReference

private const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
private const val TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml"

/** De .xls a .xlsx: valores, fórmulas con su resultado, formatos, anchos, celdas unidas, nombres y enlaces. */
internal class XlsConverter(system: POIFSFileSystem) {
    private val book = HSSFWorkbook(system.root, false)
    private val strings = LinkedHashMap<String, Int>()
    private var lost = false

    fun write(target: File): Boolean = PackageWriter(target).use { out ->
        val sheets = (0 until book.numberOfSheets).map(book::getSheetAt)
        sheets.forEachIndexed { i, sheet ->
            val links = ArrayList<Link>()
            out.part("xl/worksheets/sheet${i + 1}.xml", "$TYPE.worksheet+xml") { sheet(it, sheet, links) }
            if (links.isNotEmpty()) out.part("xl/worksheets/_rels/sheet${i + 1}.xml.rels", null) { it.append(relationships(links)) }
            // Un dibujo dañado no impide leer las celdas.
            if (runCatching { sheet.drawingPatriarch?.children?.isNotEmpty() }.getOrDefault(true) == true) lost = true
        }
        out.part("xl/styles.xml", "$TYPE.styles+xml", ::styles)
        out.part("xl/sharedStrings.xml", "$TYPE.sharedStrings+xml") { xml ->
            xml.append("""<sst xmlns="$MAIN" uniqueCount="${strings.size}">""")
            strings.keys.forEach { xml.append("""<si><t xml:space="preserve">${it.xml()}</t></si>""") }
            xml.append("</sst>")
        }
        out.part("xl/workbook.xml", "$TYPE.sheet.main+xml") { workbook(it, sheets) }
        out.part("xl/_rels/workbook.xml.rels", null) { xml ->
            val parts = sheets.indices.map { Link("rId${it + 1}", "worksheet", "worksheets/sheet${it + 1}.xml") }
            xml.append(relationships(parts + Link("styles", "styles", "styles.xml") + Link("strings", "sharedStrings", "sharedStrings.xml")))
        }
        out.finish("xl/workbook.xml")
        lost
    }

    private fun workbook(xml: Appendable, sheets: List<HSSFSheet>) {
        xml.append("""<workbook xmlns="$MAIN" xmlns:r="$REL">""")
        if (book.internalWorkbook.isUsing1904DateWindowing) xml.append("""<workbookPr date1904="1"/>""")
        // Sin ninguna hoja visible Excel no lo abre.
        val hidden = sheets.indices.filter { book.isSheetHidden(it) || book.isSheetVeryHidden(it) }.toSet().takeIf { it.size < sheets.size }.orEmpty()
        val active = book.activeSheetIndex.takeIf { it in sheets.indices && it !in hidden } ?: sheets.indices.firstOrNull { it !in hidden } ?: 0
        xml.append("""<bookViews><workbookView activeTab="$active"/></bookViews><sheets>""")
        sheets.forEachIndexed { i, sheet ->
            xml.append("""<sheet name="${sheet.sheetName.xml()}" sheetId="${i + 1}"${if (i in hidden) " state=\"hidden\"" else ""} r:id="rId${i + 1}"/>""")
        }
        xml.append("</sheets>")
        val seen = HashSet<String>()
        val names = book.allNames.mapNotNull { name ->
            if (name.isFunctionName || name.isDeleted) return@mapNotNull null
            val formula = formula { name.refersToFormula } ?: return@mapNotNull null
            val text = when (name.nameName) {
                "Print_Area", "Print_Titles" -> "_xlnm.${name.nameName}"
                else -> name.nameName.takeIf { NAME.matches(it) && !CELL.matches(it) } ?: return@mapNotNull null
            }
            if (!seen.add("${name.sheetIndex} ${text.uppercase(Locale.ROOT)}")) return@mapNotNull null
            val scope = name.sheetIndex.takeIf { it in sheets.indices }?.let { " localSheetId=\"$it\"" }.orEmpty()
            """<definedName name="${text.xml()}"$scope>${formula.xml()}</definedName>"""
        }
        if (names.isNotEmpty()) xml.append(names.joinToString("", "<definedNames>", "</definedNames>"))
        xml.append("</workbook>")
    }

    /** Null si la fórmula usa algo que en un .xlsx se escribe de otra forma (otros libros, tablas de datos). */
    private fun formula(read: () -> String?): String? = try {
        read()?.takeIf { it.isNotBlank() && '[' !in it && "ERR#" !in it && '{' !in it.replace(TEXT, "").replace(ARRAY, "") }
    } catch (_: RuntimeException) {
        null
    }

    // Hojas

    private fun sheet(xml: Appendable, sheet: HSSFSheet, links: MutableList<Link>) {
        xml.append("""<worksheet xmlns="$MAIN" xmlns:r="$REL"><sheetViews><sheetView workbookViewId="0"${if (sheet.isDisplayGridlines) "" else " showGridLines=\"0\""}>""")
        sheet.paneInformation?.takeIf { it.isFreezePane }?.let {
            val columns = it.verticalSplitPosition.toInt()
            val rows = it.horizontalSplitPosition.toInt()
            val corner = CellReference(maxOf(rows, it.horizontalSplitTopRow.toInt()), maxOf(columns, it.verticalSplitLeftColumn.toInt())).formatAsString()
            val pane = if (rows > 0 && columns > 0) "bottomRight" else if (rows > 0) "bottomLeft" else "topRight"
            if (rows > 0 || columns > 0) xml.append("""<pane xSplit="$columns" ySplit="$rows" topLeftCell="$corner" activePane="$pane" state="frozen"/>""")
        }
        xml.append("</sheetView></sheetViews>")
        val defaultWidth = sheet.defaultColumnWidth
        xml.append("""<sheetFormatPr baseColWidth="$defaultWidth" defaultRowHeight="${sheet.defaultRowHeightInPoints}"/>""")
        val columns = (0..255).mapNotNull { column ->
            val style = sheet.getColumnStyle(column)?.index?.toInt() ?: 0
            val width = sheet.getColumnWidth(column)
            val hidden = sheet.isColumnHidden(column)
            if (style == 0 && width == defaultWidth * 256 && !hidden) null
            else """<col min="${column + 1}" max="${column + 1}" width="${width / 256f}" customWidth="1" style="$style"${if (hidden) " hidden=\"1\"" else ""}/>"""
        }
        if (columns.isNotEmpty()) xml.append(columns.joinToString("", "<cols>", "</cols>"))
        xml.append("<sheetData>")
        for (row in sheet) row(xml, sheet, row as HSSFRow)
        xml.append("</sheetData>")
        if (sheet.protect) xml.append("""<sheetProtection sheet="1" objects="1" scenarios="1"/>""")
        val merges = sheet.mergedRegions.filter { it.numberOfCells > 1 }
        if (merges.isNotEmpty()) xml.append(merges.joinToString("", "<mergeCells>", "</mergeCells>") { """<mergeCell ref="${it.formatAsString()}"/>""" })
        val hyperlinks = sheet.hyperlinkList.filter { it.type == HyperlinkType.URL || it.type == HyperlinkType.EMAIL }.mapNotNull {
            val address = it.address?.takeIf { address -> address.isNotBlank() } ?: return@mapNotNull null
            links += Link("rId${links.size + 1}", "hyperlink", address, external = true)
            """<hyperlink ref="${CellReference(it.firstRow, it.firstColumn).formatAsString()}" r:id="${links.last().id}"/>"""
        }
        if (hyperlinks.isNotEmpty()) xml.append(hyperlinks.joinToString("", "<hyperlinks>", "</hyperlinks>"))
        xml.append("</worksheet>")
    }

    private fun row(xml: Appendable, sheet: HSSFSheet, row: HSSFRow) {
        xml.append("""<row r="${row.rowNum + 1}"""")
        if (row.isFormatted) xml.append(""" s="${row.rowStyle.index}" customFormat="1"""")
        if (row.height != sheet.defaultRowHeight) xml.append(""" ht="${row.heightInPoints}" customHeight="1"""")
        if (row.zeroHeight) xml.append(""" hidden="1"""")
        xml.append(">")
        for (cell in row) cell(xml, cell as HSSFCell)
        xml.append("</row>")
    }

    private fun cell(xml: Appendable, cell: HSSFCell) {
        val style = cell.cellStyle.index
        val start = """<c r="${CellReference(cell.rowIndex, cell.columnIndex).formatAsString()}"${if (style.toInt() != 0) " s=\"$style\"" else ""}"""
        val isFormula = cell.cellType == CellType.FORMULA
        val formula = if (isFormula) formula(cell) else ""
        if (isFormula && formula.isEmpty()) lost = true
        val (type, value) = when (if (isFormula) cell.cachedFormulaResultType else cell.cellType) {
            CellType.NUMERIC -> "" to cell.numericCellValue.takeIf { it.isFinite() }?.toString()
            CellType.BOOLEAN -> "b" to if (cell.booleanCellValue) "1" else "0"
            CellType.ERROR -> "e" to runCatching { FormulaError.forInt(cell.errorCellValue).string }.getOrDefault("#N/A")
            CellType.STRING -> cell.richStringCellValue?.string.orEmpty().let { text ->
                if (isFormula) "str" to text.xml() else "s" to strings.getOrPut(text) { strings.size }.toString()
            }
            else -> "" to null
        }
        xml.append(start)
        if (type.isNotEmpty()) xml.append(" t=\"$type\"")
        if (formula.isEmpty() && value == null) { xml.append("/>"); return }
        xml.append(">").append(formula)
        if (value != null) xml.append("<v>").append(value).append("</v>")
        xml.append("</c>")
    }

    private fun formula(cell: HSSFCell): String {
        if (!cell.isPartOfArrayFormulaGroup) return formula { cell.cellFormula }?.let { "<f>${it.xml()}</f>" }.orEmpty()
        val range = cell.arrayFormulaRange
        // La fórmula de una matriz va solo en su primera celda.
        if (range.firstRow != cell.rowIndex || range.firstColumn != cell.columnIndex) return " "
        return formula { cell.cellFormula }?.let { """<f t="array" ref="${range.formatAsString()}">${it.xml()}</f>""" }.orEmpty()
    }

    // Formatos

    private fun styles(xml: Appendable) {
        val styles = (0 until book.numCellStyles).map(book::getCellStyleAt)
        val codes = styles.map { it.dataFormat.toInt() }.distinct().filter { it >= 164 || BuiltinFormats.getBuiltinFormat(it) == null }
            .mapNotNull { id -> styles.first { it.dataFormat.toInt() == id }.dataFormatString?.let { id to it } }
        val fonts = styles.map { font(it.getFont(book)) }
        val fills = styles.map(::fill)
        val borders = styles.map(::border)
        val fontList = fonts.distinct()
        // Excel reserva los dos primeros rellenos.
        val fillList = (listOf(pattern("none"), pattern("gray125")) + fills).distinct()
        val borderList = (listOf("<border><left/><right/><top/><bottom/><diagonal/></border>") + borders).distinct()
        xml.append("""<styleSheet xmlns="$MAIN">""")
        if (codes.isNotEmpty()) xml.append("""<numFmts count="${codes.size}">""")
            .append(codes.joinToString("") { (id, code) -> """<numFmt numFmtId="$id" formatCode="${code.xml()}"/>""" }).append("</numFmts>")
        fun list(tag: String, items: List<String>) = xml.append("""<$tag count="${items.size}">""").append(items.joinToString("")).append("</$tag>")
        list("fonts", fontList)
        list("fills", fillList)
        list("borders", borderList)
        xml.append("""<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""")
        list("cellXfs", styles.mapIndexed { i, style ->
            val alignment = alignment(style)
            val protection = if (style.locked) "" else """<protection locked="0"/>"""
            """<xf numFmtId="${style.dataFormat}" fontId="${fontList.indexOf(fonts[i])}" fillId="${fillList.indexOf(fills[i])}" borderId="${borderList.indexOf(borders[i])}" xfId="0" applyNumberFormat="1" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1" applyProtection="1">$alignment$protection</xf>"""
        })
        xml.append("""<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>""")
    }

    private fun font(font: HSSFFont) = buildString {
        append("<font>")
        if (font.bold) append("<b/>")
        if (font.italic) append("<i/>")
        if (font.strikeout) append("<strike/>")
        if (font.underline.toInt() != 0) append("<u/>")
        if (font.typeOffset.toInt() != 0) append("""<vertAlign val="${if (font.typeOffset.toInt() == 1) "superscript" else "subscript"}"/>""")
        append("""<sz val="${font.fontHeight / 20f}"/>""")
        color(font.color.toInt())?.let { append("""<color rgb="FF$it"/>""") }
        append("""<name val="${font.fontName.orEmpty().xml()}"/></font>""")
    }

    /** Los colores del 64 en adelante son «automático». */
    private fun color(index: Int): String? = book.customPalette.getColor(index.toShort())
        ?.takeIf { index in 0..63 }?.triplet?.let { (r, g, b) -> hex(r.toInt() shl 16 or (g.toInt() shl 8) or b.toInt()) }

    private fun pattern(type: String, colors: String = "") = """<fill><patternFill patternType="$type">$colors</patternFill></fill>"""

    private fun fill(style: HSSFCellStyle): String {
        if (style.fillPattern == FillPatternType.NO_FILL) return pattern("none")
        fun part(tag: String, index: Short) = color(index.toInt())?.let { """<$tag rgb="FF$it"/>""" } ?: """<$tag indexed="${if (tag == "fgColor") 64 else 65}"/>"""
        return pattern(
            PATTERNS[style.fillPattern] ?: "solid",
            part("fgColor", style.fillForegroundColor) + part("bgColor", style.fillBackgroundColor),
        )
    }

    private fun border(style: HSSFCellStyle): String {
        fun side(tag: String, line: BorderStyle, index: Short): String {
            if (line == BorderStyle.NONE) return "<$tag/>"
            val color = color(index.toInt())?.let { "rgb=\"FF$it\"" } ?: "auto=\"1\""
            return """<$tag style="${if (line == BorderStyle.SLANTED_DASH_DOT) "slantDashDot" else line.name.camel()}"><color $color/></$tag>"""
        }
        return "<border>" + side("left", style.borderLeft, style.leftBorderColor) + side("right", style.borderRight, style.rightBorderColor) +
            side("top", style.borderTop, style.topBorderColor) + side("bottom", style.borderBottom, style.bottomBorderColor) + "<diagonal/></border>"
    }

    private fun alignment(style: HSSFCellStyle): String {
        val horizontal = when (style.alignment) {
            HorizontalAlignment.CENTER_SELECTION -> "centerContinuous"
            else -> style.alignment.name.lowercase(Locale.ROOT)
        }
        val rotation = style.rotation.toInt().let { if (it < 0) 90 - it else it }
        return """<alignment horizontal="$horizontal" vertical="${style.verticalAlignment.name.lowercase(Locale.ROOT)}"""" +
            (if (style.wrapText) " wrapText=\"1\"" else "") + (if (style.indention > 0) " indent=\"${style.indention}\"" else "") +
            (if (rotation in 1..180 || rotation == 255) " textRotation=\"$rotation\"" else "") + "/>"
    }

    private fun String.camel() = lowercase(Locale.ROOT).split('_').withIndex()
        .joinToString("") { (i, word) -> if (i == 0) word else word.replaceFirstChar { it.uppercase() } }

    private companion object {
        val TEXT = Regex("\"[^\"]*\"")
        val ARRAY = Regex("\\{[^{}]*\\}")
        val NAME = Regex("[\\p{L}_\\\\][\\p{L}\\p{N}_.\\\\?]*")
        val CELL = Regex("[A-Za-z]{1,3}[0-9]+|[RrCc]|[Rr][0-9]*[Cc][0-9]*")
        val PATTERNS = mapOf(
            FillPatternType.SOLID_FOREGROUND to "solid", FillPatternType.FINE_DOTS to "mediumGray", FillPatternType.ALT_BARS to "darkGray",
            FillPatternType.SPARSE_DOTS to "lightGray", FillPatternType.THICK_HORZ_BANDS to "darkHorizontal",
            FillPatternType.THICK_VERT_BANDS to "darkVertical", FillPatternType.THICK_BACKWARD_DIAG to "darkDown",
            FillPatternType.THICK_FORWARD_DIAG to "darkUp", FillPatternType.BIG_SPOTS to "darkGrid", FillPatternType.BRICKS to "darkTrellis",
            FillPatternType.THIN_HORZ_BANDS to "lightHorizontal", FillPatternType.THIN_VERT_BANDS to "lightVertical",
            FillPatternType.THIN_BACKWARD_DIAG to "lightDown", FillPatternType.THIN_FORWARD_DIAG to "lightUp",
            FillPatternType.SQUARES to "lightGrid", FillPatternType.DIAMONDS to "lightTrellis", FillPatternType.LESS_DOTS to "gray125",
            FillPatternType.LEAST_DOTS to "gray0625",
        )
    }
}
