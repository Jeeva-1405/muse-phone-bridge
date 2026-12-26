// Top-level build file for the Muse phone bridge app.
// Built on GitHub Actions (see .github/workflows/build-apk.yml) because
// a local Gradle build does not work on the build VM.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
