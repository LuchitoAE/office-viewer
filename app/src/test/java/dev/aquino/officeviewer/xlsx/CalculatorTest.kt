package dev.aquino.officeviewer.xlsx

import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CalculatorTest {
    /** Una hoja a partir de "A1" → número, texto o "=fórmula". */
    private fun book(vararg cells: Pair<String, Any>, names: Map<String, String> = emptyMap(), layout: SheetLayout = SheetLayout()): Workbook {
        val rows = HashMap<Int, HashMap<Int, SheetCell>>()
        cells.forEach { (at, value) ->
            val (row, column) = XlsxReader.parseReference(at)!!
            rows.getOrPut(row) { HashMap() }[column] =
                if (value is String && value.startsWith("=")) SheetCell(value, CellStyle(), formula = value.drop(1)) else cell(value)
        }
        return Workbook(listOf(Sheet("Hoja", rows, layout)), listOf(CellFormat(CellStyle(), NumberFormat("General", Locale.US))), names = names, locale = Locale.US)
    }

    private fun cell(value: Any) = SheetCell(value.toString(), CellStyle(), value is Double, value = value)

    private fun Workbook.calculate(formula: String): Any = Evaluator(this, Resolver(this), { LocalDateTime.of(2026, 12, 27, 12, 0) }) {
        cell(it)?.value
    }.evaluate(parseFormula(formula), CellPos(0, 50, 50))

    private fun at(reference: String) = XlsxReader.parseReference(reference)!!.let { (row, column) -> CellPos(0, row, column) }

    @Test
    fun followsExcelRules() {
        val book = book("A1" to 2.0, "A2" to 3.0, "A3" to "x", "B1" to "ana", "B2" to "Eva", "B3" to "ana")
        mapOf(
            "-2^2" to 4.0, "2+3*4%" to 2.12, "0.3-0.1-0.2" to 0.0, "\"a\"&1.5" to "a1.5", "\"a\"=\"A\"" to true, "C9=0" to true,
            "SUM(A:A)" to 5.0, "SUM(A1:A3,\"4\")" to 9.0, "A1+A3" to CellError.VALUE, "1/0" to CellError.DIV, "IFERROR(1/0,7)" to 7.0,
            "COUNTIF(B:B,\"ana\")" to 2.0, "SUMIF(B1:B2,\"e*\",A1:A2)" to 3.0, "COUNTIF(A1:A5,\"\")" to 2.0, "COUNTIF(A:A,\">2\")" to 1.0,
            "VLOOKUP(3,A1:B3,2,FALSE)" to "Eva", "VLOOKUP(2.5,A1:B2,2)" to "ana", "MATCH(\"eva\",B1:B3,0)" to 2.0,
            "INDEX(A1:B3,2,2)" to "Eva", "ROUND(1.005,2)" to 1.01, "ROUND(-2.5,0)" to -3.0, "IF(A1>1,\"sí\",\"no\")" to "sí",
            "DATE(2024,14,1)" to 45689.0, "YEAR(45689)" to 2025.0, "TODAY()" to 46383.0, "EOMONTH(DATE(2024,1,31),1)" to 45351.0,
            "SUBTOTAL(9,A1:A3)" to 5.0, "Otra!A1" to CellError.REF, "MID(\"hola\",2,2)" to "ol", "XLOOKUP(\"eva\",B1:B3,A1:A3)" to 3.0,
        ).forEach { (formula, expected) -> assertEquals(formula, expected, book.calculate(formula)) }
    }

    @Test
    fun refusesWhatItCannotCalculate() {
        val book = book("A1" to 2.0, "A2" to 1.0)
        listOf("A1:A2+1", "INDIRECT(\"A1\")", "SIN(1,2)", "{1,2}", "[1]Otro!A1", "\"3/4/2020\"+1", "VLOOKUP(1,A1:A2,1)").forEach {
            assertThrows(it, NotCalculable::class.java) { book.calculate(it) }
        }
    }

    @Test
    fun understandsNamesAndTables() {
        val table = Table("Ventas", CellRange(0, 0, 3, 1), 1, 1, listOf("Mes", "Total"))
        val book = book(
            "B2" to 5.0, "B3" to 6.0, "B4" to 11.0, "D1" to 0.5,
            names = mapOf("IVA" to "Hoja!\$D\$1", "RARO" to "Hoja!D1"), layout = SheetLayout(tables = listOf(table)),
        )
        assertEquals(11.0, book.calculate("SUM(Ventas[Total])"))
        assertEquals(2.5, book.calculate("B2*iva"))
        assertThrows(NotCalculable::class.java) { book.calculate("raro") }
        val row = Evaluator(book, Resolver(book)) { book.cell(it)?.value }.evaluate(parseFormula("Ventas[[#This Row],[Total]]*2"), CellPos(0, 2, 5))
        assertEquals(12.0, row)
    }

    @Test
    fun shiftsRepeatedFormulas() {
        assertEquals("SUM(\$A3:C\$1,'A1 b'!D4)&\"A1\"+LOG10(C2)", shiftFormula("SUM(\$A2:B\$1,'A1 b'!C3)&\"A1\"+LOG10(B1)", 1, 1))
        assertEquals("C:C+4:4+Ventas[A1]", shiftFormula("B:B+2:2+Ventas[A1]", 2, 1))
    }

    @Test
    fun recalculatesOnlyWhatDepends() {
        val start = book("A1" to 1.0, "A2" to "=A1*2", "A3" to "=SUM(A1:A2)", "C1" to 9.0, "C2" to "=C1", "D1" to "=RARA(A1)", "D2" to "=D1+1")
        val all = Recalculator(start).recalculate(start, emptyMap())
        val book = start.with(all.changes)
        assertEquals(listOf(2.0, 3.0, 9.0), listOf("A2", "A3", "C2").map { book.cell(at(it))?.value })
        assertEquals("=RARA(A1)", book.cell(at("D1"))?.text)

        val engine = Recalculator(book)
        val change = mapOf(at("A1") to cell(5.0))
        val result = engine.recalculate(book.with(change), change)
        assertEquals(setOf("A1", "A2", "A3").map(::at).toSet(), result.changes.keys)
        assertEquals(15.0, result.changes[at("A3")]?.value)
        assertTrue(result.circular.isEmpty())

        val loop = mapOf(at("A1") to SheetCell("", CellStyle(), formula = "A3"))
        assertTrue(at("A1") in engine.recalculate(book.with(loop), loop).circular)
    }

    @Test
    fun longChainsDoNotOverflow() {
        val rows = (0 until 20_000).associateWith { row ->
            mapOf(0 to cell(1.0), 1 to SheetCell("", CellStyle(), formula = if (row == 0) "A1" else "B$row+A${row + 1}"))
        }
        val book = Workbook(listOf(Sheet("H", rows, SheetLayout())))
        assertEquals(20_000.0, Recalculator(book).recalculate(book, emptyMap()).changes[CellPos(0, 19_999, 1)]?.value)
    }

    @Test
    fun translatesTypedFormulas() {
        assertEquals("SUM(A1:B2,1.5)", typedFormula("suma(a1:b2;1,5)"))
        assertEquals("ROUND(A1*1,5)+1.5", typedFormula("REDONDEAR(A1*1,5)+1,5"))
        assertEquals("IF('Mi hoja'!A1=\"si;a\",TRUE,0)", typedFormula("SI('Mi hoja'!A1=\"si;a\";VERDADERO;0)"))
        assertEquals("_xlfn.IFNA(A1,0)", typedFormula("SI.ND(A1;0)"))
    }

    @Test
    fun readsTypedValues() {
        val spain = InputReader(Locale.forLanguageTag("es-ES")) { LocalDate.of(2026, 12, 27) }
        val mexico = InputReader(Locale.forLanguageTag("es-MX")) { LocalDate.of(2026, 12, 27) }
        fun InputReader.value(text: String) = read(text, null).value
        assertEquals(listOf(1234.56, 1500.0, 1.5, 1.5, -3.0), listOf("1.234,56", "1.500", "1,5", "1.5", "-3").map { spain.value(it) })
        assertEquals(listOf(1234.56, 1500.0, 1.5, 0.125), listOf("1,234.56", "1,500", "1.5", "12.5%").map { mexico.value(it) })
        assertEquals(12.0, mexico.value("$12"))
        listOf("007", "hola", "1.2.3", "31/02/2026", "12345678901234567").forEach { assertEquals(it, spain.value(it)) }
        assertEquals("12", spain.value("'12"))
        assertEquals(46381.0, spain.value("25/12/2026"))
        assertEquals(46381.0, spain.value("25/12"))
        assertEquals(46381.5, spain.value("2026-12-25 12:00"))
        assertNull(spain.value(""))
        assertThrows(FormulaException::class.java) { spain.read("=NOEXISTE(1)", null) }
        assertThrows(FormulaException::class.java) { spain.read("=SUMA(1;", null) }
        val percent = NumberFormat("0%", Locale.US)
        assertEquals(0.12, mexico.read("12", percent).value)
    }

    @Test
    fun offersTextThatGivesTheSameValue() {
        val reader = InputReader(Locale.forLanguageTag("es-ES"))
        fun text(value: Any, code: String = "General") = reader.editText(cell(value), NumberFormat(code, Locale.US))
        assertEquals("1234,5678", text(1234.5678, "0.0"))
        assertEquals("12,5%", text(0.125, "0%"))
        assertEquals("25/12/2026", text(46381.0, "d-mmm"))
        assertEquals("0,1", text(0.1))
        assertEquals("'12", text("12"))
        assertEquals("hola", text("hola"))
        assertEquals("VERDADERO", text(true))
    }
}
