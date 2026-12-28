package com.neoiptv.player

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.text.Normalizer
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

enum class LibrarySort(val label: String) {
    PROVIDER("Liste sırası"),
    NAME_ASC("A–Z"),
    NAME_DESC("Z–A"),
    YEAR_NEWEST("En yeni"),
    YEAR_OLDEST("En eski"),
    SCORE_DESC("Puan yüksekten düşüğe")
}

enum class LibraryKind(val label: String) {
    ALL("Tümü"), LIVE("Canlı TV"), MOVIE("Film"), SERIES("Dizi");

    fun matches(kind: Kind): Boolean = when (this) {
        ALL -> true
        LIVE -> kind == Kind.LIVE
        MOVIE -> kind == Kind.MOVIE
        SERIES -> kind == Kind.SERIES || kind == Kind.EPISODE
    }
}

private val marks = Regex("\\p{M}+")
private val separators = Regex("[^\\p{L}\\p{N}]+")
private val scoreQuery = Regex("""(?i)(?:^|\s)puan\s*:\s*(\d+(?:[.,]\d+)?)\+?(?=\s|$)""")

fun searchKey(value: String): String =
    Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(marks, "")
        .replace('ı', 'i')
        .replace(separators, " ")
        .trim()

// The source's numeric rating, not an IMDb lookup. Explicit five-point
// scores are converted to ten points for comparisons. An unspecified
// scale is treated as ten only for filtering/display, and disclosed in details.
data class ProviderScore private constructor(
    val raw: Double,
    val declaredScale: Int?
) {
    val normalized: Double
        get() = BigDecimal.valueOf(raw)
            .multiply(BigDecimal.TEN)
            .divide(BigDecimal.valueOf((declaredScale ?: 10).toLong()), 2, RoundingMode.HALF_UP)
            .toDouble()

    fun normalizedText(): String = numberText(normalized)

    fun sourceText(): String = if (declaredScale != null)
        "${numberText(raw)} / $declaredScale"
    else "${numberText(raw)} (ölçek belirtilmemiş)"

    companion object {
        private val pattern = Regex("""^(\d+(?:[.,]\d+)?)\s*(?:/\s*(5|10))?$""")

        private fun numberText(value: Double): String =
            BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

        fun parse(value: String?, knownScale: Int? = null): ProviderScore? {
            if (value.isNullOrBlank() || (knownScale != null && knownScale !in listOf(5, 10)))
                return null
            val clean = value.trim().removeSuffix("(ölçek belirtilmemiş)").trim()
            val match = pattern.matchEntire(clean) ?: return null
            val explicit = match.groupValues[2].toIntOrNull()
            if (explicit != null && knownScale != null && explicit != knownScale) return null
            val scale = explicit ?: knownScale
            val number = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            if (!number.isFinite() || number <= 0.0 || number > (scale ?: 10)) return null
            val score = ProviderScore(number, scale)
            return score.takeIf { it.normalized > 0.0 }
        }
    }
}

private data class SearchRow(
    val media: Media,
    val text: String,
    val name: String,
    val year: Int?,
    val providerScore: Double?,
    val order: Int
)

class LibraryIndex private constructor(private val rows: List<SearchRow>) {
    companion object {
        suspend fun build(
            items: List<Media>,
            details: Map<String, MovieInfo> = emptyMap()
        ): LibraryIndex {
            val result = ArrayList<SearchRow>(items.size)
            items.forEachIndexed { index, media ->
                if (index % 256 == 0) currentCoroutineContext().ensureActive()
                val info = if (media.kind == Kind.LIVE) null
                    else details[media.id] ?: MovieInfo.basic(media)
                val year = info?.year?.toIntOrNull()?.takeIf { it in 1800..2099 }
                val score = ProviderScore.parse(info?.providerRating)?.normalized
                val title = info?.title?.takeIf { it.isNotBlank() } ?: media.title
                val text = searchKey(listOf(media.title, title, media.category,
                    info?.year.orEmpty(), info?.genre.orEmpty(),
                    info?.cast.orEmpty(), info?.director.orEmpty()).joinToString(" "))
                result.add(SearchRow(media, text, searchKey(title), year, score, index))
            }
            return LibraryIndex(result)
        }
    }

    suspend fun search(
        query: String,
        category: String,
        sort: LibrarySort,
        kind: LibraryKind,
        minProviderScore: Double
    ): List<Media> {
        // Optional typed filter, e.g. "aksiyon puan:8" means score >= 8.
        var minimum = minProviderScore
        val plainQuery = scoreQuery.replace(query) { match ->
            val value = match.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (value != null && value.isFinite() && value in 0.0..10.0) {
                minimum = maxOf(minimum, value)
                " "
            } else match.value
        }
        val tokens = searchKey(plainQuery).split(' ').filter { it.isNotBlank() }
        val matches = ArrayList<SearchRow>()
        rows.forEachIndexed { index, row ->
            if (index % 256 == 0) currentCoroutineContext().ensureActive()
            if ((category == "Tümü" || row.media.category == category) &&
                kind.matches(row.media.kind) &&
                (minimum <= 0 || (row.providerScore ?: -1.0) >= minimum) &&
                tokens.all { row.text.contains(it) }) {
                matches.add(row)
            }
        }
        when (sort) {
            LibrarySort.PROVIDER -> Unit
            LibrarySort.NAME_ASC ->
                matches.sortWith(compareBy<SearchRow> { it.name }.thenBy { it.order })
            LibrarySort.NAME_DESC ->
                matches.sortWith(compareByDescending<SearchRow> { it.name }.thenBy { it.order })
            LibrarySort.YEAR_NEWEST ->
                matches.sortWith(compareByDescending<SearchRow> { it.year ?: -1 }.thenBy { it.order })
            LibrarySort.YEAR_OLDEST ->
                matches.sortWith(compareBy<SearchRow> { it.year ?: Int.MAX_VALUE }.thenBy { it.order })
            LibrarySort.SCORE_DESC ->
                matches.sortWith(compareByDescending<SearchRow> { it.providerScore ?: -1.0 }.thenBy { it.order })
        }
        currentCoroutineContext().ensureActive()
        return matches.map { it.media }
    }
}

data class WatchEntry(
    val media: Media,
    val position: Long,
    val duration: Long,
    val updated: Long
) {
    fun resumable(): Boolean =
        media.kind in listOf(Kind.MOVIE, Kind.EPISODE) &&
            position >= 30_000L &&
            (duration <= 0L || duration - position > 30_000L)

    fun percent(): Int? = if (duration > 0L)
        (position.toDouble() / duration * 100).toInt().coerceIn(0, 100)
        else null

    fun label(): String {
        val minutes = position / 60_000
        val time = if (minutes >= 60) "${minutes / 60} sa ${minutes % 60} dk"
            else "$minutes dk"
        return percent()?.let { "$time izlendi • %$it" } ?: "$time izlendi"
    }

    fun json(): JSONObject = JSONObject()
        .put("media", media.json())
        .put("position", position)
        .put("duration", duration)
        .put("updated", updated)

    companion object {
        fun from(json: JSONObject): WatchEntry = WatchEntry(
            Media.from(json.getJSONObject("media")),
            json.optLong("position"),
            json.optLong("duration"),
            json.optLong("updated")
        )
    }
}
