package eu.kanade.tachiyomi.extension.id.murunime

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

// Genre sesuai daftar genre komik situs (API /api/komik/genres);
// genre dewasa (adult/hentai/smut/ecchi/dewasa) sengaja tidak ditawarkan.
class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            Pair("Semua", "all"),
            Pair("Action", "391b0423-d847-456f-aff0-8b0cfc03066b"),
            Pair("Adventure", "87cc87cd-a395-47af-b27a-93258283bbc6"),
            Pair("Boys' Love", "5920b825-4181-4a17-beeb-9918b0ff7a30"),
            Pair("Comedy", "4d32cc48-9f00-4cca-9b5a-a839f0764984"),
            Pair("Crime", "5ca48985-9a9d-4bd8-be29-80dc0303db72"),
            Pair("Drama", "b9af3a63-f058-46de-a9a0-e0c13906197a"),
            Pair("Fantasy", "cdc58593-87dd-415e-bbc0-2ec27bf404cc"),
            Pair("Girls' Love", "a3c67850-4684-404e-9b7f-c69850ee5da6"),
            Pair("Historical", "33771934-028e-4cb3-8744-691e866a923e"),
            Pair("Horror", "cdad7e68-1419-41dd-bdce-27753074a640"),
            Pair("Isekai", "ace04997-f6bd-436e-b261-779182193d3d"),
            Pair("Magical Girls", "81c836c9-914a-4eca-981a-560dad663e73"),
            Pair("Mecha", "50880a9d-5440-4732-9afb-8f457127e836"),
            Pair("Medical", "c8cbe35b-1b2b-4a3f-9c37-db84c4514856"),
            Pair("Mystery", "ee968100-4191-4968-93d3-f82d72be7e46"),
            Pair("Philosophical", "b1e97889-25b4-4258-b28b-cd7f4d28ea9b"),
            Pair("Psychological", "3b60b75c-a2d7-4860-ab56-05f391bb889c"),
            Pair("Romance", "423e2eae-a7a2-4a8b-ac03-a8351462d71d"),
            Pair("Sci-Fi", "256c8bd9-4904-4360-bf4f-508a76d67183"),
            Pair("Slice of Life", "e5301a23-ebd9-49dd-a0cb-2add944c7fe9"),
            Pair("Sports", "69964a64-2f90-4d33-beeb-f3ed2875eb4c"),
            Pair("Superhero", "7064a261-a137-4d3a-8848-2d385de3a99c"),
            Pair("Thriller", "07251805-a27e-4d59-b488-f0bfbec15168"),
            Pair("Tragedy", "f8f62932-27da-4fe4-8ee1-6779a8c5edba"),
            Pair("Wuxia", "acc803a4-c95a-4c22-86fc-eb6b582d82a2"),
        ),
    )
