package xyz.linplayer.tvlegacy.ui.common

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import xyz.linplayer.tvlegacy.R

/**
 * Lightweight native AlertDialog helpers styled for dark TV UI.
 * Avoids heavy Material dialogs or blur effects on Android 5-7 boxes.
 */
object TvDialogs {

    fun showChoiceDialog(
        context: Context,
        title: String,
        options: List<String>,
        selectedIndex: Int = -1,
        onSelect: (Int) -> Unit,
    ): AlertDialog {
        val labels = options.mapIndexed { idx, label ->
            if (idx == selectedIndex) "●  $label" else "    $label"
        }.toTypedArray()

        return AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle(title)
            .setItems(labels) { dialog, which ->
                dialog.dismiss()
                onSelect(which)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showConfirmDialog(
        context: Context,
        title: String,
        message: String,
        confirmText: String = "确认",
        cancelText: String = "取消",
        onConfirm: () -> Unit,
    ): AlertDialog {
        return AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(confirmText) { dialog, _ ->
                dialog.dismiss()
                onConfirm()
            }
            .setNegativeButton(cancelText, null)
            .show()
    }

    fun showTextInputDialog(
        context: Context,
        title: String,
        hint: String = "",
        initialValue: String = "",
        isPassword: Boolean = false,
        confirmText: String = "确定",
        onSubmit: (String) -> Unit,
    ): AlertDialog {
        val pad = dp(context, 16)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(context, 8), pad, dp(context, 8))
        }
        val input = EditText(context).apply {
            setText(initialValue)
            this.hint = hint
            setTextColor(ContextCompat.getColor(context, R.color.tv_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.tv_text_muted))
            setBackgroundResource(R.drawable.bg_button_focus)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            setSingleLine(true)
            inputType = if (isPassword) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setSelection(text?.length ?: 0)
        }
        container.addView(input)

        return AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(confirmText) { dialog, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                dialog.dismiss()
                onSubmit(text)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showQrDialog(
        context: Context,
        title: String,
        qrContent: String,
        subtitle: String? = null,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog {
        val pad = dp(context, 20)
        val qrSize = dp(context, 220)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, dp(context, 12), pad, dp(context, 12))
        }

        val bitmap = QrCodeHelper.generate(qrContent, qrSize)
        if (bitmap != null) {
            val qrView = ImageView(context).apply {
                setImageBitmap(bitmap)
                layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
            }
            container.addView(qrView)
        }

        if (!subtitle.isNullOrBlank()) {
            val subView = TextView(context).apply {
                text = subtitle
                setTextColor(ContextCompat.getColor(context, R.color.tv_text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 12) }
            }
            container.addView(subView)
        }

        val urlView = TextView(context).apply {
            text = qrContent
            setTextColor(ContextCompat.getColor(context, R.color.tv_text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 8) }
        }
        container.addView(urlView)

        return AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("关闭", null)
            .setOnDismissListener { onDismiss?.invoke() }
            .show()
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()
}
