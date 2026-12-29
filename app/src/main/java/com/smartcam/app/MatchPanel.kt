package com.smartcam.app

import android.graphics.Color.HSVToColor
import android.graphics.Color.colorToHSV
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private fun opaque(rgb: Int) = Color(rgb or (0xFF shl 24))

/** Asks what a tapped colour is in real life, on a colour wheel. The viewfinder follows along live. */
@Composable
fun MatchPanel(picking: Picking, actions: Actions, modifier: Modifier = Modifier) {
    // Hue and saturation live here, because a colour turned down to black forgets both.
    var hsv by remember(picking.seen) { mutableStateOf(FloatArray(3).also { colorToHSV(picking.real or (0xFF shl 24), it) }) }
    fun set(next: FloatArray) { hsv = next; actions.adjustPick(HSVToColor(next) and 0xFFFFFF) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("What colour is it in real life?", color = Paper, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Wheel(hsv, Modifier.size(150.dp)) { h, s -> set(floatArrayOf(h, s, hsv[2])) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Swatch("Camera", opaque(picking.seen))
                Swatch("Real life", opaque(picking.real))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Brightness", color = Muted, fontSize = 14.sp)
            Slider(
                hsv[2], { set(floatArrayOf(hsv[0], hsv[1], it)) }, Modifier.weight(1f).semantics { contentDescription = "Brightness" },
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Raised),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Action("Cancel", Raised, Paper, Modifier.weight(1f), actions.cancelPick)
            Action("Save colour", Accent, Ink, Modifier.weight(1f), actions.savePick)
        }
    }
}

@Composable
private fun Action(label: String, fill: Color, ink: Color, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(fill).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun Swatch(label: String, color: Color) {
    Text(label, color = Muted, fontSize = 13.sp)
    Box(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(10.dp)).background(color).border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(10.dp)))
}

@Composable
private fun Wheel(hsv: FloatArray, modifier: Modifier, onPick: (hue: Float, saturation: Float) -> Unit) {
    val pick by rememberUpdatedState(onPick)
    val hues = remember { List(13) { Color(HSVToColor(floatArrayOf(it * 30f % 360f, 1f, 1f))) } }
    Canvas(
        modifier.semantics { contentDescription = "Colour wheel" }.pointerInput(Unit) {
            fun at(p: Offset) {
                val x = p.x - size.width / 2f; val y = p.y - size.height / 2f
                val degrees = Math.toDegrees(atan2(y, x).toDouble()).toFloat()
                pick((degrees + 360f) % 360f, (hypot(x, y) / (size.width / 2f)).coerceAtMost(1f))
            }
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume(); at(down.position)
                drag(down.id) { it.consume(); at(it.position) }
            }
        }
    ) {
        val r = size.minDimension / 2
        drawCircle(Brush.sweepGradient(hues, center), r)
        drawCircle(Brush.radialGradient(listOf(Color.White, Color(0x00FFFFFF)), center, r), r)
        drawCircle(Color.Black.copy(alpha = (1 - hsv[2]) * 0.8f), r)
        val a = Math.toRadians(hsv[0].toDouble()).toFloat()
        val dot = center + Offset(cos(a), sin(a)) * (r * hsv[1])
        drawCircle(Color(HSVToColor(hsv)), 11.dp.toPx(), dot)
        drawCircle(Color.Black.copy(alpha = 0.5f), 13.dp.toPx(), dot, style = Stroke(1.5.dp.toPx()))
        drawCircle(Color.White, 11.dp.toPx(), dot, style = Stroke(3.dp.toPx()))
    }
}
