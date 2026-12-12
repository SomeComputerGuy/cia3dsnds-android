plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Package the repo-root license texts as assets so the About screen can
// show both full texts. Releases ship only the APK, so a "see COPYING"
// pointer in the app would reach nobody. The repo-root files stay the
// one copy of each text; these generated assets are copies of them.
// The subclass only adds the output directory AGP's
// addGeneratedSourceDirectory needs to wire: it sets this property to
// build/generated/assets/syncLicenseAssets and makes the asset tasks
// depend on this task through it, which a plain Copy/Sync task cannot
// do (its destinationDir is a File, not a DirectoryProperty owned by
// the task). The copying itself is Sync's, including removing
// destination files whose inputs disappeared. into(outputDir) below
// points Sync at the directory AGP sets for this task, so the two
// cannot drift apart.
abstract class SyncLicenseAssets : Sync() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
}

val syncLicenseAssets = tasks.register<SyncLicenseAssets>("syncLicenseAssets") {
    from(rootProject.file("COPYING"), rootProject.file("LICENSE"))
    into(outputDir)
}

android {
    namespace = "io.github.cia3ds"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.somecomputerguy.cia3dsnds"
        minSdk = 24
        targetSdk = 35
        versionCode = 36
        versionName = "1.0.18"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
                cppFlags += "-std=c++17"
                cFlags += "-std=c11"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = System.getenv("CIA3DS_KEYSTORE")
                ?: project.findProperty("cia3ds.keystore") as String?
            val storePass = System.getenv("CIA3DS_KEYSTORE_PASSWORD")
                ?: project.findProperty("cia3ds.keystore.password") as String?
            val keyAliasName = System.getenv("CIA3DS_KEY_ALIAS")
                ?: project.findProperty("cia3ds.key.alias") as String?
            val keyPass = System.getenv("CIA3DS_KEY_PASSWORD")
                ?: project.findProperty("cia3ds.key.password") as String?
            if (storeFilePath != null && storePass != null && keyAliasName != null && keyPass != null) {
                storeFile = file(storeFilePath)
                storePassword = storePass
                keyAlias = keyAliasName
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // CI passes -PversionNameSuffix=-rc1 for a suffix tag (e.g.
            // v1.0.19-rc1), so the rc APK reads 1.0.19-rc1 while the same
            // commit tagged v1.0.19 builds as plain 1.0.19.
            versionNameSuffix = (project.findProperty("versionNameSuffix") as String?) ?: ""
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
        )
        // libcia3ds.so contains the entire native engine; do not strip more than default.
    }
}

// Registered as a generated asset source so every task that reads assets
// (merge, lint) depends on the copy.
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(syncLicenseAssets, SyncLicenseAssets::outputDir)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
