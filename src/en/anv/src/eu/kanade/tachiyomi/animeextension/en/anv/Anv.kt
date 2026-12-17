@file:OptIn(AnimiruOnly::class)

package eu.kanade.tachiyomi.animeextension.en.anv

import eu.kanade.tachiyomi.animeextension.en.anv.dto.AnimeDto
import eu.kanade.tachiyomi.animeextension.en.anv.dto.DetailsDto
import eu.kanade.tachiyomi.animeextension.en.anv.dto.Envelope
import eu.kanade.tachiyomi.animeextension.en.anv.dto.EpisodeDto
import eu.kanade.tachiyomi.animeextension.en.anv.dto.HomeDto
import eu.kanade.tachiyomi.animeextension.en.anv.dto.PageDto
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.coroutines.cancellation.CancellationException

/**
 * ANV (anv.to) source.
 *
 * anv.to itself is a JS-heavy site: browse/search/watch render client-side and
 * its native API shape could not be verified from public pages (see NOTES.md).
 * Catalog data therefore comes from the documented public Shirayuki wrapper
 * over anv.to data, while anime/episode URLs still point at anv.to itself.
 * If the native API is later captured from a live browser session, only
 * [apiUrl] and the DTO mapping need to change; ids are anv.to slugs either way.
 *
 * No login, no captcha/Cloudflare bypass, no encrypted provider code: plain
 * GETs against public JSON endpoints only.
 */
@Source
abstract class Anv : AniSource() {
    private val apiUrl = "https://shirayuki-anime-api-ruby.vercel.app/api/v2/anv"

    override val supportsLatest = true

    override fun headersBuilder() = Headers
        .Builder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    // ============================== Popular ===============================
    // Home endpoint exposes hero + trending; trending is the popular list.
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val home = client.get(apiUrl).parseAs<Envelope<HomeDto>>().data
        val items = home?.trending?.takeIf { it.isNotEmpty() } ?: home?.hero.orEmpty()
        return AnimesPage(items.mapNotNull { it.toSAnime() }, false)
    }

    // =============================== Latest ===============================
    // Browse is paginated (pageInfo.hasNextPage) and its ordering matches the
    // site sitemap's recently-updated ordering; treat it as latest.
    override suspend fun getLatestUpdates(page: Int): AnimesPage = getBrowsePage(page)

    private suspend fun getBrowsePage(page: Int): AnimesPage {
        val url =
            "$apiUrl/browse"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("page", page.toString())
                .build()
        val data = client.get(url).parseAs<Envelope<PageDto>>().data
        return AnimesPage(
            data?.results.orEmpty().mapNotNull { it.toSAnime() },
            data?.pageInfo?.hasNextPage == true,
        )
    }

    // =============================== Search ===============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return getBrowsePage(page)
        val url =
            "$apiUrl/search"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page", page.toString())
                .build()
        val data = client.get(url).parseAs<Envelope<PageDto>>().data
        return AnimesPage(
            data?.results.orEmpty().mapNotNull { it.toSAnime() },
            data?.pageInfo?.hasNextPage == true,
        )
    }

    // =========================== Anime Details ============================
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/${slugOf(anime.url)}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val slug = slugOf(anime.url)
        // One details call carries both metadata and episodesList.
        val details =
            client
                .get("$apiUrl/anime/$slug")
                .parseAs<Envelope<DetailsDto>>()
                .data
                ?: throw Exception("No details returned for $slug")

        return SAnimeUpdate(
            anime = if (fetchDetails) details.toSAnime(slug) else anime,
            episodes =
            if (fetchEpisodes) {
                details.episodesList
                    .mapNotNull { it.toSEpisode(slug) }
                    .sortedByDescending { it.episode_number }
            } else {
                episodes
            },
        )
    }

    // ============================== Episodes ==============================
    override fun getEpisodeUrl(episode: SEpisode): String {
        val (slug, number) = parseEpisodeUrl(episode.url)
        return if (slug != null && number != null) {
            "$baseUrl/anime/$slug-episode-$number"
        } else {
            super.getEpisodeUrl(episode)
        }
    }

    // ============================ Video Links =============================

    /**
     * Documented sources endpoint:
     *   GET /episode/sources?animeId=<slug>&ep=<n>&category=sub|dub
     *
     * Its response shape could not be verified (HTTP 500 on 2026-12-17), so
     * parsing is deliberately shape-agnostic: walk the JSON tree, collect
     * HLS/MP4 URLs as videos and WebVTT/SRT URLs as subtitle tracks, taking
     * server/quality/language labels from sibling string fields when present.
     * Nothing is guessed about field names beyond those generic labels, and a
     * category that errors (e.g. no dub) simply contributes no videos.
     */
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (slug, number) = parseEpisodeUrl(episode.url)
        if (slug == null || number == null) {
            throw Exception("Unrecognised episode url: ${episode.url}")
        }

        val streamHeaders =
            Headers
                .Builder()
                .add("Referer", "$baseUrl/")
                .add("Origin", baseUrl)
                .build()

        val videos = mutableListOf<Video>()
        for (category in listOf("sub", "dub")) {
            val found =
                runCatchingCancellable { fetchSources(slug, number, category) }
                    ?: continue
            val subtitles =
                found.subtitles
                    .distinctBy { it.url to it.lang }
            found.videos.distinctBy { it.url }.forEach { video ->
                val label =
                    video.label?.takeIf { it.isNotBlank() }
                        ?: if (video.url.contains(".m3u8")) "HLS" else "MP4"
                videos +=
                    Video(
                        videoUrl = video.url,
                        videoTitle = "${category.uppercase()} - $label",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    )
            }
        }

        if (videos.isEmpty()) {
            throw Exception(
                "No playable SUB/DUB sources returned for this episode. " +
                    "The anv source API may be down; try again later.",
            )
        }
        return videos.toHosterList()
    }

    private class FoundSources(
        val videos: List<FoundUrl>,
        val subtitles: List<Track>,
    )

    private class FoundUrl(
        val url: String,
        val label: String?,
    )

    private suspend fun fetchSources(
        slug: String,
        number: Int,
        category: String,
    ): FoundSources {
        val url =
            "$apiUrl/episode/sources"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("animeId", slug)
                .addQueryParameter("ep", number.toString())
                .addQueryParameter("category", category)
                .build()
        val body = client.get(url).use { it.body.string() }
        val root = body.parseAs<JsonElement>()

        val videos = mutableListOf<FoundUrl>()
        val subtitles = mutableListOf<Track>()
        collectUrls(root, null, videos, subtitles)
        return FoundSources(videos, subtitles)
    }

    private fun collectUrls(
        element: JsonElement,
        contextLabel: String?,
        videos: MutableList<FoundUrl>,
        subtitles: MutableList<Track>,
    ) {
        when (element) {
            is JsonObject -> {
                val label =
                    LABEL_KEYS.firstNotNullOfOrNull { key ->
                        (element[key] as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.content
                            ?.takeIf { it.isNotBlank() && !it.startsWith("http") }
                    } ?: contextLabel
                element.values.forEach { collectUrls(it, label, videos, subtitles) }
            }
            is JsonArray -> {
                element.forEach { collectUrls(it, contextLabel, videos, subtitles) }
            }
            is JsonPrimitive -> {
                if (!element.isString) return
                val value = element.content.trim()
                if (!value.startsWith("http://") && !value.startsWith("https://")) return
                val lower = value.lowercase()
                when {
                    ".vtt" in lower || ".srt" in lower || ".ass" in lower -> {
                        subtitles += Track(value, contextLabel ?: "Subtitle")
                    }
                    ".m3u8" in lower || ".mp4" in lower -> {
                        videos += FoundUrl(value, contextLabel)
                    }
                }
            }
        }
    }

    // ============================= Utilities ==============================

    /** Accepts a bare slug, "/anime/<slug>", or a full anv.to anime URL. */
    private fun slugOf(url: String): String = url
        .trim()
        .removePrefix(baseUrl)
        .removePrefix("https://anv.to")
        .removePrefix("http://anv.to")
        .trim('/')
        .removePrefix("anime/")
        .substringBefore('/')
        .substringBefore('?')

    /**
     * Internal episode url is "<slug>/episode/<n>"; also accepts the native
     * anv.to form "<slug>-episode-<n>" so old/library urls keep working.
     */
    private fun parseEpisodeUrl(url: String): Pair<String?, Int?> {
        val clean = slugOf(url)
        if ("/episode/" in url) {
            val slug = url.substringBefore("/episode/").let(::slugOf)
            val number = url.substringAfter("/episode/").substringBefore('/').toIntOrNull()
            return slug.takeIf { it.isNotBlank() } to number
        }
        val match = EPISODE_SUFFIX_REGEX.find(clean) ?: return null to null
        return match.groupValues[1] to match.groupValues[2].toIntOrNull()
    }

    private fun AnimeDto.toSAnime(): SAnime? {
        val slug = id?.takeIf { it.isNotBlank() } ?: return null
        val name =
            title?.takeIf { it.isNotBlank() }
                ?: romajiTitle?.takeIf { it.isNotBlank() }
                ?: return null
        return SAnime.create().apply {
            url = slug
            title = name
            thumbnail_url = poster
            background_url = banner
            genre =
                genres
                    .filter { it.isNotBlank() && it != "unknown" }
                    .joinToString()
                    .takeIf { it.isNotBlank() }
            status = parseStatus(this@toSAnime.status)
        }
    }

    private fun DetailsDto.toSAnime(slug: String): SAnime = SAnime.create().apply {
        url = id?.takeIf { it.isNotBlank() } ?: slug
        title = this@toSAnime.title?.takeIf { it.isNotBlank() }
            ?: romajiTitle?.takeIf { it.isNotBlank() }
            ?: slug
        thumbnail_url = poster
        background_url = banner
        author = studios.joinToString().takeIf { it.isNotBlank() }
        genre =
            genres
                .filter { it.isNotBlank() && it != "unknown" }
                .joinToString()
                .takeIf { it.isNotBlank() }
        status = parseStatus(this@toSAnime.status)
        description =
            buildString {
                this@toSAnime.description?.takeIf { it.isNotBlank() }?.let { append(it.trim()) }
                val extras =
                    buildList {
                        score?.let { add("**Score:** ${it / 10.0}") }
                        format?.let { add("**Format:** $it") }
                        year?.let { add("**Year:** $it") }
                        episodes?.let { add("**Episodes:** $it") }
                        malId?.let { add("[MAL](https://myanimelist.net/anime/$it)") }
                    }
                if (extras.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append(extras.joinToString("\n"))
                }
            }.takeIf { it.isNotBlank() }
    }

    private fun EpisodeDto.toSEpisode(slug: String): SEpisode? {
        val number = number ?: return null
        return SEpisode.create().apply {
            url = "$slug/episode/$number"
            name = title?.takeIf { it.isNotBlank() } ?: "Episode $number"
            episode_number = number.toFloat()
            fillermark = isFiller
            preview_url = thumbnail
        }
    }

    private fun parseStatus(status: String?): Int = when (status?.uppercase()) {
        "FINISHED", "COMPLETED" -> SAnime.COMPLETED
        "RELEASING", "ONGOING" -> SAnime.ONGOING
        "NOT_YET_RELEASED", "UPCOMING" -> SAnime.UPCOMING
        "CANCELLED" -> SAnime.CANCELLED
        "HIATUS" -> SAnime.ON_HIATUS
        else -> SAnime.UNKNOWN
    }

    private suspend inline fun <T> runCatchingCancellable(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private val EPISODE_SUFFIX_REGEX = Regex("""^(.+)-episode-(\d+)$""")
        private val LABEL_KEYS =
            listOf(
                "server",
                "serverName",
                "name",
                "label",
                "quality",
                "lang",
                "language",
                "title",
            )
    }
}
