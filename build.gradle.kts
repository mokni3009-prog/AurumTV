// Top-level build file — AURUM TV (greenfield, written fresh 2026-12-01).
// No Zeno TV code. Versions: latest stable per the family rule.
plugins {
    id("com.android.application") version "9.5.3" apply false
    // NOTE (AGP 9.0+): 'org.jetbrains.kotlin.android' is built into AGP now —
    // do NOT declare it (applying it throws InvalidPluginException).
    id("org.jetbrains.kotlin.kapt") version "2.4.21" apply false
}
