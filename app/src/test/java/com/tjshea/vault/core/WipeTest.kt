package com.tjshea.vault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** The clean-up of the cache folder removes what is in it and can never harm a vault, wherever one is. */
class WipeTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var cache: File

    @Before fun setUp() { cache = tmp.newFolder("cache") }

    /** Every file under [d] with its exact bytes. */
    private fun snapshot(d: File): Map<String, List<Byte>> =
        d.walkTopDown().filter { it.isFile }.associate { it.relativeTo(d).path to it.readBytes().toList() }

    private fun vaultIn(d: File): Pair<Vault, String> {
        val code = RecoveryCode.generate()
        val v = Vault.create(FileBlobStore(d), code)
        for ((i, n) in listOf(0, 1, 2047, 2048, 70_000, (1 shl 20) + 1, 3_000_000).withIndex()) {
            val b = Random(i).nextBytes(n)
            v.importStream("Folder $i", "file $i.bin", ByteArrayInputStream(b), n.toLong(), 1000L * i)
        }
        return v to code
    }

    @Test fun everythingInTheCache_isRemoved_andTheFolderStays() {
        File(cache, "thumbs").mkdirs()
        for (i in 0 until 50) File(cache, "thumbs/$i.t").writeBytes(ByteArray(100))
        File(cache, "a/b/c").mkdirs(); File(cache, "a/b/c/deep.tmp").writeText("x"); File(cache, ".hidden").writeText("x")
        assertEquals(0, Wipe.empty(cache))
        assertTrue(cache.isDirectory)
        assertEquals(0, cache.list()!!.size)
        assertEquals(0, Wipe.empty(cache)) // nothing there: nothing to do
        assertEquals(0, Wipe.empty(File(cache, "not there")))
    }

    @Test fun onlyTheOneNameToKeep_isKept() {
        File(cache, "oat_primary/arm64").mkdirs(); File(cache, "oat_primary/arm64/base.art").writeText("x")
        File(cache, "thumbs/oat_primary").mkdirs(); File(cache, "thumbs/oat_primary/a.t").writeText("x")
        assertEquals(0, Wipe.empty(cache, "oat_primary"))
        assertEquals(setOf("oat_primary/arm64/base.art"), snapshot(cache).keys)
        assertEquals(listOf("oat_primary"), cache.list()!!.toList())
    }

    @Test fun aLinkToTheVault_isRemovedAsALink_neverFollowed() {
        val dir = tmp.newFolder("vault")
        vaultIn(dir)
        val before = snapshot(dir)
        Files.createSymbolicLink(File(cache, "link").toPath(), dir.toPath())
        Files.createSymbolicLink(File(cache, "data").toPath(), File(dir, BlobStore.DATA_DIR).toPath())
        File(cache, "sub").mkdirs()
        Files.createSymbolicLink(File(cache, "sub/one").toPath(), File(dir, BlobStore.DATA_DIR).listFiles()!!.first().toPath())
        Wipe.empty(cache)
        assertEquals(before, snapshot(dir))
        assertEquals(0, cache.list()!!.size)
        // A cache folder that is itself a link to the vault is not touched at all.
        val fake = File(tmp.root, "fakecache")
        Files.createSymbolicLink(fake.toPath(), dir.toPath())
        Wipe.empty(fake)
        assertEquals(before, snapshot(dir))
    }

    @Test fun aVaultInsideTheCache_isKeptWhole() {
        val (v, code) = vaultIn(File(cache, "x/y/vault"))
        File(cache, "x/other.tmp").writeText("x")
        val before = snapshot(File(cache, "x/y/vault"))
        assertEquals(1, Wipe.empty(cache))
        assertFalse(File(cache, "x/other.tmp").exists())
        assertEquals(before, snapshot(File(cache, "x/y/vault")))
        val again = Vault.openWithCode(FileBlobStore(File(cache, "x/y/vault")), code)
        for (e in again.descendants("").filter { !it.isDir }) {
            val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
            v.exportTo(v.entry(e.path)!!, a); again.exportTo(e, b)
            assertArrayEquals(a.toByteArray(), b.toByteArray())
        }
        // Even the vault's folder given as the cache folder itself: refused, also when its key file is lost.
        val dir = File(cache, "x/y/vault")
        Wipe.empty(dir)
        assertEquals(before, snapshot(dir))
        File(dir, KeyFile.NAME).delete()
        Wipe.empty(dir)
        assertEquals(before.keys - KeyFile.NAME, snapshot(dir).keys)
    }

    @Test fun partList_keepsOneLineEach_andLeavesNoFileWhenEmpty() {
        val f = File(tmp.root, "parts")
        val l = PartList(f)
        assertEquals(emptyList<String>(), l.all())
        l.add("one\t1"); l.add("two\t2"); l.add("three\t3")
        l.remove("two\t2"); l.remove("not there")
        assertEquals(listOf("one\t1", "three\t3"), PartList(f).all())
        l.remove("one\t1"); l.remove("three\t3")
        assertFalse(f.exists())
        assertFalse(File(tmp.root, "parts.tmp").exists())
        f.writeBytes(ByteArray(30)) // a torn file is only a list of nothing useful, never an error
        l.all()
    }
}
