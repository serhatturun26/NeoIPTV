package com.neoiptv.player

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Kind(val label: String) {
    LIVE("Canlı TV"), MOVIE("Filmler"), SERIES("Diziler"), EPISODE("Bölümler")
}

data class Source(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val xtream: Boolean,
    val address: String,
    val user: String = "",
    val password: String = ""
) {
    fun json() = JSONObject().put("id", id).put("name", name).put("xtream", xtream)
        .put("address", address).put("user", user).put("password", password)
    companion object {
        fun from(j: JSONObject) = Source(j.getString("id"), j.getString("name"),
            j.optBoolean("xtream"), j.getString("address"), j.optString("user"), j.optString("password"))
    }
}

// Provider-supplied episode identity. Optional for old saved records and M3U.
data class EpisodeLink(
    val seriesStreamId: String,
    val seriesTitle: String,
    val season: Int?,
    val number: Int?
) {
    fun label(): String = listOfNotNull(season?.let { "$it. Sezon" },
        number?.let { "$it. Bölüm" }).joinToString(" • ")

    fun json() = JSONObject().put("seriesStreamId", seriesStreamId)
        .put("seriesTitle", seriesTitle).put("season", season ?: JSONObject.NULL)
        .put("number", number ?: JSONObject.NULL)

    companion object {
        fun from(j: JSONObject) = EpisodeLink(j.optString("seriesStreamId"),
            j.optString("seriesTitle"), j.optInt("season", -1).takeIf { it >= 0 },
            j.optInt("number", -1).takeIf { it >= 0 })
    }
}

data class Media(
    val id: String,
    val title: String,
    val kind: Kind,
    val category: String = "Genel",
    val image: String = "",
    val url: String = "",
    val streamId: String = "",
    val detail: String = "",
    val hls: Boolean = false,
    val metadata: MovieInfo? = null,
    val episode: EpisodeLink? = null,
    val epgId: String = "",
    val epgName: String = "",
    val epgUrl: String = ""
) {
    fun json() = JSONObject().put("id", id).put("title", title).put("kind", kind.name)
        .put("category", category).put("image", image).put("url", url)
        .put("streamId", streamId).put("detail", detail).put("hls", hls)
        .apply { metadata?.let { put("metadata", it.json()) }; episode?.let { put("episode", it.json()) }
            if (epgId.isNotBlank()) put("epgId", epgId)
            if (epgName.isNotBlank()) put("epgName", epgName)
            if (epgUrl.isNotBlank()) put("epgUrl", epgUrl)
        }
    companion object {
        fun from(j: JSONObject) = Media(j.getString("id"), j.getString("title"),
            Kind.valueOf(j.getString("kind")), j.optString("category", "Genel"), j.optString("image"),
            j.optString("url"), j.optString("streamId"), j.optString("detail"), j.optBoolean("hls"),
            j.optJSONObject("metadata")?.let { MovieInfo.from(it) },
            j.optJSONObject("episode")?.let { EpisodeLink.from(it) },
            j.optString("epgId"), j.optString("epgName"), j.optString("epgUrl"))
    }
}

data class MovieInfo(
    val title: String = "",
    val year: String = "",
    val plot: String = "",
    val genre: String = "",
    val duration: String = "",
    val director: String = "",
    val cast: String = "",
    val poster: String = "",
    val imdbRating: String = "",
    val providerRating: String = "",
    val providerError: Boolean = false,
    val releaseDate: String = ""
) {
    fun json() = JSONObject()
        .put("title", title).put("year", year).put("plot", plot)
        .put("genre", genre).put("duration", duration)
        .put("director", director).put("cast", cast).put("poster", poster)
        .put("imdbRating", imdbRating).put("providerRating", providerRating)
        .put("releaseDate", releaseDate)

    companion object {
        private val yearPattern = Regex("""(?<!\d)(?:18|19|20)\d{2}(?!\d)""")
        private val titleYearPattern = Regex("""(?:\(((?:18|19|20)\d{2})\)|\[((?:18|19|20)\d{2})])\s*$""")
        private val titleSuffixPattern = Regex("""\s*(?:\((?:18|19|20)\d{2}\)|\[(?:18|19|20)\d{2}])\s*$""")
        private val yearToken = Regex("""(?:18|19|20)\d{2}""")
        private val isoDatePattern = Regex("""^((?:18|19|20)\d{2})[-/](\d{1,2})[-/](\d{1,2})(?:[T ].*)?$""")
        private val dotDatePattern = Regex("""^(\d{1,2})\.(\d{1,2})\.((?:18|19|20)\d{2})$""")
        private val ratingPattern = Regex("""^(\d+(?:[.,]\d+)?)\s*(?:/\s*(\d+))?$""")

        private fun clean(value: String): String = value.trim().takeUnless {
            it.isBlank() || it.equals("null", true) || it.equals("N/A", true) || it == "-"
        }.orEmpty()

        private fun year(value: String): String = yearPattern.find(value)?.value.orEmpty()

        // Use standalone year tags or a parenthesized/bracketed year, never
        // resolutions such as 1920x1080 or arbitrary digits inside a title.
        fun titleYear(raw: String): String {
            for (part in raw.split('|').drop(1)) {
                val candidate = part.trim().removeSurrounding("(", ")").removeSurrounding("[", "]").trim()
                if (yearToken.matches(candidate)) return candidate
            }
            val match = titleYearPattern.find(raw.substringBefore('|').trim()) ?: return ""
            return match.groupValues[1].ifBlank { match.groupValues[2] }
        }

        // Store a real day/month only when the provider's format is unambiguous.
        // ISO and dotted day.month.year are supported; numeric US/EU slash
        // dates without a leading year are not guessed.
        fun exactReleaseDate(raw: String): String {
            val value = raw.trim()
            val iso = isoDatePattern.matchEntire(value)
            val dot = dotDatePattern.matchEntire(value)
            val parts = when {
                iso != null -> listOf(iso.groupValues[1], iso.groupValues[2], iso.groupValues[3])
                dot != null -> listOf(dot.groupValues[3], dot.groupValues[2], dot.groupValues[1])
                else -> return ""
            }
            return runCatching {
                java.time.LocalDate.of(parts[0].toInt(), parts[1].toInt(), parts[2].toInt()).toString()
            }.getOrDefault("")
        }

        fun titleOnly(raw: String): String = raw.substringBefore('|')
            .replace(titleSuffixPattern, "")
            .trim().ifBlank { raw.trim() }

        private fun readText(obj: JSONObject, key: String): String {
            val value = obj.opt(key)
            if (value is JSONArray) return (0 until value.length()).mapNotNull { i ->
                when (val entry = value.opt(i)) {
                    is String -> clean(entry).takeIf { it.isNotBlank() }
                    is JSONObject -> clean(entry.optString("name")).takeIf { it.isNotBlank() }
                    else -> null
                }
            }.joinToString(", ")
            if (value is JSONObject) return ""
            return clean(obj.optString(key, ""))
        }

        private fun field(objects: List<JSONObject>, vararg keys: String): String {
            for (key in keys) for (obj in objects) {
                val value = readText(obj, key)
                if (value.isNotBlank()) return value
            }
            return ""
        }

        private fun rating(value: String, scale: Int): String {
            val match = ratingPattern.matchEntire(value.trim()) ?: return ""
            val declaredScale = match.groupValues[2].toIntOrNull()
            if (declaredScale != null && declaredScale != scale) return ""
            val n = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return ""
            if (!n.isFinite() || n <= 0.0 || n > scale) return ""
            return String.format(Locale.US, "%.1f", n)
        }

        fun basic(media: Media): MovieInfo {
            val saved = media.metadata ?: MovieInfo()
            return saved.copy(
                title = saved.title.ifBlank { titleOnly(media.title) },
                year = saved.year.ifBlank { exactReleaseDate(saved.releaseDate).take(4) }.ifBlank { titleYear(media.title) },
                plot = saved.plot.ifBlank { clean(media.detail) },
                poster = saved.poster.ifBlank { media.image }
            )
        }

        fun from(j: JSONObject): MovieInfo = MovieInfo(
            title = clean(j.optString("title")),
            year = clean(j.optString("year")),
            plot = clean(j.optString("plot")),
            genre = clean(j.optString("genre")),
            duration = clean(j.optString("duration")),
            director = clean(j.optString("director")),
            cast = clean(j.optString("cast")),
            poster = clean(j.optString("poster")),
            imdbRating = rating(j.optString("imdbRating"), 10),
            providerRating = clean(j.optString("providerRating")),
            releaseDate = exactReleaseDate(j.optString("releaseDate"))
        )

        fun parse(objects: List<JSONObject>, fallback: MovieInfo = MovieInfo()): MovieInfo {
            val rawTitle = field(objects, "name", "title", "o_name", "tvg-name")
            val dateFields = listOf("releasedate", "release_date", "releaseDate",
                "first_air_date", "firstAirDate", "air_date", "year")
            val declaredYear = year(field(objects, "year"))
            val exactDate = dateFields.asSequence().flatMap { key -> objects.asSequence().map { readText(it, key) } }
                .map(::exactReleaseDate).firstOrNull { it.isNotBlank() }.orEmpty()
            val fieldYear = dateFields.asSequence().flatMap { key -> objects.asSequence().map { readText(it, key) } }
                .map(::year).firstOrNull { it.isNotBlank() }.orEmpty()
            val releaseYear = declaredYear.ifBlank { exactDate.take(4) }.ifBlank { fieldYear }
                .ifBlank { titleYear(rawTitle) }.ifBlank { fallback.year }
            val release = exactDate.ifBlank { fallback.releaseDate }
                .takeIf { releaseYear.isNotBlank() && it.take(4) == releaseYear }.orEmpty()
            val imdb = rating(field(objects, "imdb_rating", "imdbRating", "imdb_score",
                "imdb-rating", "IMDbRating", "imdb"), 10)
            fun providerScore(scale: Int?, vararg keys: String): ProviderScore? {
                for (key in keys) for (obj in objects) {
                    ProviderScore.parse(readText(obj, key), scale)?.let { return it }
                }
                return null
            }
            val score = providerScore(5, "rating_5based", "rating-5based") ?:
                providerScore(10, "rating_10based", "rating-10based") ?:
                providerScore(null, "provider_rating", "provider-rating", "providerRating", "rating", "score")
            val providerRating = score?.sourceText() ?: fallback.providerRating
            val seconds = field(objects, "duration_secs", "duration-seconds").toLongOrNull()
            val duration = field(objects, "duration", "runtime").ifBlank {
                if (seconds != null && seconds >= 60) "${seconds / 60} dk" else ""
            }
            return fallback.copy(
                title = if (rawTitle.isBlank()) fallback.title else titleOnly(rawTitle),
                year = releaseYear,
                releaseDate = release,
                plot = field(objects, "plot", "description", "overview", "tvg-description")
                    .ifBlank { fallback.plot },
                genre = field(objects, "genre", "genres", "tvg-genre").ifBlank { fallback.genre },
                duration = duration.ifBlank { fallback.duration },
                director = field(objects, "director").ifBlank { fallback.director },
                cast = field(objects, "cast", "actors").ifBlank { fallback.cast },
                poster = field(objects, "movie_image", "cover_big", "cover", "stream_icon", "tvg-logo")
                    .ifBlank { fallback.poster },
                imdbRating = imdb.ifBlank { fallback.imdbRating },
                providerRating = providerRating
            )
        }
    }
}

data class EpgProgram(
    val title: String,
    val description: String,
    val startText: String,
    val endText: String,
    val startMs: Long?,
    val endMs: Long?,
    val providerNow: Boolean
) {
    fun isNow(now: Long = System.currentTimeMillis()): Boolean {
        val start = startMs
        val end = endMs
        return if (start != null && end != null && end > start) now in start until end
        else providerNow
    }

    fun progress(now: Long = System.currentTimeMillis()): Int? {
        val start = startMs ?: return null
        val end = endMs ?: return null
        if (end <= start || now < start || now >= end) return null
        return ((now - start).toDouble() * 100 / (end - start)).toInt().coerceIn(0, 100)
    }
}

private fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }

private fun httpUrl(s: String): HttpUrl =
    s.trim().toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
        ?: throw IOException("Geçersiz HTTP/HTTPS adresi.")

private fun JSONObject.clean(key: String, fallback: String = "") =
    if (isNull(key)) fallback else optString(key, fallback).ifBlank { fallback }

class Catalog {
    val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun get(url: HttpUrl): Pair<String, HttpUrl> {
        val request = Request.Builder().url(url).header("User-Agent", "NeoIPTV/2.0").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Sunucu yanıtı: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Sunucu boş yanıt verdi.")
            if (body.contentLength() > 32L * 1024 * 1024) throw IOException("Liste çok büyük.")
            val buffer = body.source()
            val limit = 32L * 1024 * 1024
            if (buffer.request(limit + 1)) throw IOException("Liste çok büyük.")
            return buffer.readUtf8().removePrefix("\uFEFF") to response.request.url
        }
    }

    private fun path(source: Source, vararg parts: String): HttpUrl {
        val base = httpUrl(source.address)
        val clean = base.newBuilder().query(null).fragment(null)
        parts.forEach { clean.addPathSegment(it) }
        return clean.build()
    }

    private fun api(source: Source, action: String = "", vararg extra: Pair<String, String>): String {
        val builder = path(source, "player_api.php").newBuilder()
            .addQueryParameter("username", source.user)
            .addQueryParameter("password", source.password)
        if (action.isNotBlank()) builder.addQueryParameter("action", action)
        for ((k, v) in extra) builder.addQueryParameter(k, v)
        return get(builder.build()).first
    }

    fun verify(source: Source) {
        httpUrl(source.address)
        if (source.xtream) {
            val info = JSONObject(api(source)).optJSONObject("user_info")
            if (info?.optInt("auth", 0) != 1) throw IOException("Xtream giriş bilgilerini kontrol et.")
        }
    }

    private fun stream(source: Source, folder: String, id: String, extension: String): String =
        path(source, folder, source.user, source.password, "$id.$extension").toString()

    fun load(source: Source, kind: Kind): List<Media> {
        if (!source.xtream) return playlist(source).filter { it.kind == (if (kind == Kind.SERIES) Kind.EPISODE else kind) }
        val categoryAction = when (kind) {
            Kind.LIVE -> "get_live_categories"
            Kind.MOVIE -> "get_vod_categories"
            Kind.SERIES -> "get_series_categories"
            else -> return emptyList()
        }
        val action = when (kind) {
            Kind.LIVE -> "get_live_streams"
            Kind.MOVIE -> "get_vod_streams"
            Kind.SERIES -> "get_series"
            else -> return emptyList()
        }
        val categories = runCatching {
            JSONArray(api(source, categoryAction)).objects().associate {
                it.clean("category_id") to it.clean("category_name", "Genel")
            }
        }.getOrDefault(emptyMap())
        return JSONArray(api(source, action)).objects().mapNotNull { item ->
            val id = item.clean(if (kind == Kind.SERIES) "series_id" else "stream_id")
            if (id.isBlank()) return@mapNotNull null
            val ext = item.clean("container_extension", if (kind == Kind.LIVE) "ts" else "mp4")
                .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: if (kind == Kind.LIVE) "ts" else "mp4"
            val url = when (kind) {
                Kind.LIVE -> stream(source, "live", id, ext)
                Kind.MOVIE -> stream(source, "movie", id, ext)
                else -> ""
            }
            Media("${source.id}:${kind.name}:$id", item.clean("name", "İsimsiz"), kind,
                categories[item.clean("category_id")] ?: item.clean("category_name", "Genel"),
                item.clean("stream_icon", item.clean("cover")), url, id,
                item.clean("plot"), ext.equals("m3u8", true),
                if (kind == Kind.MOVIE || kind == Kind.SERIES)
                    MovieInfo.parse(listOf(item)) else null)
        }
    }

    // Only the active IPTV provider is queried. M3U entries use embedded metadata.
    fun movieInfo(source: Source?, media: Media): MovieInfo {
        val fallback = MovieInfo.basic(media)
        val profile = source ?: return fallback
        if (!profile.xtream || media.streamId.isBlank() ||
            media.kind !in listOf(Kind.MOVIE, Kind.SERIES)) return fallback
        val series = media.kind == Kind.SERIES
        return try {
            val root = JSONObject(api(profile,
                if (series) "get_series_info" else "get_vod_info",
                (if (series) "series_id" else "vod_id") to media.streamId))
            val info = MovieInfo.parse(listOfNotNull(root.optJSONObject("info"),
                root.optJSONObject("movie_data"), root), fallback)
            val image = info.poster
            val resolved = if (image.isNotBlank()) httpUrl(profile.address).resolve(image)?.toString() else null
            info.copy(poster = resolved ?: fallback.poster)
        } catch (_: Exception) {
            fallback.copy(providerError = true)
        }
    }

    fun episodes(source: Source, series: Media): List<Media> {
        val result = JSONObject(api(source, "get_series_info", "series_id" to series.streamId))
        val episodes = result.opt("episodes")
        // Only numeric season keys or explicit fields count as provider metadata.
        val seasons: List<Pair<Int?, JSONArray>> = when (episodes) {
            is JSONObject -> episodes.keys().asSequence().mapNotNull { key ->
                episodes.optJSONArray(key)?.let { key.toIntOrNull()?.takeIf { n -> n >= 0 } to it }
            }.toList()
            is JSONArray -> (0 until episodes.length()).mapNotNull { i ->
                episodes.optJSONArray(i)?.let { null to it }
            } + listOf(null to episodes) // Also supports flat or mixed arrays.
            else -> emptyList()
        }
        return seasons.flatMap { (groupSeason, contents) ->
            contents.objects().mapNotNull { item ->
                val id = item.clean("id")
                if (id.isBlank()) return@mapNotNull null
                val season = item.clean("season").toIntOrNull()?.takeIf { it >= 0 } ?: groupSeason
                val number = item.clean("episode_num").toIntOrNull()?.takeIf { it >= 0 }
                val title = item.clean("title", number?.let { "Bölüm $it" } ?: "Bölüm")
                val info = item.optJSONObject("info")
                val ext = item.clean("container_extension", "mp4")
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp4"
                Media("${source.id}:EPISODE:$id", title, Kind.EPISODE,
                    season?.let { "$it. Sezon" } ?: "Sezon bilgisi yok",
                    info?.clean("movie_image", series.image) ?: series.image,
                    stream(source, "series", id, ext), id, info?.clean("plot") ?: "",
                    ext.equals("m3u8", true), info?.let { MovieInfo.parse(listOf(it)) },
                    EpisodeLink(series.streamId, series.title, season, number))
            }
        }.distinctBy { it.id }.sortedWith(compareBy<Media> { it.episode?.season ?: Int.MAX_VALUE }
            .thenBy { it.episode?.number ?: Int.MAX_VALUE })
    }

    fun playlist(source: Source): List<Media> {
        val (text, base) = get(httpUrl(source.address))
        if (text.lineSequence().any { it.trim().startsWith("#EXT-X-", true) }) {
            return listOf(Media("${source.id}:HLS", source.name, Kind.LIVE, "M3U8", url = source.address, hls = true))
        }
        if (!text.trimStart().startsWith("#EXTM3U", true) && !text.contains("#EXTINF", true))
            throw IOException("Geçerli M3U/M3U8 listesi bulunamadı.")
        val result = mutableListOf<Media>()
        var title = ""
        var category = "Genel"
        var image = ""
        var movieMetadata = JSONObject()
        val attributePattern = Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|([^\s,]+))""")
        fun attrsOf(line: String): Map<String, String> = attributePattern.findAll(line).associate { match ->
            match.groupValues[1].lowercase(Locale.ROOT) to
                (match.groups[2]?.value ?: match.groupValues[3])
        }
        fun guideUrl(attrs: Map<String, String>): String = sequenceOf("url-tvg", "x-tvg-url", "tvg-url")
            .flatMap { attrs[it].orEmpty().split(',').asSequence() }
            .mapNotNull { base.resolve(it.trim())?.takeIf { u ->
                it.isNotBlank() && u.username.isEmpty() && u.password.isEmpty()
            } }.firstOrNull()?.toString().orEmpty()
        val headerGuide = guideUrl(attrsOf(text.lineSequence().firstOrNull {
            it.trim().startsWith("#EXTM3U", true)
        }.orEmpty()))
        var epgId = ""
        var epgName = ""
        var epgUrl = headerGuide
        val attributes = listOf("plot", "description", "overview", "tvg-description",
            "genre", "tvg-genre", "year", "releasedate", "release_date", "releaseDate",
            "first_air_date", "firstAirDate", "air_date", "duration",
            "runtime", "director", "cast", "actors", "imdb-rating", "imdb_rating",
            "imdbRating", "imdb_score", "imdb", "rating", "score",
            "provider_rating", "provider-rating", "providerRating",
            "rating_5based", "rating-5based", "rating_10based", "rating-10based")
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF", true) -> {
                    // The separator is the first comma outside quoted attributes.
                    var quoted = false
                    val split = line.indexOfFirst { c ->
                        if (c == '"') quoted = !quoted
                        c == ',' && !quoted
                    }
                    title = if (split >= 0) line.substring(split + 1).trim() else ""
                    val prefix = if (split >= 0) line.substring(0, split) else line
                    val attrs = attrsOf(prefix)
                    epgId = attrs["tvg-id"].orEmpty().trim()
                    epgName = attrs["tvg-name"].orEmpty().trim()
                    epgUrl = guideUrl(attrs).ifBlank { headerGuide }
                    category = attrs["group-title"].orEmpty().ifBlank { "Genel" }
                    image = attrs["tvg-logo"].orEmpty()
                    movieMetadata = JSONObject()
                    for (key in attributes) {
                        val value = attrs[key.lowercase(Locale.ROOT)].orEmpty()
                        if (value.isNotBlank()) movieMetadata.put(key, value)
                    }
                    val secs = line.substringAfter(':').trim().takeWhile { it.isDigit() }.toLongOrNull()
                    if (secs != null && secs >= 60) movieMetadata.put("duration_secs", secs)
                }
                line.startsWith("#EXTGRP:", true) -> category = line.substringAfter(':').trim().ifBlank { "Genel" }
                line.startsWith("#EXTDESC:", true) -> movieMetadata.put("description", line.substringAfter(':').trim())
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val url = base.resolve(line)
                    if (url != null && url.scheme in listOf("http", "https")) {
                        val label = title.ifBlank { "Yayın ${result.size + 1}" }
                        val path = url.encodedPath.lowercase(Locale.ROOT)
                        val group = category.lowercase(Locale.ROOT)
                        val kind = when {
                            path.contains("/series/") || group.contains("dizi") || group.contains("series") -> Kind.EPISODE
                            path.contains("/movie/") || path.endsWith(".mp4") || path.endsWith(".mkv") ||
                                group.contains("vod") || group.contains("film") -> Kind.MOVIE
                            else -> Kind.LIVE
                        }
                        val hash = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(url.toString().toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
                        val poster = image.takeIf { it.isNotBlank() }?.let { base.resolve(it)?.toString() }.orEmpty()
                        val metadata = if (kind == Kind.MOVIE || kind == Kind.EPISODE)
                            MovieInfo.parse(listOf(movieMetadata), MovieInfo(
                                title = MovieInfo.titleOnly(label), year = MovieInfo.titleYear(label), poster = poster))
                            else null
                        result.add(Media("${source.id}:M3U:$hash", label, kind, category,
                            poster, url.toString(), detail = metadata?.plot.orEmpty(),
                            hls = url.encodedPath.endsWith(".m3u8", true), metadata = metadata,
                            epgId = if (kind == Kind.LIVE) epgId else "",
                            epgName = if (kind == Kind.LIVE) epgName else "",
                            epgUrl = if (kind == Kind.LIVE) epgUrl else ""))
                    }
                    title = ""; category = "Genel"; image = ""; movieMetadata = JSONObject()
                    epgId = ""; epgName = ""; epgUrl = headerGuide
                }
            }
        }
        return result.distinctBy { it.id }
    }

    fun epg(source: Source, media: Media): List<EpgProgram> {
        if (media.kind != Kind.LIVE || !media.id.startsWith(source.id + ":")) return emptyList()
        if (!source.xtream) return XmlTvGuide.programs(source, media, client)
        if (media.streamId.isBlank()) return emptyList()
        val root = JSONObject(api(source, "get_short_epg", "stream_id" to media.streamId, "limit" to "32"))
        fun decode(value: String): String {
            if (value.isBlank()) return ""
            return runCatching {
                val decoded = String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.contains('\uFFFD') || decoded.any { it.isISOControl() && it !in "\r\n\t" }) value
                else decoded
            }.getOrDefault(value)
        }
        fun epoch(value: String): Long? {
            val number = value.trim().toLongOrNull() ?: return null
            // Xtream genellikle Unix saniyesi verir; milisaniyeyi de destekle.
            return when (number) {
                in 946684800L..4102444800L -> number * 1000L
                in 946684800000L..4102444800000L -> number
                else -> null
            }
        }
        val programs = root.optJSONArray("epg_listings")?.objects()?.map {
            EpgProgram(
                decode(it.clean("title", "Program")).ifBlank { "Program" },
                decode(it.clean("description")),
                it.clean("start"), it.clean("end"),
                epoch(it.clean("start_timestamp")),
                epoch(it.clean("stop_timestamp").ifBlank { it.clean("end_timestamp") }),
                it.clean("now_playing").lowercase(Locale.ROOT) in listOf("1", "true")
            )
        }.orEmpty()
        return if (programs.all { it.startMs != null }) programs.sortedBy { it.startMs } else programs
    }
}

/** Sensitive profiles and saved streams are encrypted locally; backup is disabled in the manifest. */
class Vault(context: Context) {
    private val prefs = context.getSharedPreferences("neo_v2_vault", Context.MODE_PRIVATE)
    private val alias = "neo_iptv_v2_aes"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }
    fun put(name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(data, Base64.NO_WRAP)).apply()
    }
    fun get(name: String): String? {
        val value = prefs.getString(name, null) ?: return null
        val pair = value.split(':', limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(pair[0], Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(pair[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }
    fun remove(name: String) { prefs.edit().remove(name).apply() }
}
