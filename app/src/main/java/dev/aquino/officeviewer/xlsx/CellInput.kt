package dev.aquino.officeviewer.xlsx

import java.math.BigDecimal
import java.math.MathContext
import java.text.DecimalFormatSymbols
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/** Lo escrito en una celda. [code] es el formato que pide si la celda no tiene ya uno parecido. */
class CellInput(val value: Any?, val formula: String? = null, val code: String? = null, val codeId: Int? = null)

/** Interpreta lo que se escribe como lo haría Excel, en el idioma de [locale]. */
class InputReader(private val locale: Locale, private val date1904: Boolean = false, private val today: () -> LocalDate = LocalDate::now) {
    private val decimal = DecimalFormatSymbols.getInstance(locale).decimalSeparator
    private val dateCode = NumberFormat.builtin(14, locale)!!
    private val full = DATE_LETTERS.replace(dateCode) { if (it.value[0] == 'y') "yyyy" else it.value }

    /** Orden de día, mes y año en este idioma. */
    private val order = dateCode.filter { it in "dmy" }.toList().distinct()

    /** @throws FormulaException si la fórmula no se entiende o usa funciones que no calculamos. */
    fun read(typed: String, format: NumberFormat?): CellInput {
        val text = typed.trim()
        if (typed.isEmpty()) return CellInput(null)
        if (typed.startsWith("'")) return CellInput(typed.drop(1))
        if (format?.isText == true) return CellInput(typed)
        if (text.length > 1 && text[0] == '=') return formula(text.drop(1))
        when (text.uppercase()) {
            "VERDADERO", "TRUE" -> return CellInput(true)
            "FALSO", "FALSE" -> return CellInput(false)
        }
        return number(text, format) ?: moment(text) ?: CellInput(typed)
    }

    private fun formula(typed: String): CellInput {
        val formula = typedFormula(typed)
        val expr = parseFormula(formula)
        fun check(expr: Expr) {
            when (expr) {
                is Expr.Call -> {
                    if (!Evaluator.knows(expr.name)) throw FormulaException("Función desconocida: ${expr.name}")
                    expr.args.forEach(::check)
                }
                is Expr.Binary -> { check(expr.left); check(expr.right) }
                is Expr.Unary -> check(expr.value)
                else -> Unit
            }
        }
        check(expr)
        val gives = (expr as? Expr.Call)?.name
        val isDate = gives == "TODAY" || gives == "DATE"
        return CellInput(null, formula, dateCode.takeIf { isDate }, 14.takeIf { isDate })
    }

    private fun number(text: String, format: NumberFormat?): CellInput? {
        val percent = text.endsWith("%")
        var digits = text.removeSuffix("%").trim()
        val sign = if (digits.startsWith("-")) "-" else ""
        digits = digits.removePrefix("-").removePrefix("+")
        val currency = CURRENCIES.find { digits.startsWith(it) || digits.endsWith(it) }
        if (currency != null) digits = digits.removePrefix(currency).removeSuffix(currency).trim()
        val other = if (decimal == ',') '.' else ','
        val grouped = Regex("\\d{1,3}(\\$other\\d{3})+(\\$decimal\\d*)?").matches(digits)
        val plain = when {
            grouped -> digits.replace(other.toString(), "").replace(decimal, '.')
            // En el teclado numérico a menudo solo hay uno de los dos.
            digits.count { it == decimal || it == other } <= 1 -> digits.replace(',', '.')
            else -> return null
        }
        if (!Regex("(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d{1,3})?").matches(plain)) return null
        // Teléfonos, códigos y tarjetas: como número perderían ceros o cifras.
        if (Regex("0\\d+.*").matches(plain) || plain.count(Char::isDigit) > 15) return null
        val value = (sign + plain).toDoubleOrNull()?.takeIf { !it.isInfinite() } ?: return null
        val decimals = '.' in plain
        return when {
            percent -> CellInput(hundredth(value), code = if (decimals) "0.00%" else "0%", codeId = if (decimals) 10 else 9)
            format?.isPercent == true -> CellInput(hundredth(value))
            currency != null -> CellInput(value, code = if (currency == "€") "#,##0.00 \"€\"" else "\"$currency\"#,##0.00")
            else -> CellInput(value)
        }
    }

    private fun hundredth(value: Double) = BigDecimal(value.toString()).movePointLeft(2).toDouble()

    private fun moment(text: String): CellInput? {
        val parts = text.split(' ', limit = 2)
        val date = date(parts[0])
        val time = time(if (date == null) text else parts.getOrNull(1) ?: return CellInput(date, code = dateCode, codeId = 14))
            ?: return null
        return if (date == null) CellInput(time, code = "h:mm", codeId = 20)
        else CellInput(date + time, code = "$dateCode h:mm", codeId = 22)
    }

    private fun date(text: String): Double? {
        val numbers = Regex("(\\d{1,4})([-/.])(\\d{1,2})(?:\\2(\\d{1,4}))?").matchEntire(text)?.groupValues ?: return null
        // "1.2.3" suele ser un apartado, salvo donde las fechas se escriben con puntos.
        if (numbers[2] == "." && '.' !in dateCode) return null
        val (a, b, c) = listOf(numbers[1], numbers[3], numbers[4])
        val at = when {
            a.length == 4 && c.isNotEmpty() -> mapOf('y' to a, 'm' to b, 'd' to c)
            c.isEmpty() -> if (numbers[2] != "/") return null else (order - 'y').zip(listOf(a, b)).toMap()
            order.first() == 'y' -> mapOf('d' to a, 'm' to b, 'y' to c)
            else -> order.zip(listOf(a, b, c)).toMap()
        }
        val year = at['y']?.let { if (it.length <= 2) it.toInt() + if (it.toInt() < 30) 2000 else 1900 else it.toInt() } ?: today().year
        val date = try {
            LocalDate.of(year, at.getValue('m').toInt(), at.getValue('d').toInt())
        } catch (_: DateTimeException) {
            return null
        }
        if (date1904) return if (date.year < 1904) null else Evaluator.dateSerial(date) - 1462
        return Evaluator.dateSerial(date).takeIf { it >= 61 }
    }

    private fun time(text: String): Double? {
        val (hour, minute, second) = Regex("(\\d{1,2}):(\\d{2})(?::(\\d{2}))?").matchEntire(text.trim())?.destructured ?: return null
        return try {
            LocalTime.of(hour.toInt(), minute.toInt(), second.toIntOrNull() ?: 0).toSecondOfDay() / 86_400.0
        } catch (_: DateTimeException) {
            null
        }
    }

    /** Lo que se ofrece para editar: si se vuelve a escribir igual, da el mismo valor. */
    fun editText(cell: SheetCell?, format: NumberFormat?): String {
        if (cell == null) return ""
        if (cell.formula != null) return "=" + readableFormula(cell.formula)
        return when (val value = cell.value) {
            null -> ""
            is Double -> {
                val shown = when {
                    format?.isPercent == true ->
                        exact(BigDecimal(value.toString()).movePointRight(2)) + "%"
                    format?.isDate == true && value >= 0 -> {
                        val code = when {
                            value < 1 -> "h:mm:ss"
                            value % 1 == 0.0 -> full
                            else -> "$full h:mm:ss"
                        }
                        NumberFormat(code, locale, date1904).format(value)
                    }
                    else -> exact(BigDecimal(value.toString()))
                }
                // Una fecha con milésimas, por ejemplo, no cabe en lo que se puede escribir.
                if ((read(shown, format).value as? Double)?.let { kotlin.math.abs(it - value) < 1e-9 * maxOf(1.0, kotlin.math.abs(value)) } == true) shown
                else exact(BigDecimal(value.toString()))
            }
            is Boolean -> if (value) "VERDADERO" else "FALSO"
            is CellError -> value.code
            else -> value.toString().let { text ->
                val same = runCatching { read(text, format) }.getOrNull()?.let { it.formula == null && it.value == text } == true
                if (same) text else "'$text"
            }
        }
    }

    private fun exact(value: BigDecimal): String {
        val rounded = value.round(MathContext(15)).stripTrailingZeros()
        val text = if (rounded.scale() < -20 || rounded.scale() > 20) rounded.toString() else rounded.toPlainString()
        return text.replace('.', decimal)
    }

    private companion object {
        val CURRENCIES = listOf("S/", "$", "€", "£")
        val DATE_LETTERS = Regex("y+|m+|d+")
    }
}
