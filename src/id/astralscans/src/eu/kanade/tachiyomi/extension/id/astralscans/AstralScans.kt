package eu.kanade.tachiyomi.extension.id.astralscans

import android.util.Base64
import eu.kanade.tachiyomi.multisrc.mangathemesia.MangaThemesia
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.tryParseDate
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

@Source
abstract class AstralScans : MangaThemesia() {

    override val hasProjectPage = true

    // The site writes chapter dates with English month names
    override val dateFormat: DateTimeFormatter by lazy {
        DateTimeFormatterBuilder().parseCaseInsensitive()
            .appendPattern(datePattern).toFormatter(Locale.ENGLISH)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = { if (fetchDetails) mangaDetailsParse(document) else manga },
            chapters = { if (fetchChapters) getChapterList(document) else chapters },
        )
    }

    private suspend fun getChapterList(document: Document): List<SChapter> {
        val wrap = document.selectFirst("#reader-area-wrap") ?: return emptyList()
        val token = wrap.attr("data-k1").reversed() + wrap.attr("data-k2").reversed()
        if (token.isEmpty()) return emptyList()

        val body = FormBody.Builder()
            .add("v9_req", "fetch_v9")
            .add("v9_token", token)
            .build()

        val headers = headersBuilder()
            .add("X-V9-Sig", "ok")
            .build()

        val response = client.post(
            document.location(),
            headers,
            Fetch.XHR.from(document.location()),
            body,
        )

        return parseChapters(response.body.string(), token)
    }

    private fun parseChapters(responseText: String, token: String): List<SChapter> {
        val raw = Base64.decode(responseText.removePrefix("V9X_"), Base64.DEFAULT)
        val tokenBytes = token.toByteArray(Charsets.US_ASCII)
        val xored = ByteArray(raw.size) { (raw[it].toInt() xor tokenBytes[it % tokenBytes.size].toInt()).toByte() }
        val payload = Base64.decode(xored, Base64.DEFAULT).decodeToString()
        val parts = payload.split("|||")
        if (parts.size < 2) return emptyList()
        val html = parts[0]
        val attribute = parts[1]

        val document = html.asJsoup(baseUrl)
        val orderMap = document.selectFirst("style")?.data().orEmpty()
            .let { css -> orderRegex.findAll(css).associate { it.groupValues[1] to it.groupValues[2].toInt() } }

        return document.select("[$attribute]").map { element ->
            val chapterUrl = Base64.decode(element.attr(attribute), Base64.DEFAULT).decodeToString()
            val spans = element.select("span").map { unscramble(it, orderMap) }
            val name = spans.getOrNull(0).orEmpty()
            val date = spans.getOrNull(1).orEmpty()
            SChapter(
                url = chapterUrl.toHttpUrl().encodedPath,
                name = name,
                dateUpload = dateFormat.tryParseDate(date),
            )
        }
    }

    private fun unscramble(span: Element, orderMap: Map<String, Int>): String = span.select("i")
        .mapNotNull { fragment -> orderMap[fragment.className()]?.let { it to fragment.wholeText() } }
        .sortedBy { it.first }
        .joinToString("") { it.second }
        .replace('\u00A0', ' ')
        .trim()

    private val orderRegex = Regex("""\.([\w-]+)\s*\{\s*order:\s*(\d+)""")
}
