package com.kolir.player

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.util.Size
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity(), PlaybackService.Listener {

    companion object {
        private const val TAG = "KolirUi"
        private const val REQ_AUDIO_FILE = 1001
        private const val REQ_PERMISSIONS = 1002
        private const val PERM_READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
        private const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        private const val REQ_VISUALIZER = 1003
        private const val RADIO_MY = 0
        private const val RADIO_CATALOG = 1
        private const val RADIO_KOLAB = 2
    }

    private lateinit var mediaRepository: MediaRepository
    private var playbackService: PlaybackService? = null
    /** Ссылка из «Поделиться», пока служба воспроизведения ещё не подключилась. */
    private var pendingStreamUrl: String? = null
    /** Треки из открытых файлов или плейлиста ждут, пока подключится служба. */
    private var pendingQueue: List<MediaItem>? = null
    private var isServiceBound = false

    // Данные вкладок
    private var allTracks: List<MediaItem> = emptyList()
    private var filteredTracks: List<MediaItem> = emptyList()
    private var streams: List<MediaItem> = emptyList()
    private var searchQuery: String = ""
    private var isSeeking = false

    // Вкладки
    private lateinit var tabPlayerBtn: Button
    private lateinit var tabTracksBtn: Button
    private lateinit var tabRadioBtn: Button
    private lateinit var tabPlaylistsBtn: Button
    private lateinit var playlistsTabContainer: LinearLayout
    private lateinit var playerTabContainer: ScrollView
    private lateinit var tracksTabContainer: LinearLayout
    private lateinit var radioTabContainer: LinearLayout

    // UI: Плеер и DSP
    private lateinit var spectrumView: NeonSpectrumView
    private lateinit var trackTitleView: TextView
    private lateinit var trackArtistView: TextView
    private lateinit var dspStatusView: TextView
    private lateinit var timeCurrentView: TextView
    private lateinit var timeTotalView: TextView
    private lateinit var progressBar: SeekBar
    private lateinit var playPauseBtn: Button

    // Мини-бар внизу и выдвижная шторка «Сейчас играет»
    private lateinit var rootFrame: FrameLayout
    private lateinit var miniTitleView: TextView
    private lateinit var miniPlayBtn: Button
    private lateinit var sheetPanel: LinearLayout
    private lateinit var sheetTitleView: TextView
    private lateinit var sheetArtistView: TextView
    private lateinit var sheetPlayBtn: Button
    private var sheetOpen = false
    private lateinit var eqPanel: ProEqPanel

    // UI: Библиотека и Радио
    private lateinit var libraryStatusView: TextView
    private lateinit var trackAdapter: MediaListAdapter
    private lateinit var streamAdapter: MediaListAdapter
    private lateinit var radioStatusView: TextView

    // UI: Обложка и управление очередью
    private lateinit var coverView: ImageView
    private lateinit var favoriteBtn: Button
    private lateinit var shuffleBtn: Button
    private lateinit var repeatBtn: Button
    private var coverKey: String? = null
    private val ioExecutor = Executors.newFixedThreadPool(2)

    // Плейлисты
    private var playlists: Playlists = Playlists.empty()
    private var openPlaylistId: String? = null
    private lateinit var playlistsHeaderView: TextView
    private lateinit var playlistsBackBtn: Button
    private lateinit var playlistsActionBtn: Button
    private lateinit var playlistsListView: ListView
    private lateinit var playlistAdapter: PlaylistListAdapter
    private lateinit var playlistTracksAdapter: MediaListAdapter

    // Каталог радио
    private val radioCatalog = RadioCatalog()
    private var catalogStations: List<RadioStation> = emptyList()
    private var catalogRequestId = 0
    private lateinit var myStreamsSection: LinearLayout
    private lateinit var catalogSection: LinearLayout
    private lateinit var radioMyBtn: Button
    private lateinit var radioCatalogBtn: Button
    private lateinit var catalogStatusView: TextView
    private lateinit var catalogAdapter: MediaListAdapter

    // Кроссфейд
    private lateinit var crossfadeLabel: TextView
    private lateinit var crossfadeSeek: SeekBar
    private lateinit var bufferBtn: Button

    // Радио KOLAB
    private val kolabRadio = KolabRadio()
    private lateinit var kolabSection: LinearLayout
    private lateinit var radioKolabBtn: Button
    private lateinit var kolabStatusView: TextView
    private lateinit var kolabAdapter: MediaListAdapter
    /** Строки списка KOLAB: эфир (поток) или сет (ссылку подписываем по нажатию). */
    private var kolabEntries: List<Pair<MediaItem, KolabSet?>> = emptyList()
    private var kolabLoaded = false
    private var kolabRequestId = 0

    private val uiHandler = Handler(Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            val service = playbackService
            if (service != null && !isSeeking) {
                val item = service.currentItem
                if (item?.isStream == true) {
                    progressBar.max = 100
                    progressBar.progress = if (service.isPlaying()) 100 else 0
                    timeCurrentView.text = when {
                        service.isReconnecting -> "ПЕРЕПОДКЛЮЧЕНИЕ"
                        service.isPlaying() -> "LIVE"
                        else -> "ОСТАНОВЛЕНО"
                    }
                    timeTotalView.text = "ПОТОК"
                } else if (item != null) {
                    val dur = service.getDuration().coerceAtLeast(1)
                    val pos = service.getCurrentPosition().coerceIn(0, dur)
                    progressBar.max = dur
                    progressBar.progress = pos
                    timeCurrentView.text = formatTime(pos)
                    timeTotalView.text = formatTime(dur)
                }
            }
            if (service != null) {
                val label = service.bufferMode.label(service.streamReserveMs())
                if (bufferBtn.text.toString() != label) bufferBtn.text = label
            }
            uiHandler.postDelayed(this, 300L)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? PlaybackService.LocalBinder ?: return
            val service = localBinder.getService()
            playbackService = service
            isServiceBound = true

            service.setListener(this@MainActivity)
            service.dspEngine.onSpectrumUpdated = { bars ->
                spectrumView.updateBars(bars)
                eqPanel.onSpectrum(bars)
            }
            service.dspEngine.onStateChanged = {
                syncDspUiFromEngine()
            }
            service.dspEngine.refreshVisualizerPermission()

            syncPlaybackUiFromService()
            syncDspUiFromEngine()
            crossfadeSeek.progress = service.crossfadeSec
            crossfadeLabel.text = Crossfade.label(service.crossfadeSec)
            if (pendingStreamUrl != null) playPendingStream()
            if (pendingQueue != null) playPendingQueue()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isServiceBound = false
            playbackService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mediaRepository = MediaRepository(this)
        streams = mediaRepository.loadStreams()
        playlists = mediaRepository.loadPlaylists()

        setContentView(buildUi())
        switchTab(0)
        bindToPlaybackService()

        requestNeededPermissions()
        if (hasStoragePermission()) {
            loadDeviceTracks()
        }
        updateRadioUi()
        updatePlaylistsUi()
        uiHandler.post(progressTicker)
        // После поворота экрана или возврата из списка недавних ссылка уже была открыта
        if (savedInstanceState == null) openStreamFrom(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openStreamFrom(intent)
    }

    /** Ссылка из «Поделиться» или из браузера: сохраняем в «Мои потоки» и сразу играем через KOLIR PRO EQ. */
    private fun openStreamFrom(intent: Intent?) {
        intent ?: return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val files = localUrisFrom(intent)
        if (files.isNotEmpty()) {
            openLocalFiles(files, intent.type)
            return
        }
        val text = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> return
        }
        val url = StreamLink.extract(text)
        if (url == null) {
            Toast.makeText(this, "В сообщении нет ссылки на поток", Toast.LENGTH_LONG).show()
            return
        }
        if (StreamLink.isServicePage(url)) {
            Toast.makeText(
                this,
                "Это страница сервиса, а не поток. Слушайте в его приложении и включите в EQ «Звук других приложений».",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val title = StreamLink.titleFor(url, intent.getStringExtra(Intent.EXTRA_SUBJECT))
        ioExecutor.execute {
            val stream = StreamLink.resolve(url)
            uiHandler.post {
                if (isDestroyed) return@post
                streams = mediaRepository.addStream(title, stream)
                updateRadioUi()
                pendingStreamUrl = stream
                playPendingStream()
            }
        }
    }

    /** Аудиофайлы и плейлисты с устройства: «Открыть с помощью» и «Поделиться» одним или несколькими файлами. */
    private fun localUrisFrom(intent: Intent): List<Uri> {
        fun local(uri: Uri?) = uri?.takeIf { it.scheme == "content" || it.scheme == "file" }
        return when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(local(intent.data))
            Intent.ACTION_SEND -> listOfNotNull(local(streamExtra(intent)))
            Intent.ACTION_SEND_MULTIPLE -> streamListExtra(intent).mapNotNull { local(it) }
            else -> emptyList()
        }
    }

    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)

    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()

    /**
     * Открытые файлы становятся очередью. Строки плейлиста ищутся рядом с ним (file://) или по имени файла
     * среди музыки устройства, ссылки играют как потоки. Плейлист сохраняется в «Плейлисты».
     */
    private fun openLocalFiles(uris: List<Uri>, mime: String?) {
        ioExecutor.execute {
            val queue = ArrayList<MediaItem>()
            var missing = 0
            var listName: String? = null
            var listId: String? = null
            for (uri in uris) {
                val name = mediaRepository.displayName(uri)
                val isList = PlaylistFile.isPlaylistName(name) || PlaylistFile.isPlaylistName(uri.path) ||
                    (uris.size == 1 && PlaylistFile.isPlaylistMime(mime))
                if (!isList) {
                    keepReadAccess(uri)
                    queue += mediaRepository.createLocalItemFromUri(uri)
                    continue
                }
                val text = mediaRepository.readText(uri)
                if (text == null || PlaylistFile.isHls(text)) {
                    if (text == null) missing++ else queue += mediaRepository.createLocalItemFromUri(uri)
                    continue
                }
                val entries = PlaylistFile.parse(text)
                val listPath = if (uri.scheme == "file") uri.path else null
                val byName = mediaRepository.findByFileNames(
                    entries.filterNot { PlaylistFile.isRemote(it.location) }.map { PlaylistFile.fileName(it.location) }
                )
                for (e in entries) {
                    if (PlaylistFile.isRemote(e.location)) {
                        queue += mediaRepository.remoteItem(e.location, e.title)
                        continue
                    }
                    val file = PlaylistFile.resolvePath(listPath, e.location)?.let(::File)?.takeIf { it.isFile && it.canRead() }
                    val item = if (file != null) {
                        MediaItem(
                            id = file.path.hashCode().toLong(),
                            title = e.title ?: file.nameWithoutExtension,
                            artist = "Файл на устройстве",
                            uriString = Uri.fromFile(file).toString(),
                            durationMs = e.durationSec * 1000,
                            isStream = false
                        )
                    } else {
                        byName[PlaylistFile.fileName(e.location)]
                    }
                    if (item != null) queue += item else missing++
                }
                listName = PlaylistFile.displayName(name)
                listId = "file:" + (name ?: uri.toString()).lowercase(Locale.ROOT)
            }
            uiHandler.post {
                if (isDestroyed) return@post
                if (queue.isEmpty()) {
                    if (!hasStoragePermission()) {
                        Toast.makeText(this, "Плейлист ссылается на файлы устройства. Разрешите доступ к музыке и откройте его снова.", Toast.LENGTH_LONG).show()
                        requestNeededPermissions()
                    } else {
                        Toast.makeText(this, "Не нашёл эти треки на устройстве. Положите их в одну папку с плейлистом, например «Загрузки».", Toast.LENGTH_LONG).show()
                    }
                    return@post
                }
                val id = listId
                if (id != null) updatePlaylists(playlists.upsert(id, listName ?: "", queue))
                val what = listName?.let { "«$it»: ${queue.size} тр." } ?: "Треков: ${queue.size}"
                Toast.makeText(this, if (missing > 0) "$what, не найдено: $missing" else what, Toast.LENGTH_LONG).show()
                pendingQueue = queue
                playPendingQueue()
            }
        }
    }

    /** Доступ к файлу из «Поделиться» живёт, пока открыт плеер; где можно, сохраняем его надолго. */
    private fun keepReadAccess(uri: Uri) {
        if (uri.scheme != "content") return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {
            // Источник не даёт постоянного доступа: файл играет, пока он доступен
        }
    }

    private fun playPendingQueue() {
        val service = playbackService ?: return
        val queue = pendingQueue ?: return
        pendingQueue = null
        service.playQueue(queue, 0)
        switchTab(0)
    }

    /** Служба подключается не сразу: до этого ссылка ждёт. */
    private fun playPendingStream() {
        val service = playbackService ?: return
        val index = streams.indexOfFirst { it.uriString == pendingStreamUrl }
        pendingStreamUrl = null
        if (index < 0) return
        service.playQueue(streams, index)
        switchTab(0)
    }

    override fun onResume() {
        super.onResume()
        eqPanel.start()
    }

    override fun onPause() {
        super.onPause()
        eqPanel.stop()
        playbackService?.dspEngine?.savePreferences()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacks(progressTicker)
        ioExecutor.shutdownNow()
        playbackService?.let { service ->
            service.setListener(null)
            service.dspEngine.onSpectrumUpdated = null
            service.dspEngine.onStateChanged = null
        }
        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (e: Throwable) {
                Log.w(TAG, "onDestroy: сбой", e)
            }
            isServiceBound = false
        }
    }

    private fun bindToPlaybackService() {
        val intent = Intent(this, PlaybackService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    // ==================== CALLBACKS ОТ PLAYBACK SERVICE ====================

    override fun onPlaybackStateChanged() {
        syncPlaybackUiFromService()
    }

    override fun onPlaybackError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        syncPlaybackUiFromService()
    }

    private fun syncPlaybackUiFromService() {
        val service = playbackService
        val item = service?.currentItem

        if (item == null) {
            trackTitleView.text = "Выберите трек или радиопоток"
            trackArtistView.text = "KOLIR Core v1.0 • Фон и шторка активны"
            playPauseBtn.text = "PLAY"
            timeCurrentView.text = "0:00"
            timeTotalView.text = "0:00"
            progressBar.progress = 0
            spectrumView.decayToZero()
            showCover(null)
        } else {
            showCover(item)
            trackTitleView.text = item.title
            trackArtistView.text = if (item.isStream) "🔴 LIVE • ${item.artist}" else item.artist
            playPauseBtn.text = when {
                service.isReconnecting -> "ПЕРЕПОДКЛЮЧЕНИЕ..."
                service.isPreparing -> "ЗАГРУЗКА..."
                service.isPlaying() -> "PAUSE"
                else -> "PLAY"
            }
            if (!service.isPlaying() && !service.isPreparing && !service.isReconnecting) {
                spectrumView.decayToZero()
            }
        }

        miniTitleView.text = trackTitleView.text
        miniPlayBtn.text = playPauseBtn.text
        sheetTitleView.text = trackTitleView.text
        sheetArtistView.text = trackArtistView.text
        sheetPlayBtn.text = playPauseBtn.text

        trackAdapter.setPlayingUri(item?.uri)
        streamAdapter.setPlayingUri(item?.uri)
        catalogAdapter.setPlayingUri(item?.uri)
        playlistTracksAdapter.setPlayingUri(item?.uri)
        updateQueueControls()
    }

    private fun syncDspUiFromEngine() {
        val engine = playbackService?.dspEngine ?: return
        try {
            eqPanel.sync()
            dspStatusView.text = engine.getStatusSummary()
        } catch (e: Throwable) {
            Log.e(TAG, "syncDspUiFromEngine: сбой синхронизации UI", e)
        }
    }

    // ==================== ПОСТРОЕНИЕ КАРКАСА UI ====================

    private fun buildUi(): View {
        val mainRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0B10"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Верхняя панель с 3 вкладками
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#0E1019"))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandTitle = TextView(this).apply {
            text = "KOLIR PLAYER"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00F0FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(this).apply {
            text = "CORE v1.0"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF2A85"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillDrawable("#241326", "#FF2A85", 14)
        }
        headerRow.addView(brandTitle)
        headerRow.addView(badge)
        topBar.addView(headerRow)

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        tabPlayerBtn = Button(this).apply {
            text = "ПЛЕЕР"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(4) }
            setOnClickListener { switchTab(0) }
        }
        tabTracksBtn = Button(this).apply {
            text = "ТРЕКИ (0)"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener {
                switchTab(1)
                if (allTracks.isEmpty() && hasStoragePermission()) loadDeviceTracks()
            }
        }
        tabPlaylistsBtn = Button(this).apply {
            text = "ПЛЕЙЛИСТЫ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1.2f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { switchTab(3) }
        }
        tabRadioBtn = Button(this).apply {
            text = "РАДИО (${streams.size})"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4) }
            setOnClickListener { switchTab(2) }
        }
        tabsRow.addView(tabPlayerBtn)
        tabsRow.addView(tabTracksBtn)
        tabsRow.addView(tabPlaylistsBtn)
        tabsRow.addView(tabRadioBtn)
        topBar.addView(tabsRow)
        mainRoot.addView(topBar)

        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        playerTabContainer = buildPlayerTab()
        tracksTabContainer = buildTracksTab()
        radioTabContainer = buildRadioTab()
        playlistsTabContainer = buildPlaylistsTab()

        contentHost.addView(playerTabContainer)
        contentHost.addView(tracksTabContainer)
        contentHost.addView(radioTabContainer)
        contentHost.addView(playlistsTabContainer)
        mainRoot.addView(contentHost)
        mainRoot.addView(buildMiniBar())

        rootFrame = FrameLayout(this).apply {
            addView(
                mainRoot,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        sheetPanel = buildNowPlayingSheet()
        rootFrame.addView(sheetPanel)
        return rootFrame
    }

    private fun buildMiniBar(): View {
        miniTitleView = TextView(this).apply {
            text = "Выберите трек или радиопоток"
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniPlayBtn = Button(this).apply {
            text = "PLAY"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillDrawable("#FF2A85", "#FF2A85", 12)
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(40))
            setOnClickListener { handlePlayPauseClick() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#141826"))
            setOnClickListener { showNowPlayingSheet(true) }
            addView(miniTitleView)
            addView(miniPlayBtn)
        }
    }

    private fun buildNowPlayingSheet(): LinearLayout {
        sheetTitleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        sheetArtistView = TextView(this).apply {
            setTextColor(Color.parseColor("#9AA3BD"))
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        sheetPlayBtn = transportButton("PLAY", 2f) { handlePlayPauseClick() }
        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(transportButton("⏮", 1f) { playbackService?.playPrevious() })
            addView(sheetPlayBtn)
            addView(transportButton("⏭", 1f) { playbackService?.playNext() })
        }
        val closeBtn = Button(this).apply {
            text = "Свернуть"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA3BD"))
            background = null
            setOnClickListener { showNowPlayingSheet(false) }
        }
        val handle = View(this).apply {
            background = pillDrawable("#344166", "#344166", 2)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
            setBackgroundColor(Color.parseColor("#141826"))
            elevation = dp(16).toFloat()
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            addView(handle)
            addView(sheetTitleView)
            addView(sheetArtistView)
            addView(transportRow)
            addView(closeBtn)
        }
    }

    private fun transportButton(label: String, weight: Float, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            background = pillDrawable("#1D2338", "#344166", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(52), weight).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }

    private fun showNowPlayingSheet(open: Boolean) {
        if (open == sheetOpen) return
        sheetOpen = open
        val panel = sheetPanel
        val hidden = panel.height.coerceAtLeast(dp(320)).toFloat()
        if (open) {
            panel.visibility = View.VISIBLE
            panel.translationY = hidden
            panel.animate().translationY(0f).setDuration(220).start()
        } else {
            panel.animate().translationY(hidden).setDuration(200)
                .withEndAction { panel.visibility = View.GONE }
                .start()
        }
    }

    override fun onBackPressed() {
        if (sheetOpen) showNowPlayingSheet(false) else super.onBackPressed()
    }

    private fun buildPlayerTab(): ScrollView {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(28))
        }

        spectrumView = NeonSpectrumView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(120)
            ).apply { bottomMargin = dp(12) }
            background = cardDrawable("#111420", "#1E2740", 16)
            contentDescription = "Спектр. Нажмите, чтобы включить анализ звука"
            setOnClickListener { ensureVisualizerPermission() }
        }
        root.addView(spectrumView)

        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = cardDrawable("#141724", "#222A42", 16)
        }

        coverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(168)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = cardDrawable("#0E111C", "#273152", 14)
            clipToOutline = true
            contentDescription = "Обложка"
        }
        playerCard.addView(coverView)

        trackTitleView = TextView(this).apply {
            text = "Выберите трек или радиопоток"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        playerCard.addView(trackTitleView)

        trackArtistView = TextView(this).apply {
            text = "KOLIR Core v1.0 • Фон и шторка активны"
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(4))
        }
        playerCard.addView(trackArtistView)

        dspStatusView = TextView(this).apply {
            text = "Подключение к DSP..."
            textSize = 12f
            setTextColor(Color.parseColor("#7FE9FF"))
            setPadding(0, dp(2), 0, dp(8))
        }
        playerCard.addView(dspStatusView)

        progressBar = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && playbackService?.currentItem?.isStream != true) {
                        timeCurrentView.text = formatTime(progress)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isSeeking = true
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isSeeking = false
                    playbackService?.seekTo(sb?.progress ?: 0)
                }
            })
        }
        playerCard.addView(progressBar)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        timeCurrentView = TextView(this).apply {
            text = "0:00"
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeTotalView = TextView(this).apply {
            text = "0:00"
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
        }
        timeRow.addView(timeCurrentView)
        timeRow.addView(timeTotalView)
        playerCard.addView(timeRow)

        // Транспорт: Пред / Play-Pause / След
        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val prevBtn = Button(this).apply {
            text = "⏮"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = pillDrawable("#1D2338", "#344166", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { playbackService?.playPrevious() }
        }
        playPauseBtn = Button(this).apply {
            text = "PLAY"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillDrawable("#FF2A85", "#FF2A85", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 2f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { handlePlayPauseClick() }
        }
        val nextBtn = Button(this).apply {
            text = "⏭"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = pillDrawable("#1D2338", "#344166", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(6) }
            setOnClickListener { playbackService?.playNext() }
        }
        transportRow.addView(prevBtn)
        transportRow.addView(playPauseBtn)
        transportRow.addView(nextBtn)
        playerCard.addView(transportRow)

        // Избранное, перемешивание, повтор, очередь
        val queueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        fun smallBtn(label: String, desc: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C8D2EC"))
            background = pillDrawable("#1B2033", "#2D3654", 10)
            contentDescription = desc
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
            setOnClickListener { onClick() }
        }
        favoriteBtn = smallBtn("♡", "В избранное") { toggleFavoriteCurrent() }
        shuffleBtn = smallBtn("ПЕРЕМЕШ.", "Перемешивание") { playbackService?.toggleShuffle(); updateQueueControls() }
        repeatBtn = smallBtn("ПОВТОР ВСЁ", "Режим повтора") { playbackService?.cycleRepeatMode(); updateQueueControls() }
        val queueBtn = smallBtn("ОЧЕРЕДЬ", "Показать очередь") { showQueueDialog() }
        queueRow.addView(favoriteBtn)
        queueRow.addView(shuffleBtn)
        queueRow.addView(repeatBtn)
        queueRow.addView(queueBtn)
        playerCard.addView(queueRow)

        // Кроссфейд: плавное сведение соседних треков (только файлы, не потоки)
        val crossfadeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        crossfadeLabel = TextView(this).apply {
            text = Crossfade.label(0)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C8D2EC"))
            layoutParams = LinearLayout.LayoutParams(dp(132), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        crossfadeSeek = SeekBar(this).apply {
            max = Crossfade.MAX_SEC
            contentDescription = "Длина кроссфейда"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    crossfadeLabel.text = Crossfade.label(progress)
                    if (fromUser) playbackService?.setCrossfadeSec(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        crossfadeRow.addView(crossfadeLabel)
        crossfadeRow.addView(crossfadeSeek)
        playerCard.addView(crossfadeRow)

        // Вспомогательные кнопки: ручной файл + полный стоп фона
        val utilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val manualPickBtn = Button(this).apply {
            text = "ОТКРЫТЬ ФАЙЛ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00F0FF"))
            background = pillDrawable("#101626", "#1F3950", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1.5f).apply { rightMargin = dp(6) }
            setOnClickListener { openAudioPicker() }
        }
        val stopBgBtn = Button(this).apply {
            text = "СТОП ФОН"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF80A8"))
            background = pillDrawable("#1F1220", "#4A2034", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
            setOnClickListener { playbackService?.stopPlaybackAndForeground() }
        }
        val logBtn = Button(this).apply {
            text = "ЖУРНАЛ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD166"))
            background = pillDrawable("#1E1B12", "#4A3F20", 10)
            contentDescription = "Журнал эфира: обрывы и переподключения"
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { showPlaybackLog() }
        }
        utilityRow.addView(manualPickBtn)
        utilityRow.addView(logBtn)
        utilityRow.addView(stopBgBtn)
        playerCard.addView(utilityRow)

        // Радио: запас звука на случай обрыва и защита от остановки системой
        val radioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        bufferBtn = Button(this).apply {
            text = BufferMode.NORMAL.label(null)
            setPadding(dp(4), 0, dp(4), 0)
            textSize = 11f
            maxLines = 1
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C8D2EC"))
            background = pillDrawable("#101626", "#1F3950", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1.5f).apply { rightMargin = dp(6) }
            setOnClickListener { showBufferDialog() }
        }
        val backgroundBtn = Button(this).apply {
            text = "РАБОТА В ФОНЕ"
            textSize = 11f
            maxLines = 1
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C8D2EC"))
            background = pillDrawable("#101626", "#1F3950", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
            setOnClickListener { showBackgroundDialog() }
        }
        radioRow.addView(bufferBtn)
        radioRow.addView(backgroundBtn)
        playerCard.addView(radioRow)
        root.addView(playerCard)

        // Профессиональный эквалайзер KOLIR
        eqPanel = ProEqPanel(this, { playbackService?.dspEngine }, { ensureVisualizerPermission() })
        root.addView(eqPanel.root)
        scroll.addView(root)
        return scroll
    }

    private fun buildTracksTab(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val searchInput = EditText(this).apply {
            hint = "Поиск трека или артиста..."
            setHintTextColor(Color.parseColor("#6D7896"))
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardDrawable("#141724", "#273152", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString() ?: ""
                    applyTrackFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        val rescanBtn = Button(this).apply {
            text = "ОБНОВИТЬ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0A0B10"))
            background = pillDrawable("#00F0FF", "#00F0FF", 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44))
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener {
                if (hasStoragePermission()) loadDeviceTracks() else requestNeededPermissions()
            }
        }
        searchRow.addView(searchInput)
        searchRow.addView(rescanBtn)
        container.addView(searchRow)

        libraryStatusView = TextView(this).apply {
            text = "Нажмите «ОБНОВИТЬ» или выдайте доступ к музыке"
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        container.addView(libraryStatusView)

        trackAdapter = MediaListAdapter()
        val listView = ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            adapter = trackAdapter
            setOnItemClickListener { _, _, position, _ ->
                if (position in filteredTracks.indices) {
                    playbackService?.playQueue(filteredTracks, position)
                    switchTab(0)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                filteredTracks.getOrNull(position)?.let { showTrackActions(it) }
                true
            }
        }
        container.addView(listView)
        return container
    }

    private fun buildRadioTab(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(10), dp(14), 0)
        }
        radioMyBtn = Button(this).apply {
            text = "МОИ ПОТОКИ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) }
            setOnClickListener { showRadioSection(RADIO_MY) }
        }
        radioCatalogBtn = Button(this).apply {
            text = "КАТАЛОГ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { showRadioSection(RADIO_CATALOG) }
        }
        radioKolabBtn = Button(this).apply {
            text = "KOLAB"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(4) }
            setOnClickListener { showRadioSection(RADIO_KOLAB) }
        }
        switchRow.addView(radioMyBtn)
        switchRow.addView(radioCatalogBtn)
        switchRow.addView(radioKolabBtn)
        container.addView(switchRow)

        myStreamsSection = buildMyStreamsSection()
        catalogSection = buildCatalogSection()
        kolabSection = buildKolabSection()
        container.addView(myStreamsSection)
        container.addView(catalogSection)
        container.addView(kolabSection)
        showRadioSection(RADIO_MY)
        return container
    }

    private fun buildMyStreamsSection(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val addCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardDrawable("#141724", "#222A42", 14)
        }

        val titleInput = EditText(this).apply {
            hint = "Название станции или сета (напр. Kiss FM)"
            setHintTextColor(Color.parseColor("#6D7896"))
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardDrawable("#0E111C", "#273152", 10)
        }
        addCard.addView(titleInput)

        val urlInput = EditText(this).apply {
            hint = "Прямая ссылка потока (http:// или https://...)"
            setHintTextColor(Color.parseColor("#6D7896"))
            setTextColor(Color.WHITE)
            textSize = 13f
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardDrawable("#0E111C", "#273152", 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        addCard.addView(urlInput)

        val addBtn = Button(this).apply {
            text = "+ ДОБАВИТЬ ОНЛАЙН-ПОТОК"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0A0B10"))
            background = pillDrawable("#00F0FF", "#00F0FF", 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(
                        this@MainActivity,
                        "Ссылка должна начинаться с http:// или https://",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                val title = titleInput.text.toString().trim()
                streams = mediaRepository.addStream(title, url)
                titleInput.setText("")
                urlInput.setText("")
                updateRadioUi()
            }
        }
        addCard.addView(addBtn)
        container.addView(addCard)

        radioStatusView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(4), dp(10), dp(4), dp(8))
        }
        container.addView(radioStatusView)

        streamAdapter = MediaListAdapter()
        val listView = ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            adapter = streamAdapter
            setOnItemClickListener { _, _, position, _ ->
                if (position in streams.indices) {
                    playbackService?.playQueue(streams, position)
                    switchTab(0)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                if (position in streams.indices) {
                    val item = streams[position]
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Удалить поток?")
                        .setMessage(item.title)
                        .setPositiveButton("Удалить") { _, _ ->
                            streams = mediaRepository.removeStream(item.id)
                            updateRadioUi()
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
                true
            }
        }
        container.addView(listView)
        return container
    }

    // ==================== КАТАЛОГ РАДИО ====================

    private fun buildCatalogSection(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            hint = "Станция, город или стиль..."
            setHintTextColor(Color.parseColor("#6D7896"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardDrawable("#141724", "#273152", 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(8) }
        }
        val searchBtn = Button(this).apply {
            text = "НАЙТИ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0A0B10"))
            background = pillDrawable("#00F0FF", "#00F0FF", 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44))
            setPadding(dp(12), 0, dp(12), 0)
        }
        val doSearch = {
            hideKeyboard(input)
            loadCatalog("«${input.text.toString().trim()}»") { radioCatalog.search(input.text.toString()) }
        }
        searchBtn.setOnClickListener { doSearch() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch()
                true
            } else {
                false
            }
        }
        searchRow.addView(input)
        searchRow.addView(searchBtn)
        container.addView(searchRow)

        // Быстрые жанры для клубной аудитории
        val genreScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val genreRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("house", "deep house", "techno", "trance", "drum and bass", "lounge", "chillout", "ethnic", "dance").forEach { tag ->
            genreRow.addView(Button(this).apply {
                text = tag.uppercase(Locale.ROOT)
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#C8D2EC"))
                background = pillDrawable("#1B2033", "#2D3654", 12)
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                    rightMargin = dp(6)
                }
                setOnClickListener { loadCatalog(tag) { radioCatalog.byTag(tag) } }
            })
        }
        genreScroll.addView(genreRow)
        container.addView(genreScroll)

        catalogStatusView = TextView(this).apply {
            text = "Открытый каталог radio-browser.info. Нажмите жанр или найдите станцию."
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        container.addView(catalogStatusView)

        catalogAdapter = MediaListAdapter()
        container.addView(ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = catalogAdapter
            setOnItemClickListener { _, _, position, _ ->
                val items = catalogStations.map { it.toMediaItem() }
                if (position in items.indices) {
                    playbackService?.playQueue(items, position)
                    switchTab(0)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                catalogStations.getOrNull(position)?.let { station ->
                    streams = mediaRepository.addStream(station.name, station.streamUrl, station.faviconUrl)
                    updateRadioUi()
                    Toast.makeText(this@MainActivity, "«${station.name}» сохранена в мои потоки", Toast.LENGTH_SHORT).show()
                }
                true
            }
        })
        return container
    }

    private fun buildKolabSection(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "РАДИО KOLAB"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00F0FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(Button(this).apply {
            text = "ОБНОВИТЬ"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C8D2EC"))
            background = pillDrawable("#1B2033", "#2D3654", 10)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34))
            setOnClickListener { loadKolab() }
        })
        container.addView(head)
        kolabStatusView = TextView(this).apply {
            text = "Эфиры по расписанию и сеты резидентов KOLAB."
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        container.addView(kolabStatusView)
        kolabAdapter = MediaListAdapter()
        container.addView(ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = kolabAdapter
            setOnItemClickListener { _, _, position, _ -> playKolabEntry(position) }
        })
        return container
    }

    /** Загружает эфир, расписание и сеты из облака KOLAB. */
    private fun loadKolab() {
        val requestId = ++kolabRequestId
        kolabStatusView.text = "Загружаем радио KOLAB..."
        ioExecutor.execute {
            val now = System.currentTimeMillis()
            val result = runCatching { kolabRadio.shows(now) to kolabRadio.sets() }
            uiHandler.post {
                if (requestId != kolabRequestId || isDestroyed) return@post
                result.onSuccess { (shows, sets) ->
                    kolabLoaded = true
                    val live: List<Pair<MediaItem, KolabSet?>> = KolabRadio.onAir(shows, now).mapNotNull { show -> show.toMediaItem()?.let { it.copy(title = "● В ЭФИРЕ: ${it.title}") to null } }
                    val setRows: List<Pair<MediaItem, KolabSet?>> = sets.map { set ->
                        MediaItem(set.id.hashCode().toLong(), set.title, "Сет • ${set.owner}", "kolab-set:${set.audioPath}", 0, false) to set
                    }
                    kolabEntries = live + setRows
                    kolabAdapter.submitList(kolabEntries.map { it.first })
                    val next = KolabRadio.upcoming(shows, now, 3)
                    val fmt = java.text.SimpleDateFormat("d MMM, HH:mm", Locale("ru"))
                    val lines = mutableListOf<String>()
                    lines += if (live.isEmpty()) "Сейчас прямого эфира нет." else "Прямой эфир идёт, нажмите, чтобы слушать."
                    if (next.isNotEmpty()) {
                        lines += "Далее: " + next.joinToString("; ") { "${fmt.format(java.util.Date(it.startsAtMs))} ${it.title} (${it.host})" }
                    }
                    lines += if (sets.isEmpty()) "Публичных сетов пока нет." else "Сеты резидентов: ${sets.size}. Нажмите сет, чтобы слушать."
                    kolabStatusView.text = lines.joinToString("\n")
                }.onFailure {
                    Log.w(TAG, "loadKolab: облако KOLAB недоступно", it)
                    kolabStatusView.text = "Радио KOLAB недоступно. Проверьте интернет и нажмите «Обновить»."
                }
            }
        }
    }

    /** Эфир играет сразу; сеты получают подписанные ссылки в фоне и встают в очередь подряд. */
    private fun playKolabEntry(position: Int) {
        val entry = kolabEntries.getOrNull(position) ?: return
        val set = entry.second
        if (set == null) {
            playbackService?.playSingle(entry.first)
            switchTab(0)
            return
        }
        val sets = kolabEntries.mapNotNull { it.second }
        val start = sets.indexOf(set).coerceAtLeast(0)
        kolabStatusView.text = "Открываем «${set.title}»..."
        ioExecutor.execute {
            // Первый сет подписываем обязательно, остальные — сколько получится
            val result = runCatching {
                val first = kolabRadio.setToMediaItem(set)
                val rest = sets.drop(start + 1).mapNotNull { runCatching { kolabRadio.setToMediaItem(it) }.getOrNull() }
                listOf(first) + rest
            }
            uiHandler.post {
                if (isDestroyed) return@post
                result.onSuccess { items ->
                    playbackService?.playQueue(items, 0)
                    kolabStatusView.text = "Играет сет «${set.title}»"
                    switchTab(0)
                }.onFailure {
                    Log.w(TAG, "playKolabEntry: не удалось открыть сет", it)
                    kolabStatusView.text = "Не удалось открыть сет. Проверьте интернет."
                }
            }
        }
    }

    private fun showRadioSection(section: Int) {
        val catalog = section == RADIO_CATALOG
        myStreamsSection.visibility = if (section == RADIO_MY) View.VISIBLE else View.GONE
        catalogSection.visibility = if (catalog) View.VISIBLE else View.GONE
        kolabSection.visibility = if (section == RADIO_KOLAB) View.VISIBLE else View.GONE
        if (section == RADIO_KOLAB && !kolabLoaded) loadKolab()
        listOf(radioMyBtn to (section == RADIO_MY), radioCatalogBtn to catalog, radioKolabBtn to (section == RADIO_KOLAB)).forEach { (btn, active) ->
            btn.setTextColor(Color.parseColor(if (active) "#0A0B10" else "#C8D2EC"))
            btn.background = if (active) pillDrawable("#FF2A85", "#FF2A85", 10) else pillDrawable("#1B2033", "#2D3654", 10)
        }
        if (catalog && catalogStations.isEmpty()) {
            loadCatalog("популярное") { radioCatalog.search("") }
        }
    }

    /** Запрос к каталогу в фоне; устаревшие ответы (если пользователь уже искал другое) отбрасываются. */
    private fun loadCatalog(label: String, block: () -> List<RadioStation>) {
        val requestId = ++catalogRequestId
        catalogStatusView.text = "Ищем станции: $label..."
        ioExecutor.execute {
            val result = runCatching(block)
            uiHandler.post {
                if (requestId != catalogRequestId || isDestroyed) return@post
                result.onSuccess { stations ->
                    catalogStations = stations
                    catalogAdapter.submitList(stations.map { it.toMediaItem() })
                    catalogStatusView.text = if (stations.isEmpty()) {
                        "Ничего не найдено: $label"
                    } else {
                        "Найдено ${stations.size} • нажмите — слушать, долгое нажатие — сохранить"
                    }
                }.onFailure {
                    Log.w(TAG, "loadCatalog: каталог недоступен", it)
                    catalogStatusView.text = "Каталог недоступен. Проверьте интернет и попробуйте ещё раз."
                }
            }
        }
    }

    private fun hideKeyboard(view: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    // ==================== ПЛЕЙЛИСТЫ ====================

    private fun buildPlaylistsTab(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        playlistsBackBtn = Button(this).apply {
            text = "←"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = pillDrawable("#1B2033", "#2D3654", 10)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(40)).apply { rightMargin = dp(8) }
            contentDescription = "Назад к плейлистам"
            setOnClickListener { openPlaylist(null) }
        }
        playlistsHeaderView = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        playlistsActionBtn = Button(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0A0B10"))
            background = pillDrawable("#00F0FF", "#00F0FF", 12)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40))
            setOnClickListener {
                val openId = openPlaylistId
                if (openId == null) {
                    promptText("Новый плейлист", "", "Создать") { name ->
                        updatePlaylists(playlists.create("pl_${System.currentTimeMillis()}", name))
                    }
                } else {
                    val items = playlists.byId(openId)?.items.orEmpty()
                    if (items.isEmpty()) {
                        Toast.makeText(this@MainActivity, "Плейлист пуст", Toast.LENGTH_SHORT).show()
                    } else {
                        playbackService?.playQueue(items, 0)
                        switchTab(0)
                    }
                }
            }
        }
        header.addView(playlistsBackBtn)
        header.addView(playlistsHeaderView)
        header.addView(playlistsActionBtn)
        container.addView(header)

        val hint = TextView(this).apply {
            text = "Долгое нажатие на трек во вкладке ТРЕКИ — добавить в плейлист"
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        container.addView(hint)

        playlistAdapter = PlaylistListAdapter()
        playlistTracksAdapter = MediaListAdapter()
        playlistsListView = ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnItemClickListener { _, _, position, _ ->
                val openId = openPlaylistId
                if (openId == null) {
                    playlists.all.getOrNull(position)?.let { openPlaylist(it.id) }
                } else {
                    val items = playlists.byId(openId)?.items.orEmpty()
                    if (position in items.indices) {
                        playbackService?.playQueue(items, position)
                        switchTab(0)
                    }
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val openId = openPlaylistId
                if (openId == null) {
                    playlists.all.getOrNull(position)?.let { showPlaylistActions(it) }
                } else {
                    playlists.byId(openId)?.items?.getOrNull(position)?.let { item ->
                        showPlaylistTrackActions(openId, item, position)
                    }
                }
                true
            }
        }
        container.addView(playlistsListView)
        return container
    }

    private fun openPlaylist(id: String?) {
        openPlaylistId = id?.takeIf { playlists.byId(it) != null }
        updatePlaylistsUi()
    }

    private fun updatePlaylists(next: Playlists) {
        playlists = next
        mediaRepository.savePlaylists(next)
        updatePlaylistsUi()
        updateQueueControls()
    }

    private fun updatePlaylistsUi() {
        val open = openPlaylistId?.let { playlists.byId(it) }
        if (open == null) {
            openPlaylistId = null
            playlistsBackBtn.visibility = View.GONE
            playlistsHeaderView.text = "Плейлисты (${playlists.all.size})"
            playlistsActionBtn.text = "+ НОВЫЙ"
            playlistAdapter.submit(playlists.all)
            if (playlistsListView.adapter !== playlistAdapter) playlistsListView.adapter = playlistAdapter
        } else {
            playlistsBackBtn.visibility = View.VISIBLE
            playlistsHeaderView.text = "${open.name} • ${open.items.size}"
            playlistsActionBtn.text = "▶ ИГРАТЬ"
            playlistTracksAdapter.submitList(open.items)
            if (playlistsListView.adapter !== playlistTracksAdapter) playlistsListView.adapter = playlistTracksAdapter
        }
    }

    private fun showPlaylistActions(p: Playlist) {
        val actions = mutableListOf("Играть", "Перемешать и играть")
        if (!p.isFavorites) actions += listOf("Переименовать", "Удалить")
        AlertDialog.Builder(this)
            .setTitle(p.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Играть" -> playPlaylist(p, shuffle = false)
                    "Перемешать и играть" -> playPlaylist(p, shuffle = true)
                    "Переименовать" -> promptText("Название плейлиста", p.name, "Сохранить") { name ->
                        updatePlaylists(playlists.rename(p.id, name))
                    }
                    "Удалить" -> AlertDialog.Builder(this)
                        .setTitle("Удалить «${p.name}»?")
                        .setPositiveButton("Удалить") { _, _ -> updatePlaylists(playlists.delete(p.id)) }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
            }
            .show()
    }

    private fun playPlaylist(p: Playlist, shuffle: Boolean) {
        if (p.items.isEmpty()) {
            Toast.makeText(this, "Плейлист пуст", Toast.LENGTH_SHORT).show()
            return
        }
        val service = playbackService ?: return
        val items = if (shuffle) p.items.shuffled() else p.items
        service.playQueue(items, 0)
        switchTab(0)
    }

    private fun showPlaylistTrackActions(playlistId: String, item: MediaItem, position: Int) {
        val actions = arrayOf("Играть следующим", "Выше", "Ниже", "Убрать из плейлиста")
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> playbackService?.playNextInQueue(item)
                    1 -> updatePlaylists(playlists.move(playlistId, position, position - 1))
                    2 -> updatePlaylists(playlists.move(playlistId, position, position + 1))
                    3 -> updatePlaylists(playlists.removeItem(playlistId, item.key))
                }
            }
            .show()
    }

    /** Действия с треком: избранное, плейлисты, очередь. */
    private fun showTrackActions(item: MediaItem) {
        val favLabel = if (playlists.isFavorite(item)) "Убрать из избранного" else "В избранное ♥"
        val actions = arrayOf(favLabel, "Добавить в плейлист...", "Играть следующим", "В конец очереди")
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> updatePlaylists(playlists.toggleFavorite(item))
                    1 -> choosePlaylistFor(item)
                    2 -> playbackService?.playNextInQueue(item)
                    3 -> playbackService?.addToQueue(item)
                }
            }
            .show()
    }

    private fun choosePlaylistFor(item: MediaItem) {
        val names = playlists.all.map { it.name } + "+ Новый плейлист"
        AlertDialog.Builder(this)
            .setTitle("Добавить в плейлист")
            .setItems(names.toTypedArray()) { _, which ->
                if (which < playlists.all.size) {
                    val p = playlists.all[which]
                    updatePlaylists(playlists.addItem(p.id, item))
                    Toast.makeText(this, "Добавлено в «${p.name}»", Toast.LENGTH_SHORT).show()
                } else {
                    promptText("Новый плейлист", "", "Создать") { name ->
                        val id = "pl_${System.currentTimeMillis()}"
                        updatePlaylists(playlists.create(id, name).addItem(id, item))
                    }
                }
            }
            .show()
    }

    private fun promptText(title: String, initial: String, okLabel: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            isSingleLine = true
            setSelection(text.length)
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(frame)
            .setPositiveButton(okLabel) { _, _ -> onOk(input.text.toString()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ==================== ОЧЕРЕДЬ, ИЗБРАННОЕ, ОБЛОЖКА ====================

    private fun toggleFavoriteCurrent() {
        val item = playbackService?.currentItem ?: return
        updatePlaylists(playlists.toggleFavorite(item))
    }

    private fun updateQueueControls() {
        if (!::favoriteBtn.isInitialized) return
        val service = playbackService
        val item = service?.currentItem
        val fav = item != null && playlists.isFavorite(item)
        favoriteBtn.text = if (fav) "♥" else "♡"
        favoriteBtn.setTextColor(Color.parseColor(if (fav) "#FF2A85" else "#C8D2EC"))
        val shuffle = service?.shuffleEnabled == true
        shuffleBtn.setTextColor(Color.parseColor(if (shuffle) "#00F0FF" else "#C8D2EC"))
        shuffleBtn.background = pillDrawable("#1B2033", if (shuffle) "#00F0FF" else "#2D3654", 10)
        repeatBtn.text = when (service?.repeatMode) {
            androidx.media3.common.Player.REPEAT_MODE_ONE -> "ПОВТОР 1"
            androidx.media3.common.Player.REPEAT_MODE_OFF -> "БЕЗ ПОВТОРА"
            else -> "ПОВТОР ВСЁ"
        }
    }

    /** Журнал эфира: обрывы, буферизация, ошибки и переподключения, новые сверху. */
    private fun showPlaybackLog() {
        val service = playbackService ?: return
        val text = service.playbackLogText()
        val summary = service.playbackLogSummary()
        val body = TextView(this).apply {
            this.text = summary + "\n\n" + text
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#C8D2EC"))
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val report = "KOLIR Player — журнал эфира\n$summary\n\n$text"
        AlertDialog.Builder(this)
            .setTitle("Журнал эфира")
            .setView(scroll)
            .setPositiveButton("Поделиться") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "KOLIR Player: журнал эфира")
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                startActivity(Intent.createChooser(send, "Отправить журнал"))
            }
            .setNeutralButton("Копировать") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("KOLIR log", report))
                Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Очистить") { _, _ ->
                service.clearPlaybackLog()
                Toast.makeText(this, "Журнал очищен", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** Запас для радио: длиннее запас — длиннее обрыв, который не слышно, но дольше включение. */
    private fun showBufferDialog() {
        val service = playbackService ?: return
        val modes = BufferMode.entries
        val titles = modes.map {
            if (it == BufferMode.NORMAL) "Обычный: станция включается быстро"
            else "${it.seconds} секунд: включение может занять до ${it.seconds} с"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Запас радио на случай обрыва")
            .setSingleChoiceItems(titles, service.bufferMode.ordinal) { dialog, which ->
                service.setBufferMode(modes[which])
                dialog.dismiss()
                if (service.currentItem?.isStream == true && service.isPlaying()) {
                    Toast.makeText(this, "Запас изменится, когда включите станцию заново", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /** Настройки батареи, совет для марки телефона и согласие на отчёты об обрывах. */
    private fun showBackgroundDialog() {
        val service = playbackService ?: return
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        body.addView(TextView(this).apply {
            text = BackgroundGuide.status(service.isBatteryExempt(), pm.isPowerSaveMode) +
                "\n\n" + BackgroundGuide.tip(Build.MANUFACTURER)
            textSize = 14f
        })
        body.addView(android.widget.CheckBox(this).apply {
            text = "Отправлять KOLAB отчёты об обрывах: адрес сервера станции, вид и длительность сбоя, тип сети, " +
                "модель телефона, версии Android и плеера, случайный номер установки. Без имени и ссылок."
            textSize = 13f
            isChecked = service.reportsEnabled
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setOnCheckedChangeListener { _, on -> service.setReportsEnabled(on) }
        })
        AlertDialog.Builder(this)
            .setTitle("Радио в фоне")
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Настройки приложения") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                }.onFailure { Toast.makeText(this, "Откройте настройки телефона вручную", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showQueueDialog() {
        val service = playbackService ?: return
        val items = service.queueItems()
        if (items.isEmpty()) {
            Toast.makeText(this, "Очередь пуста", Toast.LENGTH_SHORT).show()
            return
        }
        val current = service.currentIndex
        val labels = items.mapIndexed { i, it ->
            (if (i == current) "▶ " else "${i + 1}. ") + it.title + if (it.artist.isNotBlank()) " — ${it.artist}" else ""
        }
        AlertDialog.Builder(this)
            .setTitle("Очередь (${items.size})")
            .setItems(labels.toTypedArray()) { _, which -> service.playQueueIndex(which) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showCover(item: MediaItem?) {
        val key = item?.let { it.artUriString ?: it.uriString }
        if (key == coverKey) return
        coverKey = key
        coverView.setImageBitmap(null)
        if (item == null) return
        val size = dp(168)
        ioExecutor.execute {
            val bmp = runCatching { loadCoverBitmap(item, size) }.getOrNull()
            uiHandler.post {
                if (coverKey == key && !isDestroyed) coverView.setImageBitmap(bmp)
            }
        }
    }

    /** Обложка трека из MediaStore (Android 10+ — системная миниатюра) или логотип станции по ссылке. */
    private fun loadCoverBitmap(item: MediaItem, size: Int): Bitmap? {
        if (!item.isStream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            item.uriString.startsWith("content://media/")
        ) {
            runCatching { return contentResolver.loadThumbnail(item.uri, Size(size, size), null) }
        }
        val art = item.artUriString ?: return null
        val bytes = if (art.startsWith("http://") || art.startsWith("https://")) {
            val conn = URL(art).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 5000
                conn.readTimeout = 7000
                conn.setRequestProperty("User-Agent", "KOLIRPlayer/1.2")
                if (conn.responseCode !in 200..299) return null
                // Логотипы маленькие; не качаем больше 2 МБ
                conn.inputStream.use { it.readNBytesCompat(2 * 1024 * 1024) }
            } finally {
                conn.disconnect()
            }
        } else {
            contentResolver.openInputStream(item.artUri ?: return null)?.use { it.readNBytesCompat(8 * 1024 * 1024) }
                ?: return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private inner class PlaylistListAdapter : BaseAdapter() {
        private var items: List<Playlist> = emptyList()

        fun submit(next: List<Playlist>) {
            items = next
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = items[position]
            val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            tv.text = (if (p.isFavorites) "♥  " else "≡  ") + "${p.name}   ·   ${p.items.size}"
            tv.setTextColor(if (p.isFavorites) Color.parseColor("#FF2A85") else Color.WHITE)
            tv.background = cardDrawable("#141724", "#20273D", 12)
            return tv
        }
    }

    private fun switchTab(tabIndex: Int) {
        playerTabContainer.visibility = if (tabIndex == 0) View.VISIBLE else View.GONE
        tracksTabContainer.visibility = if (tabIndex == 1) View.VISIBLE else View.GONE
        radioTabContainer.visibility = if (tabIndex == 2) View.VISIBLE else View.GONE
        playlistsTabContainer.visibility = if (tabIndex == 3) View.VISIBLE else View.GONE

        val buttons = listOf(tabPlayerBtn, tabTracksBtn, tabRadioBtn, tabPlaylistsBtn)
        buttons.forEachIndexed { idx, btn ->
            if (idx == tabIndex) {
                btn.setTextColor(Color.parseColor("#0A0B10"))
                btn.background = pillDrawable("#00F0FF", "#00F0FF", 10)
            } else {
                btn.setTextColor(Color.parseColor("#C8D2EC"))
                btn.background = pillDrawable("#1B2033", "#2D3654", 10)
            }
        }
    }

    // ==================== ЗАГРУЗКА ДАННЫХ И ДЕЙСТВИЯ ====================

    private fun loadDeviceTracks() {
        libraryStatusView.text = "Сканирование музыки на телефоне..."
        Thread {
            val scanned = mediaRepository.scanDeviceTracks()
            uiHandler.post {
                allTracks = scanned
                tabTracksBtn.text = "ТРЕКИ (${allTracks.size})"
                applyTrackFilter()
            }
        }.start()
    }

    private fun applyTrackFilter() {
        filteredTracks = mediaRepository.filterItems(allTracks, searchQuery)
        trackAdapter.submitList(filteredTracks)
        libraryStatusView.text = if (allTracks.isEmpty()) {
            "Треки не найдены (можно открыть файл вручную во вкладке ПЛЕЕР)"
        } else {
            "Показано: ${filteredTracks.size} из ${allTracks.size} треков"
        }
    }

    private fun updateRadioUi() {
        tabRadioBtn.text = "РАДИО (${streams.size})"
        streamAdapter.submitList(streams)
        radioStatusView.text = if (streams.isEmpty()) {
            "Потоков пока нет. Вставьте прямую ссылку радиостанции или микса выше."
        } else {
            "Сохранённые потоки (${streams.size}) • Долгое нажатие удаляет"
        }
    }

    private fun handlePlayPauseClick() {
        val service = playbackService ?: return
        if (service.currentItem == null) {
            when {
                filteredTracks.isNotEmpty() -> service.playQueue(filteredTracks, 0)
                streams.isNotEmpty() -> service.playQueue(streams, 0)
                else -> openAudioPicker()
            }
        } else {
            service.togglePlayPause()
        }
    }

    private fun openAudioPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        startActivityForResult(intent, REQ_AUDIO_FILE)
    }

    @Deprecated("Standard Activity result handler")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_AUDIO_FILE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Throwable) {
                Log.w(TAG, "onActivityResult: сбой", e)
            }
            val item = mediaRepository.createLocalItemFromUri(uri)
            playbackService?.playSingle(item)
            switchTab(0)
        }
    }

    // ==================== АДАПТЕР СПИСКОВ ====================

    private inner class MediaListAdapter : BaseAdapter() {
        private var items: List<MediaItem> = emptyList()
        private var playingUri: Uri? = null

        fun submitList(next: List<MediaItem>) {
            items = next
            notifyDataSetChanged()
        }

        fun setPlayingUri(uri: Uri?) {
            playingUri = uri
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            val isCurrent = item.uri == playingUri

            val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))

                val textCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val titleTv = TextView(this@MainActivity).apply {
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val artistTv = TextView(this@MainActivity).apply {
                    textSize = 12f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                textCol.addView(titleTv)
                textCol.addView(artistTv)

                val durTv = TextView(this@MainActivity).apply {
                    textSize = 12f
                    setPadding(dp(10), 0, 0, 0)
                }
                addView(textCol)
                addView(durTv)
                tag = Triple(titleTv, artistTv, durTv)
            }

            val tagged = row.tag as Triple<TextView, TextView, TextView>
            val (titleTv, artistTv, durTv) = tagged
            titleTv.text = if (isCurrent) "▶ ${item.title}" else item.title
            titleTv.setTextColor(if (isCurrent) Color.parseColor("#00F0FF") else Color.WHITE)
            artistTv.text = item.artist
            artistTv.setTextColor(Color.parseColor("#8A94B0"))
            durTv.text = when {
                item.isStream -> "LIVE"
                item.durationMs <= 0 -> "—"
                else -> formatTime(item.durationMs)
            }
            durTv.setTextColor(
                if (isCurrent || item.isStream) Color.parseColor("#FF2A85")
                else Color.parseColor("#8A94B0")
            )

            row.background = if (isCurrent) {
                cardDrawable("#192238", "#00F0FF", 12)
            } else {
                cardDrawable("#141724", "#20273D", 12)
            }
            return row
        }
    }

    // ==================== ПРАВА И УТИЛИТЫ ====================

    private fun storagePermissionName(): String {
        return if (Build.VERSION.SDK_INT >= 33) {
            PERM_READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    private fun hasStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return checkSelfPermission(storagePermissionName()) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val toRequest = mutableListOf<String>()
        if (!hasStoragePermission()) {
            toRequest.add(storagePermissionName())
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(PERM_POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            toRequest.add(PERM_POST_NOTIFICATIONS)
        }
        if (toRequest.isNotEmpty()) {
            requestPermissions(toRequest.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_VISUALIZER) {
            if (hasVisualizerPermission()) {
                playbackService?.dspEngine?.refreshVisualizerPermission()
            } else {
                Toast.makeText(
                    this,
                    "Без доступа к анализу звука спектр и AI EQ не работают",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        if (requestCode == REQ_PERMISSIONS) {
            playbackService?.dspEngine?.refreshVisualizerPermission()
            if (hasStoragePermission()) {
                loadDeviceTracks()
            }
        }
    }

    // Visualizer (спектр и AI EQ) требует RECORD_AUDIO. Микрофон не используется:
    // анализируется только звук плеера, поэтому объясняем это перед системным запросом.
    private fun hasVisualizerPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureVisualizerPermission() {
        if (hasVisualizerPermission()) return
        AlertDialog.Builder(this)
            .setTitle("Анализ звука")
            .setMessage(
                "Для спектра и AI EQ Android требует разрешение «Микрофон». " +
                    "KOLIR не записывает звук с микрофона: анализируется только музыка, которую играет плеер."
            )
            .setPositiveButton("Разрешить") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_VISUALIZER)
                }
            }
            .setNegativeButton("Не сейчас", null)
            .show()
    }

    private fun formatTime(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }

    private fun formatDb(db: Float): String {
        val sign = if (db > 0.05f) "+" else ""
        return String.format(Locale.US, "%s%.1f dB", sign, db)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun cardDrawable(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun pillDrawable(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    // ==================== НЕОНОВЫЙ ВИЗУАЛИЗАТОР ====================

    private class NeonSpectrumView(context: Context) : View(context) {
        private val bars = FloatArray(AudioDspEngine.SPECTRUM_BARS) { 0.05f }
        private val rect = RectF()
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1C2338")
            strokeWidth = 2f
        }

        fun updateBars(next: FloatArray) {
            val count = min(bars.size, next.size)
            for (i in 0 until count) {
                val target = next[i].coerceIn(0.04f, 1f)
                bars[i] = if (target > bars[i]) {
                    bars[i] * 0.55f + target * 0.45f
                } else {
                    bars[i] * 0.84f + target * 0.16f
                }
            }
            postInvalidate()
        }

        fun decayToZero() {
            for (i in bars.indices) bars[i] = 0.04f
            postInvalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            barPaint.shader = LinearGradient(
                0f, h.toFloat(), 0f, 0f,
                intArrayOf(
                    Color.parseColor("#00F0FF"),
                    Color.parseColor("#7B2CFF"),
                    Color.parseColor("#FF2A85")
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = 24f
            val availW = width - pad * 2f
            val availH = height - pad * 2f
            if (availW <= 0f || availH <= 0f) return

            canvas.drawLine(pad, height * 0.33f, width - pad, height * 0.33f, gridPaint)
            canvas.drawLine(pad, height * 0.66f, width - pad, height * 0.66f, gridPaint)

            val step = availW / bars.size
            val barW = step * 0.66f
            for (i in bars.indices) {
                val barH = (bars[i] * availH).coerceAtLeast(8f)
                val left = pad + i * step + (step - barW) * 0.5f
                val top = height - pad - barH
                rect.set(left, top, left + barW, height - pad)
                canvas.drawRoundRect(rect, 8f, 8f, barPaint)
            }
        }
    }
}
