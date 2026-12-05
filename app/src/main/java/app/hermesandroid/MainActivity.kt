package app.hermesandroid

import app.hermesandroid.ui.components.NoticeBar
import androidx.compose.foundation.layout.imePadding
import android.content.Intent
import app.hermesandroid.route.RootPage
import app.hermesandroid.route.HomeOptionsSheet
import androidx.compose.runtime.saveable.rememberSaveable
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import app.hermesandroid.ui.shell.PredictiveBackLayer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import app.hermesandroid.chat.ChatScreen
import app.hermesandroid.login.LoginScreen
import app.hermesandroid.sessions.ArtifactsPage
import app.hermesandroid.sessions.ProjectsScreen
import app.hermesandroid.sessions.Sidebar
import app.hermesandroid.ui.theme.frosted
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import app.hermesandroid.settings.SettingsScreen
import app.hermesandroid.ui.components.AppIconArt
import app.hermesandroid.ui.components.Eyebrow
import app.hermesandroid.ui.components.SettingsButton
import app.hermesandroid.ui.components.Wordmark
import app.hermesandroid.ui.theme.Backdrop
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.AfTheme
import app.hermesandroid.ui.theme.LocalHaze
import androidx.compose.runtime.CompositionLocalProvider
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import app.hermesandroid.ui.theme.Motion
import app.hermesandroid.ui.icons.AF

// FragmentActivity: BiometricPrompt needs one.
class MainActivity : FragmentActivity() {
    private var stoppedAt = 0L
    private var pendingLaunch by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null || savedInstanceState.getBoolean("pendingLaunch")) pendingLaunch = intent
        if (intent?.hasExtra(app.hermesandroid.voice.HermesCalls.EXTRA_CALL) == true) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val graph = graph
        setContent {
            AfTheme {
                if (graph.locked && graph.store.biometricLock) LockScreen(::authenticate) else {
                    LaunchedEffect(pendingLaunch) { pendingLaunch?.let { handleLink(it); pendingLaunch = null } }
                    Root(graph, onExit = ::finishAffinity)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        app.hermesandroid.push.AppVisibility.foreground = false
        app.hermesandroid.push.Progress.appHidden(this, graph.store)
        graph.wake.hidden()
    }

    override fun onStart() {
        super.onStart()
        if (stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt > 5 * 60_000 && graph.store.biometricLock) {
            graph.locked = true
            graph.goHome()
        }
        val visible = graph.route.page == RootPage.Chat && !(graph.locked && graph.store.biometricLock)
        app.hermesandroid.push.AppVisibility.foreground = visible
        if (visible) app.hermesandroid.push.Progress.appShown(this, graph.store)
        graph.wake.shown()
        graph.foregroundSharing()

    }

    private fun authenticate() {
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = graph.unlock()
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.mainactivity_unlock_title))
                .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                .build()
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(app.hermesandroid.voice.HermesCalls.EXTRA_CALL)) { setShowWhenLocked(true); setTurnScreenOn(true) }
        setIntent(intent)
        pendingLaunch = intent
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pendingLaunch", pendingLaunch != null)
        super.onSaveInstanceState(outState)
    }

    /** allfather:// (or conduit://, hermes://) connect?url=…&username=…&password=…. Only prefills a new dashboard. */
    private val micPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) talk() else graph.notify(getString(R.string.mainactivity_mic_needed, app.hermesandroid.ui.shell.defaultProfileTitle))
    }

    /** "Talk" from a shortcut, the widget or the tile: a Gemini Live call once the mic is allowed. */
    private fun talk() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(android.Manifest.permission.RECORD_AUDIO); return
        }
        graph.talkWhenReady { graph.notify(it) }
    }

    private fun handleLink(intent: Intent?) {
        when (intent?.getStringExtra(app.hermesandroid.launcher.EXTRA_LAUNCH)) {
            app.hermesandroid.launcher.LAUNCH_NEW_CHAT -> {
                intent.removeExtra(app.hermesandroid.launcher.EXTRA_LAUNCH)
                graph.openShortcutDraft()
                return
            }
            app.hermesandroid.launcher.LAUNCH_TALK -> { intent.removeExtra(app.hermesandroid.launcher.EXTRA_LAUNCH); talk(); return }
        }
        if (intent?.getBooleanExtra(app.hermesandroid.sharesheet.EXTRA_SHARED, false) == true) {
            intent.removeExtra(app.hermesandroid.sharesheet.EXTRA_SHARED)
            graph.openShared()
            return
        }
        app.hermesandroid.voice.HermesCalls.decode(intent?.getStringExtra(app.hermesandroid.voice.HermesCalls.EXTRA_CALL))?.let { call ->
            // Answered from the lock screen: show over it and wake the screen.
            setShowWhenLocked(true); setTurnScreenOn(true)
            intent?.removeExtra(app.hermesandroid.voice.HermesCalls.EXTRA_CALL)
            graph.answerIncoming(call)
            return
        }
        val session = intent?.getStringExtra(app.hermesandroid.push.EXTRA_SESSION)
        val pulse = intent?.getBooleanExtra(app.hermesandroid.push.EXTRA_PULSE, false) == true
        if (session != null || pulse) {
            graph.openFromPush(intent.getStringExtra(app.hermesandroid.push.EXTRA_DASHBOARD), intent.getStringExtra(app.hermesandroid.push.EXTRA_PROFILE), session, intent.getStringExtra(app.hermesandroid.push.EXTRA_TITLE), pulse)
            intent.removeExtra(app.hermesandroid.push.EXTRA_SESSION)
            intent.removeExtra(app.hermesandroid.push.EXTRA_PULSE)
            return
        }
        val uri = intent?.data ?: run {
            if (intent?.action == Intent.ACTION_MAIN) graph.goHome()
            else if (graph.liveCall.active) graph.talkWhenReady { graph.notify(it) }
            return
        }
        if (uri.host != "connect") return
        graph.beginAddDashboard()
        graph.login.prefill(uri.toString())
        intent.data = null
    }
}

@Composable
private fun LockScreen(onUnlock: () -> Unit) {
    val c = C.colors
    LaunchedEffect(Unit) { onUnlock() }
    Box(Modifier.fillMaxSize()) {
        Backdrop(Modifier.fillMaxSize())
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            AppIconArt(96.dp)
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Eyebrow(stringResource(R.string.mainactivity_locked))
                Wordmark(stringResource(R.string.app_name))
            }
            SettingsButton(stringResource(R.string.mainactivity_unlock), AF.Fingerprint, prominent = true, onClick = onUnlock)
        }
    }
}

/**
 * RootView → LoginView or the home: the chat (Claude's structure), the sidebar on the left with the chats and every
 * other section, and those sections as pages over the chat.
 */
@Composable
internal fun Root(graph: AppGraph, onExit: () -> Unit) {
    graph.modules.EditorHost(graph) { RootPages(graph, onExit) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RootPages(graph: AppGraph, onExit: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.DisposableEffect(graph.route.page) {
        val visible = graph.route.page == RootPage.Chat
        app.hermesandroid.push.AppVisibility.foreground = visible
        if (visible) app.hermesandroid.push.Progress.appShown(context, graph.store)
        else app.hermesandroid.push.Progress.appHidden(context, graph.store)
        onDispose { app.hermesandroid.push.AppVisibility.foreground = false }
    }
    when (graph.route.page) {
        RootPage.Home -> {
            BackHandler(onBack = onExit)
            var options by rememberSaveable { mutableStateOf(false) }
            graph.modules.Home(graph) { options = true }
            if (options) HomeOptionsSheet(graph) { options = false }
            return
        }
        RootPage.Login -> {
            BackHandler(enabled = !WindowInsets.isImeVisible, onBack = graph::cancelAddDashboard)
            LoginScreen(graph)
            return
        }
        RootPage.Chat -> Unit
    }
    androidx.compose.runtime.key(graph.route.entry) {
        val id = graph.activeDashboard
        val look = graph.looks.get(id)
        app.hermesandroid.devices.ProvideDeviceBackdrop(id, look, chat = false) {
            Box(Modifier.fillMaxSize()) {
                ChatRoot(graph)
                if (graph.route.fromHome) app.hermesandroid.devices.DeviceEntryFade(id, look)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatRoot(graph: AppGraph) {
    val chat = graph.chat
    val initialDrawer = remember { if (graph.route.takeDrawer()) DrawerValue.Open else DrawerValue.Closed }
    val drawer = rememberDrawerState(initialDrawer)
    val scope = rememberCoroutineScope()
    var drawerMotion by remember { mutableStateOf<Job?>(null) }
    fun drawerMoving() = drawerMotion?.isActive == true || drawer.isAnimationRunning || drawer.currentValue != drawer.targetValue
    val openDrawer: () -> Unit = {
        if (drawer.isClosed && !drawerMoving()) drawerMotion = scope.launch { drawer.open() }
    }
    // Whatever covers the chat (a page, the sidebar, a bot room, a call) takes the composer's keyboard with it.
    val focus = LocalFocusManager.current
    // targetValue: the keyboard goes as the sidebar starts opening, not after (isOpen flips only once it has settled).
    var composer by remember { mutableStateOf(0.dp) }
    fun hasOverlay() = graph.page != null || graph.bots.room != null || graph.showCall
    val covered = hasOverlay() || drawer.isOpen || drawer.targetValue == DrawerValue.Open
    LaunchedEffect(covered) { if (covered) focus.clearFocus() }
    val imeOpen by rememberUpdatedState(WindowInsets.isImeVisible)
    fun handlesRootBack() = !imeOpen && !hasOverlay() && graph.notices.sheets == 0
    val drawerBackProgress = remember { Animatable(0f) }
    // Register before the page, room, call and IME handlers so the innermost surface still wins.
    PredictiveBackHandler(enabled = handlesRootBack()) { events ->
        val from = drawer.currentValue
        val startedAtRest = !drawerMoving()
        var committed = false
        try {
            events.collect { if (startedAtRest && from == DrawerValue.Open) drawerBackProgress.snapTo(it.progress) }
            // A cancelled gesture never reaches here. A gesture that started during a drawer transition must not
            // navigate the next surface, even if the drawer settles before the gesture commits.
            if (startedAtRest && handlesRootBack() && !drawerMoving() && drawer.currentValue == from) {
                committed = true
                if (from == DrawerValue.Open) graph.goHome() else openDrawer()
            }
        } finally {
            if (!committed) scope.launch { drawerBackProgress.animateTo(0f, Motion.page()) }
        }
    }
    // What the sidebar's frosted glass blurs: the chat, or a page just picked in the sidebar as it closes over it.
    val haze = rememberHazeState()
    // The notice sits over everything, the sidebar included (an archive there shows its Undo above the scrim). An open
    // sheet is a window of its own above all this: while one is, the sheet draws the notice.
    CompositionLocalProvider(app.hermesandroid.ui.components.LocalNotices provides graph.notices) {
    Box(Modifier.fillMaxSize()) {
    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = graph.page == null || drawer.isOpen,
        scrimColor = Color.Black.copy(alpha = 0.45f),
        drawerContent = {
            val sheet = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp)
            // Do not install Material's competing back callback (it would close to chat). ModalNavigationDrawer
            // still owns the same gestures, scrim and explicit dismiss action.
            ModalDrawerSheet(
                modifier = Modifier.graphicsLayer {
                    val scale = 1f - 0.06f * drawerBackProgress.value
                    scaleX = scale; scaleY = scale
                },
                drawerContainerColor = Color.Transparent,
                drawerShape = sheet,
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
            ) {
                CompositionLocalProvider(LocalHaze provides haze) {
                    Box(Modifier.fillMaxSize().frosted(sheet)) {
                        app.hermesandroid.devices.DevicePanelBackdrop(Modifier.matchParentSize())
                        // A frame first: the picked chat or page composes while nothing moves, then the sidebar closes over it.
                        Sidebar(graph) {
                            drawerMotion = scope.launch { withFrameNanos {}; drawer.close() }
                        }
                    }
                }
            }
        },
    ) {
        Box(Modifier.fillMaxSize().hazeSource(haze)) {
            // Covered, the chat stays composed (pages slide over it) but leaves the accessibility tree: TalkBack
            // otherwise reached its menu, "Nuevo chat" and "Más" under every page.
            Box(if (covered) Modifier.clearAndSetSemantics {} else Modifier) {
                val id = graph.activeDashboard
                app.hermesandroid.devices.ProvideDeviceBackdrop(id, graph.looks.get(id), chat = true) {
                    ChatScreen(graph, onMenu = openDrawer, onComposer = { composer = it })
                }
            }
            // Keep the last page on screen while it slides away.
            var shown by remember { mutableStateOf(graph.panelVisit) }
            graph.panelVisit?.let { shown = it }
            AnimatedVisibility(
                graph.page != null,
                // Picked in the sidebar it is already there under it (one motion: the sidebar closing); else it slides in.
                enter = if (drawer.isOpen) EnterTransition.None else slideInHorizontally(Motion.page()) { it },
                exit = slideOutHorizontally(Motion.page()) { it },
            ) {
                val visit = shown ?: return@AnimatedVisibility
                val back = {
                    if (graph.closePanel(visit)) {
                        // Also reverse a close animation if Back arrived just after choosing a panel.
                        drawerMotion?.cancel()
                        drawerMotion = scope.launch { drawer.open() }
                    }
                }
                PredictiveBackLayer(graph.panelVisit === visit && !imeOpen, onBack = back) {
                    Backdrop(Modifier.fillMaxSize())
                    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                        CompositionLocalProvider(app.hermesandroid.ui.shell.LocalPageScrolled provides remember(shown) { mutableStateOf(false) }) {
                            when (visit.page) {
                                Page.Tasks -> app.hermesandroid.tasks.TasksScreen(graph, bottomInset = 0.dp, onBack = back) { id, title, profile -> chat.open(id, title, profile) }
                                Page.Bots -> app.hermesandroid.bots.BotsScreen(graph, bottomInset = 0.dp, onBack = back)
                                Page.Settings -> SettingsScreen(graph, bottomInset = 0.dp, onBack = back)
                                Page.Projects -> ProjectsScreen(graph, onBack = back)
                                Page.Pulse -> app.hermesandroid.settings.PulseScreen(graph, onBack = back) { id -> chat.open(id, "Pulse") }
                                Page.Artifacts -> ArtifactsPage(graph, 0.dp, onBack = back) { id, title -> chat.open(id, title) }
                            }
                        }
                    }
                }
            }
            var shownRoom by remember { mutableStateOf(graph.bots.room) }
            graph.bots.room?.let { shownRoom = it }
            AnimatedVisibility(
                graph.bots.room != null,
                enter = slideInHorizontally(Motion.page()) { it },
                exit = slideOutHorizontally(Motion.page()) { it },
            ) {
                PredictiveBackLayer(graph.bots.room != null, onBack = graph.bots::closeRoom) { shownRoom?.let { app.hermesandroid.bots.RoomScreen(graph, it) } }
            }
            AnimatedVisibility(
                graph.showCall,
                enter = slideInHorizontally(Motion.page()) { it },
                exit = slideOutHorizontally(Motion.page()) { it },
                modifier = Modifier.zIndex(2f),
            ) {
                val hide = { graph.showCall = false }
                PredictiveBackLayer(graph.showCall, onBack = hide) { app.hermesandroid.voice.LiveCallScreen(graph, hide) }
            }
        }
    }
    // Over the chat it sits just above the composer (whatever it holds); over a page or the sidebar, at the foot.
    NoticeBar(
        graph.notices.current.takeIf { graph.notices.sheets == 0 }, graph.notices::undo, graph.notices::settle,
        Modifier.align(Alignment.BottomCenter).zIndex(3f).navigationBarsPadding().imePadding()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp + if (covered) 0.dp else composer),
    )
    }
    }
    if (imeOpen) BackHandler { focus.clearFocus() }
}
