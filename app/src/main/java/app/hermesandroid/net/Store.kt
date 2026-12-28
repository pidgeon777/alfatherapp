package app.hermesandroid.net

import app.hermesandroid.sessions.ConversationOptions
import app.hermesandroid.sessions.ConversationView
import app.hermesandroid.sessions.ReceiptFormat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.hermesandroid.chat.TaskPlanPosition
import app.hermesandroid.chat.TaskPlanOrder
import app.hermesandroid.chat.TaskPlanScope
import app.hermesandroid.chat.TaskPlanStatus
import app.hermesandroid.chat.TaskPlanView
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One saved Hermes dashboard (SavedDashboardRegistry). */
data class DashboardInfo(val id: String, val url: String, val username: String, val oauth: Boolean)

/** Non-secret identity asserted by the dashboard token endpoint. */
data class OAuthIdentity(val provider: String, val userId: String)

// All Store instances share the same vault. A jar may take this lock, never
// the reverse. Login releases it before the client reloads its jar.
private object ConnectionCommit {
    @Volatile var generation = Any()
}

/**
 * Saved dashboards with their credentials and session state, encrypted with an Android Keystore key.
 * Every per-dashboard property reads and writes the *active* dashboard.
 * `encrypted = false` is for JVM tests only: Robolectric has no AndroidKeyStore.
 */
class Store(context: Context, private val encrypted: Boolean = true) {
    private val prefs = context.getSharedPreferences("hermes", Context.MODE_PRIVATE)
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    internal fun pickerPins(scope: String) = settings.getString("picker-pins:$scope", null)
    internal fun savePickerPins(scope: String, value: String) = settings.edit().putString("picker-pins:$scope",value).apply()

    init {
        // Single-dashboard installs (≤ 0.4) kept their keys unprefixed: move them under an id.
        if (prefs.contains("url") && !prefs.contains("active")) {
            val id = "d1"
            prefs.edit().apply {
                listOf("url", "user", "pass", "cookies").forEach { k -> prefs.getString(k, null)?.let { putString("$id:$k", it) }; remove(k) }
                putString("ids", id)
                putString("active", id)
            }.apply()
        }
        // First login in 1.1 could write under the empty slot before addDashboard was ever
        // called. Adopt the encrypted bytes (not plaintext), including background channel keys.
        if (prefs.contains(":url")) {
            val id = "d-first"
            if (id !in ids) {
                settings.edit().apply {
                    for (key in listOf("profile", "defaultName")) settings.getString("$key:", null)?.let { putString("$key:$id", it) }
                }.apply()
                prefs.edit().apply {
                    for ((key, value) in prefs.all) if (value is String) {
                        when {
                            key.startsWith(":") -> { putString(id + key, value); remove(key) }
                            key.startsWith("share::") -> { putString("share:$id:" + key.removePrefix("share::"), value); remove(key) }
                        }
                    }
                    putString("ids", (listOf(id) + ids).joinToString(","))
                    if (activeId.isEmpty()) putString("active", id)
                }.apply()
            }
        }
    }

    var activeId: String
        get() = prefs.getString("active", null) ?: ""
        set(v) = prefs.edit().putString("active", v).apply()

    private val ids: List<String> get() = prefs.getString("ids", "").orEmpty().split(',').filter { it.isNotEmpty() }

    fun dashboards(): List<DashboardInfo> = ids.map { id ->
        DashboardInfo(id, read("$id:url").orEmpty(), read("$id:user").orEmpty(), usesOAuth(id))
    }.filter { it.url.isNotEmpty() }


    // Match the effective base used for requests, including scheme, port and case-sensitive path.
    private fun endpoint(url: String?) = url?.toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    }?.toString()?.trimEnd('/')

    private fun tokenObject(raw: String) = try { JSONObject(raw) } catch (_: JSONException) { null }

    // Only the token endpoint's explicit fields identify an OAuth account, never the display label.
    private fun JSONObject.identity(): OAuthIdentity? {
        val provider = (opt("provider") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val userId = (opt("user_id") as? String)?.takeIf { it.isNotBlank() } ?: return null
        return OAuthIdentity(provider, userId)
    }
    private fun OAuthIdentity.slotKey() = JSONArray(listOf("oauth", provider, userId)).toString()

    fun usesOAuth(id: String) = prefs.contains("$id:oauth")

    /** Public identity only, from the current credential. A historical slot binding alone cannot authorize use. */
    fun currentOAuthIdentity(id: String): OAuthIdentity? {
        if (id != activeId) return null
        val token = read("$id:oauth")?.let(::tokenObject) ?: return null
        if ((token.opt("access_token") as? String).isNullOrBlank()) return null
        return token.identity()?.takeIf { !prefs.contains("$id:principal") || it.slotKey() == read("$id:principal") }
    }

    private fun principal(user: String?, hasPassword: Boolean, oauth: String?): String? {
        if (oauth != null) return tokenObject(oauth)?.identity()?.slotKey()
        return if (hasPassword && !user.isNullOrBlank()) JSONArray(listOf("password", user)).toString() else null
    }

    /** Re-evaluate the *current* credentials, not the principal retained for a signed-out slot. */
    internal fun recordingPrincipal(id: String): String? = when {
        id != activeId || id.isBlank() -> null
        usesOAuth(id) -> currentOAuthIdentity(id)?.slotKey()
        else -> principal(read("$id:user"), !read("$id:pass").isNullOrEmpty(), null)
    }

    // SharedPreferences also notifies for reconnects and sign-outs made by another Store instance.
    // Only invalidate identity-dependent views, not every cookie or settings update.
    internal val identityChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val identityListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "active" || key.substringAfterLast(':') in setOf("user", "url", "oauth", "principal", "pass"))
            identityChanges.value++
    }
    init { prefs.registerOnSharedPreferenceChangeListener(identityListener) }

    // Older slots have no saved principal. Infer one only while their credential still proves its kind.
    private fun savedPrincipal(id: String): String? {
        if (prefs.contains("$id:principal")) return read("$id:principal")
        val oauth = if (prefs.contains("$id:oauth")) read("$id:oauth").orEmpty() else null
        return principal(read("$id:user"), !read("$id:pass").isNullOrEmpty(), oauth)
    }

    /** Keep old IDs bound to their original local data and intents. Never repurpose an edited ID. */
    fun commitConnection(id: String?, value: app.hermesandroid.login.VerifiedConnection, activate: Boolean): String {
        require(id == null || id in ids)
        val base = endpoint(value.url)
        val account = principal(value.user, value.pass.isNotEmpty(), value.oauth.ifEmpty { null })
        val target = id?.takeIf { base != null && base == endpoint(read("$it:url")) && account != null && account == savedPrincipal(it) }
            ?: ("d" + UUID.randomUUID())
        val fields = mapOf("url" to value.url, "user" to value.user, "pass" to value.pass,
            "headers" to value.headers, "cf" to value.cf, "cookies" to value.cookies, "oauth" to value.oauth,
            "principal" to account.orEmpty())
        val edit = prefs.edit().apply {
            if (target != id) putString("ids", (ids + target).joinToString(","))
            for ((key, text) in fields) {
                if (text.isEmpty()) remove("$target:$key")
                else putString("$target:$key", if (encrypted) encrypt(text) else text)
            }
            if (activate) putString("active", target)
        }
        synchronized(ConnectionCommit) {
            // Even a byte-identical login retires outstanding speech responses.
            if (activate || target == activeId) ConnectionCommit.generation = Any()
            edit.apply()
        }
        return target
    }

    /** A fresh dashboard slot, made active. */
    fun addDashboard(): String {
        val id = "d" + UUID.randomUUID().toString().take(8)
        prefs.edit().putString("ids", (ids + id).joinToString(",")).putString("active", id).apply()
        return id
    }

    fun removeDashboard(id: String) {
        prefs.edit().apply {
            prefs.all.keys.filter { it.startsWith("$id:") }.forEach(::remove)
            putString("ids", (ids - id).joinToString(","))
            if (activeId == id) putString("active", (ids - id).firstOrNull() ?: "")
        }.apply()
    }

    var baseUrl: String
        get() = read(k("url")).orEmpty()
        set(v) = write(k("url"), v)
    var username: String
        get() = read(k("user")).orEmpty()
        set(v) = write(k("user"), v)
    var password: String
        get() = read(k("pass")).orEmpty()
        set(v) = write(k("pass"), v)
    var cookies: String
        get() = read(k("cookies")).orEmpty()
        set(v) = write(k("cookies"), v)

    // Never resolve the write through the mutable active slot, even if a switch
    // races the vault operation. Recheck the grant after encryption as well.
    internal fun saveSpeechCookies(id: String, value: String, valid: () -> Boolean, publish: () -> Unit) {
        val edit = prefs.edit().putString("$id:cookies", if (encrypted) encrypt(value) else value)
        synchronized(ConnectionCommit) {
            if (!valid() || activeId != id) return
            edit.apply()
            publish()
        }
    }
    /** Cloudflare Access service token (id \n secret); only ever sent over HTTPS. */
    var cfAccess: String
        get() = read(k("cf")).orEmpty()
        set(v) = write(k("cf"), v)
    /** Extra proxy headers, one `Name: value` per line. */
    var customHeaders: String
        get() = read(k("headers")).orEmpty()
        set(v) = write(k("headers"), v)
    /** Native OAuth tokens as JSON (access_token, refresh_token, expires_at, provider); empty for password sign-in. */
    var oauthTokens: String
        get() = read(k("oauth")).orEmpty()
        set(v) = if (v.isEmpty()) prefs.edit().remove(k("oauth")).apply() else write(k("oauth"), v)

    val hasCredentials get() = hasCredentials(activeId)
    fun hasCredentials(id: String) = !read("$id:url").isNullOrEmpty() &&
        (!read("$id:oauth").isNullOrEmpty() || (!read("$id:user").isNullOrEmpty() && !read("$id:pass").isNullOrEmpty()))

    /** Signing out of the active dashboard keeps its address and username, drops secrets and session. */
    fun signOutActive() {
        val id = activeId
        prefs.edit().apply {
            if (!prefs.contains("$id:principal")) savedPrincipal(id)?.let {
                putString("$id:principal", if (encrypted) encrypt(it) else it)
            }
            listOf("pass", "cookies", "oauth").forEach { remove("$id:$it") }
        }.apply()
    }

    private fun k(name: String) = "$activeId:$name"

    // Non-secret preferences, kept in plain text and across sign-outs.
    var profile: String
        get() = settings.getString("profile:$activeId", "default") ?: "default"
        set(v) = settings.edit().putString("profile:$activeId", v).apply()
    var homeLayout: app.hermesandroid.route.HomeLayout
        get() = app.hermesandroid.route.HomeLayout.entries.firstOrNull { it.name == settings.getString("home.layout", null) } ?: app.hermesandroid.route.HomeLayout.Porto
        set(v) = settings.edit().putString("home.layout", v.name).apply()
    var homeDestination: app.hermesandroid.route.HomeDestination
        get() = app.hermesandroid.route.HomeDestination.entries.firstOrNull { it.name == settings.getString("home.destination", null) } ?: app.hermesandroid.route.HomeDestination.List
        set(v) = settings.edit().putString("home.destination", v.name).apply()
    var chatScale: Float
        get() = settings.getFloat("chatScale", 1f)
        set(v) = settings.edit().putFloat("chatScale", v).apply()
    var chatAutoScroll: Boolean
        get() = settings.getBoolean("chatAutoScroll", true)
        set(v) = settings.edit().putBoolean("chatAutoScroll", v).apply()
    internal var taskPlanPosition: TaskPlanPosition
        get() = if (settings.getString("taskPlanPosition", null) == "top") TaskPlanPosition.Top else TaskPlanPosition.AboveComposer
        set(v) = settings.edit().putString("taskPlanPosition", if (v == TaskPlanPosition.Top) "top" else "above_composer").apply()
    internal var taskPlanAutoExpand: Boolean
        get() = settings.getBoolean("taskPlanAutoExpand", false)
        set(v) = settings.edit().putBoolean("taskPlanAutoExpand", v).apply()
    internal var taskPlanView: TaskPlanView
        get() {
            val storedScope = settings.getString("taskPlan.scope", null)
            val storedOrder = settings.getString("taskPlan.order", null)
            val excluded = settings.getStringSet("taskPlan.excluded", emptySet()).orEmpty()
            return TaskPlanView(
                TaskPlanScope.entries.firstOrNull { it.name == storedScope } ?: TaskPlanScope.Turn,
                TaskPlanOrder.entries.firstOrNull { it.name == storedOrder },
                TaskPlanStatus.all.filterNot { it.wire in excluded }.toSet(),
            )
        }
        set(v) = settings.edit().putString("taskPlan.scope", v.scope.name)
            .putString("taskPlan.order", v.order?.name)
            .putStringSet("taskPlan.excluded", (TaskPlanStatus.all - v.statuses).mapTo(hashSetOf()) { it.wire }).apply()
    private val conversationState = androidx.compose.runtime.mutableStateOf(ConversationOptions(
        ConversationView.entries.find { it.id == settings.getString("drawer.view", null) } ?: ConversationView.Classic,
        settings.getBoolean("drawer.v3.model", true), settings.getBoolean("drawer.v3.messages", true),
        settings.getBoolean("drawer.v3.time", true),
        ReceiptFormat.entries.find { it.name == settings.getString("drawer.v3.format", null) } ?: ReceiptFormat.Relative,
        settings.getBoolean("drawer.v3.hideDraft", false),
        settings.getBoolean("drawer.animateActivity", true),
    ))
    var conversations: ConversationOptions
        get() = conversationState.value
        set(value) {
            conversationState.value = value
            settings.edit().putString("drawer.view", value.view.id)
                .putBoolean("drawer.v3.model", value.model).putBoolean("drawer.v3.messages", value.messages)
                .putBoolean("drawer.v3.time", value.time).putString("drawer.v3.format", value.format.name)
                .putBoolean("drawer.v3.hideDraft", value.hideDraft)
                .putBoolean("drawer.animateActivity", value.animateActivity).apply()
        }

    private val observedDrawer = androidx.compose.runtime.mutableStateOf(app.hermesandroid.sessions.DrawerAppearance(
            app.hermesandroid.sessions.DrawerLayout.fromId(settings.getString("drawer.layout", null)),
            settings.getBoolean("drawer.modelPhase", false), settings.getBoolean("drawer.activityCount", false),
        ))
    var drawerAppearance: app.hermesandroid.sessions.DrawerAppearance
        get() = observedDrawer.value
        set(v) { observedDrawer.value = v; settings.edit().putString("drawer.layout", v.layout.id)
            .putBoolean("drawer.modelPhase", v.modelPhase).putBoolean("drawer.activityCount", v.activityCount).apply() }

    var historyOpen: Int
        get() = settings.getInt("history.open", 120).coerceIn(1, 500)
        set(v) = settings.edit().putInt("history.open", v.coerceIn(1, 500)).apply()
    var historyTap: Int
        get() = settings.getInt("history.tap", 120).coerceIn(1, 500)
        set(v) = settings.edit().putInt("history.tap", v.coerceIn(1, 500)).apply()
    /** Zero delegates to the current Android accessibility/device timeout. */
    var historyHoldMs: Int
        get() = settings.getInt("history.holdMs", 0).coerceAtLeast(0)
        set(v) = settings.edit().putInt("history.holdMs", v.coerceAtLeast(0)).apply()
    var haptics: Boolean
        get() = settings.getBoolean("haptics", true)
        set(v) = settings.edit().putBoolean("haptics", v).apply()
    /** Voice (Settings > Voice): dictation engine "phone" | "hermes", read-aloud voice "hermes" | "phone", read-aloud speed. */
    var dictation: String
        get() = settings.getString("dictation", "phone") ?: "phone"
        set(v) = settings.edit().putString("dictation", v).apply()
    /** The language dictation listens in and Gemini Live speaks (BCP 47, Settings > Voice); empty = the phone's. */
    var speechLanguage: String
        get() = settings.getString("speechLanguage", "") ?: ""
        set(v) = settings.edit().putString("speechLanguage", v).apply()
    /** [speechLanguage], or the phone's language when it follows the phone. */
    val speechTag: String get() = speechLanguage.ifBlank { java.util.Locale.getDefault().toLanguageTag() }
    /** Holding the power button: a Gemini Live call (true) or the listening panel. */
    var assistLive: Boolean
        get() = settings.getBoolean("assistLive", true)
        set(v) = settings.edit().putBoolean("assistLive", v).apply()
    var readAloud: String
        get() = settings.getString("readAloud", "hermes") ?: "hermes"
        set(v) = settings.edit().putString("readAloud", v).apply()
    var readSpeed: Float
        get() = settings.getFloat("readSpeed", 1f)
        set(v) = settings.edit().putFloat("readSpeed", v).apply()
    /** Gemini Live prebuilt voice (Algenib: low and calm, the user's pick for Hermes' TTS too). */
    var liveVoice: String
        get() = settings.getString("liveVoice", "Algenib") ?: "Algenib"
        set(v) = settings.edit().putString("liveVoice", v).apply()
    /** The default profile's display name (its SOUL.md name), per dashboard. */
    var defaultName: String
        get() = settings.getString("defaultName:$activeId", "") ?: ""
        set(v) = settings.edit().putString("defaultName:$activeId", v).apply()
    /** Save each Gemini Live call as a chat in Hermes. */
    var saveCalls: Boolean
        get() = settings.getBoolean("saveCalls", true)
        set(v) = settings.edit().putBoolean("saveCalls", v).apply()
    /** A call from Hermes that rang and wasn't answered yet (JSON), reported missed later. */
    var pendingCall: String
        get() = settings.getString("pendingCall", "") ?: ""
        set(v) = settings.edit().putString("pendingCall", v).apply()
    /** Scheduled jobs whose latest result hasn't been opened yet (tasks/TasksState.unread). */
    var unreadRuns: Set<String>
        get() = settings.getStringSet("unreadRuns", null)?.toSet().orEmpty()
        set(v) = settings.edit().putStringSet("unreadRuns", v).apply()
    /** Turns followed by the ongoing progress notification (push/Progress, JSON). */
    var activities: String
        get() = settings.getString("activities", "[]") ?: "[]"
        set(v) = settings.edit().putString("activities", v).apply()
    var geminiLive: Boolean
        get() = settings.getBoolean("geminiLive", true)
        set(v) = settings.edit().putBoolean("geminiLive", v).apply()
    var biometricLock: Boolean
        get() = settings.getBoolean("biometric", false)
        set(v) = settings.edit().putBoolean("biometric", v).apply()

    /** Push relay registration and E2E keys (PushState), encrypted; shared by every dashboard on this phone. */
    var push: String
        get() = read("push") ?: ""
        set(v) = write("push", v)

    /** Phone / location / health sharing with this dashboard (share/ShareChannel, JSON), encrypted: it holds the channel keys. */
    fun share(channel: String) = read("share:$activeId:$channel") ?: ""
    fun hasSharingChoice(channel: String) = prefs.contains("share:$activeId:$channel-prefs")
    fun setShare(channel: String, v: String) = write("share:$activeId:$channel", v)

    private fun read(key: String) = prefs.getString(key, null)?.let { if (encrypted) decrypt(it) else it }
    private fun write(key: String, v: String) = prefs.edit().putString(key, if (encrypted) encrypt(v) else v).apply()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(s: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    // A value that no longer decrypts (key lost, e.g. after a restore) reads as missing, which means "sign in again".
    private fun decrypt(s: String): String? = runCatching {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        String(c.doFinal(b, 12, b.size - 12))
    }.getOrNull()

    private companion object { const val ALIAS = "hermes-vault" }
}

/** Keeps the dashboard's rotating session cookies (`hermes_session_at` / `_rt`, any `__Host-` prefix) exactly as received. */
class PersistentCookieJar(private val store: Store) : CookieJar {
    private val cookies = mutableMapOf<String, Cookie>()

    // Creating the graph for the device home must not open the credential vault.
    private var loaded = false
    private var dashboard: String? = null
    private var generation = Any()
    private var connection: Any? = null
    private var origin: HttpUrl? = null
    private fun owns(url: HttpUrl) = origin?.let { it.scheme == url.scheme && it.host == url.host && it.port == url.port } == true


    /** Re-reads the active dashboard's cookies (after switching dashboards). */
    @Synchronized
    fun reload() = synchronized(ConnectionCommit) {
        cookies.clear()
        loaded = true
        generation = Any()
        dashboard = store.activeId
        origin = store.baseUrl.toHttpUrlOrNull()
        origin?.let { url ->
            store.cookies.lineSequence().mapNotNull { Cookie.parse(url, it) }.forEach { cookies[keyOf(it)] = it }
        }
        connection = ConnectionCommit.generation
    }

    private fun merge(target: MutableMap<String, Cookie>, received: List<Cookie>): String {
        received.forEach { target[keyOf(it)] = it }
        val now = System.currentTimeMillis()
        target.values.removeAll { it.expiresAt < now }
        return target.values.joinToString("\n")
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = synchronized(ConnectionCommit) {
        if (!loaded) reload()
        if (connection === ConnectionCommit.generation && owns(url)) store.cookies = merge(this.cookies, cookies)
    }

    // OkHttp handles Set-Cookie before handing the response to the caller.
    // Bind both callbacks to this jar load, including across A -> B -> A.
    @Synchronized
    internal fun forSpeech(id: String, valid: () -> Boolean): CookieJar? {
        if (!valid()) return null
        if (!loaded) reload()
        val issued = generation
        fun current() = generation === issued && connection === ConnectionCommit.generation &&
            dashboard == id && store.activeId == id && valid()
        if (!current()) return null
        return object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(this@PersistentCookieJar) {
                // Never reload a newer connection on behalf of an old grant.
                if (current()) matching(url) else emptyList()
            }

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                synchronized(this@PersistentCookieJar) {
                    if (!current() || !owns(url)) return
                    val live = this@PersistentCookieJar.cookies
                    val next = live.toMutableMap()
                    store.saveSpeechCookies(id, merge(next, cookies), ::current) {
                        live.clear()
                        live.putAll(next)
                    }
                }
            }
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!loaded || connection !== ConnectionCommit.generation) reload()
        return matching(url)
    }

    private fun matching(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        if (!owns(url)) return emptyList()
        return cookies.values.filter { it.expiresAt >= now && it.matches(url) }
    }

    @Synchronized
    fun clear() {
        generation = Any()
        cookies.clear()
        store.cookies = ""
    }

    private fun keyOf(c: Cookie) = "${c.name}|${c.domain}|${c.path}"
}
