package com.ks.utility.playbackui.ui

/**
 * A file name with places to break the line: after a dot or an underscore, where a name made of
 * them (`Show.Name.S01E01.1080p`) has no space and would otherwise break in the middle of a word.
 */
internal fun String.breakableName(): String = replace(".", ".\u200B").replace("_", "_\u200B")
