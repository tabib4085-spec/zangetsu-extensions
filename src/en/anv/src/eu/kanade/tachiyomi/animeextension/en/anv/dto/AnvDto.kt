package eu.kanade.tachiyomi.animeextension.en.anv.dto

import kotlinx.serialization.Serializable

/**
 * DTOs for the public Shirayuki wrapper over anv.to data.
 *
 * Verified live 2026-12-17 (text fetch) for home / browse / search / details /
 * episodes. Every field is nullable or defaulted: the wrapper mirrors a
 * third-party site whose metadata is uneven, so parsing must never hard-fail
 * on a missing field. Unknown keys are expected to be ignored by the app's
 * Json instance (same assumption the reference modules make).
 */
@Serializable
class Envelope<T>(
    val success: Boolean = false,
    val data: T? = null,
)

@Serializable
class HomeDto(
    val hero: List<AnimeDto> = emptyList(),
    val trending: List<AnimeDto> = emptyList(),
)

@Serializable
class PageDto(
    val results: List<AnimeDto> = emptyList(),
    val pageInfo: PageInfoDto? = null,
)

@Serializable
class PageInfoDto(
    val currentPage: Int? = null,
    val lastPage: Int? = null,
    val hasNextPage: Boolean = false,
    val total: Int? = null,
)

@Serializable
class AnimeDto(
    val id: String? = null,
    val anvId: Long? = null,
    val malId: Int? = null,
    val title: String? = null,
    val romajiTitle: String? = null,
    val poster: String? = null,
    val banner: String? = null,
    val format: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val nextAiringEpisode: Int? = null,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val score: Int? = null,
    val isAdult: Boolean = false,
)

@Serializable
class DetailsDto(
    val id: String? = null,
    val anvId: Long? = null,
    val malId: Int? = null,
    val title: String? = null,
    val romajiTitle: String? = null,
    val poster: String? = null,
    val banner: String? = null,
    val format: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val nextAiringEpisode: Int? = null,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val score: Int? = null,
    val isAdult: Boolean = false,
    val description: String? = null,
    val synonyms: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val episodesList: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodesDto(
    val animeId: String? = null,
    val totalEpisodes: Int? = null,
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
class EpisodeDto(
    val number: Int? = null,
    val title: String? = null,
    val thumbnail: String? = null,
    val isFiller: Boolean = false,
)
