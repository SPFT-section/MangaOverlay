plugins { id("com.android.library"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.sunmind.mangaoverlay.track"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    api("org.opencv:opencv:4.9.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
