package com.k2k.test.server

import com.k2k.test.client.PeerBusyException
import com.k2k.test.client.requestSyncPull
import com.k2k.test.client.uploadFile
import com.k2k.test.startOnEphemeralPort
import io.ktor.server.engine.EmbeddedServer
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

/**
 * "Busy, ask again" and "failed" are different answers, and only a handler that has touched nothing
 * may give the first: re-driving a transfer that was cut part-way through is what stays forbidden.
 */
class HandlerBusyIntegrationTest {
    private var port = 0
    private lateinit var tempDir: String
    private var server: EmbeddedServer<*, *>? = null
    private var raw: ServerSocket? = null

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("k2k-handler-busy").toFile().absolutePath
    }

    @AfterTest
    fun tearDown() {
        server?.stop(0, 0)
        raw?.close()
    }

    @Test
    fun uploadHandlerBusy_reachesTheCallerAsPeerBusy() = runBlocking<Unit> {
        startDataServer(onFileUploaded = { _, _, _ -> throw HandlerBusyException("directory locked") })
        assertFailsWith<PeerBusyException> { upload() }
    }

    @Test
    fun uploadHandlerFailure_staysTerminal() = runBlocking<Unit> {
        startDataServer(onFileUploaded = { _, _, _ -> throw IllegalStateException("half-written") })
        assertFailsWith<IllegalStateException> { upload() }
    }

    @Test
    fun syncPullHandlerBusy_reachesTheCallerAsPeerBusy() = runBlocking<Unit> {
        startDataServer(syncPull = { _, _ -> throw HandlerBusyException("directory locked") })
        assertFailsWith<PeerBusyException> { syncPull() }
    }

    @Test
    fun syncPullHandlerFailure_staysTerminal() = runBlocking<Unit> {
        startDataServer(syncPull = { _, _ -> throw IllegalStateException("half-read") })
        assertFailsWith<IllegalStateException> { syncPull() }
    }

    /**
     * A 429 this transport did not mint — the pairing listener's rate limit, an intermediary's —
     * carries no marker, and matching the status alone would turn a terminal answer into a retry.
     */
    @Test
    fun a429WithoutTheBusyMarker_staysTerminal() = runBlocking<Unit> {
        port = startRawResponder("429 Too Many Requests", "pairing exchange rate limited")

        assertFailsWith<IllegalStateException> { upload() }
        assertFailsWith<IllegalStateException> { syncPull() }
    }

    /** A literal HTTP answer, so the status and body under test are exactly what a peer would send. */
    private fun startRawResponder(status: String, body: String): Int {
        val listener = ServerSocket(0)
        raw = listener
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val connection = runCatching { listener.accept() }.getOrNull() ?: return@thread
                thread(isDaemon = true) {
                    connection.use {
                        val payload = body.toByteArray()
                        val head = "HTTP/1.1 $status\r\nContent-Type: text/plain\r\n" +
                            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        it.getOutputStream().write(head.toByteArray() + payload)
                        it.getOutputStream().flush()
                        runCatching { it.getInputStream().readBytes() }
                    }
                }
            }
        }
        return listener.localPort
    }

    private suspend fun startDataServer(
        onFileUploaded: suspend (ByteArray, String, String?) -> Unit = { _, _, _ -> },
        syncPull: suspend (ByteArray, String?) -> ByteArray? = { _, _ -> ByteArray(0) },
    ) {
        server = startServer(
            port = 0,
            tempFilePath = tempDir,
            getFileFromName = { ByteArray(0) },
            onFileUploaded = onFileUploaded,
            syncPullHandlers = mapOf("passwords" to syncPull),
        ).also { port = it.startOnEphemeralPort() }
    }

    private suspend fun upload() = uploadFile("payload".toByteArray(), "blob", "127.0.0.1", port)

    private suspend fun syncPull() =
        requestSyncPull("passwords", "client-key".toByteArray(), "127.0.0.1", port)
}
