package app.hermesandroid.sessions

/** Persist wire IDs, never enum ordinals or translated labels. The original is not concept 01. */
enum class DrawerLayout(val id: String) {
    Original("original"), Essential("01"), Index("02"), Tree("03"), Activity("04"), Search("05"),
    Rail("06"), Radar("07"), Ledger("08"), Lens("09"), Accordion("10");

    val searchFirst get() = this == Search || this == Lens
    companion object {
        fun fromId(raw: String?) = entries.firstOrNull { it.id == raw } ?: Original
    }
}

data class DrawerAppearance(
    val layout: DrawerLayout = DrawerLayout.Original,
    val modelPhase: Boolean = false,
    val activityCount: Boolean = false,
)
