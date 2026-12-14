package com.sonique.media3

import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Loopback WAV origin with range support; used only by the device fixtures. */
internal class ToneHttpServer(private val root: File) : AutoCloseable {
    private val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    val requests = AtomicInteger()
    fun url(id: String) = "http://127.0.0.1:${server.localPort}/$id.wav"

    init {
        pool.submit {
            while (!server.isClosed) {
                try { val socket = server.accept(); pool.submit { respond(socket) } }
                catch (_: IOException) { if (!server.isClosed) throw AssertionError("Fixture origin failed") }
            }
        }
    }

    private fun respond(socket: Socket) = socket.use {
        it.soTimeout = 5_000
        val reader = it.getInputStream().bufferedReader()
        val request = reader.readLine().split(' ')
        val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
        val name = request[1].removePrefix("/")
        check(name in setOf("tone-a.wav", "tone-b.wav"))
        val bytes = File(root, name).readBytes()
        val range = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
            ?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
        requests.incrementAndGet()
        val status = if (range > 0) "206 Partial Content" else "200 OK"
        val contentRange = if (range > 0) "Content-Range: bytes $range-${bytes.lastIndex}/${bytes.size}\r\n" else ""
        val output = it.getOutputStream()
        output.write(("HTTP/1.1 $status\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\n" +
            "Content-Length: ${bytes.size - range}\r\n${contentRange}Connection: close\r\n\r\n").toByteArray())
        output.write(bytes, range, bytes.size - range)
        output.flush()
    }

    override fun close() { server.close(); pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS) }
}
