package com.smartcam.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartcam.engine.Film

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is dark whatever the system theme, so the bars need light icons.
        val dark = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(dark, dark)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { App() }
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    fun granted() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(granted()) }
    var refused by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; refused = !it }
    // The user may come back from system settings having allowed it there.
    LifecycleStartEffect(Unit) { allowed = granted(); onStopOrDispose { } }
    if (allowed) Camera() else PermissionScreen(refused) {
        if (refused) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        else ask.launch(Manifest.permission.CAMERA)
    }
}

@Composable
private fun Camera(model: CameraViewModel = viewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember {
        PreviewView(context).apply {
            // A TextureView, unlike a SurfaceView, respects rounded corners and things drawn over it.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    LaunchedEffect(state.front, state.plainPreview, view) { model.bind(owner, view.surfaceProvider, context.display.rotation) }
    LifecycleStartEffect(model) { model.startSensors(); onStopOrDispose { model.stopSensors() } }
    DisposableEffect(context) {
        val displays = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(id: Int) { model.setRotation(context.display.rotation) }
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
        }
        displays.registerDisplayListener(listener, null)
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    val actions = remember(model) {
        Actions(
            choose = { model.choose(it) }, chooseFilm = { model.choose(it) }, toggleDate = model::toggleDate,
            adjustPick = model::adjustPick, savePick = model::savePick, cancelPick = model::cancelPick,
            undoMatch = model::undoMatch, resetMatch = model::resetMatch, shoot = model::shoot, flip = model::flip, nextShot = model::nextShot,
            toggleCoach = model::toggleCoach, toggleLook = model::toggleLook, toggleAutoShutter = model::toggleAutoShutter,
            toggleFlash = { model.toggleFlash() }, dismissError = { model.dismissError() },
            openPhoto = { context.startActivity(Intent(Intent.ACTION_VIEW, it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) },
        )
    }
    CameraScreen(state, actions) {
        AndroidView(
            factory = { view },
            modifier = Modifier.fillMaxSize()
                .pointerInput(Unit) { 
                    detectTapGestures {
                        if (model.state.value.film == Film.REAL) model.pick(it.x / size.width, it.y / size.height)
                        else model.focus(view.meteringPointFactory.createPoint(it.x, it.y))
                    }
                 }
                .pointerInput(Unit) { detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) model.pinch(zoom) } },
        )
    }
}
