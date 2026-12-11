buildscript {
    dependencies {
        // Newer Kotlin than AGP's built-in one: Firebase libraries are compiled with Kotlin 2.4.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.google.gms.google-services") version "4.6.0" apply false
}
