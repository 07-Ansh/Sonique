package com.sonique.app.startup

internal fun applicationProcessName(
    modernName: (() -> String?)?,
    legacyName: () -> String?,
): String? =
    runCatching { modernName?.invoke() }.getOrNull()?.takeIf(String::isNotBlank)
        ?: runCatching(legacyName).getOrNull()?.takeIf(String::isNotBlank)

internal fun findProcessName(currentPid: Int, processes: List<Pair<Int, String>>): String? =
    processes.firstOrNull { (pid, _) -> pid == currentPid }?.second

internal fun runMainProcessStartup(
    packageName: String,
    processName: String?,
    initialize: () -> Unit,
): Boolean {
    if (packageName.isBlank() || processName != packageName) return false
    initialize()
    return true
}
