package dev.aquino.officeviewer.xlsx

import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XlsxReaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
    private val r = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun read(sheet: String): Workbook {
        val file: File = folder.newFile()
        val parts = mapOf(
            "_rels/.rels" to rels("officeDocument" to "xl/workbook.xml"),
            "xl/workbook.xml" to """<workbook $main xmlns:r="$r"><sheets>
                <sheet name="Datos" sheetId="1" r:id="rId0"/><sheet name="Oculta" sheetId="2" state="hidden" r:id="rId0"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to rels(
                "worksheet" to "worksheets/sheet1.xml", "sharedStrings" to "sharedStrings.xml",
                "styles" to "styles.xml", "theme" to "/xl/theme/theme1.xml",
            ),
            "xl/sharedStrings.xml" to """<sst $main><si><t>Hola</t></si><si><r><t>ri</t></r><r><t>co</t></r><rPh><t>no</t></rPh></si></sst>""",
            "xl/theme/theme1.xml" to """<a:theme xmlns:a="a"><a:themeElements><a:clrScheme><a:dk1><a:sysClr lastClr="000000"/></a:dk1>
                <a:lt1><a:sysClr lastClr="FFFFFF"/></a:lt1><a:dk2><a:srgbClr val="112233"/></a:dk2><a:lt2><a:srgbClr val="EEEEEE"/></a:lt2>
                <a:accent1><a:srgbClr val="4080C0"/></a:accent1></a:clrScheme></a:themeElements></a:theme>""",
            "xl/styles.xml" to """<styleSheet $main><numFmts><numFmt numFmtId="164" formatCode="0.0&quot; kg&quot;"/></numFmts>
                <fonts><font/><font><b/><color theme="0"/></font></fonts>
                <fills><fill/><fill><patternFill patternType="solid"><fgColor theme="4" tint="-0.5"/></patternFill></fill></fills>
                <borders><border/></borders><cellXfs><xf/><xf numFmtId="164" fontId="1" fillId="1"/></cellXfs></styleSheet>""",
            "xl/worksheets/sheet1.xml" to """<worksheet $main>$sheet</worksheet>""",
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            parts.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()) }
        }
        return XlsxReader.read(file, Locale.US)
    }

    private fun rels(vararg items: Pair<String, String>) = "<Relationships>" + items.mapIndexed { i, (type, target) ->
        """<Relationship Id="rId$i" Type="$r/$type" Target="$target"/>"""
    }.joinToString("") + "</Relationships>"

    @Test
    fun readsValuesTextsAndStyles() {
        val book = read(
            """<sheetData><row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c t="inlineStr"><is><t>dentro</t></is></c></row>
            <row r="3"><c r="B3" s="1"><f>SUM(1,2)</f><v>3</v></c><c r="C3"><f>A1</f></c><c r="D3" t="e"><v>#N/A</v></c><c r="E3"><f>A1</f><v></v></c></row></sheetData>""",
        )
        assertEquals(listOf("Datos"), book.sheets.map { it.name })
        val rows = book.sheets.single().rows
        assertEquals(listOf("Hola", "rico", "dentro"), (0..2).map { rows[0]!![it]!!.text })
        val sum = rows[2]!![1]!!
        assertEquals("3.0 kg", sum.text)
        assertEquals("SUM(1,2)", sum.formula)
        assertEquals(CellStyle(bold = true, color = 0xFFFFFF, fill = 0x204060), sum.style)
        assertEquals("=A1", rows[2]!![2]!!.text)
        assertEquals("#N/A", rows[2]!![3]!!.text)
        assertEquals("=A1", rows[2]!![4]!!.text)
        assertNull(rows[1])
    }

    @Test
    fun readsLayout() {
        val sheet = read(
            """<sheetViews><sheetView><pane xSplit="1" ySplit="2" state="frozen"/></sheetView></sheetViews>
            <cols><col min="2" max="2" width="10"/><col min="3" max="16384" hidden="1" width="9"/></cols>
            <sheetData><row r="2" ht="30"><c r="C2"><v>1</v></c></row></sheetData><mergeCells><mergeCell ref="A1:B2"/></mergeCells>""",
        ).sheets.single()
        assertEquals(listOf(0.0, 64.0, 139.0, 139.0), sheet.columnStarts.toList())
        assertEquals(listOf(0.0, 20.0, 60.0, 80.0), sheet.rowStarts.toList())
        assertEquals(1 to 2, sheet.frozenColumns to sheet.frozenRows)
        assertEquals(CellRange(0, 0, 1, 1), sheet.mergeAt(1, 1))
        assertNull(sheet.mergeAt(1, 2))
    }

    @Test
    fun findsInReadingOrder() {
        val book = read("""<sheetData><row r="2"><c r="B2" t="s"><v>0</v></c><c r="A2" t="s"><v>0</v></c></row></sheetData>""")
        assertEquals(listOf(CellMatch(0, 1, 0), CellMatch(0, 1, 1)), book.find("hOL"))
        assertTrue(book.find(" ").isEmpty())
    }

    @Test
    fun columnNames() {
        assertEquals(listOf("A", "Z", "AA", "XFD"), listOf(0, 25, 26, 16383).map(::columnName))
    }
}
