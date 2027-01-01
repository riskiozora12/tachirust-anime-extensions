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


    /**
     * Header sumber dipakai aplikasi juga untuk memuat cover
     * (AnimeImageFetcher memakai source.headers). Tanpa Referer,
     * thumbnail yang dilindungi hotlink ditolak CDN dan gambar kosong.
     */
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", DEFAULT_UA)
        .add("Referer", "$baseUrl/")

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


    /**
     * Cover dengan penanda versi: Coil di aplikasi memakai thumbnail_url
     * sebagai diskCacheKey, jadi URL yang sama akan terus memakai cache
     * gambar lama (termasuk yang gagal/blank) walau extension sudah
     * diperbaiki. Query penanda memaksa unduh ulang sekali.
     */
    protected fun coverUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (url.contains("tr=")) return url
        return url + if (url.contains("?")) "&tr=4" else "?tr=4"
    }

    /**
     * Cover lewat proxy gambar wsrv.nl: host asal (samehadaku.casa,
     * image.tmdb.org) kosong di HP user padahal sehat dari VM, wsrv
     * terbukti 200 untuk keduanya. MiniOppai TIDAK lewat sini, domainnya
     * ditolak policy wsrv.
     */
    protected fun proxiedCoverUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (url.contains("wsrv.nl")) return url
        val encoded = URLEncoder.encode(url, "UTF-8")
        return "https://wsrv.nl/?url=$encoded&w=300&output=jpg&tr=4"
    }

    protected fun encode(query: String): String = URLEncoder.encode(query, "UTF-8")

    protected fun episodeNumberFrom(text: String): Float {
        val match = Regex("""(?:episode|eps?|ep)\s*\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            .find(text)
            ?: Regex("""(\d+(?:\.\d+)?)\s*$""").find(text.trim())
        return match?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
    }

    /** Semua filter checklist (centang) multi-select, bukan pilih satu. */
    protected fun genreFilter(genres: List<Pair<String, String>>): AnimeFilterList =
        filterList("Genre" to genres)

    protected fun filterList(vararg groups: Pair<String, List<Pair<String, String>>>): AnimeFilterList =
        AnimeFilterList(
            groups.filter { it.second.isNotEmpty() }.map { (title, options) ->
                FilterGroup(title, options.map { FilterCheckBox(it.first, it.second) })
            },
        )

    class FilterCheckBox(name: String, val slug: String) : AnimeFilter.CheckBox(name)

    class FilterGroup(title: String, boxes: List<FilterCheckBox>) :
        AnimeFilter.Group<FilterCheckBox>(title, boxes)

    protected fun selectedValues(filters: AnimeFilterList, title: String): List<String> {
        val group = filters.filterIsInstance<AnimeFilter.Group<*>>()
            .firstOrNull { it.name == title } ?: return emptyList()
        return group.state.filterIsInstance<FilterCheckBox>().filter { it.state }.map { it.slug }
    }

    protected fun selectedGenres(filters: AnimeFilterList): List<String> =
        selectedValues(filters, "Genre")

    /**
     * Ambil URL video langsung dari HTML embed: m3u8/mp4 polos,
     * termasuk yang lolos escape JSON (\/).
     */
    /**
     * Buka kemasan eval(function(p,a,c,k,e,d){...}) ala Dean Edwards
     * yang dipakai player seperti Streampai: URL video terpecah di
     * kamus kata, regex mp4 polos tidak akan pernah menemukannya.
     * Mengembalikan teks hasil unpack, atau html apa adanya bila
     * tidak ada kemasan yang cocok.
     */
    protected fun unpackPackedJs(html: String): String {
        val match = PACKED_REGEX.find(html) ?: return html
        val payload = match.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
        val radix = match.groupValues[2].toIntOrNull() ?: return html
        val count = match.groupValues[3].toIntOrNull() ?: return html
        val words = match.groupValues[4].split("|")
        if (radix !in 2..62 || count <= 0) return html
        val dictionary = HashMap<String, String>(count)
        for (i in 0 until count) {
            val key = encodePackedToken(i, radix)
            val word = words.getOrNull(i).orEmpty()
            dictionary[key] = word.ifEmpty { key }
        }
        return TOKEN_REGEX.replace(payload) { token ->
            dictionary[token.value] ?: token.value
        }
    }

    private fun encodePackedToken(value: Int, radix: Int): String {
        if (value < radix) return PACKED_CHARS[value].toString()
        return encodePackedToken(value / radix, radix) + PACKED_CHARS[value % radix]
    }

    protected fun extractDirectVideos(html: String, title: String, referer: String): List<Video> {
        val unescaped = unpackPackedJs(html)
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&amp;", "&")
        val regex = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?(?=["'\s<>\\]|$)""")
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

    /**
     * Extractor Blogspot/Blogger video.g: URL googlevideo ada di
     * streamingData.formats (itag 18 = mp4 gabungan) tapi double-escaped.
     * URL googlevideo lain (sabr/ump) bukan video utuh, jangan diambil.
     */
    protected fun extractBloggerVideos(html: String, title: String, referer: String): List<Video> {
        val unescaped = html
            .replace("&quot;", "\"")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\/", "/")
            .replace("\\\"", "\"")
        val regex = Regex("""https?://[^\s"'<>\\]+googlevideo\.com[^\s"'<>\\]*""")
        return regex.findAll(unescaped)
            .map { it.value }
            .filter { it.contains("itag=18") || it.contains("itag%3D18") }
            .distinct()
            .map { url ->
                Video(
                    videoUrl = url,
                    videoTitle = title,
                    headers = videoHeaders(referer),
                    initialized = true,
                )
            }
            .toList()
    }


    /**
     * Extractor Filedon: data-page JSON props.url = file langsung
     * bertanda tangan. Isinya bisa .mkv, bukan cuma .mp4 — regex media
     * polos melewatkannya dan hoster dianggap mati.
     */
    protected fun extractFiledonVideos(html: String, title: String, referer: String): List<Video> {
        val unescaped = html.replace("&quot;", "\"").replace("\\/", "/")
        val url = Regex(""""url"\s*:\s*"(https?://[^"]+\.(?:mp4|mkv|m3u8)[^"]*)"""")
            .find(unescaped)?.groupValues?.get(1)?.replace("&amp;", "&")
            ?: return emptyList()
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = title,
                headers = videoHeaders(referer),
                initialized = true,
            ),
        )
    }

    /**
     * Extractor DoodStream dan klonnya (playmogo dll): halaman embed
     * memuat $.get('/pass_md5/<hash>/<token>'), responsnya prefix URL
     * video; URL final = prefix + 10 karakter acak + ?token=&expiry=.
     */
    protected suspend fun extractDoodVideos(
        embedUrl: String,
        title: String,
        referer: String,
    ): List<Video> {
        val html = fetchString(embedUrl, videoHeaders(referer))
        val pass = Regex("""/pass_md5/[^"'\s]+""").find(html)?.value ?: return emptyList()
        val origin = Regex("""^https?://[^/]+""").find(embedUrl)?.value ?: return emptyList()
        val prefix = fetchString(origin + pass, videoHeaders(embedUrl)).trim()
        if (!prefix.startsWith("http")) return emptyList()
        val token = pass.substringAfterLast("/")
        val random = (1..10).map { DOOD_CHARS.random() }.joinToString("")
        val expiry = System.currentTimeMillis()
        return listOf(
            Video(
                videoUrl = "$prefix$random?token=$token&expiry=$expiry",
                videoTitle = title,
                headers = videoHeaders(embedUrl),
                initialized = true,
            ),
        )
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
        private const val PACKED_CHARS =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val TOKEN_REGEX = Regex("""\b\w+\b""")
        private val PACKED_REGEX = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\).*?\}\('(.*)',(\d+),(\d+),'([^']*)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private const val DOOD_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 11; Redmi 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
