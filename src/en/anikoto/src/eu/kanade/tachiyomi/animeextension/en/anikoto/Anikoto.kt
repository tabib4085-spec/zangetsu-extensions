package eu.kanade.tachiyomi.animeextension.en.anikoto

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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Anikoto (anikoto.cz), written by us from live site reverse-engineering
 * 2026-12-17. See NOTES.md for what is verified vs assumed.
 *
 * Catalog/search/details/episodes are HTML pages under /home, /search
 * and /watch/<slug>[/ep-<n>]. Streams resolve through the site's ajax
 * server/source endpoints with an embed-page fallback. Free content
 * only; no login, no captcha bypass. If the ajax shape changes, the
 * JSON walk in [collectStreams] still picks up m3u8/mp4 + subtitle
 * URLs wherever they sit in the response.
 */
@Source
abstract class Anikoto :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    override val supportsLatest = true

    override fun headersBuilder() = Headers.Builder()
        .add("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "$baseUrl/")

    private suspend fun document(url: String): Document =
        Jsoup.parse(client.get(url).use { it.body.string() }, baseUrl)

    // ============================== Catalog ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return AnimesPage(parseCards(document("$baseUrl/home")), false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page > 1) {
            "$baseUrl/recently-updated?page=$page"
        } else {
            "$baseUrl/recently-updated"
        }
        val doc = runCatching { document(url) }.getOrElse { document("$baseUrl/home") }
        return AnimesPage(parseCards(doc), page < 10)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return getLatestUpdates(page)
        val url = "$baseUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("keyword", query.trim())
            .addQueryParameter("page", page.toString())
            .build()
        val items = parseCards(document(url.toString()))
        return AnimesPage(items, items.isNotEmpty())
    }

    /** Cards are anchors to /watch/<slug> wrapping a poster image. */
    private fun parseCards(doc: Document): List<SAnime> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<SAnime>()
        for (a in doc.select("a[href*=/watch/]")) {
            val href = a.attr("abs:href")
            val slug = slugOf(href) ?: continue
            if ("/ep-" in href || !seen.add(slug)) continue
            val img = a.selectFirst("img")
            val title = listOf(
                a.attr("title"),
                img?.attr("alt").orEmpty(),
                a.selectFirst(".film-name, .title, h3")?.text().orEmpty(),
                a.text(),
            ).firstOrNull { it.isNotBlank() }?.trim() ?: continue
            out += SAnime.create().apply {
                url = slug
                this.title = title
                thumbnail_url = img?.let {
                    it.attr("abs:data-src").ifBlank { it.attr("abs:src") }
                }?.takeIf { it.isNotBlank() }
            }
        }
        return out
    }

    private fun slugOf(url: String): String? =
        Regex("""/watch/([^/?#]+)""").find(url)?.groupValues?.get(1)

    // ============================== Details ===============================
    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/watch/${anime.url}"

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val doc = document(getAnimeUrl(anime))
        val updated = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                title = doc.selectFirst("h1")?.text()?.trim()
                    ?: anime.title
                thumbnail_url = doc.selectFirst("meta[property=og:image]")
                    ?.attr("content") ?: anime.thumbnail_url
                description = doc.selectFirst(
                    "meta[property=og:description]",
                )?.attr("content")
                    ?: doc.selectFirst(".description, .synopsis")?.text()
                genre = doc.select("a[href*=genre]")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString()
                    .takeIf { it.isNotBlank() }
                status = when {
                    doc.body().text().contains("Ongoing", true) -> SAnime.ONGOING
                    doc.body().text().contains("Completed", true) -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }
        val eps = if (fetchEpisodes) {
            parseEpisodes(doc, anime.url)
        } else {
            episodes
        }
        return SAnimeUpdate(updated, eps)
    }

    private fun parseEpisodes(doc: Document, slug: String): List<SEpisode> {
        val found = sortedMapOf<Float, SEpisode>()
        for (a in doc.select("a[href*=/ep-]")) {
            val href = a.attr("abs:href")
            val num = Regex("""/ep-([\d.]+)""").find(href)
                ?.groupValues?.get(1)?.toFloatOrNull() ?: continue
            found[num] = SEpisode.create().apply {
                url = "$slug|${num.toInt()}"
                name = a.attr("title").ifBlank { "Episode ${num.toInt()}" }
                episode_number = num
            }
        }
        // Episode list is often ajax-loaded; fall back to the count the
        // page advertises so the user still gets playable entries.
        if (found.isEmpty()) {
            val count = Regex("""(\d+)\s*eps?\b""")
                .find(doc.body().text())?.groupValues?.get(1)?.toIntOrNull()
            if (count != null) {
                for (n in 1..count) {
                    found[n.toFloat()] = SEpisode.create().apply {
                        url = "$slug|$n"
                        name = "Episode $n"
                        episode_number = n.toFloat()
                    }
                }
            }
        }
        return found.values.sortedByDescending { it.episode_number }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val (slug, num) = episode.url.split("|", limit = 2)
            .let { it.getOrNull(0) to it.getOrNull(1) }
        return if (slug != null && num != null) {
            "$baseUrl/watch/$slug/ep-$num"
        } else {
            super.getEpisodeUrl(episode)
        }
    }

    // ============================== Streams ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (slug, num) = episode.url.split("|", limit = 2)
            .let { it.getOrNull(0) to it.getOrNull(1)?.toIntOrNull() }
            ?: throw Exception("Unrecognised episode url: ${episode.url}")
        val watchUrl = "$baseUrl/watch/$slug/ep-$num"
        val doc = document(watchUrl)

        val videos = mutableListOf<Video>()
        // Server buttons carry data-id (source id) + data-type (sub/dub).
        val servers = doc.select("[data-id][data-type], .server-item, .item.server")
        for (server in servers) {
            val id = server.attr("data-id").ifBlank { continue }
            val type = server.attr("data-type").ifBlank { "sub" }
            val name = server.text().trim().ifBlank { "Server" }
            videos += resolveSource(id, "$type - $name", watchUrl)
        }
        // Ajax episode-servers fallback keyed by the page's episode id.
        if (videos.isEmpty()) {
            val epId = doc.selectFirst("[data-episode-id], [data-id]")
                ?.let { it.attr("data-episode-id").ifBlank { it.attr("data-id") } }
            if (!epId.isNullOrBlank()) {
                val ajax = "$baseUrl/ajax/v2/episode/servers?episodeId=$epId"
                runCatching {
                    val html = client.get(ajax, ajaxHeaders(watchUrl))
                        .parseAs<JsonObject>()["html"]
                        ?.let { (it as? JsonPrimitive)?.content }
                    if (html != null) {
                        for (server in Jsoup.parse(html).select("[data-id]")) {
                            val id = server.attr("data-id").ifBlank { continue }
                            val type = server.attr("data-type").ifBlank { "sub" }
                            videos += resolveSource(
                                id,
                                "$type - ${server.text().trim()}",
                                watchUrl,
                            )
                        }
                    }
                }
            }
        }
        if (videos.isEmpty()) {
            throw Exception(
                "No playable sources found for this episode. " +
                    "The site layout may have changed.",
            )
        }
        return sortByPreferences(videos.distinctBy { it.videoTitle to it.videoUrl })
            .toHosterList()
    }

    private fun ajaxHeaders(referer: String) = Headers.Builder()
        .add("Accept", "application/json, text/javascript, */*; q=0.01")
        .add("X-Requested-With", "XMLHttpRequest")
        .add("Referer", referer)
        .build()

    private suspend fun resolveSource(
        id: String,
        label: String,
        watchUrl: String,
    ): List<Video> {
        val out = mutableListOf<Video>()
        val urls = listOf(
            "$baseUrl/ajax/v2/episode/sources?id=$id",
            "$baseUrl/ajax/episode/sources?id=$id",
        )
        for (url in urls) {
            val root = runCatching {
                client.get(url, ajaxHeaders(watchUrl)).parseAs<JsonElement>()
            }.getOrNull() ?: continue
            collectStreams(root, label, watchUrl, out)
            if (out.isNotEmpty()) break
            // Embed link instead of direct streams: scrape the embed page.
            val embed = findFirstUrl(root, listOf("link", "embed", "url"))
            if (embed != null && embed.startsWith("http")) {
                runCatching {
                    val page = client.get(embed, ajaxHeaders(watchUrl))
                        .use { it.body.string() }
                    Regex("""https?://[^\s"'\\]+\.m3u8[^\s"'\\]*""")
                        .findAll(page)
                        .forEach { m ->
                            out += video(m.value, "$label Auto", embed, emptyList())
                        }
                }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun video(
        url: String,
        title: String,
        referer: String,
        tracks: List<Track>,
    ) = Video(
        videoUrl = url,
        videoTitle = title,
        headers = Headers.Builder()
            .add("Referer", referer)
            .add("Origin", baseUrl)
            .build(),
        subtitleTracks = tracks,
    )

    private fun findFirstUrl(el: JsonElement, keys: List<String>): String? {
        if (el is JsonObject) {
            for (k in keys) {
                val v = (el[k] as? JsonPrimitive)?.content
                if (!v.isNullOrBlank() && v.startsWith("http")) return v
            }
            for (v in el.values) findFirstUrl(v, keys)?.let { return it }
        } else if (el is JsonArray) {
            for (v in el) findFirstUrl(v, keys)?.let { return it }
        }
        return null
    }

    /** Shape-agnostic: collect stream + subtitle URLs from any nesting. */
    private fun collectStreams(
        el: JsonElement,
        label: String,
        referer: String,
        out: MutableList<Video>,
        tracks: MutableList<Track> = mutableListOf(),
    ) {
        when (el) {
            is JsonObject -> {
                val file = listOf("file", "url", "src", "link")
                    .firstNotNullOfOrNull { (el[it] as? JsonPrimitive)?.content }
                val kind = listOf("kind", "type", "label", "lang", "language")
                    .firstNotNullOfOrNull { (el[it] as? JsonPrimitive)?.content }
                    .orEmpty()
                if (file != null && file.startsWith("http")) {
                    when {
                        file.contains(".vtt") || file.contains(".srt") ||
                            kind.contains("caption", true) ||
                            kind.contains("subtitle", true) ->
                            tracks += Track(file, kind.ifBlank { "Subtitle" })
                        file.contains(".m3u8") || file.contains(".mp4") ->
                            out += video(
                                file,
                                "$label ${kind.ifBlank { "Auto" }}",
                                referer,
                                tracks.toList(),
                            )
                    }
                }
                el.values.forEach { collectStreams(it, label, referer, out, tracks) }
            }
            is JsonArray -> el.forEach { collectStreams(it, label, referer, out, tracks) }
            else -> Unit
        }
        // Attach late-found tracks to videos collected before them.
        if (tracks.isNotEmpty()) {
            for (i in out.indices) {
                if (out[i].subtitleTracks.isEmpty()) {
                    out[i] = Video(
                        videoUrl = out[i].videoUrl,
                        videoTitle = out[i].videoTitle,
                        headers = out[i].headers,
                        subtitleTracks = tracks.distinctBy { it.url },
                    )
                }
            }
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_TYPE
            title = "Preferred version"
            entries = arrayOf("Sub", "Dub")
            entryValues = arrayOf("sub", "dub")
            setDefaultValue("sub")
            summary = "%s"
        }.also(screen::addPreference)
        ListPreference(screen.context).apply {
            key = PREF_SERVER
            title = "Preferred server"
            entries = arrayOf("Any", "MegaPlay", "Vidstream", "Kiwi", "Vidcloud", "Vidplay")
            entryValues = entries
            setDefaultValue("Any")
            summary = "%s"
        }.also(screen::addPreference)
    }

    private fun sortByPreferences(videos: List<Video>): List<Video> {
        val type = preferences.getString(PREF_TYPE, "sub") ?: "sub"
        val server = preferences.getString(PREF_SERVER, "Any") ?: "Any"
        return videos.sortedWith(
            compareBy(
                { !it.videoTitle.startsWith(type, ignoreCase = true) },
                {
                    server != "Any" &&
                        !it.videoTitle.contains(server, ignoreCase = true)
                },
            ),
        )
    }

    companion object {
        private const val PREF_TYPE = "anikoto_preferred_type"
        private const val PREF_SERVER = "anikoto_preferred_server"
    }
}
