@file:Suppress("ktlint:standard:package-name")

package eu.kanade.tachiyomi.extension.id.Luvyaa

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Base64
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
import keiyoushi.utils.applicationContext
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
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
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
        addInterceptor(descrambleInterceptor)
    }

    private val canvasCacheDir by lazy {
        File(applicationContext.cacheDir, "luvyaa_canvas").apply { mkdirs() }
    }

    /**
     * Panel Luvyaa adalah gambar yang potongan vertikalnya diacak di file
     * asli; situs merakitnya lagi di DOM (background-position/clip-path/
     * canvas). URL halaman dari WebView membawa mapping potongan di
     * fragment (#nebula-slices=...), interceptor ini menyusun ulang
     * bitmapnya. Halaman canvas disajikan dari file cache hasil ekspor
     * WebView. Request lain diteruskan apa adanya.
     */
    private val descrambleInterceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        if (url.pathSegments.firstOrNull() == CANVAS_SEGMENT) {
            val file = File(canvasCacheDir, url.pathSegments.getOrNull(1) ?: "")
            if (!file.exists()) {
                throw IOException("Panel Luvyaa tidak ada di cache, buka ulang chapter")
            }
            return@Interceptor Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(Buffer().write(file.readBytes()).asResponseBody("image/jpeg".toMediaType()))
                .build()
        }
        val fragment = url.fragment
        if (fragment == null || !fragment.startsWith(SLICES_PREFIX)) {
            return@Interceptor chain.proceed(request)
        }
        val cleanRequest = request.newBuilder().url(url.newBuilder().fragment(null).build()).build()
        val response = chain.proceed(cleanRequest)
        if (!response.isSuccessful) return@Interceptor response
        val bytes = response.body.bytes()
        val descrambled = runCatching { descramble(bytes, fragment.removePrefix(SLICES_PREFIX)) }
            .getOrNull()
        if (descrambled == null) {
            return@Interceptor response.newBuilder()
                .body(Buffer().write(bytes).asResponseBody(response.body.contentType()))
                .build()
        }
        response.newBuilder()
            .body(Buffer().write(descrambled).asResponseBody("image/jpeg".toMediaType()))
            .build()
    }

    /** Susun ulang potongan panel: format aspectPermille;dx,dw,sx,sw,sy,sh;... (permille). */
    private fun descramble(bytes: ByteArray, spec: String): ByteArray? {
        val fields = spec.split(';')
        val aspect = fields.firstOrNull()?.toIntOrNull() ?: return null
        val rects = fields.drop(1).mapNotNull { part ->
            val v = part.split(',').mapNotNull { it.toIntOrNull() }
            if (v.size == 6) v else null
        }
        if (rects.size < 3 || aspect <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 720) sample *= 2
        val src = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        ) ?: return null
        val outW = src.width
        val outH = (outW.toLong() * aspect / 1000).toInt().coerceIn(1, 30000)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565)
        val canvas = Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (v in rects) {
            val srcRect = Rect(
                (v[2].toLong() * src.width / 1000).toInt().coerceIn(0, src.width - 1),
                (v[4].toLong() * src.height / 1000).toInt().coerceIn(0, src.height - 1),
                ((v[2] + v[3]).toLong() * src.width / 1000).toInt().coerceIn(1, src.width),
                ((v[4] + v[5]).toLong() * src.height / 1000).toInt().coerceIn(1, src.height),
            )
            val dstRect = RectF(
                v[0].toFloat() * outW / 1000f,
                0f,
                (v[0] + v[1]).toFloat() * outW / 1000f,
                outH.toFloat(),
            )
            if (srcRect.width() > 0 && srcRect.height() > 0) {
                canvas.drawBitmap(src, srcRect, dstRect, paint)
            }
        }
        val buffer = Buffer()
        out.compress(Bitmap.CompressFormat.JPEG, 88, buffer.outputStream())
        src.recycle()
        out.recycle()
        return buffer.readByteArray()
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
        // Panel asli teracak potongannya; cuma DOM WebView yang tahu cara
        // merakitnya lagi, jadi WebView jalan duluan. Payload/HTML di bawah
        // cuma cadangan kalau WebView gagal (hasilnya bisa tetap teracak).
        val webPages = runCatching { webViewPages(chapterUrl) }.getOrNull()
        if (!webPages.isNullOrEmpty()) return webPages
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

        throw IOException("Panel chapter Luvyaa tidak termuat, coba buka chapter ini di WebView")
    }

    /**
     * Render halaman baca di WebView dan ambil panel yang sudah terakit
     * situs: mapping potongan (slice:), ekspor canvas (canvas:), atau
     * URL img biasa (img:) sebagai cadangan terakhir.
     */
    private suspend fun webViewPages(chapterUrl: String): List<Page> {
        val results = try {
            runWebView<List<String>>(timeout = 20.seconds) {
                userAgent = headers["User-Agent"] ?: ""
                poll(300.milliseconds) {
                    evaluateJs(
                        """
(() => {
    if (!window.__nebulaStart) {
        window.__nebulaStart = Date.now();
        window.__nebulaSeen = new Map();
        window.__nebulaSlices = new Map();
        window.__nebulaNat = {};
        window.__nebulaLastKey = '';
        window.__nebulaStable = 0;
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
        /\.(jpe?g|png|webp|avif)/.test(low.split('?')[0]);
    const absUrl = (src) => {
        try { return new URL(src, location.href).href; }
        catch (e) { return null; }
    };
    const addNormal = (src) => {
        const abs = absUrl(src);
        if (!abs || !abs.startsWith('http')) return;
        const low = abs.toLowerCase();
        if (badWord.some(k => low.includes(k))) return;
        if (!window.__nebulaSeen.has(abs)) window.__nebulaSeen.set(abs, true);
    };
    const natural = (url) => {
        if (!window.__nebulaNat[url]) {
            window.__nebulaNat[url] = { w: 0, h: 0 };
            const im = new Image();
            im.onload = () => {
                window.__nebulaNat[url] = { w: im.naturalWidth, h: im.naturalHeight };
            };
            im.src = url;
        }
        return window.__nebulaNat[url];
    };
    // Panel Luvyaa dirakit situs dari potongan vertikal gambar yang
    // urutannya diacak di file aslinya (strip acak di reader v1.6.20/21).
    // Di DOM potongan itu tampil utuh lewat background-position /
    // clip-path / wrapper overflow-hidden, jadi mapping potongannya
    // diambil dari DOM yang sudah terakit benar.
    const addSlice = (url, dx, dy, dw, dh, sx, sw, sy, sh) => {
        if (!url || dw < 15 || dh < 120) return;
        if (!(sw > 0.01 && sw < 0.92)) return;
        if (!(sx > -0.02 && sx < 1 && sy > -0.02 && sy < 1)) return;
        if (!(sh > 0.01 && sh <= 1.02)) return;
        const key = url + '|' + Math.round(dy / 40) + '|' + Math.round(dh / 40);
        if (!window.__nebulaSlices.has(key)) {
            window.__nebulaSlices.set(key, { url: url, dy: dy, dh: dh, parts: new Map() });
        }
        const group = window.__nebulaSlices.get(key);
        group.parts.set(Math.round(dx / 4), {
            dx: dx, dw: dw,
            sx: Math.max(0, sx), sw: Math.min(1, sw),
            sy: Math.max(0, sy), sh: Math.min(1, sh)
        });
    };
    const parseLen = (tok, basis) => {
        if (!tok) return null;
        tok = tok.trim();
        if (tok.endsWith('px')) return parseFloat(tok);
        if (tok.endsWith('%')) return basis * parseFloat(tok) / 100;
        const n = parseFloat(tok);
        return isNaN(n) ? null : n;
    };
    document.querySelectorAll('div,span,figure,section,a').forEach(el => {
        if (el.closest(badBox)) return;
        const cs = getComputedStyle(el);
        const bg = cs.backgroundImage || '';
        const m = bg.match(/url\(["']?([^"')]+)["']?\)/);
        if (!m) return;
        const url = absUrl(m[1]);
        if (!url || !looksImage(url.toLowerCase())) return;
        const r = el.getBoundingClientRect();
        if (r.width < 15 || r.height < 120) return;
        if (r.width > window.innerWidth * 1.05) return;
        const nat = natural(url);
        let bgW = null, bgH = null;
        const size = (cs.backgroundSize || '').trim().split(/\s+/);
        if (size[0] === 'cover' || size[0] === 'contain') {
            if (!nat.w) return;
            const scale = size[0] === 'cover'
                ? Math.max(r.width / nat.w, r.height / nat.h)
                : Math.min(r.width / nat.w, r.height / nat.h);
            bgW = nat.w * scale; bgH = nat.h * scale;
        } else {
            bgW = parseLen(size[0], r.width);
            bgH = size.length > 1 ? parseLen(size[1], r.height) : null;
            if (bgW && !bgH && nat.w) bgH = bgW * nat.h / nat.w;
            if (!bgW && bgH && nat.w) bgW = bgH * nat.w / nat.h;
            if (!bgW && nat.w) { bgW = nat.w; bgH = nat.h; }
        }
        if (!bgW || !bgH) return;
        const pos = (cs.backgroundPosition || '0px 0px').trim().split(/\s+/);
        const posTok = (tok, basis, bgBasis) => {
            if (!tok) return 0;
            if (tok.endsWith('%')) return (basis - bgBasis) * parseFloat(tok) / 100;
            if (tok === 'left' || tok === 'top') return 0;
            if (tok === 'center') return (basis - bgBasis) / 2;
            if (tok === 'right' || tok === 'bottom') return basis - bgBasis;
            return parseFloat(tok) || 0;
        };
        const offX = posTok(pos[0], r.width, bgW);
        const offY = posTok(pos.length > 1 ? pos[1] : '0px', r.height, bgH);
        addSlice(url, r.left + window.scrollX, r.top + window.scrollY,
            r.width, r.height, -offX / bgW, r.width / bgW, -offY / bgH, r.height / bgH);
    });
    document.querySelectorAll('img').forEach(img => {
        if (img.closest(badBox)) return;
        const src = img.getAttribute('data-src') || img.currentSrc || img.src;
        const url = src ? absUrl(src) : null;
        if (!url || !looksImage(url.toLowerCase())) return;
        const r = img.getBoundingClientRect();
        if (r.height < 120) return;
        const cs = getComputedStyle(img);
        const clip = (cs.clipPath || '').match(/inset\(([^)]+)\)/);
        if (clip && r.width >= 15) {
            const vals = clip[1].trim().split(/\s+/).map(v => parseFloat(v) || 0);
            const top = vals[0] || 0;
            const right = vals.length > 1 ? vals[1] : top;
            const bottom = vals.length > 2 ? vals[2] : top;
            const left = vals.length > 3 ? vals[3] : right;
            addSlice(url, r.left + window.scrollX, r.top + window.scrollY,
                r.width * (100 - left - right) / 100, r.height,
                left / 100, (100 - left - right) / 100,
                top / 100, (100 - top - bottom) / 100);
            return;
        }
        const parent = img.parentElement;
        if (parent && r.width > window.innerWidth * 0.5) {
            const pr = parent.getBoundingClientRect();
            const pcs = getComputedStyle(parent);
            if ((pcs.overflow === 'hidden' || pcs.overflowX === 'hidden') &&
                pr.width >= 15 && pr.width < r.width * 0.92 && pr.height >= 120) {
                addSlice(url, pr.left + window.scrollX, pr.top + window.scrollY,
                    pr.width, pr.height,
                    (pr.left - r.left) / r.width, pr.width / r.width,
                    (pr.top - r.top) / r.height, pr.height / r.height);
                return;
            }
        }
        const wide = r.width >= window.innerWidth * 0.45;
        const bigNatural = img.naturalWidth >= 600;
        if ((wide || bigNatural) && !(img.naturalWidth > 0 && img.naturalWidth < 250)) {
            addNormal(src);
        }
    });
    const canvases = [];
    document.querySelectorAll('canvas').forEach(cv => {
        if (cv.closest(badBox)) return;
        const r = cv.getBoundingClientRect();
        if (r.width >= window.innerWidth * 0.45 && r.height >= 200 && cv.width > 0) {
            canvases.push({ el: cv, dy: r.top + window.scrollY, w: r.width, h: r.height });
        }
    });
    canvases.sort((a, b) => a.dy - b.dy);
    const slicePanels = [];
    window.__nebulaSlices.forEach(group => {
        const parts = Array.from(group.parts.values()).sort((a, b) => a.dx - b.dx);
        if (parts.length < 3) return;
        const minX = Math.min.apply(null, parts.map(p => p.dx));
        const maxX = Math.max.apply(null, parts.map(p => p.dx + p.dw));
        const panelW = maxX - minX;
        if (panelW < window.innerWidth * 0.4) return;
        const cover = parts.reduce((s, p) => s + p.dw, 0) / panelW;
        if (cover < 0.85 || cover > 1.15) return;
        const pm = (v) => Math.round(v * 1000);
        const rects = parts.map(p => [
            pm((p.dx - minX) / panelW), pm(p.dw / panelW),
            pm(p.sx), pm(p.sw), pm(p.sy), pm(p.sh)
        ].join(',')).join(';');
        slicePanels.push({
            dy: group.dy,
            value: 'slice:' + group.url + '#nebula-slices=' +
                pm(group.dh / panelW) + ';' + rects
        });
    });
    slicePanels.sort((a, b) => a.dy - b.dy);
    if (elapsed > 5000 && slicePanels.length === 0 && canvases.length === 0) {
        try {
            performance.getEntriesByType('resource').forEach(e => {
                if (looksImage(e.name.toLowerCase())) addNormal(e.name);
            });
        } catch (e) {}
    }
    const atBottom = window.innerHeight + window.scrollY >=
        document.body.scrollHeight - 50;
    if (elapsed > 600 && !atBottom) {
        window.scrollBy(0, window.innerHeight * 1.6);
    }
    const stateKey = slicePanels.length + '/' + canvases.length + '/' +
        window.__nebulaSeen.size + '/' +
        Array.from(window.__nebulaSlices.values())
            .reduce((s, g) => s + g.parts.size, 0);
    if (stateKey === window.__nebulaLastKey) {
        window.__nebulaStable++;
    } else {
        window.__nebulaLastKey = stateKey;
        window.__nebulaStable = 0;
    }
    const settled = window.__nebulaStable >= 3 && (atBottom || elapsed > 6000);
    if (slicePanels.length >= 1 && settled && elapsed > 2500) {
        return slicePanels.map(p => p.value);
    }
    if (canvases.length >= 1 && settled && elapsed > 4000) {
        const out = [];
        for (const c of canvases) {
            try { out.push('canvas:' + c.el.toDataURL('image/jpeg', 0.85)); }
            catch (e) {}
        }
        if (out.length) return out;
    }
    const normal = Array.from(window.__nebulaSeen.keys());
    if (normal.length >= 1 && elapsed > 9000) {
        return normal.map(u => 'img:' + u);
    }
    if (elapsed > 14000) {
        if (slicePanels.length) return slicePanels.map(p => p.value);
        if (normal.length) return normal.map(u => 'img:' + u);
        return [];
    }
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
            return emptyList()
        }
        val slices = results.filter { it.startsWith("slice:") }
        if (slices.isNotEmpty()) {
            return slices.mapIndexedNotNull { index, entry ->
                val raw = entry.removePrefix("slice:")
                val urlPart = raw.substringBefore('#')
                val fragment = raw.substringAfter('#', "")
                val normalized = normalizeImageUrl(urlPart)
                    ?: urlPart.takeIf { it.startsWith("http") }
                    ?: return@mapIndexedNotNull null
                Page(index, url = chapterUrl, imageUrl = "$normalized#$fragment")
            }
        }
        val canvases = results.filter { it.startsWith("canvas:data:image") }
        if (canvases.isNotEmpty()) {
            canvasCacheDir.listFiles()?.forEach { it.delete() }
            return canvases.mapIndexedNotNull { index, entry ->
                val base64 = entry.substringAfter("base64,", "")
                if (base64.isEmpty()) return@mapIndexedNotNull null
                val name = "panel_${System.currentTimeMillis()}_$index.jpg"
                runCatching {
                    File(canvasCacheDir, name).writeBytes(Base64.decode(base64, Base64.DEFAULT))
                }.getOrNull() ?: return@mapIndexedNotNull null
                Page(index, url = chapterUrl, imageUrl = "$baseUrl/$CANVAS_SEGMENT/$name")
            }
        }
        val normal = results.filter { it.startsWith("img:") }.map { it.removePrefix("img:") }
        val cleaned = selectPanelGroup(cleanCandidates(normal, null), trusted = false)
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
        private const val CANVAS_SEGMENT = "nebula-canvas-page"
        private const val SLICES_PREFIX = "nebula-slices="
    }
}
