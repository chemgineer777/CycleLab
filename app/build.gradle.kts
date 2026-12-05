import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.cyclelab.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.cyclelab.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "0.3.5"
    }

    // Permanent personal signing key, kept OUT of git (signing/ is ignored; the repo is public).
    // When present, every build (debug and release) is signed with it, so updates always install
    // over the previous version. Without it, builds fall back to this machine's debug key.
    val keyProps = rootProject.file("signing/keystore.properties")
    val cyclelabKey = if (keyProps.exists()) {
        val p = Properties().apply { keyProps.inputStream().use { load(it) } }
        signingConfigs.create("cyclelab") {
            storeFile = rootProject.file("signing/" + p.getProperty("storeFile"))
            storePassword = p.getProperty("storePassword")
            keyAlias = p.getProperty("keyAlias")
            keyPassword = p.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        debug {
            if (cyclelabKey != null) signingConfig = cyclelabKey
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sideloading a personal build: sign with the debug key so `assembleRelease` installs directly.
            signingConfig = cyclelabKey ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Optional: -ProboDir=/path/with/android-all jars to run Robolectric offline.
        unitTests.all { test ->
            (project.findProperty("roboDir") as String?)?.let {
                test.systemProperty("robolectric.offline", "true")
                test.systemProperty("robolectric.dependency.dir", it)
            }
            test.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            test.systemProperty("screenshots.dir", layout.buildDirectory.dir("screenshots").get().asFile.path)
        }
    }
    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Screenshot tests: render real screens on the JVM (Robolectric native graphics), no device needed.
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    // Sync integration and flow tests drive the real worker / MainActivity, which use WorkManager.
    testImplementation("androidx.work:work-testing:2.10.1")
}

// Robolectric's native-graphics runtime: pin a patch version (1.0.16 was rate-limited on Maven
// Central when this was set up; 1.0.15 is ABI-compatible for screenshot rendering).
configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.force("org.robolectric:nativeruntime-dist-compat:1.0.15")
}
