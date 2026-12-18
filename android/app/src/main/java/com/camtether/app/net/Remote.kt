package com.camtether.app.net

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import com.camtether.app.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Соединение с компьютером. Одно на всё приложение.
 * Всё идёт по одному TCP-соединению: команды — JSON, видео — кадры H.264, порезанные на части.
 * Если сеть не успевает, кадры отбрасываются до следующего ключевого (его просим у кодировщика).
 */
object Remote {

    sealed interface State {
        data object Idle : State
        data class Connecting(val server: ServerInfo, val attempt: Int = 0) : State
        /**
         * Первое подключение: code — код сверки, тот же должен быть в окне на ПК, иначе соединение подменено.
         * Как при сопряжении Bluetooth, код подтверждают на обоих устройствах: phoneOk — нажато «Код совпадает»
         * на телефоне, pcOk — компьютер уже разрешил. Видео не уходит, пока нет обоих.
         */
        data class Pending(val server: ServerInfo, val code: String, val phoneOk: Boolean = false, val pcOk: Boolean = false) : State
        data class Connected(val server: ServerInfo, val pcName: String) : State
        /** retryable = false: компьютер сам отказал/отключил — без автоповтора. */
        data class Failed(val server: ServerInfo, val message: String, val retryable: Boolean = true) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private val _rtt = MutableStateFlow(-1)
    val rttMs: StateFlow<Int> = _rtt
    /** Сколько кадров в секунду доходит до ПК (по его ответам на пинг), -1 — неизвестно. */
    private val _pcFps = MutableStateFlow(-1f)
    val pcFps: StateFlow<Float> = _pcFps
    /** Отправлено видео, кбит/с (за последнюю секунду). */
    private val _kbps = MutableStateFlow(0)
    val kbps: StateFlow<Int> = _kbps

    /** ПК просит включить (true) или поставить на паузу (false) камеру: её никто не смотрит. Поток io. */
    @Volatile var onDemand: ((Boolean) -> Unit)? = null
    /** Последнее решение ПК в этом соединении; новое соединение начинается с «снимать». */
    @Volatile var demand = true
        private set
    /** Сеть не успевает: 1 — очередь растёт, 2 — пришлось выбросить кадры. Сбрасывается при чтении. */
    private val congestion = AtomicInteger(0)
    fun takeCongestion(): Int = congestion.getAndSet(0)

    /** Команды от ПК для камеры: "cam" (facing), "torch" (on). Вызывается в потоке io. */
    @Volatile var onCommand: ((JSONObject) -> Unit)? = null
    /** ПК (или очередь) просит ключевой кадр. Вызывается в потоке io. */
    @Volatile var onKeyframeNeeded: (() -> Unit)? = null

    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "CamTether-io").apply { priority = Thread.MAX_PRIORITY } }

    // всё ниже меняется только в потоке io
    private var gen = 0
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var lastRx = 0L
    private var pinger: ScheduledFuture<*>? = null
    private var userClosed = false
    private var attemptNow = 0
    private lateinit var settings: Settings
    private lateinit var app: Context

    // видео: очередь кадров в потоке io; если она растёт — сеть не успевает
    private val queuedFrames = AtomicInteger(0)
    private val queuedBytes = AtomicLong(0)
    @Volatile private var waitKey = true     // отбрасывать кадры до ключевого
    private var frameNo = 0
    private var sentBytes = 0L
    private var sentWindowStart = 0L
    /** Последнее описание трансляции (JSON stream) — отправляется при подключении и при изменениях. */
    @Volatile private var streamInfo: JSONObject? = null

    // рукопожатие и шифрование (PROTOCOL.md, раздел 2)
    private var ecdh: EcdhKey? = null
    private var nc: ByteArray? = null
    private var helloBytes: ByteArray? = null
    private var tx: FrameCipher? = null
    @Volatile private var rx: FrameCipher? = null // читает поток чтения
    private var sas = ""
    private var authMode = ""
    /** Вход по токену не прошёл — следующая попытка как новое устройство (с подтверждением на ПК). */
    private var skipToken = false
    /**
     * Подключение начал сам пользователь (нажал на компьютер, отсканировал QR). Только тогда можно
     * сопрягаться заново (режим new). Автоподключение и переподключение — только по токену: иначе чужой
     * «компьютер» с тем же адресом получил бы видео, ни о чём не спрашивая.
     */
    private var userInitiated = false
    private var phoneConfirmed = false
    /** welcome уже пришёл, но код на телефоне ещё не подтверждён. */
    private var heldWelcome: JSONObject? = null
    private var heldServer: ServerInfo? = null

    val isConnected get() = _state.value is State.Connected

    /** user — подключение начал пользователь (нажатие, QR); false — автоподключение к знакомому ПК. */
    fun connect(settings: Settings, server: ServerInfo, user: Boolean = true) {
        this.settings = settings
        this.app = settings.context
        io.execute {
            closeLocked()
            userClosed = false
            skipToken = false
            userInitiated = user
            open(server, 0)
        }
    }

    /** Пользователь сверил код: такой же, как на экране компьютера. */
    fun confirmCode() {
        io.execute {
            val st = _state.value as? State.Pending ?: return@execute
            phoneConfirmed = true
            val w = heldWelcome
            val srv = heldServer
            if (w != null && srv != null) finishWelcome(srv, w)
            else _state.value = st.copy(phoneOk = true)
        }
    }

    fun disconnect() {
        io.execute {
            userClosed = true
            sendJsonLocked(JSONObject().put("t", "bye"))
            closeLocked()
            _state.value = State.Idle
        }
    }

    /** Переподключиться к последнему серверу, если связь пропала (например, после возврата в приложение). */
    fun reconnectIfLost() {
        val st = _state.value
        val server = when (st) { is State.Failed -> if (st.retryable) st.server else null; else -> null } ?: return
        if (::settings.isInitialized) connect(settings, server, user = false)
    }

    // ───────── видео ─────────

    /** Описание трансляции изменилось (размер, поворот, камера, фонарик…). */
    fun setStream(info: JSONObject) {
        streamInfo = info
        io.execute { if (tx != null && isConnected) sendJsonLocked(info) }
    }

    /**
     * Готовый кадр H.264 (Annex B; ключевой — вместе с SPS/PPS). Вызывается из потока кодировщика.
     * Пока нет соединения или сеть не успевает — кадр отбрасывается и до ключевого кадра ничего не идёт.
     */
    fun sendVideo(au: ByteArray, key: Boolean, ptsUs: Long) {
        if (!isConnected) { waitKey = true; return }
        if (waitKey && !key) return
        // Очередь считает и кадр, который сейчас уходит в сокет. Буфер сокета маленький (см. open), поэтому
        // отставание видно сразу: 3 кадра (~0,1 с) — сеть не успевает, просим кодировщик сбавить битрейт;
        // 8 кадров (~0,25 с) — выбрасываем до ключевого кадра, чтобы задержка не копилась.
        val q = queuedFrames.get()
        if (q >= 8 || queuedBytes.get() > 2_000_000) {
            congestion.set(2)
            if (!waitKey) { waitKey = true; io.execute { onKeyframeNeeded?.invoke() } }
            return
        }
        if (q >= 3) congestion.compareAndSet(0, 1)
        waitKey = false
        queuedFrames.incrementAndGet()
        queuedBytes.addAndGet(au.size.toLong())
        io.execute {
            try {
                if (tx != null && out != null) sendAuLocked(au, key, ptsUs)
            } finally {
                queuedFrames.decrementAndGet()
                queuedBytes.addAndGet(-au.size.toLong())
            }
        }
    }

    private val chunkHead = ByteArray(Proto.VIDEO_HEADER)

    private fun sendAuLocked(au: ByteArray, key: Boolean, ptsUs: Long) {
        val c = tx ?: return
        val o = out ?: return
        val n = frameNo++
        var off = 0
        try {
            while (off < au.size || off == 0) {
                val len = minOf(Proto.VIDEO_CHUNK, au.size - off)
                var flags = if (key) Proto.VIDEO_KEY else 0
                if (off == 0) flags = flags or Proto.VIDEO_FIRST
                if (off + len >= au.size) flags = flags or Proto.VIDEO_LAST
                val h = chunkHead
                h[0] = (n ushr 24).toByte(); h[1] = (n ushr 16).toByte(); h[2] = (n ushr 8).toByte(); h[3] = n.toByte()
                h[4] = flags.toByte()
                for (i in 0 until 8) h[5 + i] = (ptsUs ushr (56 - 8 * i)).toByte()
                o.write(c.seal(Proto.FRAME_VIDEO, au, off, len, h))
                off += len
                if (len == 0) break
            }
            o.flush()
        } catch (_: Exception) {
            val g = gen; io.execute { if (gen == g) socket?.close() }
            return
        }
        sentBytes += au.size
        val now = SystemClock.elapsedRealtime()
        if (now - sentWindowStart >= 1000) {
            _kbps.value = if (sentWindowStart == 0L) 0 else (sentBytes * 8 / (now - sentWindowStart)).toInt()
            sentWindowStart = now; sentBytes = 0
        }
    }

    private fun battery(): Int = try {
        (app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (_: Exception) { -1 }

    // ───────── соединение (поток io) ─────────

    private fun open(server: ServerInfo, attempt: Int) {
        val my = ++gen
        attemptNow = attempt
        _state.value = State.Connecting(server, attempt)
        _rtt.value = -1
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(server.host, server.port), 3000)
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            failOrRetry(my, server, attempt, "Компьютер не отвечает (${server.host}:${server.port}). Запущен ли CamTether на ПК и в одной ли вы сети?")
            return
        }
        socket = s
        out = s.getOutputStream()
        // небольшой буфер отправки: иначе Android накапливает в ядре секунды видео и задержка растёт незаметно
        try { s.sendBufferSize = 160 * 1024 } catch (_: Exception) {}
        lastRx = SystemClock.elapsedRealtime()
        waitKey = true
        if (!demand) { demand = true; onDemand?.invoke(true) }
        val input = DataInputStream(BufferedInputStream(s.getInputStream(), 16384))
        Thread({ readLoop(my, server, input) }, "CamTether-read").start()

        // hello несёт только обязательство на ключ ECDH; токен и ключ из QR по сети не идут никогда
        val key = EcdhKey()
        val nonce = Handshake.random(Handshake.NONCE_LEN)
        ecdh = key; nc = nonce
        val hello = JSONObject()
            .put("t", "hello").put("proto", Proto.VERSION).put("app", "CamTether-Android").put("ver", com.camtether.app.BuildConfig.VERSION_NAME)
            .put("device", deviceName()).put("id", settings.deviceId)
            .put("commit", Proto.b64(Handshake.commit(key.public, nonce)))
            .toString().toByteArray(Charsets.UTF_8)
        helloBytes = hello
        sendFrameLocked(Proto.FRAME_JSON, hello)

        pinger = io.scheduleWithFixedDelay({
            if (gen != my) return@scheduleWithFixedDelay
            if (SystemClock.elapsedRealtime() - lastRx > 5000) { connectionLost(my, server, "нет ответа от компьютера"); return@scheduleWithFixedDelay }
            if (tx == null) return@scheduleWithFixedDelay // до рукопожатия пингов нет
            val ts = SystemClock.elapsedRealtime()
            val ping = JSONObject().put("t", "ping").put("ts", ts).put("rtt", _rtt.value)
            battery().takeIf { it in 0..100 }?.let { ping.put("bat", it) }
            sendJsonLocked(ping)
        }, 1000, 1000, TimeUnit.MILLISECONDS)
    }

    private fun readLoop(my: Int, server: ServerInfo, input: DataInputStream) {
        val buf = ByteArray(65536)
        var reason = "соединение закрыто"
        var sealedSeen = false
        try {
            while (true) {
                val kind = input.readUnsignedByte()
                val len = input.readUnsignedShort()
                input.readFully(buf, 0, len)
                val data: ByteArray
                if (kind == Proto.FRAME_SEALED) {
                    val head = byteArrayOf(kind.toByte(), (len shr 8).toByte(), len.toByte())
                    val opened = rx?.open(head, buf, len) ?: throw java.io.IOException("кадр не прошёл проверку подлинности")
                    sealedSeen = true
                    if (opened.first != Proto.FRAME_JSON) continue
                    data = opened.second
                } else {
                    // открытые кадры — только до первого зашифрованного (challenge, error)
                    if (sealedSeen) throw java.io.IOException("незашифрованный кадр")
                    if (kind != Proto.FRAME_JSON) continue
                    data = buf.copyOf(len)
                }
                val msg = try { JSONObject(String(data, Charsets.UTF_8)) } catch (_: Exception) { continue }
                io.execute { if (gen == my) onMessage(my, server, msg, data) }
            }
        } catch (e: Exception) {
            reason = e.message ?: reason
        }
        io.execute { if (gen == my) connectionLost(my, server, reason) }
    }

    private fun onMessage(my: Int, server: ServerInfo, m: JSONObject, raw: ByteArray) {
        lastRx = SystemClock.elapsedRealtime()
        val t = m.optString("t")
        // до рукопожатия принимаем только challenge и error; всё остальное — лишь зашифрованным
        if (tx == null && t != "challenge" && t != "error") return
        when (t) {
            "challenge" -> onChallenge(my, server, m, raw)
            "pending" -> _state.value = State.Pending(server, sas, phoneOk = phoneConfirmed)
            "welcome" -> {
                skipToken = false
                // новое устройство: пока код не подтверждён и на телефоне, видео не отправляем
                if (authMode == Handshake.MODE_NEW && !phoneConfirmed) {
                    heldWelcome = m; heldServer = server
                    _state.value = State.Pending(server, sas, phoneOk = false, pcOk = true)
                    return
                }
                finishWelcome(server, m)
            }
            "demand" -> { demand = m.optBoolean("on", true); onDemand?.invoke(demand) }
            "pong" -> {
                val ts = m.optLong("ts")
                _rtt.value = (SystemClock.elapsedRealtime() - ts).toInt().coerceAtLeast(0)
                if (m.has("fps")) _pcFps.value = m.optDouble("fps", -1.0).toFloat()
            }
            "keyframe" -> { waitKey = true; onKeyframeNeeded?.invoke() }
            "cam", "torch" -> onCommand?.invoke(m)
            "error" -> {
                val code = m.optString("code")
                // токен не подошёл (устройство забыто на ПК или ключ сменён) — один раз пробуем как новое устройство
                if (code == "auth" && authMode == Handshake.MODE_TOKEN && !skipToken && userInitiated) {
                    skipToken = true
                    closeLocked()
                    open(server, attemptNow)
                    return
                }
                val msg = when (code) {
                    "auth" -> when (authMode) {
                        Handshake.MODE_PAIR -> "QR-код устарел. Откройте QR-код на компьютере заново и отсканируйте его."
                        Handshake.MODE_TOKEN -> "Компьютер не узнал этот телефон: это другой компьютер, или телефон «забыли» в программе на ПК."
                        else -> "Не удалось установить защищённое соединение с компьютером."
                    }
                    "denied" -> "Компьютер не разрешил подключение."
                    "kicked" -> "Отключено на компьютере."
                    "proto" -> "Версии приложения и программы на ПК не совпадают. Обновите обе."
                    else -> m.optString("msg", "Ошибка")
                }
                userClosed = true
                closeLocked()
                _state.value = State.Failed(server, msg, retryable = false)
            }
        }
    }

    /**
     * Ответ сервера на hello: его ключ ECDH и nonce. Раскрываем свой ключ и доказываем знание секрета —
     * токена этого компьютера (по его id), ключа из QR или ничего (новое устройство: сверка кода на экранах).
     * Сразу после auth всё идёт зашифрованным.
     */

    private fun finishWelcome(server: ServerInfo, m: JSONObject) {
        heldWelcome = null; heldServer = null
        val serverId = m.optString("id")
        val token = m.optString("token")
        if (token.isNotEmpty() && serverId.isNotEmpty()) settings.setToken(serverId, token)
        settings.lastServerKey = server.key
        if (serverId.isNotEmpty()) settings.lastServerId = serverId
        settings.updateManual(server.key, m.optString("name", server.name), serverId)
        val pcName = m.optString("name", server.name)
        _state.value = State.Connected(server.copy(name = pcName, id = serverId, pairKey = null), pcName)
        // описание трансляции и сразу ключевой кадр — без него ПК не начнёт показывать
        streamInfo?.let { sendJsonLocked(it) }
        waitKey = true
        onKeyframeNeeded?.invoke()
    }

    private fun onChallenge(my: Int, server: ServerInfo, m: JSONObject, raw: ByteArray) {
        val key = ecdh ?: return
        val nonce = nc ?: return
        val hello = helloBytes ?: return
        ecdh = null
        val serverId = m.optString("id")
        val epkS = Proto.fromB64(m.optString("epk"), Handshake.PUB_LEN)
        if (m.optInt("proto") != Proto.VERSION || serverId.isEmpty() || epkS == null) {
            closeLocked()
            _state.value = State.Failed(server, "Компьютер ответил непонятно. Обновите CamTether на ПК.")
            return
        }
        val token = if (skipToken) null else settings.token(serverId)
        // ключ из QR-кода — только для адреса в локальной сети (вторая линия защиты после MainActivity)
        val pairKey = server.pairKey?.takeIf { m.optBoolean("pair") && LocalNet.isLocalIpv4(server.host) }
        if (token == null && pairKey == null && !userInitiated) {
            // автоподключение, а этот компьютер нас не знает: сопрягаться без спроса не будем
            userClosed = true
            closeLocked()
            _state.value = State.Failed(server, "Компьютер не узнал этот телефон: это другой компьютер, или телефон «забыли» в программе на ПК.", retryable = false)
            return
        }
        val (mode, psk) = when {
            token != null -> Handshake.MODE_TOKEN to token
            pairKey != null -> Handshake.MODE_PAIR to pairKey
            else -> Handshake.MODE_NEW to null
        }
        val keys = try {
            Handshake.derive(key.agree(epkS), mode, psk, Handshake.transcript(hello, raw, key.public, nonce))
        } catch (_: Exception) {
            closeLocked()
            _state.value = State.Failed(server, "Не удалось установить защищённое соединение с компьютером.")
            return
        }
        authMode = mode
        sas = keys.sas
        rx = FrameCipher(keys.s2c) // до отправки auth: ответ сервера уже будет зашифрован
        sendJsonLocked(JSONObject().put("t", "auth").put("mode", mode)
            .put("epk", Proto.b64(key.public)).put("nc", Proto.b64(nonce)).put("proof", Proto.b64(keys.proof)))
        tx = FrameCipher(keys.c2s)
    }

    private fun connectionLost(my: Int, server: ServerInfo, reason: String) {
        if (gen != my) return
        val st = _state.value
        val wasConnected = st is State.Connected
        // переподключаемся к актуальным данным (имя и id из welcome)
        val target = if (st is State.Connected) st.server else server.copy(pairKey = null)
        closeLocked() // меняет gen, поэтому дальше передаём уже новый
        if (userClosed) return
        userInitiated = false // переподключение — только по токену
        if (wasConnected) open(target, 1)
        else failOrRetry(gen, server, attemptNow, "Связь прервалась: $reason")
    }

    /** Автоповтор: после обрыва — до 4 попыток с паузой. */
    private fun failOrRetry(my: Int, server: ServerInfo, attempt: Int, msg: String) {
        if (gen != my) return
        if (attempt in 1..3 && !userClosed) {
            _state.value = State.Connecting(server, attempt)
            io.schedule({ if (gen == my && !userClosed) open(server, attempt + 1) }, 1000L * attempt, TimeUnit.MILLISECONDS)
        } else _state.value = State.Failed(server, msg)
    }

    private fun sendJsonLocked(o: JSONObject) {
        val b = o.toString().toByteArray(Charsets.UTF_8)
        sendFrameLocked(Proto.FRAME_JSON, b)
    }

    /** После рукопожатия кадр уходит зашифрованным (kind=3), до него — как есть (только hello и auth). */
    private fun sendFrameLocked(kind: Int, data: ByteArray) {
        val o = out ?: return
        if (data.size > 65535 - 17) return
        val c = tx
        val f = if (c != null) c.seal(kind, data) else ByteArray(3 + data.size).also {
            it[0] = kind.toByte(); it[1] = (data.size shr 8).toByte(); it[2] = data.size.toByte()
            System.arraycopy(data, 0, it, 3, data.size)
        }
        try { o.write(f); o.flush() } catch (_: Exception) { val g = gen; io.execute { if (gen == g) socket?.close() } }
    }

    private fun closeLocked() {
        gen++
        pinger?.cancel(false); pinger = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null; out = null
        ecdh = null; nc = null; helloBytes = null; tx = null; rx = null
        heldWelcome = null; heldServer = null; phoneConfirmed = false
        waitKey = true
        _rtt.value = -1
        _pcFps.value = -1f
        _kbps.value = 0
        sentWindowStart = 0; sentBytes = 0
    }

    private fun deviceName(): String {
        val m = Build.MODEL ?: "Android"
        val b = Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "${b.replaceFirstChar { it.uppercase() }} $m"
    }
}
