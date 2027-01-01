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
        val params = mutableListOf("page=$page", "pageSize=24")
        if (query.isNotBlank()) params += "q=${encode(query)}"
        val genres = selectedGenres(filters)
        if (genres.isNotEmpty()) params += "genres=${genres.joinToString(",")}"
        return seriesPage("/series?${params.joinToString("&")}")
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
        thumbnail_url = optString("poster").takeIf { it.isNotBlank() }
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
                lazy = true,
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
        // Filedon: data-page JSON props.url = mp4 langsung bertanda tangan.
        val unescaped = html.replace("&quot;", "\"").replace("\\/", "/")
        val propsUrl = Regex(""""url"\s*:\s*"(https?://[^"]+\.mp4[^"]*)"""")
            .find(unescaped)?.groupValues?.get(1)?.replace("&amp;", "&")
        if (!propsUrl.isNullOrBlank()) {
            return listOf(
                Video(
                    videoUrl = propsUrl,
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders(hoster.hosterUrl),
                    initialized = true,
                ),
            )
        }
        val direct = extractDirectVideos(html, hoster.hosterName, hoster.hosterUrl)
        if (direct.isNotEmpty()) return direct
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = genreFilter(GENRES)

    companion object {
        private const val API = "https://backapi.oploverz.ac/api"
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
