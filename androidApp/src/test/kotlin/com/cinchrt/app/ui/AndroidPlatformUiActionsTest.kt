package com.cinchrt.app.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPlatformUiActionsTest {

    private lateinit var app: Application
    private lateinit var actions: AndroidPlatformUiActions

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        actions = AndroidPlatformUiActions(app)
    }

    @Test
    fun `exposes Android capabilities clipboard copy and SAF saved message`() {
        assertTrue(actions.supportsTermuxSetup)
        assertTrue(actions.supportsBenchmarkShare)
        assertEquals("Saved JSON report (run-42) via SAF.", actions.benchmarkSavedMessage("run-42"))

        actions.copyToClipboard("Label", "copied-secret-free-text")
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        assertEquals(
            "copied-secret-free-text",
            clipboard?.primaryClip?.getItemAt(0)?.text?.toString(),
        )
    }

    @Test
    fun `openExternalUrl validates http-https schemes and launches VIEW intent`() {
        assertFalse(actions.openExternalUrl(""))
        assertFalse(actions.openExternalUrl("javascript:alert(1)"))
        assertFalse(actions.openExternalUrl("file:///etc/passwd"))

        assertTrue(actions.openExternalUrl("https://huggingface.co/settings/tokens"))
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("https://huggingface.co/settings/tokens", started.dataString)
    }

    @Test
    fun `shareFile wraps resolved content Uri in ACTION_SEND chooser and fails safely on unconfigured paths`() {
        val outsideFile = File(app.filesDir, "outside.json").apply { writeText("{}") }
        val outsideResult = actions.shareFile(
            filePath = outsideFile.absolutePath,
            mimeType = "application/json",
            subject = "Subject",
            chooserTitle = "Share Benchmark JSON",
        )
        assertTrue(outsideResult.isFailure)

        val exportsDir = File(app.cacheDir, "exports").apply { mkdirs() }
        val exportFile = File(exportsDir, "bench.json").apply {
            writeText("""{"runId":"r1"}""")
        }
        val expectedUri = Uri.parse("content://com.cinchrt.app.fileprovider/exports/bench.json")
        val actionsWithUri = AndroidPlatformUiActions(app) { file ->
            assertEquals(exportFile.absolutePath, file.absolutePath)
            expectedUri
        }

        val result = actionsWithUri.shareFile(
            filePath = exportFile.absolutePath,
            mimeType = "application/json",
            subject = "Subject",
            chooserTitle = "Share Benchmark JSON",
        )
        assertTrue(result.exceptionOrNull()?.stackTraceToString() ?: "no error", result.isSuccess)
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        val innerIntent = IntentCompat.getParcelableExtra(started, Intent.EXTRA_INTENT, Intent::class.java)
        assertNotNull(innerIntent)
        assertEquals(Intent.ACTION_SEND, innerIntent?.action)
        assertEquals("application/json", innerIntent?.type)
        assertEquals("Subject", innerIntent?.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals(
            expectedUri,
            IntentCompat.getParcelableExtra(innerIntent!!, Intent.EXTRA_STREAM, Uri::class.java),
        )
    }
}
