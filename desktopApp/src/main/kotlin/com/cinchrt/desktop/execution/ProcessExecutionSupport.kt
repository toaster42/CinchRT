package com.cinchrt.desktop.execution

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class BoundedStreamResult(
    val text: String,
    val truncated: Boolean,
    val originalLength: Int,
)

internal object ProcessExecutionSupport {
    const val DEFAULT_MAX_OUTPUT_BYTES: Int = 128 * 1024
    private const val STREAM_BUFFER_BYTES = 8 * 1024
    private const val POST_EXIT_DRAIN_WAIT_MS = 500L

    private val streamIoExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "cinchrt-process-stream-io").apply {
            isDaemon = true
        }
    }

    val DEFAULT_ENV_ALLOWLIST: Set<String> = setOf(
        "PATH",
        "PATHEXT",
        "SYSTEMROOT",
        "SYSTEMDRIVE",
        "COMSPEC",
        "WINDIR",
        "TEMP",
        "TMP",
        "TMPDIR",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "HOME",
        "USER",
        "LOGNAME",
        "SHELL",
        "TERM",
        "LANG",
        "LC_ALL",
        "LC_CTYPE",
        "OS",
        "PROCESSOR_ARCHITECTURE",
        "NUMBER_OF_PROCESSORS",
        "JAVA_HOME",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
        "COMMONPROGRAMFILES",
        "PROGRAMDATA",
    )

    fun hasControlOrNul(value: String): Boolean =
        value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }

    fun populateSanitizedEnvironment(
        targetEnv: MutableMap<String, String>,
        inheritedEnv: Map<String, String>,
        allowlist: Set<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ) {
        val upperAllowlist = allowlist.map { it.uppercase(Locale.ROOT) }.toHashSet()
        targetEnv.clear()
        for ((key, value) in inheritedEnv) {
            if (key.uppercase(Locale.ROOT) in upperAllowlist) {
                targetEnv[key] = value
            }
        }
        for ((key, value) in extraEnv) {
            require('\u0000' !in key && '\u0000' !in value) {
                "Environment variable contains NUL byte"
            }
            targetEnv[key] = value
        }
    }

    fun resolveExistingWorkingDir(
        workingDir: String,
        allowedRoot: File?,
    ): Result<File> = runCatching {
        require(workingDir.isNotBlank()) { "Working directory must not be blank" }
        require('\u0000' !in workingDir) { "Working directory contains NUL byte" }

        val dir = File(workingDir)
        require(dir.exists() && dir.isDirectory) {
            "Working directory does not exist or is not a directory: $workingDir"
        }

        val canonicalDir = dir.toPath().toRealPath()
        if (allowedRoot != null) {
            require(allowedRoot.exists() && allowedRoot.isDirectory) {
                "Allowed workspace root does not exist: ${allowedRoot.absolutePath}"
            }
            val canonicalRoot = allowedRoot.toPath().toRealPath()
            require(canonicalDir.startsWith(canonicalRoot)) {
                "Working directory escapes allowed workspace root"
            }
        }
        canonicalDir.toFile()
    }

    fun verifyTargetDirInsideAllowedRoot(
        targetPath: Path,
        allowedRoot: File,
    ) {
        val normalizedTarget = targetPath.toAbsolutePath().normalize()
        val canonicalRoot = allowedRoot.toPath().toRealPath()

        var probe: Path? = normalizedTarget
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.parent
        }
        require(probe != null) { "Target directory has no existing ancestor" }
        require(!Files.isSymbolicLink(probe)) {
            "Target directory ancestor is a symbolic link"
        }
        val canonicalProbe = probe.toRealPath()
        require(canonicalProbe.startsWith(canonicalRoot)) {
            "Target directory ancestor escapes allowed workspace root"
        }
        val relativeTail = probe.relativize(normalizedTarget)
        val resolvedTarget = if (relativeTail.toString().isEmpty()) {
            canonicalProbe
        } else {
            canonicalProbe.resolve(relativeTail).normalize()
        }
        require(resolvedTarget.startsWith(canonicalRoot)) {
            "Target directory escapes allowed workspace root"
        }
        if (Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(normalizedTarget)) {
                "Target directory must not be a symbolic link"
            }
            require(Files.isDirectory(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
                "Target path exists and is not a directory"
            }
        }
    }

    fun destroyProcessTree(process: Process) {
        val descendants = runCatching {
            process.descendants().toList()
        }.getOrDefault(emptyList())

        for (descendant in descendants) {
            runCatching { descendant.destroyForcibly() }
        }
        runCatching { process.destroyForcibly() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    suspend fun awaitProcessWithTimeout(
        process: Process,
        timeoutMs: Long,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Int? {
        val exitFuture: CompletableFuture<Process> = process.onExit()
            .orTimeout(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)

        return try {
            val completedProcess = suspendCancellableCoroutine<Process> { cont ->
                cont.invokeOnCancellation {
                    exitFuture.cancel(false)
                    destroyProcessTree(process)
                }
                exitFuture.whenComplete { proc, throwable ->
                    if (throwable == null && proc != null) {
                        if (cont.isActive) {
                            cont.resume(proc)
                        }
                    } else if (cont.isActive) {
                        cont.resumeWithException(throwable ?: IllegalStateException("Process exit failed"))
                    }
                }
            }
            completedProcess.exitValue()
        } catch (cancelled: CancellationException) {
            destroyProcessTree(process)
            throw cancelled
        } catch (error: Throwable) {
            val rootCause = generateSequence(error) { it.cause }
                .firstOrNull { it is TimeoutException }
            if (rootCause != null) {
                destroyProcessTree(process)
                withContext(ioDispatcher) {
                    runCatching { process.waitFor(POST_EXIT_DRAIN_WAIT_MS, TimeUnit.MILLISECONDS) }
                }
                null
            } else {
                throw error
            }
        }
    }

    suspend fun collectOutputsAfterExit(
        stdoutDeferred: kotlinx.coroutines.Deferred<BoundedStreamResult>,
        stderrDeferred: kotlinx.coroutines.Deferred<BoundedStreamResult>,
        onStdoutTimeout: () -> Unit = {},
        onStderrTimeout: () -> Unit = {},
    ): Pair<BoundedStreamResult, BoundedStreamResult> = coroutineScope {
        val stdoutAsync = async {
            awaitBoundedStreamOrCancel(stdoutDeferred, onStdoutTimeout)
        }
        val stderrAsync = async {
            awaitBoundedStreamOrCancel(stderrDeferred, onStderrTimeout)
        }
        stdoutAsync.await() to stderrAsync.await()
    }

    private suspend fun awaitBoundedStreamOrCancel(
        deferred: kotlinx.coroutines.Deferred<BoundedStreamResult>,
        onTimeout: () -> Unit,
    ): BoundedStreamResult =
        withTimeoutOrNull(POST_EXIT_DRAIN_WAIT_MS) {
            deferred.await()
        } ?: run {
            runCatching { onTimeout() }
            deferred.cancel()
            BoundedStreamResult("", false, 0)
        }

    suspend fun readBoundedStream(
        input: InputStream,
        maxBytes: Int,
    ): BoundedStreamResult = suspendCancellableCoroutine { cont ->
        val threadGuard = Any()
        val cancelled = AtomicBoolean(false)
        val closeTriggered = AtomicBoolean(false)
        var readerThread: Thread? = null
        val futureRef = AtomicReference<Future<*>?>()

        fun closeInputAsync() {
            if (closeTriggered.compareAndSet(false, true)) {
                runCatching {
                    streamIoExecutor.execute {
                        runCatching { input.close() }
                    }
                }.onFailure {
                    runCatching { input.close() }
                }
            }
        }

        cont.invokeOnCancellation {
            synchronized(threadGuard) {
                cancelled.set(true)
                readerThread?.interrupt()
            }
            futureRef.get()?.cancel(false)
            closeInputAsync()
        }

        if (!cont.isActive) {
            cancelled.set(true)
            closeInputAsync()
            return@suspendCancellableCoroutine
        }

        val future = streamIoExecutor.submit {
            val currentThread = Thread.currentThread()
            synchronized(threadGuard) {
                if (cancelled.get() || !cont.isActive) {
                    closeInputAsync()
                    return@submit
                }
                readerThread = currentThread
            }
            try {
                val result = readBoundedStreamBlocking(input, maxBytes, cancelled)
                if (!cancelled.get() && cont.isActive) {
                    cont.resume(result)
                }
            } catch (error: Throwable) {
                if (!cancelled.get() && cont.isActive) {
                    cont.resumeWithException(error)
                }
            } finally {
                synchronized(threadGuard) {
                    readerThread = null
                    Thread.interrupted()
                }
            }
        }
        futureRef.set(future)
        if (cancelled.get() || !cont.isActive) {
            future.cancel(false)
            closeInputAsync()
        }
    }

    private fun readBoundedStreamBlocking(
        input: InputStream,
        maxBytes: Int,
        cancelled: AtomicBoolean,
    ): BoundedStreamResult {
        val captured = ByteArrayOutputStream(minOf(maxBytes, 16_384))
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var totalBytes = 0L
        var capturedBytes = 0

        input.use { stream ->
            while (!cancelled.get()) {
                val read = try {
                    stream.read(buffer)
                } catch (_: Throwable) {
                    break
                }
                if (read == -1) break
                if (read > 0) {
                    totalBytes += read
                    val remaining = maxBytes - capturedBytes
                    if (remaining > 0) {
                        val toWrite = minOf(read, remaining)
                        captured.write(buffer, 0, toWrite)
                        capturedBytes += toWrite
                    }
                }
            }
        }

        val rawBytes = captured.toByteArray()
        val decoded = decodeUtf8Safe(rawBytes)
        val truncated = totalBytes > maxBytes.toLong()
        val originalLength = if (!truncated) {
            decoded.length
        } else {
            maxOf(decoded.length + 1, totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }

        return BoundedStreamResult(
            text = decoded,
            truncated = truncated,
            originalLength = originalLength,
        )
    }

    private fun decodeUtf8Safe(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }
}
