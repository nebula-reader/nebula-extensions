package eu.kanade.tachiyomi.extension.id.omicaso

import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class CatalogDto(
    val items: List<MangaDto> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
    val sections: SectionsDto? = null,
)

@Serializable
class SectionsDto(
    val trending: TrendingDto? = null,
)

@Serializable
class TrendingDto(
    val all: List<MangaDto> = emptyList(),
)

@Serializable
class MangaGenreDto(
    val name: String = "",
    val slug: String = "",
)

@Serializable
class MangaDto(
    private val slug: String,
    private val title: String,
    private val cover: String? = null,
    // "general" / "adult" menurut situs. Klasifikasi situs tidak cukup:
    // mode=general masih memuat judul ber-genre eksplisit (cek live
    // 2027-01-02), jadi genre ikut dicek di isClean().
    private val audience: String? = null,
    private val genres: List<MangaGenreDto> = emptyList(),
) {
    /** Lolos filter dewasa Nebula: audience general + tanpa genre eksplisit. */
    fun isClean(): Boolean =
        audience.equals("general", ignoreCase = true) &&
            genres.none { AdultFilter.isAdultGenre(it.slug.ifBlank { it.name }) }

    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = slug
        title = this@MangaDto.title
        thumbnailUrl = cover?.let {
            when {
                it.startsWith("http") -> it
                it.startsWith("/") -> baseUrl.trimEnd('/') + it
                else -> baseUrl.trimEnd('/') + "/" + it
            }
        }
        genres = this@MangaDto.genres.map { it.name }.filter { it.isNotBlank() }
    }
}

@Serializable
class GenreDto(
    val name: String,
    val value: String,
)

/**
 * Filter dewasa WAJIB Nebula untuk sumber ini (katalog situs mayoritas
 * dewasa: 1.166 adult vs 931 general per 2027-01-02, dan label general
 * pun masih bocor genre eksplisit). Judul dengan genre di daftar ini
 * tidak pernah ditampilkan di populer/latest/search, genre-nya tidak
 * ditawarkan di filter, dan detailnya ditolak.
 */
object AdultFilter {
    private val adultGenres = setOf(
        "adult", "dewasa", "actioadult", "adult-drama", "ahegao", "ass",
        "bdsm", "big-ass", "big-breast", "big-penis", "bikini", "blowjob",
        "breast", "condom", "cunnilingus", "defloration", "doujinsh",
        "doujinshi", "ecchi", "exhibitionism", "femdom", "fetish",
        "fingering", "handjob", "hentai", "hot", "humiliation",
        "impregnation", "inseki", "lactation", "lingerie", "mantap",
        "masturbation", "mature", "milf", "milf-story", "mind-control",
        "nakadashi", "netorare", "netorare-ntr", "omegaverse", "paizuri",
        "penis", "pregnant", "rape", "sex-toys", "sm-bdsm-sub-dom",
        "smut", "stocking", "swimsuit", "uncensored", "virginity", "x-ray",
    )

    // Penanda substring buat varian slug yang belum terdaftar persis.
    private val adultMarkers = listOf(
        "adult", "dewasa", "hentai", "smut", "ecchi", "ahegao", "bdsm",
        "blowjob", "cunnilingus", "fingering", "handjob", "paizuri",
        "nakadashi", "masturbation", "penis", "netorare", "milf",
        "fetish", "femdom", "exhibitionism", "defloration", "lactation",
        "doujin", "uncensored", "sex-toy",
    )

    fun isAdultGenre(raw: String): Boolean {
        val slug = raw.lowercase().trim().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (slug.isEmpty()) return false
        if (slug in adultGenres) return true
        return adultMarkers.any { it in slug }
    }
}
