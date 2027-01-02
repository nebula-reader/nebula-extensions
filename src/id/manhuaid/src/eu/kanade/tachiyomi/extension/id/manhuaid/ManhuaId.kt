package eu.kanade.tachiyomi.extension.id.manhuaid

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.Instant
import java.time.OffsetDateTime

@Source
abstract class ManhuaId : KeiSource() {

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        fetchManga(page, sort = "popular")

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        fetchManga(page)

    private suspend fun fetchManga(
        page: Int,
        search: String? = null,
        sort: String? = null,
        genre: String? = null,
        type: String? = null,
        status: String? = null,
    ): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("manga")
            if (!search.isNullOrBlank()) addQueryParameter("search", search)
            if (!sort.isNullOrEmpty()) addQueryParameter("sort", sort)
            if (!genre.isNullOrEmpty()) addQueryParameter("genre", genre)
            if (!type.isNullOrEmpty()) addQueryParameter("type", type)
            if (!status.isNullOrEmpty()) addQueryParameter("status", status)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return mangaPageParse(fetchProps(url))
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage =
        fetchManga(
            page = page,
            search = query.takeIf { it.isNotBlank() },
            sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart(),
            genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart(),
            type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart(),
            status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart(),
        )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        // /manga/<slug>[/chapter/<number>]
        if (segments.size < 2 || segments[0] != "manga") return null
        val manga = SManga.create().apply { this.url = "/manga/${segments[1]}" }
        getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga().apply {
            initialized = true
        }
    }.getOrNull()

    // ======================= Details and Chapters ==========================
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val props = fetchProps(getMangaUrl(manga).toHttpUrl())
        val detail = props.obj("manga")
        return SMangaUpdate(
            manga = parseDetails(detail).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = parseChapters(manga.url, detail?.arr("chapters")),
        )
    }

    private fun parseDetails(detail: JsonObject?): SManga = SManga.create().apply {
        if (detail == null) return@apply
        title = detail.str("title").orEmpty()
        thumbnailUrl = detail.str("poster")
        author = detail.str("author")?.takeIf { it.isNotEmpty() && it != "-" }
        artist = detail.str("artist")?.takeIf { it.isNotEmpty() && it != "-" }
        description = detail.str("synopsis")?.let { stripHtml(it) }
        genres = detail.arr("genres")?.mapNotNull { it.jsonObject.str("name") }?.distinct().orEmpty()
        status = when (detail.str("status")?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed", "complete", "tamat", "end" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        contentRating = when {
            genres.any { it.lowercase() in ADULT_GENRES } -> SManga.ContentRating.Adults
            genres.any { it.lowercase() in MATURE_GENRES } -> SManga.ContentRating.Mature
            else -> null
        }
        rating = SManga.Rating.of(detail.str("rating")?.toDoubleOrNull(), max = 10)
        stats = SManga.Stats(views = detail.long("views_count"))
        initialized = true
    }

    private fun parseChapters(mangaUrl: String, chapters: JsonArray?): List<SChapter> =
        chapters?.mapNotNull { element ->
            val chapter = element.jsonObject
            val numberValue = chapter.double("chapter_number")
                ?: chapter.str("slug")?.substringAfterLast('-')?.toDoubleOrNull()
                ?: return@mapNotNull null
            SChapter.create().apply {
                url = "$mangaUrl/chapter/${formatNumber(numberValue)}"
                name = chapter.str("title")?.takeIf { it.isNotEmpty() }
                    ?: "Chapter ${formatNumber(numberValue)}"
                number = numberValue
                dateUpload = parseDate(chapter.str("created_at"))
            }
        }.orEmpty()

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val props = fetchProps(getChapterUrl(chapter).toHttpUrl())
        val images = props.obj("chapter")?.arr("images")?.map { it.jsonObject }.orEmpty()
        return images
            .sortedBy { it.int("order") ?: 0 }
            .mapNotNull { it.str("image_path") }
            .mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Genre dewasa (Adult, Hentai, Smut, Mature, Ecchi) disembunyikan."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
        SortFilter(),
    )

    // ============================= Utilities ==============================
    /** Fetches an Inertia page and returns its props object. */
    private suspend fun fetchProps(url: HttpUrl): JsonObject {
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val page = document.selectFirst("[data-page]")?.attr("data-page")?.parseAs<JsonObject>()
        return page?.obj("props") ?: JsonObject(emptyMap())
    }

    private fun mangaPageParse(props: JsonObject): MangasPage {
        val paginator = props.obj("mangas")
        val mangas = paginator?.arr("data")?.mapNotNull { element ->
            val item = element.jsonObject
            // Adult filter: hide adult/mature/ecchi genre titles from lists
            val itemGenres = item.arr("genres")?.mapNotNull {
                it.jsonObject.str("slug") ?: it.jsonObject.str("name")?.lowercase()
            }.orEmpty()
            if (itemGenres.any { it in ADULT_GENRES || it in MATURE_GENRES }) return@mapNotNull null
            val slug = item.str("slug") ?: return@mapNotNull null
            SManga.create().apply {
                title = item.str("title").orEmpty()
                url = "/manga/$slug"
                thumbnailUrl = item.str("poster")
            }
        }.orEmpty()
        val currentPage = paginator?.int("current_page") ?: 1
        val lastPage = paginator?.int("last_page") ?: 1
        return MangasPage(mangas, currentPage < lastPage)
    }

    private fun formatNumber(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()

    private fun stripHtml(html: String): String =
        html.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .trim()

    private fun parseDate(value: String?): Long {
        if (value.isNullOrEmpty()) return 0L
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
            ?: 0L
    }

    private fun JsonObject.obj(key: String): JsonObject? =
        runCatching { this[key]?.jsonObject }.getOrNull()

    private fun JsonObject.arr(key: String): JsonArray? =
        runCatching { this[key]?.jsonArray }.getOrNull()

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() && it != "null" }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull
            ?: (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    companion object {
        private val ADULT_GENRES = setOf("adult", "hentai", "smut", "lolicon", "shotacon")
        private val MATURE_GENRES = setOf("mature", "ecchi", "erotica")
    }
}
