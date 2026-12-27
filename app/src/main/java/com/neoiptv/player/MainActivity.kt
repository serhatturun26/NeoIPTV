
package com.neoiptv.player

import android.app.UiModeManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.Executors

private val BG = Color.rgb(11,16,32)
private val PANEL = Color.rgb(26,34,54)
private val PANEL2 = Color.rgb(36,46,72)
private val PURPLE = Color.rgb(120,104,245)
private val LAVENDER = Color.rgb(185,174,255)
private val MUTED = Color.rgb(170,181,205)
private val WHITE = Color.WHITE
private val GREEN = Color.rgb(83,213,169)

private enum class Page(val label: String, val glyph: String) {
    HOME("Ana sayfa", "⌂"), LIVE("Canlı TV", "▣"), MOVIES("Filmler", "▶"),
    SERIES("Diziler", "▤"), FAVORITES("Favoriler", "★"), RECENT("Son izlenen", "◷"),
    GUIDE("TV Rehberi", "▦"), PROFILES("Hesaplar", "⚙")
}

@UnstableApi
class MainActivity : AppCompatActivity() {
    private val api = Catalog()
    private lateinit var vault: Vault
    private val prefs by lazy { getSharedPreferences("neo_v2", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val images = Executors.newFixedThreadPool(3)
    private val cacheImages = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val profiles = mutableListOf<Source>()
    private val cache = mutableMapOf<Kind, List<Media>>()
    private val savedFavorites = linkedMapOf<String, Media>()
    private val recent = linkedMapOf<String, Media>()
    private var source: Source? = null
    private var page = Page.HOME
    private var series: Media? = null
    private var episodes = emptyList<Media>()
    private var job: Job? = null
    private var generation = 0
    private var busy = false
    private var notice = ""
    private var query = ""
    private var category = "Tümü"
    private var player: ExoPlayer? = null
    private var playing: Media? = null
    private var playerStatus: TextView? = null
    private var playerTitle: TextView? = null
    private var playerFavorite: TextView? = null
    private var playerVideo: PlayerView? = null
    private var zapChannels: List<Media> = emptyList()
    private var channelPicker: AlertDialog? = null
    private var retryCount = 0
    private var retryTask: Runnable? = null
    private var wasPlayingBeforeStop = false
    private var cinema = false
    private var cinemaControls: List<View> = emptyList()
    private var isTv = false
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private var navSelected: View? = null
    private var catalogGrid: GridView? = null
    private var adapter: MediaAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        isTv = mode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
        if (isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.statusBarColor = BG
        window.navigationBarColor = BG
        vault = Vault(this)
        try {
            vault.get("profiles")?.let { raw ->
                val array = JSONArray(raw)
                for (i in 0 until array.length()) profiles.add(Source.from(array.getJSONObject(i)))
            }
        } catch (_: Exception) {
            notice = "Kayıtlı hesaplar okunamadı. Yeniden hesap ekleyebilirsin."
        }
        source = profiles.firstOrNull { it.id == prefs.getString("active", "") } ?: profiles.firstOrNull()
        readSaved()
        immersive(false)
        if (source != null) fetch(Kind.LIVE) else render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()

    private fun txt(value: String, size: Int = 15, color: Int = WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = value; textSize = size.toFloat(); setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun shape(color: Int, radius: Int = 12, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(2), stroke)
        }

    private fun selector(color: Int, radius: Int = 12): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(PANEL2, radius, LAVENDER))
            addState(intArrayOf(android.R.attr.state_pressed), shape(PURPLE, radius))
            addState(intArrayOf(), shape(color, radius))
        }

    private fun button(value: String, filled: Boolean = false, onClick: () -> Unit): TextView =
        txt(value, if (isTv) 17 else 14, WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(if (isTv) 52 else 44)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = selector(if (filled) PURPLE else PANEL)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun col() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun gap(parent: LinearLayout, height: Int = 10) =
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))

    private fun line(parent: LinearLayout, text: String, size: Int = 16) {
        parent.addView(txt(text, size, WHITE, true), LinearLayout.LayoutParams(-1, -2))
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun add(parent: LinearLayout, view: View, width: Int = -1, height: Int = -2, bottom: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(width, height).apply {
            bottomMargin = dp(bottom)
        })
    }

    private fun weighted(parent: LinearLayout, view: View, margin: Int = 6) {
        parent.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(margin)
        })
    }

    private fun render() {
        if (playing != null || isFinishing || isDestroyed) return
        catalogGrid = null; adapter = null; navSelected = null
        root = col().apply { setBackgroundColor(BG) }

        val header = row().apply {
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val brand = txt("NEO", 25, WHITE, true)
        header.addView(brand)
        header.addView(txt(" IPTV", 25, LAVENDER, true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val account = button(source?.name ?: "+ Hesap ekle") {
            go(Page.PROFILES)
        }.apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(if (isTv) 225 else 155)
        }

        header.addView(account)
        add(root, header)

        val content = LinearLayout(this).apply {
            orientation = if (isTv) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }

        if (isTv) {
            val side = col().apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundColor(BG)
            }

            Page.entries.forEach { p ->
                val b = button("${p.glyph}  ${p.label}", p == page) {
                    go(p)
                }
                b.gravity = Gravity.CENTER_VERTICAL
                add(side, b, bottom = 7)
                if (p == page) navSelected = b
            }

            val sidebar = ScrollView(this).apply {
                isFillViewport = true
                addView(side)
            }
            content.addView(sidebar, LinearLayout.LayoutParams(dp(190), -1))
        }

        val main = col().apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }

        status = txt("", 13, MUTED).apply { maxLines = 2 }
        updateStatus()
        if (notice.isNotBlank() || busy) add(main, status, bottom = 8)

        body = col()
        main.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        content.addView(
            main,
            if (isTv) LinearLayout.LayoutParams(0, -1, 1f)
            else LinearLayout.LayoutParams(-1, -1)
        )

        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        if (!isTv) {
            val nav = row().apply {
                setPadding(dp(6), dp(4), dp(6), dp(8))
                setBackgroundColor(PANEL)
            }

            listOf(Page.HOME, Page.LIVE, Page.MOVIES, Page.SERIES, Page.FAVORITES).forEach { p ->

                val label = when (p) {
                    Page.HOME -> "Ana"
                    Page.LIVE -> "TV"
                    Page.MOVIES -> "Film"
                    Page.SERIES -> "Dizi"
                    else -> "Favori"
                }

                val v = txt(
                    "${p.glyph}\n$label",
                    12,
                    if (page == p) LAVENDER else MUTED,
                    true
                ).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(54)
                    background = selector(if (page == p) PANEL2 else PANEL)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { go(p) }
                }

                weighted(nav, v, 2)
            }

            add(root, nav)
        }

        setContentView(root)

        when (page) {
            Page.HOME -> home()
            Page.PROFILES -> profilePage()
            else -> catalogPage()
        }

        if (isTv && currentFocus == null) navSelected?.requestFocus()
    }

    private fun updateStatus() {
        if (::status.isInitialized) {
            status.text = notice.ifBlank {
                if (busy) "Yükleniyor…" else ""
            }
            status.setTextColor(if (busy) LAVENDER else MUTED)
        }
    }

    private fun scrollBody(): LinearLayout {
        val inner = col().apply {
            setPadding(0, 0, 0, dp(12))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(inner)
        }

        body.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        return inner
    }

    private fun home() {
        val inner = scrollBody()

        val hero = col().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.rgb(66,52,133),
                    Color.rgb(25,33,61),
                    BG
                )
            ).apply {
                cornerRadius = dp(20).toFloat()
            }
        }

        add(hero, txt(
            if (source == null) "Yayınlarını keşfet"
            else "Hoş geldin, ${source!!.name}",
            if (isTv) 32 else 26,
            WHITE,
            true
        ))

        add(hero, txt(
            if (source == null) "Xtream veya M3U hesabını ekle."
            else "Kanal, film ve dizilerine tek yerden ulaş.",
            15, MUTED
        ), bottom = 16)

        val heroAction = button(
            if (source == null) "Hesap ekle  +" else "Canlı TV'ye geç  ▶",
            true
        ) {
            if (source == null) pickSourceType() else go(Page.LIVE)
        }

        hero.addView(heroAction, LinearLayout.LayoutParams(if (isTv) dp(220) else -1, -2))
        add(inner, hero, bottom = 18)

        line(inner, "İçerik", 20)
        gap(inner)

        val destinations = listOf(
            Triple(Page.LIVE, "Canlı TV", 0xFF4940A1.toInt()),
            Triple(Page.MOVIES, "Filmler", 0xFF24436C.toInt()),
            Triple(Page.SERIES, "Diziler", 0xFF51355D.toInt()),
            Triple(Page.FAVORITES, "Favoriler", 0xFF51432F.toInt())
        )

        destinations.chunked(if (isTv) 4 else 2).forEach { chunk ->
            val strip = row()

            chunk.forEach { (destination, label, color) ->
                val tile = col().apply {
                    setPadding(dp(16), dp(16), dp(12), dp(14))
                    background = selector(color, 16)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { go(destination) }
                    minimumHeight = dp(if (isTv) 106 else 104)
                }

                add(tile, txt(destination.glyph, 32, LAVENDER, true))
                gap(tile, 5)
                add(tile, txt(label, 15, WHITE, true))
                weighted(strip, tile)
            }

            add(inner, strip, bottom = 8)
        }

        val tools = row()
        weighted(tools, button("▦  TV Rehberi") { go(Page.GUIDE) })
        weighted(tools, button("⚙  Hesaplar") { go(Page.PROFILES) }, 0)
        add(inner, tools, bottom = 12)

        val categories = cache[Kind.LIVE].orEmpty().map { it.category }.distinct().take(8)

        if (categories.isNotEmpty()) {
            line(inner, "Canlı TV kategorileri", 18)
            gap(inner, 8)

            categories.chunked(if (isTv) 4 else 2).forEach { chunk ->
                val row = row()
                chunk.forEach { name ->
                    weighted(row, button(name) {
                        go(Page.LIVE)
                        category = name
                        render()
                        if (isTv) catalogGrid?.requestFocus()
                    }.apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                }
                add(inner, row, bottom = 6)
            }
        }

        gap(inner, 8)
        val heading = row()

        heading.addView(
            txt("Son izlenenler", 20, WHITE, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        heading.addView(button("Tümü") { go(Page.RECENT) })
        add(inner, heading, bottom = 8)

        if (recent.isEmpty()) {
            add(inner, txt("İzlediğin yayınlar burada görünecek.", 14, MUTED), bottom = 10)
        } else recent.values.take(3).forEach { media ->

            val r = row().apply {
                background = selector(PANEL)
                isFocusable = true
                isClickable = true
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { openMedia(media) }
            }

            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }

            r.addView(image, LinearLayout.LayoutParams(dp(68), dp(48)).apply {
                marginEnd = dp(12)
            })

            loadImage(image, media.image)

            val info = col()
            add(info, txt(media.title, 15, WHITE, true).apply { maxLines = 1 })
            add(info, txt(media.category, 12, MUTED))
            r.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(txt("▶", 18, LAVENDER))
            add(inner, r, bottom = 6)
        }
    }

    private fun go(target: Page) {
        job?.cancel()
        generation++
        busy = false
        page = target
        series = null
        episodes = emptyList()
        query = ""
        category = "Tümü"
        notice = ""

        val kind = pageKind()
        if (kind != null && source != null && !cache.containsKey(kind)) {
            fetch(kind)
        } else {
            render()
        }
    }

    private fun pageKind(): Kind? = when (page) {
        Page.LIVE, Page.GUIDE -> Kind.LIVE
        Page.MOVIES -> Kind.MOVIE
        Page.SERIES -> Kind.SERIES
        else -> null
    }

    private fun data(): List<Media> = when {
        series != null -> episodes
        page == Page.FAVORITES -> savedFavorites.values.toList()
        page == Page.RECENT -> recent.values.toList()
        else -> pageKind()?.let { cache[it] }.orEmpty()
    }

    private fun filtered(): List<Media> = data().filter {
        (category == "Tümü" || it.category == category) &&
            (query.isBlank() || it.title.contains(query, true) ||
                it.category.contains(query, true))
    }

    private fun catalogPage() {
        val header = row()
        val title = series?.title ?: page.label

        header.addView(
            txt(title, if (isTv) 26 else 22, WHITE, true).apply { maxLines = 2 },
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        if (series != null) {
            header.addView(button(
                if (savedFavorites.containsKey(series!!.id)) "★" else "☆"
            ) {
                series?.let { toggleFavorite(it) }
            })
            header.addView(button("Geri") { go(Page.SERIES) })
        } else if (pageKind() != null && source != null) {
            header.addView(button("Yenile") {
                fetch(pageKind()!!, true)
            })
        }

        add(body, header, bottom = 8)

        if (source == null) {
            add(body, txt("Önce bir yayın hesabı ekle.", 16, MUTED), bottom = 12)
            add(body, button("Hesap ekle", true) { pickSourceType() })
            return
        }

        if (busy) {
            add(body, ProgressBar(this).apply { isIndeterminate = true }, dp(42), dp(42), 10)
            add(body, txt("İçerik yükleniyor…", 15, MUTED))
            return
        }

        if (data().isEmpty()) {
            add(body, txt(
                if (page == Page.SERIES && !source!!.xtream)
                    "Bu M3U listesinde dizi bölümü olarak tanınan yayın yok. Sezon grupları için Xtream kullan."
                else notice.ifBlank { "Bu bölümde gösterilecek içerik yok." },
                15, MUTED
            ), bottom = 12)

            if (pageKind() != null && series == null) {
                add(body, button("Tekrar yükle") {
                    fetch(pageKind()!!, true)
                })
            }

            return
        }

        if (page == Page.GUIDE) {
            add(body, txt("Program listesini görmek için bir kanal seç.", 13, MUTED), bottom = 8)
        }

        val filterRow = row()

        val search = EditText(this).apply {
            hint = "İçerik ara…"
            setText(query)
            setSingleLine(true)
            setTextColor(WHITE)
            setHintTextColor(MUTED)
            textSize = 14f
            background = selector(PANEL)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minHeight = dp(46)
        }

        filterRow.addView(search, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(8)
        })

        val categoryButton = button(
            if (category == "Tümü") "Kategori ▾" else category
        ) {
            val all = listOf("Tümü") + data().map { it.category }.distinct().sorted()
            AlertDialog.Builder(this)
                .setTitle("Kategori seç")
                .setItems(all.toTypedArray()) { _, i ->
                    category = all[i]
                    render()
                    if (isTv) catalogGrid?.requestFocus()
                }.show()
        }.apply {
            maxWidth = dp(if (isTv) 260 else 130)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        filterRow.addView(categoryButton)
        add(body, filterRow, bottom = 9)

        val count = txt("", 12, MUTED)
        add(body, count, bottom = 6)

        val grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(if (isTv) 188 else 145)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(9)
            verticalSpacing = dp(9)
            gravity = Gravity.CENTER
            clipToPadding = false
            setPadding(dp(3), dp(3), dp(3), dp(10))
            isFocusable = true
            setSelector(shape(Color.TRANSPARENT, 12, LAVENDER))
            setDrawSelectorOnTop(true)
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS

            setOnItemClickListener { _, _, position, _ ->
                (adapter?.getItem(position) as? Media)?.let {
                    if (page == Page.GUIDE) showEpg(it) else openMedia(it)
                }
            }

            setOnItemLongClickListener { _, _, position, _ ->
                (adapter?.getItem(position) as? Media)?.let { mediaOptions(it) }
                true
            }
        }

        catalogGrid = grid

        val items = MediaAdapter()
        adapter = items
        grid.adapter = items

        body.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))

        fun refresh() {
            items.replace(filtered())
            count.text = "${items.count} içerik"
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s.toString()
                refresh()
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        refresh()
    }

    private inner class MediaAdapter : BaseAdapter() {
        private var items: List<Media> = emptyList()

        fun replace(value: List<Media>) {
            items = value
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val media = items[position]

            val card = (convertView as? LinearLayout) ?: col().apply {
                background = shape(PANEL, 12)
                setPadding(dp(8), dp(8), dp(8), dp(8))

                val art = FrameLayout(this@MainActivity).apply {
                    background = shape(PANEL2, 9)
                }

                val image = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }

                val placeholder = txt("▶", 30, LAVENDER, true).apply {
                    gravity = Gravity.CENTER
                }

                art.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
                art.addView(image, FrameLayout.LayoutParams(-1, -1))

                addView(art, LinearLayout.LayoutParams(-1, dp(if (isTv) 82 else 74)))

                addView(txt("", 14, WHITE, true).apply {
                    maxLines = 2
                    minLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })

                addView(txt("", 11, MUTED).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }

            val art = card.getChildAt(0) as FrameLayout
            val image = art.getChildAt(1) as ImageView

            val isPoster = media.kind in listOf(Kind.MOVIE, Kind.SERIES, Kind.EPISODE)

            art.layoutParams = LinearLayout.LayoutParams(
                -1,
                dp(if (isPoster) {
                    if (isTv) 150 else 148
                } else {
                    if (isTv) 88 else 74
                })
            )

            image.scaleType = if (isPoster) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER

            (card.getChildAt(1) as TextView).text =
                (if (savedFavorites.containsKey(media.id)) "★ " else "") + media.title

            (card.getChildAt(2) as TextView).text = media.category

            loadImage(image, media.image)
            return card
        }
    }

    private fun loadImage(target: ImageView, address: String) {
        target.tag = address
        target.setImageDrawable(null)

        val url = address.toHttpUrlOrNull() ?: return

        cacheImages.get(address)?.let {
            target.setImageBitmap(it)
            return
        }

        images.execute {
            try {
                api.client.newCall(
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", "NeoIPTV/2.0")
                        .build()
                ).execute().use { response ->

                    val body = response.body ?: return@use

                    if (!response.isSuccessful ||
                        body.contentLength() > 3L * 1024 * 1024
                    ) return@use

                    val buffer = body.source()
                    if (buffer.request(3L * 1024 * 1024 + 1)) return@use

                    val bytes = buffer.readByteArray()

                    val bounds = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }

                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                        bounds.outWidth > 20000 || bounds.outHeight > 20000
                    ) return@use

                    var sample = 1

                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 700) {
                        sample *= 2
                    }

                    val bitmap = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample }
                    ) ?: return@use

                    cacheImages.put(address, bitmap)

                    runOnUiThread {
                        if (target.tag == address && !isDestroyed) {
                            target.setImageBitmap(bitmap)
                        }
                    }
                }
            } catch (_: Exception) {
                // Logo yüklenemediğinde uygulamayı durdurma.
            }
        }
    }

    private fun fetch(kind: Kind, force: Boolean = false) {
        val selected = source ?: return

        if (!force && cache.containsKey(kind)) {
            render()
            return
        }

        job?.cancel()
        val token = ++generation

        busy = true
        notice = ""
        render()

        job = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (selected.xtream) {
                        mapOf(kind to api.load(selected, kind))
                    } else {
                        api.playlist(selected).groupBy { it.kind }.let { groups ->
                            listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES).associateWith { k ->
                                if (k == Kind.SERIES) groups[Kind.EPISODE].orEmpty()
                                else groups[k].orEmpty()
                            }
                        }
                    }
                }

                if (token != generation) return@launch

                cache.putAll(result)
                notice = ""

            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (token == generation) {
                    notice = "Yayın listesi yüklenemedi. Bağlantıyı ve hesap bilgilerini kontrol et."
                }
            } finally {
                if (token == generation) {
                    busy = false
                    render()
                }
            }
        }
    }

    private fun profilePage() {
        val inner = scrollBody()

        line(inner, "Yayın hesapları", 24)
        gap(inner)

        add(inner, button("+ Yeni hesap", true) {
            pickSourceType()
        }, bottom = 12)

        if (profiles.isEmpty()) {
            add(inner, txt("Henüz hesap yok.", 15, MUTED))
        }

        profiles.forEach { profile ->
            val card = col().apply {
                background = shape(PANEL, 14)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }

            add(card, txt(profile.name, 19, WHITE, true))
            add(card, txt(
                if (profile.xtream) "Xtream Codes" else "M3U / M3U8",
                13, MUTED
            ), bottom = 8)

            val actions = row()

            weighted(actions, button(
                if (source?.id == profile.id) "✓ Aktif" else "Seç",
                source?.id == profile.id
            ) {
                activate(profile)
            })

            weighted(actions, button("Düzenle") {
                sourceForm(profile.xtream, profile)
            })

            weighted(actions, button("Sil") {
                removeProfile(profile)
            }, 0)

            add(card, actions)
            add(inner, card, bottom = 10)
        }

        add(inner, txt(
            "Yalnızca erişim iznin olan yayınları ekle. HTTPS bağlantıları tercih et.",
            13, MUTED
        ), bottom = 12)

        add(inner, button("Son izlenenler") {
            go(Page.RECENT)
        }, bottom = 8)
    }

    private fun pickSourceType() {
        AlertDialog.Builder(this)
            .setTitle("Yayın kaynağı ekle")
            .setItems(arrayOf("Xtream Codes", "M3U / M3U8 URL")) { _, i ->
                sourceForm(i == 0)
            }
            .show()
    }

    private fun sourceForm(xtream: Boolean, original: Source? = null) {
        val fields = col().apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun field(
            hint: String,
            value: String,
            type: Int = InputType.TYPE_CLASS_TEXT
        ): EditText {
            add(fields, txt(hint, 12, MUTED), bottom = 3)

            val edit = EditText(this@MainActivity)
            edit.setSingleLine(true)
            edit.inputType = type
            edit.setText(value)
            edit.setTextColor(WHITE)
            edit.setPadding(dp(10), dp(8), dp(10), dp(8))
            edit.background = selector(PANEL)

            this@MainActivity.add(fields, edit, -1, dp(48), 10)
            return edit
        }

        val name = field(
            "Hesap adı",
            original?.name ?: if (xtream) "IPTV hesabım" else "M3U listem"
        )

        val address = field(
            if (xtream) "Sunucu adresi (https://…)" else "M3U/M3U8 URL",
            original?.address.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )

        val username = if (xtream) {
            field("Kullanıcı adı", original?.user.orEmpty())
        } else null

        val password = if (xtream) {
            field(
                "Şifre",
                original?.password.orEmpty(),
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            )
        } else null

        val scroll = ScrollView(this).apply {
            addView(fields)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (xtream) "Xtream Codes" else "M3U / M3U8")
            .setView(scroll)
            .setNegativeButton("İptal", null)
            .setPositiveButton("Bağlan", null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

            positive.setOnClickListener {
                val addressText = address.text.toString().trim()
                val parsed = addressText.toHttpUrlOrNull()

                if (name.text.toString().isBlank() ||
                    parsed == null ||
                    (xtream && (
                        username?.text.isNullOrBlank() ||
                        password?.text.isNullOrBlank()
                    ))
                ) {
                    toast("Tüm alanları doldur. Adres http:// veya https:// ile başlamalı.")
                    return@setOnClickListener
                }

                val profile = Source(
                    original?.id ?: java.util.UUID.randomUUID().toString(),
                    name.text.toString().trim(),
                    xtream,
                    addressText,
                    username?.text?.toString()?.trim().orEmpty(),
                    password?.text?.toString().orEmpty()
                )

                positive.isEnabled = false
                positive.text = "Kontrol ediliyor…"

                lifecycleScope.launch {
                    try {
                        val initial = withContext(Dispatchers.IO) {
                            api.verify(profile)
                            if (xtream) null else api.playlist(profile)
                        }

                        if (!dialog.isShowing) return@launch

                        val oldProfiles = profiles.toList()

                        profiles.removeAll { it.id == profile.id }
                        profiles.add(profile)

                        try {
                            saveProfiles()
                        } catch (_: Exception) {
                            profiles.clear()
                            profiles.addAll(oldProfiles)
                            toast("Hesap cihazda güvenli şekilde kaydedilemedi.")
                            return@launch
                        }

                        if (original != null &&
                            (original.address != profile.address ||
                                original.user != profile.user ||
                                original.password != profile.password)
                        ) {
                            vault.remove("favorites:${profile.id}")
                            vault.remove("recent:${profile.id}")
                        }

                        dialog.dismiss()
                        activate(profile, initial)

                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (dialog.isShowing) {
                            toast("Bağlantı başarısız. Adres ve giriş bilgilerini kontrol et.")
                        }
                    } finally {
                        positive.isEnabled = true
                        positive.text = "Bağlan"
                    }
                }
            }
        }

        dialog.show()
    }

    private fun saveProfiles() {
        vault.put(
            "profiles",
            JSONArray().apply {
                profiles.forEach { put(it.json()) }
            }.toString()
        )
    }

    private fun activate(profile: Source, preloaded: List<Media>? = null) {
        job?.cancel()
        generation++
        source = profile

        prefs.edit().putString("active", profile.id).apply()

        cache.clear()

        if (preloaded != null) {
            cache.putAll(
                listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES).associateWith { k ->
                    preloaded.filter {
                        it.kind == if (k == Kind.SERIES) Kind.EPISODE else k
                    }
                }
            )
        }

        readSaved()
        go(Page.HOME)

        if (preloaded == null) fetch(Kind.LIVE)
    }

    private fun removeProfile(profile: Source) {
        AlertDialog.Builder(this)
            .setTitle("Hesabı sil?")
            .setMessage(profile.name)
            .setNegativeButton("İptal", null)
            .setPositiveButton("Sil") { _, _ ->
                val old = profiles.toList()
                profiles.removeAll { it.id == profile.id }

                try {
                    saveProfiles()
                } catch (_: Exception) {
                    profiles.clear()
                    profiles.addAll(old)
                    toast("Hesap silinemedi.")
                    return@setPositiveButton
                }

                vault.remove("favorites:${profile.id}")
                vault.remove("recent:${profile.id}")

                if (source?.id == profile.id) {
                    source = profiles.firstOrNull()
                    cache.clear()
                    readSaved()
                    prefs.edit().putString("active", source?.id).apply()
                }

                go(Page.PROFILES)
            }.show()
    }

    private fun readSaved() {
        savedFavorites.clear()
        recent.clear()

        val s = source ?: return

        fun read(name: String, target: MutableMap<String, Media>) {
            runCatching {
                val array = JSONArray(vault.get("$name:${s.id}") ?: "[]")
                for (i in 0 until array.length()) {
                    Media.from(array.getJSONObject(i)).let {
                        target[it.id] = it
                    }
                }
            }
        }

        read("favorites", savedFavorites)
        read("recent", recent)
    }

    private fun saveItems(name: String, items: Collection<Media>) {
        val s = source ?: return

        runCatching {
            vault.put(
                "$name:${s.id}",
                JSONArray().apply {
                    items.forEach { put(it.json()) }
                }.toString()
            )
        }.onFailure {
            toast("Cihazda kayıt yapılamadı.")
        }
    }

    private fun toggleFavorite(media: Media) {
        if (savedFavorites.remove(media.id) == null) {
            savedFavorites[media.id] = media
            toast("Favorilere eklendi")
        } else {
            toast("Favorilerden çıkarıldı")
        }

        saveItems("favorites", savedFavorites.values)

        if (playing == null) render()
    }

    private fun mediaOptions(media: Media) {
        val options = mutableListOf(
            if (media.kind == Kind.SERIES) "Bölümleri aç" else "Oynat",
            if (savedFavorites.containsKey(media.id)) "Favoriden çıkar" else "Favorilere ekle"
        )

        if (media.kind == Kind.LIVE) options.add("Yayın rehberi")
        if (media.detail.isNotBlank()) options.add("İçerik bilgisi")

        AlertDialog.Builder(this)
            .setTitle(media.title)
            .setItems(options.toTypedArray()) { _, index ->
                when (options[index]) {
                    "Oynat", "Bölümleri aç" -> openMedia(media)
                    "Favoriden çıkar", "Favorilere ekle" -> toggleFavorite(media)
                    "Yayın rehberi" -> showEpg(media)
                    "İçerik bilgisi" -> AlertDialog.Builder(this)
                        .setTitle(media.title)
                        .setMessage(media.detail.take(3000))
                        .setPositiveButton("Kapat", null)
                        .show()
                }
            }.show()
    }

    private fun openMedia(media: Media) {
        if (media.kind == Kind.SERIES) {
            val profile = source ?: return

            job?.cancel()
            val token = ++generation

            page = Page.SERIES
            series = media
            episodes = emptyList()
            category = "Tümü"
            query = ""
            notice = ""
            busy = true
            render()

            job = lifecycleScope.launch {
                try {
                    val list = withContext(Dispatchers.IO) {
                        api.episodes(profile, media)
                    }

                    if (token == generation) episodes = list

                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (token == generation) notice = "Dizi bölümleri yüklenemedi."
                } finally {
                    if (token == generation) {
                        busy = false
                        render()
                    }
                }
            }

        } else if (media.url.isNotBlank()) {
            if (media.kind != Kind.LIVE) {
                val pos = prefs.getLong("position:${media.id}", 0)

                if (pos > 30000) {
                    AlertDialog.Builder(this)
                        .setTitle(media.title)
                        .setItems(arrayOf(
                            "Kaldığın yerden devam et",
                            "Baştan izle"
                        )) { _, i ->
                            startPlayer(media, if (i == 0) pos else 0)
                        }.show()

                    return
                }
            }

            startPlayer(media, 0)

        } else {
            toast("Bu içerik için oynatma adresi bulunamadı.")
        }
    }

    private fun showEpg(media: Media) {
        val profile = source ?: return

        if (!profile.xtream || media.streamId.isBlank()) {
            toast("Bu kaynak yayın rehberi sunmuyor.")
            return
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(media.title)
            .setMessage("Yayın rehberi yükleniyor…")
            .setPositiveButton("Kapat", null)
            .show()

        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    api.epg(profile, media)
                }

                if (dialog.isShowing) {
                    dialog.setMessage(
                        result.joinToString("\n\n") { (time, title) ->
                            "$time\n$title"
                        }.ifBlank {
                            "Sağlayıcı bu kanal için EPG bilgisi sunmuyor."
                        }
                    )
                }

            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (dialog.isShowing) {
                    dialog.setMessage("Yayın rehberi yüklenemedi.")
                }
            }
        }
    }

    private fun immersive(enabled: Boolean) {
        window.decorView.systemUiVisibility =
            if (enabled || isTv) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else 0

        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Kanal gecisleri

    private fun allLiveChannels(media: Media): List<Media> =
        (cache[Kind.LIVE].orEmpty() + media)
            .filter {
                it.kind == Kind.LIVE && it.url.isNotBlank()
            }
            .distinctBy { it.id }

    private fun initialZapList(media: Media): List<Media> {
        val all = allLiveChannels(media)

        if (page == Page.LIVE && category == "Tümü") return all

        val group = all.filter {
            it.category == media.category
        }

        return if (group.size > 1) group else all
    }

    private fun zap(step: Int) {
        val current = playing ?: return

        if (current.kind != Kind.LIVE) return

        if (zapChannels.size < 2) {
            val all = allLiveChannels(current)

            if (all.size < 2) {
                toast("Değiştirilecek başka kanal yok.")
                return
            }

            zapChannels = all
        }

        val index = zapChannels.indexOfFirst {
            it.id == current.id
        }

        val next = if (index < 0) {
            if (step > 0) 0 else zapChannels.lastIndex
        } else {
            (index + step + zapChannels.size) % zapChannels.size
        }

        switchLive(zapChannels[next])
    }

    private fun showChannelPicker(all: Boolean = false) {
        val current = playing ?: return

        if (current.kind != Kind.LIVE) return
        if (channelPicker?.isShowing == true) return

        val available = allLiveChannels(current)

        val items = if (all || zapChannels.isEmpty()) {
            available
        } else {
            zapChannels
        }

        if (items.isEmpty()) {
            toast("Kanal listesi boş.")
            return
        }

        val selected = items.indexOfFirst {
            it.id == current.id
        }

        val labels: Array<CharSequence> = Array(items.size) { index ->
            "${index + 1}. ${items[index].title}"
        }

        val onChannelSelected =
            android.content.DialogInterface.OnClickListener { selectedDialog, index ->
                selectedDialog.dismiss()
                zapChannels = items
                switchLive(items[index])
            }

        val builder = AlertDialog.Builder(this@MainActivity)

        builder.setTitle(
            if (all || items.size == available.size) "Tüm kanallar"
            else current.category
        )

        builder.setSingleChoiceItems(
            labels,
            selected,
            onChannelSelected
        )

        builder.setNegativeButton("Kapat", null)

        if (items.size < available.size) {
            builder.setNeutralButton("Tüm kanallar") { dialog, _ ->
                dialog.dismiss()
                channelPicker = null
                handler.post { showChannelPicker(true) }
            }
        }

        val dialog = builder.create()
        channelPicker = dialog

        dialog.setOnDismissListener {
            if (channelPicker === dialog) channelPicker = null
        }

        dialog.show()

        if (selected >= 0) dialog.listView?.setSelection(selected)

        if (isTv) dialog.listView?.requestFocus()
    }

    private fun rememberMedia(media: Media) {
        val existing = recent.values.filter {
            it.id != media.id
        }.take(29)

        recent.clear()
        recent[media.id] = media

        existing.forEach {
            recent[it.id] = it
        }

        saveItems("recent", recent.values)
    }

    private fun updatePlaybackLabels(media: Media) {
        playerTitle?.text = media.title
        playerFavorite?.text =
            if (savedFavorites.containsKey(media.id)) "★" else "☆"
        playerStatus?.text = "Bağlanıyor…"
    }

    private fun prepareMedia(exo: ExoPlayer, media: Media, position: Long) {
        retryTask?.let(handler::removeCallbacks)
        retryTask = null
        retryCount = 0

        playing = media
        updatePlaybackLabels(media)
        rememberMedia(media)

        val item = MediaItem.Builder()
            .setMediaId(media.id)
            .setUri(media.url)
            .apply {
                if (media.hls ||
                    media.url.toHttpUrlOrNull()?.encodedPath?.endsWith(".m3u8", true) == true
                ) {
                    setMimeType(MimeTypes.APPLICATION_M3U8)
                }
            }
            .build()

        exo.setMediaItem(item)

        if (position > 0 && media.kind != Kind.LIVE) {
            exo.seekTo(position)
        }

        exo.prepare()
        exo.play()
    }

    private fun switchLive(media: Media) {
        if (media.kind != Kind.LIVE || media.url.isBlank()) return

        val exo = player ?: return

        if (playing?.id == media.id) return

        retryTask?.let(handler::removeCallbacks)
        retryTask = null

        exo.stop()
        prepareMedia(exo, media, 0)
    }

    private fun startPlayer(media: Media, position: Long) {
        releasePlayer()
        cinema = false

        zapChannels = if (media.kind == Kind.LIVE) {
            initialZapList(media)
        } else {
            emptyList()
        }

        playing = media

        val exo = ExoPlayer.Builder(this).build()
        player = exo

        showPlayerUi(media)

        exo.addListener(object : Player.Listener {

            override fun onPlaybackStateChanged(state: Int) {
                val current = playing ?: return

                if (player !== exo ||
                    exo.currentMediaItem?.mediaId != current.id
                ) return

                playerStatus?.text = when (state) {
                    Player.STATE_BUFFERING -> "Bağlanıyor…"
                    Player.STATE_READY ->
                        if (current.kind == Kind.LIVE) "CANLI" else "Oynatılıyor"
                    Player.STATE_ENDED -> "Yayın sona erdi"
                    else -> "Hazır"
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val current = playing ?: return

                if (player !== exo ||
                    exo.currentMediaItem?.mediaId != current.id
                ) return

                if (retryCount < 3 && error.errorCode in 2000..2999) {
                    retryCount++

                    playerStatus?.text =
                        "Bağlantı kesildi • yeniden deneniyor ($retryCount/3)"

                    retryTask?.let(handler::removeCallbacks)

                    retryTask = Runnable {

                        if (player === exo &&
                            playing?.id == current.id &&
                            exo.currentMediaItem?.mediaId == current.id &&
                            !isFinishing &&
                            !isDestroyed
                        ) {

                            if (current.kind == Kind.LIVE) {
                                exo.seekToDefaultPosition()
                            }

                            exo.prepare()
                            exo.play()
                        }

                    }.also {
                        handler.postDelayed(it, retryCount * 2500L)
                    }

                } else {
                    playerStatus?.text =
                        "Yayın açılamadı (${error.errorCode}). Yenile ile tekrar dene."
                }
            }
        })

        prepareMedia(exo, media, position)
    }

    // Android TV kumanda destegi

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {

        if (playing?.kind == Kind.LIVE &&
            player != null &&
            channelPicker?.isShowing != true
        ) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> 1
                KeyEvent.KEYCODE_CHANNEL_DOWN -> -1

                KeyEvent.KEYCODE_DPAD_UP ->
                    if (isTv && cinema) 1 else 0

                KeyEvent.KEYCODE_DPAD_DOWN ->
                    if (isTv && cinema) -1 else 0

                else -> 0
            }

            if (delta != 0) {
                if (event.action == KeyEvent.ACTION_DOWN &&
                    event.repeatCount == 0
                ) {
                    zap(delta)
                }

                return true
            }

            if (isTv && event.keyCode == KeyEvent.KEYCODE_MENU) {

                if (event.action == KeyEvent.ACTION_DOWN &&
                    event.repeatCount == 0
                ) {
                    showChannelPicker()
                }

                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    private fun showPlayerUi(media: Media) {

        val container = col().apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val bar = row()

        bar.addView(button("‹ Geri") {
            closePlayer()
        })

        val title = txt(media.title, 17, WHITE, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(8), 0)
        }

        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))

        playerTitle = title

        val favorite = button(
            if (savedFavorites.containsKey(media.id)) "★" else "☆"
        ) {

            playing?.let { current ->
                toggleFavorite(current)

                playerFavorite?.text =
                    if (savedFavorites.containsKey(current.id)) "★" else "☆"
            }
        }

        playerFavorite = favorite

        favorite.contentDescription = "Favori durumunu değiştir"

        bar.addView(favorite)

        bar.addView(
            button("⛶") {
                setCinema(true)
            }.apply {
                contentDescription = "Tam ekran"
            },
            LinearLayout.LayoutParams(dp(46), -2).apply {
                marginStart = dp(6)
            }
        )

        add(container, bar, bottom = 6)

        val video = PlayerView(this).apply {
            player = this@MainActivity.player
            useController = true
            controllerShowTimeoutMs = 4000
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(Color.BLACK)
            isFocusable = true
        }

        playerVideo = video

        container.addView(
            video,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        playerStatus = txt("Bağlanıyor…", 13, GREEN, true)

        add(container, playerStatus!!, bottom = 6)

        val channels = row()

        if (media.kind == Kind.LIVE) {

            weighted(channels, button("‹ Önceki") {
                zap(-1)
            }.apply {
                contentDescription = "Önceki kanal"
            })

            weighted(channels, button("▦ Kanallar", true) {
                showChannelPicker()
            })

            weighted(channels, button("Sonraki ›") {
                zap(1)
            }.apply {
                contentDescription = "Sonraki kanal"
            }, 0)

            add(container, channels, bottom = 6)
        }

        val buttons = row()

        weighted(buttons, button("Ses") {
            trackDialog(C.TRACK_TYPE_AUDIO)
        })

        weighted(buttons, button("Altyazı") {
            trackDialog(C.TRACK_TYPE_TEXT)
        })

        weighted(buttons, button("Yenile") {
            retryCount = 0

            retryTask?.let(handler::removeCallbacks)

            player?.let { p ->
                if (playing?.kind == Kind.LIVE) {
                    p.seekToDefaultPosition()
                }

                p.prepare()
                p.play()
            }
        })

        if (media.kind == Kind.LIVE) {
            weighted(buttons, button("EPG") {
                playing?.let { showEpg(it) }
            }, 0)

        } else if (!isTv) {
            weighted(buttons, button("Döndür") {

                requestedOrientation =
                    if (resources.configuration.orientation ==
                        Configuration.ORIENTATION_LANDSCAPE
                    ) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }

            }, 0)
        }

        add(container, buttons)

        val fullControls = row()

        if (media.kind == Kind.LIVE) {

            weighted(fullControls, button("‹") {
                zap(-1)
            }.apply {
                contentDescription = "Önceki kanal"
            })

            weighted(fullControls, button("Kanallar") {
                showChannelPicker()
            })

            weighted(fullControls, button("›") {
                zap(1)
            }.apply {
                contentDescription = "Sonraki kanal"
            })
        }

        weighted(fullControls, button("⛶ Çık") {
            setCinema(false)
        }.apply {
            contentDescription = "Tam ekrandan çık"
        }, 0)

        fullControls.visibility = View.GONE

        if (!isTv) add(container, fullControls)

        cinemaControls = listOf(
            bar,
            playerStatus!!,
            buttons,
            channels,
            fullControls
        )

        setContentView(container)

        immersive(true)

        if (isTv) video.requestFocus()
    }

    private fun setCinema(enabled: Boolean) {
        cinema = enabled

        cinemaControls.forEachIndexed { index, view ->

            view.visibility = if (index == cinemaControls.lastIndex) {

                if (enabled && !isTv) View.VISIBLE
                else View.GONE

            } else {
                if (enabled) View.GONE else View.VISIBLE
            }
        }

        if (!isTv) {
            requestedOrientation = if (enabled) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }

        immersive(true)

        if (isTv && enabled) playerVideo?.requestFocus()
    }

    private fun trackDialog(type: Int) {

        val exo = player ?: return

        val selections =
            mutableListOf<Pair<androidx.media3.common.Tracks.Group, Int>>()

        val labels = mutableListOf(
            if (type == C.TRACK_TYPE_TEXT) "Kapalı" else "Otomatik"
        )

        for (group in exo.currentTracks.groups) {

            if (group.type == type) {

                for (i in 0 until group.length) {

                    if (group.isTrackSupported(i)) {

                        val format = group.getTrackFormat(i)

                        val label = format.label
                            ?: format.language
                            ?: "Parça ${labels.size}"

                        labels.add(
                            (if (group.isTrackSelected(i)) "✓ " else "") + label
                        )

                        selections.add(group to i)
                    }
                }
            }
        }

        if (selections.isEmpty()) {
            toast("Bu yayında seçilebilir parça bulunamadı.")
            return
        }

        AlertDialog.Builder(this)
            .setTitle(
                if (type == C.TRACK_TYPE_AUDIO) "Ses seçimi"
                else "Altyazı seçimi"
            )
            .setItems(labels.toTypedArray()) { _, index ->

                val builder = exo.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(type)

                if (index == 0) {

                    builder.setTrackTypeDisabled(
                        type,
                        type == C.TRACK_TYPE_TEXT
                    )

                } else {

                    val (group, track) = selections[index - 1]

                    builder.setTrackTypeDisabled(type, false)

                    builder.addOverride(
                        TrackSelectionOverride(
                            group.mediaTrackGroup,
                            listOf(track)
                        )
                    )
                }

                exo.trackSelectionParameters = builder.build()

            }.show()
    }

    private fun savePosition() {
        val media = playing ?: return
        val p = player ?: return

        if (media.kind != Kind.LIVE && p.currentPosition >= 0) {

            val duration = p.duration

            val value = if (
                duration > 0 &&
                duration - p.currentPosition < 30000
            ) {
                0
            } else {
                p.currentPosition
            }

            prefs.edit()
                .putLong("position:${media.id}", value)
                .apply()
        }
    }

    private fun releasePlayer() {
        savePosition()

        retryTask?.let(handler::removeCallbacks)
        retryTask = null

        channelPicker?.dismiss()
        channelPicker = null

        playerVideo?.player = null

        player?.release()
        player = null

        playerStatus = null
        playerVideo = null
        playerTitle = null
        playerFavorite = null

        zapChannels = emptyList()
    }

    private fun closePlayer() {
        releasePlayer()

        playing = null
        cinema = false
        cinemaControls = emptyList()

        if (!isTv) {
            requestedOrientation =
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        immersive(false)
        render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (::vault.isInitialized && playing == null) {
            render()
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            playing != null && cinema -> setCinema(false)
            playing != null -> closePlayer()
            series != null -> go(Page.SERIES)
            page != Page.HOME -> go(Page.HOME)
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        savePosition()

        wasPlayingBeforeStop = player?.playWhenReady == true

        retryTask?.let(handler::removeCallbacks)

        player?.pause()

        super.onStop()
    }

    override fun onStart() {
        super.onStart()

        if (wasPlayingBeforeStop) {
            player?.let {
                if (it.playerError != null) it.prepare()
                it.play()
            }
        }

        wasPlayingBeforeStop = false
    }

    override fun onDestroy() {
        job?.cancel()
        releasePlayer()
        images.shutdownNow()

        super.onDestroy()
    }
}
