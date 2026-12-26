package dev.aquino.officeviewer.pdf

import kotlin.math.hypot

/** Punto de una página tal como se ve: en puntos PDF, con el origen arriba a la izquierda. */
data class Spot(val x: Float, val y: Float)

data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Algo que el usuario ha añadido sobre una página. */
sealed interface Mark {
    val page: Int
    /** RGB, sin canal alfa. */
    val color: Int

    fun isNear(spot: Spot, distance: Float): Boolean
}

enum class TextStyle { HIGHLIGHT, UNDERLINE }

/** Resaltado o subrayado; un rectángulo por línea de texto. */
class TextMark(override val page: Int, override val color: Int, val style: TextStyle, val boxes: List<Box>) : Mark {
    override fun isNear(spot: Spot, distance: Float) = boxes.any {
        spot.x in it.left - distance..it.right + distance && spot.y in it.top - distance..it.bottom + distance
    }
}

/** Trazo a mano alzada. */
class InkMark(override val page: Int, override val color: Int, val width: Float, val points: List<Spot>) : Mark {
    override fun isNear(spot: Spot, distance: Float): Boolean {
        val reach = distance + width / 2
        return points.size == 1 && hypot(points[0].x - spot.x, points[0].y - spot.y) <= reach ||
            points.zipWithNext().any { (a, b) -> distanceToSegment(spot, a, b) <= reach }
    }
}

/** Raya con la que se dibuja un subrayado, proporcional al alto del texto. */
fun underlineWidth(box: Box): Float = ((box.bottom - box.top) * 0.08f).coerceIn(0.7f, 3f)

/** Junta los trozos de una misma línea para que la marca salga continua. */
fun joinLines(boxes: List<Box>): List<Box> = boxes
    .filter { it.right > it.left && it.bottom > it.top }
    .fold(emptyList()) { lines, box ->
        val last = lines.lastOrNull()
        val height = box.bottom - box.top
        val sameLine = last != null &&
            minOf(last.bottom, box.bottom) - maxOf(last.top, box.top) > minOf(height, last.bottom - last.top) / 2 &&
            box.left - last.right < height && last.left - box.right < height
        if (last == null || !sameLine) {
            lines + box
        } else {
            lines.dropLast(1) + Box(
                minOf(last.left, box.left), minOf(last.top, box.top),
                maxOf(last.right, box.right), maxOf(last.bottom, box.bottom),
            )
        }
    }

private fun distanceToSegment(p: Spot, a: Spot, b: Spot): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val length = dx * dx + dy * dy
    val t = if (length == 0f) 0f else (((p.x - a.x) * dx + (p.y - a.y) * dy) / length).coerceIn(0f, 1f)
    return hypot(p.x - a.x - t * dx, p.y - a.y - t * dy)
}
