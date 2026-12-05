package app.hermesandroid.sessions

import app.hermesandroid.net.readCancellable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class DrawerSearchTransportTest {
    @Test fun cancellingAnInflightSearchClosesTheActualHttpCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().bodyDelay(2,TimeUnit.SECONDS).body("fixture").build()); server.start()
            val call=OkHttpClient().newCall(Request.Builder().url(server.url("/api/sessions/search?q=test&limit=20")).build())
            val job=launch(Dispatchers.IO) { call.readCancellable() }
            assertNotNull(server.takeRequest(4,TimeUnit.SECONDS));job.cancelAndJoin()
            assertTrue(call.isCanceled());assertEquals(1,server.requestCount)
        }
    }
}
