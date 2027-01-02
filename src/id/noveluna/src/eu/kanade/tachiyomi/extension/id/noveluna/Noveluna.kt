package eu.kanade.tachiyomi.extension.id.noveluna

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
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.Instant
import java.time.OffsetDateTime

@Source
abstract class Noveluna : KeiSource() {

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        fetchSeries(page, type = "comic", sort = "popular")

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        fetchSeries(page, type = "comic", sort = "latest")

    private suspend fun fetchSeries(
        page: Int,
        type: String,
        sort: String? = null,
        genre: String? = null,
        status: String? = null,
    ): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("series")
            addQueryParameter("type", type)
            if (!sort.isNullOrEmpty()) addQueryParameter("sort", sort)
            if (!genre.isNullOrEmpty()) addQueryParameter("genre", genre)
            if (!status.isNullOrEmpty()) addQueryParameter("status", status)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return seriesPageParse(fetchProps(url))
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder().apply {
                addPathSegment("search")
                addQueryParameter("q", query)
                addQueryParameter("type", "comic")
                if (page > 1) addQueryParameter("page", page.toString())
            }.build()
            return seriesPageParse(fetchProps(url))
        }
        return fetchSeries(
            page = page,
            type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "comic",
            sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart(),
            genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart(),
            status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart(),
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        // /id/series/<slug>[/<chapter-slug>]
        if (segments.size < 3 || segments[0] != "id" || segments[1] != "series") return null
        val manga = SManga.create().apply { this.url = "/series/${segments[2]}" }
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
        val mangaUrl = getMangaUrl(manga)
        val document = client.get(mangaUrl, Fetch.DOCUMENT).asJsoup()
        val page = document.selectFirst("[data-page]")?.attr("data-page")?.parseAs<JsonObject>()
        val props = page?.obj("props") ?: JsonObject(emptyMap())
        val series = props.obj("series")

        val allChapters = mutableListOf<SChapter>()
        allChapters += parseChapters(manga.url, props.arr("chapters"))
        val lastPage = props.obj("chaptersMeta")?.int("last_page") ?: 1
        val version = page?.str("version")
        // Remaining chapter pages (30 per page) via lightweight Inertia partial reloads
        for (chapterPage in 2..lastPage) {
            val url = "$mangaUrl?chapter_page=$chapterPage"
            val partialProps = runCatching { fetchPartialProps(url, "Series/Show", version) }.getOrNull()
                ?: fetchProps(url.toHttpUrl())
            allChapters += parseChapters(manga.url, partialProps.arr("chapters"))
        }

        return SMangaUpdate(
            manga = parseDetails(series).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = allChapters.distinctBy { it.url },
        )
    }

    private fun parseDetails(series: JsonObject?): SManga = SManga.create().apply {
        if (series == null) return@apply
        title = series.str("title").orEmpty()
        thumbnailUrl = series.str("cover_url")
        author = series.str("author_name")?.takeIf { it.isNotEmpty() && it != "-" }
        description = series.str("synopsis_id") ?: series.str("synopsis")
        altTitles = series.arr("alt_titles")?.mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        }.orEmpty()
        genres = series.arr("genres")?.mapNotNull { it.jsonObject.str("name") }
            ?.map { it.replaceFirstChar { c -> c.uppercase() } }
            ?.distinct().orEmpty()
        status = when ((series.str("display_status") ?: series.str("status"))?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed", "complete", "tamat" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        contentRating = when {
            series.str("audience") == "18" || genres.any { it.lowercase() in ADULT_GENRES } ->
                SManga.ContentRating.Adults
            genres.any { it.lowercase() in MATURE_GENRES } -> SManga.ContentRating.Mature
            else -> null
        }
        rating = SManga.Rating.of(series.str("rating_avg")?.toDoubleOrNull(), max = 5)
        stats = SManga.Stats(views = series.long("total_views"))
        initialized = true
    }

    private fun parseChapters(mangaUrl: String, chapters: JsonArray?): List<SChapter> =
        chapters?.mapNotNull { element ->
            val chapter = element.jsonObject
            val slug = chapter.str("slug") ?: return@mapNotNull null
            SChapter.create().apply {
                url = "$mangaUrl/$slug"
                name = chapter.str("title")?.takeIf { it.isNotEmpty() }
                    ?: "Chapter ${chapter.str("chapter_label").orEmpty()}"
                number = chapter.str("chapter_label")?.toDoubleOrNull()
                    ?: chapter.double("chapter_number")
                    ?: Double.NaN
                dateUpload = parseDate(chapter.str("published_at"))
            }
        }.orEmpty()

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val props = fetchProps(getChapterUrl(chapter).toHttpUrl())
        return props.arr("pages")?.mapNotNull { it.jsonObject.str("url") }
            ?.mapIndexed { index, url -> Page(index, imageUrl = url) }
            .orEmpty()
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Hanya komik (manhwa/manga/manhua), novel tidak ditampilkan."),
        Filter.Header("Filter diabaikan jika menggunakan pencarian teks."),
        Filter.Header("Konten dewasa (audience 18+, genre mature/ecchi) disembunyikan."),
        Filter.Separator(),
        TypeFilter(),
        GenreFilter(),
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

    /** Inertia partial reload: JSON with only the requested props. */
    private suspend fun fetchPartialProps(url: String, component: String, version: String?): JsonObject {
        val headers = headers.newBuilder()
            .set("X-Inertia", "true")
            .set("X-Inertia-Partial-Component", component)
            .set("X-Inertia-Partial-Data", "chapters,chaptersMeta")
            .apply { if (version != null) set("X-Inertia-Version", version) }
            .build()
        val page = client.get(url, headers, Fetch.XHR).parseAs<JsonObject>()
        return page.obj("props") ?: JsonObject(emptyMap())
    }

    private fun seriesPageParse(props: JsonObject): MangasPage {
        val paginator = props.obj("series")
        val mangas = paginator?.arr("data")?.mapNotNull { element ->
            val item = element.jsonObject
            // Adult filter: hide 18+ audience and mature/ecchi genre titles
            if (item.str("audience") == "18") return@mapNotNull null
            val itemGenres = item.arr("genres")?.mapNotNull { it.jsonObject.str("name") }.orEmpty()
            if (itemGenres.any { it.lowercase() in ADULT_GENRES || it.lowercase() in MATURE_GENRES }) {
                return@mapNotNull null
            }
            val slug = item.str("slug") ?: return@mapNotNull null
            SManga.create().apply {
                title = item.str("title").orEmpty()
                url = "/series/$slug"
                thumbnailUrl = item.str("cover_url")
            }
        }.orEmpty()
        val currentPage = paginator?.int("current_page") ?: 1
        val lastPage = paginator?.int("last_page") ?: 1
        return MangasPage(mangas, currentPage < lastPage)
    }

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

    companion object {
        private val ADULT_GENRES = setOf("adult", "hentai", "smut", "lolicon", "shotacon")
        private val MATURE_GENRES = setOf("mature", "ecchi", "erotica")
    }
}
