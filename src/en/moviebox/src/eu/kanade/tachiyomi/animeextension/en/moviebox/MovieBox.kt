package eu.kanade.tachiyomi.animeextension.en.moviebox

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
 * MovieBox (themoviebox.xyz), fresh implementation by us, 2026-12-17.
 * See NOTES.md. Anime + movie/TV, FREE content only, always.
 *
 * Talks to the same web BFF JSON API the site's own player uses
 * (h5-api.aoneroom.com/wefeed-h5api-bff) as an anonymous guest: a
 * short-lived guest token (~5 min) is harvested from the home call's
 * x-user header, refreshed proactively, and retried once on auth
 * failure. No login, no credentials, no premium unlocking: locked
 * seasons/episodes/streams in the guest response are hidden or
 * refused at both the episode-list and play layers.
 */
@Source
abstract class MovieBox :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()
    private val api = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val host: String
        get() = baseUrl.toHttpUrl().host

    @Volatile private var guestToken: String? = null
    @Volatile private var tokenAtMs: Long = 0
    @Volatile private var playerDomain: String? = null
    @Volatile private var playerDomainAtMs: Long = 0

    override val supportsLatest = true

    override fun headersBuilder() = Headers.Builder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "$baseUrl/")

    // ============================ Guest token =============================
    private fun captureToken(headers: Headers) {
        val xUser = headers["x-user"] ?: return
        val token = runCatching {
            (xUser.parseAs<JsonElement>() as? JsonObject)
                ?.let { (it["token"] as? JsonPrimitive)?.content }
        }.getOrNull() ?: Regex(""""token"\s*:\s*"([^"]+)"""")
            .find(xUser)?.groupValues?.get(1)
        if (!token.isNullOrBlank()) {
            guestToken = token
            tokenAtMs = System.currentTimeMillis()
        }
    }

    private suspend fun harvestToken() {
        // Minimal headers: browser fingerprint headers and stale cookies
        // are known to suppress guest-token issuance.
        val headers = Headers.Builder()
            .add("Referer", "$baseUrl/")
            .build()
        client.get("$api/home?host=$host", headers, ensureSuccess = false)
            .use { captureToken(it.headers) }
    }

    private suspend fun token(force: Boolean = false): String? {
        val stale = System.currentTimeMillis() - tokenAtMs > 240_000
        if (force || guestToken == null || stale) harvestToken()
        return guestToken
    }

    private suspend fun apiGet(path: String, referer: String = "$baseUrl/"): JsonObject {
        suspend fun attempt(forceToken: Boolean): Pair<Int, JsonObject?> {
            val headers = Headers.Builder()
                .add("Accept", "application/json")
                .add("Referer", referer)
                .apply { token(forceToken)?.let { add("Authorization", "Bearer $it") } }
                .build()
            return client.get("$api$path", headers, ensureSuccess = false).use { r ->
                captureToken(r.headers)
                val body = r.body.string()
                r.code to runCatching { body.parseAs<JsonElement>() as? JsonObject }
                    .getOrNull()
            }
        }
        var (code, root) = attempt(false)
        if (code == 401 || code == 400) {
            guestToken = null
            val retry = attempt(true)
            code = retry.first
            root = retry.second
        }
        if (code == 429) throw Exception("MovieBox rate limited us; try again shortly.")
        return root ?: throw Exception("MovieBox API error (HTTP $code)")
    }

    private suspend fun apiPost(path: String, json: String): JsonObject {
        val headers = Headers.Builder()
            .add("Accept", "application/json")
            .add("Content-Type", "application/json")
            .add("Referer", "$baseUrl/")
            .apply { token()?.let { add("Authorization", "Bearer $it") } }
            .build()
        return client.post(
            "$api$path",
            headers,
            json.toRequestBody("application/json".toMediaType()),
            ensureSuccess = false,
        ).use { r ->
            captureToken(r.headers)
            r.body.string().parseAs<JsonElement>() as? JsonObject
                ?: throw Exception("MovieBox API error (HTTP ${r.code})")
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray =
        (this[key] as? JsonArray) ?: JsonArray(emptyList())
    private fun JsonObject.str(vararg keys: String): String? =
        keys.firstNotNullOfOrNull {
            (this[it] as? JsonPrimitive)?.content
                ?.takeIf { s -> s.isNotBlank() && s != "null" }
        }
    private fun JsonObject.int(vararg keys: String): Int? =
        str(*keys)?.toDoubleOrNull()?.toInt()
    private fun JsonObject.bool(vararg keys: String): Boolean =
        str(*keys)?.lowercase() in setOf("true", "1")

    private fun subjectToAnime(s: JsonObject): SAnime? {
        val path = s.str("detailPath") ?: return null
        val name = s.str("title") ?: return null
        return SAnime.create().apply {
            url = path
            title = name
            thumbnail_url = s.obj("cover")?.str("url") ?: s.str("cover", "image")
            description = s.str("description", "intro", "synopsis")
            genre = s.str("genre", "genres")
        }
    }

    // ============================== Catalog ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val data = apiGet("/home?host=$host").obj("data") ?: return AnimesPage(emptyList(), false)
        val seen = mutableSetOf<String>()
        val all = mutableListOf<SAnime>()
        for (rowEl in data.arr("operatingList")) {
            val row = rowEl as? JsonObject ?: continue
            val subjects = mutableListOf<JsonObject>()
            row.obj("banner")?.arr("items")?.forEach { item ->
                ((item as? JsonObject)?.obj("subject"))?.let(subjects::add)
            }
            row.arr("subjects").forEach { (it as? JsonObject)?.let(subjects::add) }
            for (s in subjects) {
                val anime = subjectToAnime(s) ?: continue
                if (seen.add(anime.url)) all += anime
            }
        }
        val perPage = 24
        val slice = all.drop((page - 1) * perPage).take(perPage)
        return AnimesPage(slice, page * perPage < all.size)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val trending = runCatching {
            val data = apiGet(
                "/subject/trending?host=$host&page=$page&perPage=24",
            ).obj("data")
            val items = (data?.arr("items")?.takeIf { it.isNotEmpty() }
                ?: data?.arr("list")).orEmpty()
            items.mapNotNull { (it as? JsonObject)?.let(::subjectToAnime) }
        }.getOrNull()
        if (!trending.isNullOrEmpty()) return AnimesPage(trending, true)
        return getPopularAnime(page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val escaped = query.trim().replace("\\", "\\\\").replace("\"", "\\\"")
        val data = apiPost(
            "/subject/search?host=$host",
            """{"keyword":"$escaped","page":$page,"perPage":24}""",
        ).obj("data")
        val items = (data?.arr("items")?.takeIf { it.isNotEmpty() }
            ?: data?.arr("list")).orEmpty()
        val total = data?.obj("pager")?.int("totalCount") ?: 0
        return AnimesPage(
            items.mapNotNull { (it as? JsonObject)?.let(::subjectToAnime) },
            page * 24 < total,
        )
    }

    // ============================== Details ===============================
    override fun getAnimeUrl(anime: SAnime): String =
        "$baseUrl/movies/${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val data = apiGet("/detail?host=$host&detailPath=${anime.url}")
            .obj("data") ?: throw Exception("No details returned")
        val subject = data.obj("subject") ?: JsonObject(emptyMap())
        val subjectId = subject.str("subjectId") ?: ""
        val seasons = data.obj("resource")?.arr("seasons").orEmpty()
            .mapNotNull { it as? JsonObject }

        var hiddenLocked = 0
        val eps = mutableListOf<SEpisode>()
        if (fetchEpisodes) {
            if (seasons.isEmpty() || subject.int("subjectType") == 1) {
                eps += SEpisode.create().apply {
                    url = "${anime.url}|$subjectId|0|0"
                    name = "Movie"
                    episode_number = 1f
                }
            } else {
                var flat = 0
                for (season in seasons) {
                    val se = season.int("se", "season") ?: 1
                    if (season.bool("vipLocked", "vip_locked", "locked")) {
                        hiddenLocked += season.int("maxEp") ?: 0
                        continue
                    }
                    val cap = season.int(
                        "freeNum", "free_num", "freeEpisodes", "free_episodes",
                    )
                    val numbers = episodeNumbers(season)
                    for (ep in numbers) {
                        if (cap != null && ep > cap) {
                            hiddenLocked++
                            continue
                        }
                        flat++
                        eps += SEpisode.create().apply {
                            url = "${anime.url}|$subjectId|$se|$ep"
                            name = "Season $se Episode $ep"
                            episode_number = flat.toFloat()
                        }
                    }
                }
                eps.sortByDescending { it.episode_number }
            }
        }

        val updated = if (fetchDetails) {
            subjectToAnime(subject)?.apply {
                url = anime.url
                val note = if (hiddenLocked > 0) {
                    "\n\nFree only: $hiddenLocked episode(s) are not free " +
                        "for guests and are hidden."
                } else {
                    ""
                }
                description = (description.orEmpty() + note).trim()
                    .takeIf { it.isNotBlank() }
            } ?: anime
        } else {
            anime
        }
        return SAnimeUpdate(updated, if (fetchEpisodes) eps else episodes)
    }

    private fun episodeNumbers(season: JsonObject): List<Int> {
        for (key in listOf("allEp", "episodes", "episodeList")) {
            val arr = season.arr(key)
            if (arr.isNotEmpty()) {
                return arr.mapNotNull { el ->
                    when (el) {
                        is JsonPrimitive -> el.content.toIntOrNull()
                        is JsonObject -> el.int("ep", "episode", "number")
                        else -> null
                    }
                }.sorted()
            }
        }
        val max = season.int("maxEp") ?: return emptyList()
        return (1..max).toList()
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val path = episode.url.split("|").firstOrNull()
        return if (path != null) "$baseUrl/movies/$path" else super.getEpisodeUrl(episode)
    }

    // ============================== Streams ===============================
    private suspend fun playerDomain(): String {
        val fresh = System.currentTimeMillis() - playerDomainAtMs < 300_000
        if (playerDomain != null && fresh) return playerDomain!!
        val domain = runCatching {
            val data = apiGet("/media-player/get-domain?host=$host")["data"]
            (data as? JsonPrimitive)?.content
                ?: (data as? JsonObject)?.str("domain", "url")
        }.getOrNull()
        playerDomain = domain?.trimEnd('/') ?: baseUrl
        playerDomainAtMs = System.currentTimeMillis()
        return playerDomain!!
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        if (parts.size < 4) throw Exception("Unrecognised episode url: ${episode.url}")
        val (detailPath, subjectId, se, ep) =
            listOf(parts[0], parts[1], parts[2], parts[3])
        val epNum = ep.toIntOrNull() ?: 0

        val domain = playerDomain()
        val referer = "$domain/spa/videoPlayPage/movies/$detailPath" +
            "?id=$subjectId&type=/movie/detail&detailSe=$se&detailEp=$ep&lang=en"
        val data = apiGet(
            "/subject/play?host=$host&subjectId=$subjectId&se=$se&ep=$ep" +
                "&detailPath=$detailPath",
            referer,
        ).obj("data") ?: throw Exception("No play data returned")

        // Free-only gate, defence in depth.
        if (data.bool("vipLocked", "vip_locked", "locked")) {
            throw Exception("This episode is premium-only and is not shown.")
        }
        val freeNum = data.int("freeNum", "free_num")
        if (freeNum != null && epNum > freeNum) {
            throw Exception("This episode is beyond the free guest limit.")
        }
        if (!data.bool("hasResource")) {
            throw Exception(
                if (data.bool("limited")) {
                    "Limited-free content is not available to guests right now."
                } else {
                    "No free stream available for this episode."
                },
            )
        }
        val maxRes = data.int("maxResolution")
        val limited = data.bool("limited")
        val headers = Headers.Builder()
            .add("Referer", "$domain/")
            .add("Origin", domain)
            .build()

        val tracks = captions(data, subjectId, detailPath)
        val videos = mutableListOf<Video>()
        fun addStream(url: String?, label: String, res: Int?) {
            if (url.isNullOrBlank()) return
            if (maxRes != null && res != null && res > maxRes) return
            videos += Video(
                videoUrl = url,
                videoTitle = label + if (limited) " - Limited Free" else "",
                headers = headers,
                subtitleTracks = tracks,
            )
        }
        for (el in data.arr("streams")) {
            val s = el as? JsonObject ?: continue
            if (s.bool("locked", "vipLocked")) continue
            val res = s.int("resolutions", "resolution", "quality")
            val format = s.str("format")?.uppercase() ?: "MP4"
            addStream(s.str("url"), "$format ${res?.let { "${it}p" } ?: ""}".trim(), res)
        }
        for ((key, label) in listOf("hls" to "HLS Auto", "dash" to "DASH Auto")) {
            for (el in data.arr(key)) {
                when (el) {
                    is JsonPrimitive -> addStream(el.content, label, null)
                    is JsonObject -> if (!el.bool("locked", "vipLocked")) {
                        addStream(el.str("url"), label, el.int("resolutions", "resolution"))
                    }
                    else -> Unit
                }
            }
        }
        if (videos.isEmpty()) throw Exception("No free streams in play response.")

        val qualityPref = preferences.getString(PREF_QUALITY, "highest") ?: "highest"
        val sorted = videos.sortedByDescending { v ->
            val res = Regex("""(\d+)p""").find(v.videoTitle)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 0
            if (qualityPref == "highest") res else -kotlin.math.abs(
                res - (qualityPref.removeSuffix("p").toIntOrNull() ?: res),
            )
        }
        return sorted.distinctBy { it.videoTitle to it.videoUrl }.toHosterList()
    }

    private suspend fun captions(
        playData: JsonObject,
        subjectId: String,
        detailPath: String,
    ): List<Track> {
        val first = playData.arr("streams").firstOrNull() as? JsonObject
            ?: return emptyList()
        val format = first.str("format") ?: return emptyList()
        val id = first.str("id") ?: return emptyList()
        return runCatching {
            val data = apiGet(
                "/subject/caption?host=$host&format=$format&id=$id" +
                    "&subjectId=$subjectId&detailPath=$detailPath",
            ).obj("data")
            data?.arr("captions").orEmpty().mapNotNull { el ->
                val c = el as? JsonObject ?: return@mapNotNull null
                val url = c.str("url") ?: return@mapNotNull null
                Track(url, c.str("lanName", "lan", "language") ?: "Subtitle")
            }
        }.getOrDefault(emptyList())
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY
            title = "Preferred quality"
            entries = arrayOf("Highest", "1080p", "720p", "480p", "360p")
            entryValues = arrayOf("highest", "1080p", "720p", "480p", "360p")
            setDefaultValue("highest")
            summary = "%s"
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_QUALITY = "moviebox_preferred_quality"
    }
}
