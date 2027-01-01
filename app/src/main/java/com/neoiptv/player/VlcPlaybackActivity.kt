package com.neoiptv.player

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.EditText
import android.widget.ListView
import android.widget.BaseAdapter
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.AdapterView
import android.text.Editable
import android.text.TextWatcher
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        val profile: Source,
        val generation: Long,
        val media: Media,
        val initialPosition: Long,
        val playlist: List<Media>,
        val allChannels: List<Media>,
        val positions: Map<String, Long>,
        val favorites: Set<String>,
        val recentChannelIds: List<String>,
        val token: String = UUID.randomUUID().toString()
    )
    data class Record(val media: Media, val position: Long, val duration: Long,
                      val completed: Boolean, val updated: Long)
    data class Result(val request: Request, val media: Media,
                      val records: List<Record>, val favorites: Map<String, Boolean>,
                      val favoriteMedia: List<Media>)
    private var active: Request? = null
    private var result: Result? = null

    fun begin(request: Request) { active = request; result = null }
    fun hasSession(token: String): Boolean = active?.token == token || result?.request?.token == token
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
 * NEO IPTV's only playback activity. Uses unmodified VideoLAN LibVLC
 * native libraries and only the selected account's authorized stream URLs.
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
    private lateinit var playerRoot: FrameLayout
    private lateinit var top: LinearLayout
    private lateinit var bottom: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var contentDetail: TextView
    private lateinit var artworkView: ImageView
    private var artworkKey: String? = null
    private var artworkJob: Job? = null
    private lateinit var favorite: TextView
    private lateinit var playButton: TextView
    private lateinit var timeLabel: TextView
    private lateinit var elapsedLabel: TextView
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
    private var resumed = false
    private var retryCount = 0
    private var retryTask: Runnable? = null
    private var bufferingAt = 0L
    private var stableSince = 0L
    private var lastChannelId: String? = null
    private var numberEntry = ""
    private val numberTask = Runnable { commitChannelNumber() }
    private var nextDialog: AlertDialog? = null
    private var nextTask: Runnable? = null
    private val catalog by lazy { Catalog() }
    private var epgJob: Job? = null
    private val epgMutex = Mutex()
    private val playerEpgCache = linkedMapOf<String, Pair<Long, List<EpgProgram>>>()
    private var episodeJob: Job? = null
    private var episodeLookupDone = false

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
                if (player === p) monitorConnection(p)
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
        pendingHardware = settings.vlcHardware
        lastChannelId = value.recentChannelIds.firstOrNull { it != current.id }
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

    private fun shape(color: Int, stroke: Int? = null, radius: Int = 12) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(2), it) }
    }

    // Small pill controls rather than the full-width rectangular buttons.
    private fun selector(primary: Boolean = false, round: Boolean = false) = StateListDrawable().apply {
        val radius = if (round) 50 else 22
        addState(intArrayOf(-android.R.attr.state_enabled), shape(0x66303A48, radius = radius))
        addState(intArrayOf(android.R.attr.state_focused), shape(settings.theme.accent, Color.WHITE, radius))
        addState(intArrayOf(android.R.attr.state_pressed), shape(settings.theme.accent, settings.theme.highlight, radius))
        addState(intArrayOf(), shape(if (primary) settings.theme.accent else 0xCC253447.toInt(), radius = radius))
    }

    private fun button(text: String, description: String, primary: Boolean = false,
                       round: Boolean = false, action: () -> Unit) =
        label(text, if (round) 19 else if (isTv) 14 else 12, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(44); minWidth = dp(44)
            setPadding(dp(if (round) 0 else 9), 0, dp(if (round) 0 else 9), 0)
            maxLines = 1
            background = selector(primary, round)
            isFocusable = true; isClickable = true
            defaultFocusHighlightEnabledCompat()
            contentDescription = description
            setOnClickListener { showControls(false); action() }
            setOnFocusChangeListener { _, focused -> if (focused) scheduleHide() }
        }

    private fun addControl(parent: LinearLayout, view: View, round: Boolean = false, last: Boolean = false) {
        parent.addView(view, LinearLayout.LayoutParams(
            if (round) dp(44) else -2, dp(44)
        ).apply { if (!last) marginEnd = dp(5) })
    }

    private fun controlSpacer(parent: LinearLayout) {
        parent.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    }

    private fun View.defaultFocusHighlightEnabledCompat() {
        if (android.os.Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false)
    }

    private fun makeUi() {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            defaultFocusHighlightEnabledCompat()
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        playerRoot = frame
        // Video is the first child. No full-screen transparent touch/focus view
        // above it: some TV box GPU drivers render black in undrawn regions.
        videoHost = FrameLayout(this).apply {
            setOnClickListener { if (hidden) showControls() else hideControls() }
            isFocusable = false
            defaultFocusHighlightEnabledCompat()
        }
        frame.addView(videoHost, FrameLayout.LayoutParams(-1, -1))
        val screenWidth = resources.configuration.screenWidthDp
        val wide = screenWidth >= 680
        val side = dp(if (isTv) 20 else 10)
        val showArtwork = screenWidth >= 540
        top = col().apply {
            // No full-width opaque header: leave just the two floating buttons.
            setPadding(side, dp(12), side, 0)
        }
        val header = row()
        addControl(header, button("‹ Geri", "Listeye dön") { finishPlayback() })
        controlSpacer(header)
        favorite = button("☆", "Favoriler", round = true) { toggleFavorite() }
        addControl(header, favorite, round = true, last = true)
        top.addView(header)
        frame.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // A shallow, floating panel. Artwork spans the entire panel height;
        // title, seek bar and ONE row of compact controls are on its right.
        // Its height is wrap_content, never a full-screen overlay.
        bottom = col().apply {
            background = shape(0xDD101A27.toInt(), radius = 16)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val content = row()
        artworkView = ImageView(this).apply {
            scaleType = if (current.kind == Kind.LIVE) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            background = shape(0xCC182838.toInt(), radius = 9)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        content.addView(artworkView, LinearLayout.LayoutParams(
            dp(if (wide) 76 else 56), dp(if (wide) 104 else 78)
        ).apply { marginEnd = dp(12) })
        // Very narrow landscape screens get all controls, without the optional poster.
        artworkView.tag = showArtwork
        val controls = col()
        controls.gravity = Gravity.CENTER_VERTICAL
        title = label("", if (wide) 19 else 16, Color.WHITE, true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        controls.addView(title, LinearLayout.LayoutParams(-1, -2))
        val detailRow = row()
        contentDetail = label("", 12, settings.theme.highlight, true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        status = label("Bağlanıyor…", 11, 0xFFD9E3EF.toInt()).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        detailRow.addView(contentDetail, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        detailRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(detailRow, LinearLayout.LayoutParams(-1, -2))

        elapsedLabel = label("00:00", 11, 0xFFD9E3EF.toInt(), true)
        timeLabel = label("--:--", 11, 0xFFD9E3EF.toInt(), true).apply { gravity = Gravity.END }
        seek = SeekBar(this).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(settings.theme.highlight)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x664D6175)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(dp(12), dp(12))
                setColor(Color.WHITE)
            }
            thumbOffset = dp(6)
            setPadding(dp(10), 0, dp(10), 0)
            contentDescription = "Oynatma konumu"
            setOnFocusChangeListener { _, focused -> if (focused) scheduleHide() }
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
                    else elapsedLabel.text = formatTime((lastKnownDuration * progress / 1000L).coerceAtLeast(0L))
                }
            })
        }
        if (current.kind != Kind.LIVE) {
            val timeline = row()
            timeline.addView(elapsedLabel)
            timeline.addView(seek, LinearLayout.LayoutParams(0, dp(30), 1f))
            timeline.addView(timeLabel)
            controls.addView(timeline, LinearLayout.LayoutParams(-1, -2))
        }

        val actions = row()
        // Auxiliary controls bookend the compact, central transport group.
        addControl(actions, button(if (wide) "Ayarlar" else "⚙", "Oynatma ayarları") { playbackSettingsDialog() })
        if (wide) {
            addControl(actions, button("Yenile", "Yayını yenile") { restartCurrent() })
            if (current.kind == Kind.LIVE)
                addControl(actions, button("Rehber", "Yayın rehberi") { showEpg() })
        }
        controlSpacer(actions)
        if (current.kind == Kind.LIVE) {
            addControl(actions, button("‹", "Önceki kanal", round = true) { changeItem(-1) }, round = true)
            playButton = button(if (wide) "Kanallar" else "TV", "Kanal listesini aç", true) { channelDialog() }
            addControl(actions, playButton)
            addControl(actions, button("›", "Sonraki kanal", round = true) { changeItem(1) }, round = true)
        } else {
            addControl(actions, button("−10", "On saniye geri", round = true) { seekRelative(-10000L) }, round = true)
            playButton = button("Ⅱ", "Oynat veya duraklat", primary = true, round = true) { togglePause() }
            addControl(actions, playButton, round = true)
            addControl(actions, button("+10", "On saniye ileri", round = true) { seekRelative(10000L) }, round = true)
        }
        controlSpacer(actions)
        if (screenWidth >= 440) {
            addControl(actions, button("Ses", "Ses parçası") { tracks(false) })
            addControl(actions, button(if (wide) "Altyazı" else "CC", "Altyazı parçası") { tracks(true) },
                last = current.kind != Kind.EPISODE)
        }
        if (current.kind == Kind.EPISODE) {
            nextButton = button(if (wide) "Sonraki ›" else "›", "Sonraki bölüm") { changeItem(1) }
            addControl(actions, nextButton!!, last = true)
        }
        // On small screens the hidden shortcuts remain in Oynatma ayarları.
        controls.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        content.addView(controls, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(content, LinearLayout.LayoutParams(-1, -2))
        frame.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = side; rightMargin = side; bottomMargin = dp(10)
        })
        setContentView(frame)
        refreshLabels()
        showControls()
    }

    private fun refreshLabels() {
        val episode = current.episode
        title.text = if (current.kind == Kind.EPISODE && episode != null && episode.seriesTitle.isNotBlank())
            episode.seriesTitle else current.title
        val detail = when (current.kind) {
            Kind.LIVE -> current.category.takeUnless { it == "Genel" || it == current.title }.orEmpty()
            Kind.EPISODE -> episode?.label().orEmpty()
            else -> listOfNotNull(
                current.metadata?.year?.takeIf { it.isNotBlank() },
                current.metadata?.genre?.takeIf { it.isNotBlank() }
            ).joinToString(" • ")
        }
        contentDetail.text = detail
        contentDetail.visibility = if (detail.isBlank()) View.GONE else View.VISIBLE
        refreshArtwork()
        favorite.text = if (changedFavorites[current.id] ?: (request?.favorites?.contains(current.id) == true)) "★" else "☆"
        nextButton?.isEnabled = nextIndex(1) != null
    }

    // Optional provider artwork already in the catalogue artwork cache.
    // No extra network request or dependency is needed during playback.
    private fun refreshArtwork() {
        val address = current.image.ifBlank { current.metadata?.poster.orEmpty() }
        if (artworkKey == address) return
        artworkKey = address
        artworkJob?.cancel()
        artworkView.setImageDrawable(null)
        artworkView.visibility = View.GONE
        if (address.isBlank() || artworkView.tag != true) return
        artworkJob = lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                val bytes = ArtworkStore.read(applicationContext, address) ?: return@withContext null
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth !in 1..20000 || bounds.outHeight !in 1..20000) return@runCatching null
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 256) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample })
                }.getOrNull()
            }
            if (bitmap != null && artworkKey == address && !exiting && !isDestroyed) {
                artworkView.setImageBitmap(bitmap)
                artworkView.visibility = View.VISIBLE
            }
        }
    }

    private fun immersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun showControls(focus: Boolean = true) {
        if (!::top.isInitialized || exiting) return
        hidden = false
        top.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE
        playerRoot.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (isTv && (focus || playerRoot.isFocused)) playButton.requestFocus()
        playerRoot.isFocusableInTouchMode = false
        playerRoot.isFocusable = false
        redrawVideo()
        scheduleHide()
    }
    private fun hideControls() {
        if (!::top.isInitialized || failed || !started || completed || videoWarning || activeDialog?.isShowing == true) return
        if (current.kind != Kind.LIVE && player?.isPlaying != true) return
        hidden = true
        top.visibility = View.GONE; bottom.visibility = View.GONE
        if (isTv) {
            playerRoot.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            playerRoot.isFocusableInTouchMode = true
            playerRoot.requestFocus()
        }
        redrawVideo()
    }
    private fun scheduleHide() {
        handler.removeCallbacks(hideTask)
        if (foreground && !hidden && started && !failed && !completed && !videoWarning && !dragging &&
            activeDialog?.isShowing != true && numberEntry.isEmpty() && settings.controlSeconds > 0 &&
            player?.isPlaying == true) handler.postDelayed(hideTask, settings.controlSeconds * 1000L)
    }

    private fun startEngine(position: Long, play: Boolean = true) {
        releaseEngine()
        if (!foreground || exiting) return
        failed = false; started = false; completed = false; dragging = false
        bufferingAt = SystemClock.elapsedRealtime(); stableSince = 0L
        lastKnownPosition = if (current.kind == Kind.LIVE) 0L else position.coerceAtLeast(0L)
        lastKnownDuration = 0L
        voutCount = 0; videoCheckAt = 0L; checkedVideoTrack = false; videoWarning = false
        seekPending = lastKnownPosition
        seekDeadline = SystemClock.elapsedRealtime() + 15000L
        pauseOnPlaying = !play
        shouldPlay = play
        refreshLabels()
        status.text = "Bağlanıyor…"
        showControls(false)
        // Accept only the HTTP(S) stream selected in the active account.
        if (current.url.toHttpUrlOrNull() == null) { fail("Bu yayın adresi desteklenmiyor."); return }
        // Build a fresh surface hierarchy for each start. VLCVideoLayout contains
        // one-use ViewStubs; never reuse a hierarchy across output modes.
        val generation = startGeneration
        val layout = VLCVideoLayout(this).apply {
            isFocusable = false
            defaultFocusHighlightEnabledCompat()
        }
        video = layout
        videoHost.addView(layout, FrameLayout.LayoutParams(-1, -1))
        status.text = "Görüntü hazırlanıyor…"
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
                fail("Görüntü hazırlanamadı • Ayarlardan yenile")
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
            // The helper inflates its own surface during attachViews.
            // Keep the Activity hardware accelerated even with software decoding.
            configureVideoLayer(layout)
            aspectWide = settings.pictureMode != 0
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
                        VlcPlayer.Event.Buffering -> {
                            if (!started && !failed) status.text = "Yayın hazırlanıyor…"
                        }
                        VlcPlayer.Event.Playing -> {
                            val firstStart = !started
                            started = true; failed = false; completed = false
                            bufferingAt = 0L; stableSince = SystemClock.elapsedRealtime()
                            if (firstStart) runCatching {
                                configureVideoLayer(layout)
                                p.setAspectRatio(if (aspectWide) "16:9" else null)
                                p.setScale(0f)
                            }
                            status.text = if (current.kind == Kind.LIVE) "● CANLI" else ""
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
                                configureVideoLayer(layout)
                                videoCheckAt = 0L
                                if (videoWarning) {
                                    videoWarning = false
                                    status.text = if (current.kind == Kind.LIVE) "● CANLI" else ""
                                    scheduleHide()
                                }
                            } else if (started && !completed && !failed && !videoWarning) {
                                videoCheckAt = SystemClock.elapsedRealtime() + 9000L
                            }
                        }
                        VlcPlayer.Event.Paused -> {
                            status.text = "Duraklatıldı"; showControls(false); updateProgress()
                        }
                        VlcPlayer.Event.EncounteredError -> handler.post {
                            if (player === p && foreground && !exiting) scheduleRecovery("Yayın açılamadı")
                        }
                        VlcPlayer.Event.EndReached -> {
                            if (current.kind != Kind.LIVE) {
                                completed = started; snapshot()
                                status.text = if (current.kind == Kind.EPISODE) "Bölüm tamamlandı" else "Yayın sona erdi"
                                showControls(); updateProgress()
                                offerNextEpisode()
                            } else handler.post {
                                if (player === p && foreground && !exiting) scheduleRecovery("Canlı yayın sona erdi")
                            }
                        }
                        else -> Unit
                    }
                    Unit
                }
            }
            p.play()
        } catch (_: Exception) {
            releaseEngine(); fail("Yayın başlatılamadı. Ayarlardan yayını yenilemeyi dene.")
        } catch (_: LinkageError) {
            releaseEngine(); fail("Bu cihazda oynatma başlatılamadı.")
        }
    }

    // Repaint the existing surface hierarchy, without a second decoder or
    // continuously rendering an invisible full-screen overlay.
    private fun redrawVideo() {
        video?.postInvalidateOnAnimation()
        if (::videoHost.isInitialized) videoHost.postInvalidateOnAnimation()
        if (::playerRoot.isInitialized) playerRoot.postInvalidateOnAnimation()
    }

    private fun textureCount(view: View, applyCompatibility: Boolean = false): Int {
        if (view is TextureView) {
            if (applyCompatibility) {
                // False disables the opaque-content shortcut in HWUI.
                // The normal opaque mode remains selectable.
                view.setOpaque(!settings.vlcTextureCompatibility)
                view.postInvalidateOnAnimation()
            }
            return 1
        }
        if (view !is ViewGroup) return 0
        var count = 0
        for (i in 0 until view.childCount)
            count += textureCount(view.getChildAt(i), applyCompatibility)
        return count
    }

    private fun configureVideoLayer(layout: VLCVideoLayout) {
        if (video !== layout || !layout.isAttachedToWindow) return
        // Only the root behind the video is black. The VLC layout and its
        // host should not paint a second black background over the output.
        layout.setBackgroundColor(Color.TRANSPARENT)
        if (outputTexture) textureCount(layout, true)
        redrawVideo()
    }

    private fun outputLabel() = if (outputTexture) {
        if (settings.vlcTextureCompatibility) "Mod 1 • Uyumlu" else "Mod 1 • Standart"
    } else "Mod 2"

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
            toast("Görüntü uyumluluğu ayarlanıyor…")
            startEngine(position)
        } else {
            videoWarning = true
            status.text = "Görüntü alınamadı • Ayarlardan görüntü modunu değiştir"
            showControls()
        }
    }

    // Limit generic native errors to three foreground retries. No parallel
    // player, no retry on a paused/finished stream, and no repeated retry loop.
    private fun monitorConnection(p: VlcPlayer) {
        if (!foreground || exiting || !shouldPlay || failed || completed || retryTask != null ||
            activeDialog?.isShowing == true) return
        val now = SystemClock.elapsedRealtime()
        if (p.isPlaying) {
            bufferingAt = 0L
            if (stableSince == 0L) stableSince = now
            else if (now - stableSince >= 30000L) retryCount = 0
        } else {
            stableSince = 0L
            if (bufferingAt == 0L) bufferingAt = now
            else if (now - bufferingAt >= settings.buffer.stallMs)
                scheduleRecovery("Yayın uzun süredir yükleniyor")
        }
    }

    private fun scheduleRecovery(reason: String) {
        if (retryTask != null || exiting || completed) return
        failed = true
        snapshot()
        val position = if (current.kind == Kind.LIVE) 0L else lastKnownPosition
        if (!settings.autoReconnect || !foreground || !shouldPlay || retryCount >= 3) {
            fail("$reason • Ayarlardan yeniden dene.")
            return
        }
        retryCount++
        val attempt = retryCount
        val mediaId = current.id
        releaseEngine()
        failed = true
        status.text = "$reason • Yeniden bağlanıyor $attempt/3"
        showControls(false)
        val task = Runnable {
            retryTask = null
            if (!foreground || exiting || current.id != mediaId || !shouldPlay || completed) return@Runnable
            startEngine(position)
        }
        retryTask = task
        handler.postDelayed(task, attempt * 2500L)
    }

    private fun offerNextEpisode() {
        if (!settings.autoNextEpisode || !foreground || !resumed || exiting || !completed ||
            current.kind != Kind.EPISODE || activeDialog?.isShowing == true) return
        val index = nextIndex(1) ?: return
        val next = playlist[index]
        val endedId = current.id
        val deadline = SystemClock.elapsedRealtime() + settings.autoNextSeconds * 1000L
        val dialog = AlertDialog.Builder(this).setTitle("Sonraki bölüm")
            .setMessage(next.title)
            .setPositiveButton("Hemen izle") { _, _ ->
                if (foreground && resumed && current.id == endedId && completed) selectItem(next)
            }.setNegativeButton("İptal", null).create()
        nextDialog = dialog
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (nextDialog === dialog) {
                nextTask?.let(handler::removeCallbacks); nextTask = null
                nextDialog = null
            }
            if (activeDialog === dialog) activeDialog = null
            scheduleHide()
        }
        dialog.show()
        val update = object : Runnable {
            override fun run() {
                if (!foreground || !resumed || exiting || current.id != endedId ||
                    !completed || nextDialog !== dialog || !dialog.isShowing ||
                    !settings.autoNextEpisode) { dialog.dismiss(); return }
                val seconds = ((deadline - SystemClock.elapsedRealtime() + 999L) / 1000L).coerceAtLeast(0L)
                if (seconds == 0L) {
                    dialog.dismiss()
                    if (foreground && resumed && current.id == endedId && completed) selectItem(next)
                } else {
                    dialog.setMessage("${next.title}\n\n$seconds saniye sonra oynatılacak.")
                    handler.postDelayed(this, 250L)
                }
            }
        }
        nextTask = update
        handler.post(update)
    }

    private fun cancelNextEpisode() {
        nextTask?.let(handler::removeCallbacks); nextTask = null
        nextDialog?.dismiss(); nextDialog = null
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
        if (!dragging) elapsedLabel.text = formatTime(lastKnownPosition)
        timeLabel.text = if (lastKnownDuration > 0) formatTime(lastKnownDuration) else "--:--"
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
            retryCount = 0
            startEngine(if (completed) 0L else lastKnownPosition); return
        }
        if (p.isPlaying) { shouldPlay = false; bufferingAt = 0L; p.pause() }
        else { shouldPlay = true; bufferingAt = SystemClock.elapsedRealtime(); p.play() }
        updateProgress(); scheduleHide()
    }
    private fun restartCurrent() {
        snapshot()
        retryCount = 0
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
        if (current.kind == Kind.LIVE) lastChannelId = current.id
        current = media
        retryCount = 0
        outputFallbackUsed = false
        outputTexture = settings.vlcOutput != NeoVlcOutput.SURFACE
        val old = records[media.id]
        val position = if (media.kind == Kind.LIVE || old?.completed == true) 0L
            else old?.position ?: request?.positions?.get(media.id) ?: 0L
        startEngine(position)
    }

    private fun openDialog(builder: AlertDialog.Builder) {
        epgJob?.cancel(); epgJob = null
        activeDialog?.dismiss()
        handler.removeCallbacks(hideTask)
        val dialog = builder.create()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                epgJob?.cancel(); epgJob = null
            }
            scheduleHide()
        }
        dialog.show()
    }
    // Channel panel uses the same authorized lists and numbering as channel zapping.
    // It opens as a non-dimming, left-aligned dialog instead of a full-screen view.
    private fun channelDialog() {
        if (current.kind != Kind.LIVE || playlist.isEmpty()) return
        val session = request ?: return
        val all = session.allChannels
        val initial = playlist
        val allById = all.associateBy { it.id }
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val wide = isTv || width >= dp(760)
        val short = height < dp(430)
        val panelWidth = (width * if (wide) .42f else .60f).toInt()
            .coerceAtLeast(dp(290)).coerceAtMost((width - dp(20)).coerceAtLeast(1)).coerceAtMost(dp(470))
        val panelHeight = (height - dp(20)).coerceAtLeast(1)
        val container = col().apply {
            background = shape(0xF5111D2B.toInt(), radius = 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = (panelHeight - dp(2)).coerceAtLeast(0)
        }

        fun panelButton(text: String, description: String, action: () -> Unit) =
            label(text, if (short) 12 else 13, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                isFocusable = true; isClickable = true
                minHeight = dp(if (short) 32 else 38)
                setPadding(dp(5), dp(4), dp(5), dp(4))
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                defaultFocusHighlightEnabledCompat()
                contentDescription = description
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), shape(0xFF23485A.toInt(), Color.WHITE, 9))
                    addState(intArrayOf(android.R.attr.state_pressed), shape(settings.theme.accent, Color.WHITE, 9))
                    addState(intArrayOf(android.R.attr.state_selected), shape(0xFF244F59.toInt(), settings.theme.highlight, 9))
                    addState(intArrayOf(), shape(0xFF223244.toInt(), radius = 9))
                }
                setOnClickListener { action() }
            }

        val heading = row()
        val headingText = label("Kanallar", if (short) 18 else 22, Color.WHITE, true)
        heading.addView(headingText, LinearLayout.LayoutParams(0, -2, 1f))
        val countLabel = label("", 11, 0xFFB8C9DB.toInt(), true).apply {
            setPadding(dp(4), 0, dp(9), 0)
        }
        heading.addView(countLabel)
        heading.addView(panelButton("×", "Kanal panelini kapat") { activeDialog?.dismiss() },
            LinearLayout.LayoutParams(dp(38), dp(if (short) 32 else 38)))
        container.addView(heading, LinearLayout.LayoutParams(-1, -2))

        // All existing scopes stay available; short tabs also fit phone landscape.
        val scopeOptions = listOf(
            "Liste" to "Mevcut liste", "Tümü" to "Tüm kanallar",
            "Grup" to "Bu kategori", "★" to "Favoriler", "Son" to "Son kanallar"
        )
        val scopeRow = row()
        val chips = mutableListOf<TextView>()
        var displayedScope = 0
        var scope: List<Media> = initial
        var filtered: List<Media> = initial
        var scopeNumbers = scope.withIndex().associate { it.value.id to it.index }
        var changeScope: (Int) -> Unit = {}
        scopeOptions.forEachIndexed { index, item ->
            val chip = panelButton(item.first, item.second) { changeScope(index) }
            chips.add(chip)
            scopeRow.addView(chip, LinearLayout.LayoutParams(0, dp(if (short) 32 else 38), 1f).apply {
                if (index != scopeOptions.lastIndex) marginEnd = dp(4)
            })
        }
        container.addView(scopeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })

        val search = EditText(this).apply {
            hint = "Kanal adı veya numarası"
            setSingleLine(true); textSize = if (short) 13f else 15f
            setTextColor(Color.WHITE); setHintTextColor(0xFFB2C4D4.toInt())
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(10), 0, dp(10), 0)
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(0xFF203243.toInt(), settings.theme.highlight, 9))
                addState(intArrayOf(), shape(0xFF192A3B.toInt(), 0xFF33475B.toInt(), 9))
            }
            defaultFocusHighlightEnabledCompat()
        }
        container.addView(search, LinearLayout.LayoutParams(-1, dp(if (short) 34 else 42)).apply { topMargin = dp(7) })

        val list = ListView(this).apply {
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(3)
            // A border selector remains visible even if a TV firmware
            // does not propagate ListView selection state to its row.
            setSelector(shape(Color.TRANSPARENT, settings.theme.highlight, 10))
            setDrawSelectorOnTop(true)
            isFocusable = true
            defaultFocusHighlightEnabledCompat()
        }
        val empty = label("Kanal bulunamadı.", 14, 0xFFB8C9DB.toInt()).apply {
            gravity = Gravity.CENTER; visibility = View.GONE
        }
        val listArea = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }
        container.addView(listArea, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })

        // Only one small guide preview is fetched for the highlighted channel;
        // the video keeps playing and the full guide is optional.
        val guide = col().apply {
            background = shape(0xFF192B3C.toInt(), radius = 10)
            setPadding(dp(9), dp(6), dp(9), dp(7))
        }
        val guideHeading = row()
        val guideChannel = label("Yayın rehberi", 12, settings.theme.highlight, true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        guideHeading.addView(guideChannel, LinearLayout.LayoutParams(0, -2, 1f))
        var previewMedia = current
        var panelDialog: AlertDialog? = null
        var previewKey: String? = null
        val guideButton = panelButton("Rehber ›", "Seçili kanalın yayın rehberi") { showEpg(previewMedia) }
        guideHeading.addView(guideButton, LinearLayout.LayoutParams(-2, dp(if (short) 29 else 34)))
        guide.addView(guideHeading)
        val nowText = label("Program bilgisi hazırlanıyor…", if (short) 11 else 13, Color.WHITE, true).apply {
            maxLines = if (short) 1 else 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val nextText = label("", if (short) 11 else 12, 0xFFB8C9DB.toInt()).apply {
            maxLines = if (short) 1 else 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val guideProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(settings.theme.highlight)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF33475B.toInt())
            visibility = View.GONE
        }
        guide.addView(nowText)
        guide.addView(guideProgress, LinearLayout.LayoutParams(-1, dp(3)).apply { topMargin = dp(4); bottomMargin = dp(3) })
        guide.addView(nextText)
        container.addView(guide, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })

        fun preview(media: Media) {
            previewMedia = media
            if (previewKey == media.id) return
            previewKey = media.id
            epgJob?.cancel()
            guideChannel.text = "EPG · ${media.title}"
            guideProgress.visibility = View.GONE
            nextText.text = ""
            if (!session.profile.xtream || media.streamId.isBlank()) {
                nowText.text = "Bu kaynak program bilgisi sunmuyor."
                return
            }
            val owner = panelDialog ?: return
            nowText.text = "Program bilgisi hazırlanıyor…"
            epgJob = lifecycleScope.launch {
                try {
                    // Do not request EPG for every row traversed by the remote.
                    delay(600L)
                    val programs = playerEpg(media)
                    if (activeDialog !== owner || !owner.isShowing || previewKey != media.id || !foreground) return@launch
                    val moment = System.currentTimeMillis()
                    val playingIndex = programs.indexOfFirst { it.isNow(moment) }
                    val playing = programs.getOrNull(playingIndex)
                    val next = if (playingIndex >= 0) programs.getOrNull(playingIndex + 1)
                        else programs.firstOrNull { (it.startMs ?: Long.MIN_VALUE) > moment }
                    nowText.text = if (playing != null) "Şimdi · ${epgClock(playing)} ${playing.title}"
                        else if (programs.isEmpty()) "Sağlayıcı EPG bilgisi sunmuyor."
                        else "Şu anki program bilgisi yok."
                    nextText.text = if (next != null) "Sonra · ${epgClock(next)} ${next.title}" else ""
                    val progress = playing?.progress(moment)
                    if (progress != null) {
                        guideProgress.progress = progress
                        guideProgress.visibility = View.VISIBLE
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (activeDialog === owner && owner.isShowing && previewKey == media.id)
                        nowText.text = "Program bilgisi alınamadı."
                }
            }
        }

        val adapter = object : BaseAdapter() {
            override fun getCount() = filtered.size
            override fun getItem(position: Int) = filtered[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val media = getItem(position)
                val playing = media.id == current.id
                val index = (scopeNumbers[media.id] ?: 0) + 1
                val line = (convertView as? LinearLayout) ?: row().apply {
                    layoutParams = android.widget.AbsListView.LayoutParams(-1, dp(if (short) 44 else 54))
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    addView(label("", 12, 0xFFCAD8E6.toInt(), true).apply {
                        gravity = Gravity.CENTER; background = shape(0xFF26384A.toInt(), radius = 8)
                    }, LinearLayout.LayoutParams(dp(39), dp(if (short) 29 else 34)).apply { marginEnd = dp(9) })
                    val words = col()
                    words.addView(label("", if (short) 13 else 15, Color.WHITE, true).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    words.addView(label("", 10, 0xFFB1C1D3.toInt()).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label("", 12, settings.theme.highlight, true).apply { gravity = Gravity.END; maxLines = 1 },
                        LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
                }
                (line.getChildAt(0) as TextView).text = index.toString()
                val words = line.getChildAt(1) as LinearLayout
                (words.getChildAt(0) as TextView).text = media.title
                (words.getChildAt(1) as TextView).text = media.category
                val favorite = changedFavorites[media.id] ?: session.favorites.contains(media.id)
                (line.getChildAt(2) as TextView).text = when {
                    playing && favorite -> "★ ●"
                    playing -> "●"
                    favorite -> "★"
                    else -> ""
                }
                line.background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_selected), shape(0xFF27495B.toInt(), settings.theme.highlight, 10))
                    addState(intArrayOf(android.R.attr.state_pressed), shape(0xFF27495B.toInt(), Color.WHITE, 10))
                    addState(intArrayOf(), shape(if (playing) 0xFF20434B.toInt() else 0xFF1A293A.toInt(), radius = 10))
                }
                return line
            }
        }
        list.adapter = adapter

        fun updateFilter(selectCurrent: Boolean = false) {
            val query = search.text.toString().trim()
            val numericQuery = query.toIntOrNull()
            filtered = if (query.isBlank()) scope else scope.filter {
                it.title.contains(query, ignoreCase = true) || it.category.contains(query, ignoreCase = true) ||
                    (numericQuery != null && numericQuery == (scopeNumbers[it.id] ?: -2) + 1)
            }
            countLabel.text = "${filtered.size} kanal"
            adapter.notifyDataSetChanged()
            list.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
            empty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            val selected = if (selectCurrent && query.isBlank()) filtered.indexOfFirst { it.id == current.id } else 0
            val index = selected.coerceAtLeast(0)
            if (filtered.isNotEmpty()) {
                list.setSelection(index)
                preview(filtered[index])
            } else {
                // Keep the current programme visible when a search has no matches.
                preview(current)
            }
        }

        changeScope = { index ->
            displayedScope = index
            chips.forEachIndexed { i, chip -> chip.isSelected = i == displayedScope }
            scope = when (displayedScope) {
                1 -> all
                2 -> all.filter { it.category == current.category }
                3 -> all.filter { changedFavorites[it.id] ?: session.favorites.contains(it.id) }
                4 -> (listOf(current.id) + records.values.toList().asReversed().map { it.media.id } + session.recentChannelIds)
                    .distinct().mapNotNull { allById[it] }
                else -> initial
            }
            scopeNumbers = scope.withIndex().associate { it.value.id to it.index }
            updateFilter(true)
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })
        search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(search.windowToken, 0)
                if (filtered.isNotEmpty()) list.requestFocus()
                true
            } else false
        }
        list.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                filtered.getOrNull(position)?.let { preview(it) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val target = filtered.getOrNull(position) ?: return@setOnItemClickListener
            playlist = scope
            activeDialog?.dismiss()
            selectItem(target)
        }
        openDialog(AlertDialog.Builder(this).setView(container))
        val dialog = activeDialog ?: return
        panelDialog = dialog
        styleGuidePanel(dialog, panelWidth, panelHeight)
        // A callback can run while the dialog is first laid out; force the initial preview.
        previewKey = null
        changeScope(0)
        if (filtered.isNotEmpty()) list.requestFocus()
    }

    private fun styleGuidePanel(dialog: AlertDialog, panelWidth: Int, panelHeight: Int) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            setGravity(Gravity.START or Gravity.CENTER_VERTICAL)
            attributes = attributes.apply { x = dp(10) }
            setLayout(panelWidth, panelHeight)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            decorView.systemUiVisibility = this@VlcPlaybackActivity.window.decorView.systemUiVisibility
        }
    }

    private fun epgTime(timestamp: Long?, fallback: String): String =
        timestamp?.let {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale("tr", "TR")).format(java.util.Date(it))
        } ?: Regex("""[0-9]{1,2}:[0-9]{2}""").find(fallback)?.value.orEmpty()

    private fun epgClock(program: EpgProgram): String = epgTime(program.startMs, program.startText)

    // Cache and serialize guide lookups. Only the provider's existing EPG
    // endpoint is used, even when the user quickly moves through channels.
    private suspend fun playerEpg(media: Media): List<EpgProgram> = epgMutex.withLock {
        val session = request ?: return@withLock emptyList<EpgProgram>()
        if (!session.profile.xtream || media.kind != Kind.LIVE || media.streamId.isBlank())
            return@withLock emptyList<EpgProgram>()
        val now = SystemClock.elapsedRealtime()
        playerEpgCache[media.id]?.takeIf { now - it.first in 0L..120000L }?.let { return@withLock it.second }
        val programs = withContext(Dispatchers.IO) { catalog.epg(session.profile, media) }
        playerEpgCache.remove(media.id)
        playerEpgCache[media.id] = SystemClock.elapsedRealtime() to programs
        while (playerEpgCache.size > 40) playerEpgCache.remove(playerEpgCache.keys.first())
        programs
    }

    private fun clearChannelNumber() {
        handler.removeCallbacks(numberTask)
        numberEntry = ""
    }
    private fun enterChannelDigit(digit: Int) {
        if (numberEntry.length >= 6) numberEntry = ""
        numberEntry += digit.toString()
        status.text = "Kanal: $numberEntry"
        showControls(false)
        handler.removeCallbacks(numberTask)
        handler.postDelayed(numberTask, 1300L)
    }
    private fun commitChannelNumber() {
        val number = numberEntry.toIntOrNull()
        clearChannelNumber()
        val target = number?.let { playlist.getOrNull(it - 1) }
        if (target == null) {
            toast("Bu numarada kanal bulunamadı.")
            status.text = if (failed) "Ayarlardan yeniden dene." else "● CANLI"
        } else if (target.id == current.id) {
            status.text = if (failed) "Ayarlardan yeniden dene." else "● CANLI"
        } else selectItem(target)
        scheduleHide()
    }
    private fun lastChannel() {
        val target = request?.allChannels?.firstOrNull { it.id == lastChannelId }
            ?: return toast("Önceki kanal bulunamadı.")
        if (playlist.none { it.id == target.id }) playlist = request?.allChannels.orEmpty()
        selectItem(target)
    }

    // A resumed episode may not yet have a cached series list in MainActivity.
    // Start the episode immediately and fetch its provider's list once in the
    // background. Only explicitly numbered, unique episodes may enter the queue.
    private fun loadEpisodeQueue() {
        if (current.kind != Kind.EPISODE || playlist.size > 1 || !foreground ||
            episodeLookupDone || episodeJob?.isActive == true) return
        val session = request ?: return
        val media = current
        val link = media.episode ?: return
        if (!session.profile.xtream || link.seriesStreamId.isBlank() ||
            link.season == null || link.number == null) return
        val series = Media("${session.profile.id}:SERIES:${link.seriesStreamId}", link.seriesTitle,
            Kind.SERIES, image = media.image, streamId = link.seriesStreamId)
        episodeJob = lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { catalog.episodes(session.profile, series) }
                if (!foreground || exiting || current.id != media.id) return@launch
                val list = entries.filter {
                    it.kind == Kind.EPISODE && it.id.startsWith("${session.profile.id}:") &&
                        it.episode?.seriesStreamId == link.seriesStreamId &&
                        it.url.toHttpUrlOrNull() != null
                }
                if (list.none { it.id == media.id } ||
                    list.any { it.episode?.season == null || it.episode?.number == null } ||
                    list.groupBy { it.episode?.season to it.episode?.number }.values.any { it.size > 1 }) return@launch
                playlist = list.sortedWith(compareBy<Media> { it.episode?.season ?: Int.MAX_VALUE }
                    .thenBy { it.episode?.number ?: Int.MAX_VALUE })
                refreshLabels()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The currently playing content remains available.
            } finally {
                if (foreground && !exiting && current.id == media.id) episodeLookupDone = true
            }
        }
    }

    private fun showEpg(media: Media = current) {
        val session = request ?: return
        if (!session.profile.xtream || media.kind != Kind.LIVE || media.streamId.isBlank()) {
            toast("Bu kaynaktan EPG bilgisi alınamıyor."); return
        }
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val panelWidth = (w * if (isTv || w >= dp(760)) .45f else .65f).toInt()
            .coerceAtLeast(dp(290)).coerceAtMost((w - dp(20)).coerceAtLeast(1)).coerceAtMost(dp(500))
        val panelHeight = (h - dp(20)).coerceAtLeast(1)
        val panel = col().apply {
            background = shape(0xF5111D2B.toInt(), radius = 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = (panelHeight - dp(2)).coerceAtLeast(0)
        }
        val header = row()
        val headings = col()
        headings.addView(label("Yayın rehberi", 22, Color.WHITE, true))
        headings.addView(label(media.title, 13, settings.theme.highlight, true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        header.addView(headings, LinearLayout.LayoutParams(0, -2, 1f))
        val close = label("×", 22, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; isFocusable = true; isClickable = true
            background = selector(round = true); contentDescription = "Rehberi kapat"
            defaultFocusHighlightEnabledCompat()
            setOnClickListener { activeDialog?.dismiss() }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(6) })
        panel.addView(header)
        val content = col()
        content.addView(label("Programlar yükleniyor…", 14, 0xFFBDCADA.toInt()))
        val scroll = ScrollView(this).apply {
            isFocusable = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            isFillViewport = true
            addView(content)
        }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(12) })
        openDialog(AlertDialog.Builder(this).setView(panel))
        val dialog = activeDialog ?: return
        styleGuidePanel(dialog, panelWidth, panelHeight)
        scroll.requestFocus()
        epgJob = lifecycleScope.launch {
            try {
                val programs = playerEpg(media)
                if (activeDialog !== dialog || !dialog.isShowing || !foreground) return@launch
                content.removeAllViews()
                if (programs.isEmpty()) {
                    content.addView(label("Sağlayıcı program bilgisi sunmuyor.", 14, 0xFFBDCADA.toInt()))
                } else {
                    val moment = System.currentTimeMillis()
                    programs.forEach { program ->
                        val isNow = program.isNow(moment)
                        val box = col().apply {
                            background = shape(if (isNow) 0xFF21454B.toInt() else 0xFF1A293A.toInt(),
                                if (isNow) settings.theme.highlight else null, 10)
                            setPadding(dp(10), dp(8), dp(10), dp(8))
                        }
                        val start = epgClock(program)
                        val end = epgTime(program.endMs, program.endText)
                        val range = listOf(start, end).filter { it.isNotBlank() }.joinToString(" – ")
                        box.addView(label((if (isNow) "● ŞİMDİ  " else "") + range.ifBlank { "Saat belirtilmemiş" },
                            12, if (isNow) settings.theme.highlight else 0xFFB9CBDC.toInt(), true))
                        box.addView(label(program.title, 16, Color.WHITE, true))
                        if (program.description.isNotBlank()) box.addView(
                            label(program.description.take(500), 12, 0xFFB9CBDC.toInt()))
                        program.progress(moment)?.let { value ->
                            box.addView(ProgressBar(this@VlcPlaybackActivity, null,
                                android.R.attr.progressBarStyleHorizontal).apply {
                                max = 100; progress = value
                                progressTintList = android.content.res.ColorStateList.valueOf(settings.theme.highlight)
                            }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(6) })
                        }
                        content.addView(box, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (activeDialog === dialog && dialog.isShowing) {
                    content.removeAllViews()
                    content.addView(label("Yayın rehberi yüklenemedi.", 14, 0xFFBDCADA.toInt()))
                }
            }
        }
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
    private fun playbackSettingsDialog() {
        val options = mutableListOf("Görüntü oranı", "Görüntü uyumluluğu", "Donanım hızlandırma",
            "Görüntü parçası", "Görüntü bilgisi", "Yayını yenile", "Ses", "Altyazı")
        if (current.kind == Kind.LIVE) options.add("TV rehberi")
        openDialog(AlertDialog.Builder(this).setTitle("Oynatma ayarları")
            .setItems(options.toTypedArray()) { d, index ->
                d.dismiss()
                when (index) {
                    0 -> changeAspect()
                    1 -> videoDialog()
                    2 -> decoderDialog()
                    3 -> videoTracks()
                    4 -> videoInfo()
                    5 -> restartCurrent()
                    6 -> tracks(false)
                    7 -> tracks(true)
                    8 -> showEpg()
                }
            }.setNegativeButton("Kapat", null))
    }

    private fun decoderDialog() {
        openDialog(AlertDialog.Builder(this).setTitle("Donanım hızlandırma")
            .setSingleChoiceItems(arrayOf("Kapalı (uyumlu)", "Açık"), if (pendingHardware) 1 else 0) { d, index ->
                d.dismiss()
                pendingHardware = index == 1
                settings.vlcHardware = pendingHardware
                restartCurrent()
            }.setNegativeButton("İptal", null))
    }
    private fun videoDialog() {
        val selected = settings.vlcOutput
        openDialog(AlertDialog.Builder(this)
            .setTitle("Görüntü uyumluluğu • ${outputLabel()}")
            .setItems(arrayOf(
                "Otomatik (önerilen)" + (if (selected == NeoVlcOutput.AUTO) " ✓" else ""),
                "Görüntü modu 1" + (if (selected == NeoVlcOutput.TEXTURE) " ✓" else ""),
                "Görüntü modu 2" + (if (selected == NeoVlcOutput.SURFACE) " ✓" else ""),
                "Görüntü parçası seç",
                "Görüntü oranı",
                "Görüntü bilgisi",
                "Görüntü yüzeyini yeniden başlat",
                "Mod 1 katman uyumluluğu: " + (if (settings.vlcTextureCompatibility) "Açık" else "Kapalı")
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
                    7 -> {
                        settings.vlcTextureCompatibility = !settings.vlcTextureCompatibility
                        settings.vlcOutput = NeoVlcOutput.TEXTURE
                        outputTexture = true
                        outputFallbackUsed = false
                        restartCurrent()
                    }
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
        val message = "Görüntü modu: ${outputLabel()}\n" +
            "Donanım hızlandırma: ${if (pendingHardware) "Açık" else "Kapalı"}\n" +
            "Görüntü parçası: $trackCount\n" +
            "Seçili parça: ${if (selected >= 0) selected.toString() else "Yok"}\n" +
            "Görüntü çıkışı: $voutCount\n" +
            "Katman uyumluluğu: ${if (settings.vlcTextureCompatibility) "Açık" else "Kapalı"}"
        openDialog(AlertDialog.Builder(this).setTitle("Görüntü bilgisi")
            .setMessage(message).setPositiveButton("Kapat", null))
    }

    private fun changeAspect() {
        val p = player ?: return
        aspectWide = !aspectWide
        settings.pictureMode = if (aspectWide) 2 else 0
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
        retryTask?.let(handler::removeCallbacks); retryTask = null
        cancelNextEpisode()
        clearChannelNumber()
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
    private fun finishPlayback() {
        if (exiting) return
        val session = request ?: run { finish(); return }
        snapshot()
        exiting = true
        // Release native playback before returning to the browsing activity.
        releaseEngine()
        VlcPlaybackSession.complete(VlcPlaybackSession.Result(session, current,
            records.values.toList(), changedFavorites.toMap(),
            (playlist + current).filter { changedFavorites.containsKey(it.id) }))
        setResult(RESULT_OK); finish()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onStart() {
        super.onStart()
        if (request == null || exiting) return
        foreground = true
        immersive()
        if (player == null && !completed) startEngine(resumeAt, shouldPlay)
        loadEpisodeQueue()
        handler.removeCallbacks(tick); handler.post(tick)
    }
    override fun onResume() {
        super.onResume()
        resumed = true
    }
    override fun onPause() {
        resumed = false
        cancelNextEpisode()
        super.onPause()
    }
    override fun onStop() {
        foreground = false
        epgJob?.cancel(); epgJob = null
        episodeJob?.cancel(); episodeJob = null
        activeDialog?.dismiss()
        handler.removeCallbacks(tick); handler.removeCallbacks(hideTask)
        if (!exiting && request != null) {
            snapshot()
            resumeAt = lastKnownPosition
            shouldPlay = shouldPlay && !completed
        }
        releaseEngine()
        super.onStop()
    }
    override fun onDestroy() {
        artworkJob?.cancel()
        artworkJob = null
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
        if (request == null) { finish(); return }
        if (numberEntry.isNotEmpty()) { clearChannelNumber(); status.text = "● CANLI"; scheduleHide() }
        else if (hidden) showControls() else finishPlayback()
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::current.isInitialized) return super.dispatchKeyEvent(event)
        val key = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && consumedKey == key) { consumedKey = -1; return true }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && activeDialog?.isShowing != true) {
            val digit = when (key) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> key - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> key - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            when {
                current.kind == Kind.LIVE && isTv && digit >= 0 -> enterChannelDigit(digit)
                current.kind == Kind.LIVE && numberEntry.isNotEmpty() &&
                    key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER) -> commitChannelNumber()
                current.kind == Kind.LIVE && key == KeyEvent.KEYCODE_LAST_CHANNEL -> lastChannel()
                current.kind == Kind.LIVE && isTv && key == KeyEvent.KEYCODE_MENU -> channelDialog()
                current.kind == Kind.LIVE && isTv && hidden && key == KeyEvent.KEYCODE_DPAD_UP -> changeItem(1)
                current.kind == Kind.LIVE && isTv && hidden && key == KeyEvent.KEYCODE_DPAD_DOWN -> changeItem(-1)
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
