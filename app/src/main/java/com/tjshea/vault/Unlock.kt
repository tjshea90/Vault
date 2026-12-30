package com.tjshea.vault

import android.content.Context
import android.content.Intent
import com.tjshea.vault.core.NoVaultException
import com.tjshea.vault.core.Vault
import com.tjshea.vault.core.WrongCodeException

/** Opening the vault with the PIN, shared by the main screen and "Move to Vault" from other apps. */
object Unlock {
    /** Runs off the main thread; [done] gets null when the vault is open, else what to tell Tj. */
    fun withPin(pin: String, done: (String?) -> Unit) {
        val app = VaultApp.app
        val s = app.settings
        val wait = s.lockoutLeftMs()
        val locks = app.locks
        if (wait > 0) { done("Too many wrong tries. Try again in ${(wait + 999) / 1000} s."); return }
        app.io.execute {
            val msg = try {
                val secrets = s.openWithPin(pin)
                if (secrets == null) {
                    val w = s.recordFailure()
                    if (w > 0) "Wrong PIN. Wait ${w / 1000} s before the next try." else "Wrong PIN"
                } else {
                    s.recordSuccess()
                    val tree = s.treeUri ?: throw NoVaultException()
                    // A move or copy started before the vault locked finishes its current file first.
                    app.waitForJobs(60_000)
                    if (!SafBlobStore(app.contentResolver, tree).reachable()) {
                        "The vault folder cannot be reached. It may have been moved, renamed or deleted, or the SD card is out. " +
                            "Use Forgot PIN to choose the folder again with your recovery code."
                    } else {
                        // A save under way in another app's file ends first, and what was saved while Vault was locked is in before it shows.
                        val v = synchronized(Edits.STORE) { Vault.openWithKeys(Stores.open(app, tree), secrets.keys, s.readCache()).also { Edits.deliver(it) } }
                        // Tj may have left, or turned the screen off, while it was opening: then it is locked again at
                        // once, also when Tj is back already.
                        app.main.post { app.unlocked(v); if (!app.onScreen || app.locks != locks) app.lock() }
                        null
                    }
                }
            } catch (e: WrongCodeException) {
                "This folder holds a different vault. Use Forgot PIN and your recovery code."
            } catch (e: NoVaultException) {
                "The vault's key file is missing from its folder. Use Forgot PIN and your recovery code to rebuild it."
            } catch (e: Throwable) {
                "Could not open the vault: ${e.message}"
            }
            app.main.post { done(if (msg == null && app.vault == null) "Vault was left while it was opening. Type your PIN again." else msg) }
        }
    }

    /** Forgot the PIN, or the folder moved: setup in restore mode (the recovery code, then a new PIN). */
    fun forgot(c: Context) {
        c.startActivity(Intent(c, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_RESTORE, true))
    }
}
