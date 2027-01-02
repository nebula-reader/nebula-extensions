package eu.kanade.tachiyomi.extension.id.pojokmanga

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

// Genre dewasa (adult/hentai/smut/ecchi/mature/lolicon/shotacon/dll) sengaja
// TIDAK dimasukkan: extension ini SAFE.
class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("Semua", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Comedy", "comedy"),
            Pair("Drama", "drama"),
            Pair("Fantasy", "fantasy"),
            Pair("Romance", "romance"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Shounen", "shounen"),
            Pair("Shoujo", "shoujo"),
            Pair("Seinen", "seinen"),
            Pair("Josei", "josei"),
            Pair("Isekai", "isekai"),
            Pair("School Life", "school-life"),
            Pair("Supernatural", "supernatural"),
            Pair("Mystery", "mystery"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Thriller", "thriller"),
            Pair("Psychological", "psychological"),
            Pair("Sci-fi", "sci-fi"),
            Pair("Martial Arts", "martial-arts"),
            Pair("Murim", "murim"),
            Pair("Regression", "regression"),
            Pair("Reincarnation", "reincarnation"),
            Pair("System", "system"),
            Pair("Harem", "harem"),
            Pair("Webtoon", "webtoon"),
            Pair("Zombies", "zombies"),
            Pair("Vampire", "vampire"),
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            Pair("Semua", ""),
            Pair("Ongoing", "ongoing"),
            Pair("Tamat", "tamat"),
        ),
    )

class TypeFilter :
    UriPartFilter(
        "Tipe",
        arrayOf(
            Pair("Semua", ""),
            Pair("Manhwa", "manhwa"),
            Pair("Manga", "manga"),
            Pair("Manhua", "manhua"),
        ),
    )

class OrderByFilter :
    UriPartFilter(
        "Urutkan",
        arrayOf(
            Pair("Update Terbaru", "terbaru"),
            Pair("Populer", "populer"),
            Pair("A-Z", "az"),
            Pair("Rating", "rating"),
        ),
    )
