package com.aurumtv.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.aurumtv.app.R
import com.aurumtv.app.data.ProfileManager
import com.aurumtv.app.data.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Add / edit list sheet (prototype add-sheet): name + URL + source type.
 * Creates the profile row, then the caller runs the import (the sheet
 * itself never downloads anything). Edit mode reuses the same sheet.
 * Source types: URL (m3u / m3u8, detected from the link) or local file.
 */
class AddListSheet : DialogFragment() {

    enum class Mode { ADD, EDIT }

    var onSaved: ((profileId: String, sourceType: SourceType, sourceRef: String) -> Unit)? = null

    private var mode: Mode = Mode.ADD
    private var profileId: String? = null
    private var initialName: String = ""
    private var initialUrl: String = ""
    private var initialType: SourceType = SourceType.LINK_M3U
    private var initialUserAgent: String = ""
    private var initialStreamFormat: String = "m3u8"

    companion object {
        fun newAdd(): AddListSheet = AddListSheet().apply { mode = Mode.ADD }

        fun newEdit(
            profileId: String,
            name: String,
            url: String,
            type: SourceType,
            userAgent: String? = null,
            streamFormat: String = "m3u8",
        ): AddListSheet = AddListSheet().apply {
            mode = Mode.EDIT
            this.profileId = profileId
            initialName = name
            initialUrl = url
            initialType = type
            initialUserAgent = userAgent.orEmpty()
            initialStreamFormat = streamFormat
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
    ): View = inflater.inflate(R.layout.dialog_add_list, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        view.findViewById<TextView>(R.id.addTitle)
            .setText(if (mode == Mode.ADD) R.string.add_title else R.string.edit_title)
        val nameField = view.findViewById<EditText>(R.id.addName)
        val urlField = view.findViewById<EditText>(R.id.addUrl)
        val typeSpinner = view.findViewById<Spinner>(R.id.addSource)
        val uaField = view.findViewById<EditText>(R.id.addUserAgent)
        val formatSpinner = view.findViewById<Spinner>(R.id.addStreamFormat)
        uaField.setText(initialUserAgent)
        formatSpinner.adapter = ArrayAdapter(
            ctx, R.layout.item_spinner,
            listOf(
                ctx.getString(R.string.format_asis),
                ctx.getString(R.string.format_m3u8),
                ctx.getString(R.string.format_ts),
            ),
        ).apply { setDropDownViewResource(R.layout.item_spinner) }
        formatSpinner.setSelection(
            com.aurumtv.app.data.PlaylistOptions.FORMAT_OPTIONS
                .indexOf(initialStreamFormat).coerceAtLeast(0),
        )
        val error = view.findViewById<TextView>(R.id.addError)
        nameField.setText(initialName)
        urlField.setText(initialUrl)
        val typeLabels = listOf(
            ctx.getString(R.string.prof_type_url),
            ctx.getString(R.string.prof_type_file),
            ctx.getString(R.string.prof_type_direct),
        )
        typeSpinner.adapter = ArrayAdapter(
            ctx, R.layout.item_spinner, typeLabels,
        ).apply { setDropDownViewResource(R.layout.item_spinner) }
        typeSpinner.setSelection(
            when (initialType) {
                SourceType.LINK_M3U -> 0
                SourceType.FILE -> 1
                SourceType.LINK_M3U8 -> 2
            },
        )
        view.findViewById<Button>(R.id.addCancel).setOnClickListener { dismiss() }
        view.findViewById<Button>(R.id.addSave).setOnClickListener {
            val name = nameField.text.toString().trim()
            val url = urlField.text.toString().trim()
            val type = when (typeSpinner.selectedItemPosition) {
                1 -> SourceType.FILE
                2 -> SourceType.LINK_M3U8
                else -> SourceType.LINK_M3U
            }
            if (name.isEmpty()) {
                error.setText(R.string.name_required)
                error.visibility = View.VISIBLE
                return@setOnClickListener
            }
            if (url.isEmpty()) {
                error.setText(R.string.name_pkg_required)
                error.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val manager = UiData.profiles(ctx)
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    val input = ProfileManager.ProfileInput(
                        name, type, url,
                        userAgent = uaField.text.toString().trim()
                            .takeIf { it.isNotEmpty() },
                        streamFormat = com.aurumtv.app.data.PlaylistOptions
                            .FORMAT_OPTIONS[formatSpinner.selectedItemPosition],
                    )
                    if (mode == Mode.EDIT && profileId != null) {
                        manager.editSource(profileId!!, input)
                    } else {
                        manager.create(input)
                    }
                }
                result.fold(
                    onSuccess = { profile ->
                        dismiss()
                        onSaved?.invoke(profile.id, type, url)
                    },
                    onFailure = { e ->
                        error.text = e.message ?: getString(R.string.list_load_error)
                        error.visibility = View.VISIBLE
                    },
                )
            }
        }
        nameField.post { nameField.requestFocus() }
    }
}
