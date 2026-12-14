package com.sonique.media3.service.download

import android.net.Uri
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Media3's synchronous open callback runs on its loader, never the application looper. */
@UnstableApi
internal class DeferredDataSource(private val create: suspend () -> DataSource) : DataSource {
    private var delegate: DataSource? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Data source initialization must run on a Media3 worker" }
        val source =
            try {
                delegate ?: runBlocking { create() }.also {
                    delegate = it
                    listeners.forEach(it::addTransferListener)
                }
            } catch (e: Exception) {
                throw IOException("Playback resources unavailable; retry after checking settings", e)
            }
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(delegate).read(buffer, offset, length)
    override fun getUri(): Uri? = delegate?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = delegate?.responseHeaders.orEmpty()
    override fun close() { delegate?.close() }
}
