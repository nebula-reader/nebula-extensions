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

    /** Susun ulang potongan panel: format aspectPermille;dx,dy,dw,dh,sx,sy,sw,sh;... (permille). */
    private fun descramble(bytes: ByteArray, spec: String): ByteArray? {
        val fields = spec.split(';')
        val aspect = fields.firstOrNull()?.toIntOrNull() ?: return null
        val rects = fields.drop(1).mapNotNull { part ->
            val v = part.split(',').mapNotNull { it.toIntOrNull() }
            when (v.size) {
                // dx,dw,sx,sw,sy,sh (v1.6.22)
                6 -> listOf(v[0], 0, v[1], 1000, v[2], v[4], v[3], v[5])
                // dx,dy,dw,dh,sx,sy,sw,sh (v1.6.23)
                8 -> v
                else -> null
            }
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
                (v[4].toLong() * src.width / 1000).toInt().coerceIn(0, src.width - 1),
                (v[5].toLong() * src.height / 1000).toInt().coerceIn(0, src.height - 1),
                ((v[4] + v[6]).toLong() * src.width / 1000).toInt().coerceIn(1, src.width),
                ((v[5] + v[7]).toLong() * src.height / 1000).toInt().coerceIn(1, src.height),
            )
            val dstRect = RectF(
                v[0].toFloat() * outW / 1000f,
                v[1].toFloat() * outH / 1000f,
                (v[0] + v[2]).toFloat() * outW / 1000f,
                (v[1] + v[3]).toFloat() * outH / 1000f,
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
        // v1.6.26: 0 panel itu intermiten (panel keburu kelewat scroll /
        // dibuang virtualisasi sebelum capture selesai, atau halaman
        // lambat termuat). Coba lagi otomatis sampai 3x dengan WebView
        // segar dan strategi scroll/capture yang makin sabar, daripada
        // langsung error ke user. Panel >=1 langsung diterima.
        var webPages: List<Page>? = null
        var lastError: IOException? = null
        for (attempt in 1..3) {
            try {
                val pages = webViewPages(chapterUrl, attempt)
                if (pages.isNotEmpty()) {
                    webPages = pages
                    break
                }
                // Kosong tanpa mekanisme teracak: fallback payload di
                // bawah lebih berguna daripada retry WebView yang sama.
                break
            } catch (e: IOException) {
                // Panel terdeteksi teracak tapi belum terkumpul:
                // jangan jatuh ke payload mentah yang strip-nya acak.
                lastError = e
            } catch (_: Exception) {
                break
            }
        }
        if (!webPages.isNullOrEmpty()) return webPages
        if (lastError != null) throw lastError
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
     *
     * v1.6.25: JS resolve parsial jauh lebih awal (deadline keras 18 detik,
     * bukan 65) supaya panel pertama tampil <~20 detik di HP; timeout
     * WebView 25 detik cuma pengaman kalau JS-nya sendiri macet.
     *
     * v1.6.26: attempt 2-3 = retry otomatis saat attempt sebelumnya
     * 0 panel; scroll lebih lambat, scan lebih rapat, capture lebih
     * sabar. Deadline JS dihitung dari halaman termuat, bukan dari
     * poll pertama, dan 0 panel gagal lebih awal supaya retry cepat
     * mulai. Resolve parsial juga jauh lebih awal (>=3 panel stabil
     * ~5 detik) supaya loading tidak terasa lama.
     */
    private suspend fun webViewPages(chapterUrl: String, attempt: Int): List<Page> {
        val results = try {
            runWebView<List<String>>(timeout = if (attempt == 1) 28.seconds else 32.seconds) {
                userAgent = headers["User-Agent"] ?: ""
                poll(250.milliseconds) {
                    evaluateJs(
                        """
                        (() => {
                            const ATTEMPT = $attempt;
                            if (!window.__nebula) {
                                window.__nebula = {
                                    start: Date.now(),
                                    slices: new Map(),
                                    canvases: new Map(),
                                    normal: new Map(),
                                    captures: new Map(),
                                    capturing: new Set(),
                                    captureFailed: 0,
                                    captureRetry: new Map(),
                                    dataCache: new Map(),
                                    nat: {},
                                    expected: 0,
                                    expectedAt: -10000,
                                    container: null,
                                    mechanism: false,
                                    tainted: false,
                                    lastKey: '',
                                    stableSince: Date.now(),
                                    lastCount: -1,
                                    countSince: Date.now(),
                                    lastScan: -1000,
                                    lastHeight: 0,
                                    heightSince: Date.now(),
                                    bottomSince: 0,
                                    loadedAt: 0,
                                    lastScroll: 0
                                };
                            }
                            const S = window.__nebula;
                            const elapsed = Date.now() - S.start;
                            // Deadline dihitung dari halaman benar-benar
                            // termuat: di koneksi lambat poll pertama bisa
                            // jalan jauh sebelum DOM reader ada, dan
                            // deadline lama habis sebelum panel sempat
                            // terkumpul (0/0). Cap absolut tetap ada.
                            if (!S.loadedAt && document.body &&
                                (document.readyState === 'interactive' ||
                                    document.readyState === 'complete') &&
                                Math.max(document.body.scrollHeight,
                                    document.documentElement.scrollHeight) >
                                    window.innerHeight * 1.2) {
                                S.loadedAt = Date.now();
                            }
                            const loadElapsed = S.loadedAt
                                ? Date.now() - S.loadedAt : 0;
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
                            // Kontainer scroll reader bisa div overflow-auto, bukan window.
                            // v1.6.22 scroll window saja: kalau reader pakai kontainer dalam,
                            // panel di bawah tidak pernah termuat dan resolve cuma sebagian.
                            const findContainer = () => {
                                let best = null;
                                let bestH = 0;
                                document.querySelectorAll('div,main,section').forEach(el => {
                                    if (el.clientHeight < 300) return;
                                    if (el.scrollHeight <= el.clientHeight * 1.5) return;
                                    const cs = getComputedStyle(el);
                                    if (cs.overflowY !== 'auto' && cs.overflowY !== 'scroll') return;
                                    if (el.scrollHeight > bestH) { bestH = el.scrollHeight; best = el; }
                                });
                                return best;
                            };
                            if (!S.container || !document.contains(S.container)) {
                                S.container = findContainer();
                            }
                            const cont = S.container;
                            const vh = cont ? cont.clientHeight : window.innerHeight;
                            const scrollTop = cont ? cont.scrollTop : window.scrollY;
                            const scrollHeight = cont ? cont.scrollHeight
                                : Math.max(document.body.scrollHeight,
                                    document.documentElement.scrollHeight);
                            const contRect = cont ? cont.getBoundingClientRect() : null;
                            const offX = cont ? cont.scrollLeft - contRect.left : window.scrollX;
                            const offY = cont ? cont.scrollTop - contRect.top : window.scrollY;
                            // Perkiraan jumlah panel dari payload Next.js di script halaman,
                            // buat tahu koleksi sudah lengkap sebelum sampai bawah.
                            if (!S.expected && elapsed - S.expectedAt > 4000) {
                                S.expectedAt = elapsed;
                                try {
                                    const found = new Map();
                                    document.querySelectorAll('script').forEach(sc => {
                                        const text = (sc.textContent || '')
                                            .replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                                        const re = /https?:\/\/[^\s"'\\<>]+?\.(?:jpe?g|png|webp|avif)(?:\?[^\s"'\\<>]*)?/gi;
                                        let m;
                                        while ((m = re.exec(text)) !== null) {
                                            const u = m[0];
                                            const low = u.toLowerCase();
                                            if (badWord.some(k => low.includes(k))) continue;
                                            if (!looksImage(low)) continue;
                                            const folder = u.split('?')[0]
                                                .substring(0, u.split('?')[0].lastIndexOf('/'));
                                            if (!found.has(folder)) found.set(folder, new Set());
                                            found.get(folder).add(u.split('?')[0]);
                                        }
                                    });
                                    let best = 0;
                                    found.forEach(set => { if (set.size > best) best = set.size; });
                                    if (best >= 3 && best <= 300) S.expected = best;
                                } catch (e) {}
                            }
                            const natural = (url) => {
                                if (!S.nat[url]) {
                                    S.nat[url] = { w: 0, h: 0 };
                                    const im = new Image();
                                    im.onload = () => {
                                        S.nat[url] = { w: im.naturalWidth, h: im.naturalHeight };
                                    };
                                    im.src = url;
                                }
                                return S.nat[url];
                            };
                            const addNormal = (src, dy, dh) => {
                                const abs = absUrl(src);
                                if (!abs || !abs.startsWith('http')) return;
                                const low = abs.toLowerCase();
                                if (badWord.some(k => low.includes(k))) return;
                                if (!looksImage(low)) return;
                                const old = S.normal.get(abs);
                                if (!old || dy < old.dy) S.normal.set(abs, { dy: dy, dh: dh || 0 });
                            };
                            const addSlice = (url, dx, dy, dw, dh, sx, sy, sw, sh) => {
                                if (!url || dw < 12 || dh < 100) return;
                                if (!(sw > 0.01 && sw < 0.95)) return;
                                if (!(sh > 0.01 && sh <= 1.02)) return;
                                if (!(sx > -0.02 && sx < 1 && sy > -0.02 && sy < 1)) return;
                                S.mechanism = true;
                                const key = url + '|' + Math.round(dy / 100);
                                if (!S.slices.has(key)) {
                                    S.slices.set(key, { url: url, top: dy, bottom: dy + dh, parts: new Map() });
                                }
                                const group = S.slices.get(key);
                                group.top = Math.min(group.top, dy);
                                group.bottom = Math.max(group.bottom, dy + dh);
                                group.parts.set(Math.round(sx * 200), {
                                    dx: dx, dy: dy, dw: dw, dh: dh,
                                    sx: Math.max(0, sx), sy: Math.max(0, sy),
                                    sw: Math.min(1, sw), sh: Math.min(1, sh)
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
                            const posOffset = (tok, basis, bgBasis) => {
                                if (!tok) return 0;
                                if (tok.endsWith('%')) return (basis - bgBasis) * parseFloat(tok) / 100;
                                if (tok === 'left' || tok === 'top') return 0;
                                if (tok === 'center') return (basis - bgBasis) / 2;
                                if (tok === 'right' || tok === 'bottom') return basis - bgBasis;
                                return parseFloat(tok) || 0;
                            };
                            // Scan DOM berat (background/img/canvas/root) cukup
                            // ~2x/detik; poll 250ms tetap buat scroll + cek
                            // resolve. Scan tiap poll bikin main thread WebView
                            // di HP low-end keteteran dan capture ikut lambat.
                            const scanDue = elapsed - S.lastScan >= (ATTEMPT > 1 ? 400 : 550);
                            if (scanDue) S.lastScan = elapsed;
                            // Potongan lewat background-image (termasuk ::before/::after).
                            (scanDue ? document.querySelectorAll('div,span,figure,section,a,li') : []).forEach(el => {
                                if (el.closest(badBox)) return;
                                const r = el.getBoundingClientRect();
                                if (r.width < 12 || r.height < 100) return;
                                if (r.width > window.innerWidth * 1.05) return;
                                ['', '::before', '::after'].forEach(pseudo => {
                                    let cs;
                                    try { cs = getComputedStyle(el, pseudo || undefined); }
                                    catch (e) { return; }
                                    if (pseudo && (cs.content === 'none' || cs.content === 'normal')) return;
                                    const bg = cs.backgroundImage || '';
                                    const m = bg.match(/url\(["']?([^"')]+)["']?\)/);
                                    if (!m) return;
                                    if ((cs.backgroundRepeat || '').includes('repeat') &&
                                        cs.backgroundRepeat !== 'no-repeat') return;
                                    const url = absUrl(m[1]);
                                    if (!url || !looksImage(url.toLowerCase())) return;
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
                                    const oX = posOffset(pos[0], r.width, bgW);
                                    const oY = posOffset(pos.length > 1 ? pos[1] : '0px', r.height, bgH);
                                    const sw = r.width / bgW;
                                    const sh = r.height / bgH;
                                    if (sw >= 0.95 && sh >= 0.95) {
                                        if (r.width >= window.innerWidth * 0.45) {
                                            addNormal(url, r.top + offY, r.height);
                                        }
                                        return;
                                    }
                                    addSlice(url, r.left + offX, r.top + offY, r.width, r.height,
                                        -oX / bgW, -oY / bgH, sw, sh);
                                });
                            });
                            // Potongan lewat <img>: strip element (object-fit none + object-position),
                            // clip-path, atau wrapper overflow-hidden di rantai ancestor mana pun.
                            (scanDue ? document.querySelectorAll('img') : []).forEach(img => {
                                if (img.closest(badBox)) return;
                                const dataSrc = img.getAttribute('data-src') ||
                                    img.getAttribute('data-lazy-src');
                                if (dataSrc && !img.src.includes(dataSrc.split('/').pop())) {
                                    img.loading = 'eager';
                                    img.src = dataSrc;
                                } else if (img.loading === 'lazy') {
                                    img.loading = 'eager';
                                }
                                const src = dataSrc || img.currentSrc || img.src;
                                const url = src ? absUrl(src) : null;
                                if (!url || !looksImage(url.toLowerCase())) return;
                                const r = img.getBoundingClientRect();
                                if (r.height < 100 || r.width < 12) return;
                                const natW = img.naturalWidth;
                                const natH = img.naturalHeight;
                                if (!natW || !natH) {
                                    if (r.width >= window.innerWidth * 0.45) {
                                        addNormal(url, r.top + offY, r.height);
                                    }
                                    return;
                                }
                                const cs = getComputedStyle(img);
                                const fit = cs.objectFit || 'fill';
                                let contentW = r.width, contentH = r.height;
                                if (fit === 'contain' || fit === 'scale-down') {
                                    const scale = Math.min(r.width / natW, r.height / natH);
                                    contentW = natW * scale; contentH = natH * scale;
                                } else if (fit === 'cover') {
                                    const scale = Math.max(r.width / natW, r.height / natH);
                                    contentW = natW * scale; contentH = natH * scale;
                                } else if (fit === 'none') {
                                    contentW = natW; contentH = natH;
                                }
                                const oPos = (cs.objectPosition || '50% 50%').trim().split(/\s+/);
                                const contentLeft = r.left + posOffset(oPos[0], r.width, contentW);
                                const contentTop = r.top +
                                    posOffset(oPos.length > 1 ? oPos[1] : '50%', r.height, contentH);
                                // Rect terlihat = irisan rect img, clip-path, dan ancestor overflow.
                                let vis = { left: r.left, top: r.top, right: r.right, bottom: r.bottom };
                                const clipOf = (style, rect) => {
                                    const clip = (style.clipPath || '').match(/inset\(([^)]+)\)/);
                                    if (!clip) return;
                                    const vals = clip[1].trim().split(/\s+/)
                                        .map(v => parseLen(v, rect.width) || 0);
                                    const top = vals[0] || 0;
                                    const right = vals.length > 1 ? vals[1] : top;
                                    const bottom = vals.length > 2 ? vals[2] : top;
                                    const left = vals.length > 3 ? vals[3] : right;
                                    vis.left = Math.max(vis.left, rect.left + left);
                                    vis.top = Math.max(vis.top, rect.top + top);
                                    vis.right = Math.min(vis.right, rect.right - right);
                                    vis.bottom = Math.min(vis.bottom, rect.bottom - bottom);
                                };
                                clipOf(cs, r);
                                let anc = img.parentElement;
                                let depth = 0;
                                while (anc && depth < 8 && anc !== document.body) {
                                    const acs = getComputedStyle(anc);
                                    if (acs.overflow === 'hidden' || acs.overflow === 'clip' ||
                                        acs.overflowX === 'hidden' || acs.overflowX === 'clip' ||
                                        acs.overflowY === 'hidden' || acs.overflowY === 'clip') {
                                        const ar = anc.getBoundingClientRect();
                                        if (acs.overflowX === 'hidden' || acs.overflowX === 'clip' ||
                                            acs.overflow === 'hidden' || acs.overflow === 'clip') {
                                            vis.left = Math.max(vis.left, ar.left);
                                            vis.right = Math.min(vis.right, ar.right);
                                        }
                                        if (acs.overflowY === 'hidden' || acs.overflowY === 'clip' ||
                                            acs.overflow === 'hidden' || acs.overflow === 'clip') {
                                            vis.top = Math.max(vis.top, ar.top);
                                            vis.bottom = Math.min(vis.bottom, ar.bottom);
                                        }
                                    }
                                    clipOf(acs, anc.getBoundingClientRect());
                                    anc = anc.parentElement;
                                    depth++;
                                }
                                const visW = vis.right - vis.left;
                                const visH = vis.bottom - vis.top;
                                if (visW < 12 || visH < 100) return;
                                if (visW < contentW * 0.95 || visH < contentH * 0.95) {
                                    addSlice(url, vis.left + offX, vis.top + offY, visW, visH,
                                        (vis.left - contentLeft) / contentW,
                                        (vis.top - contentTop) / contentH,
                                        visW / contentW, visH / contentH);
                                    return;
                                }
                                if (visW >= window.innerWidth * 0.45 && natW >= 250) {
                                    addNormal(url, vis.top + offY, visH);
                                }
                            });
                            // Panel canvas: utuh per panel atau strip canvas berdampingan.
                            // Diekspor segera dan disimpan, supaya panel yang dibuang
                            // virtualisasi DOM tidak hilang dari koleksi.
                            const canvasGroups = new Map();
                            (scanDue ? document.querySelectorAll('canvas') : []).forEach(cv => {
                                if (cv.closest(badBox)) return;
                                const r = cv.getBoundingClientRect();
                                if (r.width < 12 || r.height < 150 || !cv.width || !cv.height) return;
                                const dy = r.top + offY;
                                const key = Math.round(dy / 100);
                                if (!canvasGroups.has(key)) canvasGroups.set(key, []);
                                canvasGroups.get(key).push({ el: cv, dx: r.left + offX, dy: dy, w: r.width, h: r.height });
                            });
                            canvasGroups.forEach((strips, key) => {
                                strips.sort((a, b) => a.dx - b.dx);
                                const totalW = strips.reduce((s, c) => s + c.w, 0);
                                if (totalW < window.innerWidth * 0.45) return;
                                S.mechanism = true;
                                const dy = Math.min.apply(null, strips.map(c => c.dy));
                                const dh = Math.max.apply(null, strips.map(c => c.dy + c.h)) - dy;
                                const sig = strips.map(c => c.el.width + 'x' + c.el.height).join('/');
                                const old = S.canvases.get(key);
                                if (old && old.sig === sig && old.data) return;
                                try {
                                    let data;
                                    if (strips.length === 1) {
                                        data = strips[0].el.toDataURL('image/jpeg', 0.85);
                                    } else {
                                        const outW = Math.min(1200, Math.round(totalW * 2));
                                        const scale = outW / totalW;
                                        const out = document.createElement('canvas');
                                        out.width = outW;
                                        out.height = Math.max(1, Math.round(dh * scale));
                                        const ctx = out.getContext('2d');
                                        ctx.fillStyle = '#fff';
                                        ctx.fillRect(0, 0, out.width, out.height);
                                        const minX = strips[0].dx;
                                        strips.forEach(c => {
                                            ctx.drawImage(c.el, (c.dx - minX) * scale,
                                                (c.dy - dy) * scale, c.w * scale, c.h * scale);
                                        });
                                        data = out.toDataURL('image/jpeg', 0.85);
                                    }
                                    if (data && data.length > 20000) {
                                        S.canvases.set(key, { dy: dy, dh: dh, sig: sig, data: data });
                                    }
                                } catch (e) {
                                    S.tainted = true;
                                }
                            });

                            // Tangkap hasil render DOM per panel (SVG foreignObject):
                            // browser sendiri yang merakit panel teracak, jadi tidak
                            // perlu menebak mapping potongan/canvas/seed situs.
                            const fetchData = (url) => {
                                if (!S.dataCache.has(url)) {
                                    // Fetch strip tanpa timeout bisa gantung
                                    // selamanya dan mengunci capture panelnya.
                                    const ctrl = typeof AbortController !== 'undefined'
                                        ? new AbortController() : null;
                                    const timer = ctrl
                                        ? setTimeout(() => ctrl.abort(), 6000) : null;
                                    const job = fetch(url, {
                                        credentials: 'include',
                                        signal: ctrl ? ctrl.signal : undefined
                                    })
                                        .then(r => r.ok ? r.blob() : null)
                                        .then(b => b ? new Promise(res => {
                                            const fr = new FileReader();
                                            fr.onload = () => res(fr.result);
                                            fr.onerror = () => res(null);
                                            fr.readAsDataURL(b);
                                        }) : null)
                                        .catch(() => null)
                                        .then(d => {
                                            if (timer) clearTimeout(timer);
                                            // Gagal/timeout jangan di-cache
                                            // selamanya: capture berikutnya
                                            // boleh coba lagi.
                                            if (!d) S.dataCache.delete(url);
                                            return d;
                                        });
                                    S.dataCache.set(url, job);
                                }
                                return S.dataCache.get(url);
                            };
                            const captureRoot = async (root) => {
                                const el = root.el;
                                const r = root.r;
                                const clone = el.cloneNode(true);
                                const orig = [el, ...el.querySelectorAll('*')];
                                const cloned = [clone, ...clone.querySelectorAll('*')];
                                const jobs = [];
                                orig.forEach((o, i) => {
                                    const c = cloned[i];
                                    if (!c || !c.style) return;
                                    try { c.style.cssText = getComputedStyle(o).cssText; } catch (e) {}
                                    c.removeAttribute('id');
                                    if (c.tagName === 'IMG') {
                                        const src = o.getAttribute('data-src') ||
                                            o.getAttribute('data-lazy-src') ||
                                            o.currentSrc || o.src;
                                        c.removeAttribute('srcset');
                                        c.removeAttribute('loading');
                                        if (src && !src.startsWith('data:')) {
                                            jobs.push(fetchData(src).then(d => { if (d) c.src = d; }));
                                        }
                                    }
                                    if (c.tagName === 'CANVAS') {
                                        try {
                                            const im = document.createElement('img');
                                            im.style.cssText = c.style.cssText;
                                            im.src = o.toDataURL('image/jpeg', 0.9);
                                            c.replaceWith(im);
                                        } catch (e) { S.tainted = true; }
                                    }
                                    let bg = '';
                                    try { bg = getComputedStyle(o).backgroundImage || ''; } catch (e) {}
                                    const m = bg.match(/url\(["']?([^"')]+)["']?\)/);
                                    if (m && !m[1].startsWith('data:')) {
                                        const abs = absUrl(m[1]);
                                        if (abs) jobs.push(fetchData(abs).then(d => {
                                            if (d) c.style.backgroundImage = 'url("' + d + '")';
                                        }));
                                    }
                                });
                                clone.querySelectorAll('script,iframe,video,button').forEach(n => n.remove());
                                clone.querySelectorAll('a').forEach(n => n.removeAttribute('href'));
                                await Promise.all(jobs);
                                clone.style.margin = '0';
                                clone.style.left = '0';
                                clone.style.top = '0';
                                clone.style.transform = 'none';
                                clone.style.transition = 'none';
                                clone.style.width = r.width + 'px';
                                clone.style.height = r.height + 'px';
                                clone.style.overflow = 'hidden';
                                const html = new XMLSerializer().serializeToString(clone);
                                const svg = '<svg xmlns="http://www.w3.org/2000/svg" width="' + r.width +
                                    '" height="' + r.height + '"><foreignObject width="100%" height="100%">' +
                                    '<div xmlns="http://www.w3.org/1999/xhtml" style="margin:0;padding:0;width:' +
                                    r.width + 'px;height:' + r.height + 'px;overflow:hidden;background:#fff">' +
                                    html + '</div></foreignObject></svg>';
                                const url = URL.createObjectURL(
                                    new Blob([svg], { type: 'image/svg+xml;charset=utf-8' }));
                                try {
                                    const im = await new Promise((res, rej) => {
                                        const i = new Image();
                                        i.onload = () => res(i);
                                        i.onerror = rej;
                                        i.src = url;
                                    });
                                    const scale = Math.min(1.75, 900 / r.width);
                                    const out = document.createElement('canvas');
                                    out.width = Math.round(r.width * scale);
                                    out.height = Math.round(r.height * scale);
                                    const ctx = out.getContext('2d');
                                    ctx.fillStyle = '#fff';
                                    ctx.fillRect(0, 0, out.width, out.height);
                                    ctx.drawImage(im, 0, 0, out.width, out.height);
                                    return out.toDataURL('image/jpeg', 0.85);
                                } finally {
                                    URL.revokeObjectURL(url);
                                }
                            };
                            const roots = [];
                            (scanDue ? document.querySelectorAll('div,figure,section,article,li') : []).forEach(el => {
                                if (el.closest(badBox)) return;
                                const r = el.getBoundingClientRect();
                                if (r.width < window.innerWidth * 0.75) return;
                                if (r.height < 300 || r.height > 6000) return;
                                if (!el.querySelector('img,canvas')) return;
                                roots.push({ el: el, r: r, top: r.top + offY });
                            });
                            const leafRoots = roots.filter(a => !roots.some(b =>
                                b !== a && a.el.contains(b.el) && b.r.height >= a.r.height * 0.7));
                            // Capture maks 3 barengan, panel paling atas dulu.
                            // Tanpa batas, belasan foreignObject + fetch strip
                            // barengan bikin HP low-end dan jaringan lambat
                            // macet; capture yang gantung juga bikin
                            // S.capturing tidak pernah kosong sehingga resolve
                            // tidak pernah jalan sampai deadline lama.
                            leafRoots.sort((a, b) => a.top - b.top);
                            leafRoots.forEach(root => {
                                if (S.capturing.size >= (ATTEMPT > 1 ? 4 : 3)) return;
                                const key = Math.round(root.top / 50);
                                if (S.captures.has(key) || S.capturing.has(key)) return;
                                if (root.r.top > vh * 2.5) return;
                                // Panel yang capture-nya gagal jangan di-retry
                                // tiap poll (clone + inline style itu mahal):
                                // jeda 4 detik, menyerah setelah 3x gagal dan
                                // biar strategi slice/canvas yang menangani.
                                const retry = S.captureRetry.get(key);
                                if (retry && (retry.n >= (ATTEMPT > 1 ? 5 : 3) ||
                                    Date.now() < retry.at)) return;
                                // Strip diambil fetchData langsung dari
                                // src/data-src, jadi capture tidak harus nunggu
                                // img complete. Tapi panel yang img-nya belum
                                // termuat ditahan dulu selagi masih aman di
                                // layar (layout strip bisa belum final); baru
                                // ditangkap paksa kalau sudah mau lewat layar
                                // (rawan dibuang virtualisasi) atau sudah
                                // >10 detik, daripada panelnya hilang.
                                const imgs = Array.from(root.el.querySelectorAll('img'));
                                const hasSrc = imgs.some(i => i.getAttribute('data-src') ||
                                    i.getAttribute('data-lazy-src') || i.currentSrc || i.src);
                                if (imgs.length && !hasSrc) return;
                                const allComplete = imgs.every(i => i.complete && i.naturalWidth);
                                if (!allComplete && root.r.bottom > vh * 0.8 &&
                                    loadElapsed < 6000) return;
                                S.capturing.add(key);
                                const finish = (d) => {
                                    S.capturing.delete(key);
                                    if (d && d.length > 20000) {
                                        S.captures.set(key, { dy: root.top, dh: root.r.height, data: d });
                                        S.captureRetry.delete(key);
                                    } else {
                                        S.captureFailed++;
                                        const prev = S.captureRetry.get(key);
                                        S.captureRetry.set(key, {
                                            n: (prev ? prev.n : 0) + 1,
                                            at: Date.now() + (ATTEMPT > 1 ? 1200 : 2000)
                                        });
                                    }
                                };
                                Promise.race([
                                    captureRoot(root),
                                    new Promise(res => setTimeout(() => res(null), 7000))
                                ]).then(finish).catch(() => finish(null));
                            });
                            // Rakit panel slice yang valid.
                            const slicePanels = [];
                            S.slices.forEach(group => {
                                const parts = Array.from(group.parts.values())
                                    .sort((a, b) => a.dx - b.dx);
                                if (parts.length < 3) return;
                                const minX = Math.min.apply(null, parts.map(p => p.dx));
                                const maxX = Math.max.apply(null, parts.map(p => p.dx + p.dw));
                                const minY = Math.min.apply(null, parts.map(p => p.dy));
                                const maxY = Math.max.apply(null, parts.map(p => p.dy + p.dh));
                                const panelW = maxX - minX;
                                const panelH = maxY - minY;
                                if (panelW < window.innerWidth * 0.35 || panelH < 100) return;
                                const cover = parts.reduce((s, p) => s + p.dw, 0) / panelW;
                                if (cover < (ATTEMPT > 1 ? 0.7 : 0.8) || cover > 1.2) return;
                                const pm = (v) => Math.round(v * 1000);
                                const rects = parts.map(p => [
                                    pm((p.dx - minX) / panelW), pm((p.dy - minY) / panelH),
                                    pm(p.dw / panelW), pm(p.dh / panelH),
                                    pm(p.sx), pm(p.sy), pm(p.sw), pm(p.sh)
                                ].join(',')).join(';');
                                slicePanels.push({
                                    dy: minY, bottom: maxY, url: group.url, parts: parts.length,
                                    value: 'slice:' + group.url + '#nebula-slices=' +
                                        pm(panelH / panelW) + ';' + rects
                                });
                            });
                            slicePanels.sort((a, b) => a.dy - b.dy);
                            const dedupSlices = [];
                            const seenUrl = new Set();
                            slicePanels.forEach(p => {
                                if (seenUrl.has(p.url)) return;
                                seenUrl.add(p.url);
                                dedupSlices.push(p);
                            });
                            const canvasPanels = Array.from(S.canvases.values())
                                .filter(c => c.data)
                                .sort((a, b) => a.dy - b.dy)
                                .map(c => ({ dy: c.dy, bottom: c.dy + c.dh, value: 'canvas:' + c.data }));
                            const normalPanels = Array.from(S.normal.entries())
                                .sort((a, b) => a[1].dy - b[1].dy)
                                .map(e => ({ dy: e[1].dy, bottom: e[1].dy + e[1].dh, value: 'img:' + e[0] }));
                            const capturePanels = Array.from(S.captures.values())
                                .sort((a, b) => a.dy - b.dy)
                                .map(c => ({ dy: c.dy, bottom: c.dy + c.dh, value: 'canvas:' + c.data }));
                            let panels = dedupSlices;
                            if (canvasPanels.length > panels.length) panels = canvasPanels;
                            if (!S.mechanism && normalPanels.length > panels.length) panels = normalPanels;
                            if (capturePanels.length > 0 && capturePanels.length >= panels.length) {
                                panels = capturePanels;
                            }
                            const count = panels.length;
                            const lastBottom = count
                                ? Math.max.apply(null, panels.map(p => p.bottom)) : 0;
                            const stateKey = count + '/' + S.slices.size + '/' + S.canvases.size + '/' + S.captures.size + '/' + S.capturing.size +
                                '/' + S.normal.size + '/' + scrollHeight;
                            if (stateKey !== S.lastKey) {
                                S.lastKey = stateKey;
                                S.stableSince = Date.now();
                            }
                            if (scrollHeight !== S.lastHeight) {
                                S.lastHeight = scrollHeight;
                                S.heightSince = Date.now();
                            }
                            if (count !== S.lastCount) {
                                S.lastCount = count;
                                S.countSince = Date.now();
                            }
                            const countStableMs = Date.now() - S.countSince;
                            const atBottom = scrollTop + vh >= scrollHeight - 80;
                            if (atBottom) {
                                if (!S.bottomSince) S.bottomSince = Date.now();
                            } else {
                                S.bottomSince = 0;
                            }
                            const bottomMs = S.bottomSince ? Date.now() - S.bottomSince : 0;
                            // v1.6.25: jangan tahan reader sampai koleksi
                            // lengkap (deadline lama 65 detik = muter-muter di
                            // HP). Panel terkumpul adalah awalan chapter yang
                            // urut; tampilkan begitu masuk akal.
                            const complete = count >= 1 && loadElapsed > 1500 &&
                                S.capturing.size === 0 && (
                                    (atBottom && bottomMs > 1200 && countStableMs > 1200) ||
                                    (S.expected >= 5 && count >= S.expected &&
                                        countStableMs > 800 &&
                                        lastBottom >= scrollHeight * 0.8) ||
                                    (scrollHeight <= vh * 1.2 && countStableMs > 1500)
                                );
                            if (complete) return panels.map(p => p.value);
                            // Parsial awal: >=3 panel dan jumlahnya berhenti
                            // nambah sebentar. Kalau perkiraan payload bilang
                            // masih jauh dari lengkap, beri waktu kumpul
                            // sampai 13 detik dulu sebelum menyerah parsial.
                            // Capture yang masih jalan tapi 3 detik tidak
                            // menghasilkan panel tidak boleh menahan resolve.
                            const farFromExpected = S.expected >= 10 &&
                                count < S.expected * 0.6;
                            const partial = countStableMs > 900 &&
                                (S.capturing.size === 0 || countStableMs > 2500) && (
                                    (count >= 3 && loadElapsed > 5000 && !farFromExpected &&
                                        (scrollTop > vh * 1.5 || atBottom)) ||
                                    (count >= 3 && loadElapsed > 9500) ||
                                    (count >= 1 && loadElapsed > 12000)
                                );
                            if (partial) return panels.map(p => p.value);
                            // 0 panel + mekanisme teracak: gagal lebih
                            // awal supaya retry Kotlin cepat mulai,
                            // jangan tunggu deadline penuh.
                            if (count === 0 && S.capturing.size === 0 &&
                                (S.mechanism || S.tainted || S.captureFailed > 0) &&
                                ((atBottom && bottomMs > 2000 && loadElapsed > 6000) ||
                                    loadElapsed > 11000)) {
                                return ['incomplete:0/' + S.expected];
                            }
                            // Deadline keras 18 detik: hasil apa pun yang ada
                            // (>=1 panel dari strategi terpilih) dikembalikan,
                            // tidak dibuang. Nol panel + mekanisme teracak
                            // terdeteksi = error jelas, bukan payload mentah
                            // strip acak. Nol + tanpa mekanisme = [] supaya
                            // fallback payload/HTML di Kotlin tetap jalan.
                            if (loadElapsed > 16000 || elapsed > 24000) {
                                if (count >= 1) return panels.map(p => p.value);
                                if (S.mechanism || S.tainted || S.captureFailed > 0) {
                                    return ['incomplete:' + count + '/' + S.expected];
                                }
                                return [];
                            }
                            // Scroll di kontainer yang benar, lebih cepat dari
                            // 0,55 layar lama karena capture tidak lagi nunggu
                            // img complete dan jendela capture 2 layar. Kalau
                            // capture jenuh (3 jalan), scroll diperlambat
                            // supaya panel tidak keburu dibuang virtualisasi
                            // sebelum sempat ditangkap.
                            if (S.loadedAt && loadElapsed > 400 && !atBottom &&
                                Date.now() - S.lastScroll >= 500) {
                                S.lastScroll = Date.now();
                                const step = vh * (ATTEMPT > 1
                                    ? (S.capturing.size >= 3 ? 0.2 : 0.4)
                                    : (S.capturing.size >= 3 ? 0.3 : 0.6));
                                if (cont) {
                                    cont.scrollTop += step;
                                    cont.dispatchEvent(new Event('scroll', { bubbles: true }));
                                } else {
                                    window.scrollBy(0, step);
                                }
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
            throw IOException(
                "Panel chapter Luvyaa tidak termuat (0/0 panel terkumpul), " +
                    "cek koneksi lalu buka lagi chapter ini",
            )
        }
        val incomplete = results.firstOrNull { it.startsWith("incomplete:") }
        if (incomplete != null) {
            val detail = incomplete.removePrefix("incomplete:")
            throw IOException(
                "Panel chapter Luvyaa tidak termuat ($detail panel terkumpul), " +
                    "cek koneksi lalu buka lagi chapter ini",
            )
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
        // Urutan sudah dari posisi dokumen di WebView dan koleksi sudah
        // lengkap; jangan saring grup folder yang bisa membuang panel.
        return cleanCandidates(normal, null).toPages(chapterUrl)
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
