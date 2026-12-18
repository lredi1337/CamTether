package com.camtether.app.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.camtether.app.R
import com.camtether.app.cam.Streamer
import com.camtether.app.net.Remote
import java.util.Locale

/** Экран трансляции: превью, состояние и кнопки. Камера работает, пока экран открыт и приложение на виду. */
@Composable
fun CameraScreen(onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as Activity
    val state by Remote.state.collectAsState()
    val info by Streamer.info.collectAsState()
    val rtt by Remote.rttMs.collectAsState()
    val kbps by Remote.kbps.collectAsState()
    val pcFps by Remote.pcFps.collectAsState()
    var granted by remember { mutableStateOf(ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var dim by rememberSaveable { mutableStateOf(false) }
    var uiRot by remember { mutableStateOf(0) }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (ok) Streamer.start()
    }
    LaunchedEffect(Unit) { if (!granted && !asked) { asked = true; permission.launch(Manifest.permission.CAMERA) } }

    // камера — пока экран открыт и приложение на виду
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val grantedNow by rememberUpdatedState(granted)
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> {
                    granted = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    if (grantedNow) Streamer.start()
                }
                Lifecycle.Event.ON_STOP -> Streamer.stop()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && granted) Streamer.start()
        onDispose { lifecycle.removeObserver(obs); Streamer.stop() }
    }

    // экран не гаснет; ориентация телефона — от датчика (экран приложения всегда портретный)
    DisposableEffect(Unit) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        var last = -1
        val listener = object : OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                // с запасом в 20°, чтобы не дёргалось на границе
                val cur = if (last < 0) -1 else last
                val near = ((o + 45) / 90 % 4) * 90
                if (cur >= 0) {
                    val d = abs180(o - cur)
                    if (d < 45 + 20) return
                }
                last = near
                Streamer.setDeviceOrientation(near)
                uiRot = near
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        onDispose {
            listener.disable()
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // «тёмный экран»: минимальная яркость и чёрный экран, камера продолжает работать
    DisposableEffect(dim) {
        val lp = activity.window.attributes
        lp.screenBrightness = if (dim) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        activity.window.attributes = lp
        onDispose {
            val l = activity.window.attributes
            l.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            activity.window.attributes = l
        }
    }

    // значки поворачиваются вместе с телефоном (как в приложении «Камера»)
    // (90° датчика — телефон повёрнут по часовой: значки крутим против часовой)
    val iconRot = -uiRot.toFloat()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // превью
        if (granted) {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) Streamer.setZoom(Streamer.info.value.zoom * zoom) }
                },
                contentAlignment = Alignment.Center,
            ) {
                AndroidView(
                    factory = { c ->
                        TextureView(c).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { Streamer.setPreview(st) }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { Streamer.setPreview(null); return true }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().aspectRatio(info.previewAspect.coerceIn(0.3f, 3f)),
                )
            }
        }

        // верх: состояние и настройки
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val st = state
            val (dotColor, title) = when {
                st is Remote.State.Connected && info.running -> Ar.Red to "В ЭФИРЕ"
                st is Remote.State.Connected && info.standby -> Ar.Green to "ПАУЗА"
                st is Remote.State.Connected -> Ar.Yellow to "КАМЕРА ЗАПУСКАЕТСЯ"
                else -> Ar.Yellow to "ПЕРЕПОДКЛЮЧЕНИЕ"
            }
            Row(
                Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                Spacer(Modifier.width(7.dp))
                Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                val pc = (st as? Remote.State.Connected)?.pcName ?: (st as? Remote.State.Connecting)?.server?.name
                if (pc != null) Text("  ·  $pc", fontSize = 12.sp, color = Color(0xFFCFCFD6), maxLines = 1)
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onOpenSettings, modifier = Modifier.clip(CircleShape).background(Color(0x99000000))) {
                Icon(Icons.Filled.Settings, "Настройки", tint = Color.White, modifier = Modifier.rotate(iconRot))
            }
        }

        // ошибки и разрешение
        Column(Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!granted) {
                Text("Нужен доступ к камере", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Spacer(Modifier.height(6.dp))
                Text("Без него телефон не сможет передавать видео на компьютер.", color = Ar.Dim, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                Button(onClick = {
                    if (activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) || !asked) {
                        asked = true; permission.launch(Manifest.permission.CAMERA)
                    } else {
                        activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", ctx.packageName, null)))
                    }
                }, colors = ButtonDefaults.buttonColors(containerColor = Ar.Red)) { Text("Разрешить") }
            } else if (info.standby) {
                Column(
                    Modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xCC17181C)).padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Камера на паузе", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("На компьютере её сейчас не открыла ни одна программа. Как только откроете камеру «CamTether» " +
                        "в Zoom, Discord, OBS или браузере — видео включится само.",
                        color = Ar.Dim, textAlign = TextAlign.Center, fontSize = 13.5.sp, lineHeight = 19.sp)
                }
            } else if (info.error != null) {
                Text(info.error ?: "", fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCC2A1A1B)).padding(14.dp))
            } else if (!info.running) {
                CircularProgressIndicator(color = Ar.Red)
            }
        }

        // низ: сведения и кнопки
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(bottom = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (info.running) {
                val parts = mutableListOf("${info.width}×${info.height}")
                parts += if (pcFps >= 0) String.format(Locale.ROOT, "%.0f к/с", pcFps) else "${info.fps} к/с"
                if (kbps > 0) parts += String.format(Locale.ROOT, "%.1f Мбит/с", kbps / 1000f)
                if (info.hot) parts += "перегрев — качество снижено"
                if (rtt >= 0) parts += "пинг $rtt мс"
                if (info.zoom > 1.05f) parts += String.format(Locale.ROOT, "×%.1f", info.zoom)
                Text(parts.joinToString("  ·  "), fontSize = 12.5.sp, color = Color(0xFFDDDDE2),
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 5.dp))
                Spacer(Modifier.height(14.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundButton(R.drawable.ic_switch_cam, "Сменить камеру", enabled = info.cams.size > 1, rot = iconRot) { Streamer.switchCamera() }
                RoundButton(if (info.torch) R.drawable.ic_flash_on else R.drawable.ic_flash_off, "Фонарик",
                    enabled = info.hasTorch, active = info.torch, rot = iconRot) { Streamer.setTorch(!info.torch) }
                RoundButton(R.drawable.ic_moon, "Погасить экран", rot = iconRot) { dim = true }
                RoundButton(R.drawable.ic_power, "Отключиться", tint = Ar.RedHi, rot = iconRot) { Remote.disconnect() }
            }
        }

        if (dim) {
            Box(
                Modifier.fillMaxSize().background(Color.Black).clickable { dim = false },
                contentAlignment = Alignment.Center,
            ) {
                Text("Камера работает.\nКоснитесь экрана, чтобы вернуть изображение.", color = Color(0xFF3A3A40),
                    textAlign = TextAlign.Center, fontSize = 13.sp)
            }
        }
    }
}

private fun abs180(d: Int): Int { val x = ((d % 360) + 360) % 360; return if (x > 180) 360 - x else x }

@Composable
private fun RoundButton(icon: Int, desc: String, enabled: Boolean = true, active: Boolean = false, tint: Color = Color.White,
                        rot: Float = 0f, onClick: () -> Unit) {
    Box(
        Modifier.size(58.dp).clip(CircleShape)
            .background(if (active) Color.White else Color(0x99000000))
            .border(1.dp, Color(0x33FFFFFF), CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), desc, modifier = Modifier.size(26.dp).rotate(rot),
            tint = when { !enabled -> Color(0x55FFFFFF); active -> Color.Black; else -> tint })
    }
}
