import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

val appBuild = rootProject.file("app/build.gradle.kts").readText()
val appVersion = Regex("versionName = \"([^\"]+)\"").find(appBuild)!!.groupValues[1]
val appVersionCode = Regex("versionCode = (\\d+)").find(appBuild)!!.groupValues[1]
val nativeDir = providers.gradleProperty("nativeDir")
    .orElse(layout.buildDirectory.dir("native").map { it.asFile.path })

abstract class GenerateResourceIds : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val resources: DirectoryProperty

    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val res = resources.get().asFile
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(res.resolve("values/strings.xml")).documentElement
        fun names(tag: String): List<String> {
            val nodes = root.getElementsByTagName(tag)
            return (0 until nodes.length).map {
                nodes.item(it).attributes.getNamedItem("name").nodeValue
            }
        }
        val drawables = listOf("drawable", "drawable-nodpi")
            .flatMap { res.resolve(it).listFiles().orEmpty().toList() }
            .map { it.name }.sorted()
        val groups = mapOf(
            "string" to names("string"),
            "plurals" to names("plurals"),
            "drawable" to drawables,
        )
        val text = buildString {
            appendLine("package io.github.cia3ds")
            appendLine("object R {")
            groups.forEach { (group, items) ->
                appendLine("object $group {")
                items.forEachIndexed { i, name ->
                    appendLine("const val ${name.substringBefore('.')} = $i")
                }
                appendLine("}")
            }
            appendLine("}")
            appendLine("internal object ResourceNames {")
            groups.forEach { (group, items) ->
                appendLine("val $group = listOf(${items.joinToString { "\"$it\"" }})")
            }
            appendLine("}")
            appendLine("object BuildConfig {")
            appendLine("const val VERSION_NAME = \"${versionName.get()}\"")
            appendLine("const val VERSION_CODE = ${versionCode.get()}")
            appendLine("}")
        }
        outputDir.get().file("R.kt").asFile.writeText(text)
    }
}

val generateResourceIds = tasks.register<GenerateResourceIds>("generateResourceIds") {
    resources.set(rootProject.layout.projectDirectory.dir("app/src/main/res"))
    versionName.set(appVersion)
    versionCode.set(appVersionCode)
    outputDir.set(layout.buildDirectory.dir("generated/resourceIds"))
}

val sharedSources = tasks.register<Sync>("sharedSources") {
    from(rootProject.file("app/src/main/java")) {
        exclude("**/Cia3dsApp.kt", "**/MainActivity.kt", "**/FdPath.kt", "**/SessionInfo.kt")
    }
    into(layout.buildDirectory.dir("generated/shared"))
}

val sharedTests = tasks.register<Sync>("sharedTests") {
    from(rootProject.file("app/src/test/java")) {
        exclude("android/**")
    }
    into(layout.buildDirectory.dir("generated/sharedTest"))
}

val licenseFiles = mapOf(
    "COPYING" to "COPYING",
    "LICENSE" to "LICENSE",
    "native/third_party/Project_CTR/makerom/LICENSE" to "Project_CTR-LICENSE",
    "native/third_party/Project_CTR/makerom/deps/libyaml/LICENSE" to "libyaml-LICENSE",
    "native/third_party/Project_CTR/ctrtool/deps/libfmt/LICENSE.rst" to "libfmt-LICENSE",
    "native/third_party/Project_CTR/ctrtool/deps/libtoolchain/LICENSE" to "libtoolchain-LICENSE",
    "native/third_party/Project_CTR/ctrtool/deps/libnintendo-n3ds/LICENSE" to "libnintendo-n3ds-LICENSE",
    "native/third_party/Project_CTR/ctrtool/deps/libbroadon-es/LICENSE" to "libbroadon-es-LICENSE",
    "native/third_party/Project_CTR/ctrtool/deps/libmbedtls/apache-2.0.txt" to "mbedTLS-APACHE-2.0",
    "native/third_party/libarchive/COPYING" to "LICENSE-libarchive",
    "native/third_party/liblzma/COPYING.0BSD" to "LICENSE-xz",
    "native/third_party/zstd/LICENSE" to "LICENSE-zstd",
    "native/third_party/bzip2/LICENSE" to "LICENSE-bzip2",
    "native/third_party/file-icons/LICENSE" to "LICENSE-file-icons",
    "native/third_party/zarchive/LICENSE" to "LICENSE-zarchive",
)

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
    sourceSets {
        main { kotlin.srcDirs(sharedSources, generateResourceIds) }
        test {
            kotlin.srcDir(sharedTests)
            resources.srcDir(rootProject.file("app/src/test/resources"))
        }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.processResources {
    from(rootProject.file("app/src/main/res/values/strings.xml")) { into("values") }
    listOf("drawable", "drawable-nodpi").forEach { dir ->
        from(rootProject.file("app/src/main/res/$dir")) { into("drawable") }
    }
    from(rootProject.file("app/src/main/assets")) { into("assets") }
    licenseFiles.forEach { (path, name) ->
        from(rootProject.file(path)) {
            into("assets")
            rename { name }
        }
    }
}

val fullIcons = configurations.create("fullIcons") {
    isCanBeConsumed = false
    isTransitive = false
}

val usedIcons = tasks.register<Jar>("usedIcons") {
    archiveBaseName.set("used-icons")
    val imported = fileTree(rootProject.file("app/src/main/java")) { include("**/*.kt") }
    inputs.files(imported)
    val icon = Regex("^import androidx\\.compose\\.material\\.icons\\.([a-z.]+\\.[A-Z]\\w*)$", RegexOption.MULTILINE)
    val names = provider {
        imported.files.flatMap { icon.findAll(it.readText()).map { match -> match.groupValues[1] } }
            .map { "androidx/compose/material/icons/${it.replace('.', '/')}Kt.class" }
            .toSet()
    }
    from(provider { fullIcons.map { zipTree(it) } })
    include { it.isDirectory || it.path in names.get() }
    includeEmptyDirs = false
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.core)
    compileOnly(libs.compose.icons)
    add("fullIcons", "org.jetbrains.compose.material:material-icons-extended-desktop:${libs.versions.composeIcons.get()}")
    runtimeOnly(files(usedIcons))
    implementation(libs.compose.resources)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.filekit)
    implementation(libs.org.json)

    testImplementation(libs.junit)
}

val nativePath = nativeDir.get()

val appResources = tasks.register<Sync>("appResources") {
    from(nativePath) { include("libcia3ds.so", "libcia3ds.dylib", "cia3ds.dll") }
    into(layout.buildDirectory.dir("appResources/common"))
}

tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(appResources) }

tasks.test {
    workingDir = rootProject.file("app")
    systemProperty("java.library.path", nativePath)
}

afterEvaluate {
    tasks.named<JavaExec>("run") {
        systemProperty("java.library.path", nativePath)
    }
}

abstract class ExtractJdkClasses @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Input
    abstract val javaHome: Property<String>

    @get:OutputDirectory
    abstract val classesDir: DirectoryProperty

    @get:OutputFile
    abstract val rules: RegularFileProperty

    @TaskAction
    fun extract() {
        val home = File(javaHome.get())
        val target = classesDir.get().asFile
        val tool = home.resolve("bin").listFiles()!!.first { it.name == "jimage" || it.name == "jimage.exe" }
        exec.exec {
            commandLine(tool.path, "extract", "--dir", target.path, home.resolve("lib/modules").path)
        }
        rules.get().asFile.writeText(
            target.listFiles()!!.filter { it.isDirectory }.sorted().joinToString("\n") {
                "-libraryjars '${it.invariantSeparatorsPath}'(!module-info.class)"
            },
        )
    }
}

val extractJdkClasses = tasks.register<ExtractJdkClasses>("extractJdkClasses") {
    javaHome.set(providers.systemProperty("java.home"))
    classesDir.set(layout.buildDirectory.dir("jdkClasses"))
    rules.set(layout.buildDirectory.file("jdkClasses.pro"))
}

tasks.matching { it.name == "proguardReleaseJars" }.configureEach { dependsOn(extractJdkClasses) }

compose.desktop {
    application {
        mainClass = "io.github.cia3ds.desktop.MainKt"
        jvmArgs += "--enable-native-access=ALL-UNNAMED"
        jvmArgs += "-Djava.library.path=\$APPDIR/resources"

        buildTypes.release.proguard {
            version.set("7.10.0")
            optimize.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"), layout.buildDirectory.file("jdkClasses.pro"))
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            appResourcesRootDir.set(layout.buildDirectory.dir("appResources"))
            packageName = "CIA-NDS-Decryptor"
            packageVersion = appVersion
            description = "CIA/NDS Decryptor"
            vendor = "SomeComputerGuy"
            linux { iconFile.set(project.file("icons/icon.png")) }
            windows {
                iconFile.set(project.file("icons/icon.ico"))
                menu = true
                shortcut = true
                perUserInstall = true
                upgradeUuid = "6f0f5a0e-6d0b-4b1e-9a53-2f3f4f1f0c1d"
            }
            macOS {
                iconFile.set(project.file("icons/icon.icns"))
                bundleID = "io.github.somecomputerguy.cia3dsnds"
            }
            modules("java.management", "jdk.management", "jdk.security.auth", "jdk.unsupported")
        }
    }
}

tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
    freeArgs.addAll("--compress", "zip-9")
}
