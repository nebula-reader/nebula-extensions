package eu.kanade.tachiyomi.extension.id.mangaquill

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

// Situs tidak punya taksonomi genre/tipe (kategori = series itu sendiri),
// jadi genre dewasa memang tidak bisa ditawarkan; hanya urutan yang ada.
class SortFilter :
    UriPartFilter(
        "Urutan",
        arrayOf(
            Pair("Populer", "popular"),
            Pair("Update Terbaru", "latest"),
        ),
    )
