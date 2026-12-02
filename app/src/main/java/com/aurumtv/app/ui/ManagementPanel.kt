package com.aurumtv.app.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.data.ProfileManager
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * §41 management window (decision 41, prototype .mgmt-panel): side
 * panel, 50% of screen width, golden identity (D47). Opened by MENU
 * (D30) or 500 ms long-press. Modes: option list → check list
 * (multi-select hide) → reorder list (grab + ↑/↓) → target list
 * (move). Favourites toggle lives inside this window (D29).
 * Locking a package never asks for a code; unlocking always does (D41)
 * — the unlock gate runs in the host via [ParentalGate].
 */
class ManagementPanel : DialogFragment() {

    enum class TargetKind { PACKAGE, ITEM }

    var onChanged: (() -> Unit)? = null
    /** Host toggles hidden-items visibility and reloads. */
    var onToggleHidden: ((show: Boolean) -> Unit)? = null

    private lateinit var profileId: String
    private lateinit var packageId: String
    private lateinit var contentKey: String
    private lateinit var targetName: String
    private lateinit var kindName: String
    private var targetKind: TargetKind = TargetKind.PACKAGE
    private var isLocked: Boolean = false
    private var isFavorite: Boolean = false
    private var showHidden: Boolean = false

    private enum class Mode { OPTIONS, CHECKS, REORDER, TARGETS }

    private var mode: Mode = Mode.OPTIONS
    private var checkKind: String = "PACKAGE" // what the check list selects
    private var checkItems: List<MgmtAdapter.MgmtRow> = emptyList()
    private var checkedIds: MutableSet<String> = mutableSetOf()
    private var reorderIds: MutableList<String> = mutableListOf()
    private var reorderLabels: Map<String, String> = emptyMap()
    private var grabbedPos: Int = -1
    private var storedFullOrder: List<String> = emptyList()
    private var reorderParentKey: String = ""

    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: MgmtAdapter

    private val mgmtExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is kotlinx.coroutines.CancellationException) {
            context?.let {
                ErrorReporter.reportThrowable(
                    it, ErrorReporter.TYPE_MANAGEMENT_ERROR,
                    "management", "coroutine", throwable,
                    mapOf("targetKind" to targetKind.name, "kind" to kindName, "mode" to mode.name),
                )
            }
        }
    }

    companion object {
        private const val ARG_TARGET_KIND = "target_kind"
        private const val ARG_PROFILE_ID = "profile_id"
        private const val ARG_PACKAGE_ID = "package_id"
        private const val ARG_CONTENT_KEY = "content_key"
        private const val ARG_NAME = "name"
        private const val ARG_KIND = "kind"
        private const val ARG_LOCKED = "locked"
        private const val ARG_FAVORITE = "favorite"
        private const val ARG_SHOW_HIDDEN = "show_hidden"

        fun forPackage(
            profileId: String,
            packageId: String,
            name: String,
            kind: M3uParser.ContentKind,
            locked: Boolean,
            showHidden: Boolean,
        ): ManagementPanel = ManagementPanel().apply {
            arguments = Bundle().apply {
                putString(ARG_TARGET_KIND, TargetKind.PACKAGE.name)
                putString(ARG_PROFILE_ID, profileId)
                putString(ARG_PACKAGE_ID, packageId)
                putString(ARG_NAME, name)
                putString(ARG_KIND, kind.name)
                putBoolean(ARG_LOCKED, locked)
                putBoolean(ARG_SHOW_HIDDEN, showHidden)
            }
        }

        fun forItem(
            profileId: String,
            packageId: String,
            contentKey: String,
            name: String,
            kind: M3uParser.ContentKind,
            isFavorite: Boolean,
            showHidden: Boolean,
        ): ManagementPanel = ManagementPanel().apply {
            arguments = Bundle().apply {
                putString(ARG_TARGET_KIND, TargetKind.ITEM.name)
                putString(ARG_PROFILE_ID, profileId)
                putString(ARG_PACKAGE_ID, packageId)
                putString(ARG_CONTENT_KEY, contentKey)
                putString(ARG_NAME, name)
                putString(ARG_KIND, kind.name)
                putBoolean(ARG_FAVORITE, isFavorite)
                putBoolean(ARG_SHOW_HIDDEN, showHidden)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Prototype .mgmt-panel: full-height side panel, width 50%
        // (min-width min(330px,94vw)), immersive dialog window.
        val root = view ?: return
        dialog?.let { AurumFullScreen.applyManagementPanel(it, root) }
        if (resources.configuration.screenHeightDp <= 460) {
            val density = resources.displayMetrics.density
            root.setPaddingRelative(
                (10 * density).toInt(), (9 * density).toInt(),
                (10 * density).toInt(), (8 * density).toInt(),
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.view_mgmt_panel, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        targetKind = TargetKind.valueOf(args.getString(ARG_TARGET_KIND, TargetKind.PACKAGE.name))
        profileId = args.getString(ARG_PROFILE_ID, "")
        packageId = args.getString(ARG_PACKAGE_ID, "")
        contentKey = args.getString(ARG_CONTENT_KEY, "")
        targetName = args.getString(ARG_NAME, "")
        kindName = args.getString(ARG_KIND, M3uParser.ContentKind.CHANNEL.name)
        isLocked = args.getBoolean(ARG_LOCKED, false)
        isFavorite = args.getBoolean(ARG_FAVORITE, false)
        showHidden = args.getBoolean(ARG_SHOW_HIDDEN, false)

        titleView = view.findViewById(R.id.mgmtTitle)
        subView = view.findViewById(R.id.mgmtSub)
        recycler = view.findViewById(R.id.rvMgmtOptions)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.setHasFixedSize(true)
        adapter = MgmtAdapter { row -> onRowClicked(row) }
        recycler.adapter = adapter
        view.findViewById<Button>(R.id.mgmtClose).setOnClickListener { dismiss() }
        recycler.setOnKeyListener { _, keyCode, event ->
            if (mode == Mode.REORDER && grabbedPos >= 0 && event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (grabbedPos > 0) {
                            reorderIds.add(grabbedPos - 1, reorderIds.removeAt(grabbedPos))
                            grabbedPos--
                            showReorderRows()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (grabbedPos < reorderIds.size - 1) {
                            reorderIds.add(grabbedPos + 1, reorderIds.removeAt(grabbedPos))
                            grabbedPos++
                            showReorderRows()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        grabbedPos = -1
                        showReorderRows()
                        true
                    }
                    else -> false
                }
            } else false
        }
        showOptions()
    }

    // ------------------------------------------------------------------
    // Options
    // ------------------------------------------------------------------

    private fun showOptions() {
        mode = Mode.OPTIONS
        titleView.setText(
            if (targetKind == TargetKind.PACKAGE) R.string.mgmt_pkg else R.string.mgmt_chan,
        )
        subView.text = targetName
        val rows = mutableListOf<MgmtAdapter.MgmtRow>()
        if (targetKind == TargetKind.PACKAGE) {
            rows += MgmtAdapter.MgmtRow.Option("rename", getString(R.string.m_rename_pkg))
            rows += MgmtAdapter.MgmtRow.Option("new_pkg", getString(R.string.m_new_pkg))
            rows += MgmtAdapter.MgmtRow.Option("hide_pkgs", getString(R.string.m_hide_pkgs))
            rows += MgmtAdapter.MgmtRow.Option("reorder_pkgs", getString(R.string.m_reorder_pkgs))
            rows += MgmtAdapter.MgmtRow.Option(
                "lock", getString(if (isLocked) R.string.m_unlock else R.string.m_lock),
            )
            rows += MgmtAdapter.MgmtRow.Option(
                "toggle_hidden",
                getString(if (showHidden) R.string.m_hide_hidden_pkgs else R.string.m_show_hidden_pkgs),
            )
            rows += MgmtAdapter.MgmtRow.Option(
                "delete", getString(R.string.m_delete_pkg), danger = true,
            )
        } else {
            rows += MgmtAdapter.MgmtRow.Option(
                "fav",
                getString(if (isFavorite) R.string.m_fav_remove else R.string.m_fav_add),
            )
            rows += MgmtAdapter.MgmtRow.Option("move", getString(R.string.m_move_chan))
            rows += MgmtAdapter.MgmtRow.Option("rename", getString(R.string.m_rename_chan))
            rows += MgmtAdapter.MgmtRow.Option("hide_chans", getString(R.string.m_hide_chans))
            rows += MgmtAdapter.MgmtRow.Option("reorder_chans", getString(R.string.m_reorder_chans))
            rows += MgmtAdapter.MgmtRow.Option(
                "toggle_hidden",
                getString(if (showHidden) R.string.m_hide_hidden_chans else R.string.m_show_hidden_chans),
            )
        }
        adapter.setItems(rows)
        recycler.post { recycler.getChildAt(0)?.requestFocus() }
    }

    private fun onRowClicked(row: MgmtAdapter.MgmtRow) {
        when (mode) {
            Mode.OPTIONS -> onOption(row.id)
            Mode.CHECKS -> onCheckRow(row)
            Mode.REORDER -> onReorderRow(row)
            Mode.TARGETS -> onTargetRow(row)
        }
    }

    private fun onOption(id: String) {
        when (id) {
            "rename" -> askRename()
            "new_pkg" -> askNewPackage()
            "hide_pkgs" -> openChecks("PACKAGE")
            "hide_chans" -> openChecks(kindName)
            "reorder_pkgs" -> openReorder("PACKAGE", profileId)
            "reorder_chans" -> openReorder(kindName, packageId)
            "lock" -> toggleLock()
            "toggle_hidden" -> {
                onToggleHidden?.invoke(!showHidden)
                dismiss()
            }
            "delete" -> askDeletePackage()
            "fav" -> toggleFavorite()
            "move" -> openTargets()
        }
    }

    // ------------------------------------------------------------------
    // Rename / create / delete
    // ------------------------------------------------------------------

    private fun askRename() {
        val host = activity ?: return
        TextInputDialog.newInstance(
            titleRes = if (targetKind == TargetKind.PACKAGE) R.string.m_rename_pkg else R.string.m_rename_chan,
            hintRes = R.string.rename_hint,
            okRes = R.string.btn_rename,
            initialText = targetName,
        ) { newName ->
            lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
                val db = UiData.db(host)
                when {
                    targetKind == TargetKind.PACKAGE -> db.catalogDao().renamePackage(packageId, newName)
                    kindName == M3uParser.ContentKind.CHANNEL.name -> db.catalogDao().renameChannel(contentKey, newName)
                    kindName == M3uParser.ContentKind.FILM.name -> db.catalogDao().renameMovie(contentKey, newName)
                    else -> db.catalogDao().renameSeries(contentKey, newName)
                }
                withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
            }
        }.show(host.supportFragmentManager, "rename")
    }

    private fun askNewPackage() {
        val host = activity ?: return
        TextInputDialog.newInstance(
            titleRes = R.string.m_new_pkg,
            hintRes = R.string.create_hint,
            okRes = R.string.btn_create_pkg,
        ) { name ->
            lifecycleScope.launch(mgmtExceptionHandler) {
                val result = withContext(Dispatchers.IO) {
                    UiData.profiles(host).addUserPackage(profileId, kindName, name)
                }
                result.onSuccess { onChanged?.invoke(); dismiss() }
                result.onFailure { throwable ->
                    ErrorReporter.reportThrowable(
                        host, ErrorReporter.TYPE_MANAGEMENT_ERROR,
                        "management", "add-user-package", throwable,
                        mapOf("kind" to kindName),
                    )
                }
            }
        }.show(host.supportFragmentManager, "new_pkg")
    }

    private fun askDeletePackage() {
        val host = activity ?: return
        ConfirmDialog.newInstance(
            titleRes = R.string.del_title,
            messageRes = R.string.del_msg,
            okRes = R.string.btn_delete,
            onOk = {
                lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
                    val db = UiData.db(host)
                    val catalog = db.catalogDao()
                    db.withTransaction {
                        // Delete the package's content first — deleting the
                        // package row alone would orphan its channels into
                        // the «Toutes» merged view.
                        var page = 0
                        while (true) {
                            val chans = catalog.channelsByPackagePaged(listOf(profileId), packageId, ContentStore.PAGE_SIZE, page * ContentStore.PAGE_SIZE)
                            if (chans.isEmpty()) break
                            catalog.deleteChannelsByIds(chans.map { it.id })
                            if (chans.size < ContentStore.PAGE_SIZE) break
                            page++
                        }
                        page = 0
                        while (true) {
                            val movies = catalog.moviesByPackagePaged(listOf(profileId), packageId, ContentStore.PAGE_SIZE, page * ContentStore.PAGE_SIZE)
                            if (movies.isEmpty()) break
                            catalog.deleteMoviesByIds(movies.map { it.id })
                            if (movies.size < ContentStore.PAGE_SIZE) break
                            page++
                        }
                        page = 0
                        while (true) {
                            val series = catalog.seriesByPackagePaged(listOf(profileId), packageId, ContentStore.PAGE_SIZE, page * ContentStore.PAGE_SIZE)
                            if (series.isEmpty()) break
                            val epIds = series.flatMap { s ->
                                catalog.episodesBySeriesPaged(s.id, ContentStore.MAX_EPISODES_PER_SERIES, 0).map { it.id }
                            }
                            if (epIds.isNotEmpty()) catalog.deleteEpisodesByIds(epIds)
                            catalog.deleteSeriesByIds(series.map { it.id })
                            if (series.size < ContentStore.PAGE_SIZE) break
                            page++
                        }
                        catalog.deletePackagesByIds(listOf(packageId))
                    }
                    withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
                }
            },
        ).show(host.supportFragmentManager, "del_pkg")
    }

    private fun toggleLock() {
        val host = activity ?: return
        lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
            UiData.db(host).catalogDao().setPackageLocked(packageId, !isLocked)
            withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
        }
    }

    private fun toggleFavorite() {
        val host = activity ?: return
        lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
            UiData.content(host).toggleFavorite(
                profileId,
                M3uParser.ContentKind.valueOf(kindName),
                contentKey,
            )
            withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
        }
    }

    // ------------------------------------------------------------------
    // Check list (multi-select hide)
    // ------------------------------------------------------------------

    private fun openChecks(kind: String) {
        checkKind = kind
        val host = activity ?: return
        lifecycleScope.launch(mgmtExceptionHandler) {
            val items = withContext(Dispatchers.IO) {
                val store = UiData.content(host)
                if (kind == "PACKAGE") {
                    store.mergedPackages(M3uParser.ContentKind.valueOf(kindName))
                        .map { it.id to (it.displayNameOverride ?: it.name) }
                } else {
                    loadAllChannels(store, packageId)
                        .map { it.id to (it.displayNameOverride ?: it.name) }
                }
            }
            mode = Mode.CHECKS
            checkedIds.clear()
            checkItems = items.map { (id, name) -> MgmtAdapter.MgmtRow.Check(id, name, false) }
            titleView.setText(if (kind == "PACKAGE") R.string.m_hide_pkgs else R.string.m_hide_chans)
            subView.setText(R.string.hint_hide_pkg)
            showCheckRows()
        }
    }

    private suspend fun loadAllChannels(
        store: ContentStore,
        pkgId: String,
    ): List<com.aurumtv.app.data.ChannelEntity> {
        val all = mutableListOf<com.aurumtv.app.data.ChannelEntity>()
        var page = 0
        while (true) {
            val batch = store.channelsByPackage(pkgId, page)
            if (batch.isEmpty()) break
            all += batch
            if (batch.size < ContentStore.PAGE_SIZE) break
            page++
        }
        return all
    }

    private fun showCheckRows() {
        val rows = mutableListOf<MgmtAdapter.MgmtRow>()
        rows += MgmtAdapter.MgmtRow.Option("select_all", getString(R.string.select_all))
        rows += checkItems.map {
            MgmtAdapter.MgmtRow.Check(it.id, it.label, checkedIds.contains(it.id))
        }
        rows += MgmtAdapter.MgmtRow.Option("apply", getString(R.string.mgmt_ok))
        adapter.setItems(rows)
    }

    private fun onCheckRow(row: MgmtAdapter.MgmtRow) {
        when (row.id) {
            "select_all" -> {
                if (checkedIds.size == checkItems.size) checkedIds.clear()
                else checkedIds.addAll(checkItems.map { it.id })
                showCheckRows()
            }
            "apply" -> {
                val host = activity ?: return
                val selected = checkedIds.toList()
                lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
                    UiData.profiles(host).hideItems(profileId, checkKind, selected)
                    withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
                }
            }
            else -> {
                if (checkedIds.contains(row.id)) checkedIds.remove(row.id) else checkedIds.add(row.id)
                showCheckRows()
            }
        }
    }

    // ------------------------------------------------------------------
    // Reorder
    // ------------------------------------------------------------------

    private fun openReorder(kind: String, parentKey: String) {
        checkKind = kind
        reorderParentKey = parentKey
        val host = activity ?: return
        lifecycleScope.launch(mgmtExceptionHandler) {
            val data = withContext(Dispatchers.IO) {
                val store = UiData.content(host)
                val stored = store.userOrder(profileId, kind, parentKey)
                val items: List<Pair<String, String>> = if (kind == "PACKAGE") {
                    store.mergedPackages(M3uParser.ContentKind.valueOf(kindName))
                        .map { it.id to (it.displayNameOverride ?: it.name) }
                } else {
                    loadAllChannels(store, packageId)
                        .map { it.id to (it.displayNameOverride ?: it.name) }
                }
                val natural = items.map { it.first }
                val ordered = if (stored.isEmpty()) natural else {
                    val byId = items.toMap()
                    (stored.filter { byId.containsKey(it) } + natural.filter { !stored.contains(it) })
                }
                Triple(ordered, items.toMap(), stored.ifEmpty { natural })
            }
            mode = Mode.REORDER
            grabbedPos = -1
            reorderIds = data.first.toMutableList()
            reorderLabels = data.second
            storedFullOrder = data.third
            titleView.setText(
                if (kind == "PACKAGE") R.string.m_reorder_pkgs else R.string.m_reorder_chans,
            )
            subView.setText(R.string.reorder_hint)
            showReorderRows()
        }
    }

    private fun showReorderRows() {
        val rows = mutableListOf<MgmtAdapter.MgmtRow>()
        rows += reorderIds.mapIndexed { index, id ->
            MgmtAdapter.MgmtRow.Reorder(id, reorderLabels[id] ?: id, grabbed = index == grabbedPos)
        }
        rows += MgmtAdapter.MgmtRow.Option("apply", getString(R.string.mgmt_ok))
        adapter.setItems(rows)
    }

    private fun onReorderRow(row: MgmtAdapter.MgmtRow) {
        if (row.id == "apply") {
            val host = activity ?: return
            val ordered = reorderIds.toList()
            val stored = storedFullOrder
            lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
                UiData.profiles(host).saveUserOrder(
                    profileId, checkKind, reorderParentKey, ordered, stored,
                )
                withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
            }
            return
        }
        // Tap grabs / drops the row; ↑/↓ while grabbed moves it (key listener above).
        grabbedPos = reorderIds.indexOf(row.id).takeIf { it != grabbedPos } ?: -1
        showReorderRows()
    }

    // ------------------------------------------------------------------
    // Move target list
    // ------------------------------------------------------------------

    private fun openTargets() {
        val host = activity ?: return
        lifecycleScope.launch(mgmtExceptionHandler) {
            val pkgs = withContext(Dispatchers.IO) {
                UiData.content(host)
                    .mergedPackages(M3uParser.ContentKind.valueOf(kindName))
                    .filter { it.id != packageId }
                    .map { it.id to (it.displayNameOverride ?: it.name) }
            }
            mode = Mode.TARGETS
            titleView.setText(R.string.m_move_chan)
            subView.setText(R.string.hint_move)
            adapter.setItems(
                pkgs.map { (id, name) -> MgmtAdapter.MgmtRow.Target(id, name) } +
                    MgmtAdapter.MgmtRow.Option("apply", getString(R.string.btn_cancel)),
            )
        }
    }

    private fun onTargetRow(row: MgmtAdapter.MgmtRow) {
        if (row.id == "apply") {
            showOptions()
            return
        }
        val host = activity ?: return
        lifecycleScope.launch(Dispatchers.IO + mgmtExceptionHandler) {
            UiData.profiles(host).moveChannels(listOf(contentKey), row.id)
            withContext(Dispatchers.Main) { onChanged?.invoke(); dismiss() }
        }
    }
}
