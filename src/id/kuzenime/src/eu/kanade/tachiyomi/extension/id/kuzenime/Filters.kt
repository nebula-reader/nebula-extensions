package eu.kanade.tachiyomi.extension.id.kuzenime

import eu.kanade.tachiyomi.source.model.Filter

// Genre dewasa (adult/hentai/smut/ecchi/mature/dewasa) sengaja tidak ditawarkan.
class GenreFilter :
    Filter.Select<String>(
        "Genre",
        arrayOf(
            "Semua", "Action", "Adventure", "Comedy", "Drama", "Fantasy",
            "Horror", "Mystery", "Romance", "Sci-Fi", "Slice of Life",
            "Sports", "Supernatural",
        ),
    )
