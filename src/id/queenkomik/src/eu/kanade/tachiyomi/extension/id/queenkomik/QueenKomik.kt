package eu.kanade.tachiyomi.extension.id.queenkomik

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import java.net.URLDecoder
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
import keiyoushi.utils.tryParse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Instant

@Source
abstract class QueenKomik : KeiSource() {

    // Kartu daftar tidak menampilkan genre, jadi judul ber-genre dewasa
    // dibuang memakai daftar slug dari halaman genre dewasa situs.
    // Genre ecchi saja puluhan halaman, jadi semua halamannya diambil
    // paralel sekali lalu di-cache selama source hidup.
    private var blockedSlugs: Set<String>? = null

    private suspend fun blockedSlugs(): Set<String> {
        blockedSlugs?.let { return it }
        val blocked = mutableSetOf<String>()
        for (genre in BLOCKED_GENRES) {
            runCatching {
                val firstPage = client.get(
                    "$baseUrl/browse/?genre=$genre",
                    Fetch.DOCUMENT,
                ).asJsoup()
                blocked.addAll(cardSlugs(firstPage))
                val maxPage = firstPage.select("a[href*=page=]")
                    .mapNotNull {
                        PAGE_REGEX.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                    }
                    .maxOrNull() ?: 1
                if (maxPage > 1) {
                    val rest = coroutineScope {
                        (2..maxPage).map { page ->
                            async {
                                runCatching {
                                    cardSlugs(
                                        client.get(
                                            "$baseUrl/browse/?genre=$genre&page=$page",
                                            Fetch.DOCUMENT,
                                        ).asJsoup(),
                                    )
                                }.getOrDefault(emptyList())
                            }
                        }.awaitAll()
                    }
                    rest.forEach { blocked.addAll(it) }
                }
            }
        }
        blockedSlugs = blocked
        return blocked
    }

    private fun cardSlugs(document: Document): List<String> =
        document.select("article.browse-comic-card a.comic-card-title")
            .mapNotNull { slugFromUrl(it.absUrl("href")) }

    private fun slugFromUrl(url: String): String? =
        url.toHttpUrl().pathSegments.getOrNull(1)?.ifEmpty { null }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val document = client.get(
            "$baseUrl/browse/?sort=popular&page=$page",
            Fetch.DOCUMENT,
        ).asJsoup()
        return MangasPage(parseCards(document, blockedSlugs()), hasNextPage(document, page))
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/updates/?page=$page", Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedSlugs()), hasNextPage(document, page))
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/browse/".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("genre", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()
                ?.takeIf { it != "semua" }?.let { addQueryParameter("type", it) }
            filters.firstInstanceOrNull<StatusFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("status", it) }
            filters.firstInstanceOrNull<SortFilter>()?.toUriPart()
                ?.takeIf { it != "az" }?.let { addQueryParameter("sort", it) }
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedSlugs()), hasNextPage(document, page))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        // Detail /series/<slug>/ dan chapter /series/<slug>/chapter/<nomor>/
        if (url.pathSegments.firstOrNull() != "series") return null
        val slug = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/series/$slug/") }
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
            chapters = parseChapters(document),
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1#comic-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst("img#manga-poster")?.imgAttr()
        author = metaValue(document, "Pengarang")
            ?: metaValue(document, "Penulis")
            ?: metaValue(document, "Author")
        genres = document.select("a[href*=\"/browse/?genre=\"]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        status = parseStatus(metaValue(document, "Status").orEmpty())
        altTitles = listOfNotNull(
            document.selectFirst("h1#comic-title + p")?.text()?.trim()?.ifEmpty { null },
        )
        // Sinopsis penuh disimpan URL-encoded di data-full-text,
        // teks tampilannya terpotong dengan tombol "Selengkapnya".
        val synopsis = document.selectFirst("#synopsis-content")
        description = synopsis?.attr("data-full-text")?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: synopsis?.text()?.trim()?.ifEmpty { null }
        initialized = true
    }

    private fun metaValue(document: Document, label: String): String? =
        document.select("dt").firstOrNull { it.text().trim() == label }
            ?.nextElementSibling()?.text()?.trim()?.ifEmpty { null }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("Ongoing", ignoreCase = true) ||
            text.contains("Berjalan", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("Completed", ignoreCase = true) ||
            text.contains("Tamat", ignoreCase = true) -> SManga.Status.COMPLETED
        text.contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    private fun parseChapters(document: Document): List<SChapter> =
        document.select("a.chapter-item").map { element ->
            val numberText = element.attr("data-chapter-number").trim()
            SChapter.create().apply {
                name = if (numberText.isNotEmpty()) {
                    "Chapter $numberText"
                } else {
                    element.selectFirst(".chapter-number")?.text()?.trim().orEmpty()
                }
                setUrlWithoutDomain(element.absUrl("href"))
                number = numberText.toDoubleOrNull()
                    ?: NUMBER_REGEX.find(name)?.value?.toDoubleOrNull()
                    ?: Double.NaN
                dateUpload = Instant.tryParse(
                    element.selectFirst("time[datetime]")?.attr("datetime"),
                )
            }
        }.distinctBy { it.url }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        // Halaman chapter situs dilindungi Cloudflare untuk bot, jadi
        // selector gambar reader dibuat generik: ambil gambar di area
        // reader/main, buang cover, thumbnail komik terkait, dan logo.
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val images = document.select("[class*=reader] img, [id*=reader] img, main img")
            .ifEmpty { document.select("img") }
        return images
            .map { it.imgAttr() }
            .filter { url ->
                url.isNotEmpty() &&
                    !url.startsWith("data:") &&
                    NON_PAGE_IMAGE_PARTS.none { url.contains(it, ignoreCase = true) }
            }
            .distinct()
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Judul ber-genre dewasa selalu disembunyikan."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
        SortFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseCards(document: Document, blocked: Set<String>): List<SManga> =
        document.select("article.browse-comic-card, article.comic-card").mapNotNull { card ->
            val link = card.selectFirst("a.comic-card-title") ?: return@mapNotNull null
            val href = link.absUrl("href")
            // Filter dewasa wajib: buang slug dari halaman genre dewasa.
            if (slugFromUrl(href) in blocked) return@mapNotNull null
            val image = card.selectFirst("img")
            SManga.create().apply {
                title = link.text().trim().ifEmpty {
                    image?.attr("alt")?.trim().orEmpty()
                }
                setUrlWithoutDomain(href)
                thumbnailUrl = image?.imgAttr()
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.selectFirst("a[aria-label=\"Halaman berikutnya\"]") != null ||
            document.select("a[href*=page=]").any { element ->
                PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                    ?.let { it > page } == true
            }

    private fun Element.imgAttr(): String {
        val lazy = absUrl("data-src").ifEmpty { absUrl("data-lazy-src") }
        if (lazy.isNotEmpty() && !lazy.startsWith("data:")) return lazy
        val src = absUrl("src")
        if (src.isNotEmpty() && !src.startsWith("data:")) return src
        // Cadangan: kandidat pertama srcset.
        val firstSrcset = attr("srcset").substringBefore(",").trim().substringBefore(" ")
        return when {
            firstSrcset.startsWith("http") -> firstSrcset
            firstSrcset.startsWith("/") -> baseUrl + firstSrcset
            else -> ""
        }
    }

    companion object {
        private val BLOCKED_GENRES = listOf("adult", "ecchi", "smut", "hentai", "dewasa")
        private val NON_PAGE_IMAGE_PARTS = listOf(
            "comic-thumbs",
            "/posters/",
            "logo",
            "favicon",
            "avatar",
        )
        private val NUMBER_REGEX = Regex("[0-9]+(?:\\.[0-9]+)?")
        private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
    }
}
