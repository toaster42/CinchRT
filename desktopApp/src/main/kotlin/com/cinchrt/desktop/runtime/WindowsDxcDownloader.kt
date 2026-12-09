package com.cinchrt.desktop.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.coroutines.resumeWithException

/**
 * Progress phases emitted by [WindowsDxcDownloader] during archive retrieval and installation.
 */
sealed interface DxcDownloadProgress {
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long?) : DxcDownloadProgress
    data object Verifying : DxcDownloadProgress
    data object Extracting : DxcDownloadProgress
}

/**
 * Downloads, SHA-256 verifies, extracts, atomically stages, and preloads the pinned official
 * Microsoft DirectX Shader Compiler (`dxil.dll` + `dxcompiler.dll`) archive on Windows x64.
 */
class WindowsDxcDownloader(
    private val appConfigDir: File,
    private val windowsDxcPreloader: WindowsDxcPreloader,
    private val downloadUrl: String = PINNED_DXC_URL,
    private val expectedSha256: String = PINNED_DXC_SHA256,
    private val allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS,
    private val maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    private val maxExtractedEntryBytes: Long = DEFAULT_MAX_EXTRACTED_ENTRY_BYTES,
    private val targetDir: File = File(appConfigDir, DEFAULT_TARGET_SUBDIR),
    httpClient: OkHttpClient = defaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val client: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val normalizedAllowedHosts: Set<String> = allowedHosts
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

    private val normalizedExpectedSha256: String = expectedSha256.trim().lowercase(Locale.ROOT)

    /**
     * Downloads the pinned DXC archive, verifies its SHA-256 digest, extracts only the allowlisted
     * binaries and license notices into [targetDir], and activates [windowsDxcPreloader].
     */
    suspend fun downloadAndInstall(
        onProgress: (DxcDownloadProgress) -> Unit = {},
    ): Result<File> {
        if (maxDownloadBytes <= 0L) {
            return Result.failure(IllegalArgumentException("maxDownloadBytes must be positive"))
        }
        if (maxExtractedEntryBytes <= 0L) {
            return Result.failure(IllegalArgumentException("maxExtractedEntryBytes must be positive"))
        }
        if (!SHA256_HEX_REGEX.matches(normalizedExpectedSha256)) {
            return Result.failure(IllegalArgumentException("expectedSha256 must be a 64-character hex string"))
        }

        var currentHttpUrl = validateHopUrl(downloadUrl).getOrElse { error ->
            return Result.failure(error)
        }

        val tmpZipFile = File(targetDir, "$TEMP_ARCHIVE_FILE_PREFIX${UUID.randomUUID()}$TEMP_ARCHIVE_FILE_SUFFIX")
        var stagingDir: File? = null

        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var redirectsFollowed = 0

            while (true) {
                currentCoroutineContext().ensureActive()
                val request = Request.Builder()
                    .url(currentHttpUrl)
                    .header("Accept", "application/zip, application/octet-stream")
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()

                val call = client.newCall(request)
                val response = try {
                    awaitCallResponse(call)
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    throw e
                }

                if (response.code in REDIRECT_STATUS_CODES) {
                    val rawLocation = response.header("Location")
                    runCatching { response.close() }
                    if (rawLocation == null || rawLocation.isBlank()) {
                        throw IOException("Redirect response (${response.code}) missing Location header")
                    }
                    redirectsFollowed += 1
                    if (redirectsFollowed > MAX_REDIRECTS) {
                        throw IOException("Exceeded maximum redirects ($MAX_REDIRECTS)")
                    }
                    currentHttpUrl = resolveAndValidateRedirectUrl(currentHttpUrl, rawLocation).getOrThrow()
                    continue
                }

                streamVerifiedHttpBody(
                    call = call,
                    response = response,
                    tmpZipFile = tmpZipFile,
                    digest = digest,
                    onProgress = onProgress,
                )
                break
            }

            currentCoroutineContext().ensureActive()
            onProgress(DxcDownloadProgress.Verifying)
            val actualSha256 = digest.digest().toLowerHex()
            if (actualSha256 != normalizedExpectedSha256) {
                throw SecurityException(
                    "DXC archive SHA-256 mismatch (expected $normalizedExpectedSha256, got $actualSha256)",
                )
            }

            currentCoroutineContext().ensureActive()
            onProgress(DxcDownloadProgress.Extracting)
            val createdStagingDir = File(targetDir, "$STAGING_DIR_PREFIX${UUID.randomUUID()}")
            stagingDir = createdStagingDir

            val callerJob = currentCoroutineContext()[Job]
            withContext(ioDispatcher) {
                extractAllowlistedEntries(
                    zipFile = tmpZipFile,
                    stagingDir = createdStagingDir,
                    callerJob = callerJob,
                )
                if (callerJob != null && !callerJob.isActive) {
                    throw CancellationException("DXC installation cancelled")
                }
                moveStagedFilesAtomically(
                    stagingDir = createdStagingDir,
                    destinationDir = targetDir,
                )
            }

            currentCoroutineContext().ensureActive()
            val preloadResult = withContext(ioDispatcher) {
                windowsDxcPreloader.preloadIfNeeded()
            }
            when (preloadResult) {
                is DxcPreloadResult.Loaded -> Result.success(targetDir)
                is DxcPreloadResult.Failed -> Result.failure(
                    IllegalStateException(preloadResult.error, preloadResult.cause),
                )
                DxcPreloadResult.NotFound -> Result.failure(
                    IllegalStateException(
                        "DXC binaries were extracted to ${targetDir.absolutePath} but could not be found by WindowsDxcPreloader",
                    ),
                )
                DxcPreloadResult.SkippedNonWindows -> Result.failure(
                    IllegalStateException("Windows DXC preload skipped on unsupported platform"),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        } finally {
            runCatching {
                if (tmpZipFile.exists()) {
                    tmpZipFile.delete()
                }
            }
            runCatching {
                stagingDir?.let { dir ->
                    if (dir.exists()) {
                        dir.deleteRecursively()
                    }
                }
            }
        }
    }

    private suspend fun streamVerifiedHttpBody(
        call: Call,
        response: Response,
        tmpZipFile: File,
        digest: MessageDigest,
        onProgress: (DxcDownloadProgress) -> Unit,
    ) {
        val callerJob = currentCoroutineContext()[Job]
        val completed = AtomicBoolean(false)
        try {
            coroutineScope {
                val cancelWatcher = launch(
                    context = Dispatchers.Unconfined,
                    start = CoroutineStart.UNDISPATCHED,
                ) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        cont.invokeOnCancellation {
                            if (!completed.get()) {
                                call.cancel()
                            }
                        }
                    }
                }
                try {
                    withContext(ioDispatcher) {
                        response.use { res ->
                            if (!res.isSuccessful) {
                                throw IOException("HTTP ${res.code} downloading DXC archive")
                            }
                            val body = res.body
                                ?: throw IOException("Empty response body downloading DXC archive")

                            val totalBytes = resolveAndCheckContentLength(res, body)
                            if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.isDirectory) {
                                throw IOException("Failed to create DXC target directory: ${targetDir.absolutePath}")
                            }

                            onProgress(DxcDownloadProgress.Downloading(bytesDownloaded = 0L, totalBytes = totalBytes))
                            var bytesReadTotal = 0L
                            val buffer = ByteArray(STREAM_BUFFER_BYTES)

                            body.byteStream().use { input ->
                                FileOutputStream(tmpZipFile, false).use { output ->
                                    while (true) {
                                        if (callerJob != null && !callerJob.isActive) {
                                            throw CancellationException("DXC download cancelled")
                                        }
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        val nextTotal = bytesReadTotal + read
                                        if (nextTotal > maxDownloadBytes) {
                                            throw IOException(
                                                "DXC archive download exceeded maximum allowed size ($maxDownloadBytes bytes)",
                                            )
                                        }
                                        output.write(buffer, 0, read)
                                        digest.update(buffer, 0, read)
                                        bytesReadTotal = nextTotal
                                        onProgress(
                                            DxcDownloadProgress.Downloading(
                                                bytesDownloaded = bytesReadTotal,
                                                totalBytes = totalBytes,
                                            ),
                                        )
                                    }
                                    output.fd.sync()
                                }
                            }

                            if (bytesReadTotal == 0L) {
                                throw IOException("Downloaded DXC archive is empty")
                            }
                        }
                    }
                } finally {
                    completed.set(true)
                    cancelWatcher.cancel()
                }
            }
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            if (!completed.get()) {
                call.cancel()
            }
            runCatching { response.close() }
        }
        currentCoroutineContext().ensureActive()
    }

    private fun resolveAndCheckContentLength(response: Response, body: ResponseBody): Long? {
        val rawHeader = response.header("Content-Length")?.trim()
        val headerLength = rawHeader?.toLongOrNull()
        if (rawHeader != null && (headerLength == null || headerLength < 0L)) {
            throw IOException("Invalid Content-Length header: $rawHeader")
        }
        val bodyLength = body.contentLength()
        val expectedBytes = when {
            bodyLength > 0L -> bodyLength
            headerLength != null && headerLength > 0L -> headerLength
            else -> null
        }
        if (expectedBytes != null && expectedBytes > maxDownloadBytes) {
            throw IOException(
                "DXC archive Content-Length ($expectedBytes bytes) exceeds maximum allowed size ($maxDownloadBytes bytes)",
            )
        }
        return expectedBytes
    }

    private fun extractAllowlistedEntries(
        zipFile: File,
        stagingDir: File,
        callerJob: Job?,
    ) {
        if (!stagingDir.exists() && !stagingDir.mkdirs() && !stagingDir.isDirectory) {
            throw IOException("Failed to create DXC staging directory: ${stagingDir.absolutePath}")
        }
        val canonicalStagingPrefix = stagingDir.canonicalPath + File.separator
        val extractedFiles = HashSet<String>(REQUIRED_FILES.size)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zip ->
            while (true) {
                if (callerJob != null && !callerJob.isActive) {
                    throw CancellationException("DXC extraction cancelled")
                }
                val entry = zip.nextEntry ?: break
                try {
                    val normalizedName = validateZipEntryName(entry.name)
                    if (entry.isDirectory) {
                        continue
                    }

                    val targetName = matchAllowedTargetFileName(normalizedName) ?: continue
                    if (!extractedFiles.add(targetName)) {
                        throw SecurityException("Duplicate DXC archive entry for '$targetName'")
                    }

                    val declaredSize = entry.size
                    if (declaredSize > maxExtractedEntryBytes) {
                        throw IOException(
                            "DXC archive entry '$targetName' exceeds max size ($declaredSize > $maxExtractedEntryBytes bytes)",
                        )
                    }

                    val stagedFile = File(stagingDir, targetName)
                    val canonicalTarget = stagedFile.canonicalPath
                    if (!canonicalTarget.startsWith(canonicalStagingPrefix)) {
                        throw SecurityException("Zip entry escapes staging directory: '${entry.name}'")
                    }

                    var entryBytesWritten = 0L
                    FileOutputStream(stagedFile, false).use { output ->
                        while (true) {
                            if (callerJob != null && !callerJob.isActive) {
                                throw CancellationException("DXC extraction cancelled")
                            }
                            val read = zip.read(buffer)
                            if (read == -1) break
                            val nextWritten = entryBytesWritten + read
                            if (nextWritten > maxExtractedEntryBytes) {
                                throw IOException(
                                    "DXC archive entry '$targetName' exceeded max extracted size ($maxExtractedEntryBytes bytes)",
                                )
                            }
                            output.write(buffer, 0, read)
                            entryBytesWritten = nextWritten
                        }
                    }

                    if (entryBytesWritten <= 0L) {
                        throw IOException("DXC archive entry '$targetName' is empty")
                    }
                } finally {
                    zip.closeEntry()
                }
            }
        }

        val missing = REQUIRED_FILES - extractedFiles
        if (missing.isNotEmpty()) {
            throw IOException("DXC archive missing required files: ${missing.sorted().joinToString()}")
        }
    }

    private fun moveStagedFilesAtomically(
        stagingDir: File,
        destinationDir: File,
    ) {
        if (!destinationDir.exists() && !destinationDir.mkdirs() && !destinationDir.isDirectory) {
            throw IOException("Failed to create DXC target directory: ${destinationDir.absolutePath}")
        }
        for (fileName in REQUIRED_FILES) {
            val sourcePath = File(stagingDir, fileName).toPath()
            val destPath = File(destinationDir, fileName).toPath()
            try {
                Files.move(
                    sourcePath,
                    destPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    sourcePath,
                    destPath,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    internal fun validateHopUrl(rawUrl: String): Result<HttpUrl> {
        if (hasControlChars(rawUrl)) {
            return Result.failure(IllegalArgumentException("DXC URL contains control characters"))
        }
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) {
            return Result.failure(IllegalArgumentException("DXC URL must not be empty or contain whitespace"))
        }
        if (trimmed.contains('\\')) {
            return Result.failure(IllegalArgumentException("DXC URL must not contain backslashes"))
        }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("DXC URL must use HTTPS"))
        }
        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty() || authority.contains('@')) {
            return Result.failure(IllegalArgumentException("DXC URL must not contain userinfo or empty authority"))
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid DXC HTTPS URL"))
        if (!parsed.isHttps || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return Result.failure(IllegalArgumentException("DXC URL must use HTTPS without credentials"))
        }
        val hostLower = parsed.host.lowercase(Locale.ROOT)
        if (hostLower !in normalizedAllowedHosts) {
            return Result.failure(SecurityException("DXC host '${parsed.host}' is not in the allowed host list"))
        }
        return Result.success(parsed)
    }

    internal fun resolveAndValidateRedirectUrl(
        currentHttpUrl: HttpUrl,
        rawLocation: String,
    ): Result<HttpUrl> {
        if (hasControlChars(rawLocation)) {
            return Result.failure(IllegalArgumentException("Redirect Location header contains control characters"))
        }
        val location = rawLocation.trim()
        if (location.isEmpty()) {
            return Result.failure(IllegalArgumentException("Redirect Location header is blank"))
        }
        if (location.startsWith("/\\") || location.startsWith("\\")) {
            return Result.failure(
                IllegalArgumentException("Redirect Location header contains backslash authority confusion"),
            )
        }
        if (location.startsWith("//")) {
            validateHopUrl("${currentHttpUrl.scheme}:$location").getOrElse { error ->
                return Result.failure(error)
            }
        } else if (EXPLICIT_SCHEME_PREFIX_REGEX.containsMatchIn(location)) {
            validateHopUrl(location).getOrElse { error ->
                return Result.failure(error)
            }
        }
        val resolvedNext = currentHttpUrl.resolve(location)
            ?: return Result.failure(IllegalArgumentException("Unresolvable redirect Location header"))
        return validateHopUrl(resolvedNext.toString())
    }

    private suspend fun awaitCallResponse(call: Call): Response {
        currentCoroutineContext().ensureActive()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (!cont.isActive) {
                            runCatching { response.close() }
                            return
                        }
                        cont.resume(response) { _, value, _ ->
                            call.cancel()
                            runCatching { value.close() }
                        }
                    }
                },
            )
        }
    }

    companion object {
        const val PINNED_DXC_URL =
            "https://github.com/microsoft/DirectXShaderCompiler/releases/download/v1.10.2611/dxc_2026_11_26.zip"
        const val PINNED_DXC_SHA256 =
            "c3a3a2ae487b80907671eb2b141749a875fe316f50de228d1bf20eb96374f113"
        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 64L * 1024L * 1024L
        const val DEFAULT_MAX_EXTRACTED_ENTRY_BYTES = 48L * 1024L * 1024L
        const val MAX_REDIRECTS = 8
        const val TEMP_ARCHIVE_FILE_PREFIX = ".dxc-download-"
        const val TEMP_ARCHIVE_FILE_SUFFIX = ".zip.tmp"
        const val STAGING_DIR_PREFIX = ".staging-"
        const val DEFAULT_TARGET_SUBDIR = "native/windows-x64"

        val REQUIRED_FILES: Set<String> = setOf(
            WindowsDxcPreloader.DXIL_DLL,
            WindowsDxcPreloader.DXCOMPILER_DLL,
            "LICENSE-MS.txt",
            "LICENSE-LLVM.txt",
        )

        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val USER_AGENT = "CinchRT-Desktop/1.0"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val EXPLICIT_SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        internal fun validateZipEntryName(rawName: String): String {
            if (rawName.isEmpty()) {
                throw SecurityException("Zip entry name is empty")
            }
            if (hasControlChars(rawName)) {
                throw SecurityException("Zip entry contains control characters or null byte")
            }
            if (rawName.startsWith("/") || rawName.startsWith("\\")) {
                throw SecurityException("Zip entry uses absolute path: '$rawName'")
            }
            if (rawName.contains(':')) {
                throw SecurityException("Zip entry contains colon or drive prefix: '$rawName'")
            }
            val normalized = rawName.replace('\\', '/')
            if (normalized.startsWith("/")) {
                throw SecurityException("Zip entry uses leading slash: '$rawName'")
            }
            val segments = normalized.split('/')
            if (segments.any { it == ".." }) {
                throw SecurityException("Zip entry contains parent traversal segment: '$rawName'")
            }
            return normalized
        }

        internal fun matchAllowedTargetFileName(normalizedEntryName: String): String? {
            val segments = normalizedEntryName.split('/')
            if (segments.any { it.isEmpty() }) return null
            val last = segments.last()
            return when {
                segments.size >= 3 &&
                    segments[segments.size - 3] == "bin" &&
                    segments[segments.size - 2] == "x64" &&
                    last == WindowsDxcPreloader.DXIL_DLL -> WindowsDxcPreloader.DXIL_DLL
                segments.size >= 3 &&
                    segments[segments.size - 3] == "bin" &&
                    segments[segments.size - 2] == "x64" &&
                    last == WindowsDxcPreloader.DXCOMPILER_DLL -> WindowsDxcPreloader.DXCOMPILER_DLL
                last == "LICENSE-MS.txt" -> "LICENSE-MS.txt"
                last == "LICENSE-LLVM.txt" -> "LICENSE-LLVM.txt"
                else -> null
            }
        }

        private fun hasControlChars(value: String): Boolean =
            value.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

        private fun ByteArray.toLowerHex(): String =
            joinToString(separator = "") { byte -> "%02x".format(Locale.ROOT, byte) }
    }
}
