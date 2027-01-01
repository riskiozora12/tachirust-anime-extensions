package eu.kanade.tachiyomi.animeextension.id.animeindotr

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import id.tachirust.anime.lib.IdAnimeSource
import org.jsoup.nodes.Document

class AnimeIndo : IdAnimeSource() {
    override val name: String = "AnimeIndo"
    override val baseUrl: String = "https://animeindo.skin"

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        parseListing(fetchDocument("$baseUrl/trending?page=$page"))

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        parseListing(fetchDocument("$baseUrl/browse?page=$page"))

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val genres = selectedGenres(filters)
        if (query.isBlank() && genres.isNotEmpty()) {
            // Genre tunggal lewat halaman genre situs; multi-genre = irisan
            // hasil tiap genre (situs hanya menyediakan satu genre per URL).
            var result: List<SAnime>? = null
            for (slug in genres) {
                val list = parseListing(fetchDocument("$baseUrl/genre/$slug?page=$page")).animes
                result = if (result == null) {
                    list
                } else {
                    val urls = list.map { it.url }.toSet()
                    result.filter { it.url in urls }
                }
            }
            val animes = result.orEmpty()
            return AnimesPage(animes, animes.isNotEmpty())
        }
        if (query.isBlank()) return getLatestUpdates(page)
        return parseListing(fetchDocument("$baseUrl/search/${encode(query)}?page=$page"))
    }

    private fun parseListing(document: Document): AnimesPage {
        val seen = mutableSetOf<String>()
        val animes = document.select("a.aspect-poster[href]").mapNotNull { element ->
            val href = element.attr("href")
            val path = href.removePrefix(baseUrl)
            if (!path.startsWith("/tv-show/") && !path.startsWith("/movie/")) return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            val img = element.selectFirst("img")
            SAnime.create().apply {
                url = path
                title = img?.attr("alt")?.takeIf { it.isNotBlank() }
                    ?: element.parent()?.selectFirst("h3")?.text()
                    ?: path.substringAfterLast("/")
                thumbnail_url = img?.imgUrl()
            }
        }
        // Sidebar "top this week" ikut tertangkap di halaman detail/search;
        // listing utama selalu >= 20 kartu, jadi hasNext dari jumlah kartu.
        return AnimesPage(animes, animes.size >= 20)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val document = fetchDocument(absUrl(anime.url))
        return SAnime.create().apply {
            url = anime.url
            title = document.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() } ?: anime.title
            thumbnail_url = document.selectFirst("img[data-src]")?.imgUrl() ?: anime.thumbnail_url
            description = document.select("p").map { it.text() }
                .filter { it.length > 80 }
                .maxByOrNull { it.length }
            genre = document.select("a[href*=/genre/]")
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(", ")
                .takeIf { it.isNotBlank() }
            status = SAnime.UNKNOWN
            initialized = true
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        if (anime.url.startsWith("/movie/")) {
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }
        val document = fetchDocument(absUrl(anime.url))
        val seen = mutableSetOf<String>()
        return document.select("a[href*=/episode/]").mapNotNull { element ->
            val path = element.attr("href").removePrefix(baseUrl)
            if (!seen.add(path)) return@mapNotNull null
            val slug = path.substringAfter("/episode/").substringBefore("/")
            val seasonEpisode = path.substringAfterLast("/")
            val season = seasonEpisode.substringBefore("-").toIntOrNull() ?: 1
            val number = seasonEpisode.substringAfter("-").toFloatOrNull() ?: -1f
            SEpisode.create().apply {
                url = path
                name = "Season $season Episode ${number.toInt()}"
                episode_number = number
                scanlator = slug
            }
        }.sortedByDescending { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val html = fetchString(absUrl(episode.url))
        val regex = Regex(
            """"label"\s*:\s*"([^"]+)"\s*,\s*"type"\s*:\s*"([^"]+)"\s*,\s*"link"\s*:\s*"([^"]+)"""",
        )
        val hosters = regex.findAll(html.replace("\\/", "/")).map { match ->
            Hoster(
                hosterUrl = match.groupValues[3],
                hosterName = match.groupValues[1],
                internalData = match.groupValues[2],
                lazy = true,
            )
        }.toList()
        if (hosters.isEmpty()) {
            throw Exception("Tidak ada server video di halaman episode AnimeIndo")
        }
        return hosters
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val embedHtml = fetchString(hoster.hosterUrl)
        val direct = extractDirectVideos(embedHtml, hoster.hosterName, hoster.hosterUrl)
        if (direct.isNotEmpty()) return direct
        // Embed hoster: ikuti iframe satu tingkat.
        val iframe = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
            .find(embedHtml)?.groupValues?.get(1)?.replace("&amp;", "&")
        if (!iframe.isNullOrBlank()) {
            val iframeHtml = runCatching { fetchString(absUrl(iframe)) }.getOrNull()
            if (iframeHtml != null) {
                val videos = extractDirectVideos(iframeHtml, hoster.hosterName, iframe)
                if (videos.isNotEmpty()) return videos
            }
        }
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = genreFilter(GENRES)

    companion object {
        private val GENRES = listOf(
            "Action" to "action",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Drama" to "drama",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "History" to "history",
            "Horror" to "horror",
            "Music" to "music",
            "Mystery" to "mystery",
            "Romance" to "romance",
            "Science Fiction" to "science-fiction",
            "Thriller" to "thriller",
            "War" to "war",
            "Western" to "western",
        )
    }
}
