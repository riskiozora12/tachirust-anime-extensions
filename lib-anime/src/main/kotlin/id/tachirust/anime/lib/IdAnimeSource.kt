package id.tachirust.anime.lib

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Basis bersama extension anime Indonesia TachiRust.
 * Sumber konkret mengimplementasikan API suspend saja; metode
 * request/parse lama dipenuhi di sini supaya ext-lib 16 puas.
 */
abstract class IdAnimeSource : AnimeHttpSource() {

    override val lang: String = "id"
    override val versionId: Int = 2
    override val supportsLatest: Boolean = true

    protected suspend fun fetchDocument(url: String, extraHeaders: Headers? = null): Document {
        val request = GET(url, extraHeaders ?: headers)
        return client.newCall(request).awaitSuccess().asJsoup()
    }

    protected suspend fun fetchString(url: String, extraHeaders: Headers? = null): String {
        val request = GET(url, extraHeaders ?: headers)
        return client.newCall(request).awaitSuccess().use { it.body.string() }
    }

    protected suspend fun postForm(
        url: String,
        form: Map<String, String>,
        extraHeaders: Headers? = null,
    ): String {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val request = POST(url, extraHeaders ?: headers, body)
        return client.newCall(request).awaitSuccess().use { it.body.string() }
    }

    protected fun absUrl(href: String?): String {
        if (href.isNullOrBlank()) return ""
        return when {
            href.startsWith("http://") || href.startsWith("https://") -> href
            href.startsWith("//") -> "https:$href"
            href.startsWith("/") -> baseUrl + href
            else -> "$baseUrl/$href"
        }
    }

    protected fun Element.imgUrl(): String? {
        for (attr in listOf("data-src", "data-lazy-src", "data-original", "src")) {
            val value = attr(attr).trim()
            if (value.isNotBlank() && !value.startsWith("data:")) return absUrl(value)
        }
        val srcset = attr("srcset").trim()
        if (srcset.isNotBlank()) return absUrl(srcset.split(",").first().trim().split(" ").first())
        return null
    }

    protected fun encode(query: String): String = URLEncoder.encode(query, "UTF-8")

    protected fun episodeNumberFrom(text: String): Float {
        val match = Regex("""(?:episode|eps?|ep)\s*\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            .find(text)
            ?: Regex("""(\d+(?:\.\d+)?)\s*$""").find(text.trim())
        return match?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
    }

    /** Filter genre checklist (centang), bukan pilih satu. */
    protected fun genreFilter(genres: List<Pair<String, String>>): AnimeFilterList {
        if (genres.isEmpty()) return AnimeFilterList()
        return AnimeFilterList(
            GenreGroup(genres.map { GenreCheckBox(it.first, it.second) }),
        )
    }

    class GenreCheckBox(name: String, val slug: String) : AnimeFilter.CheckBox(name)

    class GenreGroup(boxes: List<GenreCheckBox>) :
        AnimeFilter.Group<GenreCheckBox>("Genre", boxes)

    protected fun selectedGenres(filters: AnimeFilterList): List<String> {
        val group = filters.filterIsInstance<AnimeFilter.Group<*>>().firstOrNull() ?: return emptyList()
        return group.state.filterIsInstance<GenreCheckBox>().filter { it.state }.map { it.slug }
    }

    /**
     * Ambil URL video langsung dari HTML embed: m3u8/mp4 polos,
     * termasuk yang lolos escape JSON (\/).
     */
    protected fun extractDirectVideos(html: String, title: String, referer: String): List<Video> {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        val regex = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        val videoHeaders = Headers.Builder()
            .add("Referer", referer)
            .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
            .build()
        return regex.findAll(unescaped)
            .map { it.value }
            .distinct()
            .map { url ->
                Video(
                    videoUrl = url,
                    videoTitle = title,
                    headers = videoHeaders,
                    initialized = true,
                )
            }
            .toList()
    }

    protected fun videoHeaders(referer: String): Headers = Headers.Builder()
        .add("Referer", referer)
        .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
        .build()

    // --- Metode lama ext-lib 16: dipenuhi, tidak dipakai jalur suspend. ---
    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        throw UnsupportedOperationException()
    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()
    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()
    override fun seasonListParse(response: Response): List<SAnime> = emptyList()
    override fun hosterListParse(response: Response): List<Hoster> = throw UnsupportedOperationException()
    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException()
    override fun videoUrlParse(response: Response): String = throw UnsupportedOperationException()

    companion object {
        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 11; Redmi 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
