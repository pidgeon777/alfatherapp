package app.hermesandroid.voice

import app.hermesandroid.HermesApp
import app.hermesandroid.AppGraph
import app.hermesandroid.login.VerifiedConnection
import app.hermesandroid.net.Store
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class HermesAudioUploadTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    @Test fun recoveryRequiresTheVerifiedOAuthSubjectBoundToThisSlot() {
        fun token(provider: String, user: String, access: String) =
            """{"provider":"$provider","user_id":"$user","access_token":"$access"}"""
        val s = Store(app, false)
        val original = token("work", "alice", "fixture")
        val id = s.commitConnection(null, VerifiedConnection(
            "https://fixture.invalid", "alice", "", "", "", "", original), true)
        val graph = AppGraph(app, s)
        val target = HermesAudioUpload(graph)
        s.oauthTokens = token("work", "alice", "renewed")
        target.verifyTarget()
        for (invalid in listOf(token("home", "alice", "other"), token("work", "bob", "other"), token("work", "alice", ""))) {
            s.oauthTokens = invalid
            assertNull(s.currentOAuthIdentity(id))
            assertNull("Cannot claim a saved WAV with an unverified credential", s.recordingPrincipal(id))
            assertTrue(runCatching { target.verifyTarget() }.isFailure)
            assertTrue(runCatching { HermesAudioUpload(graph) }.isFailure)
        }
    }

    @Test fun activeDeviceBindingCookiesAndRedirects() = runBlocking {
        MockWebServer().use { a -> MockWebServer().use { b ->
            a.start(); b.start()
            val s = Store(app, false); val graph = AppGraph(app, s)
            val id = s.addDashboard(); val url = a.url("/").toString()
            s.baseUrl = url; s.username = "fixture"; s.password = "fixture"; s.cookies = "sid=onlyA; Path=/"
            val upload = HermesAudioUpload(graph)
            val file = File.createTempFile("wav", ".wav", app.cacheDir).apply { writeBytes(wav(ByteArray(8192))) }
            try {
                a.enqueue(MockResponse.Builder().body("""{"transcript":"hello"}""").build())
                assertEquals("hello", upload.transcribe(file))
                val req = a.takeRequest(); assertEquals("/api/audio/transcribe", req.url.encodedPath)
                assertEquals("sid=onlyA", req.headers["Cookie"]); assertEquals("POST", req.method)
                a.enqueue(MockResponse.Builder().code(307).addHeader("Location", b.url("/").toString()).build())
                assertTrue(runCatching { upload.transcribe(file) }.isFailure)
                s.baseUrl = b.url("/").toString(); assertTrue(runCatching { upload.transcribe(file) }.isFailure)
                s.addDashboard(); s.baseUrl = url; s.password = "other"; s.username = "other"
                assertTrue(runCatching { upload.transcribe(file) }.isFailure)
                assertEquals(2, a.requestCount); assertEquals(0, b.requestCount)
                s.activeId = id; s.baseUrl = url
                a.takeRequest() // redirect request to the original device
                a.enqueue(MockResponse.Builder().bodyDelay(400, TimeUnit.MILLISECONDS).body("""{"text":"late"}""").build())
                val late = async(Dispatchers.IO) { runCatching { upload.transcribe(file) } }
                assertNotNull(a.takeRequest(5, TimeUnit.SECONDS)); s.activeId = ""
                assertTrue("Unverifiable identity when STT returns", late.await().isFailure)
            } finally { file.delete() }
        } }; Unit
    }
}
