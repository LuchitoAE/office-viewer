package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.Xml
import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class TextEditTest {
    private fun body(content: String): Element =
        Xml.parse("""<p:txBody xmlns:p="p" xmlns:a="a" xmlns:r="r"><a:bodyPr/><a:lstStyle/>$content</p:txBody>""").documentElement

    /** Cada tramo como "formato:texto", con los párrafos separados por "|". */
    private fun Element.shown() = kids("p").joinToString("|") { p ->
        p.kids().filter { it.localName in listOf("r", "br", "fld") }.joinToString(" ") {
            if (it.localName == "br") "br" else {
                val rPr = it.kid("rPr")
                val format = listOf("b", "i", "sz").filter { name -> rPr?.hasAttribute(name) == true }.joinToString("") { name -> name + rPr!!.getAttribute(name) }
                (if (it.localName == "fld") "fld" else "") + format + ":" + it.kid("t")!!.textContent
            }
        }
    }

    private val mixed = """<a:p><a:pPr lvl="1"/><a:r><a:rPr b="1"/><a:t>Hola </a:t></a:r><a:r><a:rPr i="1"/><a:t>mundo</a:t></a:r><a:br/><a:fld type="slidenum"><a:t>12</a:t></a:fld></a:p>
        <a:p><a:r><a:t>Fin</a:t></a:r><a:endParaRPr sz="900"/></a:p>"""

    @Test
    fun readsParagraphsAndBreaksAsLines() = assertEquals("Hola mundo\n12\nFin", BoxText(body(mixed)).text)

    @Test
    fun typingKeepsTheFormatOfEachPiece() {
        val body = body(mixed)
        BoxText(body).replace("Hola gran mundo cruel\n12\nFin.")
        // El cambio va del primer carácter distinto al último; lo de alrededor conserva sus tramos.
        assertEquals("Hola gran mundo cruel\n12\nFin.", BoxText(body).text)
        assertTrue(body.shown().startsWith("b1:Hola "))
        assertTrue(body.shown().endsWith(":Fin."))
    }

    @Test
    fun enterAddsAParagraphLikeTheOneItSplits() {
        val body = body(mixed)
        BoxText(body).replace("Hola\n mundo\n12\nFin")
        assertEquals("b1:Hola|b1:  i1:mundo br fld:12|:Fin", body.shown())
        assertEquals(listOf("1", "1", null), body.kids("p").map { it.kid("pPr")?.getAttribute("lvl") })
    }

    @Test
    fun deletingEverythingKeepsTheFormatForWhatComesNext() {
        val body = body(mixed)
        val text = BoxText(body)
        text.replace("")
        assertEquals(1, body.kids("p").size)
        text.replace("Nuevo")
        assertEquals("Nuevo", BoxText(body).text)
    }

    @Test
    fun halfDeletedFieldBecomesText() {
        val body = body(mixed)
        BoxText(body).replace("Hola mundo\n1\nFin")
        assertEquals("b1:Hola  i1:mundo br :1|:Fin", body.shown())
    }

    @Test
    fun formatsOnlyTheSelection() {
        val body = body(mixed)
        BoxText(body).format(3, 7, TextChange(bold = true, size = 20f, color = 0xC00000))
        assertEquals("b1:Hol b1sz2000:a  b1i1sz2000:mu i1:ndo br fld:12|:Fin", body.shown())
        val properties = body.kids("p")[0].kids("r")[1].kid("rPr")!!
        assertEquals("C00000", properties.kid("solidFill")!!.kid("srgbClr")!!.getAttribute("val"))
        assertNull(body.kids("p")[0].kids("r")[0].kid("rPr")!!.kid("solidFill"))
    }

    @Test
    fun formatsEverythingIncludingWhatIsTypedLater() {
        val body = body(mixed)
        BoxText(body).apply { format(0, text.length, TextChange(bold = true)) }
        assertEquals("b1:Hola  b1i1:mundo br fldb1:12|b1:Fin", body.shown())
        assertEquals("1", body.kids("p")[1].kid("endParaRPr")!!.getAttribute("b"))
    }

    @Test
    fun nothingChangesIfTheTextIsTheSame() {
        val body = body(mixed)
        val before = body.shown()
        BoxText(body).replace("Hola mundo\n12\nFin")
        assertEquals(before, body.shown())
    }

    @Test
    fun formulasAreNotEditable() {
        assertTrue(BoxText.canEdit(body(mixed)))
        assertFalse(BoxText.canEdit(body("<a:p><a:m/></a:p>")))
        assertFalse(BoxText.canEdit(body("")))
    }
}
