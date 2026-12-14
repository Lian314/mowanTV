// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import MediaPlayer
import SwiftUI
import UIKit

/// Native fullscreen AVPlayer screen with:
/// - In-process loopback AES-CTR decrypted MP4 streaming
/// - Exact video-frame top-center minimal translucent `>>2×` / `>>3×` long-press boost
/// - Vertical swipe DOWN -> next episode, UP -> previous episode (edge-safe)
/// - Horizontal swipe seek, double-tap play/pause, single-tap HUD toggle
/// - 60fps rolling danmaku + dual −/+ danmaku settings + episodes + comments
/// - iPhone & iPad orientation sync + soft 90° Stage Manager / Split View fallback
struct VideoPlayerView: View {
    let detail: SeriesDetail
    let initialEpisodeIndex: Int
    let initialPositionMs: Int64
    let palette: InkPalette

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var library = LibraryStore.shared
    @State private var orientation = OrientationManager.shared

    @State private var episodeIndex: Int
    @State private var player = AVPlayer()
    @State private var ladder: StreamLadder?
    @State private var activeRendition: Rendition?
    @State private var loading = true
    @State private var loadTimedOut = false
    @State private var errorMessage: String?

    @State private var isPlaying = false
    @State private var currentTimeSec: Double = 0
    @State private var durationSec: Double = 0
    @State private var scrubbing = false
    @State private var scrubValue: Double = 0

    @State private var showHUD = true
    @State private var hudHideTask: Task<Void, Never>?
    @State private var playbackTask: Task<Void, Never>?
    @State private var loadTimeoutTask: Task<Void, Never>?

    // Long-press boost & minimal gesture hint state
    @State private var boostingSpeed: Float?
    @State private var gestureHint: String?
    @State private var playPauseGlyph: String?
    @State private var hintFadeTask: Task<Void, Never>?

    // Rendered video geometry for exact top-of-video anchoring of `>>2×`/`>>3×`
    @State private var videoRect: CGRect = .zero
    @State private var presentationSize: CGSize = .zero

    // Danmaku & sheets
    @State private var danmakuItems: [DanmakuItem] = []
    @State private var loadedDanmakuWindows = Set<Int64>()
    @State private var danmakuTask: Task<Void, Never>?
    @State private var showEpisodes = false
    @State private var showDanmakuSettings = false
    @State private var showComments = false
    @State private var showSpeedPicker = false
    @State private var showQualityPicker = false
    @State private var showFramePicker = false

    @State private var timeObserver: Any?
    @State private var endObserver: NSObjectProtocol?
    @State private var bgObserver: NSObjectProtocol?
    @State private var fgObserver: NSObjectProtocol?
    @State private var interruptionObserver: NSObjectProtocol?
    @State private var routeChangeObserver: NSObjectProtocol?
    @State private var remoteTargets: [(MPRemoteCommand, Any)] = []
    @State private var appInBackground = false
    @State private var pauseWasInterruption = false
    @State private var bgTaskId: UIBackgroundTaskIdentifier = .invalid
    @State private var nowPlayingArtwork: MPMediaItemArtwork?
    @State private var artworkTask: Task<Void, Never>?

    init(detail: SeriesDetail, episodeIndex: Int, startPositionMs: Int64 = 0, palette: InkPalette) {
        self.detail = detail
        self.initialEpisodeIndex = max(0, min(episodeIndex, max(0, detail.episodes.count - 1)))
        self.initialPositionMs = startPositionMs
        self.palette = palette
        self._episodeIndex = State(initialValue: max(0, min(episodeIndex, max(0, detail.episodes.count - 1))))
    }

    var body: some View {
        GeometryReader { outerGeo in
            let softRotated = orientation.softRotate90
            let stageW = softRotated ? outerGeo.size.height : outerGeo.size.width
            let stageH = softRotated ? outerGeo.size.width : outerGeo.size.height
            let winInsets = hardwareSafeAreaInsets()
            let rawTop = max(outerGeo.safeAreaInsets.top, winInsets.top)
            let rawBottom = max(outerGeo.safeAreaInsets.bottom, winInsets.bottom)
            let rawLeading = max(outerGeo.safeAreaInsets.leading, winInsets.left)
            let rawTrailing = max(outerGeo.safeAreaInsets.trailing, winInsets.right)
            let safeTop: CGFloat = softRotated ? rawTrailing : rawTop
            let safeBottom: CGFloat = softRotated ? rawLeading : rawBottom
            let safeLeading: CGFloat = softRotated ? rawTop : rawLeading
            let safeTrailing: CGFloat = softRotated ? rawBottom : rawTrailing

            ZStack {
                Color.black.ignoresSafeArea()

                // Stage (rotates 90° seamlessly if iPad Stage Manager / Split View blocks native orientation)
                ZStack {
                    Color.black

                    AVPlayerLayerHost(
                        player: player,
                        frameMode: library.frameMode,
                        isInBackground: PlaybackPolicy.shouldDetachVideoLayer(
                            isInBackground: appInBackground,
                            backgroundAudioEnabled: library.backgroundAudio
                        ),
                        allowBackgroundAudio: library.backgroundAudio,
                        onVideoRectChanged: { rect, natural in
                            videoRect = rect
                            if natural.width > 0 && natural.height > 0 {
                                presentationSize = natural
                            }
                        }
                    )

                    DanmakuOverlayView(
                        player: player,
                        items: danmakuItems,
                        fallbackTimeMs: Int64(currentTimeSec * 1000.0),
                        isPlaying: isPlaying,
                        settings: library.danmaku
                    )
                    .padding(.top, max(safeTop + 4, 8))

                    // Native UIKit gesture recognizer layer (zero conflict between tap / double-tap / long-press / seek / swipe-episode)
                    PlayerGestureHost(
                        safeTop: safeTop,
                        safeBottom: safeBottom,
                        onSingleTap: { toggleHUD() },
                        onDoubleTap: { togglePlayPause() },
                        onLongPressStart: { startBoost() },
                        onLongPressEnd: { stopBoost() },
                        onSeekDragChanged: { dx, width in
                            handleSeekDrag(dx: dx, viewWidth: width, commit: false)
                        },
                        onSeekDragEnded: { dx, width in
                            handleSeekDrag(dx: dx, viewWidth: width, commit: true)
                        },
                        onEpisodeSwipeChanged: { dy in
                            handleEpisodeSwipePreview(dy: dy)
                        },
                        onEpisodeSwipeEnded: { dx, dy in
                            handleEpisodeSwipeCommit(dx: dx, dy: dy)
                        }
                    )

                    // Minimal translucent >>2× / >>3× badge anchored strictly to TOP-CENTER of actual video frame
                    if let boost = boostingSpeed {
                        let contentTop = resolvedVideoTop(stageSize: CGSize(width: stageW, height: stageH), safeTop: safeTop)
                        VStack {
                            Text(">>\(PlaybackPolicy.speedLabel(boost))")
                                .font(.system(size: 11, weight: .regular))
                                .foregroundStyle(.white.opacity(0.66))
                                .shadow(color: .black.opacity(0.45), radius: 1.5, x: 0, y: 1)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 2)
                                .background(Color.black.opacity(0.20), in: Capsule())
                                .padding(.top, contentTop)
                            Spacer()
                        }
                        .allowsHitTesting(false)
                    }

                    // Minimal quiet icon-only play/pause flash
                    if let glyph = playPauseGlyph, boostingSpeed == nil, gestureHint == nil {
                        Image(systemName: glyph)
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(.white.opacity(0.65))
                            .frame(width: 38, height: 38)
                            .background(Color.black.opacity(0.24), in: Circle())
                            .allowsHitTesting(false)
                            .transition(.opacity)
                    }

                    // Minimal borderless translucent pill for seek / swipe preview
                    if let hint = gestureHint, boostingSpeed == nil {
                        Text(hint)
                            .font(.system(size: 12, weight: .regular))
                            .foregroundStyle(.white.opacity(0.70))
                            .shadow(color: .black.opacity(0.45), radius: 1.5, x: 0, y: 1)
                            .padding(.horizontal, 11)
                            .padding(.vertical, 5)
                            .background(Color.black.opacity(0.26), in: Capsule())
                            .allowsHitTesting(false)
                    }

                    // Silent during normal load; only show a subtle translucent retry pill after 5s timeout or error
                    if (loadTimedOut || errorMessage != nil), gestureHint == nil, boostingSpeed == nil {
                        Button {
                            loadEpisode(episodeIndex, seekMs: Int64(currentTimeSec * 1000))
                        } label: {
                            Text(errorMessage != nil ? "加载失败 · 点击重试" : "加载超时 · 点击重试")
                                .font(.system(size: 12, weight: .regular))
                                .foregroundStyle(.white.opacity(0.66))
                                .shadow(color: .black.opacity(0.45), radius: 1.5, x: 0, y: 1)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Color.black.opacity(0.28), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }

                    // Top & Bottom Liquid Glass HUD
                    if showHUD {
                        VStack(spacing: 0) {
                            topBar(safeTop: safeTop, leading: safeLeading, trailing: safeTrailing)
                            Spacer()
                            bottomBar(safeBottom: safeBottom, leading: safeLeading, trailing: safeTrailing)
                        }
                        .transition(.opacity)
                    }
                }
                .frame(width: stageW, height: stageH)
                .rotationEffect(softRotated ? .degrees(90) : .zero)
                .position(x: outerGeo.size.width / 2, y: outerGeo.size.height / 2)
            }
            .onChange(of: outerGeo.size) { _, newSize in
                orientation.syncFromGeometry(size: newSize)
            }
            .onAppear {
                orientation.syncFromGeometry(size: outerGeo.size)
            }
            .onChange(of: scenePhase) { _, phase in
                handleScenePhase(phase)
            }
            .onChange(of: library.backgroundAudio) { _, enabled in
                applyBackgroundAudioPolicy(enabled: enabled)
            }
        }
        .ignoresSafeArea()
        .environment(\.colorScheme, .dark)
        .preferredColorScheme(.dark)
        .statusBarHidden(!showHUD)
        .persistentSystemOverlays(.hidden)
        .onAppear {
            configureAudioSession()
            installObservers()
            installBackgroundAndRemoteControls()
            loadEpisode(initialEpisodeIndex, seekMs: initialPositionMs)
        }
        .onDisappear {
            saveCurrentProgress(completed: false)
            cleanupObservers()
            removeBackgroundAndRemoteControls()
            playbackTask?.cancel()
            loadTimeoutTask?.cancel()
            danmakuTask?.cancel()
            hudHideTask?.cancel()
            hintFadeTask?.cancel()
            player.pause()
            player.replaceCurrentItem(with: nil)
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            orientation.resetSoftRotation()
        }
        .sheet(isPresented: $showEpisodes) {
            EpisodeSheetView(
                seriesTitle: detail.series.title,
                totalEpisodes: detail.episodes.count,
                currentIndex: episodeIndex,
                palette: palette
            ) { chosen in
                if chosen != episodeIndex {
                    saveCurrentProgress(completed: false)
                    loadEpisode(chosen, seekMs: 0)
                }
            }
        }
        .sheet(isPresented: $showDanmakuSettings) {
            DanmakuSettingsSheet(settings: $library.danmaku, palette: palette) {
                danmakuItems.removeAll()
                loadedDanmakuWindows.removeAll()
                loadDanmakuIfNeeded(for: Int64(currentTimeSec * 1000))
            }
        }
        .sheet(isPresented: $showComments) {
            if episodeIndex < detail.episodes.count {
                CommentsSheetView(
                    seriesId: detail.series.id,
                    episodeId: detail.episodes[episodeIndex],
                    episodeNumber: episodeIndex + 1,
                    palette: palette
                )
            }
        }
        .confirmationDialog("选择倍速", isPresented: $showSpeedPicker) {
            ForEach(PlaybackPolicy.speedOptions, id: \.self) { sp in
                Button(PlaybackPolicy.speedLabel(sp) + (sp == library.playbackSpeed ? " ✓" : "")) {
                    library.playbackSpeed = sp
                    if isPlaying && boostingSpeed == nil { player.rate = sp }
                    updateNowPlayingInfo()
                }
            }
            Button("取消", role: .cancel) {}
        }
        .confirmationDialog("选择清晰度", isPresented: $showQualityPicker) {
            let options = ladder?.availableQualities.isEmpty == false
                ? ladder!.availableQualities
                : PlaybackPolicy.qualityOptions
            ForEach(options, id: \.self) { q in
                Button("\(q)P" + (q == library.maxQuality ? " ✓" : "")) {
                    library.maxQuality = q
                    let posMs = Int64(currentTimeSec * 1000)
                    loadEpisode(episodeIndex, seekMs: posMs)
                }
            }
            Button("取消", role: .cancel) {}
        }
        .confirmationDialog("画面比例", isPresented: $showFramePicker) {
            ForEach(VideoFrameMode.allCases) { mode in
                Button(mode.label + (mode == library.frameMode ? " ✓" : "")) {
                    library.frameMode = mode
                }
            }
            Button("取消", role: .cancel) {}
        }
    }

    // MARK: - HUD Subviews

    private func topBar(safeTop: CGFloat, leading: CGFloat, trailing: CGFloat) -> some View {
        HStack(spacing: 10) {
            Button {
                closePlayer()
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "chevron.left")
                    Text("返回")
                }
                .font(.system(.subheadline, design: .serif, weight: .bold))
                .foregroundStyle(.white)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .mowanGlass(in: Capsule(), interactive: true, tint: Color.black.opacity(0.32))
            }

            Text("\(detail.series.title) · 第 \(episodeIndex + 1) 集")
                .font(.system(.subheadline, design: .serif, weight: .bold))
                .foregroundStyle(.white)
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                orientation.toggleManualOrientation(allowSoftFallback: true)
                scheduleHUDHide()
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "rectangle.portrait.rotate")
                    Text(orientation.rotateButtonLabel)
                }
                .font(.system(.caption, design: .serif, weight: .bold))
                .foregroundStyle(Color(hex: 0xF3D792))
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .mowanGlass(in: Capsule(), interactive: true, tint: Color(hex: 0xE0BA6E, opacity: 0.22))
            }
        }
        .padding(.top, max(safeTop + 8, 20))
        .padding(.leading, leading + 14)
        .padding(.trailing, trailing + 14)
        .padding(.bottom, 18)
        .background(
            LinearGradient(colors: [Color.black.opacity(0.78), Color.black.opacity(0.35), .clear], startPoint: .top, endPoint: .bottom)
        )
    }

    private func bottomBar(safeBottom: CGFloat, leading: CGFloat, trailing: CGFloat) -> some View {
        VStack(spacing: 10) {
            // Time + Slider
            HStack(spacing: 10) {
                Text(formatTime(scrubbing ? scrubValue : currentTimeSec))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.9))
                Slider(
                    value: Binding(
                        get: { scrubbing ? scrubValue : currentTimeSec },
                        set: { newVal in
                            scrubbing = true
                            scrubValue = newVal
                        }
                    ),
                    in: 0...max(1, durationSec),
                    onEditingChanged: { editing in
                        if !editing {
                            seekTo(seconds: scrubValue)
                            scrubbing = false
                        }
                    }
                )
                .tint(palette.accent)
                Text(formatTime(durationSec))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.75))
            }

            // Primary playback transport + quick actions
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    hudChip(icon: "backward.end.fill", label: "上一集", disabled: episodeIndex <= 0) {
                        skipEpisode(-1)
                    }
                    hudChip(icon: isPlaying ? "pause.fill" : "play.fill", label: isPlaying ? "暂停" : "播放", highlight: true) {
                        togglePlayPause()
                    }
                    hudChip(icon: "forward.end.fill", label: "下一集", disabled: episodeIndex >= detail.episodes.count - 1) {
                        skipEpisode(1)
                    }
                    hudChip(icon: "list.number", label: "选集") {
                        showEpisodes = true
                    }
                    hudChip(icon: "speedometer", label: PlaybackPolicy.speedLabel(library.playbackSpeed)) {
                        showSpeedPicker = true
                    }
                    hudChip(icon: "sparkles.tv", label: activeRendition?.qualityLabel ?? "\(library.maxQuality)P") {
                        showQualityPicker = true
                    }
                    hudChip(icon: "aspectratio", label: library.frameMode.label) {
                        showFramePicker = true
                    }
                    hudChip(icon: "captions.bubble", label: library.danmaku.enabled ? "弹幕开" : "弹幕关") {
                        showDanmakuSettings = true
                    }
                    hudChip(icon: "text.bubble", label: "评论") {
                        showComments = true
                    }
                    hudChip(
                        icon: "headphones",
                        label: library.backgroundAudio ? "后台听开" : "后台听关"
                    ) {
                        library.backgroundAudio.toggle()
                        flashHint(library.backgroundAudio ? "切后台将保持声音播放" : "已关闭后台声音播放")
                        scheduleHUDHide()
                    }
                    hudChip(
                        icon: library.isFavorite(detail.series.id) ? "heart.fill" : "heart",
                        label: library.isFavorite(detail.series.id) ? "已藏" : "收藏"
                    ) {
                        library.toggleFavorite(detail.series)
                    }
                }
            }
        }
        .padding(.top, 18)
        .padding(.leading, leading + 14)
        .padding(.trailing, trailing + 14)
        .padding(.bottom, max(safeBottom + 10, 22))
        .background(
            LinearGradient(colors: [.clear, Color.black.opacity(0.62), Color.black.opacity(0.88)], startPoint: .top, endPoint: .bottom)
        )
    }

    private func hudChip(
        icon: String,
        label: String,
        highlight: Bool = false,
        disabled: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        Button {
            action()
            scheduleHUDHide()
        } label: {
            HStack(spacing: 5) {
                Image(systemName: icon)
                    .font(.caption.weight(.semibold))
                Text(label)
                    .font(.system(.caption, design: .serif, weight: .semibold))
            }
            .foregroundStyle(highlight ? Color(hex: 0xF3D792) : .white)
            .padding(.horizontal, 11)
            .padding(.vertical, 8)
            .mowanGlass(
                in: Capsule(),
                interactive: true,
                tint: highlight ? palette.accent.opacity(0.45) : Color.black.opacity(0.34)
            )
        }
        .disabled(disabled)
        .opacity(disabled ? 0.35 : 1.0)
    }

    // MARK: - Playback Engine

    private func configureAudioSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .moviePlayback, options: [.allowAirPlay])
        try? session.setActive(true)
        player.audiovisualBackgroundPlaybackPolicy = library.backgroundAudio ? .continuesIfPossible : .pauses
        player.preventsDisplaySleepDuringVideoPlayback = true
    }

    private func installObservers() {
        let interval = CMTime(seconds: 0.25, preferredTimescale: 600)
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { time in
            Task { @MainActor in
                let sec = time.seconds
                if sec.isFinite && sec >= 0 && !scrubbing {
                    currentTimeSec = sec
                }
                var shouldRefreshNowPlaying = false
                if let dur = player.currentItem?.duration.seconds, dur.isFinite && dur > 0 {
                    if abs(durationSec - dur) > 0.5 {
                        shouldRefreshNowPlaying = true
                    }
                    durationSec = dur
                    if !appInBackground {
                        loadDanmakuIfNeeded(for: Int64(currentTimeSec * 1000))
                    }
                }
                let playingNow = player.timeControlStatus == .playing || player.rate > 0
                if isPlaying != playingNow {
                    shouldRefreshNowPlaying = true
                }
                isPlaying = playingNow
                if !loading && (player.timeControlStatus == .playing || durationSec > 0) {
                    loadTimeoutTask?.cancel()
                    if loadTimedOut { loadTimedOut = false }
                }
                if shouldRefreshNowPlaying && (!appInBackground || library.backgroundAudio) {
                    updateNowPlayingInfo()
                }
            }
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: nil,
            queue: .main
        ) { note in
            guard let item = note.object as? AVPlayerItem, item === player.currentItem else { return }
            Task { @MainActor in
                saveCurrentProgress(completed: true)
                if library.autoNext && episodeIndex + 1 < detail.episodes.count {
                    loadEpisode(episodeIndex + 1, seekMs: 0)
                } else {
                    isPlaying = false
                    showHUD = true
                    updateNowPlayingInfo()
                }
            }
        }
    }

    private func cleanupObservers() {
        if let obs = timeObserver {
            player.removeTimeObserver(obs)
            timeObserver = nil
        }
        if let end = endObserver {
            NotificationCenter.default.removeObserver(end)
            endObserver = nil
        }
    }

    private func loadEpisode(_ index: Int, seekMs: Int64) {
        guard index >= 0 && index < detail.episodes.count else { return }
        stopBoost()
        playbackTask?.cancel()
        loadTimeoutTask?.cancel()
        danmakuTask?.cancel()
        episodeIndex = index
        loading = true
        loadTimedOut = false
        errorMessage = nil
        currentTimeSec = Double(seekMs) / 1000.0
        durationSec = 0
        danmakuItems = []
        loadedDanmakuWindows = []
        videoRect = .zero
        presentationSize = .zero

        // Silent loading; only show a subtle translucent retry pill if >5s passes without ready playback
        loadTimeoutTask = Task {
            try? await Task.sleep(for: .seconds(5))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if loading || (player.timeControlStatus != .playing && durationSec <= 0) {
                    loadTimedOut = true
                }
            }
        }

        let epId = detail.episodes[index]
        if library.backgroundAudio {
            beginBackgroundTransitionTask()
        }
        playbackTask = Task {
            do {
                let fetchedLadder = try await ContentAPI.shared.streamLadder(episodeId: epId)
                guard !Task.isCancelled else {
                    await MainActor.run { endBackgroundTransitionTask() }
                    return
                }
                guard let chosen = fetchedLadder.select(maxQuality: library.maxQuality) else {
                    throw ContentAPI.APIError.message("本集暂无可播清晰度")
                }
                let localURL = try await LocalVideoProxy.shared.prepareStream(for: chosen)
                guard !Task.isCancelled else {
                    await MainActor.run { endBackgroundTransitionTask() }
                    return
                }

                let item = AVPlayerItem(url: localURL)
                let loadedDuration = try? await item.asset.load(.duration)
                let preloadedSec: Double = {
                    guard let d = loadedDuration else { return 0 }
                    let s = CMTimeGetSeconds(d)
                    return (s.isFinite && s > 0) ? s : 0
                }()
                guard !Task.isCancelled else {
                    await MainActor.run { endBackgroundTransitionTask() }
                    return
                }

                await MainActor.run {
                    self.ladder = fetchedLadder
                    self.activeRendition = chosen
                    if preloadedSec > 0 {
                        self.durationSec = preloadedSec
                    }
                    player.audiovisualBackgroundPlaybackPolicy = library.backgroundAudio ? .continuesIfPossible : .pauses
                    player.replaceCurrentItem(with: item)
                    if seekMs > 1000 {
                        player.seek(to: CMTime(value: seekMs, timescale: 1000))
                    }
                    player.playImmediately(atRate: library.playbackSpeed)
                    self.pauseWasInterruption = false
                    self.isPlaying = true
                    self.loading = false
                    self.updateNowPlayingInfo()
                    self.endBackgroundTransitionTask()
                    scheduleHUDHide()
                }
            } catch {
                guard !Task.isCancelled else {
                    await MainActor.run { endBackgroundTransitionTask() }
                    return
                }
                await MainActor.run {
                    self.loading = false
                    self.loadTimeoutTask?.cancel()
                    self.errorMessage = error.localizedDescription
                    self.endBackgroundTransitionTask()
                    self.updateNowPlayingInfo()
                }
            }
        }
    }

    private func loadDanmakuIfNeeded(for positionMs: Int64) {
        guard library.danmaku.enabled, durationSec > 1, episodeIndex < detail.episodes.count else { return }
        let bucket = (positionMs / 60_000) * 60_000
        guard !loadedDanmakuWindows.contains(bucket) else { return }
        loadedDanmakuWindows.insert(bucket)
        let epId = detail.episodes[episodeIndex]
        let durMs = max(bucket + 1000, Int64(durationSec * 1000))
        danmakuTask = Task {
            guard let window = try? await ContentAPI.shared.timedDanmaku(
                seriesId: detail.series.id,
                episodeId: epId,
                startMs: bucket,
                durationMs: durMs
            ) else { return }
            await MainActor.run {
                let existing = Set(danmakuItems.map(\.id))
                let fresh = window.items.filter { !existing.contains($0.id) }
                danmakuItems.append(contentsOf: fresh)
            }
        }
    }

    // MARK: - Gestures & Video-Top Geometry

    private func resolvedVideoTop(stageSize: CGSize, safeTop: CGFloat) -> CGFloat {
        let layerTop: CGFloat = (videoRect.height > 10 && library.frameMode == .fit) ? max(0, videoRect.minY) : 0
        let formulaTop = PlaybackPolicy.videoContentTop(
            stageSize: stageSize,
            videoSize: presentationSize,
            frameMode: library.frameMode
        )
        let videoTop = library.frameMode == .fit ? max(layerTop, formulaTop) : 0
        let maxTop = max(0, stageSize.height - 36)
        return min(maxTop, max(videoTop + 4, safeTop + 4))
    }

    private func toggleHUD() {
        withAnimation(.easeInOut(duration: 0.2)) {
            showHUD.toggle()
        }
        if showHUD { scheduleHUDHide() }
    }

    private func scheduleHUDHide() {
        hudHideTask?.cancel()
        hudHideTask = Task {
            try? await Task.sleep(for: .seconds(4.5))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if isPlaying && !scrubbing && !showEpisodes && !showDanmakuSettings && !showComments {
                    withAnimation(.easeInOut(duration: 0.25)) { showHUD = false }
                }
            }
        }
    }

    private func togglePlayPause() {
        pauseWasInterruption = false
        if isPlaying {
            player.pause()
            isPlaying = false
            saveCurrentProgress(completed: false)
            flashPlayPause(playing: false)
        } else {
            try? AVAudioSession.sharedInstance().setActive(true)
            player.playImmediately(atRate: library.playbackSpeed)
            isPlaying = true
            flashPlayPause(playing: true)
            scheduleHUDHide()
        }
        updateNowPlayingInfo()
    }

    private func flashPlayPause(playing: Bool) {
        hintFadeTask?.cancel()
        gestureHint = nil
        playPauseGlyph = playing ? "play.fill" : "pause.fill"
        hintFadeTask = Task {
            try? await Task.sleep(for: .milliseconds(450))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                withAnimation(.easeOut(duration: 0.18)) { playPauseGlyph = nil }
            }
        }
    }

    private func startBoost() {
        guard isPlaying, !loading, errorMessage == nil else { return }
        let boost = PlaybackPolicy.longPressBoostSpeed(currentSpeed: library.playbackSpeed)
        boostingSpeed = boost
        player.rate = boost
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
    }

    private func stopBoost() {
        guard boostingSpeed != nil else { return }
        boostingSpeed = nil
        if isPlaying {
            player.rate = library.playbackSpeed
        }
    }

    private func handleSeekDrag(dx: CGFloat, viewWidth: CGFloat, commit: Bool) {
        guard durationSec > 0, viewWidth > 0 else { return }
        if !scrubbing {
            scrubbing = true
            scrubValue = currentTimeSec
        }
        let deltaSec = Double(dx / viewWidth) * min(durationSec, 180.0)
        let target = max(0, min(durationSec, scrubValue + deltaSec))
        let sign = deltaSec >= 0 ? "+" : "−"
        if commit {
            scrubbing = false
            gestureHint = nil
            seekTo(seconds: target)
        } else {
            hintFadeTask?.cancel()
            playPauseGlyph = nil
            gestureHint = "\(formatTime(target)) / \(formatTime(durationSec)) (\(sign)\(Int(abs(deltaSec)))s)"
        }
    }

    private func handleEpisodeSwipePreview(dy: CGFloat) {
        let dir = dy < 0 ? 1 : -1
        let target = episodeIndex + dir
        hintFadeTask?.cancel()
        playPauseGlyph = nil
        if target >= 0 && target < detail.episodes.count {
            gestureHint = dir > 0 ? "↑ 第 \(target + 1) 集" : "↓ 第 \(target + 1) 集"
        } else {
            gestureHint = dir > 0 ? "已最后一集" : "已第一集"
        }
    }

    private func handleEpisodeSwipeCommit(dx: CGFloat, dy: CGFloat) {
        gestureHint = nil
        let dir = PlaybackPolicy.verticalEpisodeSwipeDirection(dx: dx, dy: dy, threshold: 64)
        guard dir != 0 else { return }
        skipEpisode(dir)
    }

    private func skipEpisode(_ direction: Int) {
        let target = episodeIndex + direction
        guard target >= 0 && target < detail.episodes.count else {
            flashHint(direction < 0 ? "已第一集" : "已最后一集")
            return
        }
        saveCurrentProgress(completed: false)
        gestureHint = nil
        loadEpisode(target, seekMs: 0)
    }

    private func seekTo(seconds: Double) {
        let clamped = max(0, min(durationSec, seconds))
        currentTimeSec = clamped
        player.seek(to: CMTime(seconds: clamped, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero) { _ in
            Task { @MainActor in
                updateNowPlayingInfo()
            }
        }
    }

    private func flashHint(_ text: String) {
        hintFadeTask?.cancel()
        playPauseGlyph = nil
        gestureHint = text
        hintFadeTask = Task {
            try? await Task.sleep(for: .milliseconds(650))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                withAnimation(.easeOut(duration: 0.18)) { gestureHint = nil }
            }
        }
    }

    private func saveCurrentProgress(completed: Bool) {
        guard episodeIndex < detail.episodes.count else { return }
        let entry = WatchProgress(
            series: detail.series,
            episodeId: detail.episodes[episodeIndex],
            episodeIndex: episodeIndex,
            positionMs: Int64(currentTimeSec * 1000),
            durationMs: Int64(durationSec * 1000),
            completed: completed,
            updatedAt: Int64(Date().timeIntervalSince1970 * 1000)
        )
        library.recordProgress(entry)
    }

    private func closePlayer() {
        saveCurrentProgress(completed: false)
        orientation.resetSoftRotation()
        dismiss()
    }

    private func formatTime(_ sec: Double) -> String {
        guard sec.isFinite && sec >= 0 else { return "00:00" }
        let total = Int(sec)
        return String(format: "%02d:%02d", total / 60, total % 60)
    }

    private func hardwareSafeAreaInsets() -> UIEdgeInsets {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let active = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let keyWin = active?.windows.first(where: { $0.isKeyWindow }) ?? active?.windows.first
        return keyWin?.safeAreaInsets ?? .zero
    }

    // MARK: - Background Audio, Now Playing & Remote Commands

    private func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .background:
            handleDidEnterBackground()
        case .active:
            handleWillEnterForeground()
        default:
            break
        }
    }

    private func applyBackgroundAudioPolicy(enabled: Bool) {
        player.audiovisualBackgroundPlaybackPolicy = enabled ? .continuesIfPossible : .pauses
        updateNowPlayingInfo()
    }

    private func handleDidEnterBackground() {
        appInBackground = true
        if PlaybackPolicy.shouldContinueInBackground(
            enabled: library.backgroundAudio,
            hasActiveItem: player.currentItem != nil,
            pausedByUser: !isPlaying
        ) {
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [.allowAirPlay])
            try? AVAudioSession.sharedInstance().setActive(true)
            player.audiovisualBackgroundPlaybackPolicy = .continuesIfPossible
            updateNowPlayingInfo()
        } else {
            if isPlaying {
                player.pause()
                isPlaying = false
                saveCurrentProgress(completed: false)
            }
            if !library.backgroundAudio {
                MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            } else {
                updateNowPlayingInfo()
            }
        }
    }

    private func handleWillEnterForeground() {
        appInBackground = false
        pauseWasInterruption = false
        let actuallyPlaying = (player.timeControlStatus == .playing) || (player.rate > 0.01)
        if actuallyPlaying != isPlaying {
            isPlaying = actuallyPlaying
        }
        if isPlaying && boostingSpeed == nil {
            player.rate = library.playbackSpeed
        }
        updateNowPlayingInfo()
    }

    private func beginBackgroundTransitionTask() {
        endBackgroundTransitionTask()
        bgTaskId = UIApplication.shared.beginBackgroundTask(withName: "MowanNextEpisode") {
            Task { @MainActor in
                endBackgroundTransitionTask()
            }
        }
    }

    private func endBackgroundTransitionTask() {
        if bgTaskId != .invalid {
            let id = bgTaskId
            bgTaskId = .invalid
            UIApplication.shared.endBackgroundTask(id)
        }
    }

    private func installBackgroundAndRemoteControls() {
        removeBackgroundAndRemoteControls()
        let nc = NotificationCenter.default
        bgObserver = nc.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            MainActor.assumeIsolated {
                handleDidEnterBackground()
            }
        }
        fgObserver = nc.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            MainActor.assumeIsolated {
                handleWillEnterForeground()
            }
        }
        interruptionObserver = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { note in
            let typeRaw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let optRaw = (note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt) ?? 0
            Task { @MainActor in
                guard let typeRaw, let type = AVAudioSession.InterruptionType(rawValue: typeRaw) else { return }
                switch type {
                case .began:
                    pauseWasInterruption = isPlaying
                    if isPlaying {
                        player.pause()
                        isPlaying = false
                        saveCurrentProgress(completed: false)
                        updateNowPlayingInfo()
                    }
                case .ended:
                    let options = AVAudioSession.InterruptionOptions(rawValue: optRaw)
                    let shouldResume = pauseWasInterruption && options.contains(.shouldResume)
                    pauseWasInterruption = false
                    if shouldResume {
                        try? AVAudioSession.sharedInstance().setActive(true)
                        player.playImmediately(atRate: library.playbackSpeed)
                        isPlaying = true
                        updateNowPlayingInfo()
                    }
                @unknown default:
                    break
                }
            }
        }
        routeChangeObserver = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { note in
            let reasonRaw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            Task { @MainActor in
                guard let reasonRaw,
                      let reason = AVAudioSession.RouteChangeReason(rawValue: reasonRaw),
                      reason == .oldDeviceUnavailable,
                      isPlaying
                else { return }
                player.pause()
                isPlaying = false
                pauseWasInterruption = false
                saveCurrentProgress(completed: false)
                updateNowPlayingInfo()
            }
        }

        let rcc = MPRemoteCommandCenter.shared()
        rcc.playCommand.isEnabled = true
        rcc.pauseCommand.isEnabled = true
        rcc.togglePlayPauseCommand.isEnabled = true
        rcc.nextTrackCommand.isEnabled = true
        rcc.previousTrackCommand.isEnabled = true
        rcc.changePlaybackPositionCommand.isEnabled = true

        remoteTargets = [
            (rcc.playCommand, rcc.playCommand.addTarget { _ in
                Task { @MainActor in
                    if appInBackground && !library.backgroundAudio { return }
                    if !isPlaying { togglePlayPause() }
                }
                return .success
            }),
            (rcc.pauseCommand, rcc.pauseCommand.addTarget { _ in
                Task { @MainActor in
                    if isPlaying { togglePlayPause() }
                }
                return .success
            }),
            (rcc.togglePlayPauseCommand, rcc.togglePlayPauseCommand.addTarget { _ in
                Task { @MainActor in
                    if appInBackground && !library.backgroundAudio && !isPlaying { return }
                    togglePlayPause()
                }
                return .success
            }),
            (rcc.nextTrackCommand, rcc.nextTrackCommand.addTarget { _ in
                Task { @MainActor in
                    if episodeIndex < detail.episodes.count - 1 {
                        skipEpisode(1)
                    }
                }
                return .success
            }),
            (rcc.previousTrackCommand, rcc.previousTrackCommand.addTarget { _ in
                Task { @MainActor in
                    if episodeIndex > 0 {
                        skipEpisode(-1)
                    }
                }
                return .success
            }),
            (rcc.changePlaybackPositionCommand, rcc.changePlaybackPositionCommand.addTarget { event in
                guard let posEvent = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
                let targetTime = posEvent.positionTime
                Task { @MainActor in
                    seekTo(seconds: targetTime)
                }
                return .success
            }),
        ]

        loadNowPlayingArtworkIfNeeded()
        updateNowPlayingInfo()
    }

    private func removeBackgroundAndRemoteControls() {
        let nc = NotificationCenter.default
        if let o = bgObserver { nc.removeObserver(o); bgObserver = nil }
        if let o = fgObserver { nc.removeObserver(o); fgObserver = nil }
        if let o = interruptionObserver { nc.removeObserver(o); interruptionObserver = nil }
        if let o = routeChangeObserver { nc.removeObserver(o); routeChangeObserver = nil }
        for (cmd, token) in remoteTargets {
            cmd.removeTarget(token)
            cmd.isEnabled = false
        }
        remoteTargets.removeAll()
        artworkTask?.cancel()
        artworkTask = nil
        endBackgroundTransitionTask()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    private func loadNowPlayingArtworkIfNeeded() {
        guard nowPlayingArtwork == nil,
              !detail.series.cover.isEmpty,
              let url = URL(string: detail.series.cover)
        else { return }
        artworkTask?.cancel()
        artworkTask = Task {
            guard let (data, _) = try? await URLSession.shared.data(from: url),
                  !Task.isCancelled,
                  let image = UIImage(data: data)
            else { return }
            let artwork = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
            await MainActor.run {
                self.nowPlayingArtwork = artwork
                self.updateNowPlayingInfo()
            }
        }
    }

    private func updateNowPlayingInfo() {
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: "\(detail.series.title) · 第 \(episodeIndex + 1) 集",
            MPMediaItemPropertyArtist: detail.series.tags.isEmpty ? "魔丸短剧" : detail.series.tags,
            MPMediaItemPropertyAlbumTitle: detail.series.title,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: max(0, currentTimeSec),
            MPMediaItemPropertyPlaybackDuration: max(0, durationSec),
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? (boostingSpeed ?? library.playbackSpeed) : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: library.playbackSpeed,
        ]
        if let artwork = nowPlayingArtwork {
            info[MPMediaItemPropertyArtwork] = artwork
        }
        let rcc = MPRemoteCommandCenter.shared()
        rcc.nextTrackCommand.isEnabled = episodeIndex < detail.episodes.count - 1
        rcc.previousTrackCommand.isEnabled = episodeIndex > 0
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}

// MARK: - AVPlayerLayer Host (Exposes Exact Rendered videoRect!)

private struct AVPlayerLayerHost: UIViewRepresentable {
    let player: AVPlayer
    let frameMode: VideoFrameMode
    let isInBackground: Bool
    let allowBackgroundAudio: Bool
    let onVideoRectChanged: (CGRect, CGSize) -> Void

    func makeUIView(context: Context) -> PlayerLayerUIView {
        let view = PlayerLayerUIView()
        view.boundPlayer = player
        view.allowBackgroundAudio = allowBackgroundAudio
        view.detachedForBackground = isInBackground
        view.playerLayer.player = isInBackground ? nil : player
        view.onVideoRectChanged = onVideoRectChanged
        applyGravity(to: view.playerLayer)
        return view
    }

    func updateUIView(_ uiView: PlayerLayerUIView, context: Context) {
        uiView.boundPlayer = player
        uiView.allowBackgroundAudio = allowBackgroundAudio
        uiView.detachedForBackground = isInBackground
        let desiredPlayer: AVPlayer? = isInBackground ? nil : player
        if uiView.playerLayer.player !== desiredPlayer {
            uiView.playerLayer.player = desiredPlayer
        }
        uiView.onVideoRectChanged = onVideoRectChanged
        applyGravity(to: uiView.playerLayer)
        if !isInBackground {
            uiView.emitVideoRect()
        }
    }

    private func applyGravity(to layer: AVPlayerLayer) {
        switch frameMode {
        case .fit: layer.videoGravity = .resizeAspect
        case .zoom: layer.videoGravity = .resizeAspectFill
        case .fill: layer.videoGravity = .resize
        }
    }

    final class PlayerLayerUIView: UIView {
        override static var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
        weak var boundPlayer: AVPlayer?
        var allowBackgroundAudio = true
        var detachedForBackground = false
        var onVideoRectChanged: ((CGRect, CGSize) -> Void)?
        private var rectObservation: NSKeyValueObservation?
        private var bgToken: NSObjectProtocol?
        private var fgToken: NSObjectProtocol?
        private var lastRect: CGRect = .zero

        override init(frame: CGRect) {
            super.init(frame: frame)
            backgroundColor = .black
            rectObservation = playerLayer.observe(\.videoRect, options: [.new]) { [weak self] _, _ in
                DispatchQueue.main.async { self?.emitVideoRect() }
            }
            let nc = NotificationCenter.default
            // Detach playerLayer synchronously before UIKit finishes background transition so AVPlayer continues audio.
            bgToken = nc.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self, self.allowBackgroundAudio else { return }
                    self.detachedForBackground = true
                    self.playerLayer.player = nil
                }
            }
            fgToken = nc.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self else { return }
                    self.detachedForBackground = false
                    if self.playerLayer.player !== self.boundPlayer {
                        self.playerLayer.player = self.boundPlayer
                    }
                }
            }
        }

        deinit {
            if let bgToken { NotificationCenter.default.removeObserver(bgToken) }
            if let fgToken { NotificationCenter.default.removeObserver(fgToken) }
        }

        required init?(coder: NSCoder) { fatalError() }

        override func layoutSubviews() {
            super.layoutSubviews()
            emitVideoRect()
        }

        func emitVideoRect() {
            guard playerLayer.player != nil else { return }
            let rect = playerLayer.videoRect
            let natural = playerLayer.player?.currentItem?.presentationSize ?? .zero
            if rect != lastRect || natural.width > 0 {
                lastRect = rect
                onVideoRectChanged?(rect, natural)
            }
        }
    }
}

// MARK: - Native UIKit Multi-Gesture Recognizer Overlay (Zero Gesture Conflict)

private struct PlayerGestureHost: UIViewRepresentable {
    let safeTop: CGFloat
    let safeBottom: CGFloat
    let onSingleTap: () -> Void
    let onDoubleTap: () -> Void
    let onLongPressStart: () -> Void
    let onLongPressEnd: () -> Void
    let onSeekDragChanged: (CGFloat, CGFloat) -> Void
    let onSeekDragEnded: (CGFloat, CGFloat) -> Void
    let onEpisodeSwipeChanged: (CGFloat) -> Void
    let onEpisodeSwipeEnded: (CGFloat, CGFloat) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.backgroundColor = .clear
        let coord = context.coordinator

        let doubleTap = UITapGestureRecognizer(target: coord, action: #selector(Coordinator.handleDoubleTap))
        doubleTap.numberOfTapsRequired = 2

        let singleTap = UITapGestureRecognizer(target: coord, action: #selector(Coordinator.handleSingleTap))
        singleTap.numberOfTapsRequired = 1
        singleTap.require(toFail: doubleTap)

        let longPress = UILongPressGestureRecognizer(target: coord, action: #selector(Coordinator.handleLongPress(_:)))
        longPress.minimumPressDuration = 0.35
        longPress.allowableMovement = 20

        let pan = UIPanGestureRecognizer(target: coord, action: #selector(Coordinator.handlePan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = coord

        view.addGestureRecognizer(doubleTap)
        view.addGestureRecognizer(singleTap)
        view.addGestureRecognizer(longPress)
        view.addGestureRecognizer(pan)
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.parent = self
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var parent: PlayerGestureHost
        private var panMode: Int = 0 // 0=none, 1=seek, 2=episode
        private var verticalSafe = false

        init(parent: PlayerGestureHost) { self.parent = parent }

        @objc func handleSingleTap() { parent.onSingleTap() }
        @objc func handleDoubleTap() { parent.onDoubleTap() }

        @objc func handleLongPress(_ gr: UILongPressGestureRecognizer) {
            switch gr.state {
            case .began:
                parent.onLongPressStart()
            case .ended, .cancelled, .failed:
                parent.onLongPressEnd()
            default:
                break
            }
        }

        @objc func handlePan(_ gr: UIPanGestureRecognizer) {
            guard let view = gr.view else { return }
            let t = gr.translation(in: view)
            switch gr.state {
            case .began:
                panMode = 0
                let loc = gr.location(in: view)
                verticalSafe = PlaybackPolicy.isSafeVerticalSwipeOrigin(
                    startY: loc.y,
                    viewHeight: view.bounds.height,
                    topEdge: max(44, parent.safeTop + 18),
                    bottomEdge: max(44, parent.safeBottom + 18)
                )
            case .changed:
                if panMode == 0 {
                    if verticalSafe && abs(t.y) > 22 && abs(t.y) > abs(t.x) * 1.15 {
                        panMode = 2
                    } else if abs(t.x) > 22 && abs(t.x) >= abs(t.y) {
                        panMode = 1
                    }
                }
                if panMode == 1 {
                    parent.onSeekDragChanged(t.x, view.bounds.width)
                } else if panMode == 2 {
                    parent.onEpisodeSwipeChanged(t.y)
                }
            case .ended:
                if panMode == 1 {
                    parent.onSeekDragEnded(t.x, view.bounds.width)
                } else if panMode == 2 {
                    parent.onEpisodeSwipeEnded(t.x, t.y)
                }
                panMode = 0
            case .cancelled, .failed:
                panMode = 0
            default:
                break
            }
        }
    }
}
