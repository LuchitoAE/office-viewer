package dev.aquino.officeviewer.pptx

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

class PptxReaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val spaces = """xmlns:p="p" xmlns:a="a" xmlns:c="c" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships""""

    /** Los tamaños van en puntos: 12.700 unidades cada uno. */
    private fun box(x: Int, y: Int, width: Int, height: Int, more: String = "") =
        """<a:xfrm $more><a:off x="${x * 12700}" y="${y * 12700}"/><a:ext cx="${width * 12700}" cy="${height * 12700}"/></a:xfrm>"""

    private fun rels(vararg targets: Pair<String, String>) = targets.withIndex().joinToString("", "<Relationships>", "</Relationships>") { (i, it) ->
        """<Relationship Id="rId$i" Type="x/${it.first}" Target="${it.second}"/>"""
    }

    private fun read(slide: String, chart: String = "<c:chartSpace $spaces/>"): Slide {
        val master = """<p:sldMaster $spaces><p:cSld><p:bg><p:bgPr><a:solidFill><a:schemeClr val="bg1"/></a:solidFill></p:bgPr></p:bg><p:spTree>
            <p:sp><p:nvSpPr><p:cNvPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:spPr>${box(10, 10, 300, 50)}</p:spPr>
              <p:txBody><a:bodyPr anchor="b"/><a:p/></p:txBody></p:sp>
            <p:sp><p:nvSpPr><p:cNvPr/><p:nvPr/></p:nvSpPr><p:spPr>${box(0, 390, 720, 15)}<a:solidFill><a:schemeClr val="accent1"/></a:solidFill></p:spPr></p:sp>
            </p:spTree></p:cSld><p:clrMap bg1="lt1" tx1="dk1"/>
            <p:txStyles><p:titleStyle><a:lvl1pPr algn="ctr"><a:defRPr sz="4400" b="1"><a:latin typeface="+mj-lt"/></a:defRPr></a:lvl1pPr></p:titleStyle></p:txStyles></p:sldMaster>"""
        val parts = mapOf(
            "_rels/.rels" to rels("officeDocument" to "ppt/presentation.xml"),
            "ppt/presentation.xml" to """<p:presentation $spaces><p:sldIdLst><p:sldId r:id="rId0"/></p:sldIdLst><p:sldSz cx="9144000" cy="5143500"/></p:presentation>""",
            "ppt/_rels/presentation.xml.rels" to rels("slide" to "slides/slide1.xml"),
            "ppt/slides/slide1.xml" to """<p:sld $spaces><p:cSld><p:spTree>$slide</p:spTree></p:cSld></p:sld>""",
            "ppt/slides/_rels/slide1.xml.rels" to rels("slideLayout" to "../slideLayouts/slideLayout1.xml", "chart" to "../charts/chart1.xml"),
            "ppt/slideLayouts/slideLayout1.xml" to """<p:sldLayout $spaces><p:cSld><p:spTree>
                <p:sp><p:nvSpPr><p:cNvPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:spPr/></p:sp></p:spTree></p:cSld></p:sldLayout>""",
            "ppt/slideLayouts/_rels/slideLayout1.xml.rels" to rels("slideMaster" to "../slideMasters/slideMaster1.xml"),
            "ppt/slideMasters/slideMaster1.xml" to master,
            "ppt/slideMasters/_rels/slideMaster1.xml.rels" to rels("theme" to "../theme/theme1.xml"),
            "ppt/theme/theme1.xml" to """<a:theme $spaces><a:themeElements><a:clrScheme><a:dk1><a:srgbClr val="101010"/></a:dk1><a:lt1><a:srgbClr val="FFFFFF"/></a:lt1>
                <a:accent1><a:srgbClr val="4080C0"/></a:accent1></a:clrScheme><a:fontScheme><a:majorFont><a:latin typeface="Georgia"/></a:majorFont></a:fontScheme></a:themeElements></a:theme>""",
            "ppt/charts/chart1.xml" to chart,
        )
        val file: File = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            parts.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
            }
        }
        val deck = readPptx(file, Locale.US)
        assertEquals(720f, deck.width)
        assertEquals(405f, deck.height)
        return deck.slides.single()
    }

    private fun text(content: String) = "<p:txBody><a:bodyPr/><a:lstStyle/>$content</p:txBody>"

    private fun shape(properties: String, body: String = "") =
        "<p:sp><p:nvSpPr><p:cNvPr/><p:nvPr/></p:nvSpPr><p:spPr>$properties</p:spPr>$body</p:sp>"

    @Test
    fun placeholdersInheritFromLayoutAndMaster() {
        val slide = read("""<p:sp><p:nvSpPr><p:cNvPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:spPr/>${text("<a:p><a:r><a:t>Hola</a:t></a:r></a:p>")}</p:sp>""")
        assertEquals(Fill.Solid(WHITE), slide.background)
        val (decoration, title) = slide.shapes.map { it as Shape.Figure }
        assertEquals(Fill.Solid(0xFF4080C0.toInt()), decoration.fill)
        assertEquals(Frame(10f, 10f, 300f, 50f), title.frame)
        val body = title.text!!
        assertEquals("b", body.anchor)
        assertEquals("ctr", body.paras[0].align)
        val run = body.paras[0].runs[0]
        assertEquals(TextRun("Hola", 44f, 0xFF101010.toInt(), "Georgia", bold = true), run)
    }

    @Test
    fun groupsScaleMoveAndFlipTheirShapes() {
        val slide = read(
            """<p:grpSp><p:nvGrpSpPr><p:cNvPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm flipH="1"><a:off x="${100 * 12700}" y="0"/><a:ext cx="${200 * 12700}" cy="${100 * 12700}"/>
            <a:chOff x="0" y="0"/><a:chExt cx="${100 * 12700}" cy="${100 * 12700}"/></a:xfrm></p:grpSpPr>${shape(box(0, 10, 20, 30))}</p:grpSp>""",
        )
        // Mide el doble de ancho y pasa del borde izquierdo al derecho.
        assertEquals(Frame(260f, 10f, 40f, 30f, flipH = true), slide.shapes.last().frame)
    }

    @Test
    fun listsNumberEachLevel() {
        fun item(text: String, level: Int, mark: String) = """<a:p><a:pPr lvl="$level">$mark</a:pPr><a:r><a:t>$text</a:t></a:r></a:p>"""
        val number = """<a:buAutoNum type="arabicPeriod"/>"""
        val letter = """<a:buAutoNum type="alphaLcParenR"/>"""
        val star = """<a:buFont typeface="Wingdings"/><a:buChar char="&#xFC;"/>"""
        val slide = read(
            shape(
                box(0, 0, 100, 100),
                text(item("a", 0, number) + item("b", 1, letter) + item("c", 1, letter) + item("d", 0, number) + item("e", 1, letter) + item("f", 0, star)),
            ),
        )
        assertEquals(listOf("1.", "a)", "b)", "2.", "a)", "✓"), slide.texts.single().paras.map { it.bullet?.text })
    }

    @Test
    fun colorsApplyTheirChanges() {
        fun fill(color: String) = (read(shape(box(0, 0, 9, 9) + "<a:solidFill>$color</a:solidFill>")).shapes.last() as Shape.Figure).fill
        assertEquals(Fill.Solid(0x804080C0.toInt()), fill("""<a:schemeClr val="accent1"><a:alpha val="50000"/></a:schemeClr>"""))
        assertEquals(Fill.Solid(0xFF204060.toInt()), fill("""<a:srgbClr val="4080C0"><a:lumMod val="50000"/></a:srgbClr>"""))
        assertEquals(Fill.Solid(0xFF000000.toInt()), fill("""<a:srgbClr val="4080C0"><a:shade val="0"/></a:srgbClr>"""))
    }

    @Test
    fun tablesUseTheirStyleAndSpans() {
        fun cell(text: String, more: String = "") = """<a:tc $more><a:txBody><a:bodyPr/><a:p><a:r><a:t>$text</a:t></a:r></a:p></a:txBody><a:tcPr/></a:tc>"""
        val slide = read(
            """<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr/><p:nvPr/></p:nvGraphicFramePr>${box(5, 5, 100, 40).replace("a:xfrm", "p:xfrm")}<a:graphic><a:graphicData><a:tbl>
            <a:tblPr firstRow="1"><a:tableStyleId>{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}</a:tableStyleId></a:tblPr>
            <a:tblGrid><a:gridCol w="635000"/><a:gridCol w="635000"/></a:tblGrid>
            <a:tr h="254000">${cell("Título", "gridSpan=\"2\"")}${cell("", "hMerge=\"1\"")}</a:tr><a:tr h="254000">${cell("a")}${cell("b")}</a:tr>
            </a:tbl></a:graphicData></a:graphic></p:graphicFrame>""",
        )
        val table = slide.shapes.last() as Shape.Table
        assertEquals(listOf(50f, 50f), table.columns)
        val header = table.rows[0].cells.single()
        assertEquals(2, header.columnSpan)
        assertEquals(Fill.Solid(0xFF4080C0.toInt()), header.fill)
        val run = header.text!!.paras[0].runs[0]
        assertTrue(run.bold)
        assertEquals(WHITE, run.color)
        assertEquals(listOf("a", "b"), table.rows[1].cells.map { it.text!!.paras[0].text })
    }

    private val chartFrame = """<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr/><p:nvPr/></p:nvGraphicFramePr>${box(0, 0, 400, 300).replace("a:xfrm", "p:xfrm")}
        <a:graphic><a:graphicData><c:chart r:id="rId1"/></a:graphicData></a:graphic></p:graphicFrame>"""

    private fun series(values: List<Double>) = """<c:ser><c:idx val="0"/><c:tx><c:v>Ventas</c:v></c:tx>
        <c:cat><c:strCache>${values.indices.joinToString("") { """<c:pt idx="$it"><c:v>T$it</c:v></c:pt>""" }}</c:strCache></c:cat>
        <c:val><c:numCache>${values.withIndex().joinToString("") { (i, v) -> """<c:pt idx="$i"><c:v>$v</c:v></c:pt>""" }}</c:numCache></c:val></c:ser>"""

    @Test
    fun columnsAreProportionalToTheirValues() {
        val slide = read(
            chartFrame,
            """<c:chartSpace $spaces><c:chart><c:plotArea><c:barChart><c:barDir val="col"/>${series(listOf(10.0, 20.0, -5.0))}<c:axId val="1"/><c:axId val="2"/></c:barChart>
            <c:catAx><c:axId val="1"/></c:catAx><c:valAx><c:axId val="2"/></c:valAx></c:plotArea></c:chart></c:chartSpace>""",
        )
        val bars = slide.shapes.filterIsInstance<Shape.Figure>().drop(1).filter { it.fill != Fill.None }.map { it.frame }
        assertEquals(3, bars.size)
        assertEquals(bars[0].height * 2, bars[1].height, 0.01f)
        // El negativo cuelga del cero.
        assertEquals(bars[0].y + bars[0].height, bars[2].y, 0.01f)
        val labels = slide.texts.map { it.paras[0].text }
        assertTrue(labels.containsAll(listOf("T0", "T1", "T2", "-5", "0", "20")))
    }

    @Test
    fun unknownChartsAreMarkedAsMissing() {
        val slide = read(chartFrame, """<c:chartSpace $spaces><c:chart><c:plotArea><c:surfaceChart/></c:plotArea></c:chart></c:chartSpace>""")
        assertTrue(slide.shapes.last() is Shape.Missing)
    }

    @Test
    fun presetsFollowTheirFormulas() {
        val rounded = geometry(null, 100f, 50f)
        assertEquals("MLLLZ", rounded.paths.single().commands)
        val slide = read(shape(box(0, 0, 100, 100) + """<a:prstGeom prst="ellipse"><a:avLst/></a:prstGeom>"""))
        val ellipse = (slide.shapes.last() as Shape.Figure).geometry
        assertEquals("MCCCCZ", ellipse.paths.single().commands)
        val points = ellipse.paths.single().points
        assertEquals(0f, points[0], 0.01f)
        assertEquals(50f, points[1], 0.01f)
        // El primer cuarto acaba arriba, en el centro.
        assertEquals(50f, points[6], 0.01f)
        assertEquals(0f, points[7], 0.01f)
        assertEquals(14.64f, ellipse.textBox[0], 0.01f)
    }

    @Test
    fun findsTextInEverySlide() {
        val slide = read(shape(box(0, 0, 100, 100), text("<a:p><a:r><a:t>El ga</a:t></a:r><a:r><a:t>to y el GATO</a:t></a:r></a:p>")))
        val matches = Deck(1f, 1f, listOf(slide, slide)).find("gato")
        assertEquals(listOf(0, 0, 1, 1), matches.map { it.slide })
        assertEquals(3..6, matches[0].range)
        assertNull(matches.firstOrNull { it.range.first == 0 })
    }
}
