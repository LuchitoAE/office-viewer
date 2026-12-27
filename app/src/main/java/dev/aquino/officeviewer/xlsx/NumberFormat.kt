package dev.aquino.officeviewer.xlsx

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** Muestra un número con un código de formato de Excel, como `#,##0.00 "€"` o `dd/mm/yyyy`. */
class NumberFormat(code: String, private val locale: Locale, private val date1904: Boolean = false) {
    private val sections = split(code).map(::Section)
    private val symbols = DecimalFormatSymbols.getInstance(locale)

    val isDate get() = sections[0].isDate
    val isPercent get() = sections[0].isPercent
    val isGeneral = code.equals("General", ignoreCase = true)
    val isText = code.trim() == "@"

    fun format(value: Double): String {
        val section = when {
            value < 0 && sections.size > 1 -> sections[1]
            value == 0.0 && sections.size > 2 -> sections[2]
            else -> sections[0]
        }
        // Con sección propia para negativos, el signo lo pone (o no) el formato.
        val shown = if (value < 0 && sections.size > 1) abs(value) else value
        return try {
            section.format(shown)
        } catch (_: DateTimeException) {
            general(value)
        }
    }

    fun general(value: Double): String {
        if (value == 0.0) return "0"
        val size = abs(value)
        if (size >= 1e11 || size < 1e-9) return DecimalFormat("0.#####E0", symbols).format(value).replace("E", "E+").replace("E+-", "E-")
        return BigDecimal(value).round(MathContext(11, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString()
            .replace('.', symbols.decimalSeparator)
    }

    /** Las 15 cifras que guarda Excel, sin ceros de más. */
    fun exact(value: Double): String = BigDecimal(value).round(MathContext(15, RoundingMode.HALF_UP)).stripTrailingZeros()
        .toPlainString().replace('.', symbols.decimalSeparator)

    private sealed interface Token {
        data class Literal(val text: String) : Token
        data class Digits(val pattern: String) : Token
        data class Date(val letters: String) : Token
        data class Elapsed(val unit: Char) : Token
        data object General : Token
        data object Percent : Token
    }

    private inner class Section(code: String) {
        private val tokens = tokenize(code)
        val isPercent = tokens.any { it == Token.Percent }
        val isDate = tokens.any { it is Token.Date || it is Token.Elapsed }
        private val twelveHours = tokens.any { it is Token.Date && it.letters.startsWith("A") }

        fun format(value: Double): String {
            if (isDate) return formatDate(value)
            val digits = tokens.filterIsInstance<Token.Digits>()
            val percent = tokens.count { it == Token.Percent }
            var scaled = value
            repeat(percent) { scaled *= 100 }
            // Fracciones, teléfonos y otros patrones con texto entre los dígitos.
            if (digits.size > 1) return general(value)
            val number = digits.firstOrNull()?.let { formatDigits(it.pattern, abs(scaled)) }
            val negative = scaled < 0 && number?.any { it in '1'..'9' } != false
            return buildString {
                if (negative && number != null) append('-')
                tokens.forEach {
                    when (it) {
                        is Token.Literal -> append(it.text)
                        is Token.Digits -> append(number)
                        Token.General -> append(general(scaled))
                        Token.Percent -> append('%')
                        else -> Unit
                    }
                }
            }
        }

        private fun formatDigits(pattern: String, value: Double): String {
            val exponent = Regex("E[+-]([0#?]+)$").find(pattern)
            var mantissa = exponent?.let { pattern.substring(0, it.range.first) } ?: pattern
            var number = value
            while (mantissa.endsWith(",")) { mantissa = mantissa.dropLast(1); number /= 1000 }
            val whole = mantissa.substringBefore('.')
            val decimals = mantissa.substringAfter('.', "").filter { it != ',' }
            val wholeDigits = whole.filter { it != ',' }
            val minWhole = wholeDigits.dropWhile { it != '0' }.length
            val java = buildString {
                append(if (minWhole == 0) "#" else "0".repeat(minWhole))
                if (decimals.isNotEmpty()) {
                    append('.')
                    val fixed = decimals.indexOfLast { it == '0' } + 1
                    append("0".repeat(fixed)).append("#".repeat(decimals.length - fixed))
                }
                if (exponent != null) append('E').append("0".repeat(exponent.groupValues[1].length))
            }
            val format = DecimalFormat(java, symbols).apply { roundingMode = RoundingMode.HALF_UP }
            if (whole.contains(',') && exponent == null) { format.isGroupingUsed = true; format.groupingSize = 3 }
            // Decimal exacto de lo que se escribió: 1.005 debe redondear a 1.01, como en Excel.
            val text = format.format(BigDecimal(number.toString()))
            return if (exponent == null) text else text.replace("E", "E+").replace("E+-", "E-")
        }

        private fun formatDate(value: Double): String {
            if (value < 0) throw DateTimeException("Excel no tiene fechas negativas")
            val fraction = tokens.any { it is Token.Date && it.letters.startsWith(".") }
            val millis = if (fraction) (value * 86_400_000).roundToLong() else (value * 86_400).roundToLong() * 1000
            val moment = toDate(millis)
            return buildString {
                tokens.forEachIndexed { index, token ->
                    when (token) {
                        is Token.Literal -> append(token.text)
                        is Token.Elapsed -> append(millis / when (token.unit) { 'h' -> 3_600_000; 'm' -> 60_000; else -> 1000 })
                        is Token.Date -> append(part(token.letters, isMinute(index), moment))
                        // "ss.000" se separa como segundos y un patrón de dígitos.
                        is Token.Digits -> append(token.pattern)
                        else -> Unit
                    }
                }
            }
        }

        private fun isMinute(index: Int): Boolean {
            fun letter(token: Token?) = (token as? Token.Date)?.letters?.first() ?: (token as? Token.Elapsed)?.unit
            fun neighbour(range: IntProgression) = range.firstNotNullOfOrNull { letter(tokens.getOrNull(it)) }
            return neighbour(index - 1 downTo 0) == 'h' || neighbour(index + 1 until tokens.size) == 's'
        }

        private fun part(letters: String, minute: Boolean, at: LocalDateTime): String {
            val java = when (letters.first()) {
                'y' -> if (letters.length <= 2) "yy" else "yyyy"
                'm' -> if (minute) "m".repeat(letters.length.coerceAtMost(2)) else when (letters.length) {
                    1, 2 -> "M".repeat(letters.length)
                    3 -> "MMM"
                    5 -> "MMMMM"
                    else -> "MMMM"
                }
                'd' -> when (letters.length) { 1, 2 -> letters; 3 -> "EEE"; else -> "EEEE" }
                'h' -> (if (twelveHours) "h" else "H").repeat(letters.length.coerceAtMost(2))
                's' -> "s".repeat(letters.length.coerceAtMost(2))
                '.' -> return symbols.decimalSeparator + DateTimeFormatter.ofPattern("S".repeat(letters.length - 1)).format(at)
                else -> return if (at.hour < 12) letters.substringBefore('/') else letters.substringAfter('/')
            }
            return DateTimeFormatter.ofPattern(java, locale).format(at)
        }
    }

    private fun toDate(millis: Long): LocalDateTime {
        val days = millis / 86_400_000
        val start = when {
            date1904 -> LocalDateTime.of(1904, 1, 1, 0, 0)
            // Excel cree que 1900 fue bisiesto: antes del 1 de marzo va un día desplazado.
            days < 60 -> LocalDateTime.of(1899, 12, 31, 0, 0)
            else -> LocalDateTime.of(1899, 12, 30, 0, 0)
        }
        return start.plusDays(days).plusNanos(millis % 86_400_000 * 1_000_000)
    }

    private fun tokenize(code: String): List<Token> {
        val out = ArrayList<Token>()
        val literal = StringBuilder()
        fun add(token: Token) {
            if (literal.isNotEmpty()) { out += Token.Literal(literal.toString()); literal.setLength(0) }
            out += token
        }
        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                c == '"' -> {
                    val end = code.indexOf('"', i + 1).takeIf { it >= 0 } ?: code.length
                    literal.append(code, i + 1, end); i = end + 1
                }
                c == '\\' -> { code.getOrNull(i + 1)?.let(literal::append); i += 2 }
                c == '_' -> { literal.append(' '); i += 2 }
                c == '*' -> i += 2
                c == '[' -> {
                    val end = code.indexOf(']', i).takeIf { it >= 0 } ?: code.length
                    val inside = code.substring(i + 1, end)
                    // [$€-407] es una moneda; [h] horas acumuladas; [Red] y [>100] no cambian el texto.
                    if (inside.startsWith("$")) literal.append(inside.drop(1).substringBefore('-'))
                    else if (inside.isNotEmpty() && inside.lowercase().all { it == inside[0].lowercaseChar() && it in "hms" }) add(Token.Elapsed(inside[0].lowercaseChar()))
                    i = end + 1
                }
                code.startsWith("General", i, ignoreCase = true) -> { add(Token.General); i += 7 }
                code.startsWith("AM/PM", i, ignoreCase = true) -> { add(Token.Date("AM/PM")); i += 5 }
                code.startsWith("A/P", i, ignoreCase = true) -> { add(Token.Date("A/P")); i += 3 }
                c == '%' -> { add(Token.Percent); i++ }
                c.lowercaseChar() in "ymdhs" -> {
                    val end = (i until code.length).firstOrNull { !code[it].equals(c, ignoreCase = true) } ?: code.length
                    add(Token.Date(code.substring(i, end).lowercase())); i = end
                }
                c == '.' && (out.lastOrNull() as? Token.Date)?.letters?.startsWith("s") == true && literal.isEmpty() -> {
                    val end = (i + 1 until code.length).firstOrNull { code[it] != '0' } ?: code.length
                    if (end > i + 1) add(Token.Date(code.substring(i, end))) else literal.append(c)
                    i = maxOf(end, i + 1)
                }
                c in "0#?" || (c == '.' && code.getOrNull(i + 1)?.let { it in "0#?" } == true) -> {
                    val match = Regex("[0#?,]*(\\.[0#?,]*)?(E[+-][0#?]+)?").matchAt(code, i)!!
                    add(Token.Digits(match.value)); i = match.range.last + 1
                }
                c == '@' -> i++
                else -> { literal.append(c); i++ }
            }
        }
        if (literal.isNotEmpty()) out += Token.Literal(literal.toString())
        return out
    }

    companion object {
        /** Formatos que Excel no escribe en el archivo; los de fecha dependen del idioma. */
        fun builtin(id: Int, locale: Locale): String? = when (id) {
            0 -> "General"; 1 -> "0"; 2 -> "0.00"; 3 -> "#,##0"; 4 -> "#,##0.00"
            5, 6 -> "#,##0"; 7, 8 -> "#,##0.00"
            9 -> "0%"; 10 -> "0.00%"; 11 -> "0.00E+00"; 12, 13 -> "General"
            14 -> shortDate(locale); 15 -> "d-mmm-yy"; 16 -> "d-mmm"; 17 -> "mmm-yy"
            18 -> "h:mm AM/PM"; 19 -> "h:mm:ss AM/PM"; 20 -> "h:mm"; 21 -> "h:mm:ss"; 22 -> shortDate(locale) + " h:mm"
            37, 38, 41, 42 -> "#,##0"; 39, 40, 43, 44 -> "#,##0.00"
            45 -> "mm:ss"; 46 -> "[h]:mm:ss"; 47 -> "mm:ss.0"; 48 -> "##0.0E+0"; 49 -> "@"
            else -> null
        }

        private fun shortDate(locale: Locale) = java.time.format.DateTimeFormatterBuilder
            .getLocalizedDateTimePattern(FormatStyle.SHORT, null, java.time.chrono.IsoChronology.INSTANCE, locale)
            .filter { it != '\u200f' }.lowercase()

        /** Separa por `;` sin tocar los que van entre comillas o escapados. */
        private fun split(code: String): List<String> {
            val out = arrayListOf(StringBuilder())
            var quoted = false
            var i = 0
            while (i < code.length) {
                val c = code[i]
                when {
                    c == '\\' && !quoted -> { out.last().append(c); code.getOrNull(++i)?.let { out.last().append(it) } }
                    c == ';' && !quoted -> out += StringBuilder()
                    else -> { if (c == '"') quoted = !quoted; out.last().append(c) }
                }
                i++
            }
            return out.map { it.toString() }
        }
    }
}
