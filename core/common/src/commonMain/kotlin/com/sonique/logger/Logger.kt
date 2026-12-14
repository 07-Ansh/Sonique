package com.sonique.logger

import co.touchlab.kermit.Logger as KermitLogger

object Logger {
    private var delegate = create(false)

    fun configure(debug: Boolean) { delegate = create(debug) }

    private fun create(debug: Boolean) = DiagnosticLogger(debug) { level, tag, message ->
        when (level) {
            LogLevel.DEBUG -> KermitLogger.d(tag) { message }
            LogLevel.INFO -> KermitLogger.i(tag) { message }
            LogLevel.WARN -> KermitLogger.w(tag) { message }
            LogLevel.ERROR -> KermitLogger.e(tag) { message }
        }
    }

    fun d(
        tag: String,
        message: String,
    ) {
        delegate.log(LogLevel.DEBUG, tag, message)
    }

    fun i(
        tag: String,
        message: String,
    ) {
        delegate.log(LogLevel.INFO, tag, message)
    }

    fun w(
        tag: String,
        message: String,
    ) {
        delegate.log(LogLevel.WARN, tag, message)
    }

    fun e(
        tag: String,
        message: String,
        e: Throwable? = null,
    ) {
        delegate.log(LogLevel.ERROR, tag, message, e)
    }
}

enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR
}

