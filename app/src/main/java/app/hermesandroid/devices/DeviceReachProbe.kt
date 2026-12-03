package app.hermesandroid.devices

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal enum class ReachState { Unverified, Online, Connected, Protected, Unreachable }

/** A separate transport: no dashboard client, session, headers, login or WebSocket. */
internal object DeviceReachProbe {
    private val http = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        // A direct 407 otherwise becomes a ProtocolException before the callback sees it.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            when (response.code) {
                407 -> response.newBuilder().code(403).build()
                503 -> response.newBuilder().removeHeader("Retry-After").build()
                else -> response
            }
        }
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).callTimeout(3, TimeUnit.SECONDS)
        .build()

    private const val BODY_LIMIT = 16_384L

    private fun classify(response: Response): ReachState {
        if (response.code in 300..399 || response.code in setOf(401, 403, 407)) return ReachState.Protected
        if (response.code != 200 && response.code != 503) return ReachState.Unverified
        val source = response.body.source()
        if (response.body.contentLength() > BODY_LIMIT || source.request(BODY_LIMIT + 1)) return ReachState.Unverified
        val body = try { Json.parseToJsonElement(source.readUtf8()) as? JsonObject } catch (_: SerializationException) { null }
            ?: return ReachState.Unverified
        if (response.code == 503) return if (body["detail"] == JsonPrimitive("no auth providers registered")) ReachState.Protected else ReachState.Unverified
        val providers = body["providers"] as? JsonArray ?: return ReachState.Unverified
        val valid = providers.all { item ->
            val provider = item as? JsonObject ?: return@all false
            fun text(key: String) = (provider[key] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true
            val supports = provider["supports_password"] as? JsonPrimitive
            text("name") && text("display_name") && supports != null && !supports.isString && supports.booleanOrNull != null
        }
        return if (valid) ReachState.Online else ReachState.Unverified
    }

    suspend fun check(base: String): ReachState {
        val url = base.toHttpUrlOrNull() ?: return ReachState.Unverified
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return ReachState.Unverified
        val endpoint = url.newBuilder().apply {
            if (url.encodedPath.endsWith('/')) removePathSegment(url.pathSegments.lastIndex)
        }.addPathSegments("api/auth/providers").build()
        val call = http.newCall(Request.Builder().url(endpoint).get().build())
        return suspendCancellableCoroutine { result ->
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // OkHttp reports HTTPS CONNECT authentication challenges as a tunnel failure.
                    result.resume(if (e.message == "Failed to authenticate with proxy") ReachState.Protected else ReachState.Unreachable)
                }
                override fun onResponse(call: Call, response: Response) {
                    val state = try { response.use(::classify) } catch (_: IOException) { ReachState.Unreachable }
                    result.resume(state)
                }
            })
        }
    }
}
