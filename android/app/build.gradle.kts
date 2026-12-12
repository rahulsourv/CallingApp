plugins {
    id("com.android.application")
}

android {
    namespace = "com.callingapp"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.callingapp"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "0.11"
        buildConfigField("String", "DEFAULT_SERVER", "\"${(project.findProperty("callingapp.server") as String?).orEmpty()}\"")
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Firebase Phone Auth turns on when app/google-services.json is present (download it from the
// Firebase console). Without it the app builds anyway and uses the server's dev OTP mode.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

dependencies {
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-messaging")
    // firebase-auth calls ContextCompat APIs newer than the androidx.core it pulls in by itself.
    implementation("androidx.core:core:1.17.0")
}
