package com.lbw597.bilibilianalyzer.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SessdataNormalizerTest {
    @Test
    fun acceptsRawValueAndCookieAssignmentButReturnsOnlyValue() {
        assertEquals("abc%2Cdef-_.~", SessdataNormalizer.normalize("abc%2Cdef-_.~"))
        assertEquals("abc%2Cdef-_.~", SessdataNormalizer.normalize("SESSDATA=abc%2Cdef-_.~"))
        assertEquals("abc=def", SessdataNormalizer.normalize("SESSDATA=abc=def"))
    }

    @Test
    fun rejectsEmptyMalformedAssignmentAndCookieSeparators() {
        listOf(
            "",
            "SESSDATA=",
            " sessdata",
            "OTHER=value",
            "SESSDATA=value; DedeUserID=1",
            "value;other=token",
            "value\\with-backslash",
            "value,with-comma",
            "value%2",
            "value%XZ",
        ).forEach { candidate ->
            assertThrows(InvalidSessdataException::class.java) { SessdataNormalizer.normalize(candidate) }
        }
    }

    @Test
    fun rejectsWhitespaceControlsNonAsciiAndOversizedValues() {
        listOf(
            " leading",
            "trailing ",
            "line\nbreak",
            "tab\tvalue",
            "nul\u0000value",
            "nonascii-凭证",
            "x".repeat(SessdataNormalizer.MAX_VALUE_CHARS + 1),
        ).forEach { candidate ->
            assertThrows(InvalidSessdataException::class.java) { SessdataNormalizer.normalize(candidate) }
        }
    }
}
