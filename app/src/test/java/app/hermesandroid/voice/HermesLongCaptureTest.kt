package app.hermesandroid.voice

import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowAudioRecord

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class HermesLongCaptureTest {
    private fun until(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (!predicate() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue("Timed out waiting for capture transition", predicate())
    }
    @Test fun recordingPastOldFileQuotaKeepsMicrophoneUntilUserStopsIt() {
        val app = RuntimeEnvironment.getApplication() as HermesApp
        val store = Store(app, false); val graph = AppGraph(app, store); val d = graph.dictation
        store.addDashboard(); store.baseUrl = "https://capture.invalid"; store.username = "fixture"
        store.password = "fixture"; store.cookies = "sid=fixture; Path=/"; store.dictation = "hermes"
        val count = AtomicLong(); val target = 66L * 1024 * 1024; val errors = mutableListOf<String>()
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                if (count.get() >= target) return 0
                count.addAndGet(size.toLong()); return size
            }
        })
        try {
            assertTrue(d.startComposer("large", { fail("partial") }, { fail("final before stop") }, errors::add))
            until { count.get() >= target || errors.isNotEmpty() }
            assertEquals(emptyList<String>(), errors); assertEquals("large", d.composerRecordingId)
            d.cancelComposer("large"); until { !d.micReserved }
            assertTrue(errors.isEmpty())
        } finally { d.cancelComposer("large"); ShadowAudioRecord.clearSource(); graph.scope.cancel() }
    }
    @Test fun physicalCaptureRunsPastTwoMinutesAndReleasesBeforeHttpResponse() {
        val app = RuntimeEnvironment.getApplication() as HermesApp
        val store = Store(app, false); val graph = AppGraph(app, store); val d = graph.dictation
        val count = AtomicLong(); val target = 32_000L * 130
        val request = CountDownLatch(1); val reply = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(requestInfo: RecordedRequest): MockResponse {
                    request.countDown(); reply.await(12, TimeUnit.SECONDS)
                    return MockResponse.Builder().body("""{"transcript":"captured"}""").build()
                }
            }
            server.start(); store.addDashboard(); store.baseUrl = server.url("/").toString(); store.username = "fixture"
            store.password = "fixture"; store.cookies = "sid=onlyA; Path=/"; store.dictation = "hermes"
            ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    if (count.get() >= target) return 0
                    count.addAndGet(size.toLong()); return size
                }
            })
            val finals = mutableListOf<String>(); val errors = mutableListOf<String>()
            try {
                assertTrue(d.startComposer("A", {}, { finals.add(it) }, { errors.add(it) }))
                until { count.get() >= target }; assertEquals("A", d.composerRecordingId)
                assertEquals(0, server.requestCount); assertTrue(finals.isEmpty())
                d.stopComposer("A"); until { d.composerRecordingId == null }
                assertTrue(d.startComposer("B", {}, { fail("B not stopped") }, { errors.add(it) }))
                until { request.count == 0L }; reply.countDown(); until { finals.isNotEmpty() || errors.isNotEmpty() }
                assertEquals(emptyList<String>(), errors); assertEquals(listOf("captured"), finals)
                assertEquals("B", d.composerRecordingId)
                d.cancelComposer("B"); until { d.composerRecordingId == null }
                assertEquals(1, server.requestCount)
                until { app.noBackupFilesDir.resolve("manual-voice").listFiles().orEmpty().isEmpty() }
            } finally { reply.countDown(); ShadowAudioRecord.clearSource(); graph.scope.cancel() }
        }
    }
}
