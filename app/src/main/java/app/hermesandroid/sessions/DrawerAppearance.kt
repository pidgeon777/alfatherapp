package app.hermesandroid.sessions

import app.hermesandroid.R

enum class ConversationView(val id: String, val title: Int) {
    Classic("classic", R.string.v3_classic), Compact("v3_01", R.string.v3_one),
    DoubleRow("v3_02", R.string.v3_two), Register("v3_03", R.string.v3_three),
    Avatar("v3_04", R.string.v3_four), Groups("v3_05", R.string.v3_five),
    Path("v3_06", R.string.v3_six), Detail("v3_07", R.string.v3_seven),
    Quick("v3_08", R.string.v3_eight), Draft("v3_09", R.string.v3_nine),
    Lane("v3_10", R.string.v3_ten);
}

enum class ReceiptFormat(val title: Int) {
    Relative(R.string.v3_relative), Absolute(R.string.v3_absolute), Iso(R.string.v3_iso)
}

data class ConversationOptions(
    val view: ConversationView = ConversationView.Classic,
    val model: Boolean = true, val messages: Boolean = true, val time: Boolean = true,
    val format: ReceiptFormat = ReceiptFormat.Relative, val hideDraft: Boolean = false,
    val animateActivity: Boolean = true,
)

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
