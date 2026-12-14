package com.sonique.kotlinytmusicscraper

import com.sonique.kotlinytmusicscraper.cipher.RemotePlayerConfigParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisitorDataAndRemoteConfigTest {
    @Test
    fun visitorDataRegexMatchesModernPrefixesAndRejectsNoise() {
        assertTrue(YouTube.VISITOR_DATA_REGEX.containsMatchIn("Cgs1234567890abcdefg"))
        assertTrue(YouTube.VISITOR_DATA_REGEX.containsMatchIn("CgtNMVJ2d0l5VUp6QSiH-c65Bg"))
        assertTrue(YouTube.VISITOR_DATA_REGEX.containsMatchIn("Cgu_abcdefghijklmnop"))
        assertTrue(YouTube.VISITOR_DATA_REGEX.containsMatchIn("Cgv0123456789ABCDEFG"))
        assertTrue(YouTube.VISITOR_DATA_REGEX.containsMatchIn(YouTube.DEFAULT_VISITOR_DATA))

        assertFalse(YouTube.VISITOR_DATA_REGEX.containsMatchIn("Cgs_short"))
        assertFalse(YouTube.VISITOR_DATA_REGEX.containsMatchIn("https://music.youtube.com/watch?v=123"))
        assertFalse(YouTube.VISITOR_DATA_REGEX.containsMatchIn("CgrNotValidPrefix12345"))
    }

    @Test
    fun remotePlayerConfigParserParsesValidAliasesAndRejectsDuplicates() {
        val validJson =
            """
            {
              "schemaVersion": 1,
              "players": {
                "deadbeef": {
                  "sig": "ab(12,34,INPUT)",
                  "nClass": "Xy_1",
                  "sts": 20123,
                  "aliases": ["cafe1234"]
                },
                "bad": {
                  "sig": "invalid()",
                  "nClass": "Xy",
                  "sts": 20123
                }
              }
            }
            """.trimIndent()
        val parsed = RemotePlayerConfigParser.parse(validJson)
        val success = assertIs<RemotePlayerConfigParser.ParseResult.Success>(parsed)
        assertEquals(listOf("bad"), success.skippedEntries)
        assertEquals(20123, success.configs["deadbeef"]?.signatureTimestamp)
        assertEquals(success.configs["deadbeef"], success.configs["cafe1234"])
        assertEquals("ab(12,34,INPUT)", success.configs["deadbeef"]?.sigJsExpression)
        assertTrue(success.configs["deadbeef"]?.nJsExpression?.contains("g.Xy_1") == true)

        val duplicateAliasJson =
            """
            {
              "schemaVersion": 1,
              "players": {
                "1111aaaa": { "sig": "a(1,2,INPUT)", "nClass": "Nc", "sts": 20001, "aliases": ["2222bbbb"] },
                "2222bbbb": { "sig": "b(3,4,INPUT)", "nClass": "Nd", "sts": 20002 }
              }
            }
            """.trimIndent()
        assertIs<RemotePlayerConfigParser.ParseResult.Failure>(RemotePlayerConfigParser.parse(duplicateAliasJson))
    }

    @Test
    fun extractPlayerHashSupportsStandardAndIasUrls() {
        assertEquals(
            "6432e585",
            RemotePlayerConfigParser.extractPlayerHash("https://www.youtube.com/s/player/6432e585/player_ias.vflset/en_US/base.js"),
        )
        assertEquals(
            "abcdef12",
            RemotePlayerConfigParser.extractPlayerHash("https://music.youtube.com/s/player/abcdef12/base.js"),
        )
        assertNull(RemotePlayerConfigParser.extractPlayerHash("https://example.com/no-hash.js"))
    }
}
