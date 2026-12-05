package app.hermesandroid.sessions

import app.hermesandroid.R
import java.text.BreakIterator
import java.text.Collator
import java.util.Locale

internal val DrawerLayout.label: Int get() = when (this) {
    DrawerLayout.Original -> R.string.drawer_original
    DrawerLayout.Essential -> R.string.drawer_name_1
    DrawerLayout.Index -> R.string.drawer_name_2
    DrawerLayout.Tree -> R.string.drawer_name_3
    DrawerLayout.Activity -> R.string.drawer_name_4
    DrawerLayout.Search -> R.string.drawer_name_5
    DrawerLayout.Rail -> R.string.drawer_name_6
    DrawerLayout.Radar -> R.string.drawer_name_7
    DrawerLayout.Ledger -> R.string.drawer_name_8
    DrawerLayout.Lens -> R.string.drawer_name_9
    DrawerLayout.Accordion -> R.string.drawer_name_10
}
internal val DrawerLayout.description get() = when (this) {
    DrawerLayout.Original -> R.string.drawer_desc_0
    DrawerLayout.Essential -> R.string.drawer_desc_1
    DrawerLayout.Index -> R.string.drawer_desc_2
    DrawerLayout.Tree -> R.string.drawer_desc_3
    DrawerLayout.Activity -> R.string.drawer_desc_4
    DrawerLayout.Search -> R.string.drawer_desc_5
    DrawerLayout.Rail -> R.string.drawer_desc_6
    DrawerLayout.Radar -> R.string.drawer_desc_7
    DrawerLayout.Ledger -> R.string.drawer_desc_8
    DrawerLayout.Lens -> R.string.drawer_desc_9
    DrawerLayout.Accordion -> R.string.drawer_desc_10
}

internal enum class Band(val title: Int) {
    Pinned(R.string.chatsscreen_pinned), Today(R.string.chatsscreen_today), Yesterday(R.string.chatsscreen_yesterday),
    Week(R.string.chatsscreen_week), Older(R.string.chatsscreen_older), Recent(R.string.drawer_recent),
    Alpha(R.string.drawer_alpha), Tree(R.string.drawer_tree), Timeline(R.string.drawer_timeline),
    Titles(R.string.drawer_titles), Ledger(R.string.drawer_ledger), None(0);
}
internal data class DrawerEntry(val row: SessionRow, val number: Int, val initial: String = "")
internal data class DrawerBand(val band: Band, val entries: List<DrawerEntry>)

/** Length-prefixed pieces keep arbitrary IDs unambiguous. Scope is the authenticated dashboard slot. */
internal fun SessionRow.drawerKey(scope: String, currentProfile: String): String {
    val owner = profile ?: currentProfile
    return "session:${scope.length}:$scope:${owner.length}:$owner:$id"
}
internal fun drawerBands(rows: List<SessionRow>, layout: DrawerLayout, today: Long, flat: Boolean,
                         queryActive: Boolean, locale: Locale): List<DrawerBand> {
    val chronological = compareByDescending<SessionRow> { it.updated }
    val ordered = when (layout) {
        DrawerLayout.Index -> Collator.getInstance(locale).let { collator -> rows.sortedWith { a,b -> collator.compare(a.title, b.title) } }
        DrawerLayout.Activity -> rows.sortedWith(chronological)
        DrawerLayout.Original -> rows
        else -> rows.sortedWith(compareByDescending<SessionRow> { it.pinned }.then(chronological))
    }
    val initials = if (layout == DrawerLayout.Index) BreakIterator.getCharacterInstance(locale) else null
    var previous = ""; var number = 0
    val groups = linkedMapOf<Band,MutableList<DrawerEntry>>()
    for (r in ordered) {
        val dayBand = when {
            r.pinned -> Band.Pinned
            r.updated * 1000 >= today -> Band.Today
            today - r.updated * 1000 < 86400000 -> Band.Yesterday
            today - r.updated * 1000 < 7L * 86400000L -> Band.Week
            else -> Band.Older
        }
        val group = when {
            queryActive && layout != DrawerLayout.Original -> Band.Titles
            layout == DrawerLayout.Index -> Band.Alpha
            layout == DrawerLayout.Activity -> Band.Timeline
            layout == DrawerLayout.Tree -> Band.Tree
            layout == DrawerLayout.Ledger -> Band.Ledger
            layout == DrawerLayout.Essential -> if (r.pinned) Band.Pinned else Band.Recent
            layout.searchFirst -> Band.Recent
            flat -> Band.None
            else -> dayBand
        }
        val letter = initials?.let { it.setText(r.title); val end = it.next(); if (end > 0) r.title.substring(0,end).uppercase(locale) else "#" }.orEmpty()
        groups.getOrPut(group) { mutableListOf() } += DrawerEntry(r, ++number, letter.takeIf { it != previous }.orEmpty())
        previous = letter
    }
    return Band.entries.mapNotNull { b -> groups[b]?.let { DrawerBand(b,it) } }
}
