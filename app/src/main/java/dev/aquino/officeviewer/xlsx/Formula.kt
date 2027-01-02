package dev.aquino.officeviewer.xlsx

/** Celda en todo el libro; [sheet] es la posición en `Workbook.all`. */
data class CellPos(val sheet: Int, val row: Int, val column: Int)

data class CellError(val code: String) {
    companion object {
        val VALUE = CellError("#VALUE!")
        val DIV = CellError("#DIV/0!")
        val NA = CellError("#N/A")
        val REF = CellError("#REF!")
        val NUM = CellError("#NUM!")
        val NAME = CellError("#NAME?")
    }
}

const val MAX_ROW = 1_048_575
const val MAX_COLUMN = 16_383

/** Fórmula ya leída. Las referencias son absolutas; [Ref.sheet] null es la hoja de la propia fórmula. */
sealed interface Expr {
    /** Número, texto, verdadero o falso, o error. */
    data class Constant(val value: Any) : Expr
    data class Ref(val sheet: String?, val range: CellRange) : Expr
    data class Name(val sheet: String?, val name: String) : Expr
    data class Table(val table: String, val spec: String) : Expr
    data class Unary(val op: Char, val value: Expr) : Expr
    data class Binary(val op: String, val left: Expr, val right: Expr) : Expr
    data class Call(val name: String, val args: List<Expr>) : Expr
    data object Missing : Expr

    /** Se entiende pero no se calcula: matrices constantes y otros libros. */
    data object Unsupported : Expr
}

class FormulaException(message: String) : Exception(message)

private const val REF_CELL = "\\$?[A-Za-z]{1,3}\\$?[1-9][0-9]{0,6}"
private const val SHEET = "(?:'(?:[^']|'')+'|[\\p{L}\\p{N}_.\\[\\]\\\\]+)!"

private enum class Kind { SPACE, STRING, ERROR, REF, NUMBER, TABLE, WORD, OP, OPEN, CLOSE, COMMA, SEMICOLON, OPEN_ARRAY, CLOSE_ARRAY }

private class Token(val kind: Kind, val text: String)

private val END = "(?![\\p{L}\\p{N}_.(!\\[])"
private val PATTERNS = listOf(
    Kind.SPACE to Regex("\\s+"),
    Kind.STRING to Regex("\"(?:[^\"]|\"\")*\""),
    Kind.ERROR to Regex("(?:$SHEET)?#(?:NULL!|DIV/0!|VALUE!|REF!|NAME\\?|NUM!|N/A|GETTING_DATA|SPILL!|CALC!)"),
    Kind.REF to Regex(
        "(?:$SHEET)?(?:$REF_CELL:$REF_CELL|$REF_CELL|\\$?[A-Za-z]{1,3}:\\$?[A-Za-z]{1,3}|\\$?[1-9][0-9]{0,6}:\\$?[1-9][0-9]{0,6})$END",
    ),
    Kind.NUMBER to Regex("(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?"),
    Kind.TABLE to Regex("[\\p{L}_\\\\][\\p{L}\\p{N}_.\\\\]*(?=\\[)"),
    Kind.WORD to Regex("(?:$SHEET)?[\\p{L}_\\\\][\\p{L}\\p{N}_.\\\\?]*"),
    Kind.OP to Regex("<>|<=|>=|[-+*/^&=<>%:@]"),
    Kind.OPEN to Regex("\\("), Kind.CLOSE to Regex("\\)"),
    Kind.COMMA to Regex(","), Kind.SEMICOLON to Regex(";"),
    Kind.OPEN_ARRAY to Regex("\\{"), Kind.CLOSE_ARRAY to Regex("\\}"),
)

private fun tokenize(formula: String): List<Token> {
    val out = ArrayList<Token>()
    var i = 0
    while (i < formula.length) {
        val (kind, match) = PATTERNS.firstNotNullOfOrNull { (kind, regex) -> regex.matchAt(formula, i)?.let { kind to it } }
            ?: throw FormulaException("No se entiende: ${formula.substring(i)}")
        var end = match.range.last + 1
        if (kind == Kind.TABLE) {
            // Los corchetes se anidan y ' escapa el siguiente.
            var depth = 0
            do {
                when (formula.getOrNull(end) ?: throw FormulaException("Falta ]")) {
                    '[' -> depth++
                    ']' -> depth--
                    '\'' -> end++
                }
                end++
            } while (depth > 0)
        }
        out += Token(kind, formula.substring(i, minOf(end, formula.length)))
        i = end
    }
    return out
}

private class RefPart(val dollar: Boolean, val index: Int)

private val CELL_PARTS = Regex("(\\$?)([A-Za-z]*)(\\$?)([0-9]*)")

/** Columna y fila de `$A$1`, `A` o `1`; la que falta es null. */
private fun parts(cell: String): Pair<RefPart?, RefPart?> {
    val (d1, letters, d2, digits) = CELL_PARTS.matchEntire(cell)?.destructured ?: throw FormulaException(cell)
    val column = letters.takeIf { it.isNotEmpty() }?.let {
        RefPart(d1.isNotEmpty(), it.uppercase().fold(0) { n, c -> n * 26 + (c - 'A' + 1) } - 1)
    }
    val row = digits.takeIf { it.isNotEmpty() }?.let {
        RefPart(if (letters.isEmpty()) d1.isNotEmpty() || d2.isNotEmpty() else d2.isNotEmpty(), it.toInt() - 1)
    }
    if ((column?.index ?: 0) > MAX_COLUMN || (row?.index ?: 0) > MAX_ROW) throw FormulaException(cell)
    return column to row
}

/** La misma fórmula copiada [rows] filas abajo y [columns] columnas a la derecha. */
fun shiftFormula(formula: String, rows: Int, columns: Int): String = tokenize(formula).joinToString("") { token ->
    if (token.kind != Kind.REF) return@joinToString token.text
    val bang = token.text.lastIndexOf('!') + 1
    val moved = token.text.substring(bang).split(':').map { cell ->
        val (column, row) = parts(cell)
        fun move(part: RefPart, by: Int, max: Int) = if (part.dollar) part.index else (part.index + by).mod(max + 1)
        buildString {
            column?.let { append(if (it.dollar) "$" else "").append(columnName(move(it, columns, MAX_COLUMN))) }
            row?.let { append(if (it.dollar) "$" else "").append(move(it, rows, MAX_ROW) + 1) }
        }
    }
    token.text.substring(0, bang) + moved.joinToString(":")
}

/**
 * Cambia las filas de las referencias de [formula]. [change] recibe lo que lleva delante la referencia,
 * el nombre de su hoja (null si no lo dice) y sus filas; devuelve las nuevas, un texto que la sustituye
 * entera o null para dejarla igual. Las columnas enteras y los otros libros no se tocan.
 */
internal fun mapReferences(formula: String, change: (prefix: String, sheet: String?, rows: IntRange) -> Any?): String =
    tokenize(formula).joinToString("") { token ->
        if (token.kind != Kind.REF) return@joinToString token.text
        val bang = token.text.lastIndexOf('!') + 1
        val prefix = token.text.substring(0, bang)
        if ('[' in prefix) return@joinToString token.text
        val cells = token.text.substring(bang).split(':')
        val ends = cells.map(::parts)
        val rows = ends.map { it.second?.index ?: return@joinToString token.text }
        val sheet = prefix.dropLast(1).removeSurrounding("'").replace("''", "'").ifEmpty { null }
        when (val new = change(prefix, sheet, rows.min()..rows.max())) {
            null -> token.text
            is IntRange -> prefix + ends.indices.joinToString(":") { i ->
                val (column, row) = ends[i]
                // Los extremos pueden estar escritos al revés.
                val to = if (rows[i] == rows.min()) new.first else new.last
                column?.let { (if (it.dollar) "$" else "") + columnName(it.index) }.orEmpty() + (if (row!!.dollar) "$" else "") + (to + 1)
            }
            else -> new.toString()
        }
    }

fun parseFormula(formula: String): Expr = Parser(tokenize(formula).filter { it.kind != Kind.SPACE }).parse()

private class Parser(private val tokens: List<Token>) {
    private var at = 0
    private var depth = 0
    private val next get() = tokens.getOrNull(at)

    fun parse(): Expr = expression(0).also { if (at < tokens.size) throw FormulaException("Sobra ${next?.text}") }

    private fun op(vararg wanted: String) = next?.takeIf { it.kind == Kind.OP && it.text in wanted }?.also { at++ }?.text

    private fun expression(level: Int): Expr {
        if (level == LEVELS.size) return unary()
        var left = expression(level + 1)
        // En pasos separados: con todo dentro del constructor, en Android 16 (release) `left` llegaba nulo.
        while (true) {
            val operator = op(*LEVELS[level]) ?: return left
            val right = expression(level + 1)
            left = Expr.Binary(operator, left, right)
        }
    }

    /** En Excel el signo va antes que la potencia: -2^2 es 4. */
    private fun unary(): Expr {
        op("+", "-", "@")?.let { return Expr.Unary(it[0], unary()) }
        var value = primary()
        while (op("%") != null) value = Expr.Unary('%', value)
        return value
    }

    private fun primary(): Expr {
        if (++depth > 200) throw FormulaException("Demasiado anidada")
        val token = next ?: throw FormulaException("Está incompleta")
        at++
        val result = when (token.kind) {
            Kind.NUMBER -> Expr.Constant(token.text.toDouble())
            Kind.STRING -> Expr.Constant(token.text.drop(1).dropLast(1).replace("\"\"", "\""))
            Kind.ERROR -> Expr.Constant(CellError(token.text.substring(token.text.indexOf('#'))))
            Kind.REF -> reference(token.text)
            Kind.TABLE -> {
                val bracket = token.text.indexOf('[')
                Expr.Table(token.text.substring(0, bracket), token.text.substring(bracket + 1, token.text.length - 1))
            }
            Kind.OPEN -> expression(0).also { expect(Kind.CLOSE) }
            Kind.OPEN_ARRAY -> {
                while (next != null && next?.kind != Kind.CLOSE_ARRAY) at++
                expect(Kind.CLOSE_ARRAY)
                Expr.Unsupported
            }
            Kind.WORD -> word(token.text)
            else -> throw FormulaException("No se esperaba ${token.text}")
        }
        depth--
        return result
    }

    private fun word(text: String): Expr {
        if (next?.kind == Kind.OPEN) {
            at++
            val args = ArrayList<Expr>()
            if (next?.kind == Kind.CLOSE) at++ else while (true) {
                args += if (next?.kind == Kind.COMMA || next?.kind == Kind.CLOSE) Expr.Missing else expression(0)
                if (next?.kind != Kind.COMMA) { expect(Kind.CLOSE); break }
                at++
            }
            return Expr.Call(text.uppercase().removePrefix("_XLFN.").removePrefix("_XLWS."), args)
        }
        val upper = text.uppercase()
        if (upper == "TRUE" || upper == "FALSE") return Expr.Constant(upper == "TRUE")
        val (sheet, name) = splitSheet(text)
        return if (sheet != null && '[' in sheet) Expr.Unsupported else Expr.Name(sheet, name)
    }

    private fun reference(text: String): Expr {
        val (sheet, cells) = splitSheet(text)
        val ends = cells.split(':').map(::parts)
        if (sheet != null && ('[' in sheet || ':' in sheet)) return Expr.Unsupported
        val rows = ends.map { it.second?.index }
        val columns = ends.map { it.first?.index }
        return Expr.Ref(
            sheet,
            CellRange(
                rows.minOf { it ?: 0 }, columns.minOf { it ?: 0 }, rows.maxOf { it ?: MAX_ROW }, columns.maxOf { it ?: MAX_COLUMN },
            ),
        )
    }

    private fun splitSheet(text: String): Pair<String?, String> {
        val bang = text.lastIndexOf('!')
        if (bang < 0) return null to text
        return text.substring(0, bang).removeSurrounding("'").replace("''", "'") to text.substring(bang + 1)
    }

    private fun expect(kind: Kind) {
        if (next?.kind != kind) throw FormulaException("Está incompleta")
        at++
    }

    private companion object {
        val LEVELS = listOf(
            arrayOf("=", "<>", "<", ">", "<=", ">="), arrayOf("&"), arrayOf("+", "-"), arrayOf("*", "/"), arrayOf("^"),
        )
    }
}

/**
 * Pasa lo que se escribe a mano a la forma en que Excel lo guarda: nombres de función en inglés, coma
 * entre argumentos y punto decimal. Si hay `;`, las comas son decimales; si no, solo fuera de paréntesis.
 */
fun typedFormula(typed: String): String {
    val quoted = Regex("\"(?:[^\"]|\"\")*\"|'(?:[^']|'')*'")
    val semicolons = ';' in typed.replace(quoted, "")
    val out = StringBuilder()
    var depth = 0
    var i = 0
    while (i < typed.length) {
        val c = typed[i]
        val skip = if (c == '"' || c == '\'') quoted.matchAt(typed, i)?.value else null
        val word = if (c.isLetter()) WORD.matchAt(typed, i)?.value else null
        when {
            skip != null -> { out.append(skip); i += skip.length; continue }
            word != null -> {
                val call = typed.substring(i + word.length).trimStart().startsWith("(")
                val upper = word.uppercase()
                out.append(
                    when {
                        call -> (SPANISH[upper] ?: upper).let { if (it in RECENT) "_xlfn.$it" else it }
                        upper == "VERDADERO" -> "TRUE"
                        upper == "FALSO" -> "FALSE"
                        CELL_LIKE.matches(word) && typed.getOrNull(i + word.length) != '!' -> upper
                        else -> word
                    },
                )
                i += word.length
                continue
            }
            c == '(' -> depth++
            c == ')' -> depth--
        }
        val decimal = c == ',' && typed.getOrNull(i + 1)?.isDigit() == true && typed.getOrNull(i - 1)?.isDigit() == true
        out.append(if (c == ';') ',' else if (decimal && (semicolons || depth == 0)) '.' else c)
        i++
    }
    return out.toString().trim()
}

/** La fórmula sin los prefijos con que Excel guarda las funciones añadidas desde 2010. */
fun readableFormula(formula: String): String = formula.replace("_xlfn.", "").replace("_xlws.", "")

private val RECENT = setOf("CONCAT", "IFS", "IFNA", "XLOOKUP", "STDEV.S", "VAR.S", "RANK.EQ")
private val WORD = Regex("\\p{L}[\\p{L}\\p{N}_.]*")
private val CELL_LIKE = Regex("[A-Za-z]{1,3}[0-9]*")

private val SPANISH = (
    "SUMA SUM,PROMEDIO AVERAGE,CONTAR COUNT,CONTARA COUNTA,CONTAR.BLANCO COUNTBLANK,SI IF,SI.ERROR IFERROR,SI.ND IFNA,Y AND," +
        "O OR,NO NOT,REDONDEAR ROUND,REDONDEAR.MAS ROUNDUP,REDONDEAR.MENOS ROUNDDOWN,ENTERO INT,TRUNCAR TRUNC,RESIDUO MOD," +
        "RAIZ SQRT,POTENCIA POWER,PRODUCTO PRODUCT,SUMAPRODUCTO SUMPRODUCT,SUMAR.SI SUMIF,CONTAR.SI COUNTIF," +
        "PROMEDIO.SI AVERAGEIF,SUMAR.SI.CONJUNTO SUMIFS,CONTAR.SI.CONJUNTO COUNTIFS,PROMEDIO.SI.CONJUNTO AVERAGEIFS," +
        "BUSCARV VLOOKUP,CONSULTAV VLOOKUP,BUSCARH HLOOKUP,CONSULTAH HLOOKUP,INDICE INDEX,ÍNDICE INDEX,COINCIDIR MATCH," +
        "CONCATENAR CONCATENATE,IZQUIERDA LEFT,DERECHA RIGHT,EXTRAE MID,LARGO LEN,MAYUSC UPPER,MINUSC LOWER,ESPACIOS TRIM," +
        "TEXTO TEXT,FECHA DATE,AÑO YEAR,MES MONTH,DIA DAY,DÍA DAY,HOY TODAY,AHORA NOW,DIASEM WEEKDAY,ESBLANCO ISBLANK," +
        "ESNUMERO ISNUMBER,ESTEXTO ISTEXT,ESERROR ISERROR,MEDIANA MEDIAN,K.ESIMO.MAYOR LARGE,K.ESIMO.MENOR SMALL," +
        "SUBTOTALES SUBTOTAL,PAGO PMT,SENO SIN,SEN SIN,FILA ROW,COLUMNA COLUMN,FILAS ROWS,COLUMNAS COLUMNS,SUSTITUIR SUBSTITUTE," +
        "IGUAL EXACT,DESVEST STDEV,DESVEST.M STDEV.S,JERARQUIA RANK,JERARQUIA.EQV RANK.EQ,FECHA.MES EDATE,FIN.MES EOMONTH," +
        "SI.CONJUNTO IFS,BUSCARX XLOOKUP,CONSULTAX XLOOKUP,ESNOD ISNA,SIGNO SIGN,NOD NA,VERDADERO TRUE,FALSO FALSE"
    ).split(',').associate { it.substringBefore(' ') to it.substringAfter(' ') }
