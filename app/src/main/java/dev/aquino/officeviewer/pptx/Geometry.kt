package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.Xml
import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.w3c.dom.Element

const val EMU = 12700f

/** Contorno en puntos. [textBox]: izquierda, arriba, derecha y abajo de la zona de texto. */
class Geometry(val paths: List<GeoPath>, val textBox: List<Float>)

/** [commands] usa M y L (un punto), C (tres puntos) y Z; las coordenadas van seguidas en [points]. */
class GeoPath(val commands: String, val points: FloatArray, val shade: Shade, val filled: Boolean, val stroked: Boolean)

/** Las figuras con relieve (cubo, cilindro) aclaran u oscurecen algunas caras. */
enum class Shade { NONE, LIGHTEN, LIGHTEN_LESS, DARKEN, DARKEN_LESS }

private val PRESETS: Map<String, Element> by lazy {
    val data = checkNotNull(Geometry::class.java.getResourceAsStream("/pptx/shapes.xml")).use { it.readBytes() }
    Xml.parse(data).documentElement.kids().associateBy { it.localName }
}

/** El contorno de un `prstGeom` o `custGeom`; sin él, o si no se conoce, un rectángulo. */
fun geometry(element: Element?, width: Float, height: Float): Geometry {
    val definition = if (element?.localName == "custGeom") element else PRESETS[element?.getAttribute("prst")] ?: PRESETS.getValue("rect")
    val guides = Guides(width * EMU.toDouble(), height * EMU.toDouble())
    definition.kid("avLst")?.let(guides::addAll)
    if (definition !== element) element?.kid("avLst")?.let(guides::addAll)
    definition.kid("gdLst")?.let(guides::addAll)
    val rect = definition.kid("rect")
    fun edge(name: String, fallback: Float) =
        rect?.getAttribute(name)?.ifEmpty { null }?.let { (guides[it] / EMU).toFloat() }?.takeIf { it.isFinite() } ?: fallback
    val textBox = listOf(edge("l", 0f), edge("t", 0f), edge("r", width), edge("b", height))
    // Las figuras a mano alzada suelen traer una zona de texto vacía: se usa toda la figura.
    val usable = element?.localName != "custGeom" || textBox[2] > textBox[0] && textBox[3] > textBox[1]
    return Geometry(
        definition.kid("pathLst")?.kids("path").orEmpty().map { outline(it, guides) },
        if (usable) textBox else listOf(0f, 0f, width, height),
    )
}

/** Las fórmulas con que Office define las figuras. Los ángulos van en 60.000 avos de grado. */
private class Guides(val width: Double, val height: Double) {
    private val values = HashMap<String, Double>()

    init {
        val short = min(width, height)
        values += mapOf(
            "w" to width, "h" to height, "l" to 0.0, "t" to 0.0, "r" to width, "b" to height,
            "hc" to width / 2, "vc" to height / 2, "ss" to short, "ls" to max(width, height),
            "cd2" to 10800000.0, "cd4" to 5400000.0, "cd8" to 2700000.0,
            "3cd4" to 16200000.0, "3cd8" to 8100000.0, "5cd8" to 13500000.0, "7cd8" to 18900000.0,
        )
        for (n in 2..32) {
            values["wd$n"] = width / n
            values["hd$n"] = height / n
            values["ssd$n"] = short / n
        }
    }

    operator fun get(name: String): Double = values[name] ?: name.toDoubleOrNull() ?: 0.0

    fun addAll(list: Element) = list.kids("gd").forEach { values[it.getAttribute("name")] = compute(it.getAttribute("fmla")) }

    private fun compute(formula: String): Double {
        val parts = formula.trim().split(Regex("\\s+"))
        fun arg(i: Int) = parts.getOrNull(i)?.let(::get) ?: 0.0
        val x = arg(1)
        val y = arg(2)
        val z = arg(3)
        val result = when (parts[0]) {
            "val" -> x
            "*/" -> if (z == 0.0) 0.0 else x * y / z
            "+-" -> x + y - z
            "+/" -> if (z == 0.0) 0.0 else (x + y) / z
            "?:" -> if (x > 0) y else z
            "abs" -> abs(x)
            "at2" -> atan2(y, x) / UNIT
            "cat2" -> x * cos(atan2(z, y))
            "sat2" -> x * sin(atan2(z, y))
            "cos" -> x * cos(y * UNIT)
            "sin" -> x * sin(y * UNIT)
            "tan" -> x * tan(y * UNIT)
            "max" -> max(x, y)
            "min" -> min(x, y)
            "mod" -> sqrt(x * x + y * y + z * z)
            "pin" -> if (y < x) x else if (y > z) z else y
            "sqrt" -> sqrt(max(x, 0.0))
            else -> 0.0
        }
        return if (result.isFinite()) result else 0.0
    }
}

private const val UNIT = PI / 10800000

private fun outline(path: Element, guides: Guides): GeoPath {
    fun scale(name: String, size: Double) = (path.getAttribute(name).toDoubleOrNull()?.takeIf { it > 0 }?.let { size / it } ?: 1.0) / EMU
    val sx = scale("w", guides.width)
    val sy = scale("h", guides.height)
    val commands = StringBuilder()
    val points = ArrayList<Float>()
    // Posición actual y comienzo del trazo, sin escalar.
    var x = 0.0
    var y = 0.0
    var startX = 0.0
    var startY = 0.0
    fun add(px: Double, py: Double) {
        points += (px * sx).toFloat()
        points += (py * sy).toFloat()
        x = px
        y = py
    }
    fun begin() {
        // Tras cerrar un trazo se puede seguir sin mover el lápiz.
        if (commands.isEmpty() || commands.last() == 'Z') {
            commands.append('M')
            add(x, y)
        }
    }
    path.kids().forEach { step ->
        val given = step.kids("pt").map { guides[it.getAttribute("x")] to guides[it.getAttribute("y")] }
        when (step.localName) {
            "moveTo" -> given.firstOrNull()?.let { (px, py) ->
                commands.append('M')
                add(px, py)
                startX = px
                startY = py
            }
            "lnTo" -> given.firstOrNull()?.let { (px, py) -> begin(); commands.append('L'); add(px, py) }
            "cubicBezTo" -> if (given.size >= 3) {
                begin()
                commands.append('C')
                given.take(3).forEach { (px, py) -> add(px, py) }
            }
            "quadBezTo" -> if (given.size >= 2) {
                begin()
                val (cx, cy) = given[0]
                val (ex, ey) = given[1]
                val fromX = x
                val fromY = y
                commands.append('C')
                add(fromX + (cx - fromX) * 2 / 3, fromY + (cy - fromY) * 2 / 3)
                add(ex + (cx - ex) * 2 / 3, ey + (cy - ey) * 2 / 3)
                add(ex, ey)
            }
            "arcTo" -> {
                begin()
                val rx = guides[step.getAttribute("wR")]
                val ry = guides[step.getAttribute("hR")]
                val from = guides[step.getAttribute("stAng")] * UNIT
                val sweep = (guides[step.getAttribute("swAng")] * UNIT).coerceIn(-2 * PI, 2 * PI)
                // Los ángulos son los que se ven; en una elipse no coinciden con los de su ecuación.
                val start = onEllipse(from, rx, ry)
                val total = onEllipse(from + sweep, rx, ry) - start
                val centerX = x - rx * cos(start)
                val centerY = y - ry * sin(start)
                val pieces = ceil(abs(total) / (PI / 2) - 1e-9).toInt().coerceAtLeast(1)
                val part = total / pieces
                val pull = 4.0 / 3 * tan(part / 4)
                for (i in 0 until pieces) {
                    val a = start + part * i
                    val b = a + part
                    commands.append('C')
                    add(centerX + rx * (cos(a) - pull * sin(a)), centerY + ry * (sin(a) + pull * cos(a)))
                    add(centerX + rx * (cos(b) + pull * sin(b)), centerY + ry * (sin(b) - pull * cos(b)))
                    add(centerX + rx * cos(b), centerY + ry * sin(b))
                }
            }
            "close" -> if (commands.isNotEmpty()) {
                commands.append('Z')
                x = startX
                y = startY
            }
        }
    }
    val shade = when (path.getAttribute("fill")) {
        "lighten" -> Shade.LIGHTEN
        "lightenLess" -> Shade.LIGHTEN_LESS
        "darken" -> Shade.DARKEN
        "darkenLess" -> Shade.DARKEN_LESS
        else -> Shade.NONE
    }
    val stroked = path.getAttribute("stroke").let { it != "0" && it != "false" }
    return GeoPath(commands.toString(), points.toFloatArray(), shade, path.getAttribute("fill") != "none", stroked)
}

/** El parámetro de la elipse para un ángulo visto desde su centro, sin perder las vueltas dadas. */
private fun onEllipse(angle: Double, rx: Double, ry: Double): Double {
    if (rx <= 0 || ry <= 0) return angle
    val seen = atan2(sin(angle), cos(angle))
    val scale = hypot(rx, ry)
    return angle - seen + atan2(sin(angle) * rx / scale, cos(angle) * ry / scale)
}
