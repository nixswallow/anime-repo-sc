package eu.kanade.tachiyomi.animeextension.en.hentaigasm

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.get
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.post
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class HentaiGasm :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", baseUrl)

    @Serializable
    class Source(
        val file: String,
        val label: String? = null,
        val type: String? = null,
    )

    // Popular Anime

    private fun popularUrl(page: Int): String = if (page == 1) {
        "$baseUrl/?orderby=views"
    } else {
        "$baseUrl/page/$page/?orderby=views"
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(popularUrl(page), headers).asJsoup()
        val animeList = animeListFromDocument(document)

        // Check whether the next page actually contains posts.
        val hasMore = runCatching {
            val nextDocument = client.get(
                popularUrl(page + 1),
                headers,
            ).asJsoup()

            animeListFromDocument(nextDocument).isNotEmpty()
        }.getOrDefault(false)

        return AnimesPage(
            animeList,
            hasMore,
        )
    }

    private fun extractThumbnail(element: org.jsoup.nodes.Element): String? {
        val posterRegex = Regex(
            """posterImage\s*:\s*["']([^"']+)["']""",
        )

        // First check image attributes in the card.
        val image = element.selectFirst("img")
        val imageUrl = image?.let { img ->
            listOf(
                "data-src",
                "data-lazy-src",
                "data-original",
                "data-lazy",
                "data-image",
                "src",
            ).firstNotNullOfOrNull { attr ->
                img.attr(attr)
                    .trim()
                    .takeIf {
                        it.isNotBlank() && !it.startsWith("data:image")
                    }
            }
        }

        if (!imageUrl.isNullOrBlank()) {
            return when {
                imageUrl.startsWith("//") -> "https:$imageUrl"
                imageUrl.startsWith("http://") ||
                    imageUrl.startsWith("https://") -> imageUrl
                else -> element.ownerDocument()?.location()?.let {
                    org.jsoup.select.Elements().let {
                        imageUrl
                    }
                } ?: imageUrl
            }.replace(" ", "%20")
        }

        // Check embedded player configuration in the card.
        return element.select("script")
            .asSequence()
            .mapNotNull { script ->
                posterRegex.find(script.data())
                    ?.groupValues
                    ?.get(1)
            }
            .firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.replace(" ", "%20")
    }

    private fun animeListFromDocument(
        document: Document,
    ): List<SAnime> = document.select("div.item-post").mapNotNull { element ->

        // Only use links belonging to this exact post.
        val link = element.select(
            ".data h2.title a[href], h2.title a[href], .thumb a.clip-link[href]",
        ).firstOrNull {
            it.closest("div.item-post") === element
        } ?: return@mapNotNull null

        val title = sequenceOf(
            link.attr("data-title"),
            link.attr("title"),
            element.selectFirst(".data h2.title")?.text(),
            element.selectFirst("h2.title")?.text(),
            link.text(),
        )
            .map { it?.trim().orEmpty() }
            .firstOrNull { it.isNotBlank() }
            ?: return@mapNotNull null

        // Ignore images inside nested recommended posts.

        val thumbnail = extractThumbnail(element)

        SAnime.create().apply {
            setUrlWithoutDomain(link.attr("href"))
            this.title = title
            thumbnail_url = thumbnail
        }
    }

    private fun hasNextPage(document: Document): Boolean = document.select(
        """
        a.next,
        a.next.page-numbers,
        .pagination a.next,
        .pagination .next,
        a[rel=next],
        .nav-links a.next
        """.trimIndent(),
    ).any {
        it.hasAttr("href") &&
            it.attr("href").isNotBlank()
    }

    // Episodes

    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> {
        val document = client.get(
            getAnimeUrl(anime),
            headers,
        ).asJsoup()

        val episodes = linkedMapOf<String, SEpisode>()

        fun normalizeUrl(url: String): String = url
            .substringBefore("?")
            .substringBefore("#")
            .trimEnd('/')
            .removePrefix(baseUrl.trimEnd('/'))
            .let {
                if (it.startsWith("/")) it else "/$it"
            }

        fun normalizeTitle(value: String): String = value
            .lowercase(Locale.ROOT)
            .replace(Regex("""\b(episode|ep)\s*\d+(?:\.\d+)?\b"""), "")
            .replace(Regex("""\b\d+(?:\.\d+)?\s*(subbed|dubbed|raw|uncensored)\b"""), "")
            .replace(Regex("[^a-z0-9]"), "")

        val animeTitle = normalizeTitle(anime.title)

        // Check whether the post belongs to the selected anime.
        fun isMatchingEpisode(title: String): Boolean {
            val normalized = normalizeTitle(title)

            if (normalized.isBlank() || animeTitle.isBlank()) {
                return false
            }

            return normalized == animeTitle ||
                normalized.startsWith(animeTitle) ||
                normalized.endsWith(animeTitle)
        }

        fun extractEpisodeNumber(title: String, url: String): Float {
            val value = "$title $url"

            Regex(
                """(?i)\b(?:episode|ep)[\s._-]*(\d+(?:\.\d+)?)\b""",
            ).find(value)?.groupValues?.get(1)?.toFloatOrNull()?.let {
                return it
            }

            if (Regex("""(?i)\bseason[\s._-]*\d+\b""").containsMatchIn(value)) {
                return -1f
            }

            Regex(
                """(?i)[/-](\d+(?:\.\d+)?)-(?:subbed|dubbed|raw|uncensored)""",
            ).find(url)?.groupValues?.get(1)?.toFloatOrNull()?.let {
                return it
            }

            return -1f
        }

        fun addEpisode(
            title: String,
            url: String,
            current: Boolean = false,
        ) {
            if (title.isBlank() || url.isBlank()) return

            // Never reject the currently opened episode.
            if (!current && !isMatchingEpisode(title)) {
                // android.util.Log.d("HG_EPISODES", "REJECTED: $title")
                return
            }

            val normalizedUrl = normalizeUrl(url)

            if (episodes.containsKey(normalizedUrl)) return

            val number = extractEpisodeNumber(title, normalizedUrl)

            android.util.Log.d(
                "HG_EPISODES",
                "ADDED: $title | NUMBER: $number | URL: $normalizedUrl",
            )

            episodes[normalizedUrl] = SEpisode.create().apply {
                name = title.trim()
                episode_number = number
                this.url = normalizedUrl
            }
        }

        // 1. Current episode.
        val currentUrl = document.location()

        val currentSlug = currentUrl
            .substringBefore("?")
            .substringBefore("#")
            .trimEnd('/')
            .substringAfterLast("/")

        val currentTitle = currentSlug
            .replace("-", " ")
            .replace("_", " ")
            .replace(
                Regex("""(?i)\bseason\s+\d+\b"""),
                "",
            )
            .replace(Regex("""\s+"""), " ")
            .trim()
            .replaceFirstChar { it.uppercase() }

        android.util.Log.e(
            "HG_EPISODES",
            "CURRENT URL: $currentUrl",
        )

        android.util.Log.e(
            "HG_EPISODES",
            "CURRENT SLUG: $currentSlug",
        )

        android.util.Log.e(
            "HG_EPISODES",
            "CURRENT TITLE: $currentTitle",
        )

        if (currentTitle.isNotBlank()) {
            addEpisode(
                currentTitle,
                currentUrl,
                current = true,
            )
        }

        // 2. Series archive.
        val seriesLink = document.select("a[href]")
            .firstOrNull {
                it.parent()?.text()
                    ?.contains("Hentai:", ignoreCase = true) == true
            }

        if (seriesLink != null) {
            runCatching {
                client.get(
                    seriesLink.absUrl("href"),
                    headers,
                ).asJsoup()
            }.getOrNull()?.select(
                """
            .item-post .data h2.title a,
            .item-post h2 a,
            .item-post a.clip-link,
            article h2 a,
            article h3 a
                """.trimIndent(),
            )?.forEach { link ->

                val card = link.closest(".item-post")
                    ?: link.closest("article")

                val title = sequenceOf(
                    card?.selectFirst(".data h2.title")?.text(),
                    card?.selectFirst("h2.title")?.text(),
                    card?.selectFirst(".entry-title")?.text(),
                    link.attr("data-title"),
                    link.attr("title"),
                    link.text(),
                )
                    .map { it?.trim().orEmpty() }
                    .firstOrNull { it.isNotBlank() }
                    ?: return@forEach

                addEpisode(
                    title,
                    link.absUrl("href"),
                )
            }
        }

        // 3. Related episodes.
        document.select(
            """
        .related-posts .item-post h2 a,
        .related-posts .item-post a.clip-link,
        .related-posts article h2 a,
        .nav-next a,
        nav.post-navigation a
            """.trimIndent(),
        ).forEach { link ->

            val card = link.closest(".item-post")
                ?: link.closest("article")

            val title = sequenceOf(
                card?.selectFirst(".data h2.title")?.text(),
                card?.selectFirst("h2.title")?.text(),
                card?.selectFirst(".entry-title")?.text(),
                link.attr("data-title"),
                link.attr("title"),
                link.text(),
            )
                .map { it?.trim().orEmpty() }
                .firstOrNull { it.isNotBlank() }
                ?: return@forEach

            addEpisode(
                title,
                link.absUrl("href"),
            )
        }

        return episodes.values.sortedWith(
            compareBy<SEpisode> {
                if (it.episode_number < 0f) {
                    Float.MAX_VALUE
                } else {
                    it.episode_number
                }
            }.thenBy {
                it.name
            },
        )
    }

    // Video Extractor

    private fun extractPostId(document: Document): String {
        // Existing player form
        document.selectFirst("#post_report input[name=idpost]")
            ?.attr("value")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // WordPress body class
        document.body().classNames()
            .firstOrNull { it.startsWith("postid-") }
            ?.removePrefix("postid-")
            ?.let { return it }

        // WordPress post container
        document.selectFirst("[id^=post-]")
            ?.id()
            ?.removePrefix("post-")
            ?.takeIf { it.all(Char::isDigit) }
            ?.let { return it }

        return ""
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = baseUrl.trimEnd('/') + "/" + episode.url.trimStart('/')

        android.util.Log.e("HG_TEST", "========== FETCH HOSTERS ==========")
        android.util.Log.e("HG_TEST", "EPISODE URL: $episodeUrl")

        return try {
            val response = client.get(episodeUrl, headers)
            val document = response.asJsoup()

            android.util.Log.e("HG_TEST", "HTTP CODE: ${response.code}")
            android.util.Log.e("HG_TEST", "FINAL URL: ${response.request.url}")

            // 1. Native HTML5 video source
            val videoUrl = document.selectFirst("video source[src]")
                ?.absUrl("src")
                ?.takeIf { it.isNotBlank() }

            // 2. Video element with direct src
            val directVideoUrl = videoUrl
                ?: document.selectFirst("video[src]")
                    ?.absUrl("src")
                    ?.takeIf { it.isNotBlank() }

            // 3. Download link fallback
            val downloadUrl = document.selectFirst("a[download][href]")
                ?.absUrl("href")
                ?.takeIf { it.isNotBlank() }

            val directUrl = directVideoUrl ?: downloadUrl

            if (directUrl != null) {
                android.util.Log.e(
                    "HG_TEST",
                    "DIRECT VIDEO FOUND: $directUrl",
                )

                return listOf(
                    Hoster(
                        hosterName = "Direct MP4",
                        internalData = "direct###$directUrl",
                    ),
                )
            }

            android.util.Log.e(
                "HG_TEST",
                "NO DIRECT VIDEO FOUND, CHECKING PLAYER TABS",
            )

            // Existing WordPress player extraction
            val postId = extractPostId(document)

            android.util.Log.e("HG_TEST", "POST ID: $postId")

            if (postId.isBlank()) {
                android.util.Log.e("HG_TEST", "ERROR: POST ID NOT FOUND")
                return emptyList()
            }

            val tabs = document.select(
                """
            .dt-mi-tabs a,
            .dt-movies-tabs a,
            .play-tabs a,
            .player-tabs a,
            [class*=tab] a,
            [class*=server] a
                """.trimIndent(),
            )

            android.util.Log.e("HG_TEST", "TAB COUNT: ${tabs.size}")

            val hosters = tabs.mapNotNull { tab ->
                val optionNumber = Regex("""option-(\d+)""")
                    .find(tab.attr("href"))
                    ?.groupValues
                    ?.get(1)
                    ?: return@mapNotNull null

                val serverName = tab.text().trim()

                if (serverName.isBlank()) {
                    return@mapNotNull null
                }

                Hoster(
                    hosterName = serverName,
                    internalData = "$postId###$optionNumber###$serverName",
                )
            }

            android.util.Log.e(
                "HG_TEST",
                "FINAL HOSTER COUNT: ${hosters.size}",
            )

            hosters
        } catch (e: Exception) {
            android.util.Log.e("HG_TEST", "FETCH HOSTERS ERROR", e)
            emptyList()
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_VALUES[1])
        val newList = mutableListOf<Hoster>()
        var preferred = 0
        for (hoster in this) {
            val serverId = hoster.internalData.substringAfterLast("###")

            if (serverId == preferredServer) {
                newList.add(preferred, hoster)
                preferred++
            } else {
                newList.add(hoster)
            }
        }
        return newList
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        android.util.Log.e("HG_TEST", "FETCH VIDEO CALLED")
        android.util.Log.e("HG_TEST", "HOSTER DATA: ${hoster.internalData}")

        // Direct HTML5 MP4 support
        if (hoster.internalData.startsWith("direct###")) {
            val videoUrl = hoster.internalData.removePrefix("direct###")

            android.util.Log.e("HG_TEST", "DIRECT VIDEO URL: $videoUrl")

            return listOf(
                Video(
                    videoUrl = videoUrl,
                    videoTitle = hoster.hosterName,
                    headers = headers,
                    initialized = true,
                ),
            )
        }

        // Existing AJAX player extraction continues below
        val parts = hoster.internalData.split("###")
        if (parts.size < 3) return emptyList()

        val postId = parts[0]
        val optionNumber = parts[1]

        android.util.Log.e("HentaigasmDebug", "POST ID: $postId")
        android.util.Log.e("HentaigasmDebug", "OPTION: $optionNumber")

        val body = FormBody.Builder()
            .add("action", "get_player_contents")
            .add("a", postId)
            .add("i", optionNumber)
            .build()

        val newHeaders = Headers.headersOf("referer", "$baseUrl/")
        val mirrorResponse = client.post("$baseUrl/wp-admin/admin-ajax.php", newHeaders, body)

        // Response is a JSON array of HTML fragments; this mirror's fragment
        // sits at index (optionNumber - 1).
        val optionIndex = optionNumber.toIntOrNull() ?: return emptyList()
        val fragment = mirrorResponse.parseAs<List<String>>().getOrNull(optionIndex - 1)?.takeUnless { it.isBlank() }
            ?: return emptyList()

        val iframeSrc = Jsoup.parseBodyFragment(fragment, baseUrl).selectFirst("iframe")?.attr("abs:src")
            ?: return emptyList()

        val playerBody = client.get(iframeSrc).asJsoup().body().toString()

        val sourcesJson = SOURCES_ARRAY_REGEX.find(playerBody)?.groupValues?.get(1)
            ?: return emptyList()

        val sources = sourcesJson.parseAs<List<Source>>()
        if (sources.isEmpty()) return emptyList()

        return sources.flatMap { source ->
            val file = source.file.replace("\\/", "/")
            val label = source.label
            val type = source.type

            val fallback = listOf(
                Video(
                    videoUrl = file,
                    videoTitle = if (label != null) "${hoster.hosterName} - $label" else hoster.hosterName,
                    headers = headers,
                    initialized = true,
                ),
            )

            if (type == "hls" || file.contains(".m3u8")) {
                runCatching {
                    playlistUtils.extractFromHls(
                        playlistUrl = file,
                        referer = baseUrl,
                        videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
                    )
                }.getOrNull()?.takeIf { it.isNotEmpty() } ?: fallback
            } else {
                fallback
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_VIDEO_QUALITY_KEY, PREF_VIDEO_QUALITY_DEFAULT)
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle.contains(quality)) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // Search

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val selectedGenre = filters
            .filterIsInstance<GenreList>()
            .firstOrNull()
            ?.state
            ?.firstOrNull { it.state }

        val response = if (query.isNotEmpty()) {
            client.get("$baseUrl/page/$page/?s=${query.replace(QUERY_REGEX, " ")}")
        } else if (selectedGenre != null) {
            val genreSlug = selectedGenre.id
            client.get("$baseUrl/genre/$genreSlug/${if (page > 1) "page/$page/" else ""}")
        } else {
            val parameters = getSearchParameters(filters)
            client.get("$baseUrl/?$parameters")
        }

        val document = response.asJsoup()
        return AnimesPage(animeListFromDocument(document), hasNextPage(document))
    }

    // Details

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) {
            detailsParse(
                client.get(getAnimeUrl(anime), headers),
            ).apply {
                url = anime.url

                // Never retain a thumbnail from a different anime.
                if (thumbnail_url.isNullOrBlank()) {
                    thumbnail_url = null
                }

                android.util.Log.e(
                    "HG_THUMB",
                    "ANIME: ${anime.title} | URL: ${anime.url} | POSTER: $thumbnail_url",
                )
            }
        } else {
            anime
        }

        // TEMPORARY THUMBNAIL REQUEST TEST
        val imageUrl = updatedAnime.thumbnail_url

        if (!imageUrl.isNullOrBlank()) {
            // Test 1: Current extension headers
            try {
                client.get(imageUrl, headers).use { response ->
                    android.util.Log.e(
                        "HG_IMAGE_TEST",
                        "WITH REFERER: HTTP ${response.code}",
                    )
                }
            } catch (e: Exception) {
                android.util.Log.e(
                    "HG_IMAGE_TEST",
                    "WITH REFERER FAILED: ${e.message}",
                )
            }

            // Test 2: No custom headers
            try {
                client.get(imageUrl).use { response ->
                    android.util.Log.e(
                        "HG_IMAGE_TEST",
                        "WITHOUT REFERER: HTTP ${response.code}",
                    )
                }
            } catch (e: Exception) {
                android.util.Log.e(
                    "HG_IMAGE_TEST",
                    "WITHOUT REFERER FAILED: ${e.message}",
                )
            }
        }

        val updatedEpisodes = if (fetchEpisodes) {
            fetchEpisodeList(updatedAnime)
        } else {
            episodes
        }

        return SAnimeUpdate(
            anime = updatedAnime,
            episodes = updatedEpisodes,
        )
    }

    private fun extractThumbnail(document: Document): String? {
        val posterRegex = Regex(
            """posterImage\s*:\s*["']([^"']+)["']""",
        )

        return document.select("script")
            .asSequence()
            .mapNotNull { script ->
                posterRegex.find(script.data())
                    ?.groupValues
                    ?.get(1)
            }
            .firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun detailsParse(response: Response): SAnime {
        val document = response.asJsoup()

        document.select("img").forEachIndexed { index, img ->
            android.util.Log.e(
                "HG_IMG_HTML",
                "IMAGE $index: ${img.outerHtml()}",
            )
        }

        android.util.Log.e(
            "HG_PAGE",
            "REQUESTED: ${response.request.url}\n" +
                "FINAL: ${response.request.url}\n" +
                "TITLE: ${document.title()}\n" +
                "PRELOAD: ${document.selectFirst("link[rel=preload][as=image]")?.attr("href")}",
        )

        // Image-related metadata
        document.select(
            "meta[property*=image], " +
                "meta[name*=image], " +
                "link[rel=image_src], " +
                "link[rel=preload][as=image]",
        ).forEach {
            android.util.Log.e(
                "HG_IMAGE_META",
                it.outerHtml(),
            )
        }

// Elements whose HTML contains the anime's title
        document.getAllElements()
            .filter {
                it.outerHtml().contains(
                    "Futanari Jinja Wa Otome Ochinpo Soudansho",
                    ignoreCase = true,
                )
            }
            .forEach {
                android.util.Log.e(
                    "HG_IMAGE_MATCH",
                    it.outerHtml(),
                )
            }

        // Image-related attributes, including lazy-loaded images
        document.select("*").forEach { element ->
            element.attributes().forEach { attribute ->
                if (
                    attribute.key.contains("image", true) ||
                    attribute.key.contains("poster", true) ||
                    attribute.key.contains("src", true)
                ) {
                    val value = attribute.value
                    if (
                        value.contains("Futanari", true) ||
                        value.contains("hgasm1.com", true)
                    ) {
                        android.util.Log.e(
                            "HG_IMAGE_ATTR",
                            "${element.tagName()} ${attribute.key}=$value",
                        )
                    }
                }
            }
        }

        val title = sequenceOf(
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.selectFirst("meta[name=twitter:title]")?.attr("content"),
            document.selectFirst(".data h1.title")?.text(),
            document.selectFirst("h1#title")?.text(),
            document.selectFirst("h1.entry-title")?.text(),
            document.selectFirst("article h1")?.text(),
        )
            .map { it?.trim().orEmpty() }
            .firstOrNull { it.isNotBlank() }
            ?.substringBefore(" | ")
            ?.substringBefore(" - ")
            ?: document.title()

        val description = document.selectFirst(
            ".dsc-desc, .entry-content, .post-content, .description, .desc",
        )?.text()?.trim().orEmpty()

        val genres = document.select(
            ".dsc-genres a, .genres a, .gen a",
        ).joinToString(", ") { it.text().trim() }

        return SAnime.create().apply {
            this.title = title
            thumbnail_url = extractThumbnail(document)

            android.util.Log.e(
                "HG_DETAILS",
                "IMAGE PRELOADS: ${
                    document.select("link[rel=preload][as=image]")
                        .eachAttr("href")
                }",
            )

            android.util.Log.e(
                "HG_DETAILS",
                "EXTRACTED THUMBNAIL: $thumbnail_url",
            )

            this.description = description
            genre = genres
            status = parseStatus(document)
        }
    }

    private fun parseStatus(document: Document): Int = if (document.select("span.dsc-chip.is-airing").isNotEmpty()) SAnime.ONGOING else SAnime.COMPLETED

    // Latest

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page == 1) {
            "$baseUrl/hentai/new-hentai-release/"
        } else {
            "$baseUrl/hentai/new-hentai-release/page/$page/"
        }

        val document = client.get(url).asJsoup()

        return AnimesPage(
            animeListFromDocument(document),
            hasNextPage(document),
        )
    }

    // Settings

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = PREF_SERVER_TITLE
            entries = PREF_SERVER_ENTRIES
            entryValues = PREF_SERVER_VALUES
            setDefaultValue("mi-2")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }

        val preferredQualityPref = ListPreference(screen.context).apply {
            key = PREF_VIDEO_QUALITY_KEY
            title = PREF_VIDEO_QUALITY_TITLE
            entries = PREF_VIDEO_QUALITY_ENTRIES
            entryValues = PREF_VIDEO_QUALITY_VALUES
            setDefaultValue(PREF_VIDEO_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(preferredQualityPref)
        screen.addPreference(videoQualityPref)
    }

    // Filters

    internal class Genre(val id: String) : AnimeFilter.CheckBox(id)
    private class GenreList(genres: List<Genre>) : AnimeFilter.Group<Genre>("Genre", genres)
    private fun getGenres() = listOf(
        Genre("3D"),
        Genre("Action"),
        Genre("Adventure"),
        Genre("Ahegao"),
        Genre("Anal"),
        Genre("Animal Ears"),
        Genre("Beastiality"),
        Genre("Blackmail"),
        Genre("Boobjob"),
        Genre("Blowjob"),
        Genre("Bondage"),
        Genre("Brainwashed"),
        Genre("Bukakke"),
        Genre("Cat Girl"),
        Genre("Comedy"),
        Genre("Cosplay"),
        Genre("Creampie"),
        Genre("Cross-dressing"),
        Genre("Dark Skin"),
        Genre("DeepThroat"),
        Genre("Demons"),
        Genre("Doctor"),
        Genre("Double Penatration"),
        Genre("Drama"),
        Genre("Dubbed"),
        Genre("Ecchi"),
        Genre("Elf"),
        Genre("Eroge"),
        Genre("Facesitting"),
        Genre("Facial"),
        Genre("Fantasy"),
        Genre("Female Doctor"),
        Genre("Female Teacher"),
        Genre("Femdom"),
        Genre("Footjob"),
        Genre("Futanari"),
        Genre("Gangbang"),
        Genre("Gore"),
        Genre("Gyaru"),
        Genre("Harem"),
        Genre("Historical"),
        Genre("Horny Slut"),
        Genre("Housewife"),
        Genre("Humiliation"),
        Genre("Incest"),
        Genre("Inflation"),
        Genre("Internal Cumshot"),
        Genre("Lactation"),
        Genre("Large Breasts"),
        Genre("Lolicon"),
        Genre("Magical Girls"),
        Genre("Maid"),
        Genre("Martial Arts"),
        Genre("Megane"),
        Genre("MILF"),
        Genre("Mind Break"),
        Genre("Molestation"),
        Genre("Non-Japanese"),
        Genre("NTR"),
        Genre("Nuns"),
        Genre("Nurses"),
        Genre("Office Ladies"),
        Genre("Police"),
        Genre("POV"),
        Genre("Pregnant"),
        Genre("Princess"),
        Genre("Public Sex"),
        Genre("Rape"),
        Genre("Rim job"),
        Genre("Romance"),
        Genre("Scat"),
        Genre("School Girls"),
        Genre("Sci-Fi"),
        Genre("Shimapan"),
        Genre("Short"),
        Genre("Shoutacon"),
        Genre("Slaves"),
        Genre("Sports"),
        Genre("Squirting"),
        Genre("Stocking"),
        Genre("Strap-on"),
        Genre("Strapped On"),
        Genre("Succubus"),
        Genre("Super Power"),
        Genre("Supernatural"),
        Genre("Swimsuit"),
        Genre("Tentacles"),
        Genre("Three some"),
        Genre("Tits Fuck"),
        Genre("Torture"),
        Genre("Toys"),
        Genre("Train Molestation"),
        Genre("Tsundere"),
        Genre("Uncensored"),
        Genre("Urination"),
        Genre("Vampire"),
        Genre("Vanilla"),
        Genre("Virgins"),
        Genre("Widow"),
        Genre("X-Ray"),
        Genre("Yuri"),
    )

    private data class Order(val name: String, val id: String)
    private class OrderList(Orders: Array<String>) : AnimeFilter.Select<String>("Order", Orders)
    private val orderName = getOrder().map {
        it.name
    }.toTypedArray()
    private fun getOrder() = listOf(
        Order("Weekly Views", "weekly"),
        Order("Monthly Views", "monthly"),
        Order("Alltime Views", "alltime"),
        Order("A-Z", "alphabet"),
        Order("Rating", "rating"),

    )

    private fun getSearchParameters(filters: AnimeFilterList): String {
        var totalstring = ""
        var sortBy = ""

        filters.forEach { filter ->
            when (filter) {
                is OrderList -> {
                    sortBy = getOrder()[filter.state].id
                }
                else -> {}
            }
        }

        return "$totalstring&submit=Submit&filter=$sortBy"
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Ignored if using Text Search"),
        AnimeFilter.Separator(),
        OrderList(orderName),
        GenreList(getGenres()),
    )

    companion object {
        private const val PREF_VIDEO_QUALITY_KEY = "preferred_video_quality"
        private const val PREF_VIDEO_QUALITY_TITLE = "Preferred quality"
        private val PREF_VIDEO_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p")
        private val PREF_VIDEO_QUALITY_VALUES = arrayOf("1080p", "720p", "480p")
        private const val PREF_VIDEO_QUALITY_DEFAULT = "1080p"
        private const val PREF_SERVER_KEY = "preferred_video_server"
        private const val PREF_SERVER_TITLE = "Preferred video server"
        private val PREF_SERVER_ENTRIES = arrayOf("Mirror 1", "Mirror 2", "Mirror 3")
        private val PREF_SERVER_VALUES = arrayOf("mi-1", "mi-2", "mi-3")
        private val EPISODE_NUMBER_REGEX = Regex("Episode (\\d+\\.?\\d*)")
        private val EPISODE_DATE_FORMAT = SimpleDateFormat("MMM dd, yyyy", Locale.US)
        private val SOURCES_ARRAY_REGEX = Regex("sources:\\s*(\\[.+?\\])", RegexOption.DOT_MATCHES_ALL)
        private val QUERY_REGEX = Regex("[\\W]")
    }
}
