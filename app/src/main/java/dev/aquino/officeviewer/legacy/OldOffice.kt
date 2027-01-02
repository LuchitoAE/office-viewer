package dev.aquino.officeviewer.legacy

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.OldFileFormatException
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey
import org.apache.poi.poifs.filesystem.DirectoryNode
import org.apache.poi.poifs.filesystem.POIFSFileSystem

/** Lo que hay dentro de un archivo OLE: los formatos de Office 97-2003 y los nuevos con contraseña. */
enum class OldFormat { WORD, EXCEL, POWERPOINT, PROTECTED, UNKNOWN }

class OldOfficeException(val problem: Problem, cause: Throwable? = null) : Exception(problem.name, cause) {
    enum class Problem { PROTECTED, TOO_OLD, UNSUPPORTED }
}

fun oldFormat(file: File): OldFormat = POIFSFileSystem(file, true).use { it.root.format() }

private fun DirectoryNode.format(): OldFormat = when {
    hasEntryCaseInsensitive("EncryptedPackage") -> OldFormat.PROTECTED
    hasEntryCaseInsensitive("WordDocument") -> OldFormat.WORD
    hasEntryCaseInsensitive("Workbook") || hasEntryCaseInsensitive("Book") -> OldFormat.EXCEL
    hasEntryCaseInsensitive("PowerPoint Document") -> OldFormat.POWERPOINT
    else -> OldFormat.UNKNOWN
}

/**
 * Convierte un .doc o .xls en el .docx o .xlsx equivalente, que es lo que sabe mostrar y editar la app.
 * Devuelve true si algo del original no pasa a [target] (gráficos, encabezados…).
 */
fun modernize(file: File, target: File): Boolean = try {
    Biff8EncryptionKey.setCurrentUserPassword(null)
    POIFSFileSystem(file, true).use { system ->
        when (system.root.format()) {
            OldFormat.WORD -> DocConverter(system).write(target)
            OldFormat.EXCEL -> XlsConverter(system).write(target)
            OldFormat.PROTECTED -> throw OldOfficeException(OldOfficeException.Problem.PROTECTED)
            else -> throw OldOfficeException(OldOfficeException.Problem.UNSUPPORTED)
        }
    }
} catch (e: EncryptedDocumentException) {
    throw OldOfficeException(OldOfficeException.Problem.PROTECTED, e)
} catch (e: OldFileFormatException) {
    throw OldOfficeException(OldOfficeException.Problem.TOO_OLD, e)
} catch (e: LinkageError) {
    // POI puede pedir algo de Java de escritorio que Android no tiene.
    throw OldOfficeException(OldOfficeException.Problem.UNSUPPORTED, e)
}

/** Un archivo de Office nuevo, parte a parte. */
internal class PackageWriter(target: File) : AutoCloseable {
    private val zip = ZipOutputStream(target.outputStream().buffered())
    private val overrides = StringBuilder()

    fun part(name: String, type: String?, write: (Appendable) -> Unit) {
        if (type != null) overrides.append("""<Override PartName="/$name" ContentType="$type"/>""")
        zip.putNextEntry(ZipEntry(name))
        val writer = zip.writer().buffered()
        writer.write(HEADER)
        write(writer)
        writer.flush()
        zip.closeEntry()
    }

    fun bytes(name: String, content: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content)
        zip.closeEntry()
    }

    /** Los índices del paquete, que solo se conocen al final. */
    fun finish(main: String) {
        part("_rels/.rels", null) { it.append(relationships(listOf(Link("rId1", "officeDocument", main)))) }
        part("[Content_Types].xml", null) {
            it.append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>""")
            IMAGES.forEach { (extension, mime) -> it.append("""<Default Extension="$extension" ContentType="$mime"/>""") }
            it.append(overrides).append("</Types>")
        }
    }

    override fun close() = zip.close()

    companion object {
        private const val HEADER = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" + "\n"
        val IMAGES = mapOf(
            "png" to "image/png", "jpg" to "image/jpeg", "gif" to "image/gif", "bmp" to "image/bmp",
            "tiff" to "image/tiff", "emf" to "image/x-emf", "wmf" to "image/x-wmf",
        )
    }
}

internal const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

internal class Link(val id: String, val type: String, val target: String, val external: Boolean = false)

internal fun relationships(links: List<Link>) = links.joinToString(
    "", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""", "</Relationships>",
) {
    """<Relationship Id="${it.id}" Type="$REL/${it.type}" Target="${it.target.xml()}"${if (it.external) " TargetMode=\"External\"" else ""}/>"""
}

/** Escapa [this] y quita lo que no puede ir en un XML. */
internal fun String.xml(): String = buildString(length + 16) {
    var i = 0
    while (i < this@xml.length) {
        val char = this@xml[i++]
        when {
            char == '&' -> append("&amp;")
            char == '<' -> append("&lt;")
            char == '>' -> append("&gt;")
            char == '"' -> append("&quot;")
            char.isHighSurrogate() && i < this@xml.length && this@xml[i].isLowSurrogate() -> append(char).append(this@xml[i++])
            char.isSurrogate() || char == '\uFFFE' || char == '\uFFFF' || char < ' ' && char != '\n' && char != '\t' -> Unit
            else -> append(char)
        }
    }
}

internal fun hex(rgb: Int) = "%06X".format(java.util.Locale.ROOT, rgb and 0xFFFFFF)
