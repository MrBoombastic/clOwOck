package com.mrboombastic.buwudzik.device

import android.annotation.SuppressLint
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto used by the Xiaomi "mible" local registration and login, as done by pvvx's
 * TelinkMiFlasher: ECDH P-256, HKDF-SHA256, HMAC-SHA256 and AES-CCM (4-byte tag).
 */
object MiCrypto {

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    /** X||Y, 32 bytes each (the "04" prefix is not sent to the clock). */
    fun publicXY(kp: KeyPair): ByteArray {
        val w = (kp.public as ECPublicKey).w
        return fixed32(w.affineX) + fixed32(w.affineY)
    }

    fun sharedSecret(kp: KeyPair, deviceXY: ByteArray): ByteArray {
        require(deviceXY.size == 64) { "device key must be 64 bytes" }
        val params = (kp.public as ECPublicKey).params
        val point = ECPoint(BigInteger(1, deviceXY.copyOfRange(0, 32)), BigInteger(1, deviceXY.copyOfRange(32, 64)))
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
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

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** RFC 5869. An empty salt means 32 zero bytes. */
    fun hkdf(ikm: ByteArray, salt: ByteArray?, info: String, length: Int): ByteArray {
        val prk = hmac(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var i = 1
        while (pos < length) {
            t = hmac(prk, t + info.toByteArray() + byteArrayOf(i.toByte()))
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n; i++
        }
        return out
    }

    /** AES-CCM encrypt, returns ciphertext || tag (RFC 3610, like sjcl.mode.ccm). */
    // ECB on single blocks is the raw AES step that CCM is built from here, not a mode for whole messages.
    @SuppressLint("GetInstance")
    fun ccmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray, tagLen: Int): ByteArray {
        val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        val l = 15 - nonce.size
        // CBC-MAC
        val b0 = ByteArray(16)
        b0[0] = ((if (aad.isNotEmpty()) 0x40 else 0) or (((tagLen - 2) / 2) shl 3) or (l - 1)).toByte()
        System.arraycopy(nonce, 0, b0, 1, nonce.size)
        var len = plain.size
        for (i in 15 downTo 16 - l) { b0[i] = len.toByte(); len = len shr 8 }
        var x = aes.doFinal(b0)
        fun mac(block: ByteArray) {
            val t = ByteArray(16)
            for (i in 0 until 16) t[i] = (x[i].toInt() xor block[i].toInt()).toByte()
            x = aes.doFinal(t)
        }
        if (aad.isNotEmpty()) {
            val a = byteArrayOf((aad.size shr 8).toByte(), aad.size.toByte()) + aad
            val padded = a.copyOf((a.size + 15) / 16 * 16)
            for (o in padded.indices step 16) mac(padded.copyOfRange(o, o + 16))
        }
        val p = plain.copyOf((plain.size + 15) / 16 * 16)
        for (o in p.indices step 16) mac(p.copyOfRange(o, o + 16))
        // CTR
        fun ctr(i: Int): ByteArray {
            val a = ByteArray(16)
            a[0] = (l - 1).toByte()
            System.arraycopy(nonce, 0, a, 1, nonce.size)
            var c = i
            for (k in 15 downTo 16 - l) { a[k] = c.toByte(); c = c shr 8 }
            return aes.doFinal(a)
        }
        val out = ByteArray(plain.size + tagLen)
        for (o in plain.indices step 16) {
            val s = ctr(o / 16 + 1)
            for (k in 0 until minOf(16, plain.size - o)) out[o + k] = (plain[o + k].toInt() xor s[k].toInt()).toByte()
        }
        val s0 = ctr(0)
        for (k in 0 until tagLen) out[plain.size + k] = (x[k].toInt() xor s0[k].toInt()).toByte()
        return out
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
