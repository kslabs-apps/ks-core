package com.ks.utility.playbackengine.android

import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import android.content.Context
import android.net.Uri
import android.util.Log
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.common.Format
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.ks.utility.playbackengine.audio.AudioChain
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.audio.AudioSupport
import com.ks.utility.playbackengine.audio.shouldDecodeForEffects
import com.ks.utility.playbackengine.ffmpeg.FfmpegAudioRenderer
import com.ks.utility.playbackengine.ffmpeg.FfmpegLibrary
import com.ks.utility.playbackengine.net.PinnedHttp
import com.ks.utility.playbackengine.player.AudioFallback
import com.ks.utility.playbackengine.player.AudioNotice
import com.ks.utility.playbackengine.player.EncryptedMediaSource
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.SEEK_STEP_MS
import com.ks.utility.playbackengine.player.ServerPin
import com.ks.utility.playbackengine.player.WakeGate
import com.ks.utility.playbackengine.player.clampSpeed
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.redrawsOnNewSurface
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The Android and Google TV engine: Media3 ExoPlayer with the device's hardware decoders. When a
 * decoder fails, the next one for the format is tried. Audio uses the platform's decoder, or
 * passthrough to a TV or receiver when the output takes the encoded format (Media3 prefers it),
 * then the app's FFmpeg decoder for AC-3 and E-AC-3 ([FfmpegAudioRenderer]), also when a platform
 * decoder exists but fails ([BrokenDecoders]); audio that still cannot be decoded gives way to
 * another audio track, or to the picture alone ([AudioFallback]). It takes audio focus (pauses for a call or
 * another player, lowers its volume for a notification) and pauses when headphones are unplugged.
 * Every call must come from the main thread, as ExoPlayer requires; the interface does that.
 *
 * Track ids are positions in ExoPlayer's track-group list of that type, so they stay valid
 * until the media changes.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class ExoPlayerEngine(context: Context) : PlayerEngine {
    private val context = context.applicationContext

    /** The reader for the current media when it has server pins or an encrypted source, else null (Media3's own). */
    private var customSources: MediaSource.Factory? = null

    private val encryptedSources = ConcurrentHashMap<String, EncryptedMediaSource>()

    override fun capabilities() = androidCapabilities(context)

    /** The audio effects (specs/audio-effects.md), on decoded audio before Media3's speed change. */
    private val effects = EffectsAudioProcessor()

    private val brokenDecoders = BrokenDecoders(context.applicationContext)

    /** When true, encoded audio (AC-3/E-AC-3/DTS) is decoded to PCM so DSP effects apply. */
    @Volatile private var preferEffectsOverPassthrough = true
    @Volatile private var forcePcmForEffects = false

    /** The Media3 player underneath, for a host's media session (and the video surface). */
    val player: ExoPlayer = ExoPlayer.Builder(
        context.applicationContext,
        object : DefaultRenderersFactory(context.applicationContext) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
                val delegate = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(effects))
                    .build()
                return object : ForwardingAudioSink(delegate) {
                    override fun supportsFormat(format: Format): Boolean {
                        if (forcePcmForEffects && format.sampleMimeType != MimeTypes.AUDIO_RAW) return false
                        return super.supportsFormat(format)
                    }

                    override fun getFormatSupport(format: Format): Int {
                        if (forcePcmForEffects && format.sampleMimeType != MimeTypes.AUDIO_RAW) {
                            return AudioSink.SINK_FORMAT_UNSUPPORTED
                        }
                        return super.getFormatSupport(format)
                    }

                    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
                        if (forcePcmForEffects) return AudioOffloadSupport.DEFAULT_UNSUPPORTED
                        return super.getFormatOffloadSupport(format)
                    }
                }
            }

            // The platform's renderer first (decoder or passthrough), then FFmpeg, on the same sink,
            // so the audio effects apply to both.
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                out += FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
            }
        }.setEnableDecoderFallback(true).setMediaCodecSelector(brokenDecoders.selector),
    )
        .setMediaSourceFactory(DefaultMediaSourceFactory(context.applicationContext, SeekableExtractorsFactory()))
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        // The media session's and the remote's skip buttons move as far as the player's arrows.
        .setSeekBackIncrementMs(SEEK_STEP_MS)
        .setSeekForwardIncrementMs(SEEK_STEP_MS)
        .build()

    /**
     * Google TV: switch the display to the video's frame rate when that is seamless (Media3's
     * default and Google TV's recommendation); off keeps the TV's own rate.
     */
    fun setFrameRateMatching(on: Boolean) {
        player.videoChangeFrameRateStrategy =
            if (on) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
    }

    /**
     * Google TV: tunnelled playback hands decoding and timing to the TV's video pipeline, which
     * helps 4K on some low-end TVs and hurts on others, so it is the viewer's switch.
     */
    fun setTunneling(on: Boolean) {
        (player.trackSelector as? androidx.media3.exoplayer.trackselection.DefaultTrackSelector)?.let { selector ->
            selector.parameters = selector.buildUponParameters().setTunnelingEnabled(on).build()
        }
    }

    /** True once the file's tracks are known and none is video (music, podcasts, audiobooks). */
    fun isAudioOnly(): Boolean = !player.currentTracks.isEmpty && !player.currentTracks.containsType(C.TRACK_TYPE_VIDEO)

    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Wakes the position and call loop when playback may be wanted again; it has no timer while it is not (AST-042). */
    private val loopGate = WakeGate()
    private var volume = 100
    private var muted = false
    private var subtitles = emptyList<MediaItem.SubtitleConfiguration>()
    private var everPlayed = false
    private var surfaceGone = false
    private var videoEffects: AudioChain? = null
    private var musicEffects: AudioChain? = null
    private var passthrough = false
    private var output: AudioOutput? = null
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val outputsChanged = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = findOutput()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = findOutput()
    }

    private fun findOutput() {
        output = currentAudioOutput(context)
        effects.setOutput(output)
        refresh()
    }
    private val audioFallback = AudioFallback<TrackGroup>()
    private var audioNotice: AudioNotice? = null

    override val audioSupport = AudioSupport.Full

    /** The video decoder in use, which the surface asks about. */
    internal var videoDecoder by mutableStateOf<String?>(null)
        private set

    override fun setAudioEffects(video: AudioChain?, music: AudioChain?) {
        videoEffects = video
        musicEffects = music
        applyEffects()
    }

    override fun compareOriginal(held: Boolean) = effects.compareOriginal(held)

    override fun setPreferEffectsOverPassthrough(prefer: Boolean) {
        if (preferEffectsOverPassthrough == prefer) return
        preferEffectsOverPassthrough = prefer
        applyEffects()
    }

    /** Music settings once the file is known to have no video; video settings otherwise. */
    private fun applyEffects() {
        val active = if (isAudioOnly()) musicEffects else videoEffects
        effects.setChain(active)
        val prevForce = forcePcmForEffects
        val nextForce = shouldDecodeForEffects(preferEffectsOverPassthrough, active)
        forcePcmForEffects = nextForce
        if (prevForce != nextForce && player.currentMediaItem != null) {
            val conflict = (nextForce && passthrough) || (!nextForce && !passthrough && output == AudioOutput.Hdmi)
            if (conflict) {
                val pos = player.currentPosition
                val playing = player.playWhenReady
                player.stop()
                player.prepare()
                player.seekTo(pos)
                player.playWhenReady = playing
            }
        }
    }

    init {
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                videoDecoder = decoderName
            }

            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                passthrough = !Util.isEncodingLinearPcm(audioTrackConfig.encoding)
                refresh()
            }
        })
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                loopGate.wake()
                pauseForCall()
                if (events.contains(Player.EVENT_TRACKS_CHANGED)) applyEffects()
                refresh()
            }

            // Why playback stopped by itself, for the system log: codes only, nothing of the media.
            override fun onRenderedFirstFrame() {
                frameDrawn.complete(Unit)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                Log.i(LOG_TAG, "playWhenReady=$playWhenReady reason=$reason")
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                Log.i(LOG_TAG, "suppression=$playbackSuppressionReason")
            }

            // Home and back: the surface goes and a new one comes. Playing draws on it by itself;
            // a paused picture may stay black until Play (seen on a MediaTek TV).
            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (width <= 0 || height <= 0) {
                    surfaceGone = true
                    return
                }
                val redraw = redrawsOnNewSurface(
                    surfaceGone, width, height, player.playWhenReady, player.playbackState == Player.STATE_READY, _state.value.seekable,
                )
                surfaceGone = false
                // The surface came back: loading, until a frame is drawn on it.
                waitForPicture()
                _state.update { it.copy(pictureReady = false) }
                if (redraw) {
                    Log.i(LOG_TAG, "surface back while paused: drawing the picture again")
                    player.seekTo(player.currentPosition)
                }
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                Log.i(LOG_TAG, "position ${oldPosition.positionMs} -> ${newPosition.positionMs} reason=$reason")
                // Media3 put the position far from where the seek asked: the seek did not happen.
                if (reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT &&
                    abs(newPosition.positionMs - oldPosition.positionMs) > SEEK_REFUSED_MS
                ) {
                    refuseSeek()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (recoverFromAudioError(error)) return
                _state.update {
                    it.copy(status = PlaybackStatus.Error, error = playerErrorOf(error, everPlayed), unsupportedLayout = isUnsupportedLayout(error))
                }
            }
        })
        // Called at once with the outputs there are, and again as they come and go.
        audioManager?.registerAudioDeviceCallback(outputsChanged, null)
        scope.launch {
            while (isActive) {
                // Nothing to watch (no media, paused, ended): no timer runs until a player event says otherwise.
                if (!player.playWhenReady || (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_BUFFERING)) {
                    loopGate.sleep()
                    continue
                }
                // A call can begin without the player hearing of it.
                pauseForCall()
                if (player.isPlaying) refresh()
                delay(250)
            }
        }
    }

    /**
     * An audio decoder or audio output failure stops ExoPlayer altogether. Playback is prepared
     * again, from the same position, with another audio track or with audio switched off; video
     * stays on its hardware decoder. False when the error is not about audio.
     */
    private fun recoverFromAudioError(error: PlaybackException): Boolean {
        val failure = error as? ExoPlaybackException ?: return false
        if (failure.type != ExoPlaybackException.TYPE_RENDERER) return false
        if (!MimeTypes.isAudio(failure.rendererFormat?.sampleMimeType)) return false
        val tracks = player.currentTracks
        val broken = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected } ?: return false
        val playable = groupsOf(tracks, C.TRACK_TYPE_AUDIO).map { it.mediaTrackGroup }
        // A platform decoder that exists but fails (the Pixel 11's Dolby decoder): FFmpeg takes the same track.
        val failedDecoder = failedPlatformDecoder(failure)
        val software = failedDecoder != null && FfmpegLibrary.supportsFormat(failure.rendererFormat?.sampleMimeType)
        val next = audioFallback.after(broken.mediaTrackGroup, playable, tracks.containsType(C.TRACK_TYPE_VIDEO), software)
        if (next == AudioFallback.Next.SoftwareDecoder) {
            // Left out of the decoder choice from now on, so the track goes to FFmpeg.
            failedDecoder?.let(brokenDecoders::add)
            player.prepare()
            return true
        }
        val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        when (next) {
            is AudioFallback.Next.Track -> {
                parameters.setOverrideForType(TrackSelectionOverride(next.track, 0))
                audioNotice = AudioNotice.OtherTrack
            }
            AudioFallback.Next.PictureOnly -> {
                parameters.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                audioNotice = AudioNotice.NoAudio
            }
            AudioFallback.Next.Stop, AudioFallback.Next.SoftwareDecoder -> return false
        }
        player.trackSelectionParameters = parameters.build()
        player.prepare()
        return true
    }

    /** The name of the platform (MediaCodec) decoder behind [failure], if one failed. */
    private fun failedPlatformDecoder(failure: ExoPlaybackException): String? =
        generateSequence<Throwable>(failure.cause) { it.cause }.firstNotNullOfOrNull {
            when (it) {
                is MediaCodecDecoderException -> it.codecInfo?.name
                is MediaCodecRenderer.DecoderInitializationException -> it.codecInfo?.name
                else -> null
            }
        }

    /** The file has audio, but the device has no decoder for any of it, so ExoPlayer plays the picture alone. */
    private fun noSupportedAudio(tracks: Tracks): Boolean {
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        return audio.isNotEmpty() && audio.none { it.isSupported || it.isSelected } && tracks.containsType(C.TRACK_TYPE_VIDEO)
    }

    private fun refresh() {
        val tracks = player.currentTracks
        val status = when {
            _state.value.status == PlaybackStatus.Error && player.playerError != null -> PlaybackStatus.Error
            player.currentMediaItem == null -> PlaybackStatus.Idle
            player.playbackState == Player.STATE_ENDED -> PlaybackStatus.Ended
            player.playbackState == Player.STATE_BUFFERING && !everPlayed -> PlaybackStatus.Opening
            player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) -> PlaybackStatus.Playing
            else -> PlaybackStatus.Paused
        }
        if (player.isPlaying) everPlayed = true
        // Playing on, the position advancing: the picture is on the screen whatever the first-frame signal said.
        if (player.isPlaying && !_state.value.pictureReady && player.currentPosition - pictureWaitFromMs >= PICTURE_ADVANCE_MS) frameDrawn.complete(Unit)
        _state.update {
            it.copy(
                status = status,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                positionMs = player.currentPosition.coerceAtLeast(0),
                durationMs = player.duration.takeIf { d -> d != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0,
                speed = player.playbackParameters.speed,
                hasVideo = player.videoSize.width > 0,
                audioTracks = tracksOf(tracks, C.TRACK_TYPE_AUDIO),
                subtitleTracks = tracksOf(tracks, C.TRACK_TYPE_TEXT),
                audioTrackId = selectedOf(tracks, C.TRACK_TYPE_AUDIO),
                subtitleTrackId = selectedOf(tracks, C.TRACK_TYPE_TEXT),
                error = if (status == PlaybackStatus.Error) it.error else null,
                audioPassthrough = passthrough,
                audioOutput = output,
                audioNotice = if (noSupportedAudio(tracks)) AudioNotice.NoAudio else audioNotice,
                // Media3 knows only once it has read enough to play.
                seekable = if (player.playbackState == Player.STATE_READY) player.isCurrentMediaItemSeekable else it.seekable,
            )
        }
    }

    private fun groupsOf(tracks: Tracks, type: Int) = tracks.groups.filter { it.type == type && it.isSupported }

    private fun tracksOf(tracks: Tracks, type: Int) = groupsOf(tracks, type).mapIndexed { i, g ->
        val format = g.getTrackFormat(0)
        Track(i, format.label, format.language?.takeUnless { it == C.LANGUAGE_UNDETERMINED })
    }

    private fun selectedOf(tracks: Tracks, type: Int): Int? =
        groupsOf(tracks, type).indexOfFirst { it.isSelected }.takeIf { it >= 0 }

    /** The video's size in pixels, (0, 0) before it is known; for picture-in-picture. */
    fun videoSize(): Pair<Int, Int> = player.videoSize.let { it.width to it.height }

    override fun registerEncryptedSource(source: EncryptedMediaSource) {
        encryptedSources[source.uri] = source
    }

    override fun unregisterEncryptedSource(uri: String) {
        encryptedSources.remove(uri)
    }

    override fun open(media: MediaRef, startPositionMs: Long) {
        everPlayed = false
        subtitles = emptyList()
        // The last file's failed audio must not silence this one.
        audioFallback.reset()
        audioNotice = null
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .build()
        waitForPicture()
        _state.update {
            PlaybackState(status = PlaybackStatus.Opening, media = media, positionMs = startPositionMs.coerceAtLeast(0), buffering = true, volume = it.volume, muted = it.muted, speed = it.speed, pictureReady = false)
        }
        val encrypted = encryptedSources[media.uri]
        // The title shows in the media session: picture-in-picture, Bluetooth, the TV's now-playing card.
        val metadata = MediaMetadata.Builder().setTitle(media.title).setDisplayTitle(media.title).build()
        val item = MediaItem.Builder()
            .setUri(Uri.parse(media.uri))
            .setMediaMetadata(metadata)
            .apply { encrypted?.mimeType?.let(::setMimeType) }
            .build()
        customSources = when {
            encrypted != null -> DefaultMediaSourceFactory(EncryptedRoutingDataSourceFactory(context, encrypted), SeekableExtractorsFactory())
            media.serverPins.isNotEmpty() -> pinnedSourcesFor(media.serverPins, media.headers)
            else -> null
        }
        setItem(item, startPositionMs.coerceAtLeast(0))
        player.prepare()
        startPlaying()
    }

    /**
     * A phone call, ringing, cellular or over the internet, pauses, and nothing starts during one
     * (the owner): never quieter sound, and no going on by itself when the call ends.
     */
    private fun pauseForCall() {
        if (!player.playWhenReady || !inCall()) return
        Log.i(LOG_TAG, "paused for a call")
        player.pause()
    }

    private fun inCall() = (audioManager?.mode ?: AudioManager.MODE_NORMAL) > AudioManager.MODE_NORMAL

    /** Plays, unless a call is on: then it stays paused, without a moment of sound. */
    private fun startPlaying() = if (inCall()) player.pause() else player.play()

    /**
     * Network reads of pinned media all go through [PinnedDataSource]; files the host hands over
     * (subtitles) are read as usual. The reader belongs to the item, so other media cannot get it.
     */
    private fun pinnedSourcesFor(pins: Set<ServerPin>, headers: Map<String, String>): MediaSource.Factory {
        val http = PinnedHttp(pins)
        val sources = DefaultDataSource.Factory(context, DataSource.Factory { PinnedDataSource(http, headers) })
        return DefaultMediaSourceFactory(sources, SeekableExtractorsFactory())
    }

    private fun setItem(item: MediaItem, positionMs: Long) {
        val custom = customSources
        if (custom == null) {
            player.setMediaItem(item, positionMs)
        } else {
            player.setMediaSource(custom.createMediaSource(item), positionMs)
        }
    }

    override fun play() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        startPlaying()
    }

    override fun pause() = player.pause()

    override fun seekTo(positionMs: Long) {
        // Media3 would start an unseekable file again from the beginning.
        if (!_state.value.seekable) return refuseSeek()
        // Positions only, for the system log: what a seek asked and what it found.
        Log.i(LOG_TAG, "seek ${player.currentPosition} -> $positionMs")
        player.seekTo(positionMs)
        _state.update { it.copy(positionMs = positionMs) }
    }

    private var pictureJob: kotlinx.coroutines.Job? = null
    private var pictureWaitFromMs = 0L
    private var frameDrawn = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * From now the picture is loading, until the first frame is drawn (never longer than
     * [MOST_PICTURE_WAIT_MS], so a picture that never comes does not hold the screen).
     */
    private fun waitForPicture() {
        pictureWaitFromMs = player.currentPosition
        pictureJob?.cancel()
        frameDrawn = kotlinx.coroutines.CompletableDeferred()
        val drawn = frameDrawn
        pictureJob = scope.launch {
            kotlinx.coroutines.withTimeoutOrNull(MOST_PICTURE_WAIT_MS) { drawn.await() }
            _state.update { it.copy(pictureReady = true) }
        }
    }

    private fun refuseSeek() = _state.update { it.copy(refusedSeeks = it.refusedSeeks + 1) }

    override fun setVolume(volume: Int) {
        this.volume = volume.coerceIn(0, 100)
        applyVolume()
        _state.update { it.copy(volume = this.volume) }
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        applyVolume()
        _state.update { it.copy(muted = muted) }
    }

    private fun applyVolume() {
        player.volume = if (muted) 0f else volume / 100f
    }

    override fun setSpeed(speed: Float) {
        val clamped = clampSpeed(speed)
        player.setPlaybackSpeed(clamped)
        _state.update { it.copy(speed = clamped) }
    }

    override fun selectAudioTrack(id: Int) {
        audioNotice = null
        select(C.TRACK_TYPE_AUDIO, id)
    }

    override fun selectSubtitleTrack(id: Int?) {
        if (id == null) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        } else {
            select(C.TRACK_TYPE_TEXT, id)
        }
    }

    private fun select(type: Int, id: Int) {
        val group = groupsOf(player.currentTracks, type).getOrNull(id) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
    }

    /** Media3 takes side-loaded subtitles with the media item, so the item is set again in place. */
    override fun addSubtitle(uri: String) {
        val item = player.currentMediaItem ?: return
        val mime = when (uri.substringAfterLast('.').lowercase()) {
            "vtt" -> MimeTypes.TEXT_VTT
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "xml" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        subtitles = subtitles + MediaItem.SubtitleConfiguration.Builder(Uri.parse(uri))
            .setMimeType(mime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val position = player.currentPosition
        val playing = player.playWhenReady
        setItem(item.buildUpon().setSubtitleConfigurations(subtitles).build(), position)
        player.prepare()
        player.playWhenReady = playing
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
    }

    override fun stop() {
        player.stop()
        player.clearMediaItems()
        _state.update { PlaybackState(volume = it.volume, muted = it.muted, speed = it.speed) }
    }

    override fun release() {
        audioManager?.unregisterAudioDeviceCallback(outputsChanged)
        encryptedSources.clear()
        scope.cancel()
        player.release()
    }

    private companion object {
        const val LOG_TAG = "playback-engine"

        /** A picture that is never drawn stops being "loading" after this, so the viewer is not held. */
        const val MOST_PICTURE_WAIT_MS = 8_000L

        /** Playing this far past where the wait began means frames are being shown. */
        const val PICTURE_ADVANCE_MS = 400L

        /** How far from the asked position Media3 may land before the seek counts as refused. */
        const val SEEK_REFUSED_MS = 10_000L
    }
}
