package eu.kanade.tachiyomi.extension.id.komikkita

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
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Source
abstract class KomikKita : KeiSource() {
    private val dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy")
    private val chapterRegex = Regex("""Chapter\s+([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchArchive("popular", page)

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchArchive("update", page)

    private suspend fun fetchArchive(order: String, page: Int): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("manga")
            addQueryParameter("order", order)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder().apply {
                if (page > 1) addPathSegments("page/$page")
                addQueryParameter("s", query)
            }.build()
            return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
        }
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        if (genre.isNotEmpty()) {
            val url = baseUrl.toHttpUrl().newBuilder().apply {
                addPathSegments("genres/$genre")
                if (page > 1) addPathSegments("page/$page")
            }.build()
            return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
        }
        val order = filters.firstInstanceOrNull<OrderFilter>()?.toUriPart() ?: "update"
        return fetchArchive(order, page)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaPath = when {
            segments.size >= 2 && segments[0] == "manga" -> "/manga/${segments[1]}/"
            // Chapter URLs look like /<slug>-chapter-<number>/
            segments.size == 1 && "-chapter-" in segments[0] -> {
                val document = client.get(url, Fetch.DOCUMENT).asJsoup()
                val href = document.selectFirst(".allc a[href*='/manga/'], a[href*='/manga/']")?.absUrl("href")
                    ?: return null
                href.toHttpUrl().encodedPath
            }
            else -> return null
        }
        val manga = SManga.create().apply { this.url = mangaPath }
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
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = parseDetails(document).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = parseChapters(document),
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst(".entry-title, h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst(".thumb img")?.imgAttr()
        description = document.selectFirst(".entry-content")?.text()?.trim()

        val genreLinks = document.select(".mgen a[href*='/genres/']")
            .ifEmpty { document.select(".info-desc a[href*='/genres/'], .seriestugenre a[href*='/genres/']") }
        genres = genreLinks.map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()

        val info = document.select(".tsinfo .imptdt, .imptdt").associate { element ->
            val label = element.ownText().trim().lowercase()
            val value = element.selectFirst("i, a, span")?.text()?.trim()
                ?: element.text().removePrefix(element.ownText()).trim()
            label to value
        }
        status = when (info["status"]?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed", "complete", "tamat" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        author = info["author"]?.takeIf { it.isNotEmpty() && it != "-" }
        artist = info["artist"]?.takeIf { it.isNotEmpty() && it != "-" }

        // Adult filter: flag adult-genre titles so the app can hide them
        contentRating = when {
            genres.any { it.lowercase() in ADULT_GENRES } -> SManga.ContentRating.Adults
            genres.any { it.lowercase() in MATURE_GENRES } -> SManga.ContentRating.Mature
            else -> null
        }
        initialized = true
    }

    private fun parseChapters(document: Document): List<SChapter> =
        document.select(".eplister li a[href*='chapter']").map { element ->
            SChapter.create().apply {
                val nameText = element.selectFirst(".chapternum")?.text()?.trim()
                    ?: element.text().trim()
                name = nameText
                setUrlWithoutDomain(element.absUrl("href"))
                number = element.closest("li")?.attr("data-num")?.toDoubleOrNull()
                    ?: chapterRegex.find(nameText)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: Double.NaN
                dateUpload = element.selectFirst(".chapterdate")?.text()?.trim()?.let {
                    dateFormat.tryParseDate(it, ZoneId.of("Asia/Jakarta"))
                } ?: 0L
            }
        }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("#readerarea img")
            .map { it.imgAttr() }
            .filter { it.isNotEmpty() && !it.startsWith("data:") }
            .distinct()
            .mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter genre diabaikan jika menggunakan pencarian teks."),
        Filter.Header("Genre dewasa (Adult, Hentai, Smut, Mature, Ecchi) tidak ditampilkan."),
        Filter.Separator(),
        GenreFilter(),
        OrderFilter(),
    )

    // ============================= Utilities ==============================
    private fun mangaListParse(document: Document): MangasPage {
        val mangas = document.select(".bsx > a[href*='/manga/']").mapNotNull { element ->
            val title = element.attr("title").trim()
                .ifEmpty { element.selectFirst(".tt")?.text()?.trim().orEmpty() }
            if (title.isEmpty()) return@mapNotNull null
            SManga.create().apply {
                this.title = title
                setUrlWithoutDomain(element.absUrl("href"))
                thumbnailUrl = element.selectFirst("img")?.imgAttr()
            }
        }
        val hasNextPage = document.select(".pagination a, .hpage a").any {
            it.text().contains("Next", true) || it.hasClass("r")
        }
        return MangasPage(mangas, hasNextPage)
    }

    private fun Element.imgAttr(): String {
        val lazy = absUrl("data-src")
        if (lazy.isNotEmpty() && !lazy.startsWith("data:")) return lazy
        val src = absUrl("src")
        return if (src.startsWith("data:")) "" else src
    }

    companion object {
        private val ADULT_GENRES = setOf("adult", "hentai", "smut", "lolicon", "shotacon")
        private val MATURE_GENRES = setOf("mature", "ecchi", "erotica")
    }
}
