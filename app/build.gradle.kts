plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Package the repo-root license texts as assets so the About screen can
// show the full texts. Releases ship only the APK, so a "see COPYING"
// pointer in the app would reach nobody. The repo-root files stay the
// one copy of each text; these generated assets are copies of them.
// The vendored third-party license files compiled into libcia3ds.so
// (see native/CMakeLists.txt) ship the same way, renamed per component
// so the flat assets cannot collide: Project_CTR's MIT text (the
// makerom/LICENSE file covers ctrtool too), libyaml's, libfmt's,
// libtoolchain's, libnintendo-n3ds's and libbroadon-es's MIT texts,
// and mbedTLS's full Apache text. ndstool's vendored COPYING is
// identical to the root COPYING and libblz has no license file of its
// own (a GPL-3.0-or-later header in blz.c), so the root COPYING is
// the full GPL text for both and ships once, above. The archive
// decoder libraries vendored under native/third_party/ (libarchive,
// liblzma, zstd, bzip2) ship the same way, each under its own
// LICENSE-* name in the list below. The file-icon-vectors icons
// (drawables, not native code) ship their MIT text the same way.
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

// Source file to asset name for every text above. Sync silently
// skips a missing source, so fail configuration here instead of
// shipping an APK without a notice after a re-vendor renames one.
val licenseAssets = listOf(
    rootProject.file("COPYING") to "COPYING",
    rootProject.file("LICENSE") to "LICENSE",
    rootProject.file("native/third_party/Project_CTR/makerom/LICENSE") to "Project_CTR-LICENSE",
    rootProject.file("native/third_party/Project_CTR/makerom/deps/libyaml/LICENSE") to "libyaml-LICENSE",
    rootProject.file("native/third_party/Project_CTR/ctrtool/deps/libfmt/LICENSE.rst") to "libfmt-LICENSE",
    rootProject.file("native/third_party/Project_CTR/ctrtool/deps/libtoolchain/LICENSE") to "libtoolchain-LICENSE",
    rootProject.file("native/third_party/Project_CTR/ctrtool/deps/libnintendo-n3ds/LICENSE") to "libnintendo-n3ds-LICENSE",
    rootProject.file("native/third_party/Project_CTR/ctrtool/deps/libbroadon-es/LICENSE") to "libbroadon-es-LICENSE",
    rootProject.file("native/third_party/Project_CTR/ctrtool/deps/libmbedtls/apache-2.0.txt") to "mbedTLS-APACHE-2.0",
    rootProject.file("native/third_party/libarchive/COPYING") to "LICENSE-libarchive",
    rootProject.file("native/third_party/liblzma/COPYING.0BSD") to "LICENSE-xz",
    rootProject.file("native/third_party/zstd/LICENSE") to "LICENSE-zstd",
    rootProject.file("native/third_party/bzip2/LICENSE") to "LICENSE-bzip2",
    rootProject.file("native/third_party/file-icons/LICENSE") to "LICENSE-file-icons",
)
licenseAssets.forEach { (file, _) ->
    require(file.isFile) { "license file not found: $file" }
}

val syncLicenseAssets = tasks.register<SyncLicenseAssets>("syncLicenseAssets") {
    licenseAssets.forEach { (file, name) ->
        from(file) {
            rename(file.name, name)
        }
    }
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
        versionCode = 41
        versionName = "1.2.0"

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
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
