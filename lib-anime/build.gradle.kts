plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "id.tachirust.anime.lib"
    compileSdk = 36
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("com.github.aniyomiorg:extensions-lib:v16")
    compileOnly("com.squareup.okhttp3:okhttp:5.5.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    compileOnly("org.jsoup:jsoup:1.24.1")
    compileOnly("com.github.mihonapp:injekt:91edab2317")
    compileOnly("androidx.preference:preference-ktx:1.2.1")
}
