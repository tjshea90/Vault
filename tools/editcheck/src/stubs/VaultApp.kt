package com.tjshea.vault

import com.tjshea.vault.core.Vault
import java.io.File

/** Stands in for the app's class: where things are, and the vault that is open. */
class VaultApp(val cacheDir: File, val noBackupFilesDir: File) {
    companion object { lateinit var app: VaultApp }
    @Volatile var vault: Vault? = null
    var onScreen = true
    val main = android.os.Handler(android.os.Looper.getMainLooper())
}
