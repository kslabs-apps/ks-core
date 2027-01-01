package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.audio.AudioChain
import com.ks.utility.playbackengine.audio.AudioSupport
import com.ks.utility.playbackengine.player.Chapter
import com.ks.utility.playbackengine.player.EncryptedMediaSource
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.clampSpeed
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.WakeGate
import com.ks.utility.playbackengine.player.Track
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.ks.utility.playbackengine.net.PinnedProxy
import com.ks.utility.playbackengine.net.classifyStreamFailure
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The desktop engine (macOS and Windows): libVLC 3.x, drawing through video callbacks.
 *
 * Every libVLC call runs on one thread of its own, in order, so the interface never waits for
 * libVLC and libVLC is never called from two threads at once. The state is polled five times a
 * second, which is enough for the time display and simpler than libVLC's event callbacks.
 */
class VlcPlayerEngine private constructor(
    private val vlc: LoadedVlc?,
    private val extraArgs: List<String>,
    /**
     * A media option that decodes in hardware (macOS: VideoToolbox), used for files without
     * subtitles, since libVLC cannot draw subtitles onto those frames; null for none.
     */
    private val hardwareOption: String?,
    /** The platform's own video output (macOS's layer), tried before the app draws frames itself. */
    private val videoOutput: NativeVideoOutput?,
    /** How long a stream may take to start playing before it is reported as an error. */
    private val openTimeoutMs: Long = STREAM_OPEN_TIMEOUT_MS,
    /** How long a stream's colours may be looked for, counted from when playback is asked for. */
    private val colourBudgetMs: Long = StreamColour.BUDGET_MS,
) : PlayerEngine {

    private val _state = MutableStateFlow(
        if (vlc == null) PlaybackState(error = PlayerError.EngineMissing) else PlaybackState(),
    )
    override val state: StateFlow<PlaybackState> = _state

    internal val frames = VideoFrames()

    /** The stages of the newest open, from the call to the first picture drawn (AST-047). */
    internal val timeline = OpenTimeline()
    /** The open that is wanted now; an earlier one still waiting its turn on the libVLC thread does nothing. -1: none. */
    @Volatile private var wantedOpen = -1L
    /** The newest stream's colour read, cancelled when another open or a stop replaces it. */
    @Volatile private var activeRead: StreamColour.Read? = null
    /** A stream's colour read the platform output will wait for in its format callback; null when none is outstanding. */
    @Volatile private var pendingNative: StreamColour.Read? = null
    /** Every change of the platform output's colours and of [pendingNative] happens under this: the player thread and libVLC's video thread both make them. */
    private val nativeLock = Any()
    /** The output waits in the format callback ([NativeVideoOutput.installGated]). */
    @Volatile private var nativeGated = false

    /**
     * The platform's video output in use (macOS's layer), or null when the app draws frames
     * itself. Compose state, so the video surface switches once libVLC has taken it.
     */
    private val nativeOutputState = androidx.compose.runtime.mutableStateOf<NativeVideoOutput?>(null)
    internal val nativeOutput: NativeVideoOutput? get() = nativeOutputState.value

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "libvlc").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    /** Separate daemon timer so an open timeout still fires when the single-threaded libVLC executor is blocked. */
    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "libvlc-watchdog").apply { isDaemon = true }
    }
    private val openGeneration = AtomicLong(0L)
    /**
     * The open whose item libVLC has now. It is behind [openGeneration] from the moment another item is wanted
     * until the libVLC thread gets to it: what libVLC says meanwhile is of the earlier item. libVLC thread only.
     */
    private var startedGeneration = 0L
    @Volatile private var timedOutGeneration = -1L
    private val watchdogLock = Any()
    private var watchdogFuture: ScheduledFuture<*>? = null
    /** Internal test hook called after the open-timeout watchdog closes the proxy. */
    @Volatile internal var onOpenTimeoutHook: (() -> Unit)? = null

    private val lib = vlc?.lib
    private val statsEnabled: Boolean = STATS_ARG in extraArgs
    private var instance: Pointer? = null
    private var player: Pointer? = null
    private var wantedVolume = 100
    private var wantedMute = false
    private var wantedSpeed = 1f
    @Volatile private var wantedSubtitleDelayMs = 0L
    @Volatile private var wantedAudioDelayMs = 0L
    @Volatile private var lastSnapshotFailure: String? = null
    @Volatile private var videoEffects: AudioChain? = null
    @Volatile private var musicEffects: AudioChain? = null
    @Volatile private var comparing = false
    /** The chain last given to libVLC; only touched on the libVLC thread. */
    private var appliedEffects: Any? = UNSET
    private var everPlayed = false
    /** Immutable (generation, deadline) pair so timeout checks never mix one open's deadline with another's generation. */
    internal data class PendingOpen(val generation: Long, val deadlineNs: Long)
    private val pendingOpen = AtomicReference<PendingOpen?>(null)

    private fun clearPendingOpen(forGeneration: Long? = null) {
        if (forGeneration == null) {
            pendingOpen.set(null)
            return
        }
        while (true) {
            val current = pendingOpen.get() ?: return
            if (current.generation != forGeneration) return
            if (pendingOpen.compareAndSet(current, null)) return
        }
    }

    internal fun pendingOpenForTest(): PendingOpen? = pendingOpen.get()
    internal fun setPendingOpenForTest(pending: PendingOpen?) { pendingOpen.set(pending) }
    private val pendingSeek = AtomicLong(-1)
    private val seeks = SeekView()
    /** Whether the current file decodes in hardware ([hardwareOption]); only touched on the libVLC thread. */
    private var hardwareNow = false
    private var currentPath: String? = null
    private var slaveAfterSwitch: String? = null
    private var spuAfterSwitch: Int? = null

    /** What covers the video's bottom, as the surface last said; null while nothing does. */
    @Volatile private var subtitleClearance: SubtitleClearance? = null
    private var subtitleMargin: SubtitleMargin? = null
    /** The margin last set; only touched on the libVLC thread. */
    private var appliedMargin = 0
    private var appliedScale = 100

    /** How full libVLC's buffer is, in percent, from its buffering events. */
    @Volatile private var bufferedPercent = 100f

    /**
     * Lets the poll loop sleep with no timer while nothing is playing, opening or settling, and
     * wakes it for what could change that: a call to the engine, or one of libVLC's own events
     * (AST-042, specs/playback-contract.md "Wake-ups").
     */
    private val pollGate = WakeGate()
    /** Wakes a 1 Hz HUD-hidden poll sleep early when controls reappear or a command arrives. */
    private val cadenceGate = WakeGate()
    /** Hint from the UI layer: true keeps 5 Hz polling, false drops steady-state playback to 1 Hz. */
    @Volatile private var hudVisible = true
    /** Set when libVLC signals ES/length changes or playback opens/switches tracks. */
    private val tracksDirty = AtomicBoolean(true)
    /** [System.nanoTime] until which the loop keeps polling whatever the state says, after a call or an event. */
    @Volatile private var awakeUntil = 0L
    private val onStateEvent = LibVlc.EventCallback { _, _ -> stayAwake() }
    private val onTrackEvent = LibVlc.EventCallback { _, _ ->
        tracksDirty.set(true)
        stayAwake()
    }

    private fun stayAwake(forMs: Long = AWAKE_MS) {
        awakeUntil = maxOf(awakeUntil, System.nanoTime() + forMs * 1_000_000)
        pollGate.wake()
        cadenceGate.wake()
    }

    // libvlc_event_t: int type, void *p_obj, then the event's data (here float new_cache) at byte 16.
    private val onBuffering = LibVlc.EventCallback { event, _ -> bufferedPercent = event.getFloat(16) }

    /** The libVLC version in use, or null when it could not be loaded. */
    val vlcVersion: String? = vlc?.version

    init {
        if (lib != null) scope.launch {
            FrameStats.mark("libvlcNewStart")
            val args = vlcArgs(withStats = FrameStats.enabled || STATS_ARG in extraArgs) + extraArgs.filter { it != STATS_ARG }
            val inst = lib.libvlc_new(args.size, args)
            val mp = inst?.let(lib::libvlc_media_player_new)
            if (inst == null || mp == null) {
                _state.value = PlaybackState(error = PlayerError.EngineMissing)
                return@launch
            }
            // The platform's own video output when it has one (macOS), else the app draws the frames.
            val location = vlc?.location
            val gated = videoOutput != null && location != null && videoOutput.installGated(location.libDir, mp, ::awaitNativeColour)
            nativeGated = gated
            if (videoOutput != null && location != null && (gated || videoOutput.install(location.libDir, mp))) {
                nativeOutputState.value = videoOutput
                if (FrameStats.enabled) FrameStats.watch(videoOutput)
            } else {
                lib.libvlc_video_set_format_callbacks(mp, frames.format, frames.cleanup)
                lib.libvlc_video_set_callbacks(mp, frames.lockFrame, null, frames.display, null)
            }
            lib.libvlc_media_player_event_manager(mp)?.let { events ->
                lib.libvlc_event_attach(events, LibVlc.EVENT_BUFFERING, onBuffering, null)
                // What can change the state while nothing is polling it.
                for (type in WAKE_EVENTS) lib.libvlc_event_attach(events, type, onStateEvent, null)
                // Track/chapter list changes: refresh only on transitions or these events.
                for (type in TRACK_EVENTS) lib.libvlc_event_attach(events, type, onTrackEvent, null)
            }
            TestSteps.start(this@VlcPlayerEngine)
            instance = inst
            player = mp
            subtitleMargin = location?.let { SubtitleMargin.load(it.libDir) }?.also { it.prepare(mp) }
            applyEffects(lib, mp, audioOnly = false)
            FrameStats.mark("libvlcReady")
            poll()
        }
    }

    /** From the surface: [clearance] of the video is under controls, so subtitles stand above them. */
    internal fun clearSubtitles(clearance: SubtitleClearance?) {
        subtitleClearance = clearance
        scope.launch { player?.let { applySubtitleMargin(it, always = false) } }
    }

    /** [always] sets it even when unchanged: a new video output starts from the player's value. */
    private fun applySubtitleMargin(mp: Pointer, always: Boolean) {
        val l = lib ?: return
        val margin = subtitleMargin ?: return
        val clearance = subtitleClearance
        var pixels = 0
        var scale = 100
        if (clearance != null) {
            val width = IntByReference()
            val height = IntByReference()
            if (l.libvlc_video_get_size(mp, 0, width, height) == 0) {
                pixels = subtitleLift(clearance, width.value, height.value)
                scale = subtitleScalePercent(clearance, width.value, height.value)
            }
        }
        if (scale != appliedScale || (always && scale != 100)) {
            appliedScale = scale
            margin.setScale(mp, scale)
        }
        if (pixels == appliedMargin && !(always && pixels != 0)) return
        appliedMargin = pixels
        margin.set(mp, pixels)
    }

    private inline fun call(crossinline block: LibVlc.(Pointer) -> Unit) {
        val l = lib ?: return
        stayAwake()
        scope.launch { player?.let { l.block(it) } }
    }

    /** The question to a failed stream's server about why; null while nothing failed. */
    private var classifying: Deferred<PlayerError>? = null

    /** A [PinnedProxy] tagged with the open generation that created it. */
    private class OwnedProxy(val generation: Long, val proxy: PinnedProxy)

    /**
     * The local route of pinned media: libVLC cannot check a server key the host chose, so it
     * fetches through [PinnedProxy], which can. Null for other media; replaced with the media.
     */
    private val proxyRef = AtomicReference<OwnedProxy?>()
    private val proxy: PinnedProxy?
        get() = proxyRef.get()?.proxy

    private val encryptedSources = ConcurrentHashMap<String, EncryptedMediaSource>()
    @Volatile private var activeCallback: CallbackMediaSession? = null

    internal fun currentOpenGeneration(): Long = openGeneration.get()

    internal fun currentProxyGeneration(): Long? = proxyRef.get()?.generation

    internal fun closeProxy(forGeneration: Long? = null) {
        if (forGeneration == null) {
            proxyRef.getAndSet(null)?.proxy?.close()
            return
        }
        while (true) {
            val current = proxyRef.get() ?: return
            if (current.generation != forGeneration) return
            if (proxyRef.compareAndSet(current, null)) {
                current.proxy.close()
                return
            }
        }
    }

    private fun closeCallbackMedia() {
        activeCallback?.closeAll()
        activeCallback = null
    }

    override fun registerEncryptedSource(source: EncryptedMediaSource) {
        encryptedSources[source.uri] = source
    }

    override fun unregisterEncryptedSource(uri: String) {
        encryptedSources.remove(uri)
    }

    /** The colours for the platform output: given before the first picture is made (its format callback waits here). */
    private fun awaitNativeColour() {
        val read = pendingNative ?: return
        val colour = read.await()
        synchronized(nativeLock) {
            // An open, a stop or another item took its place while this waited: its colours are not for the new item.
            if (pendingNative !== read) return
            pendingNative = null
            prepareNative(colour)
        }
        timeline.mark(OpenTimeline.Stage.ColourKnown)
    }

    private fun prepareNative(c: VideoColour) = synchronized(nativeLock) {
        nativeOutput?.prepare(c.primaries, c.transfer, c.matrix, c.fullRange, c.hdr?.mastering, c.hdr?.lightLevel)
    }

    private fun armOpenWatchdog(generation: Long) {
        val task = Runnable { onOpenTimeout(generation) }
        synchronized(watchdogLock) {
            if (openGeneration.get() != generation || watchdogExecutor.isShutdown) return
            watchdogFuture?.cancel(false)
            watchdogFuture = runCatching {
                watchdogExecutor.schedule(task, openTimeoutMs, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    /** With [forGeneration]: only while that open is still the wanted one, so never a newer one's limit. */
    private fun cancelOpenWatchdog(forGeneration: Long? = null) {
        synchronized(watchdogLock) {
            if (forGeneration != null && openGeneration.get() != forGeneration) return
            watchdogFuture?.cancel(false)
            watchdogFuture = null
        }
    }

    internal fun onOpenTimeout(generation: Long) {
        if (openGeneration.get() != generation) return
        var didTimeOut = false
        _state.update { current ->
            didTimeOut = false
            if (openGeneration.get() != generation || current.status != PlaybackStatus.Opening) {
                current
            } else {
                didTimeOut = true
                current.copy(
                    status = PlaybackStatus.Error,
                    error = PlayerError.Network,
                    buffering = false,
                    timedOut = true,
                )
            }
        }
        if (!didTimeOut) return
        timedOutGeneration = generation
        clearPendingOpen(forGeneration = generation)
        cancelOpenWatchdog(forGeneration = generation)
        // Close only this generation's proxy so a late timeout never closes a newer open's proxy.
        closeProxy(forGeneration = generation)
        onOpenTimeoutHook?.invoke()
        stayAwake()
        scope.launch {
            if (openGeneration.get() == generation) {
                player?.let { lib?.libvlc_media_player_stop(it) }
            }
        }
    }

    /** Ends what an earlier open still runs: its watchdog, its colour read and the output's wait for it. */
    private fun dropOpen(): Long {
        val generation = openGeneration.incrementAndGet()
        clearPendingOpen()
        cancelOpenWatchdog()
        wantedOpen = -1
        synchronized(nativeLock) { pendingNative = null }
        activeRead?.cancel()
        activeRead = null
        return generation
    }

    /** With JAIPLAYER_PERF=1 and a platform output: notes its first decoded and shown pictures of open [number]. */
    private fun watchNativeFrames(output: NativeVideoOutput, number: Long) {
        val before = output.frameCounts()
        Thread({
            val end = System.nanoTime() + 30_000_000_000L
            var decoded = false
            while (wantedOpen == number && System.nanoTime() < end) {
                val now = output.frameCounts()
                if (!decoded && now[0] > before[0]) { decoded = true; timeline.mark(OpenTimeline.Stage.FirstFrameDecoded, number) }
                if (now[1] > before[1]) { timeline.mark(OpenTimeline.Stage.FirstFramePresented, number); return@Thread }
                Thread.sleep(2)
            }
        }, "open-timing").apply { isDaemon = true }.start()
    }

    override fun capabilities() = desktopCapabilities(platformHdr = nativeOutput != null)

    override fun open(media: MediaRef, startPositionMs: Long) {
        val l = lib ?: return
        tracksDirty.set(true)
        stayAwake()
        // Everything the earlier open still runs ends at once, here, not when the libVLC thread gets to it.
        val generation = dropOpen()
        val number = timeline.begin()
        wantedOpen = number
        frames.onFirstDecoded = { timeline.mark(OpenTimeline.Stage.FirstFrameDecoded, number) }
        frames.onFirstPresented = { timeline.mark(OpenTimeline.Stage.FirstFramePresented, number) }
        frames.onColour = { timeline.mark(OpenTimeline.Stage.ColourKnown, number) }
        _state.update {
            it.copy(status = PlaybackStatus.Opening, media = media, positionMs = startPositionMs.coerceAtLeast(0), durationMs = 0, buffering = true, error = it.error.takeIf { e -> e == PlayerError.EngineMissing },
                hasVideo = false, audioTracks = emptyList(), subtitleTracks = emptyList(), timedOut = false, chapters = emptyList(),
                audioTrackId = null, subtitleTrackId = null, seekable = true, refusedSeeks = 0, subtitleDelayMs = 0L, audioDelayMs = 0L)
        }
        wantedSubtitleDelayMs = 0L
        wantedAudioDelayMs = 0L
        // Arm the off-thread watchdog before queuing blocking native calls (stop/play) on the libVLC thread.
        if (media.isStream) armOpenWatchdog(generation)
        seeks.forget()
        stayAwake()
        scope.launch {
            // Replaced, stopped, or timed out before it began: there is nothing to start.
            if (wantedOpen != number || openGeneration.get() != generation || timedOutGeneration == generation) return@launch
            val inst = instance ?: return@launch
            val mp = player ?: return@launch
            timeline.mark(OpenTimeline.Stage.OnPlayerThread, number)
            FrameStats.mark("mediaOpen")
            startedGeneration = generation
            everPlayed = false
            classifying = null
            clearPendingOpen(forGeneration = generation)
            closeProxy()
            l.libvlc_media_player_stop(mp)
            closeCallbackMedia()
            frames.clear()
            applyEffects(l, mp, audioOnly = false)
            bufferedPercent = 100f
            if (wantedOpen != number || openGeneration.get() != generation || timedOutGeneration == generation) return@launch
            nativeOutput?.let { if (FrameStats.enabled) watchNativeFrames(it, number) }

            val encrypted = encryptedSources[media.uri]
            if (encrypted != null) {
                currentPath = null
                val session = CallbackMediaSession(encrypted.factory).also { activeCallback = it }
                val colour = session.readColour()
                frames.expectColour(colour)
                prepareNative(colour)
                timeline.mark(OpenTimeline.Stage.ColourKnown, number)
                if (!startCallback(l, inst, mp, session, startMs = startPositionMs.coerceAtLeast(0))) {
                    closeCallbackMedia()
                    _state.update { it.copy(status = PlaybackStatus.Error, error = PlayerError.CannotOpen) }
                }
                timeline.mark(OpenTimeline.Stage.PlayCalled, number)
                FrameStats.mark("mediaStarted")
                return@launch
            }

            // A stream goes to libVLC as its URL; a file as its path.
            val path = if (media.isStream) {
                if (media.serverPins.isEmpty()) {
                    media.uri
                } else {
                    val pinned = PinnedProxy(media.serverPins, media.headers)
                    proxyRef.getAndSet(OwnedProxy(generation, pinned))?.proxy?.close()
                    if (openGeneration.get() != generation || timedOutGeneration == generation) {
                        closeProxy(forGeneration = generation)
                        return@launch
                    }
                    pinned.address(media.uri)
                }
            } else {
                runCatching { File(URI(media.uri)).path }.getOrNull()
            }
            currentPath = path
            // HDR is tone-mapped by the surface, which needs the colours the media states. Where
            // none are found the surface guesses them from the picture's size. A file's are read
            // here, at once; a stream's are looked for beside the start of playback, and the first
            // picture waits for them (VideoFrames.format, or the output's format callback).
            if (media.isStream && path != null) {
                val read = StreamColour.start(path, colourBudgetMs)
                activeRead = read
                if (wantedOpen != number) { read.cancel(); return@launch }
                when {
                    nativeOutput == null -> frames.expectColour(VideoColour.Unknown, read)
                    nativeGated -> {
                        frames.expectColour(VideoColour.Unknown)
                        // Until this item's colours arrive the output holds none: the earlier item's
                        // (an HDR10 one's mastering data) must not tag this item's first picture.
                        synchronized(nativeLock) {
                            prepareNative(VideoColour.Unknown)
                            pendingNative = read
                        }
                    }
                    else -> {
                        // This output cannot wait for them: they are known before playback starts, as they were.
                        val colour = read.await()
                        frames.expectColour(colour)
                        prepareNative(colour)
                        timeline.mark(OpenTimeline.Stage.ColourKnown, number)
                    }
                }
            } else {
                val colour = path?.let { VideoColour.read(it) } ?: VideoColour.Unknown
                frames.expectColour(colour)
                prepareNative(colour)
                timeline.mark(OpenTimeline.Stage.ColourKnown, number)
            }
            if (wantedOpen != number || openGeneration.get() != generation || timedOutGeneration == generation) return@launch
            // A stream's subtitle tracks are not known in advance, so it decodes in software,
            // which can always draw them.
            val hardware = hardwareOption != null && path != null && !media.isStream && !hasSubtitles(l, inst, path)
            if (path == null || !start(l, inst, mp, path, hardware, startMs = startPositionMs.coerceAtLeast(0))) {
                cancelOpenWatchdog(forGeneration = generation)
                _state.update { it.copy(status = PlaybackStatus.Error, error = PlayerError.CannotOpen) }
            } else if (media.isStream && openGeneration.get() == generation && timedOutGeneration != generation) {
                pendingOpen.set(PendingOpen(generation, System.nanoTime() + openTimeoutMs * 1_000_000))
            }
            timeline.mark(OpenTimeline.Stage.PlayCalled, number)
            FrameStats.mark("mediaStarted")
        }
    }

    /** Starts an in-memory [session] via `libvlc_media_new_callbacks`; false if libVLC refuses it. */
    private fun startCallback(
        l: LibVlc,
        inst: Pointer,
        mp: Pointer,
        session: CallbackMediaSession,
        startMs: Long,
    ): Boolean {
        val m = l.libvlc_media_new_callbacks(
            inst,
            session.openCb,
            session.readCb,
            session.seekCb,
            session.closeCb,
            null,
        ) ?: return false
        if (startMs > 0) l.libvlc_media_add_option(m, ":start-time=${startMs / 1000.0}")
        l.libvlc_media_player_set_media(mp, m)
        l.libvlc_media_release(m)
        hardwareNow = false
        return l.libvlc_media_player_play(mp) == 0
    }

    /** Starts [path] from [startMs], decoding in hardware or software; false if libVLC refuses it. */
    private fun start(l: LibVlc, inst: Pointer, mp: Pointer, path: String, hardware: Boolean, startMs: Long): Boolean {
        val stream = MediaRef(path, "").isStream
        val m = (if (stream) l.libvlc_media_new_location(inst, path) else l.libvlc_media_new_path(inst, path)) ?: return false
        if (hardware) hardwareOption?.let { l.libvlc_media_add_option(m, it) }
        if (startMs > 0) l.libvlc_media_add_option(m, ":start-time=${startMs / 1000.0}")
        l.libvlc_media_player_set_media(mp, m)
        l.libvlc_media_release(m)
        hardwareNow = hardware
        return l.libvlc_media_player_play(mp) == 0
    }

    /**
     * Whether subtitles may show for [path]: a subtitle file beside it (libVLC loads those by
     * itself) or a subtitle track inside it (a quick parse of the local file).
     */
    private fun hasSubtitles(l: LibVlc, inst: Pointer, path: String): Boolean {
        val file = File(path)
        val base = file.nameWithoutExtension.lowercase()
        val beside = file.parentFile?.listFiles()?.any { f ->
            f.extension.lowercase() in SUBTITLE_EXTENSIONS && f.name.lowercase().startsWith(base)
        } ?: false
        if (beside) return true
        return runCatching {
            val m = l.libvlc_media_new_path(inst, path) ?: return@runCatching true
            try {
                l.libvlc_media_parse(m)
                val ref = com.sun.jna.ptr.PointerByReference()
                val count = l.libvlc_media_tracks_get(m, ref)
                val tracks = ref.value
                val text = tracks != null && (0 until count).any { i ->
                    tracks.getPointer(i.toLong() * Native.POINTER_SIZE).getInt(TRACK_TYPE_OFFSET) == TRACK_TEXT
                }
                if (tracks != null) l.libvlc_media_tracks_release(tracks, count)
                text
            } finally {
                l.libvlc_media_release(m)
            }
        }.getOrDefault(true)
    }

    /**
     * Restarts the current file at the same place with software decoding, so subtitles can be
     * drawn; then adds [slave] or selects [spu] once it plays. Runs on the libVLC thread.
     */
    private fun switchToSoftware(l: LibVlc, mp: Pointer, slave: String? = null, spu: Int? = null) {
        val inst = instance ?: return
        val callbackSession = activeCallback
        val path = currentPath
        if (callbackSession == null && path == null) return
        val position = l.libvlc_media_player_get_time(mp).coerceAtLeast(0)
        slaveAfterSwitch = slave
        spuAfterSwitch = spu
        l.libvlc_media_player_stop(mp)
        if (callbackSession != null) {
            startCallback(l, inst, mp, callbackSession, startMs = position)
        } else if (path != null) {
            start(l, inst, mp, path, hardware = false, startMs = position)
        }
    }

    override fun play() = call { mp ->
        when (libvlc_media_player_get_state(mp)) {
            LibVlc.STATE_PAUSED -> libvlc_media_player_set_pause(mp, 0)
            LibVlc.STATE_ENDED, LibVlc.STATE_STOPPED -> {
                libvlc_media_player_stop(mp)
                libvlc_media_player_play(mp)
            }
            else -> libvlc_media_player_play(mp)
        }
    }

    override fun pause() = call { mp -> libvlc_media_player_set_pause(mp, 1) }

    override fun seekTo(positionMs: Long) {
        if (!_state.value.seekable) {
            _state.update { it.copy(refusedSeeks = it.refusedSeeks + 1) }
            return
        }
        seeks.ask(_state.value.positionMs, positionMs)
        _state.update { it.copy(positionMs = positionMs) }
        stayAwake()
        // Seeks are coalesced: while one runs, newer requests replace each other, and only the
        // last one is sent. Dragging the bar or holding an arrow key never builds a queue.
        if (pendingSeek.getAndSet(positionMs) < 0) call { mp ->
            val target = pendingSeek.getAndSet(-1)
            if (target >= 0) libvlc_media_player_set_time(mp, target)
        }
    }

    override fun setVolume(volume: Int) {
        wantedVolume = volume.coerceIn(0, 100)
        _state.update { it.copy(volume = wantedVolume) }
        call { mp -> libvlc_audio_set_volume(mp, wantedVolume) }
    }

    override fun setMuted(muted: Boolean) {
        wantedMute = muted
        _state.update { it.copy(muted = muted) }
        call { mp -> libvlc_audio_set_mute(mp, if (muted) 1 else 0) }
    }

    override fun setSpeed(speed: Float) {
        wantedSpeed = clampSpeed(speed)
        _state.update { it.copy(speed = wantedSpeed) }
        call { mp -> libvlc_media_player_set_rate(mp, wantedSpeed) }
    }

    override val audioSupport = AudioSupport.Equalizer

    override fun setAudioEffects(video: AudioChain?, music: AudioChain?) {
        videoEffects = video
        musicEffects = music
        call { mp -> applyEffects(this, mp, audioOnly = isAudioOnly()) }
    }

    override fun compareOriginal(held: Boolean) {
        comparing = held
        call { mp -> applyEffects(this, mp, audioOnly = isAudioOnly()) }
    }

    /** Known to be music: a second has played and no video frame has come. */
    private fun isAudioOnly(): Boolean = _state.value.let { it.status == PlaybackStatus.Playing && !it.hasVideo && it.positionMs >= 1000 }

    /**
     * libVLC's equalizer, with its preamp lowered by the curve's highest boost so nothing clips
     * ([VLC_UNITY_PREAMP_DB] is unchanged level: measured, as VLC's own flat preset).
     * Null switches it off, and the audio passes unchanged. Runs on the libVLC thread.
     */
    private fun applyEffects(l: LibVlc, mp: Pointer, audioOnly: Boolean) {
        val chain = if (audioOnly) musicEffects else videoEffects
        val wanted: Any? = if (comparing && chain != null) chain to "original" else chain
        if (wanted == appliedEffects) return
        appliedEffects = wanted
        if (chain == null) {
            l.libvlc_media_player_set_equalizer(mp, null)
            return
        }
        val eq = l.libvlc_audio_equalizer_new() ?: return
        try {
            // A mode is played with its highest boost taken off, so nothing clips; that leaves it
            // quieter than the original. Compared with it, the original is lowered by as much.
            val preamp = if (comparing) VLC_UNITY_PREAMP_DB + chain.loudnessChangeDb else VLC_UNITY_PREAMP_DB - chain.peakBoostDb
            l.libvlc_audio_equalizer_set_preamp(eq, preamp.coerceIn(-20f, VLC_UNITY_PREAMP_DB))
            chain.bandsDb.forEachIndexed { band, db ->
                l.libvlc_audio_equalizer_set_amp_at_index(eq, if (comparing) 0f else db.coerceIn(-20f, 20f), band)
            }
            l.libvlc_media_player_set_equalizer(mp, eq)
        } finally {
            l.libvlc_audio_equalizer_release(eq)
        }
    }

    override fun selectAudioTrack(id: Int) {
        _state.update { it.copy(audioTrackId = id) }
        tracksDirty.set(true)
        call { mp -> libvlc_audio_set_track(mp, id) }
    }

    override fun selectSubtitleTrack(id: Int?) {
        _state.update { it.copy(subtitleTrackId = id) }
        tracksDirty.set(true)
        call { mp ->
            if (hardwareNow && id != null) switchToSoftware(this, mp, spu = id) else libvlc_video_set_spu(mp, id ?: -1)
        }
    }

    override fun addSubtitle(uri: String) {
        tracksDirty.set(true)
        call { mp ->
            // A subtitle link of pinned media is checked like the media itself.
            @Suppress("NAME_SHADOWING")
            val uri = proxy?.takeIf { MediaRef(uri, "").isStream }?.address(uri) ?: uri
            if (hardwareNow) switchToSoftware(this, mp, slave = uri) else libvlc_media_player_add_slave(mp, LibVlc.SLAVE_SUBTITLE, uri, 1)
        }
    }

    override fun setSubtitleDelay(delayMs: Long) {
        val clamped = delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS)
        wantedSubtitleDelayMs = clamped
        _state.update { it.copy(subtitleDelayMs = clamped) }
        call { mp -> libvlc_video_set_spu_delay(mp, clamped * 1_000L) }
    }

    override fun setAudioDelay(delayMs: Long) {
        val clamped = delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS)
        wantedAudioDelayMs = clamped
        _state.update { it.copy(audioDelayMs = clamped) }
        call { mp -> libvlc_audio_set_delay(mp, clamped * 1_000L) }
    }

    override fun stepFrameForward() {
        stayAwake()
        call { mp ->
            libvlc_media_player_next_frame(mp)
        }
    }

    override fun stepFrameBack() {
        // libVLC 3.x has no previous-frame API; pause and step back ~1 frame (24 fps).
        val target = (_state.value.positionMs - FRAME_BACK_MS).coerceAtLeast(0L)
        stayAwake()
        _state.update { it.copy(positionMs = target) }
        call { mp ->
            libvlc_media_player_set_pause(mp, 1)
            libvlc_media_player_set_time(mp, target)
        }
    }

    override fun takeSnapshot(filePath: String): Boolean {
        val l = lib
        if (l == null) {
            lastSnapshotFailure = "Video engine unavailable"
            return false
        }
        if (filePath.isBlank()) {
            lastSnapshotFailure = "Empty snapshot path"
            return false
        }
        val target = File(filePath)
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            lastSnapshotFailure = "Could not create folder ${parent.absolutePath}"
            return false
        }
        val done = java.util.concurrent.CompletableFuture<Result<Unit>>()
        stayAwake()
        scope.launch {
            val mp = player
            if (mp == null) {
                done.complete(Result.failure(IllegalStateException("Player is not ready")))
                return@launch
            }
            val code = runCatching { l.libvlc_video_take_snapshot(mp, 0, target.absolutePath, 0, 0) }
            when {
                code.isFailure -> done.complete(Result.failure(code.exceptionOrNull()!!))
                code.getOrNull() != 0 -> done.complete(Result.failure(IllegalStateException("libVLC returned ${code.getOrNull()}")))
                !target.isFile || target.length() <= 0L -> done.complete(Result.failure(IllegalStateException("Snapshot file was not created or is empty")))
                else -> done.complete(Result.success(Unit))
            }
        }
        val outcome = runCatching { done.get(5, TimeUnit.SECONDS) }
            .getOrElse { Result.failure(it) }
        return if (outcome.isSuccess) {
            lastSnapshotFailure = null
            true
        } else {
            lastSnapshotFailure = outcome.exceptionOrNull()?.message ?: "Snapshot failed"
            false
        }
    }

    override fun lastSnapshotError(): String? = lastSnapshotFailure

    override fun setHudVisible(visible: Boolean) {
        val was = hudVisible
        hudVisible = visible
        if (visible && !was) {
            cadenceGate.wake()
            pollGate.wake()
        }
    }

    override fun stop() {
        dropOpen()
        tracksDirty.set(true)
        wantedSubtitleDelayMs = 0L
        wantedAudioDelayMs = 0L
        _state.update { PlaybackState(volume = it.volume, muted = it.muted, speed = it.speed, error = it.error.takeIf { e -> e == PlayerError.EngineMissing }) }
        // The picture goes at once; its buffers only after libVLC, which may be writing a frame
        // into them on its own threads, has stopped.
        frames.hide()
        call { mp ->
            closeProxy()
            libvlc_media_player_stop(mp)
            closeCallbackMedia()
            frames.clear()
        }
    }

    override fun release() {
        dropOpen()
        synchronized(watchdogLock) {
            watchdogExecutor.shutdownNow()
        }
        val l = lib
        scope.launch {
            closeProxy()
            player?.let { l?.libvlc_media_player_stop(it); l?.libvlc_media_player_release(it) }
            closeCallbackMedia()
            encryptedSources.clear()
            instance?.let { l?.libvlc_release(it) }
            player = null
            instance = null
        }.invokeOnCompletion {
            scope.cancel()
            executor.shutdown()
        }
    }

    /**
     * Number of video pictures libVLC has lost for the current media since it opened, or `null`
     * when statistics collection is off (default `collectStats = false`) or no media stats exist.
     */
    suspend fun lostPictures(): Int? = if (!statsEnabled) null else stats()?.lostPictures

    /** libVLC's counters for the current media (only with statistics on), read on the libVLC thread. */
    internal suspend fun stats(): VlcStats? = kotlinx.coroutines.withContext(scope.coroutineContext) {
        val l = lib ?: return@withContext null
        val media = player?.let(l::libvlc_media_player_get_media) ?: return@withContext null
        val mem = com.sun.jna.Memory(15L * 4)
        val ok = l.libvlc_media_get_stats(media, mem) != 0
        l.libvlc_media_release(media)
        if (!ok) null else VlcStats(
            decodedVideo = mem.getInt(6L * 4), decodedAudio = mem.getInt(7L * 4),
            displayedPictures = mem.getInt(8L * 4), lostPictures = mem.getInt(9L * 4),
            playedAudioBuffers = mem.getInt(10L * 4), lostAudioBuffers = mem.getInt(11L * 4),
        )
    }

    // ---- State polling -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class) // getCompleted, after isCompleted
    private suspend fun poll() {
        val l = lib ?: return
        var ticks = 0
        var lastVlcState = -1
        while (scope.isActive) {
            cadenceGate.drain()
            val mp = player ?: return
            val seen = seeks.begin()
            val vlcState = l.libvlc_media_player_get_state(mp)
            val current = _state.value
            if (current.media != null && current.status != PlaybackStatus.Idle) {
                var status = when (vlcState) {
                    LibVlc.STATE_OPENING -> PlaybackStatus.Opening
                    LibVlc.STATE_BUFFERING -> if (everPlayed) current.status else PlaybackStatus.Opening
                    LibVlc.STATE_PLAYING -> PlaybackStatus.Playing
                    LibVlc.STATE_PAUSED -> PlaybackStatus.Paused
                    // A stream that ends without ever playing could not be opened (a missing page, say):
                    // libVLC 3 reports it as ended.
                    // Pinned media that stops because its server was refused or lost is an error too.
                    LibVlc.STATE_ENDED -> if ((current.media.isStream && (!everPlayed || proxy?.failure != null)) ||
                        (activeCallback != null && (!everPlayed || activeCallback?.failed == true))
                    ) {
                        PlaybackStatus.Error
                    } else {
                        PlaybackStatus.Ended
                    }
                    LibVlc.STATE_ERROR -> PlaybackStatus.Error
                    else -> current.status
                }
                // A stream given up stays given up, whatever libVLC says while it stops.
                if (current.timedOut) status = PlaybackStatus.Error
                // libVLC does not say why a stream failed: its server is asked, and the error is
                // reported once, with the answer.
                if (status == PlaybackStatus.Error && current.status != PlaybackStatus.Error && current.media.isStream) {
                    val route = proxy
                    val played = everPlayed
                    val asked = classifying ?: scope.async(Dispatchers.IO) {
                        // Pinned media: the local route saw why. Without a failure there, libVLC could not play it.
                        if (route != null) {
                            route.failure ?: if (played) PlayerError.Playback else PlayerError.Unsupported
                        } else {
                            classifyStreamFailure(current.media.uri, played)
                        }
                    }.also { classifying = it }
                    if (!asked.isCompleted) status = current.status
                }
                // A subtitle came into play on a hardware-decoded file: go on in software.
                if (hardwareNow && vlcState == LibVlc.STATE_PLAYING && l.libvlc_video_get_spu(mp) >= 0) {
                    switchToSoftware(l, mp, spu = l.libvlc_video_get_spu(mp))
                }
                if (!hardwareNow && vlcState == LibVlc.STATE_PLAYING && (slaveAfterSwitch != null || spuAfterSwitch != null)) {
                    slaveAfterSwitch?.let { l.libvlc_media_player_add_slave(mp, LibVlc.SLAVE_SUBTITLE, it, 1) }
                    spuAfterSwitch?.let { l.libvlc_video_set_spu(mp, it) }
                    slaveAfterSwitch = null
                    spuAfterSwitch = null
                }
                if (vlcState == LibVlc.STATE_PLAYING && lastVlcState != LibVlc.STATE_PLAYING) {
                    // The audio output exists only once playing; apply the wanted volume then.
                    l.libvlc_audio_set_volume(mp, wantedVolume)
                    l.libvlc_audio_set_mute(mp, if (wantedMute) 1 else 0)
                    // The speed carries over from one episode to the next.
                    l.libvlc_media_player_set_rate(mp, wantedSpeed)
                    if (wantedSubtitleDelayMs != 0L) l.libvlc_video_set_spu_delay(mp, wantedSubtitleDelayMs * 1_000L)
                    if (wantedAudioDelayMs != 0L) l.libvlc_audio_set_delay(mp, wantedAudioDelayMs * 1_000L)
                    everPlayed = true
                }
                if (everPlayed || status == PlaybackStatus.Playing || status == PlaybackStatus.Paused ||
                    status == PlaybackStatus.Ended || status == PlaybackStatus.Error
                ) {
                    clearPendingOpen(forGeneration = startedGeneration)
                    cancelOpenWatchdog(forGeneration = startedGeneration)
                }
                // libVLC can stay opening for ever, with no error: report it, so the host can retry.
                // Read generation and deadline together so a concurrent open cannot receive the old item's timeout.
                val pending = pendingOpen.get()
                if (pending != null && status == PlaybackStatus.Opening && System.nanoTime() > pending.deadlineNs) {
                    onOpenTimeout(pending.generation)
                    delay(POLL_MS)
                    continue
                }
                val dirty = tracksDirty.getAndSet(false)
                val refreshTracks = if (vlcState in PLAYING_STATES) {
                    shouldRefreshTracks(vlcState, lastVlcState, dirty)
                } else {
                    if (dirty) tracksDirty.set(true)
                    false
                }
                val length = l.libvlc_media_player_get_length(mp).coerceAtLeast(0)
                val polled = if (status == PlaybackStatus.Ended) length else l.libvlc_media_player_get_time(mp).coerceAtLeast(0)
                val place = seeks.polled(seen, polled, playing = status == PlaybackStatus.Playing && bufferedPercent >= 100f)
                // Known once the file plays and states its length.
                val seekable = if (status in SEEK_KNOWN && length > 0) l.libvlc_media_player_is_seekable(mp) != 0 else current.seekable
                _state.update {
                    // Stopped, or another file was opened, since this poll began: what it found is of the last one.
                    if (it.media != current.media || openGeneration.get() != startedGeneration) return@update it
                    // Watchdog fired while this poll was running: never overwrite its timeout error back to Opening.
                    if (it.timedOut && status != PlaybackStatus.Error) return@update it
                    var next = it.copy(
                        status = status,
                        buffering = status == PlaybackStatus.Opening || (status == PlaybackStatus.Playing && bufferedPercent < 100f),
                        // A seek since then has shown its own place already (KU-081).
                        positionMs = place.positionMs?.takeIf { _ -> seeks.isCurrent(seen) } ?: it.positionMs,
                        durationMs = length,
                        seekable = seekable,
                        refusedSeeks = it.refusedSeeks + if (place.refused) 1 else 0,
                        hasVideo = frames.width > 0 || (nativeOutput?.videoWidth ?: 0) > 0,
                        error = when {
                            status != PlaybackStatus.Error -> it.error.takeIf { e -> e == PlayerError.EngineMissing }
                            it.status == PlaybackStatus.Error && it.error != null -> it.error
                            classifying?.isCompleted == true -> classifying?.getCompleted()
                            everPlayed -> PlayerError.Playback
                            else -> PlayerError.CannotOpen
                        },
                    )
                    if (refreshTracks) {
                        val languages = trackLanguages(l, mp)
                        val audio = tracks(l, l.libvlc_audio_get_track_description(mp), languages)
                        val subs = tracks(l, l.libvlc_video_get_spu_description(mp), languages)
                        next = next.copy(
                            audioTracks = audio,
                            subtitleTracks = subs,
                            audioTrackId = l.libvlc_audio_get_track(mp).takeIf { id -> id >= 0 },
                            subtitleTrackId = l.libvlc_video_get_spu(mp).takeIf { id -> id >= 0 },
                            chapters = chapters(l, mp),
                        )
                    }
                    next
                }
            }
            if (vlcState == LibVlc.STATE_PLAYING) applyEffects(l, mp, audioOnly = isAudioOnly())
            // The video's size, and with it the margin, is known only once it plays.
            if (vlcState == LibVlc.STATE_PLAYING && subtitleClearance != null) applySubtitleMargin(mp, always = lastVlcState != vlcState || ticks % 5 == 0)
            lastVlcState = vlcState
            ticks++
            if (mayPark(vlcState)) {
                pollGate.sleep()
            } else {
                val interval = pollIntervalMs(
                    vlcState = vlcState,
                    hudVisible = hudVisible,
                    buffering = bufferedPercent < 100f,
                    seekSettling = seeks.settling,
                )
                if (interval > POLL_MS) cadenceGate.sleepUpTo(interval) else delay(interval)
            }
        }
    }

    /**
     * Nothing is happening that polling would show: libVLC is paused, ended, stopped or empty,
     * no seek is settling, no stream is opening, no failure is being classified, no switch is
     * waiting to finish, and no call or event came lately. The loop then sleeps until one does.
     */
    private fun mayPark(vlcState: Int): Boolean =
        vlcState !in BUSY_STATES && System.nanoTime() > awakeUntil && !seeks.settling && pendingOpen.get() == null &&
            classifying?.isCompleted != false && slaveAfterSwitch == null && spuAfterSwitch == null

    /** The current title's chapters: `libvlc_chapter_description_t` is time offset, duration, name. */
    private fun chapters(l: LibVlc, mp: Pointer): List<Chapter> {
        val ref = com.sun.jna.ptr.PointerByReference()
        val count = l.libvlc_media_player_get_full_chapter_descriptions(mp, -1, ref)
        val list = ref.value
        if (count <= 0 || list == null) return emptyList()
        val out = (0 until count).mapNotNull { i ->
            list.getPointer(i.toLong() * Native.POINTER_SIZE)?.let { c ->
                // libVLC indents a Matroska chapter's name by its depth.
                val name = c.getPointer(2L * Long.SIZE_BYTES)?.getString(0, "UTF-8")?.trim()
                Chapter(name?.takeIf { it.isNotEmpty() }, c.getLong(0))
            }
        }
        l.libvlc_chapter_descriptions_release(list, count)
        return out
    }

    /** The language the file states for each track, by track id; a track description has none. */
    private fun trackLanguages(l: LibVlc, mp: Pointer): Map<Int, String> {
        val media = l.libvlc_media_player_get_media(mp) ?: return emptyMap()
        try {
            val ref = com.sun.jna.ptr.PointerByReference()
            val count = l.libvlc_media_tracks_get(media, ref)
            val tracks = ref.value ?: return emptyMap()
            val out = (0 until count).mapNotNull { i ->
                val track = tracks.getPointer(i.toLong() * Native.POINTER_SIZE)
                val language = track.getPointer(TRACK_LANGUAGE_OFFSET)?.getString(0, "UTF-8")?.trim()
                language?.takeIf { it.isNotEmpty() && it != "und" }?.let { track.getInt(TRACK_ID_OFFSET) to it }
            }.toMap()
            l.libvlc_media_tracks_release(tracks, count)
            return out
        } finally {
            // get_media hands over a reference of its own.
            l.libvlc_media_release(media)
        }
    }

    /** Reads a `libvlc_track_description_t` list (id, name, next) and frees it; skips "Disable" (-1). */
    private fun tracks(l: LibVlc, list: Pointer?, languages: Map<Int, String>): List<Track> {
        list ?: return emptyList()
        val out = mutableListOf<Track>()
        var p: Pointer? = list
        val ptr = Native.POINTER_SIZE.toLong()
        while (p != null) {
            val id = p.getInt(0)
            val name = p.getPointer(ptr)?.getString(0, "UTF-8")
            if (id >= 0) out += Track(id, name, languages[id])
            p = p.getPointer(ptr * 2)
        }
        l.libvlc_track_description_list_release(list)
        return out
    }

    companion object {
        private val UNSET = Any()

        /** libVLC's equalizer preamp that leaves the level unchanged (0 would lower it by 12 dB). */
        internal const val VLC_UNITY_PREAMP_DB = 12f
        internal const val POLL_MS = 200L
        /** Steady-state poll cadence when the HUD is hidden and no boundary needs 5 Hz accuracy. */
        internal const val POLL_HIDDEN_MS = 1_000L
        /** After a call or an event the loop polls at least this long, so a change that follows is seen. */
        private const val AWAKE_MS = 3_000L
        private val BUSY_STATES = setOf(LibVlc.STATE_OPENING, LibVlc.STATE_BUFFERING, LibVlc.STATE_PLAYING)
        /** libVLC 3's state event numbers: Playing, Paused, Stopped, EndReached, EncounteredError. */
        private val WAKE_EVENTS = intArrayOf(260, 261, 262, 265, 266)
        /** libVLC 3's track/chapter events: LengthChanged, ESAdded, ESDeleted, ESSelected. */
        internal val TRACK_EVENTS = intArrayOf(
            LibVlc.EVENT_LENGTH_CHANGED,
            LibVlc.EVENT_ES_ADDED,
            LibVlc.EVENT_ES_DELETED,
            LibVlc.EVENT_ES_SELECTED,
        )

        /** Whether track and chapter descriptions should be queried from libVLC on this poll. */
        internal fun shouldRefreshTracks(vlcState: Int, lastVlcState: Int, tracksDirty: Boolean): Boolean =
            vlcState != lastVlcState || tracksDirty

        /** Poll delay in ms: drops from 5 Hz to 1 Hz when playing steadily with the HUD hidden. */
        internal fun pollIntervalMs(
            vlcState: Int,
            hudVisible: Boolean,
            buffering: Boolean = false,
            seekSettling: Boolean = false,
        ): Long = if (vlcState == LibVlc.STATE_PLAYING && !hudVisible && !buffering && !seekSettling) {
            POLL_HIDDEN_MS
        } else {
            POLL_MS
        }
        /** A stream that has not started playing after this long is reported as timed out. */
        internal const val STREAM_OPEN_TIMEOUT_MS = 30_000L
        private val SEEK_KNOWN = setOf(PlaybackStatus.Playing, PlaybackStatus.Paused)
        private val PLAYING_STATES = setOf(LibVlc.STATE_PLAYING, LibVlc.STATE_PAUSED)
        private val VLC_ARGS = arrayOf("--no-video-title-show", "--no-snapshot-preview", "--no-osd")

        /** Passed in extra arguments (tests) to collect libVLC's playback statistics; see [stats]. */
        internal const val STATS_ARG = "--stats"

        /** For diagnosing playback problems: JAIPLAYER_VLC_LOG=<file> writes libVLC's detailed log there. */
        internal fun vlcArgs(withStats: Boolean): Array<String> {
            val base = if (withStats) VLC_ARGS else VLC_ARGS + "--no-stats"
            val log = System.getenv("JAIPLAYER_VLC_LOG")?.takeIf { it.isNotBlank() }
            return if (log == null) base + "--quiet" else base + arrayOf("--file-logging", "--logfile=$log", "--log-verbose=2")
        }

        /** Loads libVLC from the first working [locations]; without one, the engine reports [PlayerError.EngineMissing]. */
        fun create(
            locations: List<VlcLocation>,
            extraArgs: List<String> = emptyList(),
            hardwareOption: String? = null,
            videoOutput: NativeVideoOutput? = null,
            collectStats: Boolean = false,
        ): VlcPlayerEngine {
            FrameStats.mark("engineCreate")
            val vlc = VlcLoader.load(locations)
            FrameStats.mark("libvlcLoaded")
            val args = if (collectStats && STATS_ARG !in extraArgs) extraArgs + STATS_ARG else extraArgs
            return VlcPlayerEngine(vlc, args, hardwareOption, videoOutput)
        }

        /** An engine over [vlc] as it is given (tests, with a stand-in for libVLC). */
        internal fun of(
            vlc: LoadedVlc,
            openTimeoutMs: Long = STREAM_OPEN_TIMEOUT_MS,
            videoOutput: NativeVideoOutput? = null,
            colourBudgetMs: Long = StreamColour.BUDGET_MS,
            collectStats: Boolean = false,
            extraArgs: List<String> = emptyList(),
            onOpenTimeout: (() -> Unit)? = null,
        ): VlcPlayerEngine {
            val args = if (collectStats && STATS_ARG !in extraArgs) extraArgs + STATS_ARG else extraArgs
            return VlcPlayerEngine(vlc, args, null, videoOutput, openTimeoutMs, colourBudgetMs).also {
                it.onOpenTimeoutHook = onOpenTimeout
            }
        }

        private val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "idx", "smi", "txt")
        /**
         * libvlc_media_track_t: i_codec, i_original_fourcc, i_id, i_type, i_profile, i_level (4
         * bytes each), a pointer, i_bitrate (4 bytes, padded to 8), then psz_language.
         */
        private const val TRACK_ID_OFFSET = 8L
        private const val TRACK_TYPE_OFFSET = 12L
        private const val TRACK_LANGUAGE_OFFSET = 40L
        private const val TRACK_TEXT = 2
        private const val MAX_DELAY_MS = 60_000L
        private const val FRAME_BACK_MS = 42L
    }
}

/** A few of libVLC's playback counters (libvlc_media_stats_t), totals since the media opened. */
internal data class VlcStats(
    val decodedVideo: Int,
    val decodedAudio: Int,
    val displayedPictures: Int,
    val lostPictures: Int,
    val playedAudioBuffers: Int,
    val lostAudioBuffers: Int,
)
