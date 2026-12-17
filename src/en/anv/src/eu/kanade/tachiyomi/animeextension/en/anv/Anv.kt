@file:OptIn(AnimiruOnly::class)

package eu.kanade.tachiyomi.animeextension.en.anv

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * ANV (anv.to), fresh implementation by us, 2026-12-17. See NOTES.md.
 *
 * Catalog/search/details come from the documented public wrapper over
 * anv.to data (the site's own browse/search are JS-rendered with no
 * public JSON shape). Playback uses the site's native flow learned by
 * reverse-engineering: loading the watch page mints a shiro_watch
 * session cookie, then POST /api/episode with the numeric id returns
 * SUB/DUB variants (Orange/Pear/Banana servers) with HLS sources and
 * subtitle tracks. Segments are disguised with image extensions, so
 * every video carries the demuxer args that let ffmpeg accept them.
 * No login, no captcha bypass, free content only.
 */
@Source
abstract class Anv :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()
    private val api = "https://shirayuki-anime-api-ruby.vercel.app/api/v2/anv"

    override val supportsLatest = true

    override fun headersBuilder() = Headers.Builder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    // ============================== Catalog ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val data = client.get(api).parseAs<JsonObject>()["data"] as? JsonObject
        val items = (data?.get("trending") as? JsonArray)
            ?.takeIf { it.isNotEmpty() }
            ?: (data?.get("hero") as? JsonArray)
            ?: JsonArray(emptyList())
        return AnimesPage(items.mapNotNull { (it as? JsonObject)?.toSAnime() }, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return browse(page)
        val url = "$api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("page", page.toString())
            .build()
        return pageOf(url.toString())
    }

    private suspend fun browse(page: Int): AnimesPage =
        pageOf("$api/browse?page=$page")

    private suspend fun pageOf(url: String): AnimesPage {
        val data = client.get(url).parseAs<JsonObject>()["data"] as? JsonObject
        val results = (data?.get("results") as? JsonArray).orEmpty()
        val hasNext = ((data?.get("pageInfo") as? JsonObject)
            ?.get("hasNextPage") as? JsonPrimitive)?.content == "true"
        return AnimesPage(
            results.mapNotNull { (it as? JsonObject)?.toSAnime() },
            hasNext,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonObject.toSAnime(): SAnime? {
        val slug = str("id") ?: return null
        val name = str("title") ?: str("romajiTitle") ?: return null
        return SAnime.create().apply {
            url = slug
            title = name
            thumbnail_url = str("poster")
            description = str("description")
            genre = (this@toSAnime["genres"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.filter { it.isNotBlank() && it != "unknown" }
                ?.joinToString()
            status = when (str("status")?.uppercase()) {
                "RELEASING", "ONGOING" -> SAnime.ONGOING
                "FINISHED", "COMPLETED" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Details ===============================
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/${anime.url}"

    private suspend fun details(slug: String): JsonObject =
        client.get("$api/anime/$slug").parseAs<JsonObject>()["data"] as? JsonObject
            ?: throw Exception("No details returned for $slug")

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val data = details(anime.url)
        val updated = if (fetchDetails) {
            data.toSAnime()?.apply { url = anime.url } ?: anime
        } else {
            anime
        }
        val eps = if (fetchEpisodes) {
            (data["episodesList"] as? JsonArray).orEmpty()
                .mapNotNull { el ->
                    val ep = el as? JsonObject ?: return@mapNotNull null
                    val num = ep.str("number")?.toFloatOrNull()
                        ?: return@mapNotNull null
                    SEpisode.create().apply {
                        url = "${anime.url}|${num.toInt()}"
                        name = ep.str("title")
                            ?.let { "Episode ${num.toInt()}: $it" }
                            ?: "Episode ${num.toInt()}"
                        episode_number = num
                    }
                }
                .sortedByDescending { it.episode_number }
        } else {
            episodes
        }
        return SAnimeUpdate(updated, eps)
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val parts = episode.url.split("|", limit = 2)
        return if (parts.size == 2) {
            "$baseUrl/anime/${parts[0]}-episode-${parts[1]}"
        } else {
            super.getEpisodeUrl(episode)
        }
    }

    // ============================== Streams ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|", limit = 2)
        val slug = parts.getOrNull(0)
        val number = parts.getOrNull(1)?.toIntOrNull()
        if (slug == null || number == null) {
            throw Exception("Unrecognised episode url: ${episode.url}")
        }
        val videos = nativeVideos(slug, number)
        if (videos.isEmpty()) {
            throw Exception(
                "No playable SUB/DUB sources returned for this episode. " +
                    "The anv session or API may be down; try again later.",
            )
        }
        return sortByPreferences(videos).toHosterList()
    }

    private suspend fun nativeVideos(slug: String, number: Int): List<Video> {
        val anvId = details(slug).str("anvId")?.toLongOrNull() ?: return emptyList()
        val watchUrl = "$baseUrl/anime/$slug-episode-$number"

        // The watch page mints the shiro_watch cookie /api/episode needs.
        val navHeaders = Headers.Builder()
            .add("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .add("Accept-Language", "en-US,en;q=0.9")
            .add("Referer", "$baseUrl/")
            .add("Sec-Fetch-Dest", "document")
            .add("Sec-Fetch-Mode", "navigate")
            .add("Sec-Fetch-Site", "none")
            .build()
        val cookie = client.get(watchUrl, navHeaders, ensureSuccess = false)
            .use { response ->
                response.headers("Set-Cookie").firstNotNullOfOrNull { header ->
                    Regex("""shiro_watch=([^;,]+)""").find(header)
                        ?.groupValues?.get(1)
                }?.let { "shiro_watch=$it" }
            } ?: return emptyList()

        val prefer = (preferences.getString(PREF_VERSION, "SUB") ?: "SUB").lowercase()
        val body = """{"anilistId":$anvId,"malId":null,"episode":$number,""" +
            """"first":true,"prefer":"$prefer"}"""
        val apiHeaders = Headers.Builder()
            .add("Accept", "application/json")
            .add("Content-Type", "application/json")
            .add("Cookie", cookie)
            .add("Origin", baseUrl)
            .add("Referer", watchUrl)
            .add("Sec-Fetch-Dest", "empty")
            .add("Sec-Fetch-Mode", "cors")
            .add("Sec-Fetch-Site", "same-origin")
            .build()
        val root = client.post(
            "$baseUrl/api/episode",
            apiHeaders,
            body.toRequestBody("application/json".toMediaType()),
            ensureSuccess = false,
        ).use { it.body.string() }
            .let { runCatching { it.parseAs<JsonElement>() }.getOrNull() }
            as? JsonObject ?: return emptyList()
        if (root.str("status") != "ready") return emptyList()

        val streamHeaders = Headers.Builder()
            .add("Cookie", cookie)
            .add("Origin", baseUrl)
            .add("Referer", watchUrl)
            .build()

        val masters = mutableListOf<Video>()
        for (variantEl in (root["variants"] as? JsonArray).orEmpty()) {
            val variant = variantEl as? JsonObject ?: continue
            val variantId = variant.str("id")?.uppercase() ?: "SUB"
            for (sourceEl in (variant["sources"] as? JsonArray).orEmpty()) {
                val source = sourceEl as? JsonObject ?: continue
                val raw = source.str("url") ?: continue
                val url = if (raw.startsWith("http")) raw else "$baseUrl$raw"
                val label = source.str("label") ?: "HLS"
                val tracks = (source["tracks"] as? JsonArray).orEmpty()
                    .mapNotNull { trackEl ->
                        val track = trackEl as? JsonObject ?: return@mapNotNull null
                        val src = track.str("src") ?: return@mapNotNull null
                        Track(
                            if (src.startsWith("http")) src else "$baseUrl$src",
                            track.str("label") ?: track.str("language")
                                ?: "Subtitle",
                        )
                    }
                    .distinctBy { it.url to it.lang }
                masters += video(url, "$variantId - $label Auto", streamHeaders, tracks)
            }
        }

        val expanded = mutableListOf<Video>()
        for (master in masters) {
            expanded += master
            expanded += expandQualities(master, streamHeaders)
        }
        return expanded.distinctBy { it.videoTitle to it.videoUrl }
    }

    private fun video(
        url: String,
        title: String,
        headers: Headers,
        tracks: List<Track>,
    ) = Video(
        videoUrl = url,
        videoTitle = title,
        headers = headers,
        subtitleTracks = tracks,
        mpvArgs = MPV_ARGS,
        ffmpegStreamArgs = FFMPEG_ARGS,
    )

    /** Expose each HLS rendition as its own quality option. */
    private suspend fun expandQualities(
        master: Video,
        headers: Headers,
    ): List<Video> {
        if (!master.videoUrl.contains(".m3u8")) return emptyList()
        val playlist = runCatching {
            client.get(master.videoUrl, headers, ensureSuccess = false)
                .use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        if ("#EXT-X-STREAM-INF" !in playlist) return emptyList()

        val base = master.videoUrl.substringBeforeLast('/') + "/"
        val out = mutableListOf<Video>()
        var pending: String? = null
        for (line in playlist.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                // NAME is truthful; RESOLUTION height can lie on anv.
                pending = Regex("""NAME="(\d+p)"""").find(line)?.groupValues?.get(1)
                    ?: Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.let { "${it}p" }
            } else if (!line.startsWith("#") && pending != null) {
                val url = when {
                    line.startsWith("http") -> line
                    line.startsWith("/") -> "$baseUrl$line"
                    else -> base + line
                }
                out += video(
                    url,
                    "${master.videoTitle.removeSuffix(" Auto")} $pending",
                    headers,
                    master.subtitleTracks,
                )
                pending = null
            }
        }
        return out.sortedByDescending {
            Regex("""(\d+)p$""").find(it.videoTitle)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 0
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        fun listPref(
            key: String,
            title: String,
            entries: Array<String>,
            values: Array<String>,
            def: String,
        ) {
            ListPreference(screen.context).apply {
                this.key = key
                this.title = title
                this.entries = entries
                entryValues = values
                setDefaultValue(def)
                summary = "%s"
            }.also(screen::addPreference)
        }
        listPref(PREF_VERSION, "Preferred version",
            arrayOf("Sub", "Dub"), arrayOf("SUB", "DUB"), "SUB")
        listPref(PREF_SERVER, "Preferred server",
            arrayOf("Orange", "Pear", "Banana"),
            arrayOf("Orange", "Pear", "Banana"), "Orange")
        listPref(PREF_QUALITY, "Preferred quality",
            arrayOf("Highest", "1080p", "720p", "480p", "360p", "Auto"),
            arrayOf("highest", "1080p", "720p", "480p", "360p", "Auto"),
            "highest")
        listPref(PREF_SUBTITLE, "Preferred subtitle language",
            arrayOf("English", "Any"), arrayOf("English", "Any"), "English")
    }

    private fun sortByPreferences(videos: List<Video>): List<Video> {
        val version = preferences.getString(PREF_VERSION, "SUB") ?: "SUB"
        val server = preferences.getString(PREF_SERVER, "Orange") ?: "Orange"
        val quality = preferences.getString(PREF_QUALITY, "highest") ?: "highest"
        val subtitle = preferences.getString(PREF_SUBTITLE, "English") ?: "English"
        fun qualityRank(title: String): Int {
            val height = Regex("""(\d+)p$""").find(title)?.groupValues?.get(1)
                ?.toIntOrNull()
            return when {
                quality == "highest" -> -(height ?: 0)
                title.endsWith(quality) -> 0
                height != null -> 1
                else -> 2
            }
        }
        return videos.map { v ->
            if (subtitle == "Any") {
                v
            } else {
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = v.headers,
                    subtitleTracks = v.subtitleTracks.sortedByDescending {
                        it.lang.contains(subtitle, ignoreCase = true)
                    },
                    mpvArgs = MPV_ARGS,
                    ffmpegStreamArgs = FFMPEG_ARGS,
                )
            }
        }.sortedWith(
            compareBy(
                { !it.videoTitle.startsWith(version) },
                { !it.videoTitle.contains(server, ignoreCase = true) },
                { qualityRank(it.videoTitle) },
            ),
        )
    }

    companion object {
        private const val PREF_VERSION = "anv_preferred_version"
        private const val PREF_SERVER = "anv_preferred_server"
        private const val PREF_QUALITY = "anv_preferred_quality"
        private const val PREF_SUBTITLE = "anv_preferred_subtitle"

        // anv disguises HLS segments as .png/.jpg etc; ffmpeg rejects
        // those extensions unless told to accept all segment extensions.
        private val MPV_ARGS = listOf(
            "demuxer-lavf-o" to "extension_picky=0",
            "demuxer-lavf-o" to "allowed_segment_extensions=ALL",
        )
        private val FFMPEG_ARGS = listOf(
            "extension_picky" to "0",
            "allowed_segment_extensions" to "ALL",
        )
    }
}
