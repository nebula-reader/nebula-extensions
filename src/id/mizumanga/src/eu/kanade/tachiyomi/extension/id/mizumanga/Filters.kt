package eu.kanade.tachiyomi.extension.id.mizumanga

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    UriPartFilter(
        "Tipe",
        arrayOf(
            Pair("Semua", "all"),
            Pair("Manga", "manga"),
            Pair("Manhwa", "manhwa"),
            Pair("Manhua", "manhua"),
        ),
    )

class SortFilter :
    UriPartFilter(
        "Urutkan",
        arrayOf(
            Pair("Terbaru", "latest"),
            Pair("Terpopuler", "popular"),
            Pair("Rating Tertinggi", "rating"),
            Pair("Trending", "trending"),
        ),
    )

// Genre dewasa (adult/hentai/smut/ecchi/dewasa) sengaja tidak ditawarkan.
class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("Semua", "all"),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Comedy", "comedy"),
            Pair("Drama", "drama"),
            Pair("Fantasy", "fantasy"),
            Pair("Girls Love", "girls-love"),
            Pair("Gore", "gore"),
            Pair("Harem", "harem"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Isekai", "isekai"),
            Pair("Josei", "josei"),
            Pair("Martial Arts", "martial-arts"),
            Pair("Mecha", "mecha"),
            Pair("Mystery", "mystery"),
            Pair("Ninja", "ninja"),
            Pair("Psychological", "psychological"),
            Pair("Reincarnation", "reincarnation"),
            Pair("Revenge", "revenge"),
            Pair("Romance", "romance"),
            Pair("School", "school"),
            Pair("School Life", "school-life"),
            Pair("Sci-Fi", "sci-fi"),
            Pair("Seinen", "seinen"),
            Pair("Shoujo", "shoujo"),
            Pair("Shounen", "shounen"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Sports", "sports"),
            Pair("Supernatural", "supernatural"),
            Pair("Thriller", "thriller"),
            Pair("Tragedy", "tragedy"),
            Pair("Yuri", "yuri"),
        ),
    )
