<!doctype html><html lang="tr"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>NEO IPTV — Kanal değiştirme güncellemesi</title>
<style>body{font:16px system-ui,sans-serif;background:#0b1020;color:#eaf0ff;margin:0}main{max-width:850px;margin:auto;padding:20px 14px}h1{font-size:26px;color:#b4a5ff}p,li{color:#cbd4e8;line-height:1.6}button,a{display:inline-block;margin:4px;padding:13px 16px;border-radius:10px;border:0;background:#7868f5;color:white;font-weight:bold;text-decoration:none;font-size:15px}pre{border:1px solid #34405d;border-radius:10px;background:#11182b;overflow:auto;padding:14px;font-size:13px;line-height:1.5}#code{max-height:70vh}#status{color:#8ce5bf;min-height:22px}</style>
<main><h1>NEO IPTV — Kanal değiştirme</h1><p>Tek dosyanın tamamını değiştireceksin. Mevcut diğer dosyalara dokunma.</p>
<pre id="path">app/src/main/java/com/neoiptv/player/MainActivity.kt</pre>
<button onclick="copyIt('path')">Dosya yolunu kopyala</button><button onclick="copyIt('code')">Tüm kodu kopyala</button><a href="https://github.com/serhatturun26/NeoIPTV/edit/main/app/src/main/java/com/neoiptv/player/MainActivity.kt" target="_blank" rel="noopener">GitHub'da düzenle</a><div id="status" role="status"></div>
<ol><li>GitHub'da MainActivity.kt dosyasını aç.</li><li>Eski içeriğin tamamını sil ve kopyaladığın yeni kodu yapıştır.</li><li>Commit changes yap; Actions üzerinden yeni APK'yı al.</li></ol>
<p>Önceki/sonraki kanal tuşları, kanal listesi, CH+/CH− ve TV tam ekranında yön tuşları eklendi. Bu kod yerel APK derlemesi veya gerçek kumanda testi yapılmadan hazırlandı.</p>
<pre id="code">package com.neoiptv.player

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
    HOME(&quot;Ana sayfa&quot;, &quot;⌂&quot;), LIVE(&quot;Canlı TV&quot;, &quot;▣&quot;), MOVIES(&quot;Filmler&quot;, &quot;▶&quot;),
    SERIES(&quot;Diziler&quot;, &quot;▤&quot;), FAVORITES(&quot;Favoriler&quot;, &quot;★&quot;), RECENT(&quot;Son izlenen&quot;, &quot;◷&quot;),
    GUIDE(&quot;TV Rehberi&quot;, &quot;▦&quot;), PROFILES(&quot;Hesaplar&quot;, &quot;⚙&quot;)
}

@UnstableApi
class MainActivity : AppCompatActivity() {
    private val api = Catalog()
    private lateinit var vault: Vault
    private val prefs by lazy { getSharedPreferences(&quot;neo_v2&quot;, MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val images = Executors.newFixedThreadPool(3)
    private val cacheImages = object : LruCache&lt;String, Bitmap&gt;(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val profiles = mutableListOf&lt;Source&gt;()
    private val cache = mutableMapOf&lt;Kind, List&lt;Media&gt;&gt;()
    private val savedFavorites = linkedMapOf&lt;String, Media&gt;()
    private val recent = linkedMapOf&lt;String, Media&gt;()
    private var source: Source? = null
    private var page = Page.HOME
    private var series: Media? = null
    private var episodes = emptyList&lt;Media&gt;()
    private var job: Job? = null
    private var generation = 0
    private var busy = false
    private var notice = &quot;&quot;
    private var query = &quot;&quot;
    private var category = &quot;Tümü&quot;
    private var player: ExoPlayer? = null
    private var playing: Media? = null
    private var playerStatus: TextView? = null
    private var playerTitle: TextView? = null
    private var playerFavorite: TextView? = null
    private var playerVideo: PlayerView? = null
    private var zapChannels: List&lt;Media&gt; = emptyList()
    private var channelPicker: AlertDialog? = null
    private var retryCount = 0
    private var retryTask: Runnable? = null
    private var wasPlayingBeforeStop = false
    private var cinema = false
    private var cinemaControls: List&lt;View&gt; = emptyList()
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
            packageManager.hasSystemFeature(&quot;android.software.leanback&quot;)
        if (isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.statusBarColor = BG
        window.navigationBarColor = BG
        vault = Vault(this)
        try {
            vault.get(&quot;profiles&quot;)?.let { raw -&gt;
                val array = JSONArray(raw)
                for (i in 0 until array.length()) profiles.add(Source.from(array.getJSONObject(i)))
            }
        } catch (_: Exception) { notice = &quot;Kayıtlı hesaplar okunamadı. Yeniden hesap ekleyebilirsin.&quot; }
        source = profiles.firstOrNull { it.id == prefs.getString(&quot;active&quot;, &quot;&quot;) } ?: profiles.firstOrNull()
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

    private fun selector(color: Int, radius: Int = 12): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(PANEL2, radius, LAVENDER))
        addState(intArrayOf(android.R.attr.state_pressed), shape(PURPLE, radius))
        addState(intArrayOf(), shape(color, radius))
    }

    private fun button(value: String, filled: Boolean = false, onClick: () -&gt; Unit): TextView =
        txt(value, if (isTv) 17 else 14, WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(if (isTv) 52 else 44)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = selector(if (filled) PURPLE else PANEL)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun gap(parent: LinearLayout, height: Int = 10) =
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))
    private fun line(parent: LinearLayout, text: String, size: Int = 16) {
        parent.addView(txt(text, size, WHITE, true), LinearLayout.LayoutParams(-1, -2))
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun add(parent: LinearLayout, view: View, width: Int = -1, height: Int = -2, bottom: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(width, height).apply { bottomMargin = dp(bottom) })
    }
    private fun weighted(parent: LinearLayout, view: View, margin: Int = 6) {
        parent.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(margin) })
    }

    private fun render() {
        if (playing != null || isFinishing || isDestroyed) return
        catalogGrid = null; adapter = null; navSelected = null
        root = col().apply { setBackgroundColor(BG) }
        val header = row().apply { setPadding(dp(16), dp(12), dp(16), dp(8)) }
        val brand = txt(&quot;NEO&quot;, 25, WHITE, true)
        header.addView(brand)
        header.addView(txt(&quot; IPTV&quot;, 25, LAVENDER, true))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val account = button(source?.name ?: &quot;+ Hesap ekle&quot;) { go(Page.PROFILES) }.apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(if (isTv) 225 else 155)
        }
        header.addView(account)
        add(root, header)
        val content = LinearLayout(this).apply { orientation = if (isTv) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        if (isTv) {
            val side = col().apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundColor(BG)
            }
            Page.entries.forEach { p -&gt;
                val b = button(&quot;${p.glyph}  ${p.label}&quot;, p == page) { go(p) }
                b.gravity = Gravity.CENTER_VERTICAL
                add(side, b, bottom = 7)
                if (p == page) navSelected = b
            }
            val sidebar = ScrollView(this).apply { isFillViewport = true; addView(side) }
            content.addView(sidebar, LinearLayout.LayoutParams(dp(190), -1))
        }
        val main = col().apply { setPadding(dp(14), dp(8), dp(14), dp(8)) }
        status = txt(&quot;&quot;, 13, MUTED).apply { maxLines = 2 }
        updateStatus()
        if (notice.isNotBlank() || busy) add(main, status, bottom = 8)
        body = col()
        main.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(main, if (isTv) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!isTv) {
            val nav = row().apply { setPadding(dp(6), dp(4), dp(6), dp(8)); setBackgroundColor(PANEL) }
            listOf(Page.HOME, Page.LIVE, Page.MOVIES, Page.SERIES, Page.FAVORITES).forEach { p -&gt;
                val label = when (p) {
                    Page.HOME -&gt; &quot;Ana&quot;
                    Page.LIVE -&gt; &quot;TV&quot;
                    Page.MOVIES -&gt; &quot;Film&quot;
                    Page.SERIES -&gt; &quot;Dizi&quot;
                    else -&gt; &quot;Favori&quot;
                }
                val v = txt(&quot;${p.glyph}\n$label&quot;, 12, if (page == p) LAVENDER else MUTED, true).apply {
                    gravity = Gravity.CENTER; minHeight = dp(54)
                    background = selector(if (page == p) PANEL2 else PANEL)
                    isFocusable = true; isClickable = true
                    setOnClickListener { go(p) }
                }
                weighted(nav, v, 2)
            }
            add(root, nav)
        }
        setContentView(root)
        when (page) {
            Page.HOME -&gt; home()
            Page.PROFILES -&gt; profilePage()
            else -&gt; catalogPage()
        }
        if (isTv &amp;&amp; currentFocus == null) navSelected?.requestFocus()
    }

    private fun updateStatus() {
        if (::status.isInitialized) {
            status.text = notice.ifBlank { if (busy) &quot;Yükleniyor…&quot; else &quot;&quot; }
            status.setTextColor(if (busy) LAVENDER else MUTED)
        }
    }

    private fun scrollBody(): LinearLayout {
        val inner = col().apply { setPadding(0, 0, 0, dp(12)) }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(inner) }
        body.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        return inner
    }

    private fun home() {
        val inner = scrollBody()
        val hero = col().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(66,52,133), Color.rgb(25,33,61), BG)).apply {
                cornerRadius = dp(20).toFloat()
            }
        }
        add(hero, txt(if (source == null) &quot;Yayınlarını keşfet&quot; else &quot;Hoş geldin, ${source!!.name}&quot;, if (isTv) 32 else 26, WHITE, true))
        add(hero, txt(if (source == null) &quot;Xtream veya M3U hesabını ekle.&quot; else &quot;Kanal, film ve dizilerine tek yerden ulaş.&quot;, 15, MUTED), bottom = 16)
        val heroAction = button(if (source == null) &quot;Hesap ekle  +&quot; else &quot;Canlı TV&#x27;ye geç  ▶&quot;, true) {
            if (source == null) pickSourceType() else go(Page.LIVE)
        }
        hero.addView(heroAction, LinearLayout.LayoutParams(if (isTv) dp(220) else -1, -2))
        add(inner, hero, bottom = 18)
        line(inner, &quot;İçerik&quot;, 20); gap(inner)
        val destinations = listOf(
            Triple(Page.LIVE, &quot;Canlı TV&quot;, 0xFF4940A1.toInt()),
            Triple(Page.MOVIES, &quot;Filmler&quot;, 0xFF24436C.toInt()),
            Triple(Page.SERIES, &quot;Diziler&quot;, 0xFF51355D.toInt()),
            Triple(Page.FAVORITES, &quot;Favoriler&quot;, 0xFF51432F.toInt())
        )
        destinations.chunked(if (isTv) 4 else 2).forEach { chunk -&gt;
            val strip = row()
            chunk.forEach { (destination, label, color) -&gt;
                val tile = col().apply {
                    setPadding(dp(16), dp(16), dp(12), dp(14))
                    background = selector(color, 16)
                    isFocusable = true; isClickable = true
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
        weighted(tools, button(&quot;▦  TV Rehberi&quot;) { go(Page.GUIDE) })
        weighted(tools, button(&quot;⚙  Hesaplar&quot;) { go(Page.PROFILES) }, 0)
        add(inner, tools, bottom = 12)
        val categories = cache[Kind.LIVE].orEmpty().map { it.category }.distinct().take(8)
        if (categories.isNotEmpty()) {
            line(inner, &quot;Canlı TV kategorileri&quot;, 18)
            gap(inner, 8)
            categories.chunked(if (isTv) 4 else 2).forEach { chunk -&gt;
                val row = row()
                chunk.forEach { name -&gt;
                    weighted(row, button(name) {
                        go(Page.LIVE); category = name; render()
                        if (isTv) catalogGrid?.requestFocus()
                    }.apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                }
                add(inner, row, bottom = 6)
            }
        }
        gap(inner, 8)
        val heading = row()
        heading.addView(txt(&quot;Son izlenenler&quot;, 20, WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(button(&quot;Tümü&quot;) { go(Page.RECENT) })
        add(inner, heading, bottom = 8)
        if (recent.isEmpty()) add(inner, txt(&quot;İzlediğin yayınlar burada görünecek.&quot;, 14, MUTED, false), bottom = 10)
        else recent.values.take(3).forEach { media -&gt;
            val r = row().apply {
                background = selector(PANEL); isFocusable = true; isClickable = true
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { openMedia(media) }
            }
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            r.addView(image, LinearLayout.LayoutParams(dp(68), dp(48)).apply { marginEnd = dp(12) })
            loadImage(image, media.image)
            val info = col()
            add(info, txt(media.title, 15, WHITE, true).apply { maxLines = 1 })
            add(info, txt(media.category, 12, MUTED))
            r.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(txt(&quot;▶&quot;, 18, LAVENDER))
            add(inner, r, bottom = 6)
        }
    }

    private fun go(target: Page) {
        job?.cancel(); generation++; busy = false
        page = target; series = null; episodes = emptyList(); query = &quot;&quot;; category = &quot;Tümü&quot;; notice = &quot;&quot;
        val kind = pageKind()
        if (kind != null &amp;&amp; source != null &amp;&amp; !cache.containsKey(kind)) fetch(kind)
        else render()
    }

    private fun pageKind(): Kind? = when (page) {
        Page.LIVE, Page.GUIDE -&gt; Kind.LIVE
        Page.MOVIES -&gt; Kind.MOVIE
        Page.SERIES -&gt; Kind.SERIES
        else -&gt; null
    }

    private fun data(): List&lt;Media&gt; = when {
        series != null -&gt; episodes
        page == Page.FAVORITES -&gt; savedFavorites.values.toList()
        page == Page.RECENT -&gt; recent.values.toList()
        else -&gt; pageKind()?.let { cache[it] }.orEmpty()
    }

    private fun filtered(): List&lt;Media&gt; = data().filter {
        (category == &quot;Tümü&quot; || it.category == category) &amp;&amp;
            (query.isBlank() || it.title.contains(query, true) || it.category.contains(query, true))
    }

    private fun catalogPage() {
        val header = row()
        val title = series?.title ?: page.label
        header.addView(txt(title, if (isTv) 26 else 22, WHITE, true).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, -2, 1f))
        if (series != null) {
            header.addView(button(if (savedFavorites.containsKey(series!!.id)) &quot;★&quot; else &quot;☆&quot;) { series?.let { toggleFavorite(it) } })
            header.addView(button(&quot;Geri&quot;) { go(Page.SERIES) })
        } else if (pageKind() != null &amp;&amp; source != null) header.addView(button(&quot;Yenile&quot;) { fetch(pageKind()!!, true) })
        add(body, header, bottom = 8)
        if (source == null) {
            add(body, txt(&quot;Önce bir yayın hesabı ekle.&quot;, 16, MUTED), bottom = 12)
            add(body, button(&quot;Hesap ekle&quot;, true) { pickSourceType() })
            return
        }
        if (busy) {
            add(body, ProgressBar(this).apply { isIndeterminate = true }, dp(42), dp(42), 10)
            add(body, txt(&quot;İçerik yükleniyor…&quot;, 15, MUTED))
            return
        }
        if (data().isEmpty()) {
            add(body, txt(if (page == Page.SERIES &amp;&amp; !source!!.xtream) &quot;Bu M3U listesinde dizi bölümü olarak tanınan yayın yok. Sezon grupları için Xtream kullan.&quot;
                else notice.ifBlank { &quot;Bu bölümde gösterilecek içerik yok.&quot; }, 15, MUTED), bottom = 12)
            if (pageKind() != null &amp;&amp; series == null) add(body, button(&quot;Tekrar yükle&quot;) { fetch(pageKind()!!, true) })
            return
        }

        if (page == Page.GUIDE) add(body, txt(&quot;Program listesini görmek için bir kanal seç.&quot;, 13, MUTED), bottom = 8)
        val filterRow = row()
        val search = EditText(this).apply {
            hint = &quot;İçerik ara…&quot;; setText(query); setSingleLine(true)
            setTextColor(WHITE); setHintTextColor(MUTED); textSize = 14f
            background = selector(PANEL)
            setPadding(dp(12), dp(8), dp(12), dp(8)); minHeight = dp(46)
        }
        filterRow.addView(search, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        val categoryButton = button(if (category == &quot;Tümü&quot;) &quot;Kategori ▾&quot; else category) {
            val all = listOf(&quot;Tümü&quot;) + data().map { it.category }.distinct().sorted()
            AlertDialog.Builder(this).setTitle(&quot;Kategori seç&quot;).setItems(all.toTypedArray()) { _, i -&gt;
                category = all[i]; render()
                if (isTv) catalogGrid?.requestFocus()
            }.show()
        }.apply {
            maxWidth = dp(if (isTv) 260 else 130); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        filterRow.addView(categoryButton)
        add(body, filterRow, bottom = 9)
        val count = txt(&quot;&quot;, 12, MUTED)
        add(body, count, bottom = 6)
        val grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(if (isTv) 188 else 145)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(9); verticalSpacing = dp(9)
            gravity = Gravity.CENTER
            clipToPadding = false; setPadding(dp(3), dp(3), dp(3), dp(10))
            isFocusable = true
            setSelector(shape(Color.TRANSPARENT, 12, LAVENDER))
            setDrawSelectorOnTop(true)
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setOnItemClickListener { _, _, position, _ -&gt;
                (adapter?.getItem(position) as? Media)?.let { if (page == Page.GUIDE) showEpg(it) else openMedia(it) }
            }
            setOnItemLongClickListener { _, _, position, _ -&gt;
                (adapter?.getItem(position) as? Media)?.let { mediaOptions(it) }; true
            }
        }
        catalogGrid = grid
        val items = MediaAdapter()
        adapter = items
        grid.adapter = items
        body.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        fun refresh() {
            items.replace(filtered())
            count.text = &quot;${items.count} içerik&quot;
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { query = s.toString(); refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })
        refresh()
    }

    private inner class MediaAdapter : BaseAdapter() {
        private var items: List&lt;Media&gt; = emptyList()
        fun replace(value: List&lt;Media&gt;) { items = value; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val media = items[position]
            val card = (convertView as? LinearLayout) ?: col().apply {
                background = shape(PANEL, 12)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                val art = FrameLayout(this@MainActivity).apply { background = shape(PANEL2, 9) }
                val image = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                val placeholder = txt(&quot;▶&quot;, 30, LAVENDER, true).apply { gravity = Gravity.CENTER }
                art.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
                art.addView(image, FrameLayout.LayoutParams(-1, -1))
                addView(art, LinearLayout.LayoutParams(-1, dp(if (isTv) 82 else 74)))
                addView(txt(&quot;&quot;, 14, WHITE, true).apply { maxLines = 2; minLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(txt(&quot;&quot;, 11, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            }
            val art = card.getChildAt(0) as FrameLayout
            val image = art.getChildAt(1) as ImageView
            val isPoster = media.kind in listOf(Kind.MOVIE, Kind.SERIES, Kind.EPISODE)
            art.layoutParams = LinearLayout.LayoutParams(-1, dp(if (isPoster) { if (isTv) 150 else 148 } else { if (isTv) 88 else 74 }))
            image.scaleType = if (isPoster) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            (card.getChildAt(1) as TextView).text = (if (savedFavorites.containsKey(media.id)) &quot;★ &quot; else &quot;&quot;) + media.title
            (card.getChildAt(2) as TextView).text = media.category
            loadImage(image, media.image)
            return card
        }
    }

    private fun loadImage(target: ImageView, address: String) {
        target.tag = address
        target.setImageDrawable(null)
        val url = address.toHttpUrlOrNull() ?: return
        cacheImages.get(address)?.let { target.setImageBitmap(it); return }
        images.execute {
            try {
                api.client.newCall(Request.Builder().url(url).header(&quot;User-Agent&quot;, &quot;NeoIPTV/2.0&quot;).build())
                    .execute().use { response -&gt;
                        val body = response.body ?: return@use
                        if (!response.isSuccessful || body.contentLength() &gt; 3L * 1024 * 1024) return@use
                        val buffer = body.source()
                        if (buffer.request(3L * 1024 * 1024 + 1)) return@use
                        val bytes = buffer.readByteArray()
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth &lt;= 0 || bounds.outHeight &lt;= 0 || bounds.outWidth &gt; 20000 || bounds.outHeight &gt; 20000) return@use
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample &gt; 700) sample *= 2
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@use
                        cacheImages.put(address, bitmap)
                        runOnUiThread { if (target.tag == address &amp;&amp; !isDestroyed) target.setImageBitmap(bitmap) }
                    }
            } catch (_: Exception) { /* Logo is optional. */ }
        }
    }

    private fun fetch(kind: Kind, force: Boolean = false) {
        val selected = source ?: return
        if (!force &amp;&amp; cache.containsKey(kind)) { render(); return }
        job?.cancel(); val token = ++generation
        busy = true; notice = &quot;&quot;; render()
        job = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (selected.xtream) mapOf(kind to api.load(selected, kind))
                    else api.playlist(selected).groupBy { it.kind }.let { groups -&gt;
                        listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES).associateWith { kind -&gt;
                            if (kind == Kind.SERIES) groups[Kind.EPISODE].orEmpty() else groups[kind].orEmpty()
                        }
                    }
                }
                if (token != generation) return@launch
                cache.putAll(result); notice = &quot;&quot;
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { if (token == generation) notice = &quot;Yayın listesi yüklenemedi. Bağlantıyı ve hesap bilgilerini kontrol et.&quot; }
            finally { if (token == generation) { busy = false; render() } }
        }
    }

    private fun profilePage() {
        val inner = scrollBody()
        line(inner, &quot;Yayın hesapları&quot;, 24); gap(inner)
        add(inner, button(&quot;+ Yeni hesap&quot;, true) { pickSourceType() }, bottom = 12)
        if (profiles.isEmpty()) add(inner, txt(&quot;Henüz hesap yok.&quot;, 15, MUTED))
        profiles.forEach { profile -&gt;
            val card = col().apply { background = shape(PANEL, 14); setPadding(dp(14), dp(12), dp(14), dp(12)) }
            add(card, txt(profile.name, 19, WHITE, true))
            add(card, txt(if (profile.xtream) &quot;Xtream Codes&quot; else &quot;M3U / M3U8&quot;, 13, MUTED), bottom = 8)
            val actions = row()
            weighted(actions, button(if (source?.id == profile.id) &quot;✓ Aktif&quot; else &quot;Seç&quot;, source?.id == profile.id) { activate(profile) })
            weighted(actions, button(&quot;Düzenle&quot;) { sourceForm(profile.xtream, profile) })
            weighted(actions, button(&quot;Sil&quot;) { removeProfile(profile) }, 0)
            add(card, actions)
            add(inner, card, bottom = 10)
        }
        add(inner, txt(&quot;Yalnızca erişim iznin olan yayınları ekle. HTTPS bağlantıları tercih et.&quot;, 13, MUTED), bottom = 12)
        add(inner, button(&quot;Son izlenenler&quot;) { go(Page.RECENT) }, bottom = 8)
    }

    private fun pickSourceType() {
        AlertDialog.Builder(this).setTitle(&quot;Yayın kaynağı ekle&quot;)
            .setItems(arrayOf(&quot;Xtream Codes&quot;, &quot;M3U / M3U8 URL&quot;)) { _, i -&gt; sourceForm(i == 0) }.show()
    }

    private fun sourceForm(xtream: Boolean, original: Source? = null) {
        val fields = col().apply { setPadding(dp(20), dp(12), dp(20), dp(4)) }
        fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            add(fields, txt(hint, 12, MUTED), bottom = 3)
            return EditText(this).apply {
                setSingleLine(true); inputType = type; setText(value); setTextColor(WHITE)
                setPadding(dp(10), dp(8), dp(10), dp(8)); background = selector(PANEL)
                add(fields, this, -1, dp(48), 10)
            }
        }
        val name = field(&quot;Hesap adı&quot;, original?.name ?: if (xtream) &quot;IPTV hesabım&quot; else &quot;M3U listem&quot;)
        val address = field(if (xtream) &quot;Sunucu adresi (https://…)&quot; else &quot;M3U/M3U8 URL&quot;,
            original?.address.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val username = if (xtream) field(&quot;Kullanıcı adı&quot;, original?.user.orEmpty()) else null
        val password = if (xtream) field(&quot;Şifre&quot;, original?.password.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD) else null
        val scroll = ScrollView(this).apply { addView(fields) }
        val dialog = AlertDialog.Builder(this).setTitle(if (xtream) &quot;Xtream Codes&quot; else &quot;M3U / M3U8&quot;)
            .setView(scroll).setNegativeButton(&quot;İptal&quot;, null).setPositiveButton(&quot;Bağlan&quot;, null).create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val addressText = address.text.toString().trim()
                val parsed = addressText.toHttpUrlOrNull()
                if (name.text.toString().isBlank() || parsed == null ||
                    (xtream &amp;&amp; (username?.text.isNullOrBlank() || password?.text.isNullOrBlank()))) {
                    toast(&quot;Tüm alanları doldur. Adres http:// veya https:// ile başlamalı.&quot;)
                    return@setOnClickListener
                }
                val profile = Source(original?.id ?: java.util.UUID.randomUUID().toString(),
                    name.text.toString().trim(), xtream, addressText,
                    username?.text?.toString()?.trim().orEmpty(), password?.text?.toString().orEmpty())
                positive.isEnabled = false; positive.text = &quot;Kontrol ediliyor…&quot;
                lifecycleScope.launch {
                    try {
                        val initial = withContext(Dispatchers.IO) {
                            api.verify(profile)
                            if (xtream) null else api.playlist(profile)
                        }
                        if (!dialog.isShowing) return@launch
                        val oldProfiles = profiles.toList()
                        profiles.removeAll { it.id == profile.id }; profiles.add(profile)
                        try { saveProfiles() }
                        catch (_: Exception) {
                            profiles.clear(); profiles.addAll(oldProfiles)
                            toast(&quot;Hesap cihazda güvenli şekilde kaydedilemedi.&quot;)
                            return@launch
                        }
                        if (original != null &amp;&amp; (original.address != profile.address ||
                            original.user != profile.user || original.password != profile.password)) {
                            vault.remove(&quot;favorites:${profile.id}&quot;)
                            vault.remove(&quot;recent:${profile.id}&quot;)
                        }
                        dialog.dismiss(); activate(profile, initial)
                    } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { if (dialog.isShowing) toast(&quot;Bağlantı başarısız. Adres ve giriş bilgilerini kontrol et.&quot;) }
                    finally { positive.isEnabled = true; positive.text = &quot;Bağlan&quot; }
                }
            }
        }
        dialog.show()
    }

    private fun saveProfiles() {
        vault.put(&quot;profiles&quot;, JSONArray().apply { profiles.forEach { put(it.json()) } }.toString())
    }

    private fun activate(profile: Source, preloaded: List&lt;Media&gt;? = null) {
        job?.cancel(); generation++
        source = profile; prefs.edit().putString(&quot;active&quot;, profile.id).apply()
        cache.clear()
        if (preloaded != null) cache.putAll(listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES)
            .associateWith { k -&gt; preloaded.filter { it.kind == (if (k == Kind.SERIES) Kind.EPISODE else k) } })
        readSaved(); go(Page.HOME)
        if (preloaded == null) fetch(Kind.LIVE)
    }

    private fun removeProfile(profile: Source) {
        AlertDialog.Builder(this).setTitle(&quot;Hesabı sil?&quot;)
            .setMessage(profile.name)
            .setNegativeButton(&quot;İptal&quot;, null)
            .setPositiveButton(&quot;Sil&quot;) { _, _ -&gt;
                val old = profiles.toList()
                profiles.removeAll { it.id == profile.id }
                try { saveProfiles() }
                catch (_: Exception) {
                    profiles.clear(); profiles.addAll(old); toast(&quot;Hesap silinemedi.&quot;); return@setPositiveButton
                }
                vault.remove(&quot;favorites:${profile.id}&quot;); vault.remove(&quot;recent:${profile.id}&quot;)
                if (source?.id == profile.id) {
                    source = profiles.firstOrNull()
                    cache.clear(); readSaved()
                    prefs.edit().putString(&quot;active&quot;, source?.id).apply()
                }
                go(Page.PROFILES)
            }.show()
    }

    private fun readSaved() {
        savedFavorites.clear(); recent.clear()
        val s = source ?: return
        fun read(name: String, target: MutableMap&lt;String, Media&gt;) {
            runCatching {
                val array = JSONArray(vault.get(&quot;$name:${s.id}&quot;) ?: &quot;[]&quot;)
                for (i in 0 until array.length()) Media.from(array.getJSONObject(i)).let { target[it.id] = it }
            }
        }
        read(&quot;favorites&quot;, savedFavorites); read(&quot;recent&quot;, recent)
    }

    private fun saveItems(name: String, items: Collection&lt;Media&gt;) {
        val s = source ?: return
        runCatching {
            vault.put(&quot;$name:${s.id}&quot;, JSONArray().apply { items.forEach { put(it.json()) } }.toString())
        }.onFailure { toast(&quot;Cihazda kayıt yapılamadı.&quot;) }
    }

    private fun toggleFavorite(media: Media) {
        if (savedFavorites.remove(media.id) == null) { savedFavorites[media.id] = media; toast(&quot;Favorilere eklendi&quot;) }
        else toast(&quot;Favorilerden çıkarıldı&quot;)
        saveItems(&quot;favorites&quot;, savedFavorites.values)
        if (playing == null) render()
    }

    private fun mediaOptions(media: Media) {
        val options = mutableListOf(if (media.kind == Kind.SERIES) &quot;Bölümleri aç&quot; else &quot;Oynat&quot;,
            if (savedFavorites.containsKey(media.id)) &quot;Favoriden çıkar&quot; else &quot;Favorilere ekle&quot;)
        if (media.kind == Kind.LIVE) options.add(&quot;Yayın rehberi&quot;)
        if (media.detail.isNotBlank()) options.add(&quot;İçerik bilgisi&quot;)
        AlertDialog.Builder(this).setTitle(media.title).setItems(options.toTypedArray()) { _, index -&gt;
            when (options[index]) {
                &quot;Oynat&quot;, &quot;Bölümleri aç&quot; -&gt; openMedia(media)
                &quot;Favoriden çıkar&quot;, &quot;Favorilere ekle&quot; -&gt; toggleFavorite(media)
                &quot;Yayın rehberi&quot; -&gt; showEpg(media)
                &quot;İçerik bilgisi&quot; -&gt; AlertDialog.Builder(this).setTitle(media.title)
                    .setMessage(media.detail.take(3000)).setPositiveButton(&quot;Kapat&quot;, null).show()
            }
        }.show()
    }

    private fun openMedia(media: Media) {
        if (media.kind == Kind.SERIES) {
            val profile = source ?: return
            job?.cancel(); val token = ++generation
            page = Page.SERIES; series = media; episodes = emptyList()
            category = &quot;Tümü&quot;; query = &quot;&quot;; notice = &quot;&quot;; busy = true; render()
            job = lifecycleScope.launch {
                try {
                    val list = withContext(Dispatchers.IO) { api.episodes(profile, media) }
                    if (token == generation) episodes = list
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { if (token == generation) notice = &quot;Dizi bölümleri yüklenemedi.&quot; }
                finally { if (token == generation) { busy = false; render() } }
            }
        } else if (media.url.isNotBlank()) {
            if (media.kind != Kind.LIVE) {
                val pos = prefs.getLong(&quot;position:${media.id}&quot;, 0)
                if (pos &gt; 30000) {
                    AlertDialog.Builder(this).setTitle(media.title)
                        .setItems(arrayOf(&quot;Kaldığın yerden devam et&quot;, &quot;Baştan izle&quot;)) { _, i -&gt; startPlayer(media, if (i == 0) pos else 0) }.show()
                    return
                }
            }
            startPlayer(media, 0)
        } else toast(&quot;Bu içerik için oynatma adresi bulunamadı.&quot;)
    }

    private fun showEpg(media: Media) {
        val profile = source ?: return
        if (!profile.xtream || media.streamId.isBlank()) { toast(&quot;Bu kaynak yayın rehberi sunmuyor.&quot;); return }
        val dialog = AlertDialog.Builder(this).setTitle(media.title).setMessage(&quot;Yayın rehberi yükleniyor…&quot;)
            .setPositiveButton(&quot;Kapat&quot;, null).show()
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { api.epg(profile, media) }
                if (dialog.isShowing) dialog.setMessage(result.joinToString(&quot;\n\n&quot;) { (time, title) -&gt; &quot;$time\n$title&quot; }
                    .ifBlank { &quot;Sağlayıcı bu kanal için EPG bilgisi sunmuyor.&quot; })
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { if (dialog.isShowing) dialog.setMessage(&quot;Yayın rehberi yüklenemedi.&quot;) }
        }
    }

    private fun immersive(enabled: Boolean) {
        window.decorView.systemUiVisibility = if (enabled || isTv)
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        else 0
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // Keep zapping inside the active category, even after leaving the channel grid.
    private fun allLiveChannels(media: Media): List&lt;Media&gt; =
        (cache[Kind.LIVE].orEmpty() + media)
            .filter { it.kind == Kind.LIVE &amp;&amp; it.url.isNotBlank() }
            .distinctBy { it.id }

    private fun initialZapList(media: Media): List&lt;Media&gt; {
        val all = allLiveChannels(media)
        if (page == Page.LIVE &amp;&amp; category == &quot;Tümü&quot;) return all
        val group = all.filter { it.category == media.category }
        return if (group.size &gt; 1) group else all
    }

    private fun zap(step: Int) {
        val current = playing ?: return
        if (current.kind != Kind.LIVE) return
        if (zapChannels.size &lt; 2) {
            val all = allLiveChannels(current)
            if (all.size &lt; 2) { toast(&quot;Değiştirilecek başka kanal yok.&quot;); return }
            zapChannels = all
        }
        val index = zapChannels.indexOfFirst { it.id == current.id }
        val next = if (index &lt; 0) {
            if (step &gt; 0) 0 else zapChannels.lastIndex
        } else (index + step + zapChannels.size) % zapChannels.size
        switchLive(zapChannels[next])
    }

    private fun showChannelPicker(all: Boolean = false) {
        val current = playing ?: return
        if (current.kind != Kind.LIVE) return
        if (channelPicker?.isShowing == true) return
        val available = allLiveChannels(current)
        val items = if (all || zapChannels.isEmpty()) available else zapChannels
        if (items.isEmpty()) { toast(&quot;Kanal listesi boş.&quot;); return }
        val selected = items.indexOfFirst { it.id == current.id }
        val labels = items.mapIndexed { i, media -&gt;
            &quot;${i + 1}. ${media.title}&quot;
        }.toTypedArray()
        val builder = AlertDialog.Builder(this)
            .setTitle(if (all || items.size == available.size) &quot;Tüm kanallar&quot; else current.category)
            .setSingleChoiceItems(labels, selected) { dialog, index -&gt;
                dialog.dismiss()
                zapChannels = items
                switchLive(items[index])
            }
            .setNegativeButton(&quot;Kapat&quot;, null)
        if (items.size &lt; available.size) {
            builder.setNeutralButton(&quot;Tüm kanallar&quot;) { dialog, _ -&gt;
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
        if (selected &gt;= 0) dialog.listView?.setSelection(selected)
        if (isTv) dialog.listView?.requestFocus()
    }

    private fun rememberMedia(media: Media) {
        val existing = recent.values.filter { it.id != media.id }.take(29)
        recent.clear(); recent[media.id] = media; existing.forEach { recent[it.id] = it }
        saveItems(&quot;recent&quot;, recent.values)
    }

    private fun updatePlaybackLabels(media: Media) {
        playerTitle?.text = media.title
        playerFavorite?.text = if (savedFavorites.containsKey(media.id)) &quot;★&quot; else &quot;☆&quot;
        playerStatus?.text = &quot;Bağlanıyor…&quot;
    }

    private fun prepareMedia(exo: ExoPlayer, media: Media, position: Long) {
        retryTask?.let(handler::removeCallbacks)
        retryTask = null
        retryCount = 0
        playing = media
        updatePlaybackLabels(media)
        rememberMedia(media)
        val item = MediaItem.Builder().setMediaId(media.id).setUri(media.url).apply {
            if (media.hls || media.url.toHttpUrlOrNull()?.encodedPath?.endsWith(&quot;.m3u8&quot;, true) == true)
                setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        exo.setMediaItem(item)
        if (position &gt; 0 &amp;&amp; media.kind != Kind.LIVE) exo.seekTo(position)
        exo.prepare(); exo.play()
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
        zapChannels = if (media.kind == Kind.LIVE) initialZapList(media) else emptyList()
        playing = media
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        showPlayerUi(media)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val current = playing ?: return
                if (player !== exo || exo.currentMediaItem?.mediaId != current.id) return
                playerStatus?.text = when (state) {
                    Player.STATE_BUFFERING -&gt; &quot;Bağlanıyor…&quot;
                    Player.STATE_READY -&gt; if (current.kind == Kind.LIVE) &quot;CANLI&quot; else &quot;Oynatılıyor&quot;
                    Player.STATE_ENDED -&gt; &quot;Yayın sona erdi&quot;
                    else -&gt; &quot;Hazır&quot;
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val current = playing ?: return
                if (player !== exo || exo.currentMediaItem?.mediaId != current.id) return
                if (retryCount &lt; 3 &amp;&amp; error.errorCode in 2000..2999) {
                    retryCount++
                    playerStatus?.text = &quot;Bağlantı kesildi • yeniden deneniyor ($retryCount/3)&quot;
                    retryTask?.let(handler::removeCallbacks)
                    retryTask = Runnable {
                        if (player === exo &amp;&amp; playing?.id == current.id &amp;&amp;
                            exo.currentMediaItem?.mediaId == current.id &amp;&amp; !isFinishing &amp;&amp; !isDestroyed) {
                            if (current.kind == Kind.LIVE) exo.seekToDefaultPosition()
                            exo.prepare(); exo.play()
                        }
                    }.also { handler.postDelayed(it, retryCount * 2500L) }
                } else playerStatus?.text = &quot;Yayın açılamadı (${error.errorCode}). Yenile ile tekrar dene.&quot;
            }
        })
        prepareMedia(exo, media, position)
    }

    // Channel keys work from any player control. In TV cinema mode, D-pad up/down also zap.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (playing?.kind == Kind.LIVE &amp;&amp; player != null &amp;&amp; channelPicker?.isShowing != true) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -&gt; 1
                KeyEvent.KEYCODE_CHANNEL_DOWN -&gt; -1
                KeyEvent.KEYCODE_DPAD_UP -&gt; if (isTv &amp;&amp; cinema) 1 else 0
                KeyEvent.KEYCODE_DPAD_DOWN -&gt; if (isTv &amp;&amp; cinema) -1 else 0
                else -&gt; 0
            }
            if (delta != 0) {
                if (event.action == KeyEvent.ACTION_DOWN &amp;&amp; event.repeatCount == 0) zap(delta)
                return true
            }
            if (isTv &amp;&amp; event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN &amp;&amp; event.repeatCount == 0) showChannelPicker()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showPlayerUi(media: Media) {
        val container = col().apply { setBackgroundColor(Color.BLACK); setPadding(dp(8), dp(6), dp(8), dp(6)) }
        val bar = row()
        bar.addView(button(&quot;‹ Geri&quot;) { closePlayer() })
        val title = txt(media.title, 17, WHITE, true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(8), 0)
        }
        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        playerTitle = title
        val favorite = button(if (savedFavorites.containsKey(media.id)) &quot;★&quot; else &quot;☆&quot;) {
            playing?.let { current -&gt;
                toggleFavorite(current)
                playerFavorite?.text = if (savedFavorites.containsKey(current.id)) &quot;★&quot; else &quot;☆&quot;
            }
        }
        playerFavorite = favorite
        favorite.contentDescription = &quot;Favori durumunu değiştir&quot;
        bar.addView(favorite)
        bar.addView(button(&quot;⛶&quot;) { setCinema(true) }.apply { contentDescription = &quot;Tam ekran&quot; },
            LinearLayout.LayoutParams(dp(46), -2).apply { marginStart = dp(6) })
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
        container.addView(video, LinearLayout.LayoutParams(-1, 0, 1f))
        playerStatus = txt(&quot;Bağlanıyor…&quot;, 13, GREEN, true)
        add(container, playerStatus!!, bottom = 6)
        val channels = row()
        if (media.kind == Kind.LIVE) {
            weighted(channels, button(&quot;‹ Önceki&quot;) { zap(-1) }.apply { contentDescription = &quot;Önceki kanal&quot; })
            weighted(channels, button(&quot;▦ Kanallar&quot;, true) { showChannelPicker() })
            weighted(channels, button(&quot;Sonraki ›&quot;) { zap(1) }.apply { contentDescription = &quot;Sonraki kanal&quot; }, 0)
            add(container, channels, bottom = 6)
        }
        val buttons = row()
        weighted(buttons, button(&quot;Ses&quot;) { trackDialog(C.TRACK_TYPE_AUDIO) })
        weighted(buttons, button(&quot;Altyazı&quot;) { trackDialog(C.TRACK_TYPE_TEXT) })
        weighted(buttons, button(&quot;Yenile&quot;) {
            retryCount = 0; retryTask?.let(handler::removeCallbacks)
            player?.let { p -&gt;
                if (playing?.kind == Kind.LIVE) p.seekToDefaultPosition()
                p.prepare(); p.play()
            }
        })
        if (media.kind == Kind.LIVE) weighted(buttons, button(&quot;EPG&quot;) { playing?.let { showEpg(it) } }, 0)
        else if (!isTv) weighted(buttons, button(&quot;Döndür&quot;) {
            requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }, 0)
        add(container, buttons)
        // On phones, keep compact channel controls available even in cinema mode.
        // On TV, CH+/CH− and D-pad up/down work in cinema mode without a visible bar.
        val fullControls = row()
        if (media.kind == Kind.LIVE) {
            weighted(fullControls, button(&quot;‹&quot;) { zap(-1) }.apply { contentDescription = &quot;Önceki kanal&quot; })
            weighted(fullControls, button(&quot;Kanallar&quot;) { showChannelPicker() })
            weighted(fullControls, button(&quot;›&quot;) { zap(1) }.apply { contentDescription = &quot;Sonraki kanal&quot; })
        }
        weighted(fullControls, button(&quot;⛶ Çık&quot;) { setCinema(false) }.apply { contentDescription = &quot;Tam ekrandan çık&quot; }, 0)
        fullControls.visibility = View.GONE
        if (!isTv) add(container, fullControls)
        cinemaControls = listOf(bar, playerStatus!!, buttons, channels, fullControls)
        setContentView(container); immersive(true)
        if (isTv) video.requestFocus()
    }

    private fun setCinema(enabled: Boolean) {
        cinema = enabled
        cinemaControls.forEachIndexed { index, view -&gt;
            view.visibility = if (index == cinemaControls.lastIndex) {
                if (enabled &amp;&amp; !isTv) View.VISIBLE else View.GONE
            } else if (enabled) View.GONE else View.VISIBLE
        }
        if (!isTv) requestedOrientation = if (enabled) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        immersive(true)
        if (isTv &amp;&amp; enabled) playerVideo?.requestFocus()
    }

    private fun trackDialog(type: Int) {
        val exo = player ?: return
        val selections = mutableListOf&lt;Pair&lt;androidx.media3.common.Tracks.Group, Int&gt;&gt;()
        val labels = mutableListOf(if (type == C.TRACK_TYPE_TEXT) &quot;Kapalı&quot; else &quot;Otomatik&quot;)
        for (group in exo.currentTracks.groups) if (group.type == type) {
            for (i in 0 until group.length) if (group.isTrackSupported(i)) {
                val format = group.getTrackFormat(i)
                val label = format.label ?: format.language ?: &quot;Parça ${labels.size}&quot;
                labels.add((if (group.isTrackSelected(i)) &quot;✓ &quot; else &quot;&quot;) + label)
                selections.add(group to i)
            }
        }
        if (selections.isEmpty()) { toast(&quot;Bu yayında seçilebilir parça bulunamadı.&quot;); return }
        AlertDialog.Builder(this).setTitle(if (type == C.TRACK_TYPE_AUDIO) &quot;Ses seçimi&quot; else &quot;Altyazı seçimi&quot;)
            .setItems(labels.toTypedArray()) { _, index -&gt;
                val builder = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
                if (index == 0) builder.setTrackTypeDisabled(type, type == C.TRACK_TYPE_TEXT)
                else {
                    val (group, track) = selections[index - 1]
                    builder.setTrackTypeDisabled(type, false)
                    builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(track)))
                }
                exo.trackSelectionParameters = builder.build()
            }.show()
    }

    private fun savePosition() {
        val media = playing ?: return
        val p = player ?: return
        if (media.kind != Kind.LIVE &amp;&amp; p.currentPosition &gt;= 0) {
            val duration = p.duration
            val value = if (duration &gt; 0 &amp;&amp; duration - p.currentPosition &lt; 30000) 0 else p.currentPosition
            prefs.edit().putLong(&quot;position:${media.id}&quot;, value).apply()
        }
    }

    private fun releasePlayer() {
        savePosition(); retryTask?.let(handler::removeCallbacks); retryTask = null
        channelPicker?.dismiss(); channelPicker = null
        playerVideo?.player = null
        player?.release(); player = null; playerStatus = null
        playerVideo = null; playerTitle = null; playerFavorite = null
        zapChannels = emptyList()
    }

    private fun closePlayer() {
        releasePlayer(); playing = null; cinema = false; cinemaControls = emptyList()
        if (!isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        immersive(false); render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::vault.isInitialized &amp;&amp; playing == null) render()
    }

    @Suppress(&quot;DEPRECATION&quot;)
    override fun onBackPressed() {
        when {
            playing != null &amp;&amp; cinema -&gt; setCinema(false)
            playing != null -&gt; closePlayer()
            series != null -&gt; go(Page.SERIES)
            page != Page.HOME -&gt; go(Page.HOME)
            else -&gt; super.onBackPressed()
        }
    }

    override fun onStop() {
        savePosition(); wasPlayingBeforeStop = player?.playWhenReady == true
        retryTask?.let(handler::removeCallbacks); player?.pause()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (wasPlayingBeforeStop) player?.let {
            if (it.playerError != null) it.prepare()
            it.play()
        }
        wasPlayingBeforeStop = false
    }

    override fun onDestroy() {
        job?.cancel(); releasePlayer(); images.shutdownNow()
        super.onDestroy()
    }
}
</pre></main>
<script>async function copyIt(id){const e=document.getElementById(id);let ok=false;try{if(navigator.clipboard){await navigator.clipboard.writeText(e.textContent);ok=true}}catch(_){}if(!ok){const t=document.createElement('textarea');t.value=e.textContent;t.style.position='fixed';t.style.opacity='0';document.body.appendChild(t);t.select();try{ok=document.execCommand('copy')}catch(_){}t.remove()}if(!ok){const range=document.createRange();range.selectNodeContents(e);const sel=window.getSelection();sel.removeAllRanges();sel.addRange(range)}document.getElementById('status').textContent=ok?'Kopyalandı.':'Metin seçildi; cihazının Kopyala komutunu kullan.';}</script></html>
