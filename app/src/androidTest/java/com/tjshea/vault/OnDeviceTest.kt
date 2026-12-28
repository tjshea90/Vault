package com.tjshea.vault

import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.random.Random

/** Runs on an Android 10 emulator in CI: the parts that need a real Android. */
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.filesDir, "test-vault")

    @After fun tearDown() {
        VaultApp.app.lock()
        dir.deleteRecursively()
    }

    private fun openVault(): Vault {
        dir.deleteRecursively()
        val v = Vault.create(FileBlobStore(dir), RecoveryCode.generate())
        InstrumentationRegistry.getInstrumentation().runOnMainSync { VaultApp.app.unlocked(v) }
        return v
    }

    /** What a video player does: open through the vault's address, read anywhere (seek), get the real bytes. */
    @Test fun playerReadsThroughTheProvider_seekable_andUnscrambled() {
        val v = openVault()
        val data = Random(3).nextBytes(300_000)
        v.importStream("Movies", "clip.mp4", ByteArrayInputStream(data), data.size.toLong(), 0)
        val uri = VaultProvider.uriOf("Movies/clip.mp4")
        ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
            assertEquals(data.size.toLong(), pfd.statSize)
            FileInputStream(pfd.fileDescriptor).use { inp ->
                val ch = inp.channel
                for (pos in longArrayOf(0, 65_000, 65_536, 200_001, 299_990)) {
                    val buf = java.nio.ByteBuffer.allocate(10)
                    ch.position(pos)
                    val n = ch.read(buf)
                    assertTrue(n > 0)
                    assertArrayEquals(data.copyOfRange(pos.toInt(), pos.toInt() + n), buf.array().copyOf(n))
                }
            }
        }
    }

    /** Another app saving into the vault through the file-manager access. */
    @Test fun appsCanSaveIntoTheVault() {
        val v = openVault()
        val parent = android.provider.DocumentsContract.buildDocumentUri(VaultProvider.AUTHORITY, "d:")
        val made = android.provider.DocumentsContract.createDocument(ctx.contentResolver, parent, "text/plain", "note")!!
        val id = android.provider.DocumentsContract.getDocumentId(made)
        assertEquals("d:note.txt", id)
        val bytes = "hello vault".toByteArray()
        ctx.contentResolver.openFileDescriptor(android.provider.DocumentsContract.buildDocumentUri(VaultProvider.AUTHORITY, id), "w")!!.use { pfd ->
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { it.write(bytes) }
        }
        val deadline = System.currentTimeMillis() + 10_000
        while (v.entry("note.txt")?.size != bytes.size.toLong() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        val out = java.io.ByteArrayOutputStream()
        v.exportTo(v.entry("note.txt")!!, out)
        assertArrayEquals(bytes, out.toByteArray())
    }

    /**
     * A file picked in the system picker arrives as a storage-provider address ("content://…/document/<id>").
     * Copying and moving such a file in must bring it in (this once dropped every file: "Copied 0 files"), and a
     * move must remove the original.
     */
    @Test fun pickedFilesAreCopiedAndMovedIn() {
        val v = openVault()
        val a = Random(5).nextBytes(70_000)
        val b = Random(6).nextBytes(1_000)
        // Picked from another storage place (the debug folder provider stands in for the tablet's storage).
        val base = TestTreeProvider.base(ctx).apply { deleteRecursively() }
        val picked = File(base, "Picked").apply { mkdirs() }
        File(picked, "a.bin").writeBytes(a)
        File(picked, "b.bin").writeBytes(b)
        fun doc(name: String) = android.provider.DocumentsContract.buildDocumentUri(TestTreeProvider.AUTHORITY, "${TestTreeProvider.ROOT_ID}/Picked/$name")
        val t = Transfers(ctx.contentResolver, v, null)
        try {
            val copy = Job("copy")
            t.importUris(listOf(doc("a.bin")), "Copies", false, copy)
            assertEquals(copy.failed.toString(), 0, copy.failed.size)
            assertEquals(1, copy.doneItems)
            val outA = java.io.ByteArrayOutputStream()
            v.exportTo(v.entry("Copies/a.bin")!!, outA)
            assertArrayEquals(a, outA.toByteArray())
            assertTrue("a copy keeps the original", File(picked, "a.bin").isFile)

            val move = Job("move")
            t.importUris(listOf(doc("b.bin")), "Moved", true, move)
            assertEquals(move.failed.toString(), 0, move.failed.size)
            assertEquals(1, move.doneItems)
            assertEquals("the original should be gone", 0, move.kept.size)
            val outB = java.io.ByteArrayOutputStream()
            v.exportTo(v.entry("Moved/b.bin")!!, outB)
            assertArrayEquals(b, outB.toByteArray())
            assertTrue("a move removes the original", !File(picked, "b.bin").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun locked_vaultDisappearsFromOtherApps() {
        openVault()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { VaultApp.app.lock() }
        val roots = android.provider.DocumentsContract.buildRootsUri(VaultProvider.AUTHORITY)
        val n = ctx.contentResolver.query(roots, null, null, null, null)?.use { it.count } ?: 0
        assertEquals(0, n)
    }

    /** The app starts on a fresh install (setup screen) without crashing. */
    @Test fun appStarts() {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val inst = InstrumentationRegistry.getInstrumentation()
        val mon = inst.addMonitor(SetupActivity::class.java.name, null, false)
        ctx.startActivity(i)
        val a = inst.waitForMonitorWithTimeout(mon, 15_000)
        assertTrue("setup screen did not open", a != null)
        a?.finish()
    }
}
