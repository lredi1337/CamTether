package com.camtether.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camtether.app.R
import com.camtether.app.Settings
import com.camtether.app.net.Discovery
import com.camtether.app.net.Remote
import com.camtether.app.net.ServerInfo
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** Список компьютеров: найденные в сети и добавленные вручную. */
@Composable
fun ServersScreen(settings: Settings, autoConnect: Boolean, onConnectStarted: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val state by Remote.state.collectAsState()
    var found by remember { mutableStateOf<List<ServerInfo>>(emptyList()) }
    var manual by remember { mutableStateOf(settings.manualServers) }
    var showAdd by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf(false) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val autoNow by rememberUpdatedState(autoConnect)
    LaunchedEffect(lifecycle) {
        // ищем только пока экран виден: в фоне не шлём широковещательные пакеты и не подключаемся
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val r = Discovery.scan(context, settings.discoveryPort)
                found = r
                scanned = true
                if (autoNow && Remote.state.value is Remote.State.Idle) {
                    // только к компьютеру, к которому уже подключались (по id — переживает смену IP)
                    val lastId = settings.lastServerId
                    val last = settings.lastServerKey
                    val target = r.firstOrNull { !lastId.isNullOrEmpty() && it.id == lastId } ?: r.firstOrNull { it.key == last }
                    if (target != null) { onConnectStarted(); Remote.connect(settings, target, user = false) }
                }
                delay(1500)
            }
        }
    }

    val all = found + manual.filter { m -> found.none { it.key == m.key || (m.id.isNotEmpty() && it.id == m.id) } }

    Column(Modifier.fillMaxSize().background(Ar.Bg).systemBarsPadding().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(buildTitle(), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text("камера телефона как веб-камера для ПК", color = Ar.Dim, fontSize = 13.sp)
            }
            IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "Настройки", tint = Ar.Dim) }
        }

        // состояние подключения
        when (val st = state) {
            is Remote.State.Connecting -> StatusCard(true, "Подключаемся к ${st.server.name}…", st.server.key)
            is Remote.State.Pending -> PendingCard(st)
            is Remote.State.Failed -> StatusCard(false, st.message, "Нажмите на компьютер в списке, чтобы попробовать снова.")
            else -> {}
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Компьютеры", Modifier.weight(1f))
            if (!scanned || all.isEmpty()) CircularProgressIndicator(Modifier.size(14.dp), color = Ar.Dim, strokeWidth = 2.dp)
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(all, key = { it.key }) { s ->
                ServerRow(s, busy = (state as? Remote.State.Connecting)?.server?.key == s.key,
                    onClick = { onConnectStarted(); Remote.connect(settings, s) },
                    onRemove = if (s.source == ServerInfo.Source.Manual) ({ settings.removeManual(s.key); manual = settings.manualServers }) else null)
            }
            if (all.isEmpty()) item {
                ArCard {
                    Text("Ищем компьютер…", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "1. Запустите CamTether.exe на компьютере.\n" +
                            "2. Телефон и компьютер должны быть в одной сети Wi-Fi (или телефон раздаёт интернет по USB).\n" +
                            "3. Самый быстрый способ — в программе на ПК нажмите «QR-код для телефона» и наведите на него камеру.",
                        color = Ar.Dim, fontSize = 13.5.sp, lineHeight = 20.sp,
                    )
                }
            }
        }

        Button(
            onClick = { showAdd = true },
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp).height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Ar.Card2, contentColor = Ar.Text),
        ) {
            Icon(Icons.Filled.Add, null, modifier = Modifier.size(20.dp))
            Text("Добавить по IP-адресу", modifier = Modifier.padding(start = 8.dp))
        }
    }

    if (showAdd) AddServerDialog(settings.port, onDismiss = { showAdd = false }) { host, port ->
        val s = ServerInfo(host, host, port, source = ServerInfo.Source.Manual)
        settings.addManual(s)
        manual = settings.manualServers
        showAdd = false
        onConnectStarted()
        Remote.connect(settings, s)
    }
}

private fun buildTitle() = androidx.compose.ui.text.buildAnnotatedString {
    append("Cam")
    pushStyle(androidx.compose.ui.text.SpanStyle(color = Ar.RedHi))
    append("Tether")
    pop()
}

/** Первое подключение: код сверяют на обоих экранах, как при сопряжении Bluetooth. */
@Composable
private fun PendingCard(st: Remote.State.Pending) {
    Spacer(Modifier.height(12.dp))
    ArCard {
        Text("Код сверки", color = Ar.Dim, fontSize = 13.sp)
        Text(st.code, fontSize = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                !st.phoneOk && st.pcOk -> "Компьютер разрешил подключение. Если на его экране был такой же код — нажмите «Код совпадает». " +
                    "Если другой — отмените: соединение подменено."
                !st.phoneOk -> "На экране ${st.server.name} появилось окно с кодом. Если код такой же — нажмите «Код совпадает» " +
                    "здесь и «Разрешить» на компьютере. Если другой — отмените: соединение подменено."
                !st.pcOk -> "Теперь нажмите «Разрешить» в окне на компьютере."
                else -> "Подключаемся…"
            },
            color = Ar.Dim, fontSize = 13.sp, lineHeight = 18.sp,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!st.phoneOk) Button(
                onClick = { Remote.confirmCode() }, shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Ar.Red, contentColor = androidx.compose.ui.graphics.Color.White),
            ) { Text("Код совпадает") }
            else CircularProgressIndicator(Modifier.size(20.dp), color = Ar.Red, strokeWidth = 2.5.dp)
            TextButton(onClick = { Remote.disconnect() }) { Text("Отмена", color = Ar.Dim) }
        }
    }
}

@Composable
private fun StatusCard(progress: Boolean, title: String, sub: String) {
    Spacer(Modifier.height(12.dp))
    ArCard(color = if (progress) Ar.Card else Ar.RedSoft, border = if (progress) Ar.Line else Ar.RedDeep) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (progress) CircularProgressIndicator(Modifier.size(20.dp), color = Ar.Red, strokeWidth = 2.5.dp)
            Column(Modifier.padding(start = if (progress) 14.dp else 0.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(sub, color = Ar.Dim, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun ServerRow(s: ServerInfo, busy: Boolean, onClick: () -> Unit, onRemove: (() -> Unit)?) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(Ar.Card).border(1.dp, Ar.Line, shape).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBadge(if (s.source == ServerInfo.Source.Tether) R.drawable.ic_cable else R.drawable.ic_pc, Ar.RedHi)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(s.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.key, color = Ar.Dim, fontSize = 12.5.sp)
                when (s.source) {
                    ServerInfo.Source.Tether -> { Spacer(Modifier.size(8.dp)); Chip("USB-модем", Ar.Green) }
                    ServerInfo.Source.Manual -> { Spacer(Modifier.size(8.dp)); Chip("вручную", Ar.Dim) }
                    else -> {}
                }
            }
        }
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Ar.Red, strokeWidth = 2.5.dp)
        else if (onRemove != null) IconButton(onClick = onRemove) { Icon(Icons.Filled.Close, "Удалить", tint = Ar.Dim) }
        else Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(Ar.Green))
    }
}

@Composable
private fun AddServerDialog(defaultPort: Int, onDismiss: () -> Unit, onAdd: (String, Int) -> Unit) {
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(defaultPort.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ar.Card,
        title = { Text("Компьютер по адресу") },
        text = {
            Column {
                Text("IP-адрес и порт видны в программе на ПК, в левой панели.", color = Ar.Dim, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(host, { host = it.trim() }, label = { Text("IP-адрес") }, singleLine = true,
                    placeholder = { Text("192.168.1.5") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Порт") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
        },
        confirmButton = {
            val parsed = parseHostPort(host, port.toIntOrNull())
            TextButton(enabled = parsed != null, onClick = { parsed?.let { onAdd(it.first, it.second) } }) { Text("Подключиться") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/** «192.168.1.5», «192.168.1.5:59120», «[fe80::1]:59120», «fe80::1», «http://…» → адрес и порт; null — ошибка. */
internal fun parseHostPort(input: String, defaultPort: Int?): Pair<String, Int>? {
    var t = input.trim().substringAfter("://").trimEnd('/')
    if (t.isEmpty()) return null
    var p: Int? = null
    if (t.startsWith("[")) {               // [IPv6]:порт
        val end = t.indexOf(']')
        if (end < 0) return null
        val rest = t.substring(end + 1)
        if (rest.startsWith(":")) p = rest.substring(1).toIntOrNull() ?: return null
        t = t.substring(1, end)
    } else if (t.count { it == ':' } == 1) { // IPv4/имя:порт
        p = t.substringAfter(':').toIntOrNull() ?: return null
        t = t.substringBefore(':')
    }
    val port = p ?: defaultPort ?: return null
    if (t.isEmpty() || port !in 1..65535 || t.any { it.isWhitespace() || it == '/' }) return null
    return t to port
}
