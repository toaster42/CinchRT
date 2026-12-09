import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractCheckNativeDistributionRuntime
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.compose.desktop.application.tasks.AbstractJvmToolOperationTask
import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

val javaToolchains = extensions.getByType<JavaToolchainService>()
val jdk21Launcher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(21))
}
val jdk21HomeProvider = jdk21Launcher.map { it.metadata.installationPath.asFile.absolutePath }

tasks.withType<JavaExec>().configureEach {
    javaLauncher.set(jdk21Launcher)
}

dependencies {
    implementation(project(":composeApp"))
    implementation(project(":jvm-services"))
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.litertlm.jvm)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.compose.ui.test.junit4)
}

val hostOsName = System.getProperty("os.name").lowercase()
val hostOsArch = System.getProperty("os.arch").lowercase()

val allLiteRtLmJniTargets = setOf(
    "windows-x86_64",
    "darwin-aarch64",
    "linux-aarch64",
    "linux-x86_64",
)

val targetJniDir: String? = when {
    hostOsName.contains("win") && hostOsArch in setOf("amd64", "x86_64") -> "windows-x86_64"
    (hostOsName.contains("mac") || hostOsName.contains("darwin")) &&
        hostOsArch in setOf("aarch64", "arm64") -> "darwin-aarch64"
    hostOsName.contains("linux") && hostOsArch in setOf("aarch64", "arm64") -> "linux-aarch64"
    hostOsName.contains("linux") && hostOsArch in setOf("amd64", "x86_64") -> "linux-x86_64"
    else -> null
}

val portablePlatformTag: String = when (targetJniDir) {
    "windows-x86_64" -> "windows-x64"
    "darwin-aarch64" -> "macos-arm64"
    "linux-aarch64" -> "linux-arm64"
    "linux-x86_64" -> "linux-x64"
    else -> "${hostOsName.replace(Regex("[^a-z0-9]+"), "-")}-$hostOsArch"
}

val desktopVersion = providers.gradleProperty("cinchrt.desktopVersion").orElse("1.0.0").get()
val liteRtLmVersion = libs.versions.litertlm.get()

compose.desktop {
    application {
        mainClass = "com.cinchrt.desktop.MainKt"

        nativeDistributions {
            packageName = "CinchRT"
            packageVersion = desktopVersion
            description = "CinchRT Local-First Coding & Inference Workspace"
            vendor = "CinchRT"
            licenseFile.set(rootProject.file("LICENSE.md"))

            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)

            modules(
                "java.instrument",
                "java.management",
                "java.naming",
                "java.net.http",
                "java.sql",
                "jdk.crypto.ec",
                "jdk.unsupported",
            )

            windows {
                dirChooser = true
                perUserInstall = true
                menu = true
                shortcut = true
                upgradeUuid = "8c7f8f88-1d3e-4e92-a2a0-019c7e4b6c11"
            }

            macOS {
                bundleID = "com.cinchrt.desktop"
            }

            linux {
                packageName = "cinchrt"
                shortcut = true
                menuGroup = "Development"
            }
        }
    }
}

val runtimeClasspathConfig = configurations.named("runtimeClasspath")
val liteRtLmSourceJar = runtimeClasspathConfig.map { config ->
    config.files.firstOrNull { file ->
        file.name.startsWith("litertlm-jvm-") && file.extension == "jar"
    } ?: throw GradleException("Could not find litertlm-jvm-*.jar on runtimeClasspath")
}

val trimLiteRtLmJarForCurrentOs = tasks.register<Zip>("trimLiteRtLmJarForCurrentOs") {
    group = "compose desktop"
    description = "Builds a trimmed litertlm-jvm JAR containing only native libraries for the current OS/arch."
    val resolvedTargetJniDir = targetJniDir
    doFirst {
        if (resolvedTargetJniDir == null) {
            throw GradleException(
                "Unsupported host OS/arch for litertlm-jvm trimming: os.name='$hostOsName', os.arch='$hostOsArch'"
            )
        }
    }
    from(liteRtLmSourceJar.map { zipTree(it) })
    includeEmptyDirs = false
    if (resolvedTargetJniDir != null) {
        (allLiteRtLmJniTargets - resolvedTargetJniDir).forEach { excludedDir ->
            exclude("com/google/ai/edge/litertlm/jni/$excludedDir")
            exclude("com/google/ai/edge/litertlm/jni/$excludedDir/**")
        }
    }
    destinationDirectory.set(layout.buildDirectory.dir("trimmed-libs"))
    archiveBaseName.set("litertlm-jvm")
    archiveVersion.set(liteRtLmVersion)
    archiveExtension.set("jar")
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
}

val portableZipFileName = "cinchrt-$desktopVersion-$portablePlatformTag-portable.zip"
val portableDistDir = layout.buildDirectory.dir("distributions")

val packagePortableZip = tasks.register<Zip>("packagePortableZip") {
    group = "compose desktop"
    description = "Packages the self-contained CinchRT Desktop distributable app-image as a portable ZIP with SHA-256 checksum."
    dependsOn("createDistributable")

    from(layout.buildDirectory.dir("compose/binaries/main/app/CinchRT")) {
        into("CinchRT")
    }
    destinationDirectory.set(portableDistDir)
    archiveFileName.set(portableZipFileName)
    outputs.file(portableDistDir.map { it.file("$portableZipFileName.sha256") })

    doLast {
        val zipFile = archiveFile.get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        zipFile.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
        val shaFile = File(zipFile.parentFile, "${zipFile.name}.sha256")
        shaFile.writeText("$sha256Hex  ${zipFile.name}\n", Charsets.UTF_8)
    }
}

val emptyWixDirForAppImage = layout.buildDirectory.dir("tmp/empty-wix")
val prepareEmptyWixDirForAppImage = tasks.register("prepareEmptyWixDirForAppImage") {
    outputs.dir(emptyWixDirForAppImage)
    doLast {
        emptyWixDirForAppImage.get().asFile.mkdirs()
    }
}

afterEvaluate {
    tasks.withType<AbstractJvmToolOperationTask>().configureEach {
        javaHome.set(jdk21HomeProvider)
    }
    tasks.withType<AbstractCheckNativeDistributionRuntime>().configureEach {
        jdkHome.set(jdk21HomeProvider)
    }

    tasks.withType<AbstractJPackageTask>().configureEach {
        if (targetFormat == TargetFormat.AppImage && hostOsName.contains("win")) {
            // App-image / portable ZIP builds invoke `jpackage --type app-image`, which never uses WiX,
            // yet Compose Desktop's `WixToolsetKt` attaches `unzipWix` -> `downloadWix` to all Windows
            // `AbstractJPackageTask`s and `jvmToolEnvironment()` unconditionally reads `wixToolsetDir`.
            // Point `wixToolsetDir` at an empty directory and detach `unzipWix` so offline/local builds
            // succeed without WiX Toolset or network access.
            setDependsOn(dependsOn.filterNot { dep ->
                (dep as? Task)?.name == "unzipWix" || dep.toString().contains("unzipWix")
            })
            dependsOn(prepareEmptyWixDirForAppImage)
            wixToolsetDir.set(emptyWixDirForAppImage)
        }

        val originalSources = files.from.toList()
        if (originalSources.isNotEmpty()) {
            val filtered = objects.fileCollection().from(originalSources).filter { file ->
                !(file.name.startsWith("litertlm-jvm-") && file.extension == "jar")
            }
            files.setFrom(filtered, trimLiteRtLmJarForCurrentOs.flatMap { it.archiveFile })
            dependsOn(trimLiteRtLmJarForCurrentOs)
        }
    }
}
