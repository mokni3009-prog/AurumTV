package com.aurumtv.app

import android.app.Application
import android.content.Context
import com.aurumtv.app.settings.LocaleHelper

/**
 * AURUM TV Application — greenfield, written fresh 2026-12-01.
 * The single ordered init lives in [AppBootstrap]; this class only calls it
 * first in [onCreate] and wraps the locale in [attachBaseContext].
 */
class AurumTvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppBootstrap.init(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrap(base))
    }

}
