package dev.aquino.officeviewer.docx

import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Escribe [body] y vuelve a leerlo: si no dice lo mismo, falla antes de entregar un archivo dañado. */
fun verifiedCopy(doc: DocxDoc, body: DocBody): Pair<ByteArray, DocBody> {
    val out = ByteArrayOutputStream()
    val saved = Docx.write(doc, body, out)
    val bytes = out.toByteArray()
    val parts = LinkedHashMap<String, ByteArray>()
    ZipInputStream(bytes.inputStream()).use { zip ->
        generateSequence { zip.nextEntry }.forEach { parts[it.name] = zip.readBytes() }
    }
    val expected = saved.paragraphs.map { it.text }
    check(Docx.read(parts).body.paragraphs.map { it.text } == expected) { "La copia no coincide con lo editado" }
    return bytes to saved
}
