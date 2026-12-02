package com.aurumtv.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.aurumtv.app.R

/** Minimal text-input popup (rename / create package). Initial focus on the field. */
class TextInputDialog : DialogFragment() {

    var onConfirmed: ((String) -> Unit)? = null

    private var titleRes: Int = 0
    private var hintRes: Int = 0
    private var okRes: Int = 0
    private var initialText: String = ""

    companion object {
        fun newInstance(
            titleRes: Int,
            hintRes: Int,
            okRes: Int,
            initialText: String = "",
            onConfirmed: (String) -> Unit,
        ): TextInputDialog = TextInputDialog().apply {
            this.titleRes = titleRes
            this.hintRes = hintRes
            this.okRes = okRes
            this.initialText = initialText
            this.onConfirmed = onConfirmed
        }
    }

    override fun onStart() {
        super.onStart()
        val root = view ?: return
        dialog?.let { AurumFullScreen.applySheet(it, root) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.dialog_text_input, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.inputTitle).setText(titleRes)
        val field = view.findViewById<EditText>(R.id.inputField)
        field.setHint(hintRes)
        field.setText(initialText)
        field.setSelection(initialText.length)
        view.findViewById<Button>(R.id.inputOk).setText(okRes)
        view.findViewById<Button>(R.id.inputCancel).setOnClickListener { dismiss() }
        view.findViewById<Button>(R.id.inputOk).setOnClickListener {
            val text = field.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            dismiss()
            onConfirmed?.invoke(text)
        }
        field.post { field.requestFocus() }
    }
}
