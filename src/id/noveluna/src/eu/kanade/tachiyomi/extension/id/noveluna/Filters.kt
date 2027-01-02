package eu.kanade.tachiyomi.extension.id.noveluna

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    UriPartFilter(
        "Tipe",
        arrayOf(
            Pair("Semua Komik", "comic"),
            Pair("Manhwa", "manhwa"),
            Pair("Manga", "manga"),
            Pair("Manhua", "manhua"),
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            Pair("Semua", ""),
            Pair("Ongoing", "ongoing"),
            Pair("Completed", "completed"),
        ),
    )

class SortFilter :
    UriPartFilter(
        "Urutan",
        arrayOf(
            Pair("Terbaru", "latest"),
            Pair("Terpopuler", "popular"),
        ),
    )

// Adult genres (mature, ecchi) are intentionally omitted
class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("Semua", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Comedy", "comedy"),
            Pair("Cooking", "cooking"),
            Pair("Crime", "crime"),
            Pair("Demon", "demon"),
            Pair("Demons", "demons"),
            Pair("Drama", "drama"),
            Pair("Fantasy", "fantasy"),
            Pair("Game", "game"),
            Pair("Genius", "genius"),
            Pair("Harem", "harem"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Isekai", "isekai"),
            Pair("Josei", "josei"),
            Pair("Magic", "magic"),
            Pair("Martial Arts", "martial-arts"),
            Pair("MC Rebirth", "mc-rebirth"),
            Pair("Military", "military"),
            Pair("Monsters", "monsters"),
            Pair("Murim", "murim"),
            Pair("Mystery", "mystery"),
            Pair("Project", "project"),
            Pair("Psychological", "psychological"),
            Pair("Regression", "regression"),
            Pair("Reincarnation", "reincarnation"),
            Pair("Romance", "romance"),
            Pair("School", "school"),
            Pair("School Life", "school-life"),
            Pair("Sci-fi", "sci-fi"),
            Pair("Seinen", "seinen"),
            Pair("Shoujo", "shoujo"),
            Pair("Shounen", "shounen"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Sports", "sports"),
            Pair("Super Power", "super-power"),
            Pair("Supernatural", "supernatural"),
            Pair("Survival", "survival"),
            Pair("Thriller", "thriller"),
            Pair("Time Travel", "time-travel"),
            Pair("Tragedy", "tragedy"),
            Pair("Webtoons", "webtoons"),
        ),
    )
