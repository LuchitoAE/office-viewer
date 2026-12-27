package dev.aquino.officeviewer.pdf

import com.google.common.truth.Truth.assertThat
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarkWriterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val marks = listOf(
        TextMark(0, 0xFFEB3B, TextStyle.HIGHLIGHT, listOf(Box(100f, 50f, 200f, 70f), Box(80f, 72f, 120f, 92f))),
        TextMark(0, 0xD32F2F, TextStyle.UNDERLINE, listOf(Box(100f, 150f, 200f, 170f))),
        InkMark(1, 0x1565C0, 2f, listOf(Spot(10f, 20f), Spot(30f, 40f), Spot(50f, 20f))),
        InkMark(1, 0x1565C0, 2f, listOf(Spot(90f, 90f))),
    )

    private fun pdf(password: String? = null): File = folder.newFile().also { file ->
        PDDocument().use { document ->
            repeat(3) { document.addPage(PDPage(PDRectangle.A4)) }
            password?.let { document.protect(StandardProtectionPolicy(it, it, AccessPermission())) }
            document.save(file)
        }
    }

    private fun PDDocument.marksOn(page: Int): List<COSDictionary> =
        (getPage(page).cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray)
            .let { array -> array?.let { (0 until it.size()).map { i -> it.getObject(i) as COSDictionary } } }.orEmpty()

    @Test
    fun addsMarksAfterTheOriginalBytes() {
        val source = pdf()
        val target = folder.newFile()
        writeMarks(source, null, marks, target)

        val original = source.readBytes()
        assertThat(target.readBytes().copyOf(original.size)).isEqualTo(original)
        PDDocument.load(target).use { copy ->
            assertThat(copy.numberOfPages).isEqualTo(3)
            assertThat(copy.marksOn(0).map { it.getNameAsString(COSName.SUBTYPE) })
                .containsExactly("Highlight", "Underline").inOrder()
            assertThat(copy.marksOn(1).map { it.getNameAsString(COSName.SUBTYPE) }).containsExactly("Ink", "Ink")
            assertThat(copy.marksOn(2)).isEmpty()
        }
    }

    @Test
    fun rewritesFilesWithADamagedIndex() {
        val healthy = pdf()
        assertThat(hasIndex(healthy)).isTrue()
        val damaged = folder.newFile()
        val text = healthy.readText(Charsets.ISO_8859_1)
        damaged.writeText(text.replace(Regex("startxref\\s+\\d+"), "startxref\n7"), Charsets.ISO_8859_1)
        assertThat(hasIndex(damaged)).isFalse()

        val target = folder.newFile()
        writeMarks(damaged, null, marks, target)
        assertThat(hasIndex(target)).isTrue()
        PDDocument.load(target).use { assertThat(it.marksOn(0)).hasSize(2) }
    }

    @Test
    fun keepsMarksAlreadyInTheFile() {
        val once = folder.newFile()
        writeMarks(pdf(), null, marks, once)
        val twice = folder.newFile()
        writeMarks(once, null, marks.take(1), twice)
        PDDocument.load(twice).use { assertThat(it.marksOn(0)).hasSize(3) }
    }

    @Test
    fun recoversItsOwnMarksToEraseThem() {
        for ((rotation, password) in listOf(0 to null, 90 to null, 180 to "clave", 270 to null)) {
            val source = folder.newFile()
            PDDocument.load(pdf(password), password.orEmpty()).use { document ->
                document.pages.forEach { it.rotation = rotation }
                document.protect(StandardProtectionPolicy(password.orEmpty(), password.orEmpty(), AccessPermission()))
                document.save(source)
            }
            val base = folder.newFile()
            assertThat(liftMarks(source, password, base)).isNull()

            val marked = folder.newFile()
            writeMarks(source, password, marks, marked)
            val found = liftMarks(marked, password, base)!!
            assertThat(found.map { it.page to it.color }).isEqualTo(marks.map { it.page to it.color })
            val box = (found[0] as TextMark).boxes[0]
            assertThat(box.left).isWithin(0.01f).of(100f)
            assertThat(box.bottom).isWithin(0.01f).of(70f)
            assertThat((found[2] as InkMark).points[1].y).isWithin(0.01f).of(40f)
            assertThat((found[2] as InkMark).width).isEqualTo(2f)
            PDDocument.load(base, password.orEmpty()).use { assertThat(it.marksOn(0) + it.marksOn(1)).isEmpty() }
        }
    }

    @Test
    fun notesSurviveOnAnyRotation() {
        val note = NoteMark(0, 0x1565C0, "Año (1)\nmañana y una línea larga", 14f, Spot(100f, 50f), 120f)
        assertThat(note.lines).containsExactly("Año (1)", "mañana y una", "línea larga").inOrder()
        for (rotation in listOf(0, 90, 180, 270)) {
            val source = folder.newFile()
            PDDocument.load(pdf()).use { document ->
                document.pages.forEach { it.rotation = rotation }
                document.save(source)
            }
            val marked = folder.newFile()
            writeMarks(source, null, listOf(note), marked)
            val found = liftMarks(marked, null, folder.newFile())!!.single() as NoteMark
            assertThat(found.text).isEqualTo(note.text)
            assertThat(found.lines).isEqualTo(note.lines)
            assertThat(found.color to found.size).isEqualTo(note.color to note.size)
            assertThat(found.at.x).isWithin(0.01f).of(100f)
            assertThat(found.at.y).isWithin(0.01f).of(50f)
        }
    }

    @Test
    fun notesWrapAndRejectOtherAlphabets() {
        assertThat(wrapText("aaaa", 10f, 12f)).containsExactly("aa", "aa").inOrder()
        assertThat(wrapText("a  b\n\nc", 10f, 500f)).containsExactly("a  b", "", "c").inOrder()
        assertThat(textWidth("A ñ", 1000f)).isEqualTo(667f + 278f + 556f)
        assertThat(unwritable("¿Qué? 5 €\n“sí”…")).isEmpty()
        assertThat(unwritable("a😀日😀")).isEqualTo("😀日")
    }

    @Test
    fun keepsThePassword() {
        val target = folder.newFile()
        writeMarks(pdf("clave"), "clave", marks, target)
        PDDocument.load(target, "clave").use { copy ->
            assertThat(copy.isEncrypted).isTrue()
            val stream = copy.marksOn(0)[0].getCOSDictionary(COSName.AP).getCOSStream(COSName.N)
            assertThat(stream.toTextString()).contains("rg")
        }
    }

    @Test
    fun withoutMarksCopiesTheOriginal() {
        val source = pdf()
        val target = folder.newFile()
        writeMarks(source, null, emptyList(), target)
        assertThat(target.readBytes()).isEqualTo(source.readBytes())
    }

    @Test
    fun placesSpotsOnRotatedAndCroppedPages() {
        // Hoja de 200x300 cuyo origen está en (10, 20).
        val crop = PDRectangle(10f, 20f, 200f, 300f)
        val spot = Spot(5f, 7f)
        assertThat(PageSpace(crop, 0).toPdf(spot)).isEqualTo(Spot(15f, 313f))
        assertThat(PageSpace(crop, 90).toPdf(spot)).isEqualTo(Spot(17f, 25f))
        assertThat(PageSpace(crop, 180).toPdf(spot)).isEqualTo(Spot(205f, 27f))
        assertThat(PageSpace(crop, 270).toPdf(spot)).isEqualTo(Spot(203f, 315f))
    }

    @Test
    fun joinsPiecesOfTheSameLineOnly() {
        val pieces = listOf(
            Box(0f, 0f, 10f, 10f), Box(12f, 1f, 30f, 10f), // misma línea
            Box(0f, 14f, 20f, 24f), // siguiente
            Box(300f, 14f, 320f, 24f), // otra columna
            Box(5f, 5f, 5f, 9f), // sin ancho
        )
        assertThat(joinLines(pieces))
            .containsExactly(Box(0f, 0f, 30f, 10f), pieces[2], pieces[3]).inOrder()
    }

    @Test
    fun eraserFindsWhatItTouches() {
        assertThat(marks[0].isNear(Spot(150f, 60f), 0f)).isTrue()
        assertThat(marks[0].isNear(Spot(150f, 85f), 5f)).isFalse()
        assertThat(marks[2].isNear(Spot(20f, 32f), 2f)).isTrue()
        assertThat(marks[2].isNear(Spot(30f, 20f), 5f)).isFalse()
        assertThat(marks[3].isNear(Spot(92f, 90f), 2f)).isTrue()
    }
}
