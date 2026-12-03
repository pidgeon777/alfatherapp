package app.hermesandroid.route

import app.hermesandroid.login.*
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ConnectionAttemptTest {
    @Test fun changingPortOrAccountDropsPrivateFormValues() {
        val f = ConnectionForm("https://example.test:444", "alice", "proxy", "secret", "X-Api: old")
        f.pass = "typed"
        f.url = "https://example.test:443"
        assertEquals(listOf("", "", "", ""), listOf(f.pass, f.cfId, f.cfSecret, f.headers))
        f.changeHeaders("X-Api: new"); f.pass = "second"; f.user = "bob"
        assertEquals("", f.pass); assertEquals("", f.headers)
    }

    @Test fun verifiedPasswordUsesOnlySubmittedHeadersAndReturnsTheNewCookie() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("{}").addHeader("Set-Cookie", "sid=new-session; Path=/; HttpOnly").build())
            val f = ConnectionForm(server.url("/").toString(), "new-account", "", "", "X-Api: fresh")
            f.pass = "new-password"
            val result = ConnectionAttempt(f).password()
            val req = server.takeRequest()
            assertEquals("/auth/password-login", req.url.encodedPath)
            assertEquals("fresh", req.headers["X-Api"])
            assertNull(req.headers["Authorization"]); assertNull(req.headers["Cookie"])
            assertTrue(result.cookies.startsWith("sid=new-session")); assertEquals("", result.oauth)
        }; Unit
    }

    @Test fun aProxyRedirectNeverReceivesCredentials() = runBlocking {
        MockWebServer().use { source -> MockWebServer().use { other ->
            other.start(); source.start()
            source.enqueue(MockResponse.Builder().code(307).addHeader("Location", other.url("/elsewhere").toString()).build())
            val f = ConnectionForm(source.url("/").toString(), "alice", "", "", "X-Api: supplied")
            f.pass = "fresh"
            assertTrue(runCatching { ConnectionAttempt(f).password() }.isFailure)
            assertEquals(1, source.requestCount); assertEquals(0, other.requestCount)
            assertEquals(null, source.takeRequest().headers["Cookie"])
        } }; Unit
    }
}
