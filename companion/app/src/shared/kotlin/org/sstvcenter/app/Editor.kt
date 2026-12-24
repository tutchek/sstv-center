/*
 * The picture to send: its items (Draft), how they are drawn (Renderer) and the drawing area with its tools (Editor).
 * The same Renderer draws the preview and the picture that goes out, so what is seen is what is sent.
 */
package org.sstvcenter.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import org.sstvcenter.core.Melody
import org.sstvcenter.core.Mode
import org.sstvcenter.core.Picture
import org.sstvcenter.core.tr
import kotlin.math.abs
import kotlin.math.min

/** Everything is placed in shares of the picture (0..1), so a change of mode keeps the layout. */
sealed interface Item { fun moved(d: Offset): Item }
data class Pen(val pts: List<Offset>, val color: Color, val width: Float) : Item { override fun moved(d: Offset) = copy(pts = pts.map { it + d }) }
enum class Shape { LINE, BOX, FILLED }
data class Figure(val shape: Shape, val a: Offset, val b: Offset, val color: Color, val width: Float) : Item { override fun moved(d: Offset) = copy(a = a + d, b = b + d) }
/** [at] is the centre; [size] the letters' height. [auto]: put there by a QSO template, which replaces it. */
data class Label(val text: String, val at: Offset, val size: Float, val color: Color, val auto: Boolean = false) : Item { override fun moved(d: Offset) = copy(at = at + d) }
/** Another picture, [w] of the width wide. */
class Inset(val pic: Picture, val image: ImageBitmap, val at: Offset, val w: Float) : Item { override fun moved(d: Offset) = Inset(pic, image, at + d, w) }

/** Lines that sound as a tune, always on top and across the whole picture; [y] is where they start. */
data class Tune(val melody: Melody, val y: Float) : Item { override fun moved(d: Offset) = copy(y = (y + d.y).coerceIn(0f, 1f)) }

enum class Tool(private val text: String) { MOVE("Move"), PEN("Pen"), LINE("Line"), BOX("Box"), FILLED("Filled box"), TEXT("Text"), ERASE("Eraser"); val label get() = tr(text) }
enum class Over(private val text: String) { CQ("CQ call"), ANSWER("Answer"), REPORT("Report"), BYE("73"); val label get() = tr(text) }

/** The picture being prepared; kept while the user looks at other screens. */
class Draft(private val c: Center) {
    var mode by mutableStateOf(Mode.byName(c.settings["tx.mode", "Robot 36"]) ?: Mode.ALL[0]); private set
    var source by mutableStateOf<Picture?>(null)
    var fill by mutableStateOf(true)
    var items by mutableStateOf(listOf<Item>()); private set
    private val past = ArrayDeque<List<Item>>(); private val future = ArrayDeque<List<Item>>()
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set
    var tool by mutableStateOf(Tool.MOVE)
    var color by mutableStateOf(Color.Yellow)
    var width by mutableStateOf(.012f)
    var his by mutableStateOf("")
    var rsv by mutableStateOf("595")
    // for the log; a new station clears them once the last one is logged
    var hisRsv by mutableStateOf("")
    var hisName by mutableStateOf("")
    var hisGrid by mutableStateOf("")
    /** When the contact began. */
    @Volatile var since: Long? = null; private set
    private var answered: Long? = null; private var last: String? = null
    private var over: Over? = null
    fun changeHis(v: String) {
        if (v == his) return
        if (last != null) { last = null; hisRsv = ""; hisName = ""; hisGrid = ""; if (answered == null) rsv = "595" }
        his = v; since = null
    }
    /** The measured report, into the text already in the picture too. */
    fun report(v: String) { rsv = v; over?.let { o -> if ((o == Over.ANSWER || o == Over.REPORT) && items.any { it is Label && it.auto }) template(o) } }
    fun answering(t: Long) { answered = t }
    /** A picture goes out: the contact is on, from the picture answered if there was one. */
    fun sending() { if (his.isNotEmpty() && since == null) { since = answered ?: System.currentTimeMillis(); answered = null } }
    fun logged(call: String) { if (call == his) last = call }
    /** The station that this picture says 73 to. */
    val farewell get() = his.takeIf { over == Over.BYE && it.length >= 3 && items.any { i -> i is Label && i.auto } }

    fun choose(m: Mode) { mode = m; c.settings["tx.mode"] = m.name }
    fun change(l: List<Item>) { past.addLast(items); if (past.size > 50) past.removeFirst(); future.clear(); canUndo = true; canRedo = false; items = l }
    /** While a gesture runs: the step to undo was kept at its start. */
    fun amend(l: List<Item>) { items = l }
    fun undo() { val l = past.removeLastOrNull() ?: return; future.addLast(items); items = l; canUndo = past.isNotEmpty(); canRedo = true }
    fun redo() { val l = future.removeLastOrNull() ?: return; past.addLast(items); items = l; canUndo = true; canRedo = future.isNotEmpty() }

    /** The texts of a contact. Drawings and own texts stay. */
    fun template(t: Over) {
        over = t
        val me = c.call.ifEmpty { "?" }; val you = his.ifEmpty { "?" }; val loc = c.observer?.locator()?.uppercase() ?: ""
        val op = c.op.trim().takeIf { it.isNotEmpty() && (t == Over.CQ || t == Over.ANSWER) }     // said once by each station
        val (top, bottom) = when (t) {
            Over.CQ -> "CQ SSTV" to "DE $me $loc"
            Over.ANSWER -> "$you DE $me" to "RSV $rsv $loc"
            Over.REPORT -> "$you DE $me" to "R R  RSV $rsv"
            Over.BYE -> "$you TNX QSO" to "73 DE $me"
        }
        change(items.filterNot { it is Label && it.auto } + Label(top.trim(), Offset(.5f, .09f), .14f, Color.White, true) + listOfNotNull(op?.let { Label("OP $it", Offset(.5f, .78f), .12f, Color.Yellow, true) }) + Label(bottom.trim(), Offset(.5f, .91f), .12f, Color.Yellow, true))
    }
    fun hide(m: Melody?) = change(items.filterNot { it is Tune } + listOfNotNull(m?.let { Tune(it, .52f) }))
    fun insert(p: Picture) = change(items.filterNot { it is Inset } + Inset(p, c.platform.bitmap(p), Offset(.8f, .32f), .34f))
}

/** Draws the items. All positions are shares of the picture; pixels only come in here. */
class Renderer(private val text: TextMeasurer) {
    private var mode = Mode.ALL[0]
    private fun top(t: Tune, h: Int) = (t.y * h).toInt().coerceIn(0, h - t.melody.lines(mode))
    private fun layout(l: Label, w: Float, h: Float): androidx.compose.ui.text.TextLayoutResult {
        fun m(px: Float) = text.measure(l.text, TextStyle(fontSize = px.sp, fontWeight = FontWeight.Bold), softWrap = false, maxLines = 1, density = Density(1f), layoutDirection = LayoutDirection.Ltr)
        val r = m(l.size * h)
        return if (r.size.width > w * .96f) m(l.size * h * w * .96f / r.size.width) else r
    }
    /** Where the item is, in pixels of a [s] picture. */
    fun bounds(i: Item, s: Size): Rect = when (i) {
        is Pen -> Rect(i.pts.minOf { it.x } * s.width, i.pts.minOf { it.y } * s.height, i.pts.maxOf { it.x } * s.width, i.pts.maxOf { it.y } * s.height)
        is Figure -> Rect(min(i.a.x, i.b.x) * s.width, min(i.a.y, i.b.y) * s.height, maxOf(i.a.x, i.b.x) * s.width, maxOf(i.a.y, i.b.y) * s.height)
        is Label -> layout(i, s.width, s.height).size.let { Rect(Offset(i.at.x * s.width, i.at.y * s.height), 0f).inflate(0f).let { c -> Rect(c.left - it.width / 2f, c.top - it.height / 2f, c.left + it.width / 2f, c.top + it.height / 2f) } }
        is Tune -> top(i, s.height.toInt()).toFloat().let { Rect(0f, it, s.width, it + i.melody.lines(mode)) }
        is Inset -> { val w = i.w * s.width; val h = w * i.pic.height / i.pic.width; Rect(i.at.x * s.width - w / 2, i.at.y * s.height - h / 2, i.at.x * s.width + w / 2, i.at.y * s.height + h / 2) }
    }
    private fun DrawScope.item(i: Item) {
        fun p(o: Offset) = Offset(o.x * size.width, o.y * size.height)
        when (i) {
            is Pen -> { val path = Path(); i.pts.forEachIndexed { n, o -> p(o).let { if (n == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) } }
                if (i.pts.size == 1) drawCircle(i.color, i.width * size.width / 2, p(i.pts[0])) else drawPath(path, i.color, style = Stroke(i.width * size.width, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
            is Figure -> { val r = bounds(i, size)
                if (i.shape == Shape.LINE) drawLine(i.color, p(i.a), p(i.b), i.width * size.width, StrokeCap.Round)
                else drawRect(i.color, r.topLeft, r.size, style = if (i.shape == Shape.FILLED) Fill else Stroke(i.width * size.width)) }
            is Label -> { val l = layout(i, size.width, size.height); val r = bounds(i, size); val dark = i.color.luminance() < .2f
                drawText(l, if (dark) Color.White else Color.Black, r.topLeft, drawStyle = Stroke(l.size.height / 7f, join = StrokeJoin.Round)); drawText(l, i.color, r.topLeft, drawStyle = Fill) }
            is Tune -> { val y = top(i, size.height.toInt()); val x = (size.width * Melody.STRIKE_WIDTH).toInt().toFloat()
                Melody.colours(mode, i.melody.levels(mode)).forEachIndexed { n, (a, b) ->
                    drawRect(Color(a), Offset(0f, (y + n).toFloat()), Size(x, 1f)); drawRect(Color(b), Offset(x, (y + n).toFloat()), Size(size.width - x, 1f)) } }
            is Inset -> { val r = bounds(i, size); drawRect(Color.White, r.topLeft - Offset(2f, 2f), Size(r.width + 4, r.height + 4))
                drawImage(i.image, dstOffset = IntOffset(r.left.toInt(), r.top.toInt()), dstSize = IntSize(r.width.toInt(), r.height.toInt()), filterQuality = FilterQuality.Medium) }
        }
    }
    /** [base] has the size of [mode]. */
    fun render(base: ImageBitmap, items: List<Item>, mode: Mode): ImageBitmap {
        this.mode = mode
        val out = ImageBitmap(base.width, base.height)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(out), Size(base.width.toFloat(), base.height.toFloat())) {
            drawImage(base); items.sortedBy { it is Tune }.forEach { item(it) }
        }
        return out
    }
    /** What to send: the rendered picture and the tones of its melody. */
    fun picture(image: ImageBitmap, items: List<Item>) = image.toPicture().also { p ->
        items.filterIsInstance<Tune>().lastOrNull()?.let { t ->
            val y = top(t, p.height); val l = t.melody.levels(mode)
            p.tones = IntArray(p.height) { l.getOrElse(it - y) { -1 } }
        }
    }
    /** The topmost item at [o] (pixels), fingers being thick. */
    fun hit(items: List<Item>, o: Offset, s: Size): Int = items.indexOfFirst { it is Tune && bounds(it, s).contains(o) }.takeIf { it >= 0 } ?: items.indexOfLast { i ->
        when (i) {
            is Pen -> i.pts.any { abs(it.x * s.width - o.x) < s.width * .04f && abs(it.y * s.height - o.y) < s.width * .04f }
            else -> bounds(i, s).inflate(s.width * .02f).contains(o)
        }
    }
}
fun ImageBitmap.toPicture() = Picture(width, height, IntArray(width * height).also { readPixels(it) })

private val colors = listOf(Color.White, Color.Black, Color.Red, Color(0xFFFF9000), Color.Yellow, Color.Green, Color.Cyan, Color(0xFF3060FF), Color.Magenta)

/** The picture with its tools; [onImage] gets what will be sent. */
@Composable
fun Editor(c: Center, d: Draft, enabled: Boolean, image: ImageBitmap, r: Renderer) {
    var write by remember { mutableStateOf<Offset?>(null) }
    val size = Size(image.width.toFloat(), image.height.toFloat())
    Image(image, null, Modifier.fillMaxWidth().aspectRatio(size.width / size.height).drawWithContent {
        drawContent()
        // the line on the air: light with a dark edge, to show on any picture
        c.txLine?.let { l -> val y = l * this.size.height; val w = 2.dp.toPx()
            drawRect(Color.Black.copy(alpha = .6f), Offset(0f, y - w), Size(this.size.width, 2 * w)); drawRect(Color.White, Offset(0f, y - w / 2), Size(this.size.width, w)) }
    }.pointerInput(enabled, size) {
        if (enabled) awaitEachGesture {
            val down = awaitFirstDown(); down.consume()
            fun at(o: Offset) = Offset((o.x / this.size.width).coerceIn(0f, 1f), (o.y / this.size.height).coerceIn(0f, 1f))
            val start = at(down.position); val before = d.items
            val hit = r.hit(before, Offset(start.x * size.width, start.y * size.height), size)
            when (d.tool) {
                Tool.TEXT -> { write = start; return@awaitEachGesture }
                Tool.ERASE -> { if (hit >= 0) d.change(before.filterIndexed { i, _ -> i != hit }); return@awaitEachGesture }
                Tool.MOVE -> if (hit < 0) return@awaitEachGesture
                Tool.PEN -> d.change(before + Pen(listOf(start), d.color, d.width))
                else -> d.change(before + Figure(Shape.valueOf(d.tool.name), start, start, d.color, d.width))
            }
            var moving = false
            while (true) {
                val e = awaitPointerEvent().changes.first(); val p = at(e.position)
                if (!e.pressed) break
                e.consume()
                when (d.tool) {
                    Tool.MOVE -> if (moving || p != start) before.mapIndexed { i, x -> if (i == hit) x.moved(p - start) else x }.let { if (moving) d.amend(it) else { moving = true; d.change(it) } }
                    Tool.PEN -> (d.items.last() as? Pen)?.let { l -> if (l.pts.last() != p) d.amend(before + l.copy(pts = l.pts + p)) }
                    else -> (d.items.last() as? Figure)?.let { l -> d.amend(before + l.copy(b = p)) }
                }
            }
        }
    }, contentScale = ContentScale.FillBounds)
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Tool.entries.forEach { FilterChip(d.tool == it, { d.tool = it }, { Text(it.label) }, enabled = enabled) }
    }
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        colors.forEach { k -> Box(Modifier.size(36.dp).background(k, CircleShape).border(if (d.color == k) 4.dp else 1.dp, if (d.color == k) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape).clickable(enabled) { d.color = k }) }
        Spacer(Modifier.width(8.dp))
        for ((w, dot) in listOf(.006f to 6, .012f to 12, .03f to 20)) Box(Modifier.size(36.dp).border(if (d.width == w) 3.dp else 1.dp, if (d.width == w) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape).clickable(enabled) { d.width = w }, Alignment.Center) {
            Box(Modifier.size(dot.dp).background(MaterialTheme.colorScheme.onSurface, CircleShape)) }
    }
    Row {
        TextButton({ d.undo() }, enabled = enabled && d.canUndo) { Text(tr("Undo")) }
        TextButton({ d.redo() }, enabled = enabled && d.canRedo) { Text(tr("Redo")) }
        TextButton({ d.change(emptyList()) }, enabled = enabled && d.items.isNotEmpty()) { Text(tr("Clear all")) }
    }
    write?.let { at ->
        var s by remember(at) { mutableStateOf("") }; var big by remember(at) { mutableStateOf(.12f) }
        AlertDialog({ write = null }, title = { Text(tr("Text for the picture")) }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(s, { s = it.take(40) }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for ((n, v) in listOf(tr("Small") to .08f, tr("Medium") to .12f, tr("Large") to .2f)) FilterChip(big == v, { big = v }, { Text(n) }) }
        } }, confirmButton = { Button({ d.change(d.items + Label(s, at, big, d.color)); d.tool = Tool.MOVE; write = null }, enabled = s.isNotBlank()) { Text(tr("Insert")) } },
            dismissButton = { TextButton({ write = null }) { Text(tr("Cancel")) } })
    }
}
