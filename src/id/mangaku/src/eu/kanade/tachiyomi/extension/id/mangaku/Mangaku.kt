package eu.kanade.tachiyomi.extension.id.mangaku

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
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Instant

@Source
abstract class Mangaku : KeiSource() {

    // Kartu daftar tidak menampilkan genre, jadi judul ber-genre dewasa
    // dibuang memakai daftar slug dari halaman genre dewasa situs.
    private var blockedUrls: Set<String>? = null

    private suspend fun blockedUrls(): Set<String> {
        blockedUrls?.let { return it }
        val blocked = mutableSetOf<String>()
        for (genre in BLOCKED_GENRES) {
            runCatching {
                val document = client.get("$baseUrl/genre/$genre", Fetch.DOCUMENT).asJsoup()
                document.select("article.card a.card-link").forEach { blocked.add(it.absUrl("href")) }
            }
        }
        blockedUrls = blocked
        return blocked
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val section = document.select("h2.sec-title").firstOrNull { it.text().contains("Trending") }
            ?.parents()?.firstOrNull { it.tagName() == "section" }
            ?: document
        return MangasPage(parseCards(section, blockedUrls()), hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/update-terbaru?page=$page", Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart() ?: "all"
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "all"
        val url = when {
            query.isNotBlank() -> baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page", page.toString())
                .build()
            genre != "all" -> "$baseUrl/genre/$genre?page=$page".toHttpUrl()
            type != "all" -> "$baseUrl/$type?page=$page".toHttpUrl()
            else -> "$baseUrl/update-terbaru?page=$page".toHttpUrl()
        }
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val mangaPath = when (url.pathSegments.firstOrNull()) {
            "series" -> url.encodedPath
            "chapter" -> {
                val document = client.get(url, Fetch.DOCUMENT).asJsoup()
                document.selectFirst("a[href^=/series/]")?.absUrl("href")?.toHttpUrl()?.encodedPath
                    ?: return null
            }
            else -> return null
        }
        val manga = SManga.create().apply { setUrlWithoutDomain(mangaPath) }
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
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = parseDetails(document).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = parseChapters(manga, document),
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1.hero-title")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst("div.hero img")?.imgAttr()
        author = metaValue(document, "Author")
        artist = metaValue(document, "Artist")
        genres = document.select(".genre-list a.genre-chip").map { it.text().trim() }
        status = parseStatus(document.select("span.hb").text())
        altTitles = document.selectFirst("p.hero-alt")?.text()
            ?.split("|")?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()
        description = document.selectFirst("section.synopsis p")?.text()?.trim()
        initialized = true
    }

    private fun metaValue(document: Document, label: String): String? =
        document.select(".meta-item").firstOrNull {
            it.selectFirst(".meta-label")?.text()?.trim() == label
        }?.text()?.removePrefix(label)?.trim()?.ifEmpty { null }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("Completed", ignoreCase = true) || text.contains("Tamat", ignoreCase = true) ->
            SManga.Status.COMPLETED
        text.contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    private suspend fun parseChapters(manga: SManga, document: Document): List<SChapter> {
        // API chapter-list situs (perlu Referer); maksimal 200 chapter terbaru,
        // parameter page/cursor diabaikan proxy situs.
        val mangaId = UUID_REGEX.find(manga.url)?.value
        val title = document.selectFirst("h1.hero-title")?.text()?.trim().orEmpty()
        if (mangaId != null) {
            val apiChapters = runCatching {
                val headers = headersBuilder().set("Referer", getMangaUrl(manga)).build()
                client.get(
                    "$baseUrl/api/chapter-list/$mangaId?page=1&pageSize=200",
                    headers,
                    Fetch.XHR,
                ).parseAs<ChapterListDto>().data
            }.getOrNull()
            if (!apiChapters.isNullOrEmpty()) {
                return apiChapters.map { chapter ->
                    SChapter.create().apply {
                        val numberText = chapter.number.toString().removeSuffix(".0")
                        name = buildString {
                            append("Chapter $numberText")
                            chapter.title?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
                        }
                        setUrlWithoutDomain(
                            "$baseUrl/chapter/${slugify(title)}-chapter-$numberText-${chapter.id}",
                        )
                        number = chapter.number
                        dateUpload = Instant.tryParse(chapter.releaseDate)
                    }
                }
            }
        }
        // Cadangan: 50 chapter terbaru dari HTML detail.
        return document.select("a.ch-link").map { element ->
            SChapter.create().apply {
                val numText = element.selectFirst(".ch-num")?.text()?.trim().orEmpty()
                val chapterTitle = element.selectFirst(".ch-title")?.text()?.trim().orEmpty()
                name = listOf(numText.replace("Ch.", "Chapter"), chapterTitle)
                    .filter { it.isNotEmpty() }.joinToString(" - ")
                setUrlWithoutDomain(element.absUrl("href"))
                number = NUMBER_REGEX.find(numText)?.value?.toDoubleOrNull() ?: Double.NaN
            }
        }
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val images = document.select("img[data-idx]").ifEmpty {
            document.select("img[alt*=Page]")
        }
        return images.mapIndexed { index, element ->
            Page(index, imageUrl = element.imgAttr())
        }.filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter diabaikan jika menggunakan pencarian teks."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseCards(root: Element, blocked: Set<String>): List<SManga> =
        root.select("article.card").mapNotNull { card ->
            val link = card.selectFirst("a.card-link") ?: return@mapNotNull null
            val href = link.absUrl("href")
            if (href in blocked) return@mapNotNull null
            val image = card.selectFirst("img")
            SManga.create().apply {
                title = image?.attr("alt")?.trim().orEmpty()
                setUrlWithoutDomain(href)
                thumbnailUrl = image?.imgAttr()
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href*=page=]").any { element ->
            PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it > page } == true
        }

    private fun slugify(text: String): String = text.lowercase()
        .replace(Regex("[^a-z0-9\\s-]"), "")
        .replace(Regex("\\s+"), "-")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(100)

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    @Serializable
    class ChapterListDto(val data: List<ChapterDto> = emptyList())

    @Serializable
    class ChapterDto(
        @SerialName("chapter_id") val id: String,
        @SerialName("chapter_title") val title: String? = null,
        @SerialName("chapter_number") val number: Double,
        @SerialName("release_date") val releaseDate: String? = null,
    )

    companion object {
        private val BLOCKED_GENRES = listOf("adult", "hentai", "smut", "ecchi")
        private val UUID_REGEX = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val NUMBER_REGEX = Regex("[0-9]+(?:\\.[0-9]+)?")
        private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
    }
}
