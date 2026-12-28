
package com.neoiptv.player

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.ui.PlayerView
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object MultiScreenSession {

    data class Data(
        val current: Media,
        val channels: List<Media>
    )

    private var pending: Data? = null

    fun put(current: Media, channels: List<Media>) {
        pending = Data(current, channels)
    }

    fun take(): Data? {
        val data = pending
        pending = null
        return data
    }

    fun clear() {
        pending = null
    }
}

@UnstableApi
class MultiScreenActivity : AppCompatActivity() {

    private val settings by lazy {
        NeoSettings(this)
    }

    private val bg get() = settings.theme.bg
    private val panel get() = settings.theme.panel
    private val accent get() = settings.theme.accent
    private val lavender get() = settings.theme.highlight
    private val muted = 0xFFAAB5CD.toInt()
    private val green = 0xFF53D5A9.toInt()

    private class Screen {
        var media: Media? = null
        var player: ExoPlayer? = null
        var video: PlayerView? = null
        var border: LinearLayout? = null
        var title: TextView? = null
        var state: TextView? = null
        var audio: TextView? = null
        var message = "Kanal seç"
    }

    private val screens = List(4) { Screen() }
    private var channels: List<Media> = emptyList()
    private var count = 2
    private var active = 0
    private var started = false
    private var picker: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val session = MultiScreenSession.take()

        if (session == null) {
            Toast.makeText(
                this,
                "Çoklu ekranı yeniden aç.",
                Toast.LENGTH_SHORT
            ).show()

            finish()
            return
        }

        channels = (listOf(session.current) + session.channels)
            .filter {
                it.kind == Kind.LIVE && it.url.isNotBlank()
            }
            .distinctBy { it.id }

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        screens[0].media = session.current

        screens[1].media = channels.firstOrNull {
            it.id != session.current.id
        }

        render()
        immersive()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(
        value: String,
        size: Int = 14,
        color: Int = Color.WHITE,
        bold: Boolean = false
    ): TextView {

        val view = TextView(this)

        view.text = value
        view.textSize = size.toFloat()
        view.setTextColor(color)

        if (bold) {
            view.typeface = Typeface.DEFAULT_BOLD
        }

        view.gravity = Gravity.CENTER_VERTICAL

        return view
    }

    private fun shape(
        color: Int,
        radius: Int = 12,
        stroke: Int? = null
    ): GradientDrawable {

        val drawable = GradientDrawable()

        drawable.setColor(color)
        drawable.cornerRadius = dp(radius).toFloat()

        if (stroke != null) {
            drawable.setStroke(dp(2), stroke)
        }

        return drawable
    }

    private fun focusBg(color: Int): StateListDrawable {

        val states = StateListDrawable()

        states.addState(
            intArrayOf(android.R.attr.state_focused),
            shape(0xFF39436B.toInt(), 10, lavender)
        )

        states.addState(
            intArrayOf(android.R.attr.state_pressed),
            shape(accent, 10)
        )

        states.addState(
            intArrayOf(),
            shape(color, 10)
        )

        return states
    }

    private fun button(
        value: String,
        chosen: Boolean = false,
        action: () -> Unit
    ): TextView {

        val view = label(value, 13, Color.WHITE, true)

        view.gravity = Gravity.CENTER
        view.minHeight = dp(42)
        view.setPadding(dp(10), dp(5), dp(10), dp(5))

        view.background = focusBg(
            if (chosen) accent else panel
        )

        view.isFocusable = true
        view.isClickable = true

        view.setOnClickListener {
            action()
        }

        return view
    }

    private fun row(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun col(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

    private fun addButton(
        parent: LinearLayout,
        view: View
    ) {
        parent.addView(
            view,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(6)
            }
        )
    }

    private fun immersive() {

        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun render() {

        screens.forEach { screen ->
            screen.video?.player = null
            screen.video = null
            screen.border = null
            screen.title = null
            screen.state = null
            screen.audio = null
        }

        val root = col()

        root.setBackgroundColor(bg)
        root.setPadding(dp(10), dp(8), dp(10), dp(8))

        val bar = row()

        val back = button("‹ Çık") {
            finish()
        }

        bar.addView(back)

        val heading = label(
            "Çoklu ekran",
            18,
            Color.WHITE,
            true
        )

        heading.setPadding(dp(10), 0, dp(8), 0)
        heading.maxLines = 1

        heading.ellipsize =
            android.text.TextUtils.TruncateAt.END

        bar.addView(
            heading,
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        addButton(
            bar,
            button("2 ekran", count == 2) {
                changeCount(2)
            }
        )

        addButton(
            bar,
            button("4 ekran", count == 4) {
                changeCount(4)
            }
        )

        root.addView(
            bar,
            LinearLayout.LayoutParams(-1, -2)
        )

        val hint = label(
            "Yalnızca seçili ekranın sesi açık. Abonelik ve cihaz bağlantı sınırları geçerlidir.",
            11,
            muted
        )

        hint.setPadding(dp(2), dp(5), dp(2), dp(7))
        root.addView(hint)

        val area = col()

        val rowCount = if (count == 4) 2 else 1

        for (r in 0 until rowCount) {

            val strip = row()

            for (c in 0..1) {

                val index = r * 2 + c

                strip.addView(
                    buildTile(index),
                    LinearLayout.LayoutParams(
                        0, -1, 1f
                    ).apply {
                        marginEnd =
                            if (c == 0) dp(6) else 0
                    }
                )
            }

            area.addView(
                strip,
                LinearLayout.LayoutParams(
                    -1, 0, 1f
                ).apply {
                    bottomMargin =
                        if (r < rowCount - 1) dp(6) else 0
                }
            )
        }

        root.addView(
            area,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        setContentView(root)

        updateAudio()
        immersive()
    }

    private fun buildTile(index: Int): LinearLayout {

        val screen = screens[index]
        val tile = col()

        tile.setPadding(dp(3), dp(3), dp(3), dp(3))

        tile.background = shape(
            if (index == active) accent else panel,
            12
        )

        screen.border = tile

        val image = FrameLayout(this)

        image.setBackgroundColor(Color.BLACK)

        val view = PlayerView(this)

        view.useController = false

        view.setShowBuffering(
            PlayerView.SHOW_BUFFERING_WHEN_PLAYING
        )

        view.player = screen.player
        view.isFocusable = false

        image.addView(
            view,
            FrameLayout.LayoutParams(-1, -1)
        )

        screen.video = view

        val badge = label(
            screen.message,
            11,
            Color.WHITE,
            true
        )

        badge.setPadding(
            dp(8), dp(5), dp(8), dp(5)
        )

        badge.background = shape(
            0xC9222B40.toInt(),
            8
        )

        image.addView(
            badge,
            FrameLayout.LayoutParams(
                -2,
                -2,
                Gravity.TOP or Gravity.START
            ).apply {
                setMargins(dp(6), dp(6), dp(6), dp(6))
            }
        )

        screen.state = badge

        val touch = View(this)

        touch.isClickable = true

        touch.contentDescription =
            "Ekran ${index + 1} sesini seç"

        touch.setOnClickListener {
            selectAudio(index)
        }

        image.addView(
            touch,
            FrameLayout.LayoutParams(-1, -1)
        )

        tile.addView(
            image,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        val bottom = row()

        val name = label(
            screen.media?.title
                ?: "Ekran ${index + 1} • boş",
            12,
            Color.WHITE,
            true
        )

        name.maxLines = 1

        name.ellipsize =
            android.text.TextUtils.TruncateAt.END

        name.setPadding(dp(5), 0, dp(3), 0)

        screen.title = name

        bottom.addView(
            name,
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        val sound = button(
            if (index == active) "Ses açık" else "Ses",
            index == active
        ) {
            selectAudio(index)
        }

        screen.audio = sound

        addButton(bottom, sound)

        addButton(
            bottom,
            button("Kanal") {
                chooseChannel(index)
            }
        )

        addButton(
            bottom,
            button("↻") {
                startScreen(index, true)
            }
        )

        tile.addView(bottom)

        return tile
    }

    private fun selectAudio(index: Int) {

        if (index !in 0 until count) return

        active = index

        updateAudio()
    }

    private fun updateAudio() {

        for (index in screens.indices) {

            val screen = screens[index]

            screen.player?.volume =
                if (index == active && index < count) {
                    1f
                } else {
                    0f
                }

            screen.border?.background = shape(
                if (index == active) accent else panel,
                12
            )

            screen.audio?.text =
                if (index == active) "Ses açık" else "Ses"

            screen.audio?.background = focusBg(
                if (index == active) accent else panel
            )
        }
    }

    private fun changeCount(newCount: Int) {

        if (newCount == count) return

        if (newCount == 4) {

            AlertDialog.Builder(this)
                .setTitle("4 ekran açılsın mı?")
                .setMessage(
                    "Dört eşzamanlı yayın daha fazla bağlantı ve cihaz kaynağı kullanır. Sağlayıcının izin verdiği bağlantı sayısını aşma."
                )
                .setNegativeButton("İptal", null)
                .setPositiveButton("4 ekran aç") { _, _ ->
                    applyCount(4)
                }
                .show()

        } else {
            applyCount(2)
        }
    }

    private fun applyCount(newCount: Int) {

        if (newCount < count) {

            for (index in newCount until count) {
                releaseScreen(index)
            }
        }

        val oldCount = count

        count = newCount

        if (active >= count) {
            active = 0
        }

        if (count > oldCount) {

            val used = screens.take(oldCount)
                .mapNotNull { it.media?.id }
                .toMutableSet()

            for (i in oldCount until count) {

                if (
                    screens[i].media == null ||
                    screens[i].media?.id?.let {
                        it in used
                    } == true
                ) {

                    screens[i].media = channels.firstOrNull {
                        it.id !in used
                    }
                }

                screens[i].media?.id?.let {
                    used.add(it)
                }
            }
        }

        render()

        if (started) {

            for (index in 0 until count) {
                startScreen(index)
            }
        }
    }

    private fun updateState(
        index: Int,
        value: String,
        success: Boolean = false
    ) {

        val screen = screens[index]

        screen.message = value
        screen.state?.text = value

        screen.state?.setTextColor(
            if (success) green else Color.WHITE
        )
    }

    private fun startScreen(
        index: Int,
        force: Boolean = false
    ) {

        if (index !in 0 until count || !started) {
            return
        }

        val screen = screens[index]

        val media = screen.media ?: run {
            updateState(index, "Kanal seç")
            return
        }

        if (!force && screen.player != null) {
            screen.player?.play()
            return
        }

        releaseScreen(index)

        try {

            val buffer = NeoBuffer.FAST

            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    buffer.minMs,
                    buffer.maxMs,
                    buffer.startMs,
                    buffer.rebufferMs
                )
                .build()

            val exo = ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .build()

            screen.player = exo
            screen.video?.player = exo

            exo.volume =
                if (index == active) 1f else 0f

            exo.addListener(object : Player.Listener {

                override fun onPlaybackStateChanged(
                    state: Int
                ) {

                    if (screen.player !== exo) return

                    val text = when (state) {

                        Player.STATE_BUFFERING ->
                            "Bağlanıyor…"

                        Player.STATE_READY ->
                            "● CANLI"

                        Player.STATE_ENDED ->
                            "Yayın sona erdi"

                        else -> "Hazır"
                    }

                    updateState(
                        index,
                        text,
                        state == Player.STATE_READY
                    )
                }

                override fun onPlayerError(
                    error: PlaybackException
                ) {

                    if (screen.player !== exo) return

                    updateState(
                        index,
                        "Açılamadı • bağlantı / cihaz sınırı olabilir"
                    )
                }
            })

            val item = MediaItem.Builder()
                .setMediaId(media.id)
                .setUri(media.url)

            if (
                media.hls ||
                media.url.toHttpUrlOrNull()
                    ?.encodedPath
                    ?.endsWith(".m3u8", true) == true
            ) {
                item.setMimeType(
                    MimeTypes.APPLICATION_M3U8
                )
            }

            updateState(index, "Bağlanıyor…")

            exo.setMediaItem(item.build())

            exo.prepare()
            exo.play()

        } catch (_: Exception) {

            releaseScreen(index)

            updateState(
                index,
                "Oynatıcı başlatılamadı"
            )
        }
    }

    override fun dispatchKeyEvent(
        event: KeyEvent
    ): Boolean {

        if (
            picker?.isShowing != true &&
            event.keyCode in listOf(
                KeyEvent.KEYCODE_CHANNEL_UP,
                KeyEvent.KEYCODE_CHANNEL_DOWN
            )
        ) {

            if (
                event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0
            ) {

                val used = screens.take(count)
                    .mapIndexedNotNull { i, screen ->

                        if (i != active) {
                            screen.media?.id
                        } else {
                            null
                        }

                    }.toSet()

                val available = channels.filter {
                    it.id !in used
                }

                if (available.size > 1) {

                    val current = available.indexOfFirst {
                        it.id == screens[active].media?.id
                    }

                    val step =
                        if (
                            event.keyCode ==
                            KeyEvent.KEYCODE_CHANNEL_UP
                        ) {
                            1
                        } else {
                            -1
                        }

                    val next =
                        if (current >= 0) {

                            (
                                current + step +
                                available.size
                            ) % available.size

                        } else if (step > 0) {

                            0

                        } else {

                            available.lastIndex
                        }

                    val selected = available[next]

                    screens[active].media = selected

                    screens[active].title?.text =
                        selected.title

                    startScreen(active, true)
                }
            }

            return true
        }

        return super.dispatchKeyEvent(event)
    }

    private fun chooseChannel(index: Int) {

        if (picker?.isShowing == true) return

        val used = screens.take(count)
            .mapIndexedNotNull { i, screen ->

                if (i != index) {
                    screen.media?.id
                } else {
                    null
                }

            }.toSet()

        val available = channels.filter {
            it.id !in used
        }

        val content = col()

        content.setPadding(
            dp(16), dp(8), dp(16), dp(8)
        )

        val search = EditText(this)

        search.setSingleLine(true)
        search.hint = "Kanal ara"

        search.setTextColor(Color.WHITE)
        search.setHintTextColor(muted)

        search.background = shape(panel)

        search.setPadding(
            dp(12), dp(8), dp(12), dp(8)
        )

        content.addView(
            search,
            LinearLayout.LayoutParams(-1, dp(46))
        )

        val list = ListView(this)

        list.setSelector(
            shape(0x554F4C9A.toInt(), 8, lavender)
        )

        var filtered = available

        val adapter = object : BaseAdapter() {

            override fun getCount(): Int =
                filtered.size

            override fun getItem(position: Int): Media =
                filtered[position]

            override fun getItemId(position: Int): Long =
                position.toLong()

            override fun getView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {

                val channel = getItem(position)

                val item =
                    (convertView as? TextView)
                        ?: label("", 15, Color.WHITE, true)

                item.text =
                    channel.title + "\n" + channel.category

                item.setPadding(
                    dp(12), dp(10), dp(12), dp(10)
                )

                item.background = shape(panel, 8)

                return item
            }
        }

        list.adapter = adapter

        val listHeight =
            (resources.displayMetrics.heightPixels * 0.44f)
                .toInt()

        content.addView(
            list,
            LinearLayout.LayoutParams(-1, listHeight)
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle("Ekran ${index + 1} • kanal seç")
            .setView(content)
            .setNegativeButton("Kapat", null)
            .create()

        picker = dialog

        search.addTextChangedListener(
            object : TextWatcher {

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

                    val term = s.toString().trim()

                    filtered = available.filter {

                        it.title.contains(term, true) ||
                        it.category.contains(term, true)
                    }

                    adapter.notifyDataSetChanged()
                }

                override fun afterTextChanged(
                    s: Editable?
                ) {}
            }
        )

        list.setOnItemClickListener { _, _, position, _ ->

            val selected =
                filtered.getOrNull(position)
                    ?: return@setOnItemClickListener

            dialog.dismiss()

            val screen = screens[index]

            screen.media = selected
            screen.title?.text = selected.title

            selectAudio(index)

            startScreen(index, true)
        }

        dialog.setOnDismissListener {
            picker = null
            immersive()
        }

        dialog.show()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams
                .SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )

        list.requestFocus()
    }

    private fun releaseScreen(index: Int) {

        val screen = screens[index]

        screen.video?.player = null

        val old = screen.player

        screen.player = null

        old?.release()
    }

    override fun onStart() {

        super.onStart()

        if (isFinishing) return

        started = true

        for (index in 0 until count) {
            startScreen(index)
        }
    }

    override fun onStop() {

        started = false

        screens.indices.forEach {
            releaseScreen(it)
        }

        super.onStop()
    }

    override fun onConfigurationChanged(
        newConfig: Configuration
    ) {

        super.onConfigurationChanged(newConfig)

        if (channels.isNotEmpty()) {
            render()
        }
    }

    override fun onDestroy() {

        picker?.dismiss()

        screens.indices.forEach {
            releaseScreen(it)
        }

        super.onDestroy()
    }
}
