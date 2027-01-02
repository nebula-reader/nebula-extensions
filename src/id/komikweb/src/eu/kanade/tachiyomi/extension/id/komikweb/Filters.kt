package eu.kanade.tachiyomi.extension.id.komikweb

import eu.kanade.tachiyomi.source.model.Filter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) :
    Filter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class OrderFilter :
    UriPartFilter(
        "Urutan",
        arrayOf(
            Pair("Terbaru", "terbaru"),
            Pair("Terpopuler", "terpopuler"),
        ),
    )

class TypeFilter :
    UriPartFilter(
        "Tipe",
        arrayOf(
            Pair("Semua", ""),
            Pair("Manga", "manga"),
            Pair("Manhwa", "manhwa"),
            Pair("Manhua", "manhua"),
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
            Pair("Gore", "gore"),
            Pair("Harem", "harem"),
            Pair("Historical", "historical"),
            Pair("Horror", "horror"),
            Pair("Isekai", "isekai"),
            Pair("Josei", "josei"),
            Pair("Magic", "magic"),
            Pair("Martial Arts", "martial-arts"),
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
            Pair("Super Power", "super-power"),
            Pair("Supernatural", "supernatural"),
            Pair("Survival", "survival"),
            Pair("Thriller", "thriller"),
            Pair("Tragedy", "tragedy"),
            Pair("Vampire", "vampire"),
            Pair("Villainess", "villainess"),
            Pair("Webtoon", "webtoon"),
            Pair("Yuri", "yuri"),
        ),
    )
