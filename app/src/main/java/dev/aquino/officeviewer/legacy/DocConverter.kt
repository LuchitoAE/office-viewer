package dev.aquino.officeviewer.legacy

import java.io.File
import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.hwpf.usermodel.BorderCode
import org.apache.poi.hwpf.usermodel.CharacterRun
import org.apache.poi.hwpf.usermodel.HWPFList
import org.apache.poi.hwpf.usermodel.Notes
import org.apache.poi.hwpf.usermodel.Paragraph
import org.apache.poi.hwpf.usermodel.Range
import org.apache.poi.hwpf.usermodel.Table
import org.apache.poi.poifs.filesystem.POIFSFileSystem

private const val TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml"
private const val EMU_PER_TWIP = 635

/** De .doc a .docx: texto con su formato, listas, tablas, imágenes, enlaces y notas (que van al final). */
internal class DocConverter(system: POIFSFileSystem) {
    private val doc = HWPFDocument(system.root)
    private val links = ArrayList<Link>()
    private val images = ArrayList<Pair<String, ByteArray>>()
    private val lists = LinkedHashMap<Int, HWPFList>()
    private val styles = LinkedHashMap<Int, String>()
    private val notes = ArrayList<Pair<String, Range>>()
    private val normalSize = commonSize()
    private var lost = false

    /** Un campo (enlace, índice, número…) abierto: [code] no se ve; lo que va tras el separador, sí. */
    private class Field(val code: StringBuilder = StringBuilder(), var shown: Boolean = false, var link: String? = null)

    private val fields = ArrayList<Field>()

    fun write(target: File): Boolean = PackageWriter(target).use { out ->
        out.part("word/document.xml", "$TYPE.document.main+xml") { xml ->
            xml.append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="$REL" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>""")
            blocks(xml, doc.range, 0)
            // Los cuadros de texto no dicen dónde van: se ponen al final para no perder lo que dicen.
            doc.mainTextboxRange?.takeIf { it.text().any { char -> char > ' ' } }?.let { lost = true; fields.clear(); blocks(xml, it, 0) }
            notes(xml)
            section(xml)
            xml.append("</w:body></w:document>")
        }
        images.forEach { (name, content) -> out.bytes("word/media/$name", content) }
        out.part("word/styles.xml", "$TYPE.styles+xml", ::styles)
        out.part("word/numbering.xml", "$TYPE.numbering+xml", ::numbering)
        out.part("word/_rels/document.xml.rels", null) {
            it.append(relationships(links + Link("styles", "styles", "styles.xml") + Link("lists", "numbering", "numbering.xml")))
        }
        out.finish("word/document.xml")
        if (doc.headerStoryRange?.text()?.any { it > ' ' } == true) lost = true
        lost
    }

    /** El tamaño de la mayor parte del texto: es la referencia con la que se muestra lo demás. */
    private fun commonSize(): Int {
        val letters = HashMap<Int, Int>()
        val range = doc.range
        for (i in 0 until range.numCharacterRuns()) range.getCharacterRun(i).let { run ->
            if (run.fontSize > 0) letters.merge(run.fontSize, run.endOffset - run.startOffset, Int::plus)
        }
        return letters.maxByOrNull { it.value }?.key ?: 20
    }

    // Párrafos y tablas

    private fun blocks(xml: Appendable, range: Range, level: Int) {
        var i = 0
        var empty = true
        val count = range.numParagraphs()
        while (i < count) {
            val paragraph = range.getParagraph(i)
            val table = if (paragraph.isInTable && paragraph.tableLevel > level) table(range, paragraph) else null
            if (table != null && table.numRows() > 0) {
                table(xml, table, level + 1)
                // Dos tablas seguidas se unirían, y una celda no puede acabar en una tabla.
                i += table.numParagraphs().coerceAtLeast(1)
                val next = if (i < count) range.getParagraph(i) else null
                empty = next == null || next.isInTable && next.tableLevel > level
                if (empty) xml.append("<w:p/>")
                empty = false
                continue
            }
            if (!paragraph.isTableRowEnd) { paragraph(xml, paragraph); empty = false }
            i++
        }
        if (empty) xml.append("<w:p/>")
    }

    private fun table(range: Range, first: Paragraph): Table? = try {
        range.getTable(first)
    } catch (_: RuntimeException) {
        null // Una tabla mal formada se lee como párrafos sueltos.
    }

    private fun table(xml: Appendable, table: Table, level: Int) {
        val rows = (0 until table.numRows()).map(table::getRow)
        val cells = rows.map { row -> (0 until row.numCells()).map(row::getCell) }
        // Las columnas de Word antiguo pueden diferir en una fracción de milímetro entre filas.
        val edges = ArrayList<Int>()
        cells.flatten().flatMap { listOf(it.leftEdge, it.leftEdge + it.width) }.sorted().forEach { if (edges.isEmpty() || it - edges.last() > 15) edges += it }
        fun column(edge: Int) = edges.indexOfLast { it <= edge }.coerceAtLeast(0)
        val bordered = cells.flatten().any { cell -> listOf(cell.brcTop, cell.brcBottom, cell.brcLeft, cell.brcRight).any { it.isVisible() } } ||
            rows.any { row -> listOf(row.topBorder, row.horizontalBorder, row.verticalBorder).any { it.isVisible() } }
        xml.append("""<w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/>""")
        if (bordered) xml.append("<w:tblBorders>").append(listOf("top", "left", "bottom", "right", "insideH", "insideV").joinToString("") { """<w:$it w:val="single" w:sz="4" w:space="0" w:color="auto"/>""" }).append("</w:tblBorders>")
        xml.append("</w:tblPr><w:tblGrid>").append(edges.zipWithNext { a, b -> """<w:gridCol w:w="${b - a}"/>""" }.joinToString("").ifEmpty { "<w:gridCol w:w=\"1000\"/>" }).append("</w:tblGrid>")
        cells.forEachIndexed { r, row ->
            xml.append("<w:tr>")
            if (rows[r].isTableHeader) xml.append("<w:trPr><w:tblHeader/></w:trPr>")
            // Las celdas unidas a la de su izquierda no se escriben: la primera ocupa su sitio.
            val shown = row.filter { !it.isMerged || it.isFirstMerged }.ifEmpty { row.take(1) }
            shown.forEachIndexed { c, cell ->
                val right = shown.getOrNull(c + 1)?.leftEdge ?: row.last().let { it.leftEdge + it.width }
                val span = (column(right) - column(cell.leftEdge)).coerceAtLeast(1)
                xml.append("""<w:tc><w:tcPr><w:tcW w:w="${right - cell.leftEdge}" w:type="dxa"/>""")
                if (span > 1) xml.append("""<w:gridSpan w:val="$span"/>""")
                if (cell.isFirstVerticallyMerged || cell.isVerticallyMerged && r == 0) xml.append("""<w:vMerge w:val="restart"/>""") else if (cell.isVerticallyMerged) xml.append("<w:vMerge/>")
                when (cell.vertAlign.toInt()) { 1 -> xml.append("""<w:vAlign w:val="center"/>"""); 2 -> xml.append("""<w:vAlign w:val="bottom"/>""") }
                xml.append("</w:tcPr>")
                blocks(xml, cell, level)
                xml.append("</w:tc>")
            }
            if (shown.isEmpty()) xml.append("<w:tc><w:p/></w:tc>")
            xml.append("</w:tr>")
        }
        xml.append("</w:tbl>")
    }

    private fun BorderCode?.isVisible() = this != null && borderType != 0 && borderType != 255

    private fun paragraph(xml: Appendable, paragraph: Paragraph) {
        xml.append("<w:p>").append(properties(paragraph))
        runs(xml, paragraph)
        xml.append("</w:p>")
    }

    private fun properties(paragraph: Paragraph) = buildString {
        append("<w:pPr>")
        style(paragraph.styleIndex.toInt())?.let { append("""<w:pStyle w:val="$it"/>""") }
        if (paragraph.keepWithNext()) append("<w:keepNext/>")
        if (paragraph.pageBreakBefore()) append("<w:pageBreakBefore/>")
        list(paragraph)?.let { append("""<w:numPr><w:ilvl w:val="${paragraph.ilvl.coerceIn(0, 8)}"/><w:numId w:val="$it"/></w:numPr>""") }
        color(paragraph.shading?.cvBack?.value ?: -1)?.takeIf { paragraph.shading?.isEmpty == false }?.let { append("""<w:shd w:val="clear" w:color="auto" w:fill="$it"/>""") }
        append("""<w:spacing w:before="${paragraph.spacingBefore.coerceAtLeast(0)}" w:after="${paragraph.spacingAfter.coerceAtLeast(0)}"""")
        val spacing = paragraph.lineSpacing.toInt()
        val line = spacing.toShort().toInt()
        if (line != 0) append(""" w:line="${kotlin.math.abs(line)}" w:lineRule="${if (spacing shr 16 != 0) "auto" else if (line < 0) "exact" else "atLeast"}"""")
        append("/>")
        val first = paragraph.firstLineIndent
        append("""<w:ind w:left="${paragraph.indentFromLeft}" w:right="${paragraph.indentFromRight}" ${if (first < 0) "w:hanging" else "w:firstLine"}="${kotlin.math.abs(first)}"/>""")
        when (paragraph.justification) { 1 -> "center"; 2 -> "right"; 3, 4 -> "both"; else -> null }?.let { append("""<w:jc w:val="$it"/>""") }
        append("</w:pPr>")
    }

    /** El estilo solo sirve para reconocer los títulos: el formato ya va en cada párrafo y en su texto. */
    private fun style(index: Int): String? {
        val name = when {
            index in 1..9 -> "heading $index" // Word los guarda siempre en esos puestos, también en otros idiomas.
            else -> doc.styleSheet?.takeIf { index in 1 until it.numStyles() }?.getStyleDescription(index)?.name?.substringBefore(',')?.takeIf { it.isNotBlank() }
        } ?: return null
        styles[index] = name
        return "S$index"
    }

    private fun list(paragraph: Paragraph): Int? {
        if (!paragraph.isInList) return null
        val id = paragraph.ilfo
        if (id !in lists) lists[id] = runCatching { paragraph.list }.getOrNull()?.takeIf { it.listData != null } ?: return null
        return id
    }

    // Texto

    private fun runs(xml: Appendable, range: Range) {
        for (i in 0 until range.numCharacterRuns()) {
            val run = range.getCharacterRun(i)
            if (run.isMarkedDeleted) continue
            val format = format(run)
            if (run.isSymbol) {
                if (isShown() && !run.isVanished) emit(xml, format, """<w:t>${symbol(run.symbolCharacter, run.symbolFont?.mainFontName).toString().xml()}</w:t>""")
                continue
            }
            val text = StringBuilder()
            fun flush() {
                if (text.isNotEmpty()) emit(xml, format, """<w:t xml:space="preserve">${text.toString().xml()}</w:t>""")
                text.setLength(0)
            }
            fun piece(content: String) { flush(); emit(xml, format, content) }
            run.text().forEach { char ->
                when (char) {
                    '\u0013' -> { flush(); fields += Field() }
                    '\u0014' -> { flush(); fields.lastOrNull()?.let { it.shown = true; it.link = link(it.code.toString()) } }
                    '\u0015' -> { flush(); fields.removeLastOrNull() }
                    else -> if (!isShown()) {
                        fields.last { !it.shown }.code.append(char)
                    } else if (!run.isVanished) when (char) {
                        '\t' -> piece("<w:tab/>")
                        '\u000B' -> piece("<w:br/>")
                        '\u000C' -> if (!range.text().trimEnd('\r').endsWith(char)) piece("""<w:br w:type="page"/>""")
                        '\u0001' -> { flush(); picture(run)?.let { emit(xml, format, it) } }
                        '\u0008' -> { flush(); drawing(run)?.let { emit(xml, format, it) } }
                        '\u0002' -> { flush(); note(run)?.let { emit(xml, "$format<w:vertAlign w:val=\"superscript\"/>", "<w:t>$it</w:t>") } }
                        '\u001E' -> text.append('\u2011')
                        '\u001F', '\u0005', '\u0007', '\r', '\n' -> Unit
                        else -> if (char >= ' ') text.append(if (char in '\uF000'..'\uF0FF') symbol(char, run.fontName) else char)
                    }
                }
            }
            flush()
        }
    }

    private fun isShown() = fields.all { it.shown }

    private fun emit(xml: Appendable, format: String, content: String) {
        val link = fields.lastOrNull { it.link != null }?.link
        if (link != null) xml.append("<w:hyperlink $link>")
        xml.append("<w:r><w:rPr>").append(format).append("</w:rPr>").append(content).append("</w:r>")
        if (link != null) xml.append("</w:hyperlink>")
    }

    private fun link(code: String): String? {
        if (!code.trim().startsWith("HYPERLINK", ignoreCase = true)) return null
        LOCAL.find(code)?.let { return """w:anchor="${it.groupValues[1].xml()}"""" }
        val address = ADDRESS.find(code)?.groupValues?.get(1)?.replace("\\\\", "\\")?.takeIf { it.isNotBlank() } ?: return null
        links += Link("rId${links.size + 1}", "hyperlink", address, external = true)
        return """r:id="${links.last().id}""""
    }

    private fun format(run: CharacterRun) = buildString {
        run.fontName?.takeIf { it.isNotBlank() }?.xml()?.let { append("""<w:rFonts w:ascii="$it" w:hAnsi="$it" w:cs="$it"/>""") }
        if (run.isBold) append("<w:b/>")
        if (run.isItalic) append("<w:i/>")
        if (run.isCapitalized) append("<w:caps/>") else if (run.isSmallCaps) append("<w:smallCaps/>")
        if (run.isStrikeThrough || run.isDoubleStrikeThrough) append("<w:strike/>")
        (color(run.ico24) ?: COLORS.getOrNull(run.color)?.first)?.let { append("""<w:color w:val="$it"/>""") }
        if (run.fontSize > 0) append("""<w:sz w:val="${run.fontSize}"/>""")
        if (run.isHighlighted) COLORS.getOrNull(run.highlightedColor.toInt())?.let { append("""<w:highlight w:val="${it.second}"/>""") }
        if (run.underlineCode != 0) append("""<w:u w:val="single"/>""")
        when (run.subSuperScriptIndex.toInt()) { 1 -> "superscript"; 2 -> "subscript"; else -> null }?.let { append("""<w:vertAlign w:val="$it"/>""") }
    }

    /** Word guarda los colores como azul, verde y rojo; con el byte alto, «automático». */
    private fun color(value: Int): String? =
        if (value ushr 24 != 0) null else hex((value and 0xFF shl 16) or (value and 0xFF00) or (value shr 16 and 0xFF))

    private fun symbol(char: Char, font: String?): Char {
        val code = (char.code and 0xFF).toChar()
        if (char !in '\uF000'..'\uF0FF' && char.code > 0xFF) return char
        return when {
            font == "Symbol" -> GREEK[code] ?: if (code.code < 0x40) code else '•'
            font?.startsWith("Wingdings") == true -> WINGDINGS[code] ?: '•'
            char in '\uF000'..'\uF0FF' -> '•'
            else -> char
        }
    }

    // Imágenes

    private fun picture(run: CharacterRun): String? {
        val table = doc.picturesTable
        if (!table.hasPicture(run)) { if (run.isOle2 || run.isObj) lost = true; return null }
        val picture = runCatching { table.extractPicture(run, true) }.getOrNull() ?: return null
        val content = picture.content?.takeIf { it.isNotEmpty() } ?: return null
        fun size(goal: Int, scale: Int) = goal.toLong() * EMU_PER_TWIP * (if (scale > 0) scale else 1000) / 1000
        return image(content, picture.suggestFileExtension(), size(picture.dxaGoal, picture.horizontalScalingFactor), size(picture.dyaGoal, picture.verticalScalingFactor))
    }

    /** Una figura suelta sobre la página: solo se conserva si es una imagen. */
    private fun drawing(run: CharacterRun): String? {
        val drawing = runCatching { doc.officeDrawingsMain.getOfficeDrawingAt(run.startOffset) }.getOrNull()
        val content = drawing?.let { runCatching { it.pictureData }.getOrNull() }?.takeIf { it.isNotEmpty() }
        if (content == null) { lost = true; return null }
        val width = (drawing.rectangleRight - drawing.rectangleLeft).toLong() * EMU_PER_TWIP
        val height = (drawing.rectangleBottom - drawing.rectangleTop).toLong() * EMU_PER_TWIP
        return image(content, extension(content), width, height)
    }

    private fun extension(data: ByteArray): String {
        fun starts(vararg bytes: Int) = bytes.withIndex().all { (i, byte) -> data.getOrNull(i) == byte.toByte() }
        return when {
            starts(0x89, 'P'.code) -> "png"
            starts(0xFF, 0xD8) -> "jpg"
            starts('G'.code, 'I'.code, 'F'.code) -> "gif"
            starts('B'.code, 'M'.code) -> "bmp"
            starts('I'.code, 'I'.code) || starts('M'.code, 'M'.code) -> "tiff"
            starts(0xD7, 0xCD) -> "wmf"
            else -> "emf"
        }
    }

    private fun image(content: ByteArray, extension: String, width: Long, height: Long): String {
        val id = images.size + 1
        val name = "image$id.${extension.takeIf { it in PackageWriter.IMAGES } ?: extension(content)}"
        images += name to content
        links += Link("rId${links.size + 1}", "image", "media/$name")
        val size = """cx="${width.coerceIn(1, 50_000_000)}" cy="${height.coerceIn(1, 50_000_000)}""""
        return """<w:drawing><wp:inline><wp:extent $size/><wp:docPr id="$id" name="$name"/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="$id" name="$name"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="${links.last().id}"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext $size/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing>"""
    }

    // Notas al pie y al final

    private fun note(run: CharacterRun): String? {
        fun find(all: Notes?, base: Range?): Range? {
            val index = all?.getNoteIndexByAnchorPosition(run.startOffset)?.takeIf { it in 0 until all.notesCount } ?: return null
            val start = base?.startOffset ?: return null
            return Range(start + all.getNoteTextStartOffset(index), start + all.getNoteTextEndOffset(index), doc)
        }
        val text = find(doc.footnotes, doc.footnoteRange) ?: find(doc.endnotes, doc.endnoteRange) ?: return null
        notes += (notes.size + 1).toString() to text
        return notes.last().first
    }

    private fun notes(xml: Appendable) {
        if (notes.isEmpty()) return
        xml.append("""<w:p><w:pPr><w:pBdr><w:top w:val="single" w:sz="4" w:space="1" w:color="auto"/></w:pBdr></w:pPr></w:p>""")
        // Al escribirlas no aparecen más: en una nota no puede haber otra.
        notes.toList().forEach { (number, range) ->
            fields.clear()
            for (i in 0 until range.numParagraphs()) {
                val paragraph = range.getParagraph(i)
                xml.append("<w:p>").append(properties(paragraph))
                if (i == 0) xml.append("""<w:r><w:rPr><w:vertAlign w:val="superscript"/></w:rPr><w:t>$number</w:t></w:r>""")
                runs(xml, paragraph)
                xml.append("</w:p>")
            }
        }
    }

    // Página, estilos y listas

    private fun section(xml: Appendable) {
        val section = doc.range.takeIf { it.numSections() > 0 }?.let { it.getSection(it.numSections() - 1) } ?: return
        if (section.pageWidth <= 0 || section.pageHeight <= 0) return
        xml.append("""<w:sectPr><w:pgSz w:w="${section.pageWidth}" w:h="${section.pageHeight}"/>""")
        xml.append("""<w:pgMar w:top="${section.marginTop}" w:right="${section.marginRight.coerceAtLeast(0)}" w:bottom="${section.marginBottom}" w:left="${section.marginLeft.coerceAtLeast(0)}" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>""")
    }

    private fun styles(xml: Appendable) {
        xml.append("""<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:docDefaults><w:rPrDefault><w:rPr><w:sz w:val="$normalSize"/></w:rPr></w:rPrDefault></w:docDefaults>""")
        xml.append("""<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>""")
        styles.forEach { (index, name) ->
            val outline = if (index in 1..9) """<w:pPr><w:outlineLvl w:val="${index - 1}"/></w:pPr>""" else ""
            xml.append("""<w:style w:type="paragraph" w:styleId="S$index"><w:name w:val="${name.xml()}"/><w:basedOn w:val="Normal"/>$outline</w:style>""")
        }
        xml.append("</w:styles>")
    }

    private fun numbering(xml: Appendable) {
        xml.append("""<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">""")
        lists.forEach { (id, list) ->
            xml.append("""<w:abstractNum w:abstractNumId="$id">""")
            for (level in 0..8) runCatching { level(list, level) }.getOrNull()?.let(xml::append)
            xml.append("</w:abstractNum>")
        }
        lists.keys.forEach { xml.append("""<w:num w:numId="$it"><w:abstractNumId w:val="$it"/></w:num>""") }
        xml.append("</w:numbering>")
    }

    private fun level(list: HWPFList, level: Int): String {
        val char = level.toChar()
        val format = FORMATS[list.getNumberFormat(char)] ?: "decimal"
        val source = list.getNumberText(char).orEmpty()
        // El nivel va como un carácter del 0 al 8 dentro del texto; las viñetas, en fuentes de símbolos.
        val text = if (format == "bullet") source.take(1).map { if (it in '\uF000'..'\uF0FF') BULLETS[it] ?: '•' else if (it == 'o') '◦' else it }.joinToString("")
        else source.map { if (it < '\u0009') "%${it.code + 1}" else it.toString() }.joinToString("")
        return """<w:lvl w:ilvl="$level"><w:start w:val="${list.getStartAt(char)}"/><w:numFmt w:val="$format"/><w:lvlText w:val="${text.xml()}"/><w:lvlJc w:val="left"/></w:lvl>"""
    }

    private companion object {
        val LOCAL = Regex("""\\l\s+"([^"]*)"""")
        val ADDRESS = Regex("""HYPERLINK\s+(?:\\[a-z]\s+)*"([^"]*)"""", RegexOption.IGNORE_CASE)
        val FORMATS = mapOf(
            0 to "decimal", 1 to "upperRoman", 2 to "lowerRoman", 3 to "upperLetter", 4 to "lowerLetter", 5 to "ordinal",
            22 to "decimalZero", 23 to "bullet", 255 to "none",
        )
        val BULLETS = mapOf('\uF0A7' to '▪', '\uF06E' to '■', '\uF071' to '❑', '\uF0FC' to '✓', '\uF0D8' to '➢', '\uF076' to '❖', '\uF02D' to '-')

        /** Los 16 colores fijos de Word: valor y nombre como resaltado. El 0 es «automático». */
        val COLORS = listOf(
            null, "000000" to "black", "0000FF" to "blue", "00FFFF" to "cyan", "00FF00" to "green", "FF00FF" to "magenta", "FF0000" to "red",
            "FFFF00" to "yellow", "FFFFFF" to "white", "000080" to "darkBlue", "008080" to "darkCyan", "008000" to "darkGreen",
            "800080" to "darkMagenta", "800000" to "darkRed", "808000" to "darkYellow", "808080" to "darkGray", "C0C0C0" to "lightGray",
        )
        val WINGDINGS = mapOf(
            '§' to '▪', 'n' to '■', 'q' to '❑', 'o' to '□', 'l' to '●', 'm' to '○', 'u' to '◆', 'v' to '❖', 'Ø' to '➢', 'ü' to '✓',
            'û' to '✗', 'þ' to '☑', '¨' to '□', 'à' to '→', 'è' to '➔', 'ß' to '←', 'J' to '☺', 'L' to '☹', '(' to '☎', '*' to '✉',
        )
        val GREEK = ("ABCDEFGHIKLMNOPQRSTUWXYZ".zip("ΑΒΧΔΕΦΓΗΙΚΛΜΝΟΠΘΡΣΤΥΩΞΨΖ") + "abcdefghiklmnopqrstuwxyz".zip("αβχδεφγηικλμνοπθρστυωξψζ")).toMap() + mapOf(
            '·' to '•', '®' to '→', '¬' to '←', '­' to '↑', '¯' to '↓', '«' to '↔', 'Þ' to '⇒', 'Û' to '⇔', '³' to '≥', '£' to '≤', '¹' to '≠', '±' to '±',
            '´' to '×', '¸' to '÷', '¥' to '∞', '»' to '≈', 'º' to '≡', 'å' to '∑', 'Ö' to '√', 'ò' to '∫', '¶' to '∂', 'Î' to '∈', '"' to '∀', '$' to '∃', '°' to '°',
        )
    }
}
