package com.camtether.app.net

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Протокол CamTether v1 (см. protocol/PROTOCOL.md). */
object Proto {
    const val VERSION = 1
    const val TAG_LEN = 16

    const val FRAME_JSON = 1
    /** Зашифрованный кадр: внутри — kind 1 (JSON) или 4 (часть видеокадра). */
    const val FRAME_SEALED = 3
    const val FRAME_VIDEO = 4

    /** Заголовок части видеокадра: frameNo u32, flags u8, ptsUs u64. */
    const val VIDEO_HEADER = 13
    const val VIDEO_KEY = 1
    const val VIDEO_FIRST = 2
    const val VIDEO_LAST = 4
    /** Данных в одной части: кадр ≤ 65535 байт = 1 (kind) + 13 (заголовок) + данные + 16 (тег). */
    const val VIDEO_CHUNK = 65535 - 1 - VIDEO_HEADER - TAG_LEN

    const val DEFAULT_PORT = 59130
    const val DEFAULT_DISCOVERY_PORT = 59131
    const val DISCOVER_REQUEST = "CAMTETHER_DISCOVER 1"

    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun fromB64(s: String?, len: Int): ByteArray? =
        try { s?.let { Base64.getDecoder().decode(it) }?.takeIf { it.size == len } } catch (_: IllegalArgumentException) { null }
}

/** Ключи одной сессии: proof — доказательство знания секрета, sas — код сверки для первого сопряжения. */
class SessionKeys(val c2s: ByteArray, val s2c: ByteArray, val proof: ByteArray, val sas: String)

/** Рукопожатие: ECDH P-256 + HKDF-SHA256. Токен и ключ из QR по сети не передаются. */
object Handshake {
    const val NONCE_LEN = 32
    const val PUB_LEN = 65
    const val MODE_TOKEN = "token"
    const val MODE_PAIR = "pair"
    const val MODE_NEW = "new"

    private val rnd = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    fun commit(epk: ByteArray, nc: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { update(epk); digest(nc) }

    fun transcript(hello: ByteArray, challenge: ByteArray, epk: ByteArray, nc: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ByteBuffer.allocate(4).putInt(hello.size).array()); md.update(hello)
        md.update(ByteBuffer.allocate(4).putInt(challenge.size).array()); md.update(challenge)
        md.update(epk)
        return md.digest(nc)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** HKDF: extract(salt = хеш рукопожатия, ikm = dh ‖ psk), expand(info = "CamTether v1 <mode> <label>"), до 32 байт. */
    fun derive(dh: ByteArray, mode: String, psk: String?, th: ByteArray): SessionKeys {
        val prk = hmac(th, dh + (psk?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)))
        fun exp(label: String, n: Int) = hmac(prk, "CamTether v1 $mode $label".toByteArray(Charsets.US_ASCII) + byteArrayOf(1)).copyOf(n)
        val sasNum = (ByteBuffer.wrap(exp("sas", 4)).int.toLong() and 0xFFFFFFFFL) % 1_000_000
        val sas = String.format(Locale.ROOT, "%06d", sasNum).let { it.substring(0, 3) + " " + it.substring(3) }
        return SessionKeys(exp("c2s", 32), exp("s2c", 32), hmac(exp("proof", 32), th), sas)
    }
}

/** Временный ключ ECDH P-256, новый на каждое соединение. */
class EcdhKey {
    private val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    val public: ByteArray = (kp.public as ECPublicKey).w.let { byteArrayOf(4) + fixed32(it.affineX) + fixed32(it.affineY) }

    /** Общий секрет (координата X). Исключение, если ключ сервера негодный. */
    fun agree(peer: ByteArray): ByteArray {
        require(peer.size == Handshake.PUB_LEN && peer[0] == 4.toByte()) { "bad point" }
        val point = ECPoint(BigInteger(1, peer.copyOfRange(1, 33)), BigInteger(1, peer.copyOfRange(33, 65)))
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, (kp.public as ECPublicKey).params))
        return KeyAgreement.getInstance("ECDH").run { init(kp.private); doPhase(pub, true); generateSecret() }
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}

/** AES-256-GCM для TCP-кадров одного направления; nonce — счётчик кадров, AAD — 3 байта заголовка. */
class FrameCipher(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    private fun nonce(c: Long) = ByteBuffer.allocate(12).putInt(0).putLong(c).array()

    /** Готовый кадр kind=3 с innerKind и данными внутри (data[off, off+n)). */
    fun seal(innerKind: Int, data: ByteArray, off: Int = 0, n: Int = data.size, prefix: ByteArray? = null): ByteArray {
        val pre = prefix?.size ?: 0
        val len = 1 + pre + n + Proto.TAG_LEN
        val out = ByteArray(3 + len)
        out[0] = Proto.FRAME_SEALED.toByte(); out[1] = (len shr 8).toByte(); out[2] = len.toByte()
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(counter++)))
        cipher.updateAAD(out, 0, 3)
        var o = 3
        o += cipher.update(byteArrayOf(innerKind.toByte()), 0, 1, out, o)
        if (prefix != null) o += cipher.update(prefix, 0, pre, out, o)
        cipher.doFinal(data, off, n, out, o)
        return out
    }

    /** (innerKind, данные) или null, если кадр подделан. */
    fun open(head: ByteArray, payload: ByteArray, len: Int): Pair<Int, ByteArray>? {
        if (len < 1 + Proto.TAG_LEN) return null
        val pt = try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(counter)))
            cipher.updateAAD(head)
            cipher.doFinal(payload, 0, len)
        } catch (_: AEADBadTagException) { return null }
        counter++
        return (pt[0].toInt() and 0xFF) to pt.copyOfRange(1, pt.size)
    }
}
