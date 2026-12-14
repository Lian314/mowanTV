// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

// TV 主页面入口：协调栏目切换、详情和正式播放；具体界面组件及数据请求由协作对象负责。

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.*
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import com.mowanduanju.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

private const val PLAYBACK_PREPARATION_MILLIS = 20_000L
private const val FIRST_FRAME_STALL_MILLIS = 20_000L
private const val FIRST_FRAME_PROGRESS_WINDOW_MILLIS = 3_000L

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : Activity() {
    private val bg get() = TvStyle.background
    private val surface get() = TvStyle.surface
    private val accent get() = TvStyle.accent
    private val white get() = TvStyle.text
    private val muted get() = TvStyle.muted
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val repository = ContentRepository(playbackSession = PlaybackDeviceSession.shared)
    private val phoneCatalog by lazy {
        PhoneControlCatalog(library, cloudAccount) { series, progress ->
            // Save while the old detail still identifies the playing episode.
            saveProgress()
            library.flush()
            releasePlayer()
            tvTools.close()
            openDetail(series, resume = true, cloudProgress = progress, fromPhone = true)
        }
    }
    private val phoneConsole by lazy {
        PhoneConsole(this, tvTools, phoneCatalog, ::phoneControl, searchRepository = repository) { keyword, requestedPage, result ->
            saveProgress()
            releasePlayer()
            library.rememberSearch(keyword, ContentType.SHORT)
            searchDraft = keyword
            query = keyword
            submittedSearch = keyword
            collection = null
            tab = 7
            page = requestedPage
            catalog = result.items
            hasMore = result.hasMore
            catalogFocus = ""
            showCatalog(false)
        }
    }

    private fun phoneControl(body: JSONObject): JSONObject {
        val action = body.getString("action")
        val active = screen == "player" && detail != null
        if (action == "status") return JSONObject()
            .put("active", active).put("title", if (active) detail?.series?.title.orEmpty() else "")
            .put("episode", if (active) episodeIndex + 1 else 0)
            .put("episodes", if (active) detail?.episodes?.size ?: 0 else 0)
            .put("position", if (active) currentPosition() else 0)
            .put("duration", if (active) player?.duration?.coerceAtLeast(0) ?: 0 else 0)
            .put("playing", active && player?.isPlaying == true)
            .put("speed", library.playbackSpeed).put("quality", library.maxQuality)
            .put("scope", cloudAccount.historyScope).put("account", cloudAccount.accountLabel)
            .put("signedIn", cloudAccount.signedIn).put("accountStatus", cloudAccount.status)
            .put("message", phoneCatalog.message).put("reservation", phoneCatalog.reservationStatus())
            .put("catalogRevision", phoneCatalog.revision).put("favorite", phoneCatalog.favoriteStatus())
        if (action == "account") {
            tvTools.close()
            cloudAccount.show()
            return JSONObject().put("message", "请在电视完成账户操作")
        }
        if (action == "key") {
            val key = when (body.getString("value")) {
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                "back" -> KeyEvent.KEYCODE_BACK
                else -> throw IllegalArgumentException("Unknown key")
            }
            for (event in listOf(KeyEvent(KeyEvent.ACTION_DOWN, key), KeyEvent(KeyEvent.ACTION_UP, key))) {
                if (!tvTools.dispatchPhoneKey(event) && !cloudAccount.dispatchPhoneKey(event)) dispatchKeyEvent(event)
            }
            return JSONObject().put("message", "已发送遥控指令")
        }
        if (!active) return JSONObject().put("error", "请先选择剧目并在电视播放；首页可使用方向遥控")
        when (action) {
            "pause" -> requestPlayback(false)
            "resume" -> requestPlayback(true)
            "previous" -> skipEpisode(-1)
            "next" -> skipEpisode(1)
            "backward", "forward" -> {
                if (!playbackReady) return JSONObject().put("error", "播放器尚未准备完成")
                seekTo(currentPosition() + if (action == "forward") 15000 else -15000)
            }
            "episode" -> {
                val index = body.getInt("value") - 1
                require(index in detail!!.episodes.indices)
                playEpisode(index)
            }
            "speed" -> {
                val speed = body.getDouble("value").toFloat()
                require(speed in PlaybackSpeed.options)
                library.playbackSpeed = speed
                player?.setPlaybackSpeed(speed)
            }
            "quality" -> {
                val quality = body.getInt("value")
                require(quality in PlaybackQuality.options)
                if (library.maxQuality != quality || qualityRecovery.limited(detail?.episodes?.getOrNull(episodeIndex))) {
                    qualityRecovery.clear()
                    library.maxQuality = quality
                    playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay)
                }
            }
            else -> throw IllegalArgumentException("Unknown command")
        }
        return JSONObject().put("message", "已执行")
    }

    // 榜单专用并行加载通道：最多四榜各自在途、互不取消，与全局单飞 work() 隔离。
    private val rankWorker = Executors.newFixedThreadPool(3)
    private val networkCleanup = Executors.newSingleThreadExecutor()
    private val prefetchWorker = Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient? = null
    private var playbackHttp: okhttp3.OkHttpClient? = null

    // 伴机兜底（bytevc2 锁定集）：会话与尝试标记随每次 playEpisode 重置。
    private var relayAttempted = false
    private var relaySessionId: String? = null
    private var relaySlowCount = 0
    private var relaySlowHintShown = false
    private var relaySpeedWatch: Runnable? = null
    private val relayStore by lazy { RelayStore(this) }
    private val relayHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val preparedNext =
        PreparedSlot<OpenedStream>({ android.os.SystemClock.elapsedRealtime() })
    private val recentPlaybackSources = PlaybackSourceCache()
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null

    private data class PendingEpisodePreparation(
        val key: String,
        val ticket: Long,
        val job: java.util.concurrent.Future<*>,
        val scope: RequestScope,
        val http: okhttp3.OkHttpClient,
    )

    private var promotedPreparation: PendingEpisodePreparation? = null
    private var lastPlaybackFailure = ""
    private var lastPlaybackDetail: String? = null
    private var autoRecoveredPlay = false
    private var queuedNext: OpenedStream? = null
    private var queuedHttp: okhttp3.OkHttpClient? = null
    private var queuedEpisode = -1
    private var episodeDuration = 0L
    private var prefetchedFor = ""
    private var readySince = 0L
    private lateinit var artwork: ArtworkLoader
    private var gradualPreloader: GradualPreloader? = null

    private fun startGradualPreloading() {
        if (gradualPreloader != null) return
        val warmer = GradualPreloader(allowed = {
            foreground && library.isLoaded && workJob?.isDone != false &&
                screen == "catalog" && !rankBrowser.isRefreshing(rankBrowser.board) &&
                (homeFeed?.canWarmCatalog() ?: true)
        })
        gradualPreloader = warmer
        fun extra(rows: List<Series>) {
            main.post {
                rows.take(6).forEach { item -> warmer.enqueue("cover:${item.id}") { artwork.warm(item.cover) } }
                rows.take(2).forEach { item -> warmer.enqueue("detail:${item.id}") { repository.warmDetail(item.id) } }
            }
        }
        warmer.enqueue("rank:ALL:1") { extra(repository.warmRankPage(RankBoard.ALL, 1).items) }
        warmer.enqueue("discovery") { extra(repository.warmDiscovery().items) }
        for (page in 2..5) warmer.enqueue("rank:ALL:$page") { repository.warmRankPage(RankBoard.ALL, page) }
        RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:1") { extra(repository.warmRankPage(board, 1).items) }
        }
        // One page per slot instead of fetching five pages and all covers in a startup burst.
        for (page in 2..5) RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:$page") { repository.warmRankPage(board, page) }
        }
        warmer.resume()
    }


    private data class DeferredUi(val apply: () -> Unit, val discard: () -> Unit = {})

    private var deferredWork: DeferredUi? = null
    private var initialCatalogPending = true
    private var restoreStoppedPage = false
    private var pendingDetail: Series? = null
    // 仅在当前详情中保留云端续播信息，并按账号会话隔离，不预先导入本机历史。
    private var detailCloudProgress: CloudProgress? = null
    private var detailCloudScope = -1
    private var seasonGeneration = 0
    private var seasonBanner: TextView? = null
    private var nextSeasonWork: RelatedWork? = null
    private var seasonSuppressed = false
    // 下一部：来自红果相关剧单的首个可播剧集，预取后供菜单与自动连播共用。
    private var nextSeriesCandidate: Series? = null
    private var nextSeriesFor: String? = null
    private var nextSeriesScope: RequestScope? = null
    private var nextSeriesResolved = false
    private var suppressedNextSeriesId: String? = null
    private var retryNextSeriesAt = 0L
    private var seasonPending = false
    private var detailAutoplay = true
    private var libraryLoadError: Throwable? = null
    private var workScope: RequestScope? = null
    private var workJob: java.util.concurrent.Future<*>? = null
    private var playerListener: Player.Listener? = null
    private lateinit var playbackTitle: TextView
    private var homePlayback = false
    private var directPlayback = false
    private var phonePlayback = false
    private var collection: String? = null
    private var hotContentType = ContentType.COMIC
    private var collectionReturn: CatalogState? = null
    private var collectionFocus = ""
    private var collectionBack: View? = null
    private val pageSize = 20
    private var continuousCatalog: ContinuousCatalogView? = null
    private val continuousPositions = linkedMapOf<String, ContinuousCatalogView.Position>()
    private var continuousKey = ""
    private var catalogScroll: ScrollView? = null
    private var catalogBody: LinearLayout? = null
    private var homePosition: HomeScreen.Position? = null
    private var catalogPageKey = ""
    private val scrollPositions = mutableMapOf<String, Int>()
    private val catalogCards = linkedMapOf<String, View>()
    private val cardImages = linkedMapOf<String, Pair<ImageView, String>>()
    private var prefetchAttemptAt = 0L
    private var prefetchAttempts = 0
    private val homeFeedState = DramaFeedState()
    private var homeFeed: HomeFeedScreen? = null
    private var catalogShell: CatalogShell? = null
    private var homeFeedIdentity = ""
    private var homeScreen: HomeScreen? = null
    private var selectionPreview: SeriesPreview? = null
    private var homeFromCache = false
    private var homeUpdateCount = 0
    private var launchStarted = android.os.SystemClock.elapsedRealtime()
    private val activityStarted = launchStarted
    private var homeContentLogged = false
    private lateinit var library: Library
    private var searchDraft: String? = null
    private var searchSuggestions: SearchSuggestionsView? = null
    private var searchEditState: TvSearchPanel.EditState? = null
    private var tvSearchPanel: TvSearchPanel? = null
    private var submittedSearch: String? = null
    private val discoveryBrowser = DiscoveryBrowserState()
    private var discoveryScreen: DiscoveryScreen? = null
    private var rankingScreen: RankingScreen? = null
    private lateinit var tvTools: TvTools

    private data class DetailVisit(
        val detail: Detail,
        val episode: Int,
        val group: Int,
        val cloudProgress: CloudProgress?,
        val cloudScope: Int,
    )

    private val detailTrail = java.util.ArrayDeque<DetailVisit>()
    private var relatedSection: RelatedWorksView? = null
    private var producerDialog: ProducerWorksDialog? = null
    private var accountFavoriteButton: TextView? = null
    private var reservationOnline = true
    private val reservationFilters = mutableListOf<View>()
    private var accountHistoryScope = 0
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer = SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped = false
    private var playerView: PlayerView? = null
    private var timeoutHint: TextView? = null
    private val showTimeoutHintRunnable = Runnable {
        if (screen == "player" && foreground && !playError) {
            timeoutHint?.apply {
                text = "加载超时 · 点击重试"
                visibility = View.VISIBLE
            }
        }
    }
    private val bufferingIndicator = PlaybackBufferingIndicator(main) { visible ->
        playerView?.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        main.removeCallbacks(showTimeoutHintRunnable)
        if (visible) {
            // PlaybackBufferingIndicator already waited 1s; wait 4s more (total 5s) before showing subtle retry pill
            main.postDelayed(showTimeoutHintRunnable, 4000L)
        } else {
            timeoutHint?.visibility = View.GONE
        }
    }
    private val social by lazy {
        TvSocial(
            this,
            { player },
            {
                if (screen == "player" || screen == "detail")
                    detail?.let { data ->
                        data.episodes.getOrNull(episodeIndex)?.let { data.series.id to it }
                    }
                else null
            },
        )
    }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges = mutableMapOf<String, TextView>()
    private var favoriteStatus: TextView? = null
    private var favoriteCheck: TextView? = null
    private var homeUpdates: TextView? = null
    private val resumeCards = mutableListOf<View>()
    private var episodePanel: EpisodePanel? = null
    private val recovery = RecoveryBudget()
    private var retryPending = false
    private var autoRecovery = false
    private var recoveryScheduledAt = 0L
    private var recoveryDelayMillis = 0L

    /**
     * 恢复等待期的逐秒倒计时（issue #41 后续）：慢段单次等待最长 105 秒，静态文案看起来像死机。
     * 只按剩余毫秒刷新文本，调度权仍在 scheduleRecovery/retryRunnable；remaining 归零即停，
     * 由 retryRunnable 接管。
     */
    private val recoveryCountdown =
        object : Runnable {
            override fun run() {
                if (!retryPending) return
                val remaining =
                    recoveryScheduledAt + recoveryDelayMillis - android.os.SystemClock.uptimeMillis()
                if (remaining <= 0) return
                showRecoveryStatus(remaining)
                main.postDelayed(this, 1000)
            }
        }
    private var startPosition = 0L
    private var retryPosition = 0L
    private var requestedAutoplay = true
    private var waitingForFirstFrame = false
    private var firstFrameWaitSince: Long? = null
    private var firstFrameBufferedPosition = 0L
    private var firstFrameRetried = false
    private data class FirstFrameProgress(
        val counters: DecoderCounters?,
        val frames: Int,
        val videoFrameSequence: Long,
        val positionMs: Long,
        val sampledAt: Long,
    )
    private var firstFrameProgress: FirstFrameProgress? = null
    private var hideAutoplayOverlay = false
    private var recoveryDisplayActive = false
    private var allowSlowRecovery = false
    private var waitForEmptyPlaybackModels = false
    private val slowRecoveryAllowed get() = allowSlowRecovery || waitForEmptyPlaybackModels
    private var playbackPreparationUntil = 0L
    private var recoveryAction: TextView? = null
    private var retryAutoplay = true
    private var foreground = false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered = false
    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            private fun changed() {
                main.post {
                    phoneConsole.networkChanged()
                    if (connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch()
                    if (foreground && screen == "player" && playError && autoRecovery)
                        scheduleRecovery()
                }
            }

            override fun onAvailable(network: Network) {
                changed()
            }

            override fun onLost(network: Network) {
                changed()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                changed()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                changed()
            }
        }
    private val retryRunnable = Runnable {
        retryPending = false
        if (foreground && screen == "player" && playError && autoRecovery) {
            if (!networkAvailable()) scheduleRecovery()
            else if (!slowRecoveryAllowed && android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil) scheduleRecovery()
            else if (recovery.consume()) {
                android.util.Log.i(
                    "MowanDuanju",
                    "Automatic playback recovery ${recovery.attempts}/${recovery.total} at ${retryPosition}ms",
                )
                autoRecoveredPlay = true
                playEpisode(episodeIndex, retryPosition, retryAutoplay, recovering = true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var baseContainer: LinearLayout? = null
    private var baseRotateBtn: TextView? = null
    private var panelRotateBtn: TextView? = null
    private var playerStage: FrameLayout? = null
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0
    private var manualBrowseLandscape: Boolean? = null
    private var softPlayerRotate90 = false
    private var softBrowseRotate90 = false
    private var lastOsLandscape = false
    private var pendingOrientationVerify: Runnable? = null
    private var longPressBoosting = false
    private var lastRootW = 0
    private var lastRootH = 0
    private var lastNightMode = 0
    private var generation = 0
    private var screen = "catalog"
        set(value) {
            if (field == value) return
            field = value
            applyPlaybackOrientation()
            applySystemBars(value == "player")
        }
    private var tab = 0
    private var startupApplied = false
    private var settingsAccountStatus: TextView? = null
    private var settingsGroup = 0
    private val settingsPositions = IntArray(4)
    private var settingsSidebar = emptyList<View>()
    private var settingsRows = emptyList<View>()
    private var page = 1
    private var query = ""
    private var catalog = emptyList<Series>()
    private var hasMore = false
    private var catalogFocus = ""

    private data class CatalogState(
        val page: Int,
        val items: List<Series>,
        val hasMore: Boolean,
        val ranking: ComicRanking?,
    )

    private val rankBrowser = RankBrowserState()
    private var ranking: ComicRanking? = null
    private var rankRefresh: View? = null
    private var rankSubtitle: TextView? = null
    private val tabState = mutableMapOf<Int, CatalogState>()
    private val tabFocus = mutableMapOf<Int, String>()
    private val nav = mutableListOf<View>()
    private val typeButtons = mutableMapOf<ContentType, View>()
    private var searchInput: View? = null
    private var searchButton: View? = null
    private val searchActions = mutableListOf<View>()
    private var historyManage: View? = null
    private var detail: Detail? = null
    private var episodeIndex = 0
    private var group = 0
    private var synopsisExpanded = false
    private var player: ExoPlayer? = null
    private var playerDiagnostics: PlaybackDiagnostics? = null
    private val playbackSafety by lazy { PlaybackSafetyPolicy.from(this) { library.autoQualityDowngrade } }
    private val decoderRecovery = PlaybackDecoderRecovery()
    private val qualityRecovery = PlaybackQualityRecovery { library.autoQualityDowngrade }
    private fun decoderMode(id: String?) = decoderRecovery.mode(id, library.videoDecoderMode)
    private fun requestedPlaybackQuality(id: String?) =
        playbackSafety.maxQuality(library.maxQuality, decoderMode(id) == VideoDecoderMode.SOFTWARE_ONLY)
    private fun playbackMaxQuality(id: String? = null) = qualityRecovery.maximum(id, requestedPlaybackQuality(id))
    private fun decoderScope(id: String) = "$id/${decoderMode(id).name}"
    private var video: RemoteVideo? = null
    private var playbackReady = false
    private var pausedForLifecycle = false
    private var backgroundPlaybackActive = false
    private var bgAudioButton: TextView? = null
    private var artworkLoadSeriesId: String? = null
    private var artworkBitmap: android.graphics.Bitmap? = null
    private var artworkLoading = false
    private lateinit var hud: LinearLayout
    private var playerTopBar: LinearLayout? = null
    private var touchRotate: TextView? = null
    private var seekHint: TextView? = null
    private var boostHint: TextView? = null
    private var persistentBar: ProgressBar? = null
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel = false
    private var touchControls = false
    private var touchSeekBar: SeekBar? = null
    private var touchExit: TextView? = null
    private var remotePlaybackGuide: TextView? = null
    private var touchSeekMediaId: String? = null
    // Consume the entire shortcut press, even when ACTION_DOWN opens a focusable panel.
    private val playerShortcutKeys = mutableSetOf<Int>()
    private var playerBackDownTime: Long? = null
    private var pendingEpisodeTarget: Int? = null
    private var pendingEpisodeSwitch: Runnable? = null
    private var automaticEpisodeFrom = -1
    private var automaticEpisodeAt = -1L

    private fun cancelEpisodeSwitch() {
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeSwitch = null
        pendingEpisodeTarget = null
    }

    private fun playerModalOpen() =
        tvTools.showing || relayDialog != null || social.showing

    private fun playerControlsOpen() =
        panel || playError || recoveryDisplayActive ||
            (controls.visibility == View.VISIBLE && controls.childCount > 0)

    private var playbackStatus: LinearLayout? = null
    private var playbackClock: TextClock? = null
    private var playbackNetworkSpeed: TextView? = null
    private val networkSpeed = PlaybackNetworkSpeed()
    private var transportPlay: TextView? = null
    private var sleepButton: TextView? = null
    private var relayDialog: AlertDialog? = null
    private var pendingSeek: Long? = null
    private var playError = false
    private var lastSaved = 0L
    private var quality = ""
    private var attemptedQuality = 0
    private var currentTrack: VideoTracks.Track? = null
    private var currentRendition: Rendition? = null
    private var currentTiers: List<Rendition> = emptyList()
    private var autoDowngrades = 0
    private val stallGuard = PlaybackStallGuard()
    private var lastPlaybackDiagnosticAt = 0L
    private val tick =
        object : Runnable {
            override fun run() {
                if (isDestroyed || (!foreground && !backgroundPlaybackActive)) return
                if (!foreground) {
                    if (screen == "player") {
                        if (sleepTimer.poll()) stopForSleep()
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (player?.isPlaying == true && now - lastSaved > 5000) {
                            saveProgress()
                            syncMediaSession()
                        }
                    }
                    main.postDelayed(this, 1000)
                    return
                }
                if (screen == "player") {
                    if (sleepTimer.poll()) stopForSleep()
                    updateClock()
                    if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                    maybePrefetch()
                    maybePrepareSeason()
                    maybePrepareSeries()
                    updateSeasonBanner()
                    val now = android.os.SystemClock.elapsedRealtime()
                    updatePlaybackNetworkSpeed(now)
                    if (android.util.Log.isLoggable("HGPlayback", android.util.Log.DEBUG) && now - lastPlaybackDiagnosticAt >= 1000) {
                        player?.let { p ->
                            val video = p.videoDecoderCounters?.also { it.ensureUpdated() }
                            val audio = p.audioDecoderCounters?.also { it.ensureUpdated() }
                            android.util.Log.d("HGPlayback",
                                "tMs=$now dropped=${video?.droppedBufferCount} skipped=${video?.skippedOutputBufferCount}" +
                                    " size=${p.videoSize.width}x${p.videoSize.height} state=${p.playbackState} playing=${p.isPlaying}" +
                                    " suppressed=${p.playbackSuppressionReason} position=${p.currentPosition} buffered=${p.totalBufferedDuration}" +
                                    " audio=${audio?.renderedOutputBufferCount} audioQueued=${audio?.queuedInputBufferCount}" +
                                    " audioMime=${p.audioFormat?.sampleMimeType} audioRate=${p.audioFormat?.sampleRate}" +
                                    " audioChannels=${p.audioFormat?.channelCount} video=${video?.renderedOutputBufferCount}")
                        }
                        lastPlaybackDiagnosticAt = now
                    }
                    player?.let { p ->
                        val counters = p.videoDecoderCounters?.also { it.ensureUpdated() }
                        val videoFrameSequence = playerDiagnostics?.videoFrameSequence ?: 0L
                        if (recoverStalledFirstFrame(p, now, counters, videoFrameSequence)) return@let
                        if (stallGuard.offer(
                            episodeId = detail?.episodes?.getOrNull(episodeIndex).orEmpty(),
                            now = now,
                            frames = counters?.renderedOutputBufferCount,
                            videoFrameSequence = videoFrameSequence,
                            eligible = playbackReady && !waitingForFirstFrame && !playError &&
                                pendingSeek == null && p.isPlaying && root.hasWindowFocus() &&
                                p.playbackState == Player.STATE_READY && p.totalBufferedDuration >= 5000,
                        )) {
                            playerFailure(PlaybackException(
                                "视频解码停滞，正在尝试兼容恢复", null,
                                PlaybackException.ERROR_CODE_DECODING_FAILED,
                            ))
                        }
                    }
                    if (!waitingForFirstFrame && player?.isPlaying == true && now - lastSaved > 5000) {
                        saveProgress()
                        lastSaved = now
                    }
                }
                if (screen != "player") stallGuard.suspendObservation()
                main.postDelayed(this, 1000)
            }
        }
    private val hideHud = Runnable {
        if (screen == "player" && player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen() && !waitingForFirstFrame && root.hasWindowFocus())
            hidePlaybackOverlay()
    }
    private val seekRunnable = Runnable {
        pendingSeek?.let { player?.seekTo(it) }
        pendingSeek = null
    }

    private fun dp(value: Number) = (value.toFloat() * resources.displayMetrics.density).toInt()

    private fun widthDp() = resources.displayMetrics.widthPixels / resources.displayMetrics.density

    private fun lp(
        w: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        h: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
    ) = LinearLayout.LayoutParams(w, h)

    private fun rounded(color: Int, border: Int = Color.TRANSPARENT) =
        TvStyle.shape(this, color, border)

    private fun text(value: String, size: Float = 16f, color: Int = white) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun focusStyle(view: View, selected: Boolean = false) {
        view.id = View.generateViewId()
        view.isSelected = selected
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        fun paint(focused: Boolean) {
            view.background = TvStyle.card(this, focused, selected)
        }
        paint(false)
        view.setOnFocusChangeListener { _, focused ->
            paint(focused)
            TvStyle.focusAnimate(view, focused, 1.035f)
        }
    }

    // 统一创建可点击的文字按钮；将界面样式、焦点效果与业务回调连接起来。
    private fun button(label: String, selected: Boolean = false, onClick: () -> Unit): TextView =
        text(label, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(42)
            if (selected) setTextColor(accent)
            focusStyle(this, selected)
            setOnClickListener { onClick() }
        }

    private fun addButton(
        parent: LinearLayout,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val view = button(label, selected, onClick)
        parent.addView(
            view,
            lp().apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                rightMargin = dp(8)
            },
        )
        return view
    }

    // 启动入口：创建根容器，初始化账户、更新和媒体控制，再异步读取本机记录。
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        lastNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        lastOsLandscape = currentIsLandscape()
        TvStyle.load(this)
        ContentRepository.deviceStore = PreferencesPlayerDeviceStore(
            getSharedPreferences("native-player-device", MODE_PRIVATE)
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applySystemBars(false)
        applyPlaybackOrientation()
        library = Library(this)
        artwork = ArtworkLoader(this)
        tvTools = TvTools(this)
        root = FrameLayout(this).apply {
            background = TvVisual.backdrop(this@MainActivity)
            clipChildren = false
            clipToPadding = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safeLeft = bars.left
            safeTop = bars.top
            safeRight = bars.right
            safeBottom = bars.bottom
            applyCatalogShellInsets()
            applyBaseContainerInsets()
            if (screen == "player" && ::hud.isInitialized) fitPlaybackOverlay()
            insets
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0 && (w != lastRootW || h != lastRootH)) {
                lastRootW = w
                lastRootH = h
                applyStageRotation()
                applyVideoRotation()
                if (screen == "player" && ::hud.isInitialized) fitPlaybackOverlay()
                syncOrientationButtons()
            }
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        CodecCapabilities.init(this)
        CodecCapabilities.logDeviceCapabilities()
        cloudAccount =
            AccountController(this) { remote ->
                openDetail(remote.series, true, cloudProgress = remote)
            }
        cloudAccount.onHistoryChanged = {
            settingsAccountStatus?.text = accountSettingsLabel()
            if (homeFeedIdentity != cloudAccount.recommendationIdentity) {
                homeFeedState.refresh(resetRecommendations = true)
                homeFeedIdentity = cloudAccount.recommendationIdentity
                if (homeFeed != null || (screen == "catalog" && tab == 8 && library.isLoaded)) showCatalog()
            }
            homeFeed?.refreshAccountLabel()
            relatedSection?.refreshLabels()
            detail?.series?.let {
                accountFavoriteButton?.text = detailFavoriteLabel(it.id)
            }
            if (
                screen == "detail" &&
                    relatedSection != null &&
                    cloudAccount.signedIn &&
                    cloudAccount.reservationState(false).message == "尚未读取预约记录"
            )
                cloudAccount.refreshReservations()
            if (accountHistoryScope != cloudAccount.historyScope) {
                accountHistoryScope = cloudAccount.historyScope
                listOf(3, 4, 5).forEach {
                    tabState.remove(it)
                    tabFocus.remove(it)
                }
                if (accountCatalog()) {
                    page = 1
                    catalogFocus = ""
                }
            }
            if (screen == "catalog" && accountCatalog() && library.isLoaded) {
                val focusNav = nav.any { it.hasFocus() }
                val focusManage = historyManage?.hasFocus() == true
                showCatalog(focusNav = focusNav)
                if (focusManage) historyManage?.requestFocus()
                if (cloudAccount.signedIn) {
                    if (
                        tab == 5 &&
                            cloudAccount.reservationState(reservationOnline).message == "尚未读取预约记录"
                    )
                        cloudAccount.refreshReservations()
                    if (isFavorites() && cloudAccount.favoriteState().message == "尚未读取账户收藏")
                        cloudAccount.refreshFavorites()
                }
            }
        }
        connectivity = NetworkCompat.manager(this)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24)
                connectivity.registerDefaultNetworkCallback(networkCallback)
            else
                connectivity.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback,
                )
            networkRegistered = true
        }
        favoriteMonitor = FavoriteMonitor(library, repository) { refreshFavoriteLabels() }
        mediaSession =
            TvMediaSession(
                this,
                { if (canHandlePlaybackCommand()) requestPlayback(true) },
                { if (canHandlePlaybackCommand()) requestPlayback(false) },
                { position -> if (canHandlePlaybackCommand()) seekTo(position) },
                { direction -> if (canHandlePlaybackCommand()) skipEpisode(direction) },
                {
                    if (foreground && screen == "player") returnToDetail()
                    else if (backgroundPlaybackActive) stopBackgroundPlaybackFromNotification()
                },
            )
        message(base(), "正在读取本机记录…")
        loadLibrary()
    }

    private fun showLibraryError(problem: Throwable) {
        val body = base()
        error(body, problem) {
            message(base(), "正在读取本机记录…")
            loadLibrary()
        }
    }

    // 本机记录加载成功后才展示内容；失败时保留错误并在前台提供重试入口。
    private fun loadLibrary() {
        libraryLoadError = null
        library.loadAsync(
            onFailure = { problem ->
                if (!isDestroyed) {
                    libraryLoadError = problem
                    if (foreground) showLibraryError(problem)
                }
            }
        ) {
            if (!isDestroyed && !startupApplied) {
                tab = library.initialTab()
                startupApplied = true
            }
            if (!isDestroyed && foreground) {
                showCatalog(load = true)
                refreshAccountSection()
                favoriteMonitor.check()
            }
        }
    }

    private fun effectiveSafeInsets(softRotated: Boolean): IntArray =
        if (softRotated) intArrayOf(safeTop, safeRight, safeBottom, safeLeft)
        else intArrayOf(safeLeft, safeTop, safeRight, safeBottom)

    private fun applyCatalogShellInsets() {
        val insets = effectiveSafeInsets(softBrowseRotate90)
        catalogShell?.applySafeInsets(insets[0], insets[1], insets[2], insets[3])
    }

    private fun applyBaseContainerInsets() {
        val c = baseContainer ?: return
        val insets = effectiveSafeInsets(softBrowseRotate90)
        val side = dp(if (TvStyle.isNarrowWidth(this)) 14 else 22)
        val top = dp(if (TvStyle.isNarrowWidth(this)) 10 else 14)
        val bot = dp(12)
        c.setPadding(side + insets[0], top + insets[1], side + insets[2], bot + insets[3])
    }

    // 创建页面公共容器；清除旧视图后自动适配状态栏/挖孔屏安全区，顶部内置返回与手动横竖屏旋转按钮。
    private fun base(title: String? = null): LinearLayout {
        catalogShell = null
        playerStage = null
        baseRotateBtn = null
        root.removeAllViews()
        root.background = TvVisual.backdrop(this)
        val container = column()
        baseContainer = container
        applyBaseContainerInsets()
        root.addView(container, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        if (title != null) {
            val heading = row().apply { setPadding(0, 0, 0, dp(8)) }
            addButton(heading, "‹ 返回") { goBack() }
            heading.addView(
                text(title, if (TvStyle.isNarrowWidth(this)) 18f else 20f).apply {
                    typeface = TvStyle.serifBold
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                lp(0, dp(40)).apply { weight = 1f },
            )
            val label = MobilePlaybackPolicy.rotateButtonLabel(effectiveIsLandscape())
            val rotateBtn = button(label) { toggleManualOrientation() }.apply {
                textSize = 13f
                setTextColor(TvStyle.accentSecondary)
                typeface = TvStyle.serifBold
                setPadding(dp(10), dp(7), dp(10), dp(7))
                minHeight = dp(38)
                compoundDrawablePadding = dp(5)
                setCompoundDrawablesWithIntrinsicBounds(
                    FutureIcons.drawable(this@MainActivity, R.drawable.ic_act_rotate, dp(16), TvStyle.accentSecondary),
                    null, null, null,
                )
                contentDescription = "手动切换$label"
            }
            baseRotateBtn = rotateBtn
            heading.addView(rotateBtn, lp(-2, -2))
            container.addView(heading)
        }
        applyStageRotation()
        syncOrientationButtons()
        return container
    }

    private fun loadCover(view: ImageView, url: String) {
        var ancestor: View? = view
        var focused = false
        while (ancestor != null && ancestor !== root) {
            if (ancestor.isFocused) {
                focused = true
                break
            }
            ancestor = ancestor.parent as? View
        }
        artwork.load(
            view,
            url,
            if (focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE,
        )
    }

    private fun cancelWork() {
        deferredWork?.discard?.invoke()
        deferredWork = null
        workScope?.cancel()
        workScope = null
        workJob?.cancel(true)
        workJob = null
        cancelPromotedPreparation()
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }

    private fun invalidatePage() {
        cancelEpisodeSwitch()
        cancelNextSeason()
        playerBackDownTime = null
        generation++
        cancelWork()
        artwork.cancelPage()
    }

    private fun releaseCatalogViews() {
        producerDialog?.close()
        producerDialog = null
        settingsAccountStatus = null
        settingsSidebar = emptyList()
        settingsRows = emptyList()
        searchSuggestions?.close()
        searchSuggestions = null
        tvSearchPanel = null
        discoveryScreen?.close()
        discoveryScreen = null
        rankingScreen?.close()
        rankingScreen = null
        continuousCatalog?.let { view ->
            view.capture()?.let { continuousPositions[continuousKey] = it }
            view.close()
        }
        continuousCatalog = null
        while (continuousPositions.size > 20) continuousPositions.remove(
            continuousPositions.keys.first()
        )
        val closingFeed = homeFeed
        homeFeed = null
        closingFeed?.close()
        relatedSection = null
        accountFavoriteButton = null
        homeScreen?.let {
            homePosition = it.capturePosition()
        }
        catalogScroll?.let { scrollPositions[catalogPageKey] = it.scrollY }
        catalogBody = null
        homeScreen = null
        selectionPreview = null
        catalogScroll = null
        nav.clear()
        typeButtons.clear()
        searchInput = null
        searchButton = null
        searchActions.clear()
        historyManage = null
        rankRefresh = null
        rankSubtitle = null
        collectionBack = null
        favoriteBadges.clear()
        favoriteStatus = null
        favoriteCheck = null
        homeUpdates = null
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
    }

    // 后台执行耗时任务；回到主线程前校验页面代次，避免旧请求覆盖新页面。
    private fun <T> work(
        action: () -> T,
        done: (T) -> Unit,
        failed: (Throwable) -> Unit,
        allowBackground: Boolean = false,
    ) {
        cancelWork()
        val ticket = generation
        val scope = RequestScope()
        workScope = scope
        workJob =
            io.submit {
                try {
                    val result = scope.run(action)
                    main.post {
                        val discard = {
                            if (result is java.io.Closeable) result.close()
                            Unit
                        }
                        if (isDestroyed || generation != ticket) discard()
                        else if (foreground || (allowBackground && backgroundPlaybackActive)) done(result)
                        else {
                            deferredWork?.discard?.invoke()
                            deferredWork = DeferredUi({ done(result) }, discard)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!isDestroyed && generation == ticket) {
                            if (foreground || (allowBackground && backgroundPlaybackActive)) failed(e)
                            else deferredWork = DeferredUi({ failed(e) })
                        }
                    }
                }
            }
    }

    private fun message(parent: LinearLayout, label: String) {
        parent.addView(text(label, 17f, muted).apply { setPadding(0, dp(28), 0, dp(18)) })
    }

    private fun error(parent: LinearLayout, problem: Throwable, retry: () -> Unit) {
        message(parent, "暂时无法加载，请稍后重试。")
        val detail = networkFailureReason(problem)
            ?: problem.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(160)
        if (detail.isNotBlank()) parent.addView(text(detail, 13f, muted))
        addButton(parent, "重试", onClick = retry).requestFocus()
    }

    // 导航按钮的点击入口：记录当前栏目状态，再切换到目标栏目。
    private fun switchTab(next: Int) {
        val keepNavigationFocus = nav.any { it.hasFocus() }
        if (tab == 7) {
            saveSearchDraft()
            continuousCatalog?.capture()?.let { catalogFocus = it.id }
        }
        leaveCollection()
        tabState[tab] = CatalogState(page, catalog, hasMore, ranking)
        tabFocus[tab] = catalogFocus
        if (next == 6) { settingsGroup = 0; settingsPositions[0] = 0 }
        tab = next
        val saved = tabState[next]
        page = saved?.page ?: 1
        catalog = saved?.items ?: emptyList()
        hasMore = saved?.hasMore ?: false
        ranking = saved?.ranking
        catalogFocus = tabFocus[next].orEmpty()
        showCatalog(load = ((next <= 2 || next == 7 && query.isNotBlank()) && catalog.isEmpty()), focusNav = keepNavigationFocus && next != 7 && next != 6)
        if (next == 7) tvSearchPanel?.entry()?.requestFocus()
        refreshAccountSection()
    }

    private fun switchContentType(type: ContentType) {
        if (hotContentType == type) return
        hotContentType = type
        collection = "hotMore"
        page = 1
        catalog = emptyList()
        hasMore = false
        ranking = null
        catalogFocus = ""
        showCatalog(load = true, focusType = true)
    }

    private fun leaveCollection() {
        if (collection == null) return
        collection = null
        collectionReturn?.let {
            page = it.page
            catalog = it.items
            hasMore = it.hasMore
            ranking = it.ranking
        }
        catalogFocus = collectionFocus
        collectionReturn = null
    }

    private fun showMoreHot() {
        if (collectionReturn == null) {
            collectionReturn = CatalogState(page, catalog, hasMore, ranking)
            collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        }
        collection = "hotMore"
        hotContentType = ContentType.COMIC
        page = 2
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showCollection(kind: String) {
        collectionReturn = CatalogState(page, catalog, hasMore, ranking)
        collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        collection = kind
        if (kind == "hot") hotContentType = ContentType.COMIC
        page = 1
        catalogFocus = ""
        showCatalog()
    }



    private fun isHistory() = tab == 4

    private fun isFavorites() = tab == 3

    private fun accountCatalog() = isHistory() || isFavorites() || tab == 5

    private fun refreshAccountSection() {
        if (!cloudAccount.signedIn) return
        if (isHistory()) cloudAccount.refreshHistory()
        if (isFavorites()) {
            cloudAccount.refreshFavorites()
            cloudAccount.refreshHistory()
        }
        if (tab == 5) {
            cloudAccount.refreshReservations()
            cloudAccount.refreshHistory()
        }
    }

    private fun mergedCloudProgress(id: String): CloudProgress? {
        val cloud = cloudAccount.progress(id) ?: return null
        val local = library.progress(id)
        return cloud.takeIf { local == null || it.updatedAt > local.updatedAt }
    }

    // 合并片单的卡片、预览与续播统一使用较新的观看进度。
    private fun collectionEpisodeTotal(series: Series): Int {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series.id) else null
        val update = if (tab != 5) library.favoriteUpdate(series.id) else null
        return maxOf(
                EpisodeSummary.total(series.badge),
                EpisodeSummary.total(cloud?.series?.badge.orEmpty()),
                EpisodeSummary.total(local?.series?.badge.orEmpty()),
                cloud?.episodeCount ?: 0,
                update?.total ?: 0,
            )
    }

    private fun collectionPreviewSeries(series: Series): Series {
        if (tab !in 3..5 || (tab == 5 && !reservationOnline)) return series
        val total = collectionEpisodeTotal(series)
        return if (total > 0) series.copy(badge = "共 $total 集") else series
    }

    private fun collectionEpisodeLabel(series: Series): String {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series.id) else null
        val update = if (tab != 5) library.favoriteUpdate(series.id) else null
        return EpisodeSummary.label(
            collectionEpisodeTotal(series),
            cloud?.episodeIndex ?: local?.episodeIndex,
            account = cloud != null,
            ready = cloudAccount.historyReady,
            loading = cloudAccount.historyLoading,
            markedWatched = cloud == null && library.watched(series.id),
            pending = tab == 5 && !reservationOnline,
            added = update?.added ?: 0,
        )
    }

    private fun localCatalog() = tab in 3..5 || (collection != null && collection != "hotMore")

    private fun localItems(): List<Series> =
        when (collection) {
            "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
            "later" -> library.later()
            "updates" ->
                library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
            "resume" ->
                library.history().filterNot { library.watched(it.series.id) }.map { it.series }
            else ->
                when {
                isFavorites() -> (library.favorites() + cloudAccount.favoriteState().rows.map { it.series }).distinctBy { it.id }
                isHistory() -> (library.history().map { it.series to it.updatedAt } +
                    cloudAccount.historyRows().map { it.series to it.updatedAt })
                    .sortedByDescending { it.second }.distinctBy { it.first.id }.map { it.first }
                    tab == 5 ->
                        cloudAccount.reservationState(reservationOnline).rows.map { it.series }
                    else -> library.history().map { it.series }
                }
        }

    // 内容页总入口：复用顶部导航，只替换当前栏目的内容。
    private fun showCatalog(
        load: Boolean = false,
        focusNav: Boolean = false,
        focusType: Boolean = false,
    ) {
        val loadRemote = load && !localCatalog()
        relatedSection = null
        detailTrail.clear()
        reservationFilters.clear()
        initialCatalogPending = false
        restoreStoppedPage = false
        pendingDetail = null
        // Never cache a new page number with the previous page's results while a request is
        // pending.
        if (loadRemote) {
            val cached =
                if (tab == 0 && page == 1 && collection == null) library.cachedHome(ContentType.COMIC) else null
            catalog = cached?.items ?: emptyList()
            hasMore = cached?.hasMore ?: false
            ranking = null
            homeFromCache = cached != null
        }
        invalidatePage()
        screen = "catalog"
        releaseCatalogViews()
        val shell = catalogShell?.takeIf { it.parent === root } ?: CatalogShell(
            this,
            phone = { anchor -> phoneConsole.show(anchor) },
            toggleTheme = {
                val next = TvStyle.toggleDarkMode(this)
                applySystemBars(false)
                catalogShell = null
                showCatalog(load = false, focusNav = false)
                Toast.makeText(this, "已切换：${next.label}", Toast.LENGTH_SHORT).show()
            },
            toggleOrientation = { toggleManualOrientation() },
        ) { next -> switchTab(next) }.also {
            baseContainer = null
            baseRotateBtn = null
            playerStage = null
            root.removeAllViews()
            root.background = TvVisual.backdrop(this)
            catalogShell = it
            applyCatalogShellInsets()
            root.addView(it, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            applyStageRotation()
        }
        shell.clearBody()
        shell.select(tab)
        syncOrientationButtons()
        nav.addAll(shell.navigation)
        val container = shell.body
        if (tab != 0 && tab != 8 && foreground && library.isLoaded && !favoriteMonitor.running)
            main.post { if (foreground && screen == "catalog") favoriteMonitor.check() }
        if (tab == 6) {
            val body = column()
            container.addView(body, lp(-1, 0).apply { weight = 1f })
            settings(body)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 8) {
            favoriteMonitor.stop()
            homeFeedIdentity = cloudAccount.recommendationIdentity
            if (cloudAccount.recommendationLoading) {
                container.addView(text("正在恢复账号推荐…", 18f, muted))
                if (focusNav) nav[8].requestFocus()
                return
            }
            val feed =
                HomeFeedScreen(
                    this,
                    homeFeedState,
                    listOf(nav[8]),
                    { openDetail(it, resume = true, fromHome = true) },
                    { series, anchor ->
                        if (cloudAccount.signedIn) accountFavoriteAction(series, anchor)
                        else {
                            library.toggle(series)
                            homeFeed?.refreshAccountLabel()
                            Toast.makeText(this, if (library.favorite(series.id)) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT).show()
                        }
                    },
                    { id -> if (cloudAccount.signedIn) cloudAccount.favoriteActionLabel(id)
                        else if (library.favorite(id)) "已收藏 · 本机" else "加入本机收藏" },
                    PublicFeedBackend(
                        playbackMaxQuality(),
                        account = cloudAccount.recommendationCredentials(),
                        startupCache = cloudAccount.recommendationStartupCache(),
                        recentSources = recentPlaybackSources,
                        safety = playbackSafety,
                        decoderMode = ::decoderMode,
                        qualityRecovery = qualityRecovery,
                        autoQualityDowngrade = library.autoQualityDowngrade,
                    ),
                    Media3TrialPlayback(this, library.playbackSpeed, library.frameMode, decoderRecovery) { library.videoDecoderMode },
                    autoPreview = library.homeAutoplay,
                    autoQualityDowngrade = library.autoQualityDowngrade,
                    decoderMode = ::decoderMode,
                    backgroundBusy = { gradualPreloader?.busy == true },
                    loadCover = ::loadCover,
                    related = ::showHomeRelated,
                    autoNext = library.autoNext,
                    restoreProgress = library::progress,
                    saveProgress = { progress, count, force ->
                        library.save(progress)
                        cloudAccount.upload(CloudProgress(progress.series, progress.episodeId,
                            progress.episodeIndex, progress.position, progress.duration, progress.updatedAt),
                            count, force || progress.completed || !foreground)
                    },
                )
            homeFeed = feed
            container.addView(feed, lp(-1, 0).apply { weight = 1f })
            feed.start(foreground, focusNav)
            return
        }
        if (tab == 2) {
            val ranks =
                RankingScreen(
                    this,
                    rankBrowser,
                    nav,
                    tvTools,
                    ::loadCover,
                    { item -> openDetail(item, false) },
                    { item, anchor -> quickActions(item, anchor) },
                    { board, done ->
                        // 榜单加载走独立并行通道：不与全局 work() 互相取消，快速切换
                        // 多个榜单时各自的读取都会完成并写入会话缓存。
                        rankWorker.submit {
                            val result = runCatching { repository.rankSnapshot(board) }
                            main.post {
                                if (isDestroyed) return@post
                                result.fold(
                                    { done(it, null) },
                                    { done(null, it.message ?: "网络暂不可用") },
                                )
                            }
                        }
                    },
                )
            rankingScreen = ranks
            container.addView(ranks, lp(-1, 0).apply { weight = 1f })
            ranks.start(load, focusNav)
            return
        }
        if (tab == 1) {

            val browser = DiscoveryScreen(
            this, discoveryBrowser, nav[tab], ::loadCover,
            { openDetail(it, false) }, ::quickActions,
            { selection, cursor, done ->
                work({ repository.filteredDiscovery(selection, cursor) },
                    { done(it, null) }, { done(null, it) })
            },
            )
            discoveryScreen = browser
            browser.setSideEntry(nav[1])
            container.addView(browser, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = browser.entry().id }
            browser.navigationChanged = { nav.forEach { it.nextFocusDownId = browser.entry().id } }
            browser.start(!focusNav)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 7) {
            val panel =
                TvSearchPanel(
                    this,
                    searchDraft ?: query,
                    library.searches().map { it.query },
                    nav[tab],
                    repository::searchSuggestions,
                    ::runSearch,

                )
            tvSearchPanel = panel
            searchEditState?.let { panel.restore(it) }
            if (query.isNotBlank()) { panel.resultTitle(query); panel.showResults() }
            searchInput = panel.input
            searchButton = panel.searchButton
            searchSuggestions = panel.suggestions
            panel.resultEntry = { continuousCatalog?.grid?.takeIf { catalog.isNotEmpty() } }
            container.addView(panel, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = panel.entry().id }
            if (query.isBlank()) {
                panel.results.addView(TvEmptyState(this, "想看什么？", "输入剧名或拼音，选择联想词或按搜索\n也可以用手机输入"), lp(-1, -1))
                panel.entry().requestFocus()
                return
            }
        } else if (tab > 2) {
            val personalTabs = row().apply { setPadding(0, dp(2), 0, dp(4)) }
            val sectionTabs = listOf(3 to "收藏", 4 to "观看历史", 5 to "预约").map { (index, label) ->
                val btn = button(label, index == tab) { switchTab(index) }.apply {
                    textSize = 14f
                    typeface = if (index == tab) TvStyle.serifBold else TvStyle.serif
                    minHeight = dp(38)
                }
                personalTabs.addView(btn, lp(0, -2).apply { weight = 1f; if (index < 5) rightMargin = dp(8) })
                btn
            }
            val headingUpTarget = sectionTabs.last().id
            container.addView(personalTabs)
            val actionStrip = row()
            val actionScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(actionStrip)
            }
            val heading = row().apply { setPadding(0, dp(4), 0, dp(4)) }
            heading.addView(
                text(
                        when (tab) {
                            3 -> "我的收藏"
                            4 -> "观看历史"
                            else -> "账户预约"
                        },
                        if (TvStyle.isNarrowWidth(this)) 18f else 21f,
                    )
                    .apply { typeface = TvStyle.serifBold },
                lp(-2, -2).apply { rightMargin = dp(10) },
            )
            if (isFavorites())
                favoriteCheck =
                    addButton(actionStrip, "检查更新") { favoriteMonitor.check(force = true) }
                        .apply { nextFocusUpId = headingUpTarget }
            if (isHistory() && library.history().isNotEmpty()) {
                historyManage =
                    addButton(actionStrip, "管理本机记录") {
                            val rows = library.history()
                            tvTools.choose(
                                "选择要管理的本机观看记录",
                                rows.map { it.series.title },
                                historyManage,
                                { index -> manageHistory(rows[index].series, historyManage) },
                                "清空本机记录",
                            ) {
                                tvTools.confirm(
                                    "清空本机观看记录",
                                    "只删除这台设备的观看进度，账户历史和本机收藏均保留。",
                                    historyManage,
                                ) {
                                    library.clearHistory()
                                    catalogFocus = ""
                                    showCatalog()
                                }
                            }
                        }
                        .apply { nextFocusUpId = headingUpTarget }
            }
            if (accountCatalog()) {
                historyManage =
                    addButton(
                            actionStrip,
                            if (!cloudAccount.signedIn) "登录红果"
                            else
                                when {
                                    isFavorites() -> "刷新收藏"
                                    isHistory() -> "刷新历史"
                                    else -> "刷新预约"
                                },
                        ) {
                            if (!cloudAccount.signedIn) cloudAccount.show()
                            else refreshAccountSection()
                        }
                        .apply { nextFocusUpId = headingUpTarget }
                addButton(actionStrip, "账号管理") { cloudAccount.show() }
                    .apply { nextFocusUpId = headingUpTarget }
            }
            heading.addView(actionScroll, lp(0, -2).apply { weight = 1f })
            container.addView(heading)
            if (tab == 3 || tab == 4) {
                val note = if (!cloudAccount.signedIn) "本机记录 · 登录后在这里合并显示账户记录"
                    else if (tab == 3) "本机与账户收藏已合并 · 相同剧集只显示一次 · ${cloudAccount.favoriteState().message}"
                    else "本机与账户历史已合并 · 按最近观看排序 · ${cloudAccount.historyStatus}"
                container.addView(text(note, 12f, muted).apply { maxLines = 2 })
            }
            if (tab == 5) {
                val state = cloudAccount.reservationState(reservationOnline)
                val filters = row().apply { setPadding(0, dp(2), 0, dp(4)) }
                for (online in listOf(true, false)) {
                    val category = cloudAccount.reservationState(online)
                    val count = if (category.loaded) category.rows.size.toString() else "—"
                    reservationFilters +=
                        addButton(
                                filters,
                                "${if(online) "已上线" else "待上线"} · $count",
                                reservationOnline == online,
                            ) {
                                reservationOnline = online
                                page = 1
                                catalogFocus = ""
                                showCatalog()
                            }
                            .apply { nextFocusUpId = historyManage!!.id }
                }
                filters.addView(
                    text(
                            "${cloudAccount.accountLabel} · ${state.message}\n每类读取最近 20 部预约，以下数量为当前已加载数",
                            12f,
                            muted,
                        )
                        .apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(10), 0, 0, 0)
                        },
                    lp(0, -2).apply { weight = 1f },
                )
                container.addView(filters)
                historyManage?.nextFocusDownId =
                    reservationFilters[if (reservationOnline) 0 else 1].id
                nav.forEach { it.nextFocusDownId = historyManage!!.id }
            }
        }
        val body = column()
        catalogBody = body
        (tvSearchPanel?.results ?: container).addView(body, lp(-1, 0).apply { weight = 1f })
        if (localCatalog()) {
            catalog = localItems()
            ranking = null
            page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
            hasMore = page * pageSize < catalog.size
        }
        if (loadRemote) {
            if (tab == 0) catalogGrid(body, focusNav, focusType, loading = true)
            else {
                message(body, "正在加载…")
                if (tvSearchPanel != null) tvSearchPanel?.entry()?.requestFocus()
                else if (focusType) typeButtons[hotContentType]?.requestFocus()
                else nav[tab].requestFocus()
            }
            val requestTab = tab
            val requestPage = page
            val requestQuery = query
            val requestType = if (collection == "hotMore") hotContentType else ContentType.COMIC
            work(
                {
                    val result =
                        when (requestTab) {
                            0 -> repository.home(requestPage, requestType)
                            2 -> repository.comicRanking(requestPage)
                            else -> repository.searchAll(requestQuery, requestPage)
                        }
                    result
                },
                { result ->
                    if (requestTab == 0 && requestPage == 1 && collection == null)
                        library.cacheHome(requestType, result.items, result.hasMore)
                    run {
                        catalog = result.items
                        hasMore = result.hasMore
                        ranking = result.ranking
                        val keepNav = nav.any { it.hasFocus() }
                        val keepType = typeButtons.values.any { it.hasFocus() }
                        val keepInput = searchInput?.hasFocus() == true
                        val keepSuggestion =
                            tvSearchPanel?.findFocus() ?: searchSuggestions?.findFocus()
                        rankSubtitle?.text =
                            ranking?.updatedText?.ifBlank { "来源：红果漫剧热播榜" } ?: "来源：红果漫剧热播榜"
                        val focusResults = submittedSearch == requestQuery &&
                            !keepNav &&
                            tvSearchPanel?.entry()?.hasFocus() == true
                        homeScreen?.capturePosition()?.let { homePosition = it; catalogFocus = it.focus }
                        body.removeAllViews()
                        catalogGrid(body, keepNav || focusNav, keepType || focusType)
                        if (submittedSearch == requestQuery) submittedSearch = null
                        if (focusResults && catalog.isNotEmpty()) continuousCatalog?.enter()
                        else if (keepInput) searchInput?.requestFocus()
                        else if (keepSuggestion != null) keepSuggestion.requestFocus()
                    }
                },
                { problem ->
                    if (requestTab == 0 && requestPage == 1 && collection == null) {
                        homeScreen?.showStatus(if (catalog.isEmpty()) "热门暂时无法加载，请稍后重新进入首页" else "")
                        return@work
                    }
                    catalog = emptyList()
                    hasMore = false
                    ranking = null
                    rankSubtitle?.text = "榜单加载失败"
                    if (problem is SearchSessionExpiredException) {
                        page = 1
                        catalogFocus = ""
                        Toast.makeText(this, "搜索结果已过期，已回到第 1 页刷新", Toast.LENGTH_LONG).show()
                        showCatalog(true)
                    } else {
                        body.removeAllViews()
                        addCollectionHeader(body)
                        error(body, problem) { showCatalog(true) }
                        searchSuggestions?.updateNavigation()
                        if (focusType) typeButtons[hotContentType]?.requestFocus()
                        else if (resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                    }
                },
            )
        } else catalogGrid(body, focusNav, focusType)
    }

    private fun addCollectionHeader(body: LinearLayout) {
        collectionBack = null
        if (collection != null) {
            val heading = row()
            collectionBack =
                addButton(heading, "‹ 返回首页") {
                        leaveCollection()
                        showCatalog()
                    }
                    .apply {
                        nextFocusUpId = id
                        nextFocusDownId = id
                    }
            if (collection != "hot" && collection != "hotMore") heading.addView(
                text(
                    when (collection) {
                        "later" -> "稍后看"
                        "updates" -> "收藏有更新"
                        else -> "接着看"
                    },
                    22f,
                )
            )
            if (collection == "hot" || collection == "hotMore") {
                typeButtons.clear()
                val selected = if (collection == "hot") ContentType.COMIC else hotContentType
                ContentType.entries.forEach { type ->
                    typeButtons[type] = addButton(heading, type.label, selected == type) { switchContentType(type) }
                        .apply { nextFocusUpId = id; nextFocusDownId = id }
                }
            }
            body.addView(heading)
        }
    }

    private fun catalogGrid(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean = false,
        loading: Boolean = false,
    ) {
        if (tab == 0 && page == 1 && collection == null) {
            renderHome(body, focusNav, focusType, loading)
            return
        }
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
        addCollectionHeader(body)
        catalogPageKey =
            "$tab:${collection.orEmpty()}:$page:$query:${if(accountCatalog()) cloudAccount.historyScope else 0}:$reservationOnline"
        if (tab == 7 && collection == null) {
            renderContinuousDiscovery(body, focusNav, focusType)
            return
        }
        val preview = SeriesPreview(this)
        selectionPreview = preview
        body.addView(preview)
        val scroll =
            ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                clipToPadding = false
            }
        catalogScroll = scroll
        val list = column()
        scroll.addView(list)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        var restoringScroll = true
        val displayed =
            if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
            else if (tab == 0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if (displayed.isEmpty()) {
            val empty =
                when {
                    tab == 1 -> if (query.isBlank()) "该分类暂无剧集，可切换题材或输入关键词搜索" else "没有找到相关剧集，换个关键词试试"
                    isFavorites() ->
                        if (!cloudAccount.signedIn) "暂无收藏，可在剧集详情中收藏，或登录后合并显示账户收藏"
                        else if (cloudAccount.favoriteState().loading) "正在读取账户收藏…"
                        else if (!cloudAccount.favoriteState().loaded) "账户收藏读取失败，请按上方刷新重试"
                        else "暂无收藏，可在剧集详情中收藏，或在手机收藏后刷新"
                    isHistory() ->
                        if (!cloudAccount.signedIn) "暂无观看历史，播放后会自动记录；登录后可合并显示账户历史"
                        else if (cloudAccount.historyLoading) "正在读取账户观看历史…"
                        else if (!cloudAccount.historyReady) "账户历史读取失败，请按上方刷新重试"
                        else "暂无观看历史，播放后会自动记录"
                    tab == 5 ->
                        if (!cloudAccount.signedIn) "登录红果账号后，在这里同步手机预约"
                        else if (cloudAccount.reservationState(reservationOnline).loading)
                            "正在读取预约记录…"
                        else if (!cloudAccount.reservationState(reservationOnline).loaded)
                            "预约读取失败，请按上方刷新预约重试"
                        else if (reservationOnline) "当前没有已上线的预约" else "当前没有待上线的预约"
                    else -> "本页没有更多内容"
                }
            preview.visibility = View.GONE
            message(list, if (loading) "正在加载推荐…" else empty)
            if (!loading && (isHistory() || isFavorites())) {
                addButton(list, "去首页看看") { switchTab(0) }
            }
            if ((tab <= 2 || localCatalog()) && page > 1)
                addButton(list, "上一页") {
                    page--
                    showCatalog(!localCatalog())
                }
            if ((tab <= 2 || localCatalog()) && hasMore)
                addButton(list, "下一页") {
                    page++
                    showCatalog(!localCatalog())
                }
            if (resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId = resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId = it.id }
            }
            if (focusType) typeButtons[hotContentType]?.requestFocus()
            else if (collectionBack != null && !focusNav) collectionBack?.requestFocus()
            else if (focusNav || resumeCards.isEmpty()) nav[tab].requestFocus()
            else resumeCards.first().requestFocus()
            return
        }
        val cards = mutableListOf<View>()
        val narrow = TvStyle.isNarrowWidth(this)
        val count = TvStyle.gridColumns(this)
        val gap = dp(if (narrow) 8 else 14)
        val availWidth = (resources.displayMetrics.widthPixels - safeLeft - safeRight - dp(if (narrow) 24 else 40)).coerceAtLeast(dp(240))
        val width = ((availWidth - gap * (count - 1)) / count)
        displayed.chunked(count).forEach { items ->
            val line = row()
            line.gravity = Gravity.TOP
            items.forEachIndexed { columnIndex, item ->
                val card = column()
                card.setPadding(dp(4), dp(4), dp(4), dp(6))
                focusStyle(card)
                card.contentDescription = item.title
                card.tag = item.id
                catalogCards[item.id] = card
                val position = if (tab == 2) ranking?.positions?.get(item.id) else null
                val artwork = FrameLayout(this)
                card.addView(
                    artwork,
                    lp(-1, ((width - dp(8)) / TvStyle.POSTER_ASPECT).roundToInt()),
                )
                val image =
                    ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                artwork.addView(image, FrameLayout.LayoutParams(-1, -1))
                loadCover(image, item.cover)
                cardImages[item.id] = image to item.cover
                if (tab == 2) {
                    val rankLabel = position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    artwork.addView(
                        text(rankLabel, 15f).apply {
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(8), dp(5), dp(8), dp(5))
                            background =
                                rounded(
                                    if ((position?.rank ?: Int.MAX_VALUE) <= 3) accent
                                    else Color.rgb(28, 31, 39)
                                )
                        },
                        FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START),
                    )
                    card.contentDescription =
                        "$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(
                    text(item.title, 14f).apply {
                        maxLines = 2
                        minLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(3), dp(5), dp(3), 0)
                    },
                    lp(-1, -2).apply { weight = 1f },
                )
                val cloud = if (isHistory()) mergedCloudProgress(item.id) else null
                val progress =
                    cloud?.let {
                        WatchProgress(
                            it.series,
                            it.episodeId,
                            it.episodeIndex,
                            it.position,
                            it.duration,
                            false,
                            it.updatedAt,
                        )
                    }
                        ?: if (isHistory() || collection == "resume") library.progress(item.id)
                        else null
                val summary =
                    when {
                        tab == 5 -> collectionEpisodeLabel(item) + "\n" + selectionStatus(item)
                        tab == 3 -> collectionEpisodeLabel(item)
                        tab == 4 ->
                            collectionEpisodeLabel(item) +
                                (progress?.let { " · ${formatTime(it.position)}" } ?: "")
                        tab == 2 -> position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
                        else -> item.badge
                    }
                val badge =
                    text(summary, 12f, if (tab == 2) accent else muted)
                        .apply {
                            maxLines = if (tab == 5) 3 else if (tab == 3 || tab == 4) 2 else 1
                            minLines = maxLines
                            minHeight =
                                dp(if (tab == 5) 45 else if (tab == 3 || tab == 4) 31 else 18)
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(3), 0, 0, 0)
                        }
                card.addView(badge, lp(-1, -2))
                if (isFavorites()) favoriteBadges[item.id] = badge
                card.setOnClickListener {
                    if (reservationNotice(item, card)) return@setOnClickListener
                    catalogFocus = item.id
                    openDetail(
                        item,
                        isHistory() ||
                            collection == "resume" ||
                            collection == "updates",
                        cloudProgress =
                            if (isHistory()) mergedCloudProgress(item.id) else null,
                    )
                }
                card.setOnLongClickListener {
                    catalogFocus = item.id
                    quickActions(item, card)
                    true
                }
                card.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_MENU) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            catalogFocus = item.id
                            quickActions(item, card)
                        }
                        true
                    } else false
                }
                card.setOnFocusChangeListener { _, focused ->
                    card.background = TvStyle.card(this, focused)
                    if (focused) {
                        catalogFocus = item.id
                        loadCover(image, item.cover)
                        preview.show(collectionPreviewSeries(item), selectionStatus(item))
                        if (!restoringScroll)
                            scroll.post {
                                scroll.smoothScrollTo(
                                    0,
                                    when {
                                        line.top < scroll.scrollY -> line.top
                                        line.bottom > scroll.scrollY + scroll.height ->
                                            if (line.height >= scroll.height) line.top
                                            else (line.bottom - scroll.height).coerceAtLeast(0)
                                        else -> scroll.scrollY
                                    },
                                )
                            }
                    }
                }
                // The row measures its tallest card, then stretches siblings to keep badges
                // aligned.
                line.addView(
                    card,
                    lp(width, -1).apply { if (columnIndex < count - 1) rightMargin = gap },
                )
                cards += card
            }
            list.addView(line, lp(-1, -2).apply { bottomMargin = dp(10) })
        }
        val paging = row()
        paging.gravity = Gravity.CENTER
        var prev: View? = null
        var next: View? = null
        if (tab <= 2 || localCatalog()) {
            prev =
                addButton(paging, "上一页") {
                        if (page > 1) {
                            page--
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = page > 1
                        isFocusable = page > 1
                        alpha = if (page > 1) 1f else .4f
                    }
            paging.addView(
                text(
                        if (localCatalog())
                            "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页"
                        else if (tab == 2 && ranking != null) "第 $page / ${ranking!!.totalPages} 页"
                        else "第 $page 页",
                        14f,
                        muted,
                    )
                    .apply { gravity = Gravity.CENTER },
                lp(dp(if (tab == 2) 135 else 95), dp(44)),
            )
            next =
                addButton(paging, "下一页") {
                        if (hasMore) {
                            page++
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = hasMore
                        isFocusable = hasMore
                        alpha = if (hasMore) 1f else .4f
                    }
            if (collection == "hot" && !hasMore && collectionReturn?.hasMore == true) {
                next =
                    addButton(paging, "下一批热门") {
                        showMoreHot()
                    }
            }
            list.addView(paging, lp(-1, dp(50)))
        }
        cards.forEachIndexed { index, card ->
            card.nextFocusLeftId = if (index % count == 0) nav[tab].id else cards[index - 1].id
            card.nextFocusRightId =
                if (index % count == count - 1 || index == cards.lastIndex) card.id
                else cards[index + 1].id
            card.nextFocusUpId =
                if (index < count)
                    (searchInput?.id
                        ?: collectionBack?.id
                        ?: reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id
                        ?: typeButtons[hotContentType]?.id
                        ?: rankRefresh?.id
                        ?: favoriteCheck?.id
                        ?: historyManage?.id
                        ?: resumeCards.getOrNull(minOf(index, 2))?.id
                        ?: nav[tab].id)
                else cards[index - count].id
            card.nextFocusDownId =
                if (index + count < cards.size) cards[index + count].id
                else if (index / count < cards.lastIndex / count) cards.last().id
                else
                    next?.takeIf { it.isFocusable }?.id
                        ?: prev?.takeIf { it.isFocusable }?.id
                        ?: card.id
        }
        nav.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: typeButtons[hotContentType]?.id
                    ?: rankRefresh?.id
                    ?: favoriteCheck?.id
                    ?: historyManage?.id
                    ?: cards.first().id
        }
        rankRefresh?.nextFocusDownId = cards.first().id
        historyManage?.nextFocusDownId =
            reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id ?: cards.first().id
        reservationFilters.forEach { it.nextFocusDownId = cards.first().id }
        favoriteCheck?.nextFocusDownId = cards.first().id
        collectionBack?.nextFocusDownId = cards.first().id
        typeButtons.values.forEach { it.nextFocusDownId = cards.first().id }
        resumeCards.forEachIndexed { index, v ->
            v.nextFocusDownId = cards[minOf(index, cards.lastIndex)].id
        }
        if (resumeCards.isNotEmpty())
            cards.take(count).forEachIndexed { index, v ->
                v.nextFocusUpId = resumeCards[minOf(index, resumeCards.lastIndex)].id
            }
        else
            homeUpdates?.let { updates ->
                updates.nextFocusUpId = typeButtons[hotContentType]?.id ?: nav[0].id
                updates.nextFocusDownId = cards.first().id
                cards.take(count).forEach { it.nextFocusUpId = updates.id }
            }
        typeButtons.values.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: resumeCards.firstOrNull()?.id
                    ?: homeUpdates?.id
                    ?: cards.first().id
        }
        searchInput?.nextFocusDownId = cards.first().id
        searchButton?.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id }
        if (focusType) typeButtons[hotContentType]?.requestFocus()
        else if (focusNav) nav[tab].requestFocus()
        else if (
            resumeCards.isNotEmpty() &&
                (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))
        )
            (resumeCards.firstOrNull { it.tag == catalogFocus } ?: resumeCards.first())
                .requestFocus()
        else cards[displayed.indexOfFirst { it.id == catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll = scrollPositions[catalogPageKey]
        scroll.post {
            if (catalogScroll !== scroll) return@post
            savedScroll?.let { scroll.scrollTo(0, it) }
            (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                val y =
                    when {
                        line.top < scroll.scrollY -> line.top
                        line.bottom > scroll.scrollY + scroll.height ->
                            if (line.height >= scroll.height) line.top
                            else line.bottom - scroll.height
                        else -> scroll.scrollY
                    }
                scroll.scrollTo(0, y.coerceAtLeast(0))
            }
            restoringScroll = false
        }
    }

    private fun renderContinuousDiscovery(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
    ) {
        val requestQuery = query
        continuousKey = requestQuery
        val upper = tvSearchPanel?.resultBackEntry() ?: searchInput ?: nav[tab]
        lateinit var browser: ContinuousCatalogView
        browser =
            ContinuousCatalogView(
                this,
                if (tvSearchPanel != null) TvStyle.searchColumns(this) else TvStyle.gridColumns(this),
                upper,
                { item, recycled ->
                    if (tvSearchPanel != null) {
                        val card = recycled as? SearchResultCard ?: SearchResultCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    } else {
                        val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    }
                },
                { item -> catalogFocus = item.id },
                { item ->
                    catalogFocus = item.id
                    openDetail(item, false)
                },
                { item, anchor ->
                    catalogFocus = item.id
                    quickActions(item, anchor)
                },
                {
                    val nextPage = page + 1
                    if (nextPage > 100) {
                        hasMore = false
                        browser.append(emptyList(), false)
                    } else
                        work(
                            { repository.searchAll(requestQuery, nextPage) },
                            { result ->
                                if (continuousCatalog === browser) {
                                    val seen = catalog.mapTo(HashSet()) { it.id }
                                    catalog = catalog + result.items.filter { seen.add(it.id) }
                                    page = nextPage
                                    hasMore = result.hasMore && page < 100
                                    browser.append(result.items, hasMore)
                                    if (tvSearchPanel?.showingResults == true && catalog.isEmpty() && hasMore && page < 5)
                                        browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
                                }
                            },
                            { problem ->
                                if (continuousCatalog === browser) {
                                    browser.fail(problem)
                                    if (problem is SearchSessionExpiredException)
                                        tvTools.confirm(
                                            "搜索结果已过期",
                                            "当前列表已保留，是否重新搜索？",
                                            browser.next,
                                        ) {
                                            runSearch(requestQuery)
                                        }
                                }
                            },
                        )
                },
            )
        if (tvSearchPanel != null) browser.useSearchPresentation()
        continuousCatalog = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        val position =
            catalogFocus
                .takeIf { it.isNotBlank() }
                ?.let { id ->
                    continuousPositions[continuousKey]?.takeIf { it.id == id }
                        ?: ContinuousCatalogView.Position(id, 0)
                }
        browser.show(catalog, hasMore && page < 100, position)
        if (tvSearchPanel?.showingResults == true && catalog.isEmpty() && hasMore && page < 5)
            browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
        nav.forEach { it.nextFocusDownId = searchInput?.id ?: upper.id }
        searchInput?.nextFocusDownId = browser.grid.id
        searchButton?.nextFocusDownId = browser.grid.id
        searchActions.forEach { it.nextFocusDownId = browser.grid.id }
        searchSuggestions?.updateNavigation()
        tvSearchPanel?.let { panel ->
            panel.updateNavigation()
            browser.setSideEntry(if (panel.showingResults) panel.resultBackEntry() else panel.middleEntry() ?: panel.entry())
            nav.forEach { it.nextFocusDownId = panel.entry().id }
        }
        if (focusNav) nav[tab].requestFocus()
        else if (focusType) upper.requestFocus() else browser.enter()
    }

    private fun reservationNotice(series: Series, anchor: View): Boolean {
        if (tab != 5) return false
        val row =
            cloudAccount.reservationState(reservationOnline).rows.firstOrNull {
                it.series.id == series.id
            } ?: return true
        if (row.online) return false
        tvTools.info(series.title, reservationDescription(row) + "\n上线后可在「已上线」中打开观看。", anchor)
        return true
    }

    /** Homepage overlay reuses the account reservation flow without changing detail pages. */
    private fun showHomeRelated(series: Series, anchor: View) {
        fun stillCurrent() = screen == "catalog" && tab == 8 && homeFeedState.current?.id == series.id
        Toast.makeText(this, "正在读取相关作品…", Toast.LENGTH_SHORT).show()
        work(
            { RelatedWorks.ordered(series, repository.related(series.id)) },
            { rows ->
                if (stillCurrent()) {
                    if (rows.isEmpty()) tvTools.info("相关剧集", "暂无相关剧集或可预约作品", anchor)
                    else tvTools.choose(
                        "${series.title} · 相关剧集",
                        rows.map { "${it.series.title} · ${if (it.upcoming) cloudAccount.reservationLabel(it) else "查看剧集"}" },
                        anchor,
                        { index ->
                            val chosen = rows[index]
                            if (!chosen.upcoming) openDetail(chosen.series, false)
                            else if (!cloudAccount.signedIn) cloudAccount.show()
                            else {
                                val accountScope = cloudAccount.historyScope
                                cloudAccount.reserve(chosen) { message ->
                                    if (stillCurrent() && accountScope == cloudAccount.historyScope)
                                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        covers = rows.map { it.series.cover },
                        loadCover = ::loadCover,
                    )
                }
            },
            { if (stillCurrent()) tvTools.choose("相关剧集读取失败", listOf("重试"), anchor, { showHomeRelated(series, anchor) }) },
        )
    }

    private fun reservationDescription(row: CloudReservation): String {
        if (row.online) return "已上线 · 可观看"
        if (row.publishText.isNotBlank()) return "待上线 · ${row.publishText}"
        return if (row.publishAt > 0)
            "待上线 · 预计 " +
                java.text
                    .SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(row.publishAt))
        else "待上线 · 上线时间暂未公布"
    }

    private fun selectionStatus(series: Series): String {
        if (tab == 5)
            return cloudAccount
                .reservationState(reservationOnline)
                .rows
                .firstOrNull { it.series.id == series.id }
                ?.let(::reservationDescription)
                .orEmpty()
        if (isHistory() && mergedCloudProgress(series.id) != null)
            return mergedCloudProgress(series.id)
                ?.let { "账号进度 · 第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                .orEmpty()
        val progress = library.progress(series.id)
        return listOf(
                if (library.favorite(series.id)) "已在本机收藏" else "",
                if (library.queued(series.id)) "稍后看" else "",
                if (library.watched(series.id)) "整剧已看完"
                else
                    progress
                        ?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                        .orEmpty(),
            )
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }

    private fun renderHome(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
        loading: Boolean,
    ) {
        homeUpdateCount = library.updatedFavorites()
        val preview = SeriesPreview(this)
        selectionPreview = preview
        val filter = nav[0]
        val shelves = homeShelves()
        val home =
            HomeScreen(
                this,
                filter,
                ::loadCover,
                { item, label ->
                    preview.show(
                        item,
                        if (label.startsWith("第 ")) selectionStatus(item)
                        else
                            listOf(label, selectionStatus(item))
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                    )
                },
                { item, resume -> openDetail(item, resume) },
                ::quickActions,
                { catalogFocus = it },
            )
        home.setSideEntry(nav[0])
        val resumeEntry = shelves.firstOrNull { it.key == "resume" }?.entries?.firstOrNull()
        val spotlightEntry = resumeEntry ?: shelves.firstOrNull { it.entries.isNotEmpty() }?.entries?.firstOrNull()
        spotlightEntry?.let { entry ->
            home.setLeadingSection(HomeSpotlight(this, entry.series, entry.label, resumeEntry != null, ::loadCover) { resume ->
                openDetail(entry.series, resume)
            })
        }
        homeScreen = home
        body.addView(home, lp(-1, 0).apply { weight = 1f })
        val hot = catalog.filterNot { it.id in library.hidden() }
        home.render(
            shelves,
            catalogFocus,
            !focusNav && !focusType,
            if (hasMore) {
                {
                    showMoreHot()
                }
            } else null,
            homePosition,
        )
        home.showStatus(if (loading && hot.isEmpty()) "正在加载热门…" else "")
        if (focusNav || focusType) nav[0].requestFocus()
        if (hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged = true
            body.post {
                android.util.Log.i(
                    "MowanDuanju",
                    "Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}",
                )
            }
        }
        if (launchStarted > 0) {
            val started = launchStarted
            launchStarted = 0
            body.post {
                android.util.Log.i(
                    "MowanDuanju",
                    "Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}",
                )
            }
        }
    }

    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent = library.history().filterNot { library.watched(it.series.id) }
        val updates = library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
        val later = library.later()
        val hidden = library.hidden()
        val hot = catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf(
                "resume",
                "接着看",
                recent.take(8).map { p ->
                    HomeScreen.Entry(
                        p.series,
                        "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",
                        true,
                        if (p.duration > 0) (p.position * 100 / p.duration).toInt().coerceIn(0, 100)
                        else null,
                    )
                },
                if (recent.size > 8) {
                    { showCollection("resume") }
                } else null,
            ),
            HomeScreen.Shelf(
                "updates",
                "收藏有更新",
                updates.take(8).map { HomeScreen.Entry(it, library.favoriteLabel(it.id), true) },
                if (updates.size > 8) {
                    { showCollection("updates") }
                } else null,
            ),
            HomeScreen.Shelf(
                "later",
                "稍后看",
                later.take(10).map { HomeScreen.Entry(it, "稍后看 · 长按管理") },
                if (later.size > 10) {
                    { showCollection("later") }
                } else null,
            ),
            HomeScreen.Shelf(
                "hot",
                "热门发现",
                hot.take(10).map { HomeScreen.Entry(it, it.badge.ifBlank { "查看剧集" }) },
                if (hot.size > 10) {
                    { showCollection("hot") }
                } else null,
            ),
        )
    }

    private fun refreshLibraryCards(changedId: String, removed: Boolean = false) {
        if (screen != "catalog") return
        val home = homeScreen
        if (home != null) {
            home.updateShelves(homeShelves(), requestFocus = true)
            home.refreshSelection()
            return
        }
        if (removed && (localCatalog() || tab == 0)) {
            val oldIds = catalogCards.keys.toList()
            val index = oldIds.indexOf(changedId).coerceAtLeast(0)
            if (localCatalog()) {
                catalog = localItems()
                page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
                hasMore = page * pageSize < catalog.size
            }
            val remaining =
                if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
                else catalog.filterNot { it.id in library.hidden() }
            catalogFocus =
                remaining
                    .getOrNull(index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)))
                    ?.id
                    .orEmpty()
            val y = catalogScroll?.scrollY ?: 0
            scrollPositions[catalogPageKey] = y
            artwork.cancelPage()
            favoriteBadges.clear()
            catalogBody?.let { body ->
                body.removeAllViews()
                catalogGrid(body, false)
            }
        } else {
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { selectionPreview?.show(collectionPreviewSeries(it), selectionStatus(it)) }
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { favoriteBadges[changedId]?.text = collectionEpisodeLabel(it) }
        }
    }

    private fun quickActions(series: Series, anchor: View) {
        if (reservationNotice(series, anchor)) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions +=
            (if (
                library.progress(series.id) != null ||
                    isHistory() && cloudAccount.progress(series.id) != null
            )
                "继续观看"
            else "直接播放") to
                {
                    openDetail(
                        series,
                        true,
                        cloudProgress =
                            if (isHistory()) mergedCloudProgress(series.id) else null,
                    )
                }
        actions += "查看剧集详情" to { openDetail(series) }
        actions +=
            cloudAccount.favoriteActionLabel(series.id) to { accountFavoriteAction(series, anchor) }
        actions +=
            (if (library.favorite(series.id)) "取消本机收藏" else "加入本机收藏") to
                {
                    val added = library.toggle(series)
                    Toast.makeText(this, if (added) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT)
                        .show()
                    refreshLibraryCards(
                        series.id,
                        !added && (isFavorites() || collection == "updates"),
                    )
                    if (added) favoriteMonitor.check()
                }
        actions += "查看完整标题" to { tvTools.info("完整标题", series.title, anchor) }
        if (isHistory() && library.progress(series.id) != null) actions += "管理本机观看记录" to { manageHistory(series, anchor) }
        tvTools.choose(
            series.title,
            actions.map { it.first },
            anchor,
            { actions[it].second() },
            compact = true,
        )
    }

    private fun detailFavoriteLabel(id: String): String =
        if (cloudAccount.signedIn) cloudAccount.favoriteActionLabel(id)
        else if (library.favorite(id)) "取消本机收藏" else "加入本机收藏"

    private fun accountFavoriteAction(series: Series, anchor: View?) {
        if (!cloudAccount.signedIn) {
            cloudAccount.show()
            return
        }
        if (cloudAccount.favoriteState().loading) {
            Toast.makeText(this, "账户收藏正在处理，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val pending = cloudAccount.favoriteNeedsRefresh(series.id)
        val add = cloudAccount.favoriteTarget(series.id)
        val scope = cloudAccount.historyScope
        val apply = {
            if (scope == cloudAccount.historyScope && cloudAccount.signedIn)
                cloudAccount.changeFavorite(series, add) { message ->
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
        }
        if (add || pending) apply()
        else tvTools.confirm("取消账户收藏", "将《${series.title}》从账户收藏中移除？", anchor, apply)
    }

    private fun refreshFavoriteLabels() {
        if (screen != "catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id, label) ->
            val value =
                catalog.firstOrNull { it.id == id }?.let(::collectionEpisodeLabel)
                    ?: return@forEach
            if (label.text.toString() != value) label.text = value
        }
        favoriteStatus?.text = favoriteMonitor.status
        favoriteCheck?.text = if (favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text = "收藏更新 ${library.updatedFavorites()} 部"
        val home = homeScreen
        if (
            screen == "catalog" &&
                tab == 0 &&
                page == 1 &&
                collection == null &&
                home != null &&
                library.updatedFavorites() != homeUpdateCount
        ) {
            // A stable resume key can be restored without moving the user's selection.
            if (
                !tvTools.showing &&
                    currentFocus?.tag?.toString()?.startsWith("resume:") == true
            ) {
                homeUpdateCount = library.updatedFavorites()
                home.updateShelves(homeShelves())
            } else {
                home.showStatus("收藏更新 ${library.updatedFavorites()} 部")
            }
        }
    }

    private fun accountSettingsLabel() =
        if (cloudAccount.signedIn) "当前已登录红果账户" else "当前未登录，可继续使用本机收藏与历史"

    // 分类与内容在横屏并列显示、在竖屏手机自动转为顶部四栏 + 全宽滚动面板，确保小屏不挤压。
    private fun settings(parent: LinearLayout) {
        val narrow = TvStyle.isNarrowWidth(this)
        parent.addView(Space(this), lp(1, dp(if (narrow) 6 else 14)))
        val layout = if (narrow) column() else row().apply { gravity = Gravity.TOP }
        parent.addView(layout, lp(-1, 0).apply { weight = 1f })
        val sidebar = if (narrow) row().apply { setPadding(0, 0, 0, dp(10)) } else column()
        if (narrow) layout.addView(sidebar, lp(-1, -2))
        else layout.addView(sidebar, lp(dp(166), -1).apply { rightMargin = dp(18) })
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = false }
        val content = column().apply {
            setPadding(dp(if (narrow) 14 else 20), dp(12), dp(if (narrow) 14 else 20), dp(14))
            background = TvVisual.panel(this@MainActivity)
        }
        scroll.addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        layout.addView(scroll, if (narrow) lp(-1, 0).apply { weight = 1f } else lp(0, -1).apply { weight = 1f })
        val categories = listOf("播放", "外观与操作", "账户", "关于应用")
        val shortLabels = listOf("播放", "外观", "账户", "关于")
        val entries = mutableListOf<View>()
        fun setting(label: String, action: () -> Unit): TextView {
            val view = SettingsValueView(this).apply {
                text = label
                textSize = 16f
                minimumHeight = dp(46)
                focusStyle(this)
                setPadding(dp(20), dp(8), dp(18), dp(8))
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused ->
                    background = TvVisual.row(this@MainActivity, focused)
                    invalidate()
                }
                setOnClickListener { action() }
            }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(4) })
            entries += view
            return view
        }
        fun toggle(label: String, checked: Boolean, change: (Boolean) -> Unit): LinearLayout {
            val view = row().apply {
                focusStyle(this)
                setPadding(dp(20), dp(11), dp(14), dp(11))
                minimumHeight = dp(46)
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused -> background = TvVisual.row(this@MainActivity, focused) }
            }
            view.addView(text(label, 15f), lp(0, -2).apply { weight = 1f })
            val control = SettingsSwitch(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (android.os.Build.VERSION.SDK_INT >= 23) thumbTintList = android.content.res.ColorStateList.valueOf(white)
                if (android.os.Build.VERSION.SDK_INT >= 23) trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, TvStyle.outline))
            }
            view.addView(control)
            view.setOnFocusChangeListener { _, focused ->
                view.background = TvVisual.row(this@MainActivity, focused)
                (view.getChildAt(0) as? TextView)?.setTextColor(TvVisual.primary)
                control.rowFocused = focused
            }
            fun describe() { view.contentDescription = "$label，${if (control.isChecked) "开启" else "关闭"}，按确定切换" }
            describe()
            view.setOnClickListener { control.isChecked = !control.isChecked; change(control.isChecked); describe() }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(8) })
            entries += view
            return view
        }
        lateinit var render: (Int) -> Unit
        val categoryIcons = listOf(R.drawable.ic_act_play, R.drawable.ic_nav_settings, R.drawable.ic_nav_mine, R.drawable.ic_badge_star)
        val buttons = categories.mapIndexed { index, title ->
            button(if (narrow) shortLabels[index] else title, onClick = {
                if (settingsGroup != index) render(index)
                if (!narrow) settingsRows.getOrNull(settingsPositions[index].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
            }).apply {
                tag = "settings-category-$index"
                contentDescription = title
                minHeight = dp(if (narrow) 40 else 50)
                gravity = if (narrow) Gravity.CENTER else Gravity.CENTER_VERTICAL
                if (!narrow) {
                    compoundDrawablePadding = dp(10)
                    val catIcon = FutureIcons.drawable(
                        this@MainActivity,
                        categoryIcons[index],
                        dp(19),
                        if (settingsGroup == index) TvStyle.accent else TvStyle.muted,
                    )
                    setCompoundDrawablesWithIntrinsicBounds(catIcon, null, null, null)
                }
                typeface = TvStyle.serifBold
                textSize = if (narrow) 13.5f else 15f
                setPadding(dp(if (narrow) 8 else 16), dp(8), dp(if (narrow) 8 else 14), dp(8))
                if (narrow) sidebar.addView(this, lp(0, -2).apply { weight = 1f; if (index < categories.lastIndex) rightMargin = dp(6) })
                else sidebar.addView(this, lp(-1, -2).apply { bottomMargin = dp(8) })
                setOnFocusChangeListener { _, focused ->
                    if (focused) render(index)
                    background = TvVisual.row(this@MainActivity, focused, settingsGroup == index, category = true)
                    val active = focused || settingsGroup == index
                    setTextColor(if (active) TvVisual.focusedValue else muted)
                    (compoundDrawables[0] as? FutureIcons.CrispIconDrawable)?.tintColor =
                        if (active) TvStyle.accent else muted
                    TvStyle.focusAnimate(this, focused, 1.035f)
                }
            }
        }
        settingsSidebar = buttons
        render = { index ->
            settingsGroup = index
            entries.clear()
            settingsAccountStatus = null
            content.removeAllViews()
            scroll.scrollTo(0, 0)
            content.addView(text(categories[index], 20f).apply { setTypeface(null, Typeface.BOLD) })
            content.addView(View(this).apply { setBackgroundColor(TvStyle.outline) }, lp(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            when (index) {
                0 -> {
                    lateinit var qualityButton: TextView
                    qualityButton = setting("默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton, false) }
                    toggle("自动降低清晰度", library.autoQualityDowngrade) { setAutoQualityDowngrade(it, false) }
                    content.addView(text("关闭后保持所选清晰度；片源不足时使用最高可用档，播放失败时可手动切换清晰度或解码方式。", 14f, muted))
                    lateinit var speed: TextView
                    speed = setting("默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(speed, false) }
                    lateinit var danmaku: TextView
                    danmaku = setting("弹幕设置") { social.settings(danmaku) }
                    lateinit var frame: TextView
                    frame = setting("画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame, false) }
                    lateinit var rotationButton: TextView
                    rotationButton = setting("画面旋转  ·  ${library.videoRotation}°") { showRotationPicker(rotationButton) }
                    toggle("竖屏播放", library.portraitPlayback) { library.portraitPlayback = it }
                    toggle("后台声音播放", library.backgroundAudio) { library.backgroundAudio = it }
                        .isFocusableInTouchMode = false
                    lateinit var decoder: TextView
                    decoder = setting("解码方式  ·  ${library.videoDecoderMode.label}") { showVideoDecoderPicker(decoder, false) }
                    lateinit var route: TextView
                    route = setting("播放线路  ·  ${library.playbackRoute.label}") { showRoutePicker(route, false) }
                    toggle("常驻播放进度", library.alwaysShowProgress) { library.alwaysShowProgress = it }
                    toggle("显示网速", library.showNetworkSpeed) { library.showNetworkSpeed = it }
                    toggle("自动连播", library.autoNext) { library.autoNext = it }
                    toggle("跨季自动连播（需开启自动连播）", library.seasonAutoplay) { library.seasonAutoplay = it }
                    toggle("看完整部后自动接相关剧单下一部（需开启自动连播）", library.seriesAutoplay) { library.seriesAutoplay = it }
                }
                1 -> {
                    lateinit var theme: TextView
                    theme = setting("界面主题  ·  ${TvStyle.currentThemeSummary()}") {
                        val themeOptions = listOf("跟随系统（默认）") + TvStyle.themes.map { it.label }
                        val selectedIdx = if (TvStyle.followingSystem) 0 else TvStyle.themes.indexOf(TvStyle.current) + 1
                        tvTools.choose("界面主题", themeOptions, theme, { choice ->
                            if (choice == 0) TvStyle.selectSystem(this)
                            else TvStyle.select(this, TvStyle.themes[choice - 1])
                            applySystemBars(false)
                            catalogShell = null
                            showCatalog()
                        }, selected = selectedIdx)
                    }
                    val labels = listOf("首页", "找剧", "排行榜", "收藏", "观看历史", "账户预约", "设置", "搜索", "随心看")
                    lateinit var startup: TextView
                    startup = setting("启动页面  ·  ${labels[library.startupPage]}") {
                        tvTools.choose("启动页面", labels, startup, { choice ->
                            library.startupPage = choice
                            startup.text = "启动页面  ·  ${labels[choice]}"
                        }, selected = library.startupPage)
                    }
                    toggle("随心看自动播放", library.homeAutoplay) { library.homeAutoplay = it }
                    val clocks = listOf("关闭", "操作时显示", "始终显示")
                    lateinit var clock: TextView
                    clock = setting("播放时钟  ·  ${clocks[library.clockMode]}") {
                        tvTools.choose("播放时钟", clocks, clock, { choice ->
                            library.clockMode = choice
                            clock.text = "播放时钟  ·  ${clocks[choice]}"
                        }, selected = library.clockMode)
                    }
                }
                2 -> {
                    content.addView(text(accountSettingsLabel(), 15f, muted).apply {
                        settingsAccountStatus = this
                        setPadding(0, 0, 0, dp(14))
                    })
                    setting("登录与账户管理") { cloudAccount.show() }
                    setting("局域网遥控 · 扫码配对") { phoneConsole.show(null) }
                }
                3 -> {
                    lateinit var about: TextView
                    about = setting("关于魔丸短剧") {
                        tvTools.info("关于魔丸短剧", "魔丸短剧 · 手机水墨典藏版\n版本：${BuildConfig.VERSION_NAME}\n\n专为手机与折叠屏打造的新中式水墨短剧播放器，默认跟随系统深浅色，支持长按 2×/3× 倍速、上下滑切集与大屏无缝旋转。", about)
                    }
                    lateinit var license: TextView
                    license = setting("开源许可") {
                        tvTools.info("开源许可", "本应用采用 GPL-3.0 开源许可发布。\n\n主要开源组件：\nAndroidX Core / Media3：Apache-2.0\nKotlin / OkHttp / ZXing：Apache-2.0\nBouncy Castle：MIT", license)
                    }
                }
            }
            settingsRows = entries.toList()
            settingsRows.forEachIndexed { position, view ->
                view.nextFocusLeftId = buttons[index].id
                view.nextFocusRightId = view.id
                view.nextFocusUpId = settingsRows.getOrNull(position - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = settingsRows.getOrNull(position + 1)?.id ?: view.id
                val paint = view.onFocusChangeListener
                view.setOnFocusChangeListener { target, focused ->
                    paint?.onFocusChange(target, focused)
                    if (focused) settingsPositions[index] = position
                }
            }
            buttons.forEachIndexed { category, view ->
                view.nextFocusRightId = settingsRows[settingsPositions[index].coerceAtMost(settingsRows.lastIndex)].id
                view.nextFocusUpId = buttons.getOrNull(category - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = buttons.getOrNull(category + 1)?.id ?: view.id
                val active = view.hasFocus() || category == index
                view.background = TvVisual.row(this@MainActivity, view.hasFocus(), category == index, category = true)
                view.setTextColor(if (active) TvVisual.focusedValue else muted)
                (view.compoundDrawables[0] as? FutureIcons.CrispIconDrawable)?.tintColor =
                    if (active) TvStyle.accent else muted
            }
            nav.forEach { it.nextFocusDownId = buttons[index].id }
        }
        render(settingsGroup)
        if (!narrow) {
            parent.addView(text("↑↓ 选择  ·  → 进入选项  ·  ← 返回分类  ·  返回：分类 / 导航", 12f, muted).apply { setPadding(0, dp(10), 0, 0) })
        }
        settingsRows.getOrNull(settingsPositions[settingsGroup].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
    }

    private fun saveSearchDraft() {
        (searchInput as? EditText)?.let { searchDraft = it.text.toString() }
    }

    private fun clearSearch() {
        query = ""
        searchDraft = ""
        page = 1
        catalog = emptyList()
        hasMore = false
        catalogFocus = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput?.windowToken, 0)
        showCatalog(load = false)
    }

    // 统一接收键盘、历史等来源的搜索词，保存历史并重置到第一页。
    private fun runSearch(value: String) {
        val clean = value.trim().take(80)
        if (clean.isEmpty()) {
            clearSearch()
            return
        }
        (searchInput as? EditText)?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
        library.rememberSearch(clean, ContentType.SHORT)
        searchEditState = tvSearchPanel?.capture()
        searchDraft = clean
        query = clean
        submittedSearch = clean
        tab = 7
        page = 1
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showSearchHistory(anchor: View) {
        val history = library.searches().distinctBy { it.query }
        if (history.isEmpty()) {
            tvTools.info("搜索历史", "搜索过的剧名会保存在这里，最多保留 20 条。", anchor)
            return
        }
        tvTools.choose(
            "搜索历史",
            history.map { it.query },
            anchor,
            { index -> runSearch(history[index].query) },
            "清空历史",
        ) {
            tvTools.confirm("清空搜索历史", "清除本机保存的搜索词？", anchor) { library.clearSearches() }
        }
    }

    private fun manageHistory(series: Series, anchor: View?) {
        tvTools.choose(
            series.title,
            listOf("继续观看", if (library.watched(series.id)) "恢复未看状态" else "标记整剧已看", "删除这条记录"),
            anchor,
            { index ->
                when (index) {
                    0 -> openDetail(series, true)
                    1 -> {
                        library.setWatched(series.id, !library.watched(series.id))
                        catalogFocus = series.id
                        showCatalog()
                    }
                    2 ->
                        tvTools.confirm("删除本机观看记录", "删除《${series.title}》的本机观看进度？收藏会保留。", anchor) {
                            library.removeHistory(series.id)
                            showCatalog()
                        }
                }
            },
        )
    }

    // 作品详情入口：衔接来源页面、详情数据与后续观看操作。
    private fun openDetail(
        series: Series,
        resume: Boolean = false,
        autoplay: Boolean = true,
        cloudProgress: CloudProgress? = null,
        fromRelated: Boolean = false,
        fromHome: Boolean = false,
        fromPhone: Boolean = false,
    ) {
        val trial = if (fromHome && resume) homeFeed?.currentPlayback(series.id) else null
        val trialEpisodeId = trial?.episodeId
        val trialSource = trial?.video?.preparedSource()
        val trialCapturedAt = android.os.SystemClock.elapsedRealtime()
        val trialMaxQuality = trialSource?.let { playbackMaxQuality(trialEpisodeId) }
        if (!fromRelated) detailTrail.clear()
        suppressedNextSeriesId = null
        relatedSection = null
        val accountScope = cloudAccount.historyScope
        detailCloudScope = accountScope
        detailCloudProgress =
            cloudProgress ?: if (!resume || fromHome) cloudAccount.progress(series.id) else null
        pendingDetail = series
        detailAutoplay = autoplay
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        homePlayback = fromHome
        phonePlayback = fromPhone
        directPlayback = resume && !fromHome
        detail = null
        synopsisExpanded = false
        val body = base(series.title)
        message(body, "正在加载剧集…")
        work(
            { repository.detail(series.id) },
            { result ->
                detail = result
                library.observeFavorite(
                    series.id,
                    result.episodes.size,
                    System.currentTimeMillis(),
                    acknowledge = true,
                )
                if (
                    cloudProgress != null &&
                        (accountScope != cloudAccount.historyScope || !cloudAccount.signedIn)
                ) {
                    showCatalog()
                    return@work
                }
                val progress = detailProgress(result, preferCloud = cloudProgress != null)
                val target =
                    ResumePlayback.target(
                        result.episodes,
                        progress?.episodeId,
                        progress?.position ?: 0,
                        progress?.completed == true,
                    )
                episodeIndex = target.index
                group = episodeIndex / 20
                if (!resume) {
                    showDetail(false)
                    return@work
                }
                val episodeId = result.episodes.getOrNull(target.index)
                if (trial != null && trialSource != null && episodeId != null && episodeId == trialEpisodeId &&
                    trialMaxQuality == playbackMaxQuality(episodeId) &&
                    qualityRecovery.accepts(episodeId, trial.track) &&
                    acceptsPlaybackTrack(trial.track, playbackSafety, decoderMode(episodeId), decoderScope(episodeId), library.autoQualityDowngrade) &&
                    android.os.SystemClock.elapsedRealtime() - trialCapturedAt in 0..15_000
                ) {
                    cancelPrefetch()
                    val key = "$episodeId:$trialMaxQuality"
                    val opened = OpenedStream(trialSource.open(repository.http), trial.rendition, trial.tiers, trial.track)
                    preparedNext.complete(preparedNext.begin(key), key, opened)
                }
                playEpisode(target.index, target.position, autoplay = detailAutoplay)
            },
            { problem ->
                error(body, problem) {
                    if (cloudProgress != null && accountScope != cloudAccount.historyScope)
                        showCatalog()
                    else openDetail(series, resume, detailAutoplay, cloudProgress, fromRelated, fromHome, fromPhone)
                }
            },
        )
    }

    private fun detailProgress(data: Detail, preferCloud: Boolean = false): WatchProgress? =
        ResumePlayback.progress(
            data,
            library.progress(data.series.id),
            detailCloudProgress?.takeIf {
                cloudAccount.signedIn && detailCloudScope == cloudAccount.historyScope
            },
            preferCloud,
        )

    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        val data = detail ?: return showCatalog()
        val body = base("剧集详情")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val content = column()
        scroll.addView(content)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        val narrow = TvStyle.isNarrowWidth(this)
        val hero = column().apply {
            setPadding(dp(if (narrow) 14 else 22), dp(if (narrow) 14 else 18), dp(if (narrow) 14 else 22), dp(if (narrow) 14 else 18))
            background = TvVisual.heroStage(this@MainActivity)
            TvStyle.roundClip(this, 14f)
            clipChildren = false
            clipToPadding = false
        }
        val heroTop = row().apply { gravity = Gravity.TOP }
        val posterWrap = FrameLayout(this).apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = TvStyle.shape(this@MainActivity, TvStyle.withAlpha(TvStyle.raised, 210), TvStyle.withAlpha(TvStyle.accentSecondary, 185), radius = 10)
            elevation = dp(8).toFloat()
        }
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(TvStyle.withAlpha(TvStyle.surface, 180))
            TvStyle.roundClip(this, 8f)
        }
        posterWrap.addView(image, FrameLayout.LayoutParams(-1, -1))
        val posterW = dp(if (narrow) 94 else 132)
        heroTop.addView(
            posterWrap,
            lp(posterW, (posterW / TvStyle.POSTER_ASPECT).roundToInt()).apply {
                rightMargin = dp(if (narrow) 14 else 24)
            },
        )
        loadCover(image, data.series.cover)
        val info = column()
        heroTop.addView(info, lp(0, -2).apply { weight = 1f })
        hero.addView(heroTop, lp(-1, -2))
        info.addView(
            text(data.series.title, if (narrow) 19f else 25f).apply {
                typeface = TvStyle.serifBold
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        info.addView(
            text("${data.episodes.size} 集  ·  ${data.series.tags}", if (narrow) 12.5f else 13.5f, TvStyle.muted).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, dp(6))
            }
        )
        val description = data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis =
            text(description, if (narrow) 13f else 14f, muted).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                maxLines = if (synopsisExpanded) 20 else 2
                ellipsize = TextUtils.TruncateAt.END
            }
        info.addView(synopsis)
        var production: Producer? = null
        var retryProducer: () -> Unit = {}
        lateinit var producerButton: TextView
        val actions = row()
        actions.setPadding(0, dp(12), 0, 0)
        val secondary = row()
        val secondaryHost: View = if (narrow) {
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                setPadding(0, dp(8), 0, 0)
                addView(secondary)
            }
        } else {
            secondary.apply { setPadding(0, dp(8), 0, 0) }
        }
        val progress = detailProgress(data)
        val resumeIndex =
            progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 } } ?: 0
        val watched = library.watched(data.series.id)
        val continueTarget =
            ResumePlayback.target(
                data.episodes,
                progress?.episodeId,
                progress?.position ?: 0,
                progress?.completed == true,
            )
        val play =
            addButton(
                actions,
                if (watched) "▶ 重新观看"
                else if (progress != null) "▶ 继续第 ${continueTarget.index+1} 集" else "▶ 开始观看",
            ) {
                val current = detailProgress(data)
                val target =
                    ResumePlayback.target(
                        data.episodes,
                        current?.episodeId,
                        current?.position ?: 0,
                        current?.completed == true,
                    )
                playEpisode(if (watched) 0 else target.index, if (watched) 0 else target.position)
            }.apply {
                typeface = TvStyle.serifBold
                setTextColor(TvStyle.onAccent)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = TvStyle.primaryButton(this@MainActivity, false)
                setOnFocusChangeListener { _, focused ->
                    background = TvStyle.primaryButton(this@MainActivity, focused)
                    TvStyle.focusAnimate(this, focused, 1.04f)
                }
            }
        if (narrow) {
            play.layoutParams = lp(0, -2).apply { weight = 1f; rightMargin = dp(8) }
        }
        lateinit var detailComments: TextView
        detailComments =
            addButton(actions, "评论 · 第 ${episodeIndex+1} 集") { social.showComments(detailComments) }
        accountFavoriteButton =
            addButton(secondary, detailFavoriteLabel(data.series.id)) {
                if (cloudAccount.signedIn) {
                    accountFavoriteAction(data.series, accountFavoriteButton)
                } else {
                    favoriteMonitor.stop()
                    val saved = library.toggle(data.series)
                    if (saved)
                        library.observeFavorite(
                            data.series.id,
                            data.episodes.size,
                            System.currentTimeMillis(),
                            acknowledge = true,
                        )
                    accountFavoriteButton?.text = detailFavoriteLabel(data.series.id)
                }
            }
        lateinit var synopsisButton: TextView
        synopsisButton =
            addButton(secondary, if (synopsisExpanded) "收起简介" else "完整简介") {
                val previousScroll = scroll.scrollY
                synopsisExpanded = !synopsisExpanded
                synopsis.maxLines = if (synopsisExpanded) 20 else 2
                synopsisButton.text = if (synopsisExpanded) "收起简介" else "完整简介"
                scroll.post { scroll.scrollTo(0, previousScroll) }
            }
        producerButton = addButton(secondary, "制作方 · 正在读取…") {
            val producer = production
            if (producer == null) retryProducer()
            else {
                producerDialog?.close()
                producerDialog = ProducerWorksDialog(this, repository, producer, data.series, producerButton, ::loadCover) { target ->
                    if (target.id != data.series.id) {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(DetailVisit(data, episodeIndex, group, detailCloudProgress, detailCloudScope))
                        openDetail(target, fromRelated = true)
                    }
                }
            }
        }
        producerButton.textSize = 13f
        producerButton.isEnabled = false
        if (narrow) {
            hero.addView(actions, lp(-1, -2))
            hero.addView(secondaryHost, lp(-1, -2))
        } else {
            info.addView(actions)
            info.addView(secondaryHost)
        }
        content.addView(hero)
        content.addView(text("选集分组 · 共 ${data.episodes.size} 集", 12.5f, muted).apply {
            typeface = TvStyle.serifBold
            setPadding(0, dp(12), 0, dp(6))
        })
        group = group.coerceIn(0, data.episodes.lastIndex / 20)
        val selector = EpisodeSelectorView(
            this, data.episodes.size, episodeIndex, group, resumeIndex, progress?.completed == true,
            onGroup = { index ->
                group = index
                showDetail(true)
                root.findViewWithTag<View>("episode-group-$index")?.requestFocus()
            },
            onJump = { focused, anchor ->
                tvTools.episodePicker(data.episodes.size, focused, anchor, ::playSelectedEpisode)
            },
            onSelect = ::playSelectedEpisode,
            columns = TvStyle.episodeColumns(this),
            touchMode = true,
        )
        content.addView(selector)
        val groupButtons = selector.groupButtons
        val jump = selector.jump
        val episodes = selector.episodes
        val primary = listOf(play, detailComments)
        play.setTextColor(TvStyle.onAccent)
        val secondaryActions = listOf(accountFavoriteButton!!, synopsisButton)
        secondaryActions.forEach {
            it.textSize = 13f
            it.setTextColor(muted)
        }
        producerButton.nextFocusDownId = play.id
        primary.forEachIndexed { i, v ->
            v.nextFocusUpId = producerButton.id
            v.nextFocusLeftId = primary.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = primary.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = secondaryActions[minOf(i, secondaryActions.lastIndex)].id
        }
        secondaryActions.forEachIndexed { i, v ->
            v.nextFocusUpId = primary[minOf(i, primary.lastIndex)].id
            v.nextFocusLeftId = secondaryActions.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = secondaryActions.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = groupButtons[group].id
        }
        groupButtons.forEachIndexed { index, item ->
            item.nextFocusLeftId = groupButtons.getOrNull(index - 1)?.id ?: item.id
            item.nextFocusRightId = groupButtons.getOrNull(index + 1)?.id ?: jump.id
            item.nextFocusUpId = secondaryActions.first().id
            item.nextFocusDownId = episodes.firstOrNull()?.id ?: item.id
        }
        jump.nextFocusLeftId = groupButtons.last().id
        jump.nextFocusUpId = secondaryActions.last().id
        jump.nextFocusDownId = episodes.firstOrNull()?.id ?: jump.id
        episodes.take(10).forEach { it.nextFocusUpId = groupButtons[group].id }
        lateinit var section: RelatedWorksView
        fun loadRelated(force: Boolean = false) {
            section.loading()
            work(
                {
                    val related = runCatching { repository.related(data.series.id, force) }
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                    related to runCatching { repository.producer(data.series.id) }
                },
                { (related, credit) ->
                    related.fold({ section.show(RelatedWorks.ordered(data.series, it)) }, { section.failed() })
                    credit.fold({ producer ->
                        production = producer
                        producerButton.text = producer?.let { "制作方：${it.name} · 查看作品 ›" } ?: "制作方：暂无资料"
                        producerButton.isEnabled = producer != null
                    }, {
                        producerButton.text = "制作方资料读取失败 · 重试"
                        producerButton.isEnabled = true
                    })
                },
                { section.failed(); producerButton.text = "制作方资料读取失败 · 重试"; producerButton.isEnabled = true },
            )
        }
        section =
            RelatedWorksView(
                this,
                episodes,
                ::loadCover,
                cloudAccount::reservationLabel,
                { related, anchor ->
                    if (related.upcoming) {
                        if (!cloudAccount.signedIn) cloudAccount.show()
                        else {
                            val scope = cloudAccount.historyScope
                            cloudAccount.reserve(related) { message ->
                                if (screen == "detail" && detail?.series?.id == data.series.id &&
                                    scope == cloudAccount.historyScope)
                                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(
                            DetailVisit(
                                data,
                                episodeIndex,
                                group,
                                detailCloudProgress,
                                detailCloudScope,
                            )
                        )
                        openDetail(related.series, fromRelated = true)
                    }
                },
                { loadRelated(true) },
            )
        retryProducer = { loadRelated(true) }
        relatedSection = section
        content.addView(section)
        if (cloudAccount.signedIn && cloudAccount.reservationState(false).message == "尚未读取预约记录")
            cloudAccount.refreshReservations()
        loadRelated()
        if (
            cloudAccount.signedIn &&
                !cloudAccount.favoriteState().loaded &&
                !cloudAccount.favoriteState().loading
        )
            cloudAccount.refreshFavorites()
        if (focusEpisode)
            episodes
                .getOrNull((episodeIndex - group * 20).coerceIn(0, episodes.lastIndex))
                ?.requestFocus()
        else play.requestFocus()
    }

    // 正式播放入口：准备指定剧集的播放资源与播放器状态。
    private fun playEpisode(
        index: Int,
        position: Long = 0,
        autoplay: Boolean = true,
        recovering: Boolean = false,
        autoDowngrade: Boolean = false,
        automaticNext: Boolean = false,
        recreateView: Boolean = false,
    ) {
        stopLongPressBoost()
        softBrowseRotate90 = false
        val keepOverlayHidden = screen == "player" && !panel && hud.visibility != View.VISIBLE
        val restoreControls = automaticNext && panel && !playError
        val restoreTouchControls = touchControls
        val restoreControlTag = if (restoreControls) controls.findFocus()?.tag else null
        if (automaticNext) {
            if (pendingEpisodeTarget != null) return
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        } else {
            automaticEpisodeFrom = -1
            automaticEpisodeAt = -1L
        }
        cancelEpisodeSwitch()
        cancelNextSeason()
        seasonSuppressed = false
        social.reset()
        val data = detail ?: return
        if (nextSeriesFor != null && nextSeriesFor != data.series.id) cancelNextSeries()
        var playbackStarted = android.os.SystemClock.elapsedRealtime()
        val keepRecoveryStatus = recovering || (screen == "player" && playError && index == episodeIndex)
        val reuse =
            screen == "player" && player != null && playerView != null && playerStage?.parent === root &&
                (!playError || recovering) && !recreateView &&
                ((playerView?.videoSurfaceView is TextureView) == needsTextureSurface())
        library.setWatched(data.series.id, false)
        val selectedIndex = index.coerceIn(0, data.episodes.lastIndex)
        if (
            position == 0L &&
                autoplay &&
                !recovering &&
                !playError &&
                queuedEpisode == selectedIndex &&
                queuedNext != null &&
                player?.hasNextMediaItem() == true
        ) {
            requestedAutoplay = true
            pausedForLifecycle = false
            player?.seekToNextMediaItem()
            player?.play()
            return
        }
        val requestedId = data.episodes[selectedIndex]
        val requestedQuality = requestedPlaybackQuality(requestedId)
        val maxQuality = qualityRecovery.maximum(requestedId, requestedQuality)
        val prepareKey = "$requestedId:$maxQuality"
        val failureScope = decoderScope(requestedId)
        val selectedDecoderMode = decoderMode(requestedId)
        // Retain a nearly completed prefetch while keeping most of the foreground deadline available.
        val pending =
            if (position == 0L && !recovering) claimPendingPreparation(prepareKey) else null
        val prefetched =
            if (!recovering && pending == null) preparedNext.take(prepareKey)
            else null
        val claimedHttp =
            if (prefetched != null) prefetchHttp.also { prefetchHttp = null } else null
        android.util.Log.i(
            "MowanDuanju",
            "Episode transition target=${selectedIndex+1} cached=${prefetched!=null} warmupAttempts=$prefetchAttempts warmupRunning=${prefetchJob?.isDone==false}",
        )
        saveProgress()
        library.flush()
        invalidatePage()
        relayStopAsync() // 换集即结束上一会话；伴机兜底会另起新会话
        favoriteMonitor.stop()
        releaseCatalogViews()
        if (reuse) {
            cancelRecovery()
            cancelPrefetchState(keepPrepared = pending != null)
            tvTools.close()
            episodePanel?.dismiss()
            episodePanel = null
            playerListener?.let { player?.removeListener(it) }
            playerListener = null
            player?.stop()
            player?.clearMediaItems()
            video?.close()
            video = null
            closeTransport(playbackHttp)
            playbackHttp = null
            hideSeekHint()
            main.removeCallbacks(hideHud)
            main.removeCallbacks(seekRunnable)
            pendingSeek = null
        } else releasePlayer(keepPrepared = pending != null, preserveSoftRotation = screen == "player")
        artwork.cancelPage(clearMemory = true)
        playbackHttp = claimedHttp
        video = prefetched?.video
        var firstReady = true
        if (!recovering) {
            recovery.reset()
            allowSlowRecovery = false
            waitForEmptyPlaybackModels = false
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + PLAYBACK_PREPARATION_MILLIS
            autoRecoveredPlay = false
        }
        autoRecovery = false
        readySince = 0
        startPosition = position.coerceAtLeast(0)
        requestedAutoplay = autoplay
        if (autoplay) sleepStopped = false
        screen = "player"
        if (foreground) requestNotificationPermissionOnce()
        episodeIndex = selectedIndex
        group = episodeIndex / 20
        panel = false
        playError = false
        waitForEpisodeFrame(resetRetry = !recovering)
        if (!foreground && backgroundPlaybackActive) {
            waitingForFirstFrame = false
            firstFrameWaitSince = null
        }
        hideAutoplayOverlay = (automaticNext || keepOverlayHidden) && !keepRecoveryStatus
        recoveryDisplayActive = keepRecoveryStatus
        relayAttempted = false
        relaySlowHintShown = false
        stopRelaySpeedWatch()
        playbackReady = false
        episodeDuration = 0
        quality = ""
        attemptedQuality = 0
        currentTrack = null
        currentRendition = null
        currentTiers = emptyList()
        if (!autoDowngrade) autoDowngrades = 0
        pausedForLifecycle = !autoplay
        player?.playWhenReady = requestedAutoplay
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!reuse) {
            baseContainer = null
            baseRotateBtn = null
            catalogShell = null
            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            val stage = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                clipChildren = false
                clipToPadding = false
            }
            playerStage = stage
            root.addView(stage, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            val view =
                (if (needsTextureSurface())
                    layoutInflater.inflate(R.layout.video_player, stage, false) as PlayerView else PlayerView(this)).apply {
                    useController = false
                    resizeMode = frameResizeMode()
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.BLACK)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    isFocusable = false
                    var dragStartX = 0f
                    var dragStartY = 0f
                    var dragOriginPos = 0L
                    var verticalOriginSafe = false
                    // 0=无手势, 1=横滑调进度, 2=纵滑切集(上滑下一集/下滑上一集), 3=长按倍速
                    var gestureMode = 0
                    val gesture = GestureDetector(
                        this@MainActivity,
                        object : GestureDetector.SimpleOnGestureListener() {
                            override fun onDown(e: MotionEvent): Boolean = true
                            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                                if (gestureMode != 0 || longPressBoosting) return false
                                toggleTouchControls()
                                return true
                            }
                            override fun onDoubleTap(e: MotionEvent): Boolean {
                                if (gestureMode != 0 || longPressBoosting) return false
                                if (!this@MainActivity.foreground || screen != "player" || playerModalOpen() || playError) return false
                                val nextPlay = !(player?.playWhenReady ?: requestedAutoplay)
                                episodePanel?.dismiss()
                                requestPlayback(nextPlay)
                                showSeekHint(if (nextPlay) "▶" else "❚❚", holdMs = 450L)
                                return true
                            }
                            override fun onLongPress(e: MotionEvent) {
                                if (gestureMode != 0 || longPressBoosting) return
                                if (!this@MainActivity.foreground || screen != "player" || playerModalOpen() || episodePanel != null || playError || !playbackReady) return
                                if (player?.playWhenReady != true) return
                                gestureMode = 3
                                parent?.requestDisallowInterceptTouchEvent(true)
                                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                startLongPressBoost()
                            }
                        },
                    )
                    setOnTouchListener { touchedView, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                gestureMode = 0
                                dragStartX = event.x
                                dragStartY = event.y
                                dragOriginPos = currentPosition()
                                val insets = effectiveSafeInsets(softPlayerRotate90)
                                verticalOriginSafe = MobilePlaybackPolicy.isSafeVerticalSwipeOrigin(
                                    startY = dragStartY,
                                    viewHeight = touchedView.height,
                                    topEdgePx = maxOf(dp(44), insets[1] + dp(18)),
                                    bottomEdgePx = maxOf(dp(44), insets[3] + dp(18)),
                                )
                            }
                        }
                        val handled = gesture.onTouchEvent(event)
                        when (event.actionMasked) {
                            MotionEvent.ACTION_MOVE -> {
                                if (gestureMode != 3 && this@MainActivity.foreground && screen == "player" && !playerModalOpen() && episodePanel == null) {
                                    val dx = event.x - dragStartX
                                    val dy = event.y - dragStartY
                                    if (gestureMode == 0) {
                                        if (verticalOriginSafe && (detail?.episodes?.size ?: 0) > 1 &&
                                            abs(dy) > dp(24) && abs(dy) > abs(dx) * 1.15f
                                        ) {
                                            gestureMode = 2
                                            touchedView.parent?.requestDisallowInterceptTouchEvent(true)
                                        } else if (!playError && playbackReady && abs(dx) > dp(24) && abs(dx) >= abs(dy)) {
                                            gestureMode = 1
                                            touchedView.parent?.requestDisallowInterceptTouchEvent(true)
                                        }
                                    }
                                    if (gestureMode == 1) {
                                        val duration = player?.duration?.coerceAtLeast(0L) ?: 0L
                                        val viewWidth = touchedView.width.coerceAtLeast(1)
                                        if (duration > 0) {
                                            val deltaMs = ((dx / viewWidth) * minOf(duration, 180_000L)).toLong()
                                            val target = (dragOriginPos + deltaMs).coerceIn(0L, duration)
                                            val sign = if (deltaMs >= 0) "+" else "−"
                                            showPersistentSeekHint("${formatTime(target)} / ${formatTime(duration)}  (${sign}${abs(deltaMs) / 1000}s)")
                                        }
                                    } else if (gestureMode == 2) {
                                        val previewDir = if (dy < 0f) 1 else -1
                                        val total = detail?.episodes?.size ?: 0
                                        val targetIndex = episodeIndex + previewDir
                                        val hint = if (targetIndex in 0 until total) {
                                            if (previewDir > 0) "↑ 第 ${targetIndex + 1} 集" else "↓ 第 ${targetIndex + 1} 集"
                                        } else {
                                            if (previewDir > 0) "已最后一集" else "已第一集"
                                        }
                                        showPersistentSeekHint(hint)
                                    }
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                val mode = gestureMode
                                gestureMode = 0
                                touchedView.parent?.requestDisallowInterceptTouchEvent(false)
                                if (mode == 3 || longPressBoosting) {
                                    stopLongPressBoost()
                                } else if (mode == 1) {
                                    hideSeekHint()
                                    val duration = player?.duration?.coerceAtLeast(0L) ?: 0L
                                    val viewWidth = touchedView.width.coerceAtLeast(1)
                                    if (duration > 0 && event.actionMasked == MotionEvent.ACTION_UP && !playError && playbackReady) {
                                        val dx = event.x - dragStartX
                                        val deltaMs = ((dx / viewWidth) * minOf(duration, 180_000L)).toLong()
                                        val target = (dragOriginPos + deltaMs).coerceIn(0L, duration)
                                        seekTo(target)
                                    }
                                } else if (mode == 2) {
                                    hideSeekHint()
                                    if (event.actionMasked == MotionEvent.ACTION_UP && this@MainActivity.foreground && screen == "player") {
                                        val dir = MobilePlaybackPolicy.verticalEpisodeSwipeDirection(
                                            dx = event.x - dragStartX,
                                            dy = event.y - dragStartY,
                                            thresholdPx = dp(64).toFloat(),
                                        )
                                        if (dir != 0) {
                                            skipEpisode(dir)
                                        }
                                    }
                                }
                            }
                        }
                        handled || gestureMode != 0 || longPressBoosting
                    }
                }
            playerView = view
            stage.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            view.post { if (playerView === view) applyVideoRotation() }
            persistentBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            stage.addView(persistentBar, FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM))
            seekHint = text("", 12f, Color.argb(178, 255, 255, 255)).apply {
                setPadding(dp(11), dp(4), dp(11), dp(4))
                setShadowLayer(2f, 0f, 1f, Color.argb(110, 0, 0, 0))
                background = TvStyle.shape(this@MainActivity, Color.argb(66, 0, 0, 0), Color.TRANSPARENT, radius = 999)
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            stage.addView(seekHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            timeoutHint = text("", 12f, Color.argb(170, 255, 255, 255)).apply {
                setPadding(dp(12), dp(5), dp(12), dp(5))
                setShadowLayer(2f, 0f, 1f, Color.argb(110, 0, 0, 0))
                background = TvStyle.shape(this@MainActivity, Color.argb(72, 0, 0, 0), Color.TRANSPARENT, radius = 999)
                visibility = View.GONE
                setOnClickListener {
                    visibility = View.GONE
                    main.removeCallbacks(showTimeoutHintRunnable)
                    val data = detail ?: return@setOnClickListener
                    if (episodeIndex in data.episodes.indices) {
                        playEpisode(episodeIndex, currentPosition(), true)
                    }
                }
            }
            stage.addView(timeoutHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            // 极简低存在感长按倍速角标：贴合视频实际画面顶部居中、极小半透明无边框胶囊，仅展示 >>2× / >>3×
            boostHint = text("", 10.5f, Color.argb(165, 255, 255, 255)).apply {
                setPadding(dp(7), dp(2), dp(7), dp(2))
                setShadowLayer(2f, 0f, 1f, Color.argb(100, 0, 0, 0))
                background = TvStyle.shape(this@MainActivity, Color.argb(48, 0, 0, 0), Color.TRANSPARENT, radius = 999)
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            stage.addView(boostHint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            social.attach(stage)
            playbackStatus = column().apply {
                gravity = Gravity.END
                playbackClock = TextClock(this@MainActivity).apply {
                    format12Hour = "HH:mm"
                    format24Hour = "HH:mm"
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(Color.argb(150, 11, 15, 21))
                    isFocusable = false
                }.also { addView(it, lp(-2, -2)) }
                playbackNetworkSpeed = text("网速 —", 14f, Color.WHITE).apply {
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(Color.argb(150, 11, 15, 21))
                    visibility = View.GONE
                }.also { addView(it, lp(-2, -2)) }
            }.also { status ->
                stage.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
            }
            // 顶部悬浮水墨栏：返回 + 剧名 + 醒目手动横竖屏旋转按钮（自动避开状态栏与挖孔屏）
            val topBar = row().apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.argb(228, 7, 9, 14), Color.argb(135, 7, 9, 14), Color.TRANSPARENT),
                )
            }
            touchExit = button("‹ 返回") { returnToDetail() }.apply {
                tag = "exit-fullscreen"
                textSize = 14f
                typeface = TvStyle.serifBold
                setTextColor(Color.WHITE)
                minHeight = dp(40)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = TvStyle.shape(this@MainActivity, Color.argb(150, 18, 20, 26), Color.argb(80, 224, 186, 110), radius = 9)
                isFocusable = false
                isFocusableInTouchMode = false
            }.also { topBar.addView(it, lp(-2, -2).apply { rightMargin = dp(10) }) }
            playbackTitle =
                text("", 17f, Color.WHITE).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    typeface = TvStyle.serifBold
                }
            topBar.addView(playbackTitle, lp(0, -2).apply { weight = 1f; rightMargin = dp(10) })
            val initRotateLabel = MobilePlaybackPolicy.rotateButtonLabel(effectiveIsLandscape())
            touchRotate = button(initRotateLabel) { toggleManualOrientation() }.apply {
                tag = "player-rotate-top"
                textSize = 13f
                typeface = TvStyle.serifBold
                setTextColor(Color.parseColor("#F3D792"))
                minHeight = dp(40)
                setPadding(dp(11), dp(7), dp(11), dp(7))
                compoundDrawablePadding = dp(5)
                setCompoundDrawablesWithIntrinsicBounds(
                    FutureIcons.drawable(this@MainActivity, R.drawable.ic_act_rotate, dp(16), Color.parseColor("#F3D792")),
                    null, null, null,
                )
                background = TvStyle.shape(this@MainActivity, Color.argb(175, 36, 30, 20), Color.argb(185, 224, 186, 110), radius = 9)
                contentDescription = "手动切换$initRotateLabel"
                isFocusable = false
                isFocusableInTouchMode = false
            }.also { topBar.addView(it, lp(-2, -2)) }
            playerTopBar = topBar
            stage.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

            hud =
                column().apply {
                    background =
                        GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.TRANSPARENT, Color.argb(195, 7, 9, 15), Color.argb(246, 5, 7, 12)),
                        )
                }
            playbackText = text("", 13.5f, Color.parseColor("#DFD8CB")).apply {
                typeface = TvStyle.serif
                setPadding(0, dp(4), 0, dp(4))
            }
            hud.addView(playbackText)
            progressBar =
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progressTintList = android.content.res.ColorStateList.valueOf(accent)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
                }
            hud.addView(progressBar, lp(-1, dp(4)))
            touchSeekBar = buildTouchSeekBar().also { hud.addView(it, lp(-1, dp(42))) }
            remotePlaybackGuide =
                text("", 12f, Color.LTGRAY).apply { visibility = View.GONE }.also { hud.addView(it) }
            controls =
                column().apply {
                    setPadding(0, dp(6), 0, 0)
                    visibility = View.GONE
                }
            hud.addView(controls)
            stage.addView(
                ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    addView(hud)
                },
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM),
            )
            applyStageRotation()
            fitPlaybackOverlay()
        }
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        playbackText.text = preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, false)
        progressBar.progress = 0
        setTouchOverlayVisible(false)
        main.removeCallbacks(hideHud)
        hud.visibility = if (hideAutoplayOverlay) View.GONE else View.VISIBLE
        playerTopBar?.visibility = hud.visibility
        syncOrientationButtons()
        updateClock()
        updatePlaybackNetworkSpeed(android.os.SystemClock.elapsedRealtime())
        controls.removeAllViews()
        controls.visibility = if (recoveryDisplayActive) View.VISIBLE else View.GONE
        if (recoveryDisplayActive) {
            addButton(controls, "取消恢复") { stopPreparingPlayback() }
            addButton(controls, "返回选集") { returnToDetail(true) }
        }
        transportPlay = null
        sleepButton = null
        bgAudioButton = null
        if (restoreControls) {
            showPanel(touch = restoreTouchControls)
            if (restoreControlTag != null) controls.findViewWithTag<View>(restoreControlTag)?.requestFocus()
        }
        syncMediaSession()
        val ticket = generation
        var usedPending = false
        work(
            {
                val remaining = if (slowRecoveryAllowed) PLAYBACK_PREPARATION_MILLIS else
                    playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("播放准备超时")
                RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining)) {
                    val prepared =
                        prefetched
                            ?: pending?.let {
                                awaitPreparedEpisode(it, remaining).also { ready -> usedPending = ready != null }
                            }
                    prepared
                        ?: openStream(
                            repository.http,
                            repository,
                            requestedId,
                            maxQuality,
                            { !library.autoQualityDowngrade || playbackSafety.accepts(it) && CodecCapabilities.supports(it, failureScope) },
                            recentPlaybackSources,
                            metadataAhead = data.episodes.drop(selectedIndex + 1).take(2),
                            allowQualityFallback = library.autoQualityDowngrade,
                        ) {
                            qualityRecovery.accepts(requestedId, it) &&
                                acceptsPlaybackTrack(it, playbackSafety, selectedDecoderMode, failureScope, library.autoQualityDowngrade)
                        }
                        ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
                }
            },
            { opened ->
                if (promotedPreparation === pending) promotedPreparation = null
                if (pending != null) {
                    if (usedPending) playbackHttp = pending.http else closeTransport(pending.http)
                }
                val remote = opened.video
                video = remote
                applyOpenedStream(opened, requestedQuality)
                val p =
                    ensurePlayer()
                p.setPlaybackSpeed(library.playbackSpeed)
                val listener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                if ((foreground || !backgroundPlaybackActive) && !p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                    playerFailure(
                                        PlaybackException(
                                            "资源没有可解码的视频轨道",
                                            null,
                                            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                                        )
                                    )
                                    return
                                }
                                if (!foreground && backgroundPlaybackActive) {
                                    waitingForFirstFrame = false
                                    firstFrameWaitSince = null
                                }
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (firstReady) {
                                    firstReady = false
                                    readySince = android.os.SystemClock.elapsedRealtime()
                                    android.util.Log.i(
                                        "MowanDuanju",
                                        "Playback ready episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}",
                                    )
                                }
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    (foreground || backgroundPlaybackActive) &&
                                        requestedAutoplay &&
                                        !pausedForLifecycle &&
                                        library.autoNext &&
                                        episodeIndex < data.episodes.lastIndex
                                )
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                else {
                                    val continueSeason = requestedAutoplay
                                    requestedAutoplay = false
                                    p.pause()
                                    playbackText.text = "本集已结束"
                                    showPanel()
                                    if (continueSeason && foreground && !pausedForLifecycle && !sleepStopped && library.autoNext &&
                                        episodeIndex == data.episodes.lastIndex &&
                                        !finishSeason(data)) finishSeries(data)
                                }
                            }
                        }

                        override fun onRenderedFirstFrame() {
                            if (active()) {
                                positionBoostHint()
                                if (waitingForFirstFrame) {
                                    playbackFirstFrame()
                                    android.util.Log.i(
                                        "MowanDuanju",
                                        "Playback first frame episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}",
                                    )
                                }
                            }
                        }

                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            if (active()) {
                                positionBoostHint()
                                playerView?.post { if (active()) positionBoostHint() }
                            }
                        }

                        override fun onIsPlayingChanged(playing: Boolean) {
                            if (active()) {
                                if (hud.visibility == View.VISIBLE) showHud()
                                syncMediaSession()
                            }
                        }

                        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                            if (active()) syncMediaSession()
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (
                                player === p &&
                                    generation == ticket &&
                                    newPosition.mediaItem?.mediaId ==
                                        queuedNext?.let {
                                            data.episodes.getOrNull(queuedEpisode)
                                        } &&
                                    reason in
                                        listOf(
                                            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                            Player.DISCONTINUITY_REASON_SEEK,
                                        )
                            ) {
                                if (
                                    advanceQueuedEpisode(
                                        oldPosition.positionMs,
                                        reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                    )
                                ) {
                                    playbackStarted = android.os.SystemClock.elapsedRealtime()
                                    firstReady = true
                                }
                            }
                            if (active()) syncMediaSession()
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active()) playerFailure(error)
                        }
                    }
                playerListener = listener
                p.addListener(listener)
                val source = episodeSource(remote, requestedId)
                p.setMediaSource(source)
                p.seekTo(position.coerceAtLeast(0))
                p.prepare()
                p.playWhenReady =
                    (foreground || backgroundPlaybackActive) && requestedAutoplay && !pausedForLifecycle && episodePanel == null
            },
            { problem ->
                cancelPromotedPreparation()
                playerFailure(problem)
            },
            allowBackground = true,
        )
        // work() 会先取消上一项工作，因此在它建立新任务之后绑定本次接管资源。
        promotedPreparation = pending
    }

    private fun claimPendingPreparation(key: String): PendingEpisodePreparation? {
        if (prefetchedFor != key || preparedNext.isFresh(key)) return null
        val job = prefetchJob?.takeIf { !it.isDone } ?: return null
        val ticket = preparedNext.ticketFor(key) ?: return null
        val scope = prefetchScope ?: return null
        val http = prefetchHttp ?: return null
        prefetchJob = null
        prefetchScope = null
        prefetchHttp = null
        prefetchedFor = ""
        return PendingEpisodePreparation(key, ticket, job, scope, http)
    }

    private fun awaitPreparedEpisode(pending: PendingEpisodePreparation, remainingMillis: Long): OpenedStream? {
        try {
            pending.job.get(minOf(400L, remainingMillis), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            cancelPreparedWork(pending)
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("播放准备已取消")
        } catch (_: java.util.concurrent.ExecutionException) {
            // A failed background request leaves the foreground path available.
        } catch (_: java.util.concurrent.CancellationException) {
            // Check the foreground scope below before using the network again.
        }
        RequestScope.ensureActive()
        return preparedNext.take(pending.key, pending.ticket)
    }

    private fun cancelPreparedWork(pending: PendingEpisodePreparation) {
        preparedNext.take(pending.key, pending.ticket)?.close()
        pending.scope.cancel()
        pending.job.cancel(true)
    }

    private fun cancelPromotedPreparation() {
        val pending = promotedPreparation ?: return
        promotedPreparation = null
        cancelPreparedWork(pending)
        closeTransport(pending.http)
    }

    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if (http == null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute {
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private fun cancelPrefetch() {
        cancelPrefetchState(keepPrepared = false)
    }

    private fun cancelPrefetchState(keepPrepared: Boolean) {
        clearQueuedEpisode()
        prefetchScope?.cancel()
        prefetchScope = null
        if (!keepPrepared) preparedNext.clear()
        prefetchJob?.cancel(true)
        prefetchJob = null
        closeTransport(prefetchHttp)
        prefetchHttp = null
        prefetchedFor = ""
    }

    private fun maybePrefetch() {
        val p = player ?: return
        val data = detail ?: return
        if (
            !foreground ||
                !p.isPlaying ||
                waitingForFirstFrame ||
                !library.autoNext ||
                playError ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                episodeIndex >= data.episodes.lastIndex
        )
            return
        val id = data.episodes[episodeIndex + 1]
        if (decoderMode(data.episodes[episodeIndex]) != library.videoDecoderMode) return
        val metadataAhead = data.episodes.drop(episodeIndex + 2).take(2)
        val quality = playbackMaxQuality(id)
        val failureScope = decoderScope(id)
        val selectedDecoderMode = decoderMode(id)
        val key = "$id:$quality"
        if (preparedNext.isFresh(key) || prefetchJob?.isDone == false) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                )
        )
            return
        if (
            prefetchAttempts >= 3 ||
                (prefetchAttempts > 0 && now - prefetchAttemptAt < 15_000) ||
                repository.shouldDeferPlaybackPrefetch() ||
                connectivity.isActiveNetworkMetered ||
                !networkAvailable()
        )
            return
        cancelPrefetch()
        prefetchedFor = key
        prefetchAttemptAt = now
        prefetchAttempts++
        val ticket = preparedNext.begin(key)
        val http = newPrefetchTransport()
        prefetchHttp = http
        val scope = RequestScope()
        prefetchScope = scope
        prefetchJob =
            prefetchWorker.submit {
                try {
                    val prepared =
                        scope.run {
                            RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) {
                                openStream(
                                    http,
                                    repository,
                                    id,
                                    quality,
                                    { !library.autoQualityDowngrade || playbackSafety.accepts(it) && CodecCapabilities.supports(it, failureScope) },
                                    recentPlaybackSources,
                                    initialBytes = 32 * 1024,
                                    metadataAhead = metadataAhead,
                                    speculative = true,
                                    allowQualityFallback = library.autoQualityDowngrade,
                                ) {
                                    qualityRecovery.accepts(id, it) &&
                                        acceptsPlaybackTrack(it, playbackSafety, selectedDecoderMode, failureScope, library.autoQualityDowngrade)
                                } ?: throw java.io.IOException("没有电视可播放的清晰度")
                            }
                        }
                    if (preparedNext.complete(ticket, key, prepared)) {
                        android.util.Log.i(
                            "MowanDuanju",
                            "Next episode header ready; handing media buffering to playback queue",
                        )
                        main.post { queuePreparedEpisode(key) }
                    }
                } catch (problem: Exception) {
                    android.util.Log.i(
                        "MowanDuanju",
                        "Next episode preparation unavailable: ${problem.javaClass.simpleName}",
                    )
                }
            }
    }

    private fun newPrefetchTransport(): okhttp3.OkHttpClient =
        repository.http
            .newBuilder()
            .dispatcher(okhttp3.Dispatcher())
            .connectionPool(okhttp3.ConnectionPool())
            .build()

    private fun episodeSource(remote: RemoteVideo, id: String) =
        playbackSourceFactory { VideoDataSource(remote) }
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri("mowan://episode/$id")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
            )

    private fun queuePreparedEpisode(key: String) {
        val p = player ?: return
        val data = detail ?: return
        val next = episodeIndex + 1
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                next !in data.episodes.indices ||
                key != "${data.episodes[next]}:${playbackMaxQuality(data.episodes[next])}" ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val prepared = preparedNext.take(key) ?: return
        queuedNext = prepared
        queuedHttp = prefetchHttp
        prefetchHttp = null
        queuedEpisode = next
        p.addMediaSource(episodeSource(prepared.video, data.episodes[next]))
        android.util.Log.i("MowanDuanju", "Next episode added to playback queue target=${next+1}")
    }

    private fun clearQueuedEpisode() {
        val p = player
        if (queuedNext != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount)
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        queuedNext?.close()
        queuedNext = null
        queuedEpisode = -1
        closeTransport(queuedHttp)
        queuedHttp = null
    }

    /** Queue transition only: no stop, clearMediaItems, setMediaSource or prepare. */
    private fun advanceQueuedEpisode(oldPosition: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedNext ?: return false
        if (
            queuedEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedEpisode)
        )
            return false
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                oldPosition.coerceAtLeast(0),
                maxOf(episodeDuration, oldPosition),
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        val previous = video
        val previousHttp = playbackHttp
        social.reset()
        video = next.video
        playbackHttp = queuedHttp
        if (completed) {
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        }
        episodeIndex = queuedEpisode
        group = episodeIndex / 20
        queuedNext = null
        queuedHttp = null
        queuedEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        previous?.close()
        closeTransport(previousHttp)
        hideSeekHint()
        applyOpenedStream(next, playbackMaxQuality(data.episodes[episodeIndex]))
        autoDowngrades = 0
        pendingSeek = null
        startPosition = 0
        waitForEpisodeFrame(resetRetry = true)
        if (!foreground && backgroundPlaybackActive) {
            waitingForFirstFrame = false
            firstFrameWaitSince = null
        }
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = p.duration.coerceAtLeast(0)
        readySince = android.os.SystemClock.elapsedRealtime()
        playbackPreparationUntil = readySince + PLAYBACK_PREPARATION_MILLIS
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        if (panel && completed) {
            if (pendingEpisodeTarget == null) showPanel()
        } else {
            controls.removeAllViews()
            controls.visibility = View.GONE
            panel = false
            setTouchOverlayVisible(false)
        }
        // Preserve a hidden overlay for both automatic and remote episode switches.
        hideAutoplayOverlay = completed || hud.visibility != View.VISIBLE
        if (hideAutoplayOverlay && !panel && !playerModalOpen()) hidePlaybackOverlay()
        if (!panel) transportPlay = null
        saveProgress()
        syncMediaSession()
        android.util.Log.i("MowanDuanju", "Playback queue transition episode=${episodeIndex+1}")
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }

    private fun networkAvailable(): Boolean = NetworkCompat.available(connectivity)

    private fun currentPosition(): Long =
        pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition

    private fun cancelRecovery() {
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(recoveryCountdown)
        retryPending = false
        autoRecovery = false
    }

    private fun showRecoveryStatus(remainingMillis: Long) {
        playbackText.text =
            recoveryStatusText(
                failure = lastPlaybackFailure,
                autoplay = retryAutoplay,
                slow = recovery.slow,
                attempt = recovery.attempts + 1,
                total = if (slowRecoveryAllowed) recovery.total else recovery.fastAttempts,
                remainingMillis = remainingMillis,
                positionText = formatTime(retryPosition),
            )
    }

    private fun scheduleRecovery() {
        if (!foreground || !playError || !autoRecovery || retryPending) return
        if (!recovery.remaining || (!slowRecoveryAllowed &&
            (recovery.slow || android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil))) {
            autoRecovery = false
            playbackText.text = (if (recovery.remaining)
                "$lastPlaybackFailure\n快速恢复暂未成功，可立即重试、换集或选择继续等待。"
                else recoveryExhaustedText(lastPlaybackFailure))
            recoveryAction?.apply {
                text = if (recovery.remaining) "继续等待恢复" else "恢复次数已用尽"
                isEnabled = recovery.remaining
            }
            return
        }
        if (!networkAvailable()) {
            playbackText.text =
                "$lastPlaybackFailure\n网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"
            return
        }
        val plannedDelay = recovery.delayMillis ?: return
        val delay = if (slowRecoveryAllowed) plannedDelay else minOf(plannedDelay,
            (playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
        recoveryScheduledAt = android.os.SystemClock.uptimeMillis()
        recoveryDelayMillis = delay
        showRecoveryStatus(delay)
        retryPending = true
        main.postDelayed(retryRunnable, delay)
        main.postDelayed(recoveryCountdown, 1000)
    }

    /** 按需展示的脱敏诊断详情（issue #38）：机型/系统/版本/失败阶段/恢复计数，便于截图定位。 */
    private fun playbackDiagnostics(): String =
        try {
            "\n" +
                diagnosticLine(
                    model = Build.MODEL,
                    androidVersion = Build.VERSION.RELEASE,
                    appVersion = BuildConfig.VERSION_NAME,
                    failure = lastPlaybackFailure,
                    recoveryAttempts = recovery.attempts,
                    total = recovery.total,
                    detail = lastPlaybackDetail,
                ) + "\n" + playbackVideoInfo(quality,
                    player?.videoFormat ?: playerDiagnostics?.lastVideoFormat ?: currentTrack?.videoFormat(),
                    playerDiagnostics?.videoDecoder ?: playerDiagnostics?.lastVideoDecoder) + "\n" + playbackAudioInfo()
        } catch (_: Exception) {
            ""
        }

    private fun playbackAudioInfo(): String = (playerDiagnostics?.audioInfo(player?.audioFormat,
        player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_AUDIO) == true, player?.volume) ?: "音轨 尚未初始化") +
        "\n" + systemMediaVolumeInfo(this)

    /**
     * Requests recovery only for a batch of persistently late video frames. Media3 reports
     * processing offsets when its renderer stops, so this does not measure lip sync directly.
     */
    private fun playbackDriftListener(p: ExoPlayer): AnalyticsListener {
        val guard = PlaybackSyncGuard()
        return object : AnalyticsListener {
            private var bufferingStartedAt: Long? = null

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                if (player !== p) return
                val now = android.os.SystemClock.elapsedRealtime()
                if (state == Player.STATE_BUFFERING && bufferingStartedAt == null) {
                    bufferingStartedAt = now
                    val runtime = Runtime.getRuntime()
                    // No media URLs or account data: retain enough evidence for long-session stalls.
                    android.util.Log.i("HGPlayback", "Buffering start episode=${episodeIndex + 1} positionMs=${p.currentPosition} bufferedMs=${p.totalBufferedDuration} queue=${p.mediaItemCount} heapMb=${(runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)}")
                } else if (state != Player.STATE_BUFFERING) {
                    bufferingStartedAt?.let { started ->
                        android.util.Log.i("HGPlayback", "Buffering end state=$state elapsedMs=${now - started} bufferedMs=${p.totalBufferedDuration}")
                    }
                    bufferingStartedAt = null
                }
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int,
            ) {
                val window = guard.offer(totalProcessingOffsetUs, frameCount, p.isPlaying) ?: return
                android.util.Log.i("MowanDuanju", "Video frame offset ${window.averageUs/1000}ms")
                if (window.resync)
                    main.post {
                        if (
                            player === p &&
                                playbackReady &&
                                p.isPlaying &&
                                pendingSeek == null &&
                                !playError
                        ) {
                            android.util.Log.w(
                                "MowanDuanju",
                                "Resync after audio/video drift ${window.averageUs/1000}ms at ${formatTime(p.currentPosition)}",
                            )
                            p.seekTo(p.currentPosition)
                        }
                    }
            }
        }
    }

    private fun playedQualityLabel(opened: OpenedStream, maxQuality: Int): String {
        val rendition = opened.rendition ?: return opened.video.info.quality
        val label = if (rendition.quality > 0) "${rendition.quality}P" else "自动"
        if (rendition.quality > maxQuality) return label + "（兼容资源）"
        val ideal = opened.tiers.filter { it.quality in 1..maxQuality }.maxOfOrNull { it.quality }
        return if (ideal != null && rendition.quality < ideal) label + "（自动降清）" else label
    }

    private fun applyOpenedStream(opened: OpenedStream, maxQuality: Int) {
        quality = playedQualityLabel(opened, maxQuality)
        attemptedQuality = opened.rendition?.quality ?: 0
        currentTrack = opened.track
        currentRendition = opened.rendition
        currentTiers = opened.tiers
    }

    private fun lowerSoftwareVideoQuality(p: ExoPlayer) {
        if (player !== p || !p.isPlaying) return
        val id = p.currentMediaItem?.mediaId ?: return
        val ticket = generation
        main.post {
            if (player !== p || generation != ticket || !p.isPlaying || !foreground ||
                !playbackReady || playError || waitingForFirstFrame || pendingSeek != null || pendingEpisodeTarget != null ||
                playerModalOpen() || detail?.episodes?.getOrNull(episodeIndex) != id ||
                p.currentMediaItem?.mediaId != id
            ) return@post
            if (!qualityRecovery.reduce(id, attemptedQuality, currentTrack, currentTiers) {
                    playbackSafety.accepts(it) && CodecCapabilities.supports(it, decoderScope(id))
                }) return@post
            android.util.Log.i("MowanDuanju", "Reducing software HEVC playback from ${attemptedQuality}P after sustained dropped frames")
            playEpisode(episodeIndex, currentPosition(), p.playWhenReady)
        }
    }

    /** 懒建播放器（正式路径与伴机路径共用）；已存在则原样返回。 */
    private fun ensurePlayer(): ExoPlayer =
        player
            ?: run {
                // Older TVs recover poorly from starvation. Read ahead while bandwidth is
                // available, with the same startup thresholds and allocator byte target.
                val load =
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            if (Build.VERSION.SDK_INT <= 22) 50_000 else 15_000,
                            if (Build.VERSION.SDK_INT <= 22) 60_000 else 30_000,
                            1000,
                            2000,
                        )
                        .setTargetBufferBytes(12 * 1024 * 1024)
                        .build()
                val diagnostics = PlaybackDiagnostics("player")
                val renderers = playbackRenderers(this, diagnostics) { decoderMode(detail?.episodes?.getOrNull(episodeIndex)) }
                ExoPlayer.Builder(this, renderers)
                    .setLoadControl(load)
                    .setWakeMode(C.WAKE_MODE_NETWORK)
                    .build()
                    .also {
                    // stop() between episodes can flush a compatible codec instead of resetting it.
                    // The player is always released on leaving playback or entering the background.
                    it.setForegroundMode(true)
                    player = it
                    playerDiagnostics = diagnostics
                    // Buffer the start of the queued episode once current media loading settles.
                    it.preloadConfiguration = ExoPlayer.PreloadConfiguration(2_000_000L)
                    it.addListener(bufferingIndicator)
                    if (foreground) {
                        playerView?.player = it
                    } else {
                        playerView?.player = null
                    }
                    it.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    it.setHandleAudioBecomingNoisy(true)
                    it.addAnalyticsListener(diagnostics)
                    it.setVideoFrameMetadataListener(diagnostics)
                    it.addAnalyticsListener(playbackDriftListener(it))
                    val p = it
                    it.addAnalyticsListener(PlaybackAudioRecovery(p) {
                        player === p && foreground && playbackReady && !playError && !waitingForFirstFrame &&
                            pendingSeek == null && pendingEpisodeTarget == null && !playerModalOpen()
                    })
                    it.addAnalyticsListener(SoftwareVideoFallback(it, diagnostics, ::lowerSoftwareVideoQuality))
                }
            }

    /** 解析 bytevc2 档并让伴机起转码会话；失败抛 RelayException。 */
    private fun relayOpen(episodeId: String): RelayPlayback {
        val host = relayStore.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(relayHttp, host, relayStore.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        health.optJSONObject("session")?.takeIf { it.optString("state") == "RUNNING" }
            ?.let { throw RelayException("伴机正被其他播放占用") }
        val pick =
            repository.rawVideoModel(episodeId)
                .filter { it.codec in setOf("bytevc2", "bvc2") }
                .maxByOrNull { it.quality }
                ?: throw RelayException("本集没有 bytevc2 档位，伴机无用武之地")
        val keyB64 =
            pick.key?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        val (sessionId, hlsUrl) =
            client.createSession(
                pick.url,
                keyB64,
                if (pick.quality > 0) "${pick.quality}P" else "自动",
            ) ?: throw RelayException("伴机会话创建失败（可能正被占用）")
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P" else "自动")
                if ((pick.width ?: 0) > 0 && (pick.height ?: 0) > 0)
                    append(" · ${pick.width}×${pick.height}")
            }
        return RelayPlayback(sessionId, hlsUrl, label)
    }

    /** 把当前播放器切到伴机 HLS（复用既有进度/界面机制）；须在主线程调用。 */
    private fun startRelaySource(
        p: ExoPlayer,
        hlsUrl: String,
        id: String,
        position: Long,
        qualityLabel: String,
    ) {
        p.stop()
        p.clearMediaItems()
        playbackReady = false
        playError = false
        panel = false
        quality = "伴机转码 $qualityLabel"
        setTouchOverlayVisible(false)
        playbackText.text = "正在由伴机转码…"
        controls.removeAllViews()
        controls.visibility = View.GONE
        val source =
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                androidx.media3.datasource.DefaultDataSource.Factory(this),
            )
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(hlsUrl)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build(),
                )
        p.setMediaSource(source)
        p.seekTo(position.coerceAtLeast(0))
        p.prepare()
        p.playWhenReady = (foreground || backgroundPlaybackActive) && requestedAutoplay && !pausedForLifecycle
    }

    /** 伴机兜底入口（playerFailure 面板前调用）：起会话成功则切 HLS，失败回落错误面板。 */
    private fun attemptRelayPlayback(position: Long, autoplay: Boolean) {
        val data = detail
        if (data == null) {
            playerFailure(RelayException("伴机不可用"))
            return
        }
        playbackText.text = "正在由伴机转码…"
        setTouchOverlayVisible(false)
        val requestedId = data.episodes[episodeIndex]
        val ticket = generation
        work(
            { relayOpen(requestedId) },
            { result ->
                relaySessionId = result.sessionId
                // 正式路径监听器可能仍挂着（硬解失败路径），换上伴机专用监听避免双重处理。
                playerListener?.let { player?.removeListener(it) }
                playerListener = null
                val p = ensurePlayer()
                val relayListener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == requestedId

                        override fun onRenderedFirstFrame() {
                            if (active() && waitingForFirstFrame) playbackFirstFrame()
                        }

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    (foreground || backgroundPlaybackActive) && requestedAutoplay && !pausedForLifecycle && library.autoNext &&
                                        !sleepStopped &&
                                        episodeIndex + 1 < data.episodes.size
                                ) {
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                } else if (foreground && requestedAutoplay && !pausedForLifecycle &&
                                    !sleepStopped && library.autoNext && episodeIndex == data.episodes.lastIndex) {
                                    if (!finishSeason(data)) finishSeries(data)
                                }
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active()) playerFailure(error)
                        }
                    }
                playerListener = relayListener
                p.addListener(relayListener)
                startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
                startRelaySpeedWatch(ticket)
                android.util.Log.i(
                    "MowanDuanju",
                    "Relay playback started episode=${episodeIndex + 1} position=$position quality=${result.qualityLabel}",
                )
            },
            { problem ->
                // 伴机失败：回落既有错误面板（relayAttempted 已置位，不会循环重试伴机）。
                playerFailure(problem)
            },
        )
    }

    /** 结束伴机会话（尽力而为，网络失败静默——伴机侧有空闲超时兜底）。 */
    private fun relayStopAsync() {
        val sessionId = relaySessionId ?: return
        relaySessionId = null
        val host = relayStore.host
        if (host.isBlank()) return
        Thread {
            runCatching { RelayClient(relayHttp, host, relayStore.token).stop(sessionId) }
        }.apply { isDaemon = true }.start()
    }

    /** 轻量性能监控：转码速度持续 <1x 实时提示一次（伴机 /health 的 speed 字段）。 */
    private fun startRelaySpeedWatch(ticket: Int) {
        stopRelaySpeedWatch()
        val poll =
            object : Runnable {
                override fun run() {
                    if (generation != ticket || relaySessionId == null) return
                    val host = relayStore.host
                    Thread {
                            val speed =
                                runCatching {
                                        RelayClient(relayHttp, host, relayStore.token)
                                            .health()
                                            ?.optJSONObject("session")
                                            ?.optDouble("speed")
                                            ?: Double.NaN
                                    }
                                    .getOrDefault(Double.NaN)
                            main.post {
                                if (generation != ticket || relaySessionId == null) return@post
                                if (!speed.isNaN() && speed < 1.0) {
                                    relaySlowCount++
                                    if (relaySlowCount >= 2 && !relaySlowHintShown) {
                                        relaySlowHintShown = true
                                        playbackText.text =
                                            "伴机性能不足（转码 ${"%.1f".format(speed)}x 实时），建议降低清晰度或稍后重试"
                                    }
                                } else relaySlowCount = 0
                                main.postDelayed(this, 10_000)
                            }
                        }.apply { isDaemon = true }.start()
                }
            }
        relaySpeedWatch = poll
        main.postDelayed(poll, 8_000)
    }

    private fun stopRelaySpeedWatch() {
        relaySpeedWatch?.let { main.removeCallbacks(it) }
        relaySpeedWatch = null
        relaySlowCount = 0
    }

    /** 伴机设置：开关 + 局域网地址 + 连接测试。 */
    private fun showRelaySettings(anchor: TextView, onBack: (() -> Unit)? = null) {
        if (relayDialog != null) return
        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), 0)
            }
        val toggle =
            Switch(this).apply {
                isChecked = relayStore.enabled
                text = "启用伴机代解码（仅 bytevc2 兜底）"
            }
        val hostInput =
            EditText(this).apply {
                hint = "伴机地址，如 192.168.1.100:46521"
                setText(relayStore.host)
                setSingleLine(true)
            }
        val tokenInput =
            EditText(this).apply {
                hint = "伴机令牌（伴机电脑启动日志可查）"
                setText(relayStore.token)
                setSingleLine(true)
            }
        container.addView(toggle)
        container.addView(hostInput)
        container.addView(tokenInput)
        val searchStatus =
            TextView(this).apply {
                setTextColor(muted)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val searchButton = Button(this).apply { text = "搜索伴机" }
        val qrButton = Button(this).apply { text = "扫码输入" }
        searchButton.setOnClickListener {
            it.isEnabled = false
            searchStatus.text = "正在搜索局域网伴机（约 5 秒）…"
            val started =
                RelayDiscovery.discover(this@MainActivity, 5_000) { hosts ->
                    searchButton.isEnabled = true
                    when {
                        hosts.isEmpty() ->
                            searchStatus.text = "未发现伴机：请确认其电脑已启动伴机，或改用扫码/手动输入"
                        hosts.size == 1 -> {
                            hostInput.setText(hosts.first())
                            searchStatus.text = "已找到伴机 ${hosts.first()}"
                        }
                        else -> {
                            searchStatus.text = "发现 ${hosts.size} 台伴机，请选择"
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("发现多台伴机")
                                .setItems(hosts.toTypedArray()) { _, picked ->
                                    hostInput.setText(hosts[picked])
                                    searchStatus.text = "已选用 ${hosts[picked]}"
                                }
                                .show()
                        }
                    }
                }
            if (!started) {
                searchButton.isEnabled = true
                searchStatus.text = "此设备不支持自动发现，请改用扫码或手动输入"
            }
        }
        qrButton.setOnClickListener {
            tvTools.phoneInput(
                anchor,
                inputTitle = "手机输入伴机地址",
                pageTitle = "在电视上输入",
                pagePrompt = "输入伴机的局域网地址与令牌（示例 192.168.1.100:46521）。",
                inputPlaceholder = "伴机地址",
                extraFieldLabel = "伴机令牌",
                extraFieldPlaceholder = "8 位，伴机电脑启动日志可查",
            ) { host, token ->
                // 手机上留空的字段保持电视上原值（地址已配置时只需补令牌，反之亦然）。
                val normalized = RelayClient.normalizeHost(host ?: hostInput.text.toString())
                val trimmedToken = token?.trim().takeUnless { it.isNullOrEmpty() } ?: tokenInput.text.toString()
                when {
                    normalized == null ->
                        Toast.makeText(this@MainActivity, "无法确定伴机地址，请检查手机输入或地址栏", Toast.LENGTH_SHORT).show()
                    trimmedToken.isBlank() ->
                        Toast.makeText(this@MainActivity, "令牌不能为空（伴机电脑启动日志可查）", Toast.LENGTH_SHORT).show()
                    else -> {
                        hostInput.setText(normalized)
                        tokenInput.setText(trimmedToken)
                        searchStatus.text = "已填入 $normalized"
                    }
                }
            }
        }
        toolsRow.addView(searchButton, LinearLayout.LayoutParams(0, -2, 1f))
        toolsRow.addView(qrButton, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(toolsRow, LinearLayout.LayoutParams(-1, -2))
        container.addView(searchStatus)
        val dialog =
            AlertDialog.Builder(this)
                .setTitle("伴机代解码")
                .setView(container)
                .setPositiveButton("保存", null)
                .setNeutralButton("测试连接", null)
                .setNegativeButton("取消", null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (toggle.isChecked && (normalized == null || tokenInput.text.toString().isBlank())) {
                    val reason = if (normalized == null) "地址格式不对（示例 192.168.1.100:46521）" else "启用伴机需填写令牌（见伴机电脑启动日志）"
                    Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                relayStore.enabled = toggle.isChecked
                if (normalized != null) relayStore.host = normalized
                relayStore.token = tokenInput.text.toString().trim()
                relayDialog?.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (normalized == null) {
                    Toast.makeText(this, "地址格式不对（示例 192.168.1.100:46521）", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Toast.makeText(this, "正在连接 $normalized …", Toast.LENGTH_SHORT).show()
                val token = tokenInput.text.toString().trim()
                Thread {
                    val health = RelayClient(relayHttp, normalized, token).health()
                    val message =
                        when {
                            health == null -> "伴机不可达，请确认其电脑已启动伴机"
                            !health.optBoolean("ffmpegOk", false) -> "已连接，但伴机缺少 VVC 解码器（需 ffmpeg 7+）"
                            else -> "连接成功：局域网伴机 ${health.optString("version")}"
                        }
                    runOnUiThread {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        dialog.setOnDismissListener {
            relayDialog = null
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        relayDialog = dialog
        if (onBack != null) dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    dialog.dismiss()
                    main.post { if (screen == "player" && anchor.isAttachedToWindow) onBack() }
                }
                true
            } else false
        }
        dialog.show()
    }

    private fun playerFailure(problem: Throwable) {
        // 已稳定出画面后的新故障开启新的快速恢复窗口，不能沿用几分钟前的启动截止时间。
        if (!waitingForFirstFrame && !playError) {
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + PLAYBACK_PREPARATION_MILLIS
            allowSlowRecovery = false
            recovery.reset()
        }
        waitForEmptyPlaybackModels = hasEmptyPlaybackModels(problem)
        lastPlaybackFailure = playbackFailureSummary(problem)
        lastPlaybackDetail = diagnosticDetail(problem)
        retryPosition = currentPosition().coerceAtLeast(0)
        retryAutoplay = requestedAutoplay && !sleepStopped
        saveProgress()
        cancelRecovery()
        cancelPrefetch()
        // 确定性失败（本集无任何可解码档，bytevc2 锁定集）：重试与降档都只会得到同一结果，
        // 不再进入自动恢复预算，不给降档按钮；手动重试保留（供给可能随服务端转码翻转）。
        val noPlayableQuality =
            generateSequence(problem) { it.cause }.take(8).any { it is NoPlayableQualityException }
        // A failure belongs to this episode and decoder mode; profile, level and bitstream damage
        // can differ between two videos with the same codec and dimensions.
        if (!noPlayableQuality && isVideoDecoderFailure(problem)) {
            val id = detail?.episodes?.getOrNull(episodeIndex)
            val failedFormat = player?.videoFormat ?: playerDiagnostics?.lastVideoFormat ?: currentTrack?.videoFormat()
            if (id != null && decoderRecovery.trySoftware(id, library.videoDecoderMode,
                    problem as PlaybackException, playerDiagnostics?.lastVideoDecoder,
                    hasSoftwareVideoDecoder(failedFormat))) {
                android.util.Log.w("HGPlayback", "Hardware video failed; retrying software once at bounded quality")
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true, recreateView = true)
                return
            }
            val track = currentTrack
            val rendition = currentRendition
            val failureScope = detail?.episodes?.getOrNull(episodeIndex)?.let(::decoderScope)
            when {
                track != null ->
                    CodecCapabilities.learnFailure(track.fourcc, track.width, track.height, failureScope)
                rendition != null ->
                    CodecCapabilities.learnFailure(
                        rendition.codec,
                        rendition.width,
                        rendition.height,
                        failureScope,
                    )
            }
            if (library.autoQualityDowngrade && shouldAutoDowngrade(autoDowngrades, 2, currentTiers, attemptedQuality)) {
                autoDowngrades++
                android.util.Log.w(
                    "MowanDuanju",
                    "Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)",
                )
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true)
                return
            }
        }
        // 伴机兜底：bytevc2 锁定集（阶梯耗尽）或硬解失败时，面板展示前先试一次局域网伴机
        // 转码；成功则把当前播放器切到伴机 HLS，失败原样落入下方错误面板，行为向后兼容。
        val relayEligible =
            noPlayableQuality ||
                (problem is PlaybackException && problem.errorCode in 3000..4999)
        if (!relayAttempted && relayStore.enabled && relayEligible) {
            relayAttempted = true
            attemptRelayPlayback(retryPosition, retryAutoplay)
            return
        }
        playError = true
        if (backgroundPlaybackActive) {
            backgroundPlaybackActive = false
            BackgroundPlaybackService.stop(this)
        }
        player?.pause()
        setTouchOverlayVisible(touchControls)
        hud.visibility = View.VISIBLE
        playerTopBar?.visibility = View.VISIBLE
        controls.removeAllViews()
        controls.visibility = View.VISIBLE
        panel = true
        val decoding = isVideoDecoderFailure(problem)
        val retryable =
            if (problem is PlaybackException)
                problem.errorCode in 2000..2999 ||
                    problem.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            else problem is java.io.IOException && !noPlayableQuality
        // 按钮直接指向阶梯里真实存在的更低档：没有就明说，不再让用户循环点一个必然重放
        // 同一流（如本集仅剩电视解不了的 1080P）的按钮。
        val lowerTier =
            if (noPlayableQuality) null else nextLowerQuality(attemptedQuality, currentTiers)
        playbackText.text =
            when {
                noPlayableQuality && !library.autoQualityDowngrade -> "已关闭自动降低清晰度，当前档位无法播放，可手动切换清晰度或解码方式。"
                noPlayableQuality -> lastPlaybackFailure
                decoding && lowerTier != null -> "电视无法解码当前视频，可尝试更低清晰度。"
                decoding -> "当前解码方式无法播放本集，可尝试切换解码方式。"
                else -> "$lastPlaybackFailure · 可手动重试"
            }
        val actions = row()
        controls.addView(actions)
        val retryButton = addButton(actions, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        if (recovery.attempts == 0) retryButton.requestFocus()
        lowerTier?.let { lower ->
            addButton(actions, "尝试 ${lower}P") {
                library.maxQuality = lower
                playEpisode(episodeIndex, retryPosition, retryAutoplay)
            }
        }
        if (decoding || noPlayableQuality) {
            if (!library.autoQualityDowngrade) {
                lateinit var qualityButton: TextView
                qualityButton = addButton(actions, "切换清晰度") { showQualityPicker(qualityButton, true) }
            }
            lateinit var decoderButton: TextView
            decoderButton = addButton(actions, "切换解码方式") { showVideoDecoderPicker(decoderButton, true) }
        }
        addButton(actions, "返回选集") { returnToDetail(true) }
        addButton(actions, "查看错误详情") { tvTools.info("播放诊断", playbackDiagnostics().trim(), currentFocus) }
        if (retryable && !sleepStopped) {
            recoveryAction = addButton(controls, "停止自动重试") {
                if (autoRecovery) {
                    cancelRecovery()
                    playbackText.text = "$lastPlaybackFailure\n自动恢复已停止，观看位置已保留。"
                    recoveryAction?.text = "继续等待恢复"
                } else {
                    allowSlowRecovery = true
                    autoRecovery = true
                    recoveryAction?.text = "停止自动重试"
                    scheduleRecovery()
                }
            }
            autoRecovery = true
            scheduleRecovery()
        }
        android.util.Log.w(
            "MowanDuanju",
            "Playback failure: ${problem.javaClass.simpleName}; reason=$lastPlaybackFailure" +
                (if (problem is PlaybackException) " code=${problem.errorCodeName}" else ""),
        )
    }

    private fun fitPlaybackOverlay() {
        val insets = effectiveSafeInsets(softPlayerRotate90)
        val sLeft = insets[0]
        val sTop = insets[1]
        val sRight = insets[2]
        val sBottom = insets[3]
        val side = dp(if (TvStyle.isNarrowWidth(this)) 14 else 22)
        val topPad = maxOf(dp(12), sTop + dp(6))
        val bottomPad = maxOf(dp(14), sBottom + dp(10))
        playerTopBar?.setPadding(side + sLeft, topPad, side + sRight, dp(16))
        hud.setPadding(side + sLeft, dp(16), side + sRight, bottomPad)
        playbackStatus?.let { status ->
            val params = status.layoutParams as FrameLayout.LayoutParams
            params.topMargin = topPad + dp(46)
            params.rightMargin = side + sRight
            status.layoutParams = params
        }
        positionBoostHint()
        syncOrientationButtons()
    }

    private fun toggleTouchControls() {
        if (!foreground || screen != "player" || playerModalOpen()) return
        when {
            playError || recoveryDisplayActive -> setTouchOverlayVisible(true)
            episodePanel != null -> episodePanel?.dismiss()
            panel && touchControls -> if (waitingForFirstFrame) hidePanel() else hidePlaybackOverlay()
            else -> showPanel(touch = true)
        }
    }

    private fun setTouchOverlayVisible(touch: Boolean) {
        touchControls = touch
        val showSeek = touch && !playError && !recoveryDisplayActive
        if (!showSeek) touchSeekMediaId = null
        touchSeekBar?.visibility = if (showSeek) View.VISIBLE else View.GONE
        touchExit?.visibility = View.VISIBLE
        remotePlaybackGuide?.visibility = View.GONE
        if (::progressBar.isInitialized)
            progressBar.visibility = if (showSeek || playError) View.GONE else View.VISIBLE
    }

    private fun buildTouchSeekBar(): SeekBar =
        SeekBar(this).apply {
            max = 1000
            tag = "touch-playback-progress"
            contentDescription = "播放进度"
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            isFocusable = false
            isEnabled = false
            visibility = View.GONE
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) touchSeekMediaId = null
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {
                    touchSeekMediaId = player?.currentMediaItem?.mediaId
                }

                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (touchSeekMediaId != null) updatePlaybackText()
                    else if (!bar.isPressed) seekFromTouch(bar)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    val mediaId = touchSeekMediaId
                    touchSeekMediaId = null
                    if (mediaId != null && player?.currentMediaItem?.mediaId == mediaId) seekFromTouch(bar)
                    else updatePlaybackText()
                }
            })
        }

    private fun seekFromTouch(bar: SeekBar) {
        if (bar !== touchSeekBar || !touchControls || !bar.isEnabled || !bar.isShown) return
        val duration = player?.duration ?: return
        seekTo(duration * bar.progress / bar.max)
    }

    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        if (waitingForFirstFrame && !playError && !hideAutoplayOverlay) {
            hud.visibility = View.VISIBLE
            return
        }
        panel = false
        setTouchOverlayVisible(false)
        controls.visibility = View.GONE
        controls.clearFocus()
        hud.visibility = View.GONE
        playerTopBar?.visibility = View.GONE
        updatePersistentProgress()
        updateClock()
    }

    private fun waitForEpisodeFrame(resetRetry: Boolean) {
        waitingForFirstFrame = true
        resetFirstFrameObservation()
        if (resetRetry) firstFrameRetried = false
    }

    private fun resetFirstFrameObservation() {
        firstFrameWaitSince = null
        firstFrameProgress = null
    }

    private fun recoverStalledFirstFrame(
        p: ExoPlayer,
        now: Long,
        counters: DecoderCounters?,
        videoFrameSequence: Long,
    ): Boolean {
        val state = p.playbackState
        if (!waitingForFirstFrame || playError || video == null || relaySessionId != null ||
            !p.playWhenReady || p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            episodePanel != null || playerModalOpen() || pendingSeek != null || pendingEpisodeTarget != null ||
            p.currentMediaItem?.mediaId != detail?.episodes?.getOrNull(episodeIndex) ||
            (state != Player.STATE_BUFFERING && state != Player.STATE_READY)
        ) {
            resetFirstFrameObservation()
            return false
        }
        // Keep a short baseline because the playhead and the renderer can advance on different ticks.
        val previous = firstFrameProgress
        val current = FirstFrameProgress(
            counters, counters?.renderedOutputBufferCount ?: 0, videoFrameSequence, p.currentPosition, now,
        )
        if (previous == null || current.positionMs < previous.positionMs ||
            now - previous.sampledAt > FIRST_FRAME_PROGRESS_WINDOW_MILLIS
        ) {
            firstFrameProgress = current
        } else {
            val countersAdvanced = counters != null && counters === previous.counters && current.frames > previous.frames
            val videoFramesAdvanced = current.videoFrameSequence - previous.videoFrameSequence >= 2
            if (current.positionMs > previous.positionMs && (countersAdvanced || videoFramesAdvanced)) {
                android.util.Log.i("HGPlayback", "Video progress confirmed without first-frame callback episode=${episodeIndex + 1}")
                playbackFirstFrame()
                return false
            }
        }
        val buffered = p.bufferedPosition
        val since = firstFrameWaitSince
        if (since == null || (state == Player.STATE_BUFFERING && buffered > firstFrameBufferedPosition)) {
            firstFrameWaitSince = now
            firstFrameBufferedPosition = buffered
            return false
        }
        if (now - since < FIRST_FRAME_STALL_MILLIS) return false

        // A reused renderer can retain the previous frame even when Media3 reports READY.
        // Retry the same episode once with a fresh decoder and the original start position.
        val failure = "视频首帧超时"
        playbackReady = false
        if (firstFrameRetried) {
            playerFailure(PlaybackException(failure, null, PlaybackException.ERROR_CODE_TIMEOUT))
        } else {
            firstFrameRetried = true
            lastPlaybackFailure = failure
            playbackPreparationUntil = now + PLAYBACK_PREPARATION_MILLIS
            android.util.Log.w("HGPlayback", "Restarting episode=${episodeIndex + 1} after first-frame stall state=$state")
            playEpisode(episodeIndex, startPosition, recovering = true, recreateView = true)
        }
        return true
    }

    // 收到首帧回调或观测到视频实际出帧后，结束起播等待。
    private fun playbackFirstFrame() {
        waitingForFirstFrame = false
        resetFirstFrameObservation()
        recoveryDisplayActive = false
        allowSlowRecovery = false
        waitForEmptyPlaybackModels = false
        if (!panel) {
            controls.removeAllViews()
            controls.visibility = View.GONE
        }
        if (autoRecoveredPlay) {
            autoRecoveredPlay = false
            Toast.makeText(this, "已恢复播放", Toast.LENGTH_SHORT).show()
        }
        if (hideAutoplayOverlay && !panel && !playerModalOpen()) {
            hideAutoplayOverlay = false
            hidePlaybackOverlay()
        } else showHud()
    }

    private fun stopPreparingPlayback() {
        invalidatePage()
        cancelRecovery()
        player?.stop()
        video?.close()
        video = null
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        playError = true
        setTouchOverlayVisible(touchControls)
        playbackText.text = "$lastPlaybackFailure\n恢复已取消，观看位置已保留。"
        controls.removeAllViews()
        addButton(controls, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        addButton(controls, "返回选集") { returnToDetail(true) }
    }

    private fun updateClock() {
        playbackClock?.visibility = if (screen == "player" && library.clockMode != 0 &&
            (library.clockMode == 2 || hud.visibility == View.VISIBLE)) View.VISIBLE else View.GONE
    }

    private fun updatePlaybackNetworkSpeed(now: Long) {
        val label = playbackNetworkSpeed ?: return
        if (!library.showNetworkSpeed) {
            if (label.visibility != View.GONE) {
                label.visibility = View.GONE
                networkSpeed.reset()
            }
            return
        }
        label.visibility = View.VISIBLE
        networkSpeed.sample(now) { TrafficStats.getUidRxBytes(android.os.Process.myUid()) }?.let {
            if (label.text != it) label.text = it
        }
    }

    private fun showHud() {
        if (screen != "player") return
        if (!longPressBoosting) hideSeekHint()
        hideAutoplayOverlay = false
        hud.visibility = View.VISIBLE
        playerTopBar?.visibility = View.VISIBLE
        syncOrientationButtons()
        updateClock()
        updatePlaybackText()
        main.removeCallbacks(hideHud)
        if (player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen()) main.postDelayed(hideHud, 4500)
    }

    private fun updatePlaybackText() {
        updatePersistentProgress()
        val p = player
        transportPlay?.text = if (p?.playWhenReady ?: requestedAutoplay) "暂停" else "播放"
        sleepButton?.text = "定时 ${sleepTimer.label()}"
        if (screen != "player" || playError) return
        val duration = p?.duration?.coerceAtLeast(0) ?: 0L
        val touchSeek = touchSeekBar?.takeIf { it.visibility == View.VISIBLE }
        touchSeek?.apply {
            isEnabled = playbackReady && duration > 0 && p?.isCurrentMediaItemSeekable == true
            if (touchSeekMediaId == null) progress = PlaybackProgressDisplay.value(currentPosition(), duration)
        }
        if (waitingForFirstFrame && !sleepStopped) {
            playbackText.text = if (!requestedAutoplay && playbackReady)
                (if (recoveryDisplayActive) "$lastPlaybackFailure\n" else "") + "已准备好 · 保持暂停，按播放开始"
                else preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, video != null)
            return
        }
        if (sleepStopped) {
            playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
            return
        }
        if (!playbackReady) {
            playbackText.text =
                (if (!requestedAutoplay) "准备后保持暂停 · " else "") +
                    if (video == null) "正在获取播放地址…" else "正在缓冲…"
            return
        }
        if (p == null) return
        val position = if (touchSeek?.isEnabled == true && touchSeekMediaId != null &&
            touchSeekMediaId == p.currentMediaItem?.mediaId
        ) duration * touchSeek.progress / touchSeek.max else pendingSeek ?: p.currentPosition
        val state =
            when {
                p.playbackState == Player.STATE_BUFFERING -> "缓冲中"
                p.playbackState == Player.STATE_ENDED -> "本集已结束"
                !p.playWhenReady -> "已暂停"
                else -> "正在播放"
            }
        playbackText.text =
            "$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}" +
                (if (sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress =
            if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
    }

    private fun requestPlayback(play: Boolean) {
        requestedAutoplay = play
        pausedForLifecycle = !play
        if (play) sleepStopped = false
        if (!play) {
            player?.pause()
            retryAutoplay = false
            saveProgress()
        } else if (playError) {
            playEpisode(episodeIndex, retryPosition, true)
            return
        } else if (episodePanel == null) {
            if (player?.playbackState == Player.STATE_ENDED) player?.seekTo(0)
            player?.play()
        }
        if (!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (foreground) {
            showHud()
            updatePlaybackText()
        }
        syncMediaSession()
        // Updating the label is sufficient; rebuilding here loses the focused control.
    }

    private fun togglePlayback() =
        requestPlayback(
            !(if (playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay)
        )

    private fun seekTo(position: Long) {
        val p = player ?: return
        if (!playbackReady || p.duration <= 0) return
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        p.seekTo(position.coerceIn(0, (p.duration - 500).coerceAtLeast(0)))
        updatePlaybackText()
        syncMediaSession()
        showHud()
    }

    private fun skipEpisode(direction: Int, pressedAt: Long = android.os.SystemClock.uptimeMillis()) {
        if (!canRunInPlayer() || (foreground && (playerModalOpen() || episodePanel != null))) return
        val data = detail ?: return
        // A queued key may predate the automatic transition already delivered on the main thread.
        val base = pendingEpisodeTarget ?: if (
            automaticEpisodeFrom >= 0 && pressedAt <= automaticEpisodeAt &&
            automaticEpisodeAt - pressedAt < 500
        ) automaticEpisodeFrom else episodeIndex
        val target = base + direction
        if (target !in data.episodes.indices) {
            if (foreground) {
                Toast.makeText(this, if (direction < 0) "已经是第一集" else "已经是最后一集", Toast.LENGTH_SHORT).show()
            }
            return
        }
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeTarget = target
        val ticket = generation
        if (hud.visibility == View.VISIBLE) playbackText.text = "即将播放第 ${target + 1} 集"
        val switch = Runnable {
            pendingEpisodeSwitch = null
            pendingEpisodeTarget = null
            if (canRunInPlayer() && generation == ticket && detail === data) {
                if (target != episodeIndex) playEpisode(target)
                else {
                    if (foreground && panel) showPanel() else updatePlaybackText()
                }
            }
        }
        pendingEpisodeSwitch = switch
        // Coalesce taps before starting network/decoder work, not after starting each episode.
        main.postDelayed(switch, 160)
    }

    private fun canRunInPlayer(): Boolean = (foreground || backgroundPlaybackActive) && screen == "player"

    private fun canHandlePlaybackCommand(): Boolean =
        canRunInPlayer() && !playError && (!foreground || (!playerModalOpen() && episodePanel == null))

    private fun bgAudioButtonText(): String =
        if (library.backgroundAudio) "后台听 后台开" else "后台听 后台关"

    private fun refreshBackgroundAudioControls() {
        bgAudioButton?.text = bgAudioButtonText()
    }

    private fun syncBackgroundBridgeState() {
        val data = detail
        val p = player
        val playing =
            screen == "player" &&
                data != null &&
                p != null &&
                !playError &&
                !sleepStopped &&
                requestedAutoplay &&
                p.playWhenReady
        BackgroundPlaybackBridge.token = mediaSession.sessionToken
        BackgroundPlaybackBridge.seriesTitle = data?.series?.title ?: "魔丸短剧"
        BackgroundPlaybackBridge.episodeLabel = "第 ${episodeIndex + 1} 集"
        BackgroundPlaybackBridge.isPlaying = playing
        BackgroundPlaybackBridge.canPrev = episodeIndex > 0
        BackgroundPlaybackBridge.canNext = data != null && episodeIndex < data.episodes.lastIndex
        BackgroundPlaybackBridge.artwork = artworkBitmap
        BackgroundPlaybackBridge.onTogglePlay = {
            main.post {
                if (canHandlePlaybackCommand()) {
                    val nextPlay = !(player?.playWhenReady ?: requestedAutoplay)
                    requestPlayback(nextPlay)
                }
            }
        }
        BackgroundPlaybackBridge.onPrevEpisode = {
            main.post { if (canHandlePlaybackCommand()) skipEpisode(-1) }
        }
        BackgroundPlaybackBridge.onNextEpisode = {
            main.post { if (canHandlePlaybackCommand()) skipEpisode(1) }
        }
        BackgroundPlaybackBridge.onStopBackground = {
            main.post { stopBackgroundPlaybackFromNotification() }
        }
        data?.series?.let(::loadBackgroundArtworkAsync)
    }

    private fun loadBackgroundArtworkAsync(series: Series) {
        if (artworkLoadSeriesId == series.id) return
        artworkLoadSeriesId = series.id
        artworkBitmap = null
        val urlText = series.cover
        if (urlText.isBlank()) return
        io.execute {
            val bmp =
                try {
                    val conn =
                        (java.net.URL(urlText).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 4000
                        }
                    conn.inputStream.use { stream ->
                        val raw = android.graphics.BitmapFactory.decodeStream(stream) ?: return@use null
                        if (raw.width <= 256 && raw.height <= 256) raw
                        else {
                            val scale = 256f / maxOf(raw.width, raw.height).coerceAtLeast(1)
                            val w = (raw.width * scale).toInt().coerceAtLeast(1)
                            val h = (raw.height * scale).toInt().coerceAtLeast(1)
                            android.graphics.Bitmap.createScaledBitmap(raw, w, h, true).also {
                                if (it !== raw) raw.recycle()
                            }
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
            main.post {
                if (detail?.series?.id == series.id) {
                    artworkBitmap = bmp
                    BackgroundPlaybackBridge.artwork = bmp
                    if (!foreground && backgroundPlaybackActive) {
                        BackgroundPlaybackService.sync(this)
                    }
                }
            }
        }
    }

    private fun stopBackgroundPlaybackFromNotification() {
        backgroundPlaybackActive = false
        BackgroundPlaybackService.stop(this)
        main.removeCallbacks(tick)
        if (!foreground && screen == "player") {
            restoreStoppedPage = true
            generation++
            cancelWork()
            startPosition = currentPosition()
            saveProgress()
            releasePlayer()
            library.flush()
        } else {
            cancelEpisodeSwitch()
            pausedForLifecycle = true
            requestedAutoplay = false
            player?.pause()
            saveProgress()
            library.flush()
            mediaSession.deactivate()
        }
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || !library.backgroundAudio) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val sp = getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
        if (sp.getBoolean("notifPermissionAsked", false)) return
        sp.edit().putBoolean("notifPermissionAsked", true).apply()
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1637)
    }

    private fun syncMediaSession() {
        if (!canRunInPlayer()) {
            mediaSession.deactivate()
            return
        }
        val data = detail ?: return
        val p = player
        val state =
            when {
                playError -> android.media.session.PlaybackState.STATE_ERROR
                sleepStopped || !requestedAutoplay || (p != null && !p.playWhenReady) ->
                    android.media.session.PlaybackState.STATE_PAUSED
                p == null || !playbackReady || p.playbackState == Player.STATE_BUFFERING ->
                    android.media.session.PlaybackState.STATE_BUFFERING
                p.playbackState == Player.STATE_ENDED ->
                    android.media.session.PlaybackState.STATE_STOPPED
                p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
                else -> android.media.session.PlaybackState.STATE_PAUSED
            }
        mediaSession.update(
            data.series.title,
            episodeIndex,
            p?.duration?.coerceAtLeast(0) ?: 0,
            currentPosition(),
            library.playbackSpeed,
            state,
            episodeIndex > 0,
            episodeIndex < data.episodes.lastIndex,
        )
        if (backgroundPlaybackActive && !foreground) {
            syncBackgroundBridgeState()
            BackgroundPlaybackService.sync(this)
        }
    }

    private fun stopForSleep() {
        backgroundPlaybackActive = false
        BackgroundPlaybackService.stop(this)
        cancelEpisodeSwitch()
        cancelNextSeason()
        sleepStopped = true
        requestedAutoplay = false
        retryAutoplay = false
        pausedForLifecycle = true
        cancelRecovery()
        cancelPrefetch()
        player?.pause()
        saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
        if (foreground) {
            showHud()
            if (!playError && episodePanel == null) showPanel()
            Toast.makeText(this, "定时停止已生效", Toast.LENGTH_LONG).show()
        }
        syncMediaSession()
    }

    private fun showSleepPicker(anchor: TextView) {
        val labels =
            listOf("关闭定时停止", "15 分钟后", "30 分钟后", "60 分钟后", "90 分钟后", "本集播完", "再播完 3 集", "再播完 5 集")
        tvTools.choose(
            "定时停止 · ${sleepTimer.label()}",
            labels,
            anchor,
            { choice ->
                when (choice) {
                    0 -> sleepTimer.cancel()
                    in 1..4 -> sleepTimer.afterMinutes(listOf(15, 30, 60, 90)[choice - 1])
                    else -> sleepTimer.afterEpisodes(listOf(1, 3, 5)[choice - 5])
                }
                if (sleepTimer.episodesLeft == 1) cancelPrefetch()
                if (anchor.tag != "playback-settings") anchor.text = "定时 ${sleepTimer.label()}"
                updatePlaybackText()
                showHud()
            },
            onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private fun needsTextureSurface(): Boolean =
        VideoRotation.usesTexture(library.videoRotation) || softPlayerRotate90 || TvStyle.isLargeScreen(this)

    private fun positionBoostHint() {
        val hint = boostHint ?: return
        val stage = playerStage ?: return
        val insets = effectiveSafeInsets(softPlayerRotate90)
        val sTop = insets[1]
        val stageW = stage.width.takeIf { it > 0 } ?: (if (softPlayerRotate90) root.height else root.width)
        val stageH = stage.height.takeIf { it > 0 } ?: (if (softPlayerRotate90) root.width else root.height)
        var measuredTop = 0
        if (library.videoRotation % 180 == 0) {
            val surface = playerView?.videoSurfaceView
            if (surface != null && surface.height > 0) {
                var accTop = 0
                var cur: View? = surface
                var reachedStage = false
                while (cur != null) {
                    if (cur === stage) {
                        reachedStage = true
                        break
                    }
                    accTop += cur.top
                    cur = cur.parent as? View
                }
                if (reachedStage) measuredTop = accTop.coerceAtLeast(0)
            }
        }
        val vs = player?.videoSize
        val formulaTop = if (vs != null && vs.width > 0 && vs.height > 0) {
            MobilePlaybackPolicy.videoContentTopPx(
                stageW = stageW,
                stageH = stageH,
                videoW = vs.width,
                videoH = vs.height,
                pixelRatio = vs.pixelWidthHeightRatio,
                fitMode = library.frameMode == VideoFrameMode.FIT,
                videoRotationDeg = library.videoRotation,
            )
        } else 0
        val videoTop = if (library.frameMode == VideoFrameMode.FIT) maxOf(measuredTop, formulaTop) else 0
        val maxTop = (stageH - dp(36)).coerceAtLeast(0)
        val targetTop = maxOf(videoTop + dp(4), sTop + dp(4)).coerceAtMost(maxTop)
        val params = hint.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin != targetTop) {
            params.topMargin = targetTop
            hint.layoutParams = params
        }
    }

    private fun startLongPressBoost() {
        val p = player ?: return
        val boost = MobilePlaybackPolicy.longPressBoostSpeed(library.playbackSpeed)
        longPressBoosting = true
        p.setPlaybackSpeed(boost)
        positionBoostHint()
        boostHint?.apply {
            text = ">>${PlaybackSpeed.label(boost)}"
            visibility = View.VISIBLE
        }
        if (hud.visibility == View.VISIBLE) updatePlaybackText()
    }

    private fun stopLongPressBoost() {
        if (!longPressBoosting) return
        longPressBoosting = false
        player?.setPlaybackSpeed(library.playbackSpeed)
        boostHint?.visibility = View.GONE
        if (screen == "player" && ::hud.isInitialized && hud.visibility == View.VISIBLE) updatePlaybackText()
    }

    private fun applyStageRotation() {
        if (!::root.isInitialized) return
        val rw = root.width
        val rh = root.height
        fun rotateChild(view: View?, rotated: Boolean) {
            if (view == null || view.parent !== root) return
            val lp = (view.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
            lp.gravity = Gravity.CENTER
            if (rotated && rw > 0 && rh > 0) {
                if (lp.width != rh || lp.height != rw) {
                    lp.width = rh
                    lp.height = rw
                    view.layoutParams = lp
                }
                view.rotation = 90f
            } else {
                if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                    view.layoutParams = lp
                }
                view.rotation = 0f
            }
        }
        if (screen == "player") {
            rotateChild(playerStage, softPlayerRotate90)
        } else {
            rotateChild(catalogShell, softBrowseRotate90)
            rotateChild(baseContainer, softBrowseRotate90)
        }
    }

    private fun applyVideoRotation() {
        val view = playerView ?: return
        if (root.width <= 0 || root.height <= 0) return
        val stageW = if (softPlayerRotate90) root.height else root.width
        val stageH = if (softPlayerRotate90) root.width else root.height
        val rotation = library.videoRotation
        val canvas = if (rotation % 180 != 0) VideoRotation.canvas(stageW, stageH, rotation) else null
        val width = canvas?.width ?: ViewGroup.LayoutParams.MATCH_PARENT
        val height = canvas?.height ?: ViewGroup.LayoutParams.MATCH_PARENT
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            view.layoutParams = params
        }
        view.rotation = rotation.toFloat()
        positionBoostHint()
    }
    private fun showRotationPicker(anchor: TextView) {
        tvTools.choose("画面旋转 · 仅旋转视频",VideoRotation.options.map { "${it}°" },anchor,{ index ->
            val previous=library.videoRotation; val next=VideoRotation.options[index]
            if(previous==next) return@choose
            val nextNeedsTexture = VideoRotation.usesTexture(next) || softPlayerRotate90 || TvStyle.isLargeScreen(this)
            val rebuild = screen == "player" && playerView != null && ((playerView?.videoSurfaceView is TextureView) != nextNeedsTexture)
            val selectedEpisode=episodeIndex; val position=currentPosition()
            val autoplay=if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay
            val ticket=generation
            library.videoRotation=next
            if(rebuild) {
                // Let the picker finish dismissal before replacing its anchor and the video view.
                // Rebuild only for a SurfaceView/TextureView transition, never on a layout callback.
                main.post {
                    if(screen=="player" && generation==ticket)
                        playEpisode(selectedEpisode,position,autoplay,recreateView=true)
                }
            } else applyVideoRotation()
            if(anchor.tag!="playback-settings") anchor.text="画面旋转  ·  ${library.videoRotation}°"
        }, onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }
    private fun updatePersistentProgress() {
        val bar = persistentBar ?: return
        if (!library.isLoaded) return
        val visible = PlaybackProgressDisplay.visible(library.alwaysShowProgress, screen == "player", hud.visibility == View.VISIBLE, playError)
        bar.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) bar.progress = PlaybackProgressDisplay.value(currentPosition(), player?.duration ?: 0L)
    }

    private fun showSeekHint(message: String, holdMs: Long = 650L) {
        seekHint?.apply {
            animate().cancel()
            text = message
            alpha = 1f
            visibility = View.VISIBLE
            animate().alpha(0f).setStartDelay(holdMs).setDuration(180)
                .withEndAction { visibility = View.GONE }.start()
        }
    }

    private fun showPersistentSeekHint(message: String) {
        seekHint?.apply {
            animate().cancel()
            text = message
            alpha = 1f
            visibility = View.VISIBLE
        }
    }

    private fun hideSeekHint() {
        seekHint?.apply {
            animate().cancel()
            visibility = View.GONE
        }
    }

    private fun frameResizeMode() =
        when (library.frameMode) {
            VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        }

    private fun showFramePicker(anchor: TextView, inPlayer: Boolean) {
        tvTools.choose(
            "全局画面模式",
            listOf("完整画面 · 保留比例与全部内容", "等比铺满 · 会裁掉部分画面与字幕", "拉伸铺满 · 画面比例会改变"),
            anchor,
            { index ->
                library.frameMode = VideoFrameMode.entries[index]
                playerView?.resizeMode = frameResizeMode()
                playerView?.post { positionBoostHint() }
                if (anchor.tag != "playback-settings")
                    anchor.text = (if (inPlayer) "画面 " else "画面模式  ·  ") + library.frameMode.label
            },
            selected = library.frameMode.ordinal,
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private fun seek(direction: Int, repeat: Int) {
        val p = player ?: return
        if (!playbackReady) return
        val duration = p.duration
        if (duration <= 0) return
        val step = if (repeat > 4) 30000 else 10000
        val target =
            ((pendingSeek ?: p.currentPosition) + direction * step).coerceIn(
                0,
                (duration - 500).coerceAtLeast(0),
            )
        main.removeCallbacks(seekRunnable)
        pendingSeek = target
        main.postDelayed(seekRunnable, 250)
        if (hud.visibility == View.VISIBLE) {
            updatePlaybackText()
            return
        }
        updatePersistentProgress()
        seekHint?.apply {
            animate().cancel()
            alpha = 1f
            text = formatTime(target)
            visibility = View.VISIBLE
            animate().alpha(0f).setStartDelay(900).setDuration(180)
                .withEndAction { visibility = View.GONE }.start()
        }
    }

    private fun showPanel(touch: Boolean = touchControls) {
        seasonBanner?.visibility = View.GONE
        if (playError || recoveryDisplayActive) return
        if (episodePanel != null) { showHud(); return }
        cancelEpisodeSwitch()
        val focusedTag = controls.findFocus()?.tag
        panel = true
        setTouchOverlayVisible(touch)
        showHud()
        controls.visibility = View.VISIBLE
        controls.removeAllViews()
        val primary = row()
        controls.addView(primary)
        val rows = mutableListOf(primary)
        val effWidthDp = if (softPlayerRotate90 && root.height > 0) root.height / resources.displayMetrics.density else widthDp()
        val compact = !effectiveIsLandscape() || effWidthDp < 760f
        val secondary = if (compact) {
            row().apply { setPadding(0, dp(8), 0, 0) }.also {
                controls.addView(it)
                rows += it
            }
        } else primary
        fun item(row: LinearLayout, title: String, key: String, action: () -> Unit): TextView =
            PlaybackIconButton(this, key).apply {
                text = title
                tag = key
                isFocusableInTouchMode = false
                setOnClickListener { action() }
                val params = if (compact) lp(0, dp(52)).apply { weight = 1f; setMargins(dp(3), 0, dp(3), 0) }
                    else lp(0, dp(52)).apply { weight = 1f; setMargins(dp(4), 0, dp(4), 0) }
                row.addView(this, params)
            }
        item(primary, "上一集", "prev") { skipEpisode(-1) }
        val play = item(primary, if (requestedAutoplay) "暂停" else "播放", "transport-play") {
            val play = !(player?.playWhenReady ?: requestedAutoplay)
            episodePanel?.dismiss()
            requestPlayback(play)
            if (!touch) hidePanel()
        }.also { transportPlay = it }
        item(primary, "下一集", "next") { skipEpisode(1) }
        lateinit var episodes: TextView
        episodes = item(primary, "选集", "episodes") { showEpisodePanel(episodes) }
        val rotateLabel = MobilePlaybackPolicy.rotateButtonLabel(effectiveIsLandscape())
        panelRotateBtn = item(primary, rotateLabel, "rotate") { toggleManualOrientation() }.apply {
            contentDescription = "手动切换$rotateLabel"
        }
        lateinit var speed: TextView
        speed = item(secondary, "倍速 ${PlaybackSpeed.label(library.playbackSpeed)}", "speed") { showSpeedPicker(speed) }
        lateinit var qualityButton: TextView
        qualityButton = item(secondary, "清晰度 ${library.maxQuality}P", "quality") { showQualityPicker(qualityButton, true) }
        lateinit var danmaku: TextView
        danmaku = item(secondary, "弹幕设置", "danmaku") { social.settings(danmaku) }
        lateinit var comments: TextView
        comments = item(secondary, "本集评论", "comments") { social.showComments(comments) }
        bgAudioButton =
            item(secondary, bgAudioButtonText(), "bg_audio") {
                library.backgroundAudio = !library.backgroundAudio
                refreshBackgroundAudioControls()
            }
        lateinit var more: TextView
        more = item(secondary, "更多设置", "playback-settings") { showPlaybackSettings(more) }
        val upcoming = nextSeriesCandidate
        if (upcoming != null || nextSeasonWork != null) {
            val seasonal = row()
            controls.addView(seasonal)
            rows += seasonal
            if (upcoming != null) {
                addButton(seasonal, "直接播放《${upcoming.title}》") {
                    saveProgress()
                    releasePlayer()
                    openDetail(upcoming, resume = true, fromRelated = true)
                }.apply { tag = "play-next-series" }
                if (library.seriesAutoplay && library.autoNext) {
                    addButton(seasonal, "取消本次接播") {
                        suppressedNextSeriesId = detail?.series?.id
                        cancelNextSeries()
                        showPanel()
                    }.apply { tag = "cancel-next-series" }
                }
            }
            if (nextSeasonWork != null) {
                addButton(seasonal, "取消本次跨季连播") {
                    seasonSuppressed = true
                    cancelNextSeason()
                    showPanel()
                }.apply { tag = "cancel-next-season" }
            }
            for (i in 0 until seasonal.childCount) {
                val button = seasonal.getChildAt(i) as TextView
                button.setSingleLine(true)
                button.ellipsize = TextUtils.TruncateAt.END
                if (compact) {
                    button.layoutParams = (button.layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0
                        weight = 1f
                    }
                } else button.maxWidth = dp(300)
            }
        }
        maybePrepareSeries()
        // Explicit paths keep focus inside the menu; episode shortcuts belong to fullscreen playback.
        val buttons = rows.map { row -> (0 until row.childCount).map { row.getChildAt(it) }.filter { it.isFocusable } }
        buttons.forEachIndexed { r, cells -> cells.forEachIndexed { c, view ->
            view.nextFocusLeftId = cells[maxOf(0, c - 1)].id
            view.nextFocusRightId = cells[minOf(cells.lastIndex, c + 1)].id
            view.nextFocusUpId = buttons[maxOf(0, r - 1)].let { it[minOf(c, it.lastIndex)].id }
            view.nextFocusDownId = buttons[minOf(buttons.lastIndex, r + 1)].let { it[minOf(c, it.lastIndex)].id }
        } }
        (buttons.flatten().firstOrNull { it.tag == focusedTag } ?: play).requestFocus()
        showHud()
    }

    private fun showPlaybackSettings(anchor: TextView) {
        tvTools.choose("更多设置", listOf(
            "清晰度 ${library.maxQuality}P", "解码方式 ${library.videoDecoderMode.label}",
            "播放线路 ${library.playbackRoute.label}",
            "画面 ${library.frameMode.label}",
            "定时 ${sleepTimer.label()}", "从头播放", "高级设置",
            "画面旋转 ${library.videoRotation}°",
            "常驻播放进度 ${if (library.alwaysShowProgress) "开启" else "关闭"}",
            "播放信息",
            "自动降低清晰度 ${if (library.autoQualityDowngrade) "开启" else "关闭"}",
            "播放方向 ${if (effectiveIsLandscape()) "横屏" else "竖屏"}",
            "显示网速 ${if (library.showNetworkSpeed) "开启" else "关闭"}",
            "后台声音播放 ${if (library.backgroundAudio) "开启" else "关闭"}",
        ), anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) when (choice) {
                    0 -> showQualityPicker(anchor, true)
                    1 -> showVideoDecoderPicker(anchor, true)
                    2 -> showRoutePicker(anchor, true)
                    3 -> showFramePicker(anchor, true)
                    4 -> showSleepPicker(anchor)
                    5 -> { seekTo(0); hidePanel() }
                    6 -> showAdvancedPlaybackSettings(anchor)
                    7 -> showRotationPicker(anchor)
                    8 -> { library.alwaysShowProgress = !library.alwaysShowProgress; updatePersistentProgress(); showPlaybackSettings(anchor) }
                    10 -> setAutoQualityDowngrade(!library.autoQualityDowngrade, true)
                    11 -> toggleManualOrientation()
                    12 -> {
                        library.showNetworkSpeed = !library.showNetworkSpeed
                        updatePlaybackNetworkSpeed(android.os.SystemClock.elapsedRealtime())
                        showPlaybackSettings(anchor)
                    }
                    13 -> {
                        library.backgroundAudio = !library.backgroundAudio
                        refreshBackgroundAudioControls()
                        showPlaybackSettings(anchor)
                    }
                    9 -> {
                        val format = if (playbackReady) player?.videoFormat else null
                        val decoder = if (playbackReady) playerDiagnostics?.videoDecoder else null
                        tvTools.info("播放信息", playbackVideoInfo(quality, format, decoder) + "\n" + playbackAudioInfo(), anchor)
                    }
                }
            }
        }, focusInTouchMode = !touchControls)
    }

    /**
     * 线路切换：默认「自动」按健康度轮换；固定某条线路后全部播放请求只走该线路。
     * 标签实时标注每条线路的健康状态，正在播放时切换立即重载当前集。
     */
    private fun showRoutePicker(anchor: TextView, inPlayer: Boolean) {
        val tags = PlaybackRouteTag.entries
        val session = PlaybackDeviceSession.shared
        val labels = tags.map { tag ->
            if (tag == PlaybackRouteTag.AUTO) tag.label
            else {
                val health = when (session.routeHealthy(tag)) {
                    true -> "可用"
                    false -> "暂时不可用"
                    null -> "待检测"
                }
                "${tag.label}  ·  $health"
            }
        }
        fun selectRoute(tag: PlaybackRouteTag) {
            if (tag == library.playbackRoute) return
            library.playbackRoute = tag
            recentPlaybackSources.clear()
            if (!inPlayer) anchor.text = "播放线路  ·  ${tag.label}"
            else if (screen == "player" && anchor.isAttachedToWindow) {
                cancelPrefetchState(keepPrepared = false)
                playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay, recreateView = true)
            }
        }
        tvTools.choose("播放线路", labels, anchor, { selectRoute(tags[it]) },
            selected = library.playbackRoute.ordinal,
            extra = if (library.playbackRoute != PlaybackRouteTag.AUTO) "恢复自动" else null,
            onExtra = { selectRoute(PlaybackRouteTag.AUTO) },
            onBack = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun showAdvancedPlaybackSettings(anchor: TextView) {
        tvTools.choose("高级设置", listOf(
            "伴机代解码 ${if (relayStore.enabled) "开" else "关"}", "重置设备能力记录",
        ), anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) when (choice) {
                    0 -> showRelaySettings(anchor) { showAdvancedPlaybackSettings(anchor) }
                    1 -> {
                        val count = CodecCapabilities.learnedCount()
                        CodecCapabilities.resetLearned()
                        playbackText.text = if (count > 0) "已清除 $count 条设备能力记录" else "暂无设备能力记录"
                    }
                }
            }
        }, onBack = { showPlaybackSettings(anchor) })
    }

    private fun setAutoQualityDowngrade(enabled: Boolean, inPlayer: Boolean) {
        if (library.autoQualityDowngrade == enabled) return
        library.autoQualityDowngrade = enabled
        qualityRecovery.clear()
        recentPlaybackSources.clear()
        cancelPrefetch()
        if (inPlayer && screen == "player") {
            detail?.episodes?.getOrNull(episodeIndex)?.let(decoderRecovery::clear)
            playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay, recreateView = true)
        }
    }

    private fun showVideoDecoderPicker(anchor: TextView, inPlayer: Boolean) {
        val modes = VideoDecoderMode.entries
        tvTools.choose("解码方式", modes.map { it.label }, anchor, { choice ->
            val mode = modes[choice]
            val id = detail?.episodes?.getOrNull(episodeIndex)
            if (mode != library.videoDecoderMode || inPlayer && mode != decoderMode(id)) {
                library.videoDecoderMode = mode
                id?.let(decoderRecovery::clear)
                qualityRecovery.clear()
                if (!inPlayer) {
                    anchor.text = "解码方式  ·  ${mode.label}"
                } else if (screen == "player" && anchor.isAttachedToWindow) {
                    playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                        if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay, recreateView = true)
                }
            }
        }, selected = library.videoDecoderMode.ordinal,
            onBack = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun showSpeedPicker(anchor: TextView, inPlayer: Boolean = true) {
        val speeds = PlaybackSpeed.options
        tvTools.choose("全局默认倍速", speeds.map(PlaybackSpeed::label), anchor, { index ->
            stopLongPressBoost()
            library.playbackSpeed = speeds[index]
            if (inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "倍速 " else "默认倍速  ·  ") + PlaybackSpeed.label(library.playbackSpeed)
            if (inPlayer) { updatePlaybackText(); showHud() }
        }, selected = speeds.indexOf(library.playbackSpeed))
    }

    private fun showQualityPicker(anchor: TextView, inPlayer: Boolean) {
        val options = PlaybackQuality.options
        tvTools.choose("全局默认清晰度", options.map { "${it}P" }, anchor, { index ->
            val target = options[index]
            val changed = library.maxQuality != target || (inPlayer && qualityRecovery.limited(detail?.episodes?.getOrNull(episodeIndex)))
            qualityRecovery.clear()
            recentPlaybackSources.clear()
            library.maxQuality = target
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "清晰度 " else "默认清晰度  ·  ") + "${target}P"
            if (inPlayer && changed)
                playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                    if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay)
        }, selected = options.indexOf(library.maxQuality),
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun playSelectedEpisode(index: Int) {
        val data = detail ?: return
        if (index !in data.episodes.indices) return
        val saved = detailProgress(data)
        playEpisode(index, if (saved?.episodeId == data.episodes[index] && !saved.completed) saved.position else 0)
    }

    private fun showEpisodePanel(anchor: View) {
        val data = detail ?: return
        if (episodePanel != null) { episodePanel?.dismiss(); return }
        val ticket = generation
        val overlayWasVisible = hud.visibility == View.VISIBLE
        requestedAutoplay = player?.playWhenReady ?: requestedAutoplay
        player?.pause()
        saveProgress()
        var resumeOnClose = true
        val next =
            EpisodePanel(
                this,
                data.episodes.size,
                episodeIndex,
                { current, view, located ->
                    tvTools.episodePicker(data.episodes.size, current, view, located)
                },
                { selected ->
                    if (selected == episodeIndex) episodePanel?.dismiss()
                    else {
                        resumeOnClose = false
                        episodePanel?.dismiss()
                        playSelectedEpisode(selected)
                    }
                },
                {
                    episodePanel = null
                    if (resumeOnClose && foreground && generation == ticket && screen == "player") {
                        if (requestedAutoplay && !sleepStopped && !pausedForLifecycle)
                            player?.play()
                        if (anchor.isAttachedToWindow) anchor.requestFocus()
                        if (overlayWasVisible) showHud() else hidePlaybackOverlay()
                    }
                },
                lastWatched =
                    library.progress(data.series.id)?.let {
                        data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 }
                    },
                lastCompleted = library.progress(data.series.id)?.completed == true,
                columns = TvStyle.episodeColumns(this),
                touchMode = true,
            )
        episodePanel = next
        next.show(controls, anchor)
        showHud()
    }

    private fun hidePanel() {
        if (playError) return
        episodePanel?.dismiss()
        panel = false
        setTouchOverlayVisible(false)
        controls.visibility = View.GONE
        controls.clearFocus()
        showHud()
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis.coerceAtLeast(0) / 1000)
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    // 正式播放器与首页均写入同一本机片库，并复用账户上传节流。
    private fun saveProgress(completed: Boolean = false) {
        val p = player ?: return
        val data = detail ?: return
        if (!playbackReady || episodeIndex !in data.episodes.indices) return
        val progress =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                p.currentPosition.coerceAtLeast(0),
                p.duration.coerceAtLeast(0),
                completed || p.playbackState == Player.STATE_ENDED,
                System.currentTimeMillis(),
            )
        library.save(progress)
        cloudAccount.upload(
            CloudProgress(
                progress.series,
                progress.episodeId,
                progress.episodeIndex,
                progress.position,
                progress.duration,
                progress.updatedAt,
            ),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }

    private fun cancelNextSeason() {
        seasonGeneration++
        seasonPending = false
        seasonBanner?.let { (it.parent as? ViewGroup)?.removeView(it) }
        seasonBanner = null
        nextSeasonWork = null
    }

    private fun maybePrepareSeason() {
        val current = detail ?: return
        val p = player ?: return
        if (episodeIndex == current.episodes.lastIndex && p.duration > 0 &&
            p.currentPosition >= p.duration / 2 && p.isPlaying && !playError) offerNextSeason(current)
    }

    private fun updateSeasonBanner() {
        seasonBanner?.visibility = if (screen == "player" && !panel &&
            episodePanel == null && !tvTools.showing && !playError && !sleepStopped) View.VISIBLE else View.GONE
    }

    private fun offerNextSeason(current: Detail) {
        if (!library.seasonAutoplay || !library.autoNext || seasonSuppressed || seasonPending || !foreground) return
        seasonPending = true
        val token = ++seasonGeneration
        work({ RelatedWorks.nextSeason(current.series, repository.related(current.series.id)) { repository.related(it) } }, { next ->
            if (token != seasonGeneration || !foreground || detail?.series?.id != current.series.id) return@work
            nextSeasonWork = next
            if (next != null) {
                val banner = text("本季结束后播放《${next.series.title}》 · 取消请按菜单键，或确认打开菜单", 13f).apply {
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    background = TvStyle.shape(this@MainActivity, Color.argb(175, 12, 18, 28))
                }
                seasonBanner = banner
                (playerStage ?: root).addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    setMargins(dp(24), 0, dp(24), dp(20))
                })
                updateSeasonBanner()
            }
        }, { if (token == seasonGeneration) nextSeasonWork = null })
    }

    private fun finishSeason(current: Detail): Boolean {
        val next = nextSeasonWork ?: return false
        if (!foreground || seasonSuppressed || !library.seasonAutoplay || !library.autoNext ||
            sleepStopped || pausedForLifecycle || detail?.series?.id != current.series.id) return false
        val token = seasonGeneration
        playbackText.text = "正在加载下一季…"
        work({ repository.detail(next.series.id) }, { result ->
            if (token == seasonGeneration && foreground && !seasonSuppressed) {
                detailCloudProgress = null
                detail = result
                episodeIndex = 0
                group = 0
                playEpisode(0, 0, true)
            }
        }, { if (token == seasonGeneration) {
            cancelNextSeason()
            playbackText.text = "下一季暂时无法加载，请稍后手动选择"
            showPanel()
        } })
        return true
    }

    private fun cancelNextSeries() {
        nextSeriesScope?.cancel()
        nextSeriesScope = null
        nextSeriesCandidate = null
        nextSeriesFor = null
        nextSeriesResolved = false
        retryNextSeriesAt = 0L
    }

    /** Resolve related works after startup, without replacing foreground playback work. */
    private fun maybePrepareSeries() {
        val current = detail ?: return
        val p = player ?: return
        if (!library.seriesAutoplay || !library.autoNext || !foreground || screen != "player" ||
            !playbackReady || waitingForFirstFrame || playError || pendingEpisodeTarget != null ||
            suppressedNextSeriesId == current.series.id
        ) return
        val bufferNeeded = minOf(5_000L, (p.duration - p.currentPosition).coerceAtLeast(0L))
        if (!panel && (!p.isPlaying || p.totalBufferedDuration < bufferNeeded)) return
        if (nextSeriesFor != current.series.id) {
            cancelNextSeries()
            nextSeriesFor = current.series.id
        }
        if (nextSeriesResolved || nextSeriesScope != null ||
            android.os.SystemClock.elapsedRealtime() < retryNextSeriesAt
        ) return
        val scope = RequestScope()
        nextSeriesScope = scope
        io.submit {
            val result = runCatching {
                scope.run {
                    RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) {
                        repository.related(current.series.id)
                    }
                }
            }
            main.post {
                if (nextSeriesScope !== scope) return@post
                nextSeriesScope = null
                if (!foreground || screen != "player" || detail?.series?.id != current.series.id) return@post
                result.onSuccess { rows ->
                    nextSeriesResolved = true
                    nextSeriesCandidate = RelatedWorks.nextSeries(
                        current.series, rows.filterNot { alreadyFinished(it.series) },
                    )?.series
                    if (nextSeriesCandidate != null && panel && !playerModalOpen() && pendingEpisodeTarget == null)
                        showPanel()
                }.onFailure {
                    retryNextSeriesAt = android.os.SystemClock.elapsedRealtime() + 60_000
                }
            }
        }
    }

    private fun alreadyFinished(series: Series): Boolean {
        if (library.watched(series.id)) return true
        val total = EpisodeSummary.total(series.badge)
        val progress = library.progress(series.id) ?: return false
        return total > 0 && progress.completed && progress.episodeIndex + 1 >= total
    }

    /** 整部播完且跨季没有接手时，继续播放相关剧单中的候选。 */
    private fun finishSeries(current: Detail): Boolean {
        val next = nextSeriesCandidate ?: return false
        if (!library.seriesAutoplay || !library.autoNext || seasonSuppressed ||
            !foreground || sleepStopped || pausedForLifecycle ||
            suppressedNextSeriesId == current.series.id || alreadyFinished(next) ||
            detail?.series?.id != current.series.id) return false
        releasePlayer()
        openDetail(next, resume = true, fromRelated = true)
        return true
    }

    private fun releasePlayer(keepPrepared: Boolean = false, preserveSoftRotation: Boolean = false) {
        backgroundPlaybackActive = false
        BackgroundPlaybackService.stop(this)
        stopLongPressBoost()
        cancelPendingOrientationVerify()
        if (!preserveSoftRotation) softPlayerRotate90 = false
        cancelNextSeason()
        cancelNextSeries()
        social.reset()
        cancelRecovery()
        cancelPrefetchState(keepPrepared)
        relayStopAsync()
        cancelEpisodeSwitch()
        mediaSession.deactivate()
        tvTools.close()
        val wasForeground = foreground
        foreground = false
        val oldPanel = episodePanel
        episodePanel = null
        oldPanel?.dismiss()
        foreground = wasForeground
        hideSeekHint()
        main.removeCallbacks(hideHud)
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        touchSeekMediaId = null
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        main.removeCallbacks(showTimeoutHintRunnable)
        timeoutHint?.visibility = View.GONE
        player?.removeListener(bufferingIndicator)
        bufferingIndicator.clear()
        timeoutHint = null
        // Retire the codec while its Surface is still attached. Detaching first can race vendor
        // buffer allocation and block Surface.forceScopedDisconnect on the UI thread (#148).
        player?.release()
        playerView?.player = null
        playerView = null
        playerStage = null
        playerTopBar = null
        touchRotate = null
        panelRotateBtn = null
        seekHint = null
        boostHint = null
        persistentBar = null
        playbackStatus?.visibility = View.GONE
        playbackStatus = null
        playbackClock = null
        playbackNetworkSpeed = null
        networkSpeed.reset()
        player = null
        video?.close()
        video = null
        playerDiagnostics = null
        playbackReady = false
        transportPlay = null
        sleepButton = null
        bgAudioButton = null
        closeTransport(playbackHttp)
        playbackHttp = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun returnToDetail(forceDetail: Boolean = false) {
        homePlayback = false
        sleepTimer.cancel()
        sleepStopped = false
        saveProgress()
        library.flush()
        invalidatePage()
        releasePlayer()
        if (directPlayback && !forceDetail && !phonePlayback) showCatalog()
        else {
            directPlayback = false
            phonePlayback = false
            showDetail(true)
        }
    }

    private fun confirmExit() {
        tvTools.confirm("退出应用", "确定退出？", currentFocus) { finish() }
    }

    private fun goBack() {
        if (!library.isLoaded) {
            finish()
            return
        }
        if (screen == "catalog" && collection != null) {
            leaveCollection()
            showCatalog()
            return
        }
        // Navigation is the outermost level on every page, including the scan action.
        if (screen == "catalog" && catalogShell?.hasNavigationFocus == true) {
            confirmExit()
            return
        }
        if (screen == "catalog" && tab == 6) {
            if (settingsRows.any { it.hasFocus() }) { settingsSidebar.getOrNull(settingsGroup)?.requestFocus(); return }
            if (settingsSidebar.any { it.hasFocus() }) { nav[6].requestFocus(); return }
        }
        if (screen == "catalog" && tab == 8 && !nav[8].hasFocus()) {
            if (homeFeed?.back() == true) return
            nav[8].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 7 && tvSearchPanel != null && !nav[7].hasFocus()) {
            if (tvSearchPanel?.back() == true) return
            nav[7].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 1 && !nav[1].hasFocus()) {
            nav[1].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 2 && !nav[2].hasFocus()) {
            rankingScreen?.backToTop()
            nav[2].requestFocus()
            return
        }
        when (screen) {
            "player" ->
                if (episodePanel != null) episodePanel?.dismiss()
                else if (panel && !playError) {
                    if (waitingForFirstFrame) hidePanel() else hidePlaybackOverlay()
                }
                else if (homePlayback || phonePlayback) returnToDetail(forceDetail = true)
                else if (waitingForFirstFrame) returnToDetail()
                else if (hud.visibility == View.VISIBLE && !playError) hidePlaybackOverlay()
                else returnToDetail()
            "detail" -> {
                val previous = detailTrail.pollLast()
                if (previous == null) showCatalog()
                else {
                    detail = previous.detail
                    detailCloudProgress = previous.cloudProgress
                    detailCloudScope = previous.cloudScope
                    episodeIndex = previous.episode
                    group = previous.group
                    showDetail(false)
                }
            }
            else ->
                if (tab == 7 && query.isNotBlank()) clearSearch()
                else if (collection != null) {
                    leaveCollection()
                    showCatalog()
                } else nav.getOrNull(tab)?.requestFocus()
        }
    }

    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed() = goBack()

    override fun onUserInteraction() {
        super.onUserInteraction()
        gradualPreloader?.yieldToUser()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (key in playerShortcutKeys) {
            if (event.action == KeyEvent.ACTION_UP) playerShortcutKeys.remove(key)
            // A fresh non-repeat down also handles remotes that lost an earlier up event.
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
            playerShortcutKeys.remove(key)
        }
        if (event.action == KeyEvent.ACTION_DOWN) gradualPreloader?.yieldToUser()
        if (screen == "catalog" && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) goBack()
            return true
        }
        if (screen == "player") {
            if (key == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    !playerModalOpen() && !playerControlsOpen()
                ) showPanel()
                return true
            }
            if (playerModalOpen()) {
                if (key == KeyEvent.KEYCODE_BACK) playerBackDownTime = null
                return super.dispatchKeyEvent(event)
            }
            if (panel && !playError && event.action == KeyEvent.ACTION_DOWN) showHud()
            if (key == KeyEvent.KEYCODE_BACK) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) playerBackDownTime = event.downTime
                    KeyEvent.ACTION_UP -> {
                        val paired = playerBackDownTime == event.downTime
                        playerBackDownTime = null
                        if (paired && !event.isCanceled) goBack()
                    }
                }
                return true
            }
            if (
                key in
                    listOf(
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_STOP,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND,
                    )
            ) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                        KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, 0)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, 0)
                        else -> togglePlayback()
                    }
                return true
            }
            if (!playerControlsOpen()) {
                if (
                    key in
                        listOf(
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT,
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN,
                        )
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT))
                            playerShortcutKeys.add(key)
                        when (key) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                                togglePlayback()
                                showPanel()
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> if (event.repeatCount == 0) skipEpisode(1, event.downTime)
                            KeyEvent.KEYCODE_DPAD_UP -> if (event.repeatCount == 0) skipEpisode(-1, event.downTime)
                            else -> showHud()
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun currentIsLandscape(config: Configuration = resources.configuration): Boolean =
        when (config.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> true
            Configuration.ORIENTATION_PORTRAIT -> false
            else -> if (::root.isInitialized && root.width > 0 && root.height > 0) root.width > root.height
            else config.screenWidthDp > config.screenHeightDp
        }

    private fun effectiveIsLandscape(config: Configuration = resources.configuration): Boolean =
        MobilePlaybackPolicy.effectiveLandscape(
            osLandscape = currentIsLandscape(config),
            softRotate90 = if (screen == "player") softPlayerRotate90 else softBrowseRotate90,
        )

    private fun syncOrientationButtons(config: Configuration = resources.configuration) {
        val effLandscape = effectiveIsLandscape(config)
        val label = MobilePlaybackPolicy.rotateButtonLabel(effLandscape)
        catalogShell?.updateOrientationState(effLandscape)
        baseRotateBtn?.apply {
            text = label
            contentDescription = "手动切换$label"
        }
        touchRotate?.apply {
            text = label
            contentDescription = "手动切换$label"
        }
        panelRotateBtn?.apply {
            text = label
            contentDescription = "手动切换$label"
        }
    }

    private fun cancelPendingOrientationVerify() {
        pendingOrientationVerify?.let(main::removeCallbacks)
        pendingOrientationVerify = null
    }

    /**
     * 手动横竖屏旋转按钮入口：
     * 1) 普通手机 / 支持应用旋转请求的折叠屏：优先走系统原生方向切换，不断流；
     * 2) 折叠屏大屏（Android 12L–16 系统拦截 setRequestedOrientation 时）：自动回退为应用内 90° 无缝软旋转，
     *    同时恢复 SCREEN_ORIENTATION_UNSPECIFIED 保留重力感应旋转，并实时同步所有旋转按钮状态。
     */
    private fun toggleManualOrientation() {
        cancelPendingOrientationVerify()
        val osLandscape = currentIsLandscape()
        val targetLandscape = !effectiveIsLandscape()
        val targetWord = if (targetLandscape) "横屏" else "竖屏"
        if (screen == "player") {
            library.portraitPlayback = !targetLandscape
            if (softPlayerRotate90 && targetLandscape == osLandscape) {
                softPlayerRotate90 = false
                applyStageRotation()
                applyVideoRotation()
                fitPlaybackOverlay()
                syncOrientationButtons()
                Toast.makeText(this, "已切换为${targetWord}播放", Toast.LENGTH_SHORT).show()
                return
            }
            softPlayerRotate90 = false
            applyStageRotation()
            requestedOrientation =
                if (targetLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            val verify = Runnable {
                pendingOrientationVerify = null
                if (isDestroyed || screen != "player") return@Runnable
                if (currentIsLandscape() != targetLandscape) {
                    if (TvStyle.isLargeScreen(this)) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    softPlayerRotate90 = true
                    if (playerView?.videoSurfaceView !is TextureView) {
                        playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay, recreateView = true)
                    } else {
                        applyStageRotation()
                        applyVideoRotation()
                        fitPlaybackOverlay()
                        syncOrientationButtons()
                    }
                    Toast.makeText(this, "已旋转为${targetWord}播放", Toast.LENGTH_SHORT).show()
                } else {
                    syncOrientationButtons()
                }
            }
            pendingOrientationVerify = verify
            main.postDelayed(verify, 320)
        } else {
            manualBrowseLandscape = targetLandscape
            if (softBrowseRotate90 && targetLandscape == osLandscape) {
                softBrowseRotate90 = false
                applyStageRotation()
                applyCatalogShellInsets()
                applyBaseContainerInsets()
                syncOrientationButtons()
                Toast.makeText(this, "已切换为${targetWord}浏览", Toast.LENGTH_SHORT).show()
                return
            }
            softBrowseRotate90 = false
            applyStageRotation()
            requestedOrientation =
                if (targetLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            val verify = Runnable {
                pendingOrientationVerify = null
                if (isDestroyed || screen == "player") return@Runnable
                if (currentIsLandscape() != targetLandscape) {
                    if (TvStyle.isLargeScreen(this)) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    softBrowseRotate90 = true
                    applyStageRotation()
                    applyCatalogShellInsets()
                    applyBaseContainerInsets()
                    syncOrientationButtons()
                    Toast.makeText(this, "已旋转为${targetWord}浏览", Toast.LENGTH_SHORT).show()
                } else {
                    syncOrientationButtons()
                }
            }
            pendingOrientationVerify = verify
            main.postDelayed(verify, 320)
        }
    }

    private fun applySystemBars(fullscreen: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = TvStyle.isLight
            controller.isAppearanceLightNavigationBars = TvStyle.isLight
        }
    }

    private fun applyPlaybackOrientation() {
        if (TvStyle.isLargeScreen(this)) {
            if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            return
        }
        val orientation = when {
            screen == "player" ->
                if (library.portraitPlayback) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            manualBrowseLandscape != null ->
                if (manualBrowseLandscape == true) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != orientation) requestedOrientation = orientation
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val themeChanged = night != lastNightMode && TvStyle.followingSystem
        lastNightMode = night
        if (themeChanged) {
            TvStyle.load(this)
            applySystemBars(screen == "player")
        }
        val nowOsLandscape = currentIsLandscape(newConfig)
        val osOrientationChanged = nowOsLandscape != lastOsLandscape
        lastOsLandscape = nowOsLandscape
        if (osOrientationChanged) {
            cancelPendingOrientationVerify()
            softPlayerRotate90 = false
            softBrowseRotate90 = false
            if (screen == "player") {
                library.portraitPlayback = !nowOsLandscape
            } else if (TvStyle.isLargeScreen(this)) {
                manualBrowseLandscape = null
            }
        }
        if (!library.isLoaded) {
            syncOrientationButtons(newConfig)
            return
        }
        when (screen) {
            "player" -> {
                applyStageRotation()
                fitPlaybackOverlay()
                applyVideoRotation()
                if (panel && !playerModalOpen()) {
                    episodePanel?.dismiss()
                    showPanel(touch = true)
                }
            }
            "detail" -> if (detail != null) showDetail(false)
            else -> {
                catalogShell = null
                showCatalog()
            }
        }
        syncOrientationButtons(newConfig)
        if (::root.isInitialized) root.post { syncOrientationButtons() }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onResume() {
        super.onResume()
        phoneConsole.resume()
        val returningFromBackground = backgroundPlaybackActive
        foreground = true
        backgroundPlaybackActive = false
        BackgroundPlaybackService.stop(this)
        startGradualPreloading()
        gradualPreloader?.resume()
        social.foreground(true)
        main.removeCallbacks(tick)
        main.post(tick)
        if (library.isLoaded) {
            if (initialCatalogPending) showCatalog(load = true)
            else if (restoreStoppedPage) {
                restoreStoppedPage = false
                when (screen) {
                    "player" -> playEpisode(episodeIndex, startPosition, autoplay = false)
                    "detail" ->
                        if (detail != null) showDetail(false)
                        else
                            pendingDetail?.let {
                                // 后台期间详情请求可能被取消；重试时保留显式云端续播来源。
                                val cloud = detailCloudProgress
                                if (
                                    directPlayback &&
                                        cloud != null &&
                                        (!cloudAccount.signedIn ||
                                            detailCloudScope != cloudAccount.historyScope)
                                ) {
                                    showCatalog()
                                } else {
                                    openDetail(
                                        it,
                                        directPlayback,
                                        autoplay = false,
                                        cloudProgress = cloud.takeIf { directPlayback },
                                        fromPhone = phonePlayback,
                                    )
                                }
                            } ?: showCatalog()
                    else ->
                        showCatalog(
                            load =
                                !localCatalog() &&
                                    catalog.isEmpty() &&
                                    (tab == 0 || tab == 2 || tab == 7 && query.isNotBlank())
                        )
                }
            } else {
                val waiting = deferredWork
                deferredWork = null
                waiting?.apply?.invoke()
                if (screen == "player" && player != null) {
                    playerView?.let { pv ->
                        if (pv.player !== player) pv.player = player
                        pv.onResume()
                    }
                    if (returningFromBackground) {
                        val playingNow = player?.playWhenReady == true
                        requestedAutoplay = playingNow
                        pausedForLifecycle = !playingNow
                        if (playingNow) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                        refreshBackgroundAudioControls()
                        updatePlaybackText()
                        if (panel) showPanel()
                    }
                }
            }
            homeFeed?.resume()
            if (screen == "catalog" && tab != 0 && tab != 8) favoriteMonitor.check()
            if (screen == "player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }

    override fun onPause() {
        stopLongPressBoost()
        cancelPendingOrientationVerify()
        cancelEpisodeSwitch()
        playerShortcutKeys.clear()
        playerBackDownTime = null
        gradualPreloader?.pause()
        stallGuard.suspendObservation()
        resetFirstFrameObservation()
        cancelNextSeason()
        cancelNextSeries()
        searchSuggestions?.cancel()
        social.foreground(false)
        homeFeed?.pause()
        foreground = false
        val keepBackgroundAudio =
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = library.backgroundAudio,
                screen = screen,
                hasMedia = player != null && video != null,
                pausedByUser = !requestedAutoplay || sleepStopped,
                playError = playError,
            )
        if (keepBackgroundAudio) {
            backgroundPlaybackActive = true
            networkSpeed.reset()
            cancelRecovery()
            cancelPrefetch()
            favoriteMonitor.stop()
            detailAutoplay = false
            saveProgress()
            library.flush()
            main.removeCallbacks(tick)
            main.postDelayed(tick, 1000)
            syncMediaSession()
            syncBackgroundBridgeState()
            BackgroundPlaybackService.sync(this)
        } else {
            backgroundPlaybackActive = false
            BackgroundPlaybackService.stop(this)
            main.removeCallbacks(tick)
            networkSpeed.reset()
            cancelRecovery()
            cancelPrefetch()
            mediaSession.deactivate()
            sleepTimer.cancel()
            favoriteMonitor.stop()
            detailAutoplay = false
            requestedAutoplay = false
            pausedForLifecycle = true
            player?.pause()
            saveProgress()
            library.flush()
        }
        super.onPause()
    }

    // 应用离开前台时暂停播放及后台活动；开启后台声音播放时仅解绑视频渲染表面并保留声音与通知控制。
    override fun onStop() {
        phoneConsole.stop()
        homeFeed?.close()
        homeFeed = null
        if (backgroundPlaybackActive && screen == "player" && player != null) {
            startPosition = currentPosition()
            saveProgress()
            playerView?.onPause()
            playerView?.player = null
            player?.clearVideoSurface()
            artwork.cancelPage(clearMemory = true)
            library.flush()
            syncMediaSession()
            BackgroundPlaybackService.sync(this)
            super.onStop()
            return
        }
        BackgroundPlaybackService.stop(this)
        restoreStoppedPage = true
        generation++
        cancelWork()
        tvTools.close()
        if (screen == "player") {
            startPosition = currentPosition()
            saveProgress()
            releasePlayer()
        }
        artwork.cancelPage(clearMemory = true)
        library.flush()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) gradualPreloader?.pause()
        if (::artwork.isInitialized) artwork.trimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }

    // 页面销毁时释放播放器、请求和工作线程，避免资源继续持有旧 Activity。
    override fun onDestroy() {
        phoneConsole.stop()
        gradualPreloader?.close()
        generation++
        cancelWork()
        if (networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        social.destroy()
        favoriteMonitor.destroy()
        tvTools.destroy()
        saveProgress()
        cloudAccount.destroy()
        releasePlayer()
        BackgroundPlaybackBridge.onTogglePlay = null
        BackgroundPlaybackBridge.onPrevEpisode = null
        BackgroundPlaybackBridge.onNextEpisode = null
        BackgroundPlaybackBridge.onStopBackground = null
        BackgroundPlaybackBridge.token = null
        BackgroundPlaybackBridge.artwork = null
        library.close()
        artwork.close()
        releaseCatalogViews()
        mediaSession.release()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        rankWorker.shutdownNow()
        prefetchWorker.shutdownNow()
        networkCleanup.shutdown()
        Thread(
                {
                    repository.http.dispatcher.cancelAll()
                    repository.http.connectionPool.evictAll()
                    repository.http.dispatcher.executorService.shutdown()
                },
                "mowan-network-cleanup",
            )
            .start()
        super.onDestroy()
    }
}
