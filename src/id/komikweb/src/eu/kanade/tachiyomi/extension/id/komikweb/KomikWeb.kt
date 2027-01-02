package eu.kanade.tachiyomi.extension.id.komikweb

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
abstract class KomikWeb : KeiSource() {
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val chapterRegex = Regex("""Chapter\s+([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    private val dateRegex = Regex("""\d{4}-\d{2}-\d{2}""")

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchList("terpopuler", page)

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchList("terbaru", page)

    private suspend fun fetchList(path: String, page: Int, query: String? = null): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegments(path)
            if (!query.isNullOrBlank()) addQueryParameter("q", query)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            // /terbaru?q= searches across manga, manhwa and manhua
            return fetchList("terbaru", page, query)
        }
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart().orEmpty()
        val order = filters.firstInstanceOrNull<OrderFilter>()?.toUriPart() ?: "terbaru"
        return when {
            genre.isNotEmpty() -> fetchList("genre/$genre", page)
            type.isNotEmpty() -> fetchList(type, page)
            else -> fetchList(order, page)
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "manga") return null
        val manga = SManga.create().apply {
            this.url = "/manga/${segments[1]}"
        }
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
        title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst("img.img-loading")?.imgAttr()
        altTitles = listOfNotNull(
            document.selectFirst("h1 + p")?.text()?.trim()?.takeIf { it.isNotEmpty() && it != title },
        )
        description = document.selectFirst("p.whitespace-pre-line")?.text()?.trim()
        // Detail genre chips are rounded-full; footer genre links are plain
        genres = document.select("a.rounded-full[href*='/genre/']")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        // Header chips: status, author and age rating (e.g. "13+")
        val chips = document.select("span.inline-flex").map { it.text().trim() }.filter { it.isNotEmpty() }
        status = when {
            chips.any { it.equals("Ongoing", true) } -> SManga.Status.ONGOING
            chips.any { it.equals("Completed", true) || it.equals("Tamat", true) } -> SManga.Status.COMPLETED
            chips.any { it.equals("Hiatus", true) } -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        author = chips.firstOrNull { chip ->
            !chip.equals("Ongoing", true) && !chip.equals("Completed", true) &&
                !chip.equals("Tamat", true) && !chip.equals("Hiatus", true) &&
                !chip.matches(Regex("""\d+\+"""))
        }
        // Adult filter: flag 18+ / adult-genre titles so the app can hide them
        contentRating = when {
            chips.any { it == "18+" } || genres.any { it.lowercase() in ADULT_GENRES } -> SManga.ContentRating.Adults
            genres.any { it.lowercase() in MATURE_GENRES } -> SManga.ContentRating.Mature
            chips.any { it == "16+" || it == "17+" } -> SManga.ContentRating.Mature
            else -> null
        }
        initialized = true
    }

    private fun parseChapters(document: Document): List<SChapter> {
        val seen = mutableSetOf<String>()
        return document.select("a[href*='/chapter/']")
            .filter { seen.add(it.absUrl("href")) }
            .map { element ->
                SChapter.create().apply {
                    val text = element.text().trim()
                    val numberText = chapterRegex.find(text)?.groupValues?.get(1)
                    name = if (numberText != null) "Chapter $numberText" else text
                    setUrlWithoutDomain(element.absUrl("href"))
                    number = numberText?.toDoubleOrNull() ?: Double.NaN
                    dateUpload = dateRegex.find(text)?.value?.let {
                        dateFormat.tryParseDate(it, ZoneId.of("Asia/Jakarta"))
                    } ?: 0L
                }
            }
            .sortedByDescending { it.number?.takeIf { n -> n.isFinite() } ?: -1.0 }
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("img.img-loading")
            .map { it.imgAttr() }
            .filter { it.isNotEmpty() && !isBanner(it) }
            .distinct()
            .mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter genre/tipe diabaikan jika menggunakan pencarian teks."),
        Filter.Header("Genre dewasa (Adult, Hentai, Smut, Mature, Ecchi) tidak ditampilkan."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
        OrderFilter(),
    )

    // ============================= Utilities ==============================
    private fun mangaListParse(document: Document): MangasPage {
        val mangas = document.select("a.card-elevated[href*='/manga/']").mapNotNull { element ->
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            SManga.create().apply {
                this.title = title
                setUrlWithoutDomain(element.absUrl("href"))
                thumbnailUrl = element.selectFirst("img")?.imgAttr()
            }
        }
        val hasNextPage = document.select("a[href*='page=']").any {
            it.text().contains("Berikutnya", true)
        }
        return MangasPage(mangas, hasNextPage)
    }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    // Page URLs are fast.komikweb.com/img/<base64 of the real URL>.jpg;
    // the first "page" decodes to a site banner (…/cover/wmkomiku2.webp)
    private fun isBanner(url: String): Boolean {
        val segment = url.substringAfter("/img/", "").substringBefore(".")
        if (segment.isEmpty()) return false
        val decoded = runCatching {
            String(android.util.Base64.decode(segment, android.util.Base64.URL_SAFE))
        }.getOrNull() ?: return false
        return "/cover/" in decoded || "wmkomiku" in decoded
    }

    companion object {
        private val ADULT_GENRES = setOf("adult", "hentai", "smut", "lolicon", "shotacon")
        private val MATURE_GENRES = setOf("mature", "ecchi", "erotica")
    }
}
