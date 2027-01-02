package eu.kanade.tachiyomi.extension.id.komikcast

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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

@Source
abstract class Komikcast : KeiSource() {

    // Situs Laravel + Inertia: data halaman ada di JSON script[data-page=app].
    private suspend fun fetchProps(url: HttpUrl): JsonObject {
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val json = document.selectFirst("script[data-page=app]")?.data()
            ?: error("Data tidak ditemukan")
        return json.parseAs<JsonObject>()["props"]?.jsonObject
            ?: error("Data tidak ditemukan")
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        browse(page, query = "", sort = "popular", genre = null, type = null, status = null)

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        browse(page, query = "", sort = "latest", genre = null, type = null, status = null)

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage =
        browse(
            page = page,
            query = query,
            sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: "latest",
            genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()?.takeIf { it != "all" },
            type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()?.takeIf { it != "all" },
            status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart()?.takeIf { it != "all" },
        )

    private suspend fun browse(
        page: Int,
        query: String,
        sort: String,
        genre: String?,
        type: String?,
        status: String?,
    ): MangasPage {
        val url = "$baseUrl/explore".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            genre?.let { addQueryParameter("genre", it) }
            type?.let { addQueryParameter("type", it) }
            status?.let { addQueryParameter("status", it) }
        }.build()
        val props = fetchProps(url)
        val comics = props["comics"]?.jsonObject.orEmpty()
        val mangas = comics.values.mapNotNull { element ->
            val comic = element.jsonObject
            // Filter dewasa wajib: flag is_adult situs + genre dewasa dibuang.
            if (comic.isAdult()) return@mapNotNull null
            val slug = comic.string("slug")?.ifEmpty { null } ?: return@mapNotNull null
            SManga.create().apply {
                title = comic.string("title").orEmpty()
                setUrlWithoutDomain("$baseUrl/series/$slug")
                thumbnailUrl = coverUrl(comic.string("cover_path"))
                genres = comic.genreList()
            }
        }.filter { it.title.isNotEmpty() }
        val hasNext = props["pagination"]?.jsonObject?.string("next_page_url") != null
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        // Pola URL: /series/{slug} dan /series/{slug}/chapter/{nomor}.
        if (url.pathSegments.firstOrNull() != "series") return null
        val slug = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/series/$slug") }
        getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false)
            .manga().apply { initialized = true }
    }.getOrNull()

    // ======================= Details and Chapters ==========================
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = manga.url.trim('/').substringAfterLast('/')
        val props = fetchProps("$baseUrl/series/$slug".toHttpUrl())
        val comic = props["comic"]?.jsonObject ?: error("Komik tidak ditemukan")
        val details = SManga.create().apply {
            url = manga.url
            title = comic.string("title")?.ifEmpty { manga.title } ?: manga.title
            thumbnailUrl = coverUrl(comic.string("cover_path"))
            author = comic.string("author")?.ifEmpty { null }
            artist = comic.string("artist")?.ifEmpty { null }
            genres = comic.genreList()
            status = parseStatus(comic.string("status").orEmpty())
            altTitles = comic.string("alternative_titles")
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                .orEmpty()
            description = comic.string("description")?.ifEmpty { null }
            initialized = true
        }
        // chapters: objek { "nomor": "judul" }, chapter_times: { "nomor": "3 days ago" }.
        val chapterTimes = comic["chapter_times"]?.jsonObject.orEmpty()
        val chapterList = comic["chapters"]?.jsonObject.orEmpty().entries
            .map { (numberText, titleElement) ->
                SChapter.create().apply {
                    val chapterTitle = titleElement.jsonPrimitive.contentOrNull
                        ?.trim()?.ifEmpty { null }
                    name = buildString {
                        append("Chapter $numberText")
                        chapterTitle?.let { append(" - $it") }
                    }
                    setUrlWithoutDomain("$baseUrl/series/$slug/chapter/$numberText")
                    number = numberText.toDoubleOrNull() ?: Double.NaN
                    dateUpload = parseRelativeDate(
                        chapterTimes[numberText]?.jsonPrimitive?.contentOrNull,
                    )
                }
            }
            .sortedByDescending { it.number }
        return SMangaUpdate(details, chapterList)
    }

    private fun parseStatus(text: String): SManga.Status = when (text.lowercase()) {
        "berjalan", "ongoing" -> SManga.Status.ONGOING
        "tamat", "completed" -> SManga.Status.COMPLETED
        "hiatus" -> SManga.Status.ON_HIATUS
        "dibatalkan", "cancelled" -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val props = fetchProps(getChapterUrl(chapter).toHttpUrl())
        // HTML hanya memuat 2 gambar pertama; daftar lengkap ada di props.pages.
        return props["pages"]?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull?.ifEmpty { null } }
            .map { path -> if (path.startsWith("http")) path else baseUrl + path }
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Judul ber-genre dewasa selalu disembunyikan."),
        Filter.Separator(),
        SortFilter(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
    )

    // ============================= Utilities ==============================
    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.genreList(): List<String> =
        string("genre")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()

    private fun JsonObject.isAdult(): Boolean =
        this["is_adult"]?.jsonPrimitive?.booleanOrNull == true ||
            genreList().any { it.lowercase() in BLOCKED_GENRES }

    // cover_path "covers/xxx.webp" dilayani sebagai /cover-images/320/xxx.webp.webp.
    private fun coverUrl(coverPath: String?): String? {
        val path = coverPath?.ifEmpty { null } ?: return null
        if (path.startsWith("http")) return path
        return "$baseUrl/cover-images/320/${path.substringAfterLast('/')}.webp"
    }

    private fun parseRelativeDate(text: String?): Long {
        val (amountText, unit) = RELATIVE_DATE_REGEX.find(text?.lowercase() ?: return 0L)
            ?.destructured ?: return 0L
        val amount = amountText.toLongOrNull() ?: 1L
        return ZonedDateTime.now().minus(amount, DATE_UNITS[unit] ?: return 0L)
            .toInstant().toEpochMilli()
    }

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "hentai", "smut", "ecchi", "dewasa")
        private val RELATIVE_DATE_REGEX = Regex("""(\d+|an?) (second|minute|hour|day|week|month|year)s? ago""")
        private val DATE_UNITS = mapOf(
            "second" to ChronoUnit.SECONDS,
            "minute" to ChronoUnit.MINUTES,
            "hour" to ChronoUnit.HOURS,
            "day" to ChronoUnit.DAYS,
            "week" to ChronoUnit.WEEKS,
            "month" to ChronoUnit.MONTHS,
            "year" to ChronoUnit.YEARS,
        )
    }
}
