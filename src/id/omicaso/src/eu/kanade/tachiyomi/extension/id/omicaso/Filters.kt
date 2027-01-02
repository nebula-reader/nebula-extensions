package eu.kanade.tachiyomi.extension.id.omicaso

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: List<Pair<String, String>>) : Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class SortFilter :
    UriPartFilter(
        "Sort",
        listOf(
            "Latest update" to "updated",
            "Popular" to "popular",
            "Newest" to "created",
        ),
    )

// ModeFilter (All/General/Adult) sengaja dihapus: Nebula selalu
// mode=general + filter genre dewasa di parser, tidak ada pilihan
// buat membuka katalog dewasa dari aplikasi.

class GenreFilter(genres: List<GenreDto>) :
    UriPartFilter(
        "Genre",
        listOf("All" to "") + genres
            .filterNot { AdultFilter.isAdultGenre(it.value) || AdultFilter.isAdultGenre(it.name) }
            .map { it.name to it.value },
    )
