package dev.aquino.officeviewer.xlsx

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** No sabemos calcularlo como Excel. Se deja pendiente: mejor sin resultado que con uno falso. */
class NotCalculable(reason: String) : Exception(reason) {
    override fun fillInStackTrace(): Throwable = this
}

private class ErrorResult(val error: CellError) : Exception() {
    override fun fillInStackTrace(): Throwable = this
}

/** Zona de una hoja, por posición. */
data class Area(val sheet: Int, val range: CellRange) {
    val rows get() = range.bottom - range.top + 1
    val columns get() = range.right - range.left + 1
}

/** A qué celdas se refiere [expr], o null si no se puede saber. */
class Resolver(private val book: Workbook) {
    private val sheetIndex = book.all.withIndex().associate { (i, sheet) -> sheet.name.uppercase() to i }
    private val names = HashMap<String, Expr?>()

    fun area(ref: Expr.Ref, from: Int): Area? =
        if (ref.sheet == null) Area(from, ref.range) else sheetIndex[ref.sheet.uppercase()]?.let { Area(it, ref.range) }

    fun name(name: Expr.Name, from: Int): Expr? {
        val sheet = if (name.sheet == null) from else sheetIndex[name.sheet.uppercase()] ?: return null
        val local = "$sheet!${name.name.uppercase()}"
        val key = if (local in book.names) local else name.name.uppercase()
        return names.getOrPut(key) {
            // Una referencia sin $ dependería de la celda que usa el nombre.
            book.names[key]?.takeIf { text -> RELATIVE.find(text.replace(QUOTED, "")) == null }
                ?.let { runCatching { parseFormula(it.trim()) }.getOrNull() }
        }
    }

    fun table(expr: Expr.Table, row: Int): Area? {
        val (sheet, table) = book.all.withIndex().firstNotNullOfOrNull { (i, sheet) ->
            sheet.layout.tables.find { it.name.equals(expr.table, ignoreCase = true) }?.let { i to it }
        } ?: return null
        val items = if (expr.spec.startsWith("[")) ITEM.findAll(expr.spec).map { it.groupValues[1] }.toList() else listOf(expr.spec)
        if (items.any { '\'' in it }) return null
        val all = table.range
        val first = all.top + table.headerRows
        val last = all.bottom - table.totalRows
        val columns = items.filter { !it.startsWith("#") && it.isNotEmpty() }
            .map { name -> table.columns.indexOfFirst { it.equals(name, ignoreCase = true) }.takeIf { it >= 0 } ?: return null }
        if (columns.size > 2 || columns.size == 2 && "]:[" !in expr.spec) return null
        val parts = items.filter { it.startsWith("#") }
        val rows = when (parts.singleOrNull()?.lowercase()) {
            null -> if (parts.isEmpty()) first..last else return null
            "#data" -> first..last
            "#all" -> all.top..all.bottom
            "#headers" -> all.top until first
            "#totals" -> last + 1..all.bottom
            "#this row" -> if (row in first..last) row..row else return null
            else -> return null
        }
        if (rows.isEmpty()) return null
        return Area(
            sheet,
            CellRange(rows.first, all.left + (columns.minOrNull() ?: 0), rows.last, columns.maxOrNull()?.let { all.left + it } ?: all.right),
        )
    }

    /** Añade a [out] todo lo que lee [expr]; false si hay algo que solo se sabe al calcular. */
    fun precedents(expr: Expr, at: CellPos, out: MutableList<Area>, depth: Int = 0): Boolean = when (expr) {
        is Expr.Ref -> { area(expr, at.sheet)?.let(out::add); true }
        is Expr.Table -> table(expr, at.row)?.let(out::add) ?: false
        is Expr.Name -> name(expr, at.sheet).let { it != null && depth < 20 && precedents(it, at, out, depth + 1) }
        is Expr.Unary -> precedents(expr.value, at, out, depth)
        is Expr.Binary -> {
            val left = precedents(expr.left, at, out, depth)
            precedents(expr.right, at, out, depth) && left && expr.op != ":"
        }
        is Expr.Call -> {
            var known = expr.name !in VOLATILE
            expr.args.forEach { if (!precedents(it, at, out, depth)) known = false }
            known
        }
        is Expr.Constant, Expr.Missing, Expr.Unsupported -> true
    }

    private companion object {
        val VOLATILE = setOf("INDIRECT", "OFFSET", "TODAY", "NOW", "RAND", "RANDBETWEEN", "CELL", "INFO")
        val ITEM = Regex("\\[([^\\[\\]]*)]")
        val QUOTED = Regex("\"[^\"]*\"|'[^']*'!")
        val RELATIVE = Regex("(?<![\\p{L}\\p{N}_.$])(?:[A-Za-z]{1,3}\\$?[1-9][0-9]*|\\$[A-Za-z]{1,3}[1-9][0-9]*)(?![\\p{L}\\p{N}_.(!])")
    }
}

/** Calcula fórmulas con las reglas de Excel. [cell] da el valor de cada celda; vacía es null. */
class Evaluator(
    private val book: Workbook,
    private val resolver: Resolver,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val cell: (CellPos) -> Any?,
) {
    private lateinit var at: CellPos
    private var depth = 0

    /** Número, texto, booleano o [CellError]. */
    fun evaluate(expr: Expr, at: CellPos): Any {
        this.at = at
        depth = 0
        return try {
            // Una fórmula que solo apunta a una celda vacía da 0.
            when (val result = scalar(expr) ?: 0.0) {
                is Double -> if (result.isNaN() || result.isInfinite()) CellError.NUM else result
                else -> result
            }
        } catch (e: ErrorResult) {
            e.error
        }
    }

    private fun fail(error: CellError): Nothing = throw ErrorResult(error)

    /** Un valor, un [Area] o null si está vacío. */
    private fun value(expr: Expr): Any? {
        if (++depth > 300) throw NotCalculable("Demasiado anidada")
        return when (expr) {
            is Expr.Constant -> expr.value
            is Expr.Ref -> resolver.area(expr, at.sheet) ?: fail(CellError.REF)
            is Expr.Table -> resolver.table(expr, at.row) ?: throw NotCalculable(expr.table)
            is Expr.Name -> value(resolver.name(expr, at.sheet) ?: throw NotCalculable(expr.name))
            is Expr.Unary -> when (expr.op) {
                '-' -> -number(expr.value)
                '%' -> number(expr.value) / 100
                '+' -> scalar(expr.value)
                else -> throw NotCalculable("@")
            }
            is Expr.Binary -> binary(expr)
            is Expr.Call -> call(expr.name, expr.args)
            Expr.Missing -> null
            Expr.Unsupported -> throw NotCalculable("Matriz u otro libro")
        }.also { depth-- }
    }

    private fun single(area: Area): Any? {
        if (area.rows != 1 || area.columns != 1) throw NotCalculable("Rango donde va un valor")
        return cell(CellPos(area.sheet, area.range.top, area.range.left))
    }

    private fun raw(expr: Expr): Any? = value(expr).let { if (it is Area) single(it) else it }

    private fun scalar(expr: Expr): Any? = raw(expr).also { if (it is CellError) fail(it) }

    private fun number(expr: Expr): Double = toNumber(scalar(expr))

    private fun toNumber(value: Any?): Double = when (value) {
        null -> 0.0
        is Double -> value
        is Boolean -> if (value) 1.0 else 0.0
        is CellError -> fail(value)
        else -> {
            val text = value.toString().trim()
            // "1,5" o "3/4/2020" dependen del idioma con que se abra.
            text.toDoubleOrNull()?.takeIf { PLAIN.matches(text) }
                ?: if (text.any(Char::isDigit)) throw NotCalculable("Texto como número") else fail(CellError.VALUE)
        }
    }

    private fun text(expr: Expr): String = toText(scalar(expr))

    private fun toText(value: Any?): String = when (value) {
        null -> ""
        is Double -> plain(value)
        is Boolean -> if (value) "TRUE" else "FALSE"
        is CellError -> fail(value)
        else -> value.toString()
    }

    private val general = NumberFormat("General", book.locale)
    private fun plain(value: Double): String =
        if (value == floor(value) && abs(value) < 1e15) BigDecimal(value).toPlainString()
        else if (abs(value) >= 1e11 || abs(value) < 1e-4) throw NotCalculable("Número como texto")
        else general.exact(value)

    private fun truth(expr: Expr): Boolean = toTruth(scalar(expr))

    private fun toTruth(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Double -> value != 0.0
        is CellError -> fail(value)
        else -> when (value.toString().uppercase()) {
            "TRUE" -> true
            "FALSE" -> false
            else -> fail(CellError.VALUE)
        }
    }

    private fun binary(expr: Expr.Binary): Any {
        if (expr.op == ":") throw NotCalculable(":")
        val left = scalar(expr.left)
        val right = scalar(expr.right)
        return when (expr.op) {
            "&" -> toText(left) + toText(right)
            "+" -> snap(toNumber(left), toNumber(right))
            "-" -> snap(toNumber(left), -toNumber(right))
            "*" -> toNumber(left) * toNumber(right)
            "/" -> toNumber(left).let { a -> toNumber(right).let { if (it == 0.0) fail(CellError.DIV) else a / it } }
            "^" -> power(toNumber(left), toNumber(right))
            "=" -> compare(left, right) == 0
            "<>" -> compare(left, right) != 0
            "<" -> compare(left, right) < 0
            ">" -> compare(left, right) > 0
            "<=" -> compare(left, right) <= 0
            else -> compare(left, right) >= 0
        }
    }

    /** Excel da por cero lo que solo es error de redondeo: 0.3-0.1-0.2. */
    private fun snap(a: Double, b: Double) = (a + b).let { if (abs(it) < abs(a) * 1e-15) 0.0 else it }

    private fun power(a: Double, b: Double): Double {
        if (a == 0.0 && b == 0.0) fail(CellError.NUM)
        if (a == 0.0 && b < 0) fail(CellError.DIV)
        return a.pow(b).also { if (it.isNaN()) fail(CellError.NUM) }
    }

    private fun compare(a: Any?, b: Any?): Int {
        fun blank(other: Any?): Any = when (other) { is String -> ""; is Boolean -> false; else -> 0.0 }
        val x = a ?: blank(b)
        val y = b ?: blank(a)
        fun rank(v: Any) = when (v) { is Double -> 0; is String -> 1; else -> 2 }
        return when {
            rank(x) != rank(y) -> rank(x) - rank(y)
            x is Double && y is Double -> if (same(x, y)) 0 else x.compareTo(y)
            x is Boolean && y is Boolean -> x.compareTo(y)
            else -> {
                val (p, q) = x.toString() to y.toString()
                // El orden alfabético de Excel no es el de los códigos: solo es seguro con texto simple.
                if (p.equals(q, ignoreCase = true)) 0
                else if ((p + q).all { it.isLetterOrDigit() && it.code < 128 || it == ' ' }) p.compareTo(q, ignoreCase = true)
                else if (p.isEmpty() || q.isEmpty()) p.length - q.length
                else COLLATOR.compare(p, q).let { if (it == 0) 1 else it }
            }
        }
    }

    private fun sameKind(a: Any?, b: Any?) =
        a is Double && b is Double || a is String && b is String || a is Boolean && b is Boolean

    private fun same(a: Double, b: Double) = a == b || abs(a - b) <= abs(a) * 1e-15

    /** Recorre solo lo que hay escrito: `A:A` tiene un millón de filas. */
    private fun each(area: Area, block: (Int, Int, Any?) -> Unit) {
        val rows = book.all[area.sheet].rows
        val r = area.range
        val wanted = if (area.rows <= rows.size) (r.top..r.bottom).filter { it in rows } else rows.keys.filter { it in r.top..r.bottom }.sorted()
        for (row in wanted) {
            val cells = rows[row] ?: continue
            if (area.columns <= cells.size) for (column in r.left..r.right) { if (column in cells) block(row, column, cell(CellPos(area.sheet, row, column))) }
            else cells.keys.filter { it in r.left..r.right }.sorted().forEach { block(row, it, cell(CellPos(area.sheet, row, it))) }
        }
    }

    /** En un rango solo cuentan los números; un argumento suelto se convierte. */
    private fun numbers(args: List<Expr>): List<Double> {
        val out = ArrayList<Double>()
        args.forEach { arg ->
            when (val value = value(arg)) {
                is Area -> each(value) { _, _, it -> if (it is CellError) fail(it) else if (it is Double) out += it }
                else -> out += toNumber(value)
            }
        }
        return out
    }

    private fun area(expr: Expr): Area = value(expr).let {
        when (it) { is Area -> it; is CellError -> fail(it); else -> throw NotCalculable("Falta un rango") }
    }

    private fun mean(values: List<Double>) = if (values.isEmpty()) fail(CellError.DIV) else values.sum() / values.size

    private fun call(name: String, args: List<Expr>): Any? {
        val count = args.size
        val limits = ARITY[name] ?: throw NotCalculable(name)
        if (count !in limits) throw NotCalculable("$name: argumentos")
        fun optional(i: Int, default: Double) = if (i < count && args[i] != Expr.Missing) number(args[i]) else if (i < count) 0.0 else default
        return when (name) {
            "SUM" -> numbers(args).sum()
            "AVERAGE" -> mean(numbers(args))
            "MIN" -> numbers(args).minOrNull() ?: 0.0
            "MAX" -> numbers(args).maxOrNull() ?: 0.0
            "PRODUCT" -> numbers(args).let { if (it.isEmpty()) 0.0 else it.reduce(Double::times) }
            "MEDIAN" -> numbers(args).sorted().let {
                if (it.isEmpty()) fail(CellError.NUM)
                if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2
            }
            "LARGE", "SMALL" -> {
                val sorted = numbers(args.take(1)).sorted()
                val k = kotlin.math.ceil(number(args[1])).toInt()
                if (k !in 1..sorted.size) fail(CellError.NUM)
                if (name == "SMALL") sorted[k - 1] else sorted[sorted.size - k]
            }
            "COUNT", "COUNTA" -> {
                var n = 0
                args.forEach { arg ->
                    val value = try { value(arg) } catch (e: ErrorResult) { e.error }
                    if (value is Area) each(value) { _, _, it -> if (if (name == "COUNT") it is Double else it != null) n++ }
                    else if (name == "COUNTA" || value is Double || value is Boolean || value == null) n++
                    else if (value is String && value.any(Char::isDigit)) throw NotCalculable("Texto como número")
                }
                n.toDouble()
            }
            "COUNTBLANK" -> area(args[0]).let { area ->
                var full = 0L
                each(area) { _, _, it -> if (it != null && it != "") full++ }
                (area.rows.toLong() * area.columns - full).toDouble()
            }
            "SUBTOTAL" -> subtotal(number(args[0]).toInt(), args.drop(1))
            "SUMPRODUCT" -> {
                val areas = args.map(::area)
                if (areas[0].rows == 1 && areas[0].columns == 1) throw NotCalculable("SUMPRODUCT de una celda")
                if (areas.any { it.rows != areas[0].rows || it.columns != areas[0].columns }) fail(CellError.VALUE)
                var sum = 0.0
                each(areas[0]) { row, column, _ ->
                    var product = 1.0
                    areas.forEach { other ->
                        val v = cell(CellPos(other.sheet, other.range.top + row - areas[0].range.top, other.range.left + column - areas[0].range.left))
                        if (v is CellError) fail(v)
                        product *= v as? Double ?: 0.0
                    }
                    sum += product
                }
                sum
            }
            "SUMIF", "AVERAGEIF" -> {
                val tested = area(args[0])
                val summed = if (count > 2) area(args[2]).let { from ->
                    // Solo cuenta la esquina: toma el tamaño del primer rango.
                    Area(from.sheet, CellRange(from.range.top, from.range.left, from.range.top + tested.rows - 1, from.range.left + tested.columns - 1))
                } else tested
                conditional(name == "AVERAGEIF", summed, listOf(tested to args[1]))
            }
            "COUNTIF", "COUNTIFS" -> pairs(args).let { matching(it).size + blanksBeyond(it) }
            "SUMIFS", "AVERAGEIFS" -> conditional(name == "AVERAGEIFS", area(args[0]), pairs(args.drop(1)))
            "IF" -> if (truth(args[0])) branch(args[1]) else if (count > 2) branch(args[2]) else false
            "IFERROR", "IFNA" -> {
                val result = try { raw(args[0]) } catch (e: ErrorResult) { e.error }
                if (result is CellError && (name == "IFERROR" || result == CellError.NA)) branch(args[1]) else result ?: 0.0
            }
            "AND", "OR" -> {
                val all = ArrayList<Boolean>()
                args.forEach { arg ->
                    when (val value = value(arg)) {
                        is Area -> each(value) { _, _, it -> if (it is CellError) fail(it) else if (it is Double || it is Boolean) all += toTruth(it) }
                        else -> all += toTruth(value)
                    }
                }
                if (all.isEmpty()) fail(CellError.VALUE)
                if (name == "AND") all.all { it } else all.any { it }
            }
            "NOT" -> !truth(args[0])
            "TRUE" -> true
            "FALSE" -> false
            "NA" -> fail(CellError.NA)
            "ROUND" -> round(number(args[0]), number(args[1]), RoundingMode.HALF_UP)
            "ROUNDUP" -> round(number(args[0]), number(args[1]), RoundingMode.UP)
            "ROUNDDOWN" -> round(number(args[0]), number(args[1]), RoundingMode.DOWN)
            "TRUNC" -> round(number(args[0]), optional(1, 0.0), RoundingMode.DOWN)
            "INT" -> floor(number(args[0]))
            "MOD" -> number(args[0]).let { a -> number(args[1]).let { b -> if (b == 0.0) fail(CellError.DIV) else a - b * floor(a / b) } }
            "ABS" -> abs(number(args[0]))
            "SIGN" -> kotlin.math.sign(number(args[0]))
            "SQRT" -> number(args[0]).let { if (it < 0) fail(CellError.NUM) else sqrt(it) }
            "POWER" -> power(number(args[0]), number(args[1]))
            "EXP" -> exp(number(args[0]))
            "LN" -> number(args[0]).let { if (it <= 0) fail(CellError.NUM) else ln(it) }
            "LOG10" -> number(args[0]).let { if (it <= 0) fail(CellError.NUM) else log10(it) }
            "PI" -> Math.PI
            "PMT" -> {
                val (rate, periods, present) = args.take(3).map(::number)
                val future = optional(3, 0.0)
                val start = optional(4, 0.0) != 0.0
                if (periods == 0.0) fail(CellError.NUM)
                if (rate == 0.0) -(present + future) / periods else {
                    val growth = (1 + rate).pow(periods)
                    -(present * growth + future) * rate / ((growth - 1) * if (start) 1 + rate else 1.0)
                }
            }
            "VLOOKUP", "HLOOKUP" -> lookup(name == "VLOOKUP", args)
            "MATCH" -> {
                val area = area(args[1])
                if (area.rows > 1 && area.columns > 1) fail(CellError.NA)
                search(scalar(args[0]), area, optional(2, 1.0).toInt(), area.columns == 1) + 1.0
            }
            "INDEX" -> {
                val area = area(args[0])
                var row = optional(1, 0.0).toInt()
                var column = optional(2, 0.0).toInt()
                if (count == 2 && area.rows == 1) { column = row; row = 1 }
                if (area.rows == 1 && row == 0) row = 1
                if (area.columns == 1 && column == 0) column = 1
                if (row < 0 || column < 0) fail(CellError.VALUE)
                if (row > area.rows || column > area.columns) fail(CellError.REF)
                if (row == 0 && column == 0) return area
                val r = area.range
                Area(
                    area.sheet,
                    CellRange(
                        if (row == 0) r.top else r.top + row - 1, if (column == 0) r.left else r.left + column - 1,
                        if (row == 0) r.bottom else r.top + row - 1, if (column == 0) r.right else r.left + column - 1,
                    ),
                )
            }
            "CONCATENATE" -> args.joinToString("", transform = ::text)
            "CONCAT" -> buildString {
                args.forEach { arg ->
                    val value = value(arg)
                    if (value is Area) each(value) { _, _, it -> append(toText(it)) } else append(toText(value))
                }
            }
            "LEFT", "RIGHT" -> {
                val text = text(args[0])
                val n = optional(1, 1.0).toInt()
                if (n < 0) fail(CellError.VALUE)
                if (name == "LEFT") text.take(n) else text.takeLast(n)
            }
            "MID" -> {
                val start = number(args[1]).toInt()
                val length = number(args[2]).toInt()
                if (start < 1 || length < 0) fail(CellError.VALUE)
                text(args[0]).drop(start - 1).take(length)
            }
            "LEN" -> text(args[0]).length.toDouble()
            "UPPER" -> text(args[0]).uppercase(book.locale)
            "LOWER" -> text(args[0]).lowercase(book.locale)
            "TRIM" -> text(args[0]).trim(' ').replace(Regex(" +"), " ")
            "TEXT" -> {
                val value = scalar(args[0])
                val code = text(args[1])
                // Los códigos de fecha y los separadores cambian con el idioma de Excel.
                if (!Regex("0+").matches(code) || value !is Double) throw NotCalculable("TEXT")
                NumberFormat(code, book.locale).format(value)
            }
            "DATE" -> {
                val (year, month, day) = args.map { floor(number(it)).toLong() }
                if (abs(month) > 100_000 || abs(day) > 10_000_000) fail(CellError.NUM)
                val full = if (year in 0..1899) year + 1900 else year
                if (full !in 1900..9999) fail(CellError.NUM)
                if (full == 1900L) throw NotCalculable("Fecha de 1900")
                serial(LocalDate.of(full.toInt(), 1, 1).plusMonths(month - 1).plusDays(day - 1)).also { if (it < 0) fail(CellError.NUM) }
            }
            "YEAR" -> date(number(args[0])).year.toDouble()
            "MONTH" -> date(number(args[0])).monthValue.toDouble()
            "DAY" -> date(number(args[0])).dayOfMonth.toDouble()
            "WEEKDAY" -> {
                val monday = date(number(args[0])).dayOfWeek.value
                when (optional(1, 1.0).toInt()) {
                    1 -> monday % 7 + 1.0
                    2 -> monday.toDouble()
                    3 -> monday - 1.0
                    else -> throw NotCalculable("WEEKDAY")
                }
            }
            "TODAY" -> serial(now().toLocalDate())
            "NOW" -> now().let { serial(it.toLocalDate()) + it.toLocalTime().toSecondOfDay() / 86_400.0 }
            "ISBLANK" -> raw(args[0]) == null
            "SIN" -> kotlin.math.sin(number(args[0]))
            "COS" -> kotlin.math.cos(number(args[0]))
            "TAN" -> kotlin.math.tan(number(args[0]))
            "ROW", "COLUMN" -> {
                val range = if (count == 0) CellRange(at.row, at.column, at.row, at.column) else area(args[0]).also(::single).range
                1.0 + if (name == "ROW") range.top else range.left
            }
            "ROWS" -> area(args[0]).rows.toDouble()
            "COLUMNS" -> area(args[0]).columns.toDouble()
            "SUBSTITUTE" -> {
                val (text, old, new) = args.take(3).map(::text)
                val which = if (count > 3) number(args[3]).toInt().also { if (it < 1) fail(CellError.VALUE) } else 0
                if (old.isEmpty()) return text
                if (which == 0) return text.replace(old, new)
                var from = -1
                repeat(which) { from = text.indexOf(old, if (from < 0) 0 else from + old.length); if (from < 0) return text }
                text.replaceRange(from, from + old.length, new)
            }
            "EXACT" -> text(args[0]) == text(args[1])
            "STDEV", "STDEV.S", "VAR", "VAR.S" -> {
                val values = numbers(args)
                if (values.size < 2) fail(CellError.DIV)
                val mean = mean(values)
                val variance = values.sumOf { (it - mean) * (it - mean) } / (values.size - 1)
                if (name.startsWith("STDEV")) sqrt(variance) else variance
            }
            "RANK", "RANK.EQ" -> {
                val value = number(args[0])
                val all = numbers(args.subList(1, 2))
                if (all.none { same(it, value) }) fail(CellError.NA)
                val ascending = optional(2, 0.0) != 0.0
                1.0 + all.count { !same(it, value) && if (ascending) it < value else it > value }
            }
            "EDATE", "EOMONTH" -> {
                val date = date(number(args[0])).plusMonths(number(args[1]).toLong())
                serial(if (name == "EDATE") date else date.withDayOfMonth(date.lengthOfMonth())).also { if (it < 61) throw NotCalculable(name) }
            }
            "IFS" -> {
                if (count % 2 != 0) throw NotCalculable(name)
                branch((args.chunked(2).find { truth(it[0]) } ?: fail(CellError.NA))[1])
            }
            "XLOOKUP" -> {
                val wanted = scalar(args[0])
                val line = area(args[1])
                val result = area(args[2])
                val vertical = line.columns == 1
                if (vertical && (result.rows != line.rows || result.columns != 1)) throw NotCalculable(name)
                if (!vertical && (line.rows != 1 || result.columns != line.columns || result.rows != 1)) throw NotCalculable(name)
                // Aquí los comodines no cuentan salvo que se pidan.
                if (wanted is String && wanted.any { it in "*?~" }) throw NotCalculable(name)
                val found = try { search(wanted, line, 0, vertical) } catch (e: ErrorResult) {
                    if (e.error == CellError.NA && count > 3 && args[3] != Expr.Missing) return value(args[3]) else throw e
                }
                val r = result.range
                cell(if (vertical) CellPos(result.sheet, r.top + found, r.left) else CellPos(result.sheet, r.top, r.left + found)) ?: 0.0
            }
            "ISNUMBER", "ISTEXT", "ISERROR", "ISNA" -> {
                val value = try { raw(args[0]) } catch (e: ErrorResult) { e.error }
                when (name) { "ISNUMBER" -> value is Double; "ISTEXT" -> value is String; "ISNA" -> value == CellError.NA; else -> value is CellError }
            }
            else -> throw NotCalculable(name)
        }
    }

    /** Una rama sin escribir, o una celda vacía, valen 0. */
    private fun branch(expr: Expr): Any = value(expr) ?: 0.0

    private fun serial(date: LocalDate): Double {
        if (book.date1904) return ChronoUnit.DAYS.between(LocalDate.of(1904, 1, 1), date).toDouble()
        return dateSerial(date)
    }

    private fun date(serial: Double): LocalDate {
        if (serial < 0) fail(CellError.NUM)
        if (book.date1904) return LocalDate.of(1904, 1, 1).plusDays(serial.toLong())
        // Antes de marzo de 1900 Excel cuenta mal los días.
        if (serial < 61) throw NotCalculable("Fecha de 1900")
        return LocalDate.of(1899, 12, 30).plusDays(serial.toLong())
    }

    private fun round(value: Double, digits: Double, mode: RoundingMode): Double {
        val scale = digits.toInt()
        if (scale > 20 || value.isNaN() || value.isInfinite()) return value
        return BigDecimal(value.toString()).round(java.math.MathContext(15)).setScale(scale, mode).toDouble()
    }

    private fun subtotal(code: Int, args: List<Expr>): Double {
        val kind = if (code > 100) code - 100 else code
        val values = ArrayList<Any?>()
        args.forEach { arg ->
            val area = area(arg)
            val sheet = book.all[area.sheet]
            each(area) { row, column, value ->
                // No se sabe si una fila oculta lo está por un filtro o a mano.
                if (sheet.layout.rowHeights[row] == 0f) throw NotCalculable("Filas ocultas")
                if (sheet.cell(row, column)?.formula?.contains("SUBTOTAL", ignoreCase = true) != true) values += value
            }
        }
        if (kind != 2 && kind != 3) values.forEach { if (it is CellError) fail(it) }
        val numbers = values.filterIsInstance<Double>()
        return when (kind) {
            1 -> mean(numbers)
            2 -> numbers.size.toDouble()
            3 -> values.count { it != null }.toDouble()
            4 -> numbers.maxOrNull() ?: 0.0
            5 -> numbers.minOrNull() ?: 0.0
            6 -> if (numbers.isEmpty()) 0.0 else numbers.reduce(Double::times)
            9 -> numbers.sum()
            else -> throw NotCalculable("SUBTOTAL $code")
        }
    }

    private fun pairs(args: List<Expr>): List<Pair<Area, Expr>> {
        if (args.size % 2 != 0) throw NotCalculable("Faltan condiciones")
        val out = args.chunked(2).map { (range, condition) -> area(range) to condition }
        if (out.any { it.first.rows != out[0].first.rows || it.first.columns != out[0].first.columns }) fail(CellError.VALUE)
        return out
    }

    /** Posiciones, desde la esquina de los rangos, que cumplen todas las condiciones dentro de lo escrito. */
    private fun matching(pairs: List<Pair<Area, Expr>>): List<Pair<Int, Int>> {
        val tests = pairs.map { (area, wanted) -> area to condition(wanted) }
        val first = tests[0].first
        val out = ArrayList<Pair<Int, Int>>()
        fun check(row: Int, column: Int) {
            if (tests.all { (area, test) -> test(cell(CellPos(area.sheet, area.range.top + row, area.range.left + column))) }) out += row to column
        }
        val strict = tests.find { (_, test) -> !test(null) }
        if (strict != null) {
            // Basta mirar las celdas con algo de una condición que las vacías no cumplen.
            each(strict.first) { row, column, _ -> check(row - strict.first.range.top, column - strict.first.range.left) }
        } else {
            for (row in 0..minOf(first.rows - 1, usedRows(tests.map { it.first }))) for (column in 0 until first.columns) check(row, column)
        }
        return out
    }

    private fun usedRows(areas: List<Area>) = areas.maxOf { (book.all[it.sheet].rows.keys.maxOrNull() ?: 0) - it.range.top }.coerceAtLeast(0)

    /** Celdas vacías más allá de lo escrito que también cumplen, para `COUNTIF(A:A,"")`. */
    private fun blanksBeyond(pairs: List<Pair<Area, Expr>>): Double {
        if (pairs.any { (_, wanted) -> !condition(wanted)(null) }) return 0.0
        val first = pairs[0].first
        val seen = minOf(first.rows - 1, usedRows(pairs.map { it.first })) + 1
        return (first.rows - seen).toDouble() * first.columns
    }

    private fun conditional(average: Boolean, summed: Area, pairs: List<Pair<Area, Expr>>): Double {
        if (pairs[0].first.rows != summed.rows || pairs[0].first.columns != summed.columns) fail(CellError.VALUE)
        val values = matching(pairs).mapNotNull { (row, column) ->
            val value = cell(CellPos(summed.sheet, summed.range.top + row, summed.range.left + column))
            if (value is CellError) fail(value)
            value as? Double
        }
        return if (average) mean(values) else values.sum()
    }

    /** `">=5"`, `"ab*"`, `5`… */
    private fun condition(expr: Expr): (Any?) -> Boolean {
        val wanted = try { scalar(expr) } catch (_: ErrorResult) { throw NotCalculable("Condición") }
        val text = (wanted as? String) ?: return { if (wanted == null) it == 0.0 else sameKind(it, wanted) && compare(it, wanted) == 0 }
        val op = listOf("<>", "<=", ">=", "=", "<", ">").find(text::startsWith).orEmpty()
        val operand = text.drop(op.length)
        val number = operand.trim().toDoubleOrNull()?.takeIf { PLAIN.matches(operand.trim()) }
        if (number == null && operand.any(Char::isDigit) && operand.all { it.isDigit() || it in " .,/:-%$€" }) throw NotCalculable("Condición")
        if (operand.uppercase() in listOf("TRUE", "FALSE") || operand.startsWith("#")) throw NotCalculable("Condición")
        fun numeric(value: Any?) = value as? Double ?: (value as? String)?.toDoubleOrNull()
        if (op.isEmpty() || op == "=" || op == "<>") {
            val equal: (Any?) -> Boolean = when {
                number != null -> { v -> numeric(v)?.let { same(it, number) } == true }
                operand.isEmpty() -> if (op.isEmpty()) { v -> v == null || v == "" } else { v -> v == null }
                else -> wildcard(operand).let { pattern -> { v -> v is String && pattern.matches(v) } }
            }
            return if (op == "<>") { v -> !equal(v) } else equal
        }
        if (operand.isEmpty()) return { false }
        val against: Any = number ?: operand
        return { v ->
            sameKind(v, against) && compare(v, against).let {
                when (op) { "<" -> it < 0; ">" -> it > 0; "<=" -> it <= 0; else -> it >= 0 }
            }
        }
    }

    private fun wildcard(text: String): Regex {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            when {
                c == '~' && text.getOrNull(i)?.let { it in "*?~" } == true -> out.append(Regex.escape(text[i++].toString()))
                c == '*' -> out.append(".*")
                c == '?' -> out.append('.')
                else -> out.append(Regex.escape(c.toString()))
            }
        }
        return Regex(out.toString(), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    }

    private fun lookup(vertical: Boolean, args: List<Expr>): Any {
        val wanted = scalar(args[0])
        val area = area(args[1])
        val offset = number(args[2]).toInt()
        val near = if (args.size > 3) args[3] != Expr.Missing && truth(args[3]) else true
        if (offset < 1) fail(CellError.VALUE)
        if (offset > if (vertical) area.columns else area.rows) fail(CellError.REF)
        val r = area.range
        val line = if (vertical) r.copy(right = r.left) else r.copy(bottom = r.top)
        val found = search(wanted, Area(area.sheet, line), if (near) 1 else 0, vertical)
        return cell(if (vertical) CellPos(area.sheet, r.top + found, r.left + offset - 1) else CellPos(area.sheet, r.top + offset - 1, r.left + found)) ?: 0.0
    }

    /** Posición en una fila o columna. [mode] 1 busca el último menor o igual, 0 el igual y -1 el último mayor o igual. */
    private fun search(wanted: Any?, area: Area, mode: Int, vertical: Boolean): Int {
        val target = wanted ?: 0.0
        val pattern = if (mode == 0 && target is String && target.any { it in "*?~" }) wildcard(target) else null
        val line = TreeMap<Int, Any>()
        var exact = -1
        each(area) { row, column, value ->
            val index = if (vertical) row - area.range.top else column - area.range.left
            if (value != null && sameKind(value, target)) {
                if (mode == 0) {
                    if (exact < 0 && (if (pattern != null) pattern.matches(value as String) else compare(value, target) == 0)) exact = index
                } else line[index] = value
            }
        }
        if (mode == 0) return if (exact >= 0) exact else fail(CellError.NA)
        val sign = if (mode > 0) 1 else -1
        var last: Any? = null
        var found = -1
        line.forEach { (index, value) ->
            // Excel supone que está ordenado; si no lo está, su resultado depende de cómo busca.
            if (last != null && compare(last, value) * sign > 0) throw NotCalculable("Sin ordenar")
            last = value
            if (compare(value, target) * sign <= 0 && (mode > 0 || found < 0 || compare(value, line[found]) != 0)) found = index
        }
        return if (found >= 0) found else fail(CellError.NA)
    }

    companion object {
        private val PLAIN = Regex("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?")
        private val COLLATOR = java.text.Collator.getInstance().apply { strength = java.text.Collator.SECONDARY }

        /** Días desde 1900 como los cuenta Excel, que cree que ese año fue bisiesto. */
        fun dateSerial(date: LocalDate): Double {
            val days = ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), date)
            return (if (days < 61) days - 1 else days).toDouble()
        }

        private val ANY = 1..255
        private val ARITY: Map<String, IntRange> = buildMap {
            listOf("SUM", "AVERAGE", "MIN", "MAX", "PRODUCT", "MEDIAN", "COUNT", "COUNTA", "SUMPRODUCT", "AND", "OR", "CONCATENATE", "CONCAT")
                .forEach { put(it, ANY) }
            listOf("COUNTBLANK", "NOT", "INT", "ABS", "SIGN", "SQRT", "EXP", "LN", "LOG10", "LEN", "UPPER", "LOWER", "TRIM", "YEAR", "MONTH", "DAY",
                "ISBLANK", "ISNUMBER", "ISTEXT", "ISERROR", "ISNA", "SIN", "COS", "TAN", "ROWS", "COLUMNS").forEach { put(it, 1..1) }
            listOf("LARGE", "SMALL", "EXACT", "EDATE", "EOMONTH", "COUNTIF", "IFERROR", "IFNA", "ROUND", "ROUNDUP", "ROUNDDOWN", "MOD", "POWER", "TEXT").forEach { put(it, 2..2) }
            listOf("TRUE", "FALSE", "NA", "PI", "TODAY", "NOW").forEach { put(it, 0..0) }
            listOf("TRUNC", "LEFT", "RIGHT", "WEEKDAY").forEach { put(it, 1..2) }
            listOf("SUMIF", "AVERAGEIF", "IF", "MATCH").forEach { put(it, 2..3) }
            listOf("MID", "DATE").forEach { put(it, 3..3) }
            listOf("VLOOKUP", "HLOOKUP").forEach { put(it, 3..4) }
            listOf("ROW", "COLUMN").forEach { put(it, 0..1) }
            listOf("STDEV", "STDEV.S", "VAR", "VAR.S", "IFS").forEach { put(it, ANY) }
            listOf("RANK", "RANK.EQ").forEach { put(it, 2..3) }
            put("SUBSTITUTE", 3..4); put("XLOOKUP", 3..4)
            put("INDEX", 2..3); put("PMT", 3..5); put("SUBTOTAL", 2..255)
            put("COUNTIFS", 2..255); put("SUMIFS", 3..255); put("AVERAGEIFS", 3..255)
        }

        fun knows(name: String) = name in ARITY
    }
}
