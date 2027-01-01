package eu.kanade.tachiyomi.animeextension.id.oploverztr

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import id.tachirust.anime.lib.IdAnimeSource
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject

class Oploverz : IdAnimeSource() {
    override val name: String = "Oploverz"
    override val baseUrl: String = "https://oploverz.xin"

    private val apiHeaders: Headers
        get() = Headers.Builder()
            .add("Origin", baseUrl)
            .add("Referer", "$baseUrl/")
            .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
            .build()

    private suspend fun api(path: String): JSONObject =
        JSONObject(fetchString("$API$path", apiHeaders))

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val data = api("/popular").getJSONObject("data")
        val seen = mutableSetOf<String>()
        val animes = mutableListOf<SAnime>()
        for (key in listOf("daily", "weekly", "monthly")) {
            val array = data.optJSONArray(key) ?: continue
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val slug = item.optString("slug")
                if (slug.isBlank() || !seen.add(slug)) continue
                animes += item.toAnime()
            }
        }
        return AnimesPage(animes, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        seriesPage("/series?page=$page&pageSize=24")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val genres = selectedGenres(filters)
        val seasons = selectedValues(filters, "Season")
        val statuses = selectedValues(filters, "Status")
        val types = selectedValues(filters, "Tipe")
        val sort = selectedValues(filters, "Urutan").firstOrNull()
        val clientSide = statuses.isNotEmpty() || types.isNotEmpty() || sort != null
        if (!clientSide && seasons.size <= 1) {
            val params = mutableListOf("page=$page", "pageSize=24")
            if (query.isNotBlank()) params += "q=${encode(query)}"
            if (genres.isNotEmpty()) params += "genres=${genres.joinToString(",")}"
            seasons.firstOrNull()?.let { params += "season=$it" }
            return seriesPage("/series?${params.joinToString("&")}")
        }
        // Status/Tipe/Urutan tidak didukung API: ambil data penuh
        // (terbukti 1029 item) lalu saring+urutkan+halaman di sini.
        // Season multi = union per season.
        val items = mutableListOf<JSONObject>()
        val seenSlugs = mutableSetOf<String>()
        for (season in seasons.ifEmpty { listOf(null) }) {
            val params = mutableListOf("page=1", "pageSize=5000")
            if (query.isNotBlank()) params += "q=${encode(query)}"
            if (genres.isNotEmpty()) params += "genres=${genres.joinToString(",")}"
            season?.let { params += "season=$it" }
            val array = api("/series?${params.joinToString("&")}")
                .optJSONArray("data") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                if (seenSlugs.add(item.optString("slug"))) items += item
            }
        }
        val filtered = items.filter { item ->
            (statuses.isEmpty() || item.optString("status") in statuses) &&
                (types.isEmpty() || item.optString("releaseType") in types)
        }
        val sorted = when (sort) {
            "oldest" -> filtered.sortedBy { it.optString("createdAt") }
            "title" -> filtered.sortedBy { it.optString("title").lowercase() }
            "titlereverse" -> filtered.sortedByDescending { it.optString("title").lowercase() }
            "rating" -> filtered.sortedByDescending { it.optDouble("score", 0.0) }
            "release" -> filtered.sortedByDescending { it.optString("releaseDate") }
            else -> filtered
        }
        val pageSize = 24
        val from = (page - 1) * pageSize
        val slice = sorted.drop(from).take(pageSize)
        return AnimesPage(
            slice.map { it.toAnime() },
            from + slice.size < sorted.size,
        )
    }

    private suspend fun seriesPage(path: String): AnimesPage {
        val root = api(path)
        val array = root.optJSONArray("data") ?: JSONArray()
        val animes = (0 until array.length()).map { array.getJSONObject(it).toAnime() }
        val meta = root.optJSONObject("meta")
        val hasNext = meta != null &&
            meta.optInt("currentPage", 1) < meta.optInt("lastPage", 1)
        return AnimesPage(animes, hasNext)
    }

    private fun JSONObject.toAnime(): SAnime = SAnime.create().apply {
        url = "/series/${optString("slug")}"
        title = optString("title")
        thumbnail_url = coverUrl(optString("poster").takeIf { it.isNotBlank() })
        background_url = thumbnail_url
        description = optString("description").takeIf { it.isNotBlank() }
        genre = optJSONArray("genres")?.let { array ->
            (0 until array.length()).mapNotNull {
                array.optJSONObject(it)?.optString("name")?.takeIf { name -> name.isNotBlank() }
            }.joinToString(", ").takeIf { it.isNotBlank() }
        }
        author = when (val studio = opt("studio")) {
            is JSONObject -> studio.optString("name")
            is String -> studio
            else -> null
        }?.takeIf { it.isNotBlank() }
        status = when (optString("status").lowercase()) {
            "ongoing" -> SAnime.ONGOING
            "completed" -> SAnime.COMPLETED
            "hiatus" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
    }

    private fun slugOf(anime: SAnime): String = anime.url.substringAfterLast("/")

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val data = api("/series/${slugOf(anime)}").getJSONObject("data")
        return data.toAnime().apply { initialized = true }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val root = api("/series/${slugOf(anime)}/episodes?pageSize=5000")
        val array = root.optJSONArray("data") ?: JSONArray()
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val number = item.optString("episodeNumber").toFloatOrNull() ?: (index + 1).toFloat()
            SEpisode.create().apply {
                url = "/series/${slugOf(anime)}/episode/${item.optString("episodeNumber").takeIf { it.isNotBlank() && it != "null" } ?: item.optInt("id")}"
                name = item.optString("title").takeIf { it.isNotBlank() && it != "null" }
                    ?: "Episode ${number.toInt()}"
                episode_number = number
                // streamUrl disimpan sebagai JSON di summary supaya hoster
                // tidak perlu request ulang; resolve tetap saat play.
                summary = item.optJSONArray("streamUrl")?.toString()
            }
        }.sortedByDescending { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val streams = episode.summary?.takeIf { it.isNotBlank() }?.let { JSONArray(it) }
            ?: run {
                val slug = episode.url.removePrefix("/series/").substringBefore("/episode/")
                val number = episode.url.substringAfterLast("/")
                val data = api("/series/$slug/episodes/$number").getJSONObject("data")
                data.optJSONArray("streamUrl") ?: JSONArray()
            }
        val hosters = (0 until streams.length()).mapNotNull { index ->
            val item = streams.optJSONObject(index) ?: return@mapNotNull null
            // Filedon /view/ tidak memberi URL langsung, /embed/ memberi.
            val url = item.optString("url").replace("file" + "don.co/view/", "file" + "don.co/embed/")
            if (url.isBlank()) return@mapNotNull null
            // Hoster tanpa extractor (Abyss/Upbolt/4meplayer) dibuang
            // supaya player tidak memilih server mati duluan.
            val supported = url.contains("file" + "don") || url.contains("blog" + "ger") ||
                url.contains(".mp4") || url.contains(".m3u8")
            if (!supported) return@mapNotNull null
            Hoster(
                hosterUrl = url,
                hosterName = item.optString("source").takeIf { it.isNotBlank() } ?: "Server",
            )
        }.sortedBy { if (it.hosterUrl.contains("file" + "don")) 0 else 1 }
        if (hosters.isEmpty()) throw Exception("Tidak ada server video di episode Oploverz")
        return hosters
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val html = fetchString(hoster.hosterUrl, apiHeaders)
        if (hoster.hosterUrl.contains("blog" + "ger")) {
            val blogger = extractBloggerVideos(html, hoster.hosterName, hoster.hosterUrl)
            if (blogger.isNotEmpty()) return blogger
        }
        val filedon = extractFiledonVideos(html, hoster.hosterName, hoster.hosterUrl)
        if (filedon.isNotEmpty()) return filedon
        val direct = extractDirectVideos(html, hoster.hosterName, hoster.hosterUrl)
        if (direct.isNotEmpty()) return direct
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = filterList(
        "Genre" to GENRES,
        "Season" to SEASONS,
        "Status" to listOf(
            "Ongoing" to "Ongoing",
            "Completed" to "Completed",
            "Hiatus" to "Hiatus",
        ),
        "Tipe" to listOf(
            "TV" to "TV",
            "Movie" to "Movie",
            "BD" to "BD",
            "ONA" to "ONA",
            "Special" to "Special",
            "OVA" to "OVA",
            "Live Action" to "Live Action",
        ),
        "Urutan" to listOf(
            "Terbaru" to "latest",
            "Terlama" to "oldest",
            "Judul A-Z" to "title",
            "Judul Z-A" to "titlereverse",
            "Rating" to "rating",
            "Tanggal Rilis" to "release",
        ),
    )

    companion object {
        private const val API = "https://backapi.oploverz.ac/api"
        private val SEASONS = listOf(
            "Winter 2027" to "winter-2027",
            "Winter 2026" to "winter-2026",
            "Fall 2026" to "fall-2026",
            "Summer 2026" to "summer-2026",
            "Spring 2026" to "spring-2026",
            "Winter 2025" to "winter-2025",
            "Fall 2025" to "fall-2025",
            "Summer 2025" to "summer-2025",
            "Spring 2025" to "spring-2025",
            "Winter 2024" to "winter-2024",
            "Fall 2024" to "fall-2024",
            "Summer 2024" to "summer-2024",
            "Spring 2024" to "spring-2024",
            "Winter 2023" to "winter-2023",
            "Fall 2023" to "fall-2023",
            "Summer 2023" to "summer-2023",
            "Spring 2023" to "spring-2023",
            "Winter 2022" to "winter-2022",
            "Fall 2022" to "fall-2022",
            "Summer 2022" to "summer-2022",
            "Spring 2022" to "spring-2022",
            "Winter 2021" to "winter-2021",
            "Fall 2021" to "fall-2021",
            "Summer 2021" to "summer-2021",
            "Spring 2021" to "spring-2021",
            "Winter 2020" to "winter-2020",
            "Fall 2020" to "fall-2020",
            "Summer 2020" to "summer-2020",
            "Spring 2020" to "spring-2020",
            "Winter 2019" to "winter-2019",
            "Fall 2019" to "fall-2019",
            "Summer 2019" to "summer-2019",
            "Spring 2019" to "spring-2019",
            "Winter 2018" to "winter-2018",
            "Fall 2018" to "fall-2018",
            "Summer 2018" to "summer-2018",
            "Spring 2018" to "spring-2018",
            "Winter 2017" to "winter-2017",
            "Fall 2017" to "fall-2017",
            "Summer 2017" to "summer-2017",
            "Spring 2017" to "spring-2017",
            "Winter 2016" to "winter-2016",
            "Fall 2016" to "fall-2016",
            "Summer 2016" to "summer-2016",
            "Spring 2016" to "spring-2016",
            "Winter 2015" to "winter-2015",
            "Fall 2015" to "fall-2015",
            "Summer 2015" to "summer-2015",
            "Spring 2015" to "spring-2015",
            "Winter 2014" to "winter-2014",
            "Fall 2014" to "fall-2014",
            "Summer 2014" to "summer-2014",
            "Spring 2014" to "spring-2014",
            "Winter 2013" to "winter-2013",
            "Fall 2013" to "fall-2013",
            "Summer 2013" to "summer-2013",
            "Spring 2013" to "spring-2013",
            "Winter 2012" to "winter-2012",
            "Fall 2012" to "fall-2012",
            "Summer 2012" to "summer-2012",
            "Spring 2012" to "spring-2012",
            "Winter 2011" to "winter-2011",
            "Fall 2011" to "fall-2011",
            "Summer 2011" to "summer-2011",
            "Spring 2011" to "spring-2011",
            "Winter 2010" to "winter-2010",
            "Fall 2010" to "fall-2010",
            "Summer 2010" to "summer-2010",
            "Spring 2010" to "spring-2010",
            "Winter 2009" to "winter-2009",
            "Fall 2009" to "fall-2009",
            "Summer 2009" to "summer-2009",
            "Spring 2009" to "spring-2009",
            "Winter 2008" to "winter-2008",
            "Fall 2008" to "fall-2008",
            "Summer 2008" to "summer-2008",
            "Spring 2008" to "spring-2008",
            "Winter 2007" to "winter-2007",
            "Fall 2007" to "fall-2007",
            "Summer 2007" to "summer-2007",
            "Spring 2007" to "spring-2007",
            "Winter 2006" to "winter-2006",
            "Fall 2006" to "fall-2006",
            "Summer 2006" to "summer-2006",
            "Spring 2006" to "spring-2006",
            "Winter 2005" to "winter-2005",
            "Summer 2005" to "summer-2005",
            "Spring 2005" to "spring-2005",
            "Fall 2004" to "fall-2004",
            "Summer 2004" to "summer-2004",
            "Spring 2004" to "spring-2004",
            "Winter 2003" to "winter-2003",
            "Fall 2003" to "fall-2003",
            "Spring 2003" to "spring-2003",
            "Winter 2002" to "winter-2002",
            "Fall 2002" to "fall-2002",
            "Summer 2002" to "summer-2002",
            "Spring 2002" to "spring-2002",
            "Winter 2001" to "winter-2001",
            "Fall 2001" to "fall-2001",
            "Summer 2001" to "summer-2001",
            "Spring 2001" to "spring-2001",
            "Winter 2000" to "winter-2000",
            "Fall 2000" to "fall-2000",
            "Spring 2000" to "spring-2000",
            "Fall 1999" to "fall-1999",
            "Summer 1999" to "summer-1999",
            "Spring 1999" to "spring-1999",
            "Winter 1998" to "winter-1998",
            "Spring 1998" to "spring-1998",
            "Winter 1997" to "winter-1997",
            "Summer 1997" to "summer-1997",
            "Spring 1997" to "spring-1997",
            "Winter 1996" to "winter-1996",
            "Spring 1996" to "spring-1996",
            "Winter 1995" to "winter-1995",
            "Summer 1995" to "summer-1995",
            "Winter 1994" to "winter-1994",
            "Fall 1994" to "fall-1994",
            "Summer 1994" to "summer-1994",
            "Winter 1993" to "winter-1993",
            "Fall 1993" to "fall-1993",
            "Summer 1993" to "summer-1993",
            "Winter 1992" to "winter-1992",
            "Fall 1992" to "fall-1992",
            "Summer 1992" to "summer-1992",
            "Winter 1991" to "winter-1991",
            "Summer 1991" to "summer-1991",
            "Winter 1990" to "winter-1990",
            "Summer 1990" to "summer-1990",
            "Summer 1989" to "summer-1989",
            "Winter 1986" to "winter-1986",
            "Fall 1986" to "fall-1986",
            "Fall 1983" to "fall-1983",
        )

        private val GENRES = listOf(
            "+18" to "18",
            "Action" to "action",
            "Adventure" to "adventure",
            "Cars" to "cars",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Demons" to "demons",
            "Donghua" to "donghua",
            "Drama" to "drama",
            "Drive" to "drive",
            "Ecchi" to "ecchi",
            "Fantasy" to "fantasy",
            "Game" to "game",
            "Gore" to "gore",
            "Gourmet" to "gourmet",
            "Harem" to "harem",
            "Historical" to "historical",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "Live Action" to "live-action",
            "Magic" to "magic",
            "Martial Arts" to "martial-arts",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Medical" to "medical",
            "Military" to "military",
            "Music" to "music",
            "Mystery" to "mystery",
            "Mythology" to "mythology",
            "OLM" to "olm",
            "Parody" to "parody",
            "Police" to "police",
            "Psychological" to "psychological",
            "Racing" to "racing",
            "Reincarnation" to "reincarnation",
            "Romance" to "romance",
            "Samurai" to "samurai",
            "School" to "school",
            "Sci-Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shounen" to "shounen",
            "Showbiz" to "showbiz",
            "Slice of Life" to "slice-of-life",
            "Space" to "space",
            "Sports" to "sports",
            "Super Power" to "super-power",
            "Supernatural" to "supernatural",
            "Survival" to "survival",
            "Suspense" to "suspense",
            "Thriller" to "thriller",
            "Vampire" to "vampire",
            "Zero-G" to "zero-g",
        )
    }
}
