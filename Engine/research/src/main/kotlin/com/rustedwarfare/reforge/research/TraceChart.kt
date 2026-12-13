package com.rustedwarfare.reforge.research

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import org.hjson.JsonObject

private val ink = Color(0x14283B)
private val muted = Color(0x435E70)
private val colors = listOf(Color(0x12669C), Color(0xD04916))
private val alert = Color(0x882B95)

private class Projection(points: List<PlotPoint>, flip: Boolean) {
    private val xs = points.map { it.x }.ifEmpty { listOf(0.0) }
    private val ys = points.map { it.y }.ifEmpty { listOf(0.0) }
    val cx = (xs.min() + xs.max()) / 2
    val cy = (ys.min() + ys.max()) / 2
    val scale = minOf(680 / maxOf(1.0, xs.max() - xs.min()), 400 / maxOf(1.0, ys.max() - ys.min()))
    val dy = if (flip) -scale else scale
    val grid = 10.0.pow(floor(log10(85 / scale))).let { base ->
        listOf(1, 2, 5, 10).first { it * base * scale >= 85 } * base
    }
    fun x(value: Double) = (460 + (value - cx) * scale).roundToInt()
    fun y(value: Double) = (347 + (value - cy) * dy).roundToInt()
    fun ticks(center: Double, extent: Int): List<Double> {
        val start = ceil((center - extent / scale) / grid).toInt()
        val end = floor((center + extent / scale) / grid).toInt()
        return (start..end).map { it * grid }
    }
}

/** A shared linear projection for both paths. Pixel origin and factors are saved in the index. */
internal class TraceChart(private val sides: List<PlotSide>, private val flip: Boolean, private val output: Path) {
    fun draw(name: String, window: IntRange, focus: Int?, field: String? = null): JsonObject {
        val image = BufferedImage(1160, 704, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        val lines = sides.map { side -> side.track.points.filter { it.step in window } }
        val view = Projection(lines.flatten(), flip)
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(0xF3F6F9)
            g.fillRect(0, 0, image.width, image.height)
            val title = when (name) {
                "frame" -> "First global frame difference"
                "position" -> "First observed position difference"
                "stall" -> "First stall"
                else -> "Path comparison"
            }
            g.label("$title    /    ${sides.first().track.unit}", 36, 48, 25, ink, true)
            val axis = if (flip) "up" else "down"
            val seed = sides.first().input["effective"].asObject()["seed"]
            g.label("HOST     ${sides.first().input["run"].asString()}     /     seed $seed     /     steps ${window.first} - ${window.last}" +
                "     /     world units     /     +X right, +Y $axis", 38, 79, 16)
            g.axes(view)
            if (lines.all { it.isEmpty() }) g.label("No observations in window", 350, 350, 17)
            for ((i, points) in lines.withIndex()) {
                g.layer(i, points, view)
                g.legend(i, points, window)
            }
            if (focus != null) {
                for (line in lines) line.firstOrNull { it.step == focus }?.let { point ->
                    val x = view.x(point.x)
                    val y = view.y(point.y)
                    for ((width, tint) in listOf(5f to Color.WHITE, 2f to ink)) {
                        g.stroke = BasicStroke(width)
                        g.color = tint
                        g.drawLine(x - 11, y, x + 11, y)
                        g.drawLine(x, y - 11, x, y + 11)
                    }
                }
            }
            if (field != null) g.label(field, 865, 588, 15, ink)
            g.label("Square start    /    Dot end", 865, 490, 16)
            g.label("Ring     stalled unit-step", 865, 522, 16, alert, true)
            if (focus != null) g.label("Cross    step $focus", 865, 554, 16, ink, true)
            val gaps = sides.any { it.track.missingSteps.isNotEmpty() || it.track.absent.isNotEmpty() }
            g.label(if (gaps) "Gaps   /   compare only shared steps" else "Continuous observations",
                38, 662, 16, if (gaps) alert else muted, true)
            g.label("Grid    ${number(view.grid)} world units     /     both axes at equal scale", 535, 662, 16)
        } finally {
            g.dispose()
        }
        check(ImageIO.write(image, "png", output.resolve("$name.png").toFile()))
        return JsonObject().add("file", "$name.png").add("start", window.first).add("end", window.last)
            .add("focus", InputCodec.value(focus)).add("centerX", view.cx).add("centerY", view.cy)
            .add("pixelX", 460).add("pixelY", 347).add("pxPerX", view.scale).add("pxPerY", view.dy)
    }

    private fun Graphics2D.axes(view: Projection) {
        color = Color.WHITE
        fillRect(88, 117, 744, 460)
        for (tick in view.ticks(view.cx, 360)) {
            val x = view.x(tick)
            color = Color(0xDBE5EB)
            drawLine(x, 117, x, 577)
            label(number(tick), x - 12, 605, 14)
        }
        for (tick in view.ticks(view.cy, 224)) {
            val y = view.y(tick)
            color = Color(0xDBE5EB)
            drawLine(88, y, 832, y)
            label(number(tick), 20, y + 5, 14)
        }
    }

    private fun Graphics2D.layer(i: Int, points: List<PlotPoint>, view: Projection) {
        val path = Path2D.Double()
        for ((n, point) in points.withIndex()) {
            val x = view.x(point.x)
            val y = view.y(point.y)
            val start = n == 0 || point.breakBefore
            val end = n == points.lastIndex || points[n + 1].breakBefore
            if (start) path.moveTo(x.toDouble(), y.toDouble()) else path.lineTo(x.toDouble(), y.toDouble())
            color = colors[i]
            val size = if (i == 0) 8 else 5
            if (start) fillRect(x - size, y - size, size * 2, size * 2)
            if (end) fillOval(x - size, y - size, size * 2, size * 2)
        }
        color = colors[i]
        stroke = if (i == 0) BasicStroke(6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            else BasicStroke(3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(8f, 7f), 0f)
        draw(path)
        stroke = BasicStroke(2f)
        for (point in points) {
            val x = view.x(point.x)
            val y = view.y(point.y)
            if (point.stalled) {
                color = Color(136, 43, 149, 155)
                drawOval(x - 10, y - 10, 20, 20)
            }
        }
    }

    private fun Graphics2D.legend(i: Int, points: List<PlotPoint>, window: IntRange) {
        val side = sides[i]
        val y = 143 + 166 * i
        val style = if (i == 0) "A   Solid" else "B   Dashed"
        label("$style    ${side.label}", 865, y, 18, colors[i], true)
        label("Samples  ${points.size}     Missing  ${window.count() - points.size}", 865, y + 30, 15)
        label("Stalled  ${points.count { it.stalled }} unit-steps", 865, y + 55, 15)
        val command = side.track.commands.firstOrNull()?.get("id") ?: "none recorded"
        label("First cmd   $command", 865, y + 80, 14)
        label("Source   ${side.source.take(16)}", 865, y + 105, 14)
    }

    private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')

    private fun Graphics2D.label(value: String, x: Int, y: Int, size: Int, tint: Color = muted, bold: Boolean = false) {
        color = tint
        font = Font("SansSerif", if (bold) Font.BOLD else Font.PLAIN, size)
        var text = value
        while (text.isNotEmpty() && fontMetrics.stringWidth(text) > 1132 - x) text = text.dropLast(1)
        drawString(if (text.length < value.length) text.dropLast(2) + "..." else text, x, y)
    }
}
