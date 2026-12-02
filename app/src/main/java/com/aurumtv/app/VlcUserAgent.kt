package com.aurumtv.app

/**
 * The one User-Agent sent on every HTTP request (plan rule 12-b):
 * derived from the bundled libVLC version (libvlc-all 3.7.8).
 * Update here when the bundled libVLC is upgraded; never send an
 * empty UA, never the app's own UA.
 */
object VlcUserAgent {
    const val value: String = "VLC/3.7.8 LibVLC/3.7.8"
}
