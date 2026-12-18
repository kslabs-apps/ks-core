package com.ks.utility.appupdate

import java.io.File
import java.io.IOException

/** The app's own small storage for the updater's few values (its preferences). */
interface UpdateStore {
    fun get(key: String): String?

    /** Saves [value]; null removes it. */
    fun put(key: String, value: String?)
}

/** An answer over HTTP. [body] is empty for a `304`. */
class HttpAnswer(val status: Int, val body: ByteArray, val etag: String? = null)

/**
 * How the updater reaches the network; this library itself never does (`utility-app-update-ui` has the
 * real one). Both calls block, follow redirects to HTTPS addresses only and throw [IOException].
 */
interface UpdateHttp {
    /** One `GET`. Reads at most [maxBytes] and throws when there is more. */
    fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer

    /** Saves [url] as [to], telling [progress] the bytes so far and in all (-1 when not known). */
    fun download(url: String, to: File, progress: (Long, Long) -> Unit)
}

/** A downloaded installer whose checksum is in the release's signed list. */
class VerifiedUpdate(val file: File, val sums: ByteArray, val signature: String)

/** The release could not prove that it is ours; nothing was installed. */
class UpdateNotVerified(message: String) : Exception(message)

/** The file is not the one the release lists; it was deleted. */
class UpdateDamaged : IOException("The download does not match its checksum")

/**
 * The shared updater without a screen (specs/app-update.md, decision D67): when to ask, what the
 * answer means, and a download that is only returned when the release's signature vouches for it.
 * Every call blocks and none starts a thread, a timer or a retry. Call them one at a time.
 *
 * With the switch off (the default) it makes no request at all until [checkNow].
 */
class UpdateEngine(
    private val repo: GitHubRepo,
    /** The app's key in the manifest. */
    private val app: String,
    /** `app`, or the program's name in an app with several (`client`, `server`). */
    private val part: String = "app",
    val platform: UpdatePlatform,
    val currentVersion: String,
    private val store: UpdateStore,
    private val http: UpdateHttp,
    private val publicKeys: List<String> = DesktopInstaller.SUITE_PUBLIC_KEYS,
    /** Picks this program's files from a release that holds several, for the fallback ([Release.forDesktopApp]). */
    private val ownFiles: (Release) -> Release = { it },
    private val now: () -> Long = System::currentTimeMillis,
) {
    val isDevBuild: Boolean get() = AppUpdate.isDevBuild(currentVersion) || AppUpdate.parseVersion(currentVersion) == null

    /** "Check for updates automatically". Off until the person turns it on. */
    var automatic: Boolean
        get() = store.get(AUTOMATIC) == "true"
        set(value) = store.put(AUTOMATIC, value.toString())

    /** An update waits to be shown at the next start, because the app was busy or had to restart. */
    var showAtStart: Boolean
        get() = store.get(SHOW_AT_START) == "true"
        set(value) = store.put(SHOW_AT_START, if (value) "true" else null)

    /** The update the last check found, if it is still newer than the running version. No request. */
    fun known(): UpdateOffer? = (saved()?.let { UpdateManifest.answer(it, currentVersion, platform) } as? UpdateAnswer.Available)?.offer

    /** Whether [checkAutomatically] would make its request now. */
    fun isDue(): Boolean = AppUpdate.isCheckDue(automatic, currentVersion, time(LAST_SUCCESS), time(LAST_ATTEMPT), now())

    /** Call once when the app is opened: one request if it is due, else null and no request. */
    fun checkAutomatically(): UpdateAnswer? = if (isDue()) askManifest() else null

    /** "Check for updates": always asks, and asks GitHub's release list once if the manifest fails. */
    fun checkNow(): UpdateAnswer {
        if (isDevBuild) return UpdateAnswer.UpToDate
        val answer = askManifest()
        return if (answer == UpdateAnswer.CouldNotCheck) askReleases() else answer
    }

    private fun askManifest(): UpdateAnswer {
        store.put(LAST_ATTEMPT, now().toString())
        val saved = saved()
        val etag = store.get(ETAG).takeIf { saved != null }
        val headers = buildMap {
            put("Accept", "application/json")
            put("User-Agent", repo.name)
            if (etag != null) put("If-None-Match", etag)
        }
        val answer = try {
            http.get(UpdateManifest.URL, headers, UpdateManifest.MAX_BYTES)
        } catch (_: IOException) {
            return UpdateAnswer.CouldNotCheck
        }
        // "Not changed" says nothing about this copy: an update put off with "Not now" is still one.
        val offer = when {
            answer.status == 304 && etag != null -> saved
            answer.status == 200 && answer.body.size <= UpdateManifest.MAX_BYTES ->
                UpdateManifest.read(answer.body.decodeToString(), repo, app, part, platform)
            else -> null
        } ?: return UpdateAnswer.CouldNotCheck
        return succeeded(offer, if (answer.status == 304) etag else answer.etag)
    }

    /** GitHub's own list, after a failed manifest and only for a person who asked. */
    private fun askReleases(): UpdateAnswer {
        val body = try {
            http.get(repo.releasesApiUrl, repo.requestHeaders, AppUpdate.MAX_RESPONSE_BYTES).takeIf { it.status == 200 }?.body
        } catch (_: IOException) {
            null
        } ?: return UpdateAnswer.CouldNotCheck
        val release = AppUpdate.parseReleases(body.decodeToString(), repo, platform)?.let(ownFiles) ?: return UpdateAnswer.CouldNotCheck
        val asset = AppUpdate.pickAsset(release.assets, platform, repo) ?: return UpdateAnswer.CouldNotCheck
        val offer = UpdateManifest.offer(repo, platform, release.version, release.tag, asset.name, asset.sha256, emptyList())
            ?: return UpdateAnswer.CouldNotCheck
        return succeeded(offer, etag = null)
    }

    private fun succeeded(offer: UpdateOffer, etag: String?): UpdateAnswer {
        store.put(LAST_SUCCESS, now().toString())
        store.put(FOUND, (listOf(offer.version, offer.tag, offer.asset, offer.sha256.orEmpty()) + offer.summary).joinToString("\n"))
        store.put(ETAG, etag)
        return UpdateManifest.answer(offer, currentVersion, platform)
    }

    /** What the last answer listed for this app, checked again. */
    private fun saved(): UpdateOffer? {
        val lines = store.get(FOUND)?.split("\n") ?: return null
        if (lines.size < 4) return null
        return UpdateManifest.offer(repo, platform, lines[0], lines[1], lines[2], lines[3].ifEmpty { null }, lines.drop(4))
    }

    private fun time(key: String): Long? = store.get(key)?.toLongOrNull()

    /**
     * Downloads [offer] into [dir] (emptied first): the checksum list and its signature, then the
     * installer. Throws [UpdateNotVerified], [UpdateDamaged] or [IOException], and then leaves no installer.
     */
    fun download(offer: UpdateOffer, dir: File, progress: (Long, Long) -> Unit = { _, _ -> }): VerifiedUpdate {
        dir.deleteRecursively()
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("The download folder could not be made")
        fun small(url: String): ByteArray {
            val answer = http.get(url, mapOf("User-Agent" to repo.name), MAX_SUMS_BYTES)
            if (answer.status != 200) throw IOException("HTTP ${answer.status}")
            return answer.body
        }
        val sums = small(offer.sumsUrl)
        val signature = small(offer.signatureUrl).decodeToString()
        if (UpdateSignature.check(sums, signature, publicKeys) != UpdateSignature.Check.VALID) throw UpdateNotVerified("The signature is not ours")
        val expected = UpdateSignature.checksum(sums, offer.asset) ?: throw UpdateNotVerified("The release does not list this file")
        if (offer.sha256 != null && offer.sha256 != expected) throw UpdateNotVerified("The manifest names another file")
        val file = File(dir, offer.asset)
        try {
            http.download(offer.assetUrl, file, progress)
            if (!Sha256.matches(Sha256.hex(file), expected)) throw UpdateDamaged()
        } catch (e: IOException) {
            file.delete()
            throw e
        }
        return VerifiedUpdate(file, sums, signature)
    }

    companion object {
        private const val MAX_SUMS_BYTES = 64 * 1024

        /** The store's keys. `update.auto` is the one earlier versions of the apps used: a choice made there stays. */
        const val AUTOMATIC = "update.automatic"
        const val LAST_SUCCESS = "update.lastSuccess"
        const val LAST_ATTEMPT = "update.lastAttempt"
        const val ETAG = "update.etag"
        const val FOUND = "update.found"
        const val SHOW_AT_START = "update.showAtStart"
    }
}
