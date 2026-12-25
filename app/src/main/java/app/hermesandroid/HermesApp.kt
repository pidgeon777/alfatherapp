package app.hermesandroid

import app.hermesandroid.sessions.wireText

import android.app.Application
import app.hermesandroid.route.*
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.chat.ChatState
import app.hermesandroid.chat.TaskPlanPosition
import app.hermesandroid.chat.TaskPlanView
import app.hermesandroid.login.LoginState
import app.hermesandroid.net.EMPTY_OBJECT
import app.hermesandroid.net.HermesClient
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.ServerRequest
import app.hermesandroid.net.Store
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import app.hermesandroid.sessions.ChatsState
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class HermesApp : Application() {
    val graph by lazy { AppGraph(applicationContext) }

    init { instance = this }

    companion object { lateinit var instance: HermesApp; private set }

    override fun onCreate() {
        super.onCreate()
        app.hermesandroid.push.ensureFirebase(this)
    }
}

val Context.graph get() = (applicationContext as HermesApp).graph

/** UI text outside Compose (state, notifications, services), in the phone's language. Compose uses stringResource. */
fun tr(@StringRes id: Int, vararg args: Any): String = HermesApp.instance.getString(id, *args)

fun trPlural(@PluralsRes id: Int, n: Int, vararg args: Any): String = HermesApp.instance.resources.getQuantityString(id, n, *args)

/** Screens pushed over the home chat from the sidebar. */
enum class Page { Tasks, Bots, Settings, Projects, Artifacts, Pulse }

/**
 * One shared notice at the foot of the app (done, archived, couldn't…). [undo] puts things back; [commit] is what waits
 * for the Undo to go (timed out, or replaced by the next notice) before it is sent, so an Undo never needs the host.
 */
class Notice(val text: String, val undo: (() -> Unit)? = null, val commit: (suspend () -> Unit)? = null) {
    val shownMs get() = if (undo != null) 6000L else 4000L
}

/** The one notice on screen. A new one settles the one it replaces; each settles or undoes once. */
class Notices(private val scope: CoroutineScope) {
    var current by mutableStateOf<Notice?>(null)
        private set
    /** Bottom sheets open now: each is its own window over the app, so the notice is drawn inside it instead. */
    var sheets by mutableStateOf(0)
    /** [undo] is last so that a trailing lambda is the Undo (as [commit] last, one silently became the commit). */
    fun notify(text: String, commit: (suspend () -> Unit)? = null, undo: (() -> Unit)? = null) {
        current?.let(::settle)
        current = Notice(text, undo, commit)
    }
    /** It left without Undo: what it held back goes out. */
    fun settle(n: Notice) {
        if (current !== n) return
        current = null
        n.commit?.let { scope.launch { it() } }
    }
    fun undo(n: Notice) {
        if (current !== n) return
        current = null
        n.undo?.invoke()
    }
}

/**
 * Process-wide app state, split by feature. Screens read Compose state from here and
 * from the feature states it owns; it outlives activities, so nothing is lost on rotation.
 */
class AppGraph(private val context: Context, val store: Store = Store(context), val modules: DeviceModules = deviceModules) {
    val scope = MainScope()
    val notices = Notices(scope)
    fun notify(text: String, commit: (suspend () -> Unit)? = null, undo: (() -> Unit)? = null) = notices.notify(text, commit, undo)
    val looks = app.hermesandroid.devices.DeviceLooks(context)
    val route = RootRoute()
    var homeLayout by mutableStateOf(store.homeLayout)
        private set
    var homeDestination by mutableStateOf(store.homeDestination)
        private set
    var chatAutoScroll by mutableStateOf(store.chatAutoScroll)
        private set
    fun changeChatAutoScroll(enabled: Boolean) { store.chatAutoScroll = enabled; chatAutoScroll = enabled }
    internal var taskPlanPosition by mutableStateOf(store.taskPlanPosition)
        private set
    internal var taskPlanAutoExpand by mutableStateOf(store.taskPlanAutoExpand)
        private set
    internal var taskPlanView by mutableStateOf(store.taskPlanView)
        private set
    internal fun changeTaskPlanView(view: TaskPlanView) {
        store.taskPlanView = view
        taskPlanView = view
    }
    internal fun changeTaskPlanPosition(position: TaskPlanPosition) {
        store.taskPlanPosition = position
        taskPlanPosition = position
    }
    internal fun changeTaskPlanAutoExpand(enabled: Boolean) {
        if (taskPlanAutoExpand != enabled && chatLoaded.isInitialized()) chat.clearPlanAutoExpansion()
        store.taskPlanAutoExpand = enabled
        taskPlanAutoExpand = enabled
    }
    fun chooseLayout(layout: HomeLayout) { store.homeLayout = layout; homeLayout = layout }
    fun chooseDestination(destination: HomeDestination) { store.homeDestination = destination; homeDestination = destination }
    private var connectWork: kotlinx.coroutines.Job? = null
    val client = HermesClient(store, scope)

    private var knownSignIn by mutableStateOf<Boolean?>(null)
    val signedIn: Boolean get() = knownSignIn ?: store.hasCredentials.also { knownSignIn = it }
    val profiles = mutableStateListOf("default")
    var profile by mutableStateOf(client.profile)
        private set
    /** The page over the home chat, null when the chat itself shows. */
    internal class PanelVisit(
        val page: Page, val entry: Int, val origin: DrawerOwner?,
        val presentation: app.hermesandroid.sessions.DrawerPresentation? = null,
        val anchor: app.hermesandroid.sessions.DrawerPresentation.Anchor? = presentation?.capture(),
    )
    internal data class DrawerOwner(val dashboard: String, val endpoint: String, val principal: String, val profile: String)
    internal fun drawerOwner(): DrawerOwner? {
        val id = activeDashboard
        val principal = store.recordingPrincipal(id) ?: return null
        return DrawerOwner(id, store.baseUrl, principal, profile)
    }
    internal var panelVisit by mutableStateOf<PanelVisit?>(null)
        private set
    // A push, deep link or explicit chat selection never inherits a drawer origin, even for the same page.
    var page: Page?
        get() = panelVisit?.page
        set(value) { panelVisit = value?.let { PanelVisit(it, route.entry, null) } }

    fun openDrawerPanel(page: Page) {
        val origin = if (page == Page.Pulse) null else drawerOwner()
        panelVisit = PanelVisit(page, route.entry, origin, origin?.let { chats.boundDrawer() })
    }

    internal fun closePanel(visit: PanelVisit): Boolean {
        if (panelVisit !== visit) return false
        val restore = visit.origin != null && visit.entry == route.entry && visit.origin == drawerOwner() && visit.presentation === chats.drawer
        if (restore) visit.anchor?.let(chats.drawer::restore)
        panelVisit = null
        return restore
    }
    /** Bumped after every (re)connect so features can re-attach (resume the open chat, reload lists). */
    var connectedEpoch by mutableIntStateOf(0)
        private set

    /** Approval / clarify / secret prompts from any session, until answered or withdrawn. */
    val requests = mutableStateListOf<ServerRequest>()

    /** Saved dashboards (SavedDashboardRegistry) and the active one. */
    val dashboards = mutableStateListOf<app.hermesandroid.net.DashboardInfo>().apply { addAll(store.dashboards()) }
    var activeDashboard by mutableStateOf(store.activeId)
        private set

    /** Profile avatars (profiles.get_asset) as PNG bytes, per profile name. */
    val avatars = androidx.compose.runtime.mutableStateMapOf<String, ByteArray>()
    var locked by mutableStateOf(store.biometricLock)

    private val listeners = CopyOnWriteArrayList<(HermesEvent) -> Unit>()

    internal val modelCatalog = app.hermesandroid.chat.ModelCatalog(this)
    val login by lazy { LoginState(this) }
    private val chatsLoaded = lazy { ChatsState(this, context) }
    val chats by chatsLoaded
    private val chatLoaded = lazy { ChatState(this, context) }
    val chat by chatLoaded
    internal val foreignRuntime: String?
        get() = if (chatLoaded.isInitialized() && chat.pickerProfile != profile) chat.runtimeId else null
    val tasks by lazy { app.hermesandroid.tasks.TasksState(this) }
    val bots by lazy { app.hermesandroid.bots.BotsState(this, context) }
    val hostConfig by lazy { app.hermesandroid.settings.HostConfig(this) }
    val capabilities by lazy { app.hermesandroid.settings.CapabilitiesState(this) }
    val hostPlugin by lazy { app.hermesandroid.settings.HostPlugin(this) }
    /** Pulse's cards and its chat's id: the sidebar row, the page, and the chat list (which hides that chat). */
    val pulse by lazy { app.hermesandroid.settings.PulseFeed(this) }
    val push by lazy { app.hermesandroid.push.PushState(this, context) }
    val dictation by lazy { app.hermesandroid.voice.Dictation(this, context) }
    val readAloud by lazy { app.hermesandroid.voice.ReadAloud(this, context) }
    // Geofences don't survive a reboot or an update: creating it re-registers them.
    val location by lazy { app.hermesandroid.location.LocationSync(this, context).also { it.watch() } }
    // Sleep-segment registration doesn't survive a reboot or an update: creating it renews it.
    val watch by lazy { app.hermesandroid.watch.WatchBridge(this, context) }
    /** The phone assistant's own chat (power-button panel). */
    // Sonnet 5.5 thinking high (the user's pick for the assistant and the watch).
    val assist by lazy { app.hermesandroid.chat.QuickChat(this, tr(R.string.hermesapp_assistant_chat), reasoning = "high") }
    val watchLive by lazy { app.hermesandroid.watch.WatchLive(this, context) }
    val health by lazy { app.hermesandroid.health.HealthSync(this, context).also { h -> if (h.prefs.enabled && h.prefs.phoneSleep) app.hermesandroid.health.PhoneSleep.start(context) } }
    val alerts by lazy { app.hermesandroid.alerts.Alerts(this, context) }
    val phone by lazy { app.hermesandroid.phone.PhoneSync(this, context).also { it.watchCalendar() } }
    val live by lazy { app.hermesandroid.voice.GeminiLive(this, context) }
    val wake by lazy { app.hermesandroid.voice.Wake(this, context) }
    val liveCall by lazy { app.hermesandroid.voice.LiveCall(this, context) }
    /** The live call screen is showing (it can be closed while the call goes on). */
    var showCall by mutableStateOf(false)

    /** Answers a call from Hermes: its dashboard and profile, then a Live call that starts with why it called. */
    fun answerIncoming(call: app.hermesandroid.voice.IncomingCall) {
        if (dictation.micReserved || (!liveCall.active && liveCall.phoneMicReserved)) { notify(tr(R.string.manual_mic_busy)); return }
        if (!enterAddressedTarget(call.dashboard)) return
        if (store.pendingCall == app.hermesandroid.voice.HermesCalls.encode(call)) {
            store.pendingCall = ""
            app.hermesandroid.voice.HermesCalls.dismiss(context)
        }
        call.profile?.let { p -> if (p == "default" || p in profiles) switchProfile(p) }
        showCall = true
        liveCall.start(call)
    }

    /** A call that rang out while nobody answered (and the app wasn't there to say so). */
    private suspend fun reportMissedCall() {
        // No pending call means any ringing notification is left over from a process that died mid-ring.
        val call = app.hermesandroid.voice.HermesCalls.decode(store.pendingCall) ?: return app.hermesandroid.voice.HermesCalls.dismiss(context)
        if (System.currentTimeMillis() - call.at < app.hermesandroid.voice.HermesCalls.RING_MS) return
        store.pendingCall = ""
        app.hermesandroid.voice.HermesCalls.dismiss(context)
        app.hermesandroid.voice.HermesCalls.report(this, call, "missed")
    }

    /** A Live call asked for from outside the app (widget, shortcut, tile): the process may have just started, so the
     *  connection and Gemini Live's status come first. */
    /** `show` = false: the call is drawn elsewhere (the assistant's window), not as the app's call screen. */
    fun talkWhenReady(show: Boolean = true, onProblem: (String) -> Unit) {
        if (dictation.micReserved && !liveCall.active) return onProblem(tr(R.string.manual_mic_busy))
        if (!signedIn) return onProblem(tr(R.string.hermesapp_sign_in_first))
        if (show) enterTarget() else client.start()
        if (liveCall.active) { if (show) showCall = true; return }
        scope.launch {
            if (!live.available) {
                kotlinx.coroutines.withTimeoutOrNull(20_000) { client.connected.first { it } }
                runCatching { live.refresh() }
            }
            startVoice(show)?.let(onProblem)
        }
    }

    /** The voice button: a Gemini Live call when the host offers one, else why not. */
    fun startVoice(show: Boolean = true): String? {
        if (!liveCall.active && (dictation.micReserved || liveCall.phoneMicReserved)) return tr(R.string.manual_mic_busy)
        if (!live.available) return live.statusText()
        if (!live.enabled) return tr(R.string.hermesapp_live_off)
        if (show) showCall = true
        liveCall.start()
        return null
    }

    init {
        scope.launch {
            store.identityChanges.collect { invalidateForeignRequests() }
        }
        app.hermesandroid.ui.theme.DisplayPrefs.chatScale = store.chatScale
        app.hermesandroid.ui.theme.DisplayPrefs.haptics = store.haptics
        store.defaultName.takeIf { it.isNotBlank() }?.let { app.hermesandroid.ui.shell.defaultProfileTitle = it }
        // A ring left by a process that died mid-call (Android doesn't time out call notifications); reported on connect.
        app.hermesandroid.voice.HermesCalls.decode(store.pendingCall).let { call ->
            if (call == null || System.currentTimeMillis() - call.at >= app.hermesandroid.voice.HermesCalls.RING_MS) app.hermesandroid.voice.HermesCalls.dismiss(context)
        }
        // Proactive notices schedule their own passes; a process start (reboot, push, update) renews the alarm.
        if (store.hasSharingChoice("alerts")) alerts.check("start")
        if (store.hasSharingChoice("phone") || store.hasSharingChoice("health")) {
            scope.launch { runCatching { app.hermesandroid.phone.PhoneJobs.schedule(context) } }
        }
        client.onConnected = {
            connectWork?.cancel()
            connectWork = scope.launch {
                // QuickChat/watch also bind their runtime ids to this socket generation.
                connectedEpoch++
                modelCatalog.load(if (chatLoaded.isInitialized()) chat.chatProfile ?: profile else profile)
                if (route.page == RootPage.Chat || (chatLoaded.isInitialized() && chat.running)) {
                    loadProfiles()
                    hostPlugin.refresh()
                    if (hostPlugin.reports("pulse")) pulse.load()
                    loadDefaultName()
                }
                reportMissedCall()
                push.sync()
                live.refresh()
                phone.sync("connected", force = true)
                location.onAppOpen()
                health.sync("connected")
                watch.pushStatus()
            }
        }
        scope.launch {
            for (item in client.inbox) when (item) {
                is HermesEvent -> onEvent(item)
                is ServerRequest -> onServerRequest(item)
            }
        }
    }

    internal fun unlisten(listener: (HermesEvent) -> Unit) { listeners.remove(listener) }

    fun listen(listener: (HermesEvent) -> Unit) {
        listeners += listener
    }

    private fun reloadCatalog() { dashboards.clear(); dashboards.addAll(store.dashboards()) }

    fun openDevice(id: String, destination: HomeDestination = homeDestination) {
        if (dashboards.none { it.id == id }) return
        if (route.page == RootPage.Login) login.cancel()
        if (!(if (id == activeDashboard) signedIn else store.hasCredentials(id))) { editDashboard(id, destination); return }
        bind(id)
        knownSignIn = true
        enterDevice(destination)
    }

    private fun enterDevice(destination: HomeDestination) {
        route.enterChat(drawer = destination == HomeDestination.List)
        if (destination == HomeDestination.Draft) modules.prepareDraft(this)
        else if (!chat.isOpen) modules.restoreChat(this)
        client.start()
    }

    /** Targeted notification/service/shortcut: no default drawer, no replacement of its session. */
    private fun enterTarget(): Boolean {
        if (!signedIn) return false
        if (route.page == RootPage.Login) login.cancel()
        route.enterChat(drawer = false)
        client.start()
        return true
    }

    fun openShortcutDraft() {
        if (signedIn) enterDevice(HomeDestination.Draft)
        else beginLogin(activeDashboard.takeIf { it.isNotEmpty() }, HomeDestination.Draft)
    }

    fun goHome() {
        if (route.page == RootPage.Login) login.cancel()
        route.backToHome(); page = null; showCall = false
        if (chatLoaded.isInitialized() && !chat.running && !liveCall.active) { connectWork?.cancel(); client.stop() }
    }

    fun beginAddDashboard() = beginLogin(null, homeDestination)
    fun editDashboard(id: String, destination: HomeDestination? = null) {
        if (dashboards.any { it.id == id }) beginLogin(id, destination)
    }
    var editingId by mutableStateOf<String?>(null)
        private set
    private var loginDestination: HomeDestination? = null
    private fun beginLogin(id: String?, destination: HomeDestination?) {
        login.cancel(); editingId = id; loginDestination = destination
        val info = dashboards.firstOrNull { it.id == id }
        // Existing secrets remain intact in the vault until successful authentication. Edited
        // proxy identities, OAuth providers and passwords cannot inherit another binding's keys.
        login.begin(info?.url.orEmpty(), info?.username.orEmpty())
        route.enterLogin()
    }
    fun cancelAddDashboard() { goHome() }

    /** A receiver may explicitly acquire the connection without navigating into chat. */
    fun connectForBackgroundAction() { if (signedIn) client.start() }

    fun foregroundSharing() {
        if (store.hasSharingChoice("phone")) phone.sync("foreground")
        if (store.hasSharingChoice("location")) location.onAppOpen()
        if (store.hasSharingChoice("health")) health.sync("foreground")
    }

    fun commitLogin(value: app.hermesandroid.login.VerifiedConnection) {
        if (route.page != RootPage.Login) return
        val destination = loginDestination
        val bind = editingId == activeDashboard || destination != null
        if (bind) leaveBinding()
        val id = store.commitConnection(editingId, value, activate = bind)
        if (bind) { activeDashboard = id; client.switchDashboard(); refreshBinding() }
        reloadCatalog(); login.cancel()
        if (destination != null) enterDevice(destination) else route.backToHome()
    }

    fun signOut() { leaveBinding(); client.logout(); refreshBinding(); goHome() }
    fun switchDashboard(id: String) = openDevice(id)
    private fun bind(id: String) {
        if (id == activeDashboard) return
        leaveBinding() // Persist chat against the old dashboard id.
        store.activeId = id; activeDashboard = id
        client.switchDashboard(); refreshBinding()
    }

    fun removeDashboard(id: String) {
        if (dashboards.none { it.id == id }) return
        val active = id == activeDashboard
        if (active) leaveBinding()
        store.removeDashboard(id); reloadCatalog()
        looks.remove(id)
        if (active) { activeDashboard = store.activeId; client.switchDashboard(); refreshBinding(); goHome() }
    }

    private fun leaveBinding() {
        client.stop(); connectWork?.cancel(); connectWork = null
        if (chatLoaded.isInitialized()) modules.leaveDevice(this)
        if (chatsLoaded.isInitialized()) chats.clear()
        requests.clear(); avatars.clear(); profiles.clear(); profiles.add("default")
        page = null; showCall = false
    }
    private fun refreshBinding() {
        knownSignIn = null
        profile = client.profile
        app.hermesandroid.ui.shell.defaultProfileTitle = store.defaultName.ifBlank { "AllFather" }
    }

    fun unlock() { locked = false }
    fun setBiometric(on: Boolean) { store.biometricLock = on }

    /** Text and files shared from another app (sharesheet/ShareActivity), until the app opens their chat. */
    var sharedDraft: app.hermesandroid.sharesheet.SharedDraft? = null

    /** Puts a shared draft in its chat's composer (a new chat unless one was picked in the share sheet). Nothing is sent. */
    fun openShared() {
        val d = sharedDraft ?: return
        sharedDraft = null
        if (!enterAddressedTarget(d.dashboard)) return
        if (d.chat == null) modules.prepareDraft(this) else chat.open(d.chat, d.title ?: "Chat", d.profile)
        chat.draft = if (chat.draft.isBlank()) d.text else chat.draft + "\n" + d.text
        chat.attachments.addAll(d.files)
    }

    /** Only an omitted address is allowed to use the current dashboard (legacy intent). */
    internal fun resolveIntentDashboard(address: String?): String? = if (address == null) activeDashboard else
        dashboards.firstOrNull { it.id == address || app.hermesandroid.push.dashboardUuid(it.id) == address }?.id

    private fun enterAddressedTarget(address: String?): Boolean {
        val target = resolveIntentDashboard(address)
        if (target == null) {
            android.widget.Toast.makeText(context, R.string.intent_device_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        bind(target)
        return enterTarget()
    }

    /** A tapped notification: its dashboard, then its profile, then its chat (or, for Pulse, the Pulse page). */
    fun openFromPush(dashboard: String?, profileName: String?, session: String?, title: String?, pulse: Boolean = false) {
        if (!enterAddressedTarget(dashboard)) return
        if (pulse) {
            if (profileName != null && (profileName == "default" || profileName in profiles)) switchProfile(profileName)
            // Already on screen, the page wouldn't reload by itself: fetch the cards this push announced.
            if (page == Page.Pulse) scope.launch { this@AppGraph.pulse.load() }
            page = Page.Pulse
            return
        }
        // A scheduled run (cron_<job>_<date>_<time>): its job's sheet, which opens on the newest run's result.
        // A helper bot's run or chat doesn't move the whole app to the bot: the default profile lists every
        // profile's jobs, and a chat opens in its own profile (this also works on a cold start, before the profile list loads).
        app.hermesandroid.tasks.cronJobOf(session)?.let {
            if (profileName != null && profileName != profile) switchProfile("default")
            tasks.page = app.hermesandroid.tasks.TasksPage.Scheduled
            tasks.showJob = it
            page = Page.Tasks
            return
        }
        page = null
        if (session != null) chat.open(session, title ?: "Chat", profileName)
    }

    /** The default profile shows the agent's own name (SOUL.md), remembered per dashboard for offline starts. */
    private suspend fun loadDefaultName() {
        val soul = runCatching { client.rest("GET", "/api/plugins/conduit_push/personality").obj() }.getOrNull()?.takeIf { it.str("text") != null }?.str("text")
        val name = soul?.let { app.hermesandroid.ui.shell.soulName(it) }
        if (name != null) { store.defaultName = name; app.hermesandroid.ui.shell.defaultProfileTitle = name }
    }

    fun switchProfile(name: String) {
        if (name == profile) return
        if (chatLoaded.isInitialized()) modules.leaveDevice(this)
        client.profile = name
        profile = name
        // Drop locally only. The new profile can rediscover its own still-open requests.
        requests.clear()
        modelCatalog.load(name)
        chats.profileChanged()
        if (route.page == RootPage.Chat) modules.restoreChat(this)
    }

    fun setChatScale(v: Float) { store.chatScale = v; app.hermesandroid.ui.theme.DisplayPrefs.chatScale = v }
    fun setHaptics(on: Boolean) { store.haptics = on; app.hermesandroid.ui.theme.DisplayPrefs.haptics = on }

    private suspend fun loadProfiles() {
        runCatching {
            val r = client.rest("GET", "/api/profiles").obj()
            val names = (r?.get("profiles") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull ?: it.obj()?.str("name") }
            // An empty list is a degraded reply (Hermes always has `default`): keep what we know.
            if (names.isNotEmpty()) {
                val ordered = listOf("default") + names.filter { it != "default" }.sorted()
                profiles.clear()
                profiles.addAll(ordered)
                if (profile !in ordered) switchProfile("default")
            }
        }
        profiles.forEach { name ->
            if (name in avatars) return@forEach
            runCatching {
                val r = client.call("profiles.get_asset", kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive(name)); put("asset", kotlinx.serialization.json.JsonPrimitive("avatar"))
                }, scoped = false).obj()
                if (r?.get("found")?.let { (it as? JsonPrimitive)?.contentOrNull } == "true") {
                    r.str("data")?.substringAfter("base64,")?.let { avatars[name] = android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
                }
            }
        }
    }

    private fun onEvent(e: HermesEvent) {
        when (e.type) {
            "request.cancel" -> requests.removeAll { r ->
                val b = r.binding ?: return@removeAll false
                if (!matchesRequest(e.payload, b) || e.sessionId.isNotBlank() && e.sessionId != b.runtime) return@removeAll false
                r.id == e.payload.wireText("id") && ("method" !in e.payload || e.payload.wireText("method") == r.method)
            }
            "approval.cancelled" -> cancelApprovals(e)
        }
        listeners.forEach { it(e) }
    }

    private fun cancelApprovals(e: HermesEvent) {
        if (e.sessionId.isBlank()) return
        val candidates = requests.filter { r ->
            val b = r.binding ?: return@filter false
            r.method == "approval" && b.epoch == connectedEpoch && b.runtime == e.sessionId && matchesRequest(e.payload, b)
        }
        // Legacy notifications have no queue IDs. Never guess between pending cards.
        if ("request_ids" !in e.payload) {
            candidates.singleOrNull()?.let { requests.remove(it) }
            return
        }
        val ids = e.payload["request_ids"] as? JsonArray ?: return
        val queues = ids.map { id ->
            (id as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return
        }.toSet()
        // request_id is not the JSON-RPC frame id, even if the two namespaces overlap.
        val byQueue = candidates.groupBy { it.params.wireText("request_id") }
        queues.forEach { id -> byQueue[id]?.singleOrNull()?.let { requests.remove(it) } }
    }

    private var requestOwner: DrawerOwner? = null

    private fun invalidateForeignRequests() {
        val current = drawerOwner()
        if (current != requestOwner) {
            requests.clear()
            requestOwner = current
        }
    }

    private fun matchesRequest(p: kotlinx.serialization.json.JsonObject, b: ServerRequest.Binding) =
        listOf("profile", "profile_name").all { it !in p || p.wireText(it) == b.profile } &&
            ("session_id" !in p || b.runtime != null && p.wireText("session_id") == b.runtime) &&
            ("stored_session_id" !in p || b.stored != null && p.wireText("stored_session_id") == b.stored)

    private fun onServerRequest(r: ServerRequest, resumed: ServerRequest.Binding? = null) {
        invalidateForeignRequests()
        when {
            r.method in ANSWERED -> {
                if (requestOwner == null || r.id.isBlank()) return
                val runtime = r.params.wireText("session_id")
                val b = resumed ?: if (runtime != null && chatLoaded.isInitialized() && chat.runtimeId == runtime) {
                    chat.requestBinding() ?: return
                } else ServerRequest.Binding(profile, null, runtime, connectedEpoch, null)
                if (!matchesRequest(r.params, b)) return
                // Replies carry only the request ID. Never leave two answerable copies.
                val old = requests.firstOrNull { it.id == r.id }
                if (old != null) {
                    if (old.binding == b) return
                    requests.remove(old)
                    if (resumed == null) return
                }
                val bound = r.copy(binding = b)
                requests += bound
                if (r.method == "approval" && b.profile == profile && runtime != null) {
                    liveCall.approvalArrived(bound, r.params.str("description") ?: r.params.str("command") ?: "${app.hermesandroid.ui.shell.defaultProfileTitle} is asking for permission.")
                }
            }
            r.method in WINDOW_METHODS -> if (client.declinesNotShown) client.replyError(r.id, 4404, "not shown on this client")
            // Anything unanswered makes the agent wait out its deadline, so decline at once.
            else -> client.replyError(r.id, -32601, "no handler for server request: ${r.method}")
        }
    }

    internal fun currentRequest(r: ServerRequest): Boolean = requestOwner != null && requestOwner == drawerOwner() &&
        r.binding?.epoch == connectedEpoch && requests.any { it === r } && client.connected.value &&
        client.authenticatedOrigin?.let { client.matchesOrigin(it) } == true

    internal fun chatRequest(r: ServerRequest): Boolean {
        val b = r.binding ?: return false
        if (!currentRequest(r) || b.profile != chat.pickerProfile) return false
        if (b.opened != null) return b == chat.requestBinding()
        return b.runtime == null || b.runtime == chat.runtimeId && chat.requestBinding() != null
    }

    fun answer(r: ServerRequest, result: kotlinx.serialization.json.JsonObject) {
        invalidateForeignRequests()
        if (!chatRequest(r)) return
        sendAnswer(r, result)
    }

    internal fun voiceRequest(r: ServerRequest) = r.method == "approval" && r.binding?.profile == profile &&
        currentRequest(r) && (r.binding.opened == null || chatRequest(r))

    internal fun answerVoice(r: ServerRequest, choice: String, consume: () -> Unit): Boolean {
        if (!voiceRequest(r) || choice != "once" && choice != "deny") return false
        if ("choices" in r.params) {
            val options = r.params["choices"] as? JsonArray ?: return false
            if (options.any { it !is JsonPrimitive || !it.isString } || JsonPrimitive(choice) !in options) return false
        }
        // Spend a valid voice decision once, even if the socket refuses it. Keep the card on failure.
        consume()
        return sendAnswer(r, kotlinx.serialization.json.buildJsonObject { put("choice", JsonPrimitive(choice)) })
    }

    private fun sendAnswer(r: ServerRequest, result: kotlinx.serialization.json.JsonObject) =
        client.reply(r.id, result) && requests.remove(r)

    /** Re-deliver requests a resumed session reports as still open. */
    fun adoptOpenRequests(open: JsonArray?, resumed: ServerRequest.Binding? = null) {
        open.orEmpty().mapNotNull { it.obj() }.forEach { req ->
            val id = req.wireText("id") ?: return@forEach
            if (resumed != null && !matchesRequest(req, resumed)) return@forEach
            onServerRequest(ServerRequest(id, req.str("method").orEmpty(), req["params"].obj() ?: EMPTY_OBJECT), resumed)
        }
    }

    private companion object {
        val ANSWERED = setOf("approval", "clarify", "sudo", "secret", "vault.unlock_prompt")
        val WINDOW_METHODS = setOf("preview.read", "preview.act", "terminal.read", "window.read", "tour")
    }
}
