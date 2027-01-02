package eu.kanade.tachiyomi.extension.id.mangazuki

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class SortFilter :
    UriPartFilter(
        "Urutan",
        arrayOf(
            Pair("Populer", "popular"),
            Pair("Update Terbaru", "latest"),
        ),
    )
