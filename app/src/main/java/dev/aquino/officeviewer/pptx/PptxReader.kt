package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.Xml
import dev.aquino.officeviewer.docx.descendants
import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import java.io.File
import java.util.IdentityHashMap
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.cos
import kotlin.math.sin
import org.w3c.dom.Element

private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
private const val STRICT_REL = "http://purl.oclc.org/ooxml/officeDocument/relationships"

/** Lee un .pptx para verlo, con cada diapositiva ya combinada con su diseño, su patrón y su tema. */
fun readPptx(file: File, locale: Locale = Locale.getDefault()): Deck = ZipFile(file).use { PptxReader(it, locale).read() }

internal class PptxReader(private val zip: ZipFile, private val locale: Locale) {
    private class Relationship(val type: String, val target: String)

    private class Theme(val root: Element?) {
        private val formats = root?.kid("themeElements")?.kid("fmtScheme")
        val fills = formats?.kid("fillStyleLst")?.kids().orEmpty()
        val backgrounds = formats?.kid("bgFillStyleLst")?.kids().orEmpty()
        val lines = formats?.kid("lnStyleLst")?.kids("ln").orEmpty()
        private val fonts = root?.kid("themeElements")?.kid("fontScheme")
        val major = fonts?.kid("majorFont").latin()
        val minor = fonts?.kid("minorFont").latin()
    }

    private class Master(val root: Element, val theme: Theme, val palette: Palette)

    private class Layout(val root: Element, val master: Master, val palette: Palette)

    private val relationships = HashMap<String, Map<String, Relationship>>()
    private val masters = HashMap<String, Master>()
    private val layouts = HashMap<String, Layout>()
    private val sources = IdentityHashMap<Element, Int>()
    private var defaults: Element? = null
    private var tableStyles = emptyMap<String, Element>()

    /** Dónde está cada diapositiva leída, en orden. */
    var parts = emptyList<String>()
        private set

    fun read(): Deck {
        val main = related("").values.firstOrNull { it.type == "officeDocument" }?.target ?: "ppt/presentation.xml"
        val root = checkNotNull(xml(main)) { "No es una presentación" }
        defaults = root.kid("defaultTextStyle")
        tableStyles = (listOfNotNull(TABLE_STYLE) + target(main, "tableStyles")?.let(::xml)?.kids("tblStyle").orEmpty())
            .associateBy { it.getAttribute("styleId") }
        val size = root.kid("sldSz")
        val slides = root.kid("sldIdLst")?.kids("sldId").orEmpty().mapNotNull { id ->
            related(main)[id.relation("id")]?.target?.let(::xml)
        }.filter { it.getAttribute("show").isOn(default = true) }.let { shown ->
            parts = shown.map { it.path }
            shown.mapIndexed { index, slide -> readSlide(slide, index + 1) }
        }
        check(slides.isNotEmpty()) { "La presentación no tiene diapositivas" }
        return Deck(size.points("cx") ?: 720f, size.points("cy") ?: 540f, slides)
    }

    /** La diapositiva [index] con el contenido [data] en lugar del que tiene en el archivo. */
    fun readSlide(index: Int, data: Element): Slide {
        data.ownerDocument.documentURI = parts[index]
        return readSlide(data, index + 1)
    }

    private fun readSlide(root: Element, number: Int): Slide {
        val layout = target(root.path, "slideLayout")?.let(::layout)
        val master = layout?.master
        val palette = root.override(master) ?: layout?.palette ?: Palette(null, null)
        val levels = listOfNotNull(root, layout?.root, master?.root)
        val shapes = ArrayList<Shape>()
        fun add(owner: Element, colors: Palette, inherited: Boolean) =
            SlideReader(master, layout, colors, owner, number, inherited, shapes).read()

        if (layout != null && root.getAttribute("showMasterSp").isOn(default = true)) {
            if (layout.root.getAttribute("showMasterSp").isOn(default = true)) add(layout.master.root, layout.master.palette, true)
            add(layout.root, layout.palette, true)
        }
        sources.clear()
        root.descendants("txBody").forEachIndexed { i, body -> if (body.isEditable()) sources[body] = i }
        add(root, palette, false)
        val background = levels.firstNotNullOfOrNull { it.kid("cSld")?.kid("bg") }?.let { bg ->
            val reader = SlideReader(master, layout, palette, bg, number, false, shapes)
            bg.kid("bgPr")?.let { reader.fill(it) } ?: reader.styleFill(bg.kid("bgRef"))
        }
        return Slide(background?.takeIf { it != Fill.None } ?: Fill.Solid(WHITE), shapes)
    }

    private fun layout(path: String): Layout? = layouts[path] ?: xml(path)?.let { root ->
        val master = target(path, "slideMaster")?.let(::master) ?: return null
        Layout(root, master, root.override(master) ?: master.palette).also { layouts[path] = it }
    }

    private fun master(path: String): Master? = masters[path] ?: xml(path)?.let { root ->
        val theme = Theme(target(path, "theme")?.let(::xml))
        Master(root, theme, Palette(theme.root, root.kid("clrMap"))).also { masters[path] = it }
    }

    private fun Element.override(master: Master?): Palette? =
        kid("clrMapOvr")?.kid("overrideClrMapping")?.let { Palette(master?.theme?.root, it) }

    /** Lee las figuras de una parte: la diapositiva o, si es [inherited], los adornos de su diseño o patrón. */
    private inner class SlideReader(
        private val master: Master?,
        private val layout: Layout?,
        private val palette: Palette,
        private val owner: Element,
        private val number: Int,
        private val inherited: Boolean,
        private val out: MutableList<Shape>,
    ) {
        private val theme = master?.theme ?: Theme(null)

        fun read() {
            owner.kid("cSld")?.kid("spTree")?.let { tree(it) { frame -> frame } }
        }

        private fun tree(parent: Element, place: (Frame) -> Frame) {
            for (element in parent.kids()) when (element.localName) {
                "sp", "cxnSp", "pic" -> figure(element, place)
                "graphicFrame" -> graphic(element, place)
                "grpSp" -> if (!element.isHidden()) tree(element, group(element.kid("grpSpPr")?.kid("xfrm"), place))
                "AlternateContent" -> {
                    val options = listOfNotNull(element.kid("Fallback")) + element.kids("Choice")
                    options.firstOrNull { it.kids().isNotEmpty() }?.let { tree(it, place) }
                }
            }
        }

        /** De las coordenadas de dentro del grupo a las de fuera, con sus giros y reflejos. */
        private fun group(transform: Element?, place: (Frame) -> Frame): (Frame) -> Frame {
            val box = transform?.frame()?.let(place) ?: return place
            val innerX = transform.kid("chOff").points("x") ?: 0f
            val innerY = transform.kid("chOff").points("y") ?: 0f
            val scaleX = transform.kid("chExt").points("cx")?.takeIf { it > 0 }?.let { box.width / it } ?: 1f
            val scaleY = transform.kid("chExt").points("cy")?.takeIf { it > 0 }?.let { box.height / it } ?: 1f
            return { inner -> inner.inside(box, innerX, innerY, scaleX, scaleY) }
        }

        private fun figure(element: Element, place: (Frame) -> Frame) {
            if (element.isHidden()) return
            val ph = element.placeholder()
            if (inherited && ph != null) return
            val like = ph?.let { ancestors(it) }.orEmpty()
            val properties = listOfNotNull(element.kid("spPr")) + like.mapNotNull { it.kid("spPr") }
            val frame = properties.firstNotNullOfOrNull { it.kid("xfrm")?.frame() }?.let(place) ?: return
            val shape = properties.firstNotNullOfOrNull { it.kid("prstGeom") ?: it.kid("custGeom") }
            // Un estilo propio manda sobre el relleno y el borde heredados.
            val ownStyle = element.kid("style")
            val style = ownStyle ?: like.firstNotNullOfOrNull { it.kid("style") }
            val decorated = if (ownStyle != null) listOfNotNull(element.kid("spPr")) else properties
            val picture = element.kid("blipFill")?.let { picture(it) }
            val own = decorated.firstNotNullOfOrNull { fill(it) } ?: styleFill(style?.kid("fillRef"))
            val outline = geometry(shape, frame.width, frame.height)
            val source = element.kid("txBody")?.let(sources::get)
            val body = element.kid("txBody")?.let { textBody(it, like, ph, style?.kid("fontRef")) }
            val line = line(decorated.mapNotNull { it.kid("ln") }, style?.kid("lnRef"))
            if (element.localName == "pic" && picture == null) {
                out += Shape.Missing(frame)
                return
            }
            // Las imágenes con transparencia pueden llevar además un relleno detrás.
            if (picture != null && own != Fill.None) out += Shape.Figure(frame, outline, own, null, null)
            val overlay = element.kid("spPr")?.kid("effectLst")?.kid("fillOverlay")?.let { fill(it) }
            if (overlay != null) {
                out += Shape.Figure(frame, outline, picture ?: own, null, null)
                out += Shape.Figure(frame, outline, overlay, line, body, source)
                return
            }
            val textFrame = element.kid("txXfrm")?.frame()?.let(place)
            if (body != null && textFrame != null) {
                // SmartArt coloca el texto en su propia caja.
                out += Shape.Figure(frame, outline, picture ?: own, line, null)
                out += Shape.Figure(textFrame, geometry(null, textFrame.width, textFrame.height), Fill.None, null, body, source)
            } else {
                out += Shape.Figure(frame, outline, picture ?: own, line, body, source)
            }
        }

        /** Los huecos equivalentes del diseño y del patrón, de donde se hereda lo que falte. */
        private fun ancestors(ph: Element): List<Element> {
            val inLayout = layout?.root?.placeholders().orEmpty()
            val index = ph.getAttribute("idx")
            val type = ph.kind()
            val fromLayout = inLayout.firstOrNull { index.isNotEmpty() && it.placeholder()?.getAttribute("idx") == index }
                ?: inLayout.firstOrNull { it.placeholder()?.kind() == type }
            val wanted = if (ph.hasAttribute("type")) type else fromLayout?.placeholder()?.kind() ?: type
            val fromMaster = master?.root?.placeholders().orEmpty().firstOrNull { it.placeholder()?.kind() == wanted }
            return listOfNotNull(fromLayout, fromMaster)
        }

        private fun graphic(element: Element, place: (Frame) -> Frame) {
            if (element.isHidden()) return
            val ph = element.placeholder()
            if (inherited && ph != null) return
            val frame = (element.kid("xfrm")?.frame()
                ?: ph?.let(::ancestors)?.firstNotNullOfOrNull { it.kid("spPr")?.kid("xfrm")?.frame() })?.let(place) ?: return
            val data = element.kid("graphic")?.kid("graphicData")
            val table = data?.kid("tbl")
            val diagram = data?.kid("relIds")?.let(::diagram)
            val chart = data?.kid("chart")?.let { related(it.path)[it.relation("id")]?.target }?.let(::xml)?.let {
                ChartReader(palette, locale, { spPr -> fill(spPr) }, { ln -> line(listOf(ln), null) }).read(it, frame, theme.minor)
            }
            // Los objetos incrustados guardan una imagen de su aspecto.
            val preview = data?.descendants("pic")?.firstOrNull()
            when {
                table != null -> out += table(table, frame)
                diagram != null -> tree(diagram) { it.inside(frame, 0f, 0f, 1f, 1f) }
                chart != null -> out += chart
                preview?.kid("blipFill")?.let(::picture) != null -> {
                    val image = checkNotNull(preview.kid("blipFill")?.let(::picture))
                    out += Shape.Figure(frame, geometry(null, frame.width, frame.height), image, null, null)
                }
                else -> out += Shape.Missing(frame)
            }
        }

        /** PowerPoint guarda cada SmartArt también como figuras normales. */
        private fun diagram(ids: Element): Element? {
            val related = related(ids.path)
            val data = related[ids.relation("dm")]?.target?.let(::xml)
            val drawing = data?.descendants("dataModelExt")?.firstOrNull()?.getAttribute("relId")?.let(related::get)
                ?: related.values.singleOrNull { it.type == "diagramDrawing" }
            return drawing?.target?.let(::xml)?.kid("spTree")
        }

        // Relleno y borde

        /** Null si [properties] no dice nada del relleno y hay que heredarlo. */
        fun fill(properties: Element, placeholder: Int? = null): Fill? = properties.kids().firstNotNullOfOrNull { paint(it, placeholder) }

        private fun paint(element: Element, placeholder: Int?): Fill? = when (element.localName) {
            "noFill" -> Fill.None
            "solidFill" -> palette.color(element, placeholder)?.let { Fill.Solid(it) } ?: Fill.None
            "gradFill" -> {
                val stops = element.kid("gsLst")?.kids("gs").orEmpty().mapNotNull { stop ->
                    palette.color(stop, placeholder)?.let { (stop.getAttribute("pos").toFloatOrNull() ?: 0f) / 100000 to it }
                }.sortedBy { it.first }
                when {
                    stops.isEmpty() -> Fill.None
                    stops.size == 1 -> Fill.Solid(stops[0].second)
                    else -> Fill.Gradient(stops, if (element.kid("path") != null) null else element.kid("lin").degrees("ang"))
                }
            }
            "pattFill" -> palette.color(element.kid("bgClr"), placeholder)?.let { back ->
                // La trama se ve, de lejos, como la mezcla de sus dos colores.
                Fill.Solid(mix(back, palette.color(element.kid("fgClr"), placeholder) ?: back))
            }
            "blipFill" -> picture(element) ?: Fill.None
            else -> null
        }

        private fun picture(element: Element): Fill.Picture? {
            val blip = element.kid("blip") ?: return null
            val part = related(element.path)[blip.relation("embed")]?.target?.takeIf { zip.getEntry(it) != null } ?: return null
            // Los metarchivos de Windows no se saben dibujar.
            if (part.substringAfterLast('.').lowercase() in listOf("emf", "wmf", "svg")) return null
            fun sides(name: String, parent: Element?) = parent?.kid(name).let { rect ->
                listOf("l", "t", "r", "b").map { (rect?.getAttribute(it)?.toFloatOrNull() ?: 0f) / 100000 }
            }
            val alpha = blip.kid("alphaModFix")?.getAttribute("amt")?.toFloatOrNull()?.let { it / 100000 } ?: 1f
            val tile = element.kid("tile")?.let { (it.getAttribute("sx").toFloatOrNull() ?: 100000f) / 100000 }?.takeIf { it > 0 }
            return Fill.Picture(part, sides("srcRect", element), sides("fillRect", element.kid("stretch")), alpha, tile)
        }

        /** El relleno que un estilo toma de la lista numerada del tema. */
        fun styleFill(reference: Element?): Fill {
            val index = reference?.getAttribute("idx")?.toIntOrNull() ?: return Fill.None
            val element = if (index > 1000) theme.backgrounds.getOrNull(index - 1001) else theme.fills.getOrNull(index - 1)
            return element?.let { paint(it, palette.color(reference)) } ?: Fill.None
        }

        private fun line(elements: List<Element>, reference: Element?): Line? {
            val themed = reference?.getAttribute("idx")?.toIntOrNull()?.let { theme.lines.getOrNull(it - 1) }
            val all = elements + listOfNotNull(themed)
            val color = palette.color(reference)
            val fill = all.firstNotNullOfOrNull { fill(it, color) } ?: return null
            if (fill == Fill.None) return null
            fun type(name: String) = all.firstNotNullOfOrNull { it.kid(name) }?.getAttribute("type")?.takeIf { it.isNotEmpty() && it != "none" }
            return Line(
                width = all.firstNotNullOfOrNull { it.points("w") } ?: 0.75f,
                fill = fill,
                dash = all.firstNotNullOfOrNull { it.kid("prstDash") }?.getAttribute("val")?.takeIf { it != "solid" },
                head = type("headEnd"),
                tail = type("tailEnd"),
            )
        }

        // Texto

        private fun textBody(body: Element, like: List<Element>, ph: Element?, font: Element?, extra: Element? = null): TextBody? {
            val bodies = listOf(body) + like.mapNotNull { it.kid("txBody") }
            val kind = ph?.let { p -> if (p.hasAttribute("type")) p.kind() else like.firstNotNullOfOrNull { it.placeholder()?.kind() } ?: p.kind() }
            val fromMaster = master?.root?.kid("txStyles")?.kid(
                when (kind) {
                    "title" -> "titleStyle"
                    "dt", "ftr", "sldNum", "hdr" -> "otherStyle"
                    null -> "none"
                    else -> "bodyStyle"
                },
            )
            val styles = TextStyles(bodies.mapNotNull { it.kid("lstStyle") }, listOfNotNull(fromMaster ?: defaults), font, extra)
            val counters = IntArray(9)
            val paras = body.kids("p").map { paragraph(it, styles, counters) }
            if (paras.all { it.text.isEmpty() }) return null

            val settings = bodies.mapNotNull { it.kid("bodyPr") }
            fun setting(name: String) = settings.firstNotNullOfOrNull { it.getAttribute(name).ifEmpty { null } }
            fun inset(name: String, normal: Float) = setting(name)?.toFloatOrNull()?.let { it / EMU } ?: normal
            val fit = settings.firstNotNullOfOrNull { it.kid("normAutofit") ?: it.kid("spAutoFit") ?: it.kid("noAutofit") }
            fun percent(name: String) = fit?.getAttribute(name)?.percent()
            return TextBody(
                paras = paras,
                insets = listOf(inset("lIns", 7.2f), inset("tIns", 3.6f), inset("rIns", 7.2f), inset("bIns", 3.6f)),
                anchor = setting("anchor") ?: "t",
                centered = setting("anchorCtr").isOn(),
                wrap = setting("wrap") != "none",
                turn = when (setting("vert")) {
                    null, "horz" -> 0
                    "vert270" -> 270
                    else -> 90
                },
                shrink = fit?.localName == "normAutofit",
                scale = percent("fontScale") ?: 1f,
                spacingCut = percent("lnSpcReduction") ?: 0f,
            )
        }

        private inner class TextStyles(val own: List<Element>, val general: List<Element>, val font: Element?, val extra: Element?) {
            fun level(level: Int, lists: List<Element>) = lists.mapNotNull { it.kid("lvl${level + 1}pPr") }
        }

        private fun paragraph(element: Element, styles: TextStyles, counters: IntArray): TextPara {
            val properties = element.kid("pPr")
            val level = properties?.getAttribute("lvl")?.toIntOrNull()?.coerceIn(0, 8) ?: 0
            val own = styles.level(level, styles.own)
            val general = styles.level(level, styles.general)
            val chain = listOfNotNull(properties) + own + general
            fun setting(name: String) = chain.firstNotNullOfOrNull { it.getAttribute(name).ifEmpty { null } }
            fun distance(name: String) = setting(name)?.toFloatOrNull()?.let { it / EMU }
            fun spacing(name: String): Spacing? = chain.firstNotNullOfOrNull { it.kid(name) }?.kids()?.firstOrNull()?.let {
                val value = it.getAttribute("val")
                if (it.localName == "spcPct") value.percent()?.let { part -> Spacing(part, true) }
                else value.toFloatOrNull()?.let { points -> Spacing(points / 100, false) }
            }

            fun run(text: String, rPr: Element?): TextRun {
                val character = listOfNotNull(rPr) + own.mapNotNull { it.kid("defRPr") }
                return textRun(text, character, listOfNotNull(styles.extra), general.mapNotNull { it.kid("defRPr") }, styles.font)
            }

            val runs = ArrayList<TextRun>()
            for (part in element.kids()) when (part.localName) {
                "r" -> runs += run(part.kid("t")?.textContent.orEmpty(), part.kid("rPr"))
                "br" -> runs += run("\n", part.kid("rPr"))
                "fld" -> {
                    val isNumber = part.getAttribute("type") == "slidenum"
                    runs += run(if (isNumber) number.toString() else part.kid("t")?.textContent.orEmpty(), part.kid("rPr"))
                }
                // Fórmulas: su texto, sin la disposición.
                "AlternateContent", "m", "oMathPara", "oMath" ->
                    part.descendants("t").joinToString("") { it.textContent }.takeIf { it.isNotEmpty() }?.let { runs += run(it, null) }
            }
            val shown = runs.filter { it.text.isNotEmpty() }
            val empty = run("", element.kid("endParaRPr"))
            return TextPara(
                runs = shown,
                align = setting("algn") ?: "l",
                left = distance("marL") ?: 0f,
                firstLine = distance("indent") ?: 0f,
                before = spacing("spcBef") ?: Spacing(0f, false),
                after = spacing("spcAft") ?: Spacing(0f, false),
                line = spacing("lnSpc") ?: Spacing(1f, true),
                bullet = if (shown.isEmpty()) null else bullet(chain, level, counters, shown[0]),
                empty = empty,
            )
        }

        private fun bullet(chain: List<Element>, level: Int, counters: IntArray, first: TextRun): TextRun? {
            val kind = chain.firstNotNullOfOrNull { it.kid("buNone") ?: it.kid("buChar") ?: it.kid("buAutoNum") ?: it.kid("buBlip") }
            if (kind?.localName != "buAutoNum") counters.fill(0, level) else counters.fill(0, level + 1)
            val font = chain.firstNotNullOfOrNull { it.kid("buFontTx") ?: it.kid("buFont") }?.getAttribute("typeface")?.ifEmpty { null }
            val text = when (kind?.localName) {
                "buChar" -> symbols(kind.getAttribute("char"), font)
                "buBlip" -> "•"
                "buAutoNum" -> {
                    val start = kind.getAttribute("startAt").toIntOrNull() ?: 1
                    autoNumber(start + counters[level]++, kind.getAttribute("type"))
                }
                else -> return null
            }
            val size = chain.firstNotNullOfOrNull { it.kid("buSzTx") ?: it.kid("buSzPct") ?: it.kid("buSzPts") }
            return first.copy(
                text = text,
                color = chain.firstNotNullOfOrNull { it.kid("buClrTx") ?: it.kid("buClr") }?.let { palette.color(it) } ?: first.color,
                size = when (size?.localName) {
                    "buSzPct" -> first.size * (size.getAttribute("val").percent() ?: 1f)
                    "buSzPts" -> size.getAttribute("val").toFloatOrNull()?.let { it / 100 } ?: first.size
                    else -> first.size
                },
                font = font?.takeIf { !it.isSymbolic() }?.let(::typeface) ?: first.font,
                underline = false,
                strike = false,
                baseline = 0f,
                highlight = null,
            )
        }

        /** De más a menos prioridad: lo propio, el estilo de la tabla, el color del estilo de la figura y lo general. */
        private fun textRun(text: String, own: List<Element>, extra: List<Element>, general: List<Element>, font: Element?): TextRun {
            val chain = own + extra + general
            fun setting(name: String) = chain.firstNotNullOfOrNull { it.getAttribute(name).ifEmpty { null } }
            fun color(from: List<Element>) = from.firstNotNullOfOrNull { rPr ->
                rPr.kids().firstNotNullOfOrNull { paint(it, null) }?.let {
                    when (it) {
                        is Fill.Solid -> it.color
                        is Fill.Gradient -> it.stops[0].second
                        Fill.None -> 0
                        is Fill.Picture -> null
                    }
                } ?: rPr.takeIf { it.localName == "tcTxStyle" }?.let { palette.color(it) }
            }
            val link = own.firstOrNull()?.kid("hlinkClick")?.takeIf { it.relation("id").isNotEmpty() }
            val face = chain.firstNotNullOfOrNull { it.kid("latin")?.getAttribute("typeface")?.ifEmpty { null } }
            val symbolFace = own.firstOrNull()?.kid("sym")?.getAttribute("typeface")?.takeIf { text.any { it in '\uF000'..'\uF0FF' } }
                ?: face?.takeIf { it.isSymbolic() }
            val shown = if (symbolFace != null) symbols(text, symbolFace) else text
            return TextRun(
                text = if (setting("cap") == "all" || setting("cap") == "small") shown.uppercase() else shown,
                size = setting("sz")?.toFloatOrNull()?.let { it / 100 } ?: 18f,
                color = link?.let { palette.color(HYPERLINK) }
                    ?: color(own) ?: color(extra) ?: palette.color(font) ?: color(general) ?: palette.color(TEXT) ?: BLACK,
                font = when {
                    face != null && !face.isSymbolic() -> typeface(face)
                    font?.getAttribute("idx") == "major" -> theme.major
                    else -> theme.minor
                },
                bold = setting("b").isOn(),
                italic = setting("i").isOn(),
                underline = link != null || setting("u").let { it != null && it != "none" },
                strike = setting("strike").let { it != null && it != "noStrike" },
                baseline = setting("baseline")?.percent() ?: 0f,
                highlight = own.firstOrNull()?.kid("highlight")?.let { palette.color(it) },
            )
        }

        private fun typeface(name: String): String? = when {
            name.startsWith("+mj") -> theme.major
            name.startsWith("+mn") -> theme.minor
            else -> name
        }

        // Tablas

        private fun table(element: Element, frame: Frame): Shape.Table {
            val properties = element.kid("tblPr")
            val style = properties?.kid("tableStyleId")?.textContent?.trim()?.let(tableStyles::get)
            val columns = element.kid("tblGrid")?.kids("gridCol").orEmpty().map { it.points("w") ?: 0f }
            val rows = element.kids("tr")
            fun option(name: String) = properties?.getAttribute(name).isOn()
            return Shape.Table(
                frame,
                columns,
                rows.mapIndexed { r, row ->
                    val cells = row.kids("tc")
                    Row(
                        row.points("h") ?: 0f,
                        cells.mapIndexedNotNull { c, cell ->
                            if (cell.getAttribute("hMerge").isOn() || cell.getAttribute("vMerge").isOn()) return@mapIndexedNotNull null
                            val columnSpan = cell.getAttribute("gridSpan").toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val rowSpan = cell.getAttribute("rowSpan").toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val header = option("firstRow") && r == 0
                            val band = r - if (option("firstRow")) 1 else 0
                            // Las partes del estilo que afectan a la celda, la más concreta primero.
                            val parts = listOfNotNull(
                                "firstRow".takeIf { header },
                                "lastRow".takeIf { option("lastRow") && r == rows.lastIndex },
                                "firstCol".takeIf { option("firstCol") && c == 0 },
                                "lastCol".takeIf { option("lastCol") && c == cells.lastIndex },
                                (if (band % 2 == 0) "band1H" else "band2H").takeIf { option("bandRow") && !header },
                                (if (c % 2 == 0) "band1V" else "band2V").takeIf { option("bandCol") && !header },
                                "wholeTbl",
                            ).mapNotNull { style?.kid(it) }
                            tableCell(cell, c, columnSpan, rowSpan, parts, r, rows.size, columns.size)
                        },
                    )
                },
            )
        }

        private fun tableCell(
            cell: Element, column: Int, columnSpan: Int, rowSpan: Int, parts: List<Element>, row: Int, rows: Int, columns: Int,
        ): Cell {
            val properties = cell.kid("tcPr")
            fun side(own: String, outer: String, inner: String, isOuter: Boolean): Line? {
                val direct = properties?.kid(own)
                if (direct != null) return line(listOf(direct), null)
                for (part in parts) {
                    val borders = part.kid("tcStyle")?.kid("tcBdr") ?: continue
                    val whole = part.localName == "wholeTbl"
                    // En las demás partes, sus bordes exteriores son los de la propia fila o columna.
                    val border = borders.kid(if (isOuter || !whole) outer else inner) ?: continue
                    return border.kid("ln")?.let { line(listOf(it), null) } ?: line(emptyList(), border.kid("lnRef"))
                }
                return null
            }
            val fill = properties?.let { fill(it) } ?: parts.firstNotNullOfOrNull { part ->
                part.kid("tcStyle")?.let { s -> s.kid("fill")?.let { fill(it) } ?: s.kid("fillRef")?.let(::styleFill) }
            } ?: Fill.None
            val textStyle = parts.mapNotNull { it.kid("tcTxStyle") }
            val text = cell.kid("txBody")?.let { textBody(it, emptyList(), null, null, textStyle.firstOrNull { s -> palette.color(s) != null }) }
            val bold = textStyle.any { it.getAttribute("b") == "on" }
            fun margin(name: String, normal: Float) = properties.points(name) ?: normal
            return Cell(
                column, columnSpan, rowSpan, fill,
                text?.let { body ->
                    TextBody(
                        paras = if (bold) body.paras.map { it.bold() } else body.paras,
                        insets = listOf(margin("marL", 7.2f), margin("marT", 3.6f), margin("marR", 7.2f), margin("marB", 3.6f)),
                        anchor = properties?.getAttribute("anchor")?.ifEmpty { null } ?: "t",
                        turn = when (properties?.getAttribute("vert")) { "vert270" -> 270; "vert" -> 90; else -> 0 },
                    )
                },
                left = side("lnL", "left", "insideV", column == 0),
                top = side("lnT", "top", "insideH", row == 0),
                right = side("lnR", "right", "insideV", column + columnSpan >= columns),
                bottom = side("lnB", "bottom", "insideH", row + rowSpan >= rows),
                source = cell.kid("txBody")?.let(sources::get),
            )
        }
    }

    // Partes del archivo

    private fun xml(path: String): Element? = zip.getEntry(path)?.let { entry ->
        val document = Xml.parse(zip.getInputStream(entry).use { it.readBytes() })
        document.documentURI = path
        document.documentElement
    }

    /** La parte de la que salió, para encontrar las imágenes a las que hace referencia. */
    private val Element.path: String get() = ownerDocument.documentURI.orEmpty()

    private fun target(owner: String, type: String): String? = related(owner).values.firstOrNull { it.type == type }?.target

    private fun related(owner: String): Map<String, Relationship> = relationships.getOrPut(owner) {
        val folder = owner.substringBeforeLast('/', "")
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        xml("${prefix}_rels/${owner.substringAfterLast('/')}.rels")?.kids("Relationship").orEmpty()
            .filter { it.getAttribute("TargetMode") != "External" }
            .associate {
                it.getAttribute("Id") to
                    Relationship(it.getAttribute("Type").substringAfterLast('/'), resolve(prefix, it.getAttribute("Target")))
            }
    }

    private fun resolve(prefix: String, target: String): String {
        val out = ArrayList<String>()
        (if (target.startsWith("/")) target else prefix + target).split('/').forEach {
            when (it) {
                "", "." -> Unit
                ".." -> out.removeLastOrNull()
                else -> out += it
            }
        }
        return out.joinToString("/")
    }

    private companion object {
        val TEXT: Element = Xml.parse("""<c xmlns:a="a"><a:schemeClr val="tx1"/></c>""").documentElement
        val HYPERLINK: Element = Xml.parse("""<c xmlns:a="a"><a:schemeClr val="hlink"/></c>""").documentElement

        /** Estilo medio 2, énfasis 1: el de las tablas nuevas. Algunos programas lo usan sin incluirlo. */
        val TABLE_STYLE: Element = run {
            fun border(name: String) = """<a:$name><a:ln w="12700"><a:solidFill><a:schemeClr val="lt1"/></a:solidFill></a:ln></a:$name>"""
            fun fill(tint: String) = """<a:fill><a:solidFill><a:schemeClr val="accent1">$tint</a:schemeClr></a:solidFill></a:fill>"""
            val strong = """<a:tcTxStyle b="on"><a:schemeClr val="lt1"/></a:tcTxStyle><a:tcStyle><a:tcBdr/>${fill("")}</a:tcStyle>"""
            val borders = listOf("left", "right", "top", "bottom", "insideH", "insideV").joinToString("") { border(it) }
            Xml.parse(
                """<a:tblStyle xmlns:a="a" styleId="{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}">
                <a:wholeTbl><a:tcTxStyle><a:schemeClr val="dk1"/></a:tcTxStyle><a:tcStyle><a:tcBdr>$borders</a:tcBdr>${fill("<a:tint val=\"20000\"/>")}</a:tcStyle></a:wholeTbl>
                <a:band1H><a:tcStyle><a:tcBdr/>${fill("<a:tint val=\"40000\"/>")}</a:tcStyle></a:band1H>
                <a:band1V><a:tcStyle><a:tcBdr/>${fill("<a:tint val=\"40000\"/>")}</a:tcStyle></a:band1V>
                <a:lastCol>$strong</a:lastCol><a:firstCol>$strong</a:firstCol><a:lastRow>$strong</a:lastRow><a:firstRow>$strong</a:firstRow>
                </a:tblStyle>""",
            ).documentElement
        }
    }
}

private fun TextPara.bold() =
    TextPara(runs.map { it.copy(bold = true) }, align, left, firstLine, before, after, line, bullet, empty)

private fun Element?.latin(): String? = this?.kid("latin")?.getAttribute("typeface")?.ifEmpty { null }

private fun Element.relation(name: String) = getAttributeNS(REL, name).ifEmpty { getAttributeNS(STRICT_REL, name) }

private fun String?.isOn(default: Boolean = false) = if (isNullOrEmpty()) default else this == "1" || this == "true" || this == "on"

private fun String.percent(): Float? =
    if (endsWith("%")) dropLast(1).toFloatOrNull()?.div(100) else toFloatOrNull()?.div(100000)

private fun Element?.points(name: String): Float? = this?.getAttribute(name)?.toFloatOrNull()?.div(EMU)

private fun Element?.degrees(name: String): Float = (this?.getAttribute(name)?.toFloatOrNull() ?: 0f) / 60000

private fun Element.frame(): Frame? {
    val offset = kid("off") ?: return null
    val size = kid("ext") ?: return null
    return Frame(
        offset.points("x") ?: 0f, offset.points("y") ?: 0f, size.points("cx") ?: 0f, size.points("cy") ?: 0f,
        degrees("rot"), getAttribute("flipH").isOn(), getAttribute("flipV").isOn(),
    )
}

/** Lleva una figura de las coordenadas de su grupo a las de [box]. */
private fun Frame.inside(box: Frame, innerX: Float, innerY: Float, scaleX: Float, scaleY: Float): Frame {
    // Si está girada de lado, su ancho sigue la vertical del grupo.
    val sideways = (rotation.mod(180f)) in 45f..135f
    val newWidth = width * if (sideways) scaleY else scaleX
    val newHeight = height * if (sideways) scaleX else scaleY
    var dx = (x + width / 2 - innerX) * scaleX - box.width / 2
    var dy = (y + height / 2 - innerY) * scaleY - box.height / 2
    if (box.flipH) dx = -dx
    if (box.flipV) dy = -dy
    val angle = Math.toRadians(box.rotation.toDouble())
    val centerX = box.x + box.width / 2 + (dx * cos(angle) - dy * sin(angle)).toFloat()
    val centerY = box.y + box.height / 2 + (dx * sin(angle) + dy * cos(angle)).toFloat()
    return Frame(
        centerX - newWidth / 2, centerY - newHeight / 2, newWidth, newHeight,
        box.rotation + if (box.flipH != box.flipV) -rotation else rotation,
        flipH != box.flipH, flipV != box.flipV,
    )
}

/** PowerPoint guarda dos versiones de lo que va en `AlternateContent`, y habría que cambiar las dos. */
private fun Element.isEditable() =
    BoxText.canEdit(this) && generateSequence(parentNode) { it.parentNode }.none { it.localName == "AlternateContent" }

private fun Element.isHidden() =
    kids().firstNotNullOfOrNull { it.kid("cNvPr") }?.getAttribute("hidden").isOn()

private fun Element.placeholder(): Element? = kids().firstNotNullOfOrNull { it.kid("nvPr") }?.kid("ph")

private fun Element.placeholders(): List<Element> =
    kid("cSld")?.kid("spTree")?.kids("sp").orEmpty().filter { it.placeholder() != null }

/** Tipo de hueco, igualando los que comparten formato. */
private fun Element.kind(): String = when (val type = getAttribute("type")) {
    "ctrTitle" -> "title"
    "", "obj", "subTitle", "chart", "tbl", "clipArt", "dgm", "media", "pic" -> "body"
    else -> type
}

private fun mix(a: Int, b: Int): Int = BLACK or (0..2).sumOf { i ->
    val shift = i * 8
    ((a shr shift and 0xFF) + (b shr shift and 0xFF)) / 2 shl shift
}

private fun String.isSymbolic() = startsWith("Wingdings") || this == "Symbol" || this == "Webdings"

/** Las fuentes de símbolos no están en Android: se cambian por su equivalente en Unicode. */
private fun symbols(text: String, font: String?): String {
    if (font?.isSymbolic() != true) return text.map { if (it in '\uF000'..'\uF0FF') '•' else it }.joinToString("")
    return text.map { char ->
        val code = if (char in '\uF000'..'\uF0FF') (char.code and 0xFF).toChar() else char
        when {
            font == "Symbol" -> when (code) { '\u00B7' -> '•'; '\u00AE' -> '→'; '\u00DE' -> '⇒'; else -> code }
            font != "Wingdings" -> if (code.isWhitespace()) code else '▪'
            else -> WINGDINGS[code] ?: if (code.isWhitespace()) code else '•'
        }
    }.joinToString("")
}

private val WINGDINGS = mapOf(
    '\u00A7' to '▪', 'n' to '■', 'q' to '❑', 'o' to '□', 'l' to '●', 'm' to '○', 'u' to '◆', 'v' to '❖', '\u00D8' to '➢',
    '\u00FC' to '✓', '\u00FB' to '✗', '\u00FE' to '☑', '\u00A8' to '□', '\u00E0' to '→', '\u00E8' to '➔', '\u00F0' to '⇨', 'J' to '☺', 'L' to '☹',
    '\u00DF' to '←', '\u00E1' to '↑', '\u00E2' to '↓', '(' to '☎', '*' to '✉',
)

private fun autoNumber(number: Int, type: String): String {
    val value = when {
        type.startsWith("alpha") -> letters(number)
        type.startsWith("roman") -> roman(number)
        else -> number.toString()
    }.let { if ("Lc" in type) it.lowercase() else it }
    return when {
        type.endsWith("ParenBoth") -> "($value)"
        type.endsWith("ParenR") -> "$value)"
        type.endsWith("Period") -> "$value."
        else -> value
    }
}

private fun letters(number: Int) = ('A' + (number - 1).mod(26)).toString().repeat((number - 1).coerceAtLeast(0) / 26 + 1)

private fun roman(number: Int): String {
    var rest = number
    return buildString {
        for ((value, sign) in ROMAN) while (rest >= value) { append(sign); rest -= value }
    }
}

private val ROMAN = listOf(
    1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
)
