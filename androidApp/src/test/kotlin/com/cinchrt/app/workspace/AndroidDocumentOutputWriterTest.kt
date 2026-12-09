package com.cinchrt.app.workspace

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidDocumentOutputWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var writer: AndroidDocumentOutputWriter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        writer = AndroidDocumentOutputWriter(context)
    }

    @Test
    fun `writeBytes persists payload to destination file URI`() = runTest {
        val outFile = File(tempFolder.root, "benchmark-report.json")
        val payload = """{"status":"PASSED"}""".toByteArray(Charsets.UTF_8)

        val result = writer.writeBytes(Uri.fromFile(outFile).toString(), payload)

        assertTrue(result.isSuccess)
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun `writeBytes fails cleanly on blank ref or unwritable target`() = runTest {
        val blankResult = writer.writeBytes("   ", byteArrayOf(1, 2, 3))
        assertTrue(blankResult.isFailure)

        val missingParentFile = File(tempFolder.root, "does-not-exist/nested/out.json")
        val badTargetResult = writer.writeBytes(Uri.fromFile(missingParentFile).toString(), byteArrayOf(1))
        assertTrue(badTargetResult.isFailure)
    }
}
