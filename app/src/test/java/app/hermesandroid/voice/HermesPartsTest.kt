package app.hermesandroid.voice

import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
class HermesPartsTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private fun until(p: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (!p() && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue("Timed out waiting for fixture", p())
    }

    private enum class Case { ORDER, SILENCE, ERROR, ACCOUNT, BEFORE_SEND, CANCEL, LOW_SPACE, CORRUPT, REFRESH, SUBJECT, UNAUTHORIZED, NETWORK }

    @Test fun orderedWavRequestsProduceJustOneFinal() = exercise(Case.ORDER)
    @Test fun silentMiddleNeverPublishesPrefix() = exercise(Case.SILENCE)
    @Test fun refreshedOauthTokenForSamePrincipalCompletesNormally() = exercise(Case.REFRESH)
    @Test fun replacedOauthSubjectNeverReceivesAnotherPart() = exercise(Case.SUBJECT)
    @Test fun unauthorizedMiddleRetainsCompleteAudioForExplicitRetry() = exercise(Case.UNAUTHORIZED)
    @Test fun networkOutcomeUnknownRetainsAudioUntilExplicitDiscard() = exercise(Case.NETWORK)
    @Test fun failedMiddleNeverPublishesPrefix() = exercise(Case.ERROR)
    @Test fun changedAccountWhileFirstReplyPendingStopsAllRemainingParts() = exercise(Case.ACCOUNT)
    @Test fun changedAccountBeforeStopSendsNoAudio() = exercise(Case.BEFORE_SEND)
    @Test fun cancelInFlightNeverPublishesOrSendsAnotherPart() = exercise(Case.CANCEL)
    @Test fun diskReserveExhaustionIsAnExplicitFailureWithoutUpload() = exercise(Case.LOW_SPACE)
    @Test fun truncatedEvenLengthPartCannotMasqueradeAsComplete() = exercise(Case.CORRUPT)

    @Test fun failedDurableHandoffKeepsAudioAndCheckpointUntilReviewedAfterRestart() = runBlocking {
        val store = Store(app, false)
        store.addDashboard(); store.baseUrl = "https://fixture.invalid"; store.username = "fixture"
        store.password = "fixture"; store.cookies = "sid=fixture; Path=/"
        val graph = AppGraph(app, store)
        val calls = AtomicInteger()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"transcript":"Words survive the failed handoff"}""".toResponseBody()).build()
        }.build()
        val target = HermesAudioUpload(graph, transport); val recovery = RecordingRecovery(app, target)
        val spool = CaptureSpool(app.cacheDir); spool.append(ByteArray(8192) { 16 }, 8192); spool.sealPart()
        val entry = recovery.prepare(spool, "job-origin"); recovery.unlock(entry)
        val failed = runCatching { recovery.retry(entry.id) { throw java.io.IOException("Simulated disk failure") } }
        assertTrue(failed.exceptionOrNull() is java.io.IOException)
        val reopened = RecordingRecovery(app, HermesAudioUpload(graph, transport))
        assertEquals(entry.id, reopened.list().single().id); assertEquals(1, calls.get())
        val review = mutableListOf<String>(); reopened.retry(entry.id, review::add)
        assertEquals(listOf("Words survive the failed handoff"), review)
        assertTrue(reopened.list().isEmpty()); assertEquals("Checkpoint must not be uploaded twice", 1, calls.get())
        graph.scope.cancel()
    }

    private fun exercise(case: Case) {
        val store = Store(app, false); val graph = AppGraph(app, store)
        store.addDashboard(); store.baseUrl = "https://capture.invalid"; store.username = "fixture"
        store.password = "fixture"; store.cookies = "sid=fixture; Path=/"
        fun oauth(token: String) = """{"provider":"fixture","user_id":"subject","access_token":"$token"}"""
        if (case == Case.REFRESH || case == Case.SUBJECT) store.oauthTokens = oauth("old")
        val fullParts = if (case == Case.ORDER) 8 else 2
        val pcmBytes = fullParts * MAX_PART_PCM + 8192
        val recorded = AtomicInteger(); val calls = AtomicInteger(); val released = AtomicInteger()
        val finals = mutableListOf<String>(); val errors = mutableListOf<String>(); val partials = mutableListOf<String>()
        val retryAdmitted = CountDownLatch(1); val retryReply = CountDownLatch(1)
        val reply = CountDownLatch(1); val sizes = mutableListOf<Int>()
        fun value(pos: Int) = (1 + pos / MAX_PART_PCM).toByte()
        // Application interceptor returns before DNS, sockets, TLS or HTTP I/O.
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            check(released.get() == 1)
            val number = calls.incrementAndGet()
            if (case == Case.ORDER) {
                val body = checkNotNull(chain.request().body); val buf = Buffer(); body.writeTo(buf)
                check(buf.size == body.contentLength() && buf.size < 6L * 1024 * 1024)
                val obj = Json.parseToJsonElement(buf.readUtf8()).jsonObject
                val wav = Base64.getDecoder().decode(obj.getValue("data_url").jsonPrimitive.content.substringAfter(','))
                val hdr = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
                check(hdr.getInt(4) == wav.size - 8 && hdr.getInt(40) == wav.size - 44)
                check(wav.copyOfRange(0, 44).contentEquals(wavHeader(wav.size - 44)))
                val start = sizes.sum(); sizes.add(wav.size - 44)
                for (i in 44 until wav.size) check(wav[i] == value(start + i - 44))
            }
            if (number == 1 && case in setOf(Case.CANCEL, Case.ACCOUNT, Case.REFRESH, Case.SUBJECT)) check(reply.await(12, TimeUnit.SECONDS))
            if (case == Case.UNAUTHORIZED && number == 3) { retryAdmitted.countDown(); check(retryReply.await(12, TimeUnit.SECONDS)) }
            if (case == Case.NETWORK && number == 2) throw java.io.IOException("synthetic response lost")
            val words = if (number == 2 && case == Case.SILENCE) "" else " part$number "
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (number == 2 && case == Case.UNAUTHORIZED) 401 else if (number == 2 && case == Case.ERROR) 503 else 200).message("fixture")
                .body("""{"ok":true,"transcript":"$words"}""".toResponseBody()).build()
        }.build()
        val events = CaptureEvents(partials::add, finals::add, errors::add, {}, { released.incrementAndGet() })
        lateinit var spool: CaptureSpool
        val capture = HermesCapture(graph, app, events, HermesAudioUpload(graph, transport), jobId = "job-a") { cache ->
            CaptureSpool(cache) { if (case == Case.LOW_SPACE && recorded.get() > 256 * 1024) 4096L else it.usableSpace }.also { spool = it }
        }
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                val pos = recorded.get(); val n = minOf(size, pcmBytes - pos)
                for (i in 0 until n) bytes[offset + i] = value(pos + i)
                recorded.addAndGet(n); return n
            }
        })
        try {
            capture.start(); until { recorded.get() == pcmBytes || errors.isNotEmpty() }
            assertEquals(0, calls.get()); assertTrue(finals.isEmpty()); assertTrue(partials.isEmpty())
            if (case == Case.CORRUPT) java.io.RandomAccessFile(spool.part(0), "rw").use { it.setLength(1024) }
            if (case == Case.BEFORE_SEND) store.username = "replacement"
            capture.stop()
            if (case in setOf(Case.CANCEL, Case.ACCOUNT, Case.REFRESH, Case.SUBJECT)) {
                until { calls.get() == 1 }; assertEquals(1, released.get())
                when (case) {
                    Case.CANCEL -> capture.cancel()
                    Case.REFRESH -> store.oauthTokens = oauth("new")
                    Case.SUBJECT -> store.oauthTokens = oauth("new").replace("subject", "other-account")
                    else -> store.username = "replacement"
                }
                reply.countDown()
            }
            until { if (case == Case.CANCEL) released.get() != 0 && !spool.dir.exists() else finals.isNotEmpty() || errors.isNotEmpty() }
            assertEquals(1, released.get()); assertTrue(partials.isEmpty())
            if (case == Case.ORDER) {
                assertEquals(List(fullParts) { MAX_PART_PCM } + 8192, sizes)
                assertEquals(listOf((1..fullParts + 1).joinToString(" ") { "part$it" }), finals); assertTrue(errors.isEmpty())
            } else if (case == Case.REFRESH) {
                assertEquals(listOf("part1 part2 part3"), finals); assertTrue(errors.isEmpty())
            } else {
                assertTrue("No truncated final: $finals", finals.isEmpty())
                assertEquals(if (case == Case.CANCEL) 0 else 1, errors.size)
                when (case) {
                    Case.LOW_SPACE, Case.BEFORE_SEND, Case.CORRUPT -> assertEquals(0, calls.get())
                    Case.ACCOUNT, Case.CANCEL, Case.SUBJECT -> assertEquals(1, calls.get())
                    Case.SILENCE, Case.ERROR, Case.UNAUTHORIZED, Case.NETWORK -> assertEquals(2, calls.get())
                }
            }
            if (case in setOf(Case.ORDER, Case.REFRESH, Case.LOW_SPACE, Case.CANCEL)) until { !spool.dir.exists() }
            if (case == Case.UNAUTHORIZED || case == Case.NETWORK) {
                assertEquals("All three sealed WAVs survive STT failure in private durable storage", 3,
                    spool.dir.walk().count { it.extension == "wav" })
                assertTrue(errors.single().contains("saved privately")); assertEquals(2, calls.get())
                // Fresh service: disk manifest, not in-memory session state. Observation never resends.
                val entry = runBlocking { graph.dictation.recoverableRecordings().single() }
                assertEquals("job-a", entry.jobId); assertEquals(3L, entry.parts)
                store.username = "replacement"
                runBlocking {
                    assertTrue(graph.dictation.recoverableRecordings().isEmpty())
                    assertTrue(runCatching { graph.dictation.retryRecording(entry.id) { fail("wrong account") } }.isFailure)
                    assertTrue(runCatching { graph.dictation.discardRecording(entry.id) }.isFailure)
                }
                store.username = "fixture"; assertEquals(2, calls.get())
                runBlocking {
                    if (case == Case.NETWORK) graph.dictation.discardRecording(entry.id)
                    else {
                        val fresh = RecordingRecovery(app, HermesAudioUpload(graph, transport))
                        val duplicate = async(Dispatchers.IO) {
                            check(retryAdmitted.await(12, TimeUnit.SECONDS))
                            try {
                                assertTrue(runCatching { fresh.retry(entry.id) { fail("duplicate") } }.isFailure)
                                assertTrue(runCatching { fresh.discard(entry.id) }.isFailure)
                                assertTrue(fresh.list().isEmpty())
                            } finally { retryReply.countDown() }
                        }
                        val recovered = mutableListOf<String>()
                        fresh.retry(entry.id, recovered::add); duplicate.await()
                        assertEquals(listOf("part1 part3 part4"), recovered)
                    }
                    assertTrue(graph.dictation.recoverableRecordings().isEmpty())
                }
                assertEquals(if (case == Case.NETWORK) 2 else 4, calls.get()); assertFalse(spool.dir.exists())
            }
        } finally { reply.countDown(); capture.cancel(); ShadowAudioRecord.clearSource(); graph.scope.cancel() }
    }
}
