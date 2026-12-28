package com.ks.utility.appupdate.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.ks.utility.appupdate.VerifiedUpdate
import com.ks.utility.appupdate.openUpdateConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Instrumented Android & Google TV updater tests against an in-process 127.0.0.1 loopback server.
 * Covers Android 14, 15, 16, and 17 runtime behavior without touching the internet or launching a
 * system package installer dialog.
 */
@RunWith(AndroidJUnit4::class)
public class AndroidUpdateEmulatorTest {
    private class Req(val method: String, val path: String, val headers: Map<String, String>)
    private class Resp(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
        constructor(status: Int, body: String, headers: Map<String, String> = emptyMap()) : this(status, body.toByteArray(Charsets.UTF_8), headers)
    }

    private lateinit var context: Context
    private lateinit var androidInstall: AndroidUpdateInstall
    private lateinit var server: ServerSocket
    private val pool = Executors.newCachedThreadPool()
    private val acceptedConnections = AtomicInteger()
    private val replies = Collections.synchronizedMap(mutableMapOf<String, Resp>())
    private val handlers = Collections.synchronizedMap(mutableMapOf<String, (Req, OutputStream) -> Unit>())
    private val seenPaths = Collections.synchronizedList(mutableListOf<String>())
    private val seenRanges = Collections.synchronizedList(mutableListOf<String?>())

    /** Pure-Kotlin RFC 8032 Ed25519 test signer (Android 14/16 lack working JCA Ed25519 KeyPairGenerator). */
    private class TestEd25519(seed: ByteArray) {
        private val h: ByteArray = MessageDigest.getInstance("SHA-512").digest(seed)
        private val a: BigInteger
        private val pub: ByteArray
        val publicKeyBase64: String

        init {
            val clamped = h.copyOf(32)
            clamped[0] = (clamped[0].toInt() and 248).toByte()
            clamped[31] = ((clamped[31].toInt() and 127) or 64).toByte()
            a = littleEndian(clamped)
            pub = (BASE * a).encoded()
            publicKeyBase64 = Base64.getEncoder().encodeToString(SPKI + pub)
        }

        fun signBase64(message: ByteArray): ByteArray {
            val prefix = h.copyOfRange(32, 64)
            val r = littleEndian(MessageDigest.getInstance("SHA-512").run { update(prefix); digest(message) }).mod(L)
            val rBytes = (BASE * r).encoded()
            val k = littleEndian(MessageDigest.getInstance("SHA-512").run { update(rBytes); update(pub); digest(message) }).mod(L)
            val s = (r + k * a).mod(L)
            return Base64.getEncoder().encode(rBytes + toLittleEndian32(s))
        }

        private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
            operator fun plus(o: Point): Point {
                val a0 = ((y - x) * (o.y - o.x)).mod(P)
                val b0 = ((y + x) * (o.y + o.x)).mod(P)
                val c0 = ((t * o.t).mod(P) * TWO * D).mod(P)
                val d0 = ((z * o.z).mod(P) * TWO).mod(P)
                val e0 = b0 - a0
                val f0 = d0 - c0
                val g0 = d0 + c0
                val h0 = b0 + a0
                return Point((e0 * f0).mod(P), (g0 * h0).mod(P), (f0 * g0).mod(P), (e0 * h0).mod(P))
            }

            operator fun times(n: BigInteger): Point {
                var sum = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
                for (i in n.bitLength() - 1 downTo 0) {
                    sum += sum
                    if (n.testBit(i)) sum += this
                }
                return sum
            }

            fun encoded(): ByteArray {
                val inv = z.modInverse(P)
                val big = (y * inv).mod(P).toByteArray()
                val out = ByteArray(32)
                for (i in 0 until minOf(32, big.size)) out[i] = big[big.size - 1 - i]
                if ((x * inv).mod(P).testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
                return out
            }
        }

        companion object {
            private val TWO = BigInteger.valueOf(2)
            private val P = TWO.pow(255) - BigInteger.valueOf(19)
            private val L = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")
            private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
            private val SQRT_M1 = TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)
            private val SPKI = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
            private val BASE: Point = run {
                val y = (BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P)).mod(P)
                val yy = (y * y).mod(P)
                val xx = ((yy - BigInteger.ONE) * (D * yy + BigInteger.ONE).modInverse(P)).mod(P)
                var x = xx.modPow((P + BigInteger.valueOf(3)) / BigInteger.valueOf(8), P)
                if ((x * x).mod(P) != xx) x = (x * SQRT_M1).mod(P)
                if (x.testBit(0)) x = P - x
                Point(x, y, BigInteger.ONE, (x * y).mod(P))
            }

            private fun littleEndian(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

            private fun toLittleEndian32(n: BigInteger): ByteArray {
                val big = n.toByteArray()
                val out = ByteArray(32)
                for (i in 0 until minOf(32, big.size)) out[i] = big[big.size - 1 - i]
                return out
            }
        }
    }

    private val key = TestEd25519(ByteArray(32) { (it + 1).toByte() })
    private val strangerKey = TestEd25519(ByteArray(32) { (it + 101).toByte() })
    private val publicKey: String = key.publicKeyBase64
    private val repo = GitHubRepo.parse("kslabs-apps/demo")!!
    private val values = mutableMapOf<String, String>()
    private val store = object : UpdateStore {
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }
    private var clock = 1_000_000_000_000L

    private lateinit var http: HttpsUpdates

    @Before
    public fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        androidInstall = AndroidUpdateInstall(context)
        androidInstall.downloadDir().deleteRecursively()
        values.clear()
        replies.clear()
        handlers.clear()
        seenPaths.clear()
        seenRanges.clear()
        acceptedConnections.set(0)

        server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        pool.submit {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                acceptedConnections.incrementAndGet()
                pool.submit { handleClient(client) }
            }
        }
        val port = server.localPort
        http = HttpsUpdates { uri ->
            val path = when {
                uri.toString() == UpdateManifest.URL -> "/primary"
                uri.toString() == UpdateManifest.FALLBACK_URL -> "/cdn"
                uri.toString().endsWith("/SHA256SUMS") -> "/sums"
                uri.toString().endsWith("/SHA256SUMS.sig") -> "/sig"
                uri.toString().endsWith("/demo-v1.1.0.apk") -> "/asset"
                else -> error("unexpected loopback URI: $uri")
            }
            URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        }
    }

    @After
    public fun tearDown() {
        runCatching { server.close() }
        pool.shutdownNow()
        androidInstall.downloadDir().deleteRecursively()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10_000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            val req = readRequest(input) ?: return
            seenPaths += req.path
            val custom = handlers[req.path]
            if (custom != null) {
                custom(req, out)
                out.flush()
                return
            }
            val resp = replies[req.path] ?: Resp(404)
            writeResponse(out, resp.status, resp.headers, resp.body)
        }
    }

    private fun readRequest(input: BufferedInputStream): Req? {
        val line = readAsciiLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val h = readAsciiLine(input) ?: break
            if (h.isEmpty()) break
            val idx = h.indexOf(':')
            if (idx > 0) headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
        }
        return Req(parts[0], parts[1], headers)
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.isEmpty()) null else buf.toString()
            if (b == '\n'.code) return buf.toString().trimEnd('\r')
            buf.append(b.toChar())
        }
    }

    private fun writeHead(out: OutputStream, status: Int, headers: Map<String, String>, contentLength: Long? = null) {
        val reason = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            304 -> "Not Modified"
            403 -> "Forbidden"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Status"
        }
        val sb = StringBuilder("HTTP/1.1 $status $reason\r\n")
        if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
        for ((k, v) in headers) sb.append("$k: $v\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun writeResponse(out: OutputStream, status: Int, headers: Map<String, String>, body: ByteArray) {
        val hasLength = headers.keys.any { it.equals("Content-Length", ignoreCase = true) }
        val len = if (status == 304 || status == 416) null else if (hasLength) null else body.size.toLong()
        writeHead(out, status, headers, len)
        if (status != 304 && status != 416 && body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun shaOf(bytes: ByteArray): String = File(context.cacheDir, "tmp-hash.bin").run {
        writeBytes(bytes)
        try {
            Sha256.hex(this)
        } finally {
            delete()
        }
    }

    private fun sign(sums: ByteArray, kp: TestEd25519 = key): ByteArray = kp.signBase64(sums)

    private fun stageSignedRelease(payload: ByteArray, signer: TestEd25519 = key, version: String = "1.1.0") {
        val asset = "demo-v$version.apk"
        val sums = "${shaOf(payload)}  $asset\n".toByteArray(Charsets.UTF_8)
        val manifest = """{"schema":1,"apps":{"demo":{"app":{"android":{"version":"$version","tag":"v$version","asset":"$asset"}}}}}"""
        replies["/primary"] = Resp(200, manifest, mapOf("ETag" to "\"m-$version\""))
        replies["/sums"] = Resp(200, sums)
        replies["/sig"] = Resp(200, sign(sums, signer))
        replies["/asset"] = Resp(200, payload, mapOf("Content-Length" to payload.size.toString()))
    }

    private fun engine(version: String = "1.0.0") = UpdateEngine(
        repo, "demo", "app", UpdatePlatform.ANDROID, version, store, http, listOf(publicKey), now = { clock },
    )

    private inner class CapturingInstall : UpdateInstall {
        var allowed = true
        var lastIntent: Intent? = null
        val installed = mutableListOf<File>()
        override fun downloadDir(): File = androidInstall.downloadDir()
        override fun canInstall(): Boolean = allowed
        override fun isInForeground(): Boolean = androidInstall.isInForeground()
        override fun install(update: VerifiedUpdate): HandedTo {
            // Exercise the exact FileProvider + Intent contract used by AndroidUpdateInstall without opening the system dialog.
            if (!update.file.isFile) throw IOException("The downloaded update file is no longer available")
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", update.file)
            lastIntent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            installed += update.file
            return HandedTo.AndroidInstaller
        }
        override fun openLink(url: String) {}
    }

    private fun shared(system: UpdateInstall, version: String = "1.0.0") =
        SharedAppUpdates(engine(version), system, scope = CoroutineScope(Dispatchers.Unconfined))

    // 1. Normal download + Ed25519 + SHA-256 + FileProvider URI / Intent check + missing file guard
    @Test
    public fun normalDownloadVerifiesAndBuildsValidFileProviderIntent() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        stageSignedRelease(payload)
        val system = CapturingInstall()
        val updates = shared(system)
        updates.checkNow()
        assertTrue(updates.state.value.popup)
        updates.install()
        assertEquals(UpdateStep.Handed(HandedTo.AndroidInstaller), updates.state.value.step)
        assertEquals(1, system.installed.size)
        val file = system.installed.single()
        assertEquals(androidInstall.downloadDir().canonicalPath, file.parentFile?.canonicalPath)
        assertEquals(shaOf(payload), Sha256.hex(file))

        val intent = assertNotNull(system.lastIntent)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals("content", intent.data?.scheme)
        assertEquals("${context.packageName}.updates", intent.data?.authority)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

        // Evicted file must fail cleanly inside AndroidUpdateInstall.install before FileProvider.
        file.delete()
        assertFailsWith<IOException> {
            androidInstall.install(VerifiedUpdate(file, ByteArray(0), ""))
        }
    }

    // 2. Healthy host uses a single TCP connection & openUpdateConnection honors ProxySelector on Android
    @Test
    public fun singleTcpConnectAndProxySelectorHonoredOnAndroid() {
        val payload = "hello android ${Build.VERSION.SDK_INT}".toByteArray()
        replies["/ping"] = Resp(200, payload, mapOf("Content-Length" to payload.size.toString()))
        val port = server.localPort
        val conn = openUpdateConnection(URI("http://127.0.0.1:$port/ping"))
        try {
            assertEquals(200, conn.responseCode)
            assertEquals(payload.decodeToString(), conn.inputStream.use { it.readBytes().decodeToString() })
        } finally {
            conn.disconnect()
        }
        assertEquals(1, acceptedConnections.get(), "healthy host must receive exactly one TCP connection")

        val previous = ProxySelector.getDefault()
        val seen = mutableListOf<URI>()
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                seen += uri
                return listOf(proxy)
            }
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        try {
            val target = URI("https://example.com/update.apk")
            val proxied = openUpdateConnection(target)
            assertEquals(listOf(target), seen)
            assertTrue(proxied.usingProxy(), "Android connection must honor ProxySelector.getDefault()")
            proxied.disconnect()
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    // 3. Mid-stream drop + Range 206 resume + 200 / 416 clean restart
    @Test
    public fun midStreamDropResumesWith206AndRestartsCleanlyOn200And416() {
        val payload = ByteArray(20 * 1024) { (it % 199).toByte() }
        for (mode in listOf("206", "200", "416")) {
            androidInstall.downloadDir().deleteRecursively()
            seenRanges.clear()
            stageSignedRelease(payload)
            val offer = (engine().checkNow() as UpdateAnswer.Available).offer
            val calls = AtomicInteger()
            handlers["/asset"] = { req, out ->
                val range = req.headers["range"]
                seenRanges += range
                val n = calls.incrementAndGet()
                if (n == 1) {
                    writeHead(out, 200, emptyMap(), payload.size.toLong())
                    out.write(payload, 0, 8192)
                    out.flush()
                } else if (range != null && mode == "206") {
                    val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    val rest = payload.copyOfRange(start, payload.size)
                    writeResponse(
                        out,
                        206,
                        mapOf("Content-Range" to "bytes $start-${payload.size - 1}/${payload.size}"),
                        rest,
                    )
                } else if (range != null && mode == "416") {
                    writeResponse(out, 416, mapOf("Content-Range" to "bytes */${payload.size}"), ByteArray(0))
                } else {
                    writeResponse(out, 200, emptyMap(), payload)
                }
            }
            val update = engine().download(offer, androidInstall.downloadDir())
            assertEquals(shaOf(payload), Sha256.hex(update.file), "mode=$mode hash mismatch")
            assertEquals(payload.size.toLong(), update.file.length(), "mode=$mode length mismatch")
            assertTrue(seenRanges.any { it == "bytes=8192-" }, "mode=$mode must send Range resume: $seenRanges")
            if (mode == "416") assertNull(seenRanges.last(), "416 must restart cleanly without Range")
        }
    }

    // 4. Damaged file (bad SHA-256) refused & wrong Ed25519 signature refused
    @Test
    public fun damagedFileAndWrongSignatureAreRefused() {
        val good = "good android apk".toByteArray()
        val bad = "corrupt android!".toByteArray()
        stageSignedRelease(good)
        replies["/asset"] = Resp(200, bad, mapOf("Content-Length" to bad.size.toString()))
        val system = CapturingInstall()
        val updates = shared(system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.Damaged), updates.state.value.step)
        assertTrue(system.installed.isEmpty())
        assertEquals(0, androidInstall.downloadDir().listFiles().orEmpty().size)

        seenPaths.clear()
        stageSignedRelease(good, signer = strangerKey)
        val updates2 = shared(system)
        updates2.checkNow()
        updates2.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.NotVerified), updates2.state.value.step)
        assertTrue(system.installed.isEmpty())
        assertFalse("/asset" in seenPaths, "asset must not be downloaded when signature is wrong")
    }

    // 5. Backgrounded download queues install -> onForeground verifies cache -> re-downloads on eviction
    @Test
    public fun backgroundedDownloadQueuesAndHandlesCacheEvictionOnForeground() {
        val payload = ByteArray(10 * 1024) { (it % 73).toByte() }
        stageSignedRelease(payload)
        val system = CapturingInstall()
        val updates = shared(system)
        updates.checkNow()
        val downloads = AtomicInteger()
        handlers["/asset"] = { _, out ->
            val attempt = downloads.incrementAndGet()
            writeHead(out, 200, emptyMap(), payload.size.toLong())
            out.write(payload, 0, 2048)
            out.flush()
            if (attempt == 1) {
                androidInstall.onBackground()
                updates.onBackground()
            }
            out.write(payload, 2048, payload.size - 2048)
            out.flush()
        }
        updates.install()
        assertTrue(system.installed.isEmpty(), "must defer install while backgrounded")
        assertEquals(1, downloads.get())

        // Simulate Android evicting cacheDir/update/<apk> while in the background.
        val cached = File(androidInstall.downloadDir(), "demo-v1.1.0.apk")
        assertTrue(cached.isFile)
        assertTrue(cached.delete())

        androidInstall.onForeground()
        updates.onForeground()
        assertEquals(2, downloads.get(), "evicted cache file must trigger clean re-download")
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
    }

    // 6. canRequestPackageInstalls() check, permission auto-resume, Later, Stop/Cancel, non-IOException resilience
    @Test
    public fun permissionCheckLaterStopAndNonIoExceptionResilience() {
        // Real OS API check works cleanly on Android 14/15/16/17 without crashing.
        val osCanInstall = androidInstall.canInstall()
        assertEquals(context.packageManager.canRequestPackageInstalls(), osCanInstall)

        val payload = ByteArray(12 * 1024) { (it % 109).toByte() }
        stageSignedRelease(payload)
        val system = CapturingInstall().apply { allowed = false }
        val updates = shared(system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.NeedsPermission, updates.state.value.step)
        updates.onForeground()
        assertTrue(system.installed.isEmpty())

        // Grant permission -> auto-resumes on foreground.
        system.allowed = true
        val calls = AtomicInteger()
        handlers["/asset"] = { req, out ->
            seenRanges += req.headers["range"]
            val n = calls.incrementAndGet()
            if (n == 1) {
                writeHead(out, 200, emptyMap(), payload.size.toLong())
                out.write(payload, 0, 4096)
                out.flush()
                updates.notNow()
            } else {
                val start = req.headers["range"]!!.removePrefix("bytes=").removeSuffix("-").toInt()
                val rest = payload.copyOfRange(start, payload.size)
                writeResponse(
                    out,
                    206,
                    mapOf("Content-Range" to "bytes $start-${payload.size - 1}/${payload.size}"),
                    rest,
                )
            }
        }
        updates.onForeground()
        assertTrue(system.installed.isEmpty(), "Stop/notNow mid-download must cancel install")
        assertFalse(updates.state.value.popup)
        assertTrue(File(androidInstall.downloadDir(), "demo-v1.1.0.apk.part").length() >= 4096L)

        // Later keeps Settings entry; reopening and installing resumes via Range.
        assertEquals("1.1.0", updates.state.value.news?.version)
        updates.showPopup()
        updates.install()
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
        assertTrue(seenRanges.last()?.startsWith("bytes=") == true, "must resume via Range: $seenRanges")

        // Non-IOException during check is caught cleanly.
        val badHttp = HttpsUpdates { throw SecurityException("blocked on device") }
        val badEngine = UpdateEngine(repo, "demo", "app", UpdatePlatform.ANDROID, "1.0.0", store, badHttp, listOf(publicKey), now = { clock })
        assertEquals(UpdateAnswer.CouldNotCheck, badEngine.checkNow())
    }

    // 7. Automatic ActivityLifecycleCallbacks background -> foreground resume (no manual onBackground/onForeground calls)
    @Test
    public fun lifecycleCallbacksAutoResumeQueuedInstall() {
        val payload = ByteArray(6 * 1024) { (it % 59).toByte() }
        stageSignedRelease(payload)
        val system = CapturingInstall()
        // SharedAppUpdates init registers foregroundListener on androidInstall automatically.
        var autoListener: (() -> Unit)? = null
        val wrappedSystem = object : UpdateInstall {
            override fun downloadDir(): File = system.downloadDir()
            override fun canInstall(): Boolean = system.canInstall()
            override fun isInForeground(): Boolean = androidInstall.isInForeground()
            override fun setForegroundListener(onForeground: () -> Unit) {
                autoListener = onForeground
                androidInstall.setForegroundListener(onForeground)
            }
            override fun install(update: VerifiedUpdate): HandedTo = system.install(update)
            override fun openLink(url: String) = system.openLink(url)
        }
        val updates = shared(wrappedSystem)
        assertNotNull(autoListener, "SharedAppUpdates must register foreground listener automatically")
        updates.checkNow()

        var activity: android.app.Activity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activity = object : android.app.Activity() {}
        }
        val act = assertNotNull(activity)
        androidInstall.lifecycleCallbacks.onActivityStarted(act)
        assertTrue(androidInstall.isInForeground())

        handlers["/asset"] = { _, out ->
            writeHead(out, 200, emptyMap(), payload.size.toLong())
            out.write(payload, 0, 1024)
            out.flush()
            androidInstall.lifecycleCallbacks.onActivityStopped(act)
            assertFalse(androidInstall.isInForeground())
            out.write(payload, 1024, payload.size - 1024)
            out.flush()
        }
        updates.install()
        assertTrue(system.installed.isEmpty(), "must defer install when activity stopped automatically")

        // Returning to started automatically resumes and installs without calling updates.onForeground() manually.
        androidInstall.lifecycleCallbacks.onActivityStarted(act)
        assertTrue(androidInstall.isInForeground())
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
        androidInstall.lifecycleCallbacks.onActivityDestroyed(act)
    }
}
