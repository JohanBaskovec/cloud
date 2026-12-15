import java.util.Properties

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

// The signing key lives outside the repository (see README.md). Without it,
// release builds are simply not signed.
val signing = Properties().apply {
    val file = file(providers.gradleProperty("signingFile").getOrElse("/root/android-signing/signing.properties"))
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "fr.johanbaskovec.organizer"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "fr.johanbaskovec.organizer"
        minSdk = 26
        targetSdk = 36
        // Raise both for every APK given to a phone: Android refuses older codes.
        versionCode = 2
        versionName = "0.2"
        buildConfigField("String", "TODO_URL", "\"${providers.gradleProperty("todoUrl").getOrElse("https://todo.johanbaskovec.fr")}\"")
        buildConfigField("String", "CALENDAR_URL", "\"${providers.gradleProperty("calendarUrl").getOrElse("https://calendar.johanbaskovec.fr")}\"")
        buildConfigField("String", "NOTES_URL", "\"${providers.gradleProperty("notesUrl").getOrElse("https://notes.johanbaskovec.fr")}\"")
    }
    signingConfigs {
        create("release") {
            signing.getProperty("storeFile")?.let {
                storeFile = file(it)
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("storePassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (signing.containsKey("storeFile")) signingConfig = signingConfigs["release"]
        }
        debug { applicationIdSuffix = ".debug" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "org/bouncycastle/**/*.properties") }
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { it.maxHeapSize = "2g" }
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
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.work.testing)
}
