package com.andrew.pensnap

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

internal class MarkupToolbar(
    context: Context,
    beforeTools: List<View> = emptyList(),
    afterTools: List<View> = emptyList(),
    showHistoryControls: Boolean = true,
    private val editor: () -> DrawView?
) : HorizontalScrollView(context) {
    private val toolButtons = mutableMapOf<Tool, Button>()
    private val colorViews = mutableListOf<Pair<Int, View>>()
    private val sizeButtons = mutableListOf<Button>()
    val undo: Button
    val fit: Button

    init {
        setBackgroundColor(CHROME)
        isHorizontalScrollBarEnabled = false
        val bar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.markupDp(8), context.markupDp(6), context.markupDp(8), context.markupDp(6))
        }
        beforeTools.forEach { bar.addView(it) }
        if (beforeTools.isNotEmpty()) bar.addView(gap())
        for ((tool, label) in listOf(Tool.PEN to "Pen", Tool.HIGHLIGHT to "Highlight", Tool.TEXT to "Text", Tool.ERASE to "Eraser")) {
            val button = context.markupButton(label) { editor()?.tool = tool; refresh() }
            toolButtons[tool] = button
            bar.addView(button)
        }
        bar.addView(gap())
        for ((color, label) in listOf(
            Color.RED to "Red", Color.BLACK to "Black", Color.WHITE to "White",
            0xFF2563EB.toInt() to "Blue", 0xFF16A34A.toInt() to "Green", 0xFFFACC15.toInt() to "Yellow"
        )) {
            val view = View(context).apply {
                val size = context.markupDp(36)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    setMargins(context.markupDp(4), 0, context.markupDp(4), 0)
                }
                contentDescription = label
                setOnClickListener { editor()?.color = color; refresh() }
            }
            colorViews.add(color to view)
            bar.addView(view)
        }
        bar.addView(gap())
        listOf("S" to "Small", "M" to "Medium", "L" to "Large").forEachIndexed { index, (letter, label) ->
            val button = context.markupButton(letter) { editor()?.sizeLevel = index; refresh() }
            button.contentDescription = label
            sizeButtons.add(button)
            bar.addView(button)
        }
        undo = context.markupButton("↶ Undo") { editor()?.undo(); refresh() }
        fit = context.markupButton("Fit") { editor()?.resetZoom() }
        if (showHistoryControls) {
            bar.addView(gap())
            bar.addView(undo)
            bar.addView(fit)
        }
        afterTools.forEach { bar.addView(it) }
        addView(bar)
    }

    fun refresh() {
        val draw = editor()
        val canEdit = draw?.editingEnabled == true
        toolButtons.forEach { (tool, button) -> update(button, canEdit, tool == draw?.tool) }
        sizeButtons.forEachIndexed { index, button -> update(button, canEdit, index == draw?.sizeLevel) }
        for ((color, view) in colorViews) {
            val selected = color == draw?.color
            view.isEnabled = canEdit
            view.isSelected = selected
            view.alpha = if (canEdit) 1f else 0.45f
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(context.markupDp(if (selected) 4 else 1), if (selected) 0xFF60A5FA.toInt() else 0xFF888888.toInt())
            }
        }
        undo.isEnabled = canEdit && draw?.items?.isNotEmpty() == true
        undo.alpha = if (undo.isEnabled) 1f else 0.45f
        fit.isEnabled = draw != null
        fit.alpha = if (fit.isEnabled) 1f else 0.45f
    }

    private fun update(button: Button, enabled: Boolean, selected: Boolean) {
        button.isEnabled = enabled
        button.isSelected = selected
        button.alpha = if (enabled) 1f else 0.45f
        (button.background as GradientDrawable).setColor(if (selected) ACCENT else button.tag as Int)
    }

    private fun gap() = View(context).apply { layoutParams = LinearLayout.LayoutParams(context.markupDp(16), 1) }

    companion object {
        const val CHROME = 0xFF111111.toInt()
        const val CANVAS = 0xFF202020.toInt()
        const val ACCENT = 0xFF2563EB.toInt()
    }
}

internal fun Context.markupDp(value: Int) = (value * resources.displayMetrics.density).toInt()

internal fun Context.markupButton(label: String, fill: Int = 0xFF444444.toInt(), click: (Button) -> Unit) =
    Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        minWidth = 0
        minimumWidth = markupDp(44)
        setPadding(markupDp(13), 0, markupDp(13), 0)
        background = GradientDrawable().apply {
            cornerRadius = markupDp(10).toFloat()
            setColor(fill)
        }
        tag = fill
        layoutParams = LinearLayout.LayoutParams(-2, markupDp(44)).apply { setMargins(markupDp(3), 0, markupDp(3), 0) }
        stateListAnimator = null
        setOnClickListener { click(this) }
    }

internal fun Activity.showMarkupText(
    draw: DrawView, x: Float, y: Float, existing: DrawView.Item.Text?, maxLength: Int? = null
) {
    val input = EditText(this).apply {
        maxLength?.let { filters = arrayOf(InputFilter.LengthFilter(it)) }
        setText(existing?.text ?: "")
        setSelection(text.length)
        hint = "Type here"
        textSize = 20f
    }
    val box = FrameLayout(this).apply {
        setPadding(markupDp(20), markupDp(8), markupDp(20), 0)
        addView(input)
    }
    val builder = AlertDialog.Builder(this)
        .setTitle(if (existing == null) "Add text" else "Edit text")
        .setView(box)
        .setPositiveButton("Done") { _, _ -> draw.putText(input.text.toString().trimEnd(), x, y, existing) }
        .setNegativeButton("Cancel", null)
    if (existing != null) builder.setNeutralButton("Delete") { _, _ -> draw.putText("", x, y, existing) }
    val dialog = builder.create()
    if (maxLength != null) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    dialog.show()
    input.requestFocus()
    input.postDelayed({
        getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }, 150)
}
