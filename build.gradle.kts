// The Android Gradle plugin compiles Kotlin itself since 9.0; this line says with which Kotlin. Not 2.5.0: Hilt 2.61 reads metadata up to 2.4.
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
    id("com.google.devtools.ksp") version "2.3.16" apply false
}
