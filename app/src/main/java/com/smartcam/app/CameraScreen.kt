package com.smartcam.app

import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smartcam.engine.Film
import com.smartcam.engine.Guidance
import com.smartcam.engine.Phase
import com.smartcam.engine.Principle
import com.smartcam.engine.Rgb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.atan2

internal val Ink = Color(0xFF0E0F11)
internal val Raised = Color(0xFF24262A)
internal val Paper = Color(0xFFF4F2EC)
internal val Muted = Color(0xFFA9ABB0)
internal val Accent = Color(0xFFFFC53D)
private val Good = Color(0xFF4ADE80)

class Actions(
    val choose: (Principle) -> Unit = {},
    val chooseFilm: (Film) -> Unit = {},
    val toggleDate: () -> Unit = {},
    val adjustPick: (Int) -> Unit = {},
    val savePick: () -> Unit = {},
    val cancelPick: () -> Unit = {},
    val undoMatch: () -> Unit = {},
    val resetMatch: () -> Unit = {},
    val shoot: () -> Unit = {},
    val flip: () -> Unit = {},
    val nextShot: () -> Unit = {},
    val toggleCoach: () -> Unit = {},
    val toggleLook: () -> Unit = {},
    val toggleAutoShutter: () -> Unit = {},
    val toggleFlash: () -> Unit = {},
    val dismissError: () -> Unit = {},
    val openPhoto: (Uri) -> Unit = {},
)

/** The whole camera interface. [preview] fills the viewfinder, so tests can put a photo there. */
@Composable
fun CameraScreen(state: UiState, actions: Actions, preview: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink).safeDrawingPadding()) {
        if (maxHeight >= maxWidth) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { Toggles(state, actions) }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Viewfinder(state, actions, Modifier.aspectRatio(3f / 4f), preview)
                }
                if (state.picking != null) {
                    MatchPanel(state.picking, actions, Modifier.fillMaxWidth().padding(16.dp))
                    return@Column
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { Films(state, actions) }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { Principles(state, actions) }
                Row(
                    Modifier.fillMaxWidth().padding(start = 32.dp, end = 32.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
                ) { LastPhoto(state, actions); Shutter(state, actions); Flip(actions) }
            }
        } else {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.fillMaxHeight().width(136.dp).verticalScroll(rememberScrollState()).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) { Toggles(state, actions, Modifier.fillMaxWidth()) }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Viewfinder(state, actions, Modifier.aspectRatio(4f / 3f), preview)
                }
                if (state.picking != null) {
                    MatchPanel(state.picking, actions, Modifier.fillMaxHeight().width(280.dp).verticalScroll(rememberScrollState()).padding(12.dp))
                    return@Row
                }
                // One list at a time: two would leave no room for the picture.
                var films by rememberSaveable { mutableStateOf(true) }
                Column(Modifier.fillMaxHeight().width(156.dp).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.coachOn && !state.front) Row(Modifier.fillMaxWidth()) {
                        Tab("Camera", films, Modifier.weight(1f)) { films = true }
                        Tab("Coach", !films, Modifier.weight(1f)) { films = false }
                    } else films = true
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (films) Films(state, actions, Modifier.fillMaxWidth()) else Principles(state, actions, Modifier.fillMaxWidth())
                    }
                }
                Column(
                    Modifier.fillMaxHeight().padding(horizontal = 12.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally,
                ) { Flip(actions); Shutter(state, actions); LastPhoto(state, actions) }
            }
        }
    }
}

@Composable
private fun Toggles(state: UiState, actions: Actions, modifier: Modifier = Modifier) {
    // The coach reads the rear camera only; a selfie has nothing to walk towards.
    if (!state.front) Toggle("Coach", state.coachOn, actions.toggleCoach, modifier)
    if (state.film == Film.REAL && state.match.notes.isNotEmpty()) {
        Chip("Undo last colour", modifier, actions.undoMatch)
        Chip("Forget all colours", modifier, actions.resetMatch)
    }
    if (state.film.vintage) Toggle("Date", state.dateStamp, actions.toggleDate, modifier)
    if (state.film != Film.REAL) Toggle("Auto look", state.autoLook, actions.toggleLook, modifier)
    if (!state.front) Toggle("Auto shutter", state.autoShutter, actions.toggleAutoShutter, modifier)
    Toggle("Flash", state.flash, actions.toggleFlash, modifier)
}

@Composable
private fun Toggle(label: String, on: Boolean, flip: () -> Unit, modifier: Modifier) {
    Row(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(if (on) Raised else Color.Transparent)
            .toggleable(on, role = Role.Switch) { flip() }.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).then(if (on) Modifier.background(Accent) else Modifier.border(1.dp, Muted, CircleShape)))
        Spacer(Modifier.width(8.dp))
        Text(label, color = if (on) Paper else Muted, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun Chip(label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, Muted, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Paper, fontSize = 14.sp, maxLines = 1) }
}

@Composable
private fun Tab(label: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).selectable(on, role = Role.Tab, onClick = onClick), contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) Accent else Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
}

/** The cameras to shoot with, each with a dot of sky, leaf and skin as that camera sees them. */
@Composable
private fun Films(state: UiState, actions: Actions, modifier: Modifier = Modifier) {
    for (f in Film.entries) {
        val on = f == state.film
        val shades = remember(f) {
            listOf(Rgb(0.45f, 0.65f, 0.90f), Rgb(0.45f, 0.58f, 0.20f), Rgb(0.88f, 0.62f, 0.48f)).map { f.develop(it).let { c -> Color(c.r, c.g, c.b) } }
        }
        Row(
            modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (on) Accent else Raised)
                .selectable(on, role = Role.RadioButton) { actions.chooseFilm(f) }.padding(start = 10.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Canvas(Modifier.size(28.dp)) { shades.forEachIndexed { i, c -> drawArc(c, -90f + i * 120f, 120f, true) } }
            Spacer(Modifier.width(8.dp))
            Text(f.label, color = if (on) Ink else Paper, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

@Composable
private fun Principles(state: UiState, actions: Actions, modifier: Modifier = Modifier) {
    if (state.front || !state.coachOn) return
    for (p in Principle.entries) {
        val on = p == state.principle
        Box(
            modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (on) Accent else Raised)
                .selectable(on, role = Role.RadioButton) { actions.choose(p) }.padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) { Text(p.label, color = if (on) Ink else Paper, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
    }
}

@Composable
private fun Shutter(state: UiState, actions: Actions) {
    val ready = state.guidance?.phase == Phase.PERFECT
    Box(
        Modifier.size(76.dp).border(4.dp, if (ready) Good else Paper, CircleShape).padding(9.dp).clip(CircleShape)
            .background(if (state.saving) Muted else if (ready) Good else Paper)
            .clickable(enabled = !state.saving, role = Role.Button, onClickLabel = "Take photo", onClick = actions.shoot)
            .semantics { contentDescription = "Shutter" },
    )
}

@Composable
private fun Flip(actions: Actions) {
    Box(
        Modifier.size(52.dp).clip(CircleShape).background(Raised).clickable(role = Role.Button, onClick = actions.flip),
        contentAlignment = Alignment.Center,
    ) { Image(painterResource(R.drawable.ic_flip), "Switch camera", Modifier.size(24.dp)) }
}

@Composable
private fun LastPhoto(state: UiState, actions: Actions) {
    val resolver = LocalContext.current.contentResolver
    val thumb by produceState<ImageBitmap?>(null, state.lastPhoto) {
        value = state.lastPhoto?.let { uri ->
            withContext(Dispatchers.IO) { runCatching { resolver.loadThumbnail(uri, Size(160, 160), null).asImageBitmap() }.getOrNull() }
        }
    }
    Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(Raised)) {
        val shown = thumb
        val uri = state.lastPhoto
        if (shown != null && uri != null) {
            Image(shown, "Open last photo", Modifier.fillMaxSize().clickable { actions.openPhoto(uri) }, contentScale = ContentScale.Crop)
        }
    }
}

@Composable
private fun Viewfinder(state: UiState, actions: Actions, modifier: Modifier, preview: @Composable () -> Unit) {
    val g = state.guidance
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(g?.phase) {
        if (g?.phase == Phase.ARRIVED || g?.phase == Phase.PERFECT) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
    }
    Box(modifier.clip(RoundedCornerShape(16.dp)).clipToBounds().background(Color.Black)) {
        preview()
        state.print?.let { p -> Image(remember(p) { p.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
        if (g != null) GuideOverlay(g)
        Column(
            Modifier.align(Alignment.TopCenter).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (g != null) Message(g)
            if (state.film == Film.REAL && state.picking == null && g?.phase != Phase.PERFECT) {
                Pill("Tap any colour that looks wrong", Color(0xB3000000), Paper)
            }
            if (state.resting) Pill("Saved. Scan for the next shot", Accent, Ink, Modifier.clickable(role = Role.Button, onClick = actions.nextShot))
        }
        state.error?.let {
            Pill(it, Paper, Ink, Modifier.align(Alignment.Center).padding(24.dp).clickable(onClickLabel = "Dismiss", onClick = actions.dismissError))
        }
        // Old cameras print the date in the right corner, so everything keeps left of it.
        val spread = if (state.film.vintage) Arrangement.spacedBy(8.dp) else Arrangement.SpaceBetween
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp), horizontalArrangement = spread) {
            Pill(String.format(Locale.US, "%.1fx", state.zoom), Color(0xB3000000), Paper)
            if (state.autoLook && state.film != Film.REAL) {
                val l = state.look
                fun signed(v: Float) = String.format(Locale.US, "%+.1f", v)
                fun percent(v: Float) = String.format(Locale.US, "%+d%%", Math.round((Math.pow(2.0, v.toDouble()) - 1) * 100))
                val colour = if (state.film == Film.STANDARD) "   Contrast ${percent(l.contrast)}   Colour ${percent(l.saturation)}" else ""
                Pill("EV ${signed(l.ev)}$colour", Color(0xB3000000), Paper)
            }
        }
    }
}

@Composable
private fun Pill(text: String, fill: Color, ink: Color, modifier: Modifier = Modifier) {
    Text(
        text, modifier.clip(RoundedCornerShape(20.dp)).background(fill).padding(horizontal = 14.dp, vertical = 8.dp),
        color = ink, fontSize = 13.sp, textAlign = TextAlign.Center,
    )
}

@Composable
private fun Message(g: Guidance) {
    val good = g.phase == Phase.PERFECT || g.phase == Phase.ARRIVED
    Column(
        Modifier.clip(RoundedCornerShape(20.dp)).background(if (good) Good else Color(0xCC000000)).padding(horizontal = 18.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val ink = if (good) Ink else Paper
        Text(g.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        val detail = listOfNotNull(g.principle.label, g.score?.let { "score $it" }).joinToString("  ·  ")
        Text(detail, color = if (good) Ink else Muted, fontSize = 13.sp)
    }
}

/** The arrow that turns into a check mark, and the frame to bring to the centre. */
@Composable
private fun GuideOverlay(g: Guidance) {
    val done = g.phase == Phase.ARRIVED || g.phase == Phase.PERFECT
    val check by animateFloatAsState(if (done) 1f else 0f, label = "check")
    Canvas(Modifier.fillMaxSize()) {
        val target = g.target
        if (target != null && (g.phase == Phase.MOVE || g.phase == Phase.ARRIVED || g.phase == Phase.REFINE)) {
            brackets(target.left * size.width, target.top * size.height, target.size * size.width, target.size * size.height, if (done) Good else Accent)
            if (!done) {
                val from = center; val to = Offset(target.cx * size.width, target.cy * size.height)
                drawCircle(Accent, 7.dp.toPx(), to)
                drawLine(Accent.copy(alpha = 0.6f), from, to, 2.dp.toPx())
            }
        }
        val rotating = g.rotate != 0f && g.direction == null
        if (g.direction == null && !done && check == 0f && !rotating) return@Canvas
        val r = 42.dp.toPx()
        drawCircle(if (done) Good else Color(0xB3000000), r, center)
        if (!done) drawCircle(Accent, r, center, style = Stroke(3.dp.toPx()))
        val pen = Stroke(7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        translate(center.x, center.y) {
            val u = r / 42f
            if (check > 0f) {
                // The tick draws itself from its short end.
                val a = Offset(-17f, 1f) * u; val b = Offset(-5f, 13f) * u; val c = Offset(18f, -13f) * u
                val tick = Path().apply {
                    moveTo(a.x, a.y)
                    val t1 = (check / 0.35f).coerceAtMost(1f); val t2 = ((check - 0.35f) / 0.65f).coerceIn(0f, 1f)
                    lineTo(a.x + (b.x - a.x) * t1, a.y + (b.y - a.y) * t1)
                    if (t2 > 0) lineTo(b.x + (c.x - b.x) * t2, b.y + (c.y - b.y) * t2)
                }
                if (done) drawPath(tick, Ink, style = pen)
            } else if (g.direction != null) {
                val angle = Math.toDegrees(atan2(g.dy * size.height, g.dx * size.width).toDouble()).toFloat()
                rotate(angle, Offset.Zero) {
                    val arrow = Path().apply {
                        moveTo(-19f * u, 0f); lineTo(19f * u, 0f)
                        moveTo(5f * u, -14f * u); lineTo(19f * u, 0f); lineTo(5f * u, 14f * u)
                    }
                    drawPath(arrow, Accent, style = pen)
                }
            } else if (rotating) {
                val way = if (g.rotate > 0) 1f else -1f
                val arc = Path().apply {
                    addArc(androidx.compose.ui.geometry.Rect(Offset.Zero, 18f * u), -90f - way * 110f, way * 220f)
                }
                drawPath(arc, Accent, style = pen)
                // Arrowhead at the end of the arc, along its tangent.
                rotate(way * 110f, Offset.Zero) {
                    val head = Path().apply {
                        moveTo(-way * 8f * u, -27f * u); lineTo(way * 2f * u, -18f * u); lineTo(-way * 8f * u, -9f * u)
                    }
                    drawPath(head, Accent, style = pen)
                }
            }
        }
    }
}

private fun DrawScope.brackets(x: Float, y: Float, w: Float, h: Float, color: Color) {
    val arm = 26.dp.toPx().coerceAtMost(w / 4)
    val path = Path().apply {
        moveTo(x, y + arm); lineTo(x, y); lineTo(x + arm, y)
        moveTo(x + w - arm, y); lineTo(x + w, y); lineTo(x + w, y + arm)
        moveTo(x + w, y + h - arm); lineTo(x + w, y + h); lineTo(x + w - arm, y + h)
        moveTo(x + arm, y + h); lineTo(x, y + h); lineTo(x, y + h - arm)
    }
    drawPath(path, Color(0x66000000), style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(path, color, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
fun PermissionScreen(refused: Boolean, ask: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Ink).safeDrawingPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("SmartCam needs your camera", color = Paper, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(
            "It looks at the scene to guide you to a better photo. Everything runs on this phone, and nothing is uploaded.",
            Modifier.padding(vertical = 20.dp), color = Muted, fontSize = 16.sp, textAlign = TextAlign.Center,
        )
        Box(
            Modifier.heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp)).background(Accent)
                .clickable(role = Role.Button, onClick = ask).padding(horizontal = 28.dp),
            contentAlignment = Alignment.Center,
        ) { Text(if (refused) "Open settings" else "Allow camera", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
    }
}
