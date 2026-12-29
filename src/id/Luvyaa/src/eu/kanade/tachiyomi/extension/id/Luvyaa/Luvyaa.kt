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
            // JANGAN kembalikan semua kandidat: halaman baca juga memuat
            // gambar komentar/rekomendasi/banner, dan v1.6.18 terbukti
            // menampilkan foto random itu sebagai halaman reader (3/12).
            // Cuma grup panel sefolder yang koheren yang diterima; kalau
            // tidak ada, lanjut ke WebView.
            val urls = selectPanelGroup(panels, trusted = false)
            if (urls.isNotEmpty()) return urls.toPages(chapterUrl)
            // Panel bisa di-host CDN eksternal (bukan /uploads//storage/):
            // terima grup sefolder terbesar dari semua kandidat hanya kalau
            // koheren mayoritas, supaya foto komentar/rekomendasi (tersebar
            // folder) tidak ikut tampil seperti v1.6.18.
            val largestGroup = candidates.groupBy { panelFolder(it) }
                .values.maxByOrNull { it.size }.orEmpty()
            if (largestGroup.size >= 5 && largestGroup.size * 2 >= candidates.size) {
                return largestGroup.toPages(chapterUrl)
            }
        }

        // Terakhir: render di WebView seperti browser. v1.6.18 mengumpulkan
        // SEMUA gambar halaman (img + background + performance resource,
        // ekstensi apa pun) dan resolve di >=3 gambar pertama — hasilnya
        // foto komentar/rekomendasi tampil sebagai halaman (3/12 random).
        // Sekarang cuma <img> besar selebar area baca di luar kontainer
        // komentar/rekomendasi/header/footer, dikumpulkan kumulatif, dan
        // resolve setelah jumlahnya stabil (bukan gambar pertama yang
        // ketemu), supaya chapter tidak terpotong dan foto random tidak
        // ikut. Hasil akhir tetap disaring selectPanelGroup di Kotlin.
        val webUrls = try {
            runWebView<List<String>>(timeout = 16.seconds) {
                userAgent = headers["User-Agent"] ?: ""
                poll(400.milliseconds) {
                    evaluateJs(
                        """
                        (() => {
                            if (!window.__nebulaStart) {
                                window.__nebulaStart = Date.now();
                                window.__nebulaSeen = new Map();
                                window.__nebulaLast = -1;
                                window.__nebulaStable = 0;
                                window.__nebulaPass = 0;
                            }
                            const elapsed = Date.now() - window.__nebulaStart;
                            const badBox = 'header,footer,nav,aside,' +
                                '[class*="comment" i],[class*="komentar" i],' +
                                '[class*="diskusi" i],[class*="discussion" i],' +
                                '[class*="recommend" i],[class*="related" i],' +
                                '[class*="rekomendasi" i]';
                            const badWord = ['logo','avatar','icon','/api/og','comment','komentar',
                                'banner','promo','recommend','related','sponsor',
                                'profile','wallpaper'];
                            const looksImage = (low) =>
                                low.includes('/uploads/') || low.includes('/storage/') ||
                                low.includes('/_next/image') ||
                                /\.(jpe?g|png|webp|avif)(\?|$)/.test(low);
                            const add = (src) => {
                                if (!src) return;
                                let abs;
                                try { abs = new URL(src, location.href).href; }
                                catch (e) { return; }
                                if (!abs.startsWith('http')) return;
                                const low = abs.toLowerCase();
                                if (badWord.some(k => low.includes(k))) return;
                                if (!window.__nebulaSeen.has(abs)) {
                                    window.__nebulaSeen.set(abs, true);
                                }
                            };
                            // v1.6.19 nol panel lolos: syarat lebar >=65% +
                            // naturalWidth >=400 + scroll 2 layar/400ms terlalu
                            // ketat/cepat, panel lazy belum termuat sudah
                            // terlewat. Sekarang scroll pelan, syarat ukuran
                            // dilonggarkan, dan fase cadangan setelah 7 detik.
                            document.querySelectorAll('img').forEach(img => {
                                if (img.closest(badBox)) return;
                                const tagged = img.getAttribute('data-chapter-page');
                                const lazy = img.getAttribute('data-src') ||
                                    img.getAttribute('data-lazy-src') ||
                                    img.getAttribute('data-original');
                                const srcset = (img.getAttribute('srcset') || '')
                                    .split(',')[0].trim().split(' ')[0];
                                const src = tagged || lazy || img.currentSrc ||
                                    img.src || srcset;
                                if (!src) return;
                                let abs;
                                try { abs = new URL(src, location.href).href; }
                                catch (e) { return; }
                                const low = abs.toLowerCase();
                                if (!looksImage(low) && !tagged && !lazy) return;
                                const r = img.getBoundingClientRect();
                                const wide = r.width >= window.innerWidth * 0.45;
                                const bigNatural = img.naturalWidth >= 600;
                                const lazyWide = (tagged || lazy) &&
                                    r.width >= window.innerWidth * 0.3;
                                if (!wide && !bigNatural && !lazyWide) return;
                                if (img.naturalWidth > 0 && img.naturalWidth < 250 &&
                                    !tagged) return;
                                add(src);
                            });
                            if (elapsed > 5000) {
                                document.querySelectorAll('div,section,figure').forEach(el => {
                                    if (el.closest(badBox)) return;
                                    const r = el.getBoundingClientRect();
                                    if (r.width < window.innerWidth * 0.45) return;
                                    const bg = getComputedStyle(el).backgroundImage || '';
                                    const m = bg.match(/url\(["']?([^"')]+)["']?\)/);
                                    if (m && looksImage(m[1].toLowerCase())) add(m[1]);
                                });
                                try {
                                    performance.getEntriesByType('resource').forEach(e => {
                                        if (looksImage(e.name.toLowerCase())) add(e.name);
                                    });
                                } catch (e) {}
                            }
                            const atBottom = window.innerHeight + window.scrollY >=
                                document.body.scrollHeight - 50;
                            if (elapsed > 800 && !atBottom) {
                                window.scrollBy(0, window.innerHeight * 1.0);
                            } else if (atBottom && window.__nebulaSeen.size < 3 &&
                                window.__nebulaPass === 0 && elapsed > 3000) {
                                window.__nebulaPass = 1;
                                window.scrollTo(0, 0);
                            }
                            const uniq = Array.from(window.__nebulaSeen.keys());
                            if (uniq.length === window.__nebulaLast) {
                                window.__nebulaStable++;
                            } else {
                                window.__nebulaLast = uniq.length;
                                window.__nebulaStable = 0;
                            }
                            if (uniq.length >= 3 && window.__nebulaStable >= 3 &&
                                elapsed > 2500) return uniq;
                            if (uniq.length >= 1 && elapsed > 9000) return uniq;
                            if (elapsed > 11000) return uniq;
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
                        if (list != null) resolve(list)
                    }
                }
                loadUrl(chapterUrl)
            }
        } catch (_: WebViewTimeoutException) {
            throw IOException("Panel chapter Luvyaa tidak termuat, coba buka chapter ini di WebView")
        }
        val cleaned = selectPanelGroup(cleanCandidates(webUrls, null), trusted = false)
        if (cleaned.isEmpty()) {
            throw IOException("Panel chapter Luvyaa tidak termuat, coba buka chapter ini di WebView")
        }
        return cleaned.toPages(chapterUrl)
    }

    private val rscHeaders: Headers
        get() = headers.newBuilder().set("RSC", "1").build()

    private fun looksImageUrl(value: String): Boolean {
        val low = value.lowercase()
        return "/uploads/" in low || "/storage/" in low || "/_next/image" in low ||
            IMAGE_EXT.containsMatchIn(low.substringBefore('?'))
    }

    /** Objek payload Next.js yang memuat daftar panel chapter. */
    private fun isChapterPayload(element: JsonElement): Boolean {
        if (element !is JsonObject) return false
        // Jangan collectImageUrls rekursif di predicate: extractNextJs
        // memanggilnya untuk tiap objek payload, bisa sangat lambat.
        // v1.6.19 payload kosong di HP: array panel mungkin bukan di key
        // images/pages/panels, jadi array string URL gambar >=5 di key
        // apa pun (img/content/data/dll) juga diterima; koherensi folder
        // tetap disaring di collectImageUrls.
        fun hasImages(obj: JsonObject): Boolean = obj.entries.any { (key, value) ->
            value is JsonArray && value.size >= 2 && (
                key.lowercase() in IMAGE_KEYS ||
                    value.take(20).count { item ->
                        (item as? JsonPrimitive)?.takeIf { it.isString }
                            ?.content?.let { looksImageUrl(it) } == true
                    } >= 5
                )
        }
        return hasImages(element) ||
            (element["chapter"] as? JsonObject)?.let { hasImages(it) } == true
    }

    /**
     * Ambil array panel dari payload, bukan semua string URL gambar di
     * objek yang sama. Objek chapter di payload Next.js juga memuat
     * cover, rekomendasi, dan gambar komentar/diskusi; mengumpulkannya
     * semua (v1.6.18) membuat foto random tampil sebagai halaman reader.
     * Array di key panel tepercaya dipakai apa adanya; array di key lain
     * hanya diterima kalau grup sefoldernya koheren mayoritas.
     */
    private fun collectImageUrls(element: JsonElement): List<String> {
        val arrays = mutableListOf<Pair<List<String>, Boolean>>()
        fun urlsOf(array: JsonArray): List<String> = array.flatMap { item ->
            when (item) {
                is JsonPrimitive -> if (item.isString) listOf(item.content) else emptyList()
                is JsonObject -> item.entries.mapNotNull { (_, value) ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.takeIf { looksImageUrl(it) }
                }
                else -> emptyList()
            }
        }
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> node.entries.forEach { (key, value) ->
                    if (value is JsonArray) {
                        val urls = urlsOf(value)
                        val trusted = key.lowercase() in IMAGE_KEYS
                        if (trusted || urls.count { looksImageUrl(it) } >= 3) {
                            arrays += urls to trusted
                        }
                        value.forEach(::walk)
                    } else {
                        walk(value)
                    }
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(element)
        return arrays.mapNotNull { (urls, trusted) ->
            val cleaned = cleanCandidates(urls, null)
            if (cleaned.isEmpty()) {
                null
            } else if (trusted) {
                selectPanelGroup(cleaned, trusted = true)
            } else {
                val group = selectPanelGroup(cleaned, trusted = false)
                group.takeIf { it.size >= 5 && it.size * 2 >= cleaned.size }
            }
        }.maxByOrNull { it.size }.orEmpty()
    }

    /**
     * Panel satu chapter tinggal di folder yang sama; foto komentar,
     * cover rekomendasi, dan banner tersebar di folder/host lain.
     * Ambil grup sefolder terbesar kalau koheren (>=3 dan mayoritas,
     * atau >=3 untuk sumber tak tepercaya). Sumber tepercaya (array
     * panel payload) yang tidak koheren tetap dikembalikan apa adanya.
     */
    private fun selectPanelGroup(urls: List<String>, trusted: Boolean): List<String> {
        if (urls.isEmpty()) return urls
        val groups = urls.groupBy { panelFolder(it) }
        val largest = groups.values.maxByOrNull { it.size }.orEmpty()
        return when {
            largest.size >= 3 && largest.size * 2 >= urls.size -> largest
            !trusted && largest.size >= 3 -> largest
            trusted -> urls
            urls.size < 3 -> urls
            else -> largest
        }
    }

    /** URL asli di balik image optimizer /_next/image?url=<encoded>. */
    private fun effectiveImageUrl(url: String): String =
        if ("/_next/image" in url) {
            url.substringAfter("url=", "").substringBefore('&')
                .let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                .ifEmpty { url }
        } else {
            url
        }

    /** Folder induk URL panel; URL optimizer dibongkar dulu untuk grouping. */
    private fun panelFolder(url: String): String {
        val effective = effectiveImageUrl(url)
        return effective.substringBefore('?').substringBeforeLast('/', effective)
    }

    private fun cleanCandidates(raw: List<String>, ogImage: String?): List<String> =
        raw.mapNotNull { normalizeImageUrl(it) }
            .filter { u ->
                u != ogImage &&
                    !u.contains("logo", true) && !u.contains("avatar", true) &&
                    !u.contains("icon", true) && !u.contains("/api/og", true) &&
                    !u.contains("og-image", true) && !u.contains("og_image", true) &&
                    !u.contains("/_next/static/", true) &&
                    // Gambar non-panel yang terbukti ikut terkumpul v1.6.18.
                    !u.contains("comment", true) && !u.contains("komentar", true) &&
                    !u.contains("banner", true) && !u.contains("promo", true) &&
                    !u.contains("recommend", true) && !u.contains("related", true) &&
                    !u.contains("sponsor", true) && !u.contains("profile", true) &&
                    !u.contains("wallpaper", true) && !u.contains("diskusi", true)
            }
            // Varian ukuran panel yang sama tidak boleh dobel: kunci dedupe
            // URL efektif (optimizer dibongkar), tanpa query.
            .distinctBy { effectiveImageUrl(it).substringBefore('?') }

    private fun List<String>.toPages(chapterUrl: String): List<Page> {
        // Urutan koleksi (payload/WebView scroll) bisa acak; kalau nama
        // file panel bernomor urut berurutan (001, 002, ...), urutkan
        // menaik supaya halaman tidak loncat. Nama hash acak tidak
        // disentuh: hanya diurutkan kalau nomornya membentuk rangkaian
        // hampir berurutan sejumlah halaman.
        val numbered = map { url ->
            val name = effectiveImageUrl(url).substringBefore('?')
                .substringAfterLast('/').substringBeforeLast('.')
            url to PAGE_NUMBER.find(name)?.groupValues?.get(1)?.toIntOrNull()
        }
        val numbers = numbered.mapNotNull { it.second }
        val ordered = if (
            size >= 3 && numbers.size == size &&
            numbers.distinct().size == size &&
            (numbers.max() - numbers.min()) <= size + 2
        ) {
            numbered.sortedBy { it.second }.map { it.first }
        } else {
            this
        }
        return ordered.mapIndexed { i, u -> Page(i, url = chapterUrl, imageUrl = u) }
    }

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
        // v1.6.20 panel tampil kepotong-potong strip vertikal dan loading
        // lama di HP: panel asli terlalu besar/tinggi buat decoder reader.
        // Kecilkan lewat optimizer ke lebar layar HP (800, q75) — jauh
        // lebih ringan diunduh dan didecode utuh, tetap tajam di HP.
        if ("/_next/image" in u) return optimizerUrl(u)
        val path = u.substringBefore('?')
        val isImage = IMAGE_EXT.containsMatchIn(path) ||
            "/uploads/" in path || "/storage/" in path ||
            "panel" in path || "/image" in path
        if (!isImage) return null
        // Panel se-host yang masih URL origin mentah dibungkus optimizer
        // juga, supaya ukuran/tingginya sama ringannya. Panel CDN host
        // lain dibiarkan apa adanya (optimizer bisa menolak host asing).
        if (u.startsWith(baseUrl) && ("/uploads/" in path || "/storage/" in path)) {
            val rel = u.removePrefix(baseUrl)
            val encoded = java.net.URLEncoder.encode(rel, "UTF-8")
            return "$baseUrl/_next/image?url=$encoded&w=800&q=75"
        }
        return u
    }

    /** Paksa lebar/kualitas optimizer ke ukuran layar HP. */
    private fun optimizerUrl(u: String): String {
        var out = u.replace(Regex("""([?&]w=)\d+"""), "$1" + "800")
        if ("w=" !in out) out += (if ("?" in out) "&" else "?") + "w=800"
        out = out.replace(Regex("""([?&]q=)\d+"""), "$1" + "75")
        if ("q=" !in out) out += "&q=75"
        return out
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
        // Key array panel saja. "image"/"img"/"content" terlalu umum:
        // objek rekomendasi/komentar juga memakainya.
        private val IMAGE_KEYS = setOf(
            "images", "pages", "pageimages", "panels",
            "imagelist", "imglist", "chapterimages", "chapterpages", "pagelist",
        )
        private val IMAGE_EXT = Regex("""\.(?:jpe?g|png|webp|avif)$""", RegexOption.IGNORE_CASE)
        // Nomor urut terakhir di nama file panel (001, page-2, 12, ...).
        private val PAGE_NUMBER = Regex("""(\d+)(?!.*\d)""")
    }
}
