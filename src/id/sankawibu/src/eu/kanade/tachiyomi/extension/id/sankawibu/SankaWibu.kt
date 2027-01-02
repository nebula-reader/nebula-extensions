package eu.kanade.tachiyomi.extension.id.sankawibu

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
import java.time.LocalDate
import java.time.ZoneId

@Source
abstract class SankaWibu : KeiSource() {
    private val chapterRegex = Regex("""Chapter\s+([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    private val dateRegex = Regex("""(\d{1,2})\s+([A-Za-z]{3,})\s+(\d{4})""")

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        // The /komik home page has a "Paling Populer" top-10 list (a.trow)
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("a.trow[href*='/komik/']").mapNotNull { cardFromElement(it) }
        return MangasPage(mangas, false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchLatest(page, null)

    private suspend fun fetchLatest(page: Int, type: String?): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("terbaru")
            if (!type.isNullOrEmpty()) addQueryParameter("tipe", type)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Site search matches titles only, so there is no genre filter
        if (query.isNotBlank()) {
            // Search has no pagination on the site
            if (page > 1) return MangasPage(emptyList(), false)
            val url = baseUrl.toHttpUrl().newBuilder().apply {
                addPathSegment("cari")
                addQueryParameter("q", query)
            }.build()
            return mangaListParse(client.get(url, Fetch.DOCUMENT).asJsoup())
        }
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()
        return fetchLatest(page, type)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        // /komik/<uuid> or /komik/baca/<chapter-uuid>
        if (segments.size < 2 || segments[0] != "komik") return null
        val mangaPath = if (segments[1] == "baca") {
            val document = client.get(url, Fetch.DOCUMENT).asJsoup()
            val href = document.selectFirst("a[href*='/komik/'][href*='bahasa=']")?.absUrl("href")
                ?: return null
            "/" + href.toHttpUrl().pathSegments.filter { it.isNotEmpty() }.getOrNull(1)
        } else {
            "/${segments[1]}"
        }
        if (mangaPath.length < 2) return null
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
        // bahasa=semua lists every language; chapters are deduped preferring Indonesian
        val document = client.get("${getMangaUrl(manga)}?bahasa=semua", Fetch.DOCUMENT).asJsoup()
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
        thumbnailUrl = document.selectFirst("img[alt]")?.imgAttr()
        genres = document.select("a.chip[href*='cari?q=']").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        description = document.selectFirst("p.syn")?.text()?.trim()
            ?.substringBefore("\n---")?.substringBefore("---")?.trim()

        val meta = document.select(".dmeta span").associate { element ->
            val label = element.selectFirst("b")?.text()?.trim()?.lowercase().orEmpty()
            val value = element.text().removePrefix(element.selectFirst("b")?.text().orEmpty()).trim()
            label to value
        }
        status = when (meta["status"]?.lowercase()) {
            "tamat", "completed", "complete" -> SManga.Status.COMPLETED
            "berjalan", "ongoing" -> SManga.Status.ONGOING
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        // Adult filter: flag adult-tag titles so the app can hide them
        contentRating = when {
            genres.any { it.lowercase() in ADULT_GENRES } -> SManga.ContentRating.Adults
            genres.any { it.lowercase() in MATURE_GENRES } -> SManga.ContentRating.Mature
            else -> null
        }
        initialized = true
    }

    private fun parseChapters(document: Document): List<SChapter> {
        data class Candidate(val chapter: SChapter, val languageRank: Int)

        val candidates = document.select("a.kch[href*='/komik/baca/']").mapNotNull { element ->
            val text = element.text().trim()
            val number = chapterRegex.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: return@mapNotNull null
            // "🇮🇩 Chapter 200 Indonesia · Scanlator · 1 Jan 2026"
            val parts = text.split("·").map { it.trim() }
            val language = parts.firstOrNull()
                ?.replace(chapterRegex, "")
                ?.replace(Regex("""[^\p{L}\s()]"""), "")
                ?.trim().orEmpty()
            val scanlator = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
            val chapter = SChapter.create().apply {
                url = "/baca/" + element.absUrl("href").toHttpUrl().pathSegments.last()
                name = if (language.isEmpty() || language.equals("Indonesia", true)) {
                    "Chapter ${formatNumber(number)}"
                } else {
                    "Chapter ${formatNumber(number)} ($language)"
                }
                this.number = number
                scanlators = listOfNotNull(scanlator)
                dateUpload = parseDate(text)
            }
            val rank = when {
                language.equals("Indonesia", true) -> 0
                language.equals("Inggris", true) || language.equals("English", true) -> 1
                else -> 2
            }
            Candidate(chapter, rank)
        }
        // One entry per chapter number, Indonesian first, then English
        return candidates
            .groupBy { it.chapter.number }
            .values
            .map { group -> group.minByOrNull { it.languageRank }!!.chapter }
            .sortedByDescending { it.number ?: -1.0 }
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select(".kreader img")
            .map { it.imgAttr() }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Chapter diutamakan Bahasa Indonesia, lalu Inggris."),
        Filter.Header("Pencarian situs hanya mencocokkan judul."),
        Filter.Separator(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private fun mangaListParse(document: Document): MangasPage {
        val mangas = document.select("a.card[href*='/komik/']").mapNotNull { cardFromElement(it) }
        val hasNextPage = document.select("a[href*='page=']").any {
            it.text().contains("Berikutnya", true)
        }
        return MangasPage(mangas, hasNextPage)
    }

    private fun cardFromElement(element: Element): SManga? {
        val title = element.attr("title").trim()
            .ifEmpty { element.selectFirst(".ct")?.text()?.trim().orEmpty() }
        if (title.isEmpty()) return null
        val id = element.absUrl("href").toHttpUrl().pathSegments.filter { it.isNotEmpty() }.lastOrNull()
            ?: return null
        if (id in RESERVED_PATHS) return null
        return SManga.create().apply {
            this.title = title
            url = "/$id"
            thumbnailUrl = element.selectFirst("img")?.imgAttr()
        }
    }

    private fun parseDate(text: String): Long {
        val match = dateRegex.find(text) ?: return 0L
        val day = match.groupValues[1].toIntOrNull() ?: return 0L
        val month = MONTHS[match.groupValues[2].lowercase()] ?: return 0L
        val year = match.groupValues[3].toIntOrNull() ?: return 0L
        return runCatching {
            LocalDate.of(year, month, day).atStartOfDay(ZoneId.of("Asia/Jakarta"))
                .toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    private fun formatNumber(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()

    private fun Element.imgAttr(): String = absUrl("data-src").ifEmpty { absUrl("src") }

    companion object {
        private val RESERVED_PATHS = setOf("terbaru", "cari", "baca")
        private val ADULT_GENRES = setOf(
            "adult", "hentai", "smut", "erotica", "sexual violence", "lolicon", "shotacon",
        )
        private val MATURE_GENRES = setOf("mature", "ecchi", "gore")
        private val MONTHS = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "mei" to 5, "may" to 5,
            "jun" to 6, "jul" to 7, "agu" to 8, "aug" to 8, "sep" to 9, "okt" to 10,
            "oct" to 10, "nov" to 11, "des" to 12, "dec" to 12,
        )
    }
}
