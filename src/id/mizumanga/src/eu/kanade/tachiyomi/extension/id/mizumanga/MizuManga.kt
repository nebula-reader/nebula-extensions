package eu.kanade.tachiyomi.extension.id.mizumanga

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
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Instant

@Source
abstract class MizuManga : KeiSource() {

    // Kartu daftar tidak menampilkan genre, jadi judul ber-genre dewasa
    // dibuang memakai daftar URL dari halaman genre dewasa situs
    // (semua halaman paginasinya, di-cache selama sesi).
    private var blockedUrls: Set<String>? = null

    private suspend fun blockedUrls(): Set<String> {
        blockedUrls?.let { return it }
        val blocked = mutableSetOf<String>()
        for (genre in BLOCKED_GENRES) {
            runCatching {
                val first = client.get("$baseUrl/genre/$genre", Fetch.DOCUMENT).asJsoup()
                collectCardUrls(first, blocked)
                val lastPage = first.select("a[href*=page=]").mapNotNull { element ->
                    PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                }.maxOrNull() ?: 1
                for (page in 2..lastPage) {
                    runCatching {
                        val document = client.get(
                            "$baseUrl/genre/$genre?page=$page",
                            Fetch.DOCUMENT,
                        ).asJsoup()
                        collectCardUrls(document, blocked)
                    }
                }
            }
        }
        blockedUrls = blocked
        return blocked
    }

    private fun collectCardUrls(document: Document, into: MutableSet<String>) {
        document.select("div.group h3 a").forEach { into.add(it.absUrl("href")) }
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val document = client.get(
            "$baseUrl/popular?sort=popular&page=$page",
            Fetch.DOCUMENT,
        ).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get(
            "$baseUrl/latest?sort=latest&page=$page",
            Fetch.DOCUMENT,
        ).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/comics".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("search", query.trim())
            filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("genres", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()
                ?.takeIf { it != "all" }?.let { addQueryParameter("type", it) }
            filters.firstInstanceOrNull<SortFilter>()?.toUriPart()
                ?.let { addQueryParameter("sort", it) }
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseCards(document, blockedUrls()), hasNextPage(document, page))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull() !in TYPES) return null
        if (url.pathSegments.getOrNull(1).isNullOrEmpty()) return null
        // URL chapter: buang segmen chapter-nya, sisanya URL detail.
        val mangaPath = "/" + url.pathSegments.take(2).joinToString("/")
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
        title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.ifEmpty { null }
        author = document.select("span").firstOrNull { it.ownText().trim() == "Author:" }
            ?.parent()?.parent()?.text()
            ?.removePrefix("Author:")?.trim()
            ?.replace("(Story)", "")?.replace("(Art)", "")
            ?.replace(Regex("\\s*,\\s*"), ", ")
            ?.replace(Regex("\\s+"), " ")?.trim()?.trim(',')
            ?.ifEmpty { null }
        // Genre dewasa tidak ditampilkan juga di detail.
        genres = document.select("a[href*=/genre/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in BLOCKED_GENRES }
            .distinct()
        status = parseStatus(
            document.select("span").firstOrNull { it.ownText().trim() == "Status" }
                ?.parent()?.text().orEmpty(),
        )
        altTitles = document.select("span.min-w-44")
            .filter { !it.text().contains("Sinonim") }
            .mapNotNull { it.nextElementSibling()?.text()?.trim()?.ifEmpty { null } }
            .distinct()
        description = document.select("h3")
            .firstOrNull { it.text().contains("Sinopsis") }
            ?.nextElementSibling()?.text()?.trim()?.ifEmpty { null }
        initialized = true
    }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("Completed", ignoreCase = true) ||
            text.contains("Tamat", ignoreCase = true) -> SManga.Status.COMPLETED
        text.contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    private fun parseChapters(manga: SManga, document: Document): List<SChapter> {
        val mangaPath = manga.url.trimEnd('/')
        return document.select("a[href]").mapNotNull { element ->
            val href = element.absUrl("href")
            val path = runCatching { href.toHttpUrl().encodedPath }.getOrNull()
                ?: return@mapNotNull null
            if (!path.startsWith("$mangaPath/chapter-")) return@mapNotNull null
            val heading = element.selectFirst("h4") ?: return@mapNotNull null
            val match = CHAPTER_REGEX.find(path) ?: return@mapNotNull null
            val numberText = match.groupValues[2]
                .takeIf { it.isNotEmpty() }
                ?.let { "${match.groupValues[1]}.$it" }
                ?: match.groupValues[1]
            SChapter.create().apply {
                // "Bab 49 - Chapter 49" disederhanakan jadi "Chapter 49";
                // judul bab asli (kalau ada) tetap dipertahankan.
                val rawName = heading.text().trim()
                name = if (rawName == "Bab $numberText - Chapter $numberText") {
                    "Chapter $numberText"
                } else {
                    rawName.ifEmpty { "Chapter $numberText" }
                }
                setUrlWithoutDomain(href)
                number = numberText.toDoubleOrNull() ?: Double.NaN
                dateUpload = parseRelativeDate(element.text())
            }
        }.distinctBy { it.url }
    }

    // Tanggal chapter di situs relatif ("8 menit yang lalu", "3 hari yang lalu").
    private fun parseRelativeDate(text: String): Instant? {
        val match = RELATIVE_DATE_REGEX.find(text.lowercase()) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        val unitMillis = when (match.groupValues[2]) {
            "detik" -> 1_000L
            "menit" -> 60_000L
            "jam" -> 3_600_000L
            "hari" -> 86_400_000L
            "minggu" -> 604_800_000L
            "bulan" -> 2_592_000_000L
            "tahun" -> 31_536_000_000L
            else -> return null
        }
        val epochMillis = System.currentTimeMillis() - amount * unitMillis
        return Instant.tryParse(java.time.Instant.ofEpochMilli(epochMillis).toString())
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val images = document.select("img[alt*=Halaman]").ifEmpty {
            document.select("img[data-src]")
        }
        return images.mapIndexed { index, element ->
            Page(index, imageUrl = element.imgAttr())
        }.filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Judul ber-genre dewasa selalu disembunyikan."),
        Filter.Separator(),
        SortFilter(),
        GenreFilter(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseCards(document: Document, blocked: Set<String>): List<SManga> =
        document.select("div.group").mapNotNull { card ->
            val link = card.selectFirst("h3 a") ?: return@mapNotNull null
            val href = link.absUrl("href")
            if (!DETAIL_REGEX.containsMatchIn(href)) return@mapNotNull null
            if (href in blocked) return@mapNotNull null
            SManga.create().apply {
                title = link.text().trim()
                setUrlWithoutDomain(href)
                thumbnailUrl = card.selectFirst("img")?.imgAttr()?.ifEmpty { null }
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }

    private fun hasNextPage(document: Document, page: Int): Boolean =
        document.select("a[href*=page=]").any { element ->
            PAGE_REGEX.find(element.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it > page } == true
        }

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    companion object {
        private val TYPES = setOf("manga", "manhwa", "manhua")
        private val BLOCKED_GENRES = listOf("adult", "hentai", "smut", "ecchi", "dewasa")
        private val DETAIL_REGEX = Regex("/(manga|manhwa|manhua)/[^/]+$")
        private val CHAPTER_REGEX = Regex("/chapter-([0-9]+)(?:-([0-9]+))?$")
        private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
        private val RELATIVE_DATE_REGEX =
            Regex("(\\d+)\\s*(detik|menit|jam|hari|minggu|bulan|tahun)\\s+yang lalu")
    }
}
