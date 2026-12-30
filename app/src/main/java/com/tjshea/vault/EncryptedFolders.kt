package com.tjshea.vault

import android.app.AlertDialog
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.tjshea.vault.core.Box
import com.tjshea.vault.core.BoxResult
import com.tjshea.vault.core.BoxWork
import com.tjshea.vault.core.Boxes
import com.tjshea.vault.core.CancelledException
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.Vault
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The screens of encrypted folders (1.3.0): typing and setting their passwords, and the work of encrypting one and of
 * turning it off. What they are and what they withstand: research/ENCRYPTED_FOLDERS_2026-12-28.md.
 */
class EncryptedFolders(private val a: MainActivity) {
    private val app get() = VaultApp.app
    /** The last password window; only one is shown at a time. */
    private var asking: AlertDialog? = null

    companion object {
        private const val WARNING = "If you forget this password, the files are gone: nobody can reset it, and Vault's recovery code does not help. " +
            "A short password can be guessed. Use a long one, for example four or five random words, not a PIN."
    }

    /** What stands under an encrypted folder's name in a list. */
    fun about(v: Vault, b: Box): String {
        val n = v.children(b.path).size
        val left = v.boxes.unfinished(b)
        return when {
            b.turningOff -> "Turning encryption off is not finished" + if (b.isOpen) "" else " · locked"
            left > 0 -> "Not finished: ${files(left)} not encrypted yet" + if (b.isOpen) "" else " · locked"
            !b.isOpen -> "Encrypted, locked"
            else -> "Encrypted, open · " + when (n) { 0 -> "empty"; 1 -> "1 item"; else -> "$n items" }
        }
    }

    private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

    // ------------------------------------------------------------ opening and locking

    /** Asks for the password of [b] unless it is open, then runs [then]; work that was cut off is taken up after that ([resume]). */
    fun open(b: Box, why: String? = null, declined: () -> Unit = {}, resume: Boolean = true, then: () -> Unit) {
        val v = app.vault ?: return
        if (b.isOpen) { then(); return }
        ask("\"${b.name}\" is encrypted", why, listOf("Password"), "Open", newPassword = false, declined = declined,
            work = { p, stop -> if (v.boxes.open(b, p[0], stop)) { Edits.deliver(v); null } else "That is not its password" }) {
            then()
            if (b.unreadable > 0) a.toast("${files(b.unreadable)} in this folder could not be read")
            if (resume) goOn(b)
        }
    }

    /** Encrypting or turning off was cut off: the first goes on by itself, the second only when Tj says so. */
    fun goOn(b: Box) {
        val v = app.vault ?: return
        if (!b.isOpen || v.boxes.ready(b)) return
        if (!b.turningOff) { encryptRest(b); return }
        Ui.dialog(a).setTitle("Turning encryption off was not finished")
            .setMessage("Some files of \"${b.name}\" are still encrypted. Finish turning it off, or keep the folder encrypted?")
            .setPositiveButton("Keep it encrypted") { _, _ -> encryptRest(b) }
            .setNeutralButton("Finish turning it off") { _, _ -> decrypt(b) }
            .setNegativeButton("Not now", null)
            .show()
    }

    fun lock(b: Box) {
        val v = app.vault ?: return
        app.lockBox(v, b)
        a.boxLocked(b)
        a.toast("\"${b.name}\" is locked")
    }

    // ------------------------------------------------------------ making one

    /** Once, before the first one: what an encrypted folder can and can't do. */
    private fun explained(then: () -> Unit) {
        if (app.settings.toldAboutEncryption) { then(); return }
        Ui.dialog(a).setTitle("Encrypted folders")
            .setMessage(
                "An encrypted folder has a password of its own. Every byte of its files and all their names are locked with strong encryption (AES-256). Everything else in Vault stays as it is.\n\n" +
                    "• If you forget the password, the files are gone. Nobody can reset it, and Vault's recovery code does not help.\n\n" +
                    "• A short password can be guessed by someone who has a copy of this tablet's storage. Use a long one, for example four or five random words, not a PIN.\n\n" +
                    "• Keep a copy of important files somewhere else first.\n\n" +
                    "• Without the password it still shows that the folder is there, what it is called, how many files it has and how big each is. Its files can also be deleted without it.\n\n" +
                    "• Files that were on the tablet before can leave traces on the storage chip until that space is used again, above all on an SD card.",
            )
            .setPositiveButton("Go on") { _, _ -> app.settings.toldAboutEncryption = true; then() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** "New encrypted folder" in [dir]. */
    fun create(dir: String) {
        val v = app.vault ?: return
        explained {
            Ui.input(a, "New encrypted folder", hint = "Folder name", okText = "Next") { name ->
                if (name.isEmpty()) return@input
                ask("Password for \"$name\"", WARNING, listOf("New password", "The same password again"), "Create", newPassword = true,
                    work = { p, stop -> v.boxes.create(dir, name, p[0], p[1], stop); null }) { a.refresh() }
            }
        }
    }

    /** "Encrypt with a password…" on the folder [e]. */
    fun encrypt(e: Entry) {
        val v = app.vault ?: return
        explained {
            val all = v.descendants(e.path).filter { !it.isDir }
            var made: Box? = null
            val what = if (all.isEmpty()) "" else "${files(all.size)}, ${Files.size(all.sumOf { it.size })}. Each is encrypted into a new copy, checked, and only then the old copy goes.\n\n"
            ask("Encrypt \"${e.name}\"", what + WARNING, listOf("New password", "The same password again"), "Encrypt", newPassword = true,
                work = { p, stop -> made = v.boxes.convert(e.path, p[0], p[1], stop); null }) {
                a.refresh()
                made?.let { if (v.boxes.ready(it)) a.toast("\"${it.name}\" is encrypted") else encryptRest(it) }
            }
        }
    }

    fun changePassword(b: Box) {
        val v = app.vault ?: return
        ask("New password for \"${b.name}\"", "$WARNING\n\nWhoever has a copy of the vault folder from before the change can still use the old password, also for files added later. If someone may know the old one, make a new encrypted folder and move the files into it.",
            listOf("Present password", "New password", "The new password again"), "Change", newPassword = true,
            work = { p, stop -> if (v.boxes.changePassword(b, p[0], p[1], p[2], stop)) null else "That is not the present password" }) {
            a.toast("Password changed")
            a.refresh()
        }
    }

    /** "Turn off encryption": asks, then stores its files the normal way again. */
    fun turnOff(b: Box) = open(b, resume = false) {
        Ui.confirm(a, "Turn off encryption?", "The files in \"${b.name}\" are stored the normal way of Vault again, and the folder opens without a password. Each file is copied and checked before its encrypted copy goes.", "Turn off") { decrypt(b) }
    }

    // ------------------------------------------------------------ the long work

    private fun encryptRest(b: Box) = run("Encrypting \"${b.name}\"", "Encrypted", b, { it.box == null }) { v, w -> v.boxes.encryptRest(b, w) }

    private fun decrypt(b: Box) = run("Turning encryption off", "No longer encrypted", b, { it.box === b }) { v, w -> v.boxes.turnOff(b, w) }

    private fun run(title: String, done: String, b: Box, left: (Entry) -> Boolean, work: (Vault, BoxWork) -> BoxResult) {
        a.runJob(title, done, listOf(b)) { v, job ->
            val files = v.descendants(b.path).filter { !it.isDir && left(it) }
            job.totalItems = files.size
            job.totalBytes = files.sumOf { it.size }
            var begun = 0
            val r = work(v, BoxWork({ n -> job.current = n; job.doneItems = begun++ }, { n -> job.add(n) }, { job.cancelled }))
            job.failed.addAll(r.failed)
            job.doneItems = r.done + r.failed.size
            if (r.noSpace) job.stoppedForSpace = true
            if (r.cancelled) job.cancelled = true
            if (!r.finished) job.notes.add("This folder is not finished. Nothing is lost: what was not done yet is still there as it was. " +
                if (b.turningOff) "Vault asks how to go on the next time you open the folder." else "Vault goes on with it the next time you open the folder.")
        }
    }

    // ------------------------------------------------------------ the password window

    /**
     * Asks for one or more passwords. [work] runs off the main thread, slow on purpose, and answers null when all went
     * well, else what to say; [done] runs after that, unless Vault was locked or the window closed meanwhile.
     */
    private fun ask(
        title: String, lead: String?, hints: List<String>, ok: String, newPassword: Boolean, declined: () -> Unit = {},
        work: (List<CharArray>, () -> Boolean) -> String?, done: () -> Unit,
    ) {
        val v = app.vault ?: return
        if (asking?.isShowing == true) { declined(); return } // tapped twice: one window is enough
        val ended = AtomicBoolean()
        fun text(s: String?, color: Int = R.color.text2) = TextView(a).apply { this.text = s; textSize = 14f; setTextColor(a.getColor(color)) }
        val fields = hints.map { h ->
            EditText(a).apply {
                hint = h
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                typeface = Typeface.DEFAULT // Android sets password lines in a typewriter font
                isSingleLine = true
                transformationMethod = PasswordTransformationMethod.getInstance()
                // Not for the keyboard to learn, not for a form-filling app, not in any state Android keeps.
                imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
            }
        }
        fields.last().imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        val how = text("")
        val say = text("", R.color.danger).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val show = CheckBox(a).apply {
            text = if (fields.size == 1) "Show the password" else "Show the passwords"
            setOnCheckedChangeListener { _, on ->
                for (f in fields) { val at = f.selectionEnd; f.transformationMethod = if (on) null else PasswordTransformationMethod.getInstance(); f.setSelection(at.coerceIn(0, f.length())) }
            }
        }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setPadding(a.dp(24), a.dp(8), a.dp(24), 0)
            if (lead != null) addView(text(lead))
            for (f in fields) addView(f, LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(6) })
            addView(say) // right under the last line: seen above the keyboard too
            if (newPassword) addView(how)
            addView(show)
        }
        fun tell(s: String) {
            say.text = s
            say.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
            say.post { say.requestRectangleOnScreen(Rect(0, 0, say.width, say.height), true) }
        }
        tell("")
        val d = Ui.dialog(a).setTitle(title).setView(ScrollView(a).apply { addView(col) })
            .setPositiveButton(ok, null).setNegativeButton("Cancel", null).create()
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        d.setCanceledOnTouchOutside(false)
        var worked = false
        var working = false
        d.setOnDismissListener {
            ended.set(true)
            for (f in fields) f.text.clear()
            if (!worked && app.vault === v) declined()
        }
        val first = if (hints.size == 3) 1 else 0 // where the new password is
        if (newPassword) fields[first].addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable) { how.text = strength(chars(fields[first])) }
        })
        fun busy(on: Boolean) {
            working = on
            for (f in fields) f.isEnabled = !on
            show.isEnabled = !on
            d.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !on
            say.setTextColor(a.getColor(if (on) R.color.text2 else R.color.danger))
        }
        fun go() {
            if (working || ended.get()) return // the keyboard's "Done" pressed twice
            if (fields.any { it.length() == 0 }) { tell(if (fields.size == 1) "Type the password" else "Fill in every line"); return }
            val typed = fields.map { chars(it) }
            fun wipe() { for (t in typed) Arrays.fill(t, '\u0000') }
            if (newPassword) {
                val bad = Boxes.passwordProblem(typed[first]) ?: if (!typed[first].contentEquals(typed[first + 1])) "The two passwords are not the same" else null
                if (bad != null) { tell(bad); wipe(); return }
            }
            busy(true)
            tell("One moment. This is slow on purpose, so that nobody can try many passwords.")
            app.slow.execute {
                val stop = { ended.get() || app.vault !== v }
                val answer: String? = try {
                    withMemory { work(typed, stop) }
                } catch (e: CancelledException) {
                    ""
                } catch (e: OutOfMemoryError) {
                    "Not enough memory right now. Close other apps and try again."
                } catch (e: Throwable) {
                    e.message ?: "That did not work"
                } finally {
                    wipe()
                }
                app.main.post {
                    if (ended.get() || app.vault !== v || a.isDestroyed) return@post
                    if (answer == null) { worked = true; d.dismiss(); done(); return@post }
                    busy(false)
                    tell(answer)
                    if (!newPassword) fields[0].let { f ->
                        // Wrong: typed anew. One that is shown can be put right instead. The keyboard went away meanwhile.
                        if (!show.isChecked) f.text.clear() else f.setSelection(f.length())
                        f.requestFocus()
                        a.getSystemService(InputMethodManager::class.java).showSoftInput(f, 0)
                    }
                }
                Runtime.getRuntime().gc() // the 32 MB of the password step go back now, not whenever Android gets to it
            }
        }
        fields.last().setOnEditorActionListener { _, _, _ -> go(); true }
        d.show()
        asking = d
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { go() }
        fields[0].requestFocus()
    }

    /** The password step needs 32 MB: when they are not there, Vault gives up its previews and tries once more. */
    private fun <T> withMemory(f: () -> T): T = try { f() } catch (e: OutOfMemoryError) { Thumbs.trim(short = true); System.gc(); f() }

    private fun chars(f: EditText): CharArray = CharArray(f.length()).also { TextUtils.getChars(f.text, 0, f.length(), it, 0) }

    private fun strength(p: CharArray): String {
        val n = p.size
        val same = p.toSet().size
        Arrays.fill(p, '\u0000')
        return when {
            n == 0 -> ""
            n < Boxes.MIN_PASSWORD -> "Too short"
            same < 5 -> "Weak: the same few characters again and again"
            n < 12 -> "Weak: a strong computer may guess it. Make it longer."
            n < 16 -> "Good, unless it is a name, a date or a known phrase"
            else -> "Strong, unless it is a quotation or a known phrase"
        }
    }
}
