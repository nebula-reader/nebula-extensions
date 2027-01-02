package eu.kanade.tachiyomi.extension.id.murunime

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
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Instant

@Source
abstract class Murunime : KeiSource() {

    // Beranda situs ini anime; bagian komiknya di /baca dan API /api/komik/*.
    // API menolak tanpa header X-Muru-Web (403), jadi selalu dikirim.
    private fun apiHeaders(): Headers = headersBuilder()
        .set("X-Muru-Web", "1")
        .set("Referer", "$baseUrl/baca")
        .build()

    // Kartu daftar API tidak menampilkan genre/rating, dan taksonomi genre
    // situs saat ini tidak punya genre dewasa. Cara Mangaku tetap dipakai:
    // daftar genre situs dicek, kalau genre dewasa muncul, semua judul di
    // halaman genre itu dibuang dari daftar/pencarian. Ditambah buang judul
    // yang memuat kata dewasa, dan tandai Adults di detail bila genre/rating
    // detailnya dewasa.
    private var blockedIds: Set<String>? = null

    private suspend fun blockedIds(): Set<String> {
        blockedIds?.let { return it }
        val blocked = mutableSetOf<String>()
        runCatching {
            val document = client.get("$baseUrl/komik/genre", Fetch.DOCUMENT).asJsoup()
            val genreIds = document.select("a[href^=/komik/genre/]").mapNotNull { link ->
                val name = link.text().trim().removePrefix("Komik ").trim().lowercase()
                val id = link.attr("href").substringAfterLast('/').trim()
                id.takeIf { name in BLOCKED_GENRES && it.isNotEmpty() }
            }.distinct()
            for (genreId in genreIds) {
                var page = 1
                while (page <= 20) {
                    val data = fetchList("$baseUrl/api/komik/genre/$genreId?page=$page")
                    if (data.komikList.isEmpty()) break
                    data.komikList.forEach { blocked.add(it.mangaId) }
                    if (data.pagination?.hasNextPage != true) break
                    page++
                }
            }
        }
        blockedIds = blocked
        return blocked
    }

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        parseList(fetchList("$baseUrl/api/komik/populer?page=$page"), blockedIds())

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        parseList(fetchList("$baseUrl/api/komik/update?page=$page"), blockedIds())

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart() ?: "all"
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "all"
        if (query.isNotBlank()) {
            // Pencarian teks situs tidak berpaginasi: semua hasil di halaman 1.
            if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
            val url = "$baseUrl/api/komik/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .build().toString()
            val data = fetchList(url)
            return MangasPage(parseItems(data.komikList, blockedIds()), hasNextPage = false)
        }
        val url = when {
            genre != "all" -> "$baseUrl/api/komik/genre/$genre?page=$page"
            type != "all" -> "$baseUrl/api/komik/populer-tipe?type=$type&page=$page"
            else -> "$baseUrl/api/komik/update?page=$page"
        }
        val data = fetchList(url)
        // Genre + tipe sekaligus: situs tidak mendukung gabungan, tipe
        // disaring dari field type tiap item.
        val items = if (genre != "all" && type != "all") {
            data.komikList.filter { it.type.equals(type, ignoreCase = true) }
        } else {
            data.komikList
        }
        return MangasPage(
            parseItems(items, blockedIds()),
            data.pagination?.hasNextPage == true,
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val mangaId = when (url.pathSegments.firstOrNull()) {
            "komik" -> url.pathSegments.getOrNull(2)?.ifEmpty { null } ?: return null
            // Halaman chapter HTML kena bot-check; mangaId diambil dari API chapter.
            "baca" -> {
                val chapterId = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
                fetchChapter(chapterId).mangaId.ifEmpty { null } ?: return null
            }
            else -> return null
        }
        val manga = SManga.create().apply { setUrlWithoutDomain(mangaUrl(mangaId)) }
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
        val mangaId = manga.url.trim('/').substringAfterLast('/')
            .replace("%3A", ":", ignoreCase = true)
        val url = "$baseUrl/api/komik/manga".toHttpUrl().newBuilder()
            .addPathSegment(mangaId)
            .build().toString()
        val data = client.get(url, apiHeaders(), Fetch.XHR)
            .parseAs<DetailEnvelope>().data ?: error("Komik tidak ditemukan")
        val detail = data.manga
        val genreNames = detail.genres.map { it.title.trim() }.filter { it.isNotEmpty() }
        val details = SManga.create().apply {
            this.url = manga.url
            title = detail.title.ifEmpty { manga.title }
            thumbnailUrl = coverUrl(detail.cover)
            // Genre dewasa dibuang dari tampilan (extension SAFE).
            genres = genreNames.filter { it.lowercase() !in BLOCKED_GENRES }.distinct()
            status = parseStatus(detail.status)
            altTitles = detail.altTitle.split("/")
                .map { it.trim() }.filter { it.isNotEmpty() }
            description = detail.description.ifEmpty { null }
            contentRating = when {
                genreNames.any { it.lowercase() in BLOCKED_GENRES } ||
                    detail.contentRating.lowercase() in ADULT_RATINGS ->
                    SManga.ContentRating.Adults
                detail.contentRating.lowercase() in MATURE_RATINGS ->
                    SManga.ContentRating.Mature
                else -> null
            }
            initialized = true
        }
        val chapterList = data.chapters.map { chapter ->
            SChapter.create().apply {
                name = buildString {
                    append("Chapter ${chapter.chapter}")
                    chapter.title.takeIf { it.isNotBlank() }?.let { append(" - $it") }
                }
                setUrlWithoutDomain(chapterUrl(chapter.chapterId))
                number = chapter.chapter.toDoubleOrNull() ?: Double.NaN
                dateUpload = parseDate(chapter.publishAt)
            }
        }
        return SMangaUpdate(details, chapterList)
    }

    private fun parseStatus(text: String): SManga.Status = when {
        text.contains("ongoing", ignoreCase = true) -> SManga.Status.ONGOING
        text.contains("completed", ignoreCase = true) ||
            text.contains("complete", ignoreCase = true) ||
            text.contains("tamat", ignoreCase = true) -> SManga.Status.COMPLETED
        text.contains("hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
        text.contains("cancel", ignoreCase = true) -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }

    // Tanggal chapter bisa ISO atau dd/MM/yyyy (judul lama).
    private fun parseDate(text: String): Long {
        val iso = Instant.tryParse(text.ifEmpty { null })
        if (iso != 0L) return iso
        val match = DATE_REGEX.matchEntire(text.trim()) ?: return 0L
        val (day, month, year) = match.destructured
        return Instant.tryParse("${year}-${month}-${day}T00:00:00Z")
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.url.trim('/').substringAfterLast('/')
            .replace("%3A", ":", ignoreCase = true)
        return fetchChapter(chapterId).pages
            .map { if (it.startsWith("/")) baseUrl + it else it }
            .filter { it.isNotEmpty() }
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filter diabaikan jika menggunakan pencarian teks."),
        Filter.Header("Judul ber-genre dewasa selalu disembunyikan."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private suspend fun fetchList(url: String): ListData =
        client.get(url, apiHeaders(), Fetch.XHR)
            .parseAs<ListEnvelope>().data ?: error("Data tidak ditemukan")

    private suspend fun fetchChapter(chapterId: String): ChapterData {
        val url = "$baseUrl/api/komik/chapter".toHttpUrl().newBuilder()
            .addPathSegment(chapterId)
            .build().toString()
        return client.get(url, apiHeaders(), Fetch.XHR)
            .parseAs<ChapterEnvelope>().data ?: error("Chapter tidak ditemukan")
    }

    private fun parseList(data: ListData, blocked: Set<String>): MangasPage = MangasPage(
        parseItems(data.komikList, blocked),
        data.pagination?.hasNextPage == true,
    )

    private fun parseItems(items: List<KomikDto>, blocked: Set<String>): List<SManga> =
        items.mapNotNull { item ->
            if (item.mangaId.isEmpty() || item.mangaId in blocked) return@mapNotNull null
            // Filter dewasa wajib: judul memuat kata dewasa dibuang.
            if (BLOCKED_TITLE_REGEX.containsMatchIn(item.title)) return@mapNotNull null
            SManga.create().apply {
                title = item.title.trim()
                setUrlWithoutDomain(mangaUrl(item.mangaId))
                thumbnailUrl = coverUrl(item.cover)
            }
        }.filter { it.title.isNotEmpty() }.distinctBy { it.url }

    private fun mangaUrl(mangaId: String): String =
        "$baseUrl/komik/manga/${mangaId.replace(":", "%3A")}"

    private fun chapterUrl(chapterId: String): String =
        "$baseUrl/baca/${chapterId.replace(":", "%3A")}"

    // Cover sumber (MangaDex dll) sering menolak hotlink; situs sendiri
    // menampilkannya lewat proxy /komikimg, jadi dipakai juga di sini.
    private fun coverUrl(cover: String): String? {
        if (cover.isEmpty()) return null
        if (cover.startsWith("/")) return baseUrl + cover
        return "$baseUrl/komikimg".toHttpUrl().newBuilder()
            .addQueryParameter("u", cover)
            .build().toString()
    }

    @Serializable
    class ListEnvelope(val data: ListData? = null)

    @Serializable
    class ListData(
        val komikList: List<KomikDto> = emptyList(),
        val pagination: PaginationDto? = null,
    )

    @Serializable
    class PaginationDto(val hasNextPage: Boolean = false)

    @Serializable
    class KomikDto(
        val mangaId: String = "",
        val title: String = "",
        val cover: String = "",
        val type: String = "",
    )

    @Serializable
    class DetailEnvelope(val data: DetailData? = null)

    @Serializable
    class DetailData(
        val manga: MangaDto = MangaDto(),
        val chapters: List<ChapterDto> = emptyList(),
    )

    @Serializable
    class MangaDto(
        val title: String = "",
        val altTitle: String = "",
        val cover: String = "",
        val status: String = "",
        val contentRating: String = "",
        val description: String = "",
        val genres: List<GenreDto> = emptyList(),
    )

    @Serializable
    class GenreDto(val title: String = "")

    @Serializable
    class ChapterDto(
        val chapterId: String = "",
        val chapter: String = "",
        val title: String = "",
        val publishAt: String = "",
    )

    @Serializable
    class ChapterEnvelope(val data: ChapterData? = null)

    @Serializable
    class ChapterData(
        val mangaId: String = "",
        val pages: List<String> = emptyList(),
    )

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "hentai", "smut", "ecchi", "dewasa")
        private val BLOCKED_TITLE_REGEX =
            Regex("""\b(adult|hentai|smut|ecchi|dewasa)\b""", RegexOption.IGNORE_CASE)
        private val ADULT_RATINGS = setOf("18+", "erotica", "pornographic", "adult")
        private val MATURE_RATINGS = setOf("17+", "suggestive", "mature")
        private val DATE_REGEX = Regex("""(\d{2})/(\d{2})/(\d{4})""")
    }
}
