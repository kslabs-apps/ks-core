package com.ks.utility.playbackui.sample

import android.app.UiModeManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.ui.VideoSurface
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.EpisodeNavigator
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerStateHolder
import com.ks.utility.playbackui.SongDetails
import com.ks.utility.playbackui.SoundSettings
import com.ks.utility.playbackui.SoundStore
import com.ks.utility.playbackui.ui.PlayerScreen
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import java.io.File

/**
 * The shared player screen over the Android engine. Push a video to the app's files folder as
 * `film.mkv`; start with `--el saved <ms>` to be asked whether to resume, or `--ez songs true` for songs.
 */
class MainActivity : ComponentActivity() {
    private val scope = MainScope()
    private var engine: ExoPlayerEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val engine = ExoPlayerEngine(this).also { engine = it }
        val media = MediaRef(Uri.fromFile(File(getExternalFilesDir(null), "film.mkv")).toString(), "film.mkv")
        val songs = intent.getBooleanExtra("songs", false)
        val items = (1..3).map {
            if (songs) EpisodeItem("s$it", "Song $it", song = SongDetails("Sample artist", "Sample album"))
            else EpisodeItem("e$it", "Episode $it", "Season 1 · Episode $it", 300_000)
        }
        val navigator = object : EpisodeNavigator {
            override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 1))
            override fun play(id: String) {
                episodes.value = EpisodeList(items, items.indexOfFirst { it.id == id })
                engine.open(media)
            }
        }
        var sound = SoundSettings()
        val holder = PlayerStateHolder(
            engine, scope, navigator,
            marks = { flowOf(listOf(PlaybackMark(MarkKind.Intro, 5_000, 40_000), PlaybackMark(MarkKind.Credits, 270_000, 300_000))) },
            progress = { item, at, length -> Log.i(TAG, "progress $item $at $length") },
            sound = object : SoundStore {
                override fun load() = sound
                override fun save(settings: SoundSettings) { sound = settings }
            },
        )
        holder.open(media, savedPositionMs = intent.getLongExtra("saved", 0))
        val television = (getSystemService(UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val config = PlayerConfig(if (television) PlayerFormFactor.Tv else PlayerFormFactor.Phone, episodeMenu = true)
        setContent {
            val state by holder.state.collectAsState()
            PlayerScreen(
                state,
                onEvent = {
                    if (it != PlayerEvent.UserInput) Log.i(TAG, "event $it")
                    holder.onEvent(it)
                    if (it == PlayerEvent.Close) finish()
                },
                config = config,
                slots = PlayerSlots(video = { modifier, fill -> VideoSurface(engine, modifier, fill) }),
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        engine?.release()
        engine = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "player-sample"
    }
}
