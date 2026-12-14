package com.sonique.app.expect

/**
 * Whether the device is on an unmetered network, such as Wi-Fi.
 * Smart downloads will only execute if this returns true.
 * Always returns false on Desktop/JVM.
 */
expect fun isOnUnmeteredNetwork(): Boolean
