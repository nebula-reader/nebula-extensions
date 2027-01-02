package eu.kanade.tachiyomi.extension.id.omicaso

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
import keiyoushi.utils.textOrNull
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.tryParseDateTime
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Domain omicaso.fun (omicaso.org 521/mati, dicek 2027-01-02).
 * Filter dewasa WAJIB: semua request katalog dipaksa mode=general dan
 * hasil disaring lagi per judul (audience + genre eksplisit, lihat
 * AdultFilter) karena label general situs masih bocor judul dewasa.
 */
@Source
abstract class Omicaso : KeiSource() {

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val catalog = client.get("$baseUrl/api/manga.php?page=1&limit=1&mode=general", Fetch.XHR).parseAs<CatalogDto>()
        val trending = catalog.sections?.trending?.all.orEmpty()
            .filter { it.isClean() }
            .map { it.toSManga(baseUrl) }
        return MangasPage(trending, false)
    }

    override suspend fun getLatestMangaList(page: Int) = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Genre dewasa tidak pernah diteruskan ke server walau filter
        // lama/cache masih menyimpannya.
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()
            ?.takeIf { it.isNotEmpty() && !AdultFilter.isAdultGenre(it) }
        val url = "$baseUrl/api/manga.php".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_SIZE.toString())
            addQueryParameter("mode", "general")
            addQueryParameter("sort", filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: "updated")
            genre?.let { addQueryParameter("genre", it) }
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
        }.build()

        val catalog = client.get(url, Fetch.XHR).parseAs<CatalogDto>()
        // Saring di klien: satu halaman bisa tampil < PAGE_SIZE judul
        // sesudah judul dewasa dibuang; hasMore tetap dari server supaya
        // halaman berikutnya tetap bisa dimuat.
        val clean = catalog.items.filter { it.isClean() }.map { it.toSManga(baseUrl) }
        return MangasPage(clean, catalog.hasMore)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = url.queryParameter("slug") ?: url.queryParameter("manga") ?: return null
        return parseMangaDetails(client.get(mangaPageUrl(slug), Fetch.DOCUMENT).asJsoup(), slug)
    }

    override fun getMangaUrl(manga: SManga) = mangaPageUrl(manga.slug())

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = manga.slug()
        val document = client.get("${mangaPageUrl(slug)}&order=desc", Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = parseMangaDetails(document, slug),
            chapters = parseChapterList(document),
        )
    }

    private fun parseMangaDetails(document: Document, slug: String): SManga {
        // Selector genre sekarang .detail-genre-list (dulu
        // .detail-rating-line, sudah tidak ada di omicaso.fun).
        val genreLinks = document.select(".detail-genre-list a")
        val genreNames = genreLinks.map { it.text() }
        val genreSlugs = genreLinks.mapNotNull {
            it.attr("href").substringAfter("genre=", "").substringBefore("&").takeIf { s -> s.isNotBlank() }
        }
        // Judul dewasa (mis. sisa library lama / deep link) ditolak,
        // bukan ditampilkan diam-diam.
        if ((genreNames + genreSlugs).any { AdultFilter.isAdultGenre(it) }) {
            throw Exception("Judul ini disaring filter dewasa Nebula")
        }
        return SManga.create().apply {
            url = slug
            title = document.selectFirst("h1")!!.text()
            thumbnailUrl = document.selectFirst(".detail-poster img")?.attr("abs:src")
            author = document.statValue("Author")
            artist = document.statValue("Artist")
            genres = (genreNames + listOfNotNull(document.statValue("Type"))).distinct()
            status = when (document.statValue("Status")?.lowercase()) {
                "ongoing" -> SManga.Status.ONGOING
                "completed" -> SManga.Status.COMPLETED
                "hiatus" -> SManga.Status.ON_HIATUS
                else -> SManga.Status.UNKNOWN
            }
            description = document.selectFirst(".synopsis-box p")?.text()
            altTitles = listOfNotNull(document.selectFirst(".detail-alt-title")?.ownText()?.takeIf { it.isNotBlank() })
        }
    }

    private fun Document.statValue(label: String) = selectFirst(".detail-stat-grid div:has(> span:containsOwn($label)) > strong")?.textOrNull()

    private fun parseChapterList(document: Document) = document.select("a.chapter-row").mapNotNull { element ->
        val href = element.attr("abs:href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = element.selectFirst("strong")?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SChapter.create().apply {
            setUrlWithoutDomain(href)
            this.name = name
            dateUpload = dateFormat.tryParseDateTime(element.selectFirst("time")?.attr("datetime"), zone)
        }
    }.distinctBy { it.url }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("img[data-reader-image]").mapNotNull { img ->
            val src = img.attr("abs:src").ifBlank { img.attr("abs:data-src") }
            src.takeIf { it.isNotBlank() }
        }.distinct().mapIndexed { index, src -> Page(index, imageUrl = src) }
    }

    override val supportsFilterFetching = true

    // Select genre tidak ada di homepage; adanya di /library.php
    // (226 opsi, dicek 2027-01-02). Genre dewasa dibuang di sini dan
    // sekali lagi di GenreFilter.
    override suspend fun fetchFilterData() = client.get("$baseUrl/library.php", Fetch.DOCUMENT).asJsoup()
        .select("select[data-genre-select] option[value~=.+]")
        .map { GenreDto(it.text().replace(genreCountRegex, ""), it.attr("value")) }
        .filterNot { AdultFilter.isAdultGenre(it.value) || AdultFilter.isAdultGenre(it.name) }
        .distinctBy { it.value }
        .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val filters = mutableListOf<Filter<*>>(SortFilter())
        data?.parseAs<List<GenreDto>>()?.let { filters.add(GenreFilter(it)) }
        return FilterList(filters)
    }

    // old mangathemesia urls were /comik/<slug>/, the slug itself didn't change
    private fun SManga.slug() = url.trim('/').substringAfterLast('/').substringBefore('?')

    private fun mangaPageUrl(slug: String) = "$baseUrl/manga.php?slug=$slug"

    companion object {
        private const val PAGE_SIZE = 20
        private val genreCountRegex = Regex("""\s*\(\d+\)$""")
        private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val zone = ZoneId.of("Asia/Jakarta")
    }
}
