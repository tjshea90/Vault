package com.tjshea.vault

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

object Ui {
    /** Dialogs made for each screen, so that [closeDialogs] can take them off it when Vault locks. Main thread only. */
    private val shown = java.util.WeakHashMap<AlertDialog, java.lang.ref.WeakReference<Context>>()

    private class Tracked(private val c: Context) : AlertDialog.Builder(c, R.style.Dialog_Vault) {
        override fun create(): AlertDialog = super.create().also { shown[it] = java.lang.ref.WeakReference(c) }
    }

    fun dialog(c: Context): AlertDialog.Builder = Tracked(c)

    /** Closes every dialog of [c] (they show names of files, or the recovery code). Closing one answers nothing. */
    fun closeDialogs(c: Context) {
        for (d in shown.entries.filter { it.value.get() === c }.map { it.key }) { shown.remove(d); runCatching { d.dismiss() } }
    }

    /** A one-line text box in a dialog; [ok] gets the text (trimmed). */
    fun input(
        c: Context, title: String, initial: String = "", hint: String = "", pin: Boolean = false,
        selectStem: Boolean = false, okText: String = "OK", ok: (String) -> Unit,
    ): AlertDialog {
        val box = EditText(c).apply {
            setText(initial)
            this.hint = hint
            isSingleLine = true
            // The names in the vault are not for the keyboard to learn, nor for a form-filling app to keep.
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = if (pin) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (selectStem) {
                val dot = initial.lastIndexOf('.')
                setSelection(0, if (dot > 0) dot else initial.length)
            } else setSelection(text.length)
        }
        val wrap = FrameLayout(c).apply { setPadding(c.dp(24), c.dp(8), c.dp(24), 0); addView(box) }
        val d = dialog(c).setTitle(title).setView(wrap)
            .setPositiveButton(okText) { _, _ -> ok(box.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        box.setOnEditorActionListener { _, _, _ -> d.dismiss(); ok(box.text.toString().trim()); true }
        d.show()
        box.requestFocus()
        return d
    }

    fun confirm(c: Context, title: String, msg: String, yes: String, danger: Boolean = false, onYes: () -> Unit): AlertDialog {
        val d = dialog(c).setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ -> onYes() }
            .setNegativeButton("Cancel", null)
            .show()
        if (danger) d.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(c.getColor(R.color.danger))
        return d
    }

    fun message(c: Context, title: String, msg: String): AlertDialog =
        dialog(c).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()

    /** The progress dialog of a long job. */
    class Progress(c: Context, title: String, onCancel: () -> Unit) {
        val text = TextView(c).apply { textSize = 15f; setTextColor(c.getColor(R.color.text)); maxLines = 2 }
        val sub = TextView(c).apply { textSize = 13f; setTextColor(c.getColor(R.color.text2)) }
        val bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; isIndeterminate = true }
        val dialog: AlertDialog
        init {
            val box = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(24), c.dp(12), c.dp(24), c.dp(4))
                gravity = Gravity.CENTER_VERTICAL
                addView(text)
                addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, c.dp(24)).apply { topMargin = c.dp(10) })
                addView(sub)
            }
            dialog = dialog(c).setTitle(title).setView(box).setCancelable(false)
                .setNegativeButton("Cancel") { _, _ -> onCancel() }
                .create()
            dialog.show()
        }
    }
}
