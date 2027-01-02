package dev.aquino.officeviewer

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import android.text.style.TabStopSpan
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withSave
import dev.aquino.officeviewer.pptx.BLACK
import dev.aquino.officeviewer.pptx.Fill
import dev.aquino.officeviewer.pptx.Frame
import dev.aquino.officeviewer.pptx.GeoPath
import dev.aquino.officeviewer.pptx.Line
import dev.aquino.officeviewer.pptx.Shade
import dev.aquino.officeviewer.pptx.Shape
import dev.aquino.officeviewer.pptx.Slide
import dev.aquino.officeviewer.pptx.SlideMatch
import dev.aquino.officeviewer.pptx.Spacing
import dev.aquino.officeviewer.pptx.TextBody
import dev.aquino.officeviewer.pptx.TextPara
import dev.aquino.officeviewer.pptx.TextRun
import dev.aquino.officeviewer.pptx.WHITE
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** El texto se mide a este tamaño y luego se reduce: `StaticLayout` redondea a píxeles enteros. */
private const val DETAIL = 8f
private const val HIGHLIGHT = 0x80FFD54F.toInt()
private const val CURRENT_HIGHLIGHT = 0xB0FF9800.toInt()

/**
 * Dibuja una diapositiva en puntos; quien llama escala el lienzo. Prepara el texto al crearse, así que
 * conviene crearlo fuera del hilo principal. [missing] se escribe donde hay algo que no se sabe dibujar.
 */
class SlidePainter(
    private val slide: Slide,
    private val width: Float,
    private val height: Float,
    private val images: Map<String, Bitmap>,
    private val missing: String,
) {
    /** Una caja cuyo texto se puede cambiar, girada [rotation] grados sobre su centro. */
    class EditBox(val source: Int, val area: RectF, val rotation: Float) {
        fun contains(x: Float, y: Float): Boolean {
            val point = floatArrayOf(x, y)
            Matrix().apply { setRotate(-rotation, area.centerX(), area.centerY()) }.mapPoints(point)
            // Las cajas de una línea son bajas para el dedo.
            val extra = ((24f - area.height()) / 2).coerceAtLeast(0f)
            return point[0] in area.left..area.right && point[1] in area.top - extra..area.bottom + extra
        }
    }

    /** De abajo arriba, como se dibujan. */
    val boxes = ArrayList<EditBox>()
    private val steps: List<Canvas.() -> Unit> = slide.shapes.map(::prepare)
    private var matches: Map<TextPara, List<SlideMatch>> = emptyMap()
    private var current: SlideMatch? = null

    fun draw(canvas: Canvas, matches: Map<TextPara, List<SlideMatch>>, current: SlideMatch?) {
        this.matches = matches
        this.current = current
        // Dentro del lienzo, width y height son los suyos.
        val page = RectF(0f, 0f, width, height)
        canvas.withSave {
            clipRect(page)
            drawColor(WHITE)
            paintFill(slide.background, Path().apply { addRect(page, Path.Direction.CW) }, page, Shade.NONE)
            steps.forEach { it() }
        }
    }

    private fun prepare(shape: Shape): Canvas.() -> Unit = when (shape) {
        is Shape.Figure -> figure(shape)
        is Shape.Table -> table(shape)
        is Shape.Missing -> missing(shape.frame)
    }

    private fun figure(shape: Shape.Figure): Canvas.() -> Unit {
        val frame = shape.frame
        val box = RectF(0f, 0f, frame.width, frame.height)
        shape.source?.let { boxes += EditBox(it, RectF(frame.x, frame.y, frame.x + frame.width, frame.y + frame.height), frame.rotation) }
        val outlines = shape.geometry.paths.map { it to it.toPath() }
        val text = shape.text?.let { body ->
            val (left, top, right, bottom) = shape.geometry.textBox
            block(body, RectF(left, top, right, bottom))
        }
        return {
            withSave {
                translate(frame.x, frame.y)
                rotate(frame.rotation, box.centerX(), box.centerY())
                withSave {
                    scale(if (frame.flipH) -1f else 1f, if (frame.flipV) -1f else 1f, box.centerX(), box.centerY())
                    outlines.forEach { (outline, path) ->
                        if (outline.filled) paintFill(shape.fill, path, box, outline.shade)
                        if (outline.stroked) shape.line?.let { stroke(it, path, box, open = 'Z' !in outline.commands) }
                    }
                }
                if (text != null) {
                    if (frame.flipV) rotate(180f, box.centerX(), box.centerY())
                    text()
                }
            }
        }
    }

    private fun missing(frame: Frame): Canvas.() -> Unit {
        val run = TextRun(missing, 12f, 0xFF616161.toInt(), null)
        val para = TextPara(listOf(run), "ctr", 0f, 0f, Spacing(0f, false), Spacing(0f, false), Spacing(1f, true), null, run)
        val text = block(TextBody(listOf(para), List(4) { 4f }, "ctr", shrink = true), RectF(0f, 0f, frame.width, frame.height))
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFBDBDBD.toInt()
        }
        return {
            withSave {
                translate(frame.x, frame.y)
                drawRect(0f, 0f, frame.width, frame.height, border)
                text()
            }
        }
    }

    // Relleno y borde

    private fun Canvas.paintFill(fill: Fill, path: Path, box: RectF, shade: Shade) {
        if (fill == Fill.None) return
        if (fill is Fill.Picture) {
            val image = images[fill.part] ?: return
            withSave {
                clipPath(path)
                picture(fill, image, box)
            }
            return
        }
        drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color(fill, box, shade) })
    }

    private fun Canvas.picture(fill: Fill.Picture, image: Bitmap, box: RectF) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = (fill.alpha * 255).roundToInt().coerceIn(0, 255) }
        if (fill.tile != null) {
            // De los 96 ppp habituales de las imágenes a puntos.
            val scale = fill.tile * 0.75f
            paint.shader = BitmapShader(image, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                .apply { setLocalMatrix(Matrix().apply { setScale(scale, scale) }) }
            drawRect(box, paint)
            return
        }
        val (left, top, right, bottom) = fill.crop
        val shownWidth = 1 - left - right
        val shownHeight = 1 - top - bottom
        if (shownWidth <= 0 || shownHeight <= 0) return
        val (insetLeft, insetTop, insetRight, insetBottom) = fill.inset
        val target = RectF(
            box.left + box.width() * insetLeft, box.top + box.height() * insetTop,
            box.right - box.width() * insetRight, box.bottom - box.height() * insetBottom,
        )
        // La imagen entera, colocada para que lo recortado quede fuera; un recorte negativo deja margen.
        val whole = RectF(
            target.left - left / shownWidth * target.width(), target.top - top / shownHeight * target.height(),
            target.right + right / shownWidth * target.width(), target.bottom + bottom / shownHeight * target.height(),
        )
        withSave {
            clipRect(target)
            drawBitmap(image, null as Rect?, whole, paint)
        }
    }

    private fun Paint.color(fill: Fill, box: RectF, shade: Shade) {
        fun shaded(color: Int): Int = when (shade) {
            Shade.NONE -> color
            Shade.LIGHTEN -> blend(color, WHITE, 0.4f)
            Shade.LIGHTEN_LESS -> blend(color, WHITE, 0.2f)
            Shade.DARKEN -> blend(color, BLACK, 0.4f)
            Shade.DARKEN_LESS -> blend(color, BLACK, 0.2f)
        }
        when (fill) {
            is Fill.Solid -> color = shaded(fill.color)
            is Fill.Gradient -> {
                val colors = fill.stops.map { shaded(it.second) }.toIntArray()
                val positions = fill.stops.map { it.first }.toFloatArray()
                val angle = fill.angle
                shader = if (angle == null) {
                    RadialGradient(box.centerX(), box.centerY(), max(max(box.width(), box.height()) * 0.7f, 0.1f), colors, positions, Shader.TileMode.CLAMP)
                } else {
                    val radians = Math.toRadians(angle.toDouble())
                    val dx = cos(radians).toFloat()
                    val dy = sin(radians).toFloat()
                    val reach = (kotlin.math.abs(dx) * box.width() + kotlin.math.abs(dy) * box.height()) / 2
                    LinearGradient(
                        box.centerX() - dx * reach, box.centerY() - dy * reach, box.centerX() + dx * reach, box.centerY() + dy * reach,
                        colors, positions, Shader.TileMode.CLAMP,
                    )
                }
            }
            is Fill.Picture, Fill.None -> color = 0
        }
    }

    private fun Canvas.stroke(line: Line, path: Path, box: RectF, open: Boolean) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color(line.fill, box, Shade.NONE)
            style = Paint.Style.STROKE
            strokeWidth = line.width
            strokeMiter = 8f
            pathEffect = dashes(line)
        }
        drawPath(path, paint)
        if (!open || line.head == null && line.tail == null) return
        val measure = PathMeasure(path, false)
        val point = FloatArray(2)
        val tangent = FloatArray(2)
        paint.pathEffect = null
        if (line.head != null && measure.getPosTan(0f, point, tangent)) arrow(line, line.head, point, -tangent[0], -tangent[1], paint)
        if (line.tail != null && measure.getPosTan(measure.length, point, tangent)) arrow(line, line.tail, point, tangent[0], tangent[1], paint)
    }

    private fun Canvas.arrow(line: Line, type: String, tip: FloatArray, dx: Float, dy: Float, paint: Paint) {
        val size = max(line.width, 1.5f) * 3
        withSave {
            translate(tip[0], tip[1])
            rotate(Math.toDegrees(atan2(dy, dx).toDouble()).toFloat())
            val head = Path()
            when (type) {
                "oval" -> head.addOval(-size / 2, -size / 2, size / 2, size / 2, Path.Direction.CW)
                "diamond" -> { head.moveTo(size / 2, 0f); head.lineTo(0f, size / 2); head.lineTo(-size / 2, 0f); head.lineTo(0f, -size / 2); head.close() }
                else -> {
                    head.moveTo(-size, -size / 2)
                    head.lineTo(0f, 0f)
                    head.lineTo(-size, size / 2)
                    if (type == "stealth") head.lineTo(-size * 0.6f, 0f)
                    if (type != "arrow") head.close()
                }
            }
            drawPath(head, Paint(paint).apply { if (type != "arrow") style = Paint.Style.FILL })
        }
    }

    // Tablas

    private fun table(table: Shape.Table): Canvas.() -> Unit {
        val starts = table.columns.runningFold(0f) { sum, column -> sum + column }
        fun width(column: Int, span: Int) =
            starts[(column + span).coerceAtMost(starts.lastIndex)] - starts[column.coerceAtMost(starts.lastIndex)]
        val texts = table.rows.map { row ->
            row.cells.map { cell -> cell.text?.let { Prepared(it, width(cell.column, cell.columnSpan), null) } }
        }
        // Las filas crecen si su texto no cabe.
        val heights = table.rows.mapIndexed { r, row ->
            row.cells.indices.filter { row.cells[it].rowSpan == 1 }.maxOfOrNull { texts[r][it]?.neededHeight ?: 0f }?.coerceAtLeast(row.height) ?: row.height
        }
        val tops = heights.runningFold(0f) { sum, height -> sum + height }
        val boxes = table.rows.flatMapIndexed { r, row ->
            row.cells.mapIndexed { c, cell ->
                val left = starts[cell.column.coerceAtMost(starts.lastIndex)]
                val box = RectF(left, tops[r], left + width(cell.column, cell.columnSpan), tops[(r + cell.rowSpan).coerceAtMost(tops.lastIndex)])
                cell.source?.let { source -> boxes += EditBox(source, RectF(box).apply { offset(table.frame.x, table.frame.y) }, 0f) }
                Triple(cell, box, texts[r][c]?.place(box))
            }
        }
        return {
            withSave {
                translate(table.frame.x, table.frame.y)
                boxes.forEach { (cell, box, text) ->
                    paintFill(cell.fill, Path().apply { addRect(box, Path.Direction.CW) }, box, Shade.NONE)
                    text?.invoke(this)
                }
                boxes.forEach { (cell, box) ->
                    fun side(line: Line?, x1: Float, y1: Float, x2: Float, y2: Float) {
                        if (line == null) return
                        drawLine(x1, y1, x2, y2, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color(line.fill, box, Shade.NONE)
                            strokeWidth = line.width
                            pathEffect = dashes(line)
                        })
                    }
                    side(cell.left, box.left, box.top, box.left, box.bottom)
                    side(cell.top, box.left, box.top, box.right, box.top)
                    side(cell.right, box.right, box.top, box.right, box.bottom)
                    side(cell.bottom, box.left, box.bottom, box.right, box.bottom)
                }
            }
        }
    }

    // Texto

    private fun block(body: TextBody, box: RectF): Canvas.() -> Unit {
        val available = if (body.turn == 0) box.width() else box.height()
        val room = if (body.turn == 0) box.height() else box.width()
        return Prepared(body, available, room.takeIf { body.shrink }).place(box)
    }

    /** Un texto ya repartido en líneas para [width]; encoge si no cabe en [room]. */
    private inner class Prepared(private val body: TextBody, private val width: Float, room: Float?) {
        private val insetLeft = body.insets[0]
        private val insetTop = body.insets[1]
        private val insetRight = body.insets[2]
        private val insetBottom = body.insets[3]
        private val lines: List<PlacedPara>
        private val textHeight: Float

        init {
            var scale = body.scale
            var placed = arrange(scale)
            // Las fuentes de Android no miden igual que las de PowerPoint.
            if (room != null) {
                while (placed.height() > room - insetTop - insetBottom && scale > body.scale * 0.5f) {
                    scale *= 0.95f
                    placed = arrange(scale)
                }
            }
            lines = placed
            textHeight = placed.height()
        }

        val neededHeight get() = textHeight + insetTop + insetBottom

        private fun List<PlacedPara>.height() = lastOrNull()?.let { it.top + it.layout.height / DETAIL } ?: 0f

        private fun arrange(scale: Float): List<PlacedPara> {
            val available = if (body.wrap) width - insetLeft - insetRight else 10000f
            var y = 0f
            return body.paras.mapIndexed { index, para ->
                val size = (para.runs.maxOfOrNull { it.size } ?: para.empty.size) * scale
                fun Spacing.points() = if (relative) value * size * 1.2f else value * scale
                if (index > 0) y += para.before.points()
                val layout = para.layout(max(available, 1f), scale, body.spacingCut)
                PlacedPara(para, layout, para.bullet?.layout(scale), para.left + para.firstLine, y).also {
                    y += layout.height / DETAIL + para.after.points()
                }
            }
        }

        fun place(box: RectF): Canvas.() -> Unit {
            val turned = body.turn != 0
            val boxWidth = if (turned) box.height() else box.width()
            val boxHeight = if (turned) box.width() else box.height()
            val free = boxHeight - insetTop - insetBottom - textHeight
            val y = insetTop + when (body.anchor) { "ctr" -> free / 2; "b" -> free; else -> 0f }
            val used = lines.maxOfOrNull { line -> (0 until line.layout.lineCount).maxOf { line.layout.getLineWidth(it) } / DETAIL } ?: 0f
            val inner = boxWidth - insetLeft - insetRight
            // Sin ajuste de línea el texto puede salirse de la caja, hacia donde diga su alineación.
            val x = insetLeft + when {
                !body.wrap -> when (lines.firstOrNull()?.para?.align) {
                    "ctr" -> (inner - 10000f) / 2
                    "r" -> inner - 10000f
                    else -> if (body.centered) (inner - used) / 2 else 0f
                }
                body.centered && lines.all { it.para.align == "l" } -> ((inner - used) / 2).coerceAtLeast(0f)
                else -> 0f
            }
            return {
                withSave {
                    translate(box.centerX(), box.centerY())
                    rotate(body.turn.toFloat())
                    translate(-boxWidth / 2 + x, -boxHeight / 2 + y)
                    lines.forEach { it.draw(this) }
                }
            }
        }
    }

    private inner class PlacedPara(
        val para: TextPara, val layout: StaticLayout, val bullet: StaticLayout?, val bulletX: Float, val top: Float,
    ) {
        fun draw(canvas: Canvas) = canvas.withSave {
            translate(0f, top)
            scale(1 / DETAIL, 1 / DETAIL)
            matches[para]?.forEach { match ->
                val area = Path()
                layout.getSelectionPath(match.range.first, match.range.last + 1, area)
                drawPath(area, Paint().apply { color = if (match === current) CURRENT_HIGHLIGHT else HIGHLIGHT })
            }
            layout.draw(this)
            if (bullet != null) withSave {
                // Si el texto no está a la izquierda, la viñeta lo acompaña.
                val shift = if (para.align == "l" || para.align == "just") 0f else layout.getLineLeft(0) - layout.getParagraphLeft(0)
                translate(bulletX.coerceAtLeast(0f) * DETAIL + shift, (layout.getLineBaseline(0) - bullet.getLineBaseline(0)).toFloat())
                bullet.draw(this)
            }
        }
    }

    private fun TextRun.layout(scale: Float): StaticLayout {
        val text = SpannableStringBuilder(text).apply { setSpan(RunSpan(this@layout, scale), 0, length, Spanned.SPAN_INCLUSIVE_INCLUSIVE) }
        val width = Layout.getDesiredWidth(text, textPaint()).roundToInt() + 1
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint(), width).setIncludePad(false).build()
    }

    private fun TextPara.layout(width: Float, scale: Float, spacingCut: Float): StaticLayout {
        val text = SpannableStringBuilder()
        runs.ifEmpty { listOf(empty.copy(text = "\u200B")) }.forEach { run ->
            val start = text.length
            text.append(run.text)
            text.setSpan(RunSpan(run, scale), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val rest = left.coerceIn(0f, width * 0.8f)
        var first = (left + firstLine).coerceIn(0f, width * 0.8f)
        bullet?.let { first = max(rest, first + it.layout(scale).width / DETAIL + 2) }
        val whole = Spanned.SPAN_INCLUSIVE_INCLUSIVE
        text.setSpan(LeadingMarginSpan.Standard((first * DETAIL).roundToInt(), (rest * DETAIL).roundToInt()), 0, text.length, whole)
        if ('\t' in text) for (i in 1..20) text.setSpan(TabStopSpan.Standard((i * 72 * DETAIL).roundToInt()), 0, text.length, whole)
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, textPaint(), (width * DETAIL).roundToInt())
            .setIncludePad(false)
            .setAlignment(
                when (align) {
                    "ctr" -> Layout.Alignment.ALIGN_CENTER
                    "r" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_NORMAL
                },
            )
        if (align == "just") builder.setJustificationMode(LineBreaker.JUSTIFICATION_MODE_INTER_WORD)
        val size = (runs.maxOfOrNull { it.size } ?: empty.size) * scale
        val multiple = if (line.relative) line.value - spacingCut else line.value * scale / (size * 1.17f)
        return builder.setLineSpacing(0f, multiple.coerceIn(0.5f, 5f)).build()
    }
}

private fun textPaint() = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG)

private class RunSpan(private val run: TextRun, private val scale: Float) : MetricAffectingSpan() {
    private val font = androidFont(run.font)

    override fun updateMeasureState(paint: TextPaint) {
        val style = when {
            run.bold && run.italic -> Typeface.BOLD_ITALIC
            run.bold -> Typeface.BOLD
            run.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        paint.typeface = Typeface.create(font.family, style)
        paint.textScaleX = font.narrowing
        val size = run.size * scale * DETAIL
        paint.textSize = if (run.baseline == 0f) size else size * 0.66f
        paint.baselineShift -= (run.baseline * size).roundToInt()
    }

    override fun updateDrawState(paint: TextPaint) {
        updateMeasureState(paint)
        paint.color = run.color
        paint.isUnderlineText = run.underline
        paint.isStrikeThruText = run.strike
        run.highlight?.let { paint.bgColor = it }
    }
}

private class AndroidFont(val family: String, val narrowing: Float)

/** La fuente de Android más parecida, estrechada para que las líneas se corten donde en PowerPoint. */
private fun androidFont(name: String?): AndroidFont {
    val font = name.orEmpty().lowercase()
    fun any(vararg names: String) = names.any { it in font }
    return when {
        any("narrow", "condensed") -> AndroidFont("sans-serif-condensed", 1f)
        any("consolas", "courier", "mono") -> AndroidFont("monospace", if (any("consolas")) 0.92f else 1f)
        any("garamond") -> AndroidFont("serif", 0.83f)
        any("times", "cambria") -> AndroidFont("serif", 0.9f)
        any("georgia", "serif", "palatino", "book antiqua", "century", "constantia") && !any("sans") -> AndroidFont("serif", 0.97f)
        any("calibri", "carlito", "corbel", "candara", "gill sans") -> AndroidFont("sans-serif", 0.91f)
        any("aptos") -> AndroidFont("sans-serif", 0.97f)
        any("verdana") -> AndroidFont("sans-serif", 1.12f)
        else -> AndroidFont("sans-serif", 1f)
    }
}

private fun blend(color: Int, other: Int, part: Float) =
    ColorUtils.setAlphaComponent(ColorUtils.blendARGB(color or BLACK, other, part), color ushr 24)

private fun dashes(line: Line): DashPathEffect? {
    val pattern = when (line.dash) {
        null -> return null
        "sysDot", "dot" -> listOf(1f, if (line.dash == "dot") 3f else 1f)
        "sysDash" -> listOf(3f, 1f)
        "lgDash" -> listOf(8f, 3f)
        "dashDot", "sysDashDot" -> listOf(4f, 3f, 1f, 3f)
        "lgDashDot" -> listOf(8f, 3f, 1f, 3f)
        "lgDashDotDot", "sysDashDotDot" -> listOf(8f, 3f, 1f, 3f, 1f, 3f)
        else -> listOf(4f, 3f)
    }
    return DashPathEffect(pattern.map { it * max(line.width, 0.5f) }.toFloatArray(), 0f)
}

private fun GeoPath.toPath() = Path().also { path ->
    var i = 0
    commands.forEach { command ->
        when (command) {
            'M' -> { path.moveTo(points[i], points[i + 1]); i += 2 }
            'L' -> { path.lineTo(points[i], points[i + 1]); i += 2 }
            'C' -> {
                path.cubicTo(points[i], points[i + 1], points[i + 2], points[i + 3], points[i + 4], points[i + 5])
                i += 6
            }
            else -> path.close()
        }
    }
}
