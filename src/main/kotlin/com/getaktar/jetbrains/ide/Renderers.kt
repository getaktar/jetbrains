package com.getaktar.jetbrains.ide

import com.intellij.ui.ColoredListCellRenderer
import javax.swing.Icon
import javax.swing.JList

/** A list cell with a line of text and an optional icon. */
fun <T> textRenderer(icon: (T) -> Icon? = { null }, tooltip: (T) -> String? = { null }, text: (T) -> String): ColoredListCellRenderer<T> =
    object : ColoredListCellRenderer<T>() {
        override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
            if (value == null) return
            append(text(value))
            setIcon(icon(value))
            toolTipText = tooltip(value)
        }
    }
