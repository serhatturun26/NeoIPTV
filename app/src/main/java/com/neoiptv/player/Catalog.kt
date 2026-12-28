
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
    LIVE("Canlı TV"),
    MOVIE("Filmler"),
    SERIES("Diziler"),
    EPISODE("Bölümler")
}

data class Source(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val xtream: Boolean,
    val address: String,
    val user: String = "",
    val password: String = ""
) {

    fun json() = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("xtream", xtream)
        .put("address", address)
        .put("user", user)
        .put("password", password)

    companion object {

        fun from(j: JSONObject) = Source(
            j.getString("id"),
            j.getString("name"),
            j.optBoolean("xtream"),
            j.getString("address"),
            j.optString("user"),
            j.optString("password")
        )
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
    val hls: Boolean = false
) {

    fun json() = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("kind", kind.name)
        .put("category", category)
        .put("image", image)
        .put("url", url)
        .put("streamId", streamId)
        .put("detail", detail)
        .put("hls", hls)

    companion object {

        fun from(j: JSONObject) = Media(
            j.getString("id"),
            j.getString("title"),
            Kind.valueOf(j.getString("kind")),
            j.optString("category", "Genel"),
            j.optString("image"),
            j.optString("url"),
            j.optString("streamId"),
            j.optString("detail"),
            j.optBoolean("hls")
        )
    }
}

// GELİŞMİŞ EPG MODELİ

data class EpgProgram(
    val title: String,
    val description: String,
    val startText: String,
    val endText: String,
    val startMs: Long?,
    val endMs: Long?,
    val providerNow: Boolean
) {

    fun isNow(
        now: Long = System.currentTimeMillis()
    ): Boolean {

        val start = startMs
        val end = endMs

        return if (
            start != null &&
            end != null &&
            end > start
        ) {

            now in start until end

        } else {

            providerNow
        }
    }

    fun progress(
        now: Long = System.currentTimeMillis()
    ): Int? {

        val start = startMs ?: return null
        val end = endMs ?: return null

        if (
            end <= start ||
            now < start ||
            now >= end
        ) return null

        return (
            (now - start).toDouble() *
                100 / (end - start)
        ).toInt().coerceIn(0, 100)
    }
}

private fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).mapNotNull {
        optJSONObject(it)
    }

private fun httpUrl(s: String): HttpUrl =

    s.trim()
        .toHttpUrlOrNull()
        ?.takeIf {
            it.username.isEmpty() &&
                it.password.isEmpty()
        }
        ?: throw IOException(
            "Geçersiz HTTP/HTTPS adresi."
        )

private fun JSONObject.clean(
    key: String,
    fallback: String = ""
) = if (isNull(key)) {

    fallback

} else {

    optString(key, fallback).ifBlank {
        fallback
    }
}

class Catalog {

    val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun get(
        url: HttpUrl
    ): Pair<String, HttpUrl> {

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "NeoIPTV/2.0")
            .build()

        client.newCall(request)
            .execute()
            .use { response ->

                if (!response.isSuccessful) {

                    throw IOException(
                        "Sunucu yanıtı: HTTP ${response.code}"
                    )
                }

                val body = response.body
                    ?: throw IOException(
                        "Sunucu boş yanıt verdi."
                    )

                if (
                    body.contentLength() >
                    32L * 1024 * 1024
                ) {

                    throw IOException(
                        "Liste çok büyük."
                    )
                }

                val buffer = body.source()

                val limit = 32L * 1024 * 1024

                if (buffer.request(limit + 1)) {

                    throw IOException(
                        "Liste çok büyük."
                    )
                }

                return buffer.readUtf8()
                    .removePrefix("\uFEFF") to response.request.url
            }
    }

    private fun path(
        source: Source,
        vararg parts: String
    ): HttpUrl {

        val base = httpUrl(source.address)

        val clean = base.newBuilder()
            .query(null)
            .fragment(null)

        parts.forEach {
            clean.addPathSegment(it)
        }

        return clean.build()
    }

    private fun api(
        source: Source,
        action: String = "",
        vararg extra: Pair<String, String>
    ): String {

        val builder = path(
            source,
            "player_api.php"
        ).newBuilder()

            .addQueryParameter(
                "username",
                source.user
            )

            .addQueryParameter(
                "password",
                source.password
            )

        if (action.isNotBlank()) {

            builder.addQueryParameter(
                "action",
                action
            )
        }

        for ((k, v) in extra) {

            builder.addQueryParameter(k, v)
        }

        return get(builder.build()).first
    }

    fun verify(source: Source) {

        httpUrl(source.address)

        if (source.xtream) {

            val info = JSONObject(
                api(source)
            ).optJSONObject("user_info")

            if (info?.optInt("auth", 0) != 1) {

                throw IOException(
                    "Xtream giriş bilgilerini kontrol et."
                )
            }
        }
    }

    private fun stream(
        source: Source,
        folder: String,
        id: String,
        extension: String
    ): String = path(
        source,
        folder,
        source.user,
        source.password,
        "$id.$extension"
    ).toString()

    fun load(
        source: Source,
        kind: Kind
    ): List<Media> {

        if (!source.xtream) {

            return playlist(source).filter {

                it.kind == (
                    if (kind == Kind.SERIES)
                        Kind.EPISODE
                    else
                        kind
                    )
            }
        }

        val categoryAction = when (kind) {

            Kind.LIVE ->
                "get_live_categories"

            Kind.MOVIE ->
                "get_vod_categories"

            Kind.SERIES ->
                "get_series_categories"

            else ->
                return emptyList()
        }

        val action = when (kind) {

            Kind.LIVE ->
                "get_live_streams"

            Kind.MOVIE ->
                "get_vod_streams"

            Kind.SERIES ->
                "get_series"

            else ->
                return emptyList()
        }

        val categories = runCatching {

            JSONArray(
                api(source, categoryAction)
            ).objects().associate {

                it.clean("category_id") to
                    it.clean("category_name", "Genel")
            }

        }.getOrDefault(emptyMap())

        return JSONArray(
            api(source, action)
        ).objects().mapNotNull { item ->

            val id = item.clean(
                if (kind == Kind.SERIES)
                    "series_id"
                else
                    "stream_id"
            )

            if (id.isBlank()) {
                return@mapNotNull null
            }

            val ext = item.clean(
                "container_extension",
                if (kind == Kind.LIVE) "ts" else "mp4"
            ).takeIf {

                it.matches(
                    Regex("[A-Za-z0-9]{1,8}")
                )

            } ?: if (kind == Kind.LIVE) {
                "ts"
            } else {
                "mp4"
            }

            val url = when (kind) {

                Kind.LIVE ->
                    stream(source, "live", id, ext)

                Kind.MOVIE ->
                    stream(source, "movie", id, ext)

                else -> ""
            }

            Media(

                "${source.id}:${kind.name}:$id",

                item.clean("name", "İsimsiz"),

                kind,

                categories[item.clean("category_id")]
                    ?: item.clean(
                        "category_name",
                        "Genel"
                    ),

                item.clean(
                    "stream_icon",
                    item.clean("cover")
                ),

                url,

                id,

                item.clean("plot"),

                ext.equals("m3u8", true)
            )
        }
    }

    fun episodes(
        source: Source,
        series: Media
    ): List<Media> {

        val result = JSONObject(
            api(
                source,
                "get_series_info",
                "series_id" to series.streamId
            )
        )

        val episodes = result.opt("episodes")

        val seasons: List<Pair<String, JSONArray>> =
            when (episodes) {

                is JSONObject ->

                    episodes.keys()
                        .asSequence()
                        .mapNotNull { key ->

                            episodes.optJSONArray(key)
                                ?.let {
                                    key to it
                                }

                        }.toList()

                is JSONArray ->

                    (0 until episodes.length())
                        .mapNotNull { i ->

                            episodes.optJSONArray(i)
                                ?.let {
                                    (i + 1).toString() to it
                                }

                        }.ifEmpty {

                            listOf("1" to episodes)
                        }

                else -> emptyList()
            }

        return seasons.sortedBy {

            it.first.toIntOrNull() ?: Int.MAX_VALUE

        }.flatMap { (season, contents) ->

            contents.objects()
                .sortedBy {
                    it.optInt("episode_num", 0)
                }
                .mapNotNull { item ->

                    val id = item.clean("id")

                    if (id.isBlank()) {

                        return@mapNotNull null
                    }

                    val number =
                        item.clean("episode_num")

                    val title = item.clean(
                        "title",
                        "Bölüm $number"
                    )

                    val info =
                        item.optJSONObject("info")

                    val ext = item.clean(
                        "container_extension",
                        "mp4"
                    ).takeIf {

                        it.matches(
                            Regex("[A-Za-z0-9]{1,8}")
                        )

                    } ?: "mp4"

                    Media(

                        "${source.id}:EPISODE:$id",

                        title,

                        Kind.EPISODE,

                        "$season. Sezon",

                        info?.clean(
                            "movie_image",
                            series.image
                        ) ?: series.image,

                        stream(
                            source,
                            "series",
                            id,
                            ext
                        ),

                        id,

                        info?.clean("plot") ?: "",

                        ext.equals("m3u8", true)
                    )
                }
        }
    }

    // M3U VE M3U8 DESTEĞİ

    fun playlist(source: Source): List<Media> {

        val (text, base) = get(
            httpUrl(source.address)
        )

        if (
            text.lineSequence().any {

                it.trim()
                    .startsWith("#EXT-X-", true)
            }
        ) {

            return listOf(

                Media(
                    "${source.id}:HLS",
                    source.name,
                    Kind.LIVE,
                    "M3U8",
                    url = source.address,
                    hls = true
                )
            )
        }

        if (
            !text.trimStart().startsWith("#EXTM3U", true) &&
            !text.contains("#EXTINF", true)
        ) {

            throw IOException(
                "Geçerli M3U/M3U8 listesi bulunamadı."
            )
        }

        val result = mutableListOf<Media>()

        var title = ""
        var category = "Genel"
        var image = ""

        fun attr(line: String, name: String) =

            Regex("""(?i)\b${Regex.escape(name)}\s*=\s*"([^"]*)"""")

                .find(line)

                ?.groupValues

                ?.get(1)

                .orEmpty()

        for (raw in text.lineSequence()) {

            val line = raw.trim()

            when {

                line.startsWith("#EXTINF", true) -> {

                    var quoted = false

                    val split = line.indexOfFirst { c ->

                        if (c == '"') {

                            quoted = !quoted
                        }

                        c == ',' && !quoted
                    }

                    title = if (split >= 0) {

                        line.substring(
                            split + 1
                        ).trim()

                    } else {

                        ""
                    }

                    category = attr(
                        line,
                        "group-title"
                    ).ifBlank {
                        "Genel"
                    }

                    image = attr(
                        line,
                        "tvg-logo"
                    )
                }

                line.startsWith("#EXTGRP:", true) -> {

                    category = line
                        .substringAfter(':')
                        .trim()
                        .ifBlank {
                            "Genel"
                        }
                }

                line.isNotEmpty() &&
                    !line.startsWith("#") -> {

                    val url = base.resolve(line)

                    if (
                        url != null &&
                        url.scheme in listOf(
                            "http",
                            "https"
                        )
                    ) {

                        val label = title.ifBlank {

                            "Yayın ${result.size + 1}"
                        }

                        val path = url.encodedPath
                            .lowercase(Locale.ROOT)

                        val group = category
                            .lowercase(Locale.ROOT)

                        val kind = when {

                            path.contains("/series/") ||
                            group.contains("dizi") ||
                            group.contains("series") ->

                                Kind.EPISODE

                            path.contains("/movie/") ||
                            path.endsWith(".mp4") ||
                            path.endsWith(".mkv") ||
                            group.contains("vod") ||
                            group.contains("film") ->

                                Kind.MOVIE

                            else -> Kind.LIVE
                        }

                        val hash =
                            java.security.MessageDigest
                                .getInstance("SHA-256")
                                .digest(
                                    url.toString()
                                        .toByteArray()
                                )
                                .joinToString("") {

                                    "%02x".format(
                                        it.toInt() and 255
                                    )
                                }

                        result.add(

                            Media(

                                "${source.id}:M3U:$hash",

                                label,

                                kind,

                                category,

                                base.resolve(
                                    image.takeIf {
                                        it.isNotBlank()
                                    } ?: "#"
                                )
                                    ?.toString()
                                    .orEmpty()
                                    .takeIf {
                                        image.isNotBlank()
                                    }
                                    .orEmpty(),

                                url.toString(),

                                hls = url.encodedPath
                                    .endsWith(
                                        ".m3u8",
                                        true
                                    )
                            )
                        )
                    }

                    title = ""
                    category = "Genel"
                    image = ""
                }
            }
        }

        return result.distinctBy {
            it.id
        }
    }

    // NEO IPTV 3.0 GELİŞMİŞ EPG

    fun epg(
        source: Source,
        media: Media
    ): List<EpgProgram> {

        if (
            !source.xtream ||
            media.streamId.isBlank()
        ) return emptyList()

        val root = JSONObject(

            api(

                source,

                "get_short_epg",

                "stream_id" to media.streamId,

                "limit" to "12"
            )
        )

        fun decode(value: String): String {

            if (value.isBlank()) return ""

            return runCatching {

                val decoded = String(

                    Base64.decode(
                        value,
                        Base64.DEFAULT
                    ),

                    Charsets.UTF_8
                )

                if (

                    decoded.contains('\uFFFD') ||

                    decoded.any {

                        it.isISOControl() &&
                            it !in "\r\n\t"
                    }
                ) {

                    value

                } else {

                    decoded
                }

            }.getOrDefault(value)
        }

        fun epoch(value: String): Long? {

            val number = value.trim()
                .toLongOrNull()
                ?: return null

            return when (number) {

                in 946684800L..4102444800L ->

                    number * 1000L

                in 946684800000L..4102444800000L ->

                    number

                else -> null
            }
        }

        val programs = root
            .optJSONArray("epg_listings")

            ?.objects()

            ?.map {

                EpgProgram(

                    decode(
                        it.clean(
                            "title",
                            "Program"
                        )
                    ).ifBlank {
                        "Program"
                    },

                    decode(
                        it.clean("description")
                    ),

                    it.clean("start"),

                    it.clean("end"),

                    epoch(
                        it.clean("start_timestamp")
                    ),

                    epoch(
                        it.clean("stop_timestamp")
                            .ifBlank {
                                it.clean("end_timestamp")
                            }
                    ),

                    it.clean("now_playing")

                        .lowercase(Locale.ROOT) in listOf(
                            "1",
                            "true"
                        )
                )

            }.orEmpty()

        return if (
            programs.all {
                it.startMs != null
            }
        ) {

            programs.sortedBy {
                it.startMs
            }

        } else {

            programs
        }
    }
}

// GÜVENLİ HESAP DEPOLAMA

class Vault(context: Context) {

    private val prefs = context.getSharedPreferences(
        "neo_v2_vault",
        Context.MODE_PRIVATE
    )

    private val alias = "neo_iptv_v2_aes"

    private fun key(): SecretKey {

        val ks = KeyStore.getInstance(
            "AndroidKeyStore"
        ).apply {

            load(null)
        }

        (ks.getKey(alias, null) as? SecretKey)?.let {

            return it
        }

        return KeyGenerator.getInstance(

            KeyProperties.KEY_ALGORITHM_AES,

            "AndroidKeyStore"

        ).run {

            init(

                KeyGenParameterSpec.Builder(

                    alias,

                    KeyProperties.PURPOSE_ENCRYPT or
                        KeyProperties.PURPOSE_DECRYPT
                )

                    .setBlockModes(
                        KeyProperties.BLOCK_MODE_GCM
                    )

                    .setEncryptionPaddings(
                        KeyProperties.ENCRYPTION_PADDING_NONE
                    )

                    .setKeySize(256)

                    .build()
            )

            generateKey()
        }
    }

    fun put(name: String, value: String) {

        val cipher = Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

        cipher.init(
            Cipher.ENCRYPT_MODE,
            key()
        )

        val data = cipher.doFinal(
            value.toByteArray(Charsets.UTF_8)
        )

        prefs.edit()

            .putString(

                name,

                Base64.encodeToString(
                    cipher.iv,
                    Base64.NO_WRAP
                ) + ":" +

                    Base64.encodeToString(
                        data,
                        Base64.NO_WRAP
                    )
            )

            .apply()
    }

    fun get(name: String): String? {

        val value =
            prefs.getString(name, null)
                ?: return null

        val pair = value.split(
            ':',
            limit = 2
        )

        val cipher = Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

        cipher.init(

            Cipher.DECRYPT_MODE,

            key(),

            GCMParameterSpec(

                128,

                Base64.decode(
                    pair[0],
                    Base64.NO_WRAP
                )
            )
        )

        return String(

            cipher.doFinal(

                Base64.decode(
                    pair[1],
                    Base64.NO_WRAP
                )
            ),

            Charsets.UTF_8
        )
    }

    fun remove(name: String) {

        prefs.edit()
            .remove(name)
            .apply()
    }
}
