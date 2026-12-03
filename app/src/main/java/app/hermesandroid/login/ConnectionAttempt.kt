package app.hermesandroid.login

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.net.*
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private fun address(raw: String) = raw.trim().let { if ("://" in it) it else "http://$it" }.toHttpUrlOrNull()?.takeIf {
    it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
}

/** A form never inherits a secret across a change of endpoint or account. */
open class ConnectionForm(url: String = "", user: String = "", cfId: String = "", cfSecret: String = "", headers: String = "") {
    private var endpoint by mutableStateOf(url)
    private var account by mutableStateOf(user)
    var pass by mutableStateOf("")
    var headers by mutableStateOf(headers)
        private set
    var cfId by mutableStateOf(cfId)
        private set
    var cfSecret by mutableStateOf(cfSecret)
        private set
    var url: String
        get() = endpoint
        set(v) { if (endpoint != v) clearPrivate(); endpoint = v }
    var user: String
        get() = account
        set(v) { if (account != v) clearPrivate(); account = v }
    fun changeId(v: String) { if (v != cfId) { pass = ""; headers = ""; cfSecret = "" }; cfId = v }
    fun changeSecret(v: String) { if (v != cfSecret) { pass = ""; headers = "" }; cfSecret = v }
    fun changeHeaders(v: String) { if (v != headers) pass = ""; headers = v }
    protected fun seed(url: String, user: String, cf: String, headers: String) {
        endpoint = url; account = user; pass = ""
        cfId = cf.substringBefore('\n'); cfSecret = cf.substringAfter('\n', ""); this.headers = headers
    }
    private fun clearPrivate() { pass = ""; headers = ""; cfId = ""; cfSecret = "" }
}

/** An immutable, uncredentialed transport for a single proposed binding. Never uses the live
 * client's cookie jar, OAuth refresh or dynamic Store. Don't follow an authentication redirect. */
class ConnectionAttempt(form: ConnectionForm) {
    val url = requireNotNull(address(form.url)) { "Invalid HTTP(S) URL" }.toString().trimEnd('/')
    val user = form.user.trim()
    private val pass = form.pass
    val headers = form.headers
    val cf = if (form.cfId.isNotBlank() && form.cfSecret.isNotBlank()) form.cfId.trim() + "\n" + form.cfSecret.trim() else ""

    private suspend fun request(path: String, payload: JsonObject? = null): Pair<JsonObject, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url + path)
        parseHeaders(headers).forEach { (k, v) -> req.header(k, v) }
        if (url.startsWith("https://") && cf.isNotEmpty()) {
            req.header("CF-Access-Client-Id", cf.substringBefore('\n')); req.header("CF-Access-Client-Secret", cf.substringAfter('\n'))
        }
        payload?.let { req.post(it.toString().toRequestBody("application/json".toMediaType())) }
        val built = req.build()
        transport.newCall(built).execute().use { r ->
            val body = runCatching { Json.parseToJsonElement(r.body.string()).obj() }.getOrNull()
            if (!r.isSuccessful || body == null) throw HttpError(r.code, body?.str("detail") ?: "HTTP ${r.code}")
            body to Cookie.parseAll(built.url, r.headers).joinToString("\n")
        }
    }
    suspend fun providers() = (request("/api/auth/providers").first["providers"] as? JsonArray).orEmpty().mapNotNull { it.obj() }
    suspend fun password(): VerifiedConnection {
        val (_, cookies) = request("/auth/password-login", buildJsonObject { put("provider", "basic"); put("username", user); put("password", pass) })
        return VerifiedConnection(url, user, pass, headers, cf, cookies, "")
    }
    suspend fun oauth(code: String, verifier: String): VerifiedConnection {
        val (tokens, _) = request("/auth/native/token", buildJsonObject { put("code", code); put("code_verifier", verifier) })
        if (tokens.str("access_token").isNullOrEmpty()) throw IOException("Missing access token")
        return VerifiedConnection(url, tokens.str("user_id") ?: tokens.str("provider") ?: "OAuth", "", headers, cf, "", tokens.toString())
    }
    private companion object { val transport = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
}

// Not a data class: generated toString() would expose secrets.
class VerifiedConnection(val url: String, val user: String, val pass: String, val headers: String, val cf: String, val cookies: String, val oauth: String)
