package eu.kanade.tachiyomi.extension.id.pojokmanga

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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.Instant

@Source
abstract class Pojokmanga : KeiSource() {

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage = listPage(page, order = "populer")

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage = listPage(page, order = "terbaru")

    private suspend fun listPage(
        page: Int,
        genre: String = "",
        status: String = "",
        type: String = "",
        order: String = "terbaru",
    ): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("daftar-komik")
            if (page > 1) addPathSegments("page/$page")
            if (genre.isNotEmpty()) addQueryParameter("genre", genre)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (type.isNotEmpty()) addQueryParameter("tipe", type)
            if (order.isNotEmpty() && order != "terbaru") addQueryParameter("urut", order)
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("a.bm-card").map { cardFromElement(it) }
        val hasNextPage = document.selectFirst("a[rel=next]") != null
        return MangasPage(mangas, hasNextPage)
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) {
            return listPage(
                page = page,
                genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty(),
                status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart().orEmpty(),
                type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart().orEmpty(),
                order = filters.firstInstanceOrNull<OrderByFilter>()?.toUriPart() ?: "terbaru",
            )
        }
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("cari")
            addQueryParameter("q", query)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("a.bm-row--thumb").map { element ->
            SManga.create().apply {
                title = element.selectFirst(".bm-row__title")?.text().orEmpty()
                setUrlWithoutDomain(element.absUrl("href"))
                thumbnailUrl = element.selectFirst("img")?.imgAttr()
            }
        }
        val hasNextPage = document.selectFirst(".bm-loadmore a") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val mangaPath = when {
            // /baca/<id>/chapter-<n> -> /komik/<id>
            url.pathSegments.firstOrNull() == "baca" -> "/komik/${url.pathSegments[1]}"
            url.pathSegments.firstOrNull() == "komik" && url.pathSegments.size >= 2 ->
                "/komik/${url.pathSegments[1]}"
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
        val mangaSegment = manga.url.trim('/').substringAfterLast('/')
        return SMangaUpdate(
            manga = parseDetails(document).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = if (fetchChapters) parseChapters(document, mangaSegment) else chapters,
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1")?.text().orEmpty()
        thumbnailUrl = document.selectFirst("img[alt^=Sampul]")?.imgAttr()
        description = document.selectFirst(".pub-synopsis")?.text()

        val info = document.select(".pub-info dt").associate { dt ->
            dt.text() to (dt.nextElementSibling()?.text().orEmpty())
        }
        author = info["Penulis"]?.ifEmpty { null }
        artist = info["Ilustrator"]?.ifEmpty { null }
        status = when (info["Status"]?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "tamat", "completed" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            "batal", "cancelled" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
        // Genre dewasa dibuang dari tampilan (extension SAFE).
        genres = document.select("nav.bm-chips a[href*=/genre/]")
            .filter { it.attr("href").substringAfterLast('/') !in ADULT_GENRES }
            .map { it.text() }
            .distinct()
        initialized = true
    }

    private suspend fun parseChapters(document: Document, mangaSegment: String): List<SChapter> {
        // Pojokmanga: URL detail pakai ID numerik, API chapter butuh slug asli
        // yang ada di og:image (/og/komik/<slug>.jpg).
        val slug = OG_SLUG_REGEX.find(document.html())?.groupValues?.get(1) ?: mangaSegment
        // Daftar chapter lengkap dari API situs: {"total":N,"chapters":[[id,"433","2026-..Z"],..]}
        val apiUrl = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/komik")
            .addPathSegment(slug)
            .addPathSegment("chapters")
            .build()
        val json = runCatching { client.get(apiUrl, Fetch.XHR).parseAs<JsonObject>() }.getOrNull()
        val rows = json?.get("chapters")?.jsonArray.orEmpty()
        if (rows.isNotEmpty()) {
            return rows.mapNotNull { row ->
                val cells = row.jsonArray
                val rawNumber = cells.getOrNull(1)?.jsonPrimitive?.content ?: return@mapNotNull null
                SChapter.create().apply {
                    name = chapterName(rawNumber)
                    val param = chapterParam(rawNumber)
                    setUrlWithoutDomain("/baca/$mangaSegment/chapter-$param")
                    number = NUMBER_REGEX.find(rawNumber)?.value?.toDoubleOrNull() ?: Double.NaN
                    dateUpload = cells.getOrNull(2)?.jsonPrimitive?.content
                        ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                }
            }
        }
        // Fallback: chapter yang tampil di HTML detail (20 terbaru).
        return document.select(".pub-chapter-box a.bm-row[href*=chapter-]").map { element ->
            SChapter.create().apply {
                name = element.selectFirst(".bm-row__title")?.text().orEmpty()
                setUrlWithoutDomain(element.absUrl("href"))
                number = NUMBER_REGEX.find(name)?.value?.toDoubleOrNull() ?: Double.NaN
            }
        }
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select(".pub-reader-img img").mapIndexed { index, img ->
            Page(index, imageUrl = img.imgAttr())
        }.filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter diabaikan jika menggunakan pencarian teks."),
        Filter.Separator(),
        GenreFilter(),
        StatusFilter(),
        TypeFilter(),
        OrderByFilter(),
    )

    // ============================= Utilities ==============================
    private fun cardFromElement(element: Element): SManga = SManga.create().apply {
        title = element.selectFirst(".bm-card__title")?.text().orEmpty()
        setUrlWithoutDomain(element.absUrl("href"))
        thumbnailUrl = element.selectFirst("img")?.imgAttr()
    }

    private fun chapterName(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("chapter", ignoreCase = true)) {
            "Chapter " + trimmed.substringAfter(' ').trim()
        } else {
            "Chapter $trimmed"
        }
    }

    // Sama seperti helper situs: buang prefix chapter/ch/episode, slugify sisanya
    // ("Chapter 638.5" -> "638-5").
    private fun chapterParam(raw: String): String = raw.trim()
        .replace(CHAPTER_PREFIX_REGEX, "")
        .lowercase()
        .replace(NON_ALNUM_REGEX, "-")
        .trim('-')
        .ifEmpty { "0" }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    companion object {
        private val ADULT_GENRES = setOf(
            "adult", "hentai", "smut", "ecchi", "mature",
            "lolicon", "shotacon", "loli", "sexual-violence", "incest", "bocil",
        )
        private val NUMBER_REGEX = Regex("""[0-9]+(?:\.[0-9]+)?""")
        private val CHAPTER_PREFIX_REGEX = Regex("""^(?:chapter|ch|episode|ep)\b[\s.:_-]*(?=\d)""", RegexOption.IGNORE_CASE)
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")
        private val OG_SLUG_REGEX = Regex("""/og/komik/([^"/.]+)\.jpg""")
    }
}
