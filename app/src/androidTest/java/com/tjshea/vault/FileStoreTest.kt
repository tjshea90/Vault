package com.tjshea.vault

import android.Manifest
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.BlobFooter
import com.tjshea.vault.core.BlobStore
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * 1.1.0 on a real Android 10: direct storage access (the storage permission with legacy storage, as the tablet
 * gets it), files moved in by renaming them on the shared storage, the vault folder's inbox, and finding the file
 * behind an address another app hands over. CI grants the permission before this class (tools/device_tests.sh).
 */
@RunWith(AndroidJUnit4::class)
class FileStoreTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val root = Environment.getExternalStorageDirectory()
    private val vaultDir = File(root, "VaultDeviceTest-vault")
    private val srcDir = File(root, "VaultDeviceTest-src")
    private val code = RecoveryCode.generate()

    @Before fun setUp() {
        for (p in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            runCatching { inst.uiAutomation.grantRuntimePermission(ctx.packageName, p) }
        }
        vaultDir.deleteRecursively(); srcDir.deleteRecursively()
        vaultDir.mkdirs(); srcDir.mkdirs()
    }

    @After fun tearDown() { vaultDir.deleteRecursively(); srcDir.deleteRecursively() }

    private fun Vault.content(path: String): ByteArray {
        val out = ByteArrayOutputStream()
        exportTo(entry(path)!!, out)
        return out.toByteArray()
    }

    /** A big file without holding it all in memory: [mb] megabytes, each 1 MB block filled from its own seed. */
    private fun bigFile(f: File, mb: Int): File {
        RandomAccessFile(f, "rw").use { r -> for (i in 0 until mb) r.write(Random(i).nextBytes(1 shl 20)) }
        return f
    }

    private fun blockOf(i: Int) = Random(i).nextBytes(1 shl 20)

    @Test fun directAccess_isOn_andTheVaultFolderIsUsedByPath() {
        assertTrue("the storage permission with legacy storage", Stores.hasFileAccess(ctx))
        Vault.create(FileBlobStore(vaultDir), code)
        val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:${vaultDir.name}")
        assertEquals(vaultDir.path, Stores.pathOf(tree)!!.path)
        assertTrue(Stores.open(ctx, tree) is FileBlobStore)
    }

    @Test fun aFilmMovesInAtOnce_byRenaming_andPlaysFromAnyPoint() {
        val v = Vault.create(FileBlobStore(vaultDir), code)
        val film = bigFile(File(srcDir, "film.mp4"), 64)
        val t0 = System.nanoTime()
        val e = v.adopt("Films", "film.mp4", film.lastModified(), film.length()) { v.store.moveInFile(film.path, it) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(e)
        assertFalse("moved, not copied", film.exists())
        println("64 MB film moved in in $ms ms")
        assertTrue("instant: $ms ms", ms < 5_000)
        // Stored: the film plus its footer, at random names in the hidden folder.
        val stored = File(vaultDir, BlobStore.DATA_DIR).listFiles()!!.filter { !it.name.startsWith(".") }
        assertEquals(1, stored.size)
        assertEquals(64L * (1 shl 20) + BlobFooter.SIZE, stored[0].length())
        val r = Vault.openWithCode(FileBlobStore(vaultDir), code)
        r.reader(r.entry("Films/film.mp4")!!).use { rd ->
            for (block in listOf(0, 1, 17, 62, 63)) {
                val buf = ByteArray(1 shl 20)
                var done = 0
                while (done < buf.size) { val n = rd.read(block.toLong() * buf.size + done, buf, done, buf.size - done); if (n <= 0) break; done += n }
                assertArrayEquals("block $block", blockOf(block), buf)
            }
        }
    }

    @Test fun foldersPutInTheVaultFolder_areHiddenOnOpen() {
        val v = Vault.create(FileBlobStore(vaultDir), code)
        File(vaultDir, "Trip/Day 1").mkdirs()
        File(vaultDir, "Trip/a.jpg").writeBytes(Random(1).nextBytes(40_000))
        File(vaultDir, "Trip/Day 1/b.mp4").writeBytes(Random(2).nextBytes(2_000_000))
        File(vaultDir, "loose.pdf").writeBytes(Random(3).nextBytes(5000))
        val r = v.takeInbox("", System.currentTimeMillis() + 1000)
        assertEquals(3, r.files)
        assertEquals("renamed in, not copied", 0, r.copied)
        assertEquals(setOf(".vk", ".nomedia", BlobStore.DATA_DIR), vaultDir.list()!!.toSet())
        assertArrayEquals(Random(2).nextBytes(2_000_000), v.content("Trip/Day 1/b.mp4"))
        assertArrayEquals(Random(1).nextBytes(40_000), v.content("Trip/a.jpg"))
        assertArrayEquals(Random(3).nextBytes(5000), Vault.openWithCode(FileBlobStore(vaultDir), code).content("loose.pdf"))
    }

    @Test fun picksFromVaultsOwnPicker_moveWholeFolders() {
        val v = Vault.create(FileBlobStore(vaultDir), code)
        File(srcDir, "Pics/Old").mkdirs()
        File(srcDir, "Pics/x.jpg").writeBytes(Random(5).nextBytes(10_000))
        File(srcDir, "Pics/Old/y.jpg").writeBytes(Random(6).nextBytes(1_500_000))
        File(srcDir, "Pics/Empty").mkdirs()
        // Files written in the last half minute may still be downloading: they are left for later. These are older.
        val old = System.currentTimeMillis() - 120_000
        File(srcDir, "Pics/x.jpg").setLastModified(old); File(srcDir, "Pics/Old/y.jpg").setLastModified(old)
        File(srcDir, "Pics/new.part").writeBytes(ByteArray(10))
        val job = Job("test")
        Transfers(ctx.contentResolver, v, null, true).importPaths(listOf(File(srcDir, "Pics")), "", true, job)
        assertEquals(job.failed.toString(), 1, job.failed.size)
        assertTrue("a file still being written stays", File(srcDir, "Pics/new.part").isFile)
        assertFalse("the rest is gone from the tablet", File(srcDir, "Pics/x.jpg").exists() || File(srcDir, "Pics/Old").exists())
        assertArrayEquals(Random(6).nextBytes(1_500_000), v.content("Pics/Old/y.jpg"))
        assertArrayEquals(Random(5).nextBytes(10_000), v.content("Pics/x.jpg"))
        assertTrue(v.isDir("Pics/Empty"))
        // The vault's own folder is never taken, even when its parent is picked.
        val job2 = Job("test")
        Transfers(ctx.contentResolver, v, null, true).importPaths(listOf(vaultDir), "", true, job2)
        assertEquals(1, job2.failed.size)
        assertTrue(File(vaultDir, ".vk").isFile)
    }

    @Test fun theFileBehindAnAddress_isFoundOnlyWhenItIsSurelyTheSame() {
        val f = File(srcDir, "clip.mp4").apply { writeBytes(Random(7).nextBytes(3000)) }
        val doc = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:${srcDir.name}/clip.mp4")
        assertEquals(f.path, Stores.pathOfUri(ctx.contentResolver, doc, "clip.mp4", 3000)!!.path)
        // A path inside a file manager's address (File Manager+ shares this way).
        val fm = Uri.parse("content://com.alphainventor.filemanager.fileprovider/root" + f.path)
        assertEquals(f.path, Stores.pathOfUri(ctx.contentResolver, fm, "clip.mp4", 3000)!!.path)
        assertEquals(null, Stores.pathOfUri(ctx.contentResolver, fm, "clip.mp4", 2999))
        assertEquals(null, Stores.pathOfUri(ctx.contentResolver, fm, "other.mp4", 3000))
    }
}
