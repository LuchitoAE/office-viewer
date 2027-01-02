package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.Xml
import dev.aquino.officeviewer.docx.descendants
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.w3c.dom.Element

/** Una diapositiva cambiada: su XML y cómo queda. */
class EditedSlide(val xml: ByteArray, val slide: Slide)

/** La presentación abierta: sus imágenes, y cambios en sus textos. Al cerrarla se borra [file]. */
class PptxFile(private val file: File, locale: Locale = Locale.getDefault()) : Closeable {
    private val zip = ZipFile(file)
    private val reader = PptxReader(zip, locale)
    val deck: Deck = reader.read()

    private fun bytes(part: String): ByteArray? = zip.getEntry(part)?.let { zip.getInputStream(it).use { input -> input.readBytes() } }

    /** El contenido de una imagen. Se lee del archivo cada vez: todas juntas pueden no caber en memoria. */
    @Synchronized
    fun media(part: String): ByteArray? = bytes(part)

    /** [xml] es la diapositiva [slide] si ya se ha cambiado; [source], el texto, como en [Shape.Figure.source]. */
    fun text(slide: Int, xml: ByteArray?, source: Int): String = BoxText(body(root(slide, xml), source)).text

    @Synchronized
    fun edit(slide: Int, xml: ByteArray?, source: Int, change: BoxText.() -> Unit): EditedSlide {
        val root = root(slide, xml)
        BoxText(body(root, source)).change()
        val new = Xml.bytes(root.ownerDocument)
        return EditedSlide(new, reader.readSlide(slide, root))
    }

    @Synchronized
    private fun root(slide: Int, xml: ByteArray?): Element = Xml.parse(xml ?: bytes(reader.parts[slide])!!).documentElement

    private fun body(root: Element, source: Int) = root.descendants("txBody")[source]

    /** Escribe una copia con las diapositivas de [edits] cambiadas y comprueba que dice lo mismo que [expected]. */
    fun write(edits: Map<Int, ByteArray>, expected: Deck, target: File) {
        val changed = edits.mapKeys { reader.parts[it.key] }
        // Con su propio lector: se puede estar dibujando a la vez.
        ZipFile(file).use { source ->
            ZipOutputStream(target.outputStream().buffered()).use { out ->
                source.entries().asSequence().filter { !it.isDirectory }.forEach { entry ->
                    out.putNextEntry(ZipEntry(entry.name))
                    changed[entry.name]?.let(out::write) ?: source.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
        fun texts(deck: Deck) = deck.slides.map { slide -> slide.texts.map { body -> body.paras.map { it.runs } } }
        check(texts(readPptx(target)) == texts(expected)) { "La copia no coincide con lo editado" }
    }

    @Synchronized
    override fun close() {
        zip.close()
        file.delete()
    }
}
