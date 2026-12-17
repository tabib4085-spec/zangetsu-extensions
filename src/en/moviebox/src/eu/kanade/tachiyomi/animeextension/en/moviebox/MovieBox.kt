package eu.kanade.tachiyomi.animeextension.en.moviebox

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

/**
 * MovieBox (themoviebox.xyz) - full catalog (anime + movie/TV), FREE content only.
 *
 * Talks to the same web BFF JSON API the site's web player uses
 * (h5-api.aoneroom.com/wefeed-h5api-bff), as documented by the MIT-licensed
 * faisaljs/Moviebox-API project. Endpoint shapes were adapted from that
 * documentation; this implementation is original. See NOTES.md.
 *
 * Free-only rule: this source only ever offers episodes/sources that the
 * guest (logged-out) response itself marks free. Gating fields honoured:
 * freeNum / free_episodes, limited, vipLocked / vip_locked, maxResolution.
 * There is no login, no premium unlocking and no bypass of any kind here:
 * when the guest response says an episode is not free, it is hidden or
 * refused, full stop.
 *
 * Language dubs are separate subjects upstream ("Title [Hindi]" etc.) and
 * are kept as separate entries, exactly as the site models them.
 */
@Source
abstract class MovieBox : AniSource() {
    override val supportsLatest = true

    private val apiBase = "https://h5-api.aoneroom.com/wefeed-h5api-bff"

    /** Host value sent to the BFF; follows the selected mirror. */
    private val host: String
        get() = runCatching { baseUrl.toHttpUrl().host }.getOrDefault("themoviebox.xyz")

    override fun headersBuilder() = Headers
        .Builder()
        .add("Accept", "application/json")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)
        .add("X-Request-Lang", "en")

    // ============================ Guest token =============================
    // Documented guest flow: a plain GET /home?host=<host> with minimal
    // headers (User-Agent + Referer only; browser-fingerprint sec-fetch-*
    // headers reportedly block issuance) returns a guest JWT in the
    // `x-user` response header (JSON with a `token` field), sometimes also
    // as a `token=` cookie. The token is then sent as a Bearer token.
    // Stale tokens yield 401, or 400 with an "invalid token" message;
    // either way we drop it, re-harvest once and retry once.
    // UNVERIFIED from Android OkHttp - see NOTES.md.

    @Volatile
    private var guestToken: String? = null

    @Volatile
    private var guestTokenAt: Long = 0L
    private val tokenMutex = Mutex()

    // The guest JWT's `ext` claim is only ~5 minutes after `iat`
    // (verified 2026-12-17); after that the BFF answers search with
    // HTTP 400 "invalid token" while catalog calls may still work.
    // Refresh proactively instead of waiting for the 400.
    private fun cachedToken(): String? =
        guestToken?.takeIf { System.currentTimeMillis() - guestTokenAt < TOKEN_TTL_MS }

    private suspend fun token(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) cachedToken()?.let { return it }
        return tokenMutex.withLock {
            if (!forceRefresh) cachedToken()?.let { return@withLock it }
            val harvested = harvestToken()
            guestToken = harvested
            guestTokenAt = System.currentTimeMillis()
            harvested
        }
    }

    private suspend fun harvestToken(): String? = withContext(Dispatchers.IO) {
        val builder =
            Request
                .Builder()
                .url("$apiBase/home?host=$host&_t=${System.currentTimeMillis()}")
                .header("Referer", "$baseUrl/")
                .header("Cache-Control", "no-cache")
        headers["User-Agent"]?.let { builder.header("User-Agent", it) }
        runCatching {
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.header("x-user")?.let { xUser ->
                    runCatching {
                        Json.parseToJsonElement(xUser).jsonObject.str("token")
                    }.getOrNull()?.let { return@use it }
                }
                response
                    .headers("Set-Cookie")
                    .firstNotNullOfOrNull { cookie ->
                        Regex("""(?:^|;\s*)token=([^;]+)""").find(cookie)?.groupValues?.get(1)
                    }
            }
        }.getOrNull()
    }

    /** Capture a rotated guest token if the BFF sends one back. */
    private fun captureRotatedToken(response: Response) {
        val xUser = response.header("x-user") ?: return
        runCatching {
            Json.parseToJsonElement(xUser).jsonObject.str("token")
        }.getOrNull()?.let { guestToken = it }
    }

    // ============================== BFF calls =============================

    private data class RawResponse(
        val code: Int,
        val body: String,
    )

    private suspend fun rawCall(request: Request): RawResponse = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            captureRotatedToken(response)
            RawResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun isAuthFailure(raw: RawResponse): Boolean = raw.code == 401 || (raw.code == 400 && raw.body.contains("invalid token", ignoreCase = true))

    /**
     * One BFF request with guest auth. [path] is relative to [apiBase] and
     * may already carry a query string; the `host` param is appended.
     * Returns the parsed root object; payload lives under `data`.
     */
    private suspend fun bff(
        path: String,
        postBody: String? = null,
    ): JsonObject {
        suspend fun attempt(bearer: String?): RawResponse {
            val separator = if ('?' in path) '&' else '?'
            val builder =
                Request
                    .Builder()
                    .url("$apiBase$path${separator}host=$host")
                    .headers(headers)
            if (!bearer.isNullOrBlank()) builder.header("Authorization", "Bearer $bearer")
            if (postBody != null) {
                builder.post(postBody.toRequestBody("application/json".toMediaType()))
            }
            return rawCall(builder.build())
        }

        var raw = attempt(token())
        var retries = 0
        while (isAuthFailure(raw) && retries < 3) {
            guestToken = null
            guestTokenAt = 0L
            raw = attempt(token(forceRefresh = true))
            retries++
        }
        if (raw.code == 429) throw IOException("MovieBox rate limit (429), try again later")
        if (raw.code !in 200..299) throw IOException("MovieBox API HTTP ${raw.code}")
        return runCatching { Json.parseToJsonElement(raw.body).jsonObject }
            .getOrElse { throw IOException("MovieBox API returned non-JSON") }
    }

    private fun JsonObject.data(): JsonElement? = this["data"]

    // ============================== Popular ===============================
    // Home operating list: BANNER rows (banner.items[].subject) and
    // SUBJECTS_MOVIE / SUBJECTS_TV / SUBJECTS_ANIMATION rows (subjects[]).
    // Flattened + deduped by subjectId, sliced locally for paging.

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val items = homeItems()
        val from = (page - 1) * PAGE_SIZE
        if (from >= items.size) return AnimesPage(emptyList(), false)
        val slice = items.subList(from, minOf(from + PAGE_SIZE, items.size))
        return AnimesPage(slice, from + PAGE_SIZE < items.size)
    }

    private suspend fun homeItems(): List<SAnime> {
        val root = bff("/home")
        val operating = root.data()?.obj()?.arr("operatingList") ?: return emptyList()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<SAnime>()
        for (opElement in operating) {
            val op = opElement.obj() ?: continue
            when (op.str("type")) {
                "BANNER" -> {
                    op.obj("banner")?.arr("items")?.forEach { itemElement ->
                        val item = itemElement.obj() ?: return@forEach
                        val subject = item.obj("subject") ?: return@forEach
                        subject
                            .toSAnime(
                                fallbackTitle = item.str("title"),
                                fallbackCover = item.obj("image")?.str("url"),
                                fallbackPath = item.str("detailPath"),
                            )?.let { if (seen.add(it.url)) out.add(it) }
                    }
                }
                "SUBJECTS_MOVIE", "SUBJECTS_TV", "SUBJECTS_ANIMATION" -> {
                    op.arr("subjects")?.forEach { subjectElement ->
                        subjectElement.obj()?.toSAnime()?.let {
                            if (seen.add(it.url)) out.add(it)
                        }
                    }
                }
            }
        }
        return out
    }

    // =============================== Latest ===============================
    // /subject/trending?page&perPage is documented by public wrappers but
    // less firmly than home/search; fall back to the home feed on failure.

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val trending =
            runCatching {
                val root = bff("/subject/trending?page=$page&perPage=$PAGE_SIZE")
                parseSubjectList(root)
            }.getOrNull()
        if (!trending.isNullOrEmpty()) {
            return AnimesPage(trending, trending.size >= PAGE_SIZE)
        }
        return getPopularAnime(page)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val keyword = query.replace("\\", "\\\\").replace("\"", "\\\"")
        val root =
            bff(
                "/subject/search",
                postBody = """{"keyword":"$keyword","page":$page,"perPage":$PAGE_SIZE}""",
            )
        val items = parseSubjectList(root)
        val pager = root.data()?.obj()?.obj("pager")
        val total = pager?.int("totalCount") ?: root.data()?.obj()?.int("total")
        val hasNext =
            when {
                total != null -> page * PAGE_SIZE < total
                else -> items.size >= PAGE_SIZE
            }
        return AnimesPage(items, hasNext)
    }

    /** Search/trending payload: data.items[] (or data.list[]) of subjects. */
    private fun parseSubjectList(root: JsonObject): List<SAnime> {
        val data = root.data()?.obj() ?: return emptyList()
        val raw = data.arr("items") ?: data.arr("list") ?: return emptyList()
        return raw.mapNotNull { it.obj()?.toSAnime() }
    }

    private fun JsonObject.toSAnime(
        fallbackTitle: String? = null,
        fallbackCover: String? = null,
        fallbackPath: String? = null,
    ): SAnime? {
        val detailPath = str("detailPath") ?: fallbackPath ?: return null
        val title = str("title") ?: fallbackTitle ?: return null
        return SAnime.create().apply {
            url = detailPath
            this.title = title
            thumbnail_url = obj("cover")?.str("url") ?: fallbackCover
        }
    }

    // ========================= Details + episodes =========================

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/detail/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String {
        val parts = episode.url.split("|")
        return if (parts.size == 4) "$baseUrl/detail/${parts[0]}" else baseUrl
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val detail = fetchDetail(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) detail.toSAnime(anime.url) else anime,
            episodes = if (fetchEpisodes) detail.toEpisodes(anime.url) else episodes,
        )
    }

    private class Detail(
        val subject: JsonObject,
        val seasons: List<JsonObject>,
        val stars: List<String>,
    )

    private suspend fun fetchDetail(detailPath: String): Detail {
        val root = bff("/detail?detailPath=$detailPath")
        val data = root.data()?.obj() ?: throw IOException("MovieBox detail empty")
        val subject = data.obj("subject") ?: throw IOException("MovieBox detail has no subject")
        val seasons =
            data
                .obj("resource")
                ?.arr("seasons")
                ?.mapNotNull { it.obj() }
                ?: emptyList()
        val stars =
            data.arr("stars")?.mapNotNull { star ->
                star.obj()?.let { it.str("name") ?: it.str("starName") }
                    ?: (star as? JsonPrimitive)?.contentOrNull
            } ?: emptyList()
        return Detail(subject, seasons, stars)
    }

    private fun Detail.toSAnime(detailPath: String): SAnime {
        val s = subject
        val lockedNote = lockedEpisodesNote()
        return SAnime.create().apply {
            url = s.str("detailPath") ?: detailPath
            title = s.str("title") ?: "Unknown"
            thumbnail_url = s.obj("cover")?.str("url")
            author = stars.takeIf { it.isNotEmpty() }?.joinToString()
            genre =
                listOfNotNull(
                    s.str("genre") ?: s
                        .arr("genres")
                        ?.mapNotNull {
                            it.obj()?.str("name") ?: (it as? JsonPrimitive)?.contentOrNull
                        }?.joinToString(),
                    s.str("countryName") ?: s.str("country"),
                    s.str("language"),
                ).filter { it.isNotBlank() }.joinToString().ifBlank { null }
            status = if (seasons.isEmpty()) SAnime.COMPLETED else SAnime.UNKNOWN
            description =
                buildString {
                    val meta =
                        listOfNotNull(
                            s.str("releaseDate")?.take(4)?.let { "Year: $it" },
                            s.str("imdbRatingValue")?.let { "IMDb: $it" },
                            s.str("corner")?.let { "Badge: $it" },
                            when (s.int("subjectType")) {
                                1 -> "Type: Movie"
                                2 -> "Type: Series"
                                else -> null
                            },
                        )
                    if (meta.isNotEmpty()) append(meta.joinToString("  •  "), "\n\n")
                    append(
                        s.str("description") ?: s.str("intro") ?: s.str("synopsis") ?: "",
                    )
                    if (lockedNote != null) append("\n\n", lockedNote)
                }.trim().ifBlank { null }
        }
    }

    /**
     * Free-episode cap for a season, when the guest detail response states
     * one. Keys seen in public docs: freeNum (also free_episodes / free_num
     * in wrapper shapes). Null = not stated; the play-time gate still applies.
     */
    private fun JsonObject.freeCap(): Int? = int("freeNum") ?: int("free_num") ?: int("freeEpisodes") ?: int("free_episodes")

    private fun JsonObject.isVipLocked(): Boolean = bool("vipLocked") == true || bool("vip_locked") == true || bool("locked") == true

    private fun Detail.lockedEpisodesNote(): String? {
        var locked = 0
        for (season in seasons) {
            val total = season.episodeNumbers().size
            val cap = season.freeCap()
            when {
                season.isVipLocked() -> locked += total
                cap != null && cap < total -> locked += total - cap.coerceAtLeast(0)
            }
        }
        return if (locked > 0) {
            "Free only: $locked episode(s) are not free for guests and are hidden."
        } else {
            null
        }
    }

    /** Episode numbers in a season: allEp list when present, else 1..maxEp. */
    private fun JsonObject.episodeNumbers(): List<Int> {
        val allEp = arr("allEp") ?: arr("episodes") ?: arr("episodeList")
        if (allEp != null) {
            val numbers =
                allEp.mapNotNull { element ->
                    element.obj()?.let { it.int("ep") ?: it.int("episode") ?: it.int("number") }
                        ?: (element as? JsonPrimitive)?.intOrNull
                        ?: (element as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                }
            if (numbers.isNotEmpty()) return numbers.distinct().sorted()
        }
        val maxEp = int("maxEp") ?: int("episodeCount") ?: int("totalEpisodes") ?: 0
        return if (maxEp > 0) (1..maxEp).toList() else emptyList()
    }

    private fun Detail.toEpisodes(detailPath: String): List<SEpisode> {
        val subjectId =
            subject.str("subjectId")
                ?: subject.int("subjectId")?.toString()
                ?: throw IOException("MovieBox detail has no subjectId")
        val path = subject.str("detailPath") ?: detailPath

        // Movie (no seasons, or subjectType 1): single episode, se=0 ep=0.
        // A subject/season the guest response marks VIP-locked yields no
        // episodes at all - free only, never an unlock attempt.
        if (seasons.isEmpty() || subject.int("subjectType") == 1) {
            if (subject.isVipLocked()) return emptyList()
            return listOf(
                SEpisode.create().apply {
                    url = "$path|$subjectId|0|0"
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        // Series/anime: seasons flattened, season kept in the name.
        // Only episodes inside the guest free cap are listed.
        val episodes = mutableListOf<SEpisode>()
        var flatNumber = 0
        for (season in seasons.sortedBy { it.int("se") ?: it.int("season") ?: 0 }) {
            val se = season.int("se") ?: season.int("season") ?: continue
            if (season.isVipLocked()) continue
            val cap = season.freeCap()
            for (ep in season.episodeNumbers()) {
                if (cap != null && ep > cap) continue
                flatNumber++
                episodes.add(
                    SEpisode.create().apply {
                        url = "$path|$subjectId|$se|$ep"
                        name = "Season $se Episode $ep"
                        episode_number = flatNumber.toFloat()
                    },
                )
            }
        }
        return episodes.reversed()
    }

    // ============================ Video links =============================
    // GET /subject/play?subjectId&se&ep&detailPath with a player-domain
    // Referer. Player domain comes from /media-player/get-domain (rotates,
    // cached 5 min, refreshed once on failure). Response data carries
    // hasResource, streams[] (MP4 per resolution), hls[], dash[],
    // freeNum and limited.
    //
    // FREE-ONLY GATE (play time, defence in depth on top of episode
    // capping): refuse when the guest response marks this episode beyond
    // freeNum, VIP-locked, or limited with no resource; cap offered
    // resolutions at maxResolution when stated. Sources are only ever
    // what the guest response returned - nothing is unlocked or guessed.

    @Volatile
    private var playerDomain: String? = null

    @Volatile
    private var playerDomainExpiry: Long = 0L

    private suspend fun playerDomain(forceRefresh: Boolean = false): String {
        val cached = playerDomain
        if (!forceRefresh && cached != null && System.currentTimeMillis() < playerDomainExpiry) {
            return cached
        }
        val domain =
            runCatching {
                val root = bff("/media-player/get-domain")
                (root.data() as? JsonPrimitive)?.contentOrNull
                    ?: root.data()?.obj()?.str("domain")
            }.getOrNull()?.trimEnd('/') ?: baseUrl
        playerDomain = domain
        playerDomainExpiry = System.currentTimeMillis() + 5 * 60 * 1000L
        return domain
    }

    private fun playerReferer(
        domain: String,
        detailPath: String,
        subjectId: String,
        se: Int,
        ep: Int,
    ): String = "$domain/spa/videoPlayPage/movies/$detailPath" +
        "?id=$subjectId&type=/movie/detail&detailSe=$se&detailEp=$ep&lang=en"

    private suspend fun play(
        detailPath: String,
        subjectId: String,
        se: Int,
        ep: Int,
    ): Pair<JsonObject, String> {
        suspend fun attempt(
            domain: String,
            bearer: String?,
        ): RawResponse {
            val referer = playerReferer(domain, detailPath, subjectId, se, ep)
            val builder =
                Request
                    .Builder()
                    .url(
                        "$apiBase/subject/play?subjectId=$subjectId&se=$se&ep=$ep" +
                            "&detailPath=$detailPath&host=$host",
                    ).header("Referer", referer)
                    .header("Accept", "application/json")
            headers["User-Agent"]?.let { builder.header("User-Agent", it) }
            if (!bearer.isNullOrBlank()) builder.header("Authorization", "Bearer $bearer")
            return rawCall(builder.build())
        }

        var domain = playerDomain()
        var raw = attempt(domain, token())
        if (isAuthFailure(raw)) {
            guestToken = null
            raw = attempt(domain, token(forceRefresh = true))
        }
        if (raw.code !in 200..299) {
            // Player domain rotates; refresh it once before giving up.
            domain = playerDomain(forceRefresh = true)
            raw = attempt(domain, token())
        }
        if (raw.code == 429) throw IOException("MovieBox rate limit (429), try again later")
        if (raw.code !in 200..299) throw IOException("MovieBox play HTTP ${raw.code}")
        val root =
            runCatching { Json.parseToJsonElement(raw.body).jsonObject }
                .getOrElse { throw IOException("MovieBox play returned non-JSON") }
        val data = root.data()?.obj() ?: throw IOException("MovieBox play empty")
        return data to playerReferer(domain, detailPath, subjectId, se, ep)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        require(parts.size == 4) { "Bad MovieBox episode url" }
        val (detailPath, subjectId) = parts[0] to parts[1]
        val se = parts[2].toIntOrNull() ?: 0
        val ep = parts[3].toIntOrNull() ?: 0

        val (data, referer) = play(detailPath, subjectId, se, ep)

        // ---- free-only gate ----
        if (data.isVipLocked()) {
            throw IOException("Not free for guests (VIP-locked), hidden by free-only rule")
        }
        val freeNum = data.freeCap()
        if (freeNum != null && ep > freeNum) {
            throw IOException("Episode $ep is beyond the free episodes ($freeNum) for guests")
        }
        val hasResource = data.bool("hasResource") == true
        val limited = data.bool("limited") == true
        if (!hasResource) {
            throw IOException(
                if (limited) {
                    "Limited free: no guest stream for this episode"
                } else {
                    "No guest stream for this episode"
                },
            )
        }
        val maxResolution =
            data.int("maxResolution")
                ?: data.str("maxResolution")?.filter { it.isDigit() }?.toIntOrNull()

        val videoHeaders =
            Headers
                .Builder()
                .add("Referer", referer)
                .apply { headers["User-Agent"]?.let { add("User-Agent", it) } }
                .build()

        val subtitles = fetchCaptions(detailPath, subjectId, data)

        val videos = mutableListOf<Video>()

        // MP4 sources, one per resolution.
        data.arr("streams")?.forEach { element ->
            val stream = element.obj() ?: return@forEach
            if (stream.isVipLocked()) return@forEach
            val url = stream.str("url") ?: return@forEach
            val resolution =
                stream.int("resolutions")
                    ?: stream.str("resolutions")?.filter { it.isDigit() }?.toIntOrNull()
            if (maxResolution != null && resolution != null && resolution > maxResolution) {
                return@forEach
            }
            val format = stream.str("format") ?: "MP4"
            val codec = stream.str("codecName")
            videos.add(
                Video(
                    videoUrl = url,
                    videoTitle =
                    buildString {
                        append("MovieBox ", format)
                        resolution?.let { append(" ", it, "p") }
                        codec?.let { append(" (", it, ")") }
                        if (limited) append(" - Limited Free")
                    },
                    resolution = resolution,
                    headers = videoHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        // HLS / DASH manifests when the guest response includes them.
        for ((key, label) in listOf("hls" to "HLS", "dash" to "DASH")) {
            data.arr(key)?.forEach { element ->
                val entry = element.obj()
                val url =
                    entry?.str("url")
                        ?: (element as? JsonPrimitive)?.contentOrNull
                        ?: return@forEach
                if (entry?.isVipLocked() == true) return@forEach
                val resolution =
                    entry?.int("resolutions")
                        ?: entry?.str("resolutions")?.filter { it.isDigit() }?.toIntOrNull()
                if (maxResolution != null && resolution != null && resolution > maxResolution) {
                    return@forEach
                }
                videos.add(
                    Video(
                        videoUrl = url,
                        videoTitle =
                        "MovieBox $label" +
                            (resolution?.let { " ${it}p" } ?: "") +
                            if (limited) " - Limited Free" else "",
                        resolution = resolution,
                        headers = videoHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }

        if (videos.isEmpty()) {
            throw IOException("No free guest sources for this episode")
        }
        return videos
            .sortedByDescending { it.resolution ?: 0 }
            .toHosterList()
    }

    /**
     * Captions: GET /subject/caption?format&id&subjectId&detailPath using
     * the first stream's id/format; data.captions[] of {lan, url, ...}.
     * Tracks are handed over as-is (usually SRT). Failure = no subtitles,
     * never a playback failure.
     */
    private suspend fun fetchCaptions(
        detailPath: String,
        subjectId: String,
        playData: JsonObject,
    ): List<Track> = runCatching {
        val firstStream =
            playData.arr("streams")?.firstOrNull()?.obj()
                ?: playData.arr("dash")?.firstOrNull()?.obj()
                ?: return@runCatching emptyList()
        val streamId =
            firstStream.str("id")
                ?: firstStream.int("id")?.toString()
                ?: return@runCatching emptyList()
        val format = firstStream.str("format") ?: "MP4"
        val root =
            bff(
                "/subject/caption?format=$format&id=$streamId" +
                    "&subjectId=$subjectId&detailPath=$detailPath",
            )
        val data = root.data()
        val captions =
            data?.obj()?.arr("captions")
                ?: (data as? JsonArray)
                ?: return@runCatching emptyList()
        captions.mapNotNull { element ->
            val caption = element.obj() ?: return@mapNotNull null
            val url = caption.str("url") ?: return@mapNotNull null
            val lang =
                caption.str("lanName") ?: caption.str("lan")
                    ?: caption.str("language") ?: "Unknown"
            Track(url, lang)
        }
    }.getOrDefault(emptyList())

    // ============================ JSON helpers ============================
    // Defensive accessors: the BFF is a private API and field presence
    // varies by title/mirror, so nothing here assumes a strict schema.

    private fun JsonElement?.obj(): JsonObject? = (this as? JsonObject)

    private fun JsonObject.obj(key: String): JsonObject? = this[key].obj()

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.let {
        it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull()
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val TOKEN_TTL_MS = 240_000L
    }
}
