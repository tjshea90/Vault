package com.tjshea.vault

import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.KeyFile
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

/** The app-side guards of the 2026-12-19 data-safety pass, on a real Android 10 system. */
@RunWith(AndroidJUnit4::class)
class DataSafetyDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.filesDir, "safety-vault")
    private val base = TestTreeProvider.base(ctx)

    @After fun tearDown() {
        VaultApp.app.lock()
        dir.deleteRecursively()
        base.deleteRecursively()
    }

    private fun openVault(): Vault {
        dir.deleteRecursively()
        val v = Vault.create(FileBlobStore(dir), RecoveryCode.generate())
        InstrumentationRegistry.getInstrumentation().runOnMainSync { VaultApp.app.unlocked(v) }
        return v
    }

    private fun Vault.content(path: String): ByteArray = ByteArrayOutputStream().also { exportTo(entry(path)!!, it) }.toByteArray()

    private fun waitFor(ms: Long, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok() && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    /** "rw" and "wa" change only what is written: treated as a full replace they would cut a file down to that (refused until 1.4.0). */
    @Test fun otherApps_changeOnlyWhatTheyWrite() {
        val v = openVault()
        val data = Random(1).nextBytes(200_000)
        v.importStream("", "doc.bin", ByteArrayInputStream(data), data.size.toLong(), 0)
        for (mode in listOf("rw", "wa", "rwt")) {
            ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("doc.bin"), mode)!!.close()
            Thread.sleep(300)
            assertArrayEquals("opened with $mode and closed", data, v.content("doc.bin"))
        }
        ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("doc.bin"), "rw")!!.use { android.system.Os.pwrite(it.fileDescriptor, ByteArray(10), 0, 10, 100_000) }
        ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("doc.bin"), "wa")!!.use { android.system.Os.write(it.fileDescriptor, byteArrayOf(1, 2, 3), 0, 3) }
        val want = data.copyOf().also { it.fill(0, 100_000, 100_010) } + byteArrayOf(1, 2, 3)
        waitFor(10_000) { v.entry("doc.bin")?.size == want.size.toLong() }
        assertArrayEquals(want, v.content("doc.bin"))
    }

    /** An app that opens a file to save and writes nothing (or gives up) never empties it. */
    @Test fun anEmptySave_neverReplacesAFileWithContent() {
        val v = openVault()
        val data = Random(2).nextBytes(150_000)
        v.importStream("", "keep.bin", ByteArrayInputStream(data), data.size.toLong(), 0)
        ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("keep.bin"), "w")!!.close()
        Thread.sleep(1500)
        assertArrayEquals(data, v.content("keep.bin"))
        // A real save still works.
        val now = "new content".toByteArray()
        ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("keep.bin"), "w")!!.use { pfd ->
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { it.write(now) }
        }
        waitFor(10_000) { v.entry("keep.bin")?.size == now.size.toLong() }
        assertArrayEquals(now, v.content("keep.bin"))
    }

    /** A save that ends with an error keeps the old copy. */
    @Test fun aSaveThatFails_keepsTheOldCopy() {
        val v = openVault()
        val data = Random(3).nextBytes(90_000)
        v.importStream("", "old.bin", ByteArrayInputStream(data), data.size.toLong(), 0)
        val pfd = ctx.contentResolver.openFileDescriptor(VaultProvider.uriOf("old.bin"), "w")!!
        ParcelFileDescriptor.AutoCloseOutputStream(pfd.dup()).use { it.write(ByteArray(5000)) }
        pfd.closeWithError("the other app gave up")
        Thread.sleep(1500)
        assertArrayEquals(data, v.content("old.bin"))
    }

    /** Vault's own storage place is the vault itself: never taken as a source to import from. */
    @Test fun vaultsOwnPlace_isNeverAnImportSource() {
        val v = openVault()
        val data = Random(4).nextBytes(10_000)
        v.importStream("Picked", "a.bin", ByteArrayInputStream(data), data.size.toLong(), 0)
        val job = Job("move")
        Transfers(ctx.contentResolver, v, null).importUris(listOf(VaultProvider.uriOf("Picked/a.bin")), "Moved", true, job)
        assertEquals(1, job.failed.size)
        assertArrayEquals(data, v.content("Picked/a.bin"))
        assertEquals(null, v.entry("Moved/a.bin"))
    }

    /** A folder that holds a vault (an older one, a backup) is never imported, even inside a picked folder. */
    @Test fun aFolderHoldingAVault_isNeverImported() {
        val v = openVault()
        base.deleteRecursively()
        val top = File(base, "Stuff").apply { mkdirs() }
        File(top, "photo.jpg").writeBytes(Random(5).nextBytes(3000))
        val old = File(top, "OldVault").apply { mkdirs() }
        File(old, KeyFile.NAME).writeBytes(Random(6).nextBytes(100))
        File(old, "0123456789abcdef0123").writeBytes(Random(7).nextBytes(4000))
        val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, "${TestTreeProvider.ROOT_ID}/Stuff")
        val job = Job("move")
        Transfers(ctx.contentResolver, v, null).importTree(tree, "", true, job)
        assertTrue(File(old, KeyFile.NAME).isFile)
        assertTrue(File(old, "0123456789abcdef0123").isFile)
        assertTrue("failed=${job.failed} kept=${job.kept} vault=${v.descendants("").map { it.path }}", v.entry("Stuff/photo.jpg") != null)
        assertEquals(null, v.entry("Stuff/OldVault"))
        // Picking the vault's folder itself is refused outright.
        val tree2 = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, "${TestTreeProvider.ROOT_ID}/Stuff/OldVault")
        try { Transfers(ctx.contentResolver, v, null).importTree(tree2, "", true, Job("x")); fail("taken") } catch (_: java.io.IOException) {}
        assertTrue(File(old, KeyFile.NAME).isFile)
    }

    /** Folders other apps fill by themselves are never swept as the inbox; Android/data is refused as a vault folder. */
    @Test fun sharedAndAppOwnedFolders_areRecognised() {
        fun t(id: String) = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", id)
        assertTrue(Stores.sharedFolder(t("primary:")))
        assertTrue(Stores.sharedFolder(t("primary:DCIM")))
        assertTrue(Stores.sharedFolder(t("primary:Download")))
        assertTrue(Stores.sharedFolder(t("primary:Android")))
        assertTrue(Stores.sharedFolder(t("1234-5678:")))
        assertFalse(Stores.sharedFolder(t("primary:Download/cache_data")))
        assertFalse(Stores.sharedFolder(t("primary:Android/cache_data")))
        assertFalse(Stores.sharedFolder(t("primary:Vault")))
        assertTrue(Stores.appOwned(t("primary:Android/data/com.example/files")))
        assertTrue(Stores.appOwned(t("primary:Android/media/com.example")))
        assertFalse(Stores.appOwned(t("primary:Android/cache_data")))
        assertEquals("Internal storage/Download/cache_data", Stores.describe(t("primary:Download/cache_data"), "x"))
    }

    /** The yes to hiding what is put in the vault folder holds for that folder only. */
    @Test fun inboxYes_isTiedToItsFolder() {
        val s = VaultApp.app.settings
        val was = s.treeUri
        try {
            fun t(id: String) = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", id)
            s.treeUri = t("primary:Download/a")
            s.inboxOk = true
            assertTrue(s.inboxOk)
            s.treeUri = t("primary:Download/b")
            assertFalse(s.inboxOk)
            s.treeUri = t("primary:Download/a")
            assertTrue(s.inboxOk)
            s.inboxOk = false
        } finally {
            s.treeUri = was
        }
    }
}
