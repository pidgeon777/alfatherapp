package app.hermesandroid.chat

internal fun showJumpToStart(index: Int, offset: Int, hasOlder: Boolean): Boolean =
    hasOlder || index > 0 || offset > 0

internal suspend fun jumpToHistoryStart(current: () -> Boolean, hasOlder: () -> Boolean,
                                        loadOlder: suspend () -> Unit, scrollToStart: suspend () -> Unit) {
    while (current() && hasOlder()) loadOlder()
    if (current()) scrollToStart()
}
