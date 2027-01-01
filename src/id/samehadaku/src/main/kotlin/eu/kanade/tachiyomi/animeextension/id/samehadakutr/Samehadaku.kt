package eu.kanade.tachiyomi.animeextension.id.samehadakutr

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import id.tachirust.anime.lib.IdAnimeSource
import okhttp3.Headers
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class Samehadaku : IdAnimeSource() {
    override val name: String = "Samehadaku"
    override val baseUrl: String = "https://samehadaku.casa"

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        parseListing(fetchDocument(listUrl(page, "order=popular")))

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        parseListing(fetchDocument(listUrl(page, "order=latest")))

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val base = mutableListOf<String>()
        if (query.isNotBlank()) base += "title=${encode(query)}"
        selectedGenres(filters).forEach { base += "genre[]=${encode(it)}" }
        selectedValues(filters, "Urutan").firstOrNull()?.let { base += "order=$it" }
        // Status/Tipe di situs radio satu nilai; checklist multi di sini
        // digabung union per nilai supaya centang banyak tetap bekerja.
        val statuses = selectedValues(filters, "Status").ifEmpty { listOf(null) }
        val types = selectedValues(filters, "Tipe").ifEmpty { listOf(null) }
        if (base.isEmpty() && statuses == listOf(null) && types == listOf(null)) {
            return getLatestUpdates(page)
        }
        val merged = mutableListOf<SAnime>()
        var hasNext = false
        for (status in statuses) {
            for (type in types) {
                val params = base.toMutableList()
                status?.let { params += "status=${encode(it)}" }
                type?.let { params += "type=${encode(it)}" }
                val result = parseListing(fetchDocument(listUrl(page, params.joinToString("&"))))
                merged += result.animes
                hasNext = hasNext || result.hasNextPage
            }
        }
        return AnimesPage(merged.distinctBy { it.url }, hasNext)
    }

    private fun listUrl(page: Int, query: String): String =
        if (page <= 1) "$baseUrl/daftar-anime-2/?$query"
        else "$baseUrl/daftar-anime-2/page/$page/?$query"

    private fun parseListing(document: Document): AnimesPage {
        val animes = document.select("article.animepost").mapNotNull { element ->
            val link = element.selectFirst("div.animposx > a[href]") ?: return@mapNotNull null
            val path = link.attr("href").removePrefix(baseUrl)
            if (!path.startsWith("/anime/")) return@mapNotNull null
            SAnime.create().apply {
                url = path
                title = element.selectFirst(".data .title h2")?.text()?.takeIf { it.isNotBlank() }
                    ?: link.attr("title")
                thumbnail_url = proxiedCoverUrl(
                    element.selectFirst("img.anmsa")?.imgUrl()
                        ?: element.selectFirst("img")?.imgUrl(),
                )
            }
        }.distinctBy { it.url }
        val hasNext = document.select("a:has(#nextpagination)").isNotEmpty()
        return AnimesPage(animes, hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val document = fetchDocument(absUrl(anime.url))
        val detail = mutableMapOf<String, String>()
        document.select("span.w-28").forEach { label ->
            val value = label.nextElementSibling()?.text()?.trim().orEmpty()
            if (value.isNotBlank()) detail[label.text().trim().lowercase()] = value
        }
        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst("h1[itemprop=headline]")?.text()
                ?.removeSuffix(" Sub Indo")?.takeIf { it.isNotBlank() } ?: anime.title
            // Pertahankan thumbnail listing yang ringan; full-size
            // detail jadi background saja.
            thumbnail_url = proxiedCoverUrl(
                anime.thumbnail_url?.substringBefore("?tr=") ?: document.select("img").firstOrNull {
                    it.attr("alt").equals(title, ignoreCase = true)
                }?.imgUrl(),
            )
            background_url = document.select("img").firstOrNull {
                it.attr("alt").equals(title, ignoreCase = true)
            }?.imgUrl() ?: thumbnail_url
            description = document.select(".entry-content-single p").firstOrNull()?.text()
            genre = document.select(".entry-content-single ~ div a[href*=/genre/]")
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
                .joinToString(", ").takeIf { it.isNotBlank() }
            author = detail["studio"]
            status = when {
                detail["status"]?.contains("ongoing", true) == true -> SAnime.ONGOING
                detail["status"]?.contains("completed", true) == true -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            initialized = true
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val document = fetchDocument(absUrl(anime.url))
        val seen = mutableSetOf<String>()
        return document.select("a[href*=-episode-]").mapNotNull { element ->
            val path = element.attr("href").removePrefix(baseUrl)
            if (path.contains("/anime/") || !seen.add(path)) return@mapNotNull null
            val number = episodeNumberFrom(path.replace("-", " "))
            SEpisode.create().apply {
                url = path
                name = element.text().trim().takeIf { it.isNotBlank() }
                    ?: "Episode ${number.toInt()}"
                episode_number = number
            }
        }.sortedByDescending { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val document = fetchDocument(absUrl(episode.url))
        val hosters = document.select("#server ul li .east_player_option[data-embed]")
            .mapNotNull { element ->
                if (element.hasClass("disabled")) return@mapNotNull null
                val embedHtml = element.attr("data-embed")
                val iframe = Jsoup.parse(embedHtml).selectFirst("iframe[src]")?.attr("src")
                    ?: return@mapNotNull null
                Hoster(
                    hosterUrl = absUrl(iframe),
                    hosterName = element.selectFirst("span")?.text()?.trim()
                        ?.takeIf { it.isNotBlank() } ?: "Server",
                    internalData = absUrl(episode.url),
                )
            }
        if (hosters.isEmpty()) throw Exception("Tidak ada server video di halaman episode Samehadaku")
        return hosters.sortedBy { hosterPriority(it.hosterUrl) }
    }

    private fun hosterPriority(url: String): Int {
        val u = url.lowercase()
        return when {
            u.contains(".mp4") || u.contains(".m3u8") -> 0
            u.contains("pixel" + "drain") -> 1
            u.contains("sametv") -> 2
            u.contains("file" + "don") -> 3
            u.contains("blog" + "ger") || u.contains("me" + "ga.nz") -> 5
            else -> 4
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val referer = hoster.internalData.ifBlank { "$baseUrl/" }
        val hosterUrl = hoster.hosterUrl
        // Iframe Premium sering langsung URL MP4: jangan di-fetch
        // sebagai HTML (body biner raksasa), langsung jadikan Video.
        if (hosterUrl.contains(".mp4") || hosterUrl.contains(".m3u8")) {
            return listOf(
                Video(
                    videoUrl = hosterUrl,
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders(referer),
                    initialized = true,
                ),
            )
        }
        if (hosterUrl.contains("pixel" + "drain")) {
            val id = hosterUrl.substringAfter("/u/").substringBefore("/")
                .substringBefore("?")
            return listOf(
                Video(
                    videoUrl = "https://pixel" + "drain.com/api/file/$id?download",
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders(referer),
                    initialized = true,
                ),
            )
        }
        val embedHeaders = Headers.Builder()
            .add("Referer", referer)
            .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
            .build()
        val html = fetchString(hoster.hosterUrl, embedHeaders)
        // sametv: var C sources URL-nya relatif ter-escape dan digerbang
        // header Sec-Fetch browser; regex absolut polos nol hasil.
        if (hosterUrl.contains("sametv")) {
            val unescaped = html.replace("\\/", "/")
            val origin = Regex("^https?://[^/]+").find(hosterUrl)?.value ?: ""
            val sametvHeaders = Headers.Builder()
                .add("Referer", hosterUrl)
                .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
                .add("Sec-Fetch-Dest", "video")
                .add("Sec-Fetch-Mode", "no-cors")
                .add("Sec-Fetch-Site", "same-origin")
                .build()
            val sourceRegex = Regex("\"kind\":\"(hls|mp4)\",\"label\":\"([^\"]+)\",\"url\":\"([^\"]+)\"")
            val sametv = sourceRegex.findAll(unescaped).mapNotNull { match ->
                val kind = match.groupValues[1]
                val label = match.groupValues[2]
                var url = match.groupValues[3]
                if (url.contains(".mkv") || url.contains(".m4a")) return@mapNotNull null
                if (url.startsWith("/")) url = origin + url
                Video(
                    videoUrl = url,
                    videoTitle = "${hoster.hosterName} $label",
                    headers = sametvHeaders,
                    initialized = true,
                ) to kind
            }.toList()
            if (sametv.isNotEmpty()) {
                return sametv.sortedBy { if (it.second == "mp4") 0 else 1 }.map { it.first }
            }
        }
        if (hosterUrl.contains("file" + "don")) {
            val filedon = extractFiledonVideos(html, hoster.hosterName, hosterUrl)
            if (filedon.isNotEmpty()) return filedon
        }
        if (hosterUrl.contains("blog" + "ger")) {
            val blogger = extractBloggerVideos(html, hoster.hosterName, hosterUrl)
            if (blogger.isNotEmpty()) return blogger
        }
        // sametv: var C={...sources:[{label, file/url}]} — ambil semua URL media.
        val videos = extractDirectVideos(html, hoster.hosterName, referer)
            .filter { !it.videoUrl.contains("/audio/") && !it.videoUrl.endsWith(".m4a") }
        if (videos.isNotEmpty()) {
            // MP4 per resolusi paling aman; HLS master sesudahnya.
            return videos.sortedByDescending { it.videoUrl.contains(".mp4") }
        }
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = filterList(
        "Genre" to GENRES,
        "Status" to listOf(
            "Currently Airing" to "Currently Airing",
            "Finished Airing" to "Finished Airing",
        ),
        "Tipe" to listOf(
            "TV" to "TV",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Special" to "Special",
            "Movie" to "Movie",
        ),
        "Urutan" to listOf(
            "Judul A-Z" to "title",
            "Judul Z-A" to "titlereverse",
            "Terbaru Update" to "update",
            "Terbaru Ditambah" to "latest",
            "Populer" to "popular",
        ),
    )

    companion object {
        private val GENRES = listOf(
            "Action" to "action",
            "Adult Cast" to "adult-cast",
            "Adventure" to "adventure",
            "Anthropomorphic" to "anthropomorphic",
            "Avant Garde" to "avant-garde",
            "Award Winning" to "award-winning",
            "CGDCT" to "cgdct",
            "Childcare" to "childcare",
            "Comedy" to "comedy",
            "Delinquents" to "delinquents",
            "Dementia" to "dementia",
            "Demons" to "demons",
            "Detective" to "detective",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Erotica" to "erotica",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "Gag Humor" to "gag-humor",
            "GagHumor" to "gaghumor",
            "Game" to "game",
            "Gore" to "gore",
            "Gourmet" to "gourmet",
            "Harem" to "harem",
            "High Stakes Game" to "high-stakes-game",
            "Historical" to "historical",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Iyashikei" to "iyashikei",
            "Josei" to "josei",
            "Kids" to "kids",
            "Love Polygon" to "love-polygon",
            "Love Status Quo" to "love-status-quo",
            "Magic" to "magic",
            "Mahou Shoujo" to "mahou-shoujo",
            "Martial Arts" to "martial-arts",
            "Mecha" to "mecha",
            "Medical" to "medical",
            "Military" to "military",
            "Music" to "music",
            "Mystery" to "mystery",
            "Mythology" to "mythology",
            "Organized Crime" to "organized-crime",
            "Otaku Culture" to "otaku-culture",
            "Parody" to "parody",
            "Performing Arts" to "performing-arts",
            "Police" to "police",
            "Psychological" to "psychological",
            "Reincarnation" to "reincarnation",
            "Romance" to "romance",
            "Romantic Subtext" to "romantic-subtext",
            "Romantic1" to "romantic1",
            "Samurai" to "samurai",
            "School" to "school",
            "Sci-Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shoujo Ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Showbiz" to "showbiz",
            "Slice of Life" to "slice-of-life",
            "Space" to "space",
            "Sports" to "sports",
            "Spring 2023" to "spring-2023",
            "Strategy Game" to "strategy-game",
            "Subtext" to "subtext",
            "Super Power" to "super-power",
            "Supernatural" to "supernatural",
            "Survival" to "survival",
            "Suspense" to "suspense",
            "Team" to "team",
            "Team Sports" to "team-sports",
            "TeamSports" to "teamsports",
            "Thriller" to "thriller",
            "Time Travel" to "time-travel",
            "Urban Fantasy" to "urban-fantasy",
            "Vampire" to "vampire",
            "Video Game" to "video-game",
            "VideoGame" to "videogame",
            "vidiogame" to "vidiogame",
            "Villainess" to "villainess",
            "Visual Arts" to "visual-arts",
            "Work Life" to "work-life",
            "Workplace" to "workplace",
        )
    }
}
