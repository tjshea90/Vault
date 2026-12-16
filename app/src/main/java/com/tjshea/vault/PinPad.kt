package com.tjshea.vault

import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.TextView

/**
 * The number pad on the lock screen and in setup. [onDone] gets the digits when Tj presses the check key
 * (4 to 8 digits). Works with the pin_view layout.
 */
class PinPad(private val root: View, private val onDone: (String) -> Unit) {
    val title: TextView = root.findViewById(R.id.pinTitle)
    val msg: TextView = root.findViewById(R.id.pinMsg)
    val forgot: TextView = root.findViewById(R.id.pinForgot)
    private val dots: TextView = root.findViewById(R.id.pinDots)
    private val keys: GridLayout = root.findViewById(R.id.pinKeys)
    private val digits = StringBuilder()
    var busy = false
        set(v) { field = v; keys.alpha = if (v) 0.5f else 1f }

    init {
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        val size = (76 * d).toInt()
        val margin = (6 * d).toInt()
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "<", "0", "ok")
        for (l in labels) {
            val v: View = when (l) {
                "<" -> ImageButton(ctx).apply {
                    setImageResource(R.drawable.ic_backspace)
                    contentDescription = "Delete"
                    setOnClickListener { if (digits.isNotEmpty()) { digits.setLength(digits.length - 1); refresh() } }
                    setOnLongClickListener { digits.setLength(0); refresh(); true }
                }
                "ok" -> ImageButton(ctx).apply {
                    setImageResource(R.drawable.ic_check)
                    contentDescription = "Done"
                    imageTintList = ctx.getColorStateList(R.color.primary)
                    setOnClickListener { submit() }
                }
                else -> TextView(ctx).apply {
                    text = l
                    textSize = 26f
                    gravity = Gravity.CENTER
                    setTextColor(ctx.getColor(R.color.text))
                    setOnClickListener { if (digits.length < 8) { digits.append(l); refresh() } }
                }
            }
            v.setBackgroundResource(R.drawable.pin_key_bg)
            v.isHapticFeedbackEnabled = true
            val lp = GridLayout.LayoutParams().apply { width = size; height = size; setMargins(margin, margin, margin, margin) }
            keys.addView(v, lp)
        }
        refresh()
    }

    private fun submit() {
        if (busy) return
        if (digits.length < 4) { msg.text = "Use 4 to 8 digits"; return }
        root.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        onDone(digits.toString())
    }

    fun clear() { digits.setLength(0); refresh() }

    private fun refresh() {
        dots.text = if (digits.isEmpty()) "" else "●".repeat(digits.length)
    }

    fun shake() {
        dots.animate().translationX(18f).setDuration(50).withEndAction {
            dots.animate().translationX(-18f).setDuration(80).withEndAction {
                dots.animate().translationX(0f).setDuration(50).start()
            }.start()
        }.start()
    }
}
