package eu.kanade.tachiyomi.extension.id.sobatmanga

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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Instant

@Source
abstract class SobatManga : KeiSource() {

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage =
        browse(page, query = "", sort = "popular", genre = null, type = null)

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        browse(page, query = "", sort = "latest", genre = null, type = null)

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage =
        browse(
            page = page,
            query = query,
            sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: "latest",
            genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()?.takeIf { it != "all" },
            type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart()?.takeIf { it != "all" },
        )

    private suspend fun browse(
        page: Int,
        query: String,
        sort: String,
        genre: String?,
        type: String?,
    ): MangasPage {
        val url = "$baseUrl/browse/__data.json".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (sort != "latest") addQueryParameter("sort", sort)
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            genre?.let { addQueryParameter("genre", it) }
            type?.let { addQueryParameter("type", it) }
        }.build()
        val root = fetchData(url)
        val items = root["items"]?.jsonArray.orEmpty()
        val mangas = items.mapNotNull { item ->
            val obj = item.jsonObject
            // Filter dewasa wajib: buang genre adult/hentai/smut/ecchi.
            val genres = obj.stringList("genres")
            if (genres.any { it.lowercase() in BLOCKED_GENRES }) return@mapNotNull null
            SManga.create().apply {
                title = obj.string("title").orEmpty()
                setUrlWithoutDomain("$baseUrl/manga/${obj.string("slug")}")
                thumbnailUrl = obj.string("coverUrl")
                this.genres = genres
            }
        }.filter { it.title.isNotEmpty() }
        val hasNext = root["pagination"]?.jsonObject?.get("hasNextPage")
            ?.jsonPrimitive?.contentOrNull == "true"
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = when (url.pathSegments.firstOrNull()) {
            "manga" -> url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
            "baca" -> url.pathSegments.getOrNull(1)
                ?.replace(CHAPTER_SUFFIX_REGEX, "")?.ifEmpty { null } ?: return null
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
        val slug = manga.url.trim('/').substringAfterLast('/')
        val root = fetchData("$baseUrl/manga/$slug/__data.json".toHttpUrl())
        val comic = root["comic"]?.jsonObject ?: error("Komik tidak ditemukan")
        val details = SManga.create().apply {
            url = manga.url
            title = comic.string("title")?.ifEmpty { manga.title } ?: manga.title
            thumbnailUrl = comic.string("coverUrl")
            author = comic.string("author")
            genres = comic.stringList("genres")
            status = parseStatus(comic.string("status").orEmpty())
            altTitles = listOfNotNull(comic.string("altTitle")?.ifEmpty { null })
            description = comic.string("synopsis")
            initialized = true
        }
        val chapterList = comic["chapters"]?.jsonArray.orEmpty().map { element ->
            val obj = element.jsonObject
            SChapter.create().apply {
                name = obj.string("title")?.ifEmpty { null }
                    ?: "Chapter ${obj.numberText("chapterNumber")}"
                setUrlWithoutDomain("$baseUrl/baca/${obj.string("slug")}")
                number = obj["chapterNumber"]?.jsonPrimitive?.doubleOrNull ?: Double.NaN
                dateUpload = Instant.tryParse(
                    obj.string("createdAt") ?: obj.string("releaseDate")?.let { "${it}T00:00:00Z" },
                )
            }
        }
        return SMangaUpdate(details, chapterList)
    }

    private fun parseStatus(text: String): SManga.Status = when (text.lowercase()) {
        "ongoing" -> SManga.Status.ONGOING
        "completed", "tamat" -> SManga.Status.COMPLETED
        "hiatus" -> SManga.Status.ON_HIATUS
        else -> SManga.Status.UNKNOWN
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val slug = chapter.url.trim('/').substringAfterLast('/')
        val root = fetchData("$baseUrl/baca/$slug/__data.json".toHttpUrl())
        return root["images"]?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }
            .mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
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
    // Situs SvelteKit: data halaman tersedia sebagai __data.json (format devalue).
    private suspend fun fetchData(url: HttpUrl): JsonObject {
        val root = client.get(url, Fetch.XHR).parseAs<JsonObject>()
        val node = root["nodes"]?.jsonArray.orEmpty()
            .mapNotNull { (it as? JsonObject)?.takeIf { node -> node.string("type") == "data" } }
            .lastOrNull() ?: error("Data tidak ditemukan")
        val data = node["data"]?.jsonArray ?: error("Data tidak ditemukan")
        return resolveDevalue(data, 0).jsonObject
    }

    private fun resolveDevalue(data: JsonArray, index: Int): JsonElement {
        return when (val value = data.getOrNull(index)) {
            is JsonObject -> buildJsonObject {
                value.forEach { (key, ref) ->
                    val refIndex = (ref as? JsonPrimitive)?.intOrNull
                    put(key, if (refIndex != null) resolveDevalue(data, refIndex) else ref)
                }
            }
            is JsonArray -> buildJsonArray {
                value.forEach { ref ->
                    val refIndex = (ref as? JsonPrimitive)?.intOrNull
                    add(if (refIndex != null) resolveDevalue(data, refIndex) else ref)
                }
            }
            null -> JsonNull
            else -> value
        }
    }

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.stringList(key: String): List<String> =
        this[key]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }

    private fun JsonObject.numberText(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull?.removeSuffix(".0").orEmpty()

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "hentai", "smut", "ecchi")
        private val CHAPTER_SUFFIX_REGEX = Regex("-chapter-[0-9]+(?:\\.[0-9]+)?$")
    }
}
