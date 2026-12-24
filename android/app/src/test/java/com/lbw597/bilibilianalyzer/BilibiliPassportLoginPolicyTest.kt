package com.lbw597.bilibilianalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliPassportLoginPolicyTest {
    @Test
    fun permitsOnlyExplicitOfficialHttpsLoginHosts() {
        assertTrue(isAllowedBilibiliLoginNavigation("https://passport.bilibili.com/login"))
        assertTrue(isAllowedBilibiliLoginNavigation("https://www.bilibili.com/"))
        assertTrue(isAllowedBilibiliLoginNavigation("https://passport.biligame.com/callback"))

        assertFalse(isAllowedBilibiliLoginNavigation("http://passport.bilibili.com/login"))
        assertFalse(isAllowedBilibiliLoginNavigation("https://passport.bilibili.com.evil.example/login"))
        assertFalse(isAllowedBilibiliLoginNavigation("https://evil.bilibili.com/login"))
        assertFalse(isAllowedBilibiliLoginNavigation("https://user@passport.bilibili.com/login"))
        assertFalse(isAllowedBilibiliLoginNavigation("https://passport.bilibili.com:444/login"))
        assertFalse(isAllowedBilibiliLoginNavigation("intent://passport.bilibili.com/login"))
    }

    @Test
    fun extractsOnlyNormalizedSessdataCookieAndRejectsInvalidValues() {
        assertEquals(
            "abc%3D123",
            sessdataFromCookieHeader("DedeUserID=7; SESSDATA=abc%3D123; bili_jct=csrf"),
        )
        assertNull(sessdataFromCookieHeader("DedeUserID=7; bili_jct=csrf"))
        assertNull(sessdataFromCookieHeader("SESSDATA=bad value"))
        assertNull(sessdataFromCookieHeader(null))
    }
}
