# The FFmpeg decoder's JNI: native method names, and the method native code calls back.
-keep,includedescriptorclasses class com.ks.utility.playbackengine.ffmpeg.** { native <methods>; }
-keep,includedescriptorclasses class com.ks.utility.playbackengine.ffmpeg.FfmpegAudioDecoder {
    private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
