package com.mrboombastic.buwudzik

import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionCompareTest {
    private fun newer(latest: String, current: String) = compareAppVersions(latest, current) > 0

    @Test
    fun plainNumbers() {
        assertTrue(newer("1.13.3", "1.13.2"))
        assertTrue(newer("2.0.0", "1.13.2"))
        assertTrue(!newer("1.13.2", "1.13.2"))
        assertTrue(!newer("1.9.0", "1.13.2"))
    }

    @Test
    fun betaIsOlderThanTheRelease() {
        assertTrue(newer("2.0.0", "2.0.0-beta.1"))
        assertTrue(newer("2.0.0-beta.2", "2.0.0-beta.1"))
        assertTrue(newer("2.0.0-beta.1", "1.13.2"))
        assertTrue(!newer("2.0.0-beta.1", "2.0.0"))
        assertTrue(!newer("2.0.0-beta.1", "2.0.0-beta.1"))
    }

    @Test
    fun canaryBuildNumberIsNotAPreRelease() {
        assertTrue(!newer("1.13.2", "1.13.2-canary.100"))
        assertTrue(newer("1.13.2-canary.101", "1.13.2-canary.100"))
        assertTrue(newer("1.13.3", "1.13.2-canary.100"))
        assertTrue(newer("2.0.0-beta.1-canary.5", "2.0.0-beta.1-canary.4"))
        assertTrue(newer("2.0.0", "2.0.0-beta.1-canary.9"))
        assertTrue(!newer("2.0.0-beta.1", "2.0.0-beta.1-canary.9"))
        assertTrue(newer("2.0.0-beta.1-canary.1", "1.13.2-canary.200"))
    }
}
