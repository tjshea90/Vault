package com.tjshea.vault

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import com.tjshea.vault.core.NoVaultException
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import com.tjshea.vault.core.WrongCodeException

/**
 * First start (make a vault: folder, recovery code, PIN) and restore (folder, recovery code, new PIN), which
 * is also "Forgot PIN" and "the app was reinstalled".
 */
class SetupActivity : Activity() {
    companion object {
        const val EXTRA_RESTORE = "restore"
        private const val REQ_NEW = 21
        private const val REQ_OLD = 22
    }

    private val app get() = VaultApp.app
    private lateinit var frame: FrameLayout
    private var tree: Uri? = null
    private var code = ""
    private var onWelcome = true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        frame = FrameLayout(this).apply { setBackgroundColor(getColor(R.color.bg)) }
        frame.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(frame)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        if (intent.getBooleanExtra(EXTRA_RESTORE, false)) {
            val t = app.settings.treeUri
            if (t != null && SafBlobStore(contentResolver, t).reachable()) { tree = t; restoreCode(sameFolder = true) } else restoreStart()
        } else welcome()
    }

    private fun back() { if (onWelcome) finish() else welcome() }

    @Deprecated("Below Android 13")
    override fun onBackPressed() = back()

    // ------------------------------------------------------------ building blocks

    private fun page(vararg views: View) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(32), dp(28), dp(32))
        }
        for (v in views) col.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        val maxW = dp(560)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val holder = FrameLayout(this)
        holder.addView(col, FrameLayout.LayoutParams(maxW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        scroll.addView(holder)
        frame.removeAllViews()
        frame.addView(scroll)
    }

    private fun title(s: String) = TextView(this).apply { text = s; textSize = 26f; setTextColor(getColor(R.color.text)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private fun body(s: String) = TextView(this).apply { text = s; textSize = 16f; setTextColor(getColor(R.color.text2)); setLineSpacing(0f, 1.15f) }
    private fun primary(s: String, click: () -> Unit) = Button(this, null, 0, R.style.Btn_Primary).apply { text = s; setOnClickListener { click() } }
    private fun flat(s: String, click: () -> Unit) = Button(this, null, 0, R.style.Btn_Flat).apply { text = s; setOnClickListener { click() } }
    private fun error() = TextView(this).apply { textSize = 15f; setTextColor(getColor(R.color.danger)) }

    // ------------------------------------------------------------ welcome

    private fun welcome() {
        onWelcome = true
        page(
            title("Vault"),
            body("Keeps your private files and folders out of sight. Other apps, the gallery and file managers see only one folder of scrambled files with meaningless names.\n\nYou choose that folder. Your files stay in it even if this app is removed, and your recovery code brings them back."),
            primary("Make a new vault") { onWelcome = false; createStart() },
            flat("I have a recovery code") { onWelcome = false; restoreStart() },
        )
    }

    // ------------------------------------------------------------ create

    private fun createStart() {
        page(
            title("Choose a folder"),
            body("Pick an empty folder for the vault. A dull name hides it best, for example \"cache_data\" inside Download. Not inside Android/data: Android deletes that with the app it belongs to.\n\nIn the picker, open the menu and choose New folder to make one, open it, then tap Use this folder and Allow."),
            primary("Choose a folder") { pick(REQ_NEW) },
            flat("Back") { welcome() },
        )
    }

    private fun pick(req: Int) {
        app.externalLaunch = true
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(MainActivity.EXCLUDE_SELF, true), req) } catch (e: ActivityNotFoundException) { toast("The folder picker is not available") }
    }

    @Deprecated("Framework activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data
        if (res != RESULT_OK || uri == null) return
        if (req == REQ_NEW && Stores.appOwned(uri)) {
            Ui.message(this, "Pick another folder", "Android deletes folders inside Android/data, obb and media together with the app they belong to, so a vault there could vanish. Pick or make a folder somewhere else, for example in Download.")
            return
        }
        val inner = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()?.substringAfterLast('/')?.substringAfterLast(':')
        if (inner == com.tjshea.vault.core.BlobStore.DATA_DIR) {
            Ui.message(this, "Pick the folder above", "That is the hidden folder inside a vault. Go up one level and pick the vault's own folder (the one you chose when you made it).")
            return
        }
        val current = app.settings.treeUri
        if (current != null && current != uri && app.settings.hasPin) {
            // A vault is already set up here: going on replaces it in this app (its files stay, but only its recovery
            // code opens it again). Asked, never done quietly.
            Ui.dialog(this).setTitle("Switch to this folder?")
                .setMessage("Vault is set up with the folder \"${Stores.describe(current, "the current one")}\". If you go on, this app uses the new folder instead. The files in the old folder stay where they are, but you will need that vault's recovery code to open it again.")
                .setPositiveButton("Switch") { _, _ -> picked(req, uri) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        picked(req, uri)
    }

    private fun picked(req: Int, uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.onFailure { toast("Vault was not allowed to use that folder"); return }
        tree = uri
        val store = SafBlobStore(contentResolver, uri)
        app.io.execute {
            val hasVault = runCatching { store.readKeyFile() != null }.getOrDefault(false)
            // Anything in the folder counts (its own files and folders too), so a vault never takes over what is there.
            val others = runCatching { store.list().size + store.inbox().size }.getOrDefault(-1)
            app.main.post {
                when {
                    req == REQ_NEW && hasVault -> Ui.dialog(this).setTitle("This folder already holds a vault")
                        .setMessage("Open it with its recovery code instead?")
                        .setPositiveButton("Use recovery code") { _, _ -> restoreCode(sameFolder = false) }
                        .setNegativeButton("Pick another folder", null).show()
                    req == REQ_NEW && others != 0 -> Ui.message(this, "Pick an empty folder", "That folder already has files in it. Make a new, empty folder in the picker (menu, New folder) and choose that one.")
                    req == REQ_NEW -> showCode()
                    req == REQ_OLD && !hasVault && others <= 0 -> Ui.message(this, "No vault there", "That folder does not hold a vault. Pick the folder you used before.")
                    req == REQ_OLD -> restoreCode(sameFolder = false)
                }
            }
        }
    }

    private fun showCode(fresh: Boolean = true) {
        if (fresh || code.isEmpty()) code = RecoveryCode.generate()
        val codeView = TextView(this).apply {
            text = RecoveryCode.format(code)
            textSize = 28f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text))
            setBackgroundResource(R.drawable.code_bg)
            setPadding(dp(12), dp(20), dp(12), dp(20))
        }
        val check = CheckBox(this).apply { text = "I wrote it down on paper"; textSize = 16f; setTextColor(getColor(R.color.text)) }
        val next = primary("Next") { confirmCode() }
        next.isEnabled = false
        check.setOnCheckedChangeListener { _, on -> next.isEnabled = on }
        page(
            title("Your recovery code"),
            body("Write this down now and keep it somewhere safe, away from the tablet. It is the only way to get your files back if this app is removed or breaks, or if you forget your PIN. Nobody, including the app's maker, can recover it for you."),
            codeView,
            body("Letters O and I are never used, so 0 and 1 are always numbers."),
            check,
            next,
        )
    }

    private fun codeBox() = EditText(this).apply {
        hint = "XXXX-XXXX-XXXX-XXXX-XXXX"
        textSize = 22f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.CENTER
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    private fun confirmCode() {
        val box = codeBox()
        val err = error()
        page(
            title("Type the code back"),
            body("Type the code from your paper, to be sure it was written down right. Dashes and spaces do not matter."),
            box, err,
            primary("Check") {
                if (RecoveryCode.normalize(box.text.toString()) == code) choosePin { pin -> finishCreate(pin) }
                else err.text = "That does not match. Look at the code again."
            },
            flat("Show the code again") { showCode(fresh = false) },
        )
        box.requestFocus()
    }

    private fun choosePin(done: (String) -> Unit) {
        val v = layoutInflater.inflate(R.layout.pin_view, frame, false)
        var first: String? = null
        lateinit var pad: PinPad
        pad = PinPad(v) { pin ->
            val f = first
            if (f == null) {
                first = pin
                pad.clear()
                pad.title.text = "Type the PIN again"
                pad.msg.text = ""
            } else if (f == pin) {
                pad.busy = true
                pad.msg.text = "Setting up…"
                done(pin)
            } else {
                first = null
                pad.clear()
                pad.shake()
                pad.title.text = "Choose a PIN"
                pad.msg.text = "The two did not match. Start again."
            }
        }
        pad.title.text = "Choose a PIN"
        pad.msg.text = "4 to 8 digits. It opens Vault every time."
        pad.forgot.visibility = View.GONE
        frame.removeAllViews()
        frame.addView(v)
    }

    private fun finishCreate(pin: String) {
        val t = tree ?: return
        val c = code
        app.io.execute {
            val r = runCatching {
                val v = Vault.create(SafBlobStore(contentResolver, t), c)
                app.settings.setPin(pin, Settings.Secrets(c, v.keys))
                app.settings.clearCache()
                app.settings.treeUri = t
                v
            }
            app.main.post {
                r.onSuccess { v -> app.unlocked(v); if (app.onScreen) openMain() else { app.lock(); finish() } }
                r.onFailure { e -> Ui.message(this, "Could not make the vault", e.message ?: "Unknown error"); createStart() }
            }
        }
    }

    // ------------------------------------------------------------ restore

    private fun restoreStart() {
        page(
            title("Open a vault with its code"),
            body("Pick the folder the vault is in (the one with the scrambled files), then type your recovery code. Your files come back as they were."),
            primary("Choose the vault folder") { pick(REQ_OLD) },
            flat("Back") { welcome() },
        )
    }

    private fun restoreCode(sameFolder: Boolean) {
        onWelcome = false
        val box = codeBox()
        val err = error()
        val go = primary("Open") {}
        go.setOnClickListener {
            val t = tree ?: return@setOnClickListener
            val typed = box.text.toString()
            if (RecoveryCode.normalize(typed) == null) { err.text = "A recovery code is 20 letters and digits"; return@setOnClickListener }
            go.isEnabled = false
            err.text = "Opening… this can take a moment for a big vault"
            app.io.execute {
                val r = runCatching { Vault.openWithCode(SafBlobStore(contentResolver, t), typed) }
                app.main.post {
                    go.isEnabled = true
                    r.onSuccess { v ->
                        err.text = ""
                        val c = RecoveryCode.normalize(typed)!!
                        choosePin { pin -> finishRestore(v, c, pin) }
                    }
                    r.onFailure { e ->
                        err.text = when (e) {
                            is WrongCodeException -> "That code does not open this vault. Check each character."
                            is NoVaultException -> "No vault was found in that folder."
                            else -> e.message ?: "Could not open it"
                        }
                    }
                }
            }
        }
        val views = arrayListOf<View>(
            title(if (sameFolder) "Forgot your PIN?" else "Type your recovery code"),
            body(if (sameFolder) "Type your recovery code to choose a new PIN. Your files stay as they are." else "The 20-character code you wrote down when you made the vault."),
            box, err, go,
        )
        if (sameFolder) views.add(flat("The vault is in a different folder") { restoreStart() })
        else views.add(flat("Back") { welcome() })
        page(*views.toTypedArray())
        box.requestFocus()
    }

    private fun finishRestore(v: Vault, c: String, pin: String) {
        val t = tree ?: return
        app.io.execute {
            val r = runCatching {
                app.settings.setPin(pin, Settings.Secrets(c, v.keys))
                app.settings.clearCache()
                app.settings.treeUri = t
            }
            app.main.post {
                r.onSuccess {
                    app.unlocked(v)
                    if (v.unreadable > 0) toast("${v.unreadable} stored files could not be read")
                    if (app.onScreen) openMain() else { app.lock(); finish() }
                }
                r.onFailure { e -> Ui.message(this, "Could not finish", e.message ?: "Unknown error") }
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }
}
