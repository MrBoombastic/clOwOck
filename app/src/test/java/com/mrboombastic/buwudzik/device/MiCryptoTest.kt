package com.mrboombastic.buwudzik.device

import com.mrboombastic.buwudzik.device.MiCrypto.hex
import com.mrboombastic.buwudzik.device.MiCrypto.unhex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Reference values computed with Python "cryptography" (AESCCM, HKDF). */
class MiCryptoTest {
    private val key = unhex("000102030405060708090a0b0c0d0e0f")
    private val nonce = unhex("101112131415161718191A1B")

    @Test
    fun ccm20() = assertEquals(
        "2296fcc7cb5fe05d0b8f3aa7fdcf16697a9497d024ac87b8",
        hex(
            MiCrypto.ccmEncrypt(
                key,
                nonce,
                unhex("0123456789abcdef0123456789abcdef01234567"),
                "devID".toByteArray(),
                4
            )
        )
    )

    @Test
    fun ccm12() = assertEquals(
        "2296fcc7cb5fe05d0b8f3aa7a8252c0d",
        hex(
            MiCrypto.ccmEncrypt(
                key,
                nonce,
                unhex("0123456789abcdef01234567"),
                "devID".toByteArray(),
                4
            )
        )
    )

    @Test
    fun hkdfNoSalt() = assertEquals(
        "83d3ce31ee8ca124d82039c38f614b5c9e69bab29edee12148002a2b92cfd4e1f0507572fa38504ec3cd71d35cbc1d995d193db661c8bf46f6763e7bca55ee40",
        hex(MiCrypto.hkdf(ByteArray(32) { it.toByte() }, null, "mible-setup-info", 64))
    )

    @Test
    fun hkdfSalt() = assertEquals(
        "18eea5008b0cee3744c215c7cd9ead268670b5056f4a71ffd1d4ea419e3c84be2a03093f8eb73a36cf1abcf9d346e44edd6594b602b018ac98d72cca94609c2a",
        hex(
            MiCrypto.hkdf(
                ByteArray(12) { it.toByte() },
                ByteArray(32) { it.toByte() },
                "mible-login-info",
                64
            )
        )
    )

    @Test
    fun ecdhBothSidesAgree() {
        val a = MiCrypto.newKeyPair();
        val b = MiCrypto.newKeyPair()
        assertArrayEquals(
            MiCrypto.sharedSecret(a, MiCrypto.publicXY(b)),
            MiCrypto.sharedSecret(b, MiCrypto.publicXY(a))
        )
        assertEquals(64, MiCrypto.publicXY(a).size)
    }
}
