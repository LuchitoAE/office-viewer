package dev.aquino.officeviewer

import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.aquino.officeviewer.pptx.PptxFile
import dev.aquino.officeviewer.pptx.TextChange
import dev.aquino.officeviewer.pptx.readPptx
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SlidesSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val spaces = """xmlns:p="p" xmlns:a="a" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships""""

    private fun box(text: String) = """<p:sp><p:nvSpPr><p:cNvPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="99999" cy="99999"/></a:xfrm></p:spPr>
        <p:txBody><a:bodyPr/><a:p><a:r><a:t>$text</a:t></a:r></a:p></p:txBody></p:sp>"""

    private fun slide(vararg texts: String) = "<p:sld $spaces><p:cSld><p:spTree>${texts.joinToString("") { box(it) }}</p:spTree></p:cSld></p:sld>"

    private fun open(): SlidesSession {
        val parts = mapOf(
            "_rels/.rels" to """<Relationships><Relationship Id="a" Type="x/officeDocument" Target="ppt/p.xml"/></Relationships>""",
            "ppt/p.xml" to """<p:presentation $spaces><p:sldIdLst><p:sldId r:id="a"/><p:sldId r:id="b"/></p:sldIdLst><p:sldSz cx="9144000" cy="5143500"/></p:presentation>""",
            "ppt/_rels/p.xml.rels" to """<Relationships><Relationship Id="a" Type="x/slide" Target="1.xml"/><Relationship Id="b" Type="x/slide" Target="2.xml"/></Relationships>""",
            "ppt/1.xml" to slide("Uno", "Dos"),
            "ppt/2.xml" to slide("Tres"),
            "otra.bin" to "intacta",
        )
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip -> parts.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()) } }
        return SlidesSession(PptxFile(file, Locale.US), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined).apply { startEditing() }
    }

    private fun SlidesSession.type(text: String) = onInputChange(TextFieldValue(text, TextRange(text.length)))

    private val SlidesSession.shown get() = deck.slides.map { slide -> slide.texts.map { body -> body.paras.joinToString("/") { it.text } } }

    private fun SlidesSession.saved(): File = File(folder.root, "copia.pptx").also { write(it); onSaved() }

    @Test
    fun changesUndoneRedoneAndSaved() {
        val session = open()
        assertFalse(session.unsaved)
        session.tap(BoxSpot(0, 1))
        assertEquals("Dos", session.input.text)
        session.type("Dos\ny medio")
        assertTrue(session.unsaved)
        session.tap(BoxSpot(1, 0))
        session.type("Tres & <más>")
        session.commit()
        val expected = listOf(listOf("Uno", "Dos/y medio"), listOf("Tres & <más>"))
        assertEquals(expected, session.shown)

        session.undo()
        assertEquals("Tres", session.input.text)
        session.redo()
        assertEquals("Tres & <más>", session.input.text)

        val copy = session.saved()
        assertFalse(session.unsaved)
        assertEquals(expected, readPptx(copy).slides.map { slide -> slide.texts.map { body -> body.paras.joinToString("/") { it.text } } })
        ZipFile(copy).use { zip -> assertArrayEquals("intacta".toByteArray(), zip.getInputStream(zip.getEntry("otra.bin")).readBytes()) }
        session.undo()
        assertTrue(session.unsaved)
    }

    @Test
    fun undoFirstDropsWhatIsHalfTyped() {
        val session = open()
        session.tap(BoxSpot(0, 0))
        session.type("Otra cosa")
        session.undo()
        assertEquals("Uno", session.input.text)
        assertFalse(session.unsaved)
    }

    @Test
    fun formatsSelectionOrWholeBox() {
        val session = open()
        session.tap(BoxSpot(0, 0))
        session.onInputChange(TextFieldValue("Uno", TextRange(0, 1)))
        session.format(TextChange(bold = true))
        assertEquals(listOf("U" to true, "no" to false), session.deck.slides[0].texts[0].paras[0].runs.map { it.text to it.bold })
        assertEquals(TextRange(0, 1), session.input.selection)
        assertTrue(session.style!!.bold)
        session.type("Uno")
        session.format(TextChange(size = 40f))
        assertEquals(listOf(40f, 40f), session.deck.slides[0].texts[0].paras[0].runs.map { it.size })
    }

    @Test
    fun emptiedBoxCanBeFilledAgain() {
        val session = open()
        session.tap(BoxSpot(0, 0))
        session.type("")
        session.commit()
        assertEquals(listOf("Dos"), session.shown[0])
        session.saved()
        session.type("Vuelve")
        session.commit()
        assertEquals(listOf("Vuelve", "Dos"), session.shown[0])
    }

    @Test
    fun formatAfterTypingIsNoticedAndSaved() {
        val session = open()
        val revision = derivedStateOf { System.identityHashCode(session.revision) }
        session.tap(BoxSpot(0, 0))
        session.type("Uno y")
        val typed = revision.value
        session.commit()
        val applied = revision.value
        assertNotEquals(typed, applied)
        session.format(TextChange(bold = true))
        assertNotEquals(applied, revision.value)
        val file = File(folder.root, "borrador.pptx")
        session.draft()(file)
        assertTrue(readPptx(file).slides[0].texts[0].paras[0].runs.single().bold)
    }

    @Test
    fun draftIncludesWhatIsHalfTyped() {
        val session = open()
        session.tap(BoxSpot(1, 0))
        session.type("A medias")
        val file = File(folder.root, "borrador.pptx")
        session.draft()(file)
        assertEquals("A medias", readPptx(file).slides[1].texts[0].paras[0].text)
        assertEquals("Tres", session.shown[1][0])
        assertTrue(SlidesSession(PptxFile(file), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, recovered = true).unsaved)
    }
}
