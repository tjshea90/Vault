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
    private val dir = File(ctx.cacheDir, "test-vault")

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
