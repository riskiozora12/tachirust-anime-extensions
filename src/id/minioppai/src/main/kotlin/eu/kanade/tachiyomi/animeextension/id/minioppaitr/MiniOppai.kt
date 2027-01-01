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
     * Cover lewat Photon Jetpack (i0-i3.wp.com) ukuran kecil: origin
     * minioppai.org kosong di HP user dan wsrv menolak domain ini,
     * Photon terbukti 200 dan CDN-nya beda host dari situs.
     */
    private fun String?.fixThumb(): String? {
        val url = this ?: return null
        val photon = if (url.contains(".wp.com/")) {
            url
        } else {
            url.replace("https://minioppai.org/", "https://i0.wp.com/minioppai.org/")
        }
        return photon.substringBefore("?") + "?w=300"
    }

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
        val params = mutableListOf("page=$page")
        if (query.isNotBlank()) params += "s=${encode(query)}"
        selectedGenres(filters).forEach { params += "genre[]=${encode(it)}" }
        selectedValues(filters, "Tahun").forEach { params += "season[]=$it" }
        selectedValues(filters, "Studio").forEach { params += "studio[]=${encode(it)}" }
        // Status/Tipe/Sub/Urutan radio satu nilai di situs; checklist
        // multi digabung union per kombinasi nilai.
        val statuses = selectedValues(filters, "Status").ifEmpty { listOf(null) }
        val types = selectedValues(filters, "Tipe").ifEmpty { listOf(null) }
        val subs = selectedValues(filters, "Sub").ifEmpty { listOf(null) }
        selectedValues(filters, "Urutan").firstOrNull()?.let { params += "order=$it" }
        if (params.size == 1 && statuses == listOf(null) &&
            types == listOf(null) && subs == listOf(null)
        ) {
            return getLatestUpdates(page)
        }
        val merged = mutableListOf<SAnime>()
        var hasNext = false
        for (status in statuses) {
            for (type in types) {
                for (sub in subs) {
                    val all = params.toMutableList()
                    status?.let { all += "status=$it" }
                    type?.let { all += "type=${encode(it)}" }
                    sub?.let { all += "sub=$it" }
                    val result = parseListing(
                        fetchDocument("$baseUrl/anime/?${all.joinToString("&")}"),
                    )
                    merged += result.animes
                    hasNext = hasNext || result.hasNextPage
                }
            }
        }
        return AnimesPage(merged.distinctBy { it.url }, hasNext)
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

    override fun getFilterList(): AnimeFilterList = filterList(
        "Genre" to GENRES,
        "Tahun" to (2026 downTo 2001).map { it.toString() to it.toString() },
        "Studio" to STUDIOS,
        "Status" to listOf(
            "Ongoing" to "ongoing",
            "Completed" to "completed",
            "Upcoming" to "upcoming",
            "Hiatus" to "hiatus",
        ),
        "Tipe" to listOf(
            "TV Series" to "tv",
            "OVA" to "ova",
            "Movie" to "movie",
            "Live Action" to "live action",
            "Special" to "special",
            "BD" to "bd",
            "ONA" to "ona",
            "Music" to "music",
        ),
        "Sub" to listOf(
            "Sub" to "sub",
            "Dub" to "dub",
            "RAW" to "raw",
        ),
        "Urutan" to listOf(
            "A-Z" to "title",
            "Z-A" to "titlereverse",
            "Terbaru Update" to "update",
            "Terbaru Ditambah" to "latest",
            "Populer" to "popular",
            "Rating" to "rating",
        ),
    )

    companion object {
        private val STUDIOS = listOf(
            "Anime Antenna Iinkai" to "anime-antenna-iinkai",
            "Ark" to "ark",
            "Arms" to "arms",
            "AtoriE" to "atorie",
            "AXsiZ" to "axsiz",
            "Big Wing" to "big-wing",
            "Blue bread" to "blue-bread",
            "BreakBottle" to "breakbottle",
            "Circle Tribute" to "circle-tribute",
            "Collaboration Works" to "collaboration-works",
            "Concept Films" to "concept-films",
            "Dream Entertainment" to "dream-entertainment",
            "Executive Decision" to "executive-decision",
            "feel." to "feel",
            "Flavors Soft" to "flavors-soft",
            "G-Lam" to "g-lam",
            "Hoods Entertainment" to "hoods-entertainment",
            "Ishibashi Planning" to "ishibashi-planning",
            "Jumondo" to "jumondo",
            "Jumondou" to "jumondou",
            "Kantou Douga Kai" to "kantou-douga-kai",
            "Kazuki Production" to "kazuki-production",
            "Kyushu Network Animation" to "kyushu-network-animation",
            "Lyrics" to "lyrics",
            "Maboroshi Koubou" to "maboroshi-koubou",
            "Magic Bus" to "magic-bus",
            "Majin" to "majin",
            "MB planning" to "mb-planning",
            "MoMo Production" to "momo-production",
            "Mousou Senka" to "mousou-senka",
            "Namu Animation" to "namu-animation",
            "New Generation" to "new-generation",
            "Nihikime no Dozeu" to "nihikime-no-dozeu",
            "Nur" to "nur",
            "Office No. 8" to "office-no-8",
            "Office Take Off" to "office-take-off",
            "Office TakeOut" to "office-takeout",
            "Oz Inc." to "oz-inc",
            "Passione" to "passione",
            "Peak Hunt" to "peak-hunt",
            "PoRO" to "poro",
            "Public Enemies" to "public-enemies",
            "Quad" to "quad",
            "Rabbit Gate" to "rabbit-gate",
            "Ryuu M's" to "ryuu-ms",
            "Saber Works" to "saber-works",
            "Schoolzone" to "schoolzone",
            "SELFISH" to "selfish",
            "Seven" to "seven",
            "Shindeban Film" to "shindeban-film",
            "Shinkuukan" to "shinkuukan",
            "Shion" to "shion",
            "Silver" to "silver",
            "Staple Entertainment" to "staple-entertainment",
            "Studio 1st" to "studio-1st",
            "Studio 9 Maiami" to "studio-9-maiami",
            "Studio Eromatick" to "studio-eromatick",
            "Studio Fantasia" to "studio-fantasia",
            "Studio Gokumi" to "studio-gokumi",
            "Studio Hokiboshi" to "studio-hokiboshi",
            "Studio Jam" to "studio-jam",
            "Studio LEO" to "studio-leo",
            "Studio March" to "studio-march",
            "Studio Prokion" to "studio-prokion",
            "Studio Soul" to "studio-soul",
            "Studio SUNHAN" to "studio-sunhan",
            "Studio Ten Carat" to "studio-ten-carat",
            "Suzuki Mirano" to "suzuki-mirano",
            "T-Rex" to "t-rex",
            "Teatro Nishi Tokyo Studio" to "teatro-nishi-tokyo-studio",
            "Tryforce" to "tryforce",
            "XTER" to "xter",
            "Y.O.U.C" to "y-o-u-c",
            "Zero-G" to "zero-g",
        )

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
