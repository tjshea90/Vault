package com.tjshea.vault

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.tjshea.vault.core.Gcm
import com.tjshea.vault.core.Rand
import com.tjshea.vault.core.VaultKeys
import com.tjshea.vault.core.hmac
import com.tjshea.vault.core.pbkdf2
import java.io.File

/**
 * The app's private settings. The vault's keys and recovery code are kept here sealed with a key made from
 * the PIN, so the PIN really opens the vault, and the recovery code can be shown again behind the PIN.
 * Nothing here is needed to recover the files: the recovery code alone is (see core/Vault.kt).
 */
class Settings(private val ctx: Context) {
    class Secrets(val code: String, val keys: VaultKeys)

    companion object {
        private const val PIN_ITER = 10_000
        /** The index while it is being written; one left by a kill is removed by [Traces.sweep]. */
        const val CACHE_TMP = "index.tmp"
        const val SORT_NAME = 0
        const val SORT_NAME_DESC = 1
        const val SORT_NEW = 2
        const val SORT_OLD = 3
        const val SORT_BIG = 4
        const val SORT_SMALL = 5
        const val SORT_TYPE = 6
    }

    private val p = ctx.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private val cacheFile = File(ctx.noBackupFilesDir, "index.bin")

    var treeUri: Uri?
        get() = p.getString("tree", null)?.let { Uri.parse(it) }
        set(v) { p.edit().putString("tree", v?.toString()).apply() }

    val hasPin: Boolean get() = p.contains("wrapped")

    var sort: Int
        get() = p.getInt("sort", SORT_NAME)
        set(v) { p.edit().putInt("sort", v).apply() }

    var grid: Boolean
        get() = p.getBoolean("grid", false)
        set(v) { p.edit().putBoolean("grid", v).apply() }

    /** True once Vault asked for direct storage access (asked once; it can be allowed later from the + menu). */
    var askedAccess: Boolean
        get() = p.getBoolean("askedAccess", false)
        set(v) { p.edit().putBoolean("askedAccess", v).apply() }

    /** True once Tj has read what an encrypted folder can and can't do (shown before the first one). */
    var toldAboutEncryption: Boolean
        get() = p.getBoolean("toldAboutEncryption", false)
        set(v) { p.edit().putBoolean("toldAboutEncryption", v).apply() }

    /** True once Tj said yes to hiding what is put in the vault folder (asked the first time it is found). */
    /**
     * Tj said yes to hiding what is put in the vault folder, for THIS folder (the yes is tied to the folder it was
     * given for: a vault moved or restored elsewhere asks again). 1.1.0 kept a plain yes; it counts for the folder of
     * that time.
     */
    var inboxOk: Boolean
        get() {
            val t = treeUri?.toString() ?: return false
            val f = p.getString("inboxFolder", null)
            if (f == null && p.getBoolean("inboxOk", false)) { p.edit().putString("inboxFolder", t).remove("inboxOk").apply(); return true }
            return f == t
        }
        set(v) { p.edit().putString("inboxFolder", if (v) treeUri?.toString() else null).remove("inboxOk").apply() }

    var lockDelayMs: Long
        get() = p.getLong("lockDelay", 0L)
        set(v) { p.edit().putLong("lockDelay", v).apply() }

    /** The folder Tj was last in, sealed with the vault's key (a folder name is private too). */
    fun lastDir(k: VaultKeys): String = p.getString("lastDirSealed", null)?.let { openDir(k, it) } ?: ""

    fun setLastDir(k: VaultKeys, dir: String) {
        p.edit().remove("lastDir").putString("lastDirSealed", sealDir(k, dir)).apply()
    }

    /** A folder's path sealed with the vault's key, for anything that keeps it outside the vault. */
    fun sealDir(k: VaultKeys, dir: String): String = b64(Gcm.sealPacked(hmac(k.enc, "vault-lastdir"), dir.toByteArray(Charsets.UTF_8)))

    fun openDir(k: VaultKeys, sealed: String): String? =
        runCatching { String(Gcm.openPacked(hmac(k.enc, "vault-lastdir"), unb64(sealed)), Charsets.UTF_8) }.getOrNull()

    /** Which app opens a kind of file (DefaultApps.Group): nothing (Vault's usual way), "ask", or an app's component. */
    fun opener(group: String): String? = p.getString("open.$group", null)

    /** The name of the app in [opener], to show it (also when it is not installed any more). */
    fun openerName(group: String): String = p.getString("openName.$group", null) ?: "That app"

    fun setOpener(group: String, value: String?, name: String?) {
        p.edit().putString("open.$group", value).putString("openName.$group", name).apply()
    }

    /** Seals the code and keys with [pin]. Slow on purpose (about half a second on the tablet): call off the main thread. */
    fun setPin(pin: String, secrets: Secrets) {
        val salt = Rand.bytes(16)
        val key = pbkdf2(pin.toCharArray(), salt, PIN_ITER)
        val payload = secrets.code.toByteArray(Charsets.US_ASCII) + secrets.keys.enc + secrets.keys.verifier
        val sealed = Gcm.sealPacked(key, payload)
        p.edit()
            .putString("pinSalt", b64(salt))
            .putString("wrapped", b64(sealed))
            .putInt("fails", 0)
            .putLong("lockUntil", 0)
            .commit()
    }

    /** The secrets when [pin] is right, else null. Call off the main thread. */
    fun openWithPin(pin: String): Secrets? {
        val salt = p.getString("pinSalt", null)?.let { unb64(it) } ?: return null
        val sealed = p.getString("wrapped", null)?.let { unb64(it) } ?: return null
        val key = pbkdf2(pin.toCharArray(), salt, PIN_ITER)
        val payload = runCatching { Gcm.openPacked(key, sealed) }.getOrNull() ?: return null
        if (payload.size != 20 + 64) return null
        return Secrets(
            String(payload, 0, 20, Charsets.US_ASCII),
            VaultKeys(payload.copyOfRange(20, 52), payload.copyOfRange(52, 84)),
        )
    }

    /** Wrong tries: after 5 in a row, a wait that doubles (30 s, 60 s ... up to 15 minutes). */
    fun lockoutLeftMs(): Long {
        // Never more than the longest wait: a clock set back (a dead battery, a wrong date) must not lock Vault for days.
        val left = p.getLong("lockUntil", 0) - System.currentTimeMillis()
        return if (left > 15 * 60_000L) 15 * 60_000L else maxOf(0L, left)
    }

    fun recordFailure(): Long {
        val fails = p.getInt("fails", 0) + 1
        var wait = 0L
        if (fails >= 5) wait = minOf(15 * 60_000L, 30_000L shl minOf(fails - 5, 5))
        p.edit().putInt("fails", fails).putLong("lockUntil", System.currentTimeMillis() + wait).apply()
        return wait
    }

    fun recordSuccess() {
        if (p.getInt("fails", 0) != 0) p.edit().putInt("fails", 0).putLong("lockUntil", 0).apply()
    }

    fun readCache(): ByteArray? = runCatching { if (cacheFile.isFile) cacheFile.readBytes() else null }.getOrNull()

    fun writeCache(b: ByteArray) {
        val tmp = File(cacheFile.parentFile, CACHE_TMP)
        tmp.writeBytes(b)
        tmp.renameTo(cacheFile)
    }

    fun clearCache() { cacheFile.delete() }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
