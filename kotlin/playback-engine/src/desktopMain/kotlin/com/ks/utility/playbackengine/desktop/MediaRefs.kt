package com.ks.utility.playbackengine.desktop

import com.ks.utility.playbackengine.player.MediaRef
import java.net.URI
import java.io.File

/** A `file:///` URI, the form libVLC and the recent list use. */
fun fileUri(file: File): String = file.absoluteFile.toPath().toUri().toString()

fun mediaRefOf(file: File) = MediaRef(fileUri(file), file.name)

/** Whether [text] is an http or https link, such as one given on the command line. */
fun isWebLink(text: String): Boolean = MediaRef(text, "").isStream && runCatching { !URI(text).host.isNullOrEmpty() }.getOrDefault(false)

/** A web link, named by the last part of its path, else by its server. */
fun mediaRefOfLink(link: String): MediaRef {
    val uri = URI(link)
    val name = uri.path.orEmpty().trimEnd('/').substringAfterLast('/')
    return MediaRef(link, name.ifEmpty { uri.host })
}
