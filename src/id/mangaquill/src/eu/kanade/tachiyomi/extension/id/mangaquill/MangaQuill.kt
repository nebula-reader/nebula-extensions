package eu.kanade.tachiyomi.extension.id.mangaquill

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// MangaQuill (tema WordPress "mangaverse", sama seperti Mangazuki) tidak
// mengekspos taksonomi genre: kategori = series itu sendiri, halaman
// /id/genre/<slug> tidak ada. Jadi filter dewasa dilakukan dengan membuang
// judul/slug yang mengandung kata adult/hentai/smut/ecchi/dewasa dari
// daftar dan pencarian; extension tetap SAFE.
@Source
abstract class MangaQuill : KeiSource() {

    private val ajaxUrl: String
        get() = baseUrl.toHttpUrl().newBuilder()
            .encodedPath("/wp-admin/admin-ajax.php")
            .query(null)
            .build()
            .toString()

    // ============================== Popular ===============================
    // Grid series di beranda /id/ (20 per halaman, lanjut via admin-ajax).
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page == 1) {
            val document = client.get("$baseUrl/", Fetch.DOCUMENT).asJsoup()
            val mangas = document.select(".series-card").map { cardFromElement(it) }
                .filter { !isBlocked(it) }
            val hasNextPage = document.selectFirst("#load-more-series-grid") != null
            return MangasPage(mangas, hasNextPage)
        }
        val (html, hasMore) = ajaxLoadMore(page = page, type = "series_grid")
        val mangas = Jsoup.parseBodyFragment(html, baseUrl).select(".series-card")
            .map { cardFromElement(it) }
            .filter { !isBlocked(it) }
        return MangasPage(mangas, hasMore)
    }

    // =============================== Latest ===============================
    // Arsip post chapter terbaru: /id/page/<n>/ -> link series per post.
    // Halaman arsip 1 selalu redirect ke beranda grid, jadi mulai dari 2.
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/page/${page + 1}/", Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".archive-series a").map { element ->
            SManga.create().apply {
                title = cleanTitle(element.text())
                setUrlWithoutDomain(element.absUrl("href"))
            }
        }.filter { !isBlocked(it) }.distinctBy { it.url }
        return MangasPage(mangas, mangas.isNotEmpty())
    }

    // =============================== Search ===============================
    // Hasil cari berupa post chapter; dipetakan balik ke series-nya.
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) {
            return if (filters.firstInstanceOrNull<SortFilter>()?.toUriPart() == "latest") {
                getLatestMangaList(page)
            } else {
                getPopularMangaList(page)
            }
        }
        val chapterLinks: List<Element>
        val hasNextPage: Boolean
        if (page == 1) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("")
                .addQueryParameter("s", query)
                .addQueryParameter("lang", "id")
                .build()
            val document = client.get(url, Fetch.DOCUMENT).asJsoup()
            chapterLinks = document.select(".chapter-item a.chapter-link")
            hasNextPage = document.selectFirst("#load-more-search") != null
        } else {
            val (html, hasMore) = ajaxLoadMore(page = page, type = "search", extra = mapOf("search_query" to query))
            chapterLinks = Jsoup.parseBodyFragment(html, baseUrl).select(".chapter-item a.chapter-link")
            hasNextPage = hasMore
        }
        val mangas = chapterLinks.mapNotNull { element ->
            val href = element.absUrl("href")
            val seriesSlug = SERIES_SLUG_REGEX.find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            SManga.create().apply {
                val rawTitle = element.selectFirst(".chapter-title")?.text() ?: element.text()
                title = cleanTitle(rawTitle.substringBefore(", Chapter").trim())
                setUrlWithoutDomain("/id/manga/$seriesSlug.html")
            }
        }.filter { !isBlocked(it) }.distinctBy { it.url }
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaPath = when {
            segments.size >= 3 && segments[0] == "id" && segments[1] == "manga" ->
                "/id/manga/${segments[2]}"
            segments.size >= 3 && segments[0] == "id" ->
                "/id/manga/${segments[1]}.html"
            else -> return null
        }
        val manga = SManga.create().apply { setUrlWithoutDomain(mangaPath) }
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
            chapters = if (fetchChapters) parseChapters(document) else chapters,
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = cleanTitle(document.selectFirst("h1.series-title")?.text().orEmpty())
        thumbnailUrl = document.selectFirst(".series-header-thumbnail img")?.imgAttr()
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        description = document.select(".series-description p").joinToString("\n\n") { it.text() }
            .ifEmpty { document.selectFirst(".series-description")?.text() }
        status = SManga.Status.UNKNOWN
        initialized = true
    }

    private suspend fun parseChapters(document: Document): List<SChapter> {
        val chapters = document.select(".chapters-list .chapter-item a.chapter-link")
            .map { chapterFromElement(it) }
            .toMutableList()

        // Sisa chapter dimuat via admin-ajax (10 per halaman).
        val categoryId = document.selectFirst(".chapters-list")?.attr("data-category").orEmpty()
        val nonce = extractNonce(document)
        if (categoryId.isNotEmpty() && nonce != null && document.selectFirst("#load-more-series") != null) {
            var page = 2
            var hasMore = true
            while (hasMore && page <= MAX_CHAPTER_PAGES) {
                val (html, more) = ajaxLoadMore(
                    page = page,
                    type = "series",
                    nonce = nonce,
                    extra = mapOf("category_id" to categoryId, "order" to "desc"),
                )
                val items = Jsoup.parseBodyFragment(html, baseUrl)
                    .select(".chapter-item a.chapter-link")
                    .map { chapterFromElement(it) }
                if (items.isEmpty()) break
                chapters += items
                hasMore = more
                page++
            }
        }
        return chapters.distinctBy { it.url }
    }

    private fun chapterFromElement(element: Element): SChapter = SChapter.create().apply {
        val rawTitle = element.selectFirst(".chapter-title")?.text() ?: element.text()
        val numberText = CHAPTER_NUMBER_REGEX.find(rawTitle)?.groupValues?.get(1)
        name = if (numberText != null) "Chapter $numberText" else rawTitle.trim()
        setUrlWithoutDomain(element.absUrl("href"))
        number = numberText?.toDoubleOrNull() ?: Double.NaN
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select(".entry-content img").mapNotNull { img ->
            val url = img.absUrl("data-src").ifEmpty { img.absUrl("src") }
            url.takeIf { it.startsWith("http") }
        }.distinct().mapIndexed { index, url -> Page(index, imageUrl = url) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Situs ini tidak punya filter genre. Judul ber-genre dewasa selalu disembunyikan. Urutan dipakai saat pencarian kosong."),
        Filter.Separator(),
        SortFilter(),
    )

    // ============================= Utilities ==============================
    private fun cardFromElement(element: Element): SManga = SManga.create().apply {
        val link = element.selectFirst("a.series-card-link") ?: element.selectFirst("a")
        title = cleanTitle(element.selectFirst(".series-card-title")?.text().orEmpty())
        setUrlWithoutDomain(link?.absUrl("href").orEmpty())
        val style = element.selectFirst(".series-card-thumb")?.attr("style").orEmpty()
        thumbnailUrl = THUMB_REGEX.find(style)?.groupValues?.get(1)
    }

    // Filter dewasa wajib: situs tidak menampilkan genre, jadi judul/slug
    // berkata adult/hentai/smut/ecchi/dewasa dibuang dari semua daftar.
    private fun isBlocked(manga: SManga): Boolean {
        val haystack = "${manga.title} ${manga.url}".lowercase()
        return BLOCKED_WORDS.any { word ->
            Regex("""(?<![a-z])$word(?![a-z])""").containsMatchIn(haystack)
        }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .removeSuffix("Bahasa Indonesia ID")
        .removeSuffix("Bahasa Indonesia")
        .removeSuffix(" ID")
        .trim()
        .ifEmpty { raw.trim() }

    private fun extractNonce(document: Document): String? =
        NONCE_REGEX.find(document.html())?.groupValues?.get(1)

    private suspend fun fetchNonce(): String {
        val document = client.get("$baseUrl/", Fetch.DOCUMENT).asJsoup()
        return extractNonce(document) ?: throw IllegalStateException("Nonce MangaQuill tidak ditemukan")
    }

    /** POST admin-ajax action=mangaverse_load_more; return (html, has_more). */
    private suspend fun ajaxLoadMore(
        page: Int,
        type: String,
        nonce: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): Pair<String, Boolean> {
        val body = FormBody.Builder()
            .add("action", "mangaverse_load_more")
            .add("nonce", nonce ?: fetchNonce())
            .add("page", page.toString())
            .add("type", type)
            .add("lang", "id")
            .apply { extra.forEach { (key, value) -> add(key, value) } }
            .build()
        val headers = headersBuilder()
            .set("Referer", "$baseUrl/")
            .add("X-Requested-With", "XMLHttpRequest")
            .build()
        val json = client.post(ajaxUrl, headers, Fetch.XHR, body).parseAs<JsonObject>()
        val data = json["data"]?.jsonObject ?: return "" to false
        val html = data["html"]?.jsonPrimitive?.content.orEmpty()
        val hasMore = data["has_more"]?.jsonPrimitive?.booleanOrNull ?: false
        return html to hasMore
    }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    companion object {
        private const val MAX_CHAPTER_PAGES = 200
        private val BLOCKED_WORDS = listOf("adult", "hentai", "smut", "ecchi", "dewasa")
        private val NONCE_REGEX = Regex(""""nonce"\s*:\s*"([^"]+)"""")
        private val THUMB_REGEX = Regex("""url\(['"]?([^'")]+)['"]?\)""")
        private val CHAPTER_NUMBER_REGEX = Regex("""Chapter\s+([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
        private val SERIES_SLUG_REGEX = Regex("""/id/([^/]+)/[^/]+-chapter-[^/]+\.html""")
    }
}
