plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.sunmind.mangaoverlay"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sunmind.mangaoverlay"
        minSdk = 26; targetSdk = 34; versionCode = 15; versionName = "4.2"
        ndk { abiFilters += "arm64-v8a" }
    }
    // keystore คงที่ ทำให้ APK จากทุก build ลงทับกันได้ (ไม่ต้องถอนการติดตั้งก่อน)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":lang"))
    implementation(project(":scan"))
    implementation(project(":track"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.core:core-ktx:1.15.0")
}
