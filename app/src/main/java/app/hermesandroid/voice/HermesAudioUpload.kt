package app.hermesandroid.voice

import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.net.PersistentCookieJar
import app.hermesandroid.net.obj
import app.hermesandroid.net.parseHeaders
import app.hermesandroid.net.str
import app.hermesandroid.tr
import java.io.DataInputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Same JSON contract as the dashboard, emitted on OkHttp's worker with bounded memory. */
internal class SpoolBody(private val file: File) : RequestBody() {
    private val size = (file.length() - 44L).also {
        require(it in 2..MAX_PART_PCM.toLong() && it % 2 == 0L) { "Invalid WAV part length" }
    }.toInt()
    private val header = wavHeader(size)
    private fun checkHeader(input: DataInputStream) {
        val original = ByteArray(header.size); input.readFully(original)
        if (!original.contentEquals(header)) throw IOException(tr(R.string.manual_recording_invalid))
    }
    init { DataInputStream(file.inputStream()).use(::checkHeader) }
    private val prefix = """{"data_url":"data:audio/wav;base64,"""
    private val suffix = """","mime_type":"audio/wav"}"""
    override fun contentType() = "application/json".toMediaType()
    override fun isOneShot() = true
    override fun contentLength() = prefix.length + ((size + 44L + 2) / 3) * 4 + suffix.length
    override fun writeTo(sink: BufferedSink) {
        sink.writeUtf8(prefix)
        val borrowed = object : FilterOutputStream(sink.outputStream()) {
            override fun close() {} // finish Base64 padding without closing the HTTP sink
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        }
        Base64.getEncoder().wrap(borrowed).use { encoded ->
            DataInputStream(file.inputStream()).use { input ->
                checkHeader(input)
                encoded.write(header)
                // Never send more than the admitted bytes, even if a cache file changes mid-read.
                val buf = ByteArray(8192); var left = size
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(left, buf.size))
                    if (n <= 0) throw IOException(tr(R.string.manual_recording_invalid))
                    encoded.write(buf, 0, n); left -= n
                }
                if (input.read() != -1) throw IOException(tr(R.string.manual_recording_invalid))
            }
        }
        sink.writeUtf8(suffix)
    }
}

/** Never let the active-dashboard HTTP interceptor or a redirect retarget an audio body. */
internal class HermesAudioUpload(private val graph: AppGraph, private val calls: Call.Factory = http,
                                private val liveCapture: Boolean = false) {
    private val store = graph.store
    private val dashboard = store.activeId
    private val base = store.baseUrl
    private val activeProfile = graph.profile
    private val profile = graph.chat.chatProfile ?: activeProfile
    private val path = graph.client.withProfile("/api/audio/transcribe", profile)
    private val account = store.recordingPrincipal(dashboard)
    val origin: String = org.json.JSONArray(listOf(dashboard, base, account, profile)).toString()
    internal fun verifyTarget() {
        check(dashboard.isNotBlank() && base.isNotBlank() && store.activeId == dashboard && store.baseUrl == base &&
            account != null && store.recordingPrincipal(dashboard) == account &&
            // Navigation can change the visible chat override, not the captured upload URL. An
            // explicit profile switch still revokes it; shelf actions also require the visible scope.
            graph.profile == activeProfile && (liveCapture || (graph.chat.chatProfile ?: graph.profile) == profile) &&
            store.hasCredentials(dashboard)) { tr(R.string.manual_target_changed) }
    }
    init { verifyTarget() }

    /** Credentials are sampled on the main looper with the identity check, before immutable request construction. */
    suspend fun transcribe(file: File): String {
        verifyTarget()
        val body = withContext(Dispatchers.IO) {
            try { SpoolBody(file) } catch (e: Exception) { throw IOException(tr(R.string.manual_recording_invalid), e) }
        }
        verifyTarget()
        val url = (base.trimEnd('/') + path).toHttpUrlOrNull() ?: error(tr(R.string.manual_target_changed))
        val b = Request.Builder().url(url)
        parseHeaders(store.customHeaders).forEach { (k, v) -> b.header(k, v) }
        if (url.isHttps) store.cfAccess.split('\n').takeIf { it.size == 2 && it.all(String::isNotBlank) }?.let {
            b.header("CF-Access-Client-Id", it[0].trim()).header("CF-Access-Client-Secret", it[1].trim())
        }
        val cookies = PersistentCookieJar(store).loadForRequest(url).joinToString("; ") { "${it.name}=${it.value}" }
        val oauth = store.oauthTokens.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).obj()?.str("access_token") }
        check(cookies.isNotBlank() || !oauth.isNullOrBlank()) { tr(R.string.hermesclient_sign_in_again) }
        if (cookies.isNotBlank()) b.header("Cookie", cookies)
        if (!oauth.isNullOrBlank()) b.header("Authorization", "Bearer $oauth")
        verifyTarget()
        val call = calls.newCall(b.post(body).tag(DestinationGuard::class.java, DestinationGuard(::verifyTarget)).build())
        val transcript = suspendCancellableCoroutine<String> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use {
                        if (!it.isSuccessful) throw IOException(tr(R.string.hermesclient_server_error, it.code))
                        val source = it.body.source()
                        if (source.request(2L * 1024 * 1024 + 1)) throw IOException(tr(R.string.hermesclient_unexpected))
                        val obj = Json.parseToJsonElement(source.readUtf8()).obj()
                        obj?.str("error")?.takeIf(String::isNotBlank)?.let { msg -> throw IOException(msg) }
                        (obj?.str("transcript") ?: obj?.str("text"))?.takeIf(String::isNotBlank)
                            ?: throw IOException(tr(R.string.dictation_no_transcript))
                    } }
                    continuation.resumeWith(result)
                }
            })
        }
        verifyTarget()
        return transcript
    }
    private class DestinationGuard(val check: () -> Unit)
    private companion object {
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                // The call might have waited in OkHttp's queue. No credentials or bytes before this check.
                try { checkNotNull(chain.request().tag(DestinationGuard::class.java)).check() }
                catch (e: Exception) { throw IOException(e.message, e) }
                chain.proceed(chain.request())
            }
            .retryOnConnectionFailure(false).callTimeout(210, TimeUnit.SECONDS)
            .readTimeout(210, TimeUnit.SECONDS).build()
    }
}
