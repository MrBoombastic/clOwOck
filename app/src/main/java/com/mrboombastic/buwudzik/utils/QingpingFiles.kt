package com.mrboombastic.buwudzik.utils

import java.security.MessageDigest

/**
 * Files that belong to Qingping: fetched from Qingping's own servers when needed, never shipped
 * inside the app (their firmware and ringtones are their copyrighted work).
 */
object QingpingFiles {
    /** Original firmware 1.0.1_0130 as listed in Qingping's firmware catalog for the CGD1 ("Dove"). */
    const val ORIGINAL_VERSION = "1.0.1_0130"
    private const val ORIGINAL_MD5 = "d836baa3629f6ea5b8043b831d2a29e5"
    private val ORIGINAL_URLS = listOf(
        "https://qingfs.cleargrass.com/firmwares/202204/130__update_param__1_3_1.bin",
        "https://qingfs.oss-cn-beijing.aliyuncs.com/firmwares/202204/130__update_param__1_3_1.bin",
    )

    /** Downloads the original firmware and checks it against Qingping's published checksum. */
    suspend fun originalFirmware(): ByteArray {
        var last: Exception? = null
        for (url in ORIGINAL_URLS) {
            try {
                val data = FileDownloadUtils.downloadFile(url)
                if (md5(data) == ORIGINAL_MD5) return data
                last = IllegalStateException("checksum mismatch from $url")
            } catch (e: Exception) {
                last = e
            }
            AppLogger.w("QingpingFiles", "original firmware from $url failed: ${last?.message}")
        }
        throw last ?: IllegalStateException("no download address")
    }

    /** One of Qingping's ringtones by its signature, through the ringtone list at [baseUrl]. */
    suspend fun ringtone(baseUrl: String, signature: String): ByteArray {
        val list = org.json.JSONObject(String(FileDownloadUtils.downloadFile(baseUrl)).trim())
        val url = list.getJSONObject(signature).getString("wav")
        require(url.startsWith("https://")) { "ringtone address is not https" }
        return FileDownloadUtils.downloadFile(url)
    }

    private fun md5(data: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }
}
