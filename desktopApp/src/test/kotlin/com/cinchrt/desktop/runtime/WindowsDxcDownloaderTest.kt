package com.cinchrt.desktop.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class WindowsDxcDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `happy path follows allowlisted HTTPS 302 redirect verifies SHA256 extracts only 4 files and preloads in order`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)

        val zipBytes = createZipBytes(
            mapOf(
                "dxc_2026_11_26/bin/x64/dxil.dll" to "dxil-binary-bytes".toByteArray(),
                "dxc_2026_11_26/bin/x64/dxcompiler.dll" to "dxcompiler-binary-bytes".toByteArray(),
                "dxc_2026_11_26/LICENSE-MS.txt" to "Microsoft DirectX License".toByteArray(),
                "dxc_2026_11_26/LICENSE-LLVM.txt" to "LLVM License".toByteArray(),
                "dxc_2026_11_26/bin/x64/dxc.exe" to "excluded-exe".toByteArray(),
                "dxc_2026_11_26/bin/x86/dxil.dll" to "excluded-x86-dll".toByteArray(),
                "dxc_2026_11_26/include/dxcapi.h" to "excluded-header".toByteArray(),
            ),
        )
        val sha256 = sha256Hex(zipBytes)

        val tls = createLocalhostTls()
        val redirectServer = MockWebServer()
        val assetServer = MockWebServer()
        redirectServer.useHttps(tls.sslContext.socketFactory, false)
        assetServer.useHttps(tls.sslContext.socketFactory, false)

        try {
            redirectServer.start()
            assetServer.start()

            val assetUrl = "https://127.0.0.1:${assetServer.port}/releases/dxc_2026_11_26.zip"
            redirectServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", assetUrl)
                    .addHeader("Set-Cookie", "session=secret-cookie; HttpOnly"),
            )
            assetServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(zipBytes)),
            )

            val downloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${redirectServer.port}/download/dxc.zip",
                expectedSha256 = sha256,
                allowedHosts = setOf("localhost", "127.0.0.1"),
                httpClient = createTrustedClient(tls),
            )

            val progressEvents = mutableListOf<DxcDownloadProgress>()
            val result = downloader.downloadAndInstall { progressEvents.add(it) }

            assertTrue("Expected success, got ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(targetDir, result.getOrNull())

            // Verify no Cookie header was forwarded across redirect hop
            val secondHopRequest = assetServer.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(null, secondHopRequest.getHeader("Cookie"))
            assertEquals(null, secondHopRequest.getHeader("Authorization"))

            // Verify only the 4 allowlisted files exist and zero temp/staging files remain
            val actualNames = targetDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
            assertEquals(
                setOf("dxil.dll", "dxcompiler.dll", "LICENSE-MS.txt", "LICENSE-LLVM.txt"),
                actualNames,
            )
            assertEquals("dxil-binary-bytes", File(targetDir, "dxil.dll").readText())
            assertEquals("dxcompiler-binary-bytes", File(targetDir, "dxcompiler.dll").readText())
            assertEquals("Microsoft DirectX License", File(targetDir, "LICENSE-MS.txt").readText())
            assertEquals("LLVM License", File(targetDir, "LICENSE-LLVM.txt").readText())

            // Verify progress stages
            assertTrue(progressEvents.any { it is DxcDownloadProgress.Downloading })
            assertTrue(progressEvents.any { it is DxcDownloadProgress.Verifying })
            assertTrue(progressEvents.any { it is DxcDownloadProgress.Extracting })

            // Verify WindowsDxcPreloader loaded dxil.dll before dxcompiler.dll
            assertEquals(
                listOf(
                    File(targetDir, "dxil.dll").absolutePath,
                    File(targetDir, "dxcompiler.dll").absolutePath,
                ),
                loadedPaths,
            )
        } finally {
            runCatching { redirectServer.shutdown() }
            runCatching { assetServer.shutdown() }
        }
    }

    @Test
    fun `sha256 mismatch fails cleanly leaves zero DLLs or temp files and never invokes dllLoader`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)

        val zipBytes = createValidDxcZipBytes()
        val wrongSha256 = "0".repeat(64)

        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)

        try {
            server.start()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(zipBytes)))

            val downloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/dxc.zip",
                expectedSha256 = wrongSha256,
                allowedHosts = setOf("localhost"),
                httpClient = createTrustedClient(tls),
            )

            val result = downloader.downloadAndInstall()
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is SecurityException)
            assertTrue(loadedPaths.isEmpty())
            assertEquals(emptyList<String>(), targetDir.listFiles()?.map { it.name }.orEmpty())
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `disallowed scheme and disallowed initial or redirect host reject without downloading payload`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)
        val dummySha = "a".repeat(64)

        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)

        try {
            server.start()
            val httpUrl = "http://localhost:${server.port}/dxc.zip"
            val httpDownloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = httpUrl,
                expectedSha256 = dummySha,
                allowedHosts = setOf("localhost"),
                httpClient = createTrustedClient(tls),
            )
            val httpResult = httpDownloader.downloadAndInstall()
            assertTrue(httpResult.isFailure)
            assertEquals(0, server.requestCount)

            val disallowedInitialDownloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://evil.example.com/dxc.zip",
                expectedSha256 = dummySha,
                allowedHosts = setOf("localhost"),
                httpClient = createTrustedClient(tls),
            )
            assertTrue(disallowedInitialDownloader.downloadAndInstall().isFailure)
            assertEquals(0, server.requestCount)

            // Disallowed redirect targets: untrusted host, HTTP downgrade, backslash confusion, empty @ userinfo
            val badLocations = listOf(
                "https://evil.example.com/dxc.zip",
                "http://localhost:${server.port}/dxc.zip",
                "/\\evil.example.com/dxc.zip",
                "\\evil.example.com/dxc.zip",
                "https://@localhost:${server.port}/dxc.zip",
                "https://localhost\\@evil.example.com/dxc.zip",
            )
            for (badLocation in badLocations) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", badLocation),
                )
                val redirectDownloader = WindowsDxcDownloader(
                    appConfigDir = appConfigDir,
                    windowsDxcPreloader = preloader,
                    downloadUrl = "https://localhost:${server.port}/start.zip",
                    expectedSha256 = dummySha,
                    allowedHosts = setOf("localhost"),
                    httpClient = createTrustedClient(tls),
                )
                val redirectResult = redirectDownloader.downloadAndInstall()
                assertTrue("Expected failure for redirect Location '$badLocation'", redirectResult.isFailure)
            }

            val controlCharResult = httpDownloader.resolveAndValidateRedirectUrl(
                currentHttpUrl = "https://localhost:${server.port}/start.zip".toHttpUrl(),
                rawLocation = "https://localhost:${server.port}/dxc.zip\r\nX-Injected: true",
            )
            assertTrue(controlCharResult.isFailure)

            assertTrue(loadedPaths.isEmpty())
            assertFalse(File(appConfigDir, "native/windows-x64/dxil.dll").exists())
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `zip slip traversal entries and missing required entries are rejected cleanly`() = runBlocking {
        val maliciousEntryNames = listOf(
            "../../evil.dll",
            "C:/evil.dll",
            "/abs/dxil.dll",
            "\\abs\\dxil.dll",
            "dxc/bin/../../../evil.dll",
        )
        for (badName in maliciousEntryNames) {
            val zipBytes = createZipBytes(
                mapOf(
                    badName to "evil".toByteArray(),
                    "bin/x64/dxil.dll" to "dxil".toByteArray(),
                    "bin/x64/dxcompiler.dll" to "dxcompiler".toByteArray(),
                    "LICENSE-MS.txt" to "ms".toByteArray(),
                    "LICENSE-LLVM.txt" to "llvm".toByteArray(),
                ),
            )
            assertZipRejected(zipBytes, "malicious entry '$badName'")
        }

        // Directory entry with traversal must also be rejected before skipping directories
        val zipWithTraversalDir = createZipBytesWithDirectory(
            dirEntry = "../../escape/",
            files = mapOf(
                "bin/x64/dxil.dll" to "dxil".toByteArray(),
                "bin/x64/dxcompiler.dll" to "dxcompiler".toByteArray(),
                "LICENSE-MS.txt" to "ms".toByteArray(),
                "LICENSE-LLVM.txt" to "llvm".toByteArray(),
            ),
        )
        assertZipRejected(zipWithTraversalDir, "traversal directory entry")

        // Missing required entry (missing LICENSE-LLVM.txt)
        val incompleteZip = createZipBytes(
            mapOf(
                "bin/x64/dxil.dll" to "dxil".toByteArray(),
                "bin/x64/dxcompiler.dll" to "dxcompiler".toByteArray(),
                "LICENSE-MS.txt" to "ms".toByteArray(),
            ),
        )
        assertZipRejected(incompleteZip, "missing LICENSE-LLVM.txt")
    }

    @Test
    fun `exceeding maxDownloadBytes or maxExtractedEntryBytes fails cleanly with no temp files left`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)

        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)

        try {
            server.start()

            // Case 1: Archive download exceeds maxDownloadBytes
            val largeArchiveBytes = createValidDxcZipBytes(payloadSize = 2048)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(largeArchiveBytes)),
            )
            val downloadCapDownloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/large.zip",
                expectedSha256 = sha256Hex(largeArchiveBytes),
                allowedHosts = setOf("localhost"),
                maxDownloadBytes = 256L,
                httpClient = createTrustedClient(tls),
            )
            val downloadCapResult = downloadCapDownloader.downloadAndInstall()
            assertTrue(downloadCapResult.isFailure)
            assertEquals(emptyList<String>(), targetDir.listFiles()?.map { it.name }.orEmpty())

            // Case 2: Highly compressible entry fits maxDownloadBytes but expands past maxExtractedEntryBytes
            val compressibleZipBytes = createZipBytes(
                mapOf(
                    "bin/x64/dxil.dll" to ByteArray(4096) { 0x41 },
                    "bin/x64/dxcompiler.dll" to "dxcompiler".toByteArray(),
                    "LICENSE-MS.txt" to "ms".toByteArray(),
                    "LICENSE-LLVM.txt" to "llvm".toByteArray(),
                ),
            )
            assertTrue(compressibleZipBytes.size < 1024)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(compressibleZipBytes)),
            )
            val extractCapDownloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/zipbomb.zip",
                expectedSha256 = sha256Hex(compressibleZipBytes),
                allowedHosts = setOf("localhost"),
                maxDownloadBytes = 64L * 1024L,
                maxExtractedEntryBytes = 512L,
                httpClient = createTrustedClient(tls),
            )
            val extractCapResult = extractCapDownloader.downloadAndInstall()
            assertTrue(extractCapResult.isFailure)
            assertEquals(emptyList<String>(), targetDir.listFiles()?.map { it.name }.orEmpty())
            assertTrue(loadedPaths.isEmpty())
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `cooperative cancellation mid-stream aborts promptly and deletes temp files`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)

        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)

        try {
            server.start()
            // Per AGENTS.md §5: keep body small enough + short throttle so MockWebServer.shutdown() finishes quickly.
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("A".repeat(4096))
                    .throttleBody(16, 100, TimeUnit.MILLISECONDS),
            )

            val downloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/slow.zip",
                expectedSha256 = "0".repeat(64),
                allowedHosts = setOf("localhost"),
                httpClient = createTrustedClient(tls),
            )

            val firstBytesReceived = CompletableDeferred<Unit>()
            var caughtCancellation = false
            val job = launch(Dispatchers.IO) {
                try {
                    downloader.downloadAndInstall { progress ->
                        if (progress is DxcDownloadProgress.Downloading && progress.bytesDownloaded > 0L) {
                            firstBytesReceived.complete(Unit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    caughtCancellation = true
                    throw cancelled
                }
            }

            withTimeout(5_000L) {
                firstBytesReceived.await()
                job.cancel()
                job.join()
            }

            assertTrue(caughtCancellation)
            assertTrue(loadedPaths.isEmpty())
            assertEquals(emptyList<String>(), targetDir.listFiles()?.map { it.name }.orEmpty())
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `concurrent cancelled and restarted downloadAndInstall invocations use distinct temp archives and succeed cleanly`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)

        val validZipBytes = createValidDxcZipBytes()
        val validSha256 = sha256Hex(validZipBytes)

        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/slow.zip" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("A".repeat(4096))
                    .throttleBody(16, 100, TimeUnit.MILLISECONDS)
                "/good.zip" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(validZipBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            server.start()
            val client = createTrustedClient(tls)

            val downloader1 = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/slow.zip",
                expectedSha256 = "0".repeat(64),
                allowedHosts = setOf("localhost"),
                httpClient = client,
            )
            val downloader2 = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/good.zip",
                expectedSha256 = validSha256,
                allowedHosts = setOf("localhost"),
                httpClient = client,
            )

            val firstBytesReceived = CompletableDeferred<Unit>()
            val job1 = launch(Dispatchers.IO) {
                downloader1.downloadAndInstall { progress ->
                    if (progress is DxcDownloadProgress.Downloading && progress.bytesDownloaded > 0L) {
                        firstBytesReceived.complete(Unit)
                    }
                }
            }

            withTimeout(5_000L) {
                firstBytesReceived.await()
            }
            val tmpFilesDuringJob1 = targetDir.listFiles()
                ?.map { it.name }
                ?.filter {
                    it.startsWith(WindowsDxcDownloader.TEMP_ARCHIVE_FILE_PREFIX) &&
                        it.endsWith(WindowsDxcDownloader.TEMP_ARCHIVE_FILE_SUFFIX)
                }
                .orEmpty()
            assertEquals(1, tmpFilesDuringJob1.size)

            // Cancel job1 and immediately launch job2 without waiting for job1 to unwind
            job1.cancel()
            val job2 = async(Dispatchers.IO) {
                downloader2.downloadAndInstall()
            }

            val result2 = withTimeout(5_000L) {
                job1.join()
                job2.await()
            }

            assertTrue("Expected restarted download to succeed, got ${result2.exceptionOrNull()}", result2.isSuccess)
            val finalNames = targetDir.listFiles()?.map { it.name }?.toSet().orEmpty()
            assertEquals(
                setOf("dxil.dll", "dxcompiler.dll", "LICENSE-MS.txt", "LICENSE-LLVM.txt"),
                finalNames,
            )
            assertEquals(
                listOf(
                    File(targetDir, "dxil.dll").absolutePath,
                    File(targetDir, "dxcompiler.dll").absolutePath,
                ),
                loadedPaths,
            )
        } finally {
            runCatching { server.shutdown() }
        }
    }

    private suspend fun assertZipRejected(zipBytes: ByteArray, label: String) {
        val appConfigDir = tempFolder.newFolder()
        val targetDir = File(appConfigDir, "native/windows-x64")
        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)
        val tls = createLocalhostTls()
        val server = MockWebServer()
        server.useHttps(tls.sslContext.socketFactory, false)

        try {
            server.start()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(zipBytes)))

            val downloader = WindowsDxcDownloader(
                appConfigDir = appConfigDir,
                windowsDxcPreloader = preloader,
                downloadUrl = "https://localhost:${server.port}/bad.zip",
                expectedSha256 = sha256Hex(zipBytes),
                allowedHosts = setOf("localhost"),
                httpClient = createTrustedClient(tls),
            )

            val result = downloader.downloadAndInstall()
            assertTrue("Expected failure for $label", result.isFailure)
            assertTrue(loadedPaths.isEmpty())
            assertEquals(
                "Expected no files left in targetDir for $label",
                emptyList<String>(),
                targetDir.listFiles()?.map { it.name }.orEmpty(),
            )
        } finally {
            runCatching { server.shutdown() }
        }
    }

    private fun createWindowsPreloader(
        appConfigDir: File,
        loadedPaths: MutableList<String>,
    ): WindowsDxcPreloader = WindowsDxcPreloader(
        appConfigDir = appConfigDir,
        workingDir = tempFolder.newFolder(),
        osNameProvider = { "Windows 11" },
        osArchProvider = { "amd64" },
        envProvider = { null },
        sysPropProvider = { null },
        dllLoader = loadedPaths::add,
    )

    private fun createValidDxcZipBytes(payloadSize: Int = 16): ByteArray = createZipBytes(
        mapOf(
            "bin/x64/dxil.dll" to ByteArray(payloadSize) { 0x11 },
            "bin/x64/dxcompiler.dll" to ByteArray(payloadSize) { 0x22 },
            "LICENSE-MS.txt" to "Microsoft License".toByteArray(),
            "LICENSE-LLVM.txt" to "LLVM License".toByteArray(),
        ),
    )

    private fun createZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createZipBytesWithDirectory(dirEntry: String, files: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry(dirEntry))
            zip.closeEntry()
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun createTrustedClient(tls: TlsMaterial): OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(tls.sslContext.socketFactory, tls.trustManager)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private data class TlsMaterial(
        val sslContext: SSLContext,
        val trustManager: X509TrustManager,
    )

    private fun createLocalhostTls(): TlsMaterial {
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(2048, SecureRandom())
        val keyPair = keyPairGen.generateKeyPair()

        val sigAlgId = derSequence(
            byteArrayOf(
                0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
                0x05, 0x00,
            ),
        )
        val commonNameAttr = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) +
                derTag(0x0C, "localhost".toByteArray(Charsets.US_ASCII)),
        )
        val name = derSequence(derTag(0x31, commonNameAttr))
        val validity = derSequence(
            derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)) +
                derTag(0x17, "490101000000Z".toByteArray(Charsets.US_ASCII)),
        )
        val sanGeneralNames = derSequence(
            derTag(0x82, "localhost".toByteArray(Charsets.US_ASCII)) +
                derTag(0x87, byteArrayOf(127, 0, 0, 1)),
        )
        val sanExtension = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11) + derTag(0x04, sanGeneralNames),
        )
        val extensions = derTag(0xA3, derSequence(sanExtension))
        val tbsCertificate = derSequence(
            byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) +
                byteArrayOf(0x02, 0x01, 0x01) +
                sigAlgId +
                name +
                validity +
                name +
                keyPair.public.encoded +
                extensions,
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(tbsCertificate)
        }.sign()
        val certDer = derSequence(tbsCertificate + sigAlgId + derTag(0x03, byteArrayOf(0x00) + signature))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val password = charArrayOf()
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", keyPair.private, password, arrayOf(cert))
            setCertificateEntry("ca", cert)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf(trustManager), SecureRandom())
        }
        return TlsMaterial(sslContext = sslContext, trustManager = trustManager)
    }

    private fun derSequence(content: ByteArray): ByteArray = derTag(0x30, content)

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
