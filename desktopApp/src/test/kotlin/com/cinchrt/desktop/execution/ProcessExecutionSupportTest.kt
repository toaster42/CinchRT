package com.cinchrt.desktop.execution

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object OrphanStreamProcessHarness {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.getOrNull(0)) {
            "grandchild" -> {
                Thread.sleep(30_000L)
            }
            "parent" -> {
                val gcPidFile = File(args[1])
                val cpArg = args.getOrNull(2)?.let { "@$it" }
                val isWindows = System.getProperty("os.name").lowercase().contains("win")
                val javaExe = File(
                    System.getProperty("java.home"),
                    if (isWindows) "bin/java.exe" else "bin/java",
                ).absolutePath
                val cmd = buildList {
                    add(javaExe)
                    if (cpArg != null) {
                        add(cpArg)
                    } else {
                        add("-cp")
                        add(System.getProperty("java.class.path"))
                    }
                    add(OrphanStreamProcessHarness::class.java.name)
                    add("grandchild")
                }
                val grandchild = ProcessBuilder(cmd).inheritIO().start()
                gcPidFile.writeText("${grandchild.pid()}")
                println("parent-stdout")
                System.err.println("parent-stderr")
                System.out.flush()
                System.err.flush()
            }
        }
    }
}

class ProcessExecutionSupportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun blockingCloseableStream(
        closedFlag: AtomicBoolean,
        readingLatch: CountDownLatch,
    ): InputStream = object : InputStream() {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val closedCondition = lock.newCondition()

        override fun read(): Int {
            val buf = ByteArray(1)
            val n = read(buf, 0, 1)
            return if (n == -1) -1 else buf[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            readingLatch.countDown()
            lock.lock()
            try {
                while (!closedFlag.get()) {
                    try {
                        closedCondition.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        throw IOException("Interrupted")
                    }
                }
            } finally {
                lock.unlock()
            }
            throw IOException("Stream closed")
        }

        override fun close() {
            lock.lock()
            try {
                closedFlag.set(true)
                closedCondition.signalAll()
            } finally {
                lock.unlock()
            }
        }
    }

    @Test
    fun `collectOutputsAfterExit closes blocked streams and unblocks coroutineScope on drain timeout`() = runBlocking {
        val stdoutClosed = AtomicBoolean(false)
        val stderrClosed = AtomicBoolean(false)
        val stdoutReading = CountDownLatch(1)
        val stderrReading = CountDownLatch(1)

        val stdoutStream = blockingCloseableStream(stdoutClosed, stdoutReading)
        val stderrStream = blockingCloseableStream(stderrClosed, stderrReading)

        val job = async(Dispatchers.IO) {
            coroutineScope {
                val stdoutDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(stdoutStream, 4096)
                }
                val stderrDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(stderrStream, 4096)
                }
                assertTrue(stdoutReading.await(2, TimeUnit.SECONDS))
                assertTrue(stderrReading.await(2, TimeUnit.SECONDS))

                ProcessExecutionSupport.collectOutputsAfterExit(
                    stdoutDeferred = stdoutDeferred,
                    stderrDeferred = stderrDeferred,
                )
            }
        }
        val (stdoutResult, stderrResult) = try {
            withTimeout(3_000L) {
                job.await()
            }
        } finally {
            job.cancel()
            runCatching { stdoutStream.close() }
            runCatching { stderrStream.close() }
        }

        assertEquals("", stdoutResult.text)
        assertFalse(stdoutResult.truncated)
        assertEquals(0, stdoutResult.originalLength)
        assertEquals("", stderrResult.text)
        assertFalse(stderrResult.truncated)
        assertEquals(0, stderrResult.originalLength)

        // Allow async close dispatch a brief moment to complete
        val deadline = System.currentTimeMillis() + 1_000L
        while ((!stdoutClosed.get() || !stderrClosed.get()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue("stdout stream should be closed after drain timeout", stdoutClosed.get())
        assertTrue("stderr stream should be closed after drain timeout", stderrClosed.get())
    }

    @Test
    fun `coroutineScope does not hang when normal process exit leaves grandchild holding stdout and stderr open`() = runBlocking {
        val workDir = tempFolder.newFolder("orphan-test")
        val gcPidFile = File(workDir, "grandchild.pid")
        val cpArgFile = File(workDir, "cp.arg").apply {
            val cp = System.getProperty("java.class.path")
                .split(File.pathSeparatorChar)
                .filter { it.isNotBlank() }
                .joinToString(File.pathSeparator) { File(it).absolutePath }
                .replace("\\", "\\\\")
            writeText("-cp\n\"$cp\"\n")
        }
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val javaExe = File(
            System.getProperty("java.home"),
            if (isWindows) "bin/java.exe" else "bin/java",
        ).absolutePath

        val process = ProcessBuilder(
            javaExe,
            "@${cpArgFile.absolutePath}",
            OrphanStreamProcessHarness::class.java.name,
            "parent",
            gcPidFile.absolutePath,
            cpArgFile.absolutePath,
        ).directory(workDir).start()

        val job = async(Dispatchers.IO) {
            coroutineScope {
                val stdoutDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(process.inputStream, 4096)
                }
                val stderrDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(process.errorStream, 4096)
                }

                val code = ProcessExecutionSupport.awaitProcessWithTimeout(
                    process = process,
                    timeoutMs = 10_000L,
                    ioDispatcher = Dispatchers.IO,
                )

                val collected = ProcessExecutionSupport.collectOutputsAfterExit(
                    stdoutDeferred = stdoutDeferred,
                    stderrDeferred = stderrDeferred,
                )
                code to collected
            }
        }

        try {
            val (exitCode, outputs) = withTimeout(4_000L) {
                job.await()
            }

            assertEquals("expected exitCode 0, stderr=${outputs.second.text}", 0, exitCode)
            assertEquals("", outputs.first.text)
            assertEquals("", outputs.second.text)
        } finally {
            job.cancel()
            if (gcPidFile.exists()) {
                val gcPid = gcPidFile.readText().trim().toLongOrNull()
                if (gcPid != null) {
                    ProcessHandle.of(gcPid).ifPresent { handle ->
                        handle.destroyForcibly()
                        runCatching { handle.onExit().get(5, TimeUnit.SECONDS) }
                    }
                }
            }
            ProcessExecutionSupport.destroyProcessTree(process)
        }
    }

    @Test
    fun `readBoundedStream and collectOutputsAfterExit capture normal bounded output`() = runBlocking {
        val stdout = ByteArrayInputStream("hello stdout\n".toByteArray(Charsets.UTF_8))
        val stderr = ByteArrayInputStream("0123456789ABCDEF".toByteArray(Charsets.UTF_8))

        val (outResult, errResult) = coroutineScope {
            val outDeferred = async(Dispatchers.IO) {
                ProcessExecutionSupport.readBoundedStream(stdout, 1024)
            }
            val errDeferred = async(Dispatchers.IO) {
                ProcessExecutionSupport.readBoundedStream(stderr, 8)
            }
            ProcessExecutionSupport.collectOutputsAfterExit(outDeferred, errDeferred)
        }

        assertEquals("hello stdout\n", outResult.text)
        assertFalse(outResult.truncated)
        assertEquals("01234567", errResult.text)
        assertTrue(errResult.truncated)
        assertEquals(16, errResult.originalLength)
    }

    @Test
    fun `collectOutputsAfterExit invokes timeout hooks and preserves completed sibling stream`() = runBlocking {
        val stdout = ByteArrayInputStream("completed-out".toByteArray(Charsets.UTF_8))
        val stderrClosed = AtomicBoolean(false)
        val stderrHookInvoked = AtomicBoolean(false)
        val stdoutHookInvoked = AtomicBoolean(false)
        val stderrReading = CountDownLatch(1)

        val stderr = blockingCloseableStream(stderrClosed, stderrReading)

        val job = async(Dispatchers.IO) {
            coroutineScope {
                val outDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(stdout, 1024)
                }
                val errDeferred = async(Dispatchers.IO) {
                    ProcessExecutionSupport.readBoundedStream(stderr, 1024)
                }
                assertTrue(stderrReading.await(2, TimeUnit.SECONDS))

                ProcessExecutionSupport.collectOutputsAfterExit(
                    stdoutDeferred = outDeferred,
                    stderrDeferred = errDeferred,
                    onStdoutTimeout = { stdoutHookInvoked.set(true) },
                    onStderrTimeout = { stderrHookInvoked.set(true) },
                )
            }
        }

        val (outResult, errResult) = try {
            withTimeout(3_000L) { job.await() }
        } finally {
            job.cancel()
            runCatching { stderr.close() }
        }

        assertEquals("completed-out", outResult.text)
        assertFalse(stdoutHookInvoked.get())
        assertTrue(stderrHookInvoked.get())
        assertEquals("", errResult.text)
    }
}
