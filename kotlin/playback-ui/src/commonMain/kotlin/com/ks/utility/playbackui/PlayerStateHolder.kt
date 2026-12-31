package com.ks.utility.playbackui

import com.ks.utility.playbackengine.audio.AudioSupport
import com.ks.utility.playbackengine.audio.CONTROL_MAX
import com.ks.utility.playbackengine.audio.MediaKind
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import com.ks.utility.playbackui.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * Makes the screen's [PlayerUiState] from the engine and the app's episodes and marks, and acts
 * on its events. One holder belongs to one engine; it works as long as [scope] does, which must
 * run on one thread (the interface's), as [onEvent] must be called from it.
 */
public class PlayerStateHolder internal constructor(
    private val engine: PlayerEngine,
    scope: CoroutineScope,
    private val navigator: EpisodeNavigator?,
    private val marks: PlaybackMarks?,
    settings: () -> EpisodeSettings,
    private val debugLog: PlayerDebugLog?,
    private val resumePolicy: () -> ResumePolicy,
    progress: ProgressListener?,
    private val subtitles: ((itemId: String) -> Flow<List<ExternalSubtitle>>)?,
    sound: SoundStore?,
    private val now: () -> Long,
) {
    public constructor(
        engine: PlayerEngine,
        scope: CoroutineScope,
        navigator: EpisodeNavigator? = null,
        marks: PlaybackMarks? = null,
        settings: () -> EpisodeSettings = { EpisodeSettings() },
        debugLog: PlayerDebugLog? = null,
        /** The viewer's choice for videos started before. */
        resumePolicy: () -> ResumePolicy = { ResumePolicy.Ask },
        /** Where the app keeps positions. */
        progress: ProgressListener? = null,
        /** Subtitle files from outside the video, for one item (the id [marks] gets). */
        subtitles: ((itemId: String) -> Flow<List<ExternalSubtitle>>)? = null,
        /** Where the app keeps the sound choices; without it there is no Sound button. */
        sound: SoundStore? = null,
    ) : this(engine, scope, navigator, marks, settings, debugLog, resumePolicy, progress, subtitles, sound, monotonic())

    private val controller = PlayerController(engine, now)
    private val logic = EpisodeLogic(settings)
    private val uiState = MutableStateFlow(PlayerUiState(engine.state.value, navigator?.episodes?.value))
    public val state: StateFlow<PlayerUiState> = uiState

    private val soundStore = sound?.takeIf { engine.audioSupport != AudioSupport.None }
    private var soundSettings = soundStore?.load()
    private var comparing = false
    private val reporter = ProgressReporter(progress)
    private var outside: List<ExternalSubtitle> = emptyList()
    private var subtitlesJob: Job? = null
    private val loaded = mutableMapOf<Int, ExternalSubtitle>()
    /** A file given to the engine whose track has not appeared yet, and the tracks there were. */
    private var loading: Pair<ExternalSubtitle, Set<Int>>? = null

    /** A saved position not settled yet: [prompt] waits for the viewer, or for the length. */
    private class Saved(val uri: String, val positionMs: Long, var asking: Boolean, var prompt: ResumePrompt?, val muted: Boolean)
    private var saved: Saved? = null

    private var itemId: String? = null
    private var itemMarks: List<PlaybackMark> = emptyList()
    private var marksJob: Job? = null
    private var abRepeat: AbRepeat = AbRepeat()
    private var hudVisible: Boolean = true
    private var lastSentHudVisible: Boolean? = null
    private var logged: Any? = null
    /** Where playback was last, for Retry: a failed engine may report no position. */
    private var lastPosition = 0L
    private val owner = scope

    init {
        applySound()
        scope.launch { engine.state.collect { refresh() } }
        navigator?.let { n -> scope.launch { n.episodes.collect { refresh() } } }
        // No clock runs here by itself: the state is made again when the engine, the episodes, the
        // marks or the viewer change something, and a wake-up is set only for a time that will
        // matter: the next whole second of the countdown, or the next progress report (AST-042).
    }

    /** Wake-ups armed since the holder was made, and times the state was made: for the counting harness (specs/playback-contract.md). */
    internal var wakeups = 0
        private set
    internal var refreshes = 0
        private set
    private var wakeJob: Job? = null
    private var wakeAt = NO_WAKE

    /**
     * Sets, moves or drops the one pending wake-up to match the deadlines the state has now. Only
     * the countdown and the periodic report have one; nothing else is time-based. The wake-up is
     * left alone when its time has not changed, as it does not while the engine reports often.
     */
    private fun rearm() {
        val t = now()
        // While the resume question waits, the episode logic is not asked, so its old countdown is not a deadline.
        val wait = listOfNotNull(logic.nextWakeMs().takeIf { saved == null }, reporter.nextDueMs(t)).minOrNull()
        if (wait == null) {
            wakeJob?.cancel()
            wakeJob = null
            wakeAt = NO_WAKE
            return
        }
        val at = t + wait
        if (wakeJob?.isActive == true && kotlin.math.abs(at - wakeAt) <= WAKE_SLACK_MS) return
        wakeJob?.cancel()
        wakeAt = at
        wakeJob = owner.launch {
            delay(wait)
            wakeups++
            wakeJob = null
            wakeAt = NO_WAKE
            refresh()
        }
    }

    /**
     * Opens [media] where the viewer's choice says. With a saved position worth asking about
     * (30 s in and not at the end) and the policy [ResumePolicy.Ask], playback waits for
     * [PlayerEvent.Resume] or [PlayerEvent.StartOver]. [choice] is one the viewer already made, so
     * nothing is asked. [durationMs], if the app knows it, lets the question show at once.
     * Episodes the navigator opens start at their beginning: this is for what the viewer picked.
     */
    public fun open(media: MediaRef, savedPositionMs: Long = 0, durationMs: Long = 0, choice: ResumeChoice? = null) {
        dropSaved()
        val worth = isResumable(savedPositionMs, durationMs)
        val policy = resumePolicy()
        val over = choice == ResumeChoice.StartOver || (choice == null && policy == ResumePolicy.AlwaysStartOver)
        val ask = choice == null && policy == ResumePolicy.Ask
        if (!worth || over) {
            engine.open(media)
        } else {
            if (ask) {
                // Silent until the viewer has answered.
                val muted = engine.state.value.muted
                engine.setMuted(true)
                saved = Saved(media.uri, savedPositionMs, asking = true, prompt = ResumePrompt(savedPositionMs, durationMs).takeIf { durationMs > 0 }, muted)
            }
            engine.open(media, savedPositionMs)
        }
        refresh()
    }

    /** Pauses at the saved position once the media is there, and asks. */
    private fun settleSaved() {
        val s = saved ?: return
        val playback = engine.state.value
        // Failed, or something else was opened over it: there is nothing left to ask.
        if (playback.status == PlaybackStatus.Error || (playback.media != null && playback.media?.uri != s.uri)) {
            dropSaved()
            return
        }
        // Nowhere to resume to: it plays from the start.
        if (playback.status == PlaybackStatus.Playing && !playback.seekable) {
            dropSaved()
            return
        }
        if (!s.asking || playback.status != PlaybackStatus.Playing || playback.durationMs <= 0) return
        s.asking = false
        if (isResumable(s.positionMs, playback.durationMs)) {
            s.prompt = ResumePrompt(s.positionMs, playback.durationMs)
            engine.pause()
        } else {
            // So near the end it has been watched.
            saved = null
            engine.setMuted(s.muted)
            engine.seekTo(0)
        }
    }

    /** The engine changes the tone only (desktop). */
    private val toneOnly: Boolean get() = engine.audioSupport == AudioSupport.Equalizer

    private fun applySound() {
        val s = soundSettings ?: return
        engine.setAudioEffects(s.chain(MediaKind.Video, toneOnly), s.chain(MediaKind.Music, toneOnly))
    }

    private fun changeSound(change: (SoundSettings) -> SoundSettings) {
        val s = soundSettings ?: return
        val next = change(s)
        if (next == s) return
        soundSettings = next
        soundStore?.save(next)
        applySound()
    }

    private fun compare(held: Boolean) {
        if (soundSettings == null || held == comparing) return
        comparing = held
        engine.compareOriginal(held)
    }

    /** Known to be music: a second has played and there is no picture. */
    private fun isMusic(): Boolean = engine.state.value.let { it.status == PlaybackStatus.Playing && !it.hasVideo && it.positionMs >= 1_000 }

    private fun soundState(): SoundState? {
        val s = soundSettings ?: return null
        val playback = engine.state.value
        val music = isMusic()
        val kind = if (music) MediaKind.Music else MediaKind.Video
        return SoundState(
            mode = (if (music) s.music else s.video).takeIf { !toneOnly || it in TONE_ONLY_MODES } ?: SoundMode.Auto, playing = s.playing(kind, toneOnly), music = music, bass = s.bass, dialogue = s.dialogue,
            output = playback.audioOutput, toneOnly = toneOnly,
            passthrough = playback.audioPassthrough, comparing = comparing, equalizer = s.bands(),
        )
    }

    private fun dropSaved() {
        val s = saved ?: return
        saved = null
        engine.setMuted(s.muted)
    }

    private fun answer(resume: Boolean) {
        val s = saved ?: return
        saved = null
        engine.setMuted(s.muted)
        if (!resume) engine.seekTo(0)
        engine.play()
    }

    public fun onEvent(event: PlayerEvent) {
        if (event is PlayerEvent.SetHudVisible) {
            hudVisible = event.visible
            updateEngineHudVisibility(engine.state.value.positionMs)
            return
        }
        debugLog?.takeUnless { event is PlayerEvent.UserInput }?.add("event ${event::class.simpleName}")
        if (event == PlayerEvent.Background || event == PlayerEvent.Close) {
            compare(false)
            reporter.report()
            // Leaving with the question up leaves the sound as it was.
            if (event == PlayerEvent.Close) dropSaved()
            return
        }
        if (event is PlayerEvent.CompareSound) {
            compare(event.held)
            refresh()
            return
        }
        if (saved?.prompt != null) {
            // Only the two answers do anything while the question is up.
            if (event == PlayerEvent.Resume || event == PlayerEvent.TogglePlay) answer(resume = true)
            if (event == PlayerEvent.StartOver) answer(resume = false)
            refresh()
            return
        }
        when (event) {
            PlayerEvent.Skip -> perform(logic.skip())
            PlayerEvent.Previous -> perform(logic.previous())
            PlayerEvent.Next, PlayerEvent.PlayNextNow -> perform(logic.next())
            PlayerEvent.WatchCredits -> logic.watchCredits()
            else -> {
                val answered = logic.input()
                perform(answered)
                // The press that answers "Are you still watching?" does nothing else.
                if (answered.isEmpty()) playback(event)
            }
        }
        refresh()
    }

    private fun playback(event: PlayerEvent) {
        when (event) {
            PlayerEvent.TogglePlay -> controller.togglePlay()
            is PlayerEvent.SeekTo -> controller.seekTo(event.positionMs)
            is PlayerEvent.SeekBy -> controller.seekBy(event.deltaMs)
            is PlayerEvent.SeekStep -> controller.seekStep(event.forward)
            is PlayerEvent.SetVolume -> controller.setVolume(event.volume)
            is PlayerEvent.SetMuted -> engine.setMuted(event.muted)
            is PlayerEvent.SetSpeed -> engine.setSpeed(event.speed)
            is PlayerEvent.SelectAudioTrack -> engine.selectAudioTrack(event.id)
            is PlayerEvent.SelectSubtitleTrack -> engine.selectSubtitleTrack(event.id)
            is PlayerEvent.SetSubtitleDelay -> engine.setSubtitleDelay(event.delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS))
            is PlayerEvent.SetAudioDelay -> engine.setAudioDelay(event.delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS))
            PlayerEvent.CycleAbRepeat -> abRepeat = cycleAbRepeat(abRepeat, engine.state.value.positionMs)
            PlayerEvent.ClearAbRepeat -> abRepeat = AbRepeat()
            PlayerEvent.StepFrameForward -> engine.stepFrameForward()
            PlayerEvent.StepFrameBack -> engine.stepFrameBack()
            is PlayerEvent.PlayEpisode -> navigator?.play(event.id)
            PlayerEvent.Retry -> engine.state.value.media?.let { engine.open(it, lastPosition) }
            is PlayerEvent.SelectSound -> changeSound { if (isMusic()) it.copy(music = event.mode) else it.copy(video = event.mode) }
            is PlayerEvent.SetBass -> changeSound { it.copy(bass = event.level.coerceIn(0, CONTROL_MAX)) }
            is PlayerEvent.SetDialogue -> changeSound { it.copy(dialogue = event.level.coerceIn(0, CONTROL_MAX)) }
            PlayerEvent.ResetEqualizer -> changeSound { it.copy(equalizer = List(it.bands().size) { 0 }) }
            is PlayerEvent.SetBand -> changeSound { s ->
                val bands = s.bands().toMutableList()
                if (event.band in bands.indices) bands[event.band] = event.db.coerceIn(-BAND_LIMIT, BAND_LIMIT)
                s.copy(equalizer = bands)
            }
            is PlayerEvent.SelectOutsideSubtitle -> outside.firstOrNull { it.uri == event.uri }?.let { file ->
                loading = file to engine.state.value.subtitleTracks.map { it.id }.toSet()
                engine.addSubtitle(file.uri)
            }
            // Handled above, or the app's.
            else -> Unit
        }
    }

    private fun perform(actions: List<EpisodeAction>) {
        for (action in actions) {
            debugLog?.add("episode ${action::class.simpleName}")
            when (action) {
                is EpisodeAction.Seek -> controller.seekTo(action.positionMs)
                is EpisodeAction.Play -> navigator?.play(action.id)
                EpisodeAction.Pause -> engine.pause()
                EpisodeAction.Resume -> engine.play()
            }
        }
    }

    private fun refresh() {
        refreshes++
        val playback = engine.state.value
        val episodes = navigator?.episodes?.value
        val item = episodes?.current?.id ?: playback.media?.uri
        if (item != itemId) {
            itemId = item
            // The last item's marks never apply to this one.
            itemMarks = emptyList()
            abRepeat = AbRepeat()
            lastPosition = 0
            marksJob?.cancel()
            outside = emptyList()
            loaded.clear()
            loading = null
            subtitlesJob?.cancel()
            subtitlesJob = if (item == null || subtitles == null) null else owner.launch {
                subtitles.invoke(item).collectLatest {
                    outside = it
                    refresh()
                }
            }
            marksJob = if (item == null || marks == null) null else owner.launch {
                marks.marks(item).collectLatest {
                    itemMarks = it
                    refresh()
                }
            }
        }
        if (playback.status == PlaybackStatus.Playing || playback.status == PlaybackStatus.Paused) lastPosition = playback.positionMs
        log(playback.status, playback.error, playback.timedOut, playback.buffering)
        settleSaved()
        loading?.let { (file, before) ->
            engine.state.value.subtitleTracks.firstOrNull { it.id !in before }?.let { loaded[it.id] = file; loading = null }
        }
        val waiting = saved != null
        if (!waiting && playback.isPlaying) {
            abLoopTarget(abRepeat, playback.positionMs)?.let { engine.seekTo(it) }
        }
        updateEngineHudVisibility(playback.positionMs)
        reporter.update(
            item, playback.positionMs, playback.durationMs, playback.status == PlaybackStatus.Playing,
            active = !waiting && (playback.status == PlaybackStatus.Playing || playback.status == PlaybackStatus.Paused || playback.status == PlaybackStatus.Ended),
            nowMs = now(),
        )
        val actions = if (waiting) emptyList() else logic.update(item, playback, episodes, itemMarks, now())
        uiState.value = PlayerUiState(
            engine.state.value, episodes, logic.skippable.takeUnless { waiting }, logic.card.takeUnless { waiting }, logic.asking,
            resume = saved?.prompt, marks = itemMarks,
            sound = soundState(),
            outsideSubtitles = outside.filter { file -> file !in loaded.values }, loadedSubtitles = loaded.toMap(),
            abRepeat = abRepeat,
        )
        if (actions.isNotEmpty()) perform(actions)
        rearm()
    }

    private fun updateEngineHudVisibility(positionMs: Long) {
        val effective = hudVisible || hasActiveBoundary(positionMs, abRepeat, itemMarks, logic.skippable)
        if (effective != lastSentHudVisible) {
            lastSentHudVisible = effective
            engine.setHudVisible(effective)
        }
    }

    private fun log(vararg what: Any?) {
        val log = debugLog ?: return
        val line = what.toList()
        if (line == logged) return
        logged = line
        val s = engine.state.value
        log.add("state ${s.status} error=${s.error} timedOut=${s.timedOut} buffering=${s.buffering} at=${s.positionMs}/${s.durationMs}")
    }

    private companion object {
        fun monotonic(): () -> Long {
            val start = TimeSource.Monotonic.markNow()
            return { start.elapsedNow().inWholeMilliseconds }
        }
    }
}

private const val NO_WAKE = Long.MIN_VALUE

/** A wake-up within this much of the one pending is the same one. */
private const val WAKE_SLACK_MS = 2L
private const val MAX_DELAY_MS = 60_000L
private const val BOUNDARY_LOOKAHEAD_MS = 2_000L

/** True when 5 Hz polling should stay active even if controls are hidden (A–B loop or nearby/active skip mark). */
internal fun hasActiveBoundary(
    positionMs: Long,
    abRepeat: AbRepeat,
    marks: List<PlaybackMark>,
    skippable: PlaybackMark?,
): Boolean {
    if (abRepeat.active || skippable != null) return true
    return marks.any { mark ->
        mark.endMs >= mark.startMs && positionMs in (mark.startMs - BOUNDARY_LOOKAHEAD_MS)..mark.endMs
    }
}
