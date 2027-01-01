plugins { id("com.android.application") }
android {
    namespace = "com.mirrorhp"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.mirrorhp"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies { implementation(files("libs/libwebrtc.aar")); implementation("androidx.core:core:1.16.0"); implementation("androidx.fragment:fragment:1.8.9"); implementation("com.journeyapps:zxing-android-embedded:4.3.0") }
