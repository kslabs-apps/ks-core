package com.ks.utility.appupdate

import com.ks.utility.json.Json
import java.net.URLEncoder

/**
 * A newer version as the update manifest announces it. Every address is built here, from the app's
 * own repository and the two checked names: the manifest can never send an app anywhere else.
 */
data class UpdateOffer(
    val repo: GitHubRepo,
    /** Without the `v`. */
    val version: String,
    val tag: String,
    /** The installer's file name. */
    val asset: String,
    /** The manifest's checksum, only a hint: what counts is the release's signed list. */
    val sha256: String? = null,
    /** What is new, as plain text: at most 5 lines. */
    val summary: List<String> = emptyList(),
) {
    val assetUrl: String get() = fileUrl(asset)
    val sumsUrl: String get() = fileUrl(UpdateSignature.SUMS_NAME)
    val signatureUrl: String get() = fileUrl(UpdateSignature.SIGNATURE_NAME)

    /** The release's page, for "Release notes". */
    val notesUrl: String get() = repo.releasePageUrl(segment(tag))

    private fun fileUrl(name: String) = "${repo.downloadPrefix}${segment(tag)}/${segment(name)}"
    private fun segment(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

/** What a check found out. */
sealed interface UpdateAnswer {
    data class Available(val offer: UpdateOffer) : UpdateAnswer
    data object UpToDate : UpdateAnswer

    /** No answer, or one that cannot be trusted. */
    data object CouldNotCheck : UpdateAnswer

    /**
     * The servers refused for now (HTTP `403` or `429`, a rate limit; D73). Never shown as a number: the
     * screens say "Update check is temporarily busy" (`common.appUpdate.checkBusy`). No request is made
     * before [retryAt] (milliseconds since 1970).
     */
    data class Busy(val retryAt: Long) : UpdateAnswer
}

/**
 * The suite's update manifest (specs/app-update.md, decision D67): one small public file that lists
 * the newest version of every app. It is not signed: a false one can at most announce a version,
 * whose installation then fails at the release's signature.
 */
object UpdateManifest {
    const val URL = "https://kslabs-apps.github.io/updates.json"

    /**
     * The same file through GitHub's CDN (D73), asked only after a press of the button when [URL]
     * fails. It replaces GitHub's Releases API, whose 60 requests an hour for each address run out on
     * shared office and mobile networks. The site's workflow commits `site/updates.json` to `main`.
     */
    const val FALLBACK_URL = "https://raw.githubusercontent.com/kslabs-apps/kslabs-apps.github.io/main/site/updates.json"

    /** A larger answer is not read. */
    const val MAX_BYTES = 64 * 1024

    private const val SCHEMA = "1"
    private const val MAX_SUMMARY_ITEMS = 5
    private const val MAX_SUMMARY_LENGTH = 400
    private const val MAX_SEGMENT = 200
    private val SHA256 = Regex("^[0-9a-fA-F]{64}$")

    /** Zero-width joiners, needed inside Hindi words. */
    private const val JOINERS = "\u200c\u200d"

    /** The manifest's name of a system. */
    fun platformKey(platform: UpdatePlatform): String = when (platform) {
        UpdatePlatform.MACOS_ARM64, UpdatePlatform.MACOS_X64 -> "macos"
        UpdatePlatform.WINDOWS_X64 -> "windows"
        UpdatePlatform.ANDROID -> "android"
        UpdatePlatform.GOOGLE_TV -> "google-tv"
        UpdatePlatform.CHROME -> "chrome" // never listed: the extension has no updater
    }

    /** True for a name that is one part of an address and nothing else. */
    fun isSafeSegment(s: String): Boolean =
        s.isNotEmpty() && s.length <= MAX_SEGMENT && s == s.trim() && ".." !in s && s != "." &&
            s.none { it in "/\\?#%" || it.isISOControl() }

    /**
     * What [json] lists for the part [part] (`app`, or the program's name in an app with several) of
     * [app] on [platform], whether or not it is newer ([answer] decides that); null when the app is
     * not listed or the entry breaks a rule.
     */
    fun read(json: String, repo: GitHubRepo, app: String, part: String, platform: UpdatePlatform): UpdateOffer? {
        if (json.length > MAX_BYTES) return null
        val root = Json.parse(json) as? Map<*, *> ?: return null
        if ((root["schema"] as? Json.JsonNumber)?.text != SCHEMA) return null
        val entry = (root["apps"] as? Map<*, *>)?.get(app) as? Map<*, *> ?: return null
        val build = (entry[part] as? Map<*, *>)?.get(platformKey(platform)) as? Map<*, *> ?: return null
        return offer(
            repo, platform,
            version = build["version"] as? String ?: return null,
            tag = build["tag"] as? String ?: return null,
            asset = build["asset"] as? String ?: return null,
            sha256 = if ("sha256" in build) build["sha256"] as? String ?: return null else null,
            summary = ((build["summary"] ?: entry["summary"]) as? List<*>).orEmpty().filterIsInstance<String>(),
        )
    }

    /** An offer of checked parts; null when one breaks a rule. */
    internal fun offer(
        repo: GitHubRepo, platform: UpdatePlatform, version: String, tag: String, asset: String, sha256: String?, summary: List<String>,
    ): UpdateOffer? {
        if (AppUpdate.parseVersion(version) == null || !isSafeSegment(tag) || !isSafeSegment(asset)) return null
        val plain = version.trim().removePrefix("v")
        if (AppUpdate.tagVersion(tag, platform) != plain) return null
        if (sha256 != null && !SHA256.matches(sha256)) return null
        val endings = when (platform) {
            UpdatePlatform.MACOS_ARM64, UpdatePlatform.MACOS_X64 -> listOf(".dmg")
            UpdatePlatform.WINDOWS_X64 -> listOf(".msi", ".exe")
            UpdatePlatform.ANDROID, UpdatePlatform.GOOGLE_TV -> listOf(".apk")
            UpdatePlatform.CHROME -> return null
        }
        if (endings.none { asset.endsWith(it, ignoreCase = true) }) return null
        return UpdateOffer(repo, plain, tag, asset, sha256?.lowercase(), plainSummary(summary))
    }

    /** At most 5 lines and 400 characters, without control characters or the marks that turn text around. */
    private fun plainSummary(lines: List<String>): List<String> {
        var left = MAX_SUMMARY_LENGTH
        return lines
            .map { line -> line.filterNot { it.isISOControl() || (it.category == CharCategory.FORMAT && it !in JOINERS) }.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_SUMMARY_ITEMS)
            .map { line -> line.take(left).also { left -= it.length } }
            .filter { it.isNotEmpty() }
    }

    /** The answer for the running version [current]: never an equal or older one, and never any for a DEV build. */
    fun answer(offer: UpdateOffer, current: String, platform: UpdatePlatform): UpdateAnswer = when {
        AppUpdate.isDevBuild(current) || !AppUpdate.isNewer(offer.version, current) -> UpdateAnswer.UpToDate
        // macOS releases are Apple silicon only: they do not exist for an Intel Mac.
        platform == UpdatePlatform.MACOS_X64 && listOf("arm64", "aarch64").any { it in offer.asset.lowercase() } -> UpdateAnswer.UpToDate
        else -> UpdateAnswer.Available(offer)
    }
}
