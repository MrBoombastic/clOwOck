package com.mrboombastic.buwudzik.device

import android.annotation.SuppressLint
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps the clock's PIN unreadable on the air: a fresh key per connection (ECDH P-256), so even
 * a full recording can't be used to try all codes. Same steps as cgd1_pin.h in the firmware.
 */
class PinCrypto {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private var key: ByteArray? = null
    private var counter = 0

    /** X and Y, 32 bytes each. */
    val publicKey: ByteArray = (pair.public as ECPublicKey).w.let { fixed(it.affineX) + fixed(it.affineY) }

    fun agree(clockKey: ByteArray) {
        require(clockKey.size == 64)
        val params = (pair.private as ECPrivateKey).params
        val p = (params.curve.field as java.security.spec.ECFieldFp).p
        val x = BigInteger(1, clockKey.copyOfRange(0, 32)); val y = BigInteger(1, clockKey.copyOfRange(32, 64))
        require(x < p && y < p && y.multiply(y).mod(p) ==
            x.pow(3).add(params.curve.a.multiply(x)).add(params.curve.b).mod(p)) { "bad clock key" }
        val point = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        val s = KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(point, true); generateSecret() }
        val hi = s.copyOfRange(16, 32)
        key = xor(aes(s.copyOfRange(0, 16), hi), hi)
        counter = 0
    }

    /** The 14 bytes for command 0x4a. */
    fun message(action: Int, code: Int): ByteArray {
        val k = key ?: throw IllegalStateException("no key yet")
        val n = ++counter
        val c = ByteArray(4) { (code ushr (8 * it)).toByte() }
        val pad = aes(k, ByteArray(16).also { it[0] = 1; it[1] = action.toByte(); it[2] = n.toByte() })
        val tag = aes(k, ByteArray(16).also { it[0] = 2; it[1] = action.toByte(); it[2] = n.toByte(); c.copyInto(it, 3) })
        return byteArrayOf(action.toByte(), n.toByte()) + xor(c, pad.copyOf(4)) + tag.copyOf(8)
    }

    private fun fixed(v: BigInteger): ByteArray = v.toByteArray().let { b ->
        if (b.size >= 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b }
    private fun xor(a: ByteArray, b: ByteArray) = ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }
    // One AES block at a time (the clock's PIN protocol), so ECB is the right call here.
    @SuppressLint("GetInstance")
    private fun aes(k: ByteArray, d: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES")); doFinal(d) }
}
