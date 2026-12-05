package dev.codcow.kasirku

import dev.codcow.kasirku.core.data.di.BASE_URL
import dev.codcow.kasirku.core.data.di.DataModule
import dev.codcow.kasirku.core.data.di.FALLBACK_BASE_URL
import dev.codcow.kasirku.core.data.remote.BaseUrlFailoverInterceptor
import dev.codcow.kasirku.core.data.remote.BaseUrlManager
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BaseUrlFailoverTest {

    private class LocalHttpServer(
        private val handler: (method: String, pathAndQuery: String, auth: String?, body: String) -> Triple<Int, String, String>
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val url: String = "http://127.0.0.1:${serverSocket.localPort}/"

        private val acceptThread = thread(isDaemon = true, name = "test-http-${serverSocket.localPort}") {
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { handle(socket) }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLineCrlf(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val pathAndQuery = parts[1]

                var auth: String? = null
                var contentLength = 0
                while (true) {
                    val headerLine = readLineCrlf(input) ?: break
                    if (headerLine.isEmpty()) break
                    val colon = headerLine.indexOf(':')
                    if (colon > 0) {
                        val name = headerLine.substring(0, colon).trim()
                        val value = headerLine.substring(colon + 1).trim()
                        if (name.equals("Authorization", ignoreCase = true)) auth = value
                        if (name.equals("Content-Length", ignoreCase = true)) contentLength = value.toIntOrNull() ?: 0
                    }
                }

                val bodyBytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bodyBytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                val body = String(bodyBytes, 0, read, Charsets.UTF_8)

                val (status, contentType, respBody) = handler(method, pathAndQuery, auth, body)
                val respBytes = respBody.toByteArray(Charsets.UTF_8)
                val out = s.getOutputStream()
                val header = buildString {
                    append("HTTP/1.1 ").append(status).append(" Test\r\n")
                    append("Content-Type: ").append(contentType).append("\r\n")
                    append("Content-Length: ").append(respBytes.size).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (!method.equals("HEAD", ignoreCase = true)) {
                    out.write(respBytes)
                }
                out.flush()
            }
        }

        private fun readLineCrlf(input: BufferedInputStream): String? {
            val buf = ByteArrayOutputStream()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.US_ASCII.name())
                if (b == '\n'.code) {
                    val bytes = buf.toByteArray()
                    val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.US_ASCII)
                }
                buf.write(b)
                prev = b
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            acceptThread.join(1000)
        }
    }

    private fun unusedLocalUrl(): String {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        return "http://127.0.0.1:$port/"
    }

    private fun clientFor(
        manager: BaseUrlManager,
        onFailover: (String) -> Unit = {}
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(BaseUrlFailoverInterceptor(manager) { from, to, reason ->
            onFailover("$from->$to ($reason)")
        })
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    @Test
    fun defaultManagerUsesPrimaryAndHerokuFallback() {
        val manager = DataModule.provideBaseUrlManager()
        assertEquals(BASE_URL.toHttpUrl(), manager.currentBaseUrl)
        assertEquals(
            listOf(FALLBACK_BASE_URL.toHttpUrl()),
            manager.fallbackCandidatesFor(manager.currentBaseUrl)
        )
        assertEquals(
            "https://ecashier-multi-api-21c725c8fbac.herokuapp.com/".toHttpUrl(),
            FALLBACK_BASE_URL.toHttpUrl()
        )
    }

    @Test
    fun switchesToFallbackWhenPrimaryIsUnreachableAndStaysOnFallback() {
        val deadPrimary = unusedLocalUrl()
        val fallbackHits = AtomicInteger(0)
        val seenPath = AtomicReference<String>()
        val seenAuth = AtomicReference<String>()

        LocalHttpServer { _, pathAndQuery, auth, _ ->
            fallbackHits.incrementAndGet()
            seenPath.set(pathAndQuery)
            seenAuth.set(auth)
            Triple(200, "application/json", """{"ok":true}""")
        }.use { fallback ->
            val manager = BaseUrlManager(deadPrimary, listOf(fallback.url))
            val events = mutableListOf<String>()
            val client = clientFor(manager) { events += it }

            val request1 = Request.Builder()
                .url("${deadPrimary}api/menus?limit=20&page=1")
                .header("Authorization", "Bearer token-123")
                .get()
                .build()

            client.newCall(request1).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("""{"ok":true}""", resp.body?.string())
            }

            assertEquals("/api/menus?limit=20&page=1", seenPath.get())
            assertEquals("Bearer token-123", seenAuth.get())
            assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)
            assertEquals(1, events.size)

            // Subsequent calls targeting the original primary URL go straight to fallback
            val request2 = Request.Builder()
                .url("${deadPrimary}api/categories/")
                .get()
                .build()
            client.newCall(request2).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(2, fallbackHits.get())
            assertEquals("/api/categories/", seenPath.get())
            assertEquals(1, events.size) // no duplicate switch event
        }
    }

    @Test
    fun switchesToFallbackOn502_503_504_522AndHtmlApiResponse() {
        val failureModes = listOf(
            Triple(502, "text/plain", "Bad Gateway"),
            Triple(503, "text/plain", "Service Unavailable"),
            Triple(504, "text/plain", "Gateway Timeout"),
            Triple(522, "text/html", "<html>Origin Timed Out</html>"),
            Triple(200, "text/html; charset=utf-8", "<html>Domain Suspended</html>")
        )

        for (failure in failureModes) {
            val primaryHits = AtomicInteger(0)
            val fallbackHits = AtomicInteger(0)

            LocalHttpServer { _, _, _, _ ->
                primaryHits.incrementAndGet()
                failure
            }.use { primary ->
                LocalHttpServer { _, _, _, _ ->
                    fallbackHits.incrementAndGet()
                    Triple(200, "application/json", """{"source":"fallback"}""")
                }.use { fallback ->
                    val manager = BaseUrlManager(primary.url, listOf(fallback.url))
                    val client = clientFor(manager)

                    val req = Request.Builder().url("${primary.url}api/menus").get().build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("Expected failover for $failure", 200, resp.code)
                        assertEquals("""{"source":"fallback"}""", resp.body?.string())
                    }
                    assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)
                    assertEquals(1, primaryHits.get())
                    assertEquals(1, fallbackHits.get())

                    // Next request skips primary completely
                    client.newCall(req).execute().use { resp ->
                        assertEquals(200, resp.code)
                    }
                    assertEquals(1, primaryHits.get())
                    assertEquals(2, fallbackHits.get())
                }
            }
        }
    }

    @Test
    fun doesNotFailoverOnValidClientApiErrorsLike401Or404() {
        for (code in listOf(400, 401, 403, 404, 422)) {
            val fallbackHits = AtomicInteger(0)
            LocalHttpServer { _, _, _, _ ->
                Triple(code, "application/json", """{"error":"client"}""")
            }.use { primary ->
                LocalHttpServer { _, _, _, _ ->
                    fallbackHits.incrementAndGet()
                    Triple(200, "application/json", """{"ok":true}""")
                }.use { fallback ->
                    val manager = BaseUrlManager(primary.url, listOf(fallback.url))
                    val client = clientFor(manager)

                    val req = Request.Builder().url("${primary.url}api/auth/login").get().build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals(code, resp.code)
                    }
                    assertEquals(primary.url.toHttpUrl(), manager.currentBaseUrl)
                    assertEquals(0, fallbackHits.get())
                }
            }
        }
    }

    @Test
    fun replaysPostBodyToFallbackWhenPrimaryIsDown() {
        val deadPrimary = unusedLocalUrl()
        val seenBody = AtomicReference<String>()

        LocalHttpServer { method, _, _, body ->
            assertEquals("POST", method)
            seenBody.set(body)
            Triple(200, "application/json", """{"token":"abc"}""")
        }.use { fallback ->
            val manager = BaseUrlManager(deadPrimary, listOf(fallback.url))
            val client = clientFor(manager)
            val payload = """{"phone_number":"08123456789","password":"secret"}"""

            val req = Request.Builder()
                .url("${deadPrimary}api/auth/login")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("""{"token":"abc"}""", resp.body?.string())
            }
            assertEquals(payload, seenBody.get())
            assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)
        }
    }

    @Test
    fun doesNotRetryMutatingPostOn500ButRetriesGetOn500() {
        val fallbackHits = AtomicInteger(0)

        LocalHttpServer { _, _, _, _ ->
            Triple(500, "application/json", """{"error":"boom"}""")
        }.use { primary ->
            LocalHttpServer { _, _, _, _ ->
                fallbackHits.incrementAndGet()
                Triple(200, "application/json", """{"ok":true}""")
            }.use { fallback ->
                val manager = BaseUrlManager(primary.url, listOf(fallback.url))
                val client = clientFor(manager)

                val postReq = Request.Builder()
                    .url("${primary.url}api/transactions/create")
                    .post("""{"total":10000}""".toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(postReq).execute().use { resp ->
                    assertEquals(500, resp.code)
                }
                assertEquals(0, fallbackHits.get())
                assertEquals(primary.url.toHttpUrl(), manager.currentBaseUrl)

                val getReq = Request.Builder().url("${primary.url}api/menus").get().build()
                client.newCall(getReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
                assertEquals(1, fallbackHits.get())
                assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)
            }
        }
    }

    @Test
    fun startupWarmupHeadSwitchesToFallbackEvenWhenRootReturns404() {
        val deadPrimary = unusedLocalUrl()

        LocalHttpServer { method, path, _, _ ->
            if (method == "HEAD" && path == "/") {
                Triple(404, "text/plain", "")
            } else {
                Triple(200, "application/json", """{"menus":[]}""")
            }
        }.use { fallback ->
            val manager = BaseUrlManager(deadPrimary, listOf(fallback.url))
            val client = clientFor(manager)

            // Same warm-up request MyApplication.onCreate() fires
            client.newCall(Request.Builder().url(deadPrimary).head().build()).execute().close()
            assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)

            // First real API call hits fallback immediately
            client.newCall(Request.Builder().url("${deadPrimary}api/menus").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("""{"menus":[]}""", resp.body?.string())
            }
        }
    }

    @Test
    fun switchesBackToPrimaryIfFallbackLaterFails() {
        val primaryHealthy = AtomicReference(false)
        val fallbackHealthy = AtomicReference(true)

        LocalHttpServer { _, _, _, _ ->
            if (primaryHealthy.get()) Triple(200, "application/json", """{"host":"primary"}""")
            else Triple(503, "text/plain", "down")
        }.use { primary ->
            LocalHttpServer { _, _, _, _ ->
                if (fallbackHealthy.get()) Triple(200, "application/json", """{"host":"fallback"}""")
                else Triple(503, "text/plain", "down")
            }.use { fallback ->
                val manager = BaseUrlManager(primary.url, listOf(fallback.url))
                val client = clientFor(manager)
                val req = Request.Builder().url("${primary.url}api/warung/").get().build()

                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("""{"host":"fallback"}""", resp.body?.string())
                }
                assertEquals(fallback.url.toHttpUrl(), manager.currentBaseUrl)

                // Primary recovers while fallback goes down
                primaryHealthy.set(true)
                fallbackHealthy.set(false)

                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("""{"host":"primary"}""", resp.body?.string())
                }
                assertEquals(primary.url.toHttpUrl(), manager.currentBaseUrl)
            }
        }
    }

    @Test
    fun keepsPrimaryActiveAndThrowsWhenBothPrimaryAndFallbackAreUnreachable() {
        val deadPrimary = unusedLocalUrl()
        val deadFallback = unusedLocalUrl()
        val manager = BaseUrlManager(deadPrimary, listOf(deadFallback))
        val client = clientFor(manager)

        try {
            client.newCall(Request.Builder().url("${deadPrimary}api/menus").get().build()).execute().close()
            fail("Expected IOException when both endpoints are unreachable")
        } catch (e: IOException) {
            assertTrue("Fallback failure should be recorded as suppressed", e.suppressed.isNotEmpty())
        }
        assertEquals(deadPrimary.toHttpUrl(), manager.currentBaseUrl)
    }

    @Test
    fun doesNotReplayOneShotRequestBody() {
        val fallbackHits = AtomicInteger(0)

        LocalHttpServer { _, _, _, _ ->
            Triple(503, "text/plain", "down")
        }.use { primary ->
            LocalHttpServer { _, _, _, _ ->
                fallbackHits.incrementAndGet()
                Triple(200, "application/json", """{"ok":true}""")
            }.use { fallback ->
                val manager = BaseUrlManager(primary.url, listOf(fallback.url))
                val client = clientFor(manager)
                val oneShotBody = object : RequestBody() {
                    override fun isOneShot(): Boolean = true
                    override fun contentType(): MediaType = "application/json".toMediaType()
                    override fun writeTo(sink: BufferedSink) {
                        sink.writeUtf8("""{"oneShot":true}""")
                    }
                }

                val req = Request.Builder().url("${primary.url}api/menus/create").post(oneShotBody).build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(503, resp.code)
                }
                assertEquals(0, fallbackHits.get())
                assertEquals(primary.url.toHttpUrl(), manager.currentBaseUrl)
            }
        }
    }

    @Test
    fun leavesExternalHostsUntouched() {
        val deadPrimary = unusedLocalUrl()
        val deadFallback = unusedLocalUrl()

        LocalHttpServer { _, _, _, _ ->
            Triple(200, "image/png", "png-bytes")
        }.use { external ->
            val manager = BaseUrlManager(deadPrimary, listOf(deadFallback))
            val client = clientFor(manager)

            client.newCall(Request.Builder().url("${external.url}menu-photo.png").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("png-bytes", resp.body?.string())
            }
            assertEquals(deadPrimary.toHttpUrl(), manager.currentBaseUrl)
        }
    }

    @Test
    fun rewritesUrlPreservingEncodedPathAndQuery() {
        val rewritten = BaseUrlFailoverInterceptor.rewriteUrl(
            original = "https://kasirku-app.my.id/api/menus/search/Es%20Teh?limit=10&sort=asc".toHttpUrl(),
            fromBase = BASE_URL.toHttpUrl(),
            toBase = FALLBACK_BASE_URL.toHttpUrl()
        )
        assertEquals(
            "https://ecashier-multi-api-21c725c8fbac.herokuapp.com/api/menus/search/Es%20Teh?limit=10&sort=asc",
            rewritten.toString()
        )
    }
}
