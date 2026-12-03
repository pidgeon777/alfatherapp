package app.hermesandroid.route

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class RootPage { Home, Login, Chat }

/** A single root, not a growing navigation stack. Connection epochs never drive navigation. */
class RootRoute {
    var page by mutableStateOf(RootPage.Home)
        private set
    private var drawerRequested = false
    var entry by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    var fromHome = false
        private set

    fun enterChat(drawer: Boolean) {
        fromHome = page == RootPage.Home
        entry++
        drawerRequested = drawer
        page = RootPage.Chat
    }

    fun enterLogin() { drawerRequested = false; page = RootPage.Login }
    fun takeDrawer(): Boolean = drawerRequested.also { drawerRequested = false }
    fun backToHome(): Boolean {
        if (page == RootPage.Home) return false
        drawerRequested = false
        page = RootPage.Home
        return true
    }
}
