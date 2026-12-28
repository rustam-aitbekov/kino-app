package kg.home.kino.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Client for oc.kg's JSON API (/api/v1, the one the website itself uses since the December 2026
 * rebuild; the old api.php answers 410 Gone). Film ids are the same as on the old site.
 */
object OcApi {
    const val BASE = "https://oc.kg"
    private const val API = "$BASE/api/v1"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 6.0.1; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/106.0 Safari/537.36"

    // ---------------------------------------------------------------- public API

    suspend fun bestsellers(): List<Category> = getJson("/bestsellers").optJSONArray("shelves").objects()
        .map { c -> Category(c.optString("title"), c.optJSONArray("films").objects().map(::movieShort)) }
        .filter { it.movies.isNotEmpty() }

    /** What people are watching now. */
    suspend fun popular(): List<MovieShort> = catalog(0, 30, order = "trending").movies

    /**
     * One page of the catalogue, newest first by default. Genre and country combine; a selection
     * ("Подборка") is a separate list that always comes whole. [order] is the site's sort code
     * (see CatalogFragment). [offset] must be a multiple of [size]; the site allows up to 60 per page.
     */
    suspend fun catalog(
        offset: Int,
        size: Int,
        genreId: String? = null,
        order: String? = null,
        selectionId: String? = null,
        countryId: String? = null,
    ): CatalogPage {
        if (selectionId != null) {
            val films = getJson("/collections/$selectionId").optJSONArray("films").objects().map(::movieShort)
            return CatalogPage(films.size, films.drop(offset))
        }
        val r = getJson(
            "/films", "limit" to size, "page" to offset / size + 1,
            "sort" to order, "genre" to genreId, "country" to countryId,
        )
        return CatalogPage(r.optInt("total"), r.optJSONArray("items").objects().map(::movieShort))
    }

    suspend fun genres(): List<Genre> = facet("genres")

    suspend fun countries(): List<Genre> = facet("countries")

    private suspend fun facet(name: String): List<Genre> = getJson("/facets").optJSONArray(name).objects()
        .map { Genre(it.optString("id"), it.optString("name"), it.optInt("count")) }
        .filter { it.count > 0 }

    @Volatile
    private var selectionsCache: List<Selection>? = null

    /** "Подборки"; the picture is the poster of the first film in the list. */
    suspend fun selections(): List<Selection> = selectionsCache
        ?: allPages("/collections").map { c ->
            val poster = c.optJSONArray("posters").strings().firstOrNull()
            Selection(c.optString("id"), c.optString("title"), poster?.let { image(it, POSTER) })
        }.distinctBy { it.id }.also { if (it.isNotEmpty()) selectionsCache = it }

    suspend fun search(query: String): SearchResult =
        SearchResult(getJson("/search", "q" to query).optJSONArray("films").objects().map(::movieShort))

    /** Visitors' comments on a film, newest first (read-only: posting needs a site account). */
    suspend fun comments(movieId: String): List<Comment> {
        val all = allPages("/films/$movieId/comments", "sort" to "new")
        val authors = all.associate { it.optString("id") to it.author() }
        return all.mapNotNull { c ->
            val text = c.optStringOrNull("body")?.trim()?.ifBlank { null } ?: return@mapNotNull null
            Comment(
                id = c.optString("id"),
                user = c.author() ?: "гость",
                text = text,
                createdAt = c.optStringOrNull("createdAt"),
                toUser = c.optStringOrNull("parentId")?.let { authors[it] },
                votes = c.optInt("score"),
                spoiler = c.optBoolean("spoiler"),
            )
        }.sortedByDescending { it.createdAt ?: "" }
    }

    private fun JSONObject.author() = optJSONObject("author")?.optStringOrNull("nickname")

    suspend fun movie(id: String): MovieDetails {
        val m = getJson("/films/$id")
        val credits = m.optJSONArray("credits").objects()
        val poster = m.optStringOrNull("poster")
        fun external(source: String) = m.optJSONArray("external").objects()
            .firstOrNull { it.optString("source") == source }?.optStringOrNull("value")
        return MovieDetails(
            id = m.optString("id"),
            name = m.optString("title"),
            internationalName = m.optStringOrNull("originalTitle"),
            year = m.optStringOrNull("year"),
            description = m.optStringOrNull("description"),
            genres = m.optJSONArray("genres").names(),
            countries = m.optJSONArray("countries").names(),
            directors = credits.filter { it.optString("kind") == "director" }
                .mapNotNull { it.optJSONObject("person")?.optStringOrNull("name") },
            quality = m.optStringOrNull("quality"),
            translation = m.optJSONArray("translations").strings(),
            ratingImdb = external("imdb"),
            ratingKp = external("kinopoisk"),
            ratingOc = m.optStringOrNull("rating"),
            posterThumb = poster?.let { image(it, POSTER) },
            posterOriginal = poster?.let { image(it, 600) },
            frames = m.optJSONArray("frames").strings().map { image(it, 720) },
            files = m.optJSONArray("parts").objects().mapIndexed(::videoFile),
            persons = credits.mapNotNull { c ->
                val p = c.optJSONObject("person") ?: return@mapNotNull null
                Person(
                    id = p.optString("id"),
                    name = p.optString("name"),
                    photo = p.optStringOrNull("photo")?.let { image(it, 200) },
                    role = c.optStringOrNull("role"),
                    character = c.optStringOrNull("character"),
                )
            },
            similar = m.optJSONArray("similar").objects().map(::movieShort),
            commentCount = m.optInt("comments"),
        )
    }

    /** The direct MP4 link of a film's file: the site hands it out when a viewing session is opened. */
    suspend fun streamUrl(movieId: String, file: VideoFile): String {
        val body = JSONObject().put("assetId", file.id.toLong())
        return request("/films/$movieId/sessions", body).optStringOrNull("url")?.let(::absolute)
            ?: throw IOException("no video link")
    }

    // ---------------------------------------------------------------- helpers

    /** Poster width for cards and lists. */
    private const val POSTER = 300

    /** Stops a paged list that never ends. */
    private const val MAX_PAGES = 30

    /** Pictures are addressed by id and width: posters have 120/200/300/440/600, frames also 720. */
    private fun image(id: String, width: Int) = "$BASE/img/$id/$width"

    private fun absolute(path: String) = if (path.startsWith("/")) BASE + path else path

    private fun JSONArray?.names() = objects().mapNotNull { it.optStringOrNull("name") }

    /** Lists carry only the site's own rating; IMDb and КиноПоиск are on the film page alone. */
    private fun movieShort(o: JSONObject) = MovieShort(
        id = o.optString("id"),
        name = o.optString("title"),
        internationalName = o.optStringOrNull("originalTitle"),
        year = o.optStringOrNull("year"),
        poster = o.optStringOrNull("poster")?.let { image(it, POSTER) },
        ratingOc = o.optStringOrNull("rating"),
    )

    private fun videoFile(index: Int, o: JSONObject): VideoFile {
        val s = o.optLong("seconds")
        return VideoFile(
            id = o.optString("id"),
            name = o.optStringOrNull("title") ?: "Часть ${index + 1}",
            durationSeconds = s,
            durationText = if (s > 0) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else null,
        )
    }

    /** All items of a list that is paged with a cursor. */
    private suspend fun allPages(path: String, vararg params: Pair<String, Any?>): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        var cursor: String? = null
        for (i in 0 until MAX_PAGES) {
            val r = getJson(path, *params, "cursor" to cursor)
            out += r.optJSONArray("items").objects()
            cursor = r.optStringOrNull("nextCursor") ?: break
        }
        return out
    }

    private suspend fun getJson(path: String, vararg params: Pair<String, Any?>): JSONObject {
        val query = params.filter { it.second != null }
            .joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v.toString(), "UTF-8") }
        return request(if (query.isEmpty()) path else "$path?$query")
    }

    /** GET, or POST when there is a [body]. */
    private suspend fun request(path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val c = URL(API + path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Referer", "$BASE/")
            c.setRequestProperty("Accept-Language", "ru")
            if (body != null) {
                val bytes = body.toString().toByteArray()
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Origin", BASE)   // POSTs without it get 403 bad_origin
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            if (code !in 200..299) {
                // Errors are {"code", "message" (Russian), "requestId"}.
                val message = try {
                    c.errorStream?.bufferedReader()?.use { JSONObject(it.readText()).optStringOrNull("message") }
                } catch (e: Exception) {
                    null
                }
                throw IOException(message ?: "HTTP $code")
            }
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }
}

// ---------------------------------------------------------------- org.json helpers

internal fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }
}

internal fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { i -> optString(i).takeIf { it.isNotBlank() && it != "null" } }
}

internal fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeIf { it.isNotBlank() && it != "null" }
}
