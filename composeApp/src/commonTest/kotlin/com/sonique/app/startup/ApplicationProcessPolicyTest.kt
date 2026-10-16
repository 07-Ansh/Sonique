package com.sonique.app.startup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApplicationProcessPolicyTest {
    @Test
    fun modernProcessNameAvoidsLegacyProcessLookup() {
        assertEquals("com.sonique.app", applicationProcessName({ "com.sonique.app" }) {
            error("API 28+ must not need another process lookup")
        })
    }

    @Test
    fun api26SelectsItsOwnPidRatherThanTheMainProcessName() {
        val names = listOf(41 to "com.sonique.app", 42 to "com.sonique.app:error_activity")
        assertEquals("com.sonique.app:error_activity", applicationProcessName(null) {
            findProcessName(42, names)
        })
        assertEquals("com.sonique.app", applicationProcessName(null) { findProcessName(41, names) })
    }

    @Test
    fun unavailableModernNameFallsBackToLegacyLookup() {
        assertEquals("com.sonique.app", applicationProcessName({ error("unavailable") }) {
            "com.sonique.app"
        })
        assertEquals("com.sonique.app", applicationProcessName({ "" }) { "com.sonique.app" })
    }

    @Test
    fun unknownProcessCannotInitializeStorageOrWorkers() {
        assertNull(applicationProcessName(null) { findProcessName(99, emptyList()) })
        assertNull(applicationProcessName({ error("unavailable") }) { error("unavailable") })
        assertFalse(runMainProcessStartup("com.sonique.app", null) {
            error("Unknown process must not open shared app resources")
        })
    }

    @Test
    fun auxiliaryProcessesCannotInitializeAnyApplicationServices() {
        for (name in listOf("com.sonique.app:error_activity", "com.sonique.app:worker", "other.app")) {
            assertFalse(runMainProcessStartup("com.sonique.app", name) {
                error("Auxiliary process must not initialize Koin, DataStore, player, or WorkManager")
            })
        }
    }

    @Test
    fun mainReleaseAndDebugProcessesRunTheCompleteInitializerOnce() {
        for (name in listOf("com.sonique.app", "com.sonique.app.dev")) {
            val initialized = mutableListOf<String>()
            assertTrue(runMainProcessStartup(name, name) {
                initialized += listOf("Koin", "DataStore", "player", "WorkManager")
            })
            assertEquals(listOf("Koin", "DataStore", "player", "WorkManager"), initialized)
        }
        assertFalse(runMainProcessStartup("", "") { error("Missing package must fail closed") })
    }
}
