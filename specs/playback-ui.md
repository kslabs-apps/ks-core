---
type: Specification
title: Shared player screen
description: What ks-utility's playback-ui module gives an app - the player screen, episode controls, its small public API, its test kit and what is not done yet.
tags: [playback, ui, api, player-screen]
---

# Shared player screen

`kotlin/playback-ui` (`com.ks:playback-ui`), the player screen of the suite's [shared player screen plan](https://github.com/kumasumit/ks-suite/blob/dev/specs/plan-playback-ui.md), made from KS JaiPlayer's screen with its history. Built on the [playback engine](playback-module.md). **Not in any release yet:** it ships in a tag only after both apps' DEV builds have used it and the owner has tested them (the plan's U9). No app uses it today.

## Adding it to an app

Both builds are included: `includeBuild("ks-utility/kotlin/playback-engine")` and `includeBuild("ks-utility/kotlin/playback-ui")`; dependencies `com.ks:playback-ui` and, for tests, `com.ks:playback-ui-testkit`. The build needs Node 23.6 or later (the language files).

```kotlin
val holder = PlayerStateHolder(
    engine, scope, navigator, marks, { episodeSettings },
    resumePolicy = { settings.resume }, progress = { item, at, length -> store.save(item, at, length) },
    subtitles = { item -> filesBeside(item) },
)
holder.open(media, savedPositionMs, durationMs)          // asks "Resume or start over" when it should
// in the interface
val state by holder.state.collectAsState()
PlayerScreen(
    state,
    onEvent = {
        holder.onEvent(it)                                // every event, Close included
        if (it == PlayerEvent.Close) leave()
    },
    config = PlayerConfig(PlayerFormFactor.Tv),
    slots = PlayerSlots(video = { m, fill -> VideoSurface(engine, m, fill) }),
    theme = PlayerTheme(appColors, logo = { AppLogo() }),
)
// when the app goes to the background
holder.onEvent(PlayerEvent.Background)
```

## API

The checked file is `kotlin/playback-ui/api/desktop/playback-ui.api`; `apiCheck` fails on a change to it.

| Type | What it is |
|---|---|
| `PlayerScreen(state, onEvent, config, slots, modifier, theme)` | The screen (package `…playbackui.ui`) |
| `PlayerUiState`, `NextEpisodeCard`, `ResumePrompt` | What the screen draws |
| `PlayerEvent` (sealed) | What the viewer did. `Close`, `ToggleFullScreen` and `AddSubtitle` also need the app; later versions may add events |
| `PlayerConfig`, `PlayerFormFactor`, `BrightnessControl` | What is switched on, per device |
| `PlayerSlots` (`video`, `top`, `extras`, `overlay`, `artwork`, `modifier`, `onKey`, `details`); `PlayerControlButton`, `PlayerControlMenu`, `PlayerMenuChoice` | The app's picture, buttons, panels, episode pictures and keys. Note: `top`, `extras`, `overlay`, and `details` receive `playback.positionMs = 0` so periodic position ticks never rebuild host slots |
| `PlayerTheme` | The app's colours, type and logo (default accent as in the mockups) |
| `PlayerStateHolder` (`open`, `onEvent`, `state`) | Makes the state from the engine and the app's data, and acts on events |
| `EpisodeNavigator`, `EpisodeList`, `EpisodeItem`, `EpisodeSettings` | The app's episodes and the viewer's choices |
| `PlaybackMarks`, `PlaybackMark`, `MarkKind`, `MarkSource` | The app's intro, recap and credits marks |
| `ResumePolicy`, `ResumeChoice`, `ProgressListener` | Resume or start over, and where positions are kept |
| `ExternalSubtitle` | A subtitle file from outside the video |
| `PlayerSubtitleList`, `PlayerAudioList`, `ListedTrack` (package `…playbackui.ui`) | The same lists on an app's film and episode pages |
| `SoundStore`, `SoundSettings`, `SoundState`, `SoundMode` | The Sound panel; the app keeps the choices (the holder's `sound` parameter) |
| `markKindOfChapter`, `marksFromChapters` | Marks from chapter names, English and Hindi |
| `PlayerDebugLog`, `redactForLog` | An opt-in log without addresses or keys |
| Test kit: `navigatorProblems`, `marksProblems`, `markProblems`, `FakeEngine` | Contract tests an app runs on its own data |

A replaced function stays at least one MINOR release, `@Deprecated` with its replacement.

## Behaviour

- **Look:** the owner's approved mockups (2026-11-30): TV controls, resume, skip intro, next episode card, speed and subtitle lists, "Are you still watching?", phone and computer layouts.
- **Speeds:** 0.25×, 0.5×, then 1× to 4× in steps of 0.25 (the engine's `playbackSpeeds`); both engines keep the pitch. The speed list also steps by 0.05.
- **Track lists** (the plan's U2a and U2f): one line per track named by its language only, numbered when several share it ("Hindi 1"); no file labels; a track of no known language is "Track n". The **audio** list is that, except that an only track is "Track 1". The **subtitle** list: Off; "Your languages" (`PlayerConfig.subtitleLanguages`, else the interface's language and English); "All languages" A to Z, one line per language, a language with several tracks showing its count and opening in place (the chosen track's starts open). Left and Right jump a letter; Up and Down move. Outside files are listed with the rest and loaded when chosen. The app remembers choices, from the state. Apps open the same lists on their own pages with `PlayerSubtitleList` and `PlayerAudioList`.
- **Chosen line** of a list: bold, ticked, on a lighter ground, whatever the app's colours; the list opens with it in sight. The apps' two public lists are opaque.
- **TV focus:** closing a list returns the focus to the button that opened it; when the focused button goes (Next on reaching the last episode), Play takes the focus. In the Sound panel Left and Right move between "Custom equalizer" and Auto, and on the equalizer page between Back and Reset. On TV and desktop, lines under each other stand 10 apart: the focused line's ring reaches 8 beyond it and stays clear of the next one.
- **Phone seek bar:** 48 dp tall to the finger, with the thumb under it from touch to release; it seeks as it moves and ends where it is let go, and shows that spot until the position catches up (3 s at most). The time shows above the finger, the controls stay while it is down, and no video gesture (sideways seek, 2×, double tap) takes the same touch. A dark edge round the bar and thumb keeps them visible on a white picture.
- **Phone picture:** the controls dim it to the screen's edges, past a camera cutout; held upright, the 2× badge stands below the title.
- **Audio button** (the owner's approved mockup, 2026-11-30): always there on phone, TV and desktop (with track menus on), reading "Audio · <language>" with the number of tracks. A file's **only** audio track names no language, whatever plays (the tag is often wrong): the button reads "Audio · 1 track", faded, still opens the list, and the list (an app's own `PlayerAudioList` too) names it "Track 1". A phone names Subtitles (with their number) and Sound too; the three wrap, and held upright they stand below the title. On TV the choices wrap when the row is full.
- **Media keys:** Play only plays and Pause only pauses (nothing when that is so already: a headset or the system may send Play while playing); Play/Pause toggles.
- **Subtitles in Fill** (Android): laid out against the screen, above the controls, at the size they have over the fitted picture; they never grow with the zoom. On desktop libVLC draws them into the picture, so its text scale is lowered by the zoom (`sub-text-scale`, to a third at least) and they keep the size too.
- **MediaTek VP9** (Android): its decoder leaves the bottom rows of the right half green in 3840x2026 files (the right tile, from x = 2048), with a correct crop (seen on a MediaTek Google TV, `c2.mtk.vp9.decoder`). For that decoder the rows it puts out beyond the stream's height are covered in black, and in a picture of 2000 rows or more the rows past the last whole 16 (10 of 2026). Other decoders, smaller pictures and heights of 16 rows' multiples lose nothing.
- **Back from Home while paused** (Android): a paused picture may stay black on a new surface until Play (seen on a MediaTek TV); when the surface comes back while paused, the engine seeks to where it stands, which draws the frame. Not for media that cannot be sought.
- **Loading state, no black start** (the owner, 2026-12-04): while a picture is on its way (the media opened, or its surface came back after Home) `PlaybackState.pictureReady` is false; the screen then shows loading (a spinner where Play stands, or the loading notice when the controls are hidden) and Play is not offered, by tap, button or key (Play/Pause while it is already playing still works). It turns true the moment Android draws the first frame on the surface, or the position moves on while it plays (no fixed wait: a 12 s hold on MediaTek outlasted the picture, the owner said), and is never held more than 8 s. The loading notice shows only while no frame is on the screen: never over a picture that is playing, whatever a rebuffer says; audio without a picture still shows the wait for data.
- **System bars:** a phone's controls keep clear of the system bars even while they are hidden, as bars revealed by a swipe over a full screen are not reported.
- **Fit/Fill** (the owner, 2026-12-01): a button on phone, TV and desktop, wherever there is a picture (films, episodes, music videos; not a song shown by its cover), switches between the whole picture and a filled screen with the edges cut off, named by what a press does ("Fill screen", "Fit to screen"), drawn as the four corners of a square, pointing out to fill and in to fit, with the new state in a badge for a moment; on TV the focused button is named below the rows, and the badge stands up under the title (phone and TV), not over the middle buttons or subtitles. It is the state a phone's pinch changes. Apps add no button of their own.
- **Phone volume and brightness:** a drag up or down shows a vertical bar with the level, brightness at the left and volume at the right, which stays 5 s after the finger lifts, to be read, and then goes completely. The gesture is never restarted by a recomposition, so a drag is not lost and nothing stays on screen (an app may hand over a new `BrightnessControl` each time). A drag that starts in the system's gesture area at the top or bottom edge (32 dp at least, as the system may report none while its bars are hidden) is the system's: it changes nothing, sideways too. No gesture bar or badge shows in picture-in-picture.
- **Pause in a panel** (U2h; the owner, 2026-11-30): opening the audio, subtitle or speed panel pauses playback, and closing it (Back, a tap outside) plays on if it was playing; a paused video, another video, or one a question has taken the screen from stays as it is. The Sound panel keeps playing (the owner: "Sound keeps playing"), so modes, the equalizer and hold-to-compare are heard; the episode list and an app's own menus do not pause either. `PlayerConfig.pauseWhilePanelOpen`, on by default; the screen does it with `TogglePlay`.
- **Phone held upright:** the title has its own line (two if needed), the play buttons sit closer and above the seek bar, clear of the picture and its subtitles, and the Sound panel stacks its levels, bands, output name and Auto.
- **Seeking:** when a video is found to allow none, and at each try after, a message at the top says so for 5 s; the seek bar is disabled, there is no resume question and it plays from the start. A seek the engine counts as refused is named the same way. Seeks are kept between the start and the end.
- **Songs** (U21): an item with `EpisodeItem.song` (`SongDetails`: artist, album; the name is the item's title) gets the song controls: the list is the queue ("Queue"), Previous and Next are the previous and next song (Previous restarts the song after its first 5 s), no Skip intro or credits buttons (the ±10 s buttons stay), next episode card or "Are you still watching?", and the next song follows at the end unless `EpisodeSettings.playNextAutomatically` is off. Give a single song a list of one. A song with a picture (a music video) plays as video. One without shows its cover (`PlayerSlots.artwork`, else a note), name, artist and album in place of the picture, without a subtitle button; the controls stay and Back on a TV leaves. Shuffle, repeat, the background service, media notifications and the media session stay the app's (U7): the screen does not pause on `Background`, and on Android the session is made over `ExoPlayerEngine.player`, whose items carry their titles.
- **Subtitles** stand above the control bar while it shows (the engine's `LocalSubtitleBottomInset`). The controls are measured as laid out on every screen (TV, computer, phone sideways and upright, with a system bar below them added), so subtitles and the skip button stay clear when choices wrap to more rows. On an upright phone the two resume answers stand under each other where they do not fit side by side. The Sound panel's level names take the room their text needs. The desktop engine draws them into the picture, so it moves them by what is covered of the picture (at most half of it), through libVLC's core (`sub-margin`; its public API cannot move them while a file plays). Checked 2026-12-01 with the bundled libVLC on the Mac: the line moves up, stays up in the next file and comes back.
- A long press's "2×" badge shows at the top, over the controls.
- **Back** closes an open list or the keyboard help before anything else. On Android the screen takes the system's Back (gesture or button) too, so the app adds no handler of its own while the player shows; leaving it arrives as `Close`.
- **Sound** ([audio effects](playback-audio-effects.md)): shown when the app gives a `SoundStore` and the engine has effects. Auto, then the two groups, bass and dialogue, and the output's name where the engine knows it. Holding OK (TV), a mode (phone or mouse) or Option (computer) plays Original while held; a held press chooses nothing. The panel says when passthrough or the desktop limits the modes. On the desktop, whose engine changes the tone only, the panel offers Clear dialogue, Music, Bass boost, Vocals and Original; Auto leaves videos as they are and plays songs as Music, and a hidden mode chosen elsewhere counts as Auto. "Custom equalizer" opens its ten bands, with Reset, (-12 to 12 dB) in the panel; Back returns to the modes.
- **Resume or start over:** asked only from 30 s in; with less than 2 minutes or less than 5% left the video counts as watched and starts from the beginning. Resume has the focus; on TV the hint under the buttons says what OK does on the focused one ("OK resumes", "OK starts over"). The sound is muted and playback paused until answered. A choice already made (`ResumeChoice`) or the policy asks nothing. Without a known length the question appears once the engine has it.
- **Position:** reported every 10 s of playing, on pause, when the item changes, on `Close` and on `Background`; not while the question is up. The app sends `Background`: the screen cannot see the app's lifecycle without another library.
- **Skip intro, Skip recap:** while inside the mark; fades after 8 s unused and returns with the controls; Back hides it. "Skip automatically" skips once.
- The next episode's intro is skipped only when Skip intro was pressed on the one before.
- **Next episode card:** at the credits mark, else 20 s before the end; counts 10 s of playing time; Watch credits (or Back) keeps this episode. Without "play next automatically" it only offers. None on the last episode. On TV the credits play on in a small picture.
- **Previous:** in the first 5 s the earlier episode, later the start; no button on the first episode. Episodes open at their beginning.
- **Are you still watching?** After three episodes in a row that played on with no input, the next pauses and asks.
- On TV a button that appears takes the focus. A computer shows the keys with `/`; `C` opens the subtitles.

## Phone rotation

Owner-approved 2026-12-14 ("On my Pixel phone it is always playing vertical ... it should auto rotate, or there should be option to change that"; mockup accepted). Opt-in for a phone app: pass `PlayerConfig(rotation = holder.state)`; without it the screen is exactly as before (JaiPlayer, TV and desktop are unchanged).

- **Upright:** the picture stands on top in 16:9 (`PORTRAIT_PICTURE_RATIO`) under the status bar, the app's `PlayerSlots.details` (else the title and its line) below it, scrolling. On the picture: back and title, audio, subtitles and speed, play, the seek bar, and a **Rotate** and a **Full screen** button. Both turn the screen sideways (sideways is full screen).
- **Sideways:** the picture fills the screen (the app hides the system bars, a swipe shows them) with the existing controls, a **Lock rotation** button (padlock, top row) and an **Exit full screen** button (bottom row). A song, and the small picture-in-picture window, keep the old full-screen layout. One composable tree serves both, so a turn keeps the panels, the video surface and the playback position; the activity handles `orientation|screenSize` itself (no rebuild).
- **Back:** sideways full screen that the viewer reached from upright (the buttons, or turning the phone) goes back to upright on Back (and on the back arrow); only then does Back leave the player. A player opened sideways (setting "Landscape for video", or the phone held that way) leaves on Back. Lists and panels still close first.
- **Setting** `ScreenRotation` (the app keeps it per OS user; `fromId` makes the default of anything unknown): *Follow the phone* (default; the system decides, so its auto-rotate switch is respected), *Landscape for video* (a video is always sideways; a song follows the phone), *Keep upright*.
- **The Rotate button works with the system's auto-rotate off.** It asks for an explicit orientation (`SENSOR_LANDSCAPE` or `PORTRAIT`) and `OrientationEventListener` (the sensor, which answers whatever the switch says) watches the phone. The request is let go the way Android's own rotation suggestion is: once the phone has been turned to the asked orientation and is then turned away from it (`ManualRotation.matched`). Turned to it with auto-rotate on and the setting "Follow the phone", the system takes over at once. A turn asked for before the phone matched is never let go early. The lock (`SCREEN_ORIENTATION_LOCKED`) holds the orientation as it is until unlocked or Exit full screen; Rotate does nothing while locked. When the player leaves, the activity goes back to `UNSPECIFIED`. The app's hint under the setting says the button works with auto-rotate off (`PlayerRotation.showsAutoRotateHint`).
- **Parts:** `rotation/ScreenRotation.kt` (commonMain: `ScreenRotation`, `PlayerRotation` state and policy, `deviceOrientationOf`, `PlayerRotation.handle(PlayerEvent)`), `rotation/AndroidRotation.kt` (androidMain: `rememberPlayerRotation(activity, setting, video, paused)` holds the state, reads the sensor and the system switch, applies `requestedOrientation`), new events `PlayerEvent.Rotate` and `ToggleRotationLock` (`ToggleFullScreen` is reused). The app feeds every event to `RotationHolder.handle` first, hides the system bars while `state.fullScreen`, and keeps picture-in-picture on its own (`paused = true` leaves the orientation alone).
- **Strings:** `player.rotate`, `player.rotationLock`, `player.rotationUnlock` (en and hi) in `lang/`; the app writes the setting's own labels.
- **Tests:** `RotationPolicyTest` (setting × device × lock × auto-rotate → request, release rule, Back, sensor angles, stored id), `PhoneRotationScreenTest` (16:9 picture, buttons inside the screen and apart at text sizes 1 to 2, events, English and Hindi, old layout without the config).
- **JaiPlayer** can adopt it with its own setting row and the same three lines in its phone player host (`rememberPlayerRotation`, `rotation =` in the config, `handle` before its own event handling), and needs `configChanges="orientation|screenSize"` on its activity.

## Chapters

`PlaybackState.chapters` is read by the desktop engine. **Android and Google TV give none** (Media3 does not report container chapters), so there an app's marks come from its own data.

## Dependencies

Compose Multiplatform (runtime, UI, foundation, Material 3 and resources) on top of the engine's ([Dependencies](dependencies.md)).

## Checked and not checked

Desktop tests on the Mac: the episode rules, the state holder with a stand-in engine, the test kit, redaction, keys on desktop and TV, and the screen drawn at phone, TV and desktop sizes. The Android library compiles.

Where it differs from the mockups: the computer's bar has a back arrow in the title strip (the drawing has none), and shows its keyboard help only when asked.

**Android TV emulator** (API 36, 1080p, `sample-host`, 2026-11-30): the resume question with Resume focused; OK resumes; the controls with the D-pad and the focus ring; the Sound panel (output "TV speakers"), a long press comparing without choosing; Skip intro by OK; choosing a subtitle track, shown on the picture. `sample-host` plays a file pushed to its files folder: `adb push film.mkv /sdcard/Android/data/com.ks.utility.playbackui.sample/files/`.

Checked with the sample host (2026-11-30): on a Pixel 11, the resume question, the phone controls and pause, the subtitle list and a grouped language, the Sound panel with the output's name, a held touch on a mode, choosing a mode, the bass slider, the custom equalizer and Reset; on Android 16 phone and TV emulators, Back from a list, the equalizer page and the player (key, and the gesture on the phone), double-tap and drag seeking. The Back fix and the seeking gestures are not yet tried on the Pixel.

Not done or not checked: no app's own build has been checked here; a real TV and a Mac window; the next episode card on the emulator; whether the modes sound better (the owner's by-ear test); the pictures are not compared with approved ones automatically; menus' every line is not driven by tests; the engine writes nothing to the debug log itself (U19); first frame, seek, memory and idle CPU are not measured (U20); Picture-in-Picture and background play stay in the apps.
