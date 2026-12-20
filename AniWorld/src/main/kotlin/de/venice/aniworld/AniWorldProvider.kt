package de.venice.aniworld

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AniWorldProvider : MainAPI() {
    override var mainUrl = "https://aniworld.to"
    override var name = "AniWorld"
    override var lang = "de"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Cartoon)

    // Aktuelle API: mainPage ist List<MainPageData>, nicht List<MainPageRequest>
    override val mainPage = listOf(
        MainPageData(name = "Neu auf AniWorld", data = ""),
        MainPageData(name = "Beliebt", data = "beliebte-animes"),
        MainPageData(name = "Nur Dub · Neueste", data = "genre/ger?sort=latest"),
        MainPageData(name = "Nur Dub · A–Z", data = "genre/ger?sort=name_asc"),
        MainPageData(name = "Nur Dub · Erscheinungsjahr", data = "genre/ger?sort=release"),
        MainPageData(name = "Nur Dub · 2020er", data = "genre/ger?sort=release&prod_start=2020&prod_end=2026"),
        MainPageData(name = "Nur Dub · 2010er", data = "genre/ger?sort=release&prod_start=2010&prod_end=2019"),
        MainPageData(name = "Nur Dub · 2000er", data = "genre/ger?sort=release&prod_start=2000&prod_end=2009"),
        MainPageData(name = "Nur Dub · 1990er", data = "genre/ger?sort=release&prod_start=1990&prod_end=1999"),
        MainPageData(name = "Nur Dub · vor 1990", data = "genre/ger?sort=release&prod_end=1989"),
        MainPageData(name = "Genre · Action", data = "genre/action?sort=latest"),
        MainPageData(name = "Genre · Abenteuer", data = "genre/abenteuer?sort=latest"),
        MainPageData(name = "Genre · Komödie", data = "genre/komodie?sort=latest"),
        MainPageData(name = "Genre · Drama", data = "genre/drama?sort=latest"),
        MainPageData(name = "Genre · Fantasy", data = "genre/fantasy?sort=latest"),
        MainPageData(name = "Genre · Romanze", data = "genre/romanze?sort=latest"),
        MainPageData(name = "Genre · Mystery", data = "genre/mystery?sort=latest"),
        MainPageData(name = "Genre · Sci-Fi", data = "genre/scifi?sort=latest"),
        MainPageData(name = "Genre · Horror", data = "genre/horror?sort=latest"),
        MainPageData(name = "Genre · Sport", data = "genre/sport?sort=latest"),
        MainPageData(name = "Genre · Thriller", data = "genre/thriller?sort=latest")
    )

    private fun headers(referer: String? = null): Map<String, String> {
        val map = mutableMapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36",
            "Accept-Language" to "de-DE,de;q=0.9,en;q=0.8",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )
        if (!referer.isNullOrBlank()) map["Referer"] = referer
        return map
    }

    private val seriesRegex = Regex("""^https?://[^/]+/anime/[^/?#]+/?$""")

    private fun parseCard(anchor: Element): SearchResponse? {
        val href = anchor.attr("href").substringBefore("#").trim()
        if (href.isBlank()) return null
        val url = fixUrlNull(href) ?: return null
        if (!seriesRegex.matches(url)) return null

        val title = when {
            anchor.hasClass("show-card") -> anchor.selectFirst("img")?.attr("alt")
            anchor.parent()?.tagName() == "h6" -> anchor.text()
            else -> anchor.attr("title").ifBlank { anchor.text() }
        }?.trim().orEmpty()

        if (title.isBlank()) return null

        val poster = anchor.selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        } ?: anchor.closest(".col-6, .col-sm-4, .swiper-slide, article, .continue-card")
            ?.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }

        return newAnimeSearchResponse(title, url, TvType.Anime) {
            this.posterUrl = poster?.let { fixUrlNull(it) }
        }
    }

    private fun parseCards(document: Document): List<SearchResponse> =
        document.select("a[href*=/anime/]")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val url = when {
            data.isBlank() && page <= 1 -> mainUrl
            data.isBlank() -> "$mainUrl/?page=$page"
            page <= 1 -> "$mainUrl/$data"
            "?" in data -> "$mainUrl/$data&page=$page"
            else -> "$mainUrl/$data?page=$page"
        }

        val document = app.get(url, headers = headers()).document
        return newHomePageResponse(request.name, parseCards(document))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (param in listOf("term", "q")) {
            val document = app.get("$mainUrl/suche?$param=$encoded", headers = headers()).document
            val results = parseCards(document)
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun seasonNumber(url: String): Int =
        Regex("""staffel-(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun parseEpisodes(
        document: Document,
        slug: String,
        season: Int,
        poster: String?,
        target: MutableList<Episode>
    ) {
        document.select("tr.episode-row").forEach { row ->
            val number = row.selectFirst("th.episode-number-cell")?.text()?.trim()?.toIntOrNull()
                ?: return@forEach
            val episodeTitle = row.selectFirst("strong.episode-title-ger")?.text()?.trim()
            val hasDub = row.selectFirst(".lang-chip--dub") != null
            val episodeUrl = "$mainUrl/anime/$slug/staffel-$season/episode-$number"

            val displayName = buildString {
                append("S"); append(season); append("E"); append(number)
                if (!episodeTitle.isNullOrBlank()) { append(" · "); append(episodeTitle) }
                append(if (hasDub) " [Dub]" else " [Sub]")
            }

            target.add(newEpisode(episodeUrl) {
                this.name = displayName
                this.episode = number
                this.season = season
                this.posterUrl = poster
            })
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, headers = headers()).document

        val title = document.selectFirst("h1.series-hero__title")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" |")?.trim()
            ?: return null

        val poster = document.selectFirst("div.series-hero__poster img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        } ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        val year = document.selectFirst("p.series-hero__meta a[href*=/jahr/]")
            ?.text()?.trim()?.toIntOrNull()

        val genres = document.select("div.series-hero__genres a")
            .map { it.text().trim() }.filter { it.isNotBlank() }

        val description = document.selectFirst("span[data-desc-body]")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val slug = url.substringAfter("/anime/").substringBefore("/").substringBefore("?")

        val episodes = mutableListOf<Episode>()
        parseEpisodes(document, slug, seasonNumber(url), poster, episodes)

        val seasonLinks = document.select("#season-nav a[data-season-pill]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it != url }
            .distinct()

        for (seasonUrl in seasonLinks) {
            if (episodes.size > 2500) break
            try {
                val seasonDoc = app.get(seasonUrl, headers = headers(url)).document
                parseEpisodes(seasonDoc, slug, seasonNumber(seasonUrl), poster, episodes)
            } catch (_: Exception) {
            }
        }

        val recommendations = document.select("article.continue-card a[href*=/anime/]")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }

        val dubbed = episodes.filter { it.name?.contains("[Dub]") == true }
        val subbed = episodes.filter { it.name?.contains("[Sub]") == true }
        val episodeMap = mutableMapOf<DubStatus, List<Episode>>()
        if (dubbed.isNotEmpty()) episodeMap[DubStatus.Dubbed] = dubbed
        if (subbed.isNotEmpty()) episodeMap[DubStatus.Subbed] = subbed
        if (episodeMap.isEmpty()) episodeMap[DubStatus.None] = episodes

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster?.let { fixUrlNull(it) }
            this.year = year
            this.tags = genres + if (document.selectFirst("a.lang-chip--dub") != null) listOf("Deutscher Dub") else emptyList()
            this.plot = description
            this.recommendations = recommendations
            this.episodes = episodeMap
        }
    }

    private suspend fun resolveRedirect(playUrl: String, referer: String): String {
        return try {
            val response = app.get(playUrl, headers = headers(referer), allowRedirects = false)
            val location = response.headers["location"] ?: response.headers["Location"]

            when {
                !location.isNullOrBlank() && location.startsWith("http") -> location
                !location.isNullOrBlank() && location.startsWith("/") -> fixUrl(location)
                else -> {
                    val body = response.text
                    val blocked = body.contains("turnstile", true) ||
                            body.contains("cf-challenge", true) ||
                            body.contains("Just a moment", true)
                    if (blocked) println("[AniWorld] Redirect-Gate aktiv fuer $playUrl")

                    val match = Regex("""https?://[^"'\s<>\\]+""").find(body)?.value
                    if (match != null && !match.contains("aniworld.to")) match else playUrl
                }
            }
        } catch (e: Exception) {
            println("[AniWorld] Redirect fehlgeschlagen: ${e.message}")
            playUrl
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = try {
            app.get(data, headers = headers()).document
        } catch (_: Exception) {
            return false
        }

        val hosts = document.select("[data-play-url]")
            .filter { it.attr("data-play-url").isNotBlank() }
            .map {
                Triple(
                    it.attr("data-play-url"),
                    it.attr("data-provider-name").ifBlank { "Hoster" },
                    it.attr("data-track-key")
                )
            }
            .sortedBy { if (it.third == "de") 0 else 1 }

        var found = false
        for ((playPath, _, _) in hosts) {
            val absolute = fixUrl(playPath)
            val finalUrl = resolveRedirect(absolute, data)

            val success = try {
                loadExtractor(finalUrl, data, subtitleCallback) { link ->
                    callback(link)
                }
            } catch (_: Exception) {
                false
            }

            if (success) found = true
        }
        return found
    }
}
