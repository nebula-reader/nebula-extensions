package eu.kanade.tachiyomi.extension.id.manhuaid

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    UriPartFilter(
        "Tipe",
        arrayOf(
            Pair("Semua", ""),
            Pair("Manhwa", "Manhwa"),
            Pair("Manga", "Manga"),
            Pair("Manhua", "Manhua"),
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            Pair("Semua", ""),
            Pair("Ongoing", "Ongoing"),
            Pair("Completed", "Completed"),
            Pair("End", "End"),
        ),
    )

class SortFilter :
    UriPartFilter(
        "Urutan",
        arrayOf(
            Pair("Update Terbaru", ""),
            Pair("Terpopuler", "popular"),
        ),
    )

// Adult genres (adult, hentai, smut, mature, ecchi, doujinshi) are intentionally omitted
class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("Semua", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Apocalypse", "apocalypse"),
            Pair("Comedy", "comedy"),
            Pair("Cooking", "cooking"),
            Pair("Crime", "crime"),
            Pair("Dark Fantasy", "dark-fantasy"),
            Pair("Demons", "demons"),
            Pair("Drama", "drama"),
            Pair("Fantasy", "fantasy"),
            Pair("Game", "game"),
            Pair("Gender Bender", "gender-bender"),
            Pair("Genius", "genius"),
            Pair("Gore", "gore"),
            Pair("Harem", "harem"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Isekai", "isekai"),
            Pair("Josei", "josei"),
            Pair("Magic", "magic"),
            Pair("Mahou Shoujo", "mahou-shoujo"),
            Pair("Martial Arts", "martial-arts"),
            Pair("MC Rebirth", "mc-rebirth"),
            Pair("Mecha", "mecha"),
            Pair("Medical", "medical"),
            Pair("Military", "military"),
            Pair("Monsters", "monsters"),
            Pair("Murim", "murim"),
            Pair("Music", "music"),
            Pair("Mystery", "mystery"),
            Pair("One Shot", "one-shot"),
            Pair("Police", "police"),
            Pair("Psychological", "psychological"),
            Pair("Regression", "regression"),
            Pair("Reincarnation", "reincarnation"),
            Pair("Revenge", "revenge"),
            Pair("Romance", "romance"),
            Pair("School", "school"),
            Pair("School Life", "school-life"),
            Pair("Sci-fi", "sci-fi"),
            Pair("Seinen", "seinen"),
            Pair("Shoujo", "shoujo"),
            Pair("Shoujo Ai", "shoujo-ai"),
            Pair("Shounen", "shounen"),
            Pair("Shounen Ai", "shounen-ai"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Sports", "sports"),
            Pair("Supernatural", "supernatural"),
            Pair("Survival", "survival"),
            Pair("System", "system"),
            Pair("Thriller", "thriller"),
            Pair("Tragedy", "tragedy"),
            Pair("Villainess", "villainess"),
            Pair("Webtoon", "webtoon"),
            Pair("Wuxia", "wuxia"),
            Pair("Xianxia", "xianxia"),
            Pair("Xuanhuan", "xuanhuan"),
            Pair("Yuri", "yuri"),
        ),
    )
