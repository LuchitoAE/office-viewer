package dev.aquino.officeviewer.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordContentTest {
    private fun content(body: String): WordContent {
        val ns = """xmlns:w="$W" xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math""" +
            """" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main""" +
            """" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006""""
        val parts = linkedMapOf("word/document.xml" to "<w:document $ns><w:body>$body</w:body></w:document>".toByteArray())
        return WordContent(Docx.read(parts))
    }

    private fun p(text: String) = "<w:p><w:r><w:t>$text</w:t></w:r></w:p>"

    @Test
    fun tablesBecomeOneItemPerRow() {
        val row = "<w:tr><w:tc>${p("a")}</w:tc><w:tc>${p("b")}</w:tc></w:tr>"
        val items = content(p("uno") + "<w:tbl>$row$row</w:tbl>" + p("dos")).items
        assertEquals(4, items.size)
        assertEquals(1, (items[2] as WordItem.Row).index)
    }

    @Test
    fun findsEveryMatchIgnoringCaseAlsoInTables() {
        val content = content(p("Casa y casa") + "<w:tbl><w:tr><w:tc>${p("CASA")}</w:tc></w:tr></w:tbl>")
        val found = content.find(" casa ")
        assertEquals(listOf(0 to 0..3, 0 to 7..10, 1 to 0..3), found.map { it.item to it.range })
        assertTrue(content.find("  ").isEmpty())
    }

    @Test
    fun textBoxIsShownOnceBetweenTheTextAroundIt() {
        val box = "<w:txbxContent>${p("dentro")}</w:txbxContent>"
        val para = content(
            "<w:p><w:r><w:t>antes</w:t></w:r><w:r><mc:AlternateContent><mc:Choice>$box</mc:Choice>" +
                "<mc:Fallback>$box</mc:Fallback></mc:AlternateContent></w:r><w:r><w:t>después</w:t></w:r></w:p>",
        ).doc.body.paragraphs.single()
        val segments = para.segments()
        assertEquals(3, segments.size)
        assertEquals("antes", (segments[0] as Segment.Text).let { para.text.substring(it.start, it.end) })
        assertEquals(Segment.TextBox("dentro"), segments[1])
        assertEquals("después", (segments[2] as Segment.Text).let { para.text.substring(it.start, it.end) })
    }

    @Test
    fun chartsAreMarkedAndFieldCodesStayHidden() {
        val chart = content("<w:p><w:r><w:drawing><a:graphicData/></w:drawing></w:r></w:p>")
        assertEquals(listOf(Segment.Unsupported), chart.doc.body.paragraphs.single().segments())
        val field = content("<w:p><w:r><w:instrText>PAGE</w:instrText></w:r><w:r><w:t>7</w:t></w:r></w:p>")
        assertEquals(listOf(Segment.Text(0, 2)), field.doc.body.paragraphs.single().segments())
    }

    @Test
    fun formulasKeepTheirText() {
        val para = content("<w:p><m:oMath><m:r><m:t>x+1</m:t></m:r></m:oMath></w:p>").doc.body.paragraphs.single()
        assertTrue(Segment.Formula("x+1") in para.segments())
    }
}
