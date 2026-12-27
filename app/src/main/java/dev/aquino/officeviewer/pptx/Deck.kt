package dev.aquino.officeviewer.pptx

import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile

/** Una presentación lista para dibujar: todo resuelto (temas, patrones, diseños) y en puntos. */
class Deck(val width: Float, val height: Float, val slides: List<Slide>, private val file: File? = null) : Closeable {
    private val zip by lazy { file?.let(::ZipFile) }

    /** El contenido de una imagen. Se lee del archivo cada vez: todas juntas pueden no caber en memoria. */
    @Synchronized
    fun media(part: String): ByteArray? = zip?.run { getEntry(part)?.let { getInputStream(it).use { input -> input.readBytes() } } }

    fun find(query: String): List<SlideMatch> {
        val wanted = query.trim()
        if (wanted.isEmpty()) return emptyList()
        return slides.flatMapIndexed { slide, it ->
            it.texts.flatMap { body ->
                body.paras.flatMap { para ->
                    val text = para.text
                    generateSequence(text.indexOf(wanted, ignoreCase = true).takeIf { it >= 0 }) { from ->
                        text.indexOf(wanted, from + wanted.length, ignoreCase = true).takeIf { it >= 0 }
                    }.map { SlideMatch(slide, para, it until it + wanted.length) }
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        zip?.close()
        file?.delete()
    }
}

class SlideMatch(val slide: Int, val para: TextPara, val range: IntRange)

class Slide(val background: Fill, val shapes: List<Shape>) {
    val texts: List<TextBody> = shapes.flatMap { shape ->
        when (shape) {
            is Shape.Figure -> listOfNotNull(shape.text)
            is Shape.Table -> shape.rows.flatMap { row -> row.cells.mapNotNull { it.text } }
            is Shape.Missing -> emptyList()
        }
    }

    val images: Set<String> = buildSet {
        fun add(fill: Fill) { if (fill is Fill.Picture) add(fill.part) }
        add(background)
        shapes.forEach { shape ->
            when (shape) {
                is Shape.Figure -> add(shape.fill)
                is Shape.Table -> shape.rows.forEach { row -> row.cells.forEach { add(it.fill) } }
                is Shape.Missing -> Unit
            }
        }
    }
}

/** Caja sin girar; el giro (grados) y los reflejos se aplican sobre su centro. */
data class Frame(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val rotation: Float = 0f,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
)

sealed interface Shape {
    val frame: Frame

    class Figure(
        override val frame: Frame,
        val geometry: Geometry,
        val fill: Fill,
        val line: Line?,
        val text: TextBody?,
    ) : Shape

    class Table(override val frame: Frame, val columns: List<Float>, val rows: List<Row>) : Shape

    /** Gráficos y objetos que no se saben dibujar. */
    class Missing(override val frame: Frame) : Shape
}

class Row(val height: Float, val cells: List<Cell>)

class Cell(
    val column: Int,
    val columnSpan: Int,
    val rowSpan: Int,
    val fill: Fill,
    val text: TextBody?,
    val left: Line?,
    val top: Line?,
    val right: Line?,
    val bottom: Line?,
)

/** Los colores son ARGB. */
sealed interface Fill {
    data object None : Fill
    data class Solid(val color: Int) : Fill

    /** [angle] en grados, o null si va del centro hacia fuera. */
    data class Gradient(val stops: List<Pair<Float, Int>>, val angle: Float?) : Fill

    /** [crop] y [inset]: izquierda, arriba, derecha y abajo, en proporción. [tile]: se repite a esa escala. */
    data class Picture(
        val part: String,
        val crop: List<Float>,
        val inset: List<Float>,
        val alpha: Float,
        val tile: Float?,
    ) : Fill
}

class Line(val width: Float, val fill: Fill, val dash: String?, val head: String?, val tail: String?)

class TextBody(
    val paras: List<TextPara>,
    /** Izquierda, arriba, derecha y abajo. */
    val insets: List<Float>,
    /** "t", "ctr" o "b". */
    val anchor: String,
    val centered: Boolean = false,
    val wrap: Boolean = true,
    /** Giro del texto dentro de su caja: 0, 90 o 270. */
    val turn: Int = 0,
    /** El texto encoge hasta caber; [scale] es lo que ya encogió PowerPoint. */
    val shrink: Boolean = false,
    val scale: Float = 1f,
    val spacingCut: Float = 0f,
)

/** Una distancia en puntos o en proporción a la altura de la línea. */
data class Spacing(val value: Float, val relative: Boolean)

class TextPara(
    val runs: List<TextRun>,
    val align: String,
    val left: Float,
    val firstLine: Float,
    val before: Spacing,
    val after: Spacing,
    val line: Spacing,
    val bullet: TextRun?,
    /** Formato de un párrafo vacío, que también ocupa su línea. */
    val empty: TextRun,
) {
    val text: String = runs.joinToString("") { it.text }
}

data class TextRun(
    val text: String,
    val size: Float,
    val color: Int,
    val font: String?,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    /** Proporción del tamaño: positivo superíndice, negativo subíndice. */
    val baseline: Float = 0f,
    val highlight: Int? = null,
)
