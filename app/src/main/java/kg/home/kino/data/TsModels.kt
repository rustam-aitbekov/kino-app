package kg.home.kino.data

import java.io.Serializable

/** A TS.KG show as it appears in lists (rows, grids, search). Posters are 512x408 (5:4). */
data class TsShow(
    /** URL slug, e.g. "mobland" for https://www.ts.kg/mobland. */
    val slug: String,
    val name: String,
    val poster: String?,
    /** Short second line: "2025, Драма, Криминал" or "2 сезон, 10 серия". */
    val info: String? = null,
    /** Voice-over label if the site shows one on the card ("Дубляж"). */
    val voice: String? = null,
) : Serializable

/** A TS.KG category (Турецкие, Аниме, ...) or, with slug == null, all shows. */
data class TsCategory(val slug: String?, val name: String)

data class TsEpisode(
    /** Episode id used by /api/v2.0/video/<id>. */
    val id: String,
    val season: String,
    /** Number as the site shows it ("10", "10-11", "Спецвыпуск"). */
    val number: String,
    val name: String?,
    val durationSeconds: Long,
) {
    val duration: String? get() = if (durationSeconds > 0) "${(durationSeconds + 30) / 60} мин" else null

    /** "S2E10" style label, readable in Russian: "2 сезон, 10 серия". */
    val label: String get() = "$season сезон, $number серия"
}

data class TsSeason(val number: String, val episodes: List<TsEpisode>)

/** Another voice-over of the same show; each one is a separate show page on the site. */
data class TsVoice(val slug: String?, val name: String, val active: Boolean)

data class TsShowDetails(
    val id: String,
    val slug: String,
    val name: String,
    val originalName: String?,
    val year: String?,
    val voice: String?,
    val description: String?,
    val category: String?,
    val genres: List<String>,
    val countries: List<String>,
    val poster: String?,
    val posterLarge: String?,
    val frames: List<String>,
    val seasons: List<TsSeason>,
    val voices: List<TsVoice>,
) {
    val episodes: List<TsEpisode> get() = seasons.flatMap { it.episodes }
    fun toShort() = TsShow(slug, name, poster, listOfNotNull(year, genres.firstOrNull()).joinToString(", "))
}

/** What the player needs for one episode. */
data class TsStream(
    val url: String,
    val mimeType: String?,
    val subtitles: String?,
)

data class TsPage(val shows: List<TsShow>, val nextUrl: String?)

/** A "Подборка" on ts.kg (/selections/<slug>). */
data class TsSelection(val slug: String, val name: String, val image: String?) : Serializable

/** One choice in a catalogue filter menu (id as the site's listing URLs expect it). */
data class TsOption(val id: String, val name: String)

/** The catalogue menus, from the site's /taxonomy. */
data class TsFilterOptions(
    val categories: List<TsOption>,
    val genres: List<TsOption>,
    val countries: List<TsOption>,
    val years: List<TsOption>,
)

/** Catalogue filters; null = all. [categoryId] is a category slug, [sortBy] the site's code: fresh / pop / year / abc / -abc. */
data class TsFilter(
    val categoryId: String? = null,
    val genreId: String? = null,
    val countryCode: String? = null,
    val year: String? = null,
    val sortBy: String? = null,
) : Serializable

/** Progress entries for TS.KG are stored with this prefix on the show slug. */
const val TS_PROGRESS_PREFIX = "ts:"
