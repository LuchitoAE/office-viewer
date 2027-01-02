package dev.aquino.officeviewer.xlsx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RowShiftTest {
    private val insert = RowShift("Mi hoja", 4, 2) // delante de la fila 5
    private val delete = RowShift("Mi hoja", 4, -2) // las filas 5 y 6

    @Test
    fun movesReferencesToTheSheet() {
        fun check(formula: String, inserted: String, deleted: String, own: String = "Mi hoja") {
            assertEquals(inserted, insert.formula(formula, own))
            assertEquals(deleted, delete.formula(formula, own))
        }
        check("SUM(A1:A10)+\$B\$7", "SUM(A1:A12)+\$B\$9", "SUM(A1:A8)+\$B\$5")
        check("A5&\"A5\"", "A7&\"A5\"", "#REF!&\"A5\"")
        check("SUM(A5:A6,4:5,B:B)", "SUM(A7:A8,4:7,B:B)", "SUM(#REF!,4:4,B:B)")
        check("'mi hoja'!C6+C6", "'mi hoja'!C8+C6", "'mi hoja'!#REF!+C6", own = "Otra")
        check("Otra!C6+[1]Otra!C6", "Otra!C6+[1]Otra!C6", "Otra!C6+[1]Otra!C6")
        check("LOG10(A9)", "LOG10(A11)", "LOG10(A7)")
    }

    @Test
    fun movesRanges() {
        assertEquals(CellRange(3, 0, 11, 0), insert.move(CellRange(3, 0, 9, 0)))
        assertEquals(CellRange(4, 0, 4, 0), delete.move(CellRange(5, 0, 6, 0)))
        assertNull(delete.move(CellRange(4, 0, 5, 0)))
    }

    @Test
    fun rewritesXmlAttributesInPlace() {
        assertEquals("<c r=\"B2\" s='1'/>", withAttribute("<c r=\"A1\" s='1'/>", "r", "B2"))
        assertEquals("<c s=\"3\"/>", withAttribute("<c/>", "s", "3"))
        assertEquals("<c xr=\"1\"/>", withoutAttribute("<c xr=\"1\" r=\"2\"/>", "r"))
        assertEquals("a\nb<&ñ", unescape("a\r\nb&lt;&amp;&#xF1;"))
    }
}
