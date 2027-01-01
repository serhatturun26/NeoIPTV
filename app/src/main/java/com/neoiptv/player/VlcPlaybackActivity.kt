package com.neoiptv.player

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media as VlcMedia
import org.videolan.libvlc.MediaPlayer as VlcPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.UUID

// Private same-process handoff. Provider URLs and account credentials never
// travel in Intent extras, saved instance state, logs, or external storage.
internal object VlcPlaybackSession {
    const val EXTRA_TOKEN = "neo_vlc_token"
    data class Request(
        val profileId: String,
        val generation: Long,
        val media: Media,
        val initialPosition: Long,
        val playlist: List<Media>,
        val positions: Map<String, Long>,
        val favorites: Set<String>,
        val forceSoftware: Boolean = false,
        val token: String = UUID.randomUUID().toString()
    )
    data class Record(val media: Media, val position: Long, val duration: Long,
                      val completed: Boolean, val updated: Long)
    data class Result(val request: Request, val media: Media, val position: Long,
                      val records: List<Record>, val favorites: Map<String, Boolean>,
                      val returnToExo: Boolean)
    private var active: Request? = null
    private var result: Result? = null

    fun begin(request: Request) { active = request; result = null }
    fun request(token: String?): Request? = active?.takeIf { it.token == token }
    fun complete(value: Result) {
        if (active?.token == value.request.token) { result = value; active = null }
    }
    fun consume(token: String): Result? {
        val value = result?.takeIf { it.request.token == token }
        if (value != null) result = null
        if (active?.token == token) active = null
        return value
    }
}

/**
 * Independent playback engine for devices whose Android MediaCodec driver
 * cannot decode a stream. Uses unmodified VideoLAN LibVLC native libraries.
 * No protected-source fetching, transcoding service, or extra IPTV provider.
 */
class VlcPlaybackActivity : AppCompatActivity() {
    private val settings by lazy { NeoSettings(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var request: VlcPlaybackSession.Request? = null
    private lateinit var current: Media
    private var playlist: List<Media> = emptyList()
    private val records = linkedMapOf<String, VlcPlaybackSession.Record>()
    private val changedFavorites = linkedMapOf<String, Boolean>()
    private var lib: LibVLC? = null
    private var player: VlcPlayer? = null
    private lateinit var videoHost: FrameLayout
    private var video: VLCVideoLayout? = null
    private var startGeneration = 0L
    private var pendingLayout: View.OnLayoutChangeListener? = null
    private var layoutTimeout: Runnable? = null
    private var outputTexture = true
    private var outputFallbackUsed = false
    private var voutCount = 0
    private var videoCheckAt = 0L
    private var checkedVideoTrack = false
    private var videoWarning = false
    private lateinit var touchLayer: View
    private lateinit var top: LinearLayout
    private lateinit var bottom: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var modeLabel: TextView
    private lateinit var favorite: TextView
    private lateinit var playButton: TextView
    private lateinit var timeLabel: TextView
    private lateinit var seek: SeekBar
    private var nextButton: TextView? = null
    private var activeDialog: AlertDialog? = null
    private var isTv = false
    private var started = false
    private var completed = false
    private var failed = false
    private var exiting = false
    private var foreground = false
    private var hidden = false
    private var dragging = false
    private var seekPending = 0L
    private var seekDeadline = 0L
    private var resumeAt = 0L
    private var lastKnownPosition = 0L
    private var lastKnownDuration = 0L
    private var shouldPlay = true
    private var pauseOnPlaying = false
    private var pendingHardware = false
    private var aspectWide = false
    private var consumedKey = -1

    private val hideTask = Runnable { hideControls() }
    private val tick = object : Runnable {
        override fun run() {
            if (!foreground || exiting) return
            val p = player
            if (p != null) {
                if (started && !completed && !failed) {
                    val t = runCatching { p.getTime() }.getOrDefault(-1L)
                    val d = runCatching { p.getLength() }.getOrDefault(-1L)
                    if (seekPending <= 0L && t >= 0L) lastKnownPosition = t
                    if (d > 0L) lastKnownDuration = d
                    applyPendingSeek(p)
                }
                updateProgress()
                if (started && !completed && !failed) checkVideoOutput(p)
            }
            handler.postDelayed(this, 750L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val value = VlcPlaybackSession.request(intent.getStringExtra(VlcPlaybackSession.EXTRA_TOKEN))
        if (value == null) { finish(); return }
        request = value
        current = value.media
        playlist = value.playlist
        resumeAt = value.initialPosition.coerceAtLeast(0L)
        lastKnownPosition = resumeAt
        pendingHardware = !value.forceSoftware && settings.vlcHardware
        outputTexture = settings.vlcOutput != NeoVlcOutput.SURFACE
        val manager = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        isTv = manager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        makeUi()
        immersive()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Int, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = value; textSize = size.toFloat(); setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun shape(color: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(12).toFloat()
        stroke?.let { setStroke(dp(2), it) }
    }
    private fun selector(primary: Boolean = false) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(settings.theme.accent, Color.WHITE))
        addState(intArrayOf(android.R.attr.state_pressed), shape(settings.theme.accent, settings.theme.highlight))
        addState(intArrayOf(), shape(if (primary) settings.theme.accent else 0xE5222B40.toInt()))
    }
    private fun button(text: String, description: String, primary: Boolean = false, action: () -> Unit) =
        label(text, if (isTv) 16 else 13, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; minHeight = dp(if (isTv) 48 else 42); minWidth = dp(44)
            setPadding(dp(7), dp(5), dp(7), dp(5))
            background = selector(primary); isFocusable = true; isClickable = true
            contentDescription = description
            setOnClickListener { showControls(false); action() }
            setOnFocusChangeListener { _, focused -> if (focused) scheduleHide() }
        }
    private fun item(parent: LinearLayout, v: View, weight: Float = 1f, last: Boolean = false) {
        parent.addView(v, LinearLayout.LayoutParams(0, -2, weight).apply { if (!last) marginEnd = dp(6) })
    }

    private fun View.defaultFocusHighlightEnabledCompat() {
        if (android.os.Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false)
    }

    private fun fade(topSide: Boolean) = GradientDrawable(
        if (topSide) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(0xF0121727.toInt(), 0xC0121727.toInt(), Color.TRANSPARENT)
    )

    private fun makeUi() {
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoHost = FrameLayout(this).apply {
            isFocusable = false
            setBackgroundColor(Color.BLACK)
        }
        frame.addView(videoHost, FrameLayout.LayoutParams(-1, -1))
        touchLayer = View(this).apply {
            isFocusable = true; isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
            defaultFocusHighlightEnabledCompat()
            contentDescription = "Oynatıcı kontrolleri"
            setOnClickListener { if (hidden) showControls() else hideControls() }
        }
        frame.addView(touchLayer, FrameLayout.LayoutParams(-1, -1))
        top = col().apply {
            background = fade(true)
            val m = dp(if (isTv) 23 else 12)
            setPadding(m, dp(15), m, dp(30))
        }
        val header = row()
        header.addView(button("‹", "Listeye dön") { finishPlayback(false) })
        val titles = col().apply { setPadding(dp(10), 0, dp(8), 0) }
        modeLabel = label("", 12, settings.theme.highlight, true).apply { maxLines = 1 }
        title = label("", if (isTv) 23 else 18, Color.WHITE, true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titles.addView(modeLabel); titles.addView(title)
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        favorite = button("☆", "Favoriler") { toggleFavorite() }
        header.addView(favorite)
        top.addView(header)
        status = label("Bağlanıyor…", 12, Color.WHITE, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6)); background = shape(0xDD2B354B.toInt())
            maxLines = 2
        }
        top.addView(status, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(7) })
        frame.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        bottom = col().apply {
            background = fade(false)
            val m = dp(if (isTv) 23 else 12)
            setPadding(m, dp(28), m, dp(14))
        }
        timeLabel = label("", 12, 0xFFCFD7E5.toInt()).apply { gravity = Gravity.END }
        seek = SeekBar(this).apply {
            max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(settings.theme.highlight)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {
                    dragging = true; handler.removeCallbacks(hideTask)
                }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false; seekFraction(bar.progress); scheduleHide()
                }
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (!dragging) seekFraction(progress)
                    else timeLabel.text = formatTime((lastKnownDuration * progress / 1000L).coerceAtLeast(0L)) +
                        " / " + formatTime(lastKnownDuration)
                }
            })
        }
        if (current.kind != Kind.LIVE) {
            bottom.addView(timeLabel); bottom.addView(seek)
        }
        val transport = row()
        if (current.kind == Kind.LIVE) {
            item(transport, button("‹", "Önceki kanal") { changeItem(-1) })
            playButton = button("Kanallar", "Kanal listesini aç", true) { channelDialog() }
            item(transport, playButton, 2f)
            item(transport, button("›", "Sonraki kanal") { changeItem(1) })
            item(transport, button("Yenile", "Yayını yenile") { restartCurrent() }, last = true)
        } else {
            item(transport, button("−10 sn", "On saniye geri") { seekRelative(-10000L) })
            playButton = button("Ⅱ", "Oynat veya duraklat", true) { togglePause() }
            item(transport, playButton, 1.4f)
            item(transport, button("+10 sn", "On saniye ileri") { seekRelative(10000L) }, last = current.kind != Kind.EPISODE)
            if (current.kind == Kind.EPISODE) {
                nextButton = button("Sonraki ▶", "Sonraki bölüm") { changeItem(1) }
                item(transport, nextButton!!, last = true)
            }
        }
        bottom.addView(transport)
        val actions = row()
        item(actions, button("Ses", "Ses parçası") { tracks(false) })
        item(actions, button("Altyazı", "Altyazı parçası") { tracks(true) })
        if (current.kind != Kind.LIVE) item(actions, button("Yenile", "Yayını yenile") { restartCurrent() })
        item(actions, button("Motor", "Oynatma motoru ve decoder") { motorDialog() })
        item(actions, button("Görüntü", "Görüntü çıkışı ve oranı") { videoDialog() }, last = true)
        bottom.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        frame.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(frame)
        refreshLabels()
        showControls()
    }

    private fun refreshLabels() {
        title.text = current.title
        modeLabel.text = "LibVLC · " + (if (pendingHardware) "Donanım" else "Yazılım") +
            " · " + outputLabel()
        favorite.text = if (changedFavorites[current.id] ?: (request?.favorites?.contains(current.id) == true)) "★" else "☆"
        nextButton?.isEnabled = nextIndex(1) != null
    }

    private fun immersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun showControls(focus: Boolean = true) {
        if (!::top.isInitialized || exiting) return
        hidden = false
        top.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE
        if (isTv) touchLayer.isFocusable = false
        if (isTv && focus) playButton.requestFocus()
        scheduleHide()
    }
    private fun hideControls() {
        if (!::top.isInitialized || failed || !started || completed || videoWarning || activeDialog?.isShowing == true) return
        if (current.kind != Kind.LIVE && player?.isPlaying != true) return
        hidden = true
        top.visibility = View.GONE; bottom.visibility = View.GONE
        touchLayer.isFocusable = true
        if (isTv) touchLayer.requestFocus()
    }
    private fun scheduleHide() {
        handler.removeCallbacks(hideTask)
        if (foreground && !hidden && started && !failed && !completed && !videoWarning && !dragging &&
            activeDialog?.isShowing != true && settings.controlSeconds > 0 &&
            player?.isPlaying == true) handler.postDelayed(hideTask, settings.controlSeconds * 1000L)
    }

    private fun startEngine(position: Long, play: Boolean = true) {
        releaseEngine()
        if (!foreground || exiting) return
        failed = false; started = false; completed = false; dragging = false
        lastKnownPosition = if (current.kind == Kind.LIVE) 0L else position.coerceAtLeast(0L)
        lastKnownDuration = 0L
        voutCount = 0; videoCheckAt = 0L; checkedVideoTrack = false; videoWarning = false
        seekPending = lastKnownPosition
        seekDeadline = SystemClock.elapsedRealtime() + 15000L
        pauseOnPlaying = !play
        shouldPlay = play
        refreshLabels()
        status.text = "LibVLC bağlanıyor…"
        showControls(false)
        // Accept only the HTTP(S) stream selected in the active account.
        if (current.url.toHttpUrlOrNull() == null) { fail("Bu yayın adresi desteklenmiyor."); return }
        // Build a fresh surface hierarchy for each start. VLCVideoLayout contains
        // one-use ViewStubs; never reuse a hierarchy across output modes.
        val generation = startGeneration
        val layout = VLCVideoLayout(this).apply { isFocusable = false }
        video = layout
        videoHost.addView(layout, FrameLayout.LayoutParams(-1, -1))
        status.text = "${outputLabel()} hazırlanıyor…"
        val begin = Runnable {
            if (generation != startGeneration || video !== layout || player != null ||
                !foreground || exiting || failed || !layout.isAttachedToWindow ||
                layout.width <= 0 || layout.height <= 0) return@Runnable
            clearLayoutWait()
            openEngine(layout)
        }
        pendingLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (layout.width > 0 && layout.height > 0) layout.post(begin)
        }
        pendingLayout?.let(layout::addOnLayoutChangeListener)
        val timeout = Runnable {
            if (generation == startGeneration && video === layout && player == null && !exiting) {
                clearLayoutWait()
                fail("Görüntü yüzeyi hazırlanamadı • Görüntü veya Yenile")
            }
        }
        layoutTimeout = timeout
        handler.postDelayed(timeout, 5000L)
        // onStart may run before the first layout pass; the listener handles it.
        layout.post(begin)
    }

    private fun clearLayoutWait() {
        pendingLayout?.let { video?.removeOnLayoutChangeListener(it) }
        pendingLayout = null
        layoutTimeout?.let(handler::removeCallbacks)
        layoutTimeout = null
    }

    private fun openEngine(layout: VLCVideoLayout) {
        try {
            val core = LibVLC(this, arrayListOf("--quiet", "--network-caching=${settings.buffer.startMs}"))
            lib = core
            val p = VlcPlayer(core)
            player = p
            // Last argument is useTextureView, not hardware decoding.
            p.attachViews(layout, null, false, outputTexture)
            aspectWide = false
            val source = VlcMedia(core, Uri.parse(current.url))
            try {
                // false/false disables MediaCodec: LibVLC's own software modules.
                source.setHWDecoderEnabled(pendingHardware, false)
                p.setMedia(source)
            } finally { source.release() }
            p.setEventListener { event ->
                runOnUiThread {
                    if (player !== p || exiting || !foreground) return@runOnUiThread
                    when (event.type) {
                        VlcPlayer.Event.Opening -> status.text = "Bağlanıyor…"
                        VlcPlayer.Event.Buffering -> if (!started && !failed) status.text = "LibVLC hazırlanıyor…"
                        VlcPlayer.Event.Playing -> {
                            val firstStart = !started
                            started = true; failed = false; completed = false
                            status.text = if (current.kind == Kind.LIVE) "● CANLI" else "Oynatılıyor"
                            if (firstStart && voutCount <= 0) videoCheckAt = SystemClock.elapsedRealtime() + 9000L
                            seekDeadline = SystemClock.elapsedRealtime() + 15000L
                            applyPendingSeek(p)
                            if (pauseOnPlaying) {
                                pauseOnPlaying = false; p.pause()
                            }
                            updateProgress(); scheduleHide()
                        }
                        VlcPlayer.Event.Vout -> {
                            voutCount = event.getVoutCount().coerceAtLeast(0)
                            if (voutCount > 0) {
                                videoCheckAt = 0L
                                if (videoWarning) {
                                    videoWarning = false
                                    status.text = if (current.kind == Kind.LIVE) "● CANLI" else "Oynatılıyor"
                                    scheduleHide()
                                }
                            } else if (started && !completed && !failed && !videoWarning) {
                                videoCheckAt = SystemClock.elapsedRealtime() + 9000L
                            }
                        }
                        VlcPlayer.Event.Paused -> {
                            status.text = "Duraklatıldı"; showControls(false); updateProgress()
                        }
                        VlcPlayer.Event.EncounteredError -> fail("LibVLC yayını açamadı. Motor veya Yenile.")
                        VlcPlayer.Event.EndReached -> {
                            if (current.kind != Kind.LIVE) {
                                completed = started; snapshot()
                                status.text = if (current.kind == Kind.EPISODE) "Bölüm tamamlandı" else "Yayın sona erdi"
                            } else status.text = "Canlı yayın sona erdi • Yenile"
                            showControls(); updateProgress()
                        }
                        else -> Unit
                    }
                }
            }
            p.play()
        } catch (_: Exception) {
            releaseEngine(); fail("LibVLC başlatılamadı. ExoPlayer'a dönebilirsin.")
        } catch (_: LinkageError) {
            releaseEngine(); fail("Bu cihazın işlemci mimarisinde LibVLC açılamadı.")
        }
    }

    private fun outputLabel() = if (outputTexture) "TextureView" else "SurfaceView"

    // A created video output is not proof of visible frames. This watchdog can
    // detect a missing output; the manual output menu also covers black frames
    // when VLC has already created a video output.
    private fun checkVideoOutput(p: VlcPlayer) {
        if (player !== p || videoCheckAt <= 0L || voutCount > 0 || !p.isPlaying ||
            activeDialog?.isShowing == true || SystemClock.elapsedRealtime() < videoCheckAt) return
        val tracks = runCatching { p.getVideoTracks().orEmpty().filter { it.id >= 0 } }
            .getOrDefault(emptyList())
        if (tracks.isEmpty()) {
            videoCheckAt = 0L
            // Audio-only streams are legitimate. Do not reconnect them.
            return
        }
        if (!checkedVideoTrack) {
            checkedVideoTrack = true
            if (runCatching { p.getVideoTrack() }.getOrDefault(-1) < 0) {
                runCatching { p.setVideoTrack(tracks.first().id) }
                videoCheckAt = SystemClock.elapsedRealtime() + 5000L
                return
            }
        }
        videoCheckAt = 0L
        if (settings.vlcOutput == NeoVlcOutput.AUTO && !outputFallbackUsed) {
            outputFallbackUsed = true
            snapshot()
            val position = if (current.kind == Kind.LIVE) 0L else lastKnownPosition
            outputTexture = !outputTexture
            toast("Görüntü çıkışı değiştiriliyor: ${outputLabel()}")
            startEngine(position)
        } else {
            videoWarning = true
            status.text = "Ses var, görüntü çıkışı yok • Görüntü menüsünü dene"
            showControls()
        }
    }

    private fun fail(message: String) {
        failed = true; status.text = message
        handler.removeCallbacks(hideTask); showControls()
    }

    private fun applyPendingSeek(p: VlcPlayer) {
        if (seekPending <= 0L || !started) return
        if (SystemClock.elapsedRealtime() > seekDeadline) {
            seekPending = 0L; return
        }
        if (!p.isSeekable) return
        val duration = p.getLength()
        val target = if (duration > 0) seekPending.coerceAtMost(duration) else seekPending
        seekPending = 0L
        p.setTime(target)
        lastKnownPosition = target
    }

    private fun updateProgress() {
        val p = player
        if (current.kind == Kind.LIVE) return
        val seekable = p?.isSeekable == true && lastKnownDuration > 0L && !failed && !completed
        seek.isEnabled = seekable
        if (!dragging && seekable) {
            seek.progress = (lastKnownPosition.toDouble() / lastKnownDuration * 1000.0).toInt().coerceIn(0, 1000)
        }
        if (!dragging) timeLabel.text = formatTime(lastKnownPosition) +
            if (lastKnownDuration > 0) " / " + formatTime(lastKnownDuration) else ""
        playButton.text = if (p?.isPlaying == true) "Ⅱ" else "▶"
    }
    private fun formatTime(ms: Long): String {
        val sec = ms.coerceAtLeast(0L) / 1000
        return if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec / 60) % 60, sec % 60)
        else "%02d:%02d".format(sec / 60, sec % 60)
    }
    private fun seekFraction(progress: Int) {
        if (lastKnownDuration > 0L) seekTo(lastKnownDuration * progress / 1000L)
    }
    private fun seekRelative(delta: Long) = seekTo(lastKnownPosition + delta)
    private fun seekTo(value: Long) {
        val p = player ?: return
        if (current.kind == Kind.LIVE || !p.isSeekable || failed || completed || lastKnownDuration <= 0L) return
        seekPending = 0L
        val target = value.coerceIn(0L, lastKnownDuration)
        p.setTime(target); lastKnownPosition = target; updateProgress()
    }
    private fun togglePause() {
        val p = player
        if (p == null || failed || completed) {
            startEngine(if (completed) 0L else lastKnownPosition); return
        }
        if (p.isPlaying) { shouldPlay = false; p.pause() }
        else { shouldPlay = true; p.play() }
        updateProgress(); scheduleHide()
    }
    private fun restartCurrent() {
        snapshot()
        startEngine(if (completed) 0L else lastKnownPosition)
    }
    private fun toggleFavorite() {
        val selected = changedFavorites[current.id] ?: (request?.favorites?.contains(current.id) == true)
        changedFavorites[current.id] = !selected
        refreshLabels()
    }

    private fun nextIndex(step: Int): Int? {
        val index = playlist.indexOfFirst { it.id == current.id }
        if (index < 0 || playlist.size < 2) return null
        if (current.kind == Kind.LIVE) return (index + step + playlist.size) % playlist.size
        return (index + step).takeIf { it in playlist.indices }
    }
    private fun changeItem(step: Int) {
        val index = nextIndex(step)
        if (index == null) { toast("Başka içerik bulunamadı."); return }
        selectItem(playlist[index])
    }
    private fun selectItem(media: Media) {
        if (media.id == current.id || media.kind != current.kind) return
        snapshot()
        current = media
        outputFallbackUsed = false
        outputTexture = settings.vlcOutput != NeoVlcOutput.SURFACE
        val old = records[media.id]
        val position = if (media.kind == Kind.LIVE || old?.completed == true) 0L
            else old?.position ?: request?.positions?.get(media.id) ?: 0L
        startEngine(position)
    }

    private fun openDialog(builder: AlertDialog.Builder) {
        activeDialog?.dismiss()
        handler.removeCallbacks(hideTask)
        val dialog = builder.create()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null; scheduleHide() }
        dialog.show()
    }
    private fun channelDialog() {
        if (current.kind != Kind.LIVE || playlist.isEmpty()) return
        openDialog(AlertDialog.Builder(this).setTitle("Kanallar")
            .setSingleChoiceItems(playlist.map { it.title }.toTypedArray(),
                playlist.indexOfFirst { it.id == current.id }) { d, index ->
                d.dismiss(); selectItem(playlist[index])
            }.setNegativeButton("Kapat", null))
    }

    private fun tracks(subtitle: Boolean) {
        val p = player ?: return
        val entries = runCatching {
            (if (subtitle) p.getSpuTracks() else p.getAudioTracks()).orEmpty()
        }.getOrNull() ?: return
        if (entries.isEmpty()) { toast("Seçilebilir parça bulunamadı."); return }
        val selected = if (subtitle) p.getSpuTrack() else p.getAudioTrack()
        openDialog(AlertDialog.Builder(this).setTitle(if (subtitle) "Altyazı" else "Ses")
            .setSingleChoiceItems(entries.map { if (it.id < 0) "Kapalı" else it.name.orEmpty().ifBlank { "Parça ${it.id}" } }.toTypedArray(),
                entries.indexOfFirst { it.id == selected }) { d, index ->
                d.dismiss()
                if (player === p) {
                    if (subtitle) p.setSpuTrack(entries[index].id) else p.setAudioTrack(entries[index].id)
                }
            }.setNegativeButton("Kapat", null))
    }
    private fun motorDialog() {
        openDialog(AlertDialog.Builder(this).setTitle("Oynatma motoru")
            .setItems(arrayOf("LibVLC · Yazılım", "LibVLC · Donanım açık", "ExoPlayer'a dön")) { d, index ->
                d.dismiss()
                when (index) {
                    0, 1 -> {
                        pendingHardware = index == 1
                        settings.vlcHardware = pendingHardware
                        restartCurrent()
                    }
                    else -> finishPlayback(true)
                }
            }.setNegativeButton("İptal", null))
    }
    private fun videoDialog() {
        val selected = settings.vlcOutput
        openDialog(AlertDialog.Builder(this)
            .setTitle("Görüntü • ${outputLabel()}")
            .setItems(arrayOf(
                "Otomatik (TextureView öncelikli)" + (if (selected == NeoVlcOutput.AUTO) " ✓" else ""),
                "TextureView (alternatif görüntü yolu)" + (if (selected == NeoVlcOutput.TEXTURE) " ✓" else ""),
                "SurfaceView (klasik görüntü yolu)" + (if (selected == NeoVlcOutput.SURFACE) " ✓" else ""),
                "Görüntü parçası seç",
                "Görüntü oranı",
                "Görüntü bilgisi",
                "Görüntü yüzeyini yeniden başlat"
            )) { d, index ->
                d.dismiss()
                when (index) {
                    0, 1, 2 -> {
                        settings.vlcOutput = NeoVlcOutput.values()[index]
                        outputTexture = settings.vlcOutput != NeoVlcOutput.SURFACE
                        outputFallbackUsed = false
                        restartCurrent()
                    }
                    3 -> videoTracks()
                    4 -> changeAspect()
                    5 -> videoInfo()
                    6 -> { outputFallbackUsed = false; restartCurrent() }
                }
            }.setNegativeButton("Kapat", null))
    }

    private fun videoTracks() {
        val p = player ?: return toast("Oynatıcı henüz hazır değil.")
        val entries = runCatching { p.getVideoTracks().orEmpty().filter { it.id >= 0 } }
            .getOrDefault(emptyList())
        if (entries.isEmpty()) { toast("Görüntü parçası bulunamadı."); return }
        val currentTrack = runCatching { p.getVideoTrack() }.getOrDefault(-1)
        openDialog(AlertDialog.Builder(this).setTitle("Görüntü parçası")
            .setSingleChoiceItems(entries.map { it.name.orEmpty().ifBlank { "Görüntü ${it.id}" } }.toTypedArray(),
                entries.indexOfFirst { it.id == currentTrack }) { d, index ->
                d.dismiss()
                if (player === p) {
                    checkedVideoTrack = true
                    videoWarning = false
                    videoCheckAt = SystemClock.elapsedRealtime() + 9000L
                    if (!runCatching { p.setVideoTrack(entries[index].id) }.getOrDefault(false))
                        toast("Görüntü parçası seçilemedi.")
                }
            }.setNegativeButton("Kapat", null))
    }

    private fun videoInfo() {
        val p = player
        val trackCount = if (p == null) 0 else runCatching {
            p.getVideoTracks().orEmpty().count { it.id >= 0 }
        }.getOrDefault(0)
        val selected = if (p == null) -1 else runCatching { p.getVideoTrack() }.getOrDefault(-1)
        val message = "Çıkış: ${outputLabel()}\n" +
            "Decoder: ${if (pendingHardware) "Donanım açık" else "Yazılım"}\n" +
            "Görüntü parçası: $trackCount\n" +
            "Seçili parça: ${if (selected >= 0) selected.toString() else "Yok"}\n" +
            "VLC görüntü çıkışı: $voutCount"
        openDialog(AlertDialog.Builder(this).setTitle("Görüntü bilgisi")
            .setMessage(message).setPositiveButton("Kapat", null))
    }

    private fun changeAspect() {
        val p = player ?: return
        aspectWide = !aspectWide
        p.setAspectRatio(if (aspectWide) "16:9" else null)
        p.setScale(0f)
        toast(if (aspectWide) "16:9" else "Orijinal oran")
    }

    private fun snapshot() {
        if (!started) return
        val p = player
        if (!completed && !failed && p != null && seekPending <= 0L) {
            val t = runCatching { p.getTime() }.getOrDefault(-1L)
            if (t >= 0L) lastKnownPosition = t
        }
        if (p != null) {
            val d = runCatching { p.getLength() }.getOrDefault(-1L)
            if (d > 0L) lastKnownDuration = d
        }
        records.remove(current.id)
        records[current.id] = VlcPlaybackSession.Record(current,
            if (completed || current.kind == Kind.LIVE) 0L else lastKnownPosition,
            lastKnownDuration, completed, System.currentTimeMillis())
        val limit = if (current.kind == Kind.LIVE) 30 else 80
        while (records.size > limit) records.remove(records.keys.first())
    }

    private fun releaseEngine() {
        startGeneration++
        clearLayoutWait()
        videoCheckAt = 0L
        val old = player
        player = null
        if (old != null) {
            runCatching { old.setEventListener(null) }
            runCatching { old.stop() }
            runCatching { old.detachViews() }
            runCatching { old.release() }
        }
        val core = lib; lib = null
        if (core != null) runCatching { core.release() }
        // The native player must detach before removing its window.
        video?.let { if (::videoHost.isInitialized) videoHost.removeView(it) }
        video = null
    }
    private fun finishPlayback(returnToExo: Boolean) {
        if (exiting) return
        val session = request ?: run { finish(); return }
        snapshot()
        exiting = true
        // Release native playback before the previous Activity can open ExoPlayer.
        releaseEngine()
        VlcPlaybackSession.complete(VlcPlaybackSession.Result(session, current,
            if (completed || current.kind == Kind.LIVE) 0L else lastKnownPosition,
            records.values.toList(), changedFavorites.toMap(), returnToExo))
        setResult(RESULT_OK); finish()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onStart() {
        super.onStart()
        if (request == null || exiting) return
        foreground = true
        immersive()
        if (player == null && !completed) startEngine(resumeAt, shouldPlay)
        handler.removeCallbacks(tick); handler.post(tick)
    }
    override fun onStop() {
        foreground = false
        handler.removeCallbacks(tick); handler.removeCallbacks(hideTask)
        if (!exiting && request != null) {
            snapshot()
            resumeAt = lastKnownPosition
            shouldPlay = player?.isPlaying == true || (!started && !failed)
        }
        releaseEngine()
        super.onStop()
    }
    override fun onDestroy() {
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss(); activeDialog = null
        handler.removeCallbacksAndMessages(null)
        releaseEngine()
        super.onDestroy()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (hidden) showControls() else finishPlayback(false)
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::current.isInitialized) return super.dispatchKeyEvent(event)
        val key = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && consumedKey == key) { consumedKey = -1; return true }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && activeDialog?.isShowing != true) {
            when {
                key == KeyEvent.KEYCODE_CHANNEL_UP && current.kind == Kind.LIVE -> changeItem(1)
                key == KeyEvent.KEYCODE_CHANNEL_DOWN && current.kind == Kind.LIVE -> changeItem(-1)
                key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && current.kind != Kind.LIVE -> togglePause()
                key == KeyEvent.KEYCODE_MEDIA_NEXT && current.kind != Kind.MOVIE -> changeItem(1)
                key == KeyEvent.KEYCODE_MEDIA_PREVIOUS && current.kind != Kind.MOVIE -> changeItem(-1)
                hidden && key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN) -> showControls()
                else -> return super.dispatchKeyEvent(event)
            }
            consumedKey = key
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
