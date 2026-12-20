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

    companion object {
        private var dubCache: Set<String>? = null
        private var catalogFirstCard: String? = null
        private val seenPerRow = mutableMapOf<String, MutableSet<String>>()
    }

    // ---------- Startseite ----------

    private val genres = listOf(
        "action" to "Action",
        "abenteuer" to "Abenteuer",
        "komodie" to "Komödie",
        "drama" to "Drama",
        "fantasy" to "Fantasy",
        "romanze" to "Romanze",
        "mystery" to "Mystery",
        "scifi" to "Sci-Fi",
        "horror" to "Horror",
        "sport" to "Sport",
        "thriller" to "Thriller"
    )

    override val mainPage = buildList {
        add(MainPageData("Neu auf AniWorld", "neu"))
        add(MainPageData("Nur deutscher Dub · alle Genres", "dub"))
        for (year in 2026 downTo 2000) {
            add(MainPageData("Nur deutscher Dub · $year", "jahr:$year"))
        }
        for ((slug, label) in genres) {
            add(MainPageData("Nur deutscher Dub · $label", "genre:$slug"))
        }
    }

    private val pageCache = mutableMapOf<String, Document>()

    private fun headers(referer: String? = null): Map<String, String> {
        val map = mutableMapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36",
            "Accept-Language" to "de-DE,de;q=0.9,en;q=0.8",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )
        if (!referer.isNullOrBlank()) map["Referer"] = referer
        return map
    }

    private fun pageUrl(base: String, page: Int): String =
        if (page <= 1) base else base + (if ("?" in base) "&" else "?") + "page=$page"

    private suspend fun fetch(url: String): Document? {
        pageCache[url]?.let { return it }
        return try {
            val document = app.get(url, headers = headers()).document
            pageCache[url] = document
            document
        } catch (_: Exception) {
            null
        }
    }

    private val seriesRegex = Regex("""^https?://[^/]+/anime/[^/?#]+/?$""")

    private fun parseCard(anchor: Element): SearchResponse? {
        val href = anchor.attr("href").substringBefore("#").trim()
        if (href.isBlank()) return null
        val url = fixUrlNull(href) ?: return null
        if (!seriesRegex.matches(url)) return null

        val title = anchor.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            .ifBlank { anchor.attr("title").trim() }
            .ifBlank { anchor.text().trim() }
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

    private suspend fun dubIndex(): Set<String> {
        dubCache?.let { return it }

        val all = mutableSetOf<String>()
        for (p in 1..60) {
            val document = fetch(pageUrl("$mainUrl/genre/ger", p)) ?: break
            val cards = parseCards(document)
            if (cards.isEmpty()) break
            all += cards.map { it.url }
        }
        if (all.isNotEmpty()) dubCache = all
        return all
    }

    /** Erster Treffer des ungefilterten Katalogs - dient als Erkennung, ob Filter greifen. */
    private suspend fun unfilteredCatalogFirstCard(): String {
        catalogFirstCard?.let { return it }
        val document = fetch("$mainUrl/animes?by=genre") ?: return ""
        val first = parseCards(document).firstOrNull()?.url ?: ""
        if (first.isNotEmpty()) catalogFirstCard = first
        return first
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data

        if (data == "neu") {
            if (page <= 1) {
                pageCache.clear()
                seenPerRow.clear()
            }
            val document = fetch(pageUrl(mainUrl, page))
            return newHomePageResponse(
                request.name,
                if (document == null) emptyList() else parseCards(document)
            )
        }

        if (data == "dub") {
            val document = fetch(pageUrl("$mainUrl/genre/ger", page))
            return newHomePageResponse(
                request.name,
                if (document == null) emptyList() else parseCards(document)
            )
        }

        val year = data.removePrefix("jahr:").takeIf { data.startsWith("jahr:") }
        val genreSlug = data.removePrefix("genre:").takeIf { data.startsWith("genre:") }
        if (year == null && genreSlug == null) {
            return newHomePageResponse(request.name, emptyList())
        }

        val index = dubIndex()
        val rowSeen = seenPerRow.getOrPut(data) { mutableSetOf() }

        // 1. Versuch: Katalog mit Filterparametern
        val catalogUrl = buildString {
            append(mainUrl)
            append("/animes?by=genre")
            if (genreSlug != null) { append("&genre="); append(genreSlug) }
            if (year != null) { append("&jahr="); append(year) }
            append("&sprache=ger")
        }

        val catalogCards = fetch(pageUrl(catalogUrl, page))?.let { parseCards(it) }.orEmpty()
        val unfilteredFirst = unfilteredCatalogFirstCard()
        val paramsIgnored = catalogCards.isNotEmpty() &&
            unfilteredFirst.isNotEmpty() &&
            catalogCards.first().url == unfilteredFirst

        if (catalogCards.isNotEmpty() && !paramsIgnored) {
            val results = catalogCards
                .filter { index.isEmpty() || it.url in index }
                .filter { rowSeen.add(it.url) }
            return newHomePageResponse(request.name, results, results.isNotEmpty())
        }

        // 2. Fallback: Jahr- bzw. Genre-Seite, gegen Dub-Bestand schneiden
        val base = if (year != null) "$mainUrl/jahr/$year" else "$mainUrl/genre/$genreSlug"

        val collected = mutableListOf<SearchResponse>()
        for (offset in 0..2) {
            val sourcePage = (page - 1) * 3 + 1 + offset
            val document = fetch(pageUrl(base, sourcePage)) ?: break
            val cards = parseCards(document)
            if (cards.isEmpty()) break
            val fresh = cards.filter { rowSeen.add(it.url) }
            if (fresh.isEmpty()) break
            collected += fresh
        }

        val results = if (index.isEmpty()) collected else collected.filter { it.url in index }
        return newHomePageResponse(request.name, results.distinctBy { it.url }, results.isNotEmpty())
    }

    // ---------- Suche ----------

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

    // ---------- Details ----------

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

        val genresFound = document.select("div.series-hero__genres a")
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
            this.tags = genresFound + if (document.selectFirst("a.lang-chip--dub") != null) listOf("Deutscher Dub") else emptyList()
            this.plot = description
            this.recommendations = recommendations
            this.episodes = episodeMap
        }
    }

    // ---------- Links ----------

    private suspend fun resolveRedirect(playUrl: String, referer: String): String {
        return try {
            val response = app.get(playUrl, headers = headers(referer), allowRedirects = false)
            val location = response.headers["location"] ?: response.headers["Location"]

            when {
                !location.isNullOrBlank() && location.startsWith("http") -> location
                !location.isNullOrBlank() && location.startsWith("/") -> fixUrl(location)
                else -> {
                    val body = response.text
                    val match = Regex("""https?://[^"'\s<>\\]+""").find(body)?.value
                    if (match != null && !match.contains("aniworld.to")) match else playUrl
                }
            }
        } catch (e: Exception) {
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
