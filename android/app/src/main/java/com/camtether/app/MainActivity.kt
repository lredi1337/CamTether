package com.camtether.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.camtether.app.cam.Streamer
import com.camtether.app.net.LocalNet
import com.camtether.app.net.Proto
import com.camtether.app.net.Remote
import com.camtether.app.net.ServerInfo
import com.camtether.app.ui.CamTetherTheme
import com.camtether.app.ui.CameraScreen
import com.camtether.app.ui.ServersScreen
import com.camtether.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private lateinit var settings: Settings
    /** Автоподключение к последнему ПК — один раз за запуск и только пока пользователь сам ничего не выбрал. */
    private val auto = mutableStateOf(true)
    /** Ссылка camtether://, которую нужно подтвердить. */
    private val pendingLink = mutableStateOf<ServerInfo?>(null)
    /** Ссылка camtether:// на адрес вне локальной сети — отклонена (здесь адрес для сообщения). */
    private val rejectedLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // приложение всегда тёмное — значки строки состояния светлые и в светлой теме телефона
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        settings = Settings(this)
        Streamer.init(settings)
        auto.value = savedInstanceState?.getBoolean("auto") ?: true
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) handleIntent(intent)

        setContent {
            CamTetherTheme {
                val state by Remote.state.collectAsState()
                var showSettings by rememberSaveable { mutableStateOf(false) }
                var autoConnect by auto
                val link by pendingLink
                val onCam = state is Remote.State.Connected || (state as? Remote.State.Connecting)?.attempt?.let { it > 0 } == true

                BackHandler(enabled = showSettings) { showSettings = false }

                when {
                    showSettings -> SettingsScreen(settings, onBack = { showSettings = false; Streamer.reconfigure() })
                    onCam -> CameraScreen(onOpenSettings = { showSettings = true })
                    else -> ServersScreen(
                        settings, autoConnect = autoConnect,
                        onConnectStarted = { autoConnect = false },
                        onOpenSettings = { showSettings = true },
                    )
                }

                link?.let { l ->
                    AlertDialog(
                        onDismissRequest = { pendingLink.value = null },
                        title = { Text("Подключиться к компьютеру?") },
                        text = {
                            Text(
                                "${l.host}:${l.port}\n\nПодключайтесь, только если сейчас сами отсканировали QR-код в программе " +
                                    "CamTether на своём компьютере: этот компьютер будет видеть изображение с камеры.",
                            )
                        },
                        confirmButton = { TextButton(onClick = { pendingLink.value = null; connectLink(l) }) { Text("Подключиться") } },
                        dismissButton = { TextButton(onClick = { pendingLink.value = null }) { Text("Отмена") } },
                    )
                }
                rejectedLink.value?.let { host ->
                    AlertDialog(
                        onDismissRequest = { rejectedLink.value = null },
                        title = { Text("Ссылка не открыта") },
                        text = {
                            Text(
                                "$host — не адрес в локальной сети. CamTether подключается только к компьютерам в вашей сети " +
                                    "Wi-Fi или по USB-модему. Отсканируйте QR-код в программе CamTether на своём компьютере.",
                            )
                        },
                        confirmButton = { TextButton(onClick = { rejectedLink.value = null }) { Text("OK") } },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("auto", auto.value)
    }

    override fun onResume() {
        super.onResume()
        Remote.reconnectIfLost()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** camtether://host:port?k=ключ — из QR-кода программы на ПК. */
    private fun handleIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "camtether") return
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return
        val port = if (uri.port in 1..65535) uri.port else Proto.DEFAULT_PORT
        val key = uri.getQueryParameter("k")?.takeIf { it.isNotBlank() }
        auto.value = false
        // Ссылку может открыть любой сайт, сообщение или чужой QR-код, а ключ k в ней знает тот, кто её сделал:
        // сам по себе он сервер не подтверждает. Поэтому — только адреса локальной сети и всегда с вопросом.
        if (!LocalNet.isLocalIpv4(host)) { pendingLink.value = null; rejectedLink.value = host; return }
        rejectedLink.value = null
        pendingLink.value = ServerInfo(host, host, port, source = ServerInfo.Source.Manual, pairKey = key)
    }

    private fun connectLink(s: ServerInfo) {
        settings.addManual(s.copy(pairKey = null))
        Remote.connect(settings, s)
    }
}
