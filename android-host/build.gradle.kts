// Top-level build file for the PHANTOM Android host app.
// Versions are pinned to match the local Maven repo used for offline
// builds in this VM (see vm-build/); bump them together and re-run
// vm-build/fetch-deps.py from the monorepo root.
plugins {
    id("com.android.application") version "8.11.1" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.google.devtools.ksp") version "2.0.21-1.0.25" apply false
}
