package dev.aquino.officeviewer.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/** El final del archivo, donde el estándar pide que esté `startxref`. */
private const val TAIL = 1024

/** Ancho máximo de línea de una nota nuestra. */
private const val NOTE_WRAP = "OfficeViewerWrap"
private const val NOTE_PADDING = 2f
private val NOTE_LOOK = Regex("""([\d.]+) ([\d.]+) ([\d.]+) rg /\w+ ([\d.]+) Tf""")

/** Distingue nuestras anotaciones de las de otros programas, que no se tocan. */
private const val OWN_KEY = "OfficeViewerMark"

/**
 * Escribe en [target] el PDF de [source] con [marks] como anotaciones estándar, que otros programas
 * pueden ver y borrar. Los bytes del original se conservan intactos y lo nuevo se añade al final,
 * salvo si su índice está dañado: entonces hay que reescribirlo entero.
 */
fun writeMarks(source: File, password: String?, marks: List<Mark>, target: File) {
    if (marks.isEmpty()) {
        source.copyTo(target, overwrite = true)
        return
    }
    val expected = HashMap<Int, Int>()
    val pages = open(source, password, target.parentFile).use { document ->
        val changed = HashSet<COSDictionary>()
        marks.groupBy { it.page }.forEach { (index, pageMarks) ->
            val page = document.getPage(index)
            val existing = page.annotations()
            // Una lista nueva: la original puede ser un objeto aparte que no se reescribiría.
            val all = COSArray()
            existing?.forEach { all.add(it) }
            pageMarks.forEach { all.add(annotation(document, page, it)) }
            page.cosObject.setItem(COSName.ANNOTS, all)
            changed += page.cosObject
            expected[index] = all.size()
        }
        target.outputStream().buffered().use {
            if (hasIndex(source)) document.saveIncremental(it, changed) else document.save(it)
        }
        document.numberOfPages
    }
    open(target, password, target.parentFile).use { copy ->
        val complete = copy.numberOfPages == pages &&
            expected.all { (index, count) -> copy.getPage(index).annotations()?.size() == count }
        if (!complete) throw IOException("La copia no se lee igual que el original")
    }
}

/**
 * Recupera las marcas que puso esta app en [source], para poder borrarlas, y deja en [target] el
 * mismo PDF sin ellas. Devuelve null, y no escribe nada, si no hay ninguna.
 */
fun liftMarks(source: File, password: String?, target: File): List<Mark>? {
    // Abrirlo con PdfBox es lento; casi ningún PDF tiene marcas nuestras.
    if (!source.containsText("/$OWN_KEY")) return null
    return open(source, password, target.parentFile).use { document ->
        val marks = mutableListOf<Mark>()
        val changed = HashSet<COSDictionary>()
        document.pages.forEachIndexed { index, page ->
            val all = page.annotations() ?: return@forEachIndexed
            val rest = COSArray()
            for (i in 0 until all.size()) {
                val mark = (all.getObject(i) as? COSDictionary)?.let { readMark(it, index, page.space()) }
                if (mark == null) rest.add(all.get(i)) else marks += mark
            }
            if (rest.size() < all.size()) {
                page.cosObject.setItem(COSName.ANNOTS, rest)
                changed += page.cosObject
            }
        }
        if (marks.isEmpty()) return null
        target.outputStream().buffered().use { document.saveIncremental(it, changed) }
        marks
    }
}

private fun readMark(annotation: COSDictionary, page: Int, space: PageSpace): Mark? {
    if (!annotation.containsKey(OWN_KEY)) return null
    fun spots(values: COSArray?) = values?.toFloatArray().orEmpty().toList().chunked(2)
        .filter { it.size == 2 }.map { (x, y) -> space.fromPdf(Spot(x, y)) }
    val subtype = annotation.getNameAsString(COSName.SUBTYPE)
    if (subtype == "FreeText") {
        val look = NOTE_LOOK.find(annotation.getString(COSName.DA).orEmpty())?.groupValues ?: return null
        val rgb = look.drop(1).take(3).fold(0) { value, channel ->
            (value shl 8) or ((channel.toFloatOrNull() ?: 0f) * 255).roundToInt().coerceIn(0, 255)
        }
        // Otro programa puede haberla movido o corregido: valen su sitio y su texto actuales.
        val corners = spots(annotation.getDictionaryObject(COSName.RECT) as? COSArray).takeIf { it.size == 2 } ?: return null
        val text = annotation.getString(COSName.CONTENTS)?.replace("\r\n", "\n")?.replace('\r', '\n')
        if (text.isNullOrBlank() || unwritable(text).isNotEmpty()) return null
        val at = Spot(corners.minOf { it.x } + NOTE_PADDING, corners.minOf { it.y } + NOTE_PADDING)
        return NoteMark(page, rgb, text, look[4].toFloatOrNull() ?: return null, at, annotation.getFloat(NOTE_WRAP, 500f))
    }
    val color = (annotation.getDictionaryObject(COSName.C) as? COSArray)?.toFloatArray()
        ?.takeIf { it.size == 3 }
        ?.fold(0) { value, channel -> (value shl 8) or (channel * 255).roundToInt().coerceIn(0, 255) } ?: return null
    if (subtype == "Ink") {
        val strokes = annotation.getDictionaryObject(COSName.getPDFName("InkList")) as? COSArray
        val points = spots(strokes?.takeIf { it.size() == 1 }?.getObject(0) as? COSArray).ifEmpty { return null }
        val width = annotation.getCOSDictionary(COSName.BS)?.getFloat(COSName.W, 1f) ?: 1f
        return InkMark(page, color, width, points)
    }
    val style = when (subtype) {
        "Highlight" -> TextStyle.HIGHLIGHT
        "Underline" -> TextStyle.UNDERLINE
        else -> return null
    }
    val boxes = spots(annotation.getDictionaryObject(COSName.getPDFName("QuadPoints")) as? COSArray)
        .chunked(4).filter { it.size == 4 }
        .map { quad -> Box(quad.minOf { it.x }, quad.minOf { it.y }, quad.maxOf { it.x }, quad.maxOf { it.y }) }
    return if (boxes.isEmpty()) null else TextMark(page, color, style, boxes)
}

private fun FloatArray?.orEmpty() = this ?: FloatArray(0)

private fun File.containsText(text: String): Boolean = inputStream().use { it.containsText(text) }

private fun InputStream.containsText(text: String): Boolean {
    val wanted = text.toByteArray(Charsets.US_ASCII)
    val buffer = ByteArray(1 shl 16)
    var kept = 0 // el texto puede quedar partido entre dos lecturas
    while (true) {
        val read = read(buffer, kept, buffer.size - kept)
        if (read < 0) return false
        val size = kept + read
        for (start in 0..size - wanted.size) {
            if (buffer[start] == wanted[0] && wanted.indices.all { buffer[start + it] == wanted[it] }) return true
        }
        kept = minOf(size, wanted.size - 1)
        buffer.copyInto(buffer, 0, size - kept, size)
    }
}

/**
 * Si el índice de objetos está donde dice el final del archivo. Lo añadido se apoya en ese índice:
 * si está mal, otros programas pierden fuentes o no muestran las marcas.
 */
internal fun hasIndex(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
    fun read(from: Long, size: Int): String {
        input.seek(from)
        val bytes = ByteArray(minOf(size.toLong(), input.length() - from).toInt())
        input.readFully(bytes)
        return String(bytes, Charsets.ISO_8859_1)
    }
    val end = read(maxOf(0, input.length() - TAIL), TAIL)
    val offset = Regex("""startxref\s+(\d{1,18})""").findAll(end).lastOrNull()?.groupValues?.get(1)?.toLong()
    offset != null && offset in 1 until input.length() &&
        Regex("""\s*(xref|\d+\s+\d+\s+obj)""").matchesAt(read(offset, 40), 0)
}

private fun open(file: File, password: String?, tempDir: File?): PDDocument =
    PDDocument.load(file, password.orEmpty(), MemoryUsageSetting.setupTempFileOnly().setTempDir(tempDir))

private fun PDPage.annotations(): COSArray? = cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray

/** Sin un tamaño válido, el visor supone una hoja carta. */
private fun PDPage.space() =
    PageSpace(cropBox.takeIf { it.width > 0 && it.height > 0 } ?: PDRectangle.LETTER, rotation)

private fun annotation(document: PDDocument, page: PDPage, mark: Mark): COSDictionary {
    val space = page.space()
    val color = numbers(listOf(16, 8, 0).map { (mark.color shr it and 0xFF) / 255f })
    val annotation = COSDictionary().apply {
        setItem(COSName.TYPE, COSName.ANNOT)
        setBoolean(OWN_KEY, true)
        setString(COSName.NM, UUID.randomUUID().toString())
        setInt(COSName.F, 4) // que también salga al imprimir
        // En una nota sería el color del fondo.
        if (mark !is NoteMark) setItem(COSName.C, color)
    }
    val drawing = StringBuilder()
    val covered: List<Spot>
    var margin = 0f
    when (mark) {
        is TextMark -> {
            val corners = mark.boxes.map { box ->
                listOf(
                    Spot(box.left, box.top), Spot(box.right, box.top),
                    Spot(box.left, box.bottom), Spot(box.right, box.bottom),
                ).map(space::toPdf)
            }
            covered = corners.flatten()
            annotation.setItem(COSName.getPDFName("QuadPoints"), numbers(covered.flatMap { listOf(it.x, it.y) }))
            if (mark.style == TextStyle.HIGHLIGHT) {
                annotation.setItem(COSName.SUBTYPE, COSName.getPDFName("Highlight"))
                drawing.append("/Marca gs ${color.operands()} rg\n")
                corners.forEach { (topLeft, topRight, bottomLeft, bottomRight) ->
                    drawing.line(listOf(topLeft, topRight, bottomRight, bottomLeft)).append("h f\n")
                }
            } else {
                annotation.setItem(COSName.SUBTYPE, COSName.getPDFName("Underline"))
                drawing.append("${color.operands()} RG\n")
                mark.boxes.zip(corners).forEach { (box, corner) ->
                    val width = underlineWidth(box)
                    margin = maxOf(margin, width)
                    drawing.append("${number(width)} w\n").line(corner.takeLast(2)).append("S\n")
                }
            }
        }
        is NoteMark -> {
            val box = mark.bounds
            covered = listOf(Spot(box.left, box.top), Spot(box.right, box.bottom)).map(space::toPdf)
            margin = NOTE_PADDING
            annotation.setItem(COSName.SUBTYPE, COSName.getPDFName("FreeText"))
            annotation.setString(COSName.CONTENTS, mark.text)
            annotation.setString(COSName.DA, "${color.operands()} rg /Helv ${number(mark.size)} Tf")
            annotation.setItem(NOTE_WRAP, COSFloat(number(mark.wrap)))
            if (page.rotation != 0) annotation.setInt(COSName.ROTATE, page.rotation)
            // Las letras deben quedar derechas tal como se ve la página, aunque esté girada.
            val zero = space.toPdf(Spot(0f, 0f))
            val right = space.toPdf(Spot(1f, 0f)).let { Spot(it.x - zero.x, it.y - zero.y) }
            val up = space.toPdf(Spot(0f, -1f)).let { Spot(it.x - zero.x, it.y - zero.y) }
            drawing.append("BT ${color.operands()} rg /Helv ${number(mark.size)} Tf\n")
            mark.lines.forEachIndexed { i, line ->
                val start = space.toPdf(Spot(mark.at.x, mark.baseline(i)))
                drawing.append(listOf(right.x, right.y, up.x, up.y, start.x, start.y).joinToString(" ", transform = ::number))
                    .append(" Tm (").append(pdfText(line)).append(") Tj\n")
            }
            drawing.append("ET\n")
        }
        is InkMark -> {
            covered = mark.points.map(space::toPdf)
            margin = mark.width
            annotation.setItem(COSName.SUBTYPE, COSName.getPDFName("Ink"))
            annotation.setItem(
                COSName.getPDFName("InkList"),
                COSArray().apply { add(numbers(covered.flatMap { listOf(it.x, it.y) })) },
            )
            annotation.setItem(COSName.BS, COSDictionary().apply { setItem(COSName.W, COSFloat(mark.width)) })
            // Con extremos redondos, una raya de longitud cero es un punto.
            val line = if (covered.size == 1) covered + covered else covered
            drawing.append("${color.operands()} RG ${number(mark.width)} w 1 J 1 j\n").line(line).append("S\n")
        }
    }
    val bounds = numbers(
        listOf(
            covered.minOf { it.x } - margin, covered.minOf { it.y } - margin,
            covered.maxOf { it.x } + margin, covered.maxOf { it.y } + margin,
        ),
    )
    annotation.setItem(COSName.RECT, bounds)
    val appearance = document.document.createCOSStream().apply {
        setItem(COSName.TYPE, COSName.XOBJECT)
        setItem(COSName.SUBTYPE, COSName.FORM)
        setItem(COSName.BBOX, bounds)
        // Multiplicar deja ver el texto a través del color.
        val multiply = COSDictionary().apply { setItem(COSName.BM, COSName.getPDFName("Multiply")) }
        val resources = if (mark is NoteMark) dictionary("Font", dictionary("Helv", helvetica()))
        else dictionary("ExtGState", dictionary("Marca", multiply))
        setItem(COSName.RESOURCES, resources)
        createOutputStream(COSName.FLATE_DECODE).use { it.write(drawing.toString().toByteArray(Charsets.US_ASCII)) }
    }
    annotation.setItem(COSName.AP, dictionary("N", appearance))
    return annotation
}

private fun helvetica() = COSDictionary().apply {
    setItem(COSName.TYPE, COSName.FONT)
    setItem(COSName.SUBTYPE, COSName.TYPE1)
    setItem(COSName.BASE_FONT, COSName.getPDFName("Helvetica"))
    setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING)
}

/** Texto entre paréntesis dentro de un PDF; lo que no es ASCII, en octal. */
private fun pdfText(line: String) = latinBytes(line).joinToString("") {
    val code = it.toInt() and 0xFF
    when {
        code.toChar() in "()\\" -> "\\${code.toChar()}"
        code in 32..126 -> code.toChar().toString()
        else -> "\\" + code.toString(8).padStart(3, '0')
    }
}

/** Pasa de la página como se ve (recortada y girada) a las coordenadas internas del PDF. */
internal class PageSpace(private val crop: PDRectangle, private val rotation: Int) {
    fun toPdf(spot: Spot): Spot {
        val (x, y) = when (rotation) {
            90 -> spot.y to spot.x
            180 -> crop.width - spot.x to spot.y
            270 -> crop.width - spot.y to crop.height - spot.x
            else -> spot.x to crop.height - spot.y
        }
        return Spot(crop.lowerLeftX + x, crop.lowerLeftY + y)
    }

    fun fromPdf(spot: Spot): Spot {
        val x = spot.x - crop.lowerLeftX
        val y = spot.y - crop.lowerLeftY
        return when (rotation) {
            90 -> Spot(y, x)
            180 -> Spot(crop.width - x, y)
            270 -> Spot(crop.height - y, crop.width - x)
            else -> Spot(x, crop.height - y)
        }
    }
}

private fun StringBuilder.line(points: List<Spot>) = apply {
    points.forEachIndexed { i, p -> append("${number(p.x)} ${number(p.y)} ${if (i == 0) "m" else "l"}\n") }
}

private fun dictionary(key: String, value: COSBase) =
    COSDictionary().apply { setItem(COSName.getPDFName(key), value) }

private fun numbers(values: List<Float>) = COSArray().apply { values.forEach { add(COSFloat(number(it))) } }

private fun COSArray.operands() = toFloatArray().joinToString(" ", transform = ::number)

private fun number(value: Float) = String.format(Locale.ROOT, "%.3f", value)
