package com.aurumtv.app

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.aurumtv.app.data.DnsModule
import com.aurumtv.app.settings.LocaleHelper
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient

/**
 * AURUM TV Application — greenfield, written fresh 2026-12-01.
 * The single ordered init lives in [AppBootstrap]; this class only calls it
 * first in [onCreate] and wraps the locale in [attachBaseContext].
 *
 * Maximum-speed rule: poster/image loading uses the same raised
 * dispatcher/pool ceilings automatically, with VLC User-Agent.
 */
class AurumTvApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        AppBootstrap.init(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrap(base))
    }

    override fun newImageLoader(): ImageLoader {
        val client = OkHttpClient.Builder()
            .dispatcher(DnsModule.maximumSpeedDispatcher())
            .connectionPool(
                ConnectionPool(DnsModule.CONNECTION_POOL_SIZE, 5, TimeUnit.MINUTES),
            )
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", VlcUserAgent.value)
                        .header("Accept", "*/*")
                        .build(),
                )
            }
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            .build()
    }
}
