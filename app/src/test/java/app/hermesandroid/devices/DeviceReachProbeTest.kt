package app.hermesandroid.devices

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class DeviceReachProbeTest {
    private val valid = """{"providers":[{"name":"basic","display_name":"Password","supports_password":true}]}"""

    @Test fun protectedResponsesNeverLeadToAnotherRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (code in listOf(302, 401, 403, 407)) {
                server.enqueue(MockResponse.Builder().code(code).addHeader("Location", server.url("/forbidden").toString()).build())
                assertEquals("HTTP $code", ReachState.Protected, DeviceReachProbe.check(server.url("/").toString()))
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun invalidOrOversizedBodiesNeverProveIdentity() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (body in listOf("<html>login</html>", "{", "{}", "[]", "{\"providers\":{}}", """{"providers":[{}]}""",
                """{"providers":[{"name":"basic","display_name":"B","supports_password":"true"}]}""", valid + " ".repeat(65536))) {
                server.enqueue(MockResponse.Builder().chunkedBody(body, 1024).build())
                assertEquals(ReachState.Unverified, DeviceReachProbe.check(server.url("/").toString()))
            }
            server.enqueue(MockResponse.Builder().code(503).body("""{"detail":"no auth providers registered"}""").build())
            assertEquals(ReachState.Protected, DeviceReachProbe.check(server.url("/").toString()))
            server.enqueue(MockResponse.Builder().code(503).body("gateway down").build())
            assertEquals(ReachState.Unverified, DeviceReachProbe.check(server.url("/").toString()))
        }
    }

    @Test fun neverProbeUrlsThatMightCarrySecrets() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body(valid).build())
            for (url in listOf(server.url("/?token=fixture"), server.url("/#secret"), server.url("/").newBuilder().username("user").password("fixture").build())) {
                assertEquals(ReachState.Unverified, DeviceReachProbe.check(url.toString()))
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun timeoutMeansUnreachableFromThisNetwork() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().headersDelay(4, TimeUnit.SECONDS).body(valid).build())
            assertEquals(ReachState.Unreachable, DeviceReachProbe.check(server.url("/").toString()))
        }
    }

    @Test fun cancellingProbeClosesItsPendingNetworkRead() = runBlocking {
        // Observe the actual peer EOF, not just cancellation of the waiting coroutine.
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4000
            val job = kotlinx.coroutines.CoroutineScope(coroutineContext).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                DeviceReachProbe.check("http://127.0.0.1:${listener.localPort}")
            }
            listener.accept().use { peer ->
                peer.soTimeout = 1000
                val reader = peer.getInputStream().bufferedReader()
                assertTrue(reader.readLine().startsWith("GET /api/auth/providers "))
                while (!reader.readLine().isNullOrEmpty()) { /* drain headers */ }
                job.cancel()
                assertEquals(-1, reader.read())
                job.join()
                assertTrue(job.isCancelled)
            }
        }
    }

    @Test fun onlyPublicDiscoveryIsRequestedAndCookiesAreNeverReplayed() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "hermes_session_at=fixture; Path=/").body(valid).build()) }
            repeat(2) {
                assertEquals(ReachState.Online, DeviceReachProbe.check(server.url("/prefix/").toString()))
                val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("GET", request.method)
                assertEquals("/prefix/api/auth/providers", request.url.encodedPath)
                assertNull(request.url.query)
                assertTrue(request.headers.names().all { it.lowercase() in setOf("host", "connection", "accept-encoding", "user-agent") })
            }
            assertEquals(2, server.requestCount)
        }
    }
}
