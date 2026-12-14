package com.clonetheapp.ui

import com.clonetheapp.adapters.AndroidKeyBackupManager
import com.clonetheapp.adapters.AndroidOutputStore
import com.clonetheapp.adapters.SafSourceAdapter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Task 1: every activity-result request code is pairwise distinct (reinstall
 * must never route into the key-backup handler), and onActivityResult
 * dispatches only through the pure [requestRoute] mapping.
 */
class ResultRequestCodesTest {

    @Test
    fun `all six result request codes are pairwise distinct`() {
        val codes = listOf(
            MainActivity.installRequestCode,
            AndroidKeyBackupManager.REQUEST_PICK_BACKUP,
            AndroidOutputStore.REQUEST_TREE,
            AndroidOutputStore.REQUEST_EXPORT,
            SafSourceAdapter.REQUEST_PICK_APK,
            MainActivity.reinstallRequestCode,
        )
        assertEquals("six codes expected", 6, codes.toSet().size)
        assertEquals(4001, MainActivity.installRequestCode)
        assertEquals(4002, AndroidKeyBackupManager.REQUEST_PICK_BACKUP)
        assertEquals(4003, AndroidOutputStore.REQUEST_TREE)
        assertEquals(4004, AndroidOutputStore.REQUEST_EXPORT)
        assertEquals(4005, SafSourceAdapter.REQUEST_PICK_APK)
        assertEquals(4006, MainActivity.reinstallRequestCode)
    }

    @Test
    fun `reinstall code collides with neither key backup nor output tree`() {
        assertNotEquals(
            AndroidKeyBackupManager.REQUEST_PICK_BACKUP,
            MainActivity.reinstallRequestCode,
        )
        assertNotEquals(AndroidOutputStore.REQUEST_TREE, MainActivity.reinstallRequestCode)
        assertNotEquals(4003, MainActivity.reinstallRequestCode)
    }

    @Test
    fun `requestRoute maps every code to its route and unknown codes to Unknown`() {
        assertEquals(RequestRoute.Install, requestRoute(MainActivity.installRequestCode))
        assertEquals(RequestRoute.KeyBackup, requestRoute(AndroidKeyBackupManager.REQUEST_PICK_BACKUP))
        assertEquals(RequestRoute.OutputTree, requestRoute(AndroidOutputStore.REQUEST_TREE))
        assertEquals(RequestRoute.Export, requestRoute(AndroidOutputStore.REQUEST_EXPORT))
        assertEquals(RequestRoute.PickApk, requestRoute(SafSourceAdapter.REQUEST_PICK_APK))
        assertEquals(RequestRoute.ReinstallConfirm, requestRoute(MainActivity.reinstallRequestCode))
        assertEquals(RequestRoute.Unknown, requestRoute(0))
        assertEquals(RequestRoute.Unknown, requestRoute(9999))
    }

    @Test
    fun `onActivityResult dispatches through requestRoute`() {
        val source = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }
        val text = source.readText()
        assertTrue(
            "onActivityResult must dispatch through requestRoute(requestCode)",
            text.contains("when (requestRoute(requestCode))"),
        )
        assertFalse(
            "onActivityResult must not switch on the raw requestCode",
            text.contains("when (requestCode)"),
        )
    }
}
