plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

android {
    namespace = "fr.johanbaskovec.organizer"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "fr.johanbaskovec.organizer"
        minSdk = 26
        targetSdk = 36
        // Local builds only: releases get theirs from GitHub (releaseBuild, below).
        versionCode = 2
        versionName = "0.2"
        // One address; nginx sends /todo/, /calendar/ and /notes/ to each server
        // (etc/nginx/sites-available/organizer.johanbaskovec.fr, server repository).
        for (app in listOf("todo", "calendar", "notes")) {
            val url = providers.gradleProperty("${app}Url").getOrElse("https://organizer.johanbaskovec.fr/$app") // others: for tests
            buildConfigField("String", "${app.uppercase()}_URL", "\"$url\"")
        }
        buildConfigField("String", "COOKIE_NAME", "\"session\"")
        manifestPlaceholders["label"] = "Organizer"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Not signed here: GitHub signs releases (.github/workflows/android-release.yml).
        }
        debug { applicationIdSuffix = ".debug" }
        // "Organizer dev": a separate app next to the real one, for the dev sites.
        // Built by GitHub and signed there with its own key, like the real one
        // (.github/workflows/dev.yml, docs/dev.md of the server repository).
        create("dev") {
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            signingConfig = null
            for (app in listOf("todo", "calendar", "notes")) {
                val url = providers.gradleProperty("${app}Url").getOrElse("https://organizer-dev.johanbaskovec.fr/$app") // others: for the emulator test
                buildConfigField("String", "${app.uppercase()}_URL", "\"$url\"")
            }
            buildConfigField("String", "COOKIE_NAME", "\"session_dev\"")
            manifestPlaceholders["label"] = "Organizer dev"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "org/bouncycastle/**/*.properties") }
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { it.maxHeapSize = "2g" }
    }
}

// Every dev build is newer than the last one, without editing versionCode.
androidComponents.onVariants(androidComponents.selector().withBuildType("dev")) { variant ->
    val build = providers.gradleProperty("devBuild").getOrElse("1").toInt()
    for (output in variant.outputs) {
        output.versionCode.set(build)
        output.versionName.set("${android.defaultConfig.versionName}-dev.$build")
    }
}

// Every release is newer than the last one: GitHub gives its number (-PreleaseBuild).
providers.gradleProperty("releaseBuild").orNull?.toInt()?.let { build ->
    androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
        for (output in variant.outputs) {
            output.versionCode.set(build)
            output.versionName.set("0.$build")
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.work)
    implementation(libs.coroutines)
    implementation(libs.serialization)
    implementation(libs.okhttp)
    implementation(libs.bouncycastle) // Argon2id
    implementation(libs.reorderable)
    implementation(libs.zxcvbn) // password strength, as the websites checked it
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.work.testing)
}
