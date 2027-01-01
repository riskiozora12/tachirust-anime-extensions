package eu.kanade.tachiyomi.animeextension.id.minioppaitr

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import id.tachirust.anime.lib.IdAnimeSource
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class MiniOppai : IdAnimeSource() {
    override val name: String = "MiniOppai"
    override val baseUrl: String = "https://minioppai.org"

    /**
     * Thumbnail listing dari Photon Jetpack (i0-i3.wp.com) hilang di HP
     * padahal HTML situs termuat; pakai origin minioppai.org sendiri
     * (host yang sama, terbukti 200 dengan UA browser dari headersBuilder).
     */
    private fun String?.fixThumb(): String? =
        this?.replace(Regex("""^https://i\d+\.wp\.com/"""), "https://")

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = if (page <= 1) "$baseUrl/populars/" else "$baseUrl/populars/page/$page/"
        return parseListing(fetchDocument(url))
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        parseListing(
            fetchDocument("$baseUrl/anime/?page=$page&status=&type=&order=update"),
        )

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val genres = selectedGenres(filters)
        return when {
            genres.isNotEmpty() -> {
                val params = genres.joinToString("&") { "genre[]=${encode(it)}" }
                parseListing(fetchDocument("$baseUrl/anime/?page=$page&$params"))
            }
            query.isNotBlank() -> {
                val url = if (page <= 1) {
                    "$baseUrl/?s=${encode(query)}"
                } else {
                    "$baseUrl/page/$page/?s=${encode(query)}"
                }
                parseListing(fetchDocument(url))
            }
            else -> getLatestUpdates(page)
        }
    }

    private fun parseListing(document: Document): AnimesPage {
        val animes = document.select("article.bs .bsx a.tip[href]").mapNotNull { link ->
            val path = link.attr("href").removePrefix(baseUrl)
            if (!path.startsWith("/anime/")) return@mapNotNull null
            SAnime.create().apply {
                url = path
                title = link.selectFirst(".tt h2")?.text()?.takeIf { it.isNotBlank() }
                    ?: link.attr("title")
                thumbnail_url = coverUrl(
                    (link.selectFirst(".limit img")?.imgUrl()
                        ?: link.selectFirst("img")?.imgUrl()).fixThumb(),
                )
            }
        }.distinctBy { it.url }
        val hasNext = document.select("a.next, .pagination a:contains(Selanjutnya)")
            .isNotEmpty()
        return AnimesPage(animes, hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val document = fetchDocument(absUrl(anime.url))
        val info = document.select(".spe span").associate { span ->
            val text = span.text()
            text.substringBefore(":").trim().lowercase() to
                text.substringAfter(":", "").trim()
        }
        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst(".infox h1.entry-title")?.text()
                ?.takeIf { it.isNotBlank() } ?: anime.title
            thumbnail_url = coverUrl(
                document.selectFirst(".thumb img")?.imgUrl().fixThumb()
                    ?: anime.thumbnail_url,
            )
            description = document.selectFirst(".entry-content[itemprop=description]")
                ?.text()
            genre = document.select(".genxed a[href*=/genres/]")
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
                .joinToString(", ").takeIf { it.isNotBlank() }
            author = info["studio"]
            status = when {
                info["status"]?.contains("ongoing", true) == true -> SAnime.ONGOING
                info["status"]?.contains("completed", true) == true -> SAnime.COMPLETED
                info["status"]?.contains("hiatus", true) == true -> SAnime.ON_HIATUS
                else -> SAnime.UNKNOWN
            }
            initialized = true
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val document = fetchDocument(absUrl(anime.url))
        return document.select(".eplister ul li a[href]").map { element ->
            val number = element.selectFirst(".epl-num")?.text()?.toFloatOrNull()
                ?: episodeNumberFrom(element.attr("href").replace("-", " "))
            SEpisode.create().apply {
                url = element.attr("href").removePrefix(baseUrl)
                name = "Episode ${number.toInt()}"
                episode_number = number
            }
        }.distinctBy { it.url }.sortedByDescending { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val document = fetchDocument(absUrl(episode.url))
        val hosters = mutableListOf<Hoster>()
        // Pixeldrain per kualitas: mp4 langsung, kualitas jujur.
        document.select(".soraddlx .soraurlx").forEach { block ->
            val quality = block.selectFirst("strong")?.text()?.trim().orEmpty()
            block.select("a[href*=pixeldrain.com/u/]").forEach { link ->
                hosters += Hoster(
                    hosterUrl = link.attr("href"),
                    hosterName = "Pixeldrain $quality".trim(),
                    internalData = "pixeldrain",
                )
            }
        }
        // Mirror player: value base64 HTML iframe.
        document.select("select.mirror option").forEach { option ->
            val decoded = runCatching {
                String(Base64.decode(option.attr("value"), Base64.DEFAULT))
            }.getOrNull() ?: return@forEach
            val iframe = Jsoup.parse(decoded).selectFirst("iframe[src]")?.attr("src")
                ?: return@forEach
            // Abyss config-nya terenkripsi, belum ada extractor: jangan
            // tampilkan sebagai server mati yang membingungkan.
            if (iframe.contains("abyssplayer.com")) return@forEach
            hosters += Hoster(
                hosterUrl = absUrl(iframe),
                hosterName = option.text().trim().takeIf { it.isNotBlank() } ?: "Mirror",
                internalData = "mirror",
            )
        }
        if (hosters.isEmpty()) {
            document.selectFirst("#embed_holder iframe[src]")?.let { iframe ->
                hosters += Hoster(
                    hosterUrl = absUrl(iframe.attr("src")),
                    hosterName = "Player",
                    internalData = "mirror",
                )
            }
        }
        if (hosters.isEmpty()) throw Exception("Tidak ada server video di episode MiniOppai")
        return hosters
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        if (hoster.internalData == "pixeldrain") {
            val id = hoster.hosterUrl.substringAfter("/u/").substringBefore("/")
                .substringBefore("?")
            return listOf(
                Video(
                    videoUrl = "https://pixeldrain.com/api/file/$id?download",
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders("$baseUrl/"),
                    initialized = true,
                ),
            )
        }
        val html = fetchString(hoster.hosterUrl, videoHeaders("$baseUrl/"))
        val direct = extractDirectVideos(html, hoster.hosterName, hoster.hosterUrl)
        if (direct.isNotEmpty()) return direct
        // Streampai: config packed eval(...) — wajib di-unpack dulu,
        // URL mp4/vtt terpecah di kamus kata kemasannya.
        val unescaped = unpackPackedJs(html).replace("\\/", "/")
        val mp4 = Regex("""https?://[^\s"'\\]+\.mp4[^\s"'\\]*""")
            .findAll(unescaped).map { it.value }.distinct().toList()
        // VTT Streampai relatif (/uploads/subtitles/....vtt) di host embed.
        val vttRaw = Regex("""(?:https?://[^\s"'\\]+|/[^\s"'\\]+)\.vtt[^\s"'\\]*""")
            .find(unescaped)?.value
        val vtt = vttRaw?.let { raw ->
            val absolute = if (raw.startsWith("http")) {
                raw
            } else {
                val origin = Regex("""^https?://[^/]+""").find(hoster.hosterUrl)?.value
                    ?: return@let null
                origin + raw
            }
            absolute.replace(" ", "%20")
        }
        if (mp4.isNotEmpty()) {
            return mp4.map { url ->
                Video(
                    videoUrl = url,
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders(hoster.hosterUrl),
                    subtitleTracks = vtt?.let { listOf(Track(it, "Indonesia")) }
                        ?: emptyList(),
                    initialized = true,
                )
            }
        }
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = genreFilter(GENRES)

    companion object {
        private val GENRES = listOf(
            "Action" to "action",
            "Adventure" to "adventure",
            "Ahegao" to "ahegao",
            "Anal" to "anal",
            "BDSM" to "bdsm",
            "Big Oppai" to "big-oppai",
            "Blow Job" to "blow-job",
            "Bondage" to "bondage",
            "Boob Job" to "boob-job",
            "Comedy" to "comedy",
            "Cosplay" to "cosplay",
            "Creampie" to "creampie",
            "Dark Skin" to "dark-skin",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Elf" to "elf",
            "Facial" to "facial",
            "Fantasy" to "fantasy",
            "Foot Job" to "foot-job",
            "Futanari" to "futanari",
            "Gangbang" to "gangbang",
            "Hand Job" to "hand-job",
            "Harem" to "harem",
            "Historical" to "historical",
            "Horror" to "horror",
            "Housewife" to "housewife",
            "Incest" to "incest",
            "Inflation" to "inflation",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "Lactation" to "lactation",
            "Loli" to "loli",
            "Maid" to "maid",
            "Masturbation" to "masturbation",
            "Megane" to "megane",
            "MILF" to "milf",
            "Mind Break" to "mind-break",
            "Mind Control" to "mind-control",
            "Monster" to "monster",
            "Mystery" to "mystery",
            "Mythology" to "mythology",
            "Nekomimi" to "nekomimi",
            "NTR" to "ntr",
            "Nurse" to "nurse",
            "Office" to "office",
            "Orgy" to "orgy",
            "POV" to "pov",
            "Pregnant" to "pregnant",
            "Public" to "public",
            "Rape" to "rape",
            "Reincarnation" to "reincarnation",
            "Rimjob" to "rimjob",
            "Romance" to "romance",
            "Scat" to "scat",
            "School" to "school",
            "School Girl" to "school-girl",
            "Sci-Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shota" to "shota",
            "Shounen" to "shounen",
            "Stocking" to "stocking",
            "Succubus" to "succubus",
            "Supernatural" to "supernatural",
            "Swim Suit" to "swim-suit",
            "Teacher" to "teacher",
            "Tentacle" to "tentacle",
            "Threesome" to "threesome",
            "Toys" to "toys",
            "Trap" to "trap",
            "Tsundere" to "tsundere",
            "Ugly Bastard" to "ugly-bastard",
            "Vanilla" to "vanilla",
            "Virgin" to "virgin",
            "Yuri" to "yuri",
        )
    }
}
