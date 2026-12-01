package com.aurumtv.app.ui

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.aurumtv.app.R
import com.aurumtv.app.data.AppDatabase
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.ProfileManager
import com.aurumtv.app.data.SourceImport
import com.aurumtv.app.settings.KidsLock
import com.aurumtv.app.settings.PinPadDialog
import com.aurumtv.app.settings.SettingsStore

/**
 * UI data contract. The data layer exists on disk (ContentStore,
 * ProfileManager, SourceImport, AppDatabase) — the UI consumes it
 * directly; no placeholder interfaces are needed.
 */
object UiData {

    fun db(context: Context): AppDatabase = AppDatabase.build(context.applicationContext)

    fun content(context: Context): ContentStore = ContentStore(db(context))

    fun profiles(context: Context): ProfileManager = ProfileManager(db(context))

    fun importer(context: Context): SourceImport = SourceImport(context.applicationContext, db(context))

    fun settings(context: Context): SettingsStore = SettingsStore(context.applicationContext)
}

/** Intent extras shared by the UI activities. */
object NavArgs {
    const val EXTRA_CHANNEL_ID = "channel_id"
    const val EXTRA_PACKAGE_ID = "package_id"
    const val EXTRA_CONTENT_KIND = "content_kind" // CHANNEL / MOVIE / SERIES
    const val EXTRA_MOVIE_ID = "movie_id"
    const val EXTRA_SERIES_ID = "series_id"
    const val EXTRA_PROFILE_ID = "profile_id"
    const val EXTRA_URL = "url"
    const val EXTRA_TITLE = "title"
    const val EXTRA_IS_LIVE = "is_live"
    const val EXTRA_SEASON = "season"
    const val EXTRA_EPISODE_ID = "episode_id"
    const val EXTRA_EPISODE_INDEX = "episode_index"
    const val EXTRA_POSITION_MS = "position_ms"
    const val EXTRA_FOCUS_ID = "focus_id"
    const val EXTRA_SOURCE_SCREEN = "source_screen"
}

/**
 * Parental gate (kids-lock skill, decisions 35 + 41): a locked package
 * shows name + lock; opening it asks the 4-digit code. The unlock
 * lasts until the app exits (decision 35). Locking never asks for a
 * code; unlocking always does (decision 41). Verification lives in
 * [KidsLock]; the pad itself is the settings agent's [PinPadDialog].
 */
object ParentalGate {

    fun openIfUnlocked(
        activity: AppCompatActivity,
        isLocked: Boolean,
        onUnlocked: () -> Unit,
    ) {
        if (!isLocked || KidsLock.isSessionUnlocked()) {
            onUnlocked()
            return
        }
        val dialog = PinPadDialog.newInstance(PinPadDialog.Mode.UNLOCK, R.string.pin_title)
        dialog.listener = object : PinPadDialog.Listener {
            override fun onPinEntered(d: PinPadDialog, code: String) {
                when (val result = KidsLock.verify(activity, code)) {
                    is KidsLock.VerifyResult.Ok -> {
                        KidsLock.unlockSession()
                        d.dismiss()
                        onUnlocked()
                    }
                    is KidsLock.VerifyResult.Wrong -> d.showWrongCode()
                    is KidsLock.VerifyResult.LockedOut -> d.setLockout(result.remainingMs)
                    is KidsLock.VerifyResult.NoCode -> {
                        // No code is set anywhere — the user must define
                        // one in Settings first (string code_first).
                        d.dismiss()
                        Toast.makeText(activity, R.string.code_first, Toast.LENGTH_LONG).show()
                    }
                }
            }

            override fun onPinCancelled(d: PinPadDialog) {
                d.dismiss()
            }
        }
        dialog.show(activity.supportFragmentManager, "pin")
    }
}
