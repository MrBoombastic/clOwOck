package com.mrboombastic.buwudzik.device

/** Which firmware a file holds. Only the two made for this clock are ever sent to it. */
object FirmwareFile {
    enum class Kind { MODIFIED, ORIGINAL }

    private const val TYPE_CGD1_PLUS = 0x023a // image type in the header, set by the firmware build

    /** null = not a firmware for this clock, or a damaged file. */
    fun kind(data: ByteArray): Kind? {
        if (data.size < 0x1000 || data.size > 207 * 1024) return null
        fun u16(o: Int) = (data[o].toInt() and 0xff) or ((data[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
        // "KNLT" = Telink image, 0x025d = it ends with a checksum
        if (u32(8) != 0x544c4e4bL || u16(6) != 0x025d) return null
        val size = u32(24)
        if (size < 0x1000 || size > data.size) return null
        val end = size.toInt() - 4
        val crc = java.util.zip.CRC32().apply { update(data, 0, end) }.value xor 0xffffffffL
        if (crc != u32(end)) return null
        return when {
            u16(20) == TYPE_CGD1_PLUS && data.size <= 128 * 1024 -> Kind.MODIFIED
            u16(20) == 0 && size > 128 * 1024 &&
                String(data, Charsets.ISO_8859_1).contains("Qingping Alarm Clock") -> Kind.ORIGINAL
            else -> null
        }
    }

    const val BACKUP_SIZE = 512 * 1024

    /**
     * The clock firmware inside a full backup (the whole 512 KB memory), ready to install, or null.
     * It can start at three places. The one in use has its start mark ("KNLT"); a firmware that was
     * replaced has the mark set to zero, so it is put back for the check: the checksum covers it.
     */
    fun fromBackup(backup: ByteArray): ByteArray? {
        if (backup.size != BACKUP_SIZE) return null
        val mark = byteArrayOf(0x4b, 0x4e, 0x4c, 0x54)
        val inUse = ArrayList<ByteArray>(); val replaced = ArrayList<ByteArray>()
        for (at in intArrayOf(0, 0x20000, 0x40000)) {
            val size = (0 until 4).fold(0L) { v, i -> v or ((backup[at + 24 + i].toLong() and 0xff) shl (8 * i)) }
            if (size < 0x1000 || size > 207 * 1024 || at + size > BACKUP_SIZE) continue
            val image = backup.copyOfRange(at, at + size.toInt())
            val active = (0 until 4).all { image[8 + it] == mark[it] }
            mark.copyInto(image, 8)
            if (kind(image) != null) (if (active) inUse else replaced).add(image)
        }
        return inUse.firstOrNull() ?: replaced.firstOrNull()
    }
}

/** The update was not started, on purpose: trying again would not help. */
class FirmwareRefused(message: String) : Exception(message)

/** "Install over the original" on a clock that already runs CGD1+. */
class AlreadyModified : Exception("the clock already runs CGD1+")
