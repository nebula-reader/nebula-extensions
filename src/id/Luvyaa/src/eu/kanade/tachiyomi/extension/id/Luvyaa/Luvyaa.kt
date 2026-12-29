@file:Suppress("ktlint:standard:package-name")

package eu.kanade.tachiyomi.extension.id.Luvyaa

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.WebViewTimeoutException
import keiyoushi.utils.asJsoup
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Luvyaa v7 (v7.luvyaa.co) — bukan lagi WordPress/MangaThemesia.
 * Struktur terverifikasi 2026-12-28:
 *  - katalog: /komik?sort=latest|popular (item dimuat JS, homepage SSR)
 *  - detail:  /komik/<id-opaque>  (sinopsis + daftar chapter SSR)
 *  - baca:    /baca/<id-opaque>   (chapter terbaru bisa terkunci timer/koin/VIP)
 * Parser sengaja berbasis pola href (/komik/, /baca/) + img, bukan nama class,
 * supaya tahan ganti tema. Gambar reader diambil dari <img> dan URL gambar
 * yang tertanam di JSON SSR (RSC/__NEXT_DATA__).
 */
@Source
abstract class Luvyaa : KeiSource() {

    override val supportRelatedMangasBySearch = true

    // Batasi request yang macet (mis. RSC/challenge) supaya reader tidak
    // muter tanpa akhir; strategi berikutnya masih sempat jalan.
    override fun OkHttpClient.Builder.configureClient() = apply {
        callTimeout(30.seconds)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        listing(page, "popular")

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        listing(page, "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return listing(page, "latest")
        // Search situs ada di /cari?q= (SSR, terverifikasi 2026-12-29).
        // /komik?q= mengabaikan q dan mengembalikan katalog umum.
        val url = "$baseUrl/cari".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("page", page.toString())
            .build()
        val doc = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = parseCards(doc)
        return MangasPage(mangas, mangas.isNotEmpty() && hasNext(doc, page))
    }

    private suspend fun listing(page: Int, sort: String): MangasPage {
        val url = "$baseUrl/komik".toHttpUrl().newBuilder()
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .build()
        val doc = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = parseCards(doc)
        if (mangas.isEmpty()) {
            // Item katalog dimuat JS — homepage SSR memuat Top 10 + Update Terbaru.
            if (page > 1) return MangasPage(emptyList(), false)
            val home = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
            return MangasPage(parseCards(home), false)
        }
        return MangasPage(mangas, hasNext(doc, page))
    }

    private fun hasNext(doc: Document, page: Int): Boolean =
        doc.select("a[href*=page=]").any { a ->
            a.text().contains("Berikut", true) || a.text().contains("Next", true) || a.attr("rel") == "next" ||
                PAGE_PARAM.find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull()?.let { it > page } == true
        }

    /** Semua kartu komik = anchor ke /komik/<id> yang punya judul/cover. */
    private fun parseCards(doc: Document): List<SManga> {
        val seen = mutableSetOf<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifEmpty { a.attr("href") }
            val path = runCatching { href.toHttpUrl().encodedPath }.getOrNull() ?: return@mapNotNull null
            val id = KOMIK_PATH.matchEntire(path)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val card = a.closest("article, li, div") ?: a
            val img = a.selectFirst("img") ?: card.selectFirst("img")
            val title = listOf(
                a.attr("title"),
                img?.attr("alt").orEmpty(),
                a.selectFirst("h1, h2, h3, h4")?.text().orEmpty(),
                card.selectFirst("h1, h2, h3, h4")?.text().orEmpty(),
            ).firstOrNull { it.isNotBlank() }?.cleanTitle() ?: return@mapNotNull null
            SManga.create().apply {
                this.title = title
                url = "/komik/$id"
                thumbnailUrl = img?.imageUrl()
            }
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val id = manga.url.substringAfterLast('/').trim('/')
        val doc = client.get("$baseUrl/komik/$id", Fetch.DOCUMENT).asJsoup()
        val details = SManga.create().apply {
            url = "/komik/$id"
            title = doc.selectFirst("h1")?.text()?.cleanTitle()
                ?: doc.title().substringBefore(" Bahasa Indonesia").removePrefix("Baca ").trim()
                    .ifEmpty { manga.title }
            // og:image situs adalah gambar kartu detail (logo LUVYAA, badge,
            // judul, rating tertanam di gambar), bukan cover polos.
            // Cover asli ada sebagai <img> di body dengan alt = judul
            // (terverifikasi 2026-12-29), jadi itu yang diutamakan.
            thumbnailUrl = detailCover(doc, title)
                ?: manga.thumbnailUrl
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
            description = doc.selectFirst("meta[property=og:description]")?.attr("content")
                ?: sinopsis(doc)
            genres = doc.select("a[href*=/genre/], a[href*=genre=]")
                .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
            val text = doc.body()?.text().orEmpty().lowercase()
            status = when {
                "tamat" in text || "completed" in text -> SManga.Status.COMPLETED
                "hiatus" in text -> SManga.Status.ON_HIATUS
                "ongoing" in text || "berlanjut" in text -> SManga.Status.ONGOING
                else -> SManga.Status.UNKNOWN
            }
            initialized = true
        }
        return SMangaUpdate(details, parseChapters(doc))
    }

    /** Cover polos dari body detail, bukan og:image kartu. */
    private fun detailCover(doc: Document, title: String): String? {
        val candidates = doc.select("img").mapNotNull { img ->
            val url = img.imageUrl() ?: return@mapNotNull null
            if (url.contains("logo", true) || url.contains("avatar", true) ||
                url.contains("icon", true)
            ) {
                return@mapNotNull null
            }
            img.attr("alt").trim() to url
        }
        return candidates.firstOrNull { (alt, _) ->
            alt.equals(title, true) || (alt.isNotEmpty() && title.contains(alt, true))
        }?.second
            ?: candidates.firstOrNull { (_, url) -> "/uploads/" in url }?.second
    }

    private fun sinopsis(doc: Document): String? {
        val heading = doc.select("h1, h2, h3").firstOrNull { it.text().contains("Sinopsis", true) }
        return heading?.nextElementSibling()?.text()?.takeIf { it.isNotBlank() }
    }

    private fun parseChapters(doc: Document): List<SChapter> {
        val seen = mutableSetOf<String>()
        val chapters = doc.select("a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifEmpty { a.attr("href") }
            val path = runCatching { href.toHttpUrl().encodedPath }.getOrNull() ?: return@mapNotNull null
            val id = BACA_PATH.matchEntire(path)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val label = a.text().trim()
            val number = CHAPTER_NUMBER.find(label)?.groupValues?.get(1)?.toDoubleOrNull()
            SChapter.create().apply {
                url = "/baca/$id"
                name = number?.let { "Chapter ${it.toString().removeSuffix(".0")}" }
                    ?: label.ifEmpty { "Chapter" }
                this.number = number ?: Double.NaN
            }
        }
        // Situs menaruh Chapter 1 / "Baca Ch. 1" paling atas sebelum daftar
        // menurun; urutkan menurun nomor supaya chapter 1 paling bawah.
        // Chapter tanpa nomor ditaruh paling bawah, urutan situs dipertahankan.
        return chapters.sortedWith(
            compareBy<SChapter> { it.number?.isNaN() != false }
                .thenByDescending {
                    it.number?.takeIf { n -> !n.isNaN() } ?: Double.NEGATIVE_INFINITY
                },
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val id = chapter.url.substringAfterLast('/').trim('/')
        val chapterUrl = "$baseUrl/baca/$id"
        // Halaman baca Luvyaa v7 adalah Next.js App Router: panel TIDAK ada
        // sebagai <img> di HTML awal, dimuat dari payload RSC / render client.
        // v1.6.16 macet muter di HP: strategi jalan berurutan tanpa timeout
        // pendek (fetch RSC ?_rsc= kosong, fetch HTML lagi, lalu WebView poll
        // 25 detik yang resolve dari <img> apa pun). Sekarang tiap strategi
        // dibatasi waktu, RSC pakai bentuk terbukti template voratoon
        // (URL polos + header RSC:1), WebView cuma resolve panel asli.
        // RSC + HTML jalan BARENGAN (bukan berurutan): di HP 5 Mbps dua
        // fetch berurutan 8+8 detik + WebView 12 detik terasa muter tanpa
        // akhir. Sekarang total strategi jaringan maks ~6 detik.
        val (rscUrls, doc) = coroutineScope {
            val rscDeferred = async {
                withTimeoutOrNull(6.seconds) {
                    runCatching {
                        client.get(chapterUrl, rscHeaders, Fetch.XHR)
                            .extractNextJs<JsonElement> { isChapterPayload(it) }
                            ?.let { collectImageUrls(it) }
                    }.getOrNull()
                }.orEmpty()
            }
            val docDeferred = async {
                withTimeoutOrNull(6.seconds) {
                    runCatching { client.get(chapterUrl, Fetch.DOCUMENT).asJsoup() }.getOrNull()
                }
            }
            rscDeferred.await() to docDeferred.await()
        }
        if (rscUrls.isNotEmpty()) return rscUrls.toPages(chapterUrl)

        if (doc != null) {
            if (doc.body()?.text()?.contains("Chapter Terkunci", true) == true) {
                throw Exception("Chapter terkunci di Luvyaa (timer/koin/VIP), coba lagi nanti")
            }
            val ogImage = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.let { normalizeImageUrl(it) }

            val payloadUrls = runCatching {
                doc.extractNextJs<JsonElement> { isChapterPayload(it) }
                    ?.let { collectImageUrls(it) }
            }.getOrNull().orEmpty().filter { it != ogImage }
            if (payloadUrls.isNotEmpty()) return payloadUrls.toPages(chapterUrl)

            val fromImg = doc.select("img").flatMap { img ->
                listOf("data-src", "data-lazy-src", "data-chapter-page", "src").map { img.attr(it) } +
                    img.attr("srcset").split(',').map { it.trim().substringBefore(' ') }
            }
            val html = doc.html()
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")
            val fromJson = IMAGE_URL.findAll(html).map { it.value }.toList() +
                RELATIVE_IMAGE_URL.findAll(html).map { it.value }.toList() +
                NEXT_IMAGE_URL.findAll(html).map { it.value }.toList()
            val candidates = cleanCandidates(fromImg + fromJson, ogImage)
            val panels = candidates.filter {
                "/uploads/" in it || "/storage/" in it || "/_next/image" in it
            }
            val urls = if (panels.size >= 2) panels else candidates
            if (urls.isNotEmpty()) return urls.toPages(chapterUrl)
        }

        // Terakhir: render di WebView seperti browser. Cuma resolve kalau
        // sudah ada >=3 panel asli (atau >=1 setelah 6 detik), bukan <img>
        // pertama (logo/cover/rekomendasi) seperti v1.6.16. Scroll pelan
        // supaya panel lazy-load ikut termuat. Timeout 12 detik, bukan 25.
        val webUrls = try {
            runWebView<List<String>>(timeout = 15.seconds) {
                userAgent = headers["User-Agent"] ?: ""
                poll(500.milliseconds) {
                    evaluateJs(
                        """
                        (() => {
                            if (!window.__nebulaStart) window.__nebulaStart = Date.now();
                            window.scrollBy(0, window.innerHeight);
                            const out = [];
                            const push = (src) => { if (src) out.push(src); };
                            document.querySelectorAll('img').forEach(img => {
                                push(img.getAttribute('data-chapter-page'));
                                push(img.getAttribute('data-src'));
                                push(img.getAttribute('data-lazy-src'));
                                push(img.currentSrc);
                                push(img.src);
                                const ss = img.getAttribute('srcset');
                                if (ss) push(ss.split(',')[0].trim().split(' ')[0]);
                            });
                            document.querySelectorAll('[style*="background"]').forEach(el => {
                                const m = (el.getAttribute('style') || '').match(/url\(["']?([^"')]+)["']?\)/);
                                if (m) push(m[1]);
                            });
                            // Panel yang dimuat JS/API tetap tercatat sebagai resource,
                            // walau DOM-nya bukan <img> biasa (canvas/background/dll).
                            try {
                                performance.getEntriesByType('resource').forEach(r => push(r.name));
                            } catch (e) {}
                            const uniq = Array.from(new Set(out.map(src => {
                                try { return new URL(src, location.href).href; } catch (e) { return null; }
                            }).filter(src => src && src.startsWith('http') &&
                                (src.includes('/uploads/') || src.includes('/storage/') ||
                                 src.includes('/_next/image') ||
                                 /\.(jpe?g|png|webp|avif)(\?|$)/i.test(src)) &&
                                !src.includes('logo') && !src.includes('avatar') &&
                                !src.includes('icon') && !src.includes('/api/og'))));
                            if (uniq.length >= 3) return uniq;
                            if (uniq.length >= 1 && Date.now() - window.__nebulaStart > 5000) return uniq;
                            return null;
                        })()
                        """.trimIndent(),
                    ) { output ->
                        val list = runCatching {
                            output.trim().takeIf { it != "null" && it != "undefined" }?.let { raw ->
                                runCatching { raw.parseAs<List<String>>() }.getOrElse {
                                    raw.parseAs<String>().parseAs<List<String>>()
                                }
                            }
                        }.getOrNull()
                        if (!list.isNullOrEmpty()) resolve(list)
                    }
                }
                loadUrl(chapterUrl)
            }
        } catch (_: WebViewTimeoutException) {
            throw IOException("Panel chapter Luvyaa tidak termuat, coba buka chapter ini di WebView")
        }
        val cleaned = cleanCandidates(webUrls, null)
        if (cleaned.isEmpty()) {
            throw Exception("Gambar chapter tidak ditemukan di Luvyaa, coba buka chapter ini di WebView")
        }
        return cleaned.toPages(chapterUrl)
    }

    private val rscHeaders: Headers
        get() = headers.newBuilder().set("RSC", "1").build()

    /** Objek payload Next.js yang memuat daftar panel chapter. */
    private fun isChapterPayload(element: JsonElement): Boolean {
        if (element !is JsonObject) return false
        // Jangan collectImageUrls rekursif di predicate: extractNextJs
        // memanggilnya untuk tiap objek payload, bisa sangat lambat.
        fun hasImages(obj: JsonObject): Boolean = obj.entries.any { (key, value) ->
            key.lowercase() in IMAGE_KEYS && value is JsonArray && value.size >= 2
        }
        return hasImages(element) ||
            (element["chapter"] as? JsonObject)?.let { hasImages(it) } == true
    }

    /** Kumpulkan semua string URL gambar dari payload, urut kemunculan. */
    private fun collectImageUrls(element: JsonElement): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> node.values.forEach(::walk)
                is JsonArray -> node.forEach(::walk)
                is JsonPrimitive -> if (node.isString) {
                    normalizeImageUrl(node.content)?.let(out::add)
                }
            }
        }
        walk(element)
        return cleanCandidates(out, null)
    }

    private fun cleanCandidates(raw: List<String>, ogImage: String?): List<String> =
        raw.mapNotNull { normalizeImageUrl(it) }
            .filter { u ->
                u != ogImage &&
                    !u.contains("logo", true) && !u.contains("avatar", true) &&
                    !u.contains("icon", true) && !u.contains("/api/og", true) &&
                    !u.contains("og-image", true) && !u.contains("og_image", true) &&
                    !u.contains("/_next/static/", true)
            }
            // URL /_next/image dibedakan query-nya (path sama semua panel),
            // URL lain cukup path-nya supaya varian ukuran tidak dobel.
            .distinctBy { if ("/_next/image" in it) it else it.substringBefore('?') }

    private fun List<String>.toPages(chapterUrl: String): List<Page> =
        mapIndexed { i, u -> Page(i, url = chapterUrl, imageUrl = u) }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .fetch(Fetch.IMAGE.from(page.url))
        .build()

    /**
     * Normalisasi URL gambar panel: absolutkan path relatif, bongkar
     * image optimizer (/_next/image?url=<encoded>) ke URL aslinya, dan
     * terima gambar tanpa ekstensi selama path-nya /uploads/ atau
     * /storage/. Mengembalikan null untuk bukan-gambar.
     */
    private fun normalizeImageUrl(raw: String): String? {
        var u = raw.trim().trim('"', '\'')
        if (u.isEmpty() || u.startsWith("data:")) return null
        if (u.startsWith("//")) u = "https:$u"
        if (u.startsWith("uploads/") || u.startsWith("storage/")) u = "$baseUrl/$u"
        if (u.startsWith("/")) u = baseUrl + u
        if (!u.startsWith("http")) return null
        // Panel lewat image optimizer dipertahankan apa adanya (satu origin
        // dengan referer chapter, terbukti termuat di browser); membongkarnya
        // ke URL origin bisa kena hotlink protection dan gambar macet.
        // Lebar dinaikkan supaya panel tidak buram.
        if ("/_next/image" in u) {
            u = u.replace(Regex("""([?&]w=)\d+"""), "$1" + "1080")
            return u
        }
        val path = u.substringBefore('?')
        val isImage = IMAGE_EXT.containsMatchIn(path) ||
            "/uploads/" in path || "/storage/" in path ||
            "panel" in path || "/image" in path
        return u.takeIf { isImage }
    }

    override fun getMangaUrl(manga: SManga): String =
        baseUrl + if (manga.url.startsWith("/")) manga.url else "/komik/${manga.url.trim('/')}"

    override fun getChapterUrl(chapter: SChapter): String =
        baseUrl + if (chapter.url.startsWith("/")) chapter.url else "/baca/${chapter.url.trim('/')}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.host.endsWith("luvyaa.co")) return null
        val id = KOMIK_PATH.matchEntire(url.encodedPath)?.groupValues?.get(1) ?: return null
        val manga = SManga.create().apply { this.url = "/komik/$id" }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    private fun Element.imageUrl(): String? =
        listOf("data-src", "data-lazy-src", "srcset", "src")
            .firstNotNullOfOrNull { attr ->
                attr(attr).takeIf { it.isNotBlank() }
                    ?.substringBefore(' ')?.substringBefore(',')
                    ?.takeIf { it.startsWith("http") || it.startsWith("/") }
            }?.let { if (it.startsWith("/")) baseUrl + it else it }

    private fun String.cleanTitle(): String =
        replace(Regex("""^\s*#?\d+\s*"""), "")
            .replace(Regex("""\s*(18\+|\d+(\.\d+)?\s*Ch.*)$""", RegexOption.IGNORE_CASE), "")
            .trim()

    companion object {
        private val KOMIK_PATH = Regex("""/komik/([A-Za-z0-9_-]+)/?""")
        private val BACA_PATH = Regex("""/baca/([A-Za-z0-9_-]+)/?""")
        private val CHAPTER_NUMBER = Regex("""(?:Ch\.?|Chapter)\s*([\d.]+)""", RegexOption.IGNORE_CASE)
        private val PAGE_PARAM = Regex("""[?&]page=(\d+)""")
        private val IMAGE_URL = Regex("""https?://[^\s"'\\<>]+?\.(?:jpe?g|png|webp|avif)(?:\?[^\s"'\\<>]*)?""", RegexOption.IGNORE_CASE)
        private val RELATIVE_IMAGE_URL = Regex("""(?<![\w.-])/(?:uploads|storage)/[^\s"'\\<>]+""", RegexOption.IGNORE_CASE)
        private val NEXT_IMAGE_URL = Regex("""(?:https?://[^\s"'\\<>]+)?/_next/image\?[^\s"'\\<>]+""", RegexOption.IGNORE_CASE)
        private val IMAGE_KEYS = setOf(
            "images", "image", "img", "pages", "pageimages", "panels",
            "imagelist", "imglist", "content", "chapterimages",
        )
        private val IMAGE_EXT = Regex("""\.(?:jpe?g|png|webp|avif)$""", RegexOption.IGNORE_CASE)
    }
}
