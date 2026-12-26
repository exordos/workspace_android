package com.exordos.workspace.fixtures

import android.widget.TextView
import androidx.test.espresso.action.GeneralClickAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Tap

internal fun touchWord(word: String, tap: Tap) = GeneralClickAction(tap, { view ->
    val textView = view as TextView
    val offset = textView.text.toString().indexOf(word) + word.length / 2
    val layout = textView.layout
    val line = layout.getLineForOffset(offset)
    val location = IntArray(2).also(textView::getLocationOnScreen)
    floatArrayOf(
        location[0] + textView.totalPaddingLeft + layout.getPrimaryHorizontal(offset) - textView.scrollX,
        location[1] + textView.totalPaddingTop + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f - textView.scrollY,
    )
}, Press.FINGER)
