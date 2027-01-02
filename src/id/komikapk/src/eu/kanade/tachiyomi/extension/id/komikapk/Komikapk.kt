package eu.kanade.tachiyomi.extension.id.komikapk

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Instant

@Source
abstract class Komikapk : KeiSource() {

    // ============================== Popular ===============================
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val root = fetchData("$baseUrl/trending/__data.json".toHttpUrl())
        return MangasPage(parseComics(root["comics"]?.jsonArray), hasNextPage = false)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestMangaList(page: Int): MangasPage =
        browse(page, origin = "semua", genre = "semua")

    // =============================== Search ===============================
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
            // Tanpa parameter is-adult: situs memakai mode aman (10+).
            val url = "$baseUrl/pencarian/__data.json".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .build()
            val root = fetchData(url)
            return MangasPage(parseComics(root["comics"]?.jsonArray), hasNextPage = false)
        }
        val origin = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "semua"
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart() ?: "semua"
        return browse(page, origin, genre)
    }

    private suspend fun browse(page: Int, origin: String, genre: String): MangasPage {
        // Tanpa include_adult=true: daftar pustaka situs tidak memuat judul dewasa.
        val root = fetchData(
            "$baseUrl/pustaka/$origin/$genre/terbaru/$page/__data.json".toHttpUrl(),
        )
        val cards = root["comicCards"]?.jsonObject
        val maxPage = cards?.get("page")?.jsonObject?.get("max")
            ?.jsonPrimitive?.intOrNull ?: page
        return MangasPage(parseComics(cards?.get("comics")?.jsonArray), page < maxPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? = runCatching {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull() != "komik") return null
        val slug = url.pathSegments.getOrNull(1)?.ifEmpty { null } ?: return null
        val manga = SManga.create().apply { setUrlWithoutDomain("$baseUrl/komik/$slug") }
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
        val root = fetchData("$baseUrl/komik/$slug/__data.json".toHttpUrl())
        val comic = root["comicDetail"]?.jsonObject ?: error("Komik tidak ditemukan")
        val genres = comic["genres"]?.jsonArray.orEmpty().mapNotNull { element ->
            element.jsonObject.string("name")?.replaceFirstChar { it.uppercase() }
        }
        val details = SManga.create().apply {
            url = manga.url
            title = comic.string("title")?.ifEmpty { manga.title } ?: manga.title
            thumbnailUrl = comic.string("coverUrl")
            this.genres = genres
            description = comic.string("sinopsis")
            initialized = true
        }
        val chapterList = comic["chaptersNonImage"]?.jsonArray.orEmpty()
            .map { element ->
                val obj = element.jsonObject
                val name = obj.string("name").orEmpty()
                SChapter.create().apply {
                    this.name = "Chapter $name"
                    setUrlWithoutDomain("$baseUrl/komik/$slug/kmapk/$name")
                    number = name.toDoubleOrNull() ?: Double.NaN
                    dateUpload = Instant.tryParse(obj.string("createdAt"))
                }
            }
            .reversed()
        return SMangaUpdate(details, chapterList)
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select("img[src*=komikapk2-chapter]")
            .mapIndexed { index, element -> Page(index, imageUrl = element.absUrl("src")) }
            .filter { !it.imageUrl.isNullOrEmpty() }
    }

    // ============================== Filters ===============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Judul dewasa (18+) selalu disembunyikan."),
        Filter.Separator(),
        GenreFilter(),
        TypeFilter(),
    )

    // ============================= Utilities ==============================
    private fun parseComics(comics: JsonArray?): List<SManga> =
        comics.orEmpty().mapNotNull { element ->
            val obj = element.jsonObject
            // Filter dewasa wajib: flag isAdult dan genre adult/hentai/smut/ecchi.
            if (obj["isAdult"]?.jsonPrimitive?.contentOrNull == "true") return@mapNotNull null
            val genreSlugs = obj["genres"]?.jsonArray.orEmpty()
                .mapNotNull { it.jsonObject.string("slug")?.lowercase() }
            if (genreSlugs.any { it in BLOCKED_GENRES }) return@mapNotNull null
            SManga.create().apply {
                title = obj.string("title").orEmpty()
                setUrlWithoutDomain("$baseUrl/komik/${obj.string("slug")}")
                thumbnailUrl = obj.string("coverUrl")
            }
        }.filter { it.title.isNotEmpty() }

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

    companion object {
        private val BLOCKED_GENRES = setOf("adult", "hentai", "smut", "ecchi")
    }
}
