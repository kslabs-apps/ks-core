// spec: RFC 9559 (Matroska Media Container Format Specification), §5.1 (the Segment and its
// schema): each ID below is the one the RFC gives for the element of the same name, under the
// top-level element whose §5.1.x section is noted. Defaults noted are the schema's.
package com.ks.utility.media.matroska

/** Matroska Element IDs used by media-core, as RFC 9559 §5.1 writes them (VINT_MARKER kept). */
internal object MatroskaIds {
    const val SEGMENT = 0x18538067L // §5.1

    const val SEEK_HEAD = 0x114D9B74L // §5.1.1
    const val SEEK = 0x4DBBL
    const val SEEK_ID = 0x53ABL
    const val SEEK_POSITION = 0x53ACL

    const val INFO = 0x1549A966L // §5.1.2
    const val TIMESTAMP_SCALE = 0x2AD7B1L // default 1000000 (ns)
    const val DURATION = 0x4489L // float, in TimestampScale units
    const val TITLE = 0x7BA9L
    const val MUXING_APP = 0x4D80L
    const val WRITING_APP = 0x5741L

    const val CLUSTER = 0x1F43B675L // §5.1.3

    const val TRACKS = 0x1654AE6BL // §5.1.4
    const val TRACK_ENTRY = 0xAEL
    const val TRACK_NUMBER = 0xD7L
    const val TRACK_UID = 0x73C5L
    const val TRACK_TYPE = 0x83L // 1 video, 2 audio, 17 subtitle
    const val FLAG_ENABLED = 0xB9L // default 1
    const val FLAG_DEFAULT = 0x88L // default 1
    const val FLAG_FORCED = 0x55AAL // default 0
    const val DEFAULT_DURATION = 0x23E383L // ns per frame
    const val NAME = 0x536EL
    const val LANGUAGE = 0x22B59CL // default "eng"
    const val LANGUAGE_BCP47 = 0x22B59DL // overrides Language
    const val CODEC_ID = 0x86L
    const val CODEC_PRIVATE = 0x63A2L

    const val BLOCK_ADDITION_MAPPING = 0x41E4L
    const val BLOCK_ADD_ID_TYPE = 0x41E7L
    const val BLOCK_ADD_ID_EXTRA_DATA = 0x41EDL

    const val VIDEO = 0xE0L
    const val PIXEL_WIDTH = 0xB0L
    const val PIXEL_HEIGHT = 0xBAL
    const val DISPLAY_WIDTH = 0x54B0L
    const val DISPLAY_HEIGHT = 0x54BAL
    const val DISPLAY_UNIT = 0x54B2L // : 0 pixels, 3 display aspect ratio
    const val COLOUR = 0x55B0L
    const val MATRIX_COEFFICIENTS = 0x55B1L //  (H.273)
    const val BITS_PER_CHANNEL = 0x55B2L
    const val RANGE = 0x55B9L // : 1 broadcast (limited), 2 full
    const val TRANSFER_CHARACTERISTICS = 0x55BAL //  (H.273)
    const val PRIMARIES = 0x55BBL //  (H.273)
    const val MAX_CLL = 0x55BCL
    const val MAX_FALL = 0x55BDL
    const val MASTERING_METADATA = 0x55D0L

    const val AUDIO = 0xE1L
    const val SAMPLING_FREQUENCY = 0xB5L // default 8000
    const val OUTPUT_SAMPLING_FREQUENCY = 0x78B5L
    const val CHANNELS = 0x9FL // default 1
    const val BIT_DEPTH = 0x6264L

    const val CONTENT_ENCODINGS = 0x6D80L
    const val CONTENT_ENCODING = 0x6240L
    const val CONTENT_ENCODING_TYPE = 0x5033L // : 1 encryption
    const val CONTENT_ENCRYPTION = 0x5035L

    const val CUES = 0x1C53BB6BL // §5.1.5
    const val ATTACHMENTS = 0x1941A469L // §5.1.6
    const val CHAPTERS = 0x1043A770L // §5.1.7

    const val TAGS = 0x1254C367L // §5.1.8
    const val TAG = 0x7373L
    const val TARGETS = 0x63C0L
    const val TAG_TRACK_UID = 0x63C5L
    const val SIMPLE_TAG = 0x67C8L
    const val TAG_NAME = 0x45A3L
    const val TAG_STRING = 0x4487L
}
