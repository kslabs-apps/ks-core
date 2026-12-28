package com.ks.utility.appupdate

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The app's own small storage for the updater's few values (its preferences). */
interface UpdateStore {
    fun get(key: String): String?

    /** Saves [value]; null removes it. */
    fun put(key: String, value: String?)
}

/**
 * An answer over HTTP. [body] is empty for a `304`. [retryAfterSeconds]: the `Retry-After` header in
 * seconds, when the server sent one as a number.
 */
class HttpAnswer(val status: Int, val body: ByteArray, val etag: String? = null, val retryAfterSeconds: Long? = null)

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

/** The download was stopped by the user; any partial bytes are kept so a later try can resume. */
class UpdateCancelled : IOException("The download was stopped")

/** A permanent HTTP error that should not be retried. */
internal class NonRetryableHttp(status: Int) : IOException("HTTP $status")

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
    /** Not used since D73 (the fallback is the manifest's CDN copy, not the release list); kept so apps still build. */
    @Suppress("unused") private val ownFiles: (Release) -> Release = { it },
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
    fun isDue(): Boolean =
        AppUpdate.isCheckDue(automatic, currentVersion, time(LAST_SUCCESS), time(LAST_ATTEMPT), now()) && busyUntil() == null

    /** Call once when the app is opened: one request if it is due, else null and no request. */
    fun checkAutomatically(): UpdateAnswer? = if (isDue()) remember(askManifest(UpdateManifest.URL, primary = true)) else null

    /**
     * "Check for updates": asks the manifest and, when that fails, its CDN copy once (D73). While the
     * servers are busy ([UpdateAnswer.Busy]) it gives that answer again without a request, until the wait is over.
     */
    fun checkNow(): UpdateAnswer {
        if (isDevBuild) return UpdateAnswer.UpToDate
        busyUntil()?.let { return UpdateAnswer.Busy(it) }
        val first = askManifest(UpdateManifest.URL, primary = true)
        if (first is Asked.Answered) return remember(first)
        val second = askManifest(UpdateManifest.FALLBACK_URL, primary = false)
        if (second is Asked.Answered) return remember(second)
        val refusals = listOf(first, second).filterIsInstance<Asked.Refused>()
        return remember(if (refusals.isEmpty()) Asked.Failed else Asked.Refused(refusals.mapNotNull { it.retryAfterSeconds }.maxOrNull()))
    }

    /** What one request gave. */
    private sealed interface Asked {
        data class Answered(val answer: UpdateAnswer) : Asked
        data class Refused(val retryAfterSeconds: Long?) : Asked
        data object Failed : Asked
    }

    /** Turns a result into the answer, and starts or ends the wait after a refusal. */
    private fun remember(result: Asked): UpdateAnswer = when (result) {
        is Asked.Answered -> {
            store.put(BUSY_UNTIL, null)
            store.put(BUSY_COUNT, null)
            result.answer
        }
        is Asked.Refused -> {
            val count = (store.get(BUSY_COUNT)?.toIntOrNull() ?: 0) + 1
            val until = now() + AppUpdate.busyBackoffMs(count, result.retryAfterSeconds)
            store.put(BUSY_COUNT, count.toString())
            store.put(BUSY_UNTIL, until.toString())
            UpdateAnswer.Busy(until)
        }
        Asked.Failed -> UpdateAnswer.CouldNotCheck
    }

    /** The end of the wait after a refusal, while it lasts. A wait longer than the longest one (the clock was set back) is over. */
    private fun busyUntil(): Long? {
        val until = time(BUSY_UNTIL) ?: return null
        val left = until - now()
        return until.takeIf { left > 0 && left <= AppUpdate.BUSY_BACKOFF_MAX_MS }
    }

    /** One request for the manifest at [url]. Only the [primary] address sends and keeps the ETag. */
    private fun askManifest(url: String, primary: Boolean): Asked {
        store.put(LAST_ATTEMPT, now().toString())
        val saved = saved()
        val etag = store.get(ETAG).takeIf { primary && saved != null }
        val headers = buildMap {
            put("Accept", "application/json")
            put("User-Agent", repo.name)
            if (etag != null) put("If-None-Match", etag)
        }
        val answer = try {
            http.get(url, headers, UpdateManifest.MAX_BYTES)
        } catch (_: Exception) {
            return Asked.Failed
        }
        if (AppUpdate.isRateLimited(answer.status)) return Asked.Refused(answer.retryAfterSeconds)
        // "Not changed" says nothing about this copy: an update put off with "Not now" is still one.
        val offer = try {
            when {
                answer.status == 304 && etag != null -> saved
                answer.status == 200 && answer.body.size <= UpdateManifest.MAX_BYTES ->
                    UpdateManifest.read(answer.body.decodeToString(), repo, app, part, platform)
                else -> null
            }
        } catch (_: Exception) {
            null
        } ?: return Asked.Failed
        // The CDN copy has an ETag of its own, which the primary address would not know: none is kept after it.
        return Asked.Answered(succeeded(offer, primary, if (!primary) null else if (answer.status == 304) etag else answer.etag))
    }

    private fun succeeded(offer: UpdateOffer, primary: Boolean, etag: String?): UpdateAnswer {
        store.put(LAST_SUCCESS, now().toString())
        val existing = saved()
        // A lagging fallback CDN copy must never overwrite a newer update already discovered.
        val kept = if (!primary && existing != null && AppUpdate.isNewer(existing.version, offer.version)) {
            existing
        } else {
            store.put(FOUND, (listOf(offer.version, offer.tag, offer.asset, offer.sha256.orEmpty()) + offer.summary).joinToString("\n"))
            offer
        }
        store.put(ETAG, etag)
        return UpdateManifest.answer(kept, currentVersion, platform)
    }

    /** What the last answer listed for this app, checked again. */
    private fun saved(): UpdateOffer? {
        val lines = store.get(FOUND)?.split("\n") ?: return null
        if (lines.size < 4) return null
        return UpdateManifest.offer(repo, platform, lines[0], lines[1], lines[2], lines[3].ifEmpty { null }, lines.drop(4))
    }

    private fun time(key: String): Long? = store.get(key)?.toLongOrNull()

    /**
     * Downloads [offer] into [dir]: checks the checksum list and its signature first, keeps an
     * already-verified file on disk without downloading again, retries transient errors with backoff
     * while preserving partial bytes in `<asset>.part` so HTTP `Range` can resume, and verifies the
     * final file's SHA-256. Throws [UpdateNotVerified], [UpdateDamaged], [UpdateCancelled] or [IOException].
     */
    fun download(offer: UpdateOffer, dir: File, progress: (Long, Long) -> Unit = { _, _ -> }): VerifiedUpdate =
        download(offer, dir, { Thread.currentThread().isInterrupted }, progress)

    /** Same as [download], checking [isCancelled] before attempts, during backoff, and on progress. */
    fun download(offer: UpdateOffer, dir: File, isCancelled: () -> Boolean, progress: (Long, Long) -> Unit = { _, _ -> }): VerifiedUpdate =
        downloadWithBackoff(offer, dir, isCancelled, DEFAULT_RETRY_DELAYS_MS, progress)

    internal fun downloadWithBackoff(
        offer: UpdateOffer,
        dir: File,
        isCancelled: () -> Boolean,
        retryDelaysMs: List<Long>,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): VerifiedUpdate {
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("The download folder could not be made")
        fun stopped() = isCancelled() || Thread.currentThread().isInterrupted
        fun checkStopped() { if (stopped()) throw UpdateCancelled() }
        fun sleepBackoff(ms: Long) {
            var left = ms
            while (left > 0L) {
                checkStopped()
                val step = minOf(left, CANCEL_POLL_MS)
                try {
                    Thread.sleep(step)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw UpdateCancelled()
                }
                left -= step
            }
        }
        fun <T> withRetry(block: () -> T): T {
            var last: IOException? = null
            val totalAttempts = 1 + retryDelaysMs.size
            for (attempt in 0 until totalAttempts) {
                checkStopped()
                try {
                    return block()
                } catch (e: UpdateCancelled) {
                    throw e
                } catch (e: NonRetryableHttp) {
                    throw e
                } catch (e: UpdateDamaged) {
                    throw e
                } catch (e: InterruptedIOException) {
                    if (stopped()) throw UpdateCancelled()
                    last = e
                } catch (e: IOException) {
                    if (stopped()) throw UpdateCancelled()
                    last = e
                }
                if (attempt < retryDelaysMs.size) sleepBackoff(retryDelaysMs[attempt])
            }
            throw last ?: IOException("Download failed")
        }
        fun small(url: String): ByteArray = withRetry {
            val answer = http.get(url, mapOf("User-Agent" to repo.name), MAX_SUMS_BYTES)
            when {
                answer.status == 200 -> answer.body
                answer.status == 408 || answer.status == 429 || answer.status in 500..599 -> throw IOException("HTTP ${answer.status}")
                else -> throw NonRetryableHttp(answer.status)
            }
        }
        val sums = small(offer.sumsUrl)
        val signature = small(offer.signatureUrl).decodeToString()
        if (UpdateSignature.check(sums, signature, publicKeys) != UpdateSignature.Check.VALID) throw UpdateNotVerified("The signature is not ours")
        val expected = UpdateSignature.checksum(sums, offer.asset) ?: throw UpdateNotVerified("The release does not list this file")
        if (offer.sha256 != null && offer.sha256 != expected) throw UpdateNotVerified("The manifest names another file")

        val file = File(dir, offer.asset)
        val part = File(dir, "${offer.asset}.part")
        val partSha = File(dir, "${offer.asset}.part.sha256")
        fun keepOnlyTarget() {
            for (entry in dir.listFiles().orEmpty()) {
                if (entry.name != offer.asset) entry.deleteRecursively()
            }
        }
        // Keep an already-verified file on disk instead of wiping and downloading it again.
        if (file.isFile && runCatching { Sha256.matches(Sha256.hex(file), expected) }.getOrDefault(false)) {
            keepOnlyTarget()
            return VerifiedUpdate(file, sums, signature)
        }
        file.delete()

        // Only resume a partial download whose recorded checksum matches this signed release.
        val recordedSha = runCatching { partSha.readText().trim() }.getOrNull()
        if (!recordedSha.equals(expected, ignoreCase = true)) {
            part.delete()
            runCatching { partSha.writeText(expected) }
        } else if (!part.isFile) {
            runCatching { partSha.writeText(expected) }
        }

        val wrappedProgress: (Long, Long) -> Unit = { done, all ->
            checkStopped()
            progress(done, all)
            checkStopped()
        }
        withRetry {
            http.download(offer.assetUrl, part, wrappedProgress)
        }
        checkStopped()
        if (!part.isFile || !Sha256.matches(Sha256.hex(part), expected)) {
            part.delete()
            partSha.delete()
            throw UpdateDamaged()
        }
        if (!part.renameTo(file)) {
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        partSha.delete()
        keepOnlyTarget()
        return VerifiedUpdate(file, sums, signature)
    }

    companion object {
        private const val MAX_SUMS_BYTES = 64 * 1024
        private const val CANCEL_POLL_MS = 50L
        internal val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(500L, 1_500L)

        /** The store's keys. `update.auto` is the one earlier versions of the apps used: a choice made there stays. */
        const val AUTOMATIC = "update.automatic"
        const val LAST_SUCCESS = "update.lastSuccess"
        const val LAST_ATTEMPT = "update.lastAttempt"
        const val ETAG = "update.etag"
        const val FOUND = "update.found"
        const val SHOW_AT_START = "update.showAtStart"

        /** After a `403` or `429` (D73): no request before this time, and how many refusals came in a row. */
        const val BUSY_UNTIL = "update.busyUntil"
        const val BUSY_COUNT = "update.busyCount"
    }
}
