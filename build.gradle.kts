// Top-level build file — AURUM TV (greenfield, written fresh 2026-12-01).
// No Zeno TV code. Versions: latest stable per the family rule.
plugins {
    id("com.android.application") version "9.5.3" apply false
    // NOTE (AGP 9.0+): 'org.jetbrains.kotlin.android' is built into AGP now —
    // do NOT declare it (applying it throws InvalidPluginException).
    // NOTE (AGP 9.0+): kapt is incompatible with built-in Kotlin support —
    // Room uses KSP instead (KSP 2.3.x is version-independent, KGP 2.3.20–2.4.x).
    id("com.google.devtools.ksp") version "2.3.14" apply false
}
