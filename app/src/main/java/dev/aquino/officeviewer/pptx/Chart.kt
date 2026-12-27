package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.descendants
import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import dev.aquino.officeviewer.xlsx.NumberFormat
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import org.w3c.dom.Element

private const val AXIS_COLOR = 0xFF9E9E9E.toInt()
private const val GRID_COLOR = 0x409E9E9E
private val ROUND = setOf("pieChart", "pie3DChart", "ofPieChart", "doughnutChart")
private val FLAT = setOf("barChart", "bar3DChart", "lineChart", "line3DChart", "areaChart", "area3DChart", "scatterChart")

/**
 * Convierte un gráfico en figuras normales, con los valores que guarda la presentación. La colocación es
 * propia, no la exacta de PowerPoint. Null si es de un tipo que no se sabe dibujar.
 */
class ChartReader(
    private val palette: Palette,
    private val locale: Locale,
    private val fill: (Element) -> Fill?,
    private val line: (Element) -> Line?,
) {
    private class Series(
        val name: String,
        val categories: Map<Int, String>,
        val x: Map<Int, Double>,
        val values: Map<Int, Double>,
        val format: String,
        val element: Element,
        val color: Int,
    )

    private class Group(val kind: String, val element: Element, val series: List<Series>, val axes: List<String>)

    /** De valores a una proporción entre 0 y 1. */
    private class Scale(val low: Double, val high: Double, val step: Double, val reversed: Boolean) {
        fun place(value: Double): Float = ((value - low) / (high - low)).coerceIn(0.0, 1.0).toFloat().let { if (reversed) 1 - it else it }
        val ticks: List<Double> get() = generateSequence(0) { it + 1 }.map { low + step * it }.takeWhile { it <= high + step / 1000 }.take(50).toList()
    }

    private class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width get() = right - left
        val height get() = bottom - top
    }

    private val out = ArrayList<Shape>()
    private var originX = 0f
    private var originY = 0f
    private var textSize = 10f
    private var textColor = BLACK
    private var font: String? = null

    fun read(root: Element, frame: Frame, themeFont: String?): List<Shape>? {
        val chart = root.kid("chart") ?: return null
        val plot = chart.kid("plotArea") ?: return null
        val kinds = plot.kids().filter { it.localName.endsWith("Chart") }
        val round = kinds.size == 1 && kinds[0].localName in ROUND
        if (kinds.isEmpty() || !round && kinds.any { it.localName !in FLAT }) return null
        originX = frame.x
        originY = frame.y
        font = themeFont
        root.kid("txPr")?.descendants("defRPr")?.firstOrNull()?.let { text ->
            text.getAttribute("sz").toFloatOrNull()?.let { textSize = it / 100 }
            (fill(text) as? Fill.Solid)?.let { textColor = it.color }
        }
        if (textColor == BLACK) palette.named("tx1")?.let { textColor = it }

        var count = 0
        val groups = kinds.map { kind ->
            Group(kind.localName, kind, kind.kids("ser").map { series(it, count++) }, kind.kids("axId").map { it.getAttribute("val") })
        }
        val all = groups.flatMap { it.series }
        if (all.none { it.values.isNotEmpty() }) return null

        root.kid("spPr")?.let { box(0f, 0f, frame.width, frame.height, fill(it) ?: Fill.None, it.kid("ln")?.let(line)) }
        var area = Area(8f, 8f, frame.width - 8, frame.height - 8)
        title(chart, all)?.let { (text, size) ->
            val lines = ceil(width(text, size) / area.width).coerceIn(1f, 3f)
            label(text, area.left, area.top, area.width, size * 1.25f * lines, "ctr", "ctr", size)
            area = Area(area.left, area.top + size * 1.25f * lines + 6, area.right, area.bottom)
        }
        val entries = if (round) {
            val series = all[0]
            series.values.keys.sorted().map { (series.categories[it] ?: "${it + 1}") to pointFill(series, it, true) }
        } else all.map { it.name to seriesFill(it, groups.first { group -> it in group.series }.kind) }
        chart.kid("legend")?.let { area = legend(it.value("legendPos") ?: "r", entries, area) }
        if (area.width < 20 || area.height < 20) return out
        if (round) pie(groups[0], area) else axes(plot, groups, area)
        return out
    }

    private fun title(chart: Element, series: List<Series>): Pair<String, Float>? {
        if (chart.value("autoTitleDeleted").isTrue()) return null
        val title = chart.kid("title") ?: return null
        val written = title.descendants("p").joinToString("\n") { p -> p.descendants("t").joinToString("") { it.textContent } }.trim()
        val text = written.ifEmpty { series.singleOrNull()?.name.orEmpty() }.ifEmpty { return null }
        val size = title.descendants("rPr").plus(title.descendants("defRPr")).firstNotNullOfOrNull { it.getAttribute("sz").toFloatOrNull() }
        return text to (size?.div(100) ?: (textSize * 1.2f))
    }

    private fun series(element: Element, order: Int): Series {
        val index = element.value("idx")?.toIntOrNull() ?: order
        val values = element.kid("val") ?: element.kid("yVal")
        val categories = element.kid("cat")
        val formatted = categories?.descendants("numCache")?.firstOrNull()?.kid("formatCode")?.textContent?.let { NumberFormat(it, locale) }
        // En las categorías de varios niveles basta el más concreto.
        val labels = (categories?.descendants("lvl")?.firstOrNull() ?: categories).points().mapValues { (_, text) ->
            text.toDoubleOrNull()?.let { formatted?.format(it) } ?: text
        }
        return Series(
            name = element.kid("tx")?.descendants("v")?.firstOrNull()?.textContent.orEmpty(),
            categories = labels,
            x = element.kid("xVal").numbers(),
            values = values.numbers(),
            format = values?.descendants("formatCode")?.firstOrNull()?.textContent ?: "General",
            element = element,
            color = accent(index),
        )
    }

    private fun Element?.points(): Map<Int, String> = this?.descendants("pt").orEmpty().mapNotNull { point ->
        val index = point.getAttribute("idx").toIntOrNull() ?: return@mapNotNull null
        point.kid("v")?.textContent?.let { index to it }
    }.toMap()

    private fun Element?.numbers(): Map<Int, Double> =
        points().mapNotNull { (index, text) -> text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { index to it } }.toMap()

    private fun accent(index: Int): Int {
        val base = palette.named("accent${index % 6 + 1}") ?: AXIS_COLOR
        // A partir del séptimo se repiten, más oscuros.
        return if (index < 6) base else BLACK or (0..2).sumOf { ((base shr it * 8 and 0xFF) * 3 / 5) shl it * 8 }
    }

    private fun seriesFill(series: Series, kind: String): Fill {
        val properties = series.element.kid("spPr")
        val drawn = if (kind.startsWith("line") || kind == "scatterChart") {
            properties?.kid("ln")?.let(fill)?.takeIf { it != Fill.None } ?: series.element.kid("marker")?.kid("spPr")?.let(fill)
        } else properties?.let(fill)
        return drawn ?: Fill.Solid(series.color)
    }

    private fun pointFill(series: Series, index: Int, varied: Boolean): Fill =
        series.element.kids("dPt").firstOrNull { it.value("idx") == index.toString() }?.kid("spPr")?.let(fill)
            ?: series.element.kid("spPr")?.let(fill)
            ?: Fill.Solid(if (varied) accent(index) else series.color)

    private fun legend(position: String, entries: List<Pair<String, Fill>>, area: Area): Area {
        val row = textSize * 1.5f
        val key = textSize * 0.7f
        fun entry(entry: Pair<String, Fill>, x: Float, y: Float, width: Float) {
            box(x, y + (row - key) / 2, key, key, entry.second, null)
            label(entry.first, x + key + 4, y, width - key - 4, row, "l", "ctr")
        }
        if (position == "b" || position == "t") {
            val widths = entries.map { width(it.first) + key + 14 }
            // Se reparten en las filas que hagan falta.
            val rows = ArrayList<MutableList<Int>>()
            var used = Float.MAX_VALUE
            entries.indices.forEach {
                if (used + widths[it] > area.width) {
                    rows += ArrayList<Int>()
                    used = 0f
                }
                rows.last() += it
                used += widths[it]
            }
            val shown = rows.take((area.height / 3 / row).toInt().coerceAtLeast(1))
            val height = shown.size * row
            val top = if (position == "t") area.top else area.bottom - height
            shown.forEachIndexed { r, items ->
                var x = area.left + (area.width - items.sumOf { widths[it].toDouble() }.toFloat()).coerceAtLeast(0f) / 2
                items.forEach {
                    entry(entries[it], x, top + r * row, widths[it])
                    x += widths[it]
                }
            }
            return if (position == "t") Area(area.left, area.top + height + 6, area.right, area.bottom)
            else Area(area.left, area.top, area.right, area.bottom - height - 6)
        }
        val width = min(entries.maxOf { width(it.first) } + key + 10, area.width / 3)
        val shown = entries.take((area.height / row).toInt())
        val x = if (position == "l") area.left else area.right - width
        val y = area.top + (area.height - shown.size * row) / 2
        shown.forEachIndexed { i, item -> entry(item, x, y + i * row, width) }
        return if (position == "l") Area(area.left + width + 6, area.top, area.right, area.bottom)
        else Area(area.left, area.top, area.right - width - 6, area.bottom)
    }

    private fun pie(group: Group, area: Area) {
        val series = group.series[0]
        val points = series.values.toSortedMap().mapValues { abs(it.value) }
        val total = points.values.sum()
        if (total == 0.0) return
        val radius = min(area.width, area.height) / 2 * 0.95f
        val hole = if (group.kind == "doughnutChart") radius * (group.element.value("holeSize")?.toFloatOrNull() ?: 50f) / 100 else 0f
        val centerX = area.left + area.width / 2
        val centerY = area.top + area.height / 2
        var angle = (group.element.value("firstSliceAng")?.toDoubleOrNull() ?: 0.0) * PI / 180 - PI / 2
        val texts = ArrayList<() -> Unit>()
        points.forEach { (index, value) ->
            val sweep = value / total * 2 * PI
            val steps = ceil(sweep / (PI / 90)).toInt().coerceAtLeast(1)
            fun arc(distance: Float) = (0..steps).map {
                val at = angle + sweep * it / steps
                centerX + distance * cos(at).toFloat() to centerY + distance * sin(at).toFloat()
            }
            val border = Line(0.75f, Fill.Solid(WHITE), null, null, null).takeIf { points.size > 1 }
            polygon(arc(radius) + if (hole > 0) arc(hole).reversed() else listOf(centerX to centerY), pointFill(series, index, true), border)
            val text = pointLabel(series, group, index, value, value / total)
            if (text != null) {
                val at = angle + sweep / 2
                val distance = if (hole > 0) (radius + hole) / 2 else radius * 0.65f
                val x = centerX + distance * cos(at).toFloat()
                val y = centerY + distance * sin(at).toFloat()
                texts += { label(text, x - 50, y - textSize, 100f, textSize * 2, "ctr", "ctr") }
            }
            angle += sweep
        }
        texts.forEach { it() }
    }

    private fun pointLabel(series: Series, group: Group, index: Int, value: Double, part: Double?): String? {
        val general = series.element.kid("dLbls") ?: group.element.kid("dLbls") ?: return null
        val own = general.kids("dLbl").firstOrNull { it.value("idx") == index.toString() }
        if (own?.value("delete").isTrue()) return null
        val settings = own?.takeIf { it.kid("showVal") != null } ?: general
        if (settings.value("delete").isTrue()) return null
        val code = (settings.kid("numFmt") ?: general.kid("numFmt"))?.takeIf { !it.getAttribute("sourceLinked").isTrue() }?.getAttribute("formatCode")
        val showsPart = part != null && settings.value("showPercent").isTrue()
        return listOfNotNull(
            series.name.takeIf { settings.value("showSerName").isTrue() },
            series.categories[index].takeIf { settings.value("showCatName").isTrue() },
            if (settings.value("showVal").isTrue()) NumberFormat(code?.takeIf { !showsPart } ?: series.format, locale).format(value) else null,
            if (showsPart) NumberFormat(code ?: "0%", locale).format(part) else null,
        ).joinToString("\n").ifEmpty { null }
    }

    // Gráficos con ejes

    private fun axes(plot: Element, groups: List<Group>, whole: Area) {
        val axisById = plot.kids().filter { it.localName.endsWith("Ax") }.associateBy { it.value("axId").orEmpty() }
        fun valueAxis(group: Group): Element? {
            val own = group.axes.mapNotNull(axisById::get).filter { it.localName == "valAx" }
            return if (group.kind == "scatterChart") own.lastOrNull() else own.firstOrNull()
        }
        val scatter = groups.all { it.kind == "scatterChart" }
        val horizontal = groups.any { it.element.value("barDir") == "bar" }
        val base = groups[0].axes.mapNotNull(axisById::get).let { own ->
            if (scatter) own.firstOrNull() else own.firstOrNull { it.localName != "valAx" }
        }
        val byAxis = groups.groupBy { valueAxis(it)?.value("axId") }
        val scales = byAxis.mapValues { (_, members) -> valueScale(members, valueAxis(members[0])) }
        val primary = byAxis.keys.first()
        val secondary = byAxis.keys.elementAtOrNull(1)?.takeIf { !horizontal }

        fun texts(axis: String?): List<Pair<Double, String>> {
            val element = axis?.let(axisById::get)
            val scale = scales.getValue(axis)
            if (element?.value("delete").isTrue() || element?.value("tickLblPos") == "none") return emptyList()
            val members = byAxis.getValue(axis)
            return ticks(scale, element, if (members.any { it.isPercent }) "0%" else members[0].series.firstOrNull()?.format ?: "General")
        }

        val count = groups.flatMap { it.series }.maxOf { series -> (series.values.keys + series.categories.keys).maxOrNull() ?: 0 } + 1
        val names = groups.flatMap { it.series }.firstOrNull { it.categories.isNotEmpty() }?.categories.orEmpty()
        val baseScale = if (scatter) scale(groups.flatMap { g -> g.series.flatMap { it.x.values.ifEmpty { it.values.keys.map { i -> i + 1.0 } } } }, base, false) else null
        val baseHidden = base?.value("delete").isTrue() || base?.value("tickLblPos") == "none"
        val baseTexts = when {
            baseHidden -> emptyList()
            baseScale != null -> ticks(baseScale, base, "General").map { it.second }
            else -> (0 until count).map { names[it] ?: "${it + 1}" }
        }
        val valueTexts = texts(primary)
        val otherTexts = secondary?.let(::texts).orEmpty()

        // Sitio para los rótulos de los ejes.
        val row = textSize * 1.3f
        val sideTexts = if (horizontal) baseTexts else valueTexts.map { it.second }
        val side = min((sideTexts.maxOfOrNull { width(it) } ?: 0f) + 6, whole.width * 0.35f)
        val otherSide = (otherTexts.maxOfOrNull { width(it.second) } ?: -6f) + 6
        val inner = whole.width - side - otherSide
        val slot = if (scatter) inner else inner / count
        val longest = baseTexts.flatMap { it.split(' ') }.maxOfOrNull { width(it) } ?: 0f
        // Si las categorías no caben, se salta alguna.
        val skip = if (horizontal || scatter) ceil(row / ((whole.height - row) / count)).toInt().coerceAtLeast(1)
        else ceil(longest / (slot - 2).coerceAtLeast(1f)).toInt().coerceIn(1, count)
        val lines = if (horizontal || scatter) 1 else baseTexts.maxOfOrNull { ceil(width(it) / (slot * skip - 2).coerceAtLeast(1f)).toInt() }?.coerceIn(1, 3) ?: 0
        val bottomRow = if ((if (horizontal) valueTexts.size else baseTexts.size) == 0) 0f else row * lines + 4
        val area = Area(whole.left + side, whole.top + textSize / 2, whole.right - otherSide, whole.bottom - bottomRow)
        if (area.width < 10 || area.height < 10) return
        val frame = Frame(originX, originY, 0f, 0f)

        // Cuadrícula y rótulos de los valores.
        val valueScale = scales.getValue(primary)
        val grid = primary?.let(axisById::get)?.kid("majorGridlines")
        val gridLine = grid?.let { it.kid("spPr")?.kid("ln")?.let(line) ?: Line(0.75f, Fill.Solid(GRID_COLOR), null, null, null) }
        valueScale.ticks.forEach { tick ->
            val at = valueScale.place(tick)
            if (gridLine != null) {
                if (horizontal) (area.left + at * area.width).let { path(frame, listOf(it to area.top, it to area.bottom), gridLine) }
                else (area.bottom - at * area.height).let { path(frame, listOf(area.left to it, area.right to it), gridLine) }
            }
        }
        valueTexts.forEach { (tick, text) ->
            val at = valueScale.place(tick)
            if (horizontal) label(text, area.left + at * area.width - 40, area.bottom + 3, 80f, row, "ctr", "t")
            else label(text, whole.left, area.bottom - at * area.height - row / 2, side - 5, row, "r", "ctr")
        }
        otherTexts.forEach { (tick, text) ->
            label(text, area.right + 5, area.bottom - scales.getValue(secondary).place(tick) * area.height - row / 2, otherSide, row, "l", "ctr")
        }

        // Las categorías de un gráfico de barras horizontales van de abajo arriba.
        val reversed = base?.kid("scaling")?.value("orientation") == "maxMin"
        fun slotStart(index: Int): Float {
            val shown = if (reversed) count - 1 - index else index
            return if (horizontal) area.bottom - (shown + 1) * area.height / count else area.left + shown * area.width / count
        }
        val slotSize = (if (horizontal) area.height else area.width) / count
        if (baseScale != null) {
            if (!baseHidden) ticks(baseScale, base, "General").forEach { (tick, text) ->
                label(text, area.left + baseScale.place(tick) * area.width - 40, area.bottom + 3, 80f, row, "ctr", "t")
            }
        } else baseTexts.forEachIndexed { index, text ->
            if (index % skip != 0) return@forEachIndexed
            if (horizontal) label(text, whole.left, slotStart(index), side - 5, slotSize, "r", "ctr")
            else label(text, slotStart(index) - slotSize * (skip - 1) / 2, area.bottom + 3, slotSize * skip, bottomRow, "ctr", "t")
        }

        val texts = ArrayList<() -> Unit>()
        // Las áreas detrás y las líneas delante.
        groups.sortedBy { if (it.kind.startsWith("area")) 0 else if (it.kind.startsWith("bar")) 1 else 2 }.forEach { group ->
            val scale = scales.getValue(valueAxis(group)?.value("axId"))
            val stacks = Stacks(group)
            fun point(x: Float, value: Double) = x to area.bottom - scale.place(value) * area.height
            when {
                group.kind.startsWith("bar") -> {
                    val gap = (group.element.value("gapWidth")?.toFloatOrNull() ?: 150f) / 100
                    val overlap = if (group.isStacked) 1f else (group.element.value("overlap")?.toFloatOrNull() ?: 0f) / 100
                    val bars = group.series.size
                    val size = slotSize / (bars - (bars - 1) * overlap + gap)
                    val varied = bars == 1 && group.element.value("varyColors").isTrue()
                    group.series.forEachIndexed { s, series ->
                        series.values.toSortedMap().forEach { (index, value) ->
                            val (from, to) = stacks.next(index, value)
                            // En horizontal, la primera serie queda abajo.
                            val order = if (horizontal && !reversed) bars - 1 - s else s
                            val start = slotStart(index) + size * gap / 2 + order * size * (1 - overlap)
                            val a = scale.place(from)
                            val b = scale.place(to)
                            val low = min(a, b)
                            val long = abs(a - b)
                            val paint = pointFill(series, index, varied)
                            val border = series.element.kid("spPr")?.kid("ln")?.let(line)
                            val text = pointLabel(series, group, index, value, null)
                            val inside = group.isStacked
                            if (horizontal) {
                                val x = area.left + low * area.width
                                box(x, start, long * area.width, size, paint, border)
                                if (text != null) texts += {
                                    if (inside) label(text, x, start, long * area.width, size, "ctr", "ctr")
                                    else label(text, x + long * area.width + 3, start, 80f, size, "l", "ctr")
                                }
                            } else {
                                val y = area.bottom - (low + long) * area.height
                                box(start, y, size, long * area.height, paint, border)
                                if (text != null) texts += {
                                    if (inside) label(text, start - 20, y, size + 40, long * area.height, "ctr", "ctr")
                                    else label(text, start - 20, y - row, size + 40, row, "ctr", "b")
                                }
                            }
                        }
                    }
                }
                group.kind.startsWith("area") -> group.series.forEach { series ->
                    val edges = (0 until count).map { index -> stacks.next(index, series.values[index] ?: 0.0) }
                    val middle = { index: Int -> area.left + if (count == 1) area.width / 2 else index * area.width / (count - 1) }
                    polygon(
                        edges.mapIndexed { i, edge -> point(middle(i), edge.second) } + edges.mapIndexed { i, edge -> point(middle(i), edge.first) }.reversed(),
                        seriesFill(series, group.kind), null,
                    )
                }
                else -> group.series.forEach { series ->
                    val points = series.values.toSortedMap().map { (index, value) ->
                        val x = if (baseScale != null) area.left + baseScale.place(series.x[index] ?: (index + 1.0)) * area.width
                        else slotStart(index) + slotSize / 2
                        val shown = if (group.isStacked) stacks.next(index, value).second else value
                        pointLabel(series, group, index, value, null)?.let { text ->
                            val (px, py) = point(x, shown)
                            texts += { label(text, px - 40, py - row - 3, 80f, row, "ctr", "b") }
                        }
                        index to point(x, shown)
                    }
                    val properties = series.element.kid("spPr")?.kid("ln")
                    val hidden = properties?.let(fill) == Fill.None || group.element.value("scatterStyle") == "marker"
                    val stroke = properties?.let(line) ?: Line(2.25f, Fill.Solid(series.color), null, null, null)
                    if (!hidden) {
                        // Un valor que falta corta la línea.
                        var from = 0
                        for (i in 1..points.size) if (i == points.size || group.kind != "scatterChart" && points[i].first != points[i - 1].first + 1) {
                            if (i - from > 1) path(frame, points.subList(from, i).map { it.second }, stroke)
                            from = i
                        }
                    }
                    val marker = series.element.kid("marker")
                    val marked = if (group.kind == "scatterChart") marker?.value("symbol") != "none"
                    else group.element.value("marker").isTrue() && marker?.value("symbol") != "none"
                    if (marked || points.size == 1) {
                        val size = marker?.value("size")?.toFloatOrNull() ?: 6f
                        val paint = marker?.kid("spPr")?.let(fill) ?: Fill.Solid((stroke.fill as? Fill.Solid)?.color ?: series.color)
                        points.forEach { (_, at) ->
                            polygon(List(24) { at.first + size / 2 * cos(it * PI / 12).toFloat() to at.second + size / 2 * sin(it * PI / 12).toFloat() }, paint, null)
                        }
                    }
                }
            }
        }
        val axisLine = Line(0.75f, Fill.Solid(AXIS_COLOR), null, null, null)
        if (!base?.value("delete").isTrue()) {
            val zero = valueScale.place(0.0.coerceIn(valueScale.low, valueScale.high))
            if (horizontal) (area.left + zero * area.width).let { path(frame, listOf(it to area.top, it to area.bottom), axisLine) }
            else (area.bottom - zero * area.height).let { path(frame, listOf(area.left to it, area.right to it), axisLine) }
        }
        texts.forEach { it() }
    }

    private val Group.isPercent get() = element.value("grouping") == "percentStacked"
    private val Group.isStacked get() = isPercent || element.value("grouping") == "stacked"

    /** Acumula los valores de cada categoría: los positivos hacia arriba y los negativos hacia abajo. */
    private inner class Stacks(private val group: Group) {
        private val up = HashMap<Int, Double>()
        private val down = HashMap<Int, Double>()

        fun next(index: Int, value: Double): Pair<Double, Double> {
            if (!group.isStacked) return 0.0 to value
            val total = if (group.isPercent) group.series.sumOf { abs(it.values[index] ?: 0.0) } else 1.0
            val part = if (total == 0.0) 0.0 else value / total
            val stack = if (part < 0) down else up
            val from = stack[index] ?: 0.0
            stack[index] = from + part
            return from to from + part
        }
    }

    private fun valueScale(groups: List<Group>, axis: Element?): Scale {
        val values = groups.flatMap { group ->
            val stacks = Stacks(group)
            group.series.flatMap { series -> series.values.map { (index, value) -> stacks.next(index, value).second } }
        }
        return scale(values, axis, fromZero = groups.any { !it.kind.startsWith("line") && it.kind != "scatterChart" })
    }

    private fun scale(values: List<Double>, axis: Element?, fromZero: Boolean): Scale {
        val scaling = axis?.kid("scaling")
        var low = values.minOrNull() ?: 0.0
        var high = values.maxOrNull() ?: 1.0
        // Como Office: se empieza en cero salvo que los valores estén lejos y muy juntos.
        if (low > 0 && (fromZero || low < high * 5 / 6)) low = 0.0
        if (high < 0 && (fromZero || high > low * 5 / 6)) high = 0.0
        if (low == high) if (high == 0.0) high = 1.0 else if (high > 0) low = 0.0 else high = 0.0
        val fixedLow = scaling?.value("min")?.toDoubleOrNull()
        val fixedHigh = scaling?.value("max")?.toDoubleOrNull()
        val step = axis?.value("majorUnit")?.toDoubleOrNull()?.takeIf { it > 0 } ?: niceStep((fixedHigh ?: high) - (fixedLow ?: low))
        val from = fixedLow ?: (floor(low / step + 1e-9) * step)
        var to = fixedHigh ?: (ceil(high / step - 1e-9) * step)
        if (to <= from) to = from + step
        return Scale(from, to, step, scaling?.value("orientation") == "maxMin")
    }

    private fun niceStep(range: Double): Double {
        if (range <= 0) return 1.0
        val rough = range / 5
        val power = 10.0.pow(floor(log10(rough)))
        return power * when {
            rough / power <= 1.0001 -> 1
            rough / power <= 2.0001 -> 2
            rough / power <= 5.0001 -> 5
            else -> 10
        }
    }

    private fun ticks(scale: Scale, axis: Element?, inherited: String): List<Pair<Double, String>> {
        val format = axis?.kid("numFmt")
        val code = format?.takeIf { !it.getAttribute("sourceLinked").isTrue() }?.getAttribute("formatCode") ?: inherited
        val shown = NumberFormat(code, locale)
        // Los restos de sumar decimales no deben verse.
        return scale.ticks.map { it to shown.format(if (abs(it) < scale.step / 1000) 0.0 else it) }
    }

    // Figuras

    private fun box(x: Float, y: Float, width: Float, height: Float, fill: Fill, line: Line?) {
        out += Shape.Figure(Frame(originX + x, originY + y, width, height), geometry(null, width, height), fill, line, null)
    }

    private fun path(frame: Frame, points: List<Pair<Float, Float>>, line: Line) {
        out += Shape.Figure(frame, Geometry(listOf(outline(points, closed = false)), NO_TEXT), Fill.None, line, null)
    }

    private fun polygon(points: List<Pair<Float, Float>>, fill: Fill, line: Line?) {
        val x = points.minOf { it.first }
        val y = points.minOf { it.second }
        val frame = Frame(originX + x, originY + y, points.maxOf { it.first } - x, points.maxOf { it.second } - y)
        val inside = points.map { it.first - x to it.second - y }
        out += Shape.Figure(frame, Geometry(listOf(outline(inside, closed = true)), NO_TEXT), fill, line, null)
    }

    private fun outline(points: List<Pair<Float, Float>>, closed: Boolean) = GeoPath(
        "M" + "L".repeat(points.size - 1) + if (closed) "Z" else "",
        points.flatMap { listOf(it.first, it.second) }.toFloatArray(),
        Shade.NONE, filled = closed, stroked = true,
    )

    private fun label(
        text: String, x: Float, y: Float, width: Float, height: Float, align: String, anchor: String, size: Float = textSize,
    ) {
        if (text.isBlank() || width <= 0) return
        val run = TextRun(text, size, textColor, font)
        val none = Spacing(0f, false)
        val para = TextPara(listOf(run), align, 0f, 0f, none, none, Spacing(1f, true), null, run)
        val body = TextBody(listOf(para), listOf(0f, 0f, 0f, 0f), anchor)
        out += Shape.Figure(Frame(originX + x, originY + y, width, height), geometry(null, width, height), Fill.None, null, body)
    }

    /** Ancho aproximado: aquí no hay forma de medir el texto. */
    private fun width(text: String, size: Float = textSize) = (text.lines().maxOf { it.length } + 0.5f) * size * 0.55f

    private companion object {
        val NO_TEXT = listOf(0f, 0f, 0f, 0f)
    }
}

private fun Element.value(name: String): String? = kid(name)?.let { if (it.hasAttribute("val")) it.getAttribute("val") else "1" }

private fun String?.isTrue() = this == "1" || this == "true"
