package com.neoiptv.player

import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

private const val BG = 0xFF090D18.toInt()
private const val PANEL = 0xFF141B2B.toInt()
private const val ACCENT = 0xFF7567F8.toInt()
private const val MUTED = 0xFF9AA6BD.toInt()

data class Channel(
    val name: String,
    val url: String,
    val logo: String = "",
    val group: String = "Genel"
)

class MainActivity : AppCompatActivity() {

    private val http = OkHttpClient()
    private var player: ExoPlayer? = null

    private lateinit var playerView: PlayerView
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var searchInput: EditText

    private val channels = mutableListOf<Channel>()
    private val favorites = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = BG
        window.navigationBarColor = BG

        player = ExoPlayer.Builder(this).build()

        buildUi()
        playerView.player = player

        status.text = "NEO IPTV • Yayın listeni ekle"
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            setBackgroundColor(BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val brand = TextView(this).apply {
            text = "NEO IPTV"
            textSize = 25f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }

        header.addView(
            brand,
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        val live = TextView(this).apply {
            text = " LIVE "
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xFF159B83.toInt())
        }

        header.addView(live)
        root.addView(header)

        status = TextView(this).apply {
            textSize = 12f
            setTextColor(MUTED)
            setPadding(0, dp(10), 0, dp(12))
        }

        root.addView(status)

        playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                -1,
                dp(210)
            ).apply {
                bottomMargin = dp(12)
            }
        }

        root.addView(playerView)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val m3uButton = Button(this).apply {
            text = "M3U / M3U8"
            isAllCaps = false
            setOnClickListener { showM3uForm() }
        }

        val xtreamButton = Button(this).apply {
            text = "XTREAM"
            isAllCaps = false
            setOnClickListener { showXtreamForm() }
        }

        buttons.addView(m3uButton, weighted())
        buttons.addView(xtreamButton, weighted())

        root.addView(buttons)

        searchInput = EditText(this).apply {
            hint = "Kanal ara..."
            setHintTextColor(MUTED)
            setTextColor(Color.WHITE)
            setSingleLine()
            setBackgroundColor(PANEL)
            addTextChangedListener(SimpleTextWatcher {
                renderChannels(it)
            })
        }

        root.addView(
            searchInput,
            LinearLayout.LayoutParams(-1, dp(48))
        )

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scroll = ScrollView(this).apply {
            addView(list)
        }

        root.addView(
            scroll,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        setContentView(root)
        renderChannels()
    }

    private fun showM3uForm() {
        val input = EditText(this).apply {
            hint = "M3U / M3U8 URL"
            setTextColor(Color.WHITE)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("M3U Listesi")
            .setView(input)
            .setPositiveButton("Yükle") { _, _ ->
                loadM3u(input.text.toString().trim())
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showXtreamForm() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        val host = EditText(this).apply {
            hint = "Sunucu adresi"
            setTextColor(Color.WHITE)
        }

        val username = EditText(this).apply {
            hint = "Kullanıcı adı"
            setTextColor(Color.WHITE)
        }

        val password = EditText(this).apply {
            hint = "Şifre"
            setTextColor(Color.WHITE)
            inputType = 129
        }

        box.addView(host)
        box.addView(username)
        box.addView(password)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Xtream Codes")
            .setView(box)
            .setPositiveButton("Bağlan") { _, _ ->
                loadXtream(
                    host.text.toString(),
                    username.text.toString(),
                    password.text.toString()
                )
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun loadM3u(url: String) {
        if (url.isBlank()) {
            toast("M3U adresi gerekli")
            return
        }

        status.text = "Liste yükleniyor..."

        lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    get(url)
                }

                val parsed = if (data.contains("#EXT-X-")) {
                    listOf(Channel("Canlı yayın", url))
                } else {
                    parseM3u(data)
                }

                channels.clear()
                channels.addAll(parsed)

                status.text = "${channels.size} kanal yüklendi"
                renderChannels()

            } catch (e: Exception) {
                status.text = "Liste yüklenemedi"
                toast(e.message ?: "Bağlantı hatası")
            }
        }
    }

    private fun loadXtream(
        hostRaw: String,
        username: String,
        password: String
    ) {
        if (hostRaw.isBlank() ||
            username.isBlank() ||
            password.isBlank()
        ) {
            toast("Tüm bilgileri doldur")
            return
        }

        val host = hostRaw.trimEnd('/')

        status.text = "Xtream bağlantısı kuruluyor..."

        lifecycleScope.launch {
            try {
                val api =
                    "$host/player_api.php?username=${enc(username)}&password=${enc(password)}"

                val result = withContext(Dispatchers.IO) {
                    JSONObject(get(api))
                }

                val auth = result
                    .optJSONObject("user_info")
                    ?.optInt("auth", 0) ?: 0

                if (auth != 1) {
                    throw Exception("Giriş bilgileri hatalı")
                }

                val json = withContext(Dispatchers.IO) {
                    JSONArray(get("$api&action=get_live_streams"))
                }

                val loaded = mutableListOf<Channel>()

                for (i in 0 until json.length()) {
                    val item = json.getJSONObject(i)

                    val id = item.optString("stream_id")
                    val name = item.optString("name")
                    val ext = item.optString(
                        "container_extension",
                        "ts"
                    )

                    val stream =
                        "$host/live/${enc(username)}/${enc(password)}/$id.$ext"

                    loaded.add(
                        Channel(
                            name = name,
                            url = stream,
                            logo = item.optString("stream_icon"),
                            group = item.optString(
                                "category_name",
                                "Canlı TV"
                            )
                        )
                    )
                }

                channels.clear()
                channels.addAll(loaded)

                status.text = "${channels.size} kanal yüklendi"
                renderChannels()

            } catch (e: Exception) {
                status.text = "Bağlantı başarısız"
                toast(e.message ?: "Sunucu hatası")
            }
        }
    }

    private fun parseM3u(data: String): List<Channel> {
        val result = mutableListOf<Channel>()

        var name = "Kanal"
        var logo = ""
        var group = "Genel"

        data.lineSequence().forEach { raw ->
            val line = raw.trim()

            when {
                line.startsWith("#EXTINF", true) -> {
                    name = line.substringAfterLast(",").trim()

                    logo = Regex(
                        """tvg-logo="([^"]*)""""
                    ).find(line)?.groupValues?.get(1) ?: ""

                    group = Regex(
                        """group-title="([^"]*)""""
                    ).find(line)?.groupValues?.get(1) ?: "Genel"
                }

                line.startsWith("http://") ||
                line.startsWith("https://") -> {
                    result.add(
                        Channel(name, line, logo, group)
                    )

                    name = "Kanal"
                    logo = ""
                    group = "Genel"
                }
            }
        }

        return result
    }

    private fun renderChannels(query: String = searchInput.text.toString()) {
        list.removeAllViews()

        val filtered = channels.filter {
            it.name.contains(query, true) ||
            it.group.contains(query, true)
        }

        if (filtered.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Henüz kanal yok. M3U veya Xtream listesi ekle."
                setTextColor(MUTED)
                gravity = Gravity.CENTER
                textSize = 14f
                setPadding(dp(20), dp(35), dp(20), dp(35))
            }

            list.addView(empty)
            return
        }

        filtered.forEach { channel ->

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundColor(PANEL)
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }

            val title = TextView(this).apply {
                text = channel.name
                textSize = 14f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
            }

            val subtitle = TextView(this).apply {
                text = channel.group
                textSize = 11f
                setTextColor(MUTED)
            }

            info.addView(title)
            info.addView(subtitle)

            row.addView(
                info,
                LinearLayout.LayoutParams(0, -2, 1f)
            )

            val favorite = TextView(this).apply {
                text = if (favorites.contains(channel.url)) "★" else "☆"
                textSize = 23f
                setTextColor(0xFFFFC857.toInt())

                setOnClickListener {
                    if (!favorites.add(channel.url)) {
                        favorites.remove(channel.url)
                    }
                    renderChannels()
                }
            }

            row.addView(favorite)

            val playButton = Button(this).apply {
                text = "▶"
                setOnClickListener {
                    play(channel)
                }
            }

            row.addView(playButton)

            row.setOnClickListener {
                play(channel)
            }

            list.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(6)
                }
            )
        }
    }

    private fun play(channel: Channel) {
        try {
            status.text = "Oynatılıyor: ${channel.name}"

            player?.setMediaItem(
                MediaItem.fromUri(Uri.parse(channel.url))
            )

            player?.prepare()
            player?.playWhenReady = true

        } catch (e: Exception) {
            toast("Yayın açılamadı")
        }
    }

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "NeoIPTV/1.0")
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("HTTP ${response.code}")
            }

            return response.body?.string()
                ?: throw Exception("Boş yanıt")
        }
    }

    private fun enc(value: String): String {
        return URLEncoder.encode(value, "UTF-8")
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun weighted() =
        LinearLayout.LayoutParams(0, dp(48), 1f)

    private fun toast(message: String) {
        Toast.makeText(
            this,
            message,
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}

private class SimpleTextWatcher(
    val changed: (String) -> Unit
) : android.text.TextWatcher {

    override fun beforeTextChanged(
        s: CharSequence?,
        start: Int,
        count: Int,
        after: Int
    ) {}

    override fun onTextChanged(
        s: CharSequence?,
        start: Int,
        before: Int,
        count: Int
    ) {
        changed(s?.toString().orEmpty())
    }

    override fun afterTextChanged(
        s: android.text.Editable?
    ) {}
}
