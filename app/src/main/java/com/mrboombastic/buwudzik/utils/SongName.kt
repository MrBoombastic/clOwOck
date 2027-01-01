package com.mrboombastic.buwudzik.utils

/** A short, clean name from a music file's name: "A - A - Song [Lyric Video]" → "A - Song". */
object SongName {
    private val EXTRA = Regex("""\s*[(\[{][^)\]}]*(?<![\p{L}\d])(official|lyrics?|video|audio|visuali[sz]er|music|clip|hd|hq|4k|mv|m/v|remaster(ed)?|320|kbps|קליפ|רשמי|מילים)(?![\p{L}\d])[^)\]}]*[)\]}]""", RegexOption.IGNORE_CASE)

    /** [room] = bytes free on the clock; when the whole name is longer, the song's own name wins over the singer. */
    fun clean(raw: String, room: Int = 25): String {
        val parts = raw.replace(EXTRA, "").split(Regex("""\s+[-\u2013\u2014]\s+""")).map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        if (parts.isEmpty()) return raw.trim()
        val whole = parts.joinToString(" - ")
        return if (parts.size > 1 && whole.toByteArray().size > room) parts.last() else whole
    }
}
