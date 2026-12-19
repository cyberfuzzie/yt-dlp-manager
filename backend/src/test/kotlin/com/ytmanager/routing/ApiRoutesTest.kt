package com.ytmanager.routing

import com.ytmanager.appJson
import com.ytmanager.fakeYtDlp
import com.ytmanager.model.DownloadInfo
import com.ytmanager.model.DownloadRequest
import com.ytmanager.model.DownloadStatus
import com.ytmanager.service.DownloadService
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ApiRoutesTest {
    @TempDir
    lateinit var tempDir: File

    private fun newService(executable: String = "missing-binary-xyz"): DownloadService =
        DownloadService(tempDir.absolutePath, Channel(Channel.UNLIMITED), executable)

    private fun ApplicationTestBuilder.installRoutes(service: DownloadService): MutableSharedFlow<DownloadInfo> {
        install(ServerWebSockets)
        install(ContentNegotiation) { json(appJson()) }
        val updates = MutableSharedFlow<DownloadInfo>(extraBufferCapacity = 256)
        routing { apiRoutes(service, updates) }
        // Accessing `application` builds the test application, so do it after configuration.
        application.launch {
            for (info in service.updateChannel) {
                updates.emit(info)
            }
        }
        return updates
    }

    private suspend fun ApplicationTestBuilder.createDownload(url: String = "https://example.com/v"): String {
        val response = client.post("/api/downloads") {
            contentType(ContentType.Application.Json)
            setBody("""{"url":"$url"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val id = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(response.bodyAsText())?.groupValues?.get(1)
        assertNotNull(id)
        return id
    }

    @Test
    fun `config endpoint returns the base directory`() = testApplication {
        installRoutes(newService())

        val response = client.get("/api/config")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains(tempDir.absolutePath))
    }

    @Test
    fun `downloads endpoint starts empty`() = testApplication {
        installRoutes(newService())

        val response = client.get("/api/downloads")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("[]", response.bodyAsText().trim())
    }

    @Test
    fun `downloads endpoint exposes pending status on the wire`() = testApplication {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        installRoutes(newService(script))

        createDownload("https://example.com/first")
        val pendingId = createDownload("https://example.com/second")

        val body = client.get("/api/downloads").bodyAsText()
        val downloads = appJson().parseToJsonElement(body) as JsonArray
        val pending = downloads.first {
            (it as JsonObject)["id"]?.toString()?.trim('"') == pendingId
        } as JsonObject

        assertEquals("PENDING", pending["status"]?.toString()?.trim('"'))
    }

    @Test
    fun `debug endpoint reports the download count`() = testApplication {
        installRoutes(newService())

        val response = client.get("/api/debug/downloads")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"size\""))
    }

    @Test
    fun `posting a download creates it`() = testApplication {
        installRoutes(newService())

        val response = client.post("/api/downloads") {
            contentType(ContentType.Application.Json)
            setBody("""{"url":"https://example.com/v"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        assertTrue(response.bodyAsText().contains("Download started"))
    }

    @Test
    fun `posting a blank url is rejected`() = testApplication {
        installRoutes(newService())

        val response = client.post("/api/downloads") {
            contentType(ContentType.Application.Json)
            setBody("""{"url":""}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `retrying a failed download restarts it`() = testApplication {
        val script = fakeYtDlp(
            tempDir,
            """
            count=0
            if [ -f attempt ]; then count=${'$'}(cat attempt); fi
            count=${'$'}((count + 1))
            echo "${'$'}count" > attempt
            if [ "${'$'}count" -eq 1 ]; then
              echo 'ERROR: boom'
              exit 1
            fi
            echo '[download] Destination: out.mp4'
            exit 0
            """.trimIndent(),
        )
        installRoutes(newService(script))

        val id = createDownload()
        var failed = false
        val deadline = System.currentTimeMillis() + 10_000
        while (!failed && System.currentTimeMillis() < deadline) {
            failed = client.get("/api/downloads/$id").bodyAsText().contains("\"FAILED\"")
            if (!failed) delay(20)
        }
        assertTrue(failed, "expected the download to fail before retrying")

        val response = client.post("/api/downloads/$id/retry")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("Download restarted"))

        var completed = false
        val retryDeadline = System.currentTimeMillis() + 10_000
        while (!completed && System.currentTimeMillis() < retryDeadline) {
            completed = client.get("/api/downloads/$id").bodyAsText().contains("\"COMPLETED\"")
            if (!completed) delay(20)
        }
        assertTrue(completed, "expected the retried download to run again and complete")
        assertEquals("2", File(tempDir, "attempt").readText().trim())
    }

    @Test
    fun `retrying an unknown download is 404`() = testApplication {
        installRoutes(newService())

        val response = client.post("/api/downloads/does-not-exist/retry")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `retrying a download that is not failed is 409`() = testApplication {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        installRoutes(newService(script))

        val id = createDownload()
        var running = false
        val deadline = System.currentTimeMillis() + 10_000
        while (!running && System.currentTimeMillis() < deadline) {
            running = client.get("/api/downloads/$id").bodyAsText().contains("\"DOWNLOADING\"")
            if (!running) delay(20)
        }
        assertTrue(running, "expected the download to be running")

        val response = client.post("/api/downloads/$id/retry")
        assertEquals(HttpStatusCode.Conflict, response.status)

        client.delete("/api/downloads/$id")
    }

    @Test
    fun `a download can be fetched by id and unknown ids are 404`() = testApplication {
        installRoutes(newService())

        val id = createDownload()

        val found = client.get("/api/downloads/$id")
        assertEquals(HttpStatusCode.OK, found.status)
        assertTrue(found.bodyAsText().contains(id))

        val missing = client.get("/api/downloads/does-not-exist")
        assertEquals(HttpStatusCode.NotFound, missing.status)
    }

    @Test
    fun `deleting an unknown download is 404`() = testApplication {
        installRoutes(newService())

        val response = client.delete("/api/downloads/does-not-exist")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `deleting a running download cancels it`() = testApplication {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        installRoutes(newService(script))

        val id = createDownload()

        var status: Int? = null
        val deadline = System.currentTimeMillis() + 10_000
        while (status != HttpStatusCode.OK.value && System.currentTimeMillis() < deadline) {
            status = client.delete("/api/downloads/$id").status.value
            if (status != HttpStatusCode.OK.value) delay(20)
        }
        assertEquals(HttpStatusCode.OK.value, status)
    }

    @Test
    fun `websocket streams downloads and consumes client frames`() = testApplication {
        val script = fakeYtDlp(tempDir, "echo '[download] Destination: out.mp4'\nexit 0")
        installRoutes(newService(script))
        createDownload()

        val wsClient = createClient { install(ClientWebSockets) }
        wsClient.webSocket("/api/ws") {
            val first = withTimeout(5_000) { incoming.receive() }
            assertTrue(first is Frame.Text, "expected an initial download update")

            send(Frame.Text("hello"))
            send(Frame.Binary(true, byteArrayOf(1)))
            send(Frame.Ping(byteArrayOf(2)))
            send(Frame.Pong(byteArrayOf(3)))
            delay(100)

            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
        }
    }

    @Test
    fun `websocket updates are broadcast to every connected client`() = testApplication {
        val service = newService()
        val updates = installRoutes(service)

        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        val firstUpdate = CompletableDeferred<String>()
        val secondUpdate = CompletableDeferred<String>()

        coroutineScope {
            launch {
                createClient { install(ClientWebSockets) }.use { client ->
                    client.webSocket("/api/ws") {
                        firstReady.complete(Unit)
                        secondReady.await()
                        // Both server-side collectors must be subscribed before emitting.
                        withTimeout(5_000) { updates.subscriptionCount.first { it >= 2 } }
                        service.updateChannel.send(
                            DownloadInfo(
                                url = "https://broadcast.test",
                                targetDirectory = null,
                                format = null,
                                quality = null,
                            )
                        )
                        val frame = withTimeout(5_000) { incoming.receive() }
                        firstUpdate.complete((frame as Frame.Text).readText())
                        close(CloseReason(CloseReason.Codes.NORMAL, "done"))
                    }
                }
            }
            launch {
                createClient { install(ClientWebSockets) }.use { client ->
                    client.webSocket("/api/ws") {
                        secondReady.complete(Unit)
                        firstReady.await()
                        val frame = withTimeout(5_000) { incoming.receive() }
                        secondUpdate.complete((frame as Frame.Text).readText())
                        close(CloseReason(CloseReason.Codes.NORMAL, "done"))
                    }
                }
            }
        }

        assertTrue(withTimeout(5_000) { firstUpdate.await() }.contains("broadcast.test"))
        assertTrue(withTimeout(5_000) { secondUpdate.await() }.contains("broadcast.test"))
    }

    @Test
    fun `filename pattern flows through the REST layer`() = testApplication {
        installRoutes(newService())

        val response = client.post("/api/downloads") {
            contentType(ContentType.Application.Json)
            setBody("""{"url":"https://example.com/v","filenamePattern":"%(id)s %(title)s"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val id = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(response.bodyAsText())?.groupValues?.get(1)
        assertNotNull(id)

        val found = client.get("/api/downloads/$id")
        assertEquals(HttpStatusCode.OK, found.status)
        assertTrue(found.bodyAsText().contains("%(id)s %(title)s"))
    }

    @Test
    fun `embedMetadata flows through the REST layer`() = testApplication {
        installRoutes(newService())

        val response = client.post("/api/downloads") {
            contentType(ContentType.Application.Json)
            setBody("""{"url":"https://example.com/v","embedMetadata":false}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val id = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(response.bodyAsText())?.groupValues?.get(1)
        assertNotNull(id)

        val found = client.get("/api/downloads/$id")
        assertEquals(HttpStatusCode.OK, found.status)
        val body = appJson().parseToJsonElement(found.bodyAsText()) as JsonObject
        assertEquals("false", body["embedMetadata"]?.toString())
    }
}
