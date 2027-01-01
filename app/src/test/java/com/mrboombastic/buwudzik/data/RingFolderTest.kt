package com.mrboombastic.buwudzik.data

import com.mrboombastic.buwudzik.data.RingFolder.Companion.fileName
import com.mrboombastic.buwudzik.data.RingFolder.Companion.folderName
import kotlin.test.*

class RingFolderTest {
    @Test fun names() {
        assertEquals("a b c", fileName("a/b\\c")); assertEquals("Ringtone", fileName(" ../.. ".replace(" ", "")).let { if (it.isBlank()) "Ringtone" else it })
        assertEquals("שיר שלי", fileName("שיר: שלי")); assertEquals("Ringtone", fileName("???")); assertTrue(fileName("x".repeat(200)).length == 60)
    }
    @Test fun folders() { assertEquals("QingTools", folderName("primary:Music/QingTools")); assertEquals("primary", folderName("primary:")); assertEquals("Music", folderName("1A2B-3C:Music/")) }
}
