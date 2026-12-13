package com.litho.cairn.theme

import android.app.Dialog
import android.content.Context
import android.view.Window
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.WindowCallbackWrapper
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** [MaterialAlertDialogBuilder] whose dialogs follow runtime theme color changes. */
class CairnAlertDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().cairnThemed()
}

/**
 * Dialog windows are not part of any activity view tree, so they register with [CairnTheme]
 * as soon as their window is attached.
 */
fun <T : Dialog> T.cairnThemed(): T {
    val dialogWindow = window ?: return this
    val original = dialogWindow.callback ?: return this
    if (original is ThemedCallback) return this
    dialogWindow.callback = ThemedCallback(original, dialogWindow)
    return this
}

private class ThemedCallback(delegate: Window.Callback, private val window: Window) : WindowCallbackWrapper(delegate) {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        CairnTheme.attachWindow(window)
    }
}
