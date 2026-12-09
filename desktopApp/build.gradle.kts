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
                "jdk.management",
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

val appImageRootDir = layout.buildDirectory.dir("compose/binaries/main/app")
val runtimeProbeBuildDir = layout.buildDirectory.dir("tmp/verify-runtime-probe")
val runtimeModuleReportFile = layout.buildDirectory.file("reports/verify-packaged-runtime-modules.txt")

val verifyPackagedRuntimeModules = tasks.register("verifyPackagedRuntimeModules") {
    group = "verification"
    description = "Verifies packaged app JARs against the packaged runtime release file via jdeps and a --limit-modules startup probe."
    dependsOn("createDistributable")

    inputs.dir(appImageRootDir)
    inputs.property("jdk21Home", jdk21HomeProvider)
    outputs.file(runtimeModuleReportFile)

    val exeExt = if (hostOsName.contains("win")) ".exe" else ""
    val jdkHomeValue = jdk21HomeProvider
    val appImageDirProvider = appImageRootDir
    val probeDirProvider = runtimeProbeBuildDir
    val reportProvider = runtimeModuleReportFile

    doLast {
        val appImageRoot = appImageDirProvider.get().asFile
        val appJarsDir = listOf(
            File(appImageRoot, "CinchRT/app"),
            File(appImageRoot, "CinchRT/lib/app"),
            File(appImageRoot, "CinchRT.app/Contents/app"),
        ).firstOrNull { it.isDirectory }
            ?: throw GradleException("Packaged app JAR directory not found under ${appImageRoot.absolutePath}")

        val appJars = appJarsDir.listFiles { file -> file.isFile && file.extension == "jar" }
            ?.sortedBy { it.name }
            .orEmpty()
        if (appJars.isEmpty()) {
            throw GradleException("No packaged JARs found in ${appJarsDir.absolutePath}")
        }

        val releaseFile = listOf(
            File(appImageRoot, "CinchRT/runtime/release"),
            File(appImageRoot, "CinchRT/lib/runtime/release"),
            File(appImageRoot, "CinchRT.app/Contents/runtime/Contents/Home/release"),
        ).firstOrNull { it.isFile }
            ?: throw GradleException("Packaged runtime release file not found under ${appImageRoot.absolutePath}")

        val modulesLine = releaseFile.readLines(Charsets.UTF_8)
            .firstOrNull { it.startsWith("MODULES=") }
            ?: throw GradleException("Missing MODULES= entry in ${releaseFile.absolutePath}")
        val runtimeModules = modulesLine
            .removePrefix("MODULES=")
            .trim()
            .removeSurrounding("\"")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .toSet()
        if (runtimeModules.isEmpty()) {
            throw GradleException("Parsed empty MODULES set from ${releaseFile.absolutePath}")
        }

        val jdkHomeDir = File(jdkHomeValue.get())
        val jdepsBin = File(jdkHomeDir, "bin/jdeps$exeExt")
        val javacBin = File(jdkHomeDir, "bin/javac$exeExt")
        val javaBin = File(jdkHomeDir, "bin/java$exeExt")

        fun execChecked(stepName: String, command: List<String>, workingDir: File? = null): Pair<String, String> {
            val process = ProcessBuilder(command)
                .apply {
                    if (workingDir != null) directory(workingDir)
                    val env = environment()
                    env.remove("JAVA_TOOL_OPTIONS")
                    env.remove("_JAVA_OPTIONS")
                    env.remove("JDK_JAVA_OPTIONS")
                }
                .start()
            var stderrOutput = ""
            val stderrThread = Thread(
                { stderrOutput = process.errorStream.bufferedReader(Charsets.UTF_8).readText() },
                "verifyPackagedRuntimeModules-stderr",
            ).apply {
                isDaemon = true
                start()
            }
            val stdoutOutput = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val exitCode = process.waitFor()
            stderrThread.join()
            if (exitCode != 0) {
                val diagnostic = buildString {
                    if (stdoutOutput.isNotBlank()) {
                        appendLine("stdout:")
                        appendLine(stdoutOutput.trimEnd())
                    }
                    if (stderrOutput.isNotBlank()) {
                        appendLine("stderr:")
                        appendLine(stderrOutput.trimEnd())
                    }
                }.ifBlank { "(no output)" }
                throw GradleException("$stepName failed (exit $exitCode):\n$diagnostic")
            }
            return stdoutOutput to stderrOutput
        }

        val probeWorkDir = probeDirProvider.get().asFile
        probeWorkDir.deleteRecursively()
        val probeSrcDir = File(probeWorkDir, "src").apply { mkdirs() }
        val probeClassesDir = File(probeWorkDir, "classes").apply { mkdirs() }
        val probeConfigDir = File(probeWorkDir, "config").apply { mkdirs() }
        val probeCacheDir = File(probeWorkDir, "cache").apply { mkdirs() }

        val jdepsOutput = execChecked(
            stepName = "jdeps module check",
            command = listOf(
                jdepsBin.absolutePath,
                "--multi-release",
                "21",
                "--ignore-missing-deps",
                "--print-module-deps",
            ) + appJars.map { it.name },
            workingDir = appJarsDir,
        ).first.trim()
        val jdepsModules = jdepsOutput
            .lineSequence()
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()
        if (jdepsModules.isEmpty()) {
            throw GradleException("jdeps returned no modules for ${appJarsDir.absolutePath}")
        }
        val missingFromRelease = jdepsModules - runtimeModules
        if (missingFromRelease.isNotEmpty()) {
            throw GradleException(
                "Packaged runtime/release MODULES is missing jdeps-required modules: $missingFromRelease " +
                    "(jdeps=$jdepsModules, release=$runtimeModules)",
            )
        }

        val probeSourceFile = File(probeSrcDir, "PackagedRuntimeModuleProbe.java")
        probeSourceFile.writeText(
            """
            import com.cinchrt.desktop.DesktopAppContainer;
            import java.io.File;

            public final class PackagedRuntimeModuleProbe {
                public static void main(String[] args) throws Exception {
                    File configDir = new File(args[0]);
                    File cacheDir = new File(args[1]);
                    try (DesktopAppContainer container = DesktopAppContainer.Companion.createProduction(configDir, cacheDir)) {
                        var viewModels = container.getViewModelFactory().createAll();
                        long totalRamMb = container.getMemoryMonitor().deviceTotalRamMb();
                        int catalogCount = viewModels.getModelsViewModel().getUiState().getValue().getCatalogItems().size();
                        if (catalogCount <= 0) {
                            throw new IllegalStateException("Expected non-empty model catalog, got " + catalogCount);
                        }
                        System.out.println("PROBE_OK totalRamMb=" + totalRamMb + " catalogCount=" + catalogCount);
                    }
                    System.exit(0);
                }
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )

        val appClasspath = File(appJarsDir, "*").absolutePath
        execChecked(
            "javac runtime probe",
            listOf(
                javacBin.absolutePath,
                "-cp",
                appClasspath,
                "-d",
                probeClassesDir.absolutePath,
                probeSourceFile.absolutePath,
            ),
        )

        val probeClasspath = "${probeClassesDir.absolutePath}${File.pathSeparator}$appClasspath"
        val (probeStdoutRaw, probeStderrRaw) = execChecked(
            "java --limit-modules startup probe",
            listOf(
                javaBin.absolutePath,
                "-Djava.awt.headless=true",
                "--limit-modules",
                runtimeModules.sorted().joinToString(","),
                "-cp",
                probeClasspath,
                "PackagedRuntimeModuleProbe",
                probeConfigDir.absolutePath,
                probeCacheDir.absolutePath,
            ),
        )
        val probeOutput = probeStdoutRaw.trim()

        if (!probeOutput.contains("PROBE_OK")) {
            val probeDiag = buildString {
                if (probeOutput.isNotBlank()) {
                    appendLine("stdout:")
                    appendLine(probeOutput)
                }
                if (probeStderrRaw.isNotBlank()) {
                    appendLine("stderr:")
                    appendLine(probeStderrRaw.trimEnd())
                }
            }.ifBlank { "(no output)" }
            throw GradleException("Unexpected startup probe output:\n$probeDiag")
        }

        probeConfigDir.deleteRecursively()
        probeCacheDir.deleteRecursively()

        val reportFile = reportProvider.get().asFile
        reportFile.parentFile.mkdirs()
        reportFile.writeText(
            buildString {
                appendLine("release_modules=${runtimeModules.sorted().joinToString(",")}")
                appendLine("jdeps_modules=${jdepsModules.sorted().joinToString(",")}")
                appendLine("probe_output=$probeOutput")
            },
            Charsets.UTF_8,
        )
    }
}

val portableZipFileName = "cinchrt-$desktopVersion-$portablePlatformTag-portable.zip"
val portableDistDir = layout.buildDirectory.dir("distributions")

val packagePortableZip = tasks.register<Zip>("packagePortableZip") {
    group = "compose desktop"
    description = "Packages the self-contained CinchRT Desktop distributable app-image as a portable ZIP with SHA-256 checksum."
    dependsOn("createDistributable", verifyPackagedRuntimeModules)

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
