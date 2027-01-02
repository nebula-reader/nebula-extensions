package eu.kanade.tachiyomi.extension.id.dexkomik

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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Instant

@Source
abstract class DexKomik : KeiSource() {

    // Kartu daftar tidak menampilkan genre lengkap, jadi judul ber-genre
    // dewasa dibuang memakai daftar slug dari halaman genre dewasa situs.
    private var blockedSlugs: Set<String>? = null

    private suspend fun blockedSlugs(): Set<String> {
        blockedSlugs?.let { return it }
        val blocked = mutableSetOf<String>()
        for (genre in BLOCKED_GENRES) {
            runCatching {
                val document = client.get("$baseUrl/genre/$genre", Fetch.DOCUMENT).asJsoup()
                document.select("a[href^=/comic/]").forEach { element ->
                    blocked.add(element.attr("href").removePrefix("/comic/").trim('/'))
                }
            }
        }
        blockedSlugs = blocked
        return blocked
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        homeSection(page, "Komik Terpopuler")

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        homeSection(page, "Rilisan Terbaru")

    private suspend fun homeSection(page: Int, heading: String): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val section = document.select("h2").firstOrNull { it.text().trim() == heading }
            ?.parents()?.firstOrNull { it.tagName() == "section" }
            ?: document.body()
        return MangasPage(parseCards(document, section, blockedSlugs()), hasNextPage = false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart() ?: "all"
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "all"
        val url = when {
            query.isNotBlank() -> "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page", page.toString())
                .build()
            genre != "all" -> "$baseUrl/genre/$genre?page=$page".toHttpUrl()
            type != "all" -> "$baseUrl/$type?page=$page".toHttpUrl()
            else -> "$baseUrl/genre/action?page=$page".toHttpUrl()
        }
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(
            parseCards(document, document.body(), blockedSlugs()),
            hasNextPage(document, page),
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = when (url.pathSegments.firstOrNull()) {
            "comic" -> url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
            "chapter" -> {
                val chapterSlug = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
                fetchChapter(chapterSlug).comicSlug?.ifEmpty { null } ?: return null
            }
            else -> return null
        }
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/comic/$slug") }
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
        val comic = client.get("$baseUrl/api/comic/$slug", Fetch.XHR).parseAs<ComicDto>()
        val details = SManga.create().apply {
            url = manga.url
            title = comic.title.ifEmpty { manga.title }
            thumbnailUrl = comic.image
            author = comic.author
            genres = comic.genres
            status = parseStatus(comic.status.orEmpty())
            altTitles = comic.alternateTitles
            description = comic.synopsis
            initialized = true
        }
        val chapterList = comic.chapters.map { chapter ->
            SChapter.create().apply {
                name = chapter.title?.ifEmpty { null } ?: "Chapter ${chapter.number}"
                setUrlWithoutDomain("$baseUrl/chapter/${chapter.slug}")
                number = chapter.number.toDoubleOrNull() ?: Double.NaN
                dateUpload = Instant.tryParse(chapter.date)
            }
        }
        return SMangaUpdate(details, chapterList)
    }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("Completed", ignoreCase = true) || text.contains("Tamat", ignoreCase = true) ->
            SManga.Status.COMPLETED
        text.contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val slug = chapter.url.trim('/').substringAfterLast('/')
        return fetchChapter(slug).images.mapIndexed { index, imageUrl ->
            Page(index, imageUrl = imageUrl)
        }
    }

    private suspend fun fetchChapter(slug: String): ChapterPagesDto =
        client.get("$baseUrl/api/chapter/$slug?heal=1&bootstrap=1", Fetch.XHR)
            .parseAs<ChapterPagesDto>()

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter diabaikan jika menggunakan pencarian teks."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseCards(document: Document, root: Element, blocked: Set<String>): List<SManga> {
        // Judul bersih tersedia di payload RSC Next.js pada HTML yang sama.
        val html = document.html()
        val titles = TITLE_REGEX.findAll(html).associate { match ->
            match.groupValues[1] to unescapeJson(match.groupValues[2])
        }
        val genresBySlug = GENRE_REGEX.findAll(html).associate { match ->
            match.groupValues[1] to match.groupValues[2]
                .split(",")
                .map { it.trim().trim('\\', '"').lowercase() }
                .filter { it.isNotEmpty() }
        }
        val covers = mutableMapOf<String, String>()
        val fallbackTitles = mutableMapOf<String, String>()
        root.select("a[href^=/comic/]").forEach { element ->
            val slug = element.attr("href").removePrefix("/comic/").trim('/')
            if (slug.isEmpty() || slug in blocked) return@forEach
            if (genresBySlug[slug].orEmpty().any { it in BLOCKED_GENRES }) return@forEach
            element.selectFirst("img")?.imgAttr()?.takeIf { it.isNotEmpty() }
                ?.let { covers.putIfAbsent(slug, it) }
            val text = cleanCardText(element.text())
            if (text.length > (fallbackTitles[slug]?.length ?: 0)) {
                fallbackTitles[slug] = text
            }
        }
        return fallbackTitles.keys.mapNotNull { slug ->
            val title = titles[slug] ?: fallbackTitles[slug].orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            SManga.create().apply {
                this.title = title
                setUrlWithoutDomain("$baseUrl/comic/$slug")
                thumbnailUrl = covers[slug]
            }
        }
    }

    private fun cleanCardText(text: String): String = text.trim()
        .replace(Regex("^\\d+\\s+"), "")
        .replace(Regex("\\s+(Manga|Manhwa|Manhua)\\s+(Hot|Indo|English).*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+Ch\\.\\s*[0-9.]+.*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+Chapter\\s*[0-9.]+.*$", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun unescapeJson(text: String): String = text
        .replace("\\\"", "\"")
        .replace("\\/", "/")
        .replace("\\\\", "\\")

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href*=page=]").any { element ->
            PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it > page } == true
        }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    @Serializable
    class ComicDto(
        val title: String = "",
        val alternateTitles: List<String> = emptyList(),
        val image: String? = null,
        val status: String? = null,
        val author: String? = null,
        val synopsis: String? = null,
        val genres: List<String> = emptyList(),
        val chapters: List<ChapterDto> = emptyList(),
    )

    @Serializable
    class ChapterDto(
        val slug: String,
        val number: String = "",
        val title: String? = null,
        val date: String? = null,
    )

    @Serializable
    class ChapterPagesDto(
        val images: List<String> = emptyList(),
        val comicSlug: String? = null,
    )

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "hentai", "smut", "ecchi")
        private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
        private val TITLE_REGEX = Regex("""\\"slug\\":\\"([^\\"]+)\\",\\"title\\":\\"((?:[^\\"]|\\.)*?)\\""" + "\"")
        private val GENRE_REGEX = Regex("""\\"slug\\":\\"([^\\"]+)\\".{0,900}?\\"genres\\":\[([^\]]*)\]""", RegexOption.DOT_MATCHES_ALL)
    }
}
