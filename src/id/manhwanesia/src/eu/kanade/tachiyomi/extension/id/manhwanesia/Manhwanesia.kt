package eu.kanade.tachiyomi.extension.id.manhwanesia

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
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class Manhwanesia : KeiSource() {

    // Kartu daftar tidak menampilkan genre, jadi judul ber-genre dewasa
    // dibuang memakai daftar slug dari halaman filter genre dewasa situs.
    private var blockedUrls: Set<String>? = null

    private suspend fun blockedUrls(): Set<String> {
        blockedUrls?.let { return it }
        val blocked = mutableSetOf<String>()
        for (genre in BLOCKED_GENRES) {
            runCatching {
                val document = client.get("$baseUrl/cari?genre=$genre", Fetch.DOCUMENT).asJsoup()
                document.select("article.mw-card a.mw-card__cover")
                    .forEach { blocked.add(it.absUrl("href")) }
            }
        }
        blockedUrls = blocked
        return blocked
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val document = client.get("$baseUrl/trending", Fetch.DOCUMENT).asJsoup()
        val blocked = blockedUrls()
        val mangas = document.select("a.trending-card").mapNotNull { card ->
            val href = card.absUrl("href")
            if (href in blocked) return@mapNotNull null
            val cardGenres = card.select("span").map { it.text().trim() }
                .filter { it.startsWith("#") }
                .map { it.removePrefix("#").lowercase() }
            if (cardGenres.any { it in BLOCKED_GENRES_LOWER }) return@mapNotNull null
            val image = card.selectFirst("img")
            SManga.create().apply {
                title = image?.attr("alt")?.trim().orEmpty()
                setUrlWithoutDomain(href)
                thumbnailUrl = image?.imgAttr()
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }
        return MangasPage(mangas, hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        browse(page, query = "", filters = FilterList())

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage =
        browse(page, query, filters)

    private suspend fun browse(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/cari".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("genre", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("tipe", it) }
            filters.firstInstanceOrNull<StatusFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("status", it) }
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = when (url.pathSegments.firstOrNull()) {
            "manga", "baca" -> url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
            else -> return null
        }
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/manga/$slug") }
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
        title = document.selectFirst(".det-info h1, h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst(".det-content img")?.imgAttr()
        val chips = document.select(".det-info .chip").map { it.text().trim() }
        status = parseStatus(document.selectFirst(".chip-status")?.text().orEmpty())
        genres = chips.filter { chip ->
            chip.isNotEmpty() &&
                !chip.startsWith("★") &&
                !chip.endsWith("Chapter") &&
                chip.toIntOrNull() == null &&
                chip !in TYPES &&
                !chip.equals("Ongoing", ignoreCase = true) &&
                !chip.equals("Completed", ignoreCase = true)
        }
        val synopsis = document.select("p.syn").map { it.text().trim() }
        description = synopsis.firstOrNull { !it.startsWith("Judul alternatif") }
        altTitles = synopsis.firstOrNull { it.startsWith("Judul alternatif") }
            ?.removePrefix("Judul alternatif:")?.split("|")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()
        initialized = true
    }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("Completed", ignoreCase = true) || text.contains("Tamat", ignoreCase = true) ->
            SManga.Status.COMPLETED
        text.contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    private fun parseChapters(document: Document): List<SChapter> =
        document.select("a[data-ch]").map { element ->
            SChapter.create().apply {
                val numberText = element.attr("data-ch")
                name = element.selectFirst(".tt")?.text()?.trim()
                    ?.ifEmpty { null } ?: "Chapter $numberText"
                setUrlWithoutDomain(element.absUrl("href"))
                number = numberText.toDoubleOrNull() ?: Double.NaN
            }
        }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("img[data-page]").mapIndexed { index, element ->
            Page(index, imageUrl = element.imgAttr())
        }.filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter tetap berlaku bersama pencarian teks."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseCards(document: Document, blocked: Set<String>): List<SManga> =
        document.select("article.mw-card").mapNotNull { card ->
            val link = card.selectFirst("a.mw-card__cover") ?: return@mapNotNull null
            val href = link.absUrl("href")
            if (href in blocked) return@mapNotNull null
            val image = card.selectFirst("img")
            SManga.create().apply {
                title = card.selectFirst(".mw-card__title a")?.text()?.trim()
                    ?: image?.attr("alt")?.trim().orEmpty()
                setUrlWithoutDomain(href)
                thumbnailUrl = image?.imgAttr()
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href*=page=]").any { element ->
            PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it > page } == true
        }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    companion object {
        private val BLOCKED_GENRES = listOf("Adult", "Hentai", "Smut", "Ecchi")
        private val BLOCKED_GENRES_LOWER = BLOCKED_GENRES.map { it.lowercase() }.toSet()
        private val TYPES = setOf("Manga", "Manhwa", "Manhua")
        private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
    }
}
