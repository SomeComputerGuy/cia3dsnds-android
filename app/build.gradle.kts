plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

abstract class SyncLicenseAssets : Sync() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
}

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
    rootProject.file("native/third_party/zarchive/LICENSE") to "LICENSE-zarchive",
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
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "io.github.somecomputerguy.cia3dsnds"
        minSdk = 24
        targetSdk = 37
        versionCode = 54
        versionName = "1.4.0"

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

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
