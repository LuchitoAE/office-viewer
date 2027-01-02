package dev.aquino.officeviewer.legacy

import dev.aquino.officeviewer.DocumentType
import dev.aquino.officeviewer.copyName
import dev.aquino.officeviewer.xlsx.CellError
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.XlsxReader
import java.io.File
import java.util.Locale
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.hssf.util.HSSFColor.HSSFColorPredefined
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.FormulaError
import org.apache.poi.ss.util.CellRangeAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OldOfficeTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun workbookKeepsValuesFormulasAndFormats() {
        val old = folder.newFile("libro.xls")
        HSSFWorkbook().use { book ->
            val sheet = book.createSheet("Año & más")
            val style = book.createCellStyle().apply {
                setFont(book.createFont().apply { bold = true; color = HSSFColorPredefined.RED.index })
                fillPattern = FillPatternType.SOLID_FOREGROUND
                fillForegroundColor = HSSFColorPredefined.YELLOW.index
                dataFormat = book.createDataFormat().getFormat("0.000")
            }
            val row = sheet.createRow(0)
            row.createCell(0).apply { setCellValue(1.5); cellStyle = style }
            row.createCell(1).setCellValue("<hola>\nadiós")
            row.createCell(2).setCellValue(true)
            row.createCell(3).setCellErrorValue(FormulaError.DIV0.code)
            row.createCell(4).apply { cellFormula = "A1*2&\"x\""; setCellValue("3x") }
            sheet.addMergedRegion(CellRangeAddress(2, 3, 0, 1))
            sheet.createFreezePane(1, 1)
            book.createSheet("Oculta")
            book.setSheetHidden(1, true)
            old.outputStream().use(book::write)
        }
        assertEquals(OldFormat.EXCEL, oldFormat(old))
        val new = File(folder.root, "libro.xlsx")
        assertFalse(modernize(old, new))
        val book = XlsxReader.read(new, Locale.US)
        assertEquals(listOf("Año & más"), book.sheets.map { it.name }) // La oculta no se muestra.
        val cells = book.sheets[0].rows.getValue(0)
        assertEquals("1.500", cells.getValue(0).text)
        assertEquals(CellStyle(bold = true, color = 0xFF0000, fill = 0xFFFF00, size = cells.getValue(0).style.size), cells.getValue(0).style)
        assertEquals("<hola>\nadiós", cells.getValue(1).text)
        assertEquals(true, cells.getValue(2).value)
        assertEquals(CellError("#DIV/0!"), cells.getValue(3).value)
        assertEquals("A1*2&\"x\"" to "3x", cells.getValue(4).let { it.formula to it.text })
        val layout = book.sheets[0].layout
        assertEquals(1 to 1, layout.frozenRows to layout.frozenColumns)
        assertEquals(3, layout.merges.single().bottom)
    }

    @Test
    fun protectedFilesAreToldApart() {
        val file = folder.newFile()
        POIFSFileSystem().use { system ->
            system.root.createDocument("EncryptedPackage", byteArrayOf(1).inputStream())
            file.outputStream().use(system::writeFilesystem)
        }
        assertEquals(OldFormat.PROTECTED, oldFormat(file))
        val error = assertThrows(OldOfficeException::class.java) { modernize(file, File(folder.root, "no")) }
        assertEquals(OldOfficeException.Problem.PROTECTED, error.problem)
    }

    @Test
    fun copiesTakeTheNewExtension() {
        assertEquals("carta (editado).docx", copyName("carta.doc", "(editado)", DocumentType.WORD.extension))
        assertEquals("carta (editado).docx", copyName("carta.docx", "(editado)", DocumentType.WORD.extension))
        assertEquals("gastos (editado).xlsx", copyName("gastos.XLS", "(editado)", DocumentType.EXCEL.extension))
    }

    @Test
    fun whatXmlForbidsIsRemoved() {
        assertEquals("a&lt;b&amp;\u00F1 \uD83D\uDE00", "a<b&\u0007\u00F1 \uD83D\uDE00\uD83D".xml())
        assertTrue("\u0001\uFFFF".xml().isEmpty())
    }
}
