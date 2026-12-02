package com.aurumtv.app.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.SourceImport
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Profile (prototype #profile): cards grid (avatar + name, type badge,
 * URL, expiry meta, status, activate/edit/delete actions), head row
 * with «＋ Nouveau profil», cap 10 (11th refused with a clear
 * message), footer shows the limit notice at the cap. Initial focus:
 * first card (or the add button when there are no profiles).
 * BACK: double-BACK exit (D46) — root screen.
 */
class ProfileActivity : ListScreenBase() {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.PROFILE
    override val sidebarCollapsesInLists: Boolean = false
    override val exitOnBack: Boolean = true

    private lateinit var rvProfiles: RecyclerView
    private lateinit var profLimit: TextView
    private lateinit var profEmpty: View
    private lateinit var btnAddProfile: Button

    private val adapter = ProfileAdapter(
        onActivate = { card -> setEnabled(card, true) },
        onEdit = { card -> editCard(card) },
        onDelete = { card -> askDelete(card) },
        onFocus = { card, _ -> FocusMemory.save("profile", card.profile.id) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_profile)
        findViewById<View>(R.id.searchPill).setOnClickListener {
            startActivity(android.content.Intent(this, SearchActivity::class.java))
            overridePendingTransition(0, 0)
        }
        rvProfiles = findViewById(R.id.rvProfiles)
        profLimit = findViewById(R.id.profLimit)
        profEmpty = findViewById(R.id.profEmpty)
        btnAddProfile = findViewById(R.id.btnAddProfile)
        rvProfiles.layoutManager = GridLayoutManager(this, 2)
        rvProfiles.adapter = adapter
        rvProfiles.setHasFixedSize(true)
        findViewById<TextView>(R.id.profHead).setText(R.string.prof_head)
        btnAddProfile.setOnClickListener { addProfile() }
        registerHighlightOwner(adapter)
        // Valid focus from entry, before async cards arrive; load
        // moves it to the first card only if focus is still here.
        focusSoon(btnAddProfile)
        loadCards()
    }

    override fun onResume() {
        super.onResume()
        loadCards()
    }

    private fun loadCards() {
        load(
            area = "profiles", operation = "load-profile-cards",
            block = {
                UiData.content(this).loadProfileCards()
            },
            onResult = { cards ->
            adapter.setItems(cards)
            profEmpty.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
            profLimit.visibility = if (cards.size >= UiConstants.MAX_PROFILES) View.VISIBLE else View.GONE
            if (cards.isNotEmpty()) {
                val focus = currentFocus
                if (focus == null || focus === btnAddProfile || !focus.isShown) {
                    restoreFocus("profile", rvProfiles.getChildAt(0) ?: rvProfiles) { id ->
                        val pos = adapter.positionOf(id)
                        if (pos >= 0) rvProfiles.layoutManager?.findViewByPosition(pos) else null
                    }
                }
            } else {
                focusSoon(btnAddProfile)
            }
            },
            onError = {
                profEmpty.visibility = View.VISIBLE
                toast(R.string.loading_error)
            },
        )
    }

    private fun addProfile() {
        lifecycleScope.launch {
            val count = try {
                withContext(Dispatchers.IO) {
                    UiData.content(this@ProfileActivity).loadProfileCards().size
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@ProfileActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                    "profiles", "count-before-add", throwable,
                )
                toast(R.string.loading_error)
                return@launch
            }
            if (count >= UiConstants.MAX_PROFILES) {
                toast(R.string.prof_limit)
                return@launch
            }
            val sheet = AddListSheet.newAdd()
            sheet.onSaved = { profileId, _, _ -> runImport(profileId) }
            sheet.show(supportFragmentManager, "add_list")
        }
    }

    /** Import runs on IO with no blocking UI; success reloads the cards. */
    private fun runImport(profileId: String) {
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    UiData.importer(this@ProfileActivity).import(profileId)
                }
                when (result) {
                    is SourceImport.ImportResult.Done -> loadCards()
                    is SourceImport.ImportResult.Failed -> toast(R.string.list_load_error)
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@ProfileActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                    "profiles", "run-import", throwable,
                )
                toast(R.string.list_load_error)
            }
        }
    }

    private fun setEnabled(card: ContentStore.ProfileCard, enabled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                UiData.profiles(this@ProfileActivity).setEnabled(card.profile.id, enabled)
                withContext(Dispatchers.Main) {
                    toast(if (enabled) R.string.prof_active else R.string.prof_inactive)
                    loadCards()
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@ProfileActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                    "profiles", if (enabled) "enable" else "disable", throwable,
                )
                withContext(Dispatchers.Main) { toast(R.string.loading_error) }
            }
        }
    }

    private fun editCard(card: ContentStore.ProfileCard) {
        val sheet = AddListSheet.newEdit(
            card.profile.id, card.profile.name,
            card.profile.sourceRef, card.profile.sourceType,
            card.profile.userAgent, card.profile.streamFormat,
        )
        sheet.onSaved = { profileId, _, _ -> runImport(profileId) }
        sheet.show(supportFragmentManager, "edit_list")
    }

    private fun askDelete(card: ContentStore.ProfileCard) {
        ConfirmDialog.newInstance(
            titleRes = R.string.del_title,
            messageRes = R.string.del_msg,
            okRes = R.string.btn_delete,
            onOk = {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        UiData.profiles(this@ProfileActivity).delete(card.profile.id)
                        withContext(Dispatchers.Main) { loadCards() }
                    } catch (throwable: Throwable) {
                        if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                        ErrorReporter.reportThrowable(
                            this@ProfileActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                            "profiles", "delete", throwable,
                        )
                        withContext(Dispatchers.Main) { toast(R.string.loading_error) }
                    }
                }
            },
        ).show(supportFragmentManager, "del_profile")
    }
}
