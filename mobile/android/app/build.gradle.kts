plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Single source of truth: read app version from extension/manifest.json.
val manifestText = rootProject.projectDir.resolve("../../extension/manifest.json").readText(Charsets.UTF_8)
val appVersion = Regex(""""version"\s*:\s*"([^"]+)"""").find(manifestText)?.groupValues?.get(1) ?: "0.0.0"

android {
    namespace = "com.genshinhelper.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.genshinhelper.mobile"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "$appVersion-android1"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }
}

// Copies unmodified extension/ JS & locale files into gitignored assets/web/ at build time.
val syncWebAssets by tasks.registering(Copy::class) {
    val extDir = rootProject.projectDir.resolve("../../extension")
    val outDir = layout.projectDirectory.dir("src/main/assets/web")
    from(extDir) {
        include(
            "i18n.js",
            "page_main.js",
            "coord_transform.js",
            "providers_registry.js",
            "provider_runtime.js",
            "i18n_bridge.js",
            "locales/*.json"
        )
    }
    into(outDir)
}

tasks.named("preBuild") {
    dependsOn(syncWebAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
