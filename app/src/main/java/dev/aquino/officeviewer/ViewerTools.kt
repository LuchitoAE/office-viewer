package dev.aquino.officeviewer

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

private const val MIN_CONTRAST = 4.5f

/** Pellizcar llama a [onZoom] con el factor y el centro del gesto; un solo dedo sigue desplazando. */
@Composable
fun Modifier.pinchZoom(onZoom: (Float, Offset) -> Unit): Modifier {
    val latest by rememberUpdatedState(onZoom)
    return pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } > 1) {
                    val change = event.calculateZoom()
                    if (change != 1f) latest(change, event.calculateCentroid())
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        }
    }
}

fun rgb(value: Int) = Color(0xFF000000.toInt() or value)

/** El color del documento, aclarado u oscurecido lo justo para que se lea sobre [background]. */
fun readable(wanted: Color?, background: Color, normal: Color): Color {
    val plain = when {
        contrast(normal, background) >= MIN_CONTRAST -> normal
        background.luminance() > 0.18f -> Color.Black
        else -> Color.White
    }
    if (wanted == null) return plain
    // Negro o gris ilegible: el color normal. Los demás conservan su tono.
    val channels = listOf(wanted.red, wanted.green, wanted.blue)
    if (channels.max() - channels.min() < 0.1f && contrast(wanted, background) < MIN_CONTRAST) return plain
    return (0..10).map { lerp(wanted, plain, it / 10f) }.first { it == plain || contrast(it, background) >= MIN_CONTRAST }
}

private fun contrast(a: Color, b: Color): Float {
    val light = maxOf(a.luminance(), b.luminance())
    val dark = minOf(a.luminance(), b.luminance())
    return (light + 0.05f) / (dark + 0.05f)
}
