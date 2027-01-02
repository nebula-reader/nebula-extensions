package eu.kanade.tachiyomi.extension.id.komikani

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
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Instant

// Komikani: katalog SSR di beranda, detail /manga/<slug>,
// chapter /chapter/<slug>-chapter-<nomor>. Genre/search situs
// dirender JS, jadi pencarian menyaring kartu beranda.
// Filter dewasa wajib: kartu/detail ber-genre dewasa dibuang.
@Source
abstract class Komikani : KeiSource() {

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        val document = client.get("$baseUrl/", Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document), false)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = getPopularMangaList(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val all = getPopularMangaList(1).mangas
        val genre = filters.firstInstanceOrNull<GenreFilter>()
            ?.let { it.values[it.state] }?.takeIf { it != "Semua" }
        val result = all.filter { manga ->
            (query.isBlank() || manga.title.contains(query.trim(), ignoreCase = true)) &&
                (genre == null || manga.genres.any { it.equals(genre, ignoreCase = true) })
        }
        return MangasPage(if (page == 1) result else emptyList(), false)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = when {
            url.pathSegments.firstOrNull() == "manga" -> url.pathSegments.getOrNull(1)
            url.pathSegments.firstOrNull() == "chapter" ->
                url.pathSegments.getOrNull(1)?.substringBefore("-chapter-")
            else -> null
        }?.ifEmpty { null } ?: return null
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/manga/$slug") }
        getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false)
            .manga().apply { initialized = true }
    }.getOrNull()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val slug = getMangaUrl(manga).toHttpUrl().pathSegments.getOrNull(1).orEmpty()
        return SMangaUpdate(
            manga = parseDetails(document).apply {
                url = manga.url
                if (title.isEmpty()) title = manga.title
            },
            chapters = parseChapters(document, slug),
        )
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.select("img[alt]")
            .firstOrNull { it.attr("alt").trim() == title }?.imgAttr()
            ?: document.selectFirst("img[src*=thumbnail]")?.imgAttr()
        genres = document.select("a[href*=genre]").map { it.text().trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in BLOCKED_GENRES }
            .distinctBy { it.lowercase() }
        description = document.select("p").map { it.text().trim() }
            .filter { it.length > 80 }.maxByOrNull { it.length }
        status = SManga.Status.UNKNOWN
        initialized = true
    }

    private fun parseChapters(document: Document, slug: String): List<SChapter> =
        document.select("a[href^=/chapter/]").mapNotNull { element ->
            val text = element.text().trim()
            val number = CHAPTER_REGEX.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: return@mapNotNull null
            val numberText = if (number % 1.0 == 0.0) number.toInt().toString() else number.toString()
            SChapter.create().apply {
                name = "Chapter $numberText"
                // URL chapter terbaru di situs salah tunjuk ke chapter 1,
                // jadi URL dibangun dari slug + nomor.
                setUrlWithoutDomain("$baseUrl/chapter/$slug-chapter-$numberText")
                this.number = number
                dateUpload = parseDate(DATE_REGEX.find(text)?.value)
            }
        }.distinctBy { it.number }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("img")
            .map { it.imgAttr() }
            .filter { url ->
                url.isNotEmpty() && !url.startsWith("data:") &&
                    NON_PAGE_IMAGE_PARTS.none { url.contains(it, ignoreCase = true) }
            }
            .distinct()
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Judul ber-genre dewasa selalu disembunyikan."),
        Filter.Separator(),
        GenreFilter(),
    )

    private fun parseCards(document: Document): List<SManga> =
        document.select("a[href^=/manga/]").mapNotNull { card ->
            val image = card.selectFirst("img") ?: return@mapNotNull null
            val title = card.selectFirst("h3")?.text()?.trim()
                ?.ifEmpty { image.attr("alt").trim() } ?: image.attr("alt").trim()
            if (title.isEmpty()) return@mapNotNull null
            // Filter dewasa wajib.
            if (BLOCKED_WORDS.any { card.text().contains(it, ignoreCase = true) }) {
                return@mapNotNull null
            }
            SManga.create().apply {
                this.title = title
                setUrlWithoutDomain(card.absUrl("href"))
                thumbnailUrl = image.imgAttr()
            }
        }.distinctBy { it.url }

    private fun parseDate(text: String?): Instant? {
        if (text.isNullOrEmpty()) return null
        val format = SimpleDateFormat("dd/MM/yyyy", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Jakarta")
        return runCatching {
            Instant.fromEpochMilliseconds(format.parse(text)!!.time)
        }.getOrNull()
    }

    private fun Element.imgAttr(): String {
        val lazy = absUrl("data-src").ifEmpty { absUrl("data-lazy-src") }
        if (lazy.isNotEmpty() && !lazy.startsWith("data:")) return lazy
        val src = absUrl("src")
        return if (src.startsWith("data:")) "" else src
    }

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "ecchi", "smut", "hentai", "mature", "dewasa")
        private val BLOCKED_WORDS = listOf("adult", "hentai", "smut", "ecchi", "mature", "dewasa", "18+")
        private val NON_PAGE_IMAGE_PARTS = listOf("logo", "favicon", "avatar", "thumbnail.komiku", "/uploads/manga/")
        private val CHAPTER_REGEX = Regex("Chapter\\s+([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
        private val DATE_REGEX = Regex("[0-9]{2}/[0-9]{2}/[0-9]{4}")
    }
}
