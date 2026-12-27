package dev.aquino.officeviewer.pdf

private val LATIN = charset("windows-1252")

/**
 * Texto escrito sobre la página. Usa Helvetica, que todo lector de PDF trae, así que solo admite el
 * alfabeto latino. [at] es la esquina superior izquierda y [wrap] el ancho máximo de línea.
 */
class NoteMark(
    override val page: Int,
    override val color: Int,
    val text: String,
    val size: Float,
    val at: Spot,
    val wrap: Float,
) : Mark {
    val lines: List<String> = wrapText(text, size, wrap)
    val bounds = Box(at.x, at.y, at.x + (lines.maxOf { textWidth(it, size) }).coerceAtLeast(size), at.y + lines.size * size * LINE)

    /** Altura de la base de las letras de la línea [index]. */
    fun baseline(index: Int) = at.y + (index * LINE + ASCENT) * size

    fun with(text: String = this.text, size: Float = this.size, color: Int = this.color, at: Spot = this.at, wrap: Float = this.wrap) =
        NoteMark(page, color, text, size, at, wrap)

    override fun isNear(spot: Spot, distance: Float) =
        spot.x in bounds.left - distance..bounds.right + distance && spot.y in bounds.top - distance..bounds.bottom + distance

    companion object {
        const val LINE = 1.2f
        private const val ASCENT = 0.92f
    }
}

/** Caracteres que no se pueden escribir en una nota, como los emojis. */
fun unwritable(text: String): String {
    val encoder = LATIN.newEncoder()
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
        val symbol = String(Character.toChars(text.codePointAt(i)))
        if (symbol != "\n" && (!encoder.canEncode(symbol) || symbol[0] < ' ') && symbol !in out) out.append(symbol)
        i += symbol.length
    }
    return out.toString()
}

internal fun latinBytes(text: String): ByteArray = text.toByteArray(LATIN)

fun textWidth(text: String, size: Float): Float =
    latinBytes(text).sumOf { WIDTHS.getOrElse((it.toInt() and 0xFF) - 32) { 0 } } * size / 1000

/** Parte por palabras lo que no cabe en [width]; una palabra más larga que la línea se corta. */
fun wrapText(text: String, size: Float, width: Float): List<String> = text.split('\n').flatMap { paragraph ->
    val lines = ArrayList<String>()
    var line = ""
    paragraph.split(' ').forEachIndexed { i, word ->
        val longer = if (i == 0) word else "$line $word"
        if (textWidth(longer, size) <= width) {
            line = longer
            return@forEachIndexed
        }
        if (i > 0) lines += line
        line = word
        while (line.length > 1 && textWidth(line, size) > width) {
            var fits = line.length - 1
            while (fits > 1 && textWidth(line.substring(0, fits), size) > width) fits--
            lines += line.substring(0, fits)
            line = line.substring(fits)
        }
    }
    lines + line
}

/** Ancho de cada letra de Helvetica, en milésimas del tamaño, desde el espacio (código 32). */
private val WIDTHS = (
            "278 278 355 556 556 889 667 191 333 333 389 584 278 333 278 278 556 556 556 556 556 556 556 556 556 556 278 278 " +
            "584 584 584 556 1015 667 667 722 722 667 611 778 722 278 500 667 556 833 722 778 667 778 722 667 611 722 667 944 " +
            "667 667 611 278 278 278 469 556 333 556 556 500 556 556 278 556 556 222 222 500 222 833 556 556 556 556 333 500 " +
            "278 556 500 722 500 500 500 334 260 334 584 350 556 350 222 556 333 1000 556 556 333 1000 667 333 1000 350 611 350 " +
            "350 222 222 333 333 350 556 1000 333 1000 500 333 944 350 500 667 278 333 556 556 556 556 260 556 333 737 370 556 " +
            "584 333 737 333 400 584 333 333 333 556 537 278 333 333 365 556 834 834 834 611 667 667 667 667 667 667 1000 722 " +
            "667 667 667 667 278 278 278 278 722 722 778 778 778 778 778 584 778 722 722 722 722 667 667 611 556 556 556 556 " +
            "556 556 889 500 556 556 556 556 278 278 278 278 556 556 556 556 556 556 556 584 611 556 556 556 556 500 556 500"
    ).trim().split(' ').map(String::toInt)
