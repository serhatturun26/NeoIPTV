
package com.neoiptv.player

import android.os.SystemClock
import android.util.Xml
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.GZIPInputStream

/** The only XMLTV source is a link explicitly declared by the user's M3U playlist. */
internal object XmlTvGuide {
    private const val HOUR = 3600000L
    private const val LIMIT = 64L * 1024 * 1024
    private const val MAX_PROGRAMS = 40_000
    private const val MAX_CHANNELS = 20_000
    private data class Feed(
        val rows: Map<String, List<EpgProgram>>,
        val names: Map<String, String>,
        val loadedAt: Long,
        val error: Boolean = false
    )
    private var key: Pair<Source, String>? = null
    private var cached: Feed? = null

    // One bounded in-memory feed: no disk copies of account URLs or credentials.
    // Called on Dispatchers.IO. Concurrent channels share the same download.
    @Synchronized
    fun programs(source: Source, media: Media, client: OkHttpClient): List<EpgProgram> {
        if (media.epgUrl.isBlank()) return emptyList()
        val url = media.epgUrl.toHttpUrlOrNull()?.takeIf {
            it.username.isEmpty() && it.password.isEmpty()
        } ?: return emptyList()
        val requested = source to url.toString()
        val old = cached
        val age = SystemClock.elapsedRealtime() - (old?.loadedAt ?: 0L)
        val feed = if (key == requested && old != null &&
            age in 0L..(if (old.error) 30_000L else 30 * 60_000L)) old else {
            key = requested
            cached = null
            val fresh = try { download(client, url.toString()) }
            catch (_: Exception) { Feed(emptyMap(), emptyMap(), SystemClock.elapsedRealtime(), true) }
            cached = fresh
            fresh
        }
        if (feed.error) throw IOException("EPG alınamadı.")
        // Exact provider ID first; otherwise an unambiguous provider display name.
        val id = media.epgId.takeIf { it.isNotBlank() && feed.rows.containsKey(it) }
            ?: feed.names[normalize(media.epgName.ifBlank { media.title })]
        return feed.rows[id ?: return emptyList()].orEmpty()
    }

    private fun normalize(s: String) = s.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private class Bounded(input: InputStream) : FilterInputStream(input) {
        private var left = LIMIT
        override fun read(): Int {
            val b = super.read()
            if (b >= 0 && --left < 0) throw IOException("EPG boyut sınırı")
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len.coerceAtMost((left + 1).coerceAtLeast(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
            if (n > 0) { left -= n; if (left < 0) throw IOException("EPG boyut sınırı") }
            return n
        }
    }

    private fun download(client: OkHttpClient, url: String): Feed {
        val req = Request.Builder().url(url).header("User-Agent", "NeoIPTV/5.7").build()
        return client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw IOException("EPG sunucu hatası")
            val body = response.body ?: throw IOException("EPG boş")
            val buffer = body.byteStream().buffered()
            buffer.mark(2)
            val gzip = buffer.read() == 0x1f && buffer.read() == 0x8b
            buffer.reset()
            val decoded = if (gzip) GZIPInputStream(buffer) else buffer
            Bounded(decoded).use { parse(it) }
        }
    }

    private fun parse(input: InputStream): Feed {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(input, null)
        val now = System.currentTimeMillis()
        val rows = HashMap<String, MutableList<EpgProgram>>()
        val names = HashMap<String, String>()
        val ambiguous = HashSet<String>()
        val stampPattern = Regex("^(\\d{14})(?:\\s*([+-]\\d{4}|Z|UTC))?$")
        val dated = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply { isLenient = false }
        fun timestamp(raw: String?): Long? {
            val v = raw.orEmpty().trim()
            val match = stampPattern.matchEntire(v) ?: return null
            val zone = match.groupValues[2].takeIf { it.startsWith('+') || it.startsWith('-') } ?: "+0000"
            return runCatching { dated.parse(match.groupValues[1] + " " + zone)?.time }.getOrNull()
        }
        var channelId = ""
        var programId = ""
        var start: Long? = null
        var end: Long? = null
        var title = ""
        var desc = ""
        var count = 0
        var root = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when {
                    parser.depth == 1 -> {
                        if (parser.name != "tv") throw IOException("Geçersiz XMLTV")
                        root = true
                    }
                    parser.depth == 2 && parser.name == "channel" -> {
                        channelId = parser.getAttributeValue(null, "id").orEmpty().take(512)
                    }
                    parser.depth == 3 && parser.name == "display-name" && channelId.isNotBlank() -> {
                        val n = normalize(parser.nextText().take(256))
                        if (n.isNotBlank() && names.size + ambiguous.size < MAX_CHANNELS && n !in ambiguous) {
                            val previous = names[n]
                            if (previous != null && previous != channelId) {
                                names.remove(n); ambiguous.add(n)
                            } else names[n] = channelId
                        }
                    }
                    parser.depth == 2 && parser.name == "programme" -> {
                        programId = parser.getAttributeValue(null, "channel").orEmpty().take(512)
                        start = timestamp(parser.getAttributeValue(null, "start"))
                        end = timestamp(parser.getAttributeValue(null, "stop"))
                        title = ""; desc = ""
                    }
                    parser.depth == 3 && programId.isNotBlank() && parser.name == "title" -> {
                        val value = parser.nextText()
                        if (title.isBlank()) title = value.take(200)
                    }
                    parser.depth == 3 && programId.isNotBlank() && parser.name == "desc" -> {
                        val value = parser.nextText()
                        if (desc.isBlank()) desc = value.take(500)
                    }
                }
            } else if (event == XmlPullParser.END_TAG && parser.depth == 2) {
                if (parser.name == "channel") channelId = ""
                if (parser.name == "programme") {
                    val a = start
                    val b = end
                    if (programId.isNotBlank() && a != null && a < now + 24 * HOUR &&
                        (b ?: a) > now - 3 * HOUR && title.isNotBlank() &&
                        count < MAX_PROGRAMS && (programId in rows || rows.size < MAX_CHANNELS)) {
                        val list = rows.getOrPut(programId) { ArrayList() }
                        if (list.size < 96) {
                            list.add(EpgProgram(title, desc, "", "", a, b?.takeIf { it > a }, false))
                            count++
                        }
                    }
                    programId = ""
                }
            }
            event = parser.next()
        }
        if (!root) throw IOException("Geçersiz XMLTV")
        // Missing end times may be inferred only from the next actual program.
        val sorted = rows.mapValues { (_, items) ->
            val ordered = items.distinctBy { it.startMs to it.title }.sortedBy { it.startMs }
            ordered.mapIndexed { i, program ->
                val next = ordered.getOrNull(i + 1)?.startMs
                if (program.endMs == null && next != null && next > (program.startMs ?: next))
                    program.copy(endMs = next) else program
            }
        }
        return Feed(sorted, names, SystemClock.elapsedRealtime())
    }
}
