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
    YEAR_NEWEST("En yeni yayın tarihi"),
    YEAR_OLDEST("En eski yayın tarihi"),
    SCORE_DESC("Puan yüksekten düşüğe")
}

// Only a year explicitly supplied by the provider or present in the title is used.
enum class LibraryYear(val label: String, val from: Int?, val to: Int?) {
    ALL("Tüm yıllar", null, null),
    RECENT("2020 ve sonrası", 2020, 2099),
    Y2010("2010–2019", 2010, 2019),
    Y2000("2000–2009", 2000, 2009),
    CLASSIC("1999 ve öncesi", 1800, 1999),
    UNKNOWN("Yılı bilinmeyen", null, null);

    fun matches(year: Int?): Boolean = when (this) {
        ALL -> true
        UNKNOWN -> year == null
        else -> year != null && year >= (from ?: 1800) && year <= (to ?: 2099)
    }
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

private val yearQuery = Regex("""(?iu)(?:^|\s)(?:yıl|yil|year)\s*:\s*(\d{4})(?:\s*[-–]\s*(\d{4}))?(?=\s|$)""")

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

fun currentReleaseYear(): Int = java.time.LocalDate.now().year

data class ProviderRelease(val year: Int?, val date: String = "")

fun providerRelease(media: Media, detail: MovieInfo? = null): ProviderRelease {
    if (media.kind == Kind.LIVE) return ProviderRelease(null)
    val info = detail ?: media.metadata
    val rawDate = info?.releaseDate.orEmpty()
    val year = info?.year?.toIntOrNull()?.takeIf { it in 1800..2099 }
        ?: rawDate.take(4).toIntOrNull()?.takeIf { it in 1800..2099 }
        ?: media.metadata?.year?.toIntOrNull()?.takeIf { it in 1800..2099 }
        ?: MovieInfo.titleYear(media.title).toIntOrNull()
    // MovieInfo has normalized exact dates at ingestion. A year by itself is
    // valid but must not be assigned an invented month or day.
    val date = rawDate.takeIf { it.length == 10 && year != null && it.take(4) == year.toString() }.orEmpty()
    return ProviderRelease(year, date)
}

fun newestReleaseComparator(currentYear: Int): Comparator<ProviderRelease> =
    compareBy<ProviderRelease> {
        when {
            it.year == null -> 2
            it.year > currentYear -> 1
            else -> 0
        }
    }.thenBy { release ->
        val year = release.year ?: 0
        if (year > currentYear) year else -year
    }.thenByDescending { it.date }

private val oldestReleaseComparator = compareBy<ProviderRelease> { it.year ?: Int.MAX_VALUE }
    .thenBy { it.date.ifBlank { "9999-99-99" } }

private data class ReleaseRow(val media: Media, val release: ProviderRelease, val order: Int)

// Fast initial ordering: no search-text index, metadata requests, or repeated
// date extraction in the comparator. Provider list order breaks ties.
suspend fun newestCatalog(items: List<Media>, details: Map<String, MovieInfo>,
                          currentYear: Int): List<Media> {
    val rows = ArrayList<ReleaseRow>(items.size)
    items.forEachIndexed { index, media ->
        if (index % 256 == 0) currentCoroutineContext().ensureActive()
        rows.add(ReleaseRow(media, providerRelease(media, details[media.id]), index))
    }
    val comparator = newestReleaseComparator(currentYear)
    rows.sortWith(Comparator { a, b ->
        val result = comparator.compare(a.release, b.release)
        if (result != 0) result else a.order.compareTo(b.order)
    })
    currentCoroutineContext().ensureActive()
    return rows.map { it.media }
}

private data class SearchRow(
    val media: Media,
    val text: String,
    val name: String,
    val release: ProviderRelease,
    val providerScore: Double?,
    val order: Int
) {
    val year: Int? get() = release.year
}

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
                val release = providerRelease(media, info)
                val score = ProviderScore.parse(info?.providerRating)?.normalized
                val title = info?.title?.takeIf { it.isNotBlank() } ?: media.title
                val text = searchKey(listOf(media.title, title, media.category,
                    release.year?.toString().orEmpty(), info?.genre.orEmpty(),
                    info?.cast.orEmpty(), info?.director.orEmpty()).joinToString(" "))
                result.add(SearchRow(media, text, searchKey(title), release, score, index))
            }
            return LibraryIndex(result)
        }
    }

    suspend fun search(
        query: String,
        category: String,
        sort: LibrarySort,
        kind: LibraryKind,
        minProviderScore: Double,
        yearFilter: LibraryYear = LibraryYear.ALL
    ): List<Media> {
        // Optional typed filter, e.g. "aksiyon puan:8" means score >= 8.
        var minimum = minProviderScore
        val withoutScore = scoreQuery.replace(query) { match ->
            val value = match.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (value != null && value.isFinite() && value in 0.0..10.0) {
                minimum = maxOf(minimum, value)
                " "
            } else match.value
        }
        val requestedYears = mutableListOf<IntRange>()
        val plainQuery = yearQuery.replace(withoutScore) { match ->
            val start = match.groupValues[1].toIntOrNull()
            val end = match.groupValues[2].toIntOrNull() ?: start
            if (start != null && end != null && start in 1800..2099 && end in start..2099) {
                requestedYears.add(start..end)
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
                (yearFilter == LibraryYear.ALL || (row.media.kind != Kind.LIVE && yearFilter.matches(row.year))) &&
                (requestedYears.isEmpty() || row.year?.let { year -> requestedYears.all { year in it } } == true) &&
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
            LibrarySort.YEAR_NEWEST -> {
                val comparator = newestReleaseComparator(currentReleaseYear())
                matches.sortWith(Comparator { a, b ->
                    val value = comparator.compare(a.release, b.release)
                    if (value != 0) value else a.order.compareTo(b.order)
                })
            }
            LibrarySort.YEAR_OLDEST ->
                matches.sortWith(Comparator { a, b ->
                    val value = oldestReleaseComparator.compare(a.release, b.release)
                    if (value != 0) value else a.order.compareTo(b.order)
                })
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

    private fun minutesText(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val minutes = safe / 60_000L + if (safe % 60_000L > 0L) 1L else 0L
        return if (minutes >= 60) "${minutes / 60} sa ${minutes % 60} dk" else "$minutes dk"
    }

    fun remainingLabel(): String? = if (duration > 0L && position < duration)
        "${minutesText(duration - position)} kaldı" else null

    fun label(): String {
        val time = minutesText(position)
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
