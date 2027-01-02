package dev.aquino.officeviewer

import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.xlsx.CellPos
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.FormatChange
import dev.aquino.officeviewer.xlsx.Paint
import dev.aquino.officeviewer.xlsx.XlsxReader
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExcelSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
    private val r = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun open(sheet: String): ExcelSession {
        val file = folder.newFile()
        val parts = mapOf(
            "[Content_Types].xml" to """<Types><Override PartName="/xl/workbook.xml"/><Override PartName="/xl/calcChain.xml" ContentType="c"/></Types>""",
            "_rels/.rels" to """<Relationships><Relationship Id="a" Type="$r/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<x:workbook xmlns:x="${main.substringAfter('"').dropLast(1)}" xmlns:r="$r"><x:sheets><x:sheet name="H" r:id="a"/></x:sheets></x:workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="a" Type="$r/worksheet" Target="s.xml"/>
                <Relationship Id="b" Type="$r/styles" Target="styles.xml"/><Relationship Id="c" Type="$r/calcChain" Target="calcChain.xml"/></Relationships>""",
            "xl/calcChain.xml" to "<calcChain/>",
            "xl/styles.xml" to """<styleSheet $main><fonts/><cellXfs count="2"><xf numFmtId="0"/><xf numFmtId="9" fontId="0"><alignment horizontal="center"/></xf></cellXfs></styleSheet>""",
            "xl/s.xml" to """<?xml version="1.0"?><worksheet $main><dimension ref="A1:B3"/><!-- <sheetData> --><sheetData>$sheet</sheetData><otra dato="1"/></worksheet>""",
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            parts.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()) }
        }
        return ExcelSession(XlsxReader.read(file, Locale.US), file, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
            .apply { startEditing() }
    }

    private fun at(cell: String) = XlsxReader.parseReference(cell)!!.let { (row, column) -> CellPos(0, row, column) }
    private fun ExcelSession.write(cell: String, text: String) {
        tap(at(cell))
        onInputChange(TextFieldValue(text, TextRange(text.length)))
        commit()
    }
    private fun ExcelSession.text(cell: String) = workbook.cell(at(cell))?.text
    private fun ExcelSession.saved(): Pair<File, String> {
        val out = File(folder.root, "copia.xlsx")
        write(out)
        onSaved()
        return out to ZipFile(out).use { zip -> zip.getInputStream(zip.getEntry("xl/s.xml")).reader().readText() }
    }

    private val data = """<row r="1" spans="1:2"><c r="A1"><v>2</v></c><c r="B1"><f t="shared" ref="B1:B2" si="0">A1*2</f><v>4</v></c></row>
        <row r="2"><c r="A2"><v>3</v></c><c r="B2"><f t="shared" si="0"/><v>6</v></c></row>
        <row r="3"><c r="B3"><f>SUM(B1:B2)</f><v>10</v></c><c r="D3" s="1"/></row>"""

    @Test
    fun formatAfterTypingIsNoticedByTheDraft() {
        val session = open("""<row r="1"><c r="A1"><v>1</v></c></row>""")
        val revision = derivedStateOf { System.identityHashCode(session.revision) }
        session.tap(CellPos(0, 0, 0))
        session.onInputChange(TextFieldValue("5"))
        val typed = revision.value
        session.commit()
        val applied = revision.value
        assertNotEquals(typed, applied)
        session.format(FormatChange(bold = true))
        assertNotEquals(applied, revision.value)
    }

    @Test
    fun editsRecalculatesAndSaves() {
        val session = open(data)
        session.write("A1", "5")
        assertEquals(listOf("10", "16"), listOf("B1", "B3").map { session.text(it) })
        session.write("A5", "a<b")
        session.write("D3", "50")
        assertEquals("50%", session.text("D3"))
        assertTrue(session.unsaved)
        val (file, xml) = session.saved()
        assertFalse(session.unsaved)
        // Lo no tocado sigue igual, y la fórmula repetida conserva su forma.
        assertTrue(xml.endsWith("<otra dato=\"1\"/></worksheet>"))
        assertTrue("""<c r="A2"><v>3</v></c><c r="B2"><f t="shared" si="0"/><v>6</v></c>""" in xml)
        assertTrue("""<f t="shared" ref="B1:B2" si="0">A1*2</f><v>10</v>""" in xml)
        assertTrue("""<dimension ref="A1:D5"/>""" in xml)
        ZipFile(file).use { zip ->
            assertNull(zip.getEntry("xl/calcChain.xml"))
            fun read(name: String) = zip.getInputStream(zip.getEntry(name)).reader().readText()
            assertFalse("calcChain" in read("[Content_Types].xml") + read("xl/_rels/workbook.xml.rels"))
            assertTrue("""</x:sheets><x:calcPr fullCalcOnLoad="1"""" in read("xl/workbook.xml").replace(" calcId=\"0\"", ""))
        }
    }

    @Test
    fun replacingARepeatedFormulaKeepsTheOthers() {
        val session = open(data)
        session.write("B1", "1")
        assertEquals("7", session.text("B3"))
        val (file, xml) = session.saved()
        assertTrue("""<c r="B2"><f>A2*2</f><v>6</v></c>""" in xml)
        assertEquals("A2*2", XlsxReader.read(file, Locale.US).cell(at("B2"))?.formula)
    }

    @Test
    fun undoAndRedo() {
        val session = open(data)
        session.write("A1", "5")
        session.write("A2", "")
        assertEquals("10", session.text("B3"))
        session.undo()
        assertEquals("16", session.text("B3"))
        session.undo()
        assertEquals("10", session.text("B3"))
        assertFalse(session.unsaved)
        session.redo()
        assertEquals("16", session.text("B3"))
        session.write("A2", "1")
        assertEquals("12", session.text("B3"))
        assertFalse(session.canRedo)
    }

    @Test
    fun rejectsBadAndCircularFormulas() {
        val session = open(data)
        session.write("A1", "=suma(")
        assertEquals(R.string.cell_bad_formula, session.problem)
        session.tap(at("A2"))
        assertEquals(at("A1"), session.active)
        session.write("A1", "=B3")
        session.commit()
        assertEquals(R.string.cell_circular, session.problem)
        session.cancelTyping()
        session.write("A2", "4")
        assertEquals("12", session.text("B3"))
    }

    @Test
    fun tappingCompletesAFormula() {
        val session = open(data)
        session.tap(at("C1"))
        session.onInputChange(TextFieldValue("=SUMA(", TextRange(6)))
        session.tap(at("A1"))
        assertEquals("=SUMA(A1", session.input.text)
        session.onInputChange(TextFieldValue("=SUMA(A1:", TextRange(9)))
        session.tap(at("A2"))
        session.onInputChange(TextFieldValue(session.input.text + ")", TextRange(12)))
        session.next()
        assertEquals("5", session.text("C1"))
        assertEquals(at("C2"), session.active)
    }

    @Test
    fun addsDateAndCurrencyFormats() {
        val session = open(data)
        session.write("C1", "12/25/2026")
        session.write("C2", "$3.5")
        session.write("D3", "")
        assertEquals("12/25/26", session.text("C1"))
        assertEquals("$3.50", session.text("C2"))
        val copy = XlsxReader.read(session.saved().first, Locale.US)
        assertEquals(listOf("12/25/26", "$3.50"), listOf("C1", "C2").map { copy.cell(at(it))?.text })
        assertEquals(1, copy.all[0].formatAt(2, 3))
    }

    @Test
    fun undoDropsWhatIsBeingTyped() {
        val session = open(data)
        session.tap(at("A1"))
        session.onInputChange(TextFieldValue("9", TextRange(1)))
        assertTrue(session.unsaved)
        session.undo()
        assertFalse(session.unsaved)
        assertEquals("2", session.input.text)
    }

    @Test
    fun respectsProtection() {
        val session = open(data + "</sheetData><sheetProtection sheet=\"1\"/><sheetData>")
        session.tap(at("A1"))
        assertTrue(session.blocked)
    }

    @Test
    fun aRecoveredDraftIsStillUnsavedAndKeepsWhatWasBeingTyped() {
        val session = open(data)
        session.write("A1", "5")
        session.tap(at("A2"))
        session.onInputChange(TextFieldValue("=A1*", TextRange(4)))
        val file = folder.newFile()
        session.draft()(file)
        val recovered = ExcelSession(
            XlsxReader.read(file, Locale.US), file, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            recovered = true, typed = session.halfTyped,
        )
        assertEquals("10", recovered.text("B1"))
        assertEquals("=A1*", recovered.input.text)
        recovered.cancelTyping()
        assertTrue(recovered.unsaved)
        recovered.saved()
        assertFalse(recovered.unsaved)
    }

    @Test
    fun formatsCellsAndUndoes() {
        val session = open(data)
        session.tap(at("A1"))
        session.selectTo(at("C2")) // la C está vacía
        session.format(FormatChange(bold = true, fill = Paint(0xFFEB3B), code = "0.00"))
        session.format(FormatChange(bold = false, italic = true, color = Paint(0xC00000), align = CellStyle.Align.CENTER))
        assertEquals(listOf("2.00", "6.00"), listOf("A1", "B2").map { session.text(it) })
        val (file, xml) = session.saved()
        assertTrue(xml, "<c s=\"3\" r=\"A1\"><v>2</v></c>" in xml)
        val saved = XlsxReader.read(file, Locale.US)
        val style = saved.cell(at("B2"))!!.style
        assertEquals(CellStyle(italic = true, color = 0xC00000, fill = 0xFFEB3B, align = CellStyle.Align.CENTER), style)
        assertEquals("A2*2", saved.cell(at("B2"))!!.formula)
        session.format(FormatChange(fill = Paint(null)))
        session.saved()
        session.undo()
        session.undo()
        session.undo()
        assertEquals("2", session.text("A1"))
        assertEquals(CellStyle(), session.workbook.cell(at("A1"))!!.style)
    }

    @Test
    fun insertsAndDeletesRowsBetweenOtherChanges() {
        val session = open(data)
        session.write("A1", "5")
        session.tap(at("A2"))
        session.insertRows(below = false)
        assertEquals(listOf("5", null, "3", "16"), listOf("A1", "A2", "A3", "B4").map { session.text(it) })
        assertEquals("SUM(B1:B3)", session.workbook.cell(at("B4"))!!.formula)
        session.write("B2", "100")
        assertEquals("116", session.text("B4"))
        val (file, _) = session.saved()
        assertFalse(session.unsaved)
        assertEquals("116", XlsxReader.read(file, Locale.US).cell(at("B4"))!!.text)
        session.tap(at("A1"))
        session.deleteRows()
        assertEquals(listOf("100", "6", "106"), listOf("B1", "B2", "B3").map { session.text(it) })
        repeat(3) { session.undo() }
        assertEquals(listOf("5", "3", "16"), listOf("A1", "A2", "B3").map { session.text(it) })
        session.undo()
        assertEquals("10", session.text("B3"))
        repeat(4) { session.redo() }
        assertEquals("106", session.text("B3"))
        assertEquals("106", XlsxReader.read(session.saved().first, Locale.US).cell(at("B3"))!!.text)
    }

    @Test
    fun deletingWhatAFormulaReadsBreaksIt() {
        val session = open("""<row r="1"><c r="A1"><v>2</v></c></row><row r="2"><c r="A2"><f>A1+1</f><v>3</v></c></row>""")
        session.tap(at("A1"))
        session.deleteRows()
        assertEquals("#REF!", session.text("A1"))
        assertEquals("#REF!+1", session.workbook.cell(at("A1"))!!.formula)
    }
}
