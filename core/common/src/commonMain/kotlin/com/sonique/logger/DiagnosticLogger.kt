package com.sonique.logger

/** Local diagnostics. Original throwables are never forwarded: messages and causes can contain credentials. */
class DiagnosticLogger(
    private val debug: Boolean,
    private val sink: (LogLevel, String, String) -> Unit,
) {
    fun log(level: LogLevel, tag: String, message: String, error: Throwable? = null) {
        if (!debug && level != LogLevel.ERROR) return
        val detail = error?.let { " [${it::class.simpleName}]" }.orEmpty()
        // Diagnostics must never turn a recoverable operation into a playback failure.
        try { sink(level, sanitize(tag), sanitize(message) + detail) } catch (_: Exception) { }
    }

    companion object {
        // Drop structured/sensitive diagnostics rather than guessing where a secret ends.
        private val sensitive = Regex("(?i)(cookie|authorization|bearer|token|secret|password|api.?key|otp|sapisid|sp_dc|response|request.?body|headers|netscape)")
        private val objectDump = Regex("[A-Z][A-Za-z0-9_]*\\([^)]*=")
        private val jsonDump = Regex("\"[^\"]+\"\\s*:")
        private val url = Regex("(https?|wss?)://([^/\\s?#]+)[^\\s]*", RegexOption.IGNORE_CASE)

        fun sanitize(value: String): String {
            if (sensitive.containsMatchIn(value) || objectDump.containsMatchIn(value) || jsonDump.containsMatchIn(value)) return "[sensitive diagnostic omitted]"
            return url.replace(value) { "${it.groupValues[1]}://${it.groupValues[2].substringAfterLast('@')}/[path omitted]" }
                .replace('\n', ' ').replace('\r', ' ').take(1000)
        }
    }
}
