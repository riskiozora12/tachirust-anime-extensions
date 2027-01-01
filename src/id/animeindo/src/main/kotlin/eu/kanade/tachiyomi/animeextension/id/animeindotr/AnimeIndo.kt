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
        val params = mutableListOf("page=$page")
        val genres = selectedGenres(filters)
        if (genres.isNotEmpty()) params += "genre=${genres.joinToString(",")}"
        selectedValues(filters, "Tipe").firstOrNull()?.let { params += "type=$it" }
        selectedValues(filters, "Kualitas").firstOrNull()?.let { params += "quality=$it" }
        selectedValues(filters, "Tahun").firstOrNull()?.let { params += "release=$it" }
        selectedValues(filters, "Urutan").firstOrNull()?.let { params += "sort=$it" }
        val countries = selectedValues(filters, "Negara")
        val hasFilters = params.size > 1 || countries.isNotEmpty()
        if (query.isBlank() && !hasFilters) return getLatestUpdates(page)
        // Negara multi: parameter koma diabaikan situs, jadi irisan
        // hasil per negara.
        var filtered: List<SAnime>? = null
        var hasNext = false
        for (country in countries.ifEmpty { listOf(null) }) {
            val all = params.toMutableList()
            country?.let { all += "country=$it" }
            val result = parseListing(
                fetchDocument("$baseUrl/browse?${all.joinToString("&")}"),
            )
            hasNext = hasNext || result.hasNextPage
            filtered = if (filtered == null) {
                result.animes
            } else {
                val urls = result.animes.map { it.url }.toSet()
                filtered.filter { it.url in urls }
            }
        }
        val animes = filtered.orEmpty()
        if (query.isBlank()) return AnimesPage(animes, hasNext)
        val searched = parseListing(
            fetchDocument("$baseUrl/search/${encode(query)}?page=$page"),
        )
        if (!hasFilters) return searched
        val allowed = animes.map { it.url }.toSet()
        return AnimesPage(searched.animes.filter { it.url in allowed }, false)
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
                thumbnail_url = proxiedCoverUrl(img?.imgUrl())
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
            val poster = document.selectFirst("img[data-src*=image.tmdb.org]")?.imgUrl()
                ?: document.selectFirst("meta[property=og:image]")
                    ?.attr("content")?.takeIf { it.isNotBlank() }?.let { absUrl(it) }
                ?: anime.thumbnail_url
            thumbnail_url = proxiedCoverUrl(poster)
            background_url = document.selectFirst("meta[property=og:image]")
                ?.attr("content")?.takeIf { it.isNotBlank() }?.let { absUrl(it) }
                ?: poster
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
        // Daftar server ada di wire:snapshot Livewire dengan kutip
        // ter-encode &quot; — wajib di-unescape dulu, kalau tidak nol server.
        val unescaped = html.replace("&quot;", "\"").replace("\\/", "/")
        val hosters = regex.findAll(unescaped).map { match ->
            Hoster(
                hosterUrl = match.groupValues[3],
                hosterName = match.groupValues[1],
                internalData = match.groupValues[2],
            )
        }.toList()
        if (hosters.isEmpty()) {
            throw Exception("Tidak ada server video di halaman episode AnimeIndo")
        }
        // Urutan: KUMA (yang sehat 206; yang R2 rusak dilempar di
        // getVideoList supaya player lanjut), DS Dood, MEGA, FM
        // Byse captcha terakhir.
        return hosters.sortedBy { hoster ->
            when {
                hoster.hosterName.contains("KUMA", true) -> 0
                hoster.hosterName.contains("DS", true) -> 1
                hoster.hosterName.contains("MEGA", true) -> 2
                hoster.internalData == "mp4" -> 3
                else -> 4
            }
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val embedHtml = fetchString(hoster.hosterUrl, videoHeaders("$baseUrl/"))
        val direct = extractDirectVideos(embedHtml, hoster.hosterName, hoster.hosterUrl)
        if (direct.isNotEmpty()) return direct
        // Server KUMA: <source src="https://...r2.../..."> tanpa akhiran
        // .mp4, regex media polos melewatkannya.
        val sourceSrc = Regex("""<source[^>]+src=["']([^"']+)["']""")
            .find(embedHtml)?.groupValues?.get(1)?.replace("&amp;", "&")
        // KUMA R2 presign tanpa signature = 400 dari situsnya sendiri;
        // lempar supaya player pindah ke server berikutnya, jangan
        // beri URL mati yang membuat player berhenti.
        if (!sourceSrc.isNullOrBlank() &&
            sourceSrc.contains("r2.cloudflarestorage.com") &&
            !sourceSrc.contains("X-Amz-Signature")
        ) {
            throw Exception("Server ${hoster.hosterName} URL-nya rusak dari situs (R2 tanpa signature)")
        }
        if (!sourceSrc.isNullOrBlank() && sourceSrc.startsWith("http")) {
            return listOf(
                Video(
                    videoUrl = sourceSrc,
                    videoTitle = hoster.hosterName,
                    headers = videoHeaders(hoster.hosterUrl),
                    initialized = true,
                ),
            )
        }
        // Embed hoster: ikuti iframe satu tingkat.
        val iframe = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
            .find(embedHtml)?.groupValues?.get(1)?.replace("&amp;", "&")
        if (!iframe.isNullOrBlank() &&
            (iframe.contains("playmogo") || iframe.contains("dood"))
        ) {
            val dood = runCatching {
                extractDoodVideos(absUrl(iframe), hoster.hosterName, hoster.hosterUrl)
            }.getOrNull()
            if (!dood.isNullOrEmpty()) return dood
        }
        if (!iframe.isNullOrBlank()) {
            val iframeHtml = runCatching {
                fetchString(absUrl(iframe), videoHeaders(hoster.hosterUrl))
            }.getOrNull()
            if (iframeHtml != null) {
                val videos = extractDirectVideos(iframeHtml, hoster.hosterName, iframe)
                if (videos.isNotEmpty()) return videos
            }
        }
        throw Exception("Server ${hoster.hosterName} tidak memberi URL video langsung")
    }

    override fun getFilterList(): AnimeFilterList = filterList(
        "Genre" to GENRES,
        "Tipe" to listOf(
            "Movie" to "movie",
            "TV Show" to "tv",
        ),
        "Kualitas" to listOf(
            "4K" to "4K",
            "HD" to "HD",
            "SD" to "SD",
            "CAM" to "CAM",
        ),
        "Tahun" to listOf(
            "2027" to "2027",
            "2026" to "2026",
            "2025" to "2025",
            "2024" to "2024",
            "2023" to "2023",
            "2022" to "2022",
            "Lebih lama" to "2021",
        ),
        "Negara" to COUNTRIES,
        "Urutan" to listOf(
            "Terbaru" to "created_at",
            "Paling Disukai" to "like_count",
            "Tanggal Rilis" to "release_date",
            "Judul" to "title",
            "Paling Ditonton" to "view",
            "Rating" to "vote_average",
        ),
    )

    companion object {
        private val GENRES = listOf(
            "Action" to "1",
            "Adventure" to "2",
            "Comedy" to "4",
            "Crime" to "5",
            "Drama" to "7",
            "Family" to "8",
            "Fantasy" to "9",
            "History" to "10",
            "Horror" to "11",
            "Music" to "12",
            "Mystery" to "13",
            "Romance" to "14",
            "Science Fiction" to "15",
            "TV Movie" to "16",
            "Thriller" to "17",
            "War" to "18",
            "Western" to "19",
        )

        private val COUNTRIES = listOf(
            "Argentina" to "10",
            "Austria" to "14",
            "Belgium" to "22",
            "Brazil" to "31",
            "Canada" to "41",
            "China" to "48",
            "Denmark" to "62",
            "France" to "78",
            "Germany" to "86",
            "Italy" to "112",
            "Japan" to "114",
            "Mexico" to "146",
            "Netherlands" to "160",
            "Norway" to "173",
            "Poland" to "187",
            "Romania" to "191",
            "Russia" to "192",
            "South Korea" to "217",
            "Spain" to "218",
            "Sweden" to "224",
            "Thailand" to "231",
            "Turkey" to "238",
            "United Kingdom" to "249",
            "United States" to "250",
        )
    }
}
