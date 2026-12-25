package kg.home.kino.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar

/**
 * Client for www.ts.kg (TV series). Uses the JSON endpoints of the site's own pages (the site was
 * rebuilt in 2026; the old HTML pages and /show/episode/episode.json no longer work). No login.
 */
object TsApi {
    const val BASE = "https://www.ts.kg"
    private const val PAGE = 60

    /** Categories shown on the home screen, in a TV-friendly order. */
    val categories = listOf(
        TsCategory(null, "Все сериалы"),
        TsCategory("tv_series", "Зарубежные"),
        TsCategory("russian_tv_series", "Российские"),
        TsCategory("turkish_tv_series", "Турецкие"),
        TsCategory("korean", "Корейские"),
        TsCategory("anime", "Аниме"),
        TsCategory("cartoon_for_kids", "Мультфильмы"),
        TsCategory("tv_series_for_kids", "Детские сериалы"),
        TsCategory("european", "Европейские"),
        TsCategory("british_tv_series", "Британские"),
        TsCategory("ukrainian_tv_series", "Украинские"),
        TsCategory("cartoon_tv_series", "Мульты для взрослых"),
        TsCategory("japanese", "Японские"),
        TsCategory("chinese", "Китайские"),
        TsCategory("thai", "Тайские"),
        TsCategory("indian", "Индийские"),
        TsCategory("kyrgyz_tv_series", "Кыргызские"),
        TsCategory("other", "Другие азиатские"),
        TsCategory("tv_show", "ТВ-шоу"),
        TsCategory("russian_tv_show", "Российские ТВ-шоу"),
        TsCategory("sport", "Спорт"),
        TsCategory("full", "Полный метр"),
        TsCategory("films", "Франшизы"),
        TsCategory("anime_full", "Аниме-фильмы"),
        TsCategory("netflix_movies", "Netflix"),
        TsCategory("hbo", "HBO"),
        TsCategory("prime_video", "Prime Video"),
        TsCategory("apple_tv", "Apple TV"),
        TsCategory("disney_plus", "Disney+"),
    )

    data class Home(val latest: List<TsShow>, val newShows: List<TsShow>, val popular: List<TsShow>)

    // ---------------------------------------------------------------- public API

    suspend fun home(): Home = withContext(Dispatchers.IO) {
        val o = JSONObject(get("$BASE/home"))
        // One entry per show, newest first: "2 сезон, 8 серия — LostFilm".
        val latest = o.optJSONArray("fresh").objects().mapNotNull { n ->
            val slug = n.optStringOrNull("slug") ?: return@mapNotNull null
            TsShow(
                slug = slug,
                name = n.optStringOrNull("title") ?: return@mapNotNull null,
                poster = posterUrl(slug),
                info = n.optStringOrNull("subtitle")?.substringBefore(" — ")?.trim(),
                voice = n.optStringOrNull("voice"),
            )
        }.distinctBy { it.slug }
        val newShows = shows(o.optJSONArray("new_titles"))
        val popular = shows(o.optJSONArray("top"))
        val described = withInfo((newShows + popular).distinctBy { it.slug }).associateBy { it.slug }
        Home(latest, newShows.map { described[it.slug] ?: it }, popular.map { described[it.slug] ?: it })
    }

    /** First page of a category (or of all shows when [category] has no slug). */
    fun firstPageUrl(category: TsCategory): String = catalogUrl(TsFilter(categoryId = category.slug))

    /** First page of the catalogue with the given filters. */
    fun catalogUrl(f: TsFilter): String {
        val q = listOfNotNull(
            f.categoryId?.let { "cat=" + encode(it) },
            f.genreId?.let { "g=" + encode(it) },
            f.countryCode?.let { "co=" + encode(it) },
            f.year?.let { "yr=" + encode(it) },
            f.sortBy?.let { "sort=" + encode(it) },
            "perPage=$PAGE",
            "page=1",
        ).joinToString("&")
        return "$BASE/" + (if (f.categoryId != null) "feed-cat" else "bymeta") + "?" + q
    }

    fun selectionUrl(s: TsSelection) = "$BASE/sels/one/" + encode(s.slug)

    @Volatile
    private var optionsCache: TsFilterOptions? = null

    /** Category / genre / country / year menus of the catalogue. */
    suspend fun filterOptions(): TsFilterOptions = optionsCache ?: withContext(Dispatchers.IO) {
        val o = JSONObject(get("$BASE/taxonomy"))
        fun options(key: String, id: String) = o.optJSONArray(key).objects().mapNotNull { x ->
            TsOption(x.optStringOrNull(id) ?: return@mapNotNull null, x.optStringOrNull("name") ?: return@mapNotNull null)
        }.distinctBy { it.id }
        // The site's names are ambiguous without its menu groups ("Сериалы" = for kids): prefer ours.
        val ours = categories.filter { it.slug != null }.associate { it.slug to it.name }
        TsFilterOptions(
            // "Новости" and "Тестовая" are site-internal categories.
            categories = options("categories", "alias").filter { it.id != "novosti" && it.id != "test" }
                .map { it.copy(name = ours[it.id] ?: it.name) }.sortedBy { it.name },
            genres = options("genres", "id"),
            countries = options("countries", "cc"),
            years = (Calendar.getInstance().get(Calendar.YEAR) downTo 1950).map { TsOption("$it", "$it") },
        ).also { if (it.categories.isNotEmpty() && it.genres.isNotEmpty()) optionsCache = it }
    }

    @Volatile
    private var selectionsCache: List<TsSelection>? = null

    /** All "Подборки". */
    suspend fun selections(): List<TsSelection> = selectionsCache ?: withContext(Dispatchers.IO) {
        JSONArray(get("$BASE/sels")).objects().mapNotNull { s ->
            TsSelection(
                slug = s.optStringOrNull("alias") ?: return@mapNotNull null,
                name = s.optStringOrNull("title") ?: return@mapNotNull null,
                image = (s.optStringOrNull("coverJpg") ?: s.optStringOrNull("cover"))?.let(::absolute),
            )
        }.distinctBy { it.slug }.also { if (it.isNotEmpty()) selectionsCache = it }
    }

    /** One page of a listing ([catalogUrl] / [selectionUrl]); follow [TsPage.nextUrl] for more. */
    suspend fun page(url: String): TsPage = withContext(Dispatchers.IO) {
        val o = JSONObject(get(url))
        val items = o.optJSONArray("items") ?: o.optJSONObject("sel")?.optJSONArray("shows")
        val next = o.optJSONObject("pagination")?.let { p ->
            val page = p.optInt("page", 1)
            if (page < p.optInt("totalPages", 1)) url.replace(Regex("(?<=[?&]page=)\\d+"), "${page + 1}") else null
        }
        TsPage(withInfo(shows(items)), next)
    }

    suspend fun search(query: String): List<TsShow> = withContext(Dispatchers.IO) {
        val o = JSONObject(get("$BASE/lsearch?perPage=50&q=" + encode(query)))
        o.optJSONArray("items").objects().mapNotNull { x -> parseShow(x)?.copy(info = x.optStringOrNull("orig")) }
    }

    suspend fun show(slug: String): TsShowDetails = withContext(Dispatchers.IO) {
        // The API knows shows by number; showmeta gives it for a slug, plus the country's name.
        val meta = JSONObject(get("$BASE/showmeta?slug=" + encode(slug)))
        val id = meta.optStringOrNull("site_id")
            ?: JSONObject(get("$BASE/resolve?slug=" + encode(slug))).optStringOrNull("site_id")
            ?: throw IOException("сериал не найден")
        val data = api("/shows/$id")
        val s = data.optJSONObject("show") ?: throw IOException("сериал не найден")
        val seasons = parseSeasons(data.optJSONArray("seasons"))
        val voices = s.optJSONArray("voices").objects().mapNotNull { v ->
            val alias = v.optStringOrNull("alias") ?: return@mapNotNull null
            TsVoice(alias.takeIf { it != slug }, v.optStringOrNull("label") ?: return@mapNotNull null, alias == slug)
        }
        val episodeVoice = data.optJSONArray("seasons").objects().firstOrNull()
            ?.optJSONArray("episodes").objects().firstOrNull()
            ?.optJSONObject("voice")?.optStringOrNull("name")
        val poster = s.optStringOrNull("posterURL")?.let(::absolute) ?: posterUrl(slug)

        TsShowDetails(
            id = id,
            slug = slug,
            name = s.optStringOrNull("name") ?: slug,
            originalName = s.optStringOrNull("nameOriginal"),
            year = s.optStringOrNull("startYear"),
            voice = voices.firstOrNull { it.active }?.name ?: episodeVoice,
            description = s.optStringOrNull("description")?.trim(),
            category = s.optJSONObject("category")?.optStringOrNull("name"),
            genres = s.optJSONArray("genres").objects().mapNotNull { it.optStringOrNull("name") },
            countries = listOfNotNull(meta.optStringOrNull("country")),
            poster = poster,
            posterLarge = null,   // the normal one is already 512 px wide
            frames = s.optJSONArray("shots").objects().mapNotNull { it.optStringOrNull("lg")?.let(::absolute) },
            seasons = seasons,
            voices = voices,
        )
    }

    /** Video links of an episode; the HLS one has all qualities, the MP4s are the fallback. */
    suspend fun episode(id: String): TsStream = withContext(Dispatchers.IO) {
        val v = api("/video/$id")
        val mp4 = v.optStringOrNull("hd") ?: v.optStringOrNull("sd")
        val hls = v.optStringOrNull("hls")
        val url = hls ?: mp4 ?: throw IOException("нет ссылки на видео")
        TsStream(
            url = absolute(url),
            mimeType = if (hls != null) "application/x-mpegURL" else null,
            subtitles = subtitles(v, mp4),
        )
    }

    fun posterUrl(slug: String) = "$BASE/pic/p/$slug.png"

    // ---------------------------------------------------------------- parsing

    /** Subtitles: listed in the answer, or a .vtt lying next to the MP4 (most episodes have none). */
    private fun subtitles(video: JSONObject, mp4: String?): String? {
        video.optJSONArray("subs").objects().firstNotNullOfOrNull { it.optStringOrNull("url") }
            ?.let { return absolute(it) }
        val file = mp4?.substringBefore('?')?.takeIf { it.endsWith(".mp4") } ?: return null
        val url = "$BASE/sub?u=" + encode(file.removeSuffix(".mp4").removeSuffix("_hd") + ".vtt")
        return try {
            url.takeIf { get(it).trimStart('\uFEFF').startsWith("WEBVTT") }
        } catch (e: IOException) {
            null   // 404 = no subtitles
        }
    }

    private fun shows(a: JSONArray?): List<TsShow> = a.objects().mapNotNull(::parseShow).distinctBy { it.slug }

    private fun parseShow(o: JSONObject): TsShow? {
        val poster = o.optStringOrNull("posterURL")
        // The "top" list has no slug field, only the poster's file name.
        val slug = o.optStringOrNull("slug")
            ?: poster?.let { Regex("""/([^/?]+)\.png""").find(it)?.groupValues?.get(1) } ?: return null
        val name = o.optStringOrNull("name") ?: o.optStringOrNull("title") ?: return null
        return TsShow(slug, name, poster?.let(::absolute) ?: posterUrl(slug))
    }

    /** Adds "2025, Драма, Криминал" and the voice-over to cards; lists come without them. */
    private suspend fun withInfo(list: List<TsShow>): List<TsShow> = coroutineScope {
        list.chunked(PAGE).map { part ->
            val slugs = encode(part.joinToString(",") { it.slug })
            val meta = async { optionalJson("$BASE/cardmeta?slugs=$slugs") }
            val voices = async { optionalJson("$BASE/voices?slugs=$slugs") }
            part to (meta to voices)
        }.flatMap { (part, jobs) ->
            val meta = jobs.first.await()
            val voices = jobs.second.await()
            part.map { s ->
                val m = meta?.optJSONObject(s.slug)
                val info = listOfNotNull(m?.optStringOrNull("year")) + m?.optJSONArray("genres").strings().take(2)
                s.copy(info = info.joinToString(", ").ifBlank { null }, voice = voices?.optStringOrNull(s.slug))
            }
        }
    }

    /** For extras: a list is still useful when these fail. */
    private suspend fun optionalJson(url: String): JSONObject? = withContext(Dispatchers.IO) {
        try {
            JSONObject(get(url))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun parseSeasons(a: JSONArray?): List<TsSeason> = a.objects().mapNotNull { o ->
        val season = o.optStringOrNull("name") ?: o.optStringOrNull("number") ?: return@mapNotNull null
        val episodes = o.optJSONArray("episodes").objects().mapNotNull { e ->
            TsEpisode(
                id = e.optStringOrNull("id") ?: return@mapNotNull null,
                season = season,
                number = e.optStringOrNull("number") ?: e.optStringOrNull("alias") ?: "",
                name = e.optStringOrNull("name"),
                durationSeconds = e.optLong("duration"),
            )
        }
        if (episodes.isEmpty()) null else TsSeason(season, episodes)
    }

    /** Site API: {"error": null, "data": {...}}. */
    private fun api(path: String): JSONObject {
        val o = JSONObject(get("$BASE/api/v2.0$path"))
        return o.optJSONObject("data") ?: throw IOException(o.optStringOrNull("error") ?: "пустой ответ")
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun absolute(path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> BASE + path
        else -> "$BASE/$path"
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", OcApi.USER_AGENT)
            c.setRequestProperty("Referer", "$BASE/")
            c.setRequestProperty("Accept-Language", "ru")
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code != 200) throw IOException("HTTP $code")
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
