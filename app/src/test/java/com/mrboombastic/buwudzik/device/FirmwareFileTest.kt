package com.mrboombastic.buwudzik.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class FirmwareFileTest {
    /**
     * The original firmware is not in the repository (the app downloads it from Qingping). Tests that need it
     * run only when a copy is put at app/src/test/local/original_0132.bin (ignored by git), and are skipped otherwise.
     */
    private fun asset(n: String): ByteArray {
        val places = listOf("src/main/assets/$n", "app/src/main/assets/$n", "src/test/local/$n", "app/src/test/local/$n").map { File(it) }
        val f = places.firstOrNull { it.exists() }
        org.junit.Assume.assumeTrue("$n not available", f != null)
        return f!!.readBytes()
    }
    @Test fun modified() = assertEquals(FirmwareFile.Kind.MODIFIED, FirmwareFile.kind(asset("cgd1_plus.bin")))
    @Test fun original() = assertEquals(FirmwareFile.Kind.ORIGINAL, FirmwareFile.kind(asset("original_0132.bin")))
    @Test fun damaged() { for (at in intArrayOf(0, 9, 5000, 100_000)) assertNull(FirmwareFile.kind(asset("cgd1_plus.bin").also { it[at] = (it[at] + 1).toByte() })) }
    @Test fun cutShort() = assertNull(FirmwareFile.kind(asset("original_0132.bin").copyOf(140_000)))
    @Test fun otherDevice() { // same file with another device's type and a correct checksum
        val d = asset("cgd1_plus.bin"); d[20] = 1
        val c = java.util.zip.CRC32().apply { update(d, 0, d.size - 4) }.value xor 0xffffffffL
        for (i in 0 until 4) d[d.size - 4 + i] = (c shr (8 * i)).toByte()
        assertNull(FirmwareFile.kind(d))
    }
    @Test fun emptyOrRandom() { assertNull(FirmwareFile.kind(ByteArray(0))); assertNull(FirmwareFile.kind(ByteArray(50_000))) }

    private fun backup(vararg parts: Pair<Int, ByteArray>) = ByteArray(FirmwareFile.BACKUP_SIZE) { 0xff.toByte() }.also { b -> parts.forEach { (at, d) -> d.copyInto(b, at) } }
    private fun replaced(d: ByteArray) = d.copyOf().also { for (i in 8..11) it[i] = 0 }
    @Test fun backupInEitherPlace() {
        val f = asset("cgd1_plus.bin")
        for (at in intArrayOf(0, 0x20000)) org.junit.Assert.assertArrayEquals(f, FirmwareFile.fromBackup(backup(at to f)))
    }
    @Test fun backupTakesTheOneInUse() { // the replaced original is still stored next to it
        val f = asset("cgd1_plus.bin"); val o = asset("original_0132.bin")
        org.junit.Assert.assertArrayEquals(f, FirmwareFile.fromBackup(backup(0 to f, 0x40000 to replaced(o))))
        org.junit.Assert.assertArrayEquals(o, FirmwareFile.fromBackup(backup(0 to replaced(f), 0x40000 to o)))
        org.junit.Assert.assertArrayEquals(o, FirmwareFile.fromBackup(backup(0 to replaced(o))))
    }
    @Test fun backupWithoutFirmware() {
        assertNull(FirmwareFile.fromBackup(backup())); assertNull(FirmwareFile.fromBackup(ByteArray(1000)))
        assertNull(FirmwareFile.fromBackup(backup(0 to asset("cgd1_plus.bin").also { it[70_000] = (it[70_000] + 1).toByte() })))
    }
    @Test fun realBackupIfPresent() { // a clock's own backup, never part of the project
        val f = File("/tmp/real_backup.bin"); if (!f.exists()) return
        org.junit.Assert.assertArrayEquals(asset("original_0132.bin"), FirmwareFile.fromBackup(f.readBytes()))
        println("real backup checked")
    }
}
