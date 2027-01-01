#!/usr/bin/env python3
"""Generate build.gradle.kts + AndroidManifest.xml tiap modul dari extension.json."""
import json
import pathlib

ROOT = pathlib.Path(__file__).resolve().parent.parent

BUILD = '''import groovy.json.JsonSlurper
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val meta = JsonSlurper().parse(file("extension.json")) as Map<*, *>
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}

android {
    namespace = meta["pkg"] as String
    compileSdk = 36
    defaultConfig {
        applicationId = meta["pkg"] as String
        minSdk = 21
        targetSdk = 36
        versionCode = (meta["versionCode"] as Number).toInt()
        versionName = "16.${meta["versionCode"]}"
    }
    signingConfigs {
        create("release") {
            val store = System.getenv("SIGNING_KEYSTORE_PATH") ?: keystoreProps.getProperty("storeFile")
            if (!store.isNullOrBlank()) {
                storeFile = file(store)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: keystoreProps.getProperty("storePassword")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: keystoreProps.getProperty("keyAlias")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: keystoreProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
                .takeIf { it.storeFile != null } ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(project(":lib-anime"))
    compileOnly(kotlin("stdlib"))
    compileOnly("com.github.aniyomiorg:extensions-lib:v16")
    compileOnly("com.squareup.okhttp3:okhttp:5.5.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    compileOnly("org.jsoup:jsoup:1.24.1")
    compileOnly("com.github.mihonapp:injekt:91edab2317")
    compileOnly("androidx.preference:preference-ktx:1.2.1")
}
'''

MANIFEST = '''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-feature android:name="tachiyomi.animeextension" />
    <application
        android:label="{label}"
        android:icon="@mipmap/ic_launcher"
        android:allowBackup="false">
        <meta-data android:name="tachiyomi.animeextension.class" android:value="{class_name}" />
        <meta-data android:name="tachiyomix.name" android:value="{label}" />
        <meta-data android:name="aniyomix.name" android:value="{label}" />
        <meta-data android:name="tachiyomix.extensionLib" android:value="16" />
        <meta-data android:name="aniyomix.extensionLib" android:value="16" />
        <meta-data android:name="tachiyomix.contentWarning" android:value="{content_warning}" />
        <meta-data android:name="aniyomix.contentWarning" android:value="{content_warning}" />
    </application>
</manifest>
'''


def main() -> None:
    for meta_path in sorted(ROOT.glob("src/id/*/extension.json")):
        meta = json.loads(meta_path.read_text())
        module = meta_path.parent
        (module / "build.gradle.kts").write_text(BUILD)
        manifest_dir = module / "src" / "main"
        manifest_dir.mkdir(parents=True, exist_ok=True)
        (manifest_dir / "AndroidManifest.xml").write_text(
            MANIFEST.format(
                label=meta["name"],
                class_name=meta["className"],
                content_warning=meta.get("contentWarning", "SAFE"),
            )
        )
        print("generated", module.relative_to(ROOT))


if __name__ == "__main__":
    main()
