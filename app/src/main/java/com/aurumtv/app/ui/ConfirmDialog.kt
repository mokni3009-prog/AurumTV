package com.aurumtv.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.aurumtv.app.R

/**
 * Generic golden confirmation popup (decision 46 / 47): title, message,
 * «Annuler» + OK. Initial focus is ALWAYS «Annuler» (decision 46) —
 * the safe choice is the first stop.
 */
class ConfirmDialog : DialogFragment() {

    private var titleRes: Int = 0
    private var messageRes: Int = 0
    private var okRes: Int = 0
    private var onOk: (() -> Unit)? = null
    private var onCancelAction: (() -> Unit)? = null

    companion object {
        fun newInstance(
            titleRes: Int,
            messageRes: Int,
            okRes: Int,
            onOk: () -> Unit,
            onCancel: (() -> Unit)? = null,
        ): ConfirmDialog = ConfirmDialog().apply {
            this.titleRes = titleRes
            this.messageRes = messageRes
            this.okRes = okRes
            this.onOk = onOk
            this.onCancelAction = onCancel
        }
    }

    override fun onStart() {
        super.onStart()
        // Dialog windows are separate windows: full screen + sheet
        // sizing (min(520px,92vw), max-height 100dvh-36) apply here.
        val root = view ?: return
        dialog?.let { AurumFullScreen.applySheet(it, root) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.dialog_confirm, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.confirmTitle).setText(titleRes)
        view.findViewById<TextView>(R.id.confirmMsg).setText(messageRes)
        val cancel = view.findViewById<Button>(R.id.confirmCancel)
        val ok = view.findViewById<Button>(R.id.confirmOk)
        ok.setText(okRes)
        cancel.setOnClickListener { dismiss(); onCancelAction?.invoke() }
        ok.setOnClickListener { dismiss(); onOk?.invoke() }
        // Initial focus «Annuler» (decision 46).
        cancel.post { cancel.requestFocus() }
    }
}
