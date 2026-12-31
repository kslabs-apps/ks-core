package com.ks.utility.playbackui.player

/**
 * Everything the user can do to the player from a key or a remote. The desktop keyboard and the
 * TV remote map to the same actions (see [com.ks.utility.playbackui.ui.actionForKey]).
 */
internal enum class PlayerAction {
    TogglePlay,
    /** A key that only plays, or only pauses: nothing when that is so already. */
    Play,
    Pause,
    SeekBack,
    SeekForward,
    SeekBackLong,
    SeekForwardLong,
    VolumeUp,
    VolumeDown,
    ToggleMute,
    ToggleFullScreen,
    Slower,
    Faster,
    NextItem,
    PreviousItem,
    NextChapter,
    PreviousChapter,

    /** Skip the intro or recap playing now. */
    Skip,

    /** Open the subtitle list; show the keys. Handled by the interface. */
    Subtitles,
    SubtitleEarlier,
    SubtitleLater,
    AudioEarlier,
    AudioLater,
    FrameBack,
    FrameForward,
    CycleAbRepeat,
    SaveSnapshot,
    ToggleInspector,
    Help,

    /** Leave full screen, else hide the controls, else close the video. Handled by the interface. */
    Back,
}
