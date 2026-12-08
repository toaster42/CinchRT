package com.cinchrt.app.workspace

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.shared.workspace.WorkspaceBacking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidWorkspaceFolderBridgeTest {

    private lateinit var context: Context
    private lateinit var bridge: AndroidWorkspaceFolderBridge

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        bridge = AndroidWorkspaceFolderBridge(
            context = context,
            clockMillis = { 1_700_000_123_000L },
            idGenerator = { "saf-fixed-id" },
        )
    }

    @Test
    fun `resolveFolderDisplayName parses SAF tree URI segments and falls back cleanly`() {
        assertEquals(
            "CinchRT",
            bridge.resolveFolderDisplayName(
                "content://com.android.externalstorage.documents/tree/primary%3AProjects%2FCinchRT",
            ),
        )
        assertEquals("Local Folder", bridge.resolveFolderDisplayName("   "))
    }

    @Test
    fun `createFolderRecord builds SAF_TREE record with override or URI segment name`() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AMyApp"
        bridge.persistFolderPermission(uri)

        val inferred = bridge.createFolderRecord(uri)
        assertEquals("saf-fixed-id", inferred.id)
        assertEquals("MyApp", inferred.displayName)
        assertEquals(WorkspaceBacking.SAF_TREE, inferred.backing)
        assertEquals(uri, inferred.safTreeUri)

        val overridden = bridge.createFolderRecord(uri, displayName = "  Custom Name  ")
        assertEquals("Custom Name", overridden.displayName)
    }

    @Test
    fun `createFolderRecord rejects blank folderRef`() {
        val thrown = runCatching { bridge.createFolderRecord("   ") }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
    }
}
