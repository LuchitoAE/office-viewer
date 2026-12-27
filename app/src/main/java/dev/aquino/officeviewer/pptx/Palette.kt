package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import org.w3c.dom.Element

/** Colores del tema y la correspondencia con que los usa cada patrón de diapositivas. */
class Palette(theme: Element?, private val map: Element?) {
    private val slots = HashMap<String, Int>()

    init {
        theme?.kid("themeElements")?.kid("clrScheme")?.kids().orEmpty().forEach { slot ->
            slot.kids().firstOrNull()?.let(::base)?.let { slots[slot.localName] = it }
        }
    }

    /** Un color del tema por su nombre, como "accent1" o "tx1". */
    fun named(name: String): Int? = slots[map?.getAttribute(name)?.ifEmpty { null } ?: ALIASES[name] ?: name]

    /** ARGB del color que contiene [holder]. [placeholder] sustituye a `phClr` en los estilos del tema. */
    fun color(holder: Element?, placeholder: Int? = null): Int? {
        val element = holder?.kids()?.firstOrNull { it.localName.endsWith("Clr") } ?: return null
        val base = (if (element.getAttribute("val") == "phClr") placeholder else base(element)) ?: return null
        return element.kids().fold(base) { color, change ->
            adjust(color, change.localName, change.getAttribute("val").removeSuffix("%").toFloatOrNull()?.let {
                if (change.getAttribute("val").endsWith("%")) it / 100 else it / 100000
            } ?: 0f)
        }
    }

    private fun base(element: Element): Int? {
        val value = element.getAttribute("val")
        return when (element.localName) {
            "srgbClr" -> value.toIntOrNull(16)?.let(::opaque)
            "sysClr" -> element.getAttribute("lastClr").toIntOrNull(16)?.let(::opaque) ?: if (value == "window") WHITE else BLACK
            "prstClr" -> NAMED[value.replace("dark", "dk").replace("light", "lt")]?.let(::opaque) ?: BLACK
            "schemeClr" -> named(value)
            "scrgbClr" -> {
                fun channel(name: String) = fromLinear((element.getAttribute(name).toFloatOrNull() ?: 0f) / 100000)
                pack(255, channel("r"), channel("g"), channel("b"))
            }
            "hslClr" -> {
                fun part(name: String) = element.getAttribute(name).toFloatOrNull() ?: 0f
                fromHsl(BLACK, part("hue") / 21600000, part("sat") / 100000, part("lum") / 100000)
            }
            else -> null
        }
    }
}

const val BLACK = 0xFF000000.toInt()
const val WHITE = 0xFFFFFFFF.toInt()

private val ALIASES = mapOf("tx1" to "dk1", "bg1" to "lt1", "tx2" to "dk2", "bg2" to "lt2")

private val NAMED = mapOf(
    "black" to 0, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000, "blue" to 0x0000FF, "yellow" to 0xFFFF00,
    "cyan" to 0x00FFFF, "magenta" to 0xFF00FF, "gray" to 0x808080, "grey" to 0x808080, "silver" to 0xC0C0C0,
    "orange" to 0xFFA500, "purple" to 0x800080, "brown" to 0xA52A2A, "pink" to 0xFFC0CB, "gold" to 0xFFD700,
    "navy" to 0x000080, "teal" to 0x008080, "lime" to 0x00FF00, "maroon" to 0x800000, "olive" to 0x808000,
    "dkRed" to 0x8B0000, "dkGreen" to 0x006400, "dkBlue" to 0x00008B, "dkGray" to 0xA9A9A9, "dkOrange" to 0xFF8C00,
    "ltGray" to 0xD3D3D3, "ltBlue" to 0xADD8E6, "ltGreen" to 0x90EE90, "ltYellow" to 0xFFFFE0, "whiteSmoke" to 0xF5F5F5,
    "steelBlue" to 0x4682B4, "tomato" to 0xFF6347, "crimson" to 0xDC143C, "indigo" to 0x4B0082, "turquoise" to 0x40E0D0,
)

private fun opaque(rgb: Int) = rgb or BLACK

private fun pack(alpha: Int, r: Float, g: Float, b: Float): Int {
    fun byte(value: Float) = (value * 255).roundToInt().coerceIn(0, 255)
    return alpha shl 24 or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
}

private fun channels(color: Int) = List(3) { (color shr (16 - 8 * it) and 0xFF) / 255f }

private fun toLinear(value: Float) = if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)

private fun fromLinear(value: Float) = if (value <= 0.0031308f) value * 12.92f else 1.055f * value.pow(1 / 2.4f) - 0.055f

private inline fun linear(color: Int, change: (Float) -> Float): Int {
    val (r, g, b) = channels(color).map { fromLinear(change(toLinear(it)).coerceIn(0f, 1f)) }
    return pack(color ushr 24, r, g, b)
}

private fun adjust(color: Int, change: String, amount: Float): Int {
    fun alpha(value: Float) = color and 0xFFFFFF or ((value * 255).roundToInt().coerceIn(0, 255) shl 24)
    val current = (color ushr 24) / 255f
    val (h, s, l) = hsl(color)
    return when (change) {
        "alpha" -> alpha(amount)
        "alphaMod" -> alpha(current * amount)
        "alphaOff" -> alpha(current + amount)
        "shade" -> linear(color) { it * amount }
        "tint" -> linear(color) { it * amount + 1 - amount }
        "lumMod" -> fromHsl(color, h, s, l * amount)
        "lumOff" -> fromHsl(color, h, s, l + amount)
        "lum" -> fromHsl(color, h, s, amount)
        "satMod" -> fromHsl(color, h, s * amount, l)
        "satOff" -> fromHsl(color, h, s + amount, l)
        "sat" -> fromHsl(color, h, amount, l)
        "hueMod" -> fromHsl(color, h * amount, s, l)
        "hueOff" -> fromHsl(color, h + amount * 100000 / 21600000, s, l)
        "gray" -> channels(color).let { (r, g, b) -> (0.3f * r + 0.59f * g + 0.11f * b).let { pack(color ushr 24, it, it, it) } }
        "inv" -> color xor 0xFFFFFF
        else -> color
    }
}

private fun hsl(color: Int): Triple<Float, Float, Float> {
    val (r, g, b) = channels(color)
    val high = maxOf(r, g, b)
    val low = minOf(r, g, b)
    val light = (high + low) / 2
    val spread = high - low
    if (spread == 0f) return Triple(0f, 0f, light)
    val saturation = spread / (1 - abs(2 * light - 1))
    val hue = when (high) {
        r -> (g - b) / spread + if (g < b) 6 else 0
        g -> (b - r) / spread + 2
        else -> (r - g) / spread + 4
    }
    return Triple(hue / 6, saturation, light)
}

/** Conserva la transparencia de [color]. */
private fun fromHsl(color: Int, hue: Float, saturation: Float, light: Float): Int {
    val l = light.coerceIn(0f, 1f)
    val chroma = (1 - abs(2 * l - 1)) * saturation.coerceIn(0f, 1f)
    val h = (hue - kotlin.math.floor(hue)) * 6
    val second = chroma * (1 - abs(h % 2 - 1))
    val (r, g, b) = when (h.toInt()) {
        0 -> Triple(chroma, second, 0f)
        1 -> Triple(second, chroma, 0f)
        2 -> Triple(0f, chroma, second)
        3 -> Triple(0f, second, chroma)
        4 -> Triple(second, 0f, chroma)
        else -> Triple(chroma, 0f, second)
    }
    val base = l - chroma / 2
    return pack(color ushr 24, r + base, g + base, b + base)
}
