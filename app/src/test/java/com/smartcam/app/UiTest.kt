package com.smartcam.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import com.smartcam.engine.ColorMatch
import com.smartcam.engine.ColorNote
import com.smartcam.engine.Crop
import com.smartcam.engine.Direction
import com.smartcam.engine.Film
import com.smartcam.engine.Guidance
import com.smartcam.engine.Look
import com.smartcam.engine.Lut
import com.smartcam.engine.Phase
import com.smartcam.engine.Principle
import com.smartcam.engine.Print
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Drives the real interface with fixed states. Pictures land in app/build/screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(name: String, state: UiState, actions: Actions = Actions()) {
        compose.setContent { CameraScreen(state, actions) { Scene() } }
        compose.waitForIdle()
        val file = File("build/screens/$name.png").apply { parentFile!!.mkdirs() }
        val view = compose.activity.window.decorView
        val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(picture)) }
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A photo from -Pbackdrop=..., else a plain gradient. */
    @androidx.compose.runtime.Composable private fun Scene() {
        val photo = System.getProperty("backdrop")?.let { BitmapFactory.decodeFile(it) }
            ?: Bitmap.createBitmap(3, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF6A8CA0.toInt()) }
        Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }

    private val move = Guidance(
        Phase.MOVE, "Move left", -0.22f, 0.02f, Direction.LEFT, Crop(0.28f, 0.52f, 0.5f), principle = Principle.LEADING_LINES, score = 78,
    )
    private val look = Look(0.4f, 0.12f, 0.15f, 0f)

    @Test fun move() { show("1_move", UiState(guidance = move, look = look)); compose.onNodeWithText("Move left").assertIsDisplayed() }

    @Test fun arrived() = show("2_arrived", UiState(guidance = move.copy(phase = Phase.ARRIVED, message = "Got it", dx = 0f, dy = 0f, direction = null, target = Crop(0.5f, 0.5f, 0.5f)), look = look))

    @Test fun refine() = show("3_refine", UiState(zoom = 1.8f, guidance = move.copy(phase = Phase.REFINE, message = "A little up and right", dx = 0.05f, dy = -0.05f, direction = Direction.UP_RIGHT, target = Crop(0.55f, 0.45f, 0.88f)), look = look))

    @Test fun rotate() = show("4_rotate", UiState(zoom = 1.8f, guidance = move.copy(phase = Phase.REFINE, message = "Rotate clockwise", dx = 0f, dy = 0f, direction = null, rotate = 5f, target = Crop(0.5f, 0.5f, 0.88f)), look = look))

    @Test fun perfect() = show("5_perfect", UiState(zoom = 2f, guidance = move.copy(phase = Phase.PERFECT, message = "Perfect", dx = 0f, dy = 0f, direction = null, score = 91), look = look))

    @Test @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun landscape() { show("6_landscape", UiState(guidance = move, look = look)); compose.onNodeWithContentDescription("Shutter").assertIsDisplayed() }

    private fun print(film: Film) = Bitmap.createBitmap(Print(1200, 1600, film, "2026.12.29", 2).argb, 1200, 1600, Bitmap.Config.ARGB_8888)

    @Test fun film() = show("8_attic", UiState(film = Film.ATTIC, print = print(Film.ATTIC), guidance = move, look = Look(-0.7f)))

    @Test fun matchingAColour() {
        var real = 0; var saved = 0
        show("9_match", UiState(film = Film.REAL, picking = Picking(0xC05A38, 0xC05A38)), Actions(adjustPick = { real = it }, savePick = { saved++ }))
        // The wheel's right edge is pure red.
        compose.onNodeWithContentDescription("Colour wheel").performTouchInput { click(centerRight - androidx.compose.ui.geometry.Offset(2f, 0f)) }
        assertTrue("%06x".format(real), real shr 16 > 0xA0 && real and 0xFF < 0x10 && (real shr 8 and 0xFF) < 0x10)
        compose.onNodeWithText("Save colour").performClick()
        assertEquals(1, saved)
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun matchingInLandscape() { show("10_match_land", UiState(film = Film.REAL, picking = Picking(0xC05A38, 0xC83060))); compose.onNodeWithText("Save colour").performScrollTo().assertIsDisplayed() }

    @Test fun choosingAFilm() {
        var film: Film? = null
        show("11_real", UiState(film = Film.REAL, match = ColorMatch(listOf(ColorNote(1, 2)))), Actions(chooseFilm = { film = it }))
        compose.onNodeWithText("Tap any colour that looks wrong").assertIsDisplayed()
        compose.onNodeWithText("Silver").performScrollTo().performClick()
        assertEquals(Film.SILVER, film)
    }

    /** The date has to end up bottom right once the viewer has applied the EXIF turn. */
    @Test fun printLandsUprightOnSidewaysPhotos() {
        for (degrees in listOf(0, 90, 180, 270)) for (flipped in listOf(false, true)) {
            val sideways = degrees % 180 != 0
            val print = Bitmap.createBitmap(30, 40, Bitmap.Config.ARGB_8888)
            for (y in 34 until 40) for (x in 24 until 30) print.setPixel(x, y, 0xFFFF0000.toInt())
            val photo = Bitmap.createBitmap(if (sideways) 80 else 60, if (sideways) 60 else 80, Bitmap.Config.ARGB_8888)
            lay(print, photo, degrees, flipped)
            // What a gallery does with EXIF: mirror, then turn clockwise.
            val m = Matrix().apply { if (flipped) postScale(-1f, 1f); postRotate(degrees.toFloat()) }
            val seen = Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, m, false)
            assertEquals("$degrees $flipped", 60, seen.width)
            assertEquals("$degrees $flipped", 0xFFFF0000.toInt(), seen.getPixel(55, 75))
            assertEquals("$degrees $flipped", 0, seen.getPixel(5, 5))
        }
    }

    @Test fun photosDevelopTheSameInStrips() {
        val source = Bitmap.createBitmap(300, 500, Bitmap.Config.ARGB_8888)
        for (y in 0 until 500) for (x in 0 until 300) source.setPixel(x, y, 0xFF000000.toInt() or (x * 60000 + y * 3000 and 0xFFFFFF))
        val a = develop(source, Film.TOY, Lut.of(Film.TOY), 4)
        assertEquals(300, a.width); assertEquals(500, a.height)
        assertTrue(a.sameAs(develop(source, Film.TOY, Lut.of(Film.TOY), 4)))
        // A strip that never got written would still be see-through.
        for (y in 0 until 500 step 7) assertEquals(0xFF, a.getPixel(150, y) ushr 24)
    }

    @Test fun permission() {
        compose.setContent { PermissionScreen(false) {} }
        compose.onNodeWithText("Allow camera").assertIsDisplayed()
    }

    @Test fun choosingAPrincipleAndShooting() {
        var chosen: Principle? = null; var shots = 0
        show("7_resting", UiState(coachOn = true, resting = true, autoLook = false), Actions(choose = { chosen = it }, shoot = { shots++ }))
        compose.onNodeWithText("Negative space").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Shutter").performClick()
        compose.onNodeWithText("Auto look").assertIsOff()
        assertEquals(Principle.NEGATIVE_SPACE, chosen)
        assertEquals(1, shots)
    }

    @Test fun rollIsMeasuredFromTheCurrentScreenOrientation() {
        val g = 9.81f
        assertEquals(0f, LevelSensor.roll(0f, g, 0)!!, 0.01f)
        assertEquals(0f, LevelSensor.roll(g, 0f, 90)!!, 0.01f)
        assertEquals(0f, LevelSensor.roll(-g, 0f, 270)!!, 0.01f)
        // Tipping the top of an upright phone to the right moves gravity's reaction to its left edge.
        assertEquals(10f, LevelSensor.roll(-g * 0.1736f, g * 0.9848f, 0)!!, 0.1f)
        assertNull(LevelSensor.roll(0.5f, 0.5f, 0))
    }
}
