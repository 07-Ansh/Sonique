package com.sonique.logger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticLoggerTest {
    @Test fun releaseReportsErrorsOnly() {
        val output = mutableListOf<String>()
        val logger = DiagnosticLogger(false) { _, _, message -> output += message }
        LogLevel.entries.forEach { logger.log(it, "Playback", "Could not prepare audio") }
        assertEquals(listOf("Could not prepare audio"), output)
    }

    @Test fun credentialsAndPayloadsAreOmittedInBothBuildModes() {
        for (debug in listOf(false, true)) {
            val output = mutableListOf<String>()
            val logger = DiagnosticLogger(debug) { _, tag, message -> output += "$tag $message" }
            listOf("Cookie: synthetic-secret", "Authorization: Bearer synthetic-secret",
                "Generated OTP: synthetic-secret", "api_key=synthetic-secret", "Response(body=synthetic-secret)",
                "TokenResponse(accessToken=synthetic-secret)").forEach {
                logger.log(LogLevel.ERROR, "Authentication", it, IllegalStateException("synthetic-secret"))
            }
            assertFalse(output.joinToString().contains("synthetic-secret"))
            assertTrue(output.all { it.contains("IllegalStateException") })
        }
    }

    @Test fun urlsDropCredentialsPathsQueriesAndFragments() {
        val output = DiagnosticLogger.sanitize("Failed https://user:example-value@example.com/private?sig=example-value#fragment")
        assertEquals("Failed https://example.com/[path omitted]", output)
    }

    @Test fun debugPreservesSafeEvents() {
        val output = mutableListOf<String>()
        DiagnosticLogger(true) { _, _, message -> output += message }
            .log(LogLevel.DEBUG, "Playback", "Preparing audio")
        assertEquals(listOf("Preparing audio"), output)
    }

    @Test fun exceptionsAndTheirCausesNeverExposeDetails() {
        for (debug in listOf(false, true)) {
            val output = mutableListOf<String>()
            val error = IllegalStateException("unlabelled-synthetic-value", RuntimeException("another-private-value"))
            DiagnosticLogger(debug) { _, _, message -> output += message }
                .log(LogLevel.ERROR, "Authentication", "Authentication failed", error)
            assertEquals(listOf("Authentication failed [IllegalStateException]"), output)
        }
    }

    @Test fun webSocketUrlsAndJsonPayloadsAreSanitized() {
        assertEquals("Connecting wss://example.com/[path omitted]", DiagnosticLogger.sanitize("Connecting wss://example.com/private?room=synthetic-value"))
        assertEquals("[sensitive diagnostic omitted]", DiagnosticLogger.sanitize("Payload {\"value\":\"synthetic-value\"}"))
    }

    @Test fun unavailableSinkCannotBreakPlayback() {
        DiagnosticLogger(true) { _, _, _ -> error("sink failed") }.log(LogLevel.ERROR, "Playback", "Preparation failed")
    }
}
